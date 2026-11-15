package core.chat

import munit.FunSuite
import core.widget.{Draw, Style}

class ChatLayoutSpec extends FunSuite:

  test("render is exactly Rows rows, bottom-anchored, prompt last") {
    val st = ChatState(open = true, input = "hi",
      transcript = Vector(ChatLine(ChatRole.User, "q"), ChatLine(ChatRole.Agent, "echo: q")))
    val rows = ChatLayout.render(st)
    assertEquals(rows.length, ChatLayout.Rows)
    assertEquals(rows.last, ChatLine(ChatRole.User, "> hi"))
    assertEquals(rows.init.takeRight(2), st.transcript)
    assert(rows.take(ChatLayout.Rows - 3).forall(_.text.isEmpty))
  }

  test("render wraps long transcript lines and keeps the prompt tail") {
    val st = ChatState(input = "y" * 100, transcript = Vector(ChatLine(ChatRole.Agent, "z" * 100)))
    val rows = ChatLayout.render(st)
    assertEquals(rows.init.takeRight(2).map(_.text), Vector("z" * 80, "z" * 20))
    assertEquals(rows.last.text, "y" * 80)
  }

  test("render keeps Latin-1 and rasters what the font lacks as ? (one Latin-1 font for both shells)") {
    val rows = ChatLayout.render(ChatState(input = "é\t€"))
    assertEquals(rows.last.text, "> é??")
  }

  test("agent text drops control characters below 0x20 except \\n before rastering") {
    assertEquals(ChatLayout.sanitize("a\u001b[31mred\u0007\tb\nc\r"), "a[31mredb\nc")
    val st = ChatState(transcript = Vector(ChatLine(ChatRole.Agent, "\u001b[2Jhi\nthere\u0000")))
    val rows = ChatLayout.render(st)
    assertEquals(rows.init.takeRight(2), Vector(ChatLine(ChatRole.Agent, "[2Jhi"), ChatLine(ChatRole.Agent, "there")))
    assert(rows.forall(_.text.forall(c => c >= ' ')), rows)
  }

  test("draws: one background rect, then Rows text runs a cell row apart, coloured by role") {
    val st = ChatState(input = "hi", transcript = Vector(ChatLine(ChatRole.Agent, "a")))
    val ds = ChatLayout.draws(st)
    assertEquals(ds.head, Draw.Rect(0, 0, ChatLayout.Width, ChatLayout.Height, ds.head.asInstanceOf[Draw.Rect].colour))
    assertEquals(ds.length, 1 + ChatLayout.Rows)
    assertEquals(ds.last, Draw.Text(0, (ChatLayout.Rows - 1) * 32, "> hi", Style(ChatLayout.colour(ChatRole.User))))
    assertEquals(ds(ChatLayout.Rows - 1), Draw.Text(0, (ChatLayout.Rows - 2) * 32, "a", Style(ChatLayout.colour(ChatRole.Agent))))
  }
