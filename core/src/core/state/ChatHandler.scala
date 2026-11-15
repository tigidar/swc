package core.state

import kyo.*
import core.chat.{ChatLayout, ChatLine, ChatRole, ChatState}
import core.input.LauncherInput
import core.widget.{TextField, TextLayout}
import core.ipc.ChatEvent

/**
 * Pure agent-chat overlay handling.
 *
 * The overlay is the launcher with a transcript: [[handleInput]] takes the
 * same [[LauncherInput]] (Character/Backspace edit the prompt, Submit sends
 * it, Cancel closes, Up/Down scroll the transcript). A submit appends the
 * user line and emits `ShellEffect.AgentQuery`; [[handleEvent]] appends the
 * answer for the query in flight. One query is in flight at a time: a submit
 * while one is pending keeps the prompt, and an event for any other id is
 * dropped, so replies land in id order.
 */
object ChatHandler:

  type Effects = Var[CompositorState] & Emit[ShellEffect]

  private def setChat(f: ChatState => ChatState)(using Frame): Unit < Var[CompositorState] =
    Var.update[CompositorState](s => s.copy(chat = f(s.chat))).unit

  /** Open, or close when open. The transcript survives a close. */
  def openChat(using Frame): Unit < Effects =
    for
      s <- Var.get[CompositorState]
      _ <- if s.chat.open then closeChat
           else
             for
               _ <- if s.launcherText.isDefined then LauncherHandler.closeLauncher
                    else ((): Unit < Effects)
               _ <- setChat(_.copy(open = true, scroll = 0))
               _ <- Emit.value(ShellEffect.ShowChat)
             yield ()
    yield ()

  /**
   * A close with a query in flight cancels it — the shell writes
   * `cancel` to the agent and the pending id is cleared, so a late answer is
   * dropped and the next submit goes through.
   */
  def closeChat(using Frame): Unit < Effects =
    for
      s <- Var.get[CompositorState]
      _ <- s.chat.pending match
             case Some(id) => Emit.value(ShellEffect.AgentCancel(id))
             case None     => ((): Unit < Effects)
      _ <- setChat(_.copy(open = false, pending = None))
      _ <- Emit.value(ShellEffect.HideChat)
    yield ()

  /**
   * Session end wipes the harness's credential registry — custody
   * design §4, Q5 "aggressive" (lock, sleep, exit). Only with `agent.socket`
   * set: the registry lives in agentica's daemons, not behind our connection,
   * so closing `agent.sock` would wipe nothing; `agent.wipeCommand`
   * (`agentica-cred rm --all`) is spawned instead, as `SpawnSessionEnd`:
   * the shell's exit waits for it, so it is not killed with the
   * compositor's cgroup before it has queued its work.
   */
  def wipeCredentials(using Frame): Unit < EventHandler.Effects =
    for
      cfg <- Env.get[CompositorConfig]
      _ <- cfg.agent.filter(_.socket.isDefined) match
             case Some(a) => Emit.value(ShellEffect.SpawnSessionEnd(a.wipeCommand))
             case None    => EventHandler.noOp
    yield ()

  /**
   * Every exit of the session — `Super+Shift+Q`, IPC `exit` (what
   * `swc-lock-before-sleep` sends), the idle auto-exit: the wipe, then
   * `TerminateDisplay`.
   */
  def endSession(using Frame): Unit < EventHandler.Effects =
    wipeCredentials.andThen(Emit.value(ShellEffect.TerminateDisplay)).unit

  def handleInput(input: LauncherInput)(using Frame): Boolean < Effects =
    for
      s <- Var.get[CompositorState]
      result <- if !s.chat.open then (false: Boolean < Effects)
        else input match
          case LauncherInput.Character(_) | LauncherInput.Backspace =>
            edit(TextField.atEnd(_).handle(input).buffer)
          case LauncherInput.Submit        => submit.andThen(true)
          case LauncherInput.Cancel        => closeChat.andThen(true)
          case LauncherInput.Up            => scrollBy(1)
          case LauncherInput.Down          => scrollBy(-1)
          // The prompt edits at its end, like the launcher: no cursor to move.
          case LauncherInput.Left | LauncherInput.Right | LauncherInput.Home | LauncherInput.End | LauncherInput.Delete =>
            (true: Boolean < Effects)
    yield result

  /**
   * The IPC `chat` command: open the overlay if closed and submit `text`.
   * Ignored while the session is locked (an open overlay would swallow the
   * lock surface's keys).
   */
  def submitText(text: String)(using Frame): Unit < Effects =
    for
      s <- Var.get[CompositorState]
      _ <- if s.locked then ((): Unit < Effects)
           else
             for
               _ <- if s.chat.open then ((): Unit < Effects) else openChat
               _ <- setChat(_.copy(input = text))
               _ <- submit
             yield ()
    yield ()

  /** An answer from the agent (or the echo) for query `e.id`. */
  def handleEvent(e: ChatEvent)(using Frame): Unit < Effects =
    for
      s <- Var.get[CompositorState]
      _ <- if !s.chat.pending.contains(e.id) then ((): Unit < Effects)
           else
             for
               _ <- setChat(c => answer(c, e))
               _ <- Emit.value(ShellEffect.UpdateChat)
             yield ()
    yield ()

  /**
   * A line from the agent supervisor itself, not from the agent —
   * appended whatever the pending id; `endsQuery` (the agent is gone) also
   * clears it.
   */
  def notice(message: String, endsQuery: Boolean)(using Frame): Unit < Effects =
    for
      _ <- setChat { c =>
             val withLine = c.append(ChatLine(ChatRole.Error, message))
             if endsQuery then withLine.copy(pending = None) else withLine
           }
      _ <- Emit.value(ShellEffect.UpdateChat)
    yield ()

  private def answer(c: ChatState, e: ChatEvent): ChatState = e match
    // Streamed text continues the agent line it started, up to `ChatState.MaxStreamLine`.
    case ChatEvent.Text(_, text, _) => c.transcript.lastOption match
      case Some(ChatLine(ChatRole.Agent, prev)) if prev.length < ChatState.MaxStreamLine =>
        c.copy(transcript = c.transcript.init :+ ChatLine(ChatRole.Agent, prev + text))
      case _ => c.append(ChatLine(ChatRole.Agent, text))
    case ChatEvent.Tool(_, universe, code, _) => c.append(ChatLine(ChatRole.Tool, s"[$universe] $code"))
    case ChatEvent.Result(_, text, _)         => c.append(ChatLine(ChatRole.Tool, s"= $text"))
    case ChatEvent.Done(_, _, _, _)           => c.copy(pending = None)
    case ChatEvent.Error(_, message, _, _)    => c.append(ChatLine(ChatRole.Error, message)).copy(pending = None)
    // The window's word; the overlay has no connector list.
    case ChatEvent.Connectors(_, _, _)        => c
    // The same for the window's session list.
    case ChatEvent.Sessions(_, _, _)          => c

  private def edit(f: String => String)(using Frame): Boolean < Effects =
    for
      _ <- setChat(c => c.copy(input = f(c.input)))
      _ <- Emit.value(ShellEffect.UpdateChat)
    yield true

  private def submit(using Frame): Unit < Effects =
    for
      s <- Var.get[CompositorState]
      c = s.chat
      _ <- if c.input.trim.isEmpty || c.pending.isDefined then ((): Unit < Effects)
           else
             val id = c.nextId
             for
               _ <- setChat(_ => c.append(ChatLine(ChatRole.User, c.input))
                      .copy(input = "", scroll = 0, pending = Some(id), nextId = id + 1))
               _ <- Emit.value(ShellEffect.AgentQuery(id, c.input))
               _ <- Emit.value(ShellEffect.UpdateChat)
             yield ()
    yield ()

  private def scrollBy(delta: Int)(using Frame): Boolean < Effects =
    for
      _ <- setChat { c =>
             val rows = ChatLayout.wrapAll(c.transcript, ChatLayout.Columns).length
             val max  = TextLayout.maxScroll(rows, ChatLayout.Rows - 1)
             c.copy(scroll = math.min(max, math.max(0, c.scroll + delta)))
           }
      _ <- Emit.value(ShellEffect.UpdateChat)
    yield true
