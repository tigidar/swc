package core.plugin

import munit.ScalaCheckSuite
import org.scalacheck.Prop.*
import org.scalacheck.Gen

import core.geometry.Size
import core.widget.{Draw, Style}

class PluginCheckSpec extends ScalaCheckSuite:

  import PluginCheck.*

  test("defaults: pure tier, 256x32, one render"):
    assertEquals(parse(List("--plugin-check", "/w/clock.wasm")), Right(Args("/w/clock.wasm", PluginTier.Pure, Size(256, 32), 1)))

  test("a :tier suffix is the judged tier; a ':' that names no tier stays in the path"):
    assertEquals(parse(List("--plugin-check", "/w/clock.wasm:net")).map(a => (a.path, a.tier)), Right(("/w/clock.wasm", PluginTier.Net)))
    assertEquals(parse(List("--plugin-check", "/a:b/c.wasm")).map(a => (a.path, a.tier)), Right(("/a:b/c.wasm", PluginTier.Pure)))

  test("--max and --renders in any order"):
    assertEquals(
      parse(List("--renders", "5", "--plugin-check", "x.wasm:readonly", "--max", "100x20")),
      Right(Args("x.wasm", PluginTier.Readonly, Size(100, 20), 5)))

  test("bad arguments are Left"):
    List(
      Nil,
      List("--plugin-check"),
      List("--plugin-check", "a", "--plugin-check", "b"),
      List("--plugin-check", "a", "--max", "0x10"),
      List("--plugin-check", "a", "--max", "10"),
      List("--plugin-check", "a", "--max", "axb"),
      List("--plugin-check", "a", "--renders", "0"),
      List("--plugin-check", "a", "--renders"),
      List("--plugin-check", "a", "--log-plugins")
    ).foreach(a => assert(parse(a).isLeft, a.toString))

  test("plugin name: basename without .wasm, or 'plugin' when that is no valid name"):
    assertEquals(pluginName("/t/clock.wasm"), "clock")
    assertEquals(pluginName("/t/needs-cli.wasm"), "needs-cli")
    assertEquals(pluginName("/t/main.wasm"), "main")
    assertEquals(pluginName("/t/My Widget.wasm"), "plugin")

  test("list lines: one per item, 'none' when empty"):
    assertEquals(listLines("imports", Nil), List("imports: none"))
    assertEquals(listLines("imports", List("a", "b")), List("imports: a", "imports: b"))

  test("tier line"):
    assertEquals(tierLine(PluginTier.Pure, Nil), "tier: pure ok")
    assertEquals(tierLine(PluginTier.Readonly, List("wasi:sockets/tcp@0.2.0", "x")), "tier: readonly VIOLATION wasi:sockets/tcp@0.2.0 x")

  test("exit codes: deadline and trap 3, init err 4, other init failures 1"):
    assertEquals(failure(PluginEvent.Deadline), ("deadline exceeded", ExitTrap))
    assertEquals(failure(PluginEvent.Trapped("wasm trap: unreachable")), ("trap wasm trap: unreachable", ExitTrap))
    assertEquals(failure(PluginEvent.InitErr("init failed: no sensor")), ("err no sensor", ExitInitErr))
    assertEquals(failure(PluginEvent.InitErr("instantiate: missing import wasi:x")), ("err instantiate: missing import wasi:x", ExitInvalid))
    assertEquals(failure(PluginEvent.DecodeErr("handle returned U32(1), expected bool"))._2, ExitInvalid)

  test("the exit codes are the five stable ones plus usage"):
    assertEquals(List(ExitOk, ExitInvalid, ExitTier, ExitTrap, ExitInitErr, ExitUsage), List(0, 1, 2, 3, 4, 64))

  test("render lines name the slot each decoded colour came from"):
    val d = FrameDecoder.Decoded(
      Size(40, 32),
      Vector(Draw.Rect(0, 0, 40, 32, SlotTheme.Default(Slot.Bg)), Draw.Text(8, 0, "tick 1", Style(SlotTheme.Default(Slot.Fg)))),
      Nil)
    assertEquals(renderLines(d), List("render: 40x32, 2 draws", "  rect 0,0 40x32 bg", "  text 8,0 \"tick 1\" fg"))
    assertEquals(warningLines(Nil), List("warnings: none"))

  test("every slot round-trips through its colour"):
    Slot.values.foreach(s => assertEquals(slotOf(SlotTheme.Default(s)), Slot.name(s)))

  test("quote escapes what would break the line"):
    assertEquals(quote("a\"b\\c\nd\u0001"), "\"a\\\"b\\\\c\\nd\\u0001\"")

  property("quote never emits a raw newline or control character"):
    forAll(Gen.listOf(Gen.choose(0.toChar, 0x7f.toChar)).map(_.mkString)) { s =>
      assert(quote(s).forall(_ >= ' '))
    }

  test("rss from /proc/self/statm"):
    assertEquals(rssKiB("12345 678 90 1 0 2 0\n", 4096), Some(678L * 4))
    assertEquals(rssKiB("", 4096), None)
    assertEquals(rssKiB("1 x", 4096), None)

  test("--preopen is repeatable, in flag order, guest defaulting to host"):
    assertEquals(
      parse(List("--plugin-check", "t.wasm:readonly", "--preopen", "/tmp/t=/sys/class/thermal", "--preopen", "/sys")).map(_.preopen),
      Right(List(Preopen("/tmp/t", "/sys/class/thermal"), Preopen("/sys", "/sys"))))
    assertEquals(parse(List("--plugin-check", "t.wasm")).map(_.preopen), Right(Nil))

  test("--preopen rejects an empty host or guest and a missing value"):
    assert(parse(List("--plugin-check", "t.wasm", "--preopen", "=/g")).isLeft)
    assert(parse(List("--plugin-check", "t.wasm", "--preopen", "/h=")).isLeft)
    assert(parse(List("--plugin-check", "t.wasm", "--preopen")).isLeft)

  test("refused line"):
    assertEquals(refusedLine("/run/user/1: is $XDG_RUNTIME_DIR"), "preopen refused: /run/user/1: is $XDG_RUNTIME_DIR")
