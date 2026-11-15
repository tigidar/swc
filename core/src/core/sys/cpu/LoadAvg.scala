package core.sys.cpu

/** `/proc/loadavg`'s one line: `1.24 1.16 1.15 1/428 18494` (S3). */
final case class LoadAvg(l1: Double, l5: Double, l15: Double, runnable: Int, tasks: Int, lastPid: Int)

object LoadAvg:

  /** `None` on anything short of the five whitespace-separated fields, the fourth not `runnable/tasks`, or a non-numeric field. */
  def parse(text: String): Option[LoadAvg] =
    val tokens = text.trim.split("\\s+")
    if tokens.length < 5 then None
    else
      val runnableTasks = tokens(3).split("/", 2)
      for
        l1      <- tokens(0).toDoubleOption
        l5      <- tokens(1).toDoubleOption
        l15     <- tokens(2).toDoubleOption
        _       <- Option.when(runnableTasks.length == 2)(())
        runnable <- runnableTasks(0).toIntOption
        tasks    <- runnableTasks(1).toIntOption
        lastPid  <- tokens(4).toIntOption
      yield LoadAvg(l1, l5, l15, runnable, tasks, lastPid)
