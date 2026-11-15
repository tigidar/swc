package compositor

import scala.scalanative.unsafe.*
import scala.scalanative.libc.stdlib
import scala.scalanative.unsigned.*

import compositor.ffi.{Wayland as _, Wlroots as _, Helpers as _, *}
import compositor.ffi.Wayland.*
import compositor.ffi.Helpers.*

import core.geometry.Rect
import core.input.{InputEvent, KeyboardId}
import core.output.ConfigReload
import swc.ipc.Capability
import core.windows.{WindowId, StackLayer}
import core.state.{ShellEffect, EventHandler, InputHandler, ScratchHandler, SessionLockHandler}
import kyo.Frame

import Server.*

private[compositor] object Effects:

  // ── Shell effect execution ──────────────────────────────────────────

  def executeEffect(effect: ShellEffect): Unit =
    // While locked no window takes keyboard or pointer focus.
    if wm.locked && !SessionLockHandler.allowedWhileLocked(effect) then return
    // The shown agent view keeps the keyboard; the model still follows.
    if !ScratchHandler.allowedWhileShown(wm, effect) then return
    effect match
      case ShellEffect.Retile               => Tiling.retile()
      case ShellEffect.RetileOutput(oid)    => Tiling.retileOutput(oid)
      case ShellEffect.SetKeyboardFocus(id) => Toplevels.focusWindow(id)
      case ShellEffect.ClearKeyboardFocus   =>
        lastActivatedId = None
        FocusCues.focusChanged()
        helper_seat_keyboard_clear_focus(seat)
      case ShellEffect.SpawnProcess(args)   => if args.nonEmpty then Processes.spawnProcess(args)
      case ShellEffect.SpawnSessionEnd(args) => if args.nonEmpty then Processes.spawnSessionEnd(args)
      case ShellEffect.CloseWindow(id)      =>
        ptrMap.get(id).foreach(helper_xdg_toplevel_send_close)
      case ShellEffect.TerminateDisplay     => wl_display_terminate(display)
      case ShellEffect.ShowWindow(id)       =>
        sceneTreeMap.get(id).foreach(st =>
          helper_scene_node_set_enabled(st.asInstanceOf[Ptr[WlrSceneNode]], 1))
      case ShellEffect.HideWindow(id)       =>
        sceneTreeMap.get(id).foreach(st =>
          helper_scene_node_set_enabled(st.asInstanceOf[Ptr[WlrSceneNode]], 0))
      case ShellEffect.WarpCursor(x, y)    =>
        helper_cursor_warp_closest(cursor, null, x.toDouble, y.toDouble)
      case ShellEffect.RaiseWindow(id)     =>
        sceneTreeMap.get(id).foreach(st =>
          helper_scene_node_raise_to_top(st.asInstanceOf[Ptr[WlrSceneNode]]))
      case ShellEffect.SetFullscreen(id, x, y, w, h) =>
        ptrMap.get(id).foreach(toplevel => helper_xdg_toplevel_set_size(toplevel, w, h))
        sceneTreeMap.get(id).foreach { st =>
          val node = st.asInstanceOf[Ptr[WlrSceneNode]]
          helper_scene_node_set_position(node, x, y)
        }
        Tiling.setStackLayer(id, StackLayer.Fullscreen)
        syncGeometry(id, Rect(x, y, w, h))
        Decorations.markDirty(id)
        FocusCues.focusChanged()
      case ShellEffect.UnsetFullscreen(id) =>
        // Back to its keep-on-top or normal layer; retile repositions it.
        Tiling.setStackLayer(id, wm.findWindow(id).flatMap((o, w) => wm.outputs(o).workspaces(w).windows.get(id))
          .fold(StackLayer.Normal)(_.stackLayer))
        Decorations.markDirty(id)
        FocusCues.focusChanged()
      case ShellEffect.SetStackLayer(id, layer) =>
        Tiling.setStackLayer(id, layer)
      case ShellEffect.SetMaximized(id, on) =>
        Tiling.setMaximized(id, on)
      case ShellEffect.AdjustBrightness(delta) =>
        Backlight.adjustBrightness(delta)
      case ShellEffect.AdjustKbdBrightness(delta) =>
        Backlight.adjustKbdBrightness(delta)
      case ShellEffect.SetGamma(factor) =>
        gammaNotApplied = Outputs.setGammaAllOutputs(factor)

      case ShellEffect.SetIdleTimeout(ms) =>
        IdleTimers.setIdleTimeout(ms)

      case ShellEffect.SetScreenOff(off) =>
        Outputs.setOutputsEnabled(!off)

      case ShellEffect.SetScreenOffTimeout(ms) =>
        IdleTimers.setScreenOffTimeout(ms)

      case ShellEffect.ScreenCycle(ms) =>
        IdleTimers.screenCycle(ms)

      case ShellEffect.ReloadConfig =>
        // Super+Ctrl+R: no client, so the outcome goes on the screen.
        // `IpcServer` takes this effect out for `reload-config`: it has its reply.
        Launcher.showReloadBanner(ConfigReload.reply(ConfigFile.reloadConfig(Capability.Privileged)._1))

      case ShellEffect.ChangeVt(vt) =>
        Main.changeVt(vt)

      case ShellEffect.SessionLocked =>
        SessionLock.showCover()

      case ShellEffect.SessionUnlocked =>
        SessionLock.hideCover()

      case ShellEffect.LockPointerMotion(time) =>
        SessionLock.pointerMotion(time)

      case ShellEffect.ShowLauncher =>
        Launcher.showLauncherWidget()
        // Scan $PATH once per open; in timer steps, and each
        // directory's names go through the pure pipeline.
        PathScan.start(Option(stdlib.getenv(c"PATH")).map(fromCString(_)).getOrElse(""))

      case ShellEffect.HideLauncher =>
        PathScan.stop()
        Launcher.hideLauncherWidget()

      case ShellEffect.UpdateLauncherText(text) =>
        Launcher.updateLauncherWidget(text)

      case ShellEffect.ShowChat   => Launcher.showChatWidget()
      case ShellEffect.HideChat   =>
        Launcher.hideChatWidget()
        AgentSupervisor.overlayClosed()
      case ShellEffect.UpdateChat => Launcher.renderChatWidget()
      case ShellEffect.AgentQuery(id, text) =>
        // The configured agent child over pipes. With no
        // `agent` in the config the shell echoes, on the next iteration, with
        // the same two events the agent pipe delivers.
        config.agent match
          case Some(agent) => AgentSupervisor.query(agent, id, text)
          case None        => Launcher.echoQuery(id, text)
      case ShellEffect.AgentCancel(id) => AgentSupervisor.cancel(id)
      case ShellEffect.ShowScratch(id, oid) => Scratch.show(id, oid)
      case ShellEffect.HideScratch(id)      => Scratch.hide(id)
      case ShellEffect.LockCue(pid)         => Scratch.lockCue(pid)
      case ShellEffect.Warning(message)     => Log.logLine(s"warning: $message")

      case ShellEffect.SetActiveKeyboard(kid) =>
        keyboards.find((kb, _) => KeyboardId(kb.toLong.toHexString) == kid)
          .foreach((kb, _) => helper_seat_set_keyboard(seat, kb))

      case ShellEffect.ForwardKeyToClient(_, time, keycode, pressed) =>
        val st: UInt = if pressed then 1.toUInt else 0.toUInt
        helper_seat_keyboard_notify_key(seat, time.toUInt, keycode.toUInt, st)

      // Route pointer focus to the EXACT scene surface under the cursor (toplevel,
      // subsurface, or xdg-popup) instead of always targeting the toplevel root
      // surface. The pure layer tracks focus at toplevel-WindowId granularity, so it
      // cannot tell a toplevel apart from its own popup (e.g. a right-click context
      // menu) — both share one WindowId, so crossing onto a popup emits PointerMotion
      // rather than PointerEnter. Resolving the surface in the shell (and letting
      // wlroots dedup the enter) is the standard tinywl approach and the only way
      // popups receive wl_pointer.enter. Pure protocol forwarding — stays imperative.
      case ShellEffect.PointerEnter(_, _, _) =>
        Pointer.notifyPointerSurface(None)

      // A layer-shell surface (no WindowId) — resolved the same way.
      case ShellEffect.SurfaceEnter(_, _) =>
        Pointer.notifyPointerSurface(None)

      case ShellEffect.PointerMotion(time, _, _) =>
        Pointer.notifyPointerSurface(Some(time))

      case ShellEffect.ClearPointerFocus =>
        helper_seat_pointer_clear_focus(seat)

      case ShellEffect.SetDefaultCursor =>
        helper_xcursor_manager_set_cursor_image(xcursorMgr, c"default", cursor)
        clientCursor = false

      // Pure protocol forwarding — stays imperative.
      case ShellEffect.ForwardPointerButton(time, button, pressed) =>
        helper_seat_pointer_notify_button(seat, time.toUInt, button.toUInt, (if pressed then 1 else 0).toUInt)

      case ShellEffect.MoveWindow(id, x, y) =>
        sceneTreeMap.get(id).foreach { st =>
          helper_scene_node_set_position(st.asInstanceOf[Ptr[WlrSceneNode]], x, y)
        }
        ptrMap.get(id).foreach { toplevel =>
          syncGeometry(id, Rect(x, y, helper_xdg_toplevel_get_width(toplevel), helper_xdg_toplevel_get_height(toplevel)))
        }

      case ShellEffect.ResizeWindow(id, x, y, w, h) =>
        sceneTreeMap.get(id).foreach { st =>
          helper_scene_node_set_position(st.asInstanceOf[Ptr[WlrSceneNode]], x, y)
        }
        ptrMap.get(id).foreach { toplevel =>
          helper_xdg_toplevel_set_size(toplevel, w, h)
        }
        syncGeometry(id, Rect(x, y, w, h))

  /**
   * Record the rect the shell just placed `id` at: the position
   * set on the scene node and the size sent in the configure, not the size
   * the client later commits. Called after the wlroots call at each
   * placement site.
   */
  def syncGeometry(id: WindowId, rect: Rect): Unit =
    val (ns, effs, _) = EventHandler.run(config, wm)(
      InputHandler.handle(InputEvent.WindowGeometryChanged(id, rect))
    )
    commitState(ns)
    effs.foreach(executeEffect)
