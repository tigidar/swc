package core.config

import munit.FunSuite

import core.state.{DecorationPref, WindowRule}

/** The `windowRules` key of `/etc/swc/config.json`. */
class WindowRulesConfigSpec extends FunSuite:

  test("absent key: empty list, no warning"):
    assertEquals(WindowRulesConfig.parse("""{"terminal":"foot"}"""), (Nil, Nil))

  test("null key: empty list, no warning"):
    assertEquals(WindowRulesConfig.parse("""{"windowRules":null}"""), (Nil, Nil))

  test("one full rule: all five fields"):
    assertEquals(
      WindowRulesConfig.parse(
        """{"windowRules":[{"appIdPattern":"^agentica$","output":"HDMI-A-1","workspace":2,"floating":true,"follow":true}]}"""),
      (List(WindowRule("^agentica$", Some("HDMI-A-1"), Some(2), Some(true), Some(true))), Nil))

  test("a minimal rule: only appIdPattern, the rest default None"):
    assertEquals(
      WindowRulesConfig.parse("""{"windowRules":[{"appIdPattern":"bro"}]}"""),
      (List(WindowRule("bro")), Nil))

  test("multiple rules keep file order"):
    val (rules, warnings) = WindowRulesConfig.parse(
      """{"windowRules":[{"appIdPattern":"a"},{"appIdPattern":"b","workspace":3}]}""")
    assertEquals(warnings, Nil)
    assertEquals(rules.map(_.appIdPattern), List("a", "b"))

  test("missing appIdPattern: entry skipped, one warning, rest survives"):
    assertEquals(
      WindowRulesConfig.parse("""{"windowRules":[{"workspace":2},{"appIdPattern":"ok"}]}"""),
      (List(WindowRule("ok")), List("config: windowRules[0]: missing appIdPattern; entry skipped")))

  test("appIdPattern not a string: entry skipped, one warning, rest survives"):
    assertEquals(
      WindowRulesConfig.parse("""{"windowRules":[{"appIdPattern":1},{"appIdPattern":"ok"}]}"""),
      (List(WindowRule("ok")), List("config: windowRules[0]: appIdPattern 1 is not a string; entry skipped")))

  test("invalid regex: entry skipped, one warning, rest survives"):
    assertEquals(
      WindowRulesConfig.parse("""{"windowRules":[{"appIdPattern":"("},{"appIdPattern":"ok"}]}"""),
      (List(WindowRule("ok")), List("config: windowRules[0]: appIdPattern \"(\" is not a valid regex; entry skipped")))

  test("non-integer workspace: entry skipped, one warning, rest survives"):
    assertEquals(
      WindowRulesConfig.parse("""{"windowRules":[{"appIdPattern":"a","workspace":"two"},{"appIdPattern":"ok"}]}"""),
      (List(WindowRule("ok")), List("config: windowRules[0]: workspace \"two\" is not an integer; entry skipped")))

  test("non-integer (fractional) workspace: entry skipped, one warning"):
    val (rules, warnings) = WindowRulesConfig.parse("""{"windowRules":[{"appIdPattern":"a","workspace":2.5}]}""")
    assertEquals(rules, Nil)
    assertEquals(warnings.size, 1)
    assert(warnings.head.contains("workspace"), warnings)

  // WindowHandler.placeWindow builds a WorkspaceId from it; 1-9 only.
  test("workspace outside 1-9: entry skipped, one warning, rest survives"):
    for n <- List(0, 10, -1, 2147483647) do
      assertEquals(
        WindowRulesConfig.parse(s"""{"windowRules":[{"appIdPattern":"^foot$$","workspace":$n},{"appIdPattern":"ok"}]}"""),
        (List(WindowRule("ok")), List(s"config: windowRules[0]: workspace $n is outside 1-9; entry skipped")))

  test("workspace 1 and 9 are accepted"):
    assertEquals(
      WindowRulesConfig.parse("""{"windowRules":[{"appIdPattern":"a","workspace":1},{"appIdPattern":"b","workspace":9}]}"""),
      (List(WindowRule("a", workspace = Some(1)), WindowRule("b", workspace = Some(9))), Nil))

  test("workspace outside 1-9 fails a reload (ConfigReload.parse is Left)"):
    val r = core.output.ConfigReload.parse(Right("""{"windowRules":[{"appIdPattern":"^foot$","workspace":10}]}"""))
    assert(r.isLeft, r)

  test("output not a string: that field dropped, entry survives"):
    assertEquals(
      WindowRulesConfig.parse("""{"windowRules":[{"appIdPattern":"a","output":3}]}"""),
      (List(WindowRule("a")), List("config: windowRules[0]: output 3 is not a string; ignored")))

  test("floating not a boolean: that field dropped, entry survives"):
    assertEquals(
      WindowRulesConfig.parse("""{"windowRules":[{"appIdPattern":"a","floating":"yes"}]}"""),
      (List(WindowRule("a")), List("config: windowRules[0]: floating \"yes\" is not a boolean; ignored")))

  test("follow not a boolean: that field dropped, entry survives"):
    assertEquals(
      WindowRulesConfig.parse("""{"windowRules":[{"appIdPattern":"a","follow":"yes"}]}"""),
      (List(WindowRule("a")), List("config: windowRules[0]: follow \"yes\" is not a boolean; ignored")))

  test("non-object entry: skipped, one warning, rest survives"):
    assertEquals(
      WindowRulesConfig.parse("""{"windowRules":[3,{"appIdPattern":"ok"}]}"""),
      (List(WindowRule("ok")), List("config: windowRules[0]: entry 3 is not an object; ignored")))

  test("windowRules not an array: empty list, one warning"):
    assertEquals(
      WindowRulesConfig.parse("""{"windowRules":{}}"""),
      (Nil, List("config: windowRules an object is not an array; ignored")))

  test("invalid JSON: empty list, one warning"):
    val (rules, warnings) = WindowRulesConfig.parse("not json")
    assertEquals(rules, Nil)
    assertEquals(warnings.size, 1)
    assert(warnings.head.startsWith("config: invalid JSON"), warnings)

  test("top level not an object: empty list, one warning"):
    assertEquals(WindowRulesConfig.parse("[]"), (Nil, List("config: top level is not an object; ignored")))

  // ── the anchored-regex case (design §Proposed Approach 3) ────────────

  test("an anchored pattern does not match a longer app id"):
    val rule = WindowRule("^agentica$", workspace = Some(2), follow = Some(true))
    assert(rule.matches("agentica"))
    assert(!rule.matches("agentica-foo"))

  // ── decorations ──────────────────────────────────────────────────────

  test("decorations: server and client parse, absent and null give None"):
    assertEquals(
      WindowRulesConfig.parse(
        """{"windowRules":[{"appIdPattern":"a","decorations":"server"},{"appIdPattern":"b","decorations":"client"},""" +
          """{"appIdPattern":"c"},{"appIdPattern":"d","decorations":null}]}"""),
      (List(
        WindowRule("a", decorations = Some(DecorationPref.Server)),
        WindowRule("b", decorations = Some(DecorationPref.Client)),
        WindowRule("c"),
        WindowRule("d")), Nil))

  test("decorations: another string or type warns once, field None, the rule survives"):
    assertEquals(
      WindowRulesConfig.parse("""{"windowRules":[{"appIdPattern":"a","workspace":2,"decorations":"none"}]}"""),
      (List(WindowRule("a", workspace = Some(2))),
        List("config: windowRules[0]: decorations \"none\" is not server|client; ignored")))
    val (rules, warnings) = WindowRulesConfig.parse("""{"windowRules":[{"appIdPattern":"a","decorations":true}]}""")
    assertEquals(rules, List(WindowRule("a")))
    assertEquals(warnings, List("config: windowRules[0]: decorations true is not server|client; ignored"))
    assertEquals(WindowRulesConfig.parse("""{"windowRules":[{"appIdPattern":"a","decorations":"Client"}]}""")._2.size, 1)
