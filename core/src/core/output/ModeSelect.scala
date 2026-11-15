package core.output

/**
 * Pick the output mode for a configured `WxH@Hz` (pure).
 *
 * `modes` is the output's mode list as `(width, height, refresh mHz)`, in
 * wlroots' list order. A mode matches when the size is equal and the refresh
 * rounds to the same Hz, so `@60` finds a 59.997 Hz mode; among matches the
 * one nearest the configured refresh wins (`@30` takes 30.000 Hz over
 * 29.970 Hz). No match, or no configured mode, falls back to the preferred
 * mode.
 */
object ModeSelect:

  enum Choice:
    /** Index into the mode list. */
    case Listed(index: Int)
    /** The preferred mode; `warning` is set when a configured mode had no match. */
    case Preferred(warning: Option[String])

  def choose(modes: List[(Int, Int, Int)], wanted: Option[OutputConfig.Mode]): Choice =
    wanted match
      case None => Choice.Preferred(None)
      case Some(m) =>
        val hz = roundHz(m.refreshMHz)
        modes.zipWithIndex
          .collect { case ((w, h, r), i) if w == m.width && h == m.height && roundHz(r) == hz => (i, (r - m.refreshMHz).abs) }
          .minByOption(_._2) match
            case Some((i, _)) => Choice.Listed(i)
            case None => Choice.Preferred(Some(s"mode ${m.render} not offered, using the preferred mode"))

  private def roundHz(mhz: Int): Int = (mhz + 500) / 1000
