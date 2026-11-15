package core.panel

import swc.ipc.*

/**
 * One line of a `subscribe` connection, classified through the tier envelope
 * (ADR compositor-adr-0003 decision 5): every reply swc serves
 * carries the `tier` of the socket it arrived on.
 */
enum StatusFrame:
  case Status(status: StatusResponse, tier: Capability)
  case Ignore(kind: String)   // an alarm frame, or any other non-status reply
  case Fatal(reason: String)  // denied, err, unparseable, or no tier (a pre-envelope server)

object StatusFrames:

  /** Pure: [[IpcCodec.parseEnvelope]], then sort the reply by what the panel does with it. */
  def classify(line: String): StatusFrame =
    IpcCodec.parseEnvelope(line) match
      case Left(why) => StatusFrame.Fatal(s"unreadable frame (${why.linesIterator.nextOption().getOrElse(why)})")
      case Right(Envelope(tier, response)) =>
        response match
          case s: StatusResponse        => StatusFrame.Status(s, tier)
          case Denied(cmd, required)    => StatusFrame.Fatal(s"denied $cmd (requires ${required.wireName}, tier=${tier.wireName})")
          case Err(msg)                 => StatusFrame.Fatal(s"err: $msg")
          case _: Alarm                 => StatusFrame.Ignore("alarm")
          case other                    => StatusFrame.Ignore(kindOf(IpcCodec.encode(other)))

  /** The `type` discriminator of an encoded reply, e.g. `ok`. */
  private def kindOf(json: String): String =
    val key = "\"type\":\""
    val i   = json.indexOf(key)
    if i < 0 then "unknown"
    else
      val from = i + key.length
      val to   = json.indexOf('"', from)
      if to < 0 then "unknown" else json.substring(from, to)
