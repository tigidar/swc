package compositor

import scala.scalanative.unsafe.*

import compositor.ffi.{Wayland as _, Wlroots as _, Helpers as _, *}
import compositor.ffi.Wlroots.*
import compositor.ffi.Helpers.*

import core.geometry.Rect
import core.windows.{Decoration, WindowId, WindowState}
import core.widget.RasterNative
import pixfont.Blit.Clip

/**
 * Server-side decorations (`xdg-decoration`). The global is
 * created under `decorations: on` ([[init]] from `Main.initProtocols`, or
 * from `reload-config` turning it on); once created it stays, and
 * `off` answers every decoration `client_side` ([[applyReload]]). Every toplevel that binds the protocol is answered
 * with the mode of [[Decoration.modeFor]] (`server_side` unless a
 * window rule's `decorations: "client"` matches its app id), whatever it
 * asked for. The mode is decided at the initial commit; an app id that
 * changes after it re-decides once. A `server_side` window gets a title
 * bar: a scene tree
 * child of its xdg scene tree at `(0, -BarHeight)` (it moves, hides and
 * stacks with the window) holding one scene buffer rastered from the pure
 * [[Decoration.draws]]. Created on top of the window's surface tree, so the
 * client cannot draw over it; popups, created later, stack above it.
 *
 * Lifetime: every listener (decoration `request_mode` and `destroy`, the
 * bar tree's node `destroy`) is removed when its object goes, and every
 * pointer is null-checked: a toplevel destroyed mid-negotiation tears the
 * scene tree down (wlroots) before or after the decoration's destroy, in
 * either order. Redraws are coalesced ([[Decoration.Pending]]) and run from
 * the output frame handler ([[flush]]), at most once per frame per window.
 */
private[compositor] object Decorations:
  import Server.*
  import Listeners.listen
  import Log.*

  var manager: Ptr[WlrXdgDecorationManagerV1] = null

  private final class Bar(val id: WindowId, val deco: Ptr[WlrXdgToplevelDecorationV1]) extends AnyRef:
    var listeners: List[Ptr[Byte]] = Nil
    var tree: Ptr[WlrSceneTree] = null
    var treeDestroy: Ptr[Byte] = null
    var sceneBuf: Ptr[WlrSceneBuffer] = null
    var buf: Ptr[WlrBuffer] = null
    var bufBytes: Long = 0L
    var drawnWidth: Int = -1
    var refusedLogged: Boolean = false
    // The mode answered; the app id it was decided for at the
    // initial commit (None before it), and whether the one re-decision is spent.
    var wanted: Decoration.Wanted = Decoration.Wanted.ServerSide
    var decidedFor: Option[String] = None
    var redecided: Boolean = false

  private var bars: Map[WindowId, Bar] = Map.empty
  private var pending: Decoration.Pending = Decoration.Pending.empty
  private var bytesInUse: Long = 0L

  /** Create the global and return the manager's `new_toplevel_decoration` listener (null on failure). */
  def init(): Ptr[Byte] =
    manager = helper_xdg_decoration_manager_create(display)
    if manager == null then
      logLine("[compositor] decorations: wlr_xdg_decoration_manager_v1_create failed; no title bars")
      null
    else listen(helper_xdg_decoration_manager_get_new(manager), onNewDecoration)

  private def serverSide(id: WindowId): Boolean = bars.get(id).exists(_.wanted == Decoration.Wanted.ServerSide)

  /** Whether `id` has a server-side bar the layout must leave room for. */
  def decorated(id: WindowId): Boolean = serverSide(id) && !window(id).exists(_.fullscreen)

  /** Whether `id` has a swc title bar (its focus cue is the bar's shade, not a border). */
  def hasBar(id: WindowId): Boolean = serverSide(id)

  /** Every bar, e.g. after a reload changed the shade. */
  def markAllDirty(): Unit = bars.keysIterator.foreach(markDirty)

  /** The client rect inside `tile` for `id`: below the bar when decorated. */
  def clientRect(id: WindowId, tile: Rect): Rect =
    if decorated(id) then Decoration.inset(tile) else tile

  /** The bar whose scene buffer is `node`, with its drawn width (pointer hit test). */
  def barAt(node: Ptr[WlrSceneNode]): Option[(WindowId, Int)] =
    bars.valuesIterator
      .find(b => b.sceneBuf != null && b.sceneBuf.asInstanceOf[Ptr[WlrSceneNode]] == node)
      .map(b => (b.id, b.drawnWidth))

  private def window(id: WindowId): Option[WindowState] =
    wm.findWindow(id).flatMap((o, w) => wm.outputs(o).workspaces(w).windows.get(id))

  private def appIdOf(id: WindowId): String =
    ptrMap.get(id).flatMap(t => optString(helper_xdg_toplevel_get_app_id(t))).getOrElse("")

  private def wantedFor(appId: String): Decoration.Wanted =
    Decoration.modeFor(appId, config.windowRules, config.decorations)

  private def modeName(w: Decoration.Wanted): String = modeName(Decoration.protocolMode(w))

  private def modeName(m: Int): String = m match
    case 1 => "client_side"
    case 2 => "server_side"
    case _ => "no preference"

  // ── Protocol ────────────────────────────────────────────────────────

  private val onNewDecoration: CFuncPtr2[Ptr[Byte], Ptr[Byte], Unit] =
    (_listener: Ptr[Byte], data: Ptr[Byte]) =>
      val deco = data.asInstanceOf[Ptr[WlrXdgToplevelDecorationV1]]
      val toplevel = if deco != null then helper_xdg_decoration_get_toplevel(deco) else null
      ptrMap.collectFirst { case (id, p) if toplevel != null && p == toplevel => id } match
        case None => logLine("[compositor] decorations: decoration for an unknown toplevel; ignored")
        case Some(id) =>
          bars.get(id).foreach(remove)
          val bar = new Bar(id, deco)
          bar.listeners = List(
            listen(helper_xdg_decoration_get_request_mode(deco), onRequestMode, bar),
            listen(helper_xdg_decoration_get_destroy(deco), onDecorationDestroy, bar)
          )
          bars = bars + (id -> bar)
          val appId = appIdOf(id)
          bar.wanted = wantedFor(appId)
          logLine(s"[compositor] decorations: window ${WindowId.value(id)} bound xdg-decoration (requested ${modeName(helper_xdg_decoration_get_requested_mode(deco))}); ${modeName(bar.wanted)}")
          // Bound after the initial commit: this is the decision.
          if setMode(bar) then bar.decidedFor = Some(appId)
          showMode(bar)

  private val onRequestMode: CFuncPtr2[Ptr[Byte], Ptr[Byte], Unit] =
    (listener: Ptr[Byte], _data: Ptr[Byte]) =>
      val bar = Listeners.getContext[Bar](listener)
      val requested = helper_xdg_decoration_get_requested_mode(bar.deco)
      if requested != 0 && requested != Decoration.protocolMode(bar.wanted) then
        logLine(s"[compositor] decorations: window ${WindowId.value(bar.id)} requested ${modeName(requested)}; overridden: ${modeName(bar.wanted)}")
      val _ = setMode(bar)

  private val onDecorationDestroy: CFuncPtr2[Ptr[Byte], Ptr[Byte], Unit] =
    (listener: Ptr[Byte], _data: Ptr[Byte]) =>
      val bar = Listeners.getContext[Bar](listener)
      val live = bars.get(bar.id).contains(bar)
      remove(bar)
      // The window lives on with client-side decorations: give it the bar's rows back.
      if live then retileFor(bar.id)

  /** The bar tree went with its parent (the toplevel's xdg scene tree): forget its nodes. */
  private val onBarTreeDestroy: CFuncPtr2[Ptr[Byte], Ptr[Byte], Unit] =
    (listener: Ptr[Byte], _data: Ptr[Byte]) =>
      val bar = Listeners.getContext[Bar](listener)
      bar.tree = null
      bar.sceneBuf = null
      bar.treeDestroy = null
      Listeners.remove(listener)

  /** Send `bar.wanted`; false before the surface's initial commit (nothing sent). */
  private def setMode(bar: Bar): Boolean =
    bar.deco != null && helper_xdg_decoration_set_mode(bar.deco, Decoration.protocolMode(bar.wanted)) != 0

  /** The scene and layout for `bar.wanted`: a bar tree for server_side, none (the CSD path) for client_side. */
  private def showMode(bar: Bar): Unit =
    bar.wanted match
      case Decoration.Wanted.ServerSide =>
        ensureTree(bar)
        markDirty(bar.id)
      case Decoration.Wanted.ClientSide => dropTree(bar)
    retileFor(bar.id)
    // The focus cue is the bar's shade or a border: re-read at the next frame.
    FocusCues.focusChanged()

  /** Decide `bar.wanted` for the app id it has now and show it, logging a change. */
  private def decide(bar: Bar, why: String): Unit =
    val appId = appIdOf(bar.id)
    val was = bar.wanted
    bar.wanted = wantedFor(appId)
    bar.decidedFor = Some(appId)
    val _ = setMode(bar)
    if bar.wanted != was then
      logLine(s"[compositor] decorations: window ${WindowId.value(bar.id)} $why: ${modeName(bar.wanted)} (was ${modeName(was)})")
      showMode(bar)

  /**
   * `reload-config` changed `decorations` (`config.decorations`
   * and `config.windowRules` already hold the loaded values). Creates the
   * global, or re-decides every decoration whose mode was already decided
   * (one not yet past its initial commit is decided there, from the new
   * config): the configure goes out at once and the bar is built or dropped.
   * False when the global could not be created (logged by [[init]]).
   */
  def applyReload(r: Decoration.Reload): Boolean = r match
    case Decoration.Reload.CreateGlobal =>
      val l = init()
      if l != null then globalListeners = l :: globalListeners
      l != null
    case Decoration.Reload.ReDecideByRule | Decoration.Reload.ReDecideClientSide =>
      bars.valuesIterator.filter(_.decidedFor.isDefined).toList.foreach(decide(_, "reload-config"))
      true
    case Decoration.Reload.Unchanged => true

  /** The toplevel's first commit: the mode is decided for the app id it has now and goes in this configure. */
  def onInitialCommit(id: WindowId): Unit = bars.get(id).foreach(decide(_, "app id at the initial commit"))

  /**
   * `set_app_id`: after the initial commit, the first app id that
   * differs from the one decided for re-decides the mode, once; the client
   * gets a new decoration configure and the bar is created or destroyed.
   */
  def onAppIdChanged(id: WindowId): Unit =
    for bar <- bars.get(id); decided <- bar.decidedFor do
      if !bar.redecided && appIdOf(id) != decided then
        bar.redecided = true
        decide(bar, "app id set after the initial commit")

  /** Every commit: a new window width means a new bar buffer. */
  def onCommit(id: WindowId): Unit =
    for bar <- bars.get(id) if bar.wanted == Decoration.Wanted.ServerSide; toplevel <- ptrMap.get(id) do
      if Decoration.barWidth(helper_xdg_toplevel_get_width(toplevel)) != bar.drawnWidth then markDirty(id)

  /** The toplevel is going: drop its bar (the decoration's own destroy may come before or after). */
  def onToplevelDestroy(id: WindowId): Unit = bars.get(id).foreach(remove)

  private def remove(bar: Bar): Unit =
    if bars.get(bar.id).contains(bar) then bars = bars - bar.id
    pending = pending.forget(bar.id)
    bar.listeners.foreach(Listeners.remove)
    bar.listeners = Nil
    dropTree(bar)

  /** The bar's scene nodes and buffer (the decoration itself stays). */
  private def dropTree(bar: Bar): Unit =
    pending = pending.forget(bar.id)
    if bar.treeDestroy != null then
      Listeners.remove(bar.treeDestroy)
      bar.treeDestroy = null
    if bar.tree != null then
      helper_scene_node_destroy(bar.tree.asInstanceOf[Ptr[WlrSceneNode]])
      bar.tree = null
      bar.sceneBuf = null
    dropBuffer(bar)

  private def dropBuffer(bar: Bar): Unit =
    if bar.buf != null then
      wlr_buffer_drop(bar.buf)
      bar.buf = null
      bytesInUse -= bar.bufBytes
      bar.bufBytes = 0L
    bar.drawnWidth = -1

  private def retileFor(id: WindowId): Unit =
    wm.findWindow(id).foreach((oid, _) => Tiling.retileOutput(oid))

  // ── Scene ───────────────────────────────────────────────────────────

  private def ensureTree(bar: Bar): Unit =
    if bar.tree == null then
      sceneTreeMap.get(bar.id).foreach { parent =>
        val tree = helper_scene_tree_create(parent)
        if tree != null then
          val node = tree.asInstanceOf[Ptr[WlrSceneNode]]
          helper_scene_node_set_position(node, 0, -Decoration.BarHeight)
          helper_scene_node_raise_to_top(node)
          bar.tree = tree
          bar.treeDestroy = listen(helper_scene_node_get_destroy(node), onBarTreeDestroy, bar)
      }

  /** Title, app id, width, map or fullscreen state changed: redraw at the next frame. */
  def markDirty(id: WindowId): Unit =
    if serverSide(id) then
      val wasEmpty = pending.isEmpty
      pending = pending.mark(id)
      if wasEmpty then
        outputCtxs.foreach(o => if helper_output_get_enabled(o.output) != 0 then helper_output_schedule_frame(o.output))

  /** The output frame handler, before the scene is committed: redraw each marked bar once. */
  def flush(): Unit =
    if !pending.isEmpty then
      val (ids, rest) = pending.drain
      pending = rest
      ids.foreach(redraw)

  private def redraw(id: WindowId): Unit =
    for bar <- bars.get(id) if bar.wanted == Decoration.Wanted.ServerSide; toplevel <- ptrMap.get(id) do
      ensureTree(bar)
      if bar.tree != null then
        val treeNode = bar.tree.asInstanceOf[Ptr[WlrSceneNode]]
        val visible = window(id).exists(w => w.mapped && !w.fullscreen)
        helper_scene_node_set_enabled(treeNode, if visible then 1 else 0)
        if visible then
          val w = Decoration.barWidth(helper_xdg_toplevel_get_width(toplevel))
          val h = Decoration.BarHeight
          val sized =
            if bar.buf != null && w == bar.drawnWidth then true
            else
              dropBuffer(bar)
              if !Decoration.bufferAllowed(w, h, bytesInUse) then
                if !bar.refusedLogged then
                  logLine(s"[compositor] decorations: window ${WindowId.value(id)}: bar ${w}x$h refused (decoration buffers at $bytesInUse of ${Decoration.MaxTotalBytes} bytes)")
                  bar.refusedLogged = true
                false
              else
                bar.buf = helper_launcher_buffer_create(w, h)
                if bar.buf == null then false
                else
                  bar.bufBytes = Decoration.bufferBytes(w, h)
                  bytesInUse += bar.bufBytes
                  bar.drawnWidth = w
                  bar.refusedLogged = false
                  true
          if !sized then helper_scene_node_set_enabled(treeNode, 0)
          else
            val label = Decoration.label(
              optString(helper_xdg_toplevel_get_title(toplevel)), optString(helper_xdg_toplevel_get_app_id(toplevel)))
            RasterNative.draw(helper_launcher_buffer_get_data(bar.buf).asInstanceOf[Ptr[Int]],
              w, h, Clip.of(w, h), Decoration.draws(label, w, FocusCues.shadeFor(id)))
            if bar.sceneBuf == null then bar.sceneBuf = helper_scene_buffer_create(bar.tree, bar.buf)
            else helper_scene_buffer_set_buffer(bar.sceneBuf, bar.buf)

  private def optString(p: CString): Option[String] =
    if p != null then Some(fromCString(p)) else None
