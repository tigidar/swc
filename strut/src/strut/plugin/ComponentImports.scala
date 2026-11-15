package strut.plugin

import scala.scalanative.unsafe.*
import scala.scalanative.unsigned.*

import strut.ffi.Wasmtime.*

/** A component's top-level import and export names, fully qualified (`strut:widget/types@0.1.0`). */
final case class ComponentIface(imports: Vector[String], exports: Vector[String])

/**
 * A component's imports and exports before it is instantiated
 * — no guest code runs. Source: wasmtime 48.0.1's component type
 * introspection (`wasmtime_component_type_{import,export}_{count,nth}`),
 * which the shipped C API has; names only, the
 * item types are deleted unread.
 */
object ComponentImports:

  /** Compiles `bytes` on a throw-away engine and lists it; `Left` when it is not a component. */
  def list(bytes: Array[Byte]): Either[String, ComponentIface] =
    val engine = wasm_engine_new()
    try
      val out = stackalloc[Ptr[Byte]]()
      val err =
        if bytes.isEmpty then wasmtime_component_new(engine, null, 0.toCSize, out)
        else wasmtime_component_new(engine, bytes.at(0), bytes.length.toCSize, out)
      if err != null then Left(s"compile: ${PluginHost.message(err)}")
      else
        try Right(of(engine, !out))
        finally wasmtime_component_delete(!out)
    finally wasm_engine_delete(engine)

  /** The names of an already compiled `component`. */
  def of(engine: Ptr[Byte], component: Ptr[Byte]): ComponentIface =
    val ty = wasmtime_component_type(component)
    try
      ComponentIface(
        names(ty, engine, wasmtime_component_type_import_count, wasmtime_component_type_import_nth),
        names(ty, engine, wasmtime_component_type_export_count, wasmtime_component_type_export_nth))
    finally wasmtime_component_type_delete(ty)

  /** The first of [[PluginHost.WidgetIfaces]] (newest first) the component exports. */
  def widgetIface(component: Ptr[Byte]): Option[String] = Zone:
    PluginHost.WidgetIfaces.find { name =>
      val idx = wasmtime_component_get_export_index(component, null, toCString(name), name.length.toCSize)
      if idx == null then false
      else
        wasmtime_component_export_index_delete(idx)
        true
    }

  /**
   * The `widget` functions the component does not export, at the version
   * [[widgetIface]] finds (all four when no version is exported, reported
   * as the newest interface name).
   */
  def missingWidgetFuncs(component: Ptr[Byte]): List[String] = Zone:
    val name  = widgetIface(component).getOrElse(PluginHost.WidgetIface)
    val iface = wasmtime_component_get_export_index(component, null, toCString(name), name.length.toCSize)
    if iface == null then List(name)
    else
      try
        core.plugin.PluginCheck.WidgetFuncs.filter { fn =>
          val idx = wasmtime_component_get_export_index(component, iface, toCString(fn), fn.length.toCSize)
          if idx == null then true
          else
            wasmtime_component_export_index_delete(idx)
            false
        }
      finally wasmtime_component_export_index_delete(iface)

  private def names(
    ty: Ptr[Byte],
    engine: Ptr[Byte],
    count: (Ptr[Byte], Ptr[Byte]) => CSize,
    nth: (Ptr[Byte], Ptr[Byte], CSize, Ptr[CString], Ptr[CSize], Ptr[Ptr[Byte]]) => CBool
  ): Vector[String] =
    val n    = count(ty, engine).toInt
    val ext  = stackalloc[Ptr[Byte]]()
    val name = stackalloc[CString]()
    val len  = stackalloc[CSize]()
    Vector.tabulate(n)(i => i).flatMap { i =>
      if nth(ty, engine, i.toCSize, name, len, ext) then
        val src   = !name
        val bytes = new Array[Byte]((!len).toInt)
        var j = 0
        while j < bytes.length do
          bytes(j) = src(j)
          j += 1
        wasmtime_component_extern_delete(!ext)
        Some(new String(bytes, "UTF-8"))
      else None
    }
