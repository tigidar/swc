package core.plugin

/**
 * The `--plugin <path>[:tier]` flag and how it meets
 * `StrutConfig.plugins`. Pure; the shell only reads `$HOME` and the files.
 */
object PluginCli:

  /** `poll-interval-ms` above this (one hour) is clamped, with a warning. */
  val MaxIntervalMs: Long = 3600000L

  /**
   * One `--plugin` value. The `:tier` suffix is split off only when the text
   * after the last `:` is a tier name, so a path may itself contain `:`. The
   * name is the file's basename without `.wasm`; `Left` when that is not a
   * valid plugin name (`[a-z0-9-]{1,32}`, as in the config file).
   */
  def parse(arg: String): Either[String, PluginSpec] =
    val colon = arg.lastIndexOf(':')
    val (path, tier) =
      if colon < 0 then (arg, PluginTier.Pure)
      else PluginTier.parse(arg.substring(colon + 1)) match
        case Some(t) => (arg.substring(0, colon), t)
        case None    => (arg, PluginTier.Pure)
    val base = path.substring(path.lastIndexOf('/') + 1)
    val name = if base.endsWith(".wasm") then base.dropRight(".wasm".length) else base
    if path.isEmpty then Left(s"--plugin '$arg': empty path")
    else if !name.matches("[a-z0-9-]{1,32}") then Left(s"--plugin '$arg': plugin name '$name' must match [a-z0-9-]{1,32}")
    else Right(PluginSpec(name, path, tier))

  /**
   * Config entries in order, a CLI entry replacing the config entry of the
   * same name in place; new CLI entries follow, in flag order. A name given
   * twice on the command line: the last flag wins.
   */
  def merge(config: List[PluginSpec], cli: List[PluginSpec]): List[PluginSpec] =
    val lastCli = cli.reverse.distinctBy(_.name).reverse
    val byName = lastCli.map(s => s.name -> s).toMap
    val configNames = config.map(_.name).toSet
    config.map(c => byName.getOrElse(c.name, c)) ++ lastCli.filterNot(s => configNames.contains(s.name))

  /** A leading `~` (alone or as `~/…`) is `$HOME`; anything else unchanged. */
  def expandHome(path: String, home: Option[String]): String =
    home match
      case Some(h) if path == "~"          => h
      case Some(h) if path.startsWith("~/") => h + path.substring(1)
      case _                                => path

  /** `poll-interval-ms` as the guest returned it (an unsigned `u32`), at most [[MaxIntervalMs]]; the warning when clamped. */
  def clampInterval(name: String, raw: Long): (Long, Option[String]) =
    if raw > MaxIntervalMs then (MaxIntervalMs, Some(s"$name: poll-interval-ms $raw clamped to $MaxIntervalMs"))
    else (raw, None)

  /**
   * The load gate, before instantiation: `Left` is the `Dead`
   * reason — an import outside the tier ([[TierPolicy]]) or a refused grant
   * ([[PreopenPolicy]], over the canonical paths the shell resolved) —
   * `Right` the warnings to log. A `pure` plugin's grants are not judged:
   * it never gets them.
   */
  def admit(spec: PluginSpec, imports: Seq[String], runtimeDir: Option[String], home: Option[String]): Either[String, List[String]] =
    TierPolicy.check(spec.tier, imports) match
      case bad @ (_ :: _) => Left(s"tier ${PluginTier.name(spec.tier)} violation: ${bad.mkString(" ")}")
      case Nil if spec.tier == PluginTier.Pure => Right(Nil)
      case Nil =>
        spec.preopen.foldLeft[Either[String, Unit]](Right(())) { (acc, p) =>
          acc.flatMap(_ => PreopenPolicy.check(p, runtimeDir, home).left.map(PluginCheck.refusedLine))
        }.map(_ => Nil)
