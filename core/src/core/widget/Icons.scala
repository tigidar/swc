package core.widget

/** Bitmap icons for the panel, drawn with [[Icon.draws]]. */
object Icons:
  /**
   * 16x16: a gear, 8 teeth 45° apart and a centre hole, built as one
   * quadrant mirrored onto the other three — exactly symmetric left/right
   * and top/bottom by construction (`IconsSpec`).
   */
  val Gear: Icon = Icon(16, 16, IArray(
    0x0000, 0x03c0, 0x1bd8, 0x3ffc, 0x3ffc, 0x1ff8, 0x7e7e, 0x7c3e,
    0x7c3e, 0x7e7e, 0x1ff8, 0x3ffc, 0x3ffc, 0x1bd8, 0x03c0, 0x0000
  ))

  /**
   * 16x16 close cross for the server-side title bar — two
   * 3-pixel diagonals inside a 3-pixel margin, symmetric both ways.
   */
  val Close: Icon = Icon(16, 16, IArray(
    0x0000, 0x0000, 0x0000, 0x1818, 0x1c38, 0x0e70, 0x07e0, 0x03c0,
    0x03c0, 0x07e0, 0x0e70, 0x1c38, 0x1818, 0x0000, 0x0000, 0x0000
  ))
