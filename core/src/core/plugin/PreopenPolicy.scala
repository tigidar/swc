package core.plugin

/**
 * Which directory grants a `readonly`/`net` plugin may have
 * (design [[projects.internal.strut.designs.wasm-plugin-host]] §2,
 * constraint "no `$XDG_RUNTIME_DIR`"; the runtime dir holds `swc.sock`,
 * whose `spawn` is the line — [[projects.internal.compositor.designs.ipc-authorization]]).
 *
 * Pure, over **canonical** host paths: the shell resolves `realpath(3)`
 * first, so a symlink into a denied directory is judged where it lands. A
 * refused grant makes the plugin `Dead`; it is never silently dropped.
 */
object PreopenPolicy:

  /** The `fs_mutable` argument of every `wasi_config_preopen_dir`: read-only, always. */
  val FsMutable: Boolean = false

  /**
   * The grant a `readonly`/`net` plugin's config gets when it
   * has no `preopen` key — the measured-safe set (design §6): the whole of
   * `/sys` (no `/sys/class/<c>` sub-directory works: its entries are
   * relative symlinks out of a narrower preopen) plus the three `/proc`
   * sub-directories that carry no per-process data. `/proc/net` and
   * `/proc/bus/input` stay opt-in (not defaulted: `/proc/net` is strut's
   * own network-namespace connection table too).
   */
  val ReadonlyDefault: List[Preopen] =
    List("/sys", "/proc/pressure", "/proc/asound", "/proc/sys/kernel").map(p => Preopen(p, p))

  /** `preopen <host> -> <guest> ro` — the grant as `--plugin-check` prints it; the perms come from [[FsMutable]]. */
  def grantLine(p: Preopen): String =
    s"preopen ${p.host} -> ${p.guest} ${if FsMutable then "rw" else "ro"}"

  /**
   * `Left(reason)` for a grant strut refuses: a relative host or guest
   * path, `/`, `/dev`, `/etc`, `/run` (and so `/run/user`), `$XDG_RUNTIME_DIR`
   * and any ancestor of it, `$HOME` and any ancestor or descendant of it,
   * and `/proc` with its per-process subtrees (`<pid>`, `self`,
   * `thread-self`: their `environ` is readable through the preopen —
   * measured 2026-10-20).
   */
  def check(p: Preopen, runtimeDir: Option[String], home: Option[String]): Either[String, Unit] =
    val host = normalize(p.host)
    if !p.host.startsWith("/") then Left(s"${p.host}: not an absolute path")
    else if !p.guest.startsWith("/") then Left(s"guest ${p.guest}: not an absolute path")
    else if host == "/" then Left("/: the whole filesystem")
    else
      runtimeDir.filter(_.startsWith("/")).map(normalize) match
        case Some(rt) if host == rt      => Left(s"$host: is $$XDG_RUNTIME_DIR")
        case Some(rt) if under(host, rt) => Left(s"$host: is under $$XDG_RUNTIME_DIR ($rt)")
        case Some(rt) if under(rt, host) => Left(s"$host: contains $$XDG_RUNTIME_DIR ($rt)")
        case _ =>
          home.filter(_.startsWith("/")).map(normalize) match
            case Some(h) if host == h      => Left(s"$host: is $$HOME")
            case Some(h) if under(host, h) => Left(s"$host: is under $$HOME ($h)")
            case Some(h) if under(h, host) => Left(s"$host: contains $$HOME ($h)")
            case _ if procDenied(host)      => Left(s"$host: exposes /proc/<pid>/environ")
            case _ =>
              DenyRoots.find(r => host == r || under(host, r)) match
                case Some(r) if host == r => Left(s"$host: is a denied path")
                case Some(r)              => Left(s"$host: is under $r (denied)")
                case None                 => Right(())

  /** Literal denied roots (and everything under them): not `/proc` (its own rule allows named sub-directories). */
  private val DenyRoots = List("/dev", "/etc", "/run")

  /** `child` is strictly below `parent`, by path components (`/run/user/10` is not above `/run/user/1000`). */
  def under(child: String, parent: String): Boolean =
    if parent == "/" then child != "/" && child.startsWith("/")
    else child.startsWith(parent + "/")

  /** Repeated and trailing `/` removed; `/` stays `/`. */
  def normalize(path: String): String =
    val s = path.replaceAll("/+", "/")
    if s.length > 1 && s.endsWith("/") then s.dropRight(1) else s

  private val ProcSubtree = "^/proc/(self|thread-self|[0-9]+)(/.*)?$".r

  private def procDenied(host: String): Boolean =
    host == "/proc" || ProcSubtree.matches(host)
