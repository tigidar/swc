package core.plugin

import munit.ScalaCheckSuite
import org.scalacheck.Prop.*
import org.scalacheck.Gen

class ProcfsReadSpec extends ScalaCheckSuite:

  private val all = ProcFile.values.toSet

  test("each case maps to its fixed path; mountinfo is strut's own"):
    assertEquals(ProcFile.values.toList.map(ProcFile.path), List(
      "/proc/stat", "/proc/meminfo", "/proc/loadavg", "/proc/uptime",
      "/proc/swaps", "/proc/diskstats", "/proc/self/mountinfo"))

  test("an allowed file is read from its path"):
    var asked = List.empty[String]
    val r = ProcfsRead.answer("loadavg", all, p => { asked :+= p; Some("1.24 1.16 1.15 1/428 18494\n") })
    assertEquals(r, Right("1.24 1.16 1.15 1/428 18494\n"))
    assertEquals(asked, List("/proc/loadavg"))

  test("a file outside the policy is 'not allowed' and nothing is read"):
    var asked = List.empty[String]
    val r = ProcfsRead.answer("loadavg", Set(ProcFile.Stat), p => { asked :+= p; Some("x") })
    assertEquals(r, Left("not allowed"))
    assertEquals(asked, Nil)

  test("a failed read is 'unreadable'"):
    assertEquals(ProcfsRead.answer("swaps", all, _ => None), Left("unreadable"))

  test("a name outside the enum is refused without a read"):
    List("environ", "self/environ", "../etc/passwd", "", "Loadavg").foreach { n =>
      assertEquals(ProcfsRead.answer(n, all, _ => fail(s"read for '$n'")), Left("not allowed"), n)
    }

  test("the log line names the file and the error"):
    assertEquals(ProcfsRead.logLine("loadavg", ProcfsRead.NotAllowed), "procfs loadavg: not allowed")

  property("answer reads exactly when the file is allowed, and only ProcFile.path"):
    forAll(Gen.oneOf(ProcFile.values.toSeq), Gen.someOf(ProcFile.values.toSeq).map(_.toSet)) { (f, allow) =>
      var asked = List.empty[String]
      val r = ProcfsRead.answer(ProcFile.name(f), allow, p => { asked :+= p; Some(p) })
      if allow.contains(f) then
        assertEquals(r, Right(ProcFile.path(f)))
        assertEquals(asked, List(ProcFile.path(f)))
      else
        assertEquals(r, Left(ProcfsRead.NotAllowed))
        assertEquals(asked, Nil)
    }
