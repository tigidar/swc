package core.chat

import munit.FunSuite

/** The agent supervisor's pure parts. */
class AgentSpec extends FunSuite:

  // ── config ──────────────────────────────────────────────────────────

  test("no agent key is None without a warning: the echo stays") {
    assertEquals(AgentConfig.parse("""{"pointer":{}}"""), (None, Nil))
    assertEquals(AgentConfig.parse("""{"agent":null}"""), (None, Nil))
  }

  test("command and env are read; env is sorted by name") {
    val json = """{"agent":{"command":["bash","/x/fake-agent.sh"],"env":{"Z":"1","A":"two"}}}"""
    assertEquals(AgentConfig.parse(json),
      (Some(AgentConfig(List("bash", "/x/fake-agent.sh"), List("A" -> "two", "Z" -> "1"))), Nil))
    assertEquals(AgentConfig.parse("""{"agent":{"command":["a"]}}"""), (Some(AgentConfig(List("a"))), Nil))
  }

  test("a malformed agent is off with one warning per bad field") {
    assertEquals(AgentConfig.parse("""{"agent":"bash"}"""), (None, List("config: agent \"bash\" is not an object; agent off")))
    assertEquals(AgentConfig.parse("""{"agent":{"command":[]}}""")._2.length, 1)
    assertEquals(AgentConfig.parse("""{"agent":{"command":["a",1]}}""")._1, None)
    // `{}` is the socket default; without XDG_RUNTIME_DIR it is off.
    assertEquals(AgentConfig.parse("""{"agent":{}}""")._2,
      List("config: agent has neither command nor socket and XDG_RUNTIME_DIR is unset; agent off"))
    val (c, w) = AgentConfig.parse("""{"agent":{"command":[""],"env":{"A=B":"x"}}}""")
    assertEquals(c, None)
    assertEquals(w.length, 2)
    assertEquals(AgentConfig.parse("{oops")._1, None)
  }

  // ── Socket ──────────────────────────────────────────────────────────

  private val runtimeDir = Some("/run/user/1000")

  test("agent without command defaults socket to $XDG_RUNTIME_DIR/agentica/agent.sock") {
    assertEquals(AgentConfig.parse("""{"agent":{}}""", runtimeDir),
      (Some(AgentConfig(Nil, socket = Some("/run/user/1000/agentica/agent.sock"))), Nil))
    assertEquals(AgentConfig.parse("""{"agent":{}}""", runtimeDir)._1.map(_.describe),
      Some("socket /run/user/1000/agentica/agent.sock"))
  }

  test("command alone keeps the fork; socket wins over command") {
    assertEquals(AgentConfig.parse("""{"agent":{"command":["a"]}}""", runtimeDir), (Some(AgentConfig(List("a"))), Nil))
    val both = AgentConfig.parse("""{"agent":{"command":["a"],"socket":"/s/agent.sock"}}""", runtimeDir)._1
    assertEquals(both.flatMap(_.socket), Some("/s/agent.sock"))
    assertEquals(both.map(_.describe), Some("socket /s/agent.sock"))
  }

  test("wipeCommand defaults to agentica-cred rm --all and may be set") {
    assertEquals(AgentConfig.parse("""{"agent":{}}""", runtimeDir)._1.map(_.wipeCommand), Some(List("agentica-cred", "rm", "--all")))
    assertEquals(AgentConfig.parse("""{"agent":{"wipeCommand":["/bin/wipe","-a"]}}""", runtimeDir)._1.map(_.wipeCommand),
      Some(List("/bin/wipe", "-a")))
  }

  test("a relative, non-string or over-long socket, or a bad wipeCommand, is off with a warning") {
    assertEquals(AgentConfig.parse("""{"agent":{"socket":"agent.sock"}}""", runtimeDir),
      (None, List("config: agent.socket \"agent.sock\" is not an absolute path; agent off")))
    assertEquals(AgentConfig.parse("""{"agent":{"socket":3}}""", runtimeDir)._1, None)
    val long = "/" + "x" * AgentConfig.MaxSocketPath
    assertEquals(AgentConfig.parse(s"""{"agent":{"socket":"$long"}}""", runtimeDir)._2,
      List(s"config: agent.socket $long is longer than ${AgentConfig.MaxSocketPath} bytes; agent off"))
    assertEquals(AgentConfig.parse("""{"agent":{"wipeCommand":[]}}""", runtimeDir)._2.length, 1)
  }

  test("agent (socket and wipeCommand included) stays system-only: overrides.json cannot set it") {
    assert(core.config.ConfigOverrides.SystemOnly("agent"))
    val (kept, warnings) = core.config.ConfigOverrides.allowed("/o.json",
      core.output.OutputConfig.Json.Obj(Map("agent" -> core.output.OutputConfig.Json.Obj(Map(
        "socket" -> core.output.OutputConfig.Json.Str("/tmp/evil.sock"))))))
    assertEquals(kept, Map.empty)
    assertEquals(warnings, List("config: /o.json: agent is read from /etc/swc/config.json only; ignored"))
  }

  // ── restart back-off ────────────────────────────────────────────────

  test("three restarts fit in 60 s; the fourth is refused and the limit holds until reset") {
    var r = AgentRestarts()
    for t <- List(0L, 1000L, 2000L) do
      val (ok, next) = r.attempt(t)
      assert(ok, t)
      r = next
    val (ok4, r4) = r.attempt(3000L)
    assert(!ok4)
    assert(r4.limited)
    // Past the window the limit still holds: only closing the overlay clears it.
    assert(!r4.attempt(120000L)._1)
    assert(r4.reset.attempt(120000L)._1)
  }

  test("restarts older than the window no longer count") {
    var r = AgentRestarts()
    for t <- List(0L, 1000L, 2000L) do r = r.attempt(t)._2
    val (ok, next) = r.attempt(61000L)
    assert(ok)
    assertEquals(next.times, Vector(2000L, 61000L))
  }

  // ── exit status ─────────────────────────────────────────────────────

  test("exit message: normal exit shows the code, a signal 128 + signal") {
    assertEquals(AgentExit.message(0), "agent exited (status 0)")
    assertEquals(AgentExit.message(3 << 8), "agent exited (status 3)")
    assertEquals(AgentExit.message(127 << 8), "agent exited (status 127)")
    assertEquals(AgentExit.message(9), "agent exited (status 137)")   // SIGKILL
    assertEquals(AgentExit.message(15), "agent exited (status 143)")  // SIGTERM
  }

  // ── line buffer ─────────────────────────────────────────────────────

  test("lines split on \\n across reads; a partial line waits for its newline") {
    val (l1, b1) = AgentLines().feed("""{"a":1}""".getBytes("UTF-8") ++ "\n{\"b\"".getBytes("UTF-8"))
    assertEquals(l1, Vector("""{"a":1}"""))
    val (l2, b2) = b1.feed(":2}\n\n".getBytes("UTF-8"))
    assertEquals(l2, Vector("""{"b":2}"""))
    assertEquals(b2, AgentLines())
  }

  test("a UTF-8 sequence split across two reads decodes whole") {
    val bytes = "ø\n".getBytes("UTF-8")
    val (l1, b1) = AgentLines().feed(bytes.take(1))
    assertEquals(l1, Vector.empty)
    assertEquals(b1.feed(bytes.drop(1))._1, Vector("ø"))
  }

  test("an over-long line is cut at MaxLine instead of growing the buffer") {
    val (lines, rest) = AgentLines().feed(Array.fill[Byte](AgentLines.MaxLine + 5)('x'.toByte))
    assertEquals(lines.map(_.length), Vector(AgentLines.MaxLine))
    assertEquals(rest.partial.length, 5)
  }
