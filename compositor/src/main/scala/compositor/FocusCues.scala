package compositor

import scala.scalanative.unsafe.*

import compositor.ffi.{Wayland as _, Wlroots as _, Helpers as _, *}
import compositor.ffi.Wlroots.*
import compositor.ffi.Helpers.*

import core.windows.{FocusCue, WindowId, WindowState}

/**
 * Focus indication, the shell half of [[FocusCue]]. Every
 * toplevel gets, at creation (before any of its popups), a disabled scene
 * tree in its xdg scene tree holding four `wlr_scene_rect`s: the border,
 * drawn inside the window's geometry and above its surfaces. Only the
 * focused window's tree is enabled, and only when its cue is
 * [[FocusCue.Cue.Border]] (no swc title bar, not fullscreen). A window with
 * a swc title bar shows focus by its bar instead: [[shadeFor]] is the
 * shade [[Decorations]] draws it with.
 *
 * [[flush]] runs in the output frame handler before the scene commit, so a
 * focus change is drawn in the next frame; [[focusChanged]] schedules that
 * frame for changes that damage nothing themselves (keyboard focus).
 * Popups, layer surfaces, the launcher and the lock tree are other scene
 * trees: no cue is ever drawn on them. One window on screen
 * ([[FocusCue.alone]]) gets no cue; the border colour is `focus.colour`,
 * re-applied to the rects on `reload-config`.
 */
private[compositor] object FocusCues:
  import Server.*

  private final class Frame(val tree: Ptr[WlrSceneTree], val rects: Array[Ptr[Byte]]):
    var enabled: Boolean = false
    var w: Int = -1
    var h: Int = -1
    var px: Int = -1
    var colour: Int = 0

  private var frames: Map[WindowId, Frame] = Map.empty
  /** The window the cues were last drawn for. */
  private var current: Option[WindowId] = None
  /** [[FocusCue.alone]] at the last flush: a change re-renders every bar. */
  private var alone: Boolean = false
  private var scheduled: Boolean = false

  /** `new_toplevel`: the border tree, created disabled on top of the surface tree. */
  def onNewToplevel(id: WindowId, parent: Ptr[WlrSceneTree]): Unit =
    if parent != null then
      val tree = helper_scene_tree_create(parent)
      if tree != null then
        val node = tree.asInstanceOf[Ptr[WlrSceneNode]]
        helper_scene_node_raise_to_top(node)
        helper_scene_node_set_enabled(node, 0)
        // Drawn over the client's edge pixels, but the pointer reaches the client there.
        helper_scene_tree_set_input_transparent(tree)
        val c = config.focus.colour.value
        def ch(shift: Int): Float = ((c >>> shift) & 0xff) / 255f
        val rects = Array.fill(4)(helper_scene_rect_create(tree, 0, 0, ch(16), ch(8), ch(0), ch(24)))
        val f = new Frame(tree, rects)
        f.colour = c
        frames = frames + (id -> f)

  /** The toplevel is going: its xdg scene tree takes the border tree with it. */
  def forget(id: WindowId): Unit =
    frames = frames - id
    if current.contains(id) then current = None

  /** Keyboard focus moved (or the config changed): draw the cues at the next frame. */
  def focusChanged(): Unit =
    if !scheduled then
      scheduled = true
      outputCtxs.foreach(o => if helper_output_get_enabled(o.output) != 0 then helper_output_schedule_frame(o.output))

  /** The shade of `id`'s swc title bar: 0 when it is focused, or the cue is off. */
  def shadeFor(id: WindowId): Int =
    FocusCue.cue(decorated = true, focused = current.contains(id), config.focus, FocusCue.alone(wm)) match
      case FocusCue.Cue.TitleShade(s) => s
      case _                          => 0

  /** The output frame handler, before [[Decorations.flush]]: bring the cues up to date. */
  def flush(): Unit =
    scheduled = false
    val now = FocusCue.focused(wm, lastActivatedId)
    if now != current then
      val prev = current
      current = now
      prev.foreach(Decorations.markDirty)
      now.foreach(Decorations.markDirty)
    val aloneNow = FocusCue.alone(wm)
    if aloneNow != alone then
      alone = aloneNow
      Decorations.markAllDirty()
    frames.foreach((id, f) => update(id, f, aloneNow))

  /** After `reload-config`: a new shade redraws every bar, a new width every border. */
  def configChanged(): Unit =
    Decorations.markAllDirty()
    focusChanged()

  private def window(id: WindowId): Option[WindowState] =
    wm.findWindow(id).flatMap((o, w) => wm.outputs(o).workspaces(w).windows.get(id))

  private def update(id: WindowId, f: Frame, aloneNow: Boolean): Unit =
    val border =
      if !current.contains(id) || !window(id).exists(FocusCue.borderable) then None
      else
        FocusCue.cue(Decorations.hasBar(id), focused = true, config.focus, aloneNow) match
          case FocusCue.Cue.Border(px, colour) => ptrMap.get(id).map(t =>
            (helper_xdg_toplevel_get_width(t), helper_xdg_toplevel_get_height(t), px, colour.value))
          case _ => None
    val node = f.tree.asInstanceOf[Ptr[WlrSceneNode]]
    border match
      case None =>
        if f.enabled then
          helper_scene_node_set_enabled(node, 0)
          f.enabled = false
      case Some((w, h, px, colour)) =>
        if colour != f.colour then
          def ch(shift: Int): Float = ((colour >>> shift) & 0xff) / 255f
          f.rects.foreach(rect => if rect != null then helper_scene_rect_set_color(rect, ch(16), ch(8), ch(0), ch(24)))
          f.colour = colour
        if w != f.w || h != f.h || px != f.px then
          val rs = FocusCue.borderRects(w, h, px)
          var i = 0
          while i < f.rects.length do
            val rect = f.rects(i)
            if rect != null then
              if i < rs.length then
                val r = rs(i)
                helper_scene_rect_set_size(rect, r.w, r.h)
                helper_scene_node_set_position(rect.asInstanceOf[Ptr[WlrSceneNode]], r.x, r.y)
              else helper_scene_rect_set_size(rect, 0, 0)
            i += 1
          f.w = w; f.h = h; f.px = px
        if !f.enabled then
          helper_scene_node_set_enabled(node, 1)
          f.enabled = true
