package core.ipc

import munit.ScalaCheckSuite
import org.scalacheck.Gen
import org.scalacheck.Prop.*

import core.agent.{AgentLink, LinkEvent, SessionId}
import swc.ipc.{Chat, IpcCodec}

/** The agent pipe protocol's wire format. */
class AgentCodecSpec extends ScalaCheckSuite:

  private val events = List(
    ChatEvent.Text(1L, "he said \"hi\"\n"),
    ChatEvent.Tool(2L, "swc", "list()"),
    ChatEvent.Result(3L, "[]"),
    ChatEvent.Done(4L, 12L, 34L),
    ChatEvent.Error(5L, "boom")
  )

  test("every ChatEvent round-trips") {
    for e <- events do assertEquals(AgentCodec.parseEvent(AgentCodec.encodeEvent(e)), Right(e))
  }

  test("every AgentRequest round-trips") {
    for r <- List(AgentRequest.Query(1L, "hello"), AgentRequest.Cancel(1L)) do
      assertEquals(AgentCodec.parseRequest(AgentCodec.encodeRequest(r)), Right(r))
  }

  test("requests use the frozen wire names") {
    assertEquals(AgentCodec.encodeRequest(AgentRequest.Query(1L, "hi")), """{"type":"query","id":1,"text":"hi"}""")
    assertEquals(AgentCodec.encodeRequest(AgentRequest.Cancel(1L)), """{"type":"cancel","id":1}""")
  }

  test("events parse from the frozen wire format") {
    assertEquals(AgentCodec.parseEvent("""{"type":"text","id":1,"text":"a"}"""), Right(ChatEvent.Text(1L, "a")))
    assertEquals(AgentCodec.parseEvent("""{"type":"tool","id":1,"universe":"u","code":"c"}"""), Right(ChatEvent.Tool(1L, "u", "c")))
    assertEquals(AgentCodec.parseEvent("""{"type":"result","id":1,"text":"r"}"""), Right(ChatEvent.Result(1L, "r")))
    assertEquals(AgentCodec.parseEvent("""{"type":"done","id":1,"usage":{"prompt":3,"completion":4}}"""), Right(ChatEvent.Done(1L, 3L, 4L)))
    assertEquals(AgentCodec.parseEvent("""{"type":"error","id":1,"message":"m"}"""), Right(ChatEvent.Error(1L, "m")))
  }

  test("done nests usage on the wire") {
    assertEquals(AgentCodec.encodeEvent(ChatEvent.Done(1L, 3L, 4L)), """{"type":"done","id":1,"usage":{"prompt":3,"completion":4}}""")
  }

  test("an encoded event is one line") {
    assert(!AgentCodec.encodeEvent(ChatEvent.Text(1L, "a\nb")).contains('\n'))
  }

  test("garbage and unknown types are a Left") {
    assert(AgentCodec.parseEvent("not json").isLeft)
    assert(AgentCodec.parseEvent("""{"type":"nope","id":1}""").isLeft)
  }

  test("IPC chat command round-trips") {
    assertEquals(IpcCodec.parse("""{"cmd":"chat","text":"hello"}"""), Right(Chat("hello")))
    assertEquals(IpcCodec.encodeCommand(Chat("a \"b\"")), """{"cmd":"chat","text":"a \"b\""}""")
  }

  test("hello and the graph words on the wire (conversation-graph §5, ServeV2's InWire)") {
    assertEquals(AgentCodec.encodeRequest(AgentRequest.Hello(2)), """{"type":"hello","v":2}""")
    assertEquals(AgentCodec.encodeRequest(AgentRequest.Bookmark("b", List(1L, 65536L))), """{"type":"bookmark","name":"b","roots":[1,65536]}""")
    assertEquals(AgentCodec.encodeRequest(AgentRequest.Promote(3L, "b", "skill")), """{"type":"promote","id":3,"bookmark":"b","as":"skill"}""")
    for r <- List(AgentRequest.Hello(2), AgentRequest.Bookmark("b", List(1L)), AgentRequest.Promote(3L, "b", "fragment")) do
      assertEquals(AgentCodec.parseRequest(AgentCodec.encodeRequest(r)), Right(r))
  }

  test("the hello reply both ways, features optional, unknown fields skipped; another type is a Left") {
    val reply = HelloReply(2, List("graph", "bookmark"))
    assertEquals(AgentCodec.encodeHello(reply), """{"type":"hello","v":2,"features":["graph","bookmark"]}""")
    assertEquals(AgentCodec.parseHello(AgentCodec.encodeHello(reply)), Right(reply))
    assertEquals(AgentCodec.parseHello("""{"type":"hello","v":1}"""), Right(HelloReply(1, Nil)))
    assertEquals(AgentCodec.parseHello("""{"type":"hello","v":2,"features":[],"x":{"y":1}}"""), Right(HelloReply(2, Nil)))
    assert(AgentCodec.parseHello("""{"type":"graph","nodes":[]}""").isLeft)
    assert(AgentCodec.parseHello("not json").isLeft)
  }

  test("hello is no ChatEvent, the overlay's stream is unchanged") {
    assert(AgentCodec.parseEvent("""{"type":"hello","v":2,"features":["bookmark"]}""").isLeft)
  }

  test("the link decodes hello; another unknown type stays ignored") {
    assertEquals(core.agent.AgentLink.decode("""{"type":"hello","v":2,"features":["bookmark"]}"""),
      Right(core.agent.LinkEvent.Hello(2, List("bookmark"))))
    assert(core.agent.AgentLink.decode("""{"type":"prompt","cost":null}""").isLeft)
    assert(core.agent.AgentLink.decode("""{"type":"hello","v":"two"}""").isLeft)
  }

  // ── The harness's sessions wire ──

  private val genSession: Gen[Option[SessionId]] = Gen.option(Gen.asciiStr.map(SessionId(_)))
  private val genText = Gen.asciiStr
  private val genId = Gen.choose(-1L, Long.MaxValue)

  private val genEvent: Gen[ChatEvent] =
    for
      id <- genId
      a  <- genText
      b  <- genText
      s  <- genSession
      e  <- Gen.oneOf(ChatEvent.Text(id, a, s), ChatEvent.Tool(id, a, b, s), ChatEvent.Result(id, a, s),
              ChatEvent.Done(id, 1L, 2L, s), ChatEvent.Error(id, a, s))
    yield e

  private val genRequest: Gen[AgentRequest] =
    for
      id <- genId
      a  <- genText
      s  <- genSession
      o  <- Gen.option(Gen.alphaNumStr)
      r  <- Gen.oneOf(AgentRequest.Query(id, a, s), AgentRequest.Cancel(id, s), AgentRequest.Bookmark(a, List(id), s),
              AgentRequest.Promote(id, a, "skill", s), AgentRequest.Open(id, o, o), AgentRequest.Attach(id, SessionId(a)))
    yield r

  property("every event round-trips, with and without session") {
    forAll(genEvent)(e => assertEquals(AgentCodec.parseEvent(AgentCodec.encodeEvent(e)), Right(e)))
  }

  property("every request round-trips, with and without session") {
    forAll(genRequest)(r => assertEquals(AgentCodec.parseRequest(AgentCodec.encodeRequest(r)), Right(r)))
  }

  property("session is one trailing field on the line that has none") {
    forAll(Gen.alphaNumStr, genText) { (sid, text) =>
      val s = Some(SessionId(sid))
      val tail = s""","session":"$sid"}"""
      def tagged(without: String, withIt: String) = assertEquals(withIt, without.dropRight(1) + tail)
      tagged(AgentCodec.encodeRequest(AgentRequest.Query(1L, text)), AgentCodec.encodeRequest(AgentRequest.Query(1L, text, s)))
      tagged(AgentCodec.encodeRequest(AgentRequest.Cancel(1L)), AgentCodec.encodeRequest(AgentRequest.Cancel(1L, s)))
      tagged(AgentCodec.encodeEvent(ChatEvent.Text(1L, text)), AgentCodec.encodeEvent(ChatEvent.Text(1L, text, s)))
      tagged(AgentCodec.encodeEvent(ChatEvent.Done(1L, 3L, 4L)), AgentCodec.encodeEvent(ChatEvent.Done(1L, 3L, 4L, s)))
    }
  }

  test("open and attach use the harness's field names") {
    assertEquals(AgentCodec.encodeRequest(AgentRequest.Open(1L)), """{"type":"open","id":1}""")
    assertEquals(AgentCodec.encodeRequest(AgentRequest.Open(1L, Some("openai"), Some("t"))),
      """{"type":"open","id":1,"connector":"openai","title":"t"}""")
    assertEquals(AgentCodec.encodeRequest(AgentRequest.Attach(1L, SessionId("s-1"))), """{"type":"attach","id":1,"session":"s-1"}""")
  }

  test("the replies parse from the harness's lines: opened, attach's done, a refusal with a code") {
    val s1 = SessionId("s-1")
    val opened = OpenedReply(1L, s1)
    assertEquals(AgentCodec.encodeOpened(opened), """{"type":"opened","id":1,"session":"s-1"}""")
    assertEquals(AgentCodec.parseOpened(AgentCodec.encodeOpened(opened)), Right(opened))
    assert(AgentCodec.parseOpened("""{"type":"opened","id":1}""").isLeft)
    assert(AgentCodec.parseOpened("""{"type":"hello","id":1,"session":"s-1"}""").isLeft)
    assertEquals(AgentCodec.parseEvent("""{"type":"done","id":1,"usage":{"prompt":0,"completion":0},"session":"s-1"}"""),
      Right(ChatEvent.Done(1L, 0L, 0L, Some(s1))))
    assertEquals(AgentCodec.parseEvent("""{"type":"error","id":1,"code":"login-needed","message":"m","session":"s-1"}"""),
      Right(ChatEvent.Error(1L, "m", Some(s1), Some("login-needed"))))
  }

  test("the link decodes opened") {
    assertEquals(core.agent.AgentLink.decode("""{"type":"opened","id":-1,"session":"s-1"}"""),
      Right(LinkEvent.Opened(-1L, SessionId("s-1"))))
  }

  // ── Connectors, connect, the error code, graph ──

  private val harnessConnectors =
    """{"type":"connectors","id":3,"items":[{"id":"anthropic","mode":"claude-code","fp":null,"available":true,"usage":{"prompt":1,"completion":2}},""" +
      """{"id":"openai","mode":"api-key","fp":"ab12cd","available":false,"usage":{"prompt":0,"completion":0,"remaining":9},"secret":"sk-x"}]}"""

  test("connectors parses Serve.connectorsLine's bytes; a field past the five is not kept") {
    assertEquals(AgentCodec.parseEvent(harnessConnectors), Right(ChatEvent.Connectors(3L, List(
      ConnectorItem("anthropic", "claude-code", None, true, ConnectorUsage(1L, 2L)),
      ConnectorItem("openai", "api-key", Some("ab12cd"), false, ConnectorUsage(0L, 0L, Some(9L)))))))
    assert(!AgentCodec.encodeEvent(AgentCodec.parseEvent(harnessConnectors).toOption.get).contains("sk-x"))
  }

  // Serve.sessionsLine's bytes: SessionsW("sessions", id, items), SessionItemW(id, connector, title, state, usage).
  private val harnessSessions =
    """{"type":"sessions","id":-4,"items":[{"id":"s-1","connector":"openai","title":"c-1","state":"idle","usage":{"prompt":1,"completion":2}},""" +
      """{"id":"s-2","connector":"anthropic","title":"two","state":"busy","usage":{"prompt":0,"completion":0},"secret":"sk-x"}]}"""

  test("sessions parses Serve.sessionsLine's bytes; a field past the five is not kept") {
    assertEquals(AgentCodec.parseEvent(harnessSessions), Right(ChatEvent.Sessions(-4L, List(
      SessionItem("s-1", "openai", "c-1", "idle", ConnectorUsage(1L, 2L)),
      SessionItem("s-2", "anthropic", "two", "busy")))))
    assert(!AgentCodec.encodeEvent(AgentCodec.parseEvent(harnessSessions).toOption.get).contains("sk-x"))
  }

  test("sessions and a connector's open use the harness's wire names") {
    assertEquals(AgentCodec.encodeRequest(AgentRequest.Sessions(-4L)), """{"type":"sessions","id":-4}""")
    assertEquals(AgentCodec.encodeRequest(AgentRequest.Open(-5L, connector = Some("fake"))), """{"type":"open","id":-5,"connector":"fake"}""")
  }

  test("the requests use the design's wire names, the session last") {
    assertEquals(AgentCodec.encodeRequest(AgentRequest.Connectors(1L)), """{"type":"connectors","id":1}""")
    assertEquals(AgentCodec.encodeRequest(AgentRequest.Connect(1L, "openai")), """{"type":"connect","id":1,"connector":"openai"}""")
    assertEquals(AgentCodec.encodeRequest(AgentRequest.Connect(1L, "openai", Some(SessionId("s-1")))),
      """{"type":"connect","id":1,"connector":"openai","session":"s-1"}""")
    assertEquals(AgentCodec.encodeRequest(AgentRequest.Open(1L, conv = Some("c-1"))), """{"type":"open","id":1,"conv":"c-1"}""")
  }

  test("an error without a code has the pipe protocol's bytes; with one it round-trips") {
    assertEquals(AgentCodec.encodeEvent(ChatEvent.Error(1L, "m")), """{"type":"error","id":1,"message":"m"}""")
    val coded = ChatEvent.Error(1L, "m", None, Some("login-needed"))
    assertEquals(AgentCodec.parseEvent(AgentCodec.encodeEvent(coded)), Right(coded))
  }

  test("the link decodes ServeV2.GraphW's line, the fields it does not read skipped") {
    val line = """{"type":"graph","nodes":[{"id":1,"role":"User","parents":[{"id":0,"kind":"ReplyTo"}],"pruned":false,"lines":["hi"]}],""" +
      """"bookmarks":[{"name":"b","roots":[1],"hash":"h","created":1}],"conversations":[{"id":"c-1","title":"hi","updatedAt":5}],"session":"s-1"}"""
    assertEquals(core.agent.AgentLink.decode(line), Right(LinkEvent.Graph(GraphSnapshot(
      List(GraphNode(1L, "User", false, List("hi"))), List(GraphConversation("c-1", "hi")), Some(SessionId("s-1")),
      List(GraphBookmark("b", List(1L)))))))
    assert(AgentCodec.parseEvent(line).isLeft, "graph is no ChatEvent: the overlay's stream is unchanged")
  }

  test("hello asks for graph-delta; a delta graph decodes delta, base and seq, a plain one delta = false") {
    val hello = AgentRequest.Hello(2, List(AgentCodec.GraphDelta))
    assertEquals(AgentCodec.encodeRequest(hello), """{"type":"hello","v":2,"features":["graph-delta"]}""")
    assertEquals(AgentCodec.parseRequest(AgentCodec.encodeRequest(hello)), Right(hello))
    // The harness's line, its key order, with the fields the window does not read (`parents`, `pins`).
    val delta = """{"type":"graph","delta":true,"base":4,"seq":5,"nodes":[{"id":9,"role":"Assistant","parents":[{"id":8,"kind":"Reply"}],"pruned":true,"lines":["a"]}],"bookmarks":[{"name":"m","roots":[9],"hash":"h","created":0}],"pins":["intro"],"conversations":[],"conv":"c-1","session":"s-1"}"""
    assertEquals(AgentCodec.parseGraph(delta), Right(GraphSnapshot(List(GraphNode(9L, "Assistant", pruned = true, lines = List("a"))), Nil,
      Some(SessionId("s-1")), List(GraphBookmark("m", List(9L))), Some("c-1"), delta = true, base = Some(4L), seq = Some(5L))))
    assertEquals(AgentLink.decode(delta).map { case LinkEvent.Graph(g) => (g.delta, g.base, g.seq); case _ => (false, None, None) },
      Right((true, Some(4L), Some(5L))))
    val first = AgentCodec.parseGraph("""{"type":"graph","nodes":[],"conversations":[],"session":"s-1","seq":4}""")
    assertEquals(first.map(g => (g.delta, g.base, g.seq)), Right((false, None, Some(4L))))
    val plain = AgentCodec.parseGraph("""{"type":"graph","nodes":[],"conversations":[],"session":"s-1"}""")
    assertEquals(plain.map(g => (g.delta, g.base, g.seq)), Right((false, None, None)))
    assertEquals(AgentCodec.encodeGraph(plain.toOption.get), """{"type":"graph","session":"s-1"}""")
    val sent = GraphSnapshot(Nil, Nil, None, delta = true, base = Some(1L), seq = Some(2L))
    assertEquals(AgentCodec.parseGraph(AgentCodec.encodeGraph(sent)), Right(sent))
  }

  test("a graph's conv decodes when present, None when absent, and round-trips through encodeGraph") {
    def line(conv: String) = s"""{"type":"graph","nodes":[],"bookmarks":[],"conversations":[],"session":"s-1"$conv}"""
    assertEquals(AgentCodec.parseGraph(line(""","conv":"c-1"""")).map(_.conv), Right(Some("c-1")))
    assertEquals(AgentCodec.parseGraph(line("")).map(_.conv), Right(None))
    val named = GraphSnapshot(List(GraphNode(1L, "User", false, List("hi"))), List(GraphConversation("c-0", "t")),
      Some(SessionId("s-1")), List(GraphBookmark("b", List(1L))), Some("c-1"))
    assert(AgentCodec.encodeGraph(named).contains(""""conv":"c-1""""), AgentCodec.encodeGraph(named))
    assertEquals(AgentCodec.parseGraph(AgentCodec.encodeGraph(named)), Right(named))
    val bare = named.copy(conv = None)
    assert(!AgentCodec.encodeGraph(bare).contains("conv\":"), AgentCodec.encodeGraph(bare))
    assertEquals(AgentCodec.parseGraph(AgentCodec.encodeGraph(bare)), Right(bare))
  }

  test("a graph with two bookmarks decodes both, name and roots, hash and created skipped") {
    val line = """{"type":"graph","nodes":[],"bookmarks":[{"name":"bookmark-1","roots":[7003],"hash":"h","created":1},""" +
      """{"name":"bookmark-2","roots":[1,2],"hash":"g","created":2}],"conversations":[],"session":"s-1"}"""
    assertEquals(AgentCodec.parseGraph(line).map(_.bookmarks),
      Right(List(GraphBookmark("bookmark-1", List(7003L)), GraphBookmark("bookmark-2", List(1L, 2L)))))
  }

  test("an absent, null or malformed bookmarks field is empty, never a Malformed; the rest of the line still counts") {
    def tail(b: String) = s"""{"type":"graph","nodes":[{"id":1,"role":"User","lines":["hi"]}],$b"conversations":[{"id":"c","title":"t"}],"session":"s-1"}"""
    val fields = List("", "\"bookmarks\":null,", "\"bookmarks\":7,", "\"bookmarks\":{\"name\":\"x\"},",
      "\"bookmarks\":[{\"roots\":[1]}],", "\"bookmarks\":[{\"name\":\"x\",\"roots\":[\"a\"]}],",
      "\"bookmarks\":[{\"name\":\"ok\",\"roots\":[1]},5],")
    fields.foreach { b =>
      val line = tail(b)
      val decoded = core.agent.AgentLink.decode(line)
      assertEquals(decoded, Right(LinkEvent.Graph(GraphSnapshot(List(GraphNode(1L, "User", false, List("hi"))),
        List(GraphConversation("c", "t")), Some(SessionId("s-1")), Nil))), line)
    }
  }

  test("unmark has the harness's wire name, the session last") {
    assertEquals(AgentCodec.encodeRequest(AgentRequest.Unmark("bookmark-1")), """{"type":"unmark","name":"bookmark-1"}""")
    assertEquals(AgentCodec.encodeRequest(AgentRequest.Unmark("bookmark-1", Some(SessionId("s-1")))),
      """{"type":"unmark","name":"bookmark-1","session":"s-1"}""")
    assertEquals(AgentCodec.parseRequest("""{"type":"unmark","name":"b","session":"s-1"}"""),
      Right(AgentRequest.Unmark("b", Some(SessionId("s-1")))))
  }
