package strut.wasm

import scala.scalanative.unsafe.*
import scala.scalanative.unsigned.*
import scala.scalanative.libc.{stdio, string}

import strut.ffi.{WasmKind, Wasmtime}
import strut.ffi.Wasmtime.*

/**
 * `strut --wasm-spike <component.wasm>`: the host half of the
 * WASM plugin design (the wasm-plugin-host design)
 * proven end to end over the wasmtime C API, with no Rust shim.
 *
 * Load → compile → instantiate against the **pure-tier** linker (`host` only)
 * → `init(size { 64, 32 })` → `poll-interval-ms` → print it. Every guest call
 * runs under an epoch deadline driven by a 10 ms ticker thread.
 *
 * Exit codes, asserted by `checks/wasm-spike-test.sh`:
 *   0 ok · 1 load/compile/setup error · 2 instantiation refused (tier
 *   violation) · 3 a guest call trapped (deadline or otherwise) or
 *   `init` returned `err`.
 *
 * Handles are released in reverse order of creation on every path.
 */
object WasmSpike:

  val ExitOk     = 0
  val ExitSetup  = 1
  val ExitRefuse = 2
  val ExitTrap   = 3

  /** Ticker period and per-call budget (design §3: 10 ms ticks, 50 ms budget). */
  private val EpochMs       = 10
  private val DeadlineTicks = 5L

  private val WidgetIface = "strut:widget/widget@0.1.0"
  private val HostIface   = "strut:widget/host@0.1.0"

  /** `host.log`: one stderr line per call, prefixed by the host. */
  private val hostLog: HostFunc =
    (_: Ptr[Byte], _: Ptr[Byte], _: Ptr[Byte], args: Ptr[ComponentVal], nargs: CSize,
     _: Ptr[ComponentVal], _: CSize) =>
      if nargs.toInt >= 1 && args._1.toInt == WasmKind.String then
        val name = args.at2.asInstanceOf[Ptr[ByteVec]]
        stdio.fprintf(stdio.stderr, c"[wasm] %.*s\n", name._1.toInt, name._2)
      null

  def run(path: String): Int =
    checkLayout() match
      case Some(err) => fail(ExitSetup, err)
      case None      => readFile(path) match
        case Left(err)    => fail(ExitSetup, err)
        case Right(bytes) => withEngine(bytes)

  /** The Scala `ComponentVal` mirror must cover the shipped union. */
  private def checkLayout(): Option[String] =
    val cSize   = strut_wasm_val_sizeof().toLong
    val cOffset = strut_wasm_val_of_offset().toLong
    if sizeof[ComponentVal].toLong < cSize || cOffset != 8L then
      Some(s"wasmtime_component_val_t is $cSize bytes, union at $cOffset; mirror is ${sizeof[ComponentVal]} bytes, union at 8")
    else None

  private def readFile(path: String): Either[String, Array[Byte]] =
    try Right(java.nio.file.Files.readAllBytes(java.nio.file.Paths.get(path)))
    catch case e: java.io.IOException => Left(s"cannot read $path: ${e.getMessage}")

  private def withEngine(bytes: Array[Byte]): Int =
    val config = wasm_config_new()
    wasmtime_config_epoch_interruption_set(config, true)
    val engine = wasm_engine_new_with_config(config) // takes `config`
    try
      if strut_wasm_epoch_ticker_start(engine, EpochMs) != 0 then fail(ExitSetup, "epoch ticker thread did not start")
      else
        try withComponent(engine, bytes)
        finally strut_wasm_epoch_ticker_stop()
    finally wasm_engine_delete(engine)

  private def withComponent(engine: Ptr[Byte], bytes: Array[Byte]): Int =
    val out = stackalloc[Ptr[Byte]]()
    val err = wasmtime_component_new(engine, bytes.at(0), bytes.length.toCSize, out)
    if err != null then fail(ExitSetup, s"wasmtime_component_new: ${message(err)}")
    else
      val component = !out
      try
        reportImports(engine, component)
        withStore(engine, component)
      finally wasmtime_component_delete(component)

  /** Introspection probe: the component's import names, before instantiation. */
  private def reportImports(engine: Ptr[Byte], component: Ptr[Byte]): Unit =
    val ty = wasmtime_component_type(component)
    try
      val n    = wasmtime_component_type_import_count(ty, engine).toInt
      val ext  = stackalloc[Ptr[Byte]]()
      val name = stackalloc[CString]()
      val len  = stackalloc[CSize]()
      for i <- 0 until n do
        if wasmtime_component_type_import_nth(ty, engine, i.toCSize, name, len, ext) then
          stdio.fprintf(stdio.stderr, c"[wasm] import %.*s\n", (!len).toInt, !name)
          wasmtime_component_extern_delete(!ext)
    finally wasmtime_component_type_delete(ty)

  private def withStore(engine: Ptr[Byte], component: Ptr[Byte]): Int =
    val store = wasmtime_store_new(engine, null, null)
    try
      val ctx = wasmtime_store_context(store)
      withLinker(engine, ctx, component)
    finally wasmtime_store_delete(store)

  private def withLinker(engine: Ptr[Byte], ctx: Ptr[Byte], component: Ptr[Byte]): Int =
    val linker = wasmtime_component_linker_new(engine)
    try
      defineHost(linker) match
        case Some(err) => fail(ExitSetup, err)
        case None      =>
          val instance = stackalloc[ComponentInstance]()
          // With epoch interruption on, the store's deadline starts at 0 ticks:
          // instantiation itself runs wasm and traps `interrupt` without this.
          wasmtime_context_set_epoch_deadline(ctx, DeadlineTicks.toULong)
          val err = wasmtime_component_linker_instantiate(linker, ctx, component, instance)
          if err != null then fail(ExitRefuse, s"instantiate refused: ${message(err)}")
          else callExports(ctx, component, instance)
    finally wasmtime_component_linker_delete(linker)

  /** The pure tier: `strut:widget/host@0.1.0` with `log`, nothing else. */
  private def defineHost(linker: Ptr[Byte]): Option[String] =
    val root = wasmtime_component_linker_root(linker)
    try
      val hostOut = stackalloc[Ptr[Byte]]()
      Zone:
        val err = wasmtime_component_linker_instance_add_instance(
          root, toCString(HostIface), HostIface.length.toCSize, hostOut)
        if err != null then Some(s"define $HostIface: ${message(err)}")
        else
          val host = !hostOut
          try
            val err2 = wasmtime_component_linker_instance_add_func(
              host, c"log", 3.toCSize, hostLog, null, null)
            if err2 != null then Some(s"define $HostIface#log: ${message(err2)}") else None
          finally wasmtime_component_linker_instance_delete(host)
    finally wasmtime_component_linker_instance_delete(root)

  private def callExports(ctx: Ptr[Byte], component: Ptr[Byte], instance: Ptr[ComponentInstance]): Int =
    val init = stackalloc[ComponentFunc]()
    lookup(ctx, component, instance, "init", init) match
      case Some(err) => fail(ExitSetup, err)
      case None =>
        val args   = stackalloc[ComponentVal]()
        val result = stackalloc[ComponentVal]()
        strut_wasm_val_size_record(args, 64.toUInt, 32.toUInt)
        string.memset(result.asInstanceOf[Ptr[Byte]], 0, sizeof[ComponentVal])
        wasmtime_context_set_epoch_deadline(ctx, DeadlineTicks.toULong)
        val err = wasmtime_component_func_call(init, ctx, args, 1.toCSize, result, 1.toCSize)
        wasmtime_component_val_delete(args)
        if err != null then fail(ExitTrap, s"init trapped: ${message(err)}")
        else
          val ok = result._1.toInt == WasmKind.Result && !result.at2.asInstanceOf[Ptr[CBool]]
          wasmtime_component_val_delete(result)
          if !ok then fail(ExitTrap, "init returned err")
          else pollInterval(ctx, component, instance)

  private def pollInterval(ctx: Ptr[Byte], component: Ptr[Byte], instance: Ptr[ComponentInstance]): Int =
    val poll = stackalloc[ComponentFunc]()
    lookup(ctx, component, instance, "poll-interval-ms", poll) match
      case Some(err) => fail(ExitSetup, err)
      case None =>
        val result = stackalloc[ComponentVal]()
        string.memset(result.asInstanceOf[Ptr[Byte]], 0, sizeof[ComponentVal])
        wasmtime_context_set_epoch_deadline(ctx, DeadlineTicks.toULong)
        val t0  = System.nanoTime()
        val err = wasmtime_component_func_call(poll, ctx, null, 0.toCSize, result, 1.toCSize)
        if err != null then
          val ms = (System.nanoTime() - t0) / 1000000L
          fail(ExitTrap, s"poll-interval-ms trapped after $ms ms: ${message(err)}")
        else if result._1.toInt != WasmKind.U32 then
          val kind = result._1.toInt
          wasmtime_component_val_delete(result)
          fail(ExitSetup, s"poll-interval-ms returned kind $kind, expected u32")
        else
          val v = (!result.at2.asInstanceOf[Ptr[CUnsignedInt]]).toLong
          wasmtime_component_val_delete(result)
          Zone(stdio.printf(c"poll-interval-ms = %s\n", toCString(v.toString)))
          ExitOk

  /** `<WidgetIface>` → `<fn>` export index → `out`; both indices freed here. */
  private def lookup(
    ctx: Ptr[Byte],
    component: Ptr[Byte],
    instance: Ptr[ComponentInstance],
    fn: String,
    out: Ptr[ComponentFunc]
  ): Option[String] = Zone:
    val iface = wasmtime_component_get_export_index(component, null, toCString(WidgetIface), WidgetIface.length.toCSize)
    if iface == null then Some(s"no export $WidgetIface")
    else
      try
        val idx = wasmtime_component_get_export_index(component, iface, toCString(fn), fn.length.toCSize)
        if idx == null then Some(s"no export $WidgetIface#$fn")
        else
          try
            if wasmtime_component_instance_get_func(instance, ctx, idx, out) then None
            else Some(s"$WidgetIface#$fn is not a function")
          finally wasmtime_component_export_index_delete(idx)
      finally wasmtime_component_export_index_delete(iface)

  /** Reads and deletes `err`: no `wasmtime_error_t` is left unread. */
  private def message(err: Ptr[Byte]): String =
    val vec = stackalloc[ByteVec]()
    wasmtime_error_message(err, vec)
    val data  = vec._2
    val bytes = new Array[Byte](vec._1.toInt)
    var i = 0
    while i < bytes.length do
      bytes(i) = data(i)
      i += 1
    wasm_byte_vec_delete(vec)
    wasmtime_error_delete(err)
    new String(bytes, "UTF-8")

  private def fail(code: Int, msg: String): Int =
    Zone(stdio.fprintf(stdio.stderr, c"strut: wasm-spike: %s\n", toCString(msg)))
    code
