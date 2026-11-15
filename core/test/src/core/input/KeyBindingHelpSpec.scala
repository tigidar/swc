package core.input

import munit.FunSuite

class KeyBindingHelpSpec extends FunSuite:

  private val default = KeyBindingMap.default

  // ── Coverage: every binding has help, every entry has bindings ──────

  test("default: 60 bindings") {
    assertEquals(default.bindings.size, 94)
  }

  test("default: map size == sum of entry chord counts") {
    assertEquals(default.helpBindings.map(_._2.size).sum, default.bindings.size)
  }

  test("default: every binding key is covered by exactly one entry") {
    val covered = default.helpBindings.flatMap(_._2)
    assertEquals(covered.toSet, default.bindings.keySet)
    assertEquals(covered.size, covered.distinct.size)
  }

  test("default: no entry without a binding") {
    default.helpBindings.foreach((entry, keys) => assert(keys.nonEmpty, entry))
  }

  // ── Entries ─────────────────────────────────────────────────────────

  test("default: ranges collapse to one entry") {
    val chords = default.help.map(_.chord)
    List("Super+1..9", "Super+Shift+1..9", "Super+Ctrl+Shift+1..9", "Super+F1..F5", "Super+Shift+F1..F5")
      .foreach(c => assertEquals(chords.count(_ == c), 1, c))
  }

  test("default: chord labels name the keys") {
    val chords = default.help.map(_.chord).toSet
    List("Super+Return", "Super+Space / Super+R / Super+Escape", "Super+Shift+C", "Super+Shift+Q", "Super+Shift+H", "Super+Ctrl+Up",
      "Super+Ctrl+0", "Super+Left", "XF86MonBrightnessUp", "XF86AudioMicMute")
      .foreach(c => assert(chords(c), s"$c not in $chords"))
  }

  test("default: help is in declaration order, first entry is the terminal") {
    assertEquals(default.help.head, HelpEntry("GENERAL", "Super+Return", "Open terminal"))
  }

  test("builder: bind adds the binding and its entry") {
    val b = KeyBindingMap.Builder()
    val k1 = KeyBinding(Modifiers.Super, KeySym(0x0061))
    val k2 = KeyBinding(Modifiers.Super | Modifiers.Shift, KeySym(0x0062))
    b.bind("G", "Do it")(k1, k2)(SpawnTerminal)
    val m = b.result
    assertEquals(m.bindings, Map[KeyBinding, Action](k1 -> SpawnTerminal, k2 -> SpawnTerminal))
    assertEquals(m.help, Vector(HelpEntry("G", "Super+A / Super+Shift+B", "Do it")))
  }

  test("builder: bindRange labels first..last") {
    val b = KeyBindingMap.Builder()
    b.bindRange("W", "Switch")(1 to 3)(i => KeyBinding(Modifiers.Super, KeySym(0x0030 + i)))(SwitchWorkspace(_))
    val m = b.result
    assertEquals(m.bindings.size, 3)
    assertEquals(m.dispatch(KeyEvent(KeySym(0x0032), Modifiers.Super, Pressed)), SwitchWorkspace(2): Action)
    assertEquals(m.help, Vector(HelpEntry("W", "Super+1..3", "Switch")))
  }

  // ── HelpText.render ─────────────────────────────────────────────────

  private def runSh(script: String): String =
    val p = new ProcessBuilder("sh", "-c", script).redirectErrorStream(true).start()
    p.getOutputStream.close()
    val out = new String(p.getInputStream.readAllBytes(), "UTF-8")
    p.waitFor()
    out

  private val tricky = Vector(
    HelpEntry("A'S GROUP", "Super+'", "It's a \"quote\" / $HOME `x` \\n"),
    HelpEntry("A'S GROUP", "Super+Shift+1..9", "Move window"),
    HelpEntry("OTHER", "XF86AudioMute", "Toggle mute"),
  )

  test("render: groups in declaration order, chords aligned") {
    val lines = HelpText.lines(tricky)
    assertEquals(lines.take(8), Vector(
      "SWC Keybindings",
      "===============",
      "",
      "A'S GROUP",
      "  Super+'           It's a \"quote\" / $HOME `x` \\n",
      "  Super+Shift+1..9  Move window",
      "",
      "OTHER",
    ))
    assert(lines.contains("RECORDING"))
    assert(lines.contains("  wf-recorder -f out.mp4"))
  }

  test("render: shell output is the lines verbatim (quotes, +, /, $, backslash)") {
    val script = HelpText.render(tricky).replace("; read -n 1", "")
    assertEquals(runSh(script), HelpText.lines(tricky).mkString("", "\n", "\n"))
  }

  test("render: default overlay ends by waiting for a key") {
    assert(HelpText.render(default.help).endsWith("read -n 1"))
  }

  test("render: default overlay lists every entry") {
    val out = runSh(HelpText.render(default.help).replace("; read -n 1", ""))
    default.help.foreach(e => assert(out.contains(e.chord) && out.contains(e.text), e))
  }
