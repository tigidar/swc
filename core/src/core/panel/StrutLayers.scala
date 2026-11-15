package core.panel

import com.github.plokhotnyuk.jsoniter_scala.core.*

import scala.util.control.NonFatal

import core.config.ConfigOverrides.Read
import core.config.JsonOverlay
import core.output.OutputConfig.Json

/**
 * strut's settings are the `strut` section of swc's own files —
 * the declared defaults in `/etc/swc/config.json` and the user's
 * `overrides.json` — so a user never meets a second strut file.
 *
 * Effective config: [[StrutConfig.Default]] < the system file's `strut` <
 * the overrides file's `strut` (merged with [[JsonOverlay.deep]]; `widgets`
 * and `plugins` are arrays and so replace as whole lists). A missing file
 * or section is not an error; an unreadable or invalid file is one warning
 * and is ignored. Without a section in `overrides.json`, the legacy
 * `$XDG_CONFIG_HOME/strut/config.json` (whose top level is the strut
 * object) stands in for it, with a deprecation line; strut never deletes it.
 *
 * The popup's Apply writes only the keys that differ from the first two
 * layers ([[sparse]]) and keeps every other top-level key of
 * `overrides.json` ([[writeOver]]).
 */
object StrutLayers:

  val Key = "strut"

  private val Empty: Json.Obj = Json.Obj(Map.empty)

  /** The effective config, every warning (each naming its file), and the files that contributed. */
  final case class Loaded(config: StrutConfig, warnings: List[String], sources: List[String])

  /** An empty or whitespace-only file is `{}` (the "Import to NixOS" truncation leaves one). */
  private def parseText(path: String, text: String): Either[String, Json] =
    if text.trim.isEmpty then Right(Empty)
    else
      try Right(readFromString[Json](text, Json.readerConfig)(using Json.codec))
      catch case NonFatal(e) => Left(s"$path: invalid JSON (${e.getMessage}); ignored")

  /** The file's top-level object; `Right(None)` = no file. */
  private def topLevel(r: Read): Either[String, Option[Json.Obj]] =
    r.text match
      case None              => Right(None)
      case Some(Left(why))   => Left(s"$why; ignored")
      case Some(Right(text)) =>
        parseText(r.path, text).flatMap {
          case o: Json.Obj => Right(Some(o))
          case _           => Left(s"${r.path}: top level is not an object; ignored")
        }

  /** The `strut` object of a swc file; `None` with no warning when the file or the section is absent. */
  def section(r: Read): (Option[Json.Obj], List[String]) =
    topLevel(r) match
      case Left(w)        => (None, List(w))
      case Right(None)    => (None, Nil)
      case Right(Some(o)) =>
        o.fields.get(Key) match
          case None | Some(Json.Null) => (None, Nil)
          case Some(s: Json.Obj)      => (Some(s), Nil)
          case Some(j)                => (None, List(s"${r.path}: $Key ${Json.show(j)} is not an object; ignored"))

  /** A file whose top level is the strut object itself (`--config`, the legacy file). */
  def whole(r: Read): (Option[Json.Obj], List[String]) =
    topLevel(r) match
      case Left(w)  => (None, List(w))
      case Right(o) => (o, Nil)

  /**
   * The layers over [[StrutConfig.Default]], later wins. Each parse warning
   * is prefixed with the file of the layer the key it is about came from
   * (the last layer that has it).
   */
  def merge(layers: List[(String, Json.Obj)]): (StrutConfig, List[String]) =
    val merged = layers.foldLeft(Empty: Json.Obj)((acc, l) => JsonOverlay.deep(acc, l._2) match
      case o: Json.Obj => o
      case _           => acc)
    val (cfg, tagged) =
      try StrutConfig.fromJson(merged)
      catch case NonFatal(e) => (StrutConfig.Default, List("" -> s"invalid config (${e.getMessage}); using defaults"))
    def owner(k: String): Option[String] = layers.findLast(_._2.fields.contains(k)).map(_._1)
    (cfg, tagged.map((k, w) => owner(k).fold(w)(p => s"$p: $w")))

  /** `/etc/swc/config.json` < `overrides.json`, the legacy file standing in for a missing section. */
  def load(system: Read, overrides: Read, legacy: Read): Loaded =
    val (sys, sysW) = section(system)
    val (over, overW) = section(overrides)
    val (user, userW) = over match
      case Some(o) => (Some(overrides.path -> o), Nil)
      case None =>
        whole(legacy) match
          case (Some(o), w) =>
            (Some(legacy.path -> o),
              w :+ s"${legacy.path} is deprecated: no $Key section in ${overrides.path}; the next apply writes one there")
          case (None, w) => (None, w)
    val layers = sys.map(system.path -> _).toList ++ user.toList
    val (cfg, parseW) = merge(layers)
    Loaded(cfg, sysW ++ overW ++ userW ++ parseW, layers.map(_._1))

  /** `--config <path>`: that one file, its top level the strut object. */
  def loadFile(r: Read): Loaded =
    val (o, w) = whole(r)
    val layers = o.map(r.path -> _).toList
    val (cfg, parseW) = merge(layers)
    Loaded(cfg, w ++ parseW, layers.map(_._1))

  /** Layers 1 and 2 as written: the system file's `strut` object, `{}` without one. */
  def declared(system: Read): Json.Obj = section(system)._1.getOrElse(Empty)

  /**
   * The `strut` object Apply writes: `draft`'s fields whose value differs
   * from what `declared` (over [[StrutConfig.Default]]) gives, plus any field
   * the declared raw value would not reproduce under the draft's other
   * fields (a declared `strip_px` invalid under the declared thickness but
   * valid under the draft's), so that reading it back over `declared` is
   * `draft`.
   */
  def sparse(draft: StrutConfig, declared: Json.Obj): Json.Obj =
    val want = StrutConfig.fields(draft).fields
    def differing(written: Map[String, Json]): Map[String, Json] =
      val got = StrutConfig.fields(merge(List("" -> JsonOverlay.deep(declared, Json.Obj(written)).asInstanceOf[Json.Obj]))._1).fields
      want.filter((k, v) => !got.get(k).contains(v))
    // Each round only adds keys, and there are want.size of them.
    val written = (0 to want.size).foldLeft(Map.empty[String, Json])((acc, _) => acc ++ differing(acc))
    Json.Obj(written)

  /**
   * `overrides.json`'s new text: `existing` (re-read just before the write)
   * with its `strut` object replaced by `section`, every other top-level
   * key kept as it was. A file that is not a JSON object is not
   * overwritten (`Left`): its other keys belong to swc.
   */
  def writeOver(path: String, existing: Option[String], section: Json.Obj): Either[String, String] =
    val top = existing.fold(Right(Empty))(parseText(path, _)) match
      case Right(o: Json.Obj) => Right(o)
      case Right(_)           => Left(s"$path: top level is not an object; not written")
      case Left(why)          => Left(why.stripSuffix("; ignored") + "; not written")
    top.map(o => writeToString[Json](Json.Obj(o.fields.updated(Key, section)))(using Json.codec))
