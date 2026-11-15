package strut.plugin

import java.security.MessageDigest

/**
 * SHA-256 through the JCA seam. The Scala Native javalib has no
 * `java.security.MessageDigest`; `scala-native-crypto` (OpenSSL `libcrypto`)
 * supplies the same name on this module only, so the compositor, `swcmsg`
 * and `agentui` stay without OpenSSL. Callers go through here, never
 * `java.security` itself.
 */
object Sha256:

  def digest(data: Array[Byte]): Array[Byte] =
    MessageDigest.getInstance("SHA-256").nn.digest(data).nn

  /** Lower-case hex of `digest(data)`. */
  def hex(data: Array[Byte]): String =
    digest(data).map(b => f"${b & 0xff}%02x").mkString
