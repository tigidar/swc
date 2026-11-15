package core.plugin

import munit.ScalaCheckSuite
import org.scalacheck.Prop.*
import org.scalacheck.Gen

class PreopenPolicySpec extends ScalaCheckSuite:

  private val rt   = Some("/run/user/1000")
  private val home = Some("/home/ana")

  private def check(host: String, guest: String = "/g") = PreopenPolicy.check(Preopen(host, guest), rt, home)

  private def refused(host: String, guest: String = "/g"): String =
    check(host, guest).swap.getOrElse(fail(s"$host accepted"))

  test("a sysfs grant is accepted"):
    assertEquals(check("/sys"), Right(()))
    assertEquals(check("/sys/class/thermal", "/sys/class/thermal"), Right(()))

  test("/ is refused"):
    assert(refused("/").contains("whole filesystem"))
    assert(refused("//").contains("whole filesystem"))

  test("a relative host path is refused"):
    assert(refused("sys/class").contains("not an absolute path"))

  test("a relative guest path is refused"):
    assert(refused("/sys", "sys").contains("guest sys: not an absolute path"))

  test("$XDG_RUNTIME_DIR itself is refused, trailing slash or not"):
    assert(refused("/run/user/1000").contains("is $XDG_RUNTIME_DIR"))
    assert(refused("/run/user/1000/").contains("is $XDG_RUNTIME_DIR"))

  test("a path under $XDG_RUNTIME_DIR is refused"):
    assert(refused("/run/user/1000/swc").contains("under $XDG_RUNTIME_DIR"))

  test("ancestors of $XDG_RUNTIME_DIR are refused"):
    assert(refused("/run").contains("contains $XDG_RUNTIME_DIR"))
    assert(refused("/run/user").contains("contains $XDG_RUNTIME_DIR"))

  test("a sibling sharing a string prefix is not an ancestor"):
    val mntRt = Some("/mnt/user/1000")
    assertEquals(PreopenPolicy.check(Preopen("/mnt/user/10", "/g"), mntRt, home), Right(()))
    assertEquals(PreopenPolicy.check(Preopen("/mnt/user/10000", "/g"), mntRt, home), Right(()))

  test("no runtime dir: only the other rules apply"):
    assertEquals(PreopenPolicy.check(Preopen("/opt/plugin", "/opt/plugin"), None, home), Right(()))

  test("/proc and its per-process subtrees are refused (Note: deny)"):
    assert(refused("/proc").contains("environ"))
    assert(refused("/proc/self").contains("environ"))
    assert(refused("/proc/1234/fd").contains("environ"))
    assertEquals(check("/proc/pressure"), Right(()))

  test("a symlink is judged where the caller resolved it"):
    // `/opt/rt -> /run/user/1000`: realpath gives the runtime dir, refused;
    // the unresolved link text alone would pass, hence the caller resolves first.
    assert(refused("/run/user/1000").contains("$XDG_RUNTIME_DIR"))
    assertEquals(check("/opt/rt"), Right(()))

  test("$HOME, its ancestors and its descendants are refused"):
    assert(refused("/home/ana").contains("$HOME"))
    assert(refused("/home").contains("$HOME"))
    assert(refused("/home/ana/x").contains("$HOME"))
    assertEquals(check("/sys"), Right(()))

  test("/dev and /etc are refused"):
    assert(refused("/dev").contains("denied"))
    assert(refused("/dev/input").contains("denied"))
    assert(refused("/etc").contains("denied"))
    assert(refused("/etc/os-release").contains("denied"))

  test("/run (and so /run/user) is refused even without a configured runtime dir"):
    assert(PreopenPolicy.check(Preopen("/run", "/g"), None, home).swap.getOrElse(fail("/run accepted")).contains("denied"))
    assert(PreopenPolicy.check(Preopen("/run/user", "/g"), None, home).swap.getOrElse(fail("/run/user accepted")).contains("denied"))
    // under the fixture's $XDG_RUNTIME_DIR (/run/user/1000), the more specific reason wins:
    assert(refused("/run").contains("$XDG_RUNTIME_DIR"))
    assert(refused("/run/user").contains("$XDG_RUNTIME_DIR"))

  test("the readonly default grant is the measured-safe set"):
    assertEquals(PreopenPolicy.ReadonlyDefault, List(
      Preopen("/sys", "/sys"),
      Preopen("/proc/pressure", "/proc/pressure"),
      Preopen("/proc/asound", "/proc/asound"),
      Preopen("/proc/sys/kernel", "/proc/sys/kernel")
    ))
    PreopenPolicy.ReadonlyDefault.foreach(p => assertEquals(check(p.host, p.guest), Right(())))

  test("a symlinked deny-listed path is judged where the caller resolved it"):
    // `/tmp/sys -> /proc`: realpath gives `/proc`, refused; the unresolved
    // link text alone would pass, hence the caller resolves first.
    assert(refused("/proc").contains("environ"))
    assertEquals(check("/tmp/sys"), Right(()))

  test("the grant line carries the read-only perms passed to wasi_config_preopen_dir"):
    assertEquals(PreopenPolicy.FsMutable, false)
    assertEquals(PreopenPolicy.grantLine(Preopen("/tmp/t", "/sys/class/thermal")), "preopen /tmp/t -> /sys/class/thermal ro")

  private val segment = Gen.oneOf("run", "user", "1000", "100", "sys", "proc", "home", "x", "")
  private val absPath = Gen.choose(0, 5).flatMap(n => Gen.listOfN(n, segment)).map(s => "/" + s.mkString("/"))

  property("accepted ⇒ neither ancestor of nor under the runtime dir, by path components"):
    forAll(absPath, absPath) { (host, runtime) =>
      val r = PreopenPolicy.normalize(runtime)
      val h = PreopenPolicy.normalize(host)
      PreopenPolicy.check(Preopen(host, "/g"), Some(runtime), home).isLeft ||
        (h != r && !PreopenPolicy.under(h, r) && !PreopenPolicy.under(r, h))
    }

  property("accepted ⇒ absolute and not /"):
    forAll(Gen.oneOf(absPath, segment)) { host =>
      PreopenPolicy.check(Preopen(host, "/g"), rt, home).isLeft ||
        (host.startsWith("/") && PreopenPolicy.normalize(host) != "/")
    }
