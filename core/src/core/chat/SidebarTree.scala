package core.chat

import core.ipc.ConnectorItem
import core.text.Sanitize
import zipper.tree.*

/**
 * The agentica window's explorer tree (agentica-window design, operator
 * decision 1) over `zipper.tree`. A `Section` has no payload, so an interior node is
 * `Section(Item(header) :: children)` and the cursor rests on `Item`s only; `Root` is
 * the leftmost item of the outer section, never drawn and never reached by a move.
 * The collapsed flag is in the header's [[Node]]: [[rows]] takes no other state.
 * The third root, Agents; a Conversations row of a listed session sits under
 * a [[Node.SessionGroup]], a sibling above it, so the cursor's moves stay the same.
 * Bookmarks, between Conversations and Agents, only when [[rebuild]] is given its
 * rows (a harness that offers the `bookmark` feature); without it the tree is the three roots.
 * Status, the last root, always present (no feature gate), collapsed by default;
 * its rows are [[ChatWindowState.log]], newest first.
 */
object SidebarTree:

  enum Node:
    case Root
    case Connectors(expanded: Boolean = true)
    case Connector(item: ConnectorItem, active: Boolean = false)
    case Conversations(expanded: Boolean = true)
    /** `stored`: `id` is the harness's conversation (`graph`), else one of this window's. */
    case Conversation(id: String, title: String, stored: Boolean = false, current: Boolean = false, session: Option[String] = None)
    /** The session's label over its rows in Conversations; it acts as its [[Session]] row does. */
    case SessionGroup(id: String, connector: String, title: String, current: Boolean = false)
    case Bookmarks(expanded: Boolean = true)
    /** One of the harness's bookmarks of the shown session; `roots` are `graph` node ids. */
    case Bookmark(name: String, roots: List[Long])
    case Agents(expanded: Boolean = true)
    /** `state` is the harness's: `idle`, `busy` or `closed`. */
    case Session(id: String, connector: String, title: String, state: String, current: Boolean = false)
    case Status(expanded: Boolean = false)
    /** One entry of `ChatWindowState.log`; `seq` is its stable identity across a rebuild. */
    case StatusLine(seq: Long, text: String)

  final case class Row(text: String, node: Node, cursor: Boolean, active: Boolean)

  private def tree(connectorsOpen: Boolean, connectors: Vector[Node],
      conversationsOpen: Boolean, conversations: Vector[Node],
      agentsOpen: Boolean, agents: Vector[Node],
      bookmarksOpen: Boolean = true, bookmarks: Option[Vector[Node]] = None,
      statusOpen: Boolean = false, status: Vector[Node] = Vector.empty): Tree[Node] =
    def group(header: Node, children: Vector[Node]): Tree[Node] =
      Tree.Section(Tree.Item(header) :: children.toList.map(Tree.Item(_)))
    Tree.Section(List(
      Tree.Item(Node.Root),
      group(Node.Connectors(connectorsOpen), connectors),
      group(Node.Conversations(conversationsOpen), conversations)) ++
      bookmarks.map(group(Node.Bookmarks(bookmarksOpen), _)) :+
      group(Node.Agents(agentsOpen), agents) :+
      group(Node.Status(statusOpen), status))

  /** The cursor on the first drawn row: both roots expanded, so Down reaches the first connector. */
  private def first(t: Tree[Node]): Loc[Node] =
    Loc.top(t).down.flatMap(_.right).flatMap(_.down).get

  val initial: Loc[Node] = first(tree(true, Vector.empty, true, Vector.empty, true, Vector.empty))

  private def header(section: Loc[Node]): Option[Loc[Node]] = section.focus match
    case Tree.Section(_) => section.down
    case Tree.Item(_)    => None

  private def expanded(n: Node): Boolean = n match
    case Node.Connectors(open)    => open
    case Node.Conversations(open) => open
    case Node.Agents(open)        => open
    case Node.Bookmarks(open)     => open
    case Node.Status(open)        => open
    case _                        => false

  private def isHeader(n: Node): Boolean = n match
    case Node.Connectors(_) | Node.Conversations(_) | Node.Agents(_) | Node.Bookmarks(_) | Node.Status(_) => true
    case _                                                                                                => false

  def node(loc: Loc[Node]): Node = loc.focus match
    case Tree.Item(n)    => n
    case Tree.Section(_) => Node.Root

  /** The next drawn row: an expanded header's first child, the next sibling, else the next section's header. */
  def next(loc: Loc[Node]): Option[Loc[Node]] =
    val n = node(loc)
    val child = if isHeader(n) && !expanded(n) then None else loc.right
    child.orElse(loc.up.flatMap(_.right).flatMap(header))

  /** The previous drawn row: the left sibling, else the last drawn row of the section before; never `Root`. */
  def prev(loc: Loc[Node]): Option[Loc[Node]] =
    if isHeader(node(loc)) then
      loc.up.flatMap(_.left).flatMap(header).map(lastDrawn)
    else loc.left

  private def lastDrawn(head: Loc[Node]): Loc[Node] =
    if !expanded(node(head)) then head
    else
      var at = head
      var more = at.right
      while more.isDefined do
        at = more.get
        more = at.right
      at

  /** Home, the cursor on the first drawn row (the Connectors root); expansion kept. */
  def first(loc: Loc[Node]): Loc[Node] = first(loc.root)

  /** End, the cursor on the last drawn row: the last root, or its last child when it is open. */
  def last(loc: Loc[Node]): Loc[Node] =
    var section = first(loc).up.get
    var more = section.right
    while more.isDefined do
      section = more.get
      more = section.right
    header(section).fold(loc)(lastDrawn)

  /** A collapsed header opens; an open one with children goes to its first child; `None` from anything else. */
  def expand(loc: Loc[Node]): Option[Loc[Node]] = node(loc) match
    case Node.Connectors(false)    => Some(loc.change(Tree.Item(Node.Connectors(true))))
    case Node.Conversations(false) => Some(loc.change(Tree.Item(Node.Conversations(true))))
    case Node.Agents(false)        => Some(loc.change(Tree.Item(Node.Agents(true))))
    case Node.Bookmarks(false)     => Some(loc.change(Tree.Item(Node.Bookmarks(true))))
    case Node.Status(false)        => Some(loc.change(Tree.Item(Node.Status(true))))
    case Node.Connectors(_) | Node.Conversations(_) | Node.Agents(_) | Node.Bookmarks(_) | Node.Status(_) => loc.right
    case _ => None

  /** An open header closes; a child goes to its header; `None` from a closed header. */
  def collapse(loc: Loc[Node]): Option[Loc[Node]] = node(loc) match
    case Node.Connectors(true)    => Some(loc.change(Tree.Item(Node.Connectors(false))))
    case Node.Conversations(true) => Some(loc.change(Tree.Item(Node.Conversations(false))))
    case Node.Agents(true)        => Some(loc.change(Tree.Item(Node.Agents(false))))
    case Node.Bookmarks(true)     => Some(loc.change(Tree.Item(Node.Bookmarks(false))))
    case Node.Status(true)        => Some(loc.change(Tree.Item(Node.Status(false))))
    case Node.Connectors(_) | Node.Conversations(_) | Node.Agents(_) | Node.Bookmarks(_) | Node.Status(_) | Node.Root => None
    case _ => loc.up.flatMap(header)

  /** Return or a click on a header: closed opens, open closes; the cursor stays. */
  def toggle(loc: Loc[Node]): Loc[Node] = node(loc) match
    case Node.Connectors(open)    => loc.change(Tree.Item(Node.Connectors(!open)))
    case Node.Conversations(open) => loc.change(Tree.Item(Node.Conversations(!open)))
    case Node.Agents(open)        => loc.change(Tree.Item(Node.Agents(!open)))
    case Node.Bookmarks(open)     => loc.change(Tree.Item(Node.Bookmarks(!open)))
    case Node.Status(open)        => loc.change(Tree.Item(Node.Status(!open)))
    case _                        => loc

  /** Every drawn position, top first. */
  def drawn(loc: Loc[Node]): Vector[Loc[Node]] =
    Vector.unfold(Option(first(loc.root)))(_.map(l => (l, next(l))))

  /** Which root a node is in, its header included. */
  private def section(n: Node): Int = n match
    case Node.Conversations(_) | Node.Conversation(_, _, _, _, _) | Node.SessionGroup(_, _, _, _) => 1
    case Node.Agents(_) | Node.Session(_, _, _, _, _) => 2
    case Node.Bookmarks(_) | Node.Bookmark(_, _) => 3
    case Node.Status(_) | Node.StatusLine(_, _) => 4
    case _ => 0

  /**
   * The same tree with new children: expansion kept, the cursor on the same node, else on its section's header.
   * `bookmarks` `None` draws no Bookmarks root; a cursor left without its section goes to the top.
   * `status` is always drawn (no gate): the Status root's rows, given newest first.
   */
  def rebuild(loc: Loc[Node], connectors: Vector[Node], conversations: Vector[Node], agents: Vector[Node] = Vector.empty,
      bookmarks: Option[Vector[Node]] = None, status: Vector[Node] = Vector.empty): Loc[Node] =
    val old = drawn(loc).map(node).filter(isHeader)
    def wasOpen(s: Int) = old.find(section(_) == s).forall(expanded)
    val top = first(tree(wasOpen(0), connectors, wasOpen(1), conversations, wasOpen(2), agents, wasOpen(3), bookmarks,
      wasOpen(4), status))
    val at = drawn(top)
    def same(a: Node, b: Node): Boolean = (a, b) match
      case (Node.Connector(x, _), Node.Connector(y, _))         => x.id == y.id
      case (Node.Conversation(x, _, _, _, _), Node.Conversation(y, _, _, _, _)) => x == y
      case (Node.SessionGroup(x, _, _, _), Node.SessionGroup(y, _, _, _))       => x == y
      case (Node.Session(x, _, _, _, _), Node.Session(y, _, _, _, _))           => x == y
      case (Node.Bookmark(x, _), Node.Bookmark(y, _))                           => x == y
      case (Node.StatusLine(x, _), Node.StatusLine(y, _))                       => x == y
      case _ => isHeader(a) && isHeader(b) && section(a) == section(b)
    val cursor = node(loc)
    at.find(l => same(node(l), cursor))
      .orElse(at.find(l => isHeader(node(l)) && section(node(l)) == section(cursor)))
      .getOrElse(top)

  /** Untrusted text on one row: no control character survives, a newline is a space. */
  private def clean(s: String): String = Sanitize.text(s).replace('\n', ' ')

  /** A connector's row: `+`/`-` for `available`, the fingerprint when it has one, else its mode. */
  private def connectorText(i: ConnectorItem): String =
    val mark = if i.available then "+" else "-"
    s"$mark ${clean(i.id)} ${i.fp.fold(s"(${clean(i.mode)})")(clean)}"

  /** A session's state on its row; a word the wire does not define yet is not guessed at. */
  private def stateMark(state: String): String = state match
    case "idle"   => "."
    case "busy"   => "*"
    case "closed" => "x"
    case _        => "?"

  private def text(n: Node): String = n match
    case Node.Root                => ""
    case Node.Connectors(open)    => s"${if open then "▾" else "▸"} Connectors"
    case Node.Conversations(open) => s"${if open then "▾" else "▸"} Conversations"
    case Node.Connector(i, _)     => "  " + connectorText(i)
    case Node.Agents(open)        => s"${if open then "▾" else "▸"} Agents"
    case Node.Bookmarks(open)     => s"${if open then "▾" else "▸"} Bookmarks"
    case Node.Bookmark(name, roots) => s"  ${clean(name)} (${roots.length})"
    case Node.Conversation(_, title, _, _, session) => (if session.isDefined then "    " else "  ") + clean(title)
    case Node.SessionGroup(_, _, title, _) => "  " + clean(title)
    case Node.Session(_, connector, title, state, _) => s"  ${stateMark(state)} ${clean(title)} ${clean(connector)}"
    case Node.Status(open)          => s"${if open then "▾" else "▸"} Status"
    case Node.StatusLine(_, text)   => "  " + clean(text)

  /** The drawn rows, cut to `width`: indent by depth, `▸`/`▾` on a header, the cursor's row flagged. */
  def rows(loc: Loc[Node], width: Int): Vector[Row] =
    drawn(loc).map { l =>
      val n = node(l)
      val active = n match
        case Node.Connector(_, a)              => a
        case Node.Conversation(_, _, _, c, _)  => c
        case Node.SessionGroup(_, _, _, c)     => c
        case Node.Session(_, _, _, _, c)       => c
        case _                                 => false
      Row(text(n).take(math.max(0, width)), n, l == loc, active)
    }

  /** The cursor on the node of drawn row `row`, if there is one. */
  def at(loc: Loc[Node], row: Int): Option[Loc[Node]] = drawn(loc).lift(row)

  /**
   * The cell fonts stop at Latin-1 (`CellFont.has`, 32..255): the tree's markers and the
   * login line's dash would each draw as `?`. The nearest glyph the font has, before `TextLayout.filter`.
   */
  def forFont(s: String, has: Char => Boolean): String =
    s.map {
      case '▾' if !has('▾') => 'v'
      case '▸' if !has('▸') => '>'
      case '—' if !has('—') => '-'
      case c                => c
    }
