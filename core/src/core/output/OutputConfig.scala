package core.output

import com.github.plokhotnyuk.jsoniter_scala.core.*

import scala.util.control.NonFatal

/**
 * One connector's entry in `/etc/swc/config.json` (`swc.desktop.outputs`).
 * `None` = not configured, use the current
 * behaviour. Applying the entries to outputs is not done here.
 */
final case class OutputConfig(
    mode: Option[OutputConfig.Mode],
    scale: Option[Double],
    transform: Option[OutputConfig.Transform],
    position: Option[(Int, Int)],
    mirror: Option[String]
)

object OutputConfig:

  val empty: OutputConfig = OutputConfig(None, None, None, None, None)

  /** Written by `swc.desktop` (`nix/modules/desktop-config.nix`); `$SWC_CONFIG` overrides it. */
  val DefaultPath = "/etc/swc/config.json"

  /** `WxH@Hz`; the refresh is kept in mHz, the unit of `wlr_output_mode.refresh`. */
  final case class Mode(width: Int, height: Int, refreshMHz: Int):
    def render: String =
      val hz = BigDecimal(refreshMHz) / 1000
      s"${width}x$height@${hz.bigDecimal.stripTrailingZeros.toPlainString}"

  object Mode:
    private val Pattern = """^([0-9]+)x([0-9]+)@([0-9.]+)$""".r

    def parse(s: String): Option[Mode] = s match
      case Pattern(w, h, hz) =>
        try
          val width  = w.toInt
          val height = h.toInt
          val mhz    = (BigDecimal(hz) * 1000).setScale(0, BigDecimal.RoundingMode.HALF_UP)
          Option.when(width > 0 && height > 0 && mhz > 0 && mhz.isValidInt)(Mode(width, height, mhz.toInt))
        catch case _: NumberFormatException => None
      case _ => None

  /** The `transform` values of the Nix schema, in `wl_output_transform` order. */
  enum Transform(val name: String):
    case Normal     extends Transform("normal")
    case Rot90      extends Transform("90")
    case Rot180     extends Transform("180")
    case Rot270     extends Transform("270")
    case Flipped    extends Transform("flipped")
    case Flipped90  extends Transform("flipped-90")
    case Flipped180 extends Transform("flipped-180")
    case Flipped270 extends Transform("flipped-270")

  object Transform:
    def parse(s: String): Option[Transform] = values.find(_.name == s)

    /**
     * The `enum wl_output_transform` value for `wlr_output_state_set_transform`,
     * wayland `wayland-server-protocol.h:5593-5621`.
     */
    def wlOutputTransform(t: Transform): Int = t match
      case Normal     => 0
      case Rot90      => 1
      case Rot180     => 2
      case Rot270     => 3
      case Flipped    => 4
      case Flipped90  => 5
      case Flipped180 => 6
      case Flipped270 => 7

    /** The inverse of [[wlOutputTransform]]; an unknown value reads as `normal`. */
    def fromWlOutputTransform(n: Int): Transform =
      values.find(wlOutputTransform(_) == n).getOrElse(Normal)

  /**
   * The `outputs` map of a config file, keyed by connector name, plus one
   * warning per dropped field or entry. Never throws: invalid JSON gives an
   * empty map and one warning. A missing `outputs` key is not a warning.
   */
  def parse(json: String): (Map[String, OutputConfig], List[String]) =
    try
      readFromString[Json](json, Json.readerConfig)(using Json.codec) match
        case Json.Obj(top) =>
          top.get("outputs") match
            case None | Some(Json.Null) => (Map.empty, Nil)
            case Some(Json.Obj(entries)) =>
              val parsed = entries.toList.map { (name, v) => entry(name, v) }
              (parsed.flatMap(_._1).toMap, parsed.flatMap(_._2))
            case Some(_) => (Map.empty, List("config: \"outputs\" is not an object; ignored"))
        case _ => (Map.empty, List("config: top level is not an object; ignored"))
    catch case NonFatal(e) => (Map.empty, List(s"config: invalid JSON (${e.getMessage}); ignored"))

  private def entry(name: String, v: Json): (Option[(String, OutputConfig)], List[String]) =
    v match
      case Json.Obj(fields) =>
        val warnings = List.newBuilder[String]
        def field[A](key: String, expected: String)(f: PartialFunction[Json, Option[A]]): Option[A] =
          fields.get(key) match
            case None | Some(Json.Null) => None
            case Some(j) =>
              val r = f.applyOrElse(j, _ => None)
              if r.isEmpty then warnings += s"config: output $name: $key ${Json.show(j)} is not $expected; ignored"
              r
        val cfg = OutputConfig(
          mode = field("mode", "WxH@Hz") { case Json.Str(s) => Mode.parse(s) },
          scale = field("scale", "a positive number") {
            case Json.Num(n) => Option(n.toDouble).filter(d => d > 0 && !d.isInfinite)
          },
          transform = field("transform", Transform.values.map(_.name).mkString("one of ", "|", "")) {
            case Json.Str(s) => Transform.parse(s)
          },
          position = field("position", "{x, y} with integers") {
            case Json.Obj(p) =>
              (p.get("x"), p.get("y")) match
                case (Some(Json.Num(x)), Some(Json.Num(y))) if x.isValidInt && y.isValidInt => Some((x.toInt, y.toInt))
                case _ => None
          },
          mirror = field("mirror", "another connector's name") { case Json.Str(s) if s != name => Some(s) }
        )
        (Some(name -> cfg), warnings.result())
      case other => (None, List(s"config: output $name: entry ${Json.show(other)} is not an object; ignored"))

  /** The inverse of [[parse]]: `{"outputs":{...}}`, configured fields only. */
  def render(outputs: Map[String, OutputConfig]): String =
    def one(c: OutputConfig): Json =
      Json.Obj(Map.from(
        c.mode.map(m => "mode" -> Json.Str(m.render)) ++
        c.scale.map(s => "scale" -> Json.Num(BigDecimal(s))) ++
        c.transform.map(t => "transform" -> Json.Str(t.name)) ++
        c.position.map((x, y) => "position" -> Json.Obj(Map("x" -> Json.Num(x), "y" -> Json.Num(y)))) ++
        c.mirror.map(m => "mirror" -> Json.Str(m))
      ))
    writeToString[Json](Json.Obj(Map("outputs" -> Json.Obj(outputs.map((k, v) => k -> one(v))))))(using Json.codec)

  /** The JSON subset the reader needs; parsed by jsoniter-scala's streaming reader. */
  private[core] enum Json:
    case Null
    case Bool(b: Boolean)
    case Num(n: BigDecimal)
    case Str(s: String)
    case Arr(items: List[Json])
    case Obj(fields: Map[String, Json])

  private[core] object Json:
    /** Nesting deeper than this is rejected, so hostile input cannot overflow the stack. */
    private val MaxDepth = 64

    /** Warnings go to stderr one per line: no hex dump of the input. */
    val readerConfig: ReaderConfig = ReaderConfig.withAppendHexDumpToParseException(false)

    def show(j: Json): String = j match
      case Null    => "null"
      case Bool(b) => b.toString
      case Num(n)  => n.toString
      case Str(s)  => s"\"$s\""
      case Arr(_)  => "an array"
      case Obj(_)  => "an object"

    val codec: JsonValueCodec[Json] = new JsonValueCodec[Json]:
      def nullValue: Json = Null

      def decodeValue(in: JsonReader, default: Json): Json = read(in, 0)

      private def read(in: JsonReader, depth: Int): Json =
        if depth > MaxDepth then in.decodeError(s"nesting deeper than $MaxDepth")
        in.nextToken() match
          case 'n' => in.readNullOrError(Null, "expected null")
          case 't' | 'f' => in.rollbackToken(); Bool(in.readBoolean())
          case '"' => in.rollbackToken(); Str(in.readString(null))
          case '[' =>
            if in.isNextToken(']') then Arr(Nil)
            else
              in.rollbackToken()
              val items = List.newBuilder[Json]
              items += read(in, depth + 1)
              while in.isNextToken(',') do items += read(in, depth + 1)
              if !in.isCurrentToken(']') then in.arrayEndOrCommaError()
              Arr(items.result())
          case '{' =>
            if in.isNextToken('}') then Obj(Map.empty)
            else
              in.rollbackToken()
              val fields = Map.newBuilder[String, Json]
              fields += in.readKeyAsString() -> read(in, depth + 1)
              while in.isNextToken(',') do fields += in.readKeyAsString() -> read(in, depth + 1)
              if !in.isCurrentToken('}') then in.objectEndOrCommaError()
              Obj(fields.result())
          case _ => in.rollbackToken(); Num(in.readBigDecimal(null))

      def encodeValue(x: Json, out: JsonWriter): Unit = x match
        case Null      => out.writeNull()
        case Bool(b)   => out.writeVal(b)
        case Num(n)    => out.writeVal(n)
        case Str(s)    => out.writeVal(s)
        case Arr(items) =>
          out.writeArrayStart(); items.foreach(encodeValue(_, out)); out.writeArrayEnd()
        case Obj(fields) =>
          out.writeObjectStart()
          fields.foreach { (k, v) => out.writeKey(k); encodeValue(v, out) }
          out.writeObjectEnd()
