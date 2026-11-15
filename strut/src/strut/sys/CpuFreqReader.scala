package strut.sys

import core.sys.cpufreq.{CpuFreq, Policy}

/**
 * `cpufreq/policyN` through [[SysFile]]. The directory
 * is absent on most VMs (design §2 S4) — `Nil` then, never a fault. A
 * `scaling_cur_freq` read on x86 samples APERF/MPERF on that CPU, so a
 * future caller driving this off the panel's 1 Hz `Tick`
 * should poll it at most every second tick (design §2 S4: 2 s), not every
 * one — `cpufreq` is off by default (design §7, Decided) and has no such
 * caller yet; `strut --probe cpufreq` calls [[poll]] once.
 */
final class CpuFreqReader:

  /** Every `policyN` directory's [[Policy]], sorted by id; `Nil` when `cpufreq` does not exist. */
  def poll(): List[Policy] =
    SysFile.list(CpuFreqReader.CpufreqDir)
      .flatMap(name => CpuFreq.policyId(name).map(name -> _))
      .map { case (name, id) =>
        val dir = s"${CpuFreqReader.CpufreqDir}/$name"
        val bodies = CpuFreqReader.AttrKeys.map(key => key -> SysFile.read(s"$dir/$key")).toMap
        CpuFreq.policy(id, bodies)
      }
      .sortBy(_.id)

object CpuFreqReader:
  private val CpufreqDir = "/sys/devices/system/cpu/cpufreq"

  private val AttrKeys = List(
    CpuFreq.CurFreqKey, CpuFreq.MinFreqKey, CpuFreq.MaxFreqKey,
    CpuFreq.GovernorKey, CpuFreq.DriverKey, CpuFreq.EppKey
  )
