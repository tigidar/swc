package strut.plugin

import core.panel.Policy

/**
 * Where strut finds the administrator's cap — `/etc/strut/
 * policy.json`, `$STRUT_POLICY` overriding the path for tests — and reads
 * it the same way `strut.Main.loadConfig` reads the user config: a missing
 * file is [[Policy.NoCap]] (no cap at all, never fatal); an unreadable or
 * invalid one falls back to [[Policy.Default]] (the schema's own safe
 * baseline) with a warning — unlike a missing file, a present-but-broken
 * one should not silently grant everything.
 */
object PolicyLoad:

  def path(): String = sys.env.get("STRUT_POLICY").filter(_.nonEmpty).getOrElse(Policy.DefaultPath)

  /** The file's path (for warnings and `--probe policy`), its [[Policy]], and any parse warnings. */
  def load(): (String, Policy, List[String]) =
    val p = path()
    try
      val text = new String(java.nio.file.Files.readAllBytes(java.nio.file.Paths.get(p)), "UTF-8")
      val (policy, warnings) = Policy.parse(text)
      (p, policy, warnings)
    catch
      case _: java.nio.file.NoSuchFileException => (p, Policy.NoCap, Nil)
      case e: Exception                          => (p, Policy.Default, List(s"cannot read $p: ${e.getMessage}"))
