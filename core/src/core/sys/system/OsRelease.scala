package core.sys.system

/**
 * `/etc/os-release` (fallback `/usr/lib/os-release`),
 * `os-release(5)`: `KEY=value` lines, values optionally double- or
 * single-quoted, comments and blank lines skipped. A malformed line (bad
 * key, unterminated quote, unknown escape) is dropped, never faulted (R1).
 */
object OsRelease:

  /** Every well-formed `KEY=value` line; later duplicates of the same key win. */
  def parse(text: String): Map[String, String] =
    text.linesIterator.foldLeft(Map.empty[String, String])((acc, line) => parseLine(line).fold(acc)(acc + _))

  /** `PRETTY_NAME`, else `NAME` (with `VERSION` appended when present), else `None`. */
  def prettyName(m: Map[String, String]): Option[String] =
    m.get("PRETTY_NAME").orElse(m.get("NAME").map(n => m.get("VERSION").fold(n)(v => s"$n $v")))

  private def parseLine(raw: String): Option[(String, String)] =
    val line = raw.trim
    if line.isEmpty || line.startsWith("#") then None
    else
      val eq = line.indexOf('=')
      if eq <= 0 then None
      else
        val key = line.substring(0, eq)
        if !isValidKey(key) then None
        else unquote(line.substring(eq + 1)).map(key -> _)

  private def isValidKey(k: String): Boolean =
    k.nonEmpty && !k.head.isDigit && k.forall(c => c.isLetterOrDigit || c == '_')

  private def unquote(v: String): Option[String] =
    if v.length >= 2 && v.head == '"' && v.last == '"' then unescapeDouble(v.substring(1, v.length - 1))
    else if v.length >= 2 && v.head == '\'' && v.last == '\'' then Some(v.substring(1, v.length - 1))
    else if v.contains('"') || v.contains('\'') then None
    else Some(v)

  /** Only `\\ \$ \" \`` are defined escapes inside a double-quoted value; any other backslash sequence is malformed. */
  private def unescapeDouble(s: String): Option[String] =
    val sb = new StringBuilder(s.length)
    var i  = 0
    var ok = true
    while ok && i < s.length do
      val c = s(i)
      if c != '\\' then
        sb += c
        i += 1
      else if i + 1 >= s.length then ok = false
      else
        s(i + 1) match
          case e @ ('\\' | '$' | '"' | '`') => sb += e; i += 2
          case _                            => ok = false
    if ok then Some(sb.toString) else None
