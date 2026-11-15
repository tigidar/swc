package strut.ffi

import scala.scalanative.unsafe.*

/**
 * FFI to the wasmtime C API's component model (`<wasmtime/component.h>`,
 * wasmtime 48.0.1) plus the three helpers in `strut_wasm.c`.
 *
 * Every handle is an opaque `Ptr[Byte]`. The two by-value handle structs
 * (`wasmtime_component_instance_t`, `wasmtime_component_func_t`) and the
 * tagged union `wasmtime_component_val_t` get `CStruct` mirrors sized for the
 * shipped header; `WasmSpike` checks the union's size and offset against
 * `strut_wasm_val_sizeof` / `strut_wasm_val_of_offset` before any call.
 */
@extern
object Wasmtime:

  /** `{ uint64_t store_id; uint32_t __private; }` — 16 bytes. */
  type ComponentInstance = CStruct2[CUnsignedLongLong, CUnsignedInt]

  /** `{ struct { uint64_t; uint32_t; }; uint32_t; void*; }` — 32 bytes, align 8 (wasmtime >= 50; `strut_wasm.c` asserts the size). */
  type ComponentFunc = CStruct5[CUnsignedLongLong, CUnsignedInt, CUnsignedInt, CUnsignedInt, Ptr[Byte]]

  /**
   * `{ uint8_t kind; union of; }` — the largest arm (variant: name + pointer)
   * is 24 bytes, so 32 in all. Read `kind` from `_1` and the `u32`/`bool`/
   * `result.is_ok` arms through `at2`; nothing else is decoded here.
   */
  type ComponentVal = CStruct4[CUnsignedChar, CLongLong, CLongLong, CLongLong]

  /** `wasm_byte_vec_t` / `wasm_name_t`: `{ size_t size; char *data; }`. */
  type ByteVec = CStruct2[CSize, Ptr[Byte]]

  /** `wasmtime_component_func_callback_t`. */
  type HostFunc = CFuncPtr7[
    Ptr[Byte],          // data
    Ptr[Byte],          // wasmtime_context_t *
    Ptr[Byte],          // const wasmtime_component_func_type_t *
    Ptr[ComponentVal],  // args
    CSize,              // nargs
    Ptr[ComponentVal],  // results
    CSize,              // nresults
    Ptr[Byte]           // wasmtime_error_t * (null = ok)
  ]

  /** `ptrdiff_t (*)(void *data, const unsigned char *buf, size_t len)` — a guest's stdout/stderr write. */
  type WasiWrite = CFuncPtr3[Ptr[Byte], Ptr[Byte], CSize, CSSize]

  // ── engine / config / store ───────────────────────────────────────────
  def wasm_config_new(): Ptr[Byte] = extern
  def wasmtime_config_epoch_interruption_set(config: Ptr[Byte], enable: CBool): Unit = extern
  /** Takes ownership of `config`. */
  def wasm_engine_new(): Ptr[Byte] = extern
  def wasm_engine_new_with_config(config: Ptr[Byte]): Ptr[Byte] = extern
  def wasm_engine_delete(engine: Ptr[Byte]): Unit = extern
  def wasmtime_engine_increment_epoch(engine: Ptr[Byte]): Unit = extern

  def wasmtime_store_new(engine: Ptr[Byte], data: Ptr[Byte], finalizer: Ptr[Byte]): Ptr[Byte] = extern
  def wasmtime_store_context(store: Ptr[Byte]): Ptr[Byte] = extern
  def wasmtime_store_delete(store: Ptr[Byte]): Unit = extern
  def wasmtime_context_set_epoch_deadline(context: Ptr[Byte], ticksBeyondCurrent: CUnsignedLongLong): Unit = extern

  // ── errors ────────────────────────────────────────────────────────────
  def wasmtime_error_message(error: Ptr[Byte], out: Ptr[ByteVec]): Unit = extern
  def wasmtime_error_delete(error: Ptr[Byte]): Unit = extern
  def wasm_byte_vec_delete(vec: Ptr[ByteVec]): Unit = extern

  // ── component ─────────────────────────────────────────────────────────
  def wasmtime_component_new(engine: Ptr[Byte], buf: Ptr[Byte], len: CSize, out: Ptr[Ptr[Byte]]): Ptr[Byte] = extern
  def wasmtime_component_delete(component: Ptr[Byte]): Unit = extern
  def wasmtime_component_get_export_index(
    component: Ptr[Byte],
    instanceExportIndex: Ptr[Byte],
    name: CString,
    nameLen: CSize
  ): Ptr[Byte] = extern
  def wasmtime_component_export_index_delete(index: Ptr[Byte]): Unit = extern

  // ── component type introspection (answers the design's Open Question) ─
  def wasmtime_component_type(component: Ptr[Byte]): Ptr[Byte] = extern
  def wasmtime_component_type_delete(ty: Ptr[Byte]): Unit = extern
  def wasmtime_component_type_import_count(ty: Ptr[Byte], engine: Ptr[Byte]): CSize = extern
  /** `externOut` receives a `wasmtime_component_extern_t*`, freed with `_extern_delete` (wasmtime >= 50). */
  def wasmtime_component_type_import_nth(
    ty: Ptr[Byte],
    engine: Ptr[Byte],
    nth: CSize,
    nameOut: Ptr[CString],
    nameLenOut: Ptr[CSize],
    externOut: Ptr[Ptr[Byte]]
  ): CBool = extern
  def wasmtime_component_type_export_count(ty: Ptr[Byte], engine: Ptr[Byte]): CSize = extern
  /** As `_import_nth`, over the exports. */
  def wasmtime_component_type_export_nth(
    ty: Ptr[Byte],
    engine: Ptr[Byte],
    nth: CSize,
    nameOut: Ptr[CString],
    nameLenOut: Ptr[CSize],
    externOut: Ptr[Ptr[Byte]]
  ): CBool = extern
  def wasmtime_component_extern_delete(ext: Ptr[Byte]): Unit = extern

  // ── linker ────────────────────────────────────────────────────────────
  def wasmtime_component_linker_new(engine: Ptr[Byte]): Ptr[Byte] = extern
  def wasmtime_component_linker_delete(linker: Ptr[Byte]): Unit = extern
  def wasmtime_component_linker_root(linker: Ptr[Byte]): Ptr[Byte] = extern
  def wasmtime_component_linker_instance_add_instance(
    linkerInstance: Ptr[Byte],
    name: CString,
    nameLen: CSize,
    out: Ptr[Ptr[Byte]]
  ): Ptr[Byte] = extern
  def wasmtime_component_linker_instance_add_func(
    linkerInstance: Ptr[Byte],
    name: CString,
    nameLen: CSize,
    callback: HostFunc,
    data: Ptr[Byte],
    finalizer: Ptr[Byte]
  ): Ptr[Byte] = extern
  def wasmtime_component_linker_instance_delete(linkerInstance: Ptr[Byte]): Unit = extern
  def wasmtime_component_linker_instantiate(
    linker: Ptr[Byte],
    context: Ptr[Byte],
    component: Ptr[Byte],
    instanceOut: Ptr[ComponentInstance]
  ): Ptr[Byte] = extern

  // ── WASI (the readonly / net tiers) ───────────────────────────────────
  /** Every WASI p2 interface, all or nothing — the tier boundary is the import check before instantiation. */
  def wasmtime_component_linker_add_wasip2(linker: Ptr[Byte]): Ptr[Byte] = extern
  /** `wasi:http/types` + `outgoing-handler`; needs `_add_wasip2` first. */
  def wasmtime_component_linker_add_wasi_http(linker: Ptr[Byte]): Ptr[Byte] = extern
  /** Empty: no args, no env, no preopens, no network, stdin empty, stdout/stderr discarded. */
  def wasi_config_new(): Ptr[Byte] = extern
  def wasi_config_delete(config: Ptr[Byte]): Unit = extern
  /** `fsMutable = false`: only read operations under `guest`. `false` when `host` cannot be opened. */
  def wasi_config_preopen_dir(config: Ptr[Byte], host: CString, guest: CString, fsMutable: CBool): CBool = extern
  def wasi_config_inherit_network(config: Ptr[Byte]): Unit = extern
  def wasi_config_allow_ip_name_lookup(config: Ptr[Byte], enable: CBool): Unit = extern
  /** `callback(data, buf, len)` per write; returns bytes written (negative = OS error). */
  def wasi_config_set_stdout_custom(config: Ptr[Byte], callback: WasiWrite, data: Ptr[Byte], finalizer: Ptr[Byte]): Unit = extern
  def wasi_config_set_stderr_custom(config: Ptr[Byte], callback: WasiWrite, data: Ptr[Byte], finalizer: Ptr[Byte]): Unit = extern
  /** Takes ownership of `wasi`, even on error. */
  def wasmtime_context_set_wasi(context: Ptr[Byte], wasi: Ptr[Byte]): Ptr[Byte] = extern
  def wasmtime_context_set_wasi_http(context: Ptr[Byte]): Unit = extern

  // ── instance / func / val ─────────────────────────────────────────────
  def wasmtime_component_instance_get_func(
    instance: Ptr[ComponentInstance],
    context: Ptr[Byte],
    exportIndex: Ptr[Byte],
    funcOut: Ptr[ComponentFunc]
  ): CBool = extern
  def wasmtime_component_func_call(
    func: Ptr[ComponentFunc],
    context: Ptr[Byte],
    args: Ptr[ComponentVal],
    nargs: CSize,
    results: Ptr[ComponentVal],
    nresults: CSize
  ): Ptr[Byte] = extern
  def wasmtime_component_val_delete(value: Ptr[ComponentVal]): Unit = extern

  // ── strut_wasm.c ──────────────────────────────────────────────────────
  def strut_wasm_val_sizeof(): CSize = extern
  def strut_wasm_val_of_offset(): CSize = extern
  /** `out` ← `size { w, h }`; free with `wasmtime_component_val_delete`. */
  def strut_wasm_val_size_record(out: Ptr[ComponentVal], w: CUnsignedInt, h: CUnsignedInt): Unit = extern
  /** Reader layout facts: `wasmtime_component_valrecord_entry_t` stride (48), its `val` offset (16), `of.variant.val` (24). */
  def strut_wasm_record_entry_sizeof(): CSize = extern
  def strut_wasm_record_entry_val_offset(): CSize = extern
  def strut_wasm_variant_val_offset(): CSize = extern
  /** `out` ← `input::tick(nowMs)`; free with `wasmtime_component_val_delete`. */
  def strut_wasm_val_tick(out: Ptr[ComponentVal], nowMs: CUnsignedLongLong): Unit = extern
  /** `out` ← `result<string, string>` (`ok` when `isOk`), `len` bytes of `buf` copied; wasmtime-owned. */
  def strut_wasm_val_result_string(out: Ptr[ComponentVal], isOk: CBool, buf: Ptr[Byte], len: CSize): Unit = extern
  def strut_wasm_epoch_ticker_start(engine: Ptr[Byte], periodMs: CInt): CInt = extern
  def strut_wasm_epoch_ticker_stop(): Unit = extern

/** `wasmtime_component_valkind_t` values used by the spike and `strut.plugin.ValReader`. */
object WasmKind:
  val Bool: Int    = 0
  val S32: Int     = 5
  val U32: Int     = 6
  val U64: Int     = 8
  val String: Int  = 12
  val List: Int    = 13
  val Record: Int  = 14
  val Variant: Int = 16
  val Enum: Int    = 17
  val Result: Int  = 19
