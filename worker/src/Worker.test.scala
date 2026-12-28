class WorkerTest extends munit.FunSuite {
  import Worker.*

  test("no arguments give the defaults") {
    val s = parseArgs(Nil).toOption.get
    assertEquals(s.bind, "127.0.0.1")
    assertEquals(s.port, 11500)
    assertEquals(s.model, "qwen3-coder:30b")
    assertEquals(s.contextLength, 65536)
  }

  test("flags override the defaults") {
    val s = parseArgs(Seq("--bind", "0.0.0.0", "--port", "12345", "--model", "m:1", "--ctx", "8192")).toOption.get
    assertEquals((s.bind, s.port, s.model, s.contextLength), ("0.0.0.0", 12345, "m:1", 8192))
  }

  test("bad values are refused with a reason") {
    assert(parseArgs(Seq("--bind", "10.0.0.1")).left.exists(_.contains("--bind")))
    assert(parseArgs(Seq("--port", "80")).left.exists(_.contains("--port")))
    assert(parseArgs(Seq("--port", "x")).left.exists(_.contains("--port")))
    assert(parseArgs(Seq("--ctx", "100")).left.exists(_.contains("--ctx")))
    assert(parseArgs(Seq("--port")).left.exists(_.contains("missing value")))
    assert(parseArgs(Seq("--nope", "1")).left.exists(_.contains("unknown option")))
    assert(parseArgs(Seq("--help")).left.exists(_.startsWith("usage")))
  }

  test("runtime files default to the state directory, outside any git clone") {
    val s = Settings()
    assert(s.logFile.toString.endsWith("/modlypass/ollama.log"))
    assert(s.logFile.startsWith(stateDir) && s.infoFile.startsWith(stateDir))
    assert(!s.logFile.startsWith(os.home / "modlypass"))
  }

  test("ollama environment carries bind address, port and context length") {
    val env = ollamaEnv(Settings(bind = "0.0.0.0", port = 12000, contextLength = 4096))
    assertEquals(env("OLLAMA_HOST"), "0.0.0.0:12000")
    assertEquals(env("OLLAMA_CONTEXT_LENGTH"), "4096")
    assert(env.contains("OLLAMA_MODELS"))
  }

  test("model names without a tag mean latest") {
    assert(sameModel("llama3", "llama3:latest"))
    assert(sameModel("qwen3-coder:30b", "qwen3-coder:30b"))
    assert(!sameModel("qwen3-coder:30b", "qwen3-coder:latest"))
  }

  val tags = """{"models":[{"name":"qwen3-coder:30b","model":"qwen3-coder:30b","size":19000000000}]}"""

  test("hasModel finds a pulled model and reports a missing one") {
    assertEquals(hasModel(tags, "qwen3-coder:30b"), Right(true))
    assertEquals(hasModel(tags, "llama3"), Right(false))
    assert(hasModel("not json", "x").isLeft)
  }

  test("gpuShare: fully on GPU, partly on GPU, not loaded, garbage") {
    val full = """{"models":[{"name":"qwen3-coder:30b","size":100,"size_vram":100}]}"""
    val part = """{"models":[{"name":"qwen3-coder:30b","size":100,"size_vram":25}]}"""
    assertEquals(gpuShare(full, "qwen3-coder:30b"), Right(1.0))
    assertEquals(gpuShare(part, "qwen3-coder:30b"), Right(0.25))
    assert(gpuShare("""{"models":[]}""", "qwen3-coder:30b").left.exists(_.contains("not loaded")))
    assert(gpuShare("{", "qwen3-coder:30b").isLeft)
  }

  test("tunnel command: jump to the node when bound to localhost, else via the login node") {
    val local = tunnelCommand("u", "node01", Settings(bind = "127.0.0.1", port = 11500, loginHost = "login.example"))
    assertEquals(local, "ssh -N -L 11500:localhost:11500 -J u@login.example u@node01")
    val open = tunnelCommand("u", "node01", Settings(bind = "0.0.0.0", port = 11500, loginHost = "login.example"))
    assertEquals(open, "ssh -N -L 11500:node01:11500 u@login.example")
  }

  test("--warm-up-tokens: default 4000, 0 turns it off, too large or negative is refused") {
    assertEquals(parseArgs(Nil).toOption.get.warmUpTokens, 4000)
    assertEquals(parseArgs(Seq("--warm-up-tokens", "0")).toOption.get.warmUpTokens, 0)
    assert(parseArgs(Seq("--warm-up-tokens", "-1")).left.exists(_.contains("--warm-up-tokens")))
    assert(parseArgs(Seq("--warm-up-tokens", "40000")).left.exists(_.contains("--warm-up-tokens")))
  }

  test("warm-up request is a short non-streaming chat completion with a prompt of about the asked size") {
    val body = ujson.read(warmUpRequest("m:1", 4000))
    assertEquals(body("model").str, "m:1")
    assertEquals(body("stream").bool, false)
    assertEquals(body("max_tokens").num, 8.0)
    val chars = body("messages").arr.map(_("content").str.length).sum
    // About 2.25 characters per token for this filler (measured with a Qwen tokenizer).
    assert(chars > 8500 && chars < 9300, s"prompt has $chars characters, expected about 4000 tokens")
  }

  test("usageOf reads token counts from a chat reply and reports a missing usage") {
    val reply = """{"choices":[{"message":{"content":"OK"}}],"usage":{"prompt_tokens":3912,"completion_tokens":2,"total_tokens":3914}}"""
    assertEquals(usageOf(reply), Right((promptTokens = 3912, completionTokens = 2)))
    assert(usageOf("""{"choices":[]}""").isLeft)
    assert(usageOf("not json").isLeft)
  }

  test("info text is key=value lines that java.util.Properties can read") {
    val text = infoText("node01", Settings(port = 11501), "2026-11-27T10:00:00Z")
    val p = java.util.Properties()
    p.load(java.io.StringReader(text))
    assertEquals(p.getProperty("node"), "node01")
    assertEquals(p.getProperty("port"), "11501")
    assertEquals(p.getProperty("startedAt"), "2026-11-27T10:00:00Z")
  }

  test("--gateway, --key-file and --attach") {
    val s = parseArgs(Seq("--gateway", "wss://gw.example.org/modlypass/worker", "--key-file", "/k/worker-key",
      "--attach", "http://127.0.0.1:11434/")).toOption.get
    assertEquals(s.gateway, Some("wss://gw.example.org/modlypass/worker"))
    assertEquals(s.keyFile, os.Path("/k/worker-key"))
    assertEquals(s.attach, Some("http://127.0.0.1:11434"))
    assert(parseArgs(Seq("--gateway", "http://gw/x")).isLeft)
    assert(parseArgs(Seq("--attach", "127.0.0.1:11434")).isLeft)
    assertEquals(Settings().gateway, None, "without a gateway the worker prints a tunnel command as before")
  }

  test("settings file: GATEWAY_URL and WORKER_KEY_FILE, overridden by flags") {
    val conf = Map("GATEWAY_URL" -> "ws://127.0.0.1:8099/modlypass/worker", "WORKER_KEY_FILE" -> "/k/key", "PORT" -> "8099")
    val base = fromConfig(conf).toOption.get
    assertEquals(base.gateway, Some("ws://127.0.0.1:8099/modlypass/worker"))
    assertEquals(base.keyFile, os.Path("/k/key"))
    val s = parseArgs(Seq("--gateway", "wss://other/modlypass/worker"), base).toOption.get
    assertEquals(s.gateway, Some("wss://other/modlypass/worker"))
    assertEquals(fromConfig(Map.empty), Right(Settings()))
    assert(fromConfig(Map("GATEWAY_URL" -> "nonsense")).left.exists(_.startsWith("GATEWAY_URL")))
  }

  test("the hint for a missing key says how to create one and protect the file") {
    val hint = missingKeyHint(os.Path("/k/worker-key"))
    assert(hint.contains("worker-key new"))
    assert(hint.contains("chmod 600 /k/worker-key"))
  }

  test("--attach needs a gateway") {
    assert(checkCombination(Settings(attach = Some("http://127.0.0.1:11434"))).isLeft)
    assert(checkCombination(Settings(attach = Some("http://127.0.0.1:11434"), gateway = Some("ws://127.0.0.1/x"))).isRight)
  }

  test("Slurm end times: local time, or nothing for UNLIMITED and N/A") {
    val zone = java.time.ZoneId.of("Europe/Stockholm")
    assertEquals(parseSlurmTime("2026-11-30T19:32:10\n", zone), Some(java.time.Instant.parse("2026-11-30T18:32:10Z")))
    assertEquals(parseSlurmTime("UNLIMITED", zone), None)
    assertEquals(parseSlurmTime("N/A", zone), None)
    assertEquals(parseSlurmTime("", zone), None)
  }

  test("GPU use from nvidia-smi's csv line; anything else is unknown") {
    assertEquals(parseGpuUse("37, 24680, 46068"), Some((utilPercent = 37, usedMiB = 24680L, totalMiB = 46068L)))
    assertEquals(parseGpuUse("[N/A], 24680, 46068"), None)
    assertEquals(parseGpuUse(""), None)
  }

  test("the Slurm queue: one job per line, start times as UTC instants, N/A as unknown") {
    val zone = java.time.ZoneId.of("Europe/Stockholm")
    val text = "4445774|RUNNING|gpua40|2026-11-30T20:32:11\n4445801|PENDING|gpua100i|N/A\n\ngarbage line\n"
    assertEquals(parseQueue(text, zone), List(
      Protocol.QueuedJob("4445774", "RUNNING", "gpua40", "2026-11-30T19:32:11Z"),
      Protocol.QueuedJob("4445801", "PENDING", "gpua100i", "")))
    assertEquals(parseQueue("", zone), Nil)
  }

  test("times are shown on the local wall clock") {
    val t = java.time.Instant.parse("2026-11-30T18:48:00Z")
    assertEquals(localTime(t, java.time.ZoneId.of("Europe/Stockholm")), "2026-11-30 19:48:00")
  }

  test("the worker stops the margin before the job ends, at once if that is past") {
    val end = java.time.Instant.parse("2026-11-30T18:32:10Z")
    val margin = java.time.Duration.ofSeconds(120)
    assertEquals(stopDelay(end, end.minusSeconds(360), margin), java.time.Duration.ofSeconds(240))
    assertEquals(stopDelay(end, end.minusSeconds(60), margin), java.time.Duration.ZERO)
  }

  test("hello carries the model, node and GPU, protocol version and one slot") {
    val h = helloFor(Settings(model = "m:1"), "node01", "A40")
    assertEquals((h.protocol, h.model, h.node, h.gpu, h.slots), (Protocol.Version, "m:1", "node01", "A40", 1))
  }

  test("--slots: how many requests at once, sent in hello") {
    assertEquals(helloFor(parseArgs(Seq("--slots", "16")).toOption.get, "n", "g").slots, 16)
    for bad <- List("0", "65", "x") do assert(parseArgs(Seq("--slots", bad)).left.exists(_.contains("--slots")))
  }

  val vllmFlags = Seq("--engine", "vllm", "--vllm-sif", "/i/v.sif", "--vllm-model", "/m/Q", "--model", "Q")

  test("--engine vllm needs an image and a model, and stays on loopback") {
    assertEquals(parseArgs(Nil).toOption.get.engine, Engine.Ollama)
    assert(parseArgs(Seq("--engine", "tgi")).left.exists(_.contains("--engine")))
    assert(parseArgs(vllmFlags).flatMap(checkCombination).isRight)
    assert(parseArgs(Seq("--engine", "vllm")).flatMap(checkCombination).left.exists(_.contains("--vllm-sif")))
    assert(parseArgs(vllmFlags ++ Seq("--bind", "0.0.0.0")).flatMap(checkCombination).left.exists(_.contains("127.0.0.1")))
  }

  test("the vllm command: loopback, context cap, extra options, and never the key") {
    val s = parseArgs(vllmFlags ++ Seq("--ctx", "65536", "--port", "12000",
      "--vllm-args", "--tool-call-parser qwen4  --kv-cache-dtype fp8")).toOption.get
    val cmd = vllmCommand(s, s.vllm.sif.get, s.vllm.modelDir.get)
    def after(flag: String) = cmd(cmd.indexOf(flag) + 1)
    assertEquals((after("--host"), after("--port"), after("--max-model-len"), after("--served-model-name")),
      ("127.0.0.1", "12000", "65536", "Q"))
    assertEquals(cmd.takeRight(4), Seq("--tool-call-parser", "qwen4", "--kv-cache-dtype", "fp8"))
    assert(cmd.contains("/m/Q:/model:ro"))
    assert(!cmd.exists(_.toLowerCase.contains("key")))
    assertEquals(vllmEnv("secret")("APPTAINERENV_VLLM_API_KEY"), "secret")
  }

  test("servesModel reads an OpenAI model list") {
    val reply = """{"object":"list","data":[{"id":"Q"}]}"""
    assertEquals(servesModel(reply, "Q"), Right(true))
    assertEquals(servesModel(reply, "R"), Right(false))
    assert(servesModel("nope", "Q").isLeft)
  }

  test("requests to the model server ask for no HTTP/2 upgrade, which vLLM's web server cannot handle") {
    val seen = java.util.concurrent.atomic.AtomicReference[(upgrade: Boolean, body: String)]()
    val server = com.sun.net.httpserver.HttpServer.create(java.net.InetSocketAddress("127.0.0.1", 0), 0)
    server.createContext("/", ex =>
      seen.set((upgrade = ex.getRequestHeaders.containsKey("Upgrade"), body = String(ex.getRequestBody.readAllBytes())))
      ex.sendResponseHeaders(200, -1)
      ex.close())
    server.start()
    try
      val url = s"http://127.0.0.1:${server.getAddress.getPort}/v1/chat/completions"
      assert(Http.postJson(url, "{}", java.time.Duration.ofSeconds(5)).isRight)
      assertEquals(seen.get, (upgrade = false, body = "{}"))
    finally server.stop(0)
  }
}
