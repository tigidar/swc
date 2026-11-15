package core.config

import java.nio.file.{Files, Paths}

import munit.FunSuite

import core.input.PointerConfig
import core.ipc.IpcSocketsConfig
import core.output.{ConfigReload, OutputConfig, ScreenCycleConfig}
import swc.ipc.Sockets

/** `overrides.json` over `/etc/swc/config.json` — path, allowlist, ownership, merge, reload. */
class ConfigOverridesSpec extends FunSuite:

  private val Sys = "/etc/swc/config.json"
  private val Ov  = "/home/u/.config/swc/overrides.json"

  private def sys(text: String)     = ConfigOverrides.Read(Sys, Some(Right(text)))
  private def ov(text: String)      = ConfigOverrides.Read(Ov, Some(Right(text)))
  private val noOverrides           = ConfigOverrides.Read(Ov, None)

  // ── path ────────────────────────────────────────────────────────────

  test("path: $SWC_OVERRIDES, else $XDG_CONFIG_HOME, else $HOME/.config"):
    assertEquals(ConfigOverrides.path(Some("/t/o.json"), Some("/x"), Some("/h")), Some("/t/o.json"))
    assertEquals(ConfigOverrides.path(None, Some("/x"), Some("/h")), Some("/x/swc/overrides.json"))
    assertEquals(ConfigOverrides.path(Some(""), Some(""), Some("/h")), Some("/h/.config/swc/overrides.json"))
    assertEquals(ConfigOverrides.path(None, None, None), None)

  // ── allowlist ───────────────────────────────────────────────────────

  test("the classification is pinned: a new key needs a decision here"):
    assertEquals(ConfigOverrides.Overridable, Set(
      "outputs", "keyboard", "pointer", "touchpad", "cursor", "idle", "gamma",
      "layout", "terminal", "startupScreenCycle", "screenCycleOffSeconds", "decorations", "focus",
      "windowRules"))
    assertEquals(ConfigOverrides.SystemOnly, Set("ipcSockets", "agent"))
    assertEquals(ConfigOverrides.Foreign, Set("strut", "agentui"))
    assert(ConfigOverrides.Overridable.intersect(ConfigOverrides.SystemOnly).isEmpty)
    assert(ConfigOverrides.Overridable.intersect(ConfigOverrides.Foreign).isEmpty)

  /** The top-level keys of `settings = lib.recursiveUpdate { ... } overlay;` in the Nix module. */
  private def nixSettingsKeys: Set[String] =
    val file = scala.sys.env.get("SWC_DESKTOP_CONFIG_NIX").map(Paths.get(_))
      .getOrElse(Paths.get("nix/modules/desktop-config.nix"))
    assert(Files.isRegularFile(file), s"desktop-config.nix not found at $file (SWC_DESKTOP_CONFIG_NIX)")
    val lines = new String(Files.readAllBytes(file), "UTF-8").linesIterator.toList
    val block = lines.dropWhile(!_.contains("settings = lib.recursiveUpdate {")).drop(1)
      .takeWhile(!_.trim.startsWith("} overlay;"))
    assert(block.nonEmpty, "settings block not found in desktop-config.nix")
    val Key = """^\s*([A-Za-z][A-Za-z0-9]*)\s*=.*""".r
    block.collect { case Key(k) => k }.toSet

  test("every top-level key desktop-config.nix writes has a decision"):
    val keys = nixSettingsKeys
    assert(keys.contains("pointer"), keys)
    assertEquals(keys.diff(ConfigOverrides.Classified), Set.empty[String])

  test("system-only and unknown keys are dropped with one warning each; strut silently"):
    val (kept, warnings) = ConfigOverrides.allowed(Ov, OutputConfig.Json.Obj(Map(
      "pointer"    -> OutputConfig.Json.Obj(Map("naturalScroll" -> OutputConfig.Json.Bool(true))),
      "ipcSockets" -> OutputConfig.Json.Obj(Map("swc.sock" -> OutputConfig.Json.Str("off"))),
      "plugins"    -> OutputConfig.Json.Obj(Map.empty),
      "strut"      -> OutputConfig.Json.Obj(Map.empty))))
    assertEquals(kept.keySet, Set("pointer"))
    assertEquals(warnings, List(
      s"config: $Ov: ipcSockets is read from /etc/swc/config.json only; ignored",
      s"config: $Ov: plugins is not an overridable key; ignored"))

  // ── ownership ───────────────────────────────────────────────────────

  test("ownership: own uid, no group/other write"):
    assertEquals(ConfigOverrides.ownershipProblem(Ov, 1000, 0x81a4 /* 0100644 */, 1000), None)
    assertEquals(ConfigOverrides.ownershipProblem(Ov, 1000, 0x8180 /* 0100600 */, 1000), None)
    assertEquals(ConfigOverrides.ownershipProblem(Ov, 0, 0x81a4, 1000), Some(s"$Ov is owned by uid 0, not 1000"))
    assertEquals(ConfigOverrides.ownershipProblem(Ov, 1000, 0x81b4 /* 0100664 */, 1000),
      Some(s"$Ov is writable by group or others (mode 0664)"))
    assertEquals(ConfigOverrides.ownershipProblem(Ov, 1000, 0x81a6 /* 0100646 */, 1000),
      Some(s"$Ov is writable by group or others (mode 0646)"))

  // ── file type and size ─────────────────────────────────────────────

  test("a FIFO, a directory and a device are refused as not a regular file"):
    val fifo = ConfigOverrides.fileProblem(Ov, 0x1180 /* S_IFIFO|0600 */, 0)
    assert(fifo.exists(_.contains("not a regular file")), fifo)
    val dir = ConfigOverrides.fileProblem(Ov, 0x41ed /* S_IFDIR|0755 */, 0)
    assert(dir.exists(_.contains("not a regular file")), dir)
    val chrDev = ConfigOverrides.fileProblem(Ov, 0x2180 /* S_IFCHR|0600, a symlink stat() resolved */, 0)
    assert(chrDev.exists(_.contains("not a regular file")), chrDev)
    val blkDev = ConfigOverrides.fileProblem(Ov, 0x61a4 /* S_IFBLK|0644 */, 0)
    assert(blkDev.exists(_.contains("not a regular file")), blkDev)

  test("a regular file within the size limit is fine; over it is refused"):
    assertEquals(ConfigOverrides.fileProblem(Ov, 0x81a4 /* S_IFREG|0644 */, 0), None)
    assertEquals(ConfigOverrides.fileProblem(Ov, 0x81a4, ConfigOverrides.MaxFileSize), None)
    assert(ConfigOverrides.fileProblem(Ov, 0x81a4, ConfigOverrides.MaxFileSize + 1).isDefined)

  test("an untrusted overrides file is ignored with one warning"):
    val l = ConfigOverrides.layer(sys("""{"gamma":1}"""),
      ConfigOverrides.Read(Ov, Some(Left(s"$Ov is owned by uid 0, not 1000"))))
    assertEquals(l.json, Some("""{"gamma":1}"""))
    assertEquals(l.warnings, List(Ov -> s"config: $Ov is owned by uid 0, not 1000; ignored"))
    assert(!l.overlaid)

  // ── layer ───────────────────────────────────────────────────────────

  test("no overrides file: the system text goes to the readers verbatim, no warnings"):
    val l = ConfigOverrides.layer(sys("""{"pointer":{"naturalScroll":false}}"""), noOverrides)
    assertEquals(l, ConfigOverrides.Layered(Some("""{"pointer":{"naturalScroll":false}}"""), Nil, overlaid = false))
    assertEquals(l.label(sys(""), noOverrides), Sys)

  test("overrides change pointer.naturalScroll and keep the system file's other pointer keys"):
    val l = ConfigOverrides.layer(sys("""{"pointer":{"naturalScroll":false,"accel":0},"touchpad":{"naturalScroll":false}}"""),
      ov("""{"pointer":{"naturalScroll":true}}"""))
    assertEquals(l.warnings, Nil)
    assert(l.overlaid)
    assertEquals(PointerConfig.parse(l.json.get), (PointerConfig(true, false), Nil))
    assertEquals(l.label(sys(""), ov("")), s"$Sys + $Ov")

  test("an ipcSockets entry in overrides does not change the grants"):
    val system = sys("""{"ipcSockets":{"swc-ctl.sock":"off"}}""")
    val l = ConfigOverrides.layer(system, ov("""{"ipcSockets":{"swc.sock":"observe","swc-ctl.sock":"privileged"},"gamma":0.9}"""))
    assertEquals(IpcSocketsConfig.parse(l.json.get), IpcSocketsConfig.parse(system.text.get.toOption.get))
    assertEquals(l.warnings, List(Ov -> s"config: $Ov: ipcSockets is read from /etc/swc/config.json only; ignored"))
    assertEquals(IpcSocketsConfig.parse(l.json.get)._1.find(_._1 == "swc.sock"),
      Sockets.defaults.find(_._1 == "swc.sock"))

  test("an overrides file holding only system-only keys gives no overlay"):
    val l = ConfigOverrides.layer(sys("""{"gamma":1}"""), ov("""{"ipcSockets":{"swc.sock":"off"}}"""))
    assertEquals(l.json, Some("""{"gamma":1}"""))
    assert(!l.overlaid)
    assertEquals(l.warnings.size, 1)

  test("a missing system file with overrides: the overrides over the defaults"):
    val l = ConfigOverrides.layer(ConfigOverrides.Read(Sys, None), ov("""{"screenCycleOffSeconds":7}"""))
    assertEquals(ScreenCycleConfig.parse(l.json.get), (ScreenCycleConfig(false, 7L), Nil))

  test("invalid JSON in overrides: the system file alone, one warning naming the overrides file"):
    val l = ConfigOverrides.layer(sys("""{"gamma":1}"""), ov("""{"pointer":"""))
    assertEquals(l.json, Some("""{"gamma":1}"""))
    assertEquals(l.warnings.map(_._1), List(Ov))
    assert(l.warnings.head._2.startsWith(s"config: $Ov: invalid JSON"), l.warnings)

  test("strut's section in either file: no swc reader warns about it"):
    val strut = """{"strut":{"autohide":true,"widgets":[1,2]},"outputs":{}}"""
    for json <- List(strut, ConfigOverrides.layer(sys(strut), ov(strut)).json.get) do
      assertEquals(OutputConfig.parse(json)._2, Nil)
      assertEquals(ScreenCycleConfig.parse(json)._2, Nil)
      assertEquals(IpcSocketsConfig.parse(json)._2, Nil)
      assertEquals(PointerConfig.parse(json)._2, Nil)
    assertEquals(ConfigOverrides.layer(sys(strut), ov(strut)).warnings, Nil)

  // ── reload ──────────────────────────────────────────────────────────

  test("reload: both files merged, the applied label names both"):
    ConfigReload.parseLayered(sys("""{"screenCycleOffSeconds":3}"""), ov("""{"screenCycleOffSeconds":9}""")) match
      case Right((label, _, loaded)) =>
        assertEquals(label, s"$Sys + $Ov")
        assertEquals(loaded.screenCycle.offSeconds, 9L)
      case other => fail(s"expected Right, got $other")

  test("reload: invalid JSON in overrides keeps the running config and names the overrides file"):
    ConfigReload.parseLayered(sys("""{}"""), ov("""{oops""")) match
      case Left((path, errors)) =>
        assertEquals(path, Ov)
        assertEquals(errors.size, 1)
      case other => fail(s"expected Left, got $other")

  test("reload: a bad value from overrides is the overrides file's fault"):
    ConfigReload.parseLayered(sys("""{"screenCycleOffSeconds":3}"""), ov("""{"screenCycleOffSeconds":-1}""")) match
      case Left((path, _)) => assertEquals(path, Ov)
      case other => fail(s"expected Left, got $other")

  test("reload: a bad value in the system file is the system file's fault"):
    ConfigReload.parseLayered(sys("""{"screenCycleOffSeconds":-1}"""), ov("""{"gamma":1}""")) match
      case Left((path, _)) => assertEquals(path, Sys)
      case other => fail(s"expected Left, got $other")

  test("reload: a system-only key in overrides is a warning, so the reload keeps the running config"):
    ConfigReload.parseLayered(sys("""{}"""), ov("""{"ipcSockets":{"swc.sock":"off"}}""")) match
      case Left((path, errors)) =>
        assertEquals(path, Ov)
        assertEquals(errors, List(s"config: $Ov: ipcSockets is read from /etc/swc/config.json only; ignored"))
      case other => fail(s"expected Left, got $other")

  test("reload: no system file and no overrides is still an error"):
    assertEquals(ConfigReload.parseLayered(ConfigOverrides.Read(Sys, None), noOverrides),
      Left((Sys, List(s"config: $Sys: no such file"))))
