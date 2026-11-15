package core.config

import munit.FunSuite

class ScratchSidecarSpec extends FunSuite:
  import ScratchSidecar.*

  private val Regular0600 = 0x8000 | 0x180 // S_IFREG | 0o600

  test("agentui.command: a list of strings") {
    assertEquals(parseCommand("""{"agentui":{"command":["prog","--flag"]}}"""), (Some(List("prog", "--flag")), Nil))
  }

  test("agentui.command: unset, or an agentui section with only the window's keys, is off with no warning") {
    assertEquals(parseCommand("""{}"""), (None, Nil))
    assertEquals(parseCommand("""{"agentui":{"font":"8x16"}}"""), (None, Nil))
  }

  test("agentui.command: a string, an empty list or an empty argument is one warning and off") {
    for bad <- List(""""prog"""", "[]", """["prog",""]""", "[1]") do
      val (cmd, warnings) = parseCommand(s"""{"agentui":{"command":$bad}}""")
      assertEquals(cmd, None, bad)
      assertEquals(warnings.size, 1, bad)
      assert(warnings.head.contains("agentui.command"), warnings.head)
  }

  test("invalid JSON: no command, no warning of its own") {
    assertEquals(parseCommand("{"), (None, Nil))
  }

  test("the overrides file cannot set the command: agentui is foreign to swc's layering") {
    val system = ConfigOverrides.Read("/etc/swc/config.json", Some(Right("""{"agentui":{"command":["system"]}}""")))
    val user   = ConfigOverrides.Read("overrides.json", Some(Right("""{"agentui":{"command":["user"]},"gamma":0.5}""")))
    val json   = ConfigOverrides.layer(system, user).json.getOrElse(fail("no tree"))
    assertEquals(parseCommand(json)._1, Some(List("system")))
  }

  test("pidFilePath: under the runtime dir; no runtime dir, no path") {
    assertEquals(pidFilePath(Some("/run/user/1000")), Some("/run/user/1000/agentica/ui.pid"))
    assertEquals(pidFilePath(None), None)
    assertEquals(pidFilePath(Some("")), None)
  }

  test("pidFileProblem: a regular file of ours, 0600, is trusted") {
    assertEquals(pidFileProblem("p", 1000, Regular0600, 1000), None)
  }

  test("pidFileProblem: another owner, group-writable, world-writable, not a regular file") {
    assert(pidFileProblem("p", 0, Regular0600, 1000).exists(_.contains("owned by uid 0")))
    assert(pidFileProblem("p", 1000, 0x8000 | 0x1b0, 1000).exists(_.contains("writable")))
    assert(pidFileProblem("p", 1000, 0x8000 | 0x182, 1000).exists(_.contains("writable")))
    assert(pidFileProblem("p", 1000, 0xa000 | 0x180, 1000).exists(_.contains("not a regular file")), "symlink")
    assert(pidFileProblem("p", 1000, 0x1000 | 0x180, 1000).exists(_.contains("not a regular file")), "FIFO")
  }

  test("parsePid: one positive decimal, surrounding whitespace allowed") {
    assertEquals(parsePid("1234\n"), Some(1234))
    for bad <- List("", "0", "-1", "+5", "12 34", "abc", "99999999999") do
      assertEquals(parsePid(bad), None, bad)
  }
