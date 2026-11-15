package core.windows

import core.geometry.Rect

/**
 * Pure model of a compositor window.
 *
 * @param id         stable identity assigned by the shell
 * @param mapped     true once the client has committed its first frame (visible)
 * @param title      window title as reported by the XDG toplevel, if any
 * @param appId      application identifier reported by the XDG toplevel, if any
 * @param geometry   the rect the shell last requested for the window in
 *                   compositor-global coordinates (scene-node position,
 *                   configured size); `Rect(0, 0, 0, 0)` until the first
 *                   arrangement. Not the client's committed size.
 * @param floating   true if the window is floating (not tiled)
 * @param fullscreen true if the window is in fullscreen mode
 * @param minimized  true while minimized: mapped but hidden, not
 *                   arranged and out of the focus cycle
 * @param maximized  maximize mode: the window fills the usable
 *                   area on that axis, above the tiles, and is not tiled
 * @param ontop      keep on top: drawn above normal windows,
 *                   below fullscreen ones
 * @param urgent     demands attention: an xdg-activation request
 *                   arrived while it was not focused; focusing clears it
 */
case class WindowState(
  id:         WindowId,
  mapped:     Boolean,
  title:      Option[String],
  appId:      Option[String],
  geometry:   Rect,
  floating:   Boolean = false,
  fullscreen: Boolean = false,
  minimized:  Boolean = false,
  maximized:  Option[Maximize] = None,
  ontop:      Boolean = false,
  urgent:     Boolean = false
):
  /** Mapped and not minimized: drawn, arranged and focusable. */
  def shown: Boolean = mapped && !minimized

  /** Scene layer the shell puts the window in. */
  def stackLayer: StackLayer =
    if fullscreen then StackLayer.Fullscreen
    else if ontop then StackLayer.OnTop
    else StackLayer.Normal
