package core.panel

import java.io.File
import scala.io.Source

/**
 * "Output is data only": greps the repo's main sources for
 * every place a rendered format or a field map can flow, and pins each to
 * the one sink allowed — `Draw.Text`, through `WidgetConfig.slot`'s
 * `Clock.widget`. The repo root comes from `SWC_REPO_ROOT` (`build.mill`
 * `forkEnv`) or, failing that, the working directory.
 */
class FormatSinkSpec extends munit.FunSuite:

  private val root: File =
    sys.env.get("SWC_REPO_ROOT").map(File(_)).getOrElse(File("."))

  private val mainDirs = List("core/src", "core/src-native", "strut/src", "compositor/src", "swcmsg/src")

  private def scalaFiles(d: File): List[File] =
    Option(d.listFiles).toList.flatten.flatMap { f =>
      if f.isDirectory then scalaFiles(f) else if f.getName.endsWith(".scala") then List(f) else Nil
    }

  /** `(repo-relative path, line)` for every non-comment source line. */
  private lazy val lines: List[(String, String)] =
    val files = mainDirs.map(File(root, _)).filter(_.isDirectory).flatMap(scalaFiles)
    assert(files.exists(_.getPath.endsWith("core/panel/WidgetConfig.scala")), s"sources not found under ${root.getAbsolutePath}")
    files.flatMap { f =>
      val src = Source.fromFile(f, "UTF-8")
      try
        val rel = root.toPath.relativize(f.toPath).toString
        src.getLines().toList.filterNot(l => l.trim.startsWith("*") || l.trim.startsWith("/**") || l.trim.startsWith("//")).map(rel -> _)
      finally src.close()
    }

  private def sites(token: String): List[(String, String)] = lines.filter(_._2.contains(token))

  private val WidgetConfigFile = "core/src/core/panel/WidgetConfig.scala"

  test("Format.render is called only from WidgetConfig.liveText"):
    // A word boundary: `clockFormat.render(` is `ClockFormat`'s own strftime-like renderer, not this one.
    val calls = lines.filter((_, l) => """\bFormat\.render\(""".r.findFirstIn(l).isDefined)
    assertEquals(calls.map(_._1).distinct, List(WidgetConfigFile), calls)
    assertEquals(calls.size, 1, calls)

  test("liveText's result is consumed only by WidgetConfig.slot"):
    val calls = sites("liveText(").filterNot(_._2.contains("def liveText("))
    assertEquals(calls.map(_._1), List(WidgetConfigFile), calls)
    assert(calls.head._2.contains("val text = liveText(e, state)"), calls)

  test("field maps flow only into PanelState.fields"):
    val producers = lines.filter((_, l) => """\b(cpu0|mem0|cpuNow|memNow)\.fields\b""".r.findFirstIn(l).isDefined)
    assert(producers.nonEmpty)
    assert(producers.forall((p, l) => p == "strut/src/strut/Main.scala" && l.trim.startsWith("fields = Map(")), producers)
    val consumers = sites("state.fields")
    assertEquals(consumers.map(_._1).distinct, List(WidgetConfigFile), consumers)

  test("the rendering path names no process, shell, C format, file, JSON or log sink"):
    val src  = Source.fromFile(File(root, WidgetConfigFile), "UTF-8")
    val text = try src.mkString finally src.close()
    val from = text.indexOf("def liveText(")
    val to   = text.indexOf("def slots(", from)
    assert(from > 0 && to > from)
    val body = text.substring(from, to)
    val forbidden = List("Process", "Runtime", "exec", "printf", "fprintf", "sprintf", "String.format", ".format(",
      "File", "Path", "Json", "stdout", "stderr", "println", "log")
    forbidden.foreach(t => assert(!body.contains(t), s"'$t' in WidgetConfig.liveText/slot"))
    assert(body.contains("Clock.widget(sensorText(text))"), "slot no longer hands the text to Clock.widget")
