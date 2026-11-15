package core.plugin

/**
 * The decision behind `strut:widget/procfs@0.2.0#read`, pure.
 * The shell (`strut.plugin.ProcfsImport`) hands in the enum case name the
 * guest sent, the effective policy's set (`procfsAllow`) and a
 * reader; this answers with the WIT `result<string, string>`. The reader is
 * called only for an allowed file, and only with [[ProcFile.path]] — never a
 * guest-chosen path.
 */
object ProcfsRead:

  /** The import's read cap per call, in bytes. */
  val MaxBytes = 64 * 1024

  val NotAllowed = "not allowed"
  val Unreadable = "unreadable"

  /** `Right(text)`, or `Left` with [[NotAllowed]] / [[Unreadable]]. An unknown case name (not representable in the WIT) is refused. */
  def answer(caseName: String, allow: Set[ProcFile], read: String => Option[String]): Either[String, String] =
    ProcFile.parse(caseName) match
      case Some(f) if allow.contains(f) => read(ProcFile.path(f)).toRight(Unreadable)
      case _                            => Left(NotAllowed)

  /** The host's log line for a refusal or a failed read: `procfs loadavg: not allowed`. */
  def logLine(caseName: String, err: String): String = s"procfs $caseName: $err"
