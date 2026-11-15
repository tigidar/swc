package core.ipc

import java.nio.charset.StandardCharsets.UTF_8

/** One request line assembled from a client's reads. A client fd is
  * non-blocking, so one read holds whatever has arrived so far; the shell holds
  * the `Pending` bytes per fd and feeds each next read on top of them.
  */
object IpcLineBuffer:

  /** The longest line, newline not counted. The `line too long` reply names it. */
  val MaxLineBytes = 4095

  enum Fed:
    case Pending(bytes: Vector[Byte])
    case Line(text: String)
    case TooLong

  val empty: Vector[Byte] = Vector.empty[Byte]

  /** Bytes after the first newline are ignored: one command per connection. */
  def feed(pending: Vector[Byte], chunk: Vector[Byte]): Fed =
    chunk.indexOf('\n'.toByte) match
      case -1 =>
        if pending.length + chunk.length > MaxLineBytes then Fed.TooLong
        else Fed.Pending(pending ++ chunk)
      case newline =>
        if pending.length + newline > MaxLineBytes then Fed.TooLong
        else Fed.Line(decode(pending ++ chunk.take(newline)))

  /** The write side closed: pending bytes are the command, nothing pending is a close. */
  def atEof(pending: Vector[Byte]): Option[String] =
    if pending.isEmpty then None else Some(decode(pending))

  private def decode(bytes: Vector[Byte]): String =
    new String(bytes.toArray, UTF_8)
