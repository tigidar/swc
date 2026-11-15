package core.sys.dev

/**
 * One `/proc/bus/input/devices` record. `ev` and
 * `key` are the `B: EV=` / `B: KEY=` capability bitmaps, `sw` the
 * `B: SW=` one.
 *
 * Choice (the AC's four-field `InputDev` cannot tell a headphone jack from
 * a lid switch — both report only `EV_SW`): `sw` is a trailing field with a
 * `0` default, and [[InputDevs.classify]] separates `Jack` from `Switch` by
 * the jack `SW_*` bits.
 */
final case class InputDev(name: String, handlers: List[String], ev: BigInt, key: BigInt, sw: BigInt = BigInt(0))

enum InputClass:
  case Keyboard, Pointer, Switch, Jack, Button

/** Pure parser and classifier for `/proc/bus/input/devices`. */
object InputDevs:

  private val EvKey = 1
  private val EvSw  = 5

  // Choice (ticket Notes "open choices"): "KEY covers the letter block" =
  // every letter code from KEY_Q (16) to KEY_M (50): Q..P 16-25, A..L 30-38,
  // Z..M 44-50.
  private val LetterKeys: List[Int] = (16 to 25).toList ++ (30 to 38) ++ (44 to 50)

  // SW_HEADPHONE_INSERT 2, SW_MICROPHONE_INSERT 4, SW_LINEOUT_INSERT 6,
  // SW_JACK_PHYSICAL_INSERT 7, SW_VIDEOOUT_INSERT 8, SW_LINEIN_INSERT 13
  // (linux/input-event-codes.h).
  private val JackSw: List[Int] = List(2, 4, 6, 7, 8, 13)

  private val MouseHandler = """mouse\d+""".r

  /** Blank-line separated records; a record with no `N: Name=` line is dropped. Total. */
  def parse(text: String): List[InputDev] =
    blocks(text.linesIterator.toList).flatMap(record)

  private def blocks(lines: List[String]): List[List[String]] =
    lines.foldRight(List(List.empty[String])) { (line, acc) =>
      if line.trim.isEmpty then Nil :: acc else (line :: acc.head) :: acc.tail
    }.filter(_.nonEmpty)

  private def record(lines: List[String]): Option[InputDev] =
    def field(prefix: String): Option[String] =
      lines.find(_.startsWith(prefix)).map(_.drop(prefix.length).trim)
    field("N: Name=").map { raw =>
      val name     = raw.stripPrefix("\"").stripSuffix("\"")
      val handlers = field("H: Handlers=").map(_.split("\\s+").filter(_.nonEmpty).toList).getOrElse(Nil)
      def bits(k: String) = field(s"B: $k=").map(bitmap).getOrElse(BigInt(0))
      InputDev(name, handlers, bits("EV"), bits("KEY"), bits("SW"))
    }

  /**
   * The kernel prints a bitmap as space-separated hex `long` words, most
   * significant first (64-bit words on the 64-bit hosts strut targets). A
   * word that is not hex makes the whole bitmap `0`.
   */
  def bitmap(text: String): BigInt =
    val words = text.trim.split("\\s+").filter(_.nonEmpty).toList
    if words.isEmpty || !words.forall(w => w.length <= 16 && w.forall(c => Character.digit(c, 16) >= 0)) then BigInt(0)
    else words.foldLeft(BigInt(0))((acc, w) => (acc << 64) | BigInt(w, 16))

  def classify(d: InputDev): InputClass =
    if d.ev.testBit(EvKey) && LetterKeys.forall(d.key.testBit) && d.handlers.contains("kbd") then InputClass.Keyboard
    else if d.handlers.exists(MouseHandler.matches) then InputClass.Pointer
    else if d.ev.testBit(EvSw) && JackSw.exists(d.sw.testBit) then InputClass.Jack
    else if d.ev.testBit(EvSw) then InputClass.Switch
    else InputClass.Button

  /**
   * Keyboards and pointers only — `Power Button`, `Sleep Button`, `Video
   * Bus` (Button), `Lid Switch` (Switch) and jacks drop out by class, never
   * by name.
   */
  def peripherals(ds: List[InputDev]): List[InputDev] =
    ds.filter(d => classify(d) == InputClass.Keyboard || classify(d) == InputClass.Pointer)
