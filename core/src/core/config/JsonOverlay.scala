package core.config

import core.output.OutputConfig.Json

/**
 * The one merge of a config file over another, shared by swc
 * (`/etc/swc/config.json` < `overrides.json`, [[ConfigOverrides]]) and strut.
 */
object JsonOverlay:

  /**
   * `over` laid over `base` the way Nix `lib.recursiveUpdate` does it: two
   * objects merge key by key, recursively; anything else (scalar, array,
   * null, or an object meeting a non-object) is replaced by `over`'s value.
   */
  def deep(base: Json, over: Json): Json = (base, over) match
    case (Json.Obj(b), Json.Obj(o)) =>
      Json.Obj(o.foldLeft(b) { case (acc, (k, v)) => acc.updated(k, acc.get(k).fold(v)(deep(_, v))) })
    case _ => over
