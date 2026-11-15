package core.widget

import munit.ScalaCheckSuite
import org.scalacheck.Prop.*
import org.scalacheck.Gen
import core.input.{KeySym, LauncherInput}

class WidgetInputSpec extends ScalaCheckSuite:

  test("fromKeySym: the launcher keys plus cursor movement") {
    def k(sym: Int) = WidgetInput.fromKeySym(KeySym(sym), 0)
    assertEquals(k(0xff0d), Some(WidgetInput.Submit))
    assertEquals(k(0xff1b), Some(WidgetInput.Cancel))
    assertEquals(k(0xff08), Some(WidgetInput.Backspace))
    assertEquals(k(0xffff), Some(WidgetInput.Delete))
    assertEquals(k(0xff52), Some(WidgetInput.Up))
    assertEquals(k(0xff54), Some(WidgetInput.Down))
    assertEquals(k(0xff51), Some(WidgetInput.Left))
    assertEquals(k(0xff53), Some(WidgetInput.Right))
    assertEquals(k(0xff50), Some(WidgetInput.Home))
    assertEquals(k(0xff57), Some(WidgetInput.End))
    assertEquals(k(0xffe1), None) // Shift_L: no code point
    assertEquals(WidgetInput.fromKeySym(KeySym(0x61), 0x61), Some(WidgetInput.Character('a')))
  }

  test("LauncherInput is WidgetInput") {
    assertEquals(LauncherInput.fromKeySym(KeySym(0xff0d), 0), Some(WidgetInput.Submit))
  }

  test("TextField edits at the cursor") {
    val f = TextField.atEnd("ac").handle(WidgetInput.Left).handle(WidgetInput.Character('b'))
    assertEquals(f, TextField("abc", 2))
    assertEquals(f.handle(WidgetInput.Backspace), TextField("ac", 1))
    assertEquals(f.handle(WidgetInput.Home).handle(WidgetInput.Backspace), TextField("abc", 0))
    assertEquals(f.handle(WidgetInput.End), TextField("abc", 3))
    assertEquals(f.handle(WidgetInput.Submit), f)
    assertEquals(f.handle(WidgetInput.Delete), f) // The launcher ignores it
  }

  test("TextField at the end is the old String + ch / dropRight(1) editing") {
    assertEquals(TextField.atEnd("fo").handle(WidgetInput.Character('o')).buffer, "foo")
    assertEquals(TextField.atEnd("foo").handle(WidgetInput.Backspace).buffer, "fo")
    assertEquals(TextField.atEnd("").handle(WidgetInput.Backspace).buffer, "")
  }

  private val input: Gen[WidgetInput] = Gen.oneOf(
    Gen.alphaNumChar.map(WidgetInput.Character(_)),
    Gen.oneOf(WidgetInput.Backspace, WidgetInput.Left, WidgetInput.Right, WidgetInput.Home,
      WidgetInput.End, WidgetInput.Submit, WidgetInput.Up))

  property("TextField cursor stays within the buffer for any input sequence") {
    forAll(Gen.listOf(input)) { ins =>
      ins.scanLeft(TextField.empty)(_.handle(_)).forall(f => f.cursor >= 0 && f.cursor <= f.buffer.length)
    }
  }
