package strut

import scala.scalanative.unsafe.*
import scala.scalanative.unsigned.*
import scala.scalanative.libc.{stdio, stdlib}
import scala.scalanative.posix.unistd

import core.geometry.Size
import core.sys.cpufreq.CpuFreqFormat
import core.sys.disk.DiskFormat
import core.sys.dev.DevFormat
import core.sys.diskio.DiskIoFormat
import core.sys.drm.DrmFormat
import core.sys.hwmon.HwmonFormat
import core.sys.light.LightFormat
import core.sys.netio.NetIoFormat
import core.sys.power.PowerFormat
import core.sys.psi.PsiFormat
import core.sys.radio.RadioFormat
import core.sys.system.SystemFormat
import core.panel.{
  Addr, Align, Battery, BatteryReading, Clock, ClockState, ConfigPopup, ConfigPopupState, DetailPopup, Edge,
  EvdevKeys, GraceTimer, Memory, MemoryReading, NetBuild, NetChoose, NetFormat, NetParse, OutputSelector, Panel,
  PanelAction, PanelConfig, PanelLayer, PanelPointer, PanelState, PanelTarget, PanelView, PanelVisibility,
  PointerEvent, PointerState, PointerSurface, PopupEffect, StrutConfig, Thermal, ThermalReading, VisibilityEvent,
  WidgetEntry, WidgetKind, WirelessLine
}
import core.plugin.{PluginCli, PluginSpec, ProcFile}
import strut.plugin.{PluginRuntime, PolicyLoad}
import core.geometry.Rect
import swc.ipc.Sockets
import core.widget.{Colour, Draw, RasterNative, Style}
import pixfont.Blit.Clip
import strutlib.ffi.Strut.*
import strutlib.{Config, Surface, SwcControl}
import strutlib.Config.{getenv, saveConfig}
import strutlib.Input.KeyEvent
import strutlib.Loop.runLoop
import strutlib.Paint.{paint, raster}
import strutlib.Surface.{ConfigSurface, DetailSurface, PanelSurface, fail}
import strut.sys.{CpuFreqReader, CpuReader, DevReader, DiskIoReader, DiskReader, DrmReader, HwmonReader, LightReader, MemReader, NetIoReader, PowerReader, PsiReader, RadioReader, SystemReader}

/**
 * strut — an optional layer-shell panel for swc (and any wlroots compositor).
 *
 * Phase 1: render the surface. Correct anchoring and exclusive zone on any
 * edge. All placement arithmetic comes from `core.panel.Panel`, and the
 * pixels from `core.panel.PanelView`'s draw list (the clock is
 * the first widget; its text is `clock_format` over
 * `localtime_r`, repainted only when it changes), both pure and JVM-tested;
 * this file is the imperative shell.
 */
object Main:

  /** 1 Hz poll-loop tick. Configurable later via the config file. */
  private val TickMs = 1000

  /**
   * SSID poll period (choice: `nmcli`, not `iw`, and 5 s — a
   * fork per poll is cheap enough at that cadence and not worth its own
   * config key yet, matching [[TickMs]]'s own "configurable later").
   */
  private val NetSsidPollMs = 5000

  /** Never truncates `NetFormat.compact`'s realistic output; a config knob is deferred with the "no format-string language" call. */
  private val NetMaxColumns = 64

  /**
   * Choice: a plugin's `init(max)` width along a horizontal
   * panel (its height on a vertical one) — 12 Spleen cells; the cross axis
   * is the panel thickness.
   */
  private val PluginSlotBudget = 192

  /** CLOCK_MONOTONIC in ms: the plugins' tick time and schedule clock. */
  private def nowMs(): Long = System.nanoTime() / 1000000L

  /** CLI overrides; `None` means "use whatever the config file (or its default) says". */
  private case class Cli(
    edge:       Option[Edge] = None,
    thickness:  Option[Int] = None,
    layer:      Option[PanelLayer] = None,
    exclusive:  Option[Boolean] = None,
    configPath: Option[String] = None,
    logLoop:    Boolean = false,
    listAddrs:  Boolean = false,
    printNet:   Boolean = false,
    logPointer: Boolean = false,
    noStatus:   Boolean = false,
    wasmSpike:  Option[String] = None,
    probe:      Option[String] = None,
    script:     Vector[Scripted] = Vector.empty,
    plugins:    Vector[PluginSpec] = Vector.empty,
    logPlugins: Boolean = false,
    pluginRenders: Option[Int] = None
  )

  /** `--click detail`: a click on the open detail popup, not on a panel target. */
  private case object DetailClick

  /** `--key <name>` / `--type <text>`: evdev key presses (code, shift) into the open config popup. */
  private final case class ScriptKeys(keys: Vector[(Int, Boolean)])

  /** One step of the checks' synthetic input, one per tick. */
  private type Scripted = PanelTarget | DetailClick.type | ScriptKeys

  def main(args: Array[String]): Unit =
    // A check run owns the whole command line (no config, no Wayland).
    if args.contains("--plugin-check") then
      core.plugin.PluginCheck.parse(args.toList) match
        case Left(err) =>
          Zone:
            stdio.fprintf(stdio.stderr, c"strut: %s\n", toCString(err))
          usage()
          System.exit(core.plugin.PluginCheck.ExitUsage)
        case Right(a) =>
          System.exit(strut.plugin.PluginCheckRun.run(a))
    // The strutlib toplevel's test vehicle owns its command line too.
    if args.contains("--toplevel-demo") then toplevelDemo(args.toList.filterNot(_ == "--toplevel-demo"))
    parseArgs(args.toList) match
      case Left(err) =>
        Zone:
          stdio.fprintf(stdio.stderr, c"strut: %s\n", toCString(err))
        usage()
        System.exit(2)

      case Right(cli) if cli.listAddrs =>
        listAddrsAndExit()

      case Right(cli) if cli.printNet =>
        printNetAndExit()

      case Right(cli) if cli.wasmSpike.nonEmpty =>
        cli.wasmSpike.foreach(path => System.exit(strut.wasm.WasmSpike.run(path)))

      case Right(cli) if cli.probe.nonEmpty =>
        cli.probe.foreach(probeAndExit(_, cli))

      case Right(cli) if cli.pluginRenders.nonEmpty =>
        cli.pluginRenders.foreach(n => pluginRendersAndExit(cli, n))

      case Right(cli) =>
        run(cli)

  // ── --toplevel-demo ─────────────────────────────────────────────────

  /** The demo's fill (`2e 8b 57`, the headless check counts it in grim) and text colours. */
  private val DemoFill = Colour.argb(0xff2e8b57L)
  private val DemoInk  = Colour.argb(0xfff0f0f0L)

  /** One `core.widget` draw list over the whole buffer: the fill and one pixfont line. */
  private def demoDraws(buf: Size, appId: String): Vector[Draw] =
    Vector(Draw.Rect(0, 0, buf.w, buf.h, DemoFill), Draw.Text(16, 16, s"$appId ${buf.w}x${buf.h}", Style(DemoInk)))

  /**
   * `strut --toplevel-demo [--app-id X]`: map a `Surface.Toplevel` (app id
   * `strutlib-demo` by default), repaint on every configure, exit 0 on the
   * toplevel's `close` or SIGTERM, 1 when the display goes away. A test
   * vehicle for strutlib, not a panel feature: no config, no widgets.
   */
  private def toplevelDemo(args: List[String]): Unit =
    val appId = args match
      case Nil                      => "strutlib-demo"
      case "--app-id" :: v :: Nil   => v
      case _ =>
        stdio.fprintf(stdio.stderr, c"strut: --toplevel-demo takes only --app-id <id>\n")
        System.exit(2)
        ""
    val signalFd = strut_install_signal_pipe()
    if signalFd < 0 || strut_catch_sigterm() != 0 then fail(c"failed to install the signal pipe")
    val rc = strut_connect()
    // -5 is "no layer shell": a toplevel does not need one.
    if rc != 0 && rc != -5 then fail(c"cannot connect to a Wayland display (is WAYLAND_DISPLAY set?)")
    if helper_has_xdg_wm_base() == 0 then fail(c"compositor does not advertise xdg_wm_base")
    val min = Size(0, 0)
    val created = Zone:
      Surface.create(Surface.Toplevel(appId, "strutlib demo", min), 0, c"strut")
    if created != 0 then fail(c"compositor did not configure the toplevel")

    var dirty = true
    def frame(): Unit =
      if Surface.Toplevel.sync(min) then dirty = true
      if dirty then
        val buf = Surface.Toplevel.bufferSize
        if Surface.Toplevel.present(demoDraws(buf, appId)) then
          dirty = false
          stdio.fprintf(stdio.stderr, c"[strut] toplevel %dx%d scale %d\n", buf.w, buf.h, helper_toplevel_scale())

    frame()
    runLoop(-1, signalFd, -1, () => -1, () => (), TickMs, false, () => (), () => (), () => (), () => (),
      _ => (), _ => (), () => -1, () => (), frame)
    val code = if strut_closed() != 0 then 0 else 1
    stdio.fprintf(stdio.stderr, c"[strut] toplevel closed, exit %d\n", code)
    strut_finish()
    System.exit(code)

  /** The config's plugins with the `--plugin` flags over them, `~` expanded. */
  private def pluginSpecs(conf: StrutConfig, cli: Cli): List[PluginSpec] =
    val home = getenv(c"HOME")
    PluginCli.merge(conf.plugins, cli.plugins.toList).map(s => s.copy(path = PluginCli.expandHome(s.path, home)))

  /** `/proc/self/statm`'s resident pages × the page size, in KiB; -1 when unreadable. */
  private def rssKiB(): Long =
    readSysFile("/proc/self/statm").flatMap(_.trim.split("\\s+").lift(1)).flatMap(_.toLongOption)
      .fold(-1L)(pages => pages * unistd.sysconf(unistd._SC_PAGESIZE).toLong / 1024L)

  /**
   * `--plugin-renders <n>` (the recycle-cadence measurement, no
   * Wayland connection): load the plugins, run `n` tick + render rounds on
   * each and print the RSS before and after.
   */
  private def pluginRendersAndExit(cli: Cli, n: Int): Unit =
    val conf = effectiveConfig(cli)
    val rt = PluginRuntime(pluginSpecs(conf, cli), Size(PluginSlotBudget, conf.panel.thickness), cli.logPlugins,
      PolicyLoad.load()._2.procfsAllow)
    rt.start(nowMs())
    val before = rssKiB()
    val t0 = nowMs()
    rt.bench(n, () => nowMs())
    val after = rssKiB()
    Zone:
      stdio.fprintf(stdio.stdout, c"%s\n", toCString(s"plugin-renders $n: rss ${before} KiB -> ${after} KiB in ${nowMs() - t0} ms"))
    rt.close()
    System.exit(0)

  /** `--list-addrs`: works with no `WAYLAND_DISPLAY`, never calls `strut_connect()`. */
  private def listAddrsAndExit(): Unit =
    strut.net.IfAddrs.list() match
      case Left(err) =>
        Zone:
          stdio.fprintf(stdio.stderr, c"strut: %s\n", toCString(err))
        System.exit(1)
      case Right(entries) =>
        entries.foreach { e =>
          val fam = e.family match
            case strut.net.IfAddrs.Family.Inet  => "inet"
            case strut.net.IfAddrs.Family.Inet6 => "inet6"
          Zone:
            stdio.fprintf(stdio.stdout, c"%s\n", toCString(s"${e.iface} $fam ${e.text}"))
        }
        System.exit(0)

  /**
   * `--print-net`: the network widget's one line of text,
   * same assembly [[run]] uses on its poll loop — works with no
   * `WAYLAND_DISPLAY`, no compositor needed, matching the design's "no
   * daemon in the read path" and `--list-addrs`'s precedent.
   */
  private def printNetAndExit(): Unit =
    val line = readNet(listIfaces(), readSsid())
    Zone:
      stdio.fprintf(stdio.stdout, c"%s\n", toCString(line))
    System.exit(0)

  /** Known `--probe` kinds (design §5); grows as each family's (b) half lands. */
  private val ProbeKinds = Set("cpu", "cpufreq", "memory", "disk", "diskio", "netio", "pressure", "hwmon", "power", "backlight", "locks", "display", "radio", "usb", "audio", "system", "policy")

  /**
   * `strut --probe <kind>` (design §5): runs the family's reader twice with
   * its own poll interval between samples, then prints the compact line and
   * the detail lines, exit 0. Handled before `strut_connect()` — no Wayland
   * connection needed, same precedent as `--list-addrs`/`--print-net`. An
   * unknown kind exits 2 with the known kinds on stderr.
   */
  private def probeAndExit(kind: String, cli: Cli): Unit =
    if !ProbeKinds.contains(kind) then
      Zone:
        stdio.fprintf(
          stdio.stderr, c"strut: unknown probe kind '%s' (known: %s)\n",
          toCString(kind), toCString(ProbeKinds.toList.sorted.mkString(", ")))
      System.exit(2)
    else
      kind match
        case "cpu"       => probeCpuAndExit()
        case "cpufreq"   => probeCpuFreqAndExit()
        case "memory"    => probeMemoryAndExit()
        case "disk"      => probeDiskAndExit()
        case "diskio"    => probeDiskIoAndExit()
        case "netio"     => probeNetIoAndExit()
        case "pressure"  => probePressureAndExit()
        case "hwmon"     => probeHwmonAndExit()
        case "power"     => probePowerAndExit()
        case "backlight" => probeBacklightAndExit()
        case "locks"     => probeLocksAndExit()
        case "display"   => probeDisplayAndExit()
        case "radio"     => probeRadioAndExit()
        case "usb"       => probeUsbAndExit()
        case "audio"     => probeAudioAndExit()
        case "system"    => probeSystemAndExit()
        case "policy"    => probePolicyAndExit(cli)

  private def probeCpuAndExit(): Unit =
    val reader = new CpuReader()
    reader.poll() // first sample: no delta yet
    unistd.sleep(1.toUInt) // the cpu family's own poll interval (S1, 1 s)
    val reading = reader.poll()
    Zone:
      stdio.fprintf(stdio.stdout, c"%s\n", toCString(reading.compact))
    reading.detailLines.foreach { line =>
      Zone:
        stdio.fprintf(stdio.stdout, c"%s\n", toCString(line))
    }
    System.exit(0)

  /**
   * `cpufreq` has no delta to take (unlike `cpu`'s `/proc/stat` usage) —
   * `curKHz` is already an instantaneous reading, so one sample suffices.
   */
  private def probeCpuFreqAndExit(): Unit =
    val policies = new CpuFreqReader().poll()
    Zone:
      stdio.fprintf(stdio.stdout, c"%s\n", toCString(CpuFreqFormat.compact(policies)))
    CpuFreqFormat.detailLines(policies).foreach { line =>
      Zone:
        stdio.fprintf(stdio.stdout, c"%s\n", toCString(line))
    }
    System.exit(0)

  /**
   * `MemReader.poll()` once suffices — `/proc/meminfo` and
   * `/proc/swaps` are instantaneous readings, not counters needing a
   * delta (same precedent as `cpufreq`). `Memory.compact` is read via
   * [[strut.Main.readMemory]], same source the memory widget's compact uses.
   */
  private def probeMemoryAndExit(): Unit =
    val reading = new MemReader().poll()
    Zone:
      stdio.fprintf(stdio.stdout, c"%s\n", toCString(Memory.compact(readMemory()) + reading.compactSuffix))
    reading.detailLines.foreach { line =>
      Zone:
        stdio.fprintf(stdio.stdout, c"%s\n", toCString(line))
    }
    System.exit(0)

  /**
   * `statvfs(3)` readings are instantaneous, not counters —
   * `DiskReader().poll()` once suffices, same precedent as `cpufreq` and
   * `memory`.
   */
  private def probeDiskAndExit(): Unit =
    val usages = new DiskReader().poll()
    Zone:
      stdio.fprintf(stdio.stdout, c"%s\n", toCString(DiskFormat.compact(usages)))
    DiskFormat.detailLines(usages).foreach { line =>
      Zone:
        stdio.fprintf(stdio.stdout, c"%s\n", toCString(line))
    }
    System.exit(0)

  /**
   * Unlike `disk`'s `statvfs` snapshot, `diskio` is a rate —
   * two `/proc/diskstats` samples are needed, same two-samples shape as
   * `cpu`. `tickMs = PollMs` (its own 2 s cadence, design §2 S9) tells the
   * reader to assume 2 s of real time passed per `poll()` call, matching
   * this probe's own `sleep(2)` between the two calls it makes (one call
   * each, not one per tick — [[DiskIoReader]]'s Choice note).
   */
  private def probeDiskIoAndExit(): Unit =
    val reader = new DiskIoReader(tickMs = 2000)
    reader.poll() // first sample: no rate yet
    unistd.sleep(2.toUInt) // the diskio family's own poll interval (S9, 2 s)
    val rates = reader.poll()
    Zone:
      stdio.fprintf(stdio.stdout, c"%s\n", toCString(DiskIoFormat.compact(rates)))
    DiskIoFormat.detailLines(rates).foreach { line =>
      Zone:
        stdio.fprintf(stdio.stdout, c"%s\n", toCString(line))
    }
    System.exit(0)

  /**
   * Like `diskio`, `netio` is a rate — two `/proc/net/dev`
   * samples are needed, same two-samples shape as `cpu` and `diskio`.
   * `tickMs = PollMs` (its own 2 s cadence, design §2 S20) tells the
   * reader to assume 2 s of real time passed per `poll()` call, matching
   * this probe's own `sleep(2)` between the two calls it makes.
   */
  private def probeNetIoAndExit(): Unit =
    val reader = new NetIoReader(tickMs = 2000)
    reader.poll() // first sample: no rate yet
    unistd.sleep(2.toUInt) // the netio family's own poll interval (S20, 2 s)
    val (rates, chosen) = reader.poll()
    Zone:
      stdio.fprintf(stdio.stdout, c"%s\n", toCString(NetIoFormat.compact(chosen)))
    NetIoFormat.detailLines(rates).foreach { line =>
      Zone:
        stdio.fprintf(stdio.stdout, c"%s\n", toCString(line))
    }
    System.exit(0)

  /**
   * PSI's rolling averages are already instantaneous, not
   * counters — `PsiReader().poll()` once suffices, same precedent as
   * `cpufreq`, `memory` and `disk`.
   */
  private def probePressureAndExit(): Unit =
    val pressures = new PsiReader().poll()
    Zone:
      stdio.fprintf(stdio.stdout, c"%s\n", toCString(PsiFormat.compact(pressures)))
    PsiFormat.detailLines(pressures).foreach { line =>
      Zone:
        stdio.fprintf(stdio.stdout, c"%s\n", toCString(line))
    }
    System.exit(0)

  /**
   * hwmon channel bodies are already instantaneous readings,
   * not counters — `HwmonReader().poll()` once suffices, same precedent as
   * `cpufreq`, `memory`, `disk` and `pressure`.
   */
  private def probeHwmonAndExit(): Unit =
    val chips = new HwmonReader().poll()
    Zone:
      stdio.fprintf(stdio.stdout, c"%s\n", toCString(HwmonFormat.compact(chips)))
    HwmonFormat.detailLines(chips).foreach { line =>
      Zone:
        stdio.fprintf(stdio.stdout, c"%s\n", toCString(line))
    }
    System.exit(0)

  /**
   * `uevent` bodies are already instantaneous readings, not
   * counters -- `PowerReader().poll()` once suffices, same precedent as
   * `cpufreq`, `memory`, `disk`, `pressure` and `hwmon`.
   */
  private def probePowerAndExit(): Unit =
    val supplies = new PowerReader().poll()
    Zone:
      stdio.fprintf(stdio.stdout, c"%s\n", toCString(PowerFormat.compact(supplies)))
    PowerFormat.detailLines(supplies).foreach { line =>
      Zone:
        stdio.fprintf(stdio.stdout, c"%s\n", toCString(line))
    }
    System.exit(0)

  /**
   * Backlight and LED bodies are already instantaneous readings,
   * not counters -- `LightReader().poll()` once suffices, same precedent as
   * `cpufreq`, `memory`, `disk`, `pressure`, `hwmon` and `power`. `--probe
   * backlight` and `--probe locks` share the one reader and the one
   * `detailLines`; each prints its own family's compact line first.
   */
  private def probeBacklightAndExit(): Unit =
    val (backlight, leds) = new LightReader().poll()
    Zone:
      stdio.fprintf(stdio.stdout, c"%s\n", toCString(LightFormat.backlightCompact(backlight)))
    LightFormat.detailLines(backlight, leds).foreach { line =>
      Zone:
        stdio.fprintf(stdio.stdout, c"%s\n", toCString(line))
    }
    System.exit(0)

  private def probeLocksAndExit(): Unit =
    val (backlight, leds) = new LightReader().poll()
    Zone:
      stdio.fprintf(stdio.stdout, c"%s\n", toCString(LightFormat.locksCompact(leds)))
    LightFormat.detailLines(backlight, leds).foreach { line =>
      Zone:
        stdio.fprintf(stdio.stdout, c"%s\n", toCString(line))
    }
    System.exit(0)

  /**
   * Connector and GPU attribute bodies are already instantaneous
   * readings, not counters -- `DrmReader().poll()` once suffices, same
   * precedent as `cpufreq`, `memory`, `disk`, `pressure`, `hwmon`, `power`,
   * `backlight` and `locks`.
   */
  private def probeDisplayAndExit(): Unit =
    val (connectors, gpus) = new DrmReader().poll()
    Zone:
      stdio.fprintf(stdio.stdout, c"%s\n", toCString(DrmFormat.compact(connectors)))
    DrmFormat.detailLines(connectors, gpus).foreach { line =>
      Zone:
        stdio.fprintf(stdio.stdout, c"%s\n", toCString(line))
    }
    System.exit(0)

  /**
   * rfkill and adapter attribute bodies are already
   * instantaneous readings, not counters -- `RadioReader().poll()` once
   * suffices, same precedent as `cpufreq`, `memory`, `disk`, `pressure`,
   * `hwmon`, `power`, `backlight`, `locks` and `display`.
   */
  private def probeRadioAndExit(): Unit =
    val (kills, adapters) = new RadioReader().poll()
    Zone:
      stdio.fprintf(stdio.stdout, c"%s\n", toCString(RadioFormat.compact(kills, adapters)))
    RadioFormat.detailLines(kills, adapters).foreach { line =>
      Zone:
        stdio.fprintf(stdio.stdout, c"%s\n", toCString(line))
    }
    System.exit(0)

  /**
   * Every source is an instantaneous listing -- one
   * `DevReader().poll()` suffices, same precedent as `radio`. The first
   * listing reports nothing as added, so the compact line is `usb <n>` (or
   * empty with no peripheral); the detail lines always include the input
   * counts.
   */
  private def probeUsbAndExit(): Unit =
    val snap = new DevReader().poll()
    Zone:
      stdio.fprintf(stdio.stdout, c"%s\n", toCString(DevFormat.usbCompact(snap.usb, snap.added)))
    DevFormat.usbDetailLines(snap.usb, snap.pci, snap.inputs).foreach { line =>
      Zone:
        stdio.fprintf(stdio.stdout, c"%s\n", toCString(line))
    }
    System.exit(0)

  /**
   * As `usb`, one poll. No `/proc/asound` means no audio widget;
   * the probe says so in one line (`audio absent`) rather than printing
   * nothing.
   */
  private def probeAudioAndExit(): Unit =
    val lines = new DevReader().poll().audio match
      case None    => List("audio absent")
      case Some(a) => DevFormat.audioCompact(a.pcms) :: DevFormat.audioDetailLines(a.cards, a.pcms)
    lines.foreach { line =>
      Zone:
        stdio.fprintf(stdio.stdout, c"%s\n", toCString(line))
    }
    System.exit(0)

  /**
   * The static sources (hostname, kernel, os-release, DMI,
   * boot id, tainted) and `/proc/uptime` are all instantaneous reads, not
   * counters -- `SystemReader().poll()` once suffices, same precedent as
   * `radio`, `display`, `usb` and `audio`.
   */
  private def probeSystemAndExit(): Unit =
    val info = new SystemReader().poll()
    Zone:
      stdio.fprintf(stdio.stdout, c"%s\n", toCString(SystemFormat.compact(info)))
    SystemFormat.detailLines(info).foreach { line =>
      Zone:
        stdio.fprintf(stdio.stdout, c"%s\n", toCString(line))
    }
    System.exit(0)

  private def itemsOrNone(items: Seq[String]): String = if items.isEmpty then "none" else items.mkString(", ")

  /**
   * `strut --probe policy` — the admin cap, the user's ask (the
   * config `--config` would otherwise load, CLI `--plugin` flags excluded:
   * those are not part of anyone's "ask" the policy was written against),
   * and the result of [[core.panel.Policy.apply]], for review before
   * restarting strut. No Wayland connection needed, same precedent as the
   * other probes.
   */
  private def probePolicyAndExit(cli: Cli): Unit =
    val (policyPath, policy, policyWarnings) = PolicyLoad.load()
    val user = effectiveConfig(cli)
    val (effective, applyWarnings) = core.panel.Policy.apply(policy, user, policyPath)
    (policyWarnings ++ applyWarnings).foreach { w =>
      Zone:
        stdio.fprintf(stdio.stderr, c"[strut] policy: %s\n", toCString(w))
    }
    val lines = List(
      s"policy: $policyPath",
      s"cap: preopen ${itemsOrNone(policy.preopenAllow)}",
      s"cap: procfs ${itemsOrNone(policy.procfsAllow.toList.map(ProcFile.name).sorted)}",
      s"cap: network ${policy.networkAllow}",
      s"cap: widgets ${policy.widgetKindsAllow.fold("all")(ks => itemsOrNone(ks.toList.map(WidgetKind.name).sorted))}",
      s"cap: plugins ${policy.pluginsAllow}",
      s"ask: plugins ${itemsOrNone(user.plugins.map(_.name))}",
      s"ask: widgets ${itemsOrNone(user.widgets.filter(_.enabled).map(e => WidgetKind.name(e.kind)))}",
      s"result: plugins ${itemsOrNone(effective.plugins.map(_.name))}",
      s"result: widgets ${itemsOrNone(effective.widgetKinds.toList.map(WidgetKind.name).sorted)}"
    )
    lines.foreach { line =>
      Zone:
        stdio.fprintf(stdio.stdout, c"%s\n", toCString(line))
    }
    System.exit(0)

  // ── Argument parsing ────────────────────────────────────────────────

  private def parseArgs(args: List[String]): Either[String, Cli] =
    def go(rest: List[String], acc: Cli): Either[String, Cli] =
      rest match
        case Nil => Right(acc)

        case "--edge" :: v :: tail =>
          parseEdge(v).flatMap(e => go(tail, acc.copy(edge = Some(e))))

        case "--thickness" :: v :: tail =>
          v.toIntOption match
            case Some(t) if t > 0 => go(tail, acc.copy(thickness = Some(t)))
            case _                => Left(s"--thickness expects a positive integer, got '$v'")

        case "--layer" :: v :: tail =>
          parseLayer(v).flatMap(l => go(tail, acc.copy(layer = Some(l))))

        case "--no-exclusive" :: tail =>
          go(tail, acc.copy(exclusive = Some(false)))

        case "--config" :: v :: tail =>
          go(tail, acc.copy(configPath = Some(v)))

        case "--log-loop" :: tail =>
          go(tail, acc.copy(logLoop = true))

        case "--list-addrs" :: tail =>
          go(tail, acc.copy(listAddrs = true))

        case "--print-net" :: tail =>
          go(tail, acc.copy(printNet = true))

        case "--log-pointer" :: tail =>
          go(tail, acc.copy(logPointer = true))

        case "--no-status" :: tail =>
          go(tail, acc.copy(noStatus = true))

        case "--wasm-spike" :: v :: tail =>
          go(tail, acc.copy(wasmSpike = Some(v)))

        case "--probe" :: v :: tail =>
          go(tail, acc.copy(probe = Some(v)))

        case "--plugin" :: v :: tail =>
          PluginCli.parse(v).flatMap(p => go(tail, acc.copy(plugins = acc.plugins :+ p)))

        case "--log-plugins" :: tail =>
          go(tail, acc.copy(logPlugins = true))

        case "--plugin-renders" :: v :: tail =>
          v.toIntOption match
            case Some(n) if n > 0 => go(tail, acc.copy(pluginRenders = Some(n)))
            case _                => Left(s"--plugin-renders expects a positive integer, got '$v'")

        case "--click" :: "detail" :: tail =>
          go(tail, acc.copy(script = acc.script :+ DetailClick))

        case "--click" :: v :: tail =>
          PanelTarget.parse(v) match
            case Some(t) => go(tail, acc.copy(script = acc.script :+ t))
            case None    => Left(s"--click expects workspace:<n>|cpu|thermal|memory|disk|battery|net|title|clock|gear|detail, got '$v'")

        case "--key" :: v :: tail =>
          EvdevKeys.Named.get(v) match
            case Some(code) => go(tail, acc.copy(script = acc.script :+ ScriptKeys(Vector((code, false)))))
            case None => Left(s"--key expects ${EvdevKeys.Named.keys.toList.sorted.mkString("|")}, got '$v'")

        case "--type" :: v :: tail =>
          val keys = v.toVector.map(EvdevKeys.codeFor)
          if keys.contains(None) then Left(s"--type: '$v' has a character outside the US layout")
          else go(tail, acc.copy(script = acc.script :+ ScriptKeys(keys.flatten)))

        case ("--edge" | "--thickness" | "--layer" | "--config" | "--wasm-spike" | "--probe" | "--click" | "--key" | "--type" | "--plugin" | "--plugin-renders") :: Nil =>
          Left(s"${rest.head} expects a value")

        case other :: _ =>
          Left(s"unknown argument '$other'")

    go(args, Cli())

  private def parseEdge(s: String): Either[String, Edge] =
    Edge.parse(s).toRight(s"--edge expects top|bottom|left|right, got '$s'")

  private def parseLayer(s: String): Either[String, PanelLayer] =
    PanelLayer.parse(s).toRight(s"--layer expects background|bottom|top|overlay, got '$s'")

  private def usage(): Unit =
    stdio.fprintf(stdio.stderr, c"\nUsage: strut [options]\n")
    stdio.fprintf(stdio.stderr, c"  --edge top|bottom|left|right   dock edge (default: top)\n")
    stdio.fprintf(stdio.stderr, c"  --thickness <px>               height (top/bottom) or width (left/right), default 32\n")
    stdio.fprintf(stdio.stderr, c"  --layer background|bottom|top|overlay   default: top\n")
    stdio.fprintf(stdio.stderr, c"  --no-exclusive                 float over windows instead of reserving space\n")
    stdio.fprintf(stdio.stderr, c"  --config <path>                config file whose top level is the strut object (default: the strut section of /etc/swc/config.json < $$XDG_CONFIG_HOME/swc/overrides.json)\n")
    stdio.fprintf(stdio.stderr, c"  --log-loop                     log each 1 Hz tick to stderr\n")
    stdio.fprintf(stdio.stderr, c"  --list-addrs                   print interface addresses and exit (no Wayland connection)\n")
    stdio.fprintf(stdio.stderr, c"  --print-net                    print the network widget's line and exit (no Wayland connection)\n")
    stdio.fprintf(stdio.stderr, c"  --log-pointer                  log pointer enter/leave/motion/button to stderr\n")
    stdio.fprintf(stdio.stderr, c"  --no-status                    no workspace/title widget: do not subscribe to swc's IPC\n")
    stdio.fprintf(stdio.stderr, c"  --wasm-spike <component.wasm>  instantiate a widget-pure component, call init + poll-interval-ms, exit\n")
    stdio.fprintf(stdio.stderr, c"  --plugin <path>[:tier]         load a WASM widget plugin (repeatable; tier pure|readonly|net, pure by default; grants only from the config)\n")
    stdio.fprintf(stdio.stderr, c"  --log-plugins                  log every plugin render and decoder warning to stderr\n")
    stdio.fprintf(stdio.stderr, c"  --plugin-renders <n>           run n tick+render rounds on the plugins, print RSS before/after, exit (no Wayland)\n")
    stdio.fprintf(stdio.stderr, c"  --plugin-check <path>[:tier] [--max WxH] [--renders N] [--preopen <host>[=<guest>]]...\n")
    stdio.fprintf(stdio.stderr, c"                                 validate a widget component headlessly under its tier and read-only grants: imports, tier, init, render; exit 0-4\n")
    stdio.fprintf(stdio.stderr, c"  --probe <kind>                 print one widget family's compact + detail lines and exit (no Wayland connection)\n")
    stdio.fprintf(stdio.stderr, c"  --click <target>               synthetic left click, one per tick (checks; workspace:<n>, thermal, ..., gear, detail)\n")
    stdio.fprintf(stdio.stderr, c"  --key <name>                   synthetic key into the config popup, one per tick (checks; up, down, return, escape, ...)\n")
    stdio.fprintf(stdio.stderr, c"  --type <text>                  synthetic typing into the config popup, one tick for the whole text (checks)\n")
    stdio.fprintf(stdio.stderr, c"  --toplevel-demo [--app-id X]   map a strutlib xdg toplevel (app id strutlib-demo), exit 0 on close/SIGTERM (checks)\n")

  // ── Config file ─────────────────────────────────────────────────────

  // ── Run ─────────────────────────────────────────────────────────────

  /** The file's config with the CLI's placement flags over it — at start-up and on every SIGUSR2 re-read. */
  private def effectiveConfig(cli: Cli): StrutConfig =
    Config.effectiveConfig(cli.configPath, cli.edge, cli.thickness, cli.layer, cli.exclusive)

  /**
   * The popup's network actions (design §9: `nmcli` subprocesses, in the
   * popup, never the bar's read path): started here, waited for on a
   * thread of their own so a slow `nmcli device wifi connect` never stalls
   * the poll loop; the exit status is logged. `Left` = it could not start.
   */
  private def runAction(argv: List[String]): Either[String, Unit] =
    try
      val p = new ProcessBuilder(argv*).redirectErrorStream(true).start()
      val wait: Runnable = () =>
        try
          val in  = p.getInputStream
          val buf = new Array[Byte](4096)
          while in.read(buf) > 0 do ()
          val code = p.waitFor()
          Zone:
            stdio.fprintf(stdio.stderr, c"[strut] config: %s exited %d\n", toCString(argv.mkString(" ")), code)
        catch case _: Exception => ()
      val t = new Thread(wait)
      t.setDaemon(true)
      t.start()
      Right(())
    catch case e: Exception => Left(s"cannot run ${argv.head}: ${e.getMessage}")

  private def run(cli: Cli): Unit =
    // The administrator's cap, read once at start-up (unlike
    // `conf` it is never re-read on SIGUSR2) and *before* the user config
    // (the Files AC) — composing it needs `conf` too, but the file itself
    // is read first.
    val (policyPath, policy, policyLoadWarnings) = PolicyLoad.load()

    // The running config is a var — the popup's apply and
    // SIGUSR2's re-read swap a new one in; everything below reads `conf`.
    var conf = effectiveConfig(cli)
    def cfg: PanelConfig = conf.panel

    // `widgetEffective` depends only on `policy`, not on any particular
    // `StrutConfig`, so it stays valid across every later `applyConfig`.
    val (widgetEffective, policyApplyWarnings) = core.panel.Policy.apply(policy, conf, policyPath)
    (policyLoadWarnings ++ policyApplyWarnings).foreach { w =>
      Zone:
        stdio.fprintf(stdio.stderr, c"[strut] policy: %s\n", toCString(w))
    }
    def cappedWidgets(c: StrutConfig): List[WidgetEntry] = c.widgets.filter(e => widgetEffective.widgetKinds.contains(e.kind))

    // The auto-hide state machine. `autohide=false` starts
    // Pinned (today's behaviour); SIGUSR1 still toggles it either way.
    var visibility   = PanelVisibility.initial(conf.autohide)
    var curThickness = PanelVisibility.requestedThickness(visibility, cfg, conf.stripPx)
    var curExclusive = PanelVisibility.exclusiveZone(visibility, cfg)

    // Must run before strut_connect(): until it does, SIGUSR1's default
    // action terminates the process.
    val signalFd = strut_install_signal_pipe()
    if signalFd < 0 then fail(c"failed to install the SIGUSR1/SIGUSR2 signal pipe")

    // The auto-hide grace timer — a one-shot timerfd, armed on
    // hover-leave and disarmed on re-enter/toggle/pin, never a periodic one.
    val graceTimerFd = strut_grace_timer_create()
    if graceTimerFd < 0 then fail(c"failed to create the autohide grace timer")

    if cli.logPointer then strut_set_log_pointer(1)

    val rc = strut_connect()
    if rc != 0 then
      rc match
        case -1 => fail(c"cannot connect to a Wayland display (is WAYLAND_DISPLAY set?)")
        case -4 => fail(c"compositor does not advertise wl_shm")
        case -5 => fail(c"compositor does not support zwlr_layer_shell_v1 — cannot dock a panel")
        case _  => fail(c"failed to bind Wayland globals")

    // Placement comes entirely from the pure core; thickness/exclusive zone
    // start at whatever PanelVisibility.initial already picked (the strip,
    // not the full panel, when autohide starts Hidden).
    val exclusive = curExclusive

    val created = Zone:
      Surface.create(Surface.Layer(cfg.edge, curThickness, cfg.layer, 0), exclusive, c"strut")

    if created != 0 then fail(c"compositor did not configure the layer surface")

    val configured = Size(strut_configured_width(), strut_configured_height())
    var buf        = Panel.bufferSize(cfg.copy(thickness = curThickness), configured)

    if strut_alloc_buffer(buf.w, buf.h) != 0 then
      fail(c"failed to allocate the shared-memory buffer")

    stdio.fprintf(
      stdio.stderr,
      c"[strut] %s panel %dx%d, exclusive zone %d\n",
      toCStringEdge(cfg.edge), buf.w, buf.h, exclusive
    )

    // Found once at start-up: the battery directory and thermal
    // zones don't appear or disappear while strut runs, so re-enumerating
    // them every poll would be wasted directory traffic off a 1 Hz loop.
    val batteryDir   = findBatteryDir()
    val thermalZones = listThermalZones()

    // The cpu widget polls every tick (S1's own 1 Hz), not the
    // configurable sensorPollMs — it needs the delta between two samples a
    // fixed `TickMs` apart, not an independent cadence.
    val cpuReader = new CpuReader()

    // The memory widget's swap suffix and detail lines poll on
    // their own fixed cadence (design §2 S5 2 s, S6 5 s), same "polled every
    // tick, gated internally" shape as cpuReader — decoupled from
    // sensorPollMs. The compact percentage itself stays on sensorPollMs
    // (unchanged); `memCompact` carries it across ticks so it
    // can be combined with the suffix on every tick, not only the ticks
    // the percentage itself refreshes on.
    val memReader = new MemReader()
    var memCompact = Memory.compact(readMemory())

    // Polls on its own 30 s cadence (design §2 S7/S8), same
    // "called every tick, gated internally" shape as memReader — and on
    // SIGUSR2, forced through runLoop's onReload (design §5).
    val diskReader = new DiskReader()

    // swc's `subscribe` feed, unless disabled or there is no
    // runtime dir to find the socket in; otherwise the panel runs without it
    // (NoStatusSource — no workspace slots). The panel shows the focused
    // output's status (OutputSelector.Focused).
    val status: Option[SwcStatusSource] =
      if cli.noStatus then None
      else getenv(c"XDG_RUNTIME_DIR").map(dir => SwcStatusSource(dir))

    // The SSID is cached and refreshed on its own slow poll
    // (NetSsidPollMs) — it is the one source that forks a subprocess.
    // Interfaces appear/disappear more often than batteries or thermal
    // zones (tether, VPN), so unlike those this re-enumerates every poll.
    var lastSsid = readSsid()

    val cpu0 = cpuReader.poll()
    val mem0 = memReader.poll()
    var panelState = PanelState(
      conf.clockFormat.render(localTime()),
      Thermal.compact(readThermalZones(thermalZones)),
      memCompact + mem0.compactSuffix,
      Battery.compact(readBattery(batteryDir)),
      net = readNet(listIfaces(), lastSsid),
      cpu = cpu0.compact,
      disk = DiskFormat.compact(diskReader.poll()),
      widgets = cappedWidgets(conf),
      fields = Map(WidgetKind.Cpu -> cpu0.fields, WidgetKind.Memory -> mem0.fields)
    )
    // The WASM plugins, each a slot beside the native widgets.
    // A plugin that cannot load is a `!<name>` slot; the bar starts anyway.
    // The admin cap applies to every plugin ask regardless of
    // source — the config file's `plugins[]` and `--plugin` CLI flags alike.
    val pluginMax =
      if cfg.edge.isHorizontal then Size(PluginSlotBudget, cfg.thickness) else Size(cfg.thickness, PluginSlotBudget)
    val (cappedPlugins, pluginPolicyWarnings) = core.panel.Policy.capPlugins(policy, pluginSpecs(conf, cli), policyPath)
    pluginPolicyWarnings.foreach { w =>
      Zone:
        stdio.fprintf(stdio.stderr, c"[strut] policy: %s\n", toCString(w))
    }
    val plugins = PluginRuntime(cappedPlugins, pluginMax, cli.logPlugins, widgetEffective.procfsAllow)
    plugins.start(nowMs())
    plugins.takeChanged()
    panelState = panelState.copy(plugins = plugins.views)

    // The pointer, the target it hovers and the open detail popup.
    var pointer = PointerState.Outside
    var hover   = Option.empty[PanelTarget]
    var detail  = Option.empty[(PanelTarget, List[String])]
    // The open configuration popup, editing a copy of `conf`.
    var config  = Option.empty[ConfigPopupState]

    def targets() = PanelView.targets(cfg.edge, buf, panelState)

    // A full repaint; the hovered target is re-derived since the layout may have moved under the pointer.
    def repaint(): Unit =
      hover = PanelPointer.hover(pointer, targets())
      paint(cfg, buf, panelState, hover)
      strut_present()

    // Fold a visibility event through the pure state machine,
    // apply its grace-timer effect, and — only when the resulting thickness
    // or exclusive zone actually changed — do the resize round trip
    // (set_size/set_exclusive_zone, commit, wait for the new configure) and
    // reallocate the buffer at the new size before repainting.
    def applyVisibility(e: VisibilityEvent): Unit =
      val prev = visibility
      val step = PanelVisibility.step(visibility, e)
      visibility = step.next
      step.timer match
        case GraceTimer.Keep    => ()
        case GraceTimer.Arm     => strut_grace_timer_arm(graceTimerFd, conf.graceMs)
        case GraceTimer.Disarm  => strut_grace_timer_disarm(graceTimerFd)

      val nextThickness = PanelVisibility.requestedThickness(visibility, cfg, conf.stripPx)
      val nextExclusive = PanelVisibility.exclusiveZone(visibility, cfg)
      if nextThickness != curThickness || nextExclusive != curExclusive then
        val reqSize = Panel.requestedSize(cfg.copy(thickness = nextThickness))
        val resizeRc = strut_resize_panel(reqSize.w, reqSize.h, nextExclusive)
        if resizeRc != 0 then
          stdio.fprintf(stdio.stderr, c"[strut] autohide: resize failed (%d)\n", resizeRc)
        else
          curThickness = nextThickness
          curExclusive = nextExclusive
          val newConfigured = Size(strut_configured_width(), strut_configured_height())
          val newBuf = Panel.bufferSize(cfg.copy(thickness = curThickness), newConfigured)
          if newBuf != buf then
            if strut_alloc_buffer(newBuf.w, newBuf.h) == 0 then buf = newBuf
            else stdio.fprintf(stdio.stderr, c"[strut] autohide: buffer realloc failed, keeping old size\n")
          repaint()

      if prev != visibility then
        Zone:
          stdio.fprintf(stdio.stderr, c"[strut] visibility: %s -> %s\n",
            toCString(visibilityName(prev)), toCString(visibilityName(visibility)))

    repaint()

    // Pushed frames repaint at once, off the 1 Hz tick: a workspace switch
    // shows up as soon as swc commits it.
    status.foreach { src =>
      src.subscribe { s =>
        val next = panelState.copy(session = OutputSelector.select(s, OutputSelector.Focused))
        if next != panelState then
          panelState = next
          repaint()
      }
      src.start()
    }

    def detailLines(t: PanelTarget): List[String] = t match
      case PanelTarget.Thermal => DetailPopup.thermalLines(readThermalZones(thermalZones))
      case _                   => Nil

    def closeDetail(): Unit =
      if detail.nonEmpty then
        strut_popup_close(DetailSurface)
        detail = None
        if pointer.surface.contains(PointerSurface.Detail) then pointer = PointerState.Outside
        stdio.fprintf(stdio.stderr, c"[strut] detail: closed\n")

    def openDetail(t: PanelTarget, lines: List[String]): Unit =
      closeDetail()
      closeConfig()
      PanelView.rectOf(targets(), t).foreach { slot =>
        val size = DetailPopup.size(lines)
        val pl   = DetailPopup.place(cfg.edge, buf, slot, size)
        val rc = Zone:
          strut_popup_open(DetailSurface, pl.anchor.toUInt, pl.top, pl.right, pl.bottom, pl.left, size.w, size.h, 0,
            c"strut-detail")
        if rc != 0 then
          stdio.fprintf(stdio.stderr, c"[strut] detail: cannot open the popup (%d)\n", rc)
        else
          detail = Some((t, lines))
          raster(DetailPopup.draws(lines), DetailSurface, Rect(0, 0, size.w, size.h))
          strut_popup_present(DetailSurface)
          Zone:
            stdio.fprintf(stdio.stderr, c"[strut] detail: %s open, %d lines\n",
              toCString(PanelTarget.name(t)), lines.length)
      }

    // A detail view follows its readings while open: same size repaints in
    // place, a new size (a line got longer) reopens at the new size.
    def refreshDetail(): Unit =
      detail.foreach { (t, lines) =>
        if strut_popup_is_open(DetailSurface) == 0 then
          closeDetail()
        else
          val next = detailLines(t)
          if next != lines then
            val size = DetailPopup.size(next)
            if size == DetailPopup.size(lines) then
              detail = Some((t, next))
              raster(DetailPopup.draws(next), DetailSurface, Rect(0, 0, size.w, size.h))
              strut_popup_present(DetailSurface)
            else openDetail(t, next)
      }

    // ── The configuration popup ──────────────────────────────────────

    def renderConfig(): Unit =
      config.foreach { s =>
        raster(ConfigPopup.draws(s), ConfigSurface, Rect(0, 0, ConfigPopup.size.w, ConfigPopup.size.h))
        strut_popup_present(ConfigSurface)
      }

    def closeConfig(): Unit =
      if config.nonEmpty then
        strut_popup_close(ConfigSurface)
        config = None
        if pointer.surface.contains(PointerSurface.Config) then pointer = PointerState.Outside
        stdio.fprintf(stdio.stderr, c"[strut] config: closed\n")

    // Beside the gear on the window-facing side, as the detail popup sits
    // beside its widget; on_demand keyboard focus, never exclusive.
    def openConfig(): Unit =
      closeDetail()
      closeConfig()
      PanelView.rectOf(targets(), PanelTarget.Gear).foreach { slot =>
        val size = ConfigPopup.size
        val pl   = DetailPopup.place(cfg.edge, buf, slot, size)
        val rc = Zone:
          strut_popup_open(ConfigSurface, pl.anchor.toUInt, pl.top, pl.right, pl.bottom, pl.left, size.w, size.h, 1,
            c"strut-config")
        if rc != 0 then
          stdio.fprintf(stdio.stderr, c"[strut] config: cannot open the popup (%d)\n", rc)
        else
          config = Some(ConfigPopup.open(conf))
          renderConfig()
          stdio.fprintf(stdio.stderr, c"[strut] config: open, %d rows, layer shell v%d\n",
            ConfigPopup.Rows.length, strut_layer_shell_version())
      }

    // Swap `next` in: a placement change replaces the panel's layer
    // surface (new anchor, size, exclusive zone — ConfigPopup.replacement
    // over the `Panel` arithmetic) and reallocates its buffer; every
    // other field takes effect on the next tick. The open popups were
    // placed against the old panel, so they close.
    def applyConfig(next: StrutConfig): Unit =
      val prev = conf
      conf = next
      if prev.autohide != next.autohide then
        visibility = PanelVisibility.initial(next.autohide)
        strut_grace_timer_disarm(graceTimerFd)
      ConfigPopup.replacement(prev, next, visibility).foreach { pl =>
        closeDetail()
        closeConfig()
        val rc = Zone:
          strut_replace_panel(pl.layer.wire.toUInt, pl.anchor.toUInt, pl.exclusive, pl.requested.w, pl.requested.h,
            c"strut")
        if rc != 0 then stdio.fprintf(stdio.stderr, c"[strut] config: panel replacement failed (%d)\n", rc)
        else
          curThickness = PanelVisibility.requestedThickness(visibility, cfg, conf.stripPx)
          curExclusive = pl.exclusive
          val newBuf = Panel.bufferSize(cfg.copy(thickness = curThickness),
            Size(strut_configured_width(), strut_configured_height()))
          if strut_alloc_buffer(newBuf.w, newBuf.h) == 0 then buf = newBuf
          else stdio.fprintf(stdio.stderr, c"[strut] config: buffer realloc failed, keeping old size\n")
          stdio.fprintf(stdio.stderr, c"[strut] %s panel %dx%d, exclusive zone %d\n",
            toCStringEdge(cfg.edge), buf.w, buf.h, curExclusive)
      }
      // Swap the slot list in on every applied config, SIGUSR2's
      // re-read included; the admin policy caps it the same way start-up does.
      panelState = panelState.copy(clock = conf.clockFormat.render(localTime()), widgets = cappedWidgets(conf))
      repaint()

    def onConfigEffect(e: PopupEffect): Unit = e match
      case PopupEffect.Close => closeConfig()
      case PopupEffect.Apply(next) =>
        val saved = saveConfig(cli.configPath, next)
        Zone:
          stdio.fprintf(stdio.stderr, c"[strut] config: apply, %s\n",
            toCString(saved.fold(identity, path => s"saved $path")))
        closeConfig()
        applyConfig(next)
      case PopupEffect.Run(argv) =>
        val started = runAction(argv)
        Zone:
          stdio.fprintf(stdio.stderr, c"[strut] config: run %s: %s\n", toCString(argv.mkString(" ")),
            toCString(started.fold(identity, _ => "started")))
        started.left.foreach(why => config = config.map(_.copy(message = why)))

    def onConfigInput(f: ConfigPopupState => (ConfigPopupState, Option[PopupEffect])): Unit =
      config.foreach { s =>
        val (next, effect) = f(s)
        config = Some(next)
        effect match
          case Some(e) => onConfigEffect(e)
          case None    => ()
        if config.nonEmpty then renderConfig()
      }

    // A key press goes to the popup; focus leaving it closes it.
    def onKey(ev: KeyEvent): Unit = ev match
      case p: KeyEvent.Press =>
        strutlib.Input.widgetInput(p).foreach(in => onConfigInput(ConfigPopup.handle(_, in)))
      case KeyEvent.Leave(surface) if surface == ConfigSurface => closeConfig()
      case _ => ()

    def act(a: PanelAction): Unit = a match
      case PanelAction.SwitchWorkspace(n) =>
        val result = status match
          case None    => "no swc socket (--no-status or no XDG_RUNTIME_DIR)"
          case Some(_) =>
            getenv(c"XDG_RUNTIME_DIR").fold("no XDG_RUNTIME_DIR") { dir =>
              SwcControl.switchWorkspace(s"$dir/${Sockets.Control}", n).fold(identity, _ => "ok")
            }
        if result != "ok" then
          Zone:
            stdio.fprintf(stdio.stderr, c"[strut] workspace click: %s\n", toCString(result))
        Zone:
          stdio.fprintf(stdio.stderr, c"[strut] click: workspace:%d -> switch-workspace %d: %s\n", n, n,
            toCString(result))
      case PanelAction.ToggleDetail(t) =>
        if detail.exists(_._1 == t) then closeDetail() else openDetail(t, detailLines(t))
      case PanelAction.CloseDetail =>
        closeDetail()
      case PanelAction.ToggleConfig =>
        if config.nonEmpty then closeConfig() else openConfig()
      case PanelAction.ConfigClick(p) =>
        onConfigInput(ConfigPopup.click(_, p))

    // One event: the click is judged against the state before it, then the
    // hover moves; a hover change repaints only the affected targets' region.
    // An enter/leave of the panel surface itself (not the detail
    // popup) drives the auto-hide state machine first — a reveal may resize
    // the panel before targets() below is computed, so the hit-test below
    // always runs against the post-reveal geometry.
    def onPointer(ev: PointerEvent): Unit =
      val wasOnPanel = pointer.surface.contains(PointerSurface.Panel)
      ev match
        case PointerEvent.Enter(PointerSurface.Panel, _, _) => applyVisibility(VisibilityEvent.Enter)
        case PointerEvent.Leave if wasOnPanel                => applyVisibility(VisibilityEvent.Leave)
        case _                                               => ()

      val ts     = targets()
      val action = PanelPointer.click(pointer, ts, ev)
      pointer = PanelPointer.step(pointer, ev)
      val next = PanelPointer.hover(pointer, ts)
      val damage = PanelView.hoverDamage(cfg.edge, buf, panelState, hover, next)
        .flatMap(_.intersect(Rect(0, 0, buf.w, buf.h)))
      hover = next
      damage.foreach { r =>
        if strut_pixels() != null then
          raster(PanelView.draws(cfg.edge, buf, panelState, hover), PanelSurface, r)
          strut_present_damage(r.x, r.y, r.w, r.h)
          if cli.logPointer then
            Zone:
              stdio.fprintf(stdio.stderr, c"[strut] hover: %s repaint %d,%d %dx%d\n",
                toCString(hover.fold("none")(PanelTarget.name)), r.x, r.y, r.w, r.h)
      }
      action.foreach(act)

    // `--click`: one synthetic click per tick, through the C queue and
    // onPointer exactly like a wl_pointer one, at the target's centre (a
    // headless session has no pointer device). A target not on the panel
    // yet (the status feed has not arrived) is retried for a few ticks.
    // `--key`/`--type` steps go through the C key queue the
    // same way, into the config popup once it is open.
    var pendingClicks = cli.script
    var clickWaits    = 0
    def injectClick(): Unit =
      pendingClicks.headOption.foreach { c =>
        val at: Option[(Int, Int, Int)] = c match
          case DetailClick    => Option.when(detail.nonEmpty)((1, 1, 1))
          case t: PanelTarget => PanelView.rectOf(targets(), t).map(r => (0, r.x + r.w / 2, r.y + r.h / 2))
          case _: ScriptKeys  => Option.when(config.nonEmpty)((ConfigSurface, 0, 0))
        at match
          case Some((surf, x, y)) =>
            pendingClicks = pendingClicks.tail
            clickWaits = 0
            c match
              case ScriptKeys(keys) =>
                keys.foreach { (code, shift) =>
                  strut_key_inject(0, surf, code, 1, if shift then 1 else 0)
                  strut_key_inject(0, surf, code, 0, if shift then 1 else 0)
                }
              case _ =>
                strut_pointer_inject(0, surf, x, y, 0, 0)
                strut_pointer_inject(3, surf, 0, 0, PanelPointer.BtnLeft, 1)
                strut_pointer_inject(3, surf, 0, 0, PanelPointer.BtnLeft, 0)
                strut_pointer_inject(1, surf, 0, 0, 0, 0)
          case None =>
            clickWaits += 1
            if clickWaits >= 5 then
              val name = c match
                case DetailClick    => "detail"
                case t: PanelTarget => PanelTarget.name(t)
                case _: ScriptKeys  => "keys (no config popup)"
              Zone:
                stdio.fprintf(stdio.stderr, c"[strut] click: %s is not on the panel, dropped\n", toCString(name))
              pendingClicks = pendingClicks.tail
              clickWaits = 0
      }

    val timerFd = strut_timer_create(TickMs)
    if timerFd < 0 then fail(c"failed to create the tick timer")

    var sensorElapsedMs = 0
    var netSsidElapsedMs = 0

    // Repaint only when some widget's text changes, not per tick. The clock
    // is read every tick (its own 1 Hz); the sensors poll on their own
    // configurable cadence, off the hot path.
    def onTick(): Unit =
      val nextClock = Clock.next(conf.clockFormat, panelState.clock, localTime()).getOrElse(panelState.clock)
      val cpuNow    = cpuReader.poll()
      val memNow    = memReader.poll() // own cadence, called every tick like cpuReader
      val nextCpu   = cpuNow.compact
      val memSuffix = memNow.compactSuffix
      val nextDisk  = DiskFormat.compact(diskReader.poll()) // own 30 s cadence, called every tick like memReader

      netSsidElapsedMs += TickMs
      if netSsidElapsedMs >= NetSsidPollMs then
        netSsidElapsedMs = 0
        lastSsid = readSsid()

      sensorElapsedMs += TickMs
      val (nextThermal, nextBattery, nextNet) =
        if sensorElapsedMs >= conf.sensorPollMs then
          sensorElapsedMs = 0
          memCompact = Memory.compact(readMemory())
          (
            Thermal.compact(readThermalZones(thermalZones)),
            Battery.compact(readBattery(batteryDir)),
            readNet(listIfaces(), lastSsid)
          )
        else
          (panelState.thermal, panelState.battery, panelState.net)
      val nextMemory = memCompact + memSuffix

      status.foreach(_.onTick())

      val next = panelState.copy(
        clock = nextClock, thermal = nextThermal, memory = nextMemory, battery = nextBattery, net = nextNet,
        cpu = nextCpu, disk = nextDisk,
        fields = Map(WidgetKind.Cpu -> cpuNow.fields, WidgetKind.Memory -> memNow.fields))
      if next != panelState then
        panelState = next
        repaint()

      refreshDetail()
      injectClick()

    // SIGUSR2 (design §2 S7/S8's "and on SIGUSR2"): force a disk re-read
    // ahead of its own 30 s cadence, same repaint-only-on-change discipline
    // as onTick — and re-read the config file and
    // apply it as the popup's apply does, when it differs.
    def onReload(): Unit =
      val reread = effectiveConfig(cli)
      if reread != conf then
        stdio.fprintf(stdio.stderr, c"[strut] config: reloaded, applying\n")
        applyConfig(reread)
      val next = panelState.copy(disk = DiskFormat.compact(diskReader.poll(force = true)))
      if next != panelState then
        panelState = next
        repaint()

    // SIGUSR1 (waybar's contract): toggle, same VisibilityEvent a keybinding
    // chord would send (swc's Super+B spawns `pkill -USR1 -x strut`).
    def onToggle(): Unit = applyVisibility(VisibilityEvent.Toggle)

    // The grace timerfd fired: the pointer left while Revealed(Hover) and
    // stayed away for graceMs — collapse back to the sentinel strip.
    def onGrace(): Unit = applyVisibility(VisibilityEvent.GraceElapsed)

    // Due plugin ticks and retries; a re-render repaints only
    // that plugin's slot unless a frame changed size (the layout moved).
    def onPlugins(): Unit =
      plugins.wake(nowMs())
      val changed = plugins.takeChanged()
      if changed.nonEmpty then
        val prev = panelState
        panelState = panelState.copy(plugins = plugins.views)
        if prev.plugins.map(_.size) != panelState.plugins.map(_.size) then repaint()
        else if strut_pixels() != null then
          changed.flatMap(n => PanelView.pluginRect(cfg.edge, buf, panelState, n))
            .flatMap(_.intersect(Rect(0, 0, buf.w, buf.h)))
            .reduceOption((a, b) => a.union(b))
            .foreach { r =>
              raster(PanelView.draws(cfg.edge, buf, panelState, hover), PanelSurface, r)
              strut_present_damage(r.x, r.y, r.w, r.h)
            }

    runLoop(timerFd, signalFd, graceTimerFd, () => status.fold(-1)(_.fd), () => status.foreach(_.onReadable()), TickMs,
      cli.logLoop, onTick, onReload, onToggle, onGrace, onPointer, onKey,
      () => plugins.timeoutMs(nowMs()), onPlugins)

    plugins.close()
    strut_finish()

  private def toCStringEdge(e: Edge): CString = e match
    case Edge.Top    => c"top"
    case Edge.Bottom => c"bottom"
    case Edge.Left   => c"left"
    case Edge.Right  => c"right"

  /** `[strut] visibility: ...` logging — matches `PanelVisibility`'s own case names. */
  private def visibilityName(v: PanelVisibility): String = v match
    case PanelVisibility.Hidden                          => "Hidden"
    case PanelVisibility.Revealed(core.panel.RevealCause.Hover)  => "Revealed(Hover)"
    case PanelVisibility.Revealed(core.panel.RevealCause.Toggle) => "Revealed(Toggle)"
    case PanelVisibility.Pinned                          => "Pinned"

  // ── Painting ────────────────────────────────────────────────────────

  /** The local wall-clock time; the epoch's fields if `localtime_r` fails. */
  private def localTime(): ClockState =
    val t = stackalloc[CInt](7)
    if strut_local_time(t) != 0 then ClockState(1970, 1, 1, 4, 0, 0, 0)
    else ClockState(t(0), t(1), t(2), t(3), t(4), t(5), t(6))

  // ── Sensors: POSIX reads in the shell, pure parsing in core ──

  /**
   * A file's whole text, or `None` on any error — unreadable/missing sources
   * degrade, never fault (R1). Read to EOF in chunks, not `Files.readAllBytes`:
   * sysfs reports every attribute as 4096 bytes, and Scala Native's
   * `readAllBytes` then spins on `read() = 0` forever (it left the
   * panel stuck on `thermal_zone0/type` before its first tick).
   */
  private def readSysFile(path: String): Option[String] =
    try
      val in = new java.io.FileInputStream(path)
      try
        val out = new java.io.ByteArrayOutputStream()
        val buf = new Array[Byte](4096)
        var n   = in.read(buf)
        while n > 0 && out.size() < (1 << 20) do
          out.write(buf, 0, n)
          n = in.read(buf)
        Some(new String(out.toByteArray, "UTF-8"))
      finally in.close()
    catch case _: Exception => None

  /** The first `BAT*` entry of `/sys/class/power_supply`; `None` on a desktop with no battery. */
  private def findBatteryDir(): Option[String] =
    try
      val base = java.nio.file.Paths.get("/sys/class/power_supply")
      if java.nio.file.Files.isDirectory(base) then
        import scala.jdk.CollectionConverters.*
        java.nio.file.Files.list(base).iterator().asScala
          .map(_.getFileName.toString)
          .find(_.startsWith("BAT"))
          .map(name => s"/sys/class/power_supply/$name")
      else None
    catch case _: Exception => None

  private def readBattery(dir: Option[String]): BatteryReading =
    dir match
      case None    => Battery.NoBattery
      case Some(d) => Battery.reading(readSysFile(s"$d/capacity"), readSysFile(s"$d/status"))

  private def readMemory(): MemoryReading =
    Memory.reading(readSysFile("/proc/meminfo"))

  /** Every `thermal_zone*` entry of `/sys/class/thermal`, `Nil` when the subsystem is absent. */
  private def listThermalZones(): List[String] =
    try
      val base = java.nio.file.Paths.get("/sys/class/thermal")
      if java.nio.file.Files.isDirectory(base) then
        import scala.jdk.CollectionConverters.*
        java.nio.file.Files.list(base).iterator().asScala
          .map(_.getFileName.toString)
          .filter(_.startsWith("thermal_zone"))
          .toList.sorted
      else Nil
    catch case _: Exception => Nil

  private def readThermalZones(zones: List[String]): List[ThermalReading] =
    zones.map { zone =>
      val dir = s"/sys/class/thermal/$zone"
      Thermal.reading(readSysFile(s"$dir/type"), readSysFile(s"$dir/temp"))
    }

  // ── Network: getifaddrs + sysfs reads in the shell, assembly and parsing in core ──

  /** Every entry of `/sys/class/net`, `Nil` when the subsystem is absent. */
  private def listIfaces(): List[String] =
    try
      val base = java.nio.file.Paths.get("/sys/class/net")
      if java.nio.file.Files.isDirectory(base) then
        import scala.jdk.CollectionConverters.*
        java.nio.file.Files.list(base).iterator().asScala.map(_.getFileName.toString).toList.sorted
      else Nil
    catch case _: Exception => Nil

  private def ifaceUp(name: String): Boolean =
    val operstate = readSysFile(s"/sys/class/net/$name/operstate").getOrElse("down")
    val carrier   = readSysFile(s"/sys/class/net/$name/carrier")
    NetParse.operUp(operstate, carrier)

  private def toAddr(e: strut.net.IfAddrs.Entry): Addr = e.family match
    case strut.net.IfAddrs.Family.Inet  => Addr.V4(e.text)
    case strut.net.IfAddrs.Family.Inet6 => Addr.V6(e.text)

  /** `getifaddrs(3)`'s entries, grouped by interface; empty on an FFI error (R1 — never faults). */
  private def readAddrsByIface(): Map[String, List[Addr]] =
    strut.net.IfAddrs.list() match
      case Left(_)        => Map.empty
      case Right(entries) => entries.groupBy(_.iface).view.mapValues(_.map(toAddr)).toMap

  /**
   * The network widget's one line of text: the default-route interface
   * (else the first up, non-loopback one) assembled from sysfs
   * `operstate`/`carrier`, `/proc/net/wireless` and `getifaddrs`; no
   * candidate interface renders the design's R1 placeholder ("no link"),
   * never faults.
   */
  private def readNet(ifaces: List[String], ssid: Option[String]): String =
    val defaultRoute = NetParse.defaultRouteIface(readSysFile("/proc/net/route").getOrElse(""))
    val upByName      = ifaces.map(name => name -> ifaceUp(name))
    val wirelessByName = NetParse.wireless(readSysFile("/proc/net/wireless").getOrElse(""))
    val addrsByIface   = readAddrsByIface()

    val reading = NetChoose.choose(defaultRoute, upByName).map { name =>
      NetBuild.build(
        name,
        upByName.toMap.getOrElse(name, false),
        addrsByIface.getOrElse(name, Nil),
        wirelessByName.get(name),
        ssid
      )
    }
    NetFormat.compact(reading, NetMaxColumns)

  /**
   * `sh -c cmd`'s stdout, up to 64 KiB; `None` only if the process cannot
   * even be started — a missing binary or non-zero exit inside the shell
   * still yields `Some` (possibly empty) text, since the command redirects
   * its own stderr (R1). Scala Native's `java.lang.ProcessBuilder` is a
   * real `fork`/`exec`/pipe implementation (`UnixProcess`/`PipeIO`), not
   * the throwing stub `ProcessHandle` is — no FFI needed here.
   */
  private def runCommand(cmd: String): Option[String] =
    try
      val p = new ProcessBuilder("sh", "-c", cmd).start()
      try
        val out = new java.io.ByteArrayOutputStream()
        val buf = new Array[Byte](4096)
        var n   = p.getInputStream.read(buf)
        while n > 0 && out.size() < (1 << 16) do
          out.write(buf, 0, n)
          n = p.getInputStream.read(buf)
        p.waitFor()
        Some(new String(out.toByteArray, "UTF-8"))
      finally
        p.getInputStream.close()
        p.getOutputStream.close()
        p.getErrorStream.close()
    catch case _: Exception => None

  /**
   * The active Wi-Fi SSID via `nmcli -t` (choice: `nmcli`, not
   * `iw` — one line per visible network, no interface argument needed).
   * `LC_ALL=C` keeps `ACTIVE` as `yes`/`no`; stderr is
   * discarded so a missing binary degrades to no SSID, never a fault.
   */
  private def readSsid(): Option[String] =
    runCommand("LC_ALL=C nmcli -t -f ACTIVE,SSID,SIGNAL dev wifi 2>/dev/null")
      .flatMap(text => NetParse.activeSsid(NetParse.nmcliWifi(text)))
