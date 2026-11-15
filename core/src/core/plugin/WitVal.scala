package core.plugin

/**
 * A Scala-side mirror of `wasmtime_component_val_t` (a tagged
 * union), shaped after the `strut:widget` WIT package
 * ([[core.plugin.FrameDecoder]]): record fields carried by name, variant and
 * enum cases carried by name — the C reader resolves the wasmtime index to
 * the WIT-declared name before building this tree, so [[FrameDecoder]] never
 * sees a bare integer discriminant.
 *
 * `declaredLen` on [[WitVal.ListOf]] lets the C reader stop copying after 257
 * items (enough to detect "more than 256") while still reporting the list's
 * real length for the truncation warning.
 */
enum WitVal:
  case Bool(v: Boolean)
  case U32(v: Long)
  case S32(v: Int)
  case U64(v: Long)
  case Str(utf8: Array[Byte])
  case Enum(name: String)
  case Record(fields: Vector[(String, WitVal)])
  case Variant(name: String, payload: Option[WitVal])
  case ListOf(items: Vector[WitVal], declaredLen: Long)
  case Other(kind: Int)
