package core.panel

import munit.FunSuite
import core.geometry.{Rect, Size}
import core.plugin.{Slot as PluginSlot, SlotTheme}
import core.widget.{Colour, Draw, Style}

class PanelPluginSpec extends FunSuite:

  private val buf   = Size(1920, 32)
  private val frame = PluginView("clock", Size(112, 32), Vector(
    Draw.Rect(0, 0, 112, 32, SlotTheme.Default(PluginSlot.Bg)),
    Draw.Text(8, 0, "tick 1", Style(SlotTheme.Default(PluginSlot.Fg)))
  ))
  private val state = PanelState("12:00", plugins = Vector(frame))

  test("an end-aligned plugin sits just before the clock, one cell of gap after its frame"):
    val clock = PanelView.rectOf(PanelView.targets(Edge.Top, buf, state), PanelTarget.Clock).get
    val r = PanelView.pluginRect(Edge.Top, buf, state, "clock").get
    assertEquals(r, Rect(clock.x - 112 - 16, 0, 112 + 16, 32))

  test("the plugin's draws are translated into its slot and appear in the panel's draw list"):
    val r = PanelView.pluginRect(Edge.Top, buf, state, "clock").get
    val ds = PanelView.draws(Edge.Top, buf, state)
    assert(ds.contains(Draw.Text(r.x + 8, 0, "tick 1", Style(SlotTheme.Default(PluginSlot.Fg)))), ds)

  test("a plugin slot is no click target"):
    assertEquals(PanelView.targets(Edge.Top, buf, state).map(_._1), PanelView.targets(Edge.Top, buf, state.copy(plugins = Vector.empty)).map(_._1))

  test("a start-aligned plugin follows the gear"):
    val s = state.copy(plugins = Vector(frame.copy(align = Align.Start)))
    val gear = PanelView.rectOf(PanelView.targets(Edge.Top, buf, s), PanelTarget.Gear).get
    assertEquals(PanelView.pluginRect(Edge.Top, buf, s, "clock").map(_.x), Some(gear.x + gear.w))

  test("a zero-width frame takes no room; an absent plugin has no rect"):
    val s = state.copy(plugins = Vector(PluginView("clock", Size(0, 0), Vector.empty)))
    assertEquals(PanelView.pluginRect(Edge.Top, buf, s, "clock").map(_.w), Some(0))
    assertEquals(PanelView.pluginRect(Edge.Top, buf, state, "moon"), None)

  test("the placeholder is !<name> in the theme's error slot"):
    val p = PluginView.placeholder("spin")
    assertEquals(p.draws, Vector(Draw.Text(0, 0, "!spin", Style(SlotTheme.Default(PluginSlot.Error)))))
    assertEquals(p.size, Size(5 * 16, 32))
