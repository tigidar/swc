package strut.sys

import scala.scalanative.unsafe.*
import scala.scalanative.unsigned.*
import scala.scalanative.posix.{dirent, fcntl, limits, stdlib, unistd}
import scala.scalanative.posix.direntOps.*

/**
 * The shared shell contract — the one file/directory
 * reader every family's (b) half uses: `open(O_RDONLY|O_CLOEXEC)` +
 * `read` loop + `close`, never `java.io` (the `readAllBytes`
 * hang on a sysfs file that reports a 4096-byte size but has none to
 * give). Every operation degrades to `None`/`Nil` on any errno — R1,
 * no source ever faults strut.
 */
object SysFile:

  private val ChunkSize = 4096

  /** `path`'s whole text as UTF-8, up to `max` bytes; `None` on any error. */
  def read(path: String, max: Int = 65536): Option[String] =
    readBytes(path, max).map(new String(_, "UTF-8"))

  /** As [[read]], the raw bytes (EDID and other binary sources). */
  def readBytes(path: String, max: Int = 65536): Option[Array[Byte]] =
    Zone:
      val fd = fcntl.open(toCString(path), fcntl.O_RDONLY | fcntl.O_CLOEXEC)
      if fd < 0 then None
      else
        try readAll(fd, max)
        finally unistd.close(fd)

  private def readAll(fd: CInt, max: Int): Option[Array[Byte]] =
    val chunk = stackalloc[Byte](ChunkSize)
    val out   = new scala.collection.mutable.ArrayBuffer[Byte](math.min(max, ChunkSize))
    var ok        = true
    var reachedEof = false
    while ok && !reachedEof && out.length < max do
      val toRead = math.min(ChunkSize, max - out.length)
      val n = unistd.read(fd, chunk.asInstanceOf[Ptr[Byte]], toRead.toUSize)
      if n < 0 then ok = false
      else if n == 0 then reachedEof = true
      else
        var i = 0
        while i < n do { out += chunk(i); i += 1 }
    if ok then Some(out.toArray) else None

  /** `dir`'s entries, `.`/`..` dropped; `Nil` when it cannot be opened. */
  def list(dir: String): List[String] =
    Zone:
      val dp = dirent.opendir(toCString(dir))
      if dp == null then Nil
      else
        try
          val acc = scala.collection.mutable.ListBuffer.empty[String]
          var entry = dirent.readdir(dp)
          while entry != null do
            val name = fromCString(entry.d_name)
            if name != "." && name != ".." then acc += name
            entry = dirent.readdir(dp)
          acc.toList
        finally dirent.closedir(dp)

  /** `realpath(3)`; `None` on any error (dangling symlink, ENOENT, …). */
  def realpath(p: String): Option[String] =
    Zone:
      val buf    = stackalloc[CChar](limits.PATH_MAX)
      val result = stdlib.realpath(toCString(p), buf)
      if result == null then None else Some(fromCString(buf))
