package core.output

import munit.FunSuite
import core.output.ModeSelect.Choice

class ModeSelectSpec extends FunSuite:

  /** The head of beast's HDMI-A-1 (Philips 328E1) mode list, in wlroots order. */
  private val philips = List(
    (3840, 2160, 59997),
    (3840, 2160, 60000),
    (3840, 2160, 59940),
    (3840, 2160, 50000),
    (3840, 2160, 30000),
    (3840, 2160, 29970),
    (3840, 2160, 29981),
    (1920, 1080, 60000)
  )

  private def mode(s: String) = OutputConfig.Mode.parse(s)

  test("no configured mode takes the preferred mode without a warning"):
    assertEquals(ModeSelect.choose(philips, None), Choice.Preferred(None))

  test("@60 matches exactly 60.000 Hz before 59.997 Hz"):
    assertEquals(ModeSelect.choose(philips, mode("3840x2160@60")), Choice.Listed(1))

  test("@59.997 matches the 59.997 Hz mode"):
    assertEquals(ModeSelect.choose(philips, mode("3840x2160@59.997")), Choice.Listed(0))

  test("@60 matches a 59.997 Hz mode when it is the only 60 Hz one"):
    assertEquals(ModeSelect.choose(List((3840, 2160, 59997)), mode("3840x2160@60")), Choice.Listed(0))

  test("@30 takes 30.000 Hz over 29.970 and 29.981 Hz"):
    assertEquals(ModeSelect.choose(philips, mode("3840x2160@30")), Choice.Listed(4))

  test("a lower resolution is found by size"):
    assertEquals(ModeSelect.choose(philips, mode("1920x1080@60")), Choice.Listed(7))

  test("an absent mode falls back to the preferred mode with a warning"):
    assertEquals(
      ModeSelect.choose(philips, mode("2560x1080@75")),
      Choice.Preferred(Some("mode 2560x1080@75 not offered, using the preferred mode")))

  test("an empty mode list (headless) falls back to the preferred mode"):
    assert(ModeSelect.choose(Nil, mode("1920x1080@60")).isInstanceOf[Choice.Preferred])
