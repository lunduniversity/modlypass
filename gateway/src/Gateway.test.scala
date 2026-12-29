class GatewayTest extends munit.FunSuite {
  import Gateway.*
  import java.net.{InetAddress, URI}

  test("defaults alone resolve to port 8099") {
    val s = resolve(defaults).toOption.get
    assertEquals(s.port, 8099)
    assertEquals(s.backend.toString, "http://127.0.0.1:11500")
  }

  test("command line beats config file beats defaults") {
    val file = Map("PORT" -> "9000", "BACKEND" -> "http://127.0.0.1:12000")
    val cli = Map("PORT" -> "9001")
    val s = resolve(defaults, file, cli).toOption.get
    assertEquals(s.port, 9001)
    assertEquals(s.backend.toString, "http://127.0.0.1:12000")
  }

  test("bad port and bad backend are refused") {
    assert(resolve(defaults, Map("PORT" -> "80")).isLeft)
    assert(resolve(defaults, Map("PORT" -> "abc")).isLeft)
    assert(resolve(defaults, Map("BACKEND" -> "ftp://x")).isLeft)
    assert(resolve(defaults, Map("BACKEND" -> "not a url")).isLeft)
  }

  test("parseArgs collects flags and the config path") {
    val p = parseArgs(Seq("--port", "9002", "--backend", "http://h:1", "--config", "/tmp/x.conf")).toOption.get
    assertEquals(p.overrides, Map("PORT" -> "9002", "BACKEND" -> "http://h:1"))
    assertEquals(p.configFile, Some("/tmp/x.conf"))
    assert(parseArgs(Seq("--port")).isLeft)
    assert(parseArgs(Seq("--what", "1")).isLeft)
  }

  test("relay paths map to the backend, others do not") {
    val b = URI.create("http://127.0.0.1:11500")
    assertEquals(backendUri(b, "/modlypass/v1/chat/completions", None).map(_.toString),
      Some("http://127.0.0.1:11500/v1/chat/completions"))
    assertEquals(backendUri(b, "/modlypass/v1/models", Some("a=1")).map(_.toString),
      Some("http://127.0.0.1:11500/v1/models?a=1"))
    assertEquals(backendUri(b, "/modlypass/health", None), None)
    assertEquals(backendUri(b, "/v1/models", None), None)
    assertEquals(backendUri(b, "/modlypass/v1/../api/pull", None), None)
  }

  test("loopback check accepts IPv4 and IPv6 loopback only") {
    assert(isLoopback(InetAddress.getByName("127.0.0.1")))
    assert(isLoopback(InetAddress.getByName("::1")))
    assert(!isLoopback(InetAddress.getByName("192.0.2.10")))
  }

  test("unquote strips matching shell quotes only") {
    assertEquals(unquote("\"my-account-1\""), "my-account-1")
    assertEquals(unquote("'x'"), "x")
    assertEquals(unquote(" 8099 "), "8099")
    assertEquals(unquote("\"half"), "\"half")
    assertEquals(unquote("\""), "\"")
  }

  test("BIND: loopback by default, 0.0.0.0 allowed, anything else refused") {
    assertEquals(resolve(defaults).toOption.get.bind, "127.0.0.1")
    assertEquals(resolve(defaults, Map("BIND" -> "0.0.0.0")).toOption.get.bind, "0.0.0.0")
    assert(resolve(defaults, Map("BIND" -> "10.0.0.5")).left.exists(_.contains("BIND")))
    assertEquals(parseArgs(Seq("--bind", "0.0.0.0")).toOption.get.overrides, Map("BIND" -> "0.0.0.0"))
  }

  test("worker settings: safe defaults, validated values") {
    val d = resolve(defaults).toOption.get
    assertEquals((d.workerNets, d.trustedProxy, d.plainWorkers), (Nil, None, false))
    assert(d.keysFile.toString.endsWith("/.config/modlypass/keys"))
    val s = resolve(defaults, Map("WORKER_NETS" -> "192.0.2.0/24", "TRUSTED_PROXY" -> "10.0.0.5",
      "PLAIN_WORKERS" -> "true", "KEYS" -> "/tmp/k")).toOption.get
    assertEquals(s.workerNets.size, 1)
    assertEquals(s.trustedProxy, Some("10.0.0.5"))
    assert(s.plainWorkers)
    assertEquals(s.keysFile.toString, "/tmp/k")
    assert(resolve(defaults, Map("WORKER_NETS" -> "everyone")).left.exists(_.startsWith("WORKER_NETS")))
    assert(resolve(defaults, Map("TRUSTED_PROXY" -> "proxy.example")).isLeft)
    assert(resolve(defaults, Map("PLAIN_WORKERS" -> "yes")).isLeft)
    assert(resolve(defaults, Map("KEYS" -> "keys")).isLeft)
  }

  test("LOG: defaults to the state directory, can be overridden, must be absolute") {
    assert(resolve(defaults).toOption.get.logFile.toString.endsWith("/modlypass/gateway.log"))
    assertEquals(resolve(defaults, Map("LOG" -> "/tmp/g.log")).toOption.get.logFile.toString, "/tmp/g.log")
    assert(resolve(defaults, Map("LOG" -> "g.log")).isLeft)
    assertEquals(parseArgs(Seq("--log", "/tmp/x.log")).toOption.get.overrides, Map("LOG" -> "/tmp/x.log"))
  }

  test("log line has every field, with - for unknown values") {
    val e = Entry(java.time.Instant.parse("2026-11-28T16:00:00Z"), "POST", "/modlypass/v1/chat/completions",
      200, 641, 1801, 19564, "127.0.0.1", Some("qwen3-coder:30b"), Some(true), Some((promptTokens = 8500, completionTokens = 120)))
    assertEquals(logLine(e),
      "2026-11-28T16:00:00Z POST /modlypass/v1/chat/completions status=200 ttfb=641ms total=1801ms wait=- bytes=19564 end=- " +
        "model=qwen3-coder:30b stream=true prompt_tokens=8500 completion_tokens=120 from=127.0.0.1 user=-")
    val bare = logLine(e.copy(model = None, stream = None, usage = None))
    assert(bare.contains("model=- stream=- prompt_tokens=- completion_tokens=-"), bare)
    assert(logLine(e.copy(waitMs = Some(250))).contains(" total=1801ms wait=250ms "))
    assert(logLine(e.copy(user = Some("student01"))).endsWith("user=student01"))
  }

  test("client-supplied text cannot forge log lines or bloat the log") {
    val evil = "m\n2026-01-01 POST /fake status=200 " + "x" * 500
    val line = logLine(Entry(java.time.Instant.EPOCH, "POST", "/p", 200, 0, 0, 0, "::1", model = Some(evil)))
    assert(!line.contains("\n"))
    assert(safeToken(evil).length <= 80)
    assertEquals(safeToken("\n\t "), "-")
    assertEquals(safeToken("0:0:0:0:0:0:0:1"), "0:0:0:0:0:0:0:1")
  }

  test("requestFacts reads only model and stream, and survives garbage") {
    val body = """{"model":"qwen3-coder:30b","stream":true,"messages":[{"role":"user","content":"secret"}]}"""
    assertEquals(requestFacts(body.getBytes("UTF-8")), (model = Some("qwen3-coder:30b"), stream = Some(true)))
    assertEquals(requestFacts("""{"messages":[]}""".getBytes("UTF-8")), (model = None, stream = None))
    assertEquals(requestFacts("not json".getBytes("UTF-8")), (model = None, stream = None))
    assertEquals(requestFacts(Array.emptyByteArray), (model = None, stream = None))
  }

  test("usageFromTail finds token counts in a JSON reply and in the last SSE chunk") {
    val json = """{"choices":[{"message":{"content":"hi"}}],"usage":{"prompt_tokens":12,"completion_tokens":3,"total_tokens":15}}"""
    assertEquals(usageFromTail(json), Some((promptTokens = 12, completionTokens = 3)))
    val sse = "data: {\"choices\":[{\"delta\":{\"content\":\"x\"}}]}\n\n" +
      "data: {\"choices\":[],\"usage\":{\"prompt_tokens\": 8500, \"completion_tokens\": 120}}\n\ndata: [DONE]\n\n"
    assertEquals(usageFromTail(sse), Some((promptTokens = 8500, completionTokens = 120)))
    assertEquals(usageFromTail("data: {\"choices\":[]}\n\ndata: [DONE]\n\n"), None)
    assertEquals(cachedFromTail(json), None)
    assertEquals(cachedFromTail("""{"usage":{"prompt_tokens":12,"completion_tokens":3,"prompt_tokens_details":{"cached_tokens":8}}}"""), Some(8))
    assertEquals(piecesIn("data: {\"choices\":[]}\n\ndata: [DONE]\n\n"), 2)
  }

  test("info page links the repository and health, and names no hosts") {
    assert(infoPageHtml.contains(RepoUrl))
    assert(infoPageHtml.contains("/modlypass/health"))
    assert(!infoPageHtml.contains("127.0.0.1") && !infoPageHtml.contains("localhost"))
  }

  test("health JSON reports ok or the reason, with escaping") {
    assert(healthJson(Right(()), 5).contains(""""status":"ok""""))
    val bad = healthJson(Left("say \"hi\"\n"), 5)
    assert(bad.contains(""""status":"degraded""""))
    assert(bad.contains("""say \"hi\"\n"""))
  }

  test("THINKING: the client decides unless it is set to off") {
    assertEquals(resolve(defaults).map(_.thinking), Right(Thinking.Mode.Client))
    assertEquals(resolve(defaults, Map("THINKING" -> "off")).map(_.thinking), Right(Thinking.Mode.Off))
    assert(resolve(defaults, Map("THINKING" -> "maybe")).left.exists(_.contains("THINKING")))
  }

  test("MAX_PER_KEY and MAX_SLOTS: defaults, own values, and mistakes") {
    assertEquals(resolve(defaults).map(s => (s.maxPerKey, s.maxSlots)), Right((2, Routing.MaxSlots)))
    assertEquals(resolve(defaults, Map("MAX_PER_KEY" -> "3", "MAX_SLOTS" -> " 4 ")).map(s => (s.maxPerKey, s.maxSlots)), Right((3, 4)))
    assertEquals(resolve(defaults, Map("MAX_WAITING_PER_KEY" -> "3")).map(_.maxWaitingPerKey), Right(3))
    for bad <- List("0", "65", "x", "") do
      assert(resolve(defaults, Map("MAX_PER_KEY" -> bad)).left.exists(_.contains("MAX_PER_KEY")), bad)
  }
}
