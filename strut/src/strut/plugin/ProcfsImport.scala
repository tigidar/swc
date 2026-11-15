package strut.plugin

import scala.scalanative.unsafe.*
import scala.scalanative.unsigned.*
import scala.scalanative.libc.{stdio, stdlib}

import core.plugin.{ProcFile, ProcfsRead}
import strut.ffi.WasmKind
import strut.ffi.Wasmtime.*
import strut.sys.SysFile

/**
 * The `strut:widget/procfs@0.2.0` host import — `read(file)`
 * over the closed enum of `/proc` root files ([[ProcFile]]), for the
 * `readonly` and `net` tiers. One function, `read`, defined on the guest's
 * linker (wasmtime 48.0.1's `wasmtime_component_linker_instance_add_func`;
 * the C API has no single `linker_define_func`). The enum case maps to
 * [[ProcFile.path]], read through [[SysFile.read]] with a
 * [[ProcfsRead.MaxBytes]] cap; never a path parameter, never a listing.
 *
 * The callback's `data` is a [[Data]] the [[Guest]] owns: its name (for the
 * log), the effective policy's `procfsAllow` as a bit per
 * [[ProcFile.ordinal]], and the bits of the files already logged — each
 * refusal or failed read is logged once per file per guest life, so a
 * polling widget cannot flood strut's stderr.
 */
object ProcfsImport:

  val Iface = "strut:widget/procfs@0.2.0"

  /** `{ name, allow bits, logged bits }`. */
  type Data = CStruct3[CString, CInt, CInt]

  /** A [[Data]] for `name` (borrowed, outlives it) and `allow`; free with [[freeData]]. */
  def newData(name: CString, allow: Set[ProcFile]): Ptr[Data] =
    val d = stdlib.malloc(sizeof[Data]).asInstanceOf[Ptr[Data]]
    d._1 = name
    d._2 = allow.foldLeft(0)((bits, f) => bits | (1 << f.ordinal))
    d._3 = 0
    d

  def freeData(d: Ptr[Data]): Unit = stdlib.free(d.asInstanceOf[Ptr[Byte]])

  def allowed(bits: Int): Set[ProcFile] = ProcFile.values.filter(f => (bits & (1 << f.ordinal)) != 0).toSet

  /** Defines `procfs` with `read` under `root`; `Some(error)` when wasmtime refuses. */
  def define(root: Ptr[Byte], data: Ptr[Data]): Option[String] =
    val out = stackalloc[Ptr[Byte]]()
    Zone:
      val err = wasmtime_component_linker_instance_add_instance(root, toCString(Iface), Iface.length.toCSize, out)
      if err != null then Some(s"define $Iface: ${PluginHost.message(err)}")
      else
        val inst = !out
        try
          val err2 = wasmtime_component_linker_instance_add_func(inst, c"read", 4.toCSize, read, data.asInstanceOf[Ptr[Byte]], null)
          if err2 != null then Some(s"define $Iface#read: ${PluginHost.message(err2)}") else None
        finally wasmtime_component_linker_instance_delete(inst)

  /** `read(f: file) -> result<string, string>`; the enum arrives as its case name. */
  private val read: HostFunc =
    (data: Ptr[Byte], _: Ptr[Byte], _: Ptr[Byte], args: Ptr[ComponentVal], nargs: CSize,
     results: Ptr[ComponentVal], nresults: CSize) =>
      if nresults.toInt >= 1 then
        val d = data.asInstanceOf[Ptr[Data]]
        val caseName =
          if nargs.toInt >= 1 && args._1.toInt == WasmKind.Enum then
            val v    = args.at2.asInstanceOf[Ptr[ByteVec]]
            val src  = v._2
            val bytes = new Array[Byte](v._1.toInt)
            var i = 0
            while i < bytes.length do
              bytes(i) = src(i)
              i += 1
            new String(bytes, "UTF-8")
          else ""
        val answer =
          try ProcfsRead.answer(caseName, allowed(d._2), p => SysFile.read(p, ProcfsRead.MaxBytes))
          catch case _: Throwable => Left(ProcfsRead.Unreadable)
        answer match
          case Left(err) =>
            val bit = ProcFile.parse(caseName).fold(1 << 30)(f => 1 << f.ordinal)
            if (d._3 & bit) == 0 then
              d._3 = d._3 | bit
              Zone(stdio.fprintf(stdio.stderr, c"[plugin %s] %s\n", d._1, toCString(ProcfsRead.logLine(caseName, err))))
          case Right(_) => ()
        val (ok, text) = answer.fold(e => (false, e), t => (true, t))
        val bytes = text.getBytes("UTF-8")
        if bytes.isEmpty then strut_wasm_val_result_string(results, ok, null, 0.toCSize)
        else
          val buf = stdlib.malloc(bytes.length.toCSize)
          var i = 0
          while i < bytes.length do
            buf(i) = bytes(i)
            i += 1
          strut_wasm_val_result_string(results, ok, buf, bytes.length.toCSize)
          stdlib.free(buf)
      null
