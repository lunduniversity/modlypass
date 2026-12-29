import Thinking.*

class ThinkingTest extends munit.FunSuite {
  // As OpenCode sent it 2026-12-26, when vLLM answered: conflict thinking settings: enable_thinking=False reasoning_effort='low'
  val conflict = ujson.read("""{"model":"m:1","reasoning_effort":"low","chat_template_kwargs":{"enable_thinking":false,"x":1},"messages":[]}""")
  val wantsToThink = ujson.read("""{"model":"m:1","reasoning_effort":"high","chat_template_kwargs":{"enable_thinking":true}}""")
  val effortOnly = ujson.read("""{"model":"m:1","reasoning_effort":"low"}""")

  test("client: only the contradiction is removed") {
    assertEquals(settle(conflict, Mode.Client),
      ujson.read("""{"model":"m:1","chat_template_kwargs":{"enable_thinking":false,"x":1},"messages":[]}"""))
    assertEquals(settle(wantsToThink, Mode.Client), wantsToThink)
    assertEquals(settle(effortOnly, Mode.Client), effortOnly)
  }

  test("off: for everybody, and the rest of the request is kept") {
    for r <- List(conflict, wantsToThink, effortOnly, ujson.read("""{"model":"m:1","chat_template_kwargs":null}""")) do
      val s = settle(r, Mode.Off)
      assertEquals(s("chat_template_kwargs")("enable_thinking"), ujson.False: ujson.Value)
      assert(!s.obj.contains("reasoning_effort"))
      assertEquals(s("model").str, "m:1")
    assertEquals(settle(conflict, Mode.Off)("chat_template_kwargs")("x").num, 1.0)
  }

  test("only chat requests are changed, and the bytes are the same when nothing is") {
    val chat = "/modlypass/v1/chat/completions"
    val bytes = conflict.render().getBytes
    assert(settleBytes(chat, bytes, Mode.Off) ne bytes)
    assert(settleBytes("/modlypass/v1/models", bytes, Mode.Off) eq bytes)
    val same = """{ "model": "m:1" }""".getBytes
    assert(settleBytes(chat, same, Mode.Client) eq same)
    for odd <- List("", "not json", "[1]") do
      val b = odd.getBytes
      assert(settleBytes(chat, b, Mode.Off) eq b, odd)
  }

  test("the setting") {
    assertEquals(parse(" Off "), Right(Mode.Off))
    assertEquals(parse("client"), Right(Mode.Client))
    assert(parse("on").left.exists(_.contains("THINKING must be client or off")))
  }
}
