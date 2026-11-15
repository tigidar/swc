package core.launcher

/**
 * The launcher's `$PATH` scan as steps, so the shell can go back to
 * the event loop between them. Pure: the shell passes in the directory listing
 * and the per-entry check (the `stat` calls).
 *
 * @param dirs    directories not listed yet, in `$PATH` order
 * @param entries the listing of the current directory
 * @param next    the next index in `entries`
 * @param names   names so far, first-in-`$PATH` order
 * @param seen    the same names, for the duplicate check
 */
final case class PathWalk[E](
  dirs:    List[String],
  entries: IndexedSeq[E],
  next:    Int,
  names:   Vector[String],
  seen:    Set[String]
):

  def done: Boolean = dirs.isEmpty && next >= entries.length

  /**
   * One step: at most one `list` call and at most [[PathWalk.StepEntries]]
   * `accept` calls. `accept` gives the entry's name when the entry is a regular
   * file with the execute bit. Nothing to do when [[done]].
   */
  def step(list: String => IndexedSeq[E], accept: E => Option[String]): PathWalk.Step[E] =
    if done then PathWalk.Step(this, false)
    else
      val (current, from, rest) =
        if next < entries.length then (entries, next, dirs)
        else (list(dirs.head), 0, dirs.tail)
      val to = math.min(from + PathWalk.StepEntries, current.length)
      var ns = names
      var s  = seen
      var i  = from
      while i < to do
        accept(current(i)).foreach { name =>
          if !s(name) then
            s += name
            ns :+= name
        }
        i += 1
      PathWalk.Step(PathWalk(rest, current, to, ns, s), to == current.length)

object PathWalk:

  /** The most `accept` calls (`stat`) one step makes. */
  val StepEntries = 64

  /**
   * @param walk     the walk after this step
   * @param dirEnded this step finished a directory: the names so far go to the
   *                 launcher
   */
  final case class Step[E](walk: PathWalk[E], dirEnded: Boolean)

  /** A walk of each non-empty colon-separated `path` entry, in order. */
  def start[E](path: String): PathWalk[E] =
    PathWalk(path.split(":").toList.filter(_.nonEmpty), IndexedSeq.empty, 0, Vector.empty, Set.empty)
