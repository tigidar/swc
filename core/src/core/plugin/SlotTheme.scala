package core.plugin

import core.widget.Colour

/**
 * Theme slots a plugin names instead of a colour (design Decision Record,
 * 2026-10-20, [[projects.internal.strut.designs.wasm-plugin-host]] §1): the
 * WIT `enum slot { fg, dim, accent, warn, error, bg }` mirrored here.
 */
enum Slot:
  case Fg, Dim, Accent, Warn, Error, Bg

object Slot:
  /** WIT enum-case spelling; one list, shared both ways. */
  private val names =
    Map(Fg -> "fg", Dim -> "dim", Accent -> "accent", Warn -> "warn", Error -> "error", Bg -> "bg")

  def parse(s: String): Option[Slot] = names.find(_._2 == s).map(_._1)

  def name(s: Slot): String = names(s)

/**
 * The host's one palette, so no plugin can imitate compositor chrome. Values
 * match the Catppuccin Mocha tones already used by [[core.panel.Clock]],
 * [[core.panel.PanelView]] and [[core.panel.Workspaces]] (fg/accent/dim/bg),
 * extended with the Mocha red for `error` and Mocha yellow for `warn`.
 */
object SlotTheme:
  val Default: Slot => Colour =
    case Slot.Fg     => Colour.argb(0xffcdd6f4L)
    case Slot.Dim    => Colour.argb(0xffa6adc8L)
    case Slot.Accent => Colour.argb(0xff89b4faL)
    case Slot.Warn   => Colour.argb(0xfff9e2afL)
    case Slot.Error  => Colour.argb(0xfff38ba8L)
    case Slot.Bg     => Colour.argb(0xf01e1e2eL)
