package strut.plugin

import scala.scalanative.unsafe.*
import scala.scalanative.libc.stdio
import scala.scalanative.posix.unistd

import core.plugin.{FrameDecoder, PluginCheck, PluginSpec, PluginTier, PreopenPolicy, TierPolicy}
import core.plugin.PluginCheck.*

/**
 * `strut --plugin-check <path>[:tier]` — one headless pass over
 * a widget component with [[PluginHost]] / [[Guest]] and
 * `FrameDecoder` (same deadline, same bounds): list its
 * imports and exports, judge them against the tier (before any guest code
 * runs), then `init`, `poll-interval-ms`, `handle(tick)` and `render`, and
 * print the decoded frame. Stdout carries one item per line; `host.log`
 * goes to stderr as in the panel. The exit codes are [[PluginCheck]]'s.
 *
 * The guest runs under its real tier linker with the
 * `--preopen` grants (resolved and judged as on the panel's load path, one
 * `preopen <host> -> <guest> ro` line each), so exit 0 means "runs under
 * this grant"; a refused grant is exit 2 before any guest code.
 */
object PluginCheckRun:

  def run(a: Args): Int =
    val bytes =
      try Right(java.nio.file.Files.readAllBytes(java.nio.file.Paths.get(a.path)))
      catch case e: Exception => Left(s"${a.path}: cannot read: ${e.getMessage}")
    bytes match
      case Left(err) => invalid(err)
      case Right(b) =>
        line(s"file: ${a.path} (${b.length} bytes, sha256 ${Sha256.hex(b)})")
        PluginHost.open() match
          case Left(err) => invalid(s"host: $err")
          case Right(host) =>
            try withHost(host, a, b)
            finally host.close()

  private def withHost(host: PluginHost, a: Args, bytes: Array[Byte]): Int =
    host.compile(bytes) match
      case Left(err) => invalid(s"not a component: $err")
      case Right(component) =>
        val iface = ComponentImports.of(host.engine, component)
        listLines("imports", iface.imports).foreach(line)
        listLines("exports", iface.exports).foreach(line)
        val bad = TierPolicy.check(a.tier, iface.imports)
        line(tierLine(a.tier, bad))
        if bad.nonEmpty then ExitTier
        else
          // The grants are judged as on the panel's load path; a pure check gets none.
          val spec0 = PluginSpec(pluginName(a.path), a.path, a.tier, if a.tier == PluginTier.Pure then Nil else a.preopen)
          // The admin cap, over this spec's own ask, before the deny-list runs.
          val (policyPath, policy, loadWarnings) = PolicyLoad.load()
          val (capped, capWarnings) = core.panel.Policy.capPlugins(policy, List(spec0), policyPath)
          line(s"policy: $policyPath")
          (loadWarnings ++ capWarnings).foreach(line)
          capped.headOption match
            case None =>
              line("plugin skipped by policy")
              ExitTier
            case Some(spec1) =>
              PluginRuntime.admit(spec1, iface.imports) match
                case Left(why) =>
                  line(why)
                  ExitTier
                case Right((spec, warnings)) =>
                  spec.preopen.foreach(p => line(PreopenPolicy.grantLine(p)))
                  if warnings.nonEmpty then warningLines(warnings).foreach(line)
                  ComponentImports.missingWidgetFuncs(component) match
                    case missing @ (_ :: _) => invalid(s"missing export: ${missing.mkString(" ")}")
                    case Nil =>
                      val guest = new Guest(host, spec, component, a.max, policy.procfsAllow)
                      try runGuest(guest, a)
                      finally guest.close()

  private def runGuest(guest: Guest, a: Args): Int =
    val initCall = s"init(${a.max.w}x${a.max.h})"
    guest.start() match
      case Left(ev @ (core.plugin.PluginEvent.InitErr(_) | core.plugin.PluginEvent.DecodeErr(_))) =>
        report(initCall, ev)
      case Left(ev) =>
        // Choice: `Guest.start` runs instantiate + init +
        // poll-interval-ms as one step, so a trap there is reported as `start`.
        report(s"start(${a.max.w}x${a.max.h})", ev)
      case Right(interval) =>
        line(s"$initCall: ok")
        line(s"poll-interval-ms: $interval")
        val before = rssKiB()
        rounds(guest, a, interval, 0) match
          case Some(code) => code
          case None =>
            if a.renders > 1 then line(s"rss: ${before.fold("?")(_.toString)} -> ${rssKiB().fold("?")(_.toString)} KiB (${a.renders} renders)")
            ExitOk

  /** `handle(tick)` + `render` rounds `i until renders`, printing the first; `Some(exit)` on a failed call. */
  @annotation.tailrec
  private def rounds(guest: Guest, a: Args, interval: Long, i: Int): Option[Int] =
    if i >= a.renders then None
    else
      val now   = i.toLong * interval
      val print = i == 0
      val tickCall = s"handle(tick($now))"
      guest.tick(now) match
        case Left(ev) => Some(report(tickCall, ev))
        case Right(wants) =>
          if print then line(s"$tickCall: $wants")
          guest.render() match
            case Left(ev) => Some(report("render", ev))
            case Right(v) =>
              if print then
                val d = FrameDecoder.decode(v, a.max)
                renderLines(d).foreach(line)
                warningLines(d.warnings).foreach(line)
              rounds(guest, a, interval, i + 1)

  private def report(call: String, ev: core.plugin.PluginEvent): Int =
    val (text, code) = failure(ev)
    line(s"$call: $text")
    code

  private def invalid(msg: String): Int =
    line(s"error: $msg")
    ExitInvalid

  private def rssKiB(): Option[Long] =
    try
      // procfs reports size 0, so read to EOF rather than `Files.readAllBytes`.
      val in = new java.io.FileInputStream("/proc/self/statm")
      val buf = new Array[Byte](256)
      val n = try in.read(buf) finally in.close()
      val text = if n > 0 then new String(buf, 0, n, "UTF-8") else ""
      PluginCheck.rssKiB(text, unistd.sysconf(unistd._SC_PAGESIZE).toLong)
    catch case _: Exception => None

  /** One stdout line, flushed so it orders with the guest's `host.log` lines on stderr. */
  private def line(s: String): Unit =
    Zone:
      stdio.fprintf(stdio.stdout, c"%s\n", toCString(s))
    stdio.fflush(stdio.stdout)
