package core.output

/**
 * Identity for a workspace (tag) on an output.
 * Fixed range 1-9, matching Super+1 through Super+9 keybindings.
 */
opaque type WorkspaceId = Int

object WorkspaceId:
  def apply(n: Int): WorkspaceId =
    require(isValid(n), s"WorkspaceId must be 1-9, got $n")
    n

  /** True when `n` names a workspace (1-9). */
  def isValid(n: Int): Boolean = n >= 1 && n <= 9

  /**
   * Total constructor for a number from outside the core (IPC, config):
   * `None` outside 1-9 instead of `apply`'s `require`.
   */
  def from(n: Int): Option[WorkspaceId] = Option.when(isValid(n))(n)

  def value(id: WorkspaceId): Int = id

  /** All valid workspace IDs (1 through 9). */
  val all: List[WorkspaceId] = (1 to 9).toList.map(apply)

  given Ordering[WorkspaceId] = Ordering.Int.asInstanceOf[Ordering[WorkspaceId]]
