package core.ipc

import swc.ipc.*

/** ADR compositor-adr-0003 decision 4: the greppable log line for an IPC
  * [[Alarm]]. Pure — the push to subscribers is `IpcServer.raise`.
  */
object IpcAlarms:

  def logLine(a: Alarm): String =
    val cmd      = a.command.map(c => s" cmd=$c").getOrElse("")
    val required = a.required.map(r => s" required=${r.wireName}").getOrElse("")
    val detail   = a.detail.map(d => s" detail=${sanitize(d)}").getOrElse("")
    s"[ipc] ALARM kind=${a.kind} socket=${a.socket} granted=${a.granted.wireName} pid=${a.pid}$cmd$required$detail"

  /** `\n`/`\r` become a space (log readability); the rest of [[core.text.Sanitize.isControl]] drops; cut to 200. */
  private def sanitize(detail: String): String =
    detail.replace('\n', ' ').replace('\r', ' ').filterNot(c => core.text.Sanitize.isControl(c.toInt)).take(200)

  private val LinePrefixLen = 80

  /** The `ipc-parse-error` alarm's `detail`: jsoniter's error clause — `message` up
    * to its `, offset:` hex-dump table, which says nothing about what was sent — plus the first
    * [[LinePrefixLen]] bytes of the line that failed to parse. The `Err` reply to the client stays
    * `message` unchanged (`IpcGate.admit`); this is the alarm-only rendering.
    */
  def parseErrorDetail(message: String, line: String): String =
    val clause = message.indexOf(", offset:") match
      case -1  => message
      case idx => message.substring(0, idx)
    sanitize(s"$clause | line: ${line.take(LinePrefixLen)}")
