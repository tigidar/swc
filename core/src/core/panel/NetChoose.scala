package core.panel

/** Picks which interface the network widget shows. */
object NetChoose:

  /**
   * The default-route interface if it is in `ifaces` and up; else the first
   * up interface that is not `lo`; else `None`. `lo` is never returned even
   * as the default-route interface — a default route never legitimately
   * names it.
   */
  def choose(defaultRoute: Option[String], ifaces: List[(String, Boolean)]): Option[String] =
    val upByName = ifaces.toMap
    def isUpAndNotLoopback(name: String): Boolean = name != "lo" && upByName.getOrElse(name, false)

    defaultRoute.filter(isUpAndNotLoopback)
      .orElse(ifaces.collectFirst { case (name, true) if name != "lo" => name })
