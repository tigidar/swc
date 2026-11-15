package core.config

import munit.FunSuite

import core.output.ConfigReload

/** `cursor.theme` / `cursor.size` of `/etc/swc/config.json` < `overrides.json`. */
class CursorConfigSpec extends FunSuite:

  test("no keys: wlroots' default (default, 24), no warnings"):
    assertEquals(CursorConfig.parse("""{"terminal":"foot"}"""), (CursorConfig.default, Nil))
    assertEquals(CursorConfig.default, CursorConfig("default", 24))
    assertEquals(CursorConfig.parse("""{"cursor":null}"""), (CursorConfig.default, Nil))
    assertEquals(CursorConfig.parse("""{"cursor":{"theme":null,"size":null}}"""), (CursorConfig.default, Nil))

  test("the generator's section, as desktop-config.nix writes it"):
    assertEquals(CursorConfig.parse("""{"cursor":{"size":24,"theme":"Adwaita"}}"""),
      (CursorConfig("Adwaita", 24), Nil))

  test("size is clamped to 8..256 with one warning"):
    assertEquals(CursorConfig.parse("""{"cursor":{"size":2}}"""),
      (CursorConfig("default", 8), List("config: cursor.size 2 is below 8; clamped to 8")))
    assertEquals(CursorConfig.parse("""{"cursor":{"size":99999999999999999999}}""")._1.size, 256)
    assertEquals(CursorConfig.parse("""{"cursor":{"size":257}}""")._2,
      List("config: cursor.size 257 is above 256; clamped to 256"))

  test("wrong types warn and keep the default"):
    val (c, w) = CursorConfig.parse("""{"cursor":{"theme":7,"size":"big"}}""")
    assertEquals(c, CursorConfig.default)
    assertEquals(w, List(
      "config: cursor.theme 7 is not a string; ignored",
      "config: cursor.size \"big\" is not a whole number; ignored"))
    assertEquals(CursorConfig.parse("""{"cursor":{"size":24.5}}""")._2,
      List("config: cursor.size 24.5 is not a whole number; ignored"))
    assertEquals(CursorConfig.parse("""{"cursor":"Adwaita"}""")._2,
      List("config: cursor \"Adwaita\" is not an object; ignored"))

  test("a blank, control-character or over-long theme warns and keeps the default"):
    for bad <- List("", "   ", "Adw\u0000aita", "Adw\naita", "x" * 257) do
      val (c, w) = CursorConfig.parse(s"""{"cursor":{"theme":${quote(bad)}}}""")
      assertEquals(c.theme, "default", bad)
      assertEquals(w.size, 1, bad)
    assertEquals(CursorConfig.parse(s"""{"cursor":{"theme":"${"é" * 128}"}}""")._1.theme, "é" * 128)
    assertEquals(CursorConfig.themeProblem("é" * 129), Some("is 258 bytes, longer than 256"))

  test("never throws: invalid JSON and a non-object top level"):
    for bad <- List("", "{", "[1]", "null", "\"x\"", "{" * 100 + "}" * 100) do
      val (c, w) = CursorConfig.parse(bad)
      assertEquals(c, CursorConfig.default, bad)
      assertEquals(w.size, 1, bad)

  test("env: XCURSOR_THEME / XCURSOR_SIZE, validated like the file"):
    assertEquals(CursorConfig.fromEnv(Some("Adwaita"), Some("32")), (CursorConfig.Keys(Some("Adwaita"), Some(32)), Nil))
    assertEquals(CursorConfig.fromEnv(None, None), (CursorConfig.Keys(), Nil))
    assertEquals(CursorConfig.fromEnv(Some(""), Some("")), (CursorConfig.Keys(), Nil))
    assertEquals(CursorConfig.fromEnv(None, Some("x")),
      (CursorConfig.Keys(), List("cursor: XCURSOR_SIZE 'x' is not a whole number; ignored")))
    assertEquals(CursorConfig.fromEnv(None, Some("1000"))._1.size, Some(256))

  test("precedence env < system < overrides, the source named per key"):
    val env = CursorConfig.Keys(Some("EnvTheme"), Some(30))
    val none = CursorConfig.Keys()
    assertEquals(CursorConfig.resolve(none, none, none, "/etc/swc/config.json", "/o.json"),
      (CursorConfig.default, "default"))
    assertEquals(CursorConfig.resolve(env, none, none, "/etc/swc/config.json", "/o.json"),
      (CursorConfig("EnvTheme", 30), "env"))
    val system = CursorConfig.Keys(Some("Adwaita"), Some(48))
    assertEquals(CursorConfig.resolve(env, system, none, "/etc/swc/config.json", "/o.json"),
      (CursorConfig("Adwaita", 48), "/etc/swc/config.json"))
    // merged file = system < overrides; overrides set only the size
    val merged = CursorConfig.Keys(Some("Adwaita"), Some(32))
    assertEquals(CursorConfig.resolve(env, merged, CursorConfig.Keys(size = Some(32)), "/etc/swc/config.json", "/o.json"),
      (CursorConfig("Adwaita", 32), "theme: /etc/swc/config.json, size: /o.json"))
    assertEquals(CursorConfig.resolve(env, CursorConfig.Keys(size = Some(40)), none, "/s", "/o"),
      (CursorConfig("EnvTheme", 40), "theme: env, size: /s"))

  test("the boot, reload and not-loaded lines"):
    assertEquals(CursorConfig.bootLine(CursorConfig("Adwaita", 48), "/etc/swc/config.json"),
      "[compositor] cursor: theme Adwaita size 48 (/etc/swc/config.json)")
    assertEquals(CursorConfig.reloadLine(CursorConfig("Adwaita", 48), CursorConfig("Adwaita", 32)),
      "[compositor] reload-config: cursor theme Adwaita size 48 → theme Adwaita size 32")
    assertEquals(CursorConfig.notLoadedLine("nonexistent", CursorConfig("Adwaita", 32)),
      "[compositor] cursor: theme 'nonexistent' not loaded; keeping theme Adwaita size 32")

  test("search path: XCURSOR_PATH, else wlroots' list with ~ = HOME"):
    assertEquals(CursorConfig.searchPath(Some("/a:~/b::/c"), None, Some("/home/u")), List("/a", "/home/u/b", "/c"))
    val dflt = CursorConfig.searchPath(None, None, Some("/home/u"))
    assertEquals(dflt.take(3), List("/home/u/.local/share/icons", "/home/u/.icons", "/usr/share/icons"))
    assertEquals(CursorConfig.searchPath(None, Some("/xdg"), Some("/h")).head, "/xdg/icons")
    assertEquals(CursorConfig.searchPath(None, Some("rel"), Some("/h")).head, "/h/.local/share/icons")

  test("a theme is found by its cursors dir or index.theme; default always"):
    val fs = Set("/icons/Adwaita/cursors", "/other/Inherit/index.theme")
    assert(CursorConfig.themeFound("Adwaita", List("/x", "/icons"), fs))
    assert(CursorConfig.themeFound("Inherit", List("/other"), fs))
    assert(!CursorConfig.themeFound("nonexistent", List("/icons", "/other"), fs))
    assert(CursorConfig.themeFound("default", Nil, _ => false))

  test("ConfigReload: a cursor warning fails the reload"):
    assert(ConfigReload.parse(Right("""{"cursor":{"size":"x"}}""")).isLeft)
    assert(ConfigReload.parse(Right("""{"cursor":{"size":1000}}""")).isLeft)
    // a theme that will not load is not a parse warning
    assert(ConfigReload.parse(Right("""{"cursor":{"theme":"nonexistent","size":32}}""")).isRight)

  private def quote(s: String): String =
    "\"" + s.flatMap {
      case '"'  => "\\\""
      case '\\' => "\\\\"
      case c if c < ' ' => f"\\u${c.toInt}%04x"
      case c    => c.toString
    } + "\""
