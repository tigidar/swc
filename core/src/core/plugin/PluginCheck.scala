package core.plugin

import core.geometry.Size
import core.widget.{Colour, Draw}

/**
 * The pure half of `strut --plugin-check <path>[:tier]` — its
 * arguments, its stable exit codes and the text of its stdout lines. The
 * shell (`strut.plugin.PluginCheckRun`) reads the file, asks wasmtime and
 * prints what this object formats.
 */
object PluginCheck:

  /** Accepted and rendered. */
  val ExitOk = 0
  /** Not a component, unreadable, a missing `widget` export, or instantiation refused. */
  val ExitInvalid = 1
  /** An import outside the judged tier ([[TierPolicy]]), before instantiation. */
  val ExitTier = 2
  /** A trap or the epoch deadline in any guest call. */
  val ExitTrap = 3
  /** `init` returned `err`. */
  val ExitInitErr = 4
  /** Bad `--plugin-check` arguments (EX_USAGE; outside the stable 0–4). */
  val ExitUsage = 64

  /** `preopen`: the `--preopen` grants, in flag order; they apply to this check only. */
  final case class Args(path: String, tier: PluginTier, max: Size, renders: Int, preopen: List[Preopen] = Nil)

  val DefaultMax     = Size(256, 32)
  val DefaultRenders = 1

  /** The four functions of `strut:widget/widget@0.1.0`, in call order. */
  val WidgetFuncs = List("init", "poll-interval-ms", "handle", "render")

  /**
   * The whole command line of a check run: `--plugin-check <path>[:tier]`
   * and, in any order, `--max <W>x<H>`, `--renders <n>` and the repeatable
   * `--preopen <host>[=<guest>]`. The `:tier` suffix splits off as in
   * [[PluginCli.parse]] (only when it names a tier).
   */
  def parse(args: List[String]): Either[String, Args] =
    def go(rest: List[String], path: Option[String], max: Size, renders: Int, pre: List[Preopen]): Either[String, Args] =
      rest match
        case Nil =>
          path.toRight("--plugin-check expects a path").map { p =>
            val (file, tier) = splitTier(p)
            Args(file, tier, max, renders, pre.reverse)
          }
        case "--plugin-check" :: v :: tail if path.isEmpty => go(tail, Some(v), max, renders, pre)
        case "--plugin-check" :: _ :: _                    => Left("--plugin-check given twice")
        case "--max" :: v :: tail =>
          parseSize(v).toRight(s"--max expects <W>x<H> with W, H > 0, got '$v'").flatMap(m => go(tail, path, m, renders, pre))
        case "--renders" :: v :: tail =>
          v.toIntOption.filter(_ > 0).toRight(s"--renders expects a positive integer, got '$v'").flatMap(n => go(tail, path, max, n, pre))
        case "--preopen" :: v :: tail =>
          parsePreopen(v).toRight(s"--preopen expects <host>[=<guest>], got '$v'").flatMap(p => go(tail, path, max, renders, p :: pre))
        case ("--plugin-check" | "--max" | "--renders" | "--preopen") :: Nil => Left(s"${rest.head} expects a value")
        case other :: _ => Left(s"--plugin-check: unknown argument '$other'")
    go(args, None, DefaultMax, DefaultRenders, Nil)

  /** `<host>[=<guest>]`, split at the first `=`; no guest means `guest == host`. Policy is [[PreopenPolicy]]'s, not this. */
  def parsePreopen(v: String): Option[Preopen] =
    v.indexOf('=') match
      case -1 => Option.when(v.nonEmpty)(Preopen(v, v))
      case i  =>
        val (h, g) = (v.substring(0, i), v.substring(i + 1))
        Option.when(h.nonEmpty && g.nonEmpty)(Preopen(h, g))

  /** A grant the policy refused (exit [[ExitTier]], before any guest code). */
  def refusedLine(reason: String): String = s"preopen refused: $reason"

  private def splitTier(arg: String): (String, PluginTier) =
    val colon = arg.lastIndexOf(':')
    if colon < 0 then (arg, PluginTier.Pure)
    else PluginTier.parse(arg.substring(colon + 1)).fold((arg, PluginTier.Pure))(t => (arg.substring(0, colon), t))

  private def parseSize(s: String): Option[Size] =
    s.split('x') match
      case Array(w, h) =>
        for
          wi <- w.toIntOption if wi > 0
          hi <- h.toIntOption if hi > 0
        yield Size(wi, hi)
      case _ => None

  /** The plugin name for `host.log` lines: the basename without `.wasm` when it is a valid name, else `plugin`. */
  def pluginName(path: String): String =
    val base = path.substring(path.lastIndexOf('/') + 1)
    val name = if base.endsWith(".wasm") then base.dropRight(".wasm".length) else base
    if name.matches("[a-z0-9-]{1,32}") then name else "plugin"

  /** `<label>: <item>` per item, `<label>: none` when there are none. */
  def listLines(label: String, items: Seq[String]): List[String] =
    if items.isEmpty then List(s"$label: none") else items.toList.map(i => s"$label: $i")

  def tierLine(t: PluginTier, violations: List[String]): String =
    if violations.isEmpty then s"tier: ${PluginTier.name(t)} ok"
    else s"tier: ${PluginTier.name(t)} VIOLATION ${violations.mkString(" ")}"

  /** A failed guest call: the text after `<call>: ` and the exit code. */
  def failure(ev: PluginEvent): (String, Int) = ev match
    case PluginEvent.Deadline                                   => ("deadline exceeded", ExitTrap)
    case PluginEvent.Trapped(msg)                               => (s"trap $msg", ExitTrap)
    case PluginEvent.InitErr(msg) if msg.startsWith(InitFailed) => (s"err ${msg.drop(InitFailed.length)}", ExitInitErr)
    case PluginEvent.InitErr(msg)                               => (s"err $msg", ExitInvalid)
    case PluginEvent.DecodeErr(msg)                             => (s"err $msg", ExitInvalid)
    case PluginEvent.Rendered | PluginEvent.RetryDue            => ("ok", ExitOk)

  /** `strut.plugin.Guest`'s prefix for an `init` that returned `err(msg)`. */
  private val InitFailed = "init failed: "

  def renderLines(d: FrameDecoder.Decoded): List[String] =
    s"render: ${d.size.w}x${d.size.h}, ${d.draws.length} draws" :: d.draws.toList.map(drawLine)

  def drawLine(d: Draw): String = d match
    case Draw.Rect(x, y, w, h, c)     => s"  rect $x,$y ${w}x$h ${slotOf(c)}"
    case Draw.Text(x, y, s, style)    => s"  text $x,$y ${quote(s)} ${slotOf(style.fg)}"
    case Draw.Glyphs(x, y, cs, style) => s"  glyphs $x,$y ${cs.mkString(",")} ${slotOf(style.fg)}"

  /** The theme slot a decoded colour came from ([[SlotTheme.Default]] is injective); `?` otherwise. */
  def slotOf(c: Colour): String =
    Slot.values.find(s => SlotTheme.Default(s) == c).fold("?")(Slot.name)

  /** Double-quoted, with `"`, `\` and control characters escaped so a draw stays one line. */
  def quote(s: String): String =
    val b = new StringBuilder("\"")
    s.foreach {
      case '"'            => b ++= "\\\""
      case '\\'           => b ++= "\\\\"
      case '\n'           => b ++= "\\n"
      case c if c < ' '   => b ++= f"\\u${c.toInt}%04x"
      case c              => b += c
    }
    b += '"'
    b.result()

  def warningLines(ws: List[String]): List[String] = listLines("warnings", ws)

  /** `/proc/self/statm`'s resident field × `pageSize`, in KiB. */
  def rssKiB(statm: String, pageSize: Long): Option[Long] =
    statm.trim.split("\\s+").lift(1).flatMap(_.toLongOption).map(_ * pageSize / 1024L)
