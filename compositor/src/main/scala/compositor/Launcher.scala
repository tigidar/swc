package compositor

import scala.scalanative.unsafe.*
import scala.scalanative.unsigned.*

import compositor.ffi.{Wayland as _, Wlroots as _, Helpers as _, *}
import compositor.ffi.Wayland.*
import compositor.ffi.Wlroots.*
import compositor.ffi.Helpers.*

import core.input.InputEvent
import core.state.{EventHandler, InputHandler}
import core.chat.ChatLayout
import core.launcher.LauncherView
import core.output.ReloadBanner
import core.widget.{CellFont, Draw, RasterNative}
import core.ipc.ChatEvent
import kyo.Frame
import swc.ipc.IpcResponse
import pixfont.Blit.Clip

private[compositor] object Launcher:
  import Server.*
  import Effects.executeEffect

  /**
   * The one raster entry point. Layout is pure
   * (`LauncherView`, `ChatLayout.draws`); the pixels are written
   * by `core.widget.RasterNative` (pixfont) straight into the
   * `launcher_buffer`'s data, whole buffer as the clip.
   */
  private def raster(buf: Ptr[WlrBuffer], draws: Vector[Draw], font: CellFont = CellFont.Spleen16x32): Unit =
    val w = helper_launcher_buffer_width(buf)
    val h = helper_launcher_buffer_height(buf)
    RasterNative.draw(helper_launcher_buffer_get_data(buf).asInstanceOf[Ptr[Int]], w, h, Clip.of(w, h), draws, font)

  def showLauncherWidget(): Unit =
    wm.focused.foreach { outInfo =>
      val widgetW = LauncherView.width(outInfo.width)
      val widgetH = LauncherView.Height

      val x = outInfo.layoutX + (outInfo.width - widgetW) / 2
      val y = outInfo.layoutY + (outInfo.height - widgetH) / 2

      launcherBuf = helper_launcher_buffer_create(widgetW, widgetH)
      raster(launcherBuf, LauncherView.draws("", "", widgetW, widgetH))
      launcherSceneBuf = helper_scene_buffer_create(launcherTree, launcherBuf)
      helper_scene_node_set_position(
        launcherSceneBuf.asInstanceOf[Ptr[WlrSceneNode]], x, y)
      helper_scene_node_set_enabled(launcherTree.asInstanceOf[Ptr[WlrSceneNode]], 1)
    }

  def hideLauncherWidget(): Unit =
    helper_scene_node_set_enabled(launcherTree.asInstanceOf[Ptr[WlrSceneNode]], 0)
    if launcherSceneBuf != null then
      helper_scene_node_destroy(launcherSceneBuf.asInstanceOf[Ptr[WlrSceneNode]])
      launcherSceneBuf = null
    if launcherBuf != null then
      wlr_buffer_drop(launcherBuf)
      launcherBuf = null

  /**
   * The best-match suffix drawn after the typed text. A prefix
   * match renders as the remaining characters (`fir` -> `fir|efox`); a
   * non-prefix match (substring/subsequence) renders as `" -> <match>"`
   * after one space so it reads as a suggestion rather than literal input.
   */
  private def completionFor(text: String): String =
    wm.launcherMatch.fold("") { m =>
      if m.startsWith(text) then m.drop(text.length) else s" -> $m"
    }

  def updateLauncherWidget(text: String): Unit =
    if launcherBuf != null && launcherSceneBuf != null then
      wm.focused.foreach { outInfo =>
        val widgetW = LauncherView.width(outInfo.width)
        raster(launcherBuf, LauncherView.draws(text, completionFor(text), widgetW, LauncherView.Height))
        helper_scene_buffer_set_buffer(launcherSceneBuf, launcherBuf)
      }

  // ── Agent chat overlay ─────────────────────────────────────────────

  private val ChatWidth  = ChatLayout.Width
  private val ChatHeight = ChatLayout.Height

  def showChatWidget(): Unit =
    if chatBuf == null then
      wm.focused.foreach { outInfo =>
        chatBuf = helper_launcher_buffer_create(ChatWidth, ChatHeight)
        renderChatRows()
        chatSceneBuf = helper_scene_buffer_create(chatTree, chatBuf)
        helper_scene_node_set_position(chatSceneBuf.asInstanceOf[Ptr[WlrSceneNode]],
          outInfo.layoutX + (outInfo.width - ChatWidth) / 2,
          outInfo.layoutY + (outInfo.height - ChatHeight) / 2)
        helper_scene_node_set_enabled(chatTree.asInstanceOf[Ptr[WlrSceneNode]], 1)
      }

  def hideChatWidget(): Unit =
    helper_scene_node_set_enabled(chatTree.asInstanceOf[Ptr[WlrSceneNode]], 0)
    if chatSceneBuf != null then
      helper_scene_node_destroy(chatSceneBuf.asInstanceOf[Ptr[WlrSceneNode]])
      chatSceneBuf = null
    if chatBuf != null then
      wlr_buffer_drop(chatBuf)
      chatBuf = null

  /**
   * The least time between two chat rasters. The frame alone does not
   * bound the rate: a VM's virtio-gpu output gives about 430 frames/s, so each
   * delta had its own raster and its own damaged commit.
   */
  private val MinChatRasterMs = 50L

  /** The transcript changed since the last raster. */
  private var chatDirty: Boolean = false
  private var lastChatRasterNs: Long = 0L
  private var chatRasterTimer: Ptr[WlEventSource] = null

  private def chatRasterWaitMs(): Long =
    MinChatRasterMs - (System.nanoTime() - lastChatRasterNs) / 1000000L

  private def scheduleChatFrames(): Unit =
    outputCtxs.foreach(o => if helper_output_get_enabled(o.output) != 0 then helper_output_schedule_frame(o.output))

  /** The raster runs in a later frame, so a burst of deltas costs one. */
  def renderChatWidget(): Unit =
    if !chatDirty && chatBuf != null then
      chatDirty = true
      val waitMs = chatRasterWaitMs()
      if waitMs <= 0 then scheduleChatFrames()
      else
        if chatRasterTimer == null then
          chatRasterTimer = WaylandEventLoop.addTimer(wl_display_get_event_loop(display), onChatRasterTimer, null)
        WaylandEventLoop.timerUpdate(chatRasterTimer, waitMs.toInt)

  private val onChatRasterTimer: CFuncPtr1[Ptr[Byte], CInt] =
    (_data: Ptr[Byte]) =>
      scheduleChatFrames()
      0

  /**
   * The output frame handler, before the scene commit. A frame inside
   * [[MinChatRasterMs]] leaves the mark for the frame the timer schedules. The
   * overlay can close between the mark and the frame.
   */
  def flushChat(): Unit =
    if chatDirty && chatRasterWaitMs() <= 0 then
      chatDirty = false
      lastChatRasterNs = System.nanoTime()
      if chatBuf != null && chatSceneBuf != null then
        renderChatRows()
        helper_scene_buffer_set_buffer(chatSceneBuf, chatBuf) // damage the node

  private def renderChatRows(): Unit = raster(chatBuf, ChatLayout.draws(wm.chat))

  // ── Reload banner ──────────────────────────────────────────────────

  private var bannerTree: Ptr[WlrSceneTree]       = null
  private var bannerSceneBuf: Ptr[WlrSceneBuffer] = null
  private var bannerBuf: Ptr[WlrBuffer]           = null
  private var bannerTimer: Ptr[WlEventSource]     = null

  /** Called in the scene's bottom-to-top order; empty when hidden, and the pointer looks through it. */
  def initReloadBanner(root: Ptr[WlrSceneTree]): Unit =
    bannerTree = helper_scene_tree_create(root)
    helper_scene_tree_set_input_transparent(bannerTree)

  /** `Super+Ctrl+R`: on the focused output, top centre; a second press replaces it and restarts the timer. */
  def showReloadBanner(reply: IpcResponse): Unit =
    hideReloadBanner()
    wm.focused.foreach { outInfo =>
      val w = ReloadBanner.width(outInfo.width)
      bannerBuf = helper_launcher_buffer_create(w, ReloadBanner.Height)
      raster(bannerBuf, ReloadBanner.draws(reply, w), ReloadBanner.Font)
      bannerSceneBuf = helper_scene_buffer_create(bannerTree, bannerBuf)
      helper_scene_node_set_position(bannerSceneBuf.asInstanceOf[Ptr[WlrSceneNode]],
        outInfo.layoutX + (outInfo.width - w) / 2,
        outInfo.layoutY + ReloadBanner.TopGap)
      if bannerTimer == null then
        bannerTimer = WaylandEventLoop.addTimer(wl_display_get_event_loop(display), onBannerTimer, null)
      WaylandEventLoop.timerUpdate(bannerTimer, ReloadBanner.ShowMs)
    }

  private def hideReloadBanner(): Unit =
    if bannerSceneBuf != null then
      helper_scene_node_destroy(bannerSceneBuf.asInstanceOf[Ptr[WlrSceneNode]])
      bannerSceneBuf = null
    if bannerBuf != null then
      wlr_buffer_drop(bannerBuf)
      bannerBuf = null

  private val onBannerTimer: CFuncPtr1[Ptr[Byte], CInt] =
    (_data: Ptr[Byte]) =>
      hideReloadBanner()
      0

  /**
   * Chat events waiting for the idle source; drained in arrival order. The
   * echo's answers and the agent supervisor's own notices
   * raised while an effect is still executing go through here, so
   * they run as their own pipeline on the next loop iteration.
   */
  private var deferred: Vector[InputEvent] = Vector.empty

  def deliverLater(events: Vector[InputEvent]): Unit =
    if deferred.isEmpty && events.nonEmpty then
      WaylandEventLoop.addIdle(wl_display_get_event_loop(display), onDeferredIdle, null)
    deferred = deferred ++ events

  def echoQuery(id: Long, text: String): Unit =
    deliverLater(Vector(ChatEvent.Text(id, "echo: " + text), ChatEvent.Done(id, 0L, 0L)).map(InputEvent.Chat(_)))

  private val onDeferredIdle: CFuncPtr1[Ptr[Byte], Unit] =
    (_data: Ptr[Byte]) =>
      val events = deferred
      deferred = Vector.empty
      events.foreach { e =>
        val (ns, effs, _) = EventHandler.run(config, wm)(InputHandler.handle(e))
        commitState(ns)
        effs.foreach(executeEffect)
      }
