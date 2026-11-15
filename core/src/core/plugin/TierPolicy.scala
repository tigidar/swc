package core.plugin

/**
 * Which component imports each capability tier allows (design
 * [[projects.internal.strut.designs.wasm-plugin-host]] §2), judged on the
 * names a component lists before it is instantiated — no guest code runs.
 *
 * The sets mirror the worlds `widget-pure` / `widget-readonly` /
 * `widget-net` of `strut/wit/strut-widget.wit` (source of truth:
 * `strut-widget-example/wit/strut-widget.wit`), each with the imports of
 * the worlds it `include`s, plus `strut:widget/types`, which a guest
 * imports as soon as it `use`s a type. The conformance check is the
 * guest-side twin of the same sets; change them together. Every
 * frozen package version the host accepts (`0.1.0`, `0.2.0`) is listed;
 * `procfs` exists from `0.2.0` and is readonly-and-wider only.
 */
object TierPolicy:

  private val pure: Set[String] = Set(
    "strut:widget/host@0.1.0",
    "strut:widget/types@0.1.0",
    "strut:widget/host@0.2.0",
    "strut:widget/types@0.2.0"
  )

  private val readonly: Set[String] = pure ++ Set(
    "strut:widget/procfs@0.2.0",
    "wasi:clocks/monotonic-clock@0.2.0",
    "wasi:clocks/wall-clock@0.2.0",
    "wasi:io/error@0.2.0",
    "wasi:io/poll@0.2.0",
    "wasi:io/streams@0.2.0",
    "wasi:filesystem/types@0.2.0",
    "wasi:filesystem/preopens@0.2.0"
  )

  private val net: Set[String] = readonly ++ Set(
    "wasi:sockets/network@0.2.0",
    "wasi:sockets/instance-network@0.2.0",
    "wasi:sockets/ip-name-lookup@0.2.0",
    "wasi:sockets/tcp@0.2.0",
    "wasi:sockets/tcp-create-socket@0.2.0",
    "wasi:http/types@0.2.0",
    "wasi:http/outgoing-handler@0.2.0"
  )

  def allowed(t: PluginTier): Set[String] = t match
    case PluginTier.Pure     => pure
    case PluginTier.Readonly => readonly
    case PluginTier.Net      => net

  /** The imports `t` does not allow, in the order given; empty = the tier accepts the component. */
  def check(t: PluginTier, imports: Seq[String]): List[String] =
    val ok = allowed(t)
    imports.filterNot(ok.contains).distinct.toList
