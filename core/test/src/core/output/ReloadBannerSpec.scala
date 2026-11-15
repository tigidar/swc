package core.output

import munit.FunSuite
import core.widget.Draw
import swc.ipc.{Err, Ok}

/** `Super+Ctrl+R`'s outcome as the banner's text and colour. */
class ReloadBannerSpec extends FunSuite:

  private val W = 800

  private def line(reply: swc.ipc.IpcResponse, w: Int = W): String =
    ReloadBanner.draws(reply, w).collectFirst { case t: Draw.Text => t.s }.getOrElse(fail("no text run"))

  test("Ok: the ok text on the ok background") {
    assertEquals(ReloadBanner.text(Ok), "reload-config: ok")
    assertEquals(ReloadBanner.background(Ok), ReloadBanner.OkBackground)
    assertEquals(line(Ok), "reload-config: ok")
  }

  test("a rejected file: the reply's message on the error background") {
    val reply = ConfigReload.reply(Left(("/o.json", List("config: idle.timeoutSecond is not a known config key; ignored"))))
    val text  = "reload-config: /o.json: config: idle.timeoutSecond is not a known config key; ignored; running configuration kept"
    assertEquals(ReloadBanner.text(reply), text)
    assertEquals(ReloadBanner.background(reply), ReloadBanner.ErrorBackground)
    assertEquals(line(reply, 1200), text)
  }

  test("applied; not applied: an error, not an ok") {
    val reply = ConfigReload.reply(Right(("/o.json", List("cursor theme 'x'"))))
    assertEquals(ReloadBanner.text(reply), "reload-config: /o.json: applied; not applied: cursor theme 'x'")
    assertEquals(ReloadBanner.background(reply), ReloadBanner.ErrorBackground)
  }

  test("a message wider than the banner is cut to whole cells inside the padding") {
    val text = line(Err("x" * 500))
    val font = ReloadBanner.Font
    assertEquals(text.length, (W - 2 * font.w) / font.w)
    assert(text.startsWith("reload-config: xxx"), text)
    assert(font.w + text.length * font.w <= W - font.w)
  }

  test("a control character: a line break is a space, the rest drop, one line") {
    assertEquals(ReloadBanner.text(Err("a\nb\rc\u0007d\u001b[31me\u009bf\u007fg")), "reload-config: a b cd[31mefg")
    assert(!line(Err("a\nb")).exists(_ < ' '))
  }

  test("a code the font lacks leaves a blank cell") {
    assertEquals(line(Err("a→b")), "reload-config: a b")
  }

  test("the background fills the banner, opaque, and the two colours differ") {
    val w = ReloadBanner.width(1920)
    assertEquals(ReloadBanner.draws(Ok, w).head, Draw.Rect(0, 0, w, ReloadBanner.Height, ReloadBanner.OkBackground))
    // `checks/live-tunables-test.nix` and `checks/focus-cue-test.nix` count these two.
    assertEquals(ReloadBanner.OkBackground.value, 0xFF1B5E20)
    assertEquals(ReloadBanner.ErrorBackground.value, 0xFF8B1A1A)
  }

  test("the width follows the output up to its cap") {
    assertEquals(ReloadBanner.width(1000), 800)
    assertEquals(ReloadBanner.width(3840), 1200)
  }
