package strut.plugin

import scala.scalanative.unsafe.*

import core.plugin.WitVal
import strut.ffi.{WasmKind, Wasmtime}
import strut.ffi.Wasmtime.ComponentVal

/**
 * `wasmtime_component_val_t` (wasmtime 48.0.1's tagged union)
 * → [[core.plugin.WitVal]], the mirror `core.plugin.FrameDecoder` decodes.
 * Covers every arm `frame` uses — record, list, variant, enum, string,
 * `u32`, `s32` — plus `bool`/`u64`; anything else is `WitVal.Other(kind)`.
 *
 * Layout (checked once against `strut_wasm.c`'s `sizeof`/`offsetof` by
 * [[checkLayout]]): `kind` is the first byte, the union `of` sits at 8;
 * string/enum/variant-name are `wasm_name_t { size_t size; char *data; }`,
 * list/record are `{ size_t size; T *data; }`, a list item is one 32-byte
 * value, a record entry is a `wasm_name_t` then the value (48 bytes), a
 * variant is its case name then a pointer to the payload (null: no payload).
 *
 * Bounded: at most [[MaxItems]] list items are read (`declaredLen` carries
 * the real length), at most [[MaxStringBytes]] string bytes copied, and a
 * value nested deeper than [[MaxDepth]] reads as `Other`. Reading never
 * frees: the caller deletes the result value with
 * `wasmtime_component_val_delete` (choice: `val_delete`, since
 * `wasmtime_component_func_post_return` is a deprecated no-op in 48.0.1).
 */
object ValReader:

  val MaxItems       = 257
  val MaxStringBytes = 1028
  val MaxDepth       = 4

  private val ValSize    = 32L
  private val OfOffset   = 8L
  private val EntrySize  = 48L
  private val EntryVal   = 16L
  private val VariantVal = 24L

  /** `None` when the shipped header matches the offsets above; else why not. */
  def checkLayout(): Option[String] =
    val facts = List(
      ("sizeof(wasmtime_component_val_t)", Wasmtime.strut_wasm_val_sizeof().toLong, ValSize),
      ("offsetof(val, of)", Wasmtime.strut_wasm_val_of_offset().toLong, OfOffset),
      ("sizeof(valrecord_entry_t)", Wasmtime.strut_wasm_record_entry_sizeof().toLong, EntrySize),
      ("offsetof(valrecord_entry_t, val)", Wasmtime.strut_wasm_record_entry_val_offset().toLong, EntryVal),
      ("offsetof(val, of.variant.val)", Wasmtime.strut_wasm_variant_val_offset().toLong, VariantVal)
    )
    facts.collectFirst { case (what, c, mirror) if c != mirror => s"$what is $c in the header, $mirror in ValReader" }

  def read(p: Ptr[ComponentVal]): WitVal = readAt(p.asInstanceOf[Ptr[Byte]], 0)

  private def u8(p: Ptr[Byte]): Int        = (!p).toInt & 0xff
  private def i32(p: Ptr[Byte]): Int       = !p.asInstanceOf[Ptr[CInt]]
  private def i64(p: Ptr[Byte]): Long      = !p.asInstanceOf[Ptr[CLongLong]]
  private def ptr(p: Ptr[Byte]): Ptr[Byte] = !p.asInstanceOf[Ptr[Ptr[Byte]]]

  /** A `wasm_name_t`'s bytes, at most `max` of them. */
  private def bytes(name: Ptr[Byte], max: Int): Array[Byte] =
    val len  = math.min(i64(name), max.toLong).toInt
    val data = ptr(name + 8)
    val out  = new Array[Byte](math.max(0, len))
    var i = 0
    while i < out.length do
      out(i) = data(i)
      i += 1
    out

  private def name(p: Ptr[Byte]): String = new String(bytes(p, 64), "UTF-8")

  private def readAt(v: Ptr[Byte], depth: Int): WitVal =
    val kind = u8(v)
    val of   = v + OfOffset
    if depth > MaxDepth then WitVal.Other(kind)
    else kind match
      case WasmKind.Bool   => WitVal.Bool(u8(of) != 0)
      case WasmKind.S32    => WitVal.S32(i32(of))
      case WasmKind.U32    => WitVal.U32(i32(of).toLong & 0xffffffffL)
      case WasmKind.U64    => WitVal.U64(i64(of))
      case WasmKind.String => WitVal.Str(bytes(of, MaxStringBytes))
      case WasmKind.Enum   => WitVal.Enum(name(of))
      case WasmKind.List =>
        val len  = i64(of)
        val data = ptr(of + 8)
        val n    = math.min(len, MaxItems.toLong).toInt
        WitVal.ListOf(Vector.tabulate(n)(i => readAt(data + i * ValSize, depth + 1)), len)
      case WasmKind.Record =>
        val len  = i64(of)
        val data = ptr(of + 8)
        val n    = math.min(len, MaxItems.toLong).toInt
        WitVal.Record(Vector.tabulate(n) { i =>
          val e = data + i * EntrySize
          name(e) -> readAt(e + EntryVal, depth + 1)
        })
      case WasmKind.Variant =>
        val payload = ptr(v + VariantVal)
        WitVal.Variant(name(of), if payload == null then None else Some(readAt(payload, depth + 1)))
      case other => WitVal.Other(other)
