package loadtest

class LoadtestTest extends munit.FunSuite {
  test("the container has every protection, and the key is nowhere in it") {
    val c = Sandbox.runCommand("x", os.root / "d", os.root / "oc").mkString(" ")
    for p <- List("--network none", "--read-only", "--cap-drop ALL", "--security-opt no-new-privileges", "--memory 3g",
      "--pids-limit 512", "--userns=keep-id", "/oc:/opt/opencode:ro", "/d/in:/in:ro") do assert(c.contains(p), p)
    assertEquals(ujson.read(Sandbox.config("http://b", "m", 9))("provider")("modlypass")("options")("apiKey").str, "none")
  }
  test("percentiles and token counts") {
    assertEquals(Stats.percentile((1 to 20).map(_.toDouble), 95), Some(19.0))
    assertEquals(Stats.percentile(Nil, 50), None)
    assertEquals(Stats.usage("""data: {"usage":{"prompt_tokens":5,"completion_tokens":7}}"""), (prompt = 5, completion = 7))
  }
  test("records survive writing and reading; cut requests are not failures") {
    val r = Record("n2", "s01", 1000, 200, 500, 2500, 9000, 101, "done")
    assertEquals(Record.parse(r.tsv), Some(r))
    assertEquals(Record.parse(Record.Header), None)
    assertEquals(r.tokensPerSecond, Some(50.0))
    val row = Stats.report(List(r, r.copy(end = "cut"), r.copy(status = 503))).linesIterator.toList.last
    assert(row.startsWith("| n2 | 3 | 1 | 1 | 0.5 |"), row)
  }
  test("the proxy: key added, thinking off, times recorded, wrong token refused") {
    val fake = FakeModel()
    val got = java.util.concurrent.LinkedBlockingQueue[Record]()
    val p = Proxy(fake.url, Some("k"), thinking = false, got.add(_))
    val http = java.net.http.HttpClient.newHttpClient()
    def post(url: String) = http.send(java.net.http.HttpRequest.newBuilder(java.net.URI.create(url)).POST(
      java.net.http.HttpRequest.BodyPublishers.ofString("""{"stream":true,"messages":[{"role":"user","content":"hi"}]}""")).build(),
      java.net.http.HttpResponse.BodyHandlers.ofString())
    try
      assert(post(p.baseUrl("s1") + "/chat/completions").body().contains("[DONE]"))
      val r = got.poll(5, java.util.concurrent.TimeUnit.SECONDS)
      assert(r.ok && r.firstMs >= 150 && r.totalMs > r.firstMs + 500, r)
      assertEquals(post(s"http://127.0.0.1:${p.port}/wrong/s1/v1/chat/completions").statusCode(), 404)
      val sent = ujson.read(Proxy.prepare("""{"stream":true}""".getBytes, thinking = false))
      assertEquals(sent("chat_template_kwargs")("enable_thinking").bool, false)
      def effort(thinking: Boolean) =
        ujson.read(Proxy.prepare("""{"reasoning_effort":"low"}""".getBytes, thinking)).obj.contains("reasoning_effort")
      assertEquals((effort(false), effort(true)), (false, true), "dropped only when thinking is off")
      assertEquals(sent("stream_options")("include_usage").bool, true)
    finally { p.stop(); fake.stop() }
  }
}
