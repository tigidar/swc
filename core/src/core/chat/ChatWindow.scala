package core.chat

import core.agent.{LineReader, LinkEvent, SessionId}
import core.geometry.{Point, Rect}
import core.ipc.{AgentCodec, AgentRequest, ChatEvent, ConnectorItem, ConnectorUsage, GraphBookmark, GraphConversation, GraphSnapshot, SessionItem}
import core.text.Sanitize
import core.widget.{CellFont, Colour, Draw, Style, TextArea, TextLayout, WidgetInput}
import zipper.tree.Loc

/**
 * What the agentica window shows of its link in the sidebar
 * (agentica-window design, operator round 2 items 1 and 3). The window has no
 * restart policy of its own: systemd restarts the harness, the window retries
 * `connect` on a timer.
 */
enum AgentStatus:
  case NotEnabled
  case Connected

  def label: String = this match
    case NotEnabled => "not enabled"
    case Connected  => "connected"

/**
 * What the window's keyboard delivers (design §4 "Keyboard"): a
 * widget key (`WidgetInput.fromKeySym` of the xkb keysym, unchanged) or
 * `NewLine`, the shell's Shift+Return.
 */
enum WindowInput:
  case Key(in: WidgetInput)
  case NewLine
  /** Clipboard paste, the sanitised bytes of a `text/plain;charset=utf-8` offer. */
  case Paste(text: String)
  /** Tab, the next region of the focus ring. */
  case FocusNext
  /** Shift+Tab, the previous region of the focus ring. */
  case FocusPrev
  /** Shift+Up / Shift+Down, the selection grows from its anchor. */
  case Extend(down: Boolean)
  /** Ctrl+U, the editor's buffer clear (design §4); in the sidebar or transcript it does nothing. */
  case ClearInput

/** A pointer event in cells of the grid `ChatWindow.pointer` is given. */
enum WindowPointer:
  case Move(col: Int, row: Int)
  case LeftPress(col: Int, row: Int)
  case RightPress(col: Int, row: Int)

/**
 * Which region has the keyboard. The ring editor (the start)
 * → sidebar → transcript, so Tab reaches the tree and Tab×2 still the transcript.
 */
enum WindowFocus:
  case Sidebar, Editor, Transcript

  def next: WindowFocus = this match
    case Editor     => Sidebar
    case Sidebar    => Transcript
    case Transcript => Editor

  /** The inverse ring, so the sidebar is one Shift+Tab from the transcript. */
  def prev: WindowFocus = this match
    case Editor     => Transcript
    case Sidebar    => Editor
    case Transcript => Sidebar

/** What the main pane shows. */
enum ChatPane:
  case Transcript
  case ConnectorStats(id: String)

/** A conversation the window is not showing, kept whole (its transcript capped like any other). */
final case class WindowConversation(id: Long, session: Option[SessionId], conv: Option[String], title: Option[String],
    model: Option[String], transcript: Transcript)

/** The context menu of a right-clicked line, opened at cell (`col`, `row`). */
final case class LineMenu(line: LineId, col: Int, row: Int, hover: Int = 0)

/** One line of the Status root's ring (`ChatWindowState.log`); `seq` orders it stably across a rebuild. */
final case class StatusEntry(seq: Long, text: String)

/**
 * The agentica window's pure state (design §4). The transcript is a
 * capped [[Transcript]] (the state is its [[TranscriptView]]). `input`
 * is the editor. `model` is the sidebar's "active LLM" (`None` until
 * one is set); `activated` is `xdg_toplevel`'s `activated` state, the sidebar cue;
 * `queryBytes` the pending query's output so far. `cursor`,
 * `anchor` and `selected` are the line selection, only ever live ids; `features`
 * what the link's `hello` offered, empty without one; `status` the status line;
 * `bookmarks` the names generated so far; `promoting` the `promote` in flight.
 * `session` is the harness session this window talks to, kept across a
 * disconnect so the next connect attaches to it; `joining` an `open` or `attach`
 * unanswered (with `session` set it is the `attach`); `held` the query typed
 * meanwhile, at most one since it is `pending`; `foreign` the ids of other sessions
 * seen, sanitised and capped for the shell's one log line each, `foreignDropped`
 * the events they cost. `pane` the main pane; `tree` the sidebar's cursor,
 * rebuilt from `connectors`, `archived` and `stored`; `model` the session's active
 * connector, `connecting` a `connect` unanswered; `loginNeeded` the sidebar's status line;
 * `conversationId`, `title` and `conv` the shown conversation (`conv` once it is known to
 * be a harness conversation), `loadGraph` its transcript still to come from `graph`.
 * `sessions` the harness's last `sessions` line; `opening` the connector of a
 * `new session` unanswered (`joining` set with it, the shown session kept until `opened`);
 * `linkJoin` the join is link up's own, whose `sessions` line is already on the wire.
 * `nodeIds` each transcript line's `graph` node ([[GraphRoots]]), from the
 * last `graph` of the window's own session; a bookmark's roots are read from it.
 * `marks` the harness's bookmarks from that same `graph`, the Bookmarks root's rows.
 * `log` the window's last [[ChatWindow.MaxLogEntries]] status and link-state lines, oldest
 * first; [[ChatWindow.noted]] appends to it wherever `status` is set, the Status root's rows.
 * `graph` the own session's node map, a whole `graph` or the deltas merged into it
 * ([[GraphState]]), what `nodeIds` is computed from; `resync` an `attach` sent for a delta that
 * did not follow it, until the whole snapshot it brings.
 */
final case class ChatWindowState(
  transcript: Transcript       = Transcript.empty,
  input:      TextArea         = TextArea.empty,
  scroll:     Int              = 0,
  pending:    Option[Long]     = None,
  nextId:     Long             = 0L,
  agent:      AgentStatus      = AgentStatus.NotEnabled,
  model:      Option[String]   = None,
  activated:  Boolean          = false,
  queryBytes: Long             = 0L,
  focus:      WindowFocus      = WindowFocus.Editor,
  cursor:     Option[LineId]   = None,
  anchor:     Option[LineId]   = None,
  selected:   Set[LineId]      = Set.empty,
  features:   Set[String]      = Set.empty,
  status:     Option[String]   = None,
  bookmarks:  Long             = 0L,
  promoting:  Option[Long]     = None,
  menu:       Option[LineMenu] = None,
  session:    Option[SessionId] = None,
  joining:    Boolean          = false,
  held:       Option[AgentRequest.Query] = None,
  foreign:    Set[String]      = Set.empty,
  foreignDropped: Long         = 0L,
  pane:       ChatPane         = ChatPane.Transcript,
  tree:       Loc[SidebarTree.Node] = SidebarTree.initial,
  connectors: Vector[ConnectorItem] = Vector.empty,
  connecting: Option[String]   = None,
  loginNeeded: Boolean         = false,
  conversationId: Long         = 0L,
  nextConversation: Long       = 1L,
  title:      Option[String]   = None,
  conv:       Option[String]   = None,
  loadGraph:  Boolean          = false,
  archived:   Vector[WindowConversation] = Vector.empty,
  stored:     Vector[GraphConversation]  = Vector.empty,
  sessions:   Vector[SessionItem] = Vector.empty,
  opening:    Option[String]   = None,
  linkJoin:   Boolean          = false,
  nodeIds:    Map[LineId, Long] = Map.empty,
  marks:      Vector[GraphBookmark] = Vector.empty,
  log:        Vector[StatusEntry] = Vector.empty,
  graph:      GraphState       = GraphState.empty,
  resync:     Boolean          = false
) extends TranscriptView:
  def lines: Vector[TranscriptLine] = transcript.lines

object ChatWindowState:
  val empty: ChatWindowState = ChatWindowState()

/** The window's three regions in cells; the separator column and row are what is left. */
final case class Regions(sidebar: Rect, transcript: Rect, input: Rect)

/**
 * The agentica window's layout and draw list (design §4). Three
 * fixed rectangles over a `cols × rows` cell grid: the sidebar on the left,
 * one separator column, the transcript above one separator row and the
 * input below it. `draws` is the whole grid in pixels of `font`; the shell
 * rasters it into a released `wl_shm` buffer.
 */
object ChatWindow:

  val SidebarCols = 18
  val InputRows   = 3
  val Prompt      = "> "

  /** The smallest grid the layout is defined for (smaller grids clamp, see [[regions]]). */
  def minCols(sidebarCols: Int = SidebarCols): Int = sidebarCols + 20
  def minRows(inputRows: Int = InputRows): Int     = inputRows + 4

  /** Off every colour another check counts (the hex colours the `checks/` scripts grep for). */
  val SidebarBackground    = Colour.argb(0xFF1E2A3AL)
  val TranscriptBackground = Colour.argb(0xFF141820L)
  val InputBackground      = Colour.argb(0xFF242030L)
  val Separator            = Colour.argb(0xFF3A4A5AL)
  val SidebarText          = Colour.argb(0xFFC8D0E0L)
  val SidebarActive        = Colour.argb(0xFF7AA2F7L)
  /** The editor's text: off the transcript's user colour, so a check tells a sent line from a typed one. */
  val InputText            = Colour.argb(0xFFE8D8A8L)
  /** The "not enabled" line: off the role colours, so a check tells it from an answer or an error. */
  val NotEnabledText       = Colour.argb(0xFF8894A8L)
  /** The status line and the selection, off every colour a check counts. */
  val StatusText           = Colour.argb(0xFFE0B060L)
  val SelectedBackground   = Colour.argb(0xFF2A3448L)
  val MenuBackground       = Colour.argb(0xFF2E3A4CL)
  val MenuHover            = Colour.argb(0xFF46586EL)
  val MenuText             = Colour.argb(0xFFD8E0F0L)
  /** The tree's rows are off `SidebarText`, whose pixel count a check reads as the link's state. */
  val TreeText             = Colour.argb(0xFFA8B8D0L)
  val TreeCursor           = Colour.argb(0xFF2C4058L)
  val StatsText            = Colour.argb(0xFFB0E0D0L)
  /** The editor's caret cell, off every colour a check counts. */
  val InputCaret           = Colour.argb(0xFFFFD700L)

  /** What the transcript region shows while the link is down (operator round 2 item 1). */
  val NotEnabledLine = "Agentic workflow is not enabled"
  val DisconnectedLine = "agent disconnected"
  val OutputLimitLine = "agent output limit"
  /** The status line when the link's `hello` did not offer the word. */
  val NoGraphBookmark = "bookmark: harness has no graph support"
  val NoGraphPromote  = "promote: harness has no graph support"
  /** Return on a bookmark none of whose roots is a line of the shown transcript. */
  val BookmarkNoLine  = "bookmark: no line in this transcript"
  /** A selected line no `graph` node stands for yet; nothing is sent. */
  val NotInGraph      = "bookmark: line not in the graph yet"
  /** The status line for an intent while no session is answered yet: on the wire it would name none. */
  val NoSessionYet    = "session: not open yet"
  /** The sidebar's status line on `error` `login-needed` (operator decision 4); the window performs no login. */
  val LoginNeededLine = "claude login needed — run `claude` in a terminal"
  val LoginNeededCode = "login-needed"
  val ConversationBusy = "conversation: a query is pending"
  val ConversationDown = "conversation: harness not connected"
  /** An own `graph` naming another `conv` than the one this conversation has; the first is kept. */
  val ConvChangedLine = "graph: conv changed"
  /** A `graph` line over `LineReader.MaxGraphLine` — status only, never a transcript line, every occurrence. */
  val GraphTooLargeLine = "conversation too large for the list"

  /**
   * The id of `open` and `attach`. Query ids count up from 0 and one
   * join is unanswered at a time, so a constant never meets a query's answer.
   */
  val JoinId = -1L
  /** The ids of `connectors` and `connect`, off the query ids for the same reason: part of no query. */
  val ConnectorsId = -2L
  val ConnectId = -3L
  /** The ids of `sessions` and of a connector's `new session`; the `open` of a join stays [[JoinId]]. */
  val SessionsId = -4L
  val OpenId = -5L
  /** The id of the `attach` that asks for a whole `graph` again; its `done` is part of no query. */
  val ResyncId = -6L
  /** The cells a conversation's title keeps, and the title a window conversation has before its first line. */
  val MaxTitle = 40
  val NewTitle = "(new)"
  /** `ConversationSummary.of`'s title for a log with no user line: nothing to tell it by, the live empty one included. */
  private val NoTitle = "<conv>"
  /** At most this many conversations kept whole besides the shown one, oldest dropped. */
  val MaxConversations = 16
  /** The harness's `error` for a session it does not have (`Serve.target`). */
  val NoSessionPrefix = "no session"
  /** At most this many ids in `foreign`, each cut to this many chars: the harness's lines are untrusted. */
  val MaxForeignIds = 64
  val MaxForeignChars = 64

  /** The context menu (conversation-graph round 2, Q5), top first; only the features named here are kept. */
  val MenuItems = Vector("Bookmark", "Pin as fragment", "Save as skill")
  private val MenuCols = MenuItems.map(_.length).max + 2
  private val KnownFeatures = Set("bookmark", "promote", AgentCodec.GraphDelta)

  /** What `handle` and `pointer` emit: a request for the wire, or an intent for [[dispatch]]. */
  type Output = AgentRequest | UiIntent

  /** The caps of design §5 "Flood". The overlay keeps `ChatState.MaxLines`. */
  val MaxLines           = TranscriptCap.MaxLines
  val MaxTranscriptBytes = TranscriptCap.MaxBytes
  val MaxQueryBytes      = 1L << 20
  val MaxEventBytes      = 64 * 1024
  /** The Status root's ring, and the text kept per entry. */
  val MaxLogEntries      = 32
  val MaxStatusChars     = 256

  private def utf8Bytes(s: String): Int = s.getBytes("UTF-8").length

  /** The longest prefix of `s` within `max` UTF-8 bytes; a surrogate pair is never split. */
  private def capBytes(s: String, max: Int): String =
    if s.length * 3 <= max then s
    else
      var i = 0
      var used = 0
      var open = true
      while open && i < s.length do
        val cp = s.codePointAt(i)
        val n = if cp < 0x80 then 1 else if cp < 0x800 then 2 else if cp < 0x10000 then 3 else 4
        if used + n > max then open = false
        else
          used += n
          i += Character.charCount(cp)
      s.take(i)

  /** The query a line belongs to: the pending one, else the last one sent. */
  private def currentQuery(s: ChatWindowState): Long = s.pending.getOrElse(math.max(0L, s.nextId - 1))

  /** A new transcript; the selection, the cursor and the menu keep live ids only, so a wrapped ordinal never aliases. */
  private def withTranscript(s: ChatWindowState, t: Transcript): ChatWindowState =
    val next = s.copy(transcript = t)
    if s.selected.isEmpty && s.cursor.isEmpty && s.anchor.isEmpty && s.menu.isEmpty then next
    else
      val live = t.lines.iterator.map(_.id).toSet
      next.copy(selected = s.selected.filter(live), cursor = s.cursor.filter(live), anchor = s.anchor.filter(live),
        menu = s.menu.filter(m => live(m.line)))

  private def append(s: ChatWindowState, role: ChatRole, text: String): ChatWindowState =
    withTranscript(s, s.transcript.append(currentQuery(s), role, text))

  /** The configured transcript length. */
  def keepLast(s: ChatWindowState, n: Int): ChatWindowState =
    if s.transcript.lines.length <= n then s else withTranscript(s, s.transcript.keepLast(n))

  /** The log line of a lock cue, by `wipeOnLock`. */
  def lockLine(wipe: Boolean): String = if wipe then "lock: wiped" else "lock: kept (wipeOnLock false)"

  /**
   * The session locked (the compositor's cue, design §5 "Lock screen";
   * custody Q5 "wipe on lock"). With `wipe` the window forgets what it shows: the
   * transcript, the editor, the pending query (a `cancel` for it when it went out;
   * a held one never did), the selection and the menu, the conversation lists
   * (its own, the stored ones, the harness's sessions) and the connectors' counts.
   * The link and its session stay: the harness wipes its own registry.
   * Without `wipe` nothing changes.
   */
  def lock(s: ChatWindowState, wipe: Boolean): (ChatWindowState, Vector[AgentRequest]) =
    if !wipe then (s, Vector.empty)
    else
      val cancel = s.pending.filter(_ => s.held.isEmpty).map(AgentRequest.Cancel(_, s.session)).toVector
      val wiped = s.copy(transcript = Transcript.empty, input = TextArea.empty, scroll = 0, pending = None,
        queryBytes = 0L, cursor = None, anchor = None, selected = Set.empty, status = None, promoting = None,
        menu = None, held = None, foreign = Set.empty, foreignDropped = 0L, pane = ChatPane.Transcript,
        connectors = s.connectors.map(_.copy(usage = ConnectorUsage())), title = None, conv = None,
        loadGraph = false, archived = Vector.empty, stored = Vector.empty, sessions = Vector.empty,
        nodeIds = Map.empty, marks = Vector.empty, log = Vector.empty, graph = GraphState.empty, resync = false)
      (synced(wiped), cancel)

  /** [[noted]] and [[logged]]'s shared ring update: capped at [[MaxLogEntries]], oldest dropped. */
  private def ringed(s: ChatWindowState, text: String): (String, Vector[StatusEntry]) =
    val clean = Sanitize.text(capBytes(text, MaxStatusChars))
    val seq = s.log.lastOption.map(_.seq + 1).getOrElse(0L)
    (clean, (s.log :+ StatusEntry(seq, clean)).takeRight(MaxLogEntries))

  /**
   * Every status-set site goes through this: `status` keeps its unchanged meaning (the window's
   * current line) and the same text becomes the newest entry of [[ChatWindowState.log]] — the Status sidebar
   * root's rows, newest first. Untrusted: sanitised and capped at [[MaxStatusChars]] before either write.
   * The tree is rebuilt so the root reflects it at once.
   */
  def noted(s: ChatWindowState, text: String): ChatWindowState =
    val (clean, log) = ringed(s, text)
    synced(s.copy(status = Some(clean), log = log))

  /**
   * The log only, `status` untouched — for an event that was never a status line itself (the
   * link's own connect/disconnect): recording its history must not make it flash in the transcript's status
   * area on every reconnect.
   */
  private def logged(s: ChatWindowState, text: String): ChatWindowState =
    val (_, log) = ringed(s, text)
    synced(s.copy(log = log))

  /**
   * `connect` succeeded (the link has no event for it: only the shell
   * knows it tried). `hello` is the link's first line, the only place
   * the harness honours it; a link that never answers stays without features.
   * The session line follows it: `attach` with the held id, else `open`.
   * No query goes out until that is answered ([[joined]]). `connectors` once.
   * `sessions` once, after it.
   */
  def connected(s: ChatWindowState): (ChatWindowState, Vector[AgentRequest]) =
    val join = s.session.fold(AgentRequest.Open(JoinId, conv = s.conv))(AgentRequest.Attach(JoinId, _))
    (logged(s.copy(agent = AgentStatus.Connected, features = Set.empty, joining = true, held = None, linkJoin = true),
      s"agent: ${AgentStatus.Connected.label}"),
      Vector(AgentRequest.Hello(AgentCodec.HelloVersion, List(AgentCodec.GraphDelta)), join, AgentRequest.Connectors(ConnectorsId), AgentRequest.Sessions(SessionsId)))

  /** The join is answered: the query typed meanwhile goes out, named after the session. */
  private def joined(s: ChatWindowState): (ChatWindowState, Vector[AgentRequest]) =
    (synced(s.copy(joining = false, held = None)), s.held.toVector.map(_.copy(session = s.session)))

  /**
   * The join is refused. A refused `attach` (the harness restarted, or closed the
   * session) opens a new one. A refused `open` leaves the connection's default
   * session, absent on the wire, so the window still answers. A new
   * session is a new conversation to the harness, so the old transcript goes to the list.
   */
  private def refused(s: ChatWindowState, message: String): (ChatWindowState, Vector[AgentRequest]) =
    val line = untrusted(s"session: $message")
    if s.session.isDefined then (synced(append(fresh(s), ChatRole.Error, line)), Vector(AgentRequest.Open(JoinId)))
    else joined(append(s.copy(conv = None, title = None, loadGraph = false), ChatRole.Error, line))

  /** The shown conversation into the list, unless nothing ever happened in it. */
  private def archive(s: ChatWindowState): ChatWindowState =
    if s.title.isEmpty && s.transcript.lines.isEmpty then s
    else
      val kept = WindowConversation(s.conversationId, s.session, s.conv, s.title, s.model, s.transcript)
      s.copy(archived = (s.archived :+ kept).takeRight(MaxConversations))

  /** A new conversation in place of the shown one; a query held for it keeps its line. */
  private def fresh(s: ChatWindowState): ChatWindowState =
    val t = s.held.fold(Transcript.empty)(q => Transcript.empty.append(q.id, ChatRole.User, q.text))
    withTranscript(archive(s), t).copy(conversationId = s.nextConversation, nextConversation = s.nextConversation + 1,
      session = None, conv = None, title = s.held.map(q => titleOf(q.text)), model = None, loadGraph = false, scroll = 0,
      nodeIds = Map.empty, marks = Vector.empty, graph = GraphState.empty, resync = false)

  private def restore(s: ChatWindowState, c: WindowConversation): ChatWindowState =
    withTranscript(s, c.transcript).copy(conversationId = c.id, session = c.session, conv = c.conv, title = c.title,
      model = c.model, scroll = 0, loadGraph = false, archived = s.archived.filterNot(_.id == c.id), nodeIds = Map.empty,
      marks = Vector.empty, graph = GraphState.empty, resync = false)

  /** The first non-blank user line, sanitised, in [[MaxTitle]] cells. */
  private def titleOf(text: String): String =
    Sanitize.text(text).split('\n').iterator.map(_.trim).find(_.nonEmpty).getOrElse("").take(MaxTitle)

  private def localId(id: Long): String = s"w$id"

  private def isCurrent(s: ChatWindowState, id: String): Boolean = s.session.exists(_.value == id)

  /** The window's own entries under their session while the harness lists it; the rest, and the stored ones, below. */
  private def conversationNodes(s: ChatWindowState): Vector[SidebarTree.Node] =
    val listed = s.sessions.iterator.map(_.id).toSet
    def entry(id: Long, title: Option[String], current: Boolean, session: Option[SessionId]) =
      val under = session.map(_.value).filter(listed)
      (under, SidebarTree.Node.Conversation(localId(id), title.getOrElse(NewTitle), current = current, session = under))
    val shown = Option.when(s.session.isDefined || s.title.isDefined)(entry(s.conversationId, s.title, true, s.session))
    val window = shown.toVector ++ s.archived.reverse.map(c => entry(c.id, c.title, false, c.session))
    val grouped = s.sessions.flatMap { i =>
      val rows = window.collect { case (Some(id), n) if id == i.id => n }
      if rows.isEmpty then Vector.empty
      else SidebarTree.Node.SessionGroup(i.id, i.connector, titleOf(i.title), isCurrent(s, i.id)) +: rows
    }
    val known = s.archived.flatMap(_.conv).toSet ++ s.conv
    grouped ++ window.collect { case (None, n) => n } ++
      s.stored.filterNot(c => known(c.id) || c.title == NoTitle)
        .map(c => SidebarTree.Node.Conversation(c.id, titleOf(c.title), stored = true))

  /** The harness's list; the shown session's state is what this window knows, the list only as new as its last line. */
  private def sessionNodes(s: ChatWindowState): Vector[SidebarTree.Node] =
    s.sessions.map { i =>
      val current = isCurrent(s, i.id)
      SidebarTree.Node.Session(i.id, i.connector, i.title, if current && s.pending.isDefined then "busy" else i.state, current)
    }

  /** The Bookmarks root's rows, none at all (no root) unless the link's `hello` offered `bookmark`. */
  private def bookmarkNodes(s: ChatWindowState): Option[Vector[SidebarTree.Node]] =
    Option.when(s.features("bookmark"))(s.marks.map(b => SidebarTree.Node.Bookmark(b.name, b.roots)))

  /** The Status root's rows, newest first (`log` is kept oldest first, newest appended last). */
  private def statusNodes(s: ChatWindowState): Vector[SidebarTree.Node] =
    s.log.reverseIterator.map(e => SidebarTree.Node.StatusLine(e.seq, e.text)).toVector

  /** The tree after a change to what it shows. */
  private def synced(s: ChatWindowState): ChatWindowState =
    s.copy(tree = SidebarTree.rebuild(s.tree, s.connectors.map(i => SidebarTree.Node.Connector(i, s.model.contains(i.id))),
      conversationNodes(s), sessionNodes(s), bookmarkNodes(s), statusNodes(s)))

  /** `pending` is the shown session's state on its row. */
  private def stateMarked(before: ChatWindowState, after: ChatWindowState): ChatWindowState =
    if after.pending != before.pending && after.sessions.nonEmpty then synced(after) else after

  /** `opened`: a stored conversation a live session already owned is that session's list entry. */
  private def adopt(s: ChatWindowState, session: SessionId): ChatWindowState =
    s.archived.find(c => s.conv.isDefined && c.session.contains(session)) match
      case Some(c) => restore(s, c).copy(conv = s.conv, loadGraph = false)
      case None    => s.copy(session = Some(session))

  private def roleOf(wire: String): Option[ChatRole] = wire match
    case "User"                     => Some(ChatRole.User)
    case "Assistant"                => Some(ChatRole.Agent)
    case "ToolCall" | "ToolResult"  => Some(ChatRole.Tool)
    case _                          => None

  /** A stored conversation's lines from its `graph`, before whatever the window added since. */
  private def loaded(s: ChatWindowState, g: GraphSnapshot): ChatWindowState =
    val lines = g.nodes.toVector.filterNot(_.pruned).flatMap(n =>
      roleOf(n.role).map(ChatLine(_, untrusted(n.lines.mkString("\n")))))
    withTranscript(s, s.transcript.lines.foldLeft(Transcript.of(lines))((t, l) => t.append(l.queryId, l.role, l.text)))
      .copy(loadGraph = false)

  /**
   * A delta the kept node map cannot take. The status line every time; one `attach` of the
   * own session, whose first `graph` is whole again, unless one is already on its way
   * (`resync`, or a join unanswered).
   */
  private def resynced(s: ChatWindowState, why: String): (ChatWindowState, Vector[AgentRequest]) =
    val told = noted(s, why)
    s.session match
      case Some(id) if !s.resync && !s.joining => (told.copy(resync = true), Vector(AgentRequest.Attach(ResyncId, id)))
      case _                                   => (told, Vector.empty)

  /** The query's counts on the active connector, the harness's first row when none was chosen (`Serve.items`). */
  private def counted(s: ChatWindowState, prompt: Long, completion: Long): ChatWindowState =
    val on = s.model.orElse(s.connectors.headOption.map(_.id))
    s.copy(connectors = s.connectors.map { i =>
      if on.contains(i.id) then
        i.copy(usage = i.usage.copy(prompt = i.usage.prompt + prompt, completion = i.usage.completion + completion))
      else i
    })

  private def dropForeign(s: ChatWindowState, id: SessionId): (ChatWindowState, Vector[AgentRequest]) =
    val name = Sanitize.text(id.value.take(MaxForeignChars)).replace('\n', ' ')
    val seen = if s.foreign.size < MaxForeignIds then s.foreign + name else s.foreign
    (s.copy(foreign = seen, foreignDropped = s.foreignDropped + 1), Vector.empty)

  /**
   * One event off the link (design §5), folded with these
   * semantics: one query in flight, an event for any other id is dropped, so
   * an answer after `Cancel`, after the limit or after a reconnect is ignored;
   * streamed text continues the agent line it started; `Done` and `Error` end
   * the query. Text is untrusted: every line goes through `Sanitize.text`, one
   * event carries at most [[MaxEventBytes]], and a query crossing
   * [[MaxQueryBytes]] is cancelled. The output is what the shell sends.
   * `hello` sets the features; the `promote` in flight answers on the
   * status line. An event naming a session other than the held one is
   * dropped and counted; one naming none is the connection's own, so an error the
   * harness could tie to no session still shows. `connectors` replaces the
   * tree's items whatever the session; `connect`'s answer marks the active connector and
   * asks for the counts again; `graph` lists the harness's conversations, and fills the
   * transcript of the one just opened by its `conv`. `sessions` replaces the
   * Agents rows; `opened` for a `new session` makes it the shown one, and any join other
   * than link up's asks for the list again, since it can make a session. A
   * `Malformed("graph too long")` (a `graph` snapshot over `LineReader.MaxGraphLine`) sets
   * the status line [[GraphTooLargeLine]] instead of a transcript error line, every time —
   * no [[append]], so it never grows the transcript. An own `graph` names its `conv`,
   * so a conversation this window opened fresh and then left is known when another
   * session's `graph` lists it: the archived row stays, the stored one is not shown twice.
   * An own `graph` goes through [[GraphState]]: a whole one replaces the node map, a delta
   * merges into it — only when `hello` offered `graph-delta`, no resync is pending and no transcript
   * is still to load (that takes a whole snapshot); any other delta is [[resynced]]. `nodeIds` reads
   * the kept map, never the line's own `nodes`. A too-long `graph` while `resync` holds
   * ends the resync with an empty map, so the next delta is its base and no second `attach` goes out.
   */
  def event(s: ChatWindowState, e: LinkEvent): (ChatWindowState, Vector[AgentRequest]) =
    val (next, out) = step(s, e)
    (stateMarked(s, next), out)

  private def step(s: ChatWindowState, e: LinkEvent): (ChatWindowState, Vector[AgentRequest]) = e match
    case LinkEvent.Disconnected =>
      val told = if s.pending.isDefined then append(s, ChatRole.Error, DisconnectedLine) else s
      val pane = s.pane match
        case ChatPane.ConnectorStats(_) => ChatPane.Transcript
        case other                      => other
      (logged(told.copy(agent = AgentStatus.NotEnabled, pending = None, queryBytes = 0L, features = Set.empty, promoting = None,
        joining = false, held = None, connectors = Vector.empty, connecting = None, pane = pane, stored = Vector.empty,
        sessions = Vector.empty, opening = None, linkJoin = false, marks = Vector.empty, resync = false), s"agent: ${AgentStatus.NotEnabled.label}"),
        Vector.empty)
    case LinkEvent.Malformed(LineReader.TooLongGraph) if s.resync =>
      // The resync's whole snapshot never arrives; the map stands at none and takes the next delta.
      (noted(s.copy(resync = false, graph = GraphState.empty), GraphTooLargeLine), Vector.empty)
    case LinkEvent.Malformed(LineReader.TooLongGraph) =>
      (noted(s, GraphTooLargeLine), Vector.empty)
    case LinkEvent.Malformed(reason) =>
      (append(s, ChatRole.Error, untrusted(s"agent: malformed line ($reason)")), Vector.empty)
    case LinkEvent.Hello(v, features) =>
      (synced(s.copy(features = if v >= AgentCodec.HelloVersion then features.toSet.intersect(KnownFeatures) else Set.empty)),
        Vector.empty)
    case LinkEvent.Graph(g) =>
      val listed = s.copy(stored = g.conversations.toVector)
      val own = s.session.isDefined && g.session == s.session
      if !own then (synced(listed), Vector.empty)
      else
        val merged =
          if g.delta && (!s.features(AgentCodec.GraphDelta) || s.resync || s.loadGraph) then Left(GraphState.OutOfOrder)
          else GraphState(s.graph, g)
        merged match
          case Left(why) => resynced(listed, why)
          case Right(graph) =>
            val next = if s.loadGraph then loaded(listed, g) else listed
            val mine = next.copy(graph = graph, resync = false,
              nodeIds = GraphRoots.of(next.transcript.lines, graph.ordered, untrusted), marks = g.bookmarks.toVector,
              conv = s.conv.orElse(g.conv))
            (if g.conv.exists(c => s.conv.exists(_ != c)) then noted(mine, ConvChangedLine) else synced(mine), Vector.empty)
    case LinkEvent.Opened(JoinId, session) if s.joining =>
      val (next, out) = joined(adopt(s, session).copy(linkJoin = false))
      (next, if s.linkJoin then out else out :+ AgentRequest.Sessions(SessionsId))
    case LinkEvent.Opened(OpenId, session) if s.opening.isDefined =>
      val (next, out) = joined(fresh(s).copy(session = Some(session), model = s.opening, opening = None, pane = ChatPane.Transcript))
      (next, out :+ AgentRequest.Sessions(SessionsId))
    case LinkEvent.Opened(_, _) => (s, Vector.empty)
    case LinkEvent.Event(ChatEvent.Done(JoinId, _, _, _)) if s.joining => joined(s.copy(linkJoin = false))
    case LinkEvent.Event(ChatEvent.Error(JoinId, message, _, _)) if s.joining => refused(s.copy(linkJoin = false), message)
    case LinkEvent.Event(ChatEvent.Error(OpenId, message, _, code)) if s.opening.isDefined =>
      val login = code.contains(LoginNeededCode)
      joined(noted(s.copy(opening = None, loginNeeded = login), if login then LoginNeededLine else message))
    case LinkEvent.Event(ChatEvent.Sessions(SessionsId, items, _)) =>
      (synced(s.copy(sessions = items.toVector)), Vector.empty)
    case LinkEvent.Event(ChatEvent.Sessions(_, _, _)) => (s, Vector.empty)
    case LinkEvent.Event(ChatEvent.Connectors(ConnectorsId, items, _)) =>
      (synced(s.copy(connectors = items.toVector)), Vector.empty)
    case LinkEvent.Event(ChatEvent.Connectors(_, _, _)) => (s, Vector.empty)
    case LinkEvent.Event(ChatEvent.Done(ConnectId, _, _, _)) if s.connecting.isDefined =>
      val moved = s.sessions.map(i => if isCurrent(s, i.id) then s.connecting.fold(i)(c => i.copy(connector = c)) else i)
      (synced(s.copy(model = s.connecting, connecting = None, loginNeeded = false, sessions = moved)), Vector(AgentRequest.Connectors(ConnectorsId)))
    case LinkEvent.Event(ChatEvent.Error(ConnectId, message, _, code)) if s.connecting.isDefined =>
      val login = code.contains(LoginNeededCode)
      (noted(s.copy(connecting = None, loginNeeded = login), if login then LoginNeededLine else message), Vector.empty)
    case LinkEvent.Event(ChatEvent.Error(ResyncId, message, _, _)) if s.resync =>
      (noted(s.copy(resync = false), untrusted(message)), Vector.empty)
    case LinkEvent.Event(ev) if ev.session.exists(id => !s.session.contains(id)) => dropForeign(s, ev.session.get)
    case LinkEvent.Event(ChatEvent.Done(id, _, _, _)) if s.promoting.contains(id) =>
      (noted(s.copy(promoting = None), "promote: done"), Vector.empty)
    case LinkEvent.Event(ChatEvent.Error(id, message, _, _)) if s.promoting.contains(id) =>
      (noted(s.copy(promoting = None), message), Vector.empty)
    case LinkEvent.Event(ev) if !s.pending.contains(ev.id) => (s, Vector.empty)
    case LinkEvent.Event(ChatEvent.Done(_, prompt, completion, _)) =>
      (counted(s, prompt, completion).copy(pending = None, loginNeeded = false), Vector.empty)
    case LinkEvent.Event(ChatEvent.Error(_, message, tag, code)) =>
      // The session went away under a live link (the harness's idle reaper): the next query needs a new one.
      if tag.isDefined && message.startsWith(NoSessionPrefix) then
        val told = append(fresh(s), ChatRole.Error, untrusted(message)).copy(pending = None, joining = true)
        (synced(told), Vector(AgentRequest.Open(JoinId)))
      else
        val login = code.contains(LoginNeededCode)
        // A coded error says its cause and the next step in words; a code-less one stays the message.
        val line = code.fold(untrusted(message))(ModelFailure.line(_, message))
        val told = append(s, ChatRole.Error, line).copy(pending = None, loginNeeded = login)
        (if login then noted(told, LoginNeededLine) else told, Vector.empty)
    case LinkEvent.Event(ChatEvent.Text(id, text, _)) =>
      output(s, id, text)(t => s.transcript.lines.lastOption match
        case Some(l) if l.role == ChatRole.Agent => withTranscript(s, s.transcript.extendLast(t))
        case _ => append(s, ChatRole.Agent, t))
    case LinkEvent.Event(ChatEvent.Tool(id, universe, code, _)) =>
      output(s, id, s"[$universe] $code")(t => append(s, ChatRole.Tool, t))
    case LinkEvent.Event(ChatEvent.Result(id, text, _)) =>
      output(s, id, s"= $text")(t => append(s, ChatRole.Tool, t))

  private def untrusted(text: String): String = Sanitize.text(capBytes(text, MaxEventBytes))

  /** The per-event and per-query caps, counted before sanitising: dropped control characters are still a flood. */
  private def output(s: ChatWindowState, id: Long, text: String)(
      show: String => ChatWindowState): (ChatWindowState, Vector[AgentRequest]) =
    val capped = capBytes(text, MaxEventBytes)
    val total = s.queryBytes + utf8Bytes(capped)
    if total > MaxQueryBytes then
      (append(s, ChatRole.Error, OutputLimitLine).copy(pending = None, queryBytes = 0L),
        Vector(AgentRequest.Cancel(id, s.session)))
    else (show(Sanitize.text(capped)).copy(queryBytes = total), Vector.empty)

  /**
   * One keyboard input (design §4 "Input editor"). Enter submits
   * when the link is up, nothing is pending and the trimmed buffer is non-empty
   * (with the link down the text stays in the editor):
   * one `Query(nextId, text)`, `nextId` + 1, `pending` set, the user
   * line appended, the editor and the scroll reset. Escape while pending
   * sends `Cancel(id)` and clears `pending`; otherwise it is a no-op —
   * closing is the compositor's chord. Up/Down move the cursor to
   * the same display column on the previous/next row the input region (its
   * width from `cols`/`rows`/`sidebarCols`/`inputRows`) wraps it to
   * ([[TextArea.up]]/[[TextArea.down]]); Ctrl+U (`ClearInput`) empties the
   * editor, a no-op outside it; every other key edits the [[TextArea]].
   *
   * A key clears the status line. Tab moves the focus ring (Shift+Tab, backwards). An open
   * menu takes the keys; with the transcript focused keys move the selection
   * and `b` emits [[UiIntent.Bookmark]], the editor untouched.
   *
   * A query submitted while [[connected]]'s join is unanswered is
   * `held`, not written; Escape takes it back with nothing on the wire.
   *
   * With the sidebar focused Up/Down/Left/Right move the tree's cursor and
   * Return acts on its row; Home/End jump to the first/last drawn row. On the active connector's row Return, and on any
   * connector's row `n`, is `new session`.
   */
  def handle(s0: ChatWindowState, in: WindowInput, cols: Int = 0, rows: Int = 0,
      sidebarCols: Int = SidebarCols, inputRows: Int = InputRows): (ChatWindowState, Vector[Output]) =
    val s = s0.copy(status = None)
    (s.menu, s.focus, in) match
      case (Some(m), _, WindowInput.Key(k)) => menuKey(s, m, k)
      case (_, _, WindowInput.FocusNext)    => (s.copy(focus = s.focus.next), Vector.empty)
      case (_, _, WindowInput.FocusPrev)    => (s.copy(focus = s.focus.prev), Vector.empty)
      case (_, WindowFocus.Sidebar, WindowInput.Key(k))    => sidebarKey(s, k)
      case (_, WindowFocus.Sidebar, WindowInput.NewLine)   => (s, Vector.empty)
      case (_, WindowFocus.Transcript, WindowInput.Key(k)) => transcriptKey(s, k)
      case (_, WindowFocus.Transcript, WindowInput.NewLine) => (s, Vector.empty)
      case (_, _, WindowInput.Extend(down)) =>
        if s.focus == WindowFocus.Transcript then (moved(s, down, extend = true), Vector.empty) else (s, Vector.empty)
      case (_, WindowFocus.Editor, WindowInput.ClearInput) => (s.copy(input = TextArea.empty), Vector.empty)
      case (_, _, WindowInput.ClearInput) => (s, Vector.empty)
      case _ => editorInput(s, in, regions(cols, rows, sidebarCols, inputRows).input.w)

  private def editorInput(s: ChatWindowState, in: WindowInput, editorCols: Int): (ChatWindowState, Vector[Output]) = in match
    case WindowInput.NewLine     => (s.copy(input = s.input.newLine), Vector.empty)
    case WindowInput.Paste(text) => (s.copy(input = s.input.paste(text)), Vector.empty)
    case WindowInput.Key(WidgetInput.Submit) =>
      val text = s.input.text
      if s.agent != AgentStatus.Connected || s.pending.isDefined || text.trim.isEmpty then (s, Vector.empty)
      else
        val id = s.nextId
        val query = new AgentRequest.Query(id, text, s.session)
        val sent = synced(withTranscript(s, s.transcript.append(id, ChatRole.User, text))
          .copy(input = TextArea.empty, scroll = 0, pending = Some(id), nextId = id + 1, queryBytes = 0L,
            pane = ChatPane.Transcript, title = s.title.orElse(Some(titleOf(text)))))
        if s.joining then (sent.copy(held = Some(query)), Vector.empty) else (sent, Vector(query))
    case WindowInput.Key(WidgetInput.Cancel) => cancel(s)
    case WindowInput.Key(WidgetInput.Up)   => (s.copy(input = s.input.up(editorCols)), Vector.empty)
    case WindowInput.Key(WidgetInput.Down) => (s.copy(input = s.input.down(editorCols)), Vector.empty)
    case WindowInput.Key(k) => (s.copy(input = s.input.handle(k)), Vector.empty)
    case WindowInput.FocusNext | WindowInput.FocusPrev | WindowInput.Extend(_) | WindowInput.ClearInput => (s, Vector.empty)

  private def cancel(s: ChatWindowState): (ChatWindowState, Vector[Output]) = s.pending match
    case Some(_) if s.held.isDefined => (stateMarked(s, s.copy(pending = None, held = None)), Vector.empty)
    case Some(id) => (stateMarked(s, s.copy(pending = None)), Vector(AgentRequest.Cancel(id, s.session)))
    case None     => (s, Vector.empty)

  private def sidebarKey(s: ChatWindowState, k: WidgetInput): (ChatWindowState, Vector[Output]) =
    def move(to: Loc[SidebarTree.Node] => Option[Loc[SidebarTree.Node]]) = (s.copy(tree = to(s.tree).getOrElse(s.tree)), Vector.empty)
    k match
      case WidgetInput.Up     => move(SidebarTree.prev)
      case WidgetInput.Down   => move(SidebarTree.next)
      case WidgetInput.Left   => move(SidebarTree.collapse)
      case WidgetInput.Right  => move(SidebarTree.expand)
      case WidgetInput.Home   => (s.copy(tree = SidebarTree.first(s.tree)), Vector.empty)
      case WidgetInput.End    => (s.copy(tree = SidebarTree.last(s.tree)), Vector.empty)
      case WidgetInput.Submit => SidebarTree.node(s.tree) match
        case SidebarTree.Node.Connector(item, _) if s.model.contains(item.id) => newSession(s, item.id)
        case _ => activate(s)
      case WidgetInput.Character('n') => SidebarTree.node(s.tree) match
        case SidebarTree.Node.Connector(item, _) => newSession(s, item.id)
        case _ => (s, Vector.empty)
      case WidgetInput.Character('u') => SidebarTree.node(s.tree) match
        case SidebarTree.Node.Bookmark(name, _) => unmark(s, name)
        case _ => (s, Vector.empty)
      case WidgetInput.Cancel =>
        if s.pending.isDefined then cancel(s) else (s.copy(pane = ChatPane.Transcript), Vector.empty)
      case _ => (s, Vector.empty)

  /**
   * `open` for the connector. `joining` holds a query typed meanwhile; the shown
   * session stays until `opened`, so a refusal (`login-needed`) costs nothing.
   */
  private def newSession(s: ChatWindowState, connector: String): (ChatWindowState, Vector[Output]) =
    if s.agent != AgentStatus.Connected then (noted(s, ConversationDown), Vector.empty)
    else if s.pending.isDefined || s.joining then (noted(s, ConversationBusy), Vector.empty)
    else (s.copy(joining = true, opening = Some(connector)), Vector(AgentRequest.Open(OpenId, connector = Some(connector))))

  /** The transcript this window kept for the session, else the one its `graph` brings after `attach`. */
  private def attachSession(s: ChatWindowState, id: String, connector: String, title: String): (ChatWindowState, Vector[Output]) =
    val session = SessionId(id)
    if s.session.contains(session) then (s, Vector.empty)
    else if s.pending.isDefined || s.joining then (noted(s, ConversationBusy), Vector.empty)
    else if s.agent != AgentStatus.Connected then (noted(s, ConversationDown), Vector.empty)
    else
      val next = s.archived.find(_.session.contains(session)) match
        case Some(c) => restore(archive(s), c)
        case None    => fresh(s).copy(session = Some(session), title = Some(titleOf(title)), loadGraph = true)
      (synced(next.copy(model = Some(connector), joining = true)), Vector(AgentRequest.Attach(JoinId, session)))

  /**
   * `unmark`, gated on the `bookmark` feature as `b` is. The row stays until the
   * harness's next `graph` no longer lists it: nothing is removed here.
   */
  private def unmark(s: ChatWindowState, name: String): (ChatWindowState, Vector[Output]) =
    if s.agent != AgentStatus.Connected || !s.features("bookmark") then (noted(s, NoGraphBookmark), Vector.empty)
    else if s.joining then (noted(s, NoSessionYet), Vector.empty)
    else (s, Vector(AgentRequest.Unmark(name, s.session)))

  /**
   * A bookmark's roots as the selection: the lines whose `nodeIds` value is one of
   * them (the map read backwards, no second map kept), the cursor on the first of them so the
   * transcript scrolls it into view, the focus on the transcript.
   */
  private def selectBookmark(s: ChatWindowState, roots: List[Long]): (ChatWindowState, Vector[Output]) =
    val wanted = roots.toSet
    val hit = s.transcript.lines.filter(l => s.nodeIds.get(l.id).exists(wanted))
    hit.headOption match
      case None => (noted(s, BookmarkNoLine), Vector.empty)
      case Some(first) =>
        (s.copy(pane = ChatPane.Transcript, focus = WindowFocus.Transcript, cursor = Some(first.id), anchor = Some(first.id),
          selected = hit.iterator.map(_.id).toSet), Vector.empty)

  /**
   * Return or a click on the cursor's row: a header folds, a connector connects, a session attaches, a conversation opens.
   * A bookmark selects its roots' lines.
   */
  private def activate(s: ChatWindowState): (ChatWindowState, Vector[Output]) = SidebarTree.node(s.tree) match
    case SidebarTree.Node.Root => (s, Vector.empty)
    case SidebarTree.Node.Connectors(_) | SidebarTree.Node.Conversations(_) | SidebarTree.Node.Agents(_) |
        SidebarTree.Node.Bookmarks(_) | SidebarTree.Node.Status(_) =>
      (s.copy(tree = SidebarTree.toggle(s.tree)), Vector.empty)
    case SidebarTree.Node.Bookmark(_, roots) => selectBookmark(s, roots)
    case SidebarTree.Node.Connector(item, _) =>
      val shown = s.copy(pane = ChatPane.ConnectorStats(item.id))
      if s.agent != AgentStatus.Connected || s.connecting.isDefined then (shown, Vector.empty)
      else if s.joining then (noted(shown, NoSessionYet), Vector.empty)
      else (shown.copy(connecting = Some(item.id)), Vector(AgentRequest.Connect(ConnectId, item.id, s.session)))
    case SidebarTree.Node.Conversation(id, title, stored, _, _) => openConversation(s.copy(pane = ChatPane.Transcript), id, title, stored)
    case SidebarTree.Node.Session(id, connector, title, _, _) => attachSession(s.copy(pane = ChatPane.Transcript), id, connector, title)
    case SidebarTree.Node.SessionGroup(id, connector, title, _) => attachSession(s.copy(pane = ChatPane.Transcript), id, connector, title)
    case SidebarTree.Node.StatusLine(_, _) => (s, Vector.empty)

  /** The shown one is only the pane. Another takes the session with it, so a query goes to the conversation on screen. */
  private def openConversation(s: ChatWindowState, id: String, title: String, stored: Boolean): (ChatWindowState, Vector[Output]) =
    if id == localId(s.conversationId) && !stored then (s, Vector.empty)
    else if s.pending.isDefined || s.joining then (noted(s, ConversationBusy), Vector.empty)
    else if stored then
      if s.agent != AgentStatus.Connected then (noted(s, ConversationDown), Vector.empty)
      else
        val next = fresh(s).copy(conv = Some(id), title = Some(title), loadGraph = true, joining = true)
        (synced(next), Vector(AgentRequest.Open(JoinId, conv = Some(id))))
    else
      archive(s).archived.find(c => localId(c.id) == id) match
        case None => (s, Vector.empty)
        case Some(c) =>
          val next = restore(archive(s), c)
          c.session match
            case Some(session) if s.agent == AgentStatus.Connected =>
              (synced(next.copy(joining = true)), Vector(AgentRequest.Attach(JoinId, session)))
            case _ => (synced(next), Vector.empty)

  private def transcriptKey(s: ChatWindowState, k: WidgetInput): (ChatWindowState, Vector[Output]) = k match
    case WidgetInput.Up   => (moved(s, down = false, extend = false), Vector.empty)
    case WidgetInput.Down => (moved(s, down = true, extend = false), Vector.empty)
    case WidgetInput.Character('b') if s.selected.nonEmpty => (s, Vector(UiIntent.Bookmark(s.selected)))
    case WidgetInput.Cancel =>
      if s.pending.isDefined then cancel(s) else (s.copy(cursor = None, anchor = None, selected = Set.empty), Vector.empty)
    case _ => (s, Vector.empty)

  /** The cursor one line up or down, clamped; from no cursor (or a dropped one), the newest line. */
  private def moved(s: ChatWindowState, down: Boolean, extend: Boolean): ChatWindowState =
    val lines = s.transcript.lines
    if lines.isEmpty then s
    else
      val at = s.cursor.map(c => lines.indexWhere(_.id == c)).getOrElse(-1)
      val to = if at < 0 then lines.length - 1 else math.max(0, math.min(lines.length - 1, at + (if down then 1 else -1)))
      val cursor = lines(to).id
      if extend then
        val anchorAt = s.anchor.map(a => lines.indexWhere(_.id == a)).filter(_ >= 0).getOrElse(to)
        val range = lines.slice(math.min(anchorAt, to), math.max(anchorAt, to) + 1)
        s.copy(cursor = Some(cursor), anchor = Some(lines(anchorAt).id), selected = range.iterator.map(_.id).toSet)
      else s.copy(cursor = Some(cursor), anchor = Some(cursor), selected = Set(cursor))

  private def menuKey(s: ChatWindowState, m: LineMenu, k: WidgetInput): (ChatWindowState, Vector[Output]) = k match
    case WidgetInput.Up     => (s.copy(menu = Some(m.copy(hover = math.max(0, m.hover - 1)))), Vector.empty)
    case WidgetInput.Down   => (s.copy(menu = Some(m.copy(hover = math.min(MenuItems.length - 1, m.hover + 1)))), Vector.empty)
    case WidgetInput.Submit => choose(s, m, m.hover)
    case WidgetInput.Cancel => (s.copy(menu = None), Vector.empty)
    case _                  => (s, Vector.empty)

  /** A menu item acts on the selection when the clicked line is in it, else on that line alone. */
  private def choose(s: ChatWindowState, m: LineMenu, item: Int): (ChatWindowState, Vector[Output]) =
    val ids = if s.selected.contains(m.line) then s.selected else Set(m.line)
    val intent = item match
      case 0 => UiIntent.Bookmark(ids)
      case 1 => UiIntent.Promote(ids, PromoteAs.Fragment)
      case _ => UiIntent.Promote(ids, PromoteAs.Skill)
    (s.copy(menu = None), Vector(intent))

  /** The menu's cells in a `cols × rows` grid: at its click, moved up and left to fit, cut when the grid is smaller. */
  def menuRect(m: LineMenu, cols: Int, rows: Int): Rect =
    val x = math.max(0, math.min(m.col, cols - MenuCols))
    val y = math.max(0, math.min(m.row, rows - MenuItems.length))
    Rect(x, y, math.max(0, math.min(MenuCols, cols - x)), math.max(0, math.min(MenuItems.length, rows - y)))

  /** The line under a transcript cell, if any. */
  def lineAt(s: ChatWindowState, col: Int, row: Int, cols: Int, rows: Int,
      sidebarCols: Int = SidebarCols, inputRows: Int = InputRows): Option[LineId] =
    val area = transcriptArea(s, regions(cols, rows, sidebarCols, inputRows))
    if !area.body.contains(Point(col, row)) then None
    else area.rows.lift(row - area.body.y - area.top).map(_.id)

  /** The cap on what Ctrl+C copies, cut at a line boundary. */
  val MaxCopyBytes = 1 << 20

  /**
   * The selected lines Ctrl+C copies, oldest first, each as stored (already
   * `untrusted`: sanitised and capped); the longest prefix whose `\n`-joined text holds
   * [[MaxCopyBytes]]. Empty without a selection or with the focus off the transcript.
   */
  def copyLines(s: ChatWindowState): Vector[String] =
    if s.focus != WindowFocus.Transcript || s.selected.isEmpty then Vector.empty
    else
      val texts = s.transcript.lines.iterator.filter(l => s.selected.contains(l.id)).map(_.text)
      var used = -1
      texts.takeWhile { t =>
        used += 1 + utf8Bytes(t)
        used <= MaxCopyBytes
      }.toVector

  /** [[copyLines]] joined by `\n`; `None` when there is nothing to copy. */
  def copyText(s: ChatWindowState): Option[String] =
    Option(copyLines(s)).filter(_.nonEmpty).map(_.mkString("\n"))

  /** The status line after a copy; the count only, never the text. */
  def copiedLine(n: Int): String = s"copied $n lines"

  /** The sidebar's parts top down: [[sidebarLines]], the tree's rows from `top`, the status line at the bottom. */
  private final case class SidebarArea(top: Int, tree: Rect, rows: Vector[SidebarTree.Row], offset: Int, status: Vector[String])

  /** The tree's rows in what is left of the sidebar, moved just far enough to show the cursor. */
  private def sidebarArea(s: ChatWindowState, r: Rect): SidebarArea =
    val top = math.min(sidebarLines(s).length, r.h)
    val status =
      if s.loginNeeded && r.w > 0 then TextLayout.wrap(LoginNeededLine, r.w).take(r.h - top) else Vector.empty
    val tree = Rect(r.x, r.y + top, r.w, r.h - top - status.length)
    val all = SidebarTree.rows(s.tree, r.w)
    val offset = math.max(0, all.indexWhere(_.cursor) - tree.h + 1)
    SidebarArea(top, tree, all.slice(offset, offset + tree.h), offset, status)

  /** The main pane's text for a connector: the five wire fields, nothing else there is. */
  def statsLines(s: ChatWindowState, id: String): Vector[String] =
    def one(t: String) = Sanitize.text(t).replace('\n', ' ')
    s.connectors.find(_.id == id).fold(Vector(s"connector: ${one(id)}", "no longer listed")) { i =>
      Vector(s"connector: ${one(i.id)}", s"mode: ${one(i.mode)}", s"available: ${if i.available then "yes" else "no"}") ++
        i.fp.map(fp => s"fingerprint: ${one(fp)}") ++
        Vector(s"active: ${if s.model.contains(i.id) then "yes" else "no"}",
          s"tokens used: ${i.usage.prompt} prompt, ${i.usage.completion} completion") ++
        i.usage.remaining.map(n => s"tokens left: $n")
    }

  /**
   * The pointer over a `cols × rows` grid. A right press on a
   * transcript line opens its menu (conversation-graph round 2, Q5); with one
   * open, motion moves the hover, a left press on an item chooses it and any
   * other press closes it. A left press on a tree row acts on it.
   */
  def pointer(s: ChatWindowState, p: WindowPointer, cols: Int, rows: Int,
      sidebarCols: Int = SidebarCols, inputRows: Int = InputRows): (ChatWindowState, Vector[Output]) =
    def itemAt(m: LineMenu, col: Int, row: Int): Option[Int] =
      val r = menuRect(m, cols, rows)
      if r.contains(Point(col, row)) then Some(row - r.y) else None
    (p, s.menu) match
      case (WindowPointer.Move(col, row), Some(m)) =>
        (itemAt(m, col, row).fold(s)(i => s.copy(menu = Some(m.copy(hover = i)))), Vector.empty)
      case (WindowPointer.Move(_, _), None) => (s, Vector.empty)
      case (WindowPointer.LeftPress(col, row), Some(m)) =>
        itemAt(m, col, row) match
          case Some(i) => choose(s.copy(status = None), m, i)
          case None    => (s.copy(menu = None), Vector.empty)
      case (WindowPointer.LeftPress(col, row), None) =>
        val area = sidebarArea(s, regions(cols, rows, sidebarCols, inputRows).sidebar)
        val at = if area.tree.contains(Point(col, row)) then SidebarTree.at(s.tree, area.offset + row - area.tree.y) else None
        at.fold((s, Vector.empty[Output]))(l => activate(s.copy(tree = l, status = None)))
      case (WindowPointer.RightPress(col, row), _) =>
        val menu = lineAt(s.copy(menu = None), col, row, cols, rows, sidebarCols, inputRows).map(LineMenu(_, col, row))
        (s.copy(menu = menu, status = None), Vector.empty)

  /**
   * An intent at the conversation-graph seam. On the wire only when
   * the link's `hello` offered the word (conversation-graph §5), otherwise the
   * status line says so and nothing is sent. The name is generated; `promote`
   * names the bookmark sent just before it. The roots are the lines'
   * `graph` node ids; a selection with a line that has none is the status line
   * [[NotInGraph]] and sends nothing.
   */
  def dispatch(s: ChatWindowState, i: UiIntent): (ChatWindowState, Vector[AgentRequest]) =
    def roots(ids: Set[LineId]): Option[List[Long]] =
      val nodes = ids.toList.flatMap(s.nodeIds.get)
      Option.when(nodes.length == ids.size)(nodes.distinct.sorted)
    def name(n: Long): String = s"bookmark-${n + 1}"
    def unmapped = (noted(s, NotInGraph), Vector.empty)
    i match
      case UiIntent.Select(_) => (s, Vector.empty)
      case _ if s.joining => (noted(s, NoSessionYet), Vector.empty)
      case UiIntent.Bookmark(_) if !s.features("bookmark") => (noted(s, NoGraphBookmark), Vector.empty)
      case UiIntent.Bookmark(ids) =>
        roots(ids).fold(unmapped) { r =>
          val n = name(s.bookmarks)
          (noted(s.copy(bookmarks = s.bookmarks + 1), s"bookmark: $n"), Vector(AgentRequest.Bookmark(n, r, s.session)))
        }
      case UiIntent.Promote(_, _) if !s.features("bookmark") || !s.features("promote") =>
        (noted(s, NoGraphPromote), Vector.empty)
      case UiIntent.Promote(ids, as) =>
        roots(ids).fold(unmapped) { r =>
          val n = name(s.bookmarks)
          (noted(s.copy(bookmarks = s.bookmarks + 1, nextId = s.nextId + 1, promoting = Some(s.nextId)), s"promote: $n"),
            Vector(AgentRequest.Bookmark(n, r, s.session), AgentRequest.Promote(s.nextId, n, as.wire, s.session)))
        }

  /**
   * The three regions. At or above [[minCols]] × [[minRows]] they partition
   * the grid minus column `sidebarCols` (full height) and row
   * `rows - inputRows - 1` (right of the separator column). Below it every
   * rectangle is clamped into the grid with a non-negative size.
   */
  def regions(cols: Int, rows: Int, sidebarCols: Int = SidebarCols, inputRows: Int = InputRows): Regions =
    val c  = math.max(0, cols)
    val r  = math.max(0, rows)
    val sw = math.min(math.max(0, sidebarCols), c)
    val rx = math.min(sw + 1, c)
    val rw = c - rx
    val ir = math.min(math.max(0, inputRows), math.max(0, r - 1))
    val th = math.max(0, r - ir - 1)
    Regions(
      sidebar    = Rect(0, 0, sw, r),
      transcript = Rect(rx, 0, rw, th),
      input      = Rect(rx, r - ir, rw, ir)
    )

  /** The sidebar's rows, top first (design §4 sketch). */
  def sidebarLines(s: ChatWindowState): Vector[String] =
    Vector(
      "agentica",
      s"model: ${s.model.getOrElse("none")}",
      s"status: ${if s.pending.isDefined then "waiting" else "idle"}",
      s"agent: ${s.agent.label}"
    ) ++ Option.when(s.focus == WindowFocus.Transcript)("focus: transcript")

  /**
   * The transcript's visible rows: sanitised, wrapped at the region width, bottom-anchored
   * at `scroll`, moved just far enough to show the selection's cursor.
   */
  def transcriptRows(s: ChatWindowState, region: Rect): Vector[TranscriptRender.Row] =
    val scroll = s.cursor.fold(s.scroll)(TranscriptRender.scrollTo(s, region.w, region.h, s.scroll, _))
    TranscriptRender.rows(s, region.w, region.h, scroll, s.selected)

  /** The transcript region's bottom-up parts: the "not enabled" notice, the status line, the body above them. */
  private final case class TranscriptArea(notice: Vector[String], status: Vector[String], body: Rect,
      rows: Vector[TranscriptRender.Row], top: Int)

  private def transcriptArea(s: ChatWindowState, rg: Regions): TranscriptArea =
    val t = rg.transcript
    val notice =
      if s.agent == AgentStatus.NotEnabled && t.w > 0 then TextLayout.wrap(NotEnabledLine, t.w).take(t.h)
      else Vector.empty
    val status =
      if t.w > 0 && t.h > notice.length then s.status.map(_.take(t.w)).toVector else Vector.empty
    val body = t.copy(h = t.h - notice.length - status.length)
    val rows = if s.pane == ChatPane.Transcript then transcriptRows(s, body) else Vector.empty
    TranscriptArea(notice, status, body, rows, math.max(0, body.h - rows.length))

  /** The text [[inputLines]] and the caret wrap: the prompt plus the editor's sanitised buffer. */
  private def inputText(s: ChatWindowState): String = Prompt + ChatLayout.sanitize(s.input.text)

  /** `TextArea.cursor`'s offset in [[inputText]]: the prompt's length plus the sanitised length of what is
    * before it — [[ChatLayout.sanitize]] only drops characters, so this can be less than `s.input.cursor`. */
  private def inputCaretOffset(s: ChatWindowState): Int =
    Prompt.length + ChatLayout.sanitize(s.input.text.take(s.input.cursor)).length

  /**
   * The cursor's row and column in [[inputText]] wrapped at `region.w`, and the first of those
   * wrapped rows `region.h` shows: scrolled so the cursor's row stays in view, `max(0, caretRow - region.h + 1)`.
   */
  private def inputCaret(s: ChatWindowState, region: Rect): (Int, Int, Int) =
    val (row, col) = TextArea.cursorRowCol(inputText(s), inputCaretOffset(s), math.max(1, region.w))
    (row, col, math.max(0, row - region.h + 1))

  /** The input's visible rows: `> ` + the editor's text wrapped at the region width, scrolled to keep the
    * cursor's row visible (see [[inputCaret]]). */
  def inputLines(s: ChatWindowState, region: Rect): Vector[String] =
    if region.w <= 0 || region.h <= 0 then Vector.empty
    else
      val rows = TextLayout.wrap(inputText(s), region.w)
      val first = inputCaret(s, region)._3
      rows.slice(first, first + region.h)

  /**
   * The whole grid as draws in pixels of `font`: region backgrounds, the
   * separators, then one text run per row, each cut to its region's width
   * and filtered to the font. Every draw stays inside
   * `(0, 0, cols*font.w, rows*font.h)`. With the link down the last
   * rows of the transcript region hold [[NotEnabledLine]], the history above it.
   * Selected rows on [[SelectedBackground]], the status line above the
   * notice, the context menu last, over everything. The tree below the
   * sidebar's lines, its cursor row marked while the sidebar has the focus, the login
   * status line at its bottom; the stats text in place of the transcript's rows.
   * One [[InputCaret]] cell at `TextArea.cursor`'s display position (after
   * [[inputLines]]'s wrap and scroll), only while the editor has the focus and the
   * window is `activated`; under the menu, over the input text.
   */
  def draws(s: ChatWindowState, font: CellFont, cols: Int, rows: Int,
      sidebarCols: Int = SidebarCols, inputRows: Int = InputRows): Vector[Draw] =
    val rg = regions(cols, rows, sidebarCols, inputRows)
    val (fw, fh) = (font.w, font.h)
    def px(r: Rect, c: Colour): Vector[Draw] =
      if r.isEmpty then Vector.empty else Vector(Draw.Rect(r.x * fw, r.y * fh, r.w * fw, r.h * fh, c))
    /** One run per line from row `top` of `r` down, at most to its bottom. */
    def text(r: Rect, lines: Vector[String], colour: Int => Colour, top: Int = 0): Vector[Draw] =
      lines.take(r.h - top).zipWithIndex.collect {
        case (l, i) if l.nonEmpty && r.w > 0 =>
          Draw.Text(r.x * fw, (r.y + top + i) * fh, TextLayout.filter(l.take(r.w), font), Style(colour(i)))
      }
    val gridW = math.max(0, cols)
    val gridH = math.max(0, rows)
    val sepCol = if rg.sidebar.w < gridW then Rect(rg.sidebar.w, 0, 1, gridH) else Rect(0, 0, 0, 0)
    val sepRowY = rg.transcript.h
    val sepRow =
      if rg.transcript.w > 0 && sepRowY < rg.input.y then Rect(rg.transcript.x, sepRowY, rg.transcript.w, 1)
      else Rect(0, 0, 0, 0)
    val area = transcriptArea(s, rg)
    val body = area.body
    val selection = area.rows.zipWithIndex.collect {
      case (row, i) if row.selected => Rect(body.x, body.y + area.top + i, body.w, 1)
    }.flatMap(px(_, SelectedBackground))
    val menu = s.menu.toVector.flatMap { m =>
      val r = menuRect(m, gridW, gridH)
      px(r, MenuBackground) ++ px(Rect(r.x, r.y + m.hover, r.w, if m.hover < r.h then 1 else 0), MenuHover) ++
        text(r, MenuItems.map(" " + _), _ => MenuText)
    }
    val side = sidebarArea(s, rg.sidebar)
    val treeCursor =
      if s.focus != WindowFocus.Sidebar then Vector.empty
      else side.rows.zipWithIndex.collect { case (row, i) if row.cursor => Rect(side.tree.x, side.tree.y + i, side.tree.w, 1) }
        .flatMap(px(_, TreeCursor))
    def forFont(l: String) = SidebarTree.forFont(l, font.has)
    /** One filled cell at the caret, only while the editor has the focus and the window is activated. */
    val caret =
      if s.focus == WindowFocus.Editor && s.activated && rg.input.w > 0 && rg.input.h > 0 then
        val (row, col, first) = inputCaret(s, rg.input)
        px(Rect(rg.input.x + col, rg.input.y + (row - first), 1, 1), InputCaret)
      else Vector.empty
    val stats = s.pane match
      case ChatPane.ConnectorStats(id) => statsLines(s, id)
      case ChatPane.Transcript         => Vector.empty
    px(rg.sidebar, SidebarBackground) ++ px(rg.transcript, TranscriptBackground) ++
      px(rg.input, InputBackground) ++ px(sepCol, Separator) ++ px(sepRow, Separator) ++
      text(rg.sidebar, sidebarLines(s), i => if i == 0 && s.activated then SidebarActive else SidebarText) ++
      treeCursor ++
      text(rg.sidebar, side.rows.map(r => forFont(r.text)), i => if side.rows(i).active then SidebarActive else TreeText, top = side.top) ++
      text(rg.sidebar, side.status.map(forFont), _ => StatusText, top = rg.sidebar.h - side.status.length) ++
      selection ++
      text(body, stats, _ => StatsText) ++
      text(body, area.rows.map(_.text), i => ChatLayout.colour(area.rows(i).role), top = area.top) ++
      text(rg.transcript, area.status, _ => StatusText, top = body.h) ++
      text(rg.transcript, area.notice, _ => NotEnabledText, top = body.h + area.status.length) ++
      text(rg.input, inputLines(s, rg.input), _ => InputText) ++
      caret ++
      menu

  /** The whole `cols × rows` grid `r` was cut from: [[regions]] keeps `transcript`'s right edge and `sidebar`'s height on it. */
  def grid(r: Regions): Rect = Rect(0, 0, r.transcript.x + r.transcript.w, r.sidebar.h)

  /**
   * The transcript region's screen rows, top first, one entry per row of `rg.transcript`: the body
   * rows at their drawn row ([[TranscriptArea.top]], bottom-anchored), then the status rows, then the notice
   * rows; `None` for a row that draws nothing. A row's entry is all its draws read: which part it is, the
   * text, the role's colour and the selection mark (the transcript cursor shows as nothing else).
   */
  private def transcriptScreen(s: ChatWindowState, rg: Regions): Vector[Option[(Int, String, Option[ChatRole], Boolean)]] =
    val t = rg.transcript
    val area = transcriptArea(s, rg)
    val bodyH = area.body.h
    val body = area.rows.take(bodyH - area.top).zipWithIndex.map((row, i) =>
      (area.top + i, Option.when(row.text.nonEmpty || row.selected)((0, row.text, Some(row.role), row.selected))))
    val status = area.status.zipWithIndex.map((l, i) => (bodyH + i, Option.when(l.nonEmpty)((1, l, None, false))))
    val notice = area.notice.zipWithIndex.map((l, i) => (bodyH + area.status.length + i, Option.when(l.nonEmpty)((2, l, None, false))))
    (body ++ status ++ notice).foldLeft(Vector.fill(math.max(0, t.h))(Option.empty[(Int, String, Option[ChatRole], Boolean)])) {
      case (screen, (y, row)) => if y >= 0 && y < screen.length then screen.updated(y, row) else screen
    }

  /** One rect of `t`'s width per maximal run of rows of `t` where `a` and `b` differ. */
  private def rowRuns[A](a: Vector[A], b: Vector[A], t: Rect): Vector[Rect] =
    val differing = a.indices.filter(y => a(y) != b(y))
    differing.foldLeft(Vector.empty[Rect]) { (runs, y) =>
      runs.lastOption match
        case Some(last) if last.y + last.h == t.y + y => runs.init :+ last.copy(h = last.h + 1)
        case _                                        => runs :+ Rect(t.x, t.y + y, t.w, 1)
    }

  /**
   * The cells whose content can differ between `draws(prev)` and `draws(next)` over the same
   * regions `r` (design §4 "Damage/redraw"). The sidebar and the input are at region granularity: every
   * field their draws read is compared, nothing finer. The transcript region, with the transcript pane in
   * both states, is compared by screen row ([[transcriptScreen]]): one rect per maximal run of rows that
   * differ — a streamed `text` that extends the last wrapped row is that one row, one that wraps is every
   * occupied row (all move up by one), never the empty rows above them. A pane change or the stats pane
   * is the whole transcript region. A menu that differs lies over any of them, so it is the whole
   * [[grid]]. The separators never change. What is not in the state — a configure, a scale or a font
   * change — is the four-argument form's.
   */
  def changed(prev: ChatWindowState, next: ChatWindowState, r: Regions): Vector[Rect] =
    if prev eq next then Vector.empty
    else if prev.menu != next.menu then Vector(grid(r))
    else
      def differs[A](f: ChatWindowState => A): Boolean = f(prev) != f(next)
      val sidebar = differs(s => (s.model, s.pending.isDefined, s.agent, s.focus, s.activated, s.loginNeeded)) ||
        (!(prev.tree eq next.tree) && prev.tree != next.tree)
      val stats = (s: ChatWindowState) => s.pane match
        case ChatPane.ConnectorStats(id) => statsLines(s, id)
        case ChatPane.Transcript         => Vector.empty
      val transcript = differs(s => (s.agent, s.status, s.pane, s.scroll, s.cursor, s.selected)) || differs(stats) ||
        (!(prev.transcript eq next.transcript) && prev.transcript != next.transcript)
      val input = differs(s => (s.input, s.focus == WindowFocus.Editor && s.activated))
      val byRow = prev.pane == ChatPane.Transcript && next.pane == ChatPane.Transcript
      val transcriptRects =
        if !transcript || r.transcript.isEmpty then Vector.empty
        else if byRow then rowRuns(transcriptScreen(prev, r), transcriptScreen(next, r), r.transcript)
        else Vector(r.transcript)
      Vector(sidebar -> r.sidebar).collect { case (true, rect) if !rect.isEmpty => rect } ++ transcriptRects ++
        Vector(input -> r.input).collect { case (true, rect) if !rect.isEmpty => rect }

  /** [[changed]] across a layout change: regions other than `before` (a configure, a font or a sidebar-width change) are the whole [[grid]]. */
  def changed(prev: ChatWindowState, next: ChatWindowState, r: Regions, before: Regions): Vector[Rect] =
    if before != r then Vector(grid(r)) else changed(prev, next, r)
