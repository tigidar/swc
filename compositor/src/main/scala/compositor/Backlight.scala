package compositor

import scala.scalanative.unsafe.*
import scala.scalanative.libc.{stdlib, stdio, string}
import scala.scalanative.unsigned.*

private[compositor] object Backlight:

  private def readSysfsInt(path: CString): Int =
    import scala.scalanative.posix.unistd.{read as posixRead, close as posixClose}
    import scala.scalanative.posix.fcntl.{open as posixOpen, O_RDONLY}
    val fd = posixOpen(path, O_RDONLY)
    if fd < 0 then return -1
    val buf = stackalloc[Byte](32)
    val n = posixRead(fd, buf, 31.toUSize)
    posixClose(fd)
    if n <= 0 then return -1
    buf(n.toInt) = 0.toByte
    stdlib.strtol(buf, null, 10).toInt

  private def writeSysfsInt(path: CString, value: Int, label: CString): Unit =
    import scala.scalanative.posix.unistd.{write as posixWrite, close as posixClose}
    import scala.scalanative.posix.fcntl.{open as posixOpen, O_WRONLY}
    val fd = posixOpen(path, O_WRONLY)
    if fd < 0 then
      stdio.fprintf(stdio.stderr, c"[compositor] cannot write to %s (permission denied?)\n", label)
      return
    Zone:
      val str = toCString(value.toString)
      posixWrite(fd, str, string.strlen(str))
    posixClose(fd)

  private def adjustSysfsDevice(
    sysClass: String, devices: Array[String], delta: Int,
    computeNew: (Int, Int, Int) => Int, label: CString
  ): Unit =
    var found = false
    var i = 0
    while i < devices.length && !found do
      Zone:
        val maxPath = toCString(s"/sys/class/$sysClass/${devices(i)}/max_brightness")
        val maxVal = readSysfsInt(maxPath)
        if maxVal >= 0 then
          found = true
          val curPath = toCString(s"/sys/class/$sysClass/${devices(i)}/brightness")
          val curVal = readSysfsInt(curPath)
          if curVal >= 0 then
            val newVal = computeNew(curVal, maxVal, delta)
            writeSysfsInt(curPath, newVal, label)
            stdio.fprintf(stdio.stderr, c"[compositor] %s: %d/%d\n", label, newVal, maxVal)
      i += 1
    if !found then
      stdio.fprintf(stdio.stderr, c"[compositor] no %s device found\n", label)

  private val backlightDevices = Array("amdgpu_bl1", "amdgpu_bl0", "intel_backlight", "acpi_video0")
  private val kbdBacklightDevices = Array("tpacpi::kbd_backlight", "asus::kbd_backlight",
    "smc::kbd_backlight", "platform::kbd_backlight", "hid-0003:258A:0090.0001-backlight")

  def adjustBrightness(deltaPercent: Int): Unit =
    adjustSysfsDevice("backlight", backlightDevices, deltaPercent,
      (cur, max, d) =>
        val step = (max * Math.abs(d)) / 100
        Math.max(1, Math.min(max, cur + (if d > 0 then step else -step))),
      c"brightness")

  def adjustKbdBrightness(delta: Int): Unit =
    adjustSysfsDevice("leds", kbdBacklightDevices, delta,
      (cur, max, d) => Math.max(0, Math.min(max, cur + d)),
      c"kbd backlight")
