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

  // ---------- the simulated GPU: no waiting, time is an argument ----------

  private val quick = GpuSim.Config(perRequest = 50, total = 100, prefill = 1000, baseSeconds = 0, context = 1000, running = 4, output = 50)

  /** When each job finishes, in seconds, if the jobs (prompt, output) all arrive at time 0 in order. */
  private def finishTimes(c: GpuSim.Config, jobs: (Int, Int)*): Map[Long, Double] =
    val start = jobs.zipWithIndex.foldLeft(GpuSim.State()) { case (s, ((p, o), i)) => s.add(i + 1L, p, o, c) }
    val dt = 0.01
    Iterator.iterate((start, Map.empty[Long, Double], 0)) { case (s, done, n) =>
      val r = GpuSim.step(s, c, dt)
      (r.state, done ++ r.worked.filter(_.done).map(_.id -> (n + 1) * dt), n + 1)
    }.take(10000).find((s, _, _) => s == GpuSim.State()).get._2

  test("GpuSim: one reply is written at the rate per request, after its prompt is read") {
    assertEqualsDouble(finishTimes(quick, (0, 50))(1), 1.0, 0.03)
    assertEqualsDouble(finishTimes(quick, (500, 50))(1), 1.5, 0.03)
  }
  test("GpuSim: replies share the total rate") {
    assertEqualsDouble(finishTimes(quick, (0, 50), (0, 50))(2), 1.0, 0.03) // 2 x 50 = the total: no slower
    assertEqualsDouble(finishTimes(quick, List.fill(4)((0, 50))*)(4), 2.0, 0.03) // 4 share 100
  }
  test("GpuSim: a long prompt delays the prompts after it") {
    val t = finishTimes(quick, (900, 50), (100, 50))
    assertEqualsDouble(t(1), 1.9, 0.03)
    assertEqualsDouble(t(2), 2.0, 0.03)
  }
  test("GpuSim: requests beyond the running limit wait for a place, in order") {
    val t = finishTimes(quick.copy(running = 1), (0, 50), (0, 50), (0, 50))
    assertEqualsDouble(t(1), 1.0, 0.03)
    assertEqualsDouble(t(2), 2.0, 0.05)
    assertEqualsDouble(t(3), 3.0, 0.07)
  }
  test("GpuSim: the context limit counts the prompt and the reply asked for") {
    assertEquals(GpuSim.checkContext(900, Some(100), quick), Right(()))
    assert(GpuSim.checkContext(900, Some(101), quick).left.exists(_.contains("maximum context length is 1000")))
    assert(GpuSim.checkContext(1000, None, quick).isLeft)
  }

  // ---------- the fake server ----------

  private def send(url: String, body: Option[String] = None) =
    val b = java.net.http.HttpRequest.newBuilder(java.net.URI.create(url))
    body.foreach(x => b.POST(java.net.http.HttpRequest.BodyPublishers.ofString(x)))
    java.net.http.HttpClient.newHttpClient().send(b.build(), java.net.http.HttpResponse.BodyHandlers.ofString())

  test("the fake server: models, health, a whole reply, and 400 for too long a request") {
    val m = FakeModel(quick.copy(context = 200, perRequest = 500, total = 500), name = "m:1")
    try
      assertEquals(send(s"${m.url}/health").statusCode(), 200)
      assertEquals(ujson.read(send(s"${m.url}/v1/models").body())("data")(0)("id").str, "m:1")
      def ask(content: String, most: Int) = send(s"${m.url}/v1/chat/completions",
        Some(ujson.Obj("max_tokens" -> most, "messages" -> ujson.Arr(ujson.Obj("role" -> "user", "content" -> content))).render()))
      val short = ask("hi", 7)
      assertEquals(short.statusCode(), 200)
      assertEquals(ujson.read(short.body())("usage")("completion_tokens").num.toInt, 7)
      val long = ask("x" * 1000, 7)
      assertEquals(long.statusCode(), 400)
      assertEquals(ujson.read(long.body())("error")("type").str, "BadRequestError")
      def withEffort(isThinking: Boolean) = send(s"${m.url}/v1/chat/completions", Some(ujson.Obj("max_tokens" -> 1, "messages" -> ujson.Arr(),
        "reasoning_effort" -> "low", "chat_template_kwargs" -> ujson.Obj("enable_thinking" -> isThinking)).render()))
      assertEquals(withEffort(isThinking = true).statusCode(), 200)
      assertEquals(withEffort(isThinking = false).statusCode(), 400)
      assert(withEffort(isThinking = false).body().contains("conflict thinking settings"))
      assertEquals(m.load, (running = 0, waiting = 0))
    finally m.stop()
  }
  test("the fake server: a client that hangs up frees its place") {
    val m = FakeModel(quick.copy(running = 1, output = 100000, context = 200000))
    try
      val req = java.net.http.HttpRequest.newBuilder(java.net.URI.create(s"${m.url}/v1/chat/completions"))
        .POST(java.net.http.HttpRequest.BodyPublishers.ofString("""{"stream":true,"messages":[{"role":"user","content":"hi"}]}""")).build()
      val in = java.net.http.HttpClient.newHttpClient().send(req, java.net.http.HttpResponse.BodyHandlers.ofInputStream()).body()
      in.read()
      assertEquals(m.load.running, 1)
      in.close()
      val deadline = System.nanoTime() + 5_000_000_000L
      while m.load.running > 0 && System.nanoTime() < deadline do Thread.sleep(20)
      assertEquals(m.load.running, 0)
    finally m.stop()
  }
  test("share: each client's answers, refusals and part of the tokens") {
    val clients = List(Share.Client("a", "k", 3, 200), Share.Client("b", "k", 1, 200))
    val r = Record("share", "a", 0, 200, 1000, 2000, 10, 30, "done")
    val rows = Share.report(clients, List(r, r, r.copy(status = 503, end = "no-done"), r.copy(session = "b", firstMs = 4000))).linesIterator.toList
    assertEquals(rows(2), "| a | 3 | 2 | 1 | 1.0 | 1.0 | 60 | 67% |")
    assertEquals(rows(3), "| b | 1 | 1 | 0 | 4.0 | 4.0 | 30 | 33% |")
  }
  test("fake-model settings: defaults, own values, and mistakes") {
    assertEquals(FakeModel.settings(Map.empty).map(_.config), Right(GpuSim.Config()))
    assertEquals(FakeModel.settings(Map("running" -> "2", "base-ms" -> "50")).map(s => (s.config.running, s.config.baseSeconds)), Right((2, 0.05)))
    for bad <- List("running" -> "0", "total" -> "x", "output" -> "1.5", "port" -> "70000", "contxt" -> "9") do
      assert(FakeModel.settings(Map(bad)).isLeft, bad)
  }
}
