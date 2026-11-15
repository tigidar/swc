package core.agent

import scala.collection.immutable.ArraySeq

/**
 * The agent's byte stream split into lines (agentica-window design
 * §5 "Unbounded line"). Bytes, not chars: a read may end inside a UTF-8
 * sequence. A line longer than [[LineReader.MaxLine]] yields one
 * `Malformed("line too long")` and is dropped up to its `\n`, so the buffer
 * never holds more than `MaxLine` bytes. Total: invalid UTF-8 decodes to
 * U+FFFD. A partial line at EOF is dropped with the reader.
 *
 * A line whose first bytes are [[LineReader.GraphPrefix]] (after
 * optional leading spaces) is a `graph` snapshot (`ServeV2.GraphW`), which can
 * legitimately carry every node's lines past 64 KiB; it gets
 * [[LineReader.MaxGraphLine]] instead, and an overlong one yields
 * `Malformed("graph too long")`. `graphMatch` tracks how many prefix bytes
 * have matched so far (frozen at `GraphPrefix.length` once confirmed, at -1
 * once ruled out), so the check is O(1) per byte and survives a prefix split
 * across chunks — no re-scanning of the buffer. The prefix resolves well
 * inside the 64 KiB bound, so `MaxLine` is still the cap for every byte read
 * before it does.
 *
 * The carried partial line is a list of chunk slices (`pending`,
 * `pendingLen` bytes in all), joined once at its `\n`. The former single
 * `partial` array was re-copied byte by byte into a new buffer on every
 * `feed`, so an n-byte line read in 4096-byte chunks (`SocketLink.ChunkBytes`)
 * cost about n²/4096 copies — 11 s on the JVM for one line at the 4 MiB graph
 * cap. Now each byte is copied at most twice (into its slice, into the line).
 */
final case class LineReader(
    pending: Vector[ArraySeq[Byte]] = Vector.empty,
    pendingLen: Int = 0,
    skipping: Boolean = false,
    graphMatch: Int = 0
):

  /** The carried partial line, joined. O(pendingLen); for tests and diagnostics, not the read path. */
  def partial: ArraySeq[Byte] = ArraySeq.unsafeWrapArray(LineReader.join(pending, pendingLen, Array.emptyByteArray, 0, 0))

  def feed(chunk: Array[Byte]): (LineReader, Vector[Either[LinkEvent.Malformed, String]]) =
    val out     = Vector.newBuilder[Either[LinkEvent.Malformed, String]]
    var parts   = pending
    var carried = pendingLen
    var skip    = skipping
    var matched = graphMatch
    var start   = 0 // first byte of the current line inside `chunk`
    var i       = 0
    while i < chunk.length do
      val b = chunk(i)
      if b == '\n'.toByte then
        if !skip then
          out += Right(new String(LineReader.join(parts, carried, chunk, start, i), "UTF-8"))
        skip = false
        matched = 0
        parts = Vector.empty
        carried = 0
        start = i + 1
      else if !skip then
        val isGraph = matched == LineReader.GraphPrefix.length
        val cap     = if isGraph then LineReader.MaxGraphLine else LineReader.MaxLine
        if carried + (i - start) == cap then
          out += Left(LinkEvent.Malformed(if isGraph then LineReader.TooLongGraph else LineReader.TooLong))
          skip = true
          matched = 0
          parts = Vector.empty
          carried = 0
        else matched = LineReader.advance(matched, b)
      i += 1
    if !skip && start < chunk.length then
      parts = parts :+ ArraySeq.unsafeWrapArray(java.util.Arrays.copyOfRange(chunk, start, chunk.length))
      carried += chunk.length - start
    (LineReader(parts, carried, skip, matched), out.result())

object LineReader:
  val MaxLine      = 64 * 1024
  val MaxGraphLine = 4 * 1024 * 1024
  val TooLong      = "line too long"
  val TooLongGraph = "graph too long"
  private val GraphPrefix = "{\"type\":\"graph\"".getBytes("UTF-8")

  /** Exposed for `LineReaderProps`: the applicable cap depends on `graphMatch == GraphPrefixLength`. */
  val GraphPrefixLength: Int = GraphPrefix.length

  /** `parts` (`partsLen` bytes) followed by `chunk[from, until)`, as one array. */
  private def join(parts: Vector[ArraySeq[Byte]], partsLen: Int, chunk: Array[Byte], from: Int, until: Int): Array[Byte] =
    val line = new Array[Byte](partsLen + (until - from))
    var at   = 0
    parts.foreach { p =>
      p.copyToArray(line, at)
      at += p.length
    }
    System.arraycopy(chunk, from, line, at, until - from)
    line

  /**
   * One byte of progress against [[GraphPrefix]], ignoring leading spaces.
   * `state` is the count of prefix bytes matched so far; `GraphPrefix.length`
   * once every prefix byte has matched (frozen there for the rest of the
   * line), `-1` once a byte breaks the match (frozen there too).
   */
  private def advance(state: Int, b: Byte): Int =
    if state == GraphPrefix.length || state == -1 then state
    else if state == 0 && b == ' '.toByte then 0
    else if b == GraphPrefix(state) then state + 1
    else -1
