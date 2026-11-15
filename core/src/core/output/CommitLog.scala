package core.output

/**
 * stderr lines for output commits.
 *
 * Diagnostic only: the shell prints these and does not change its behaviour
 * after a failed commit.
 */
object CommitLog:

  /** A mode as wlroots reports it; `refreshMHz` is in mHz (`wlr_output_mode.refresh`). */
  final case class Mode(width: Int, height: Int, refreshMHz: Int)

  private def flag(b: Boolean): Int = if b then 1 else 0

  /** One line per bring-up / DPMS / request-state commit. `mode` = None prints `-`. */
  def commitLine(name: String, enabled: Boolean, mode: Option[Mode], ok: Boolean): String =
    val m = mode.fold("-")(m => s"${m.width}x${m.height}@${m.refreshMHz}")
    s"[compositor] output $name commit enabled=${flag(enabled)} mode=$m -> ${if ok then "ok" else "FAILED"}"

  /** The output's `enabled` flag and size after a commit, as wlroots reports them. */
  def stateLine(name: String, enabled: Boolean, width: Int, height: Int): String =
    s"[compositor] output $name state enabled=${flag(enabled)} size=${width}x$height"

  /**
   * Rate-limited per-frame commit logging. `failures` = consecutive failed frame
   * commits so far on this output. Returns the new count and the line to print:
   * the first failure of a run, and one summary on the first success after it.
   */
  def frameCommit(name: String, failures: Int, ok: Boolean): (Int, Option[String]) =
    if ok then
      if failures == 0 then (0, None)
      else (0, Some(s"[compositor] output $name frame commits FAILED $failures times"))
    else if failures == 0 then (1, Some(s"[compositor] output $name frame commit FAILED"))
    else (failures + 1, None)
