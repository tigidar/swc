package strut.net

import scala.scalanative.unsafe.*
import scala.scalanative.unsigned.*
import scala.scalanative.libc.string as libcString
import scala.scalanative.posix.errno
import scala.scalanative.posix.sys.socket.{sockaddr, AF_INET, AF_INET6}
import scala.scalanative.posix.sys.socketOps.*
import scala.scalanative.posix.netinet.in.{sockaddr_in, sockaddr_in6, INET6_ADDRSTRLEN}
import scala.scalanative.posix.arpa.inet.inet_ntop

/**
 * `struct ifaddrs` (glibc/musl — a stable libc layout, not a wlroots one, so
 * it is walked directly rather than through a C helper). `ifa_next` is kept
 * as `Ptr[Byte]` and cast on each step since the field type is recursive.
 */
type Ifaddrs = CStruct7[
  Ptr[Byte],     // ifa_next
  CString,       // ifa_name
  CUnsignedInt,  // ifa_flags
  Ptr[sockaddr], // ifa_addr
  Ptr[sockaddr], // ifa_netmask
  Ptr[sockaddr], // ifa_ifu (dstaddr/broadaddr union)
  Ptr[Byte]      // ifa_data
]

@extern
object IfAddrsFfi:
  def getifaddrs(ifap: Ptr[Ptr[Ifaddrs]]): CInt = extern
  def freeifaddrs(ifa: Ptr[Ifaddrs]): Unit = extern

/** `getifaddrs(3)` — every interface's addresses, no subprocess (design §9). */
object IfAddrs:

  private val IFF_UP       = 0x1
  private val IFF_LOOPBACK = 0x8

  enum Family:
    case Inet, Inet6

  final case class Entry(iface: String, up: Boolean, loopback: Boolean, family: Family, text: String)

  /** `Left` carries `strerror(errno)` on a `getifaddrs` failure. */
  def list(): Either[String, List[Entry]] =
    val head = stackalloc[Ptr[Ifaddrs]]()
    !head = null
    if IfAddrsFfi.getifaddrs(head) != 0 then
      Left(fromCString(libcString.strerror(errno.errno)))
    else
      try Right(walk(!head))
      finally IfAddrsFfi.freeifaddrs(!head)

  private def walk(start: Ptr[Ifaddrs]): List[Entry] =
    val textBuf = stackalloc[CChar](INET6_ADDRSTRLEN)
    val acc = scala.collection.mutable.ListBuffer.empty[Entry]
    var cur = start
    while cur != null do
      entryFor(cur, textBuf).foreach(acc += _)
      cur = cur._1.asInstanceOf[Ptr[Ifaddrs]]
    acc.toList

  private def entryFor(p: Ptr[Ifaddrs], textBuf: Ptr[CChar]): Option[Entry] =
    val addr = p._4
    if addr == null then None
    else
      ntop(addr, textBuf).map { (family, text) =>
        val flags = p._3.toInt
        Entry(
          iface    = fromCString(p._2),
          up       = (flags & IFF_UP) != 0,
          loopback = (flags & IFF_LOOPBACK) != 0,
          family   = family,
          text     = text
        )
      }

  /** `None` for any family other than `AF_INET`/`AF_INET6` (`AF_PACKET` appears once per interface). */
  private def ntop(addr: Ptr[sockaddr], textBuf: Ptr[CChar]): Option[(Family, String)] =
    val fam = addr.sa_family.toInt
    if fam == AF_INET then
      val src = addr.asInstanceOf[Ptr[sockaddr_in]].at3.asInstanceOf[Ptr[Byte]]
      if inet_ntop(AF_INET, src, textBuf, INET6_ADDRSTRLEN.toUInt) == null then None
      else Some((Family.Inet, fromCString(textBuf)))
    else if fam == AF_INET6 then
      val src = addr.asInstanceOf[Ptr[sockaddr_in6]].at4.asInstanceOf[Ptr[Byte]]
      if inet_ntop(AF_INET6, src, textBuf, INET6_ADDRSTRLEN.toUInt) == null then None
      else Some((Family.Inet6, fromCString(textBuf)))
    else None
