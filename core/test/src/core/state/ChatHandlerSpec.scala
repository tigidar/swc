package core.state

import munit.FunSuite
import kyo.*
import core.chat.{ChatLayout, ChatLine, ChatRole, ChatState}
import core.input.*
import core.ipc.{AgentCodec, ChatEvent}

/** The agent chat overlay's pure side. */
class ChatHandlerSpec extends FunSuite with StateHarness:

  private def open: CompositorState =
    run(stateWithOutput)(ChatHandler.openChat)._1

  private def typed(s: CompositorState, text: String): CompositorState =
    text.foldLeft(s)((st, ch) => run(st)(ChatHandler.handleInput(LauncherInput.Character(ch)))._1)

  private def submit(s: CompositorState) =
    run(s)(ChatHandler.handleInput(LauncherInput.Submit))

  private def event(s: CompositorState, e: ChatEvent) =
    run(s)(InputHandler.handle(InputEvent.Chat(e)))

  private def streamed(deltas: Seq[String]): CompositorState =
    val waiting = submit(typed(open, "hi"))._1
    val id = waiting.chat.pending.get
    deltas.foldLeft(waiting)((st, d) => event(st, ChatEvent.Text(id, d))._1)

  private def agentLines(s: CompositorState): Vector[String] =
    s.chat.transcript.collect { case ChatLine(ChatRole.Agent, t) => t }

  test("Text deltas past MaxStreamLine give more than one agent line, none over the limit plus a delta, no text lost") {
    val deltas = (0 until 300).map(i => f"$i%04d" * 500) // 2000 chars each, 600000 in all
    val lines = agentLines(streamed(deltas))
    assert(lines.length > 1, lines.map(_.length))
    assert(lines.forall(_.length <= ChatState.MaxStreamLine + 2000), lines.map(_.length))
    assertEquals(lines.mkString, deltas.mkString)
  }

  test("a delta that reaches MaxStreamLine exactly ends the line; a delta under it does not") {
    val full = "x" * ChatState.MaxStreamLine
    assertEquals(agentLines(streamed(Seq("x" * (ChatState.MaxStreamLine - 1), "y"))).map(_.length), Vector(ChatState.MaxStreamLine))
    assertEquals(agentLines(streamed(Seq(full, "y"))), Vector(full, "y"))
  }

  test("a stream past TranscriptCap.MaxBytes keeps the bytes under the cap plus one line, and the newest text") {
    val delta = "abcdefgh" * 1000 // 8000 bytes
    val total = core.chat.TranscriptCap.MaxBytes * 2
    val st = streamed(Seq.fill(total / delta.length)(delta))
    val kept = st.chat.transcript.map(_.text.getBytes("UTF-8").length.toLong).sum
    assert(kept <= core.chat.TranscriptCap.MaxBytes + ChatState.MaxStreamLine + delta.length, kept)
    assert(st.chat.dropped > 0L)
    assert(st.chat.transcript.last.text.endsWith(delta))
    assertEquals(st.chat.pending, Some(0L))
  }

  test("a connectors line produces no transcript line and leaves the query pending, whatever its id") {
    val waiting = submit(typed(open, "hi"))._1
    val id = waiting.chat.pending.get
    val after = event(waiting, ChatEvent.Connectors(id, Nil))._1
    assertEquals(after.chat.transcript, waiting.chat.transcript)
    assertEquals(after.chat.pending, Some(id))
    assertEquals(event(waiting, ChatEvent.Connectors(id + 1, Nil))._1.chat, waiting.chat)
  }

  test("a sessions line produces no transcript line and leaves the query pending, whatever its id") {
    val waiting = submit(typed(open, "hi"))._1
    val id = waiting.chat.pending.get
    val after = event(waiting, ChatEvent.Sessions(id, Nil))._1
    assertEquals(after.chat.transcript, waiting.chat.transcript)
    assertEquals(after.chat.pending, Some(id))
    assertEquals(event(waiting, ChatEvent.Sessions(id + 1, Nil))._1.chat, waiting.chat)
    val line = """{"type":"sessions","id":-4,"items":[{"id":"s-1","connector":"fake","title":"t","state":"idle","usage":{"prompt":0,"completion":0}}]}"""
    val parsed = AgentCodec.parseEvent(line).toOption.get
    assertEquals(event(waiting, parsed)._1.chat, waiting.chat)
  }

  test("openChat opens and emits ShowChat; a second openChat closes") {
    val (s1, e1, _) = run(stateWithOutput)(ChatHandler.openChat)
    assert(s1.chat.open)
    assertEquals(e1.toSeq, Seq(ShellEffect.ShowChat))
    val (s2, e2, _) = run(s1)(ChatHandler.openChat)
    assert(!s2.chat.open)
    assertEquals(e2.toSeq, Seq(ShellEffect.HideChat))
  }

  test("openChat closes an open launcher") {
    val (s1, e1, _) = run(stateWithOutput.copy(launcherText = Some("fo")))(ChatHandler.openChat)
    assertEquals(s1.launcherText, None)
    assertEquals(e1.toSeq, Seq(ShellEffect.HideLauncher, ShellEffect.ShowChat))
  }

  test("characters and backspace edit the prompt and re-raster") {
    val s1 = typed(open, "hey")
    assertEquals(s1.chat.input, "hey")
    val (s2, e2, handled) = run(s1)(ChatHandler.handleInput(LauncherInput.Backspace))
    assertEquals(s2.chat.input, "he")
    assert(handled)
    assertEquals(e2.toSeq, Seq(ShellEffect.UpdateChat))
  }

  test("input while closed is not handled") {
    val (s1, e1, handled) = run(stateWithOutput)(ChatHandler.handleInput(LauncherInput.Character('x')))
    assert(!handled)
    assertEquals(s1.chat, ChatState.empty)
    assert(e1.isEmpty)
  }

  test("submit appends the user line, emits AgentQuery and clears the prompt") {
    val (s1, e1, _) = submit(typed(open, "hello"))
    assertEquals(s1.chat.transcript, Vector(ChatLine(ChatRole.User, "hello")))
    assertEquals(s1.chat.input, "")
    assertEquals(s1.chat.pending, Some(0L))
    assertEquals(s1.chat.nextId, 1L)
    assertEquals(e1.toSeq, Seq(ShellEffect.AgentQuery(0L, "hello"), ShellEffect.UpdateChat))
  }

  test("submit of a blank prompt does nothing") {
    val (s1, e1, handled) = submit(typed(open, "  "))
    assert(handled)
    assertEquals(s1.chat.transcript, Vector.empty)
    assert(e1.isEmpty)
  }

  test("submit while a query is pending keeps the prompt and emits nothing") {
    val s1 = submit(typed(open, "one"))._1
    val (s2, e2, _) = submit(typed(s1, "two"))
    assertEquals(s2.chat.input, "two")
    assertEquals(s2.chat.transcript.length, 1)
    assert(e2.isEmpty)
  }

  test("the echo's Text then Done append the agent line and end the query") {
    val s1 = submit(typed(open, "hello"))._1
    val (s2, e2, _) = event(s1, ChatEvent.Text(0L, "echo: hello"))
    assertEquals(s2.chat.transcript.last, ChatLine(ChatRole.Agent, "echo: hello"))
    assertEquals(e2.toSeq, Seq(ShellEffect.UpdateChat))
    val (s3, _, _) = event(s2, ChatEvent.Done(0L, 0L, 0L))
    assertEquals(s3.chat.pending, None)
  }

  test("replies append in id order across queries") {
    var s = open
    for (q, id) <- List("a", "b", "c").zipWithIndex do
      s = submit(typed(s, q))._1
      s = event(s, ChatEvent.Text(id.toLong, s"echo: $q"))._1
      s = event(s, ChatEvent.Done(id.toLong, 1L, 2L))._1
    assertEquals(s.chat.transcript.map(_.text),
      Vector("a", "echo: a", "b", "echo: b", "c", "echo: c"))
  }

  test("repeated Text streams into one agent line") {
    var s = submit(typed(open, "q"))._1
    s = event(s, ChatEvent.Text(0L, "par"))._1
    s = event(s, ChatEvent.Text(0L, "tial"))._1
    assertEquals(s.chat.transcript, Vector(ChatLine(ChatRole.User, "q"), ChatLine(ChatRole.Agent, "partial")))
  }

  test("tool, result and error lines carry their roles; error ends the query") {
    var s = submit(typed(open, "q"))._1
    s = event(s, ChatEvent.Tool(0L, "swc", "list()"))._1
    s = event(s, ChatEvent.Result(0L, "[]"))._1
    s = event(s, ChatEvent.Error(0L, "boom"))._1
    assertEquals(s.chat.transcript.drop(1), Vector(
      ChatLine(ChatRole.Tool, "[swc] list()"), ChatLine(ChatRole.Tool, "= []"), ChatLine(ChatRole.Error, "boom")))
    assertEquals(s.chat.pending, None)
  }

  test("a reply for an unknown id is dropped") {
    val s1 = submit(typed(open, "hello"))._1
    val (s2, e2, _) = event(s1, ChatEvent.Text(7L, "stray"))
    assertEquals(s2.chat, s1.chat)
    assert(e2.isEmpty)
    // ... and so is one for an id already done
    val s3 = event(event(s1, ChatEvent.Text(0L, "x"))._1, ChatEvent.Done(0L, 0L, 0L))._1
    assertEquals(event(s3, ChatEvent.Text(0L, "late"))._1.chat, s3.chat)
  }

  test("the transcript keeps the last 2 000 lines (the TranscriptView cap)") {
    val many = (1 to 2050).map(i => ChatLine(ChatRole.Agent, s"l$i")).toVector
    val s0 = open.copy(chat = open.chat.copy(transcript = many.take(1999) ))
    val s1 = submit(typed(s0, "x"))._1
    assertEquals(s1.chat.transcript.length, 2000)
    val s2 = s1.copy(chat = many.foldLeft(s1.chat)(_.append(_)))
    assertEquals(s2.chat.transcript.length, ChatState.MaxLines)
    assertEquals(s2.chat.transcript.head.text, "l51")
    assertEquals(s2.chat.transcript.last.text, "l2050")
  }

  test("Up/Down scroll within the wrapped transcript") {
    val lines = (1 to 30).map(i => ChatLine(ChatRole.Agent, s"l$i")).toVector
    val s0 = open.copy(chat = open.chat.copy(transcript = lines))
    val up = (1 to 20).foldLeft(s0)((s, _) => run(s)(ChatHandler.handleInput(LauncherInput.Up))._1)
    assertEquals(up.chat.scroll, 30 - (ChatLayout.Rows - 1)) // clamped at the top
    val down = run(up)(ChatHandler.handleInput(LauncherInput.Down))._1
    assertEquals(down.chat.scroll, up.chat.scroll - 1)
    val bottom = run(s0)(ChatHandler.handleInput(LauncherInput.Down))._1
    assertEquals(bottom.chat.scroll, 0)
  }

  test("Escape closes, keeping the transcript") {
    val s1 = event(event(submit(typed(open, "hello"))._1, ChatEvent.Text(0L, "hi"))._1, ChatEvent.Done(0L, 0L, 0L))._1
    val (s2, e2, _) = run(s1)(ChatHandler.handleInput(LauncherInput.Cancel))
    assert(!s2.chat.open)
    assertEquals(s2.chat.transcript, s1.chat.transcript)
    assertEquals(e2.toSeq, Seq(ShellEffect.HideChat))
  }

  test("Escape while a query is pending emits AgentCancel and clears the pending id") {
    val s1 = submit(typed(open, "hello"))._1
    assertEquals(s1.chat.pending, Some(0L))
    val (s2, e2, _) = run(s1)(ChatHandler.handleInput(LauncherInput.Cancel))
    assert(!s2.chat.open)
    assertEquals(s2.chat.pending, None)
    assertEquals(s2.chat.transcript, s1.chat.transcript)
    assertEquals(e2.toSeq, Seq(ShellEffect.AgentCancel(0L), ShellEffect.HideChat))
    // The cancelled query's late answer is dropped; the next submit goes out as id 1.
    assertEquals(event(s2, ChatEvent.Text(0L, "late"))._1.chat, s2.chat)
    val (s3, e3, _) = submit(typed(run(s2)(ChatHandler.openChat)._1, "next"))
    assert(e3.toSeq.contains(ShellEffect.AgentQuery(1L, "next")), e3)
    assertEquals(s3.chat.pending, Some(1L))
  }

  test("an agent notice appends an error line; endsQuery clears the pending id") {
    val s1 = submit(typed(open, "hello"))._1
    val (s2, e2, _) = run(s1)(InputHandler.handle(InputEvent.AgentNotice("agent: undecodable line", endsQuery = false)))
    assertEquals(s2.chat.transcript.last, ChatLine(ChatRole.Error, "agent: undecodable line"))
    assertEquals(s2.chat.pending, Some(0L))
    assertEquals(e2.toSeq, Seq(ShellEffect.UpdateChat))
    val (s3, _, _) = run(s2)(InputHandler.handle(InputEvent.AgentNotice("agent exited (status 137)", endsQuery = true)))
    assertEquals(s3.chat.transcript.last, ChatLine(ChatRole.Error, "agent exited (status 137)"))
    assertEquals(s3.chat.pending, None)
    // With no query in flight the line is still shown.
    val (s4, _, _) = run(open)(InputHandler.handle(InputEvent.AgentNotice("agent exited (status 0)", endsQuery = true)))
    assertEquals(s4.chat.transcript, Vector(ChatLine(ChatRole.Error, "agent exited (status 0)")))
  }

  test("Super+A on an empty slot opens; the opening chord is not typed into the prompt") {
    val press = InputEvent.KeyPress(KeyboardId("kb"), KeySym(0x0061), KeySym(0x0061), Modifiers.Super, 38, 1L)
    val (s1, e1, _) = run(stateWithOutput)(InputHandler.handleKey(press, Some(LauncherInput.Character('a'))))
    assert(s1.chat.open)
    assertEquals(s1.chat.input, "")
    assert(!e1.toSeq.exists(_.isInstanceOf[ShellEffect.ForwardKeyToClient]))
  }

  test("while open, keys are swallowed and fed to the chat") {
    val press = InputEvent.KeyPress(KeyboardId("kb"), KeySym(0x0062), KeySym(0x0062), Modifiers.None, 56, 2L)
    val (s1, e1, _) = run(open)(InputHandler.handleKey(press, Some(LauncherInput.Character('b'))))
    assertEquals(s1.chat.input, "b")
    assert(!e1.toSeq.exists(_.isInstanceOf[ShellEffect.ForwardKeyToClient]))
  }

  test("Escape via handleKey closes the chat") {
    val press = InputEvent.KeyPress(KeyboardId("kb"), KeySym(0xff1b), KeySym(0xff1b), Modifiers.None, 9, 2L)
    val (s1, _, _) = run(open)(InputHandler.handleKey(press, Some(LauncherInput.Cancel)))
    assert(!s1.chat.open)
  }

  test("the session lock closes the chat") {
    val (s1, e1, _) = run(open)(SessionLockHandler.lock)
    assert(!s1.chat.open)
    assert(e1.toSeq.contains(ShellEffect.HideChat))
    assert(!SessionLockHandler.allowedWhileLocked(ShellEffect.ShowChat))
  }

  test("IPC chat opens if closed and submits; ignored while locked") {
    val (s1, e1, _) = run(stateWithOutput)(ChatHandler.submitText("hello"))
    assert(s1.chat.open)
    assertEquals(s1.chat.transcript, Vector(ChatLine(ChatRole.User, "hello")))
    assertEquals(e1.toSeq, Seq(ShellEffect.ShowChat, ShellEffect.AgentQuery(0L, "hello"), ShellEffect.UpdateChat))
    val (s2, e2, _) = run(stateWithOutput.copy(locked = true))(ChatHandler.submitText("hello"))
    assert(!s2.chat.open)
    assert(e2.isEmpty)
  }

  test("Up/Down map from their keysyms; the launcher ignores them") {
    assertEquals(LauncherInput.fromKeySym(KeySym(0xff52), 0), Some(LauncherInput.Up))
    assertEquals(LauncherInput.fromKeySym(KeySym(0xff54), 0), Some(LauncherInput.Down))
    val s0 = stateWithOutput.copy(launcherText = Some("fo"))
    val (s1, e1, _) = run(s0)(LauncherHandler.handleInput(LauncherInput.Up))
    assertEquals(s1.launcherText, Some("fo"))
    assert(e1.isEmpty)
  }

/** Session end wipes the agent's credentials when `agent.socket` is set. */
class SessionEndWipeSpec extends FunSuite with StateHarness:

  private val socketCfg = cfg.copy(agent = Some(core.chat.AgentConfig(Nil, socket = Some("/run/user/1000/agentica/agent.sock"))))
  private val forkCfg   = cfg.copy(agent = Some(core.chat.AgentConfig(List("bash", "fake-agent.sh"))))
  private val wipe      = ShellEffect.SpawnSessionEnd(List("agentica-cred", "rm", "--all"))

  private def effects[A](c: CompositorConfig, s: CompositorState = stateWithOutput)(p: A < EventHandler.Effects) =
    EventHandler.run(c, s)(p)._2.toSeq

  test("Super+Shift+Q: the wipe, then TerminateDisplay") {
    assertEquals(effects(socketCfg)(KeyActionHandler.perform(ExitCompositor)), Seq(wipe, ShellEffect.TerminateDisplay))
  }

  test("IPC exit (swc-lock-before-sleep's path) wipes too") {
    assertEquals(effects(socketCfg)(core.ipc.IpcDispatch.dispatch(swc.ipc.Exit)), Seq(wipe, ShellEffect.TerminateDisplay))
  }

  test("the idle auto-exit wipes") {
    val c = socketCfg.copy(idleTimeoutMs = 1000L)
    val s = CompositorState.empty.copy(lastActivityMs = 5000L)
    assertEquals(effects(c, s)(IdleHandler.checkIdle(nowMs = 7000L)), Seq(wipe, ShellEffect.TerminateDisplay))
  }

  test("an accepted session lock wipes after SessionLocked; a refused one does not") {
    val (locked, e1, accepted) = EventHandler.run(socketCfg, stateWithOutput)(SessionLockHandler.lock)
    assert(accepted)
    assertEquals(e1.toSeq, Seq(ShellEffect.SessionLocked, wipe))
    assert(SessionLockHandler.allowedWhileLocked(wipe))
    val (_, e2, again) = EventHandler.run(socketCfg, locked)(SessionLockHandler.lock)
    assert(!again)
    assertEquals(e2.toSeq, Seq.empty)
  }

  test("a configured wipeCommand is the one spawned") {
    val c = socketCfg.copy(agent = socketCfg.agent.map(_.copy(wipeCommand = List("/bin/wipe", "-a"))))
    assertEquals(effects(c)(ChatHandler.endSession), Seq(ShellEffect.SpawnSessionEnd(List("/bin/wipe", "-a")), ShellEffect.TerminateDisplay))
  }

  test("no wipe without a socket: the fork fallback and the echo exit as before") {
    assertEquals(effects(forkCfg)(KeyActionHandler.perform(ExitCompositor)), Seq(ShellEffect.TerminateDisplay))
    assertEquals(effects(cfg)(KeyActionHandler.perform(ExitCompositor)), Seq(ShellEffect.TerminateDisplay))
    assertEquals(effects(forkCfg)(SessionLockHandler.lock), Seq(ShellEffect.SessionLocked))
  }
