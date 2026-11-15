package core.ipc

import kyo.*
import swc.ipc.*
import core.windows.{WindowId, WindowList, FocusModel}
import core.state.{CompositorState, CompositorConfig, ShellEffect, EventHandler, OutputHandler, WorkspaceHandler, TilingHandler, ChatHandler, IdleHandler, ScratchHandler}
import core.output.{OutputId, WorkspaceId}
import core.geometry.Rect

/**
 * Pure IPC dispatch using Kyo effects.
 *
 * Reads config via [[Env]] and compositor state via [[Var]], emits [[ShellEffect]]s via [[Emit]],
 * and returns an [[IpcResponse]].
 */
object IpcDispatch:

  /** Pure projection of [[CompositorState]] to the status-bar wire shape.
    * Shared by `get-status` (one-shot) and `subscribe` (first frame, then
    * [[core.ipc.IpcDispatch]]'s caller re-derives it on every change — see
    * `IpcServer.statusChanged` in the compositor shell).
    */
  /** The `Err` text for a workspace number outside 1-9. */
  def workspaceOutOfRange(n: Int): String = s"workspace must be 1-9, got $n"

  def statusOf(s: CompositorState): StatusResponse =
    val infos = s.outputOrder.flatMap { oid =>
      s.outputs.get(oid).map { out =>
        val occupied = out.workspaces.collect {
          case (wsId, ws) if ws.windows.ordered.nonEmpty => WorkspaceId.value(wsId)
        }.toList.sorted
        val focusedTitle = out.active.focus.focused
          .flatMap(wid => out.active.windows.get(wid))
          .flatMap(_.title)
        OutputStatusInfo(
          name               = OutputId.value(oid),
          focused            = s.focusedOutput.contains(oid),
          activeWorkspace    = WorkspaceId.value(out.activeWorkspace),
          occupiedWorkspaces = occupied,
          focusedWindowTitle = focusedTitle,
          layout             = out.active.layout.name
        )
      }
    }
    val agent = s.scratch match
      case slot if slot.window.isEmpty => AgentView.Absent
      case slot if slot.shown          => AgentView.Shown
      case _                           => AgentView.Hidden
    StatusResponse(infos, Some(agent))

  def dispatch(cmd: IpcCommand)(using Frame): IpcResponse < (Env[CompositorConfig] & Var[CompositorState] & Emit[ShellEffect]) =
    cmd match

      case ListWindows =>
        for
          s <- Var.get[CompositorState]
          infos = s.outputs.values.toList.flatMap { out =>
            out.workspaces.values.toList.flatMap { ws =>
              ws.windows.ordered.flatMap { id =>
                ws.windows.get(id).map { state =>
                  WindowInfo(
                    id       = WindowId.value(state.id),
                    title    = state.title.getOrElse(""),
                    appId    = state.appId.getOrElse(""),
                    mapped   = state.mapped,
                    urgent   = state.urgent,
                    geometry =
                      if !state.mapped || state.geometry == Rect(0, 0, 0, 0) then None
                      else Some(RectInfo(state.geometry.x, state.geometry.y, state.geometry.w, state.geometry.h))
                  )
                }
              }
            }
          }
        yield WindowsListed(infos)

      case GetFocused =>
        Var.get[CompositorState].map { s =>
          FocusedWindow(s.activeFocusModel.focused.map(WindowId.value))
        }

      case CloseFocused =>
        for
          s <- Var.get[CompositorState]
          _ <- s.activeFocusModel.focused match
                 case Some(id) => Emit.value(ShellEffect.CloseWindow(id))
                 case None     => EventHandler.noOp
        yield Ok

      case Exit =>
        // Also `swc-lock-before-sleep`'s path; wipes the agent's credentials.
        ChatHandler.endSession.andThen(Ok)

      case Spawn(args) =>
        Emit.value(ShellEffect.SpawnProcess(args)).andThen(Ok)

      case LayoutSetMasterRatio(ratio) =>
        TilingHandler.setMasterRatio(ratio).andThen(Ok)

      case LayoutSetMasterCount(count) =>
        TilingHandler.setMasterCount(count).andThen(Ok)

      // ── Output commands ──────────────────────────────────────────

      case ListOutputs =>
        for
          s <- Var.get[CompositorState]
          infos = s.outputOrder.flatMap { oid =>
            s.outputs.get(oid).map { out =>
              OutputInfoResponse(
                name            = OutputId.value(oid),
                width           = out.width,
                height          = out.height,
                layoutX         = out.layoutX,
                layoutY         = out.layoutY,
                activeWorkspace = WorkspaceId.value(out.activeWorkspace),
                focused         = s.focusedOutput.contains(oid),
                layout          = out.active.layout.name,
                usableArea      = RectInfo(out.usableArea.x, out.usableArea.y, out.usableArea.w, out.usableArea.h)
              )
            }
          }
        yield OutputsListed(infos)

      case GetFocusedOutput =>
        Var.get[CompositorState].map { s =>
          FocusedOutputResponse(s.focusedOutput.map(OutputId.value))
        }

      case FocusOutputCmd(index) =>
        OutputHandler.focusOutputByIndex(index).andThen(Ok)

      case MoveToOutputCmd(index) =>
        WorkspaceHandler.moveWindowToOutputByIndex(index).andThen(Ok)

      // ── Workspace commands ───────────────────────────────────────

      // The number comes from a client; outside 1-9 is an Err with
      // the state untouched, never WorkspaceId.apply's require.
      case SwitchWorkspaceCmd(ws) =>
        WorkspaceId.from(ws) match
          case Some(id) => WorkspaceHandler.switchWorkspace(id).andThen(Ok)
          case None     => Err(workspaceOutOfRange(ws))

      case MoveToWorkspaceCmd(ws) =>
        WorkspaceId.from(ws) match
          case Some(id) => WorkspaceHandler.moveWindowToWorkspace(id).andThen(Ok)
          case None     => Err(workspaceOutOfRange(ws))

      // ── Gamma control ─────────────────────────────────────────────

      case GammaSet(value) =>
        val clamped = Math.max(0.1f, Math.min(1.0f, value))
        for
          s <- Var.get[CompositorState]
          _ <- Var.set(s.copy(gammaFactor = clamped))
          _ <- Emit.value(ShellEffect.SetGamma(clamped))
        yield Ok

      case GammaResetCmd =>
        for
          s <- Var.get[CompositorState]
          _ <- Var.set(s.copy(gammaFactor = 1.0f))
          _ <- Emit.value(ShellEffect.SetGamma(1.0f))
        yield Ok

      // ── Status bar ───────────────────────────────────────────────

      case GetStatus =>
        Var.get[CompositorState].map(statusOf)

      // Same first frame as GetStatus; IpcServer keeps the
      // connection open afterwards and pushes one on every change.
      case Subscribe =>
        Var.get[CompositorState].map(statusOf)

      // ── Runtime configuration ─────────────────────────────────────

      case SetIdleTimeout(seconds) =>
        // Saturating clamp: IdleHandler.timeoutMs disables on <= 0
        // and caps at MaxTimeoutSeconds * 1000, instead of overflowing Long or
        // wrapping past Int.MaxValue at the shell's wl_event_source_timer_update.
        // The shell owns the CompositorConfig var and the wl idle timer, so we
        // hand it the value as a ShellEffect rather than mutating config here.
        val ms = IdleHandler.timeoutMs(seconds)
        Emit.value(ShellEffect.SetIdleTimeout(ms)).andThen(Ok)

      case SetScreenOffTimeout(seconds) =>
        // Same shell-owned-config pattern and saturating clamp as SetIdleTimeout.
        val ms = IdleHandler.timeoutMs(seconds)
        Emit.value(ShellEffect.SetScreenOffTimeout(ms)).andThen(Ok)

      // ── Display ──────────────────────────────────────────────────

      case ScreenCycle(seconds) =>
        // The shell owns the outputs and the wl timer; the core only
        // picks the off time. screenOff and the idle timers are left alone.
        // Saturating clamp: same IdleHandler.timeoutMs as
        // SetIdleTimeout/SetScreenOffTimeout, instead of overflowing Long.
        Env.get[CompositorConfig].map { cfg =>
          val ms = IdleHandler.timeoutMs(seconds.getOrElse(cfg.screenCycleOffSeconds))
          Emit.value(ShellEffect.ScreenCycle(ms)).andThen(Ok)
        }

      // ── Configuration ────────────────────────────────────────────

      case ReloadConfigCmd =>
        // The shell reads the file and owns the outputs; a parse
        // error is logged there and keeps the running configuration.
        Emit.value(ShellEffect.ReloadConfig).andThen(Ok)

      // ── Agent chat ───────────────────────────────────────────────

      case Chat(text) =>
        // The headless check's driver (no keyboard there).
        ChatHandler.submitText(text).andThen(Ok)

      case AgentToggle =>
        // The transition of `Super+A`; while locked, a no-op that replies ok.
        ScratchHandler.toggle.andThen(Ok)
