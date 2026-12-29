import java.net.URI
import java.net.http.{HttpClient, HttpRequest, HttpResponse, WebSocket}
import java.nio.file.Files
import java.util.concurrent.CompletionStage
import scala.concurrent.duration.*
import Protocol.{ToGateway, ToWorker}

/** PRD Test gatewayWithFakeWorker: the gateway in-process with a fake worker that speaks
  * PROTOCOL.md over a real WebSocket. No GPU or model server needed.
  */
class GatewayWorkerTest extends munit.FunSuite {

  val http: HttpClient = HttpClient.newHttpClient()

  /** The worker key of the gateway listening on each port (each test gateway has its own store). */
  val keys = Concurrent.KeyValueStore[Int, (key: String, store: java.nio.file.Path)]()

  def builder(key: Option[String]): WebSocket.Builder =
    val b = http.newWebSocketBuilder()
    key.foreach(k => b.header("Authorization", s"Bearer $k"))
    b

  /** Try to connect with this key; the HTTP status if the gateway refuses. */
  def tryConnect(port: Int, key: Option[String]): Either[Int, Unit] =
    try
      builder(key).buildAsync(URI.create(s"ws://127.0.0.1:$port/modlypass/worker"), new WebSocket.Listener {}).join().abort()
      Right(())
    catch case e: java.util.concurrent.CompletionException =>
      e.getCause match
        case h: java.net.http.WebSocketHandshakeException => Left(h.getResponse.statusCode())
        case other => throw other

  /** A worker played by the test: sends what the test says, records what the gateway sends. */
  final class FakeWorker(port: Int) {
    val received = Concurrent.Fifo[String]()
    @volatile var closeCode: Option[Int] = None
    private val partial = StringBuilder()
    val ws: WebSocket = builder(keys.get(port).map(_.key)).buildAsync(URI.create(s"ws://127.0.0.1:$port/modlypass/worker"),
      new WebSocket.Listener {
        override def onText(w: WebSocket, data: CharSequence, last: Boolean): CompletionStage[?] =
          partial.append(data)
          if last then
            received.tryPut(partial.toString)
            partial.clear()
          w.request(1)
          null
        override def onClose(w: WebSocket, code: Int, reason: String): CompletionStage[?] =
          closeCode = Some(code)
          null
      }).join()

    def send(m: ToGateway): Unit = ws.sendText(Protocol.encode(m), true).join()
    def sendRaw(text: String): Unit = ws.sendText(text, true).join()
    def hello(slots: Int = 1, protocol: Int = Protocol.Version): Unit =
      send(ToGateway.Hello(protocol, "m:1", "node01", "test gpu", slots))
    def next(within: FiniteDuration = 5.seconds): Option[ToWorker] =
      received.takeWithin(within).flatMap(t => Protocol.decodeToWorker(t).toOption)
    def nextRequest(): ToWorker.Request = next() match
      case Some(r: ToWorker.Request) => r
      case other => fail(s"expected a request, got $other")
    def answer(id: Long, sse: List[String]): Unit =
      send(ToGateway.Start(id, 200, "text/event-stream"))
      sse.foreach(line => send(ToGateway.Chunk(id, line + "\n\n")))
      send(ToGateway.End(id))
    def awaitClose(within: FiniteDuration = 5.seconds): Option[Int] =
      val deadline = System.nanoTime() + within.toNanos
      while closeCode.isEmpty && System.nanoTime() < deadline do Thread.sleep(20)
      closeCode
  }

  val sse: List[String] = List(
    """data: {"choices":[{"delta":{"content":"Hi"}}]}""",
    """data: {"choices":[],"usage":{"prompt_tokens":7,"completion_tokens":1}}""",
    "data: [DONE]"
  )

  val chatBody = """{"model":"m:1","stream":true,"messages":[{"role":"user","content":"secret prompt"}]}"""

  /** An API key in this gateway's store. */
  def apiKey(port: Int, name: String): String = KeyStore.create(keys.get(port).get.store, Keys.Kind.Api, name).toOption.get

  def post(port: Int, body: String = chatBody, key: String = "none") =
    http.sendAsync(HttpRequest.newBuilder(URI.create(s"http://127.0.0.1:$port/modlypass/v1/chat/completions"))
      .header("Authorization", s"Bearer $key").header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(body)).build(),
      HttpResponse.BodyHandlers.ofString())

  def health(port: Int): String =
    http.send(HttpRequest.newBuilder(URI.create(s"http://127.0.0.1:$port/modlypass/health")).build(),
      HttpResponse.BodyHandlers.ofString()).body()

  /** A gateway whose fallback backend is unreachable, so every answer must come from a worker. */
  def withGateway[A](limits: WorkerHub.Limits = WorkerHub.Limits(), thinking: Thinking.Mode = Thinking.Mode.Client)(f: (Server.Running, java.nio.file.Path) => A): A =
    val dir = Files.createTempDirectory("modlypass-gw")
    val logFile = dir.resolve("gateway.log")
    val store = dir.resolve("keys")
    val key = KeyStore.create(store, Keys.Kind.Worker, "test").toOption.get
    val gw = Gateway.serve(Gateway.Settings("127.0.0.1", 0, URI.create("http://127.0.0.1:1"), logFile, keysFile = store, thinking = thinking), limits)
    keys.put(gw.port, (key = key, store = store))
    try f(gw, logFile) finally
      gw.stop()
      keys.remove(gw.port)

  def connected(port: Int, slots: Int = 1): FakeWorker =
    val w = FakeWorker(port)
    w.hello(slots)
    w.next() match
      case Some(ToWorker.Welcome(_, v)) => assertEquals(v, Protocol.Version)
      case other => fail(s"expected welcome, got $other")
    val before = readyWorkers(port)
    w.send(ToGateway.Ready())
    assert(eventually(readyWorkers(port) > before), "the worker did not become ready")
    w

  /** How many workers the health check counts as ready. */
  def readyWorkers(port: Int): Int = ujson.read(health(port))("workers").num.toInt

  /** As withGateway, with access to the hub's view of the workers. */
  def withHub[A](limits: WorkerHub.Limits = WorkerHub.Limits())(f: (Int, WorkerHub) => A): A =
    val dir = Files.createTempDirectory("modlypass-gw")
    val store = dir.resolve("keys")
    val key = KeyStore.create(store, Keys.Kind.Worker, "test").toOption.get
    val gw = Gateway.serveWithHub(Gateway.Settings("127.0.0.1", 0, URI.create("http://127.0.0.1:1"),
      dir.resolve("gateway.log"), keysFile = store), limits)
    keys.put(gw.running.port, (key = key, store = store))
    try f(gw.running.port, gw.hub) finally
      gw.running.stop()
      keys.remove(gw.running.port)

  def welcomedAs(w: FakeWorker): Int = w.next() match
    case Some(ToWorker.Welcome(_, v)) => v
    case other => fail(s"expected welcome, got $other")

  def eventually(cond: => Boolean, within: FiniteDuration = 5.seconds): Boolean =
    val deadline = System.nanoTime() + within.toNanos
    while !cond && System.nanoTime() < deadline do Thread.sleep(20)
    cond

  val status = new ToGateway.Status(gpuUtilPercent = 37, gpuMemUsedMiB = 24680, gpuMemTotalMiB = 46068, model = "m:1",
    jobId = "17", queue = List(Protocol.QueuedJob("17", "RUNNING", "gpua40", "")))

  test("protocol 2: a worker's status is kept and shown in the hub's view") {
    withHub() { (port, hub) =>
      val w = FakeWorker(port)
      w.hello(protocol = 2)
      assertEquals(welcomedAs(w), 2)
      w.send(status)
      assert(eventually(hub.views.headOption.flatMap(_.status).contains(status)), hub.views)
      val v = hub.views.head
      assertEquals((v.protocol, v.keyName, v.hello.node), (2, "test", "node01"))
    }
  }

  test("protocol 1 worker with a version 2 gateway: welcomed as 1, requests work, status is an error") {
    withHub() { (port, hub) =>
      val w = FakeWorker(port)
      w.hello(protocol = 1)
      assertEquals(welcomedAs(w), 1)
      val reply = post(port)
      w.answer(w.nextRequest().id, sse)
      assertEquals(reply.get().statusCode(), 200)
      w.send(status) // not in version 1: the gateway must refuse it (rule 4)
      assertEquals(w.awaitClose(), Some(1002))
    }
  }

  test("a version 2 worker with an older gateway that speaks only version 1 is welcomed as 1") {
    withHub(WorkerHub.Limits(highestProtocol = 1)) { (port, hub) =>
      val w = FakeWorker(port)
      w.hello(protocol = 2)
      assertEquals(welcomedAs(w), 1)
      assert(eventually(hub.views.nonEmpty))
      assertEquals(hub.views.head.status, None)
    }
  }

  test("protocol 3: a worker that loads its model gets no requests, and clients are told; when it is ready it gets them") {
    withHub(WorkerHub.Limits(maxWait = 3.seconds)) { (port, hub) => // a request that waits by mistake ends soon
      val w = FakeWorker(port)
      w.hello(protocol = 3)
      assertEquals(welcomedAs(w), 3)
      assert(eventually(hub.status.loading == 1))
      assertEquals(hub.status.workers, 0)
      assertEquals(hub.views.map(_.readyAt), List(None))
      val h = ujson.read(health(port))
      assertEquals((h("status").str, h("workers").num, h("loading").num), ("degraded", 0.0, 1.0))
      w.send(status) // the state of the job is shown also while it loads
      assert(eventually(hub.views.head.status.contains(status)))

      val early = post(port).get()
      assertEquals((early.statusCode(), ujson.read(early.body())("error").str), (503, Gateway.ModelLoading))
      assertEquals(w.received.takeWithin(200.millis), None, "a request reached a worker that is not ready")

      w.send(ToGateway.Ready())
      assert(eventually(hub.status.workers == 1))
      assertEquals(hub.status.loading, 0)
      val reply = post(port)
      w.answer(w.nextRequest().id, sse)
      assertEquals(reply.get().statusCode(), 200)
    }
  }

  test("a worker of protocol 1 or 2 is ready as soon as it is welcomed") {
    withHub() { (port, hub) =>
      for v <- List(1, 2) do
        val w = FakeWorker(port)
        w.hello(protocol = v)
        assertEquals(welcomedAs(w), v)
        assert(eventually(hub.status.workers == v), hub.status)
      assertEquals(hub.status.loading, 0)
    }
  }

  test("ready is an error in protocol 2, and the second time in protocol 3") {
    withHub() { (port, _) =>
      val old = FakeWorker(port)
      old.hello(protocol = 2)
      assertEquals(welcomedAs(old), 2)
      old.send(ToGateway.Ready())
      assertEquals(old.awaitClose(), Some(1002))
      val w = connected(port)
      w.send(ToGateway.Ready())
      assertEquals(w.awaitClose(), Some(1002))
    }
  }

  test("a request that waits for a busy worker goes to another one as soon as that is ready") {
    withHub() { (port, hub) =>
      val busy = connected(port)
      val first = post(port)
      val r1 = busy.nextRequest()
      val loading = FakeWorker(port)
      loading.hello()
      assertEquals(welcomedAs(loading), 3)
      val second = post(port)
      assert(eventually(hub.status.waiting == 1))
      loading.send(ToGateway.Ready())
      loading.answer(loading.nextRequest().id, sse)
      assertEquals(second.get().statusCode(), 200)
      busy.answer(r1.id, sse)
      assertEquals(first.get().statusCode(), 200)
    }
  }

  test("a streamed request goes through the worker; the log has token counts but no content") {
    withGateway() { (gw, logFile) =>
      val w = connected(gw.port)
      assert(health(gw.port).contains(""""workers":1"""))
      val reply = post(gw.port)
      val r = w.nextRequest()
      assertEquals((r.method, r.path), ("POST", "/v1/chat/completions"))
      assertEquals(r.body("model").str, "m:1")
      w.answer(r.id, sse)
      val res = reply.get()
      assertEquals(res.statusCode(), 200)
      assertEquals(res.body(), sse.map(_ + "\n\n").mkString)
      val log = Files.readString(logFile)
      assert(log.contains("model=m:1 stream=true prompt_tokens=7 completion_tokens=1"), log)
      assert(!log.contains("secret prompt") && !log.contains("Hi"))
    }
  }

  test("thinking: the worker gets no contradiction, and with THINKING=off never a request to think") {
    val conflict = """{"model":"m:1","reasoning_effort":"low","chat_template_kwargs":{"enable_thinking":false}}"""
    val wantsToThink = """{"model":"m:1","reasoning_effort":"low","chat_template_kwargs":{"enable_thinking":true}}"""
    def relayed(mode: Thinking.Mode, body: String): ujson.Value =
      withGateway(thinking = mode) { (gw, _) =>
        val w = connected(gw.port)
        val reply = post(gw.port, body)
        val r = w.nextRequest()
        w.answer(r.id, sse)
        assertEquals(reply.get().statusCode(), 200)
        r.body
      }
    val off = ujson.read("""{"model":"m:1","chat_template_kwargs":{"enable_thinking":false}}""")
    assertEquals(relayed(Thinking.Mode.Client, conflict), off)
    assertEquals(relayed(Thinking.Mode.Client, wantsToThink), ujson.read(wantsToThink))
    assertEquals(relayed(Thinking.Mode.Off, wantsToThink), off)
  }

  test("a client that goes away mid-stream makes the gateway send cancel") {
    withGateway() { (gw, _) =>
      val w = connected(gw.port)
      val reply = http.sendAsync(HttpRequest.newBuilder(URI.create(s"http://127.0.0.1:${gw.port}/modlypass/v1/chat/completions"))
        .POST(HttpRequest.BodyPublishers.ofString(chatBody)).build(), HttpResponse.BodyHandlers.ofInputStream())
      val r = w.nextRequest()
      w.send(ToGateway.Start(r.id, 200, "text/event-stream"))
      w.send(ToGateway.Chunk(r.id, "data: first\n\n"))
      val in = reply.get().body()
      in.read() // the stream has started
      in.close() // the client goes away
      // The worker keeps producing until the gateway notices and cancels.
      val deadline = System.nanoTime() + 5.seconds.toNanos
      var cancelled = false
      while !cancelled && System.nanoTime() < deadline do
        w.send(ToGateway.Chunk(r.id, "data: more\n\n"))
        cancelled = w.next(100.millis).contains(ToWorker.Cancel(r.id))
      assert(cancelled, "no cancel within 5 s")
    }
  }

  test("a client that does not read makes the gateway cancel instead of buffering without limit") {
    withGateway(WorkerHub.Limits(maxBufferedEvents = 4)) { (gw, _) =>
      val w = connected(gw.port)
      // Its own client: a response nobody reads must not hold up the fake worker's connection.
      val stalled = HttpClient.newHttpClient()
      val reply = stalled.sendAsync(HttpRequest.newBuilder(URI.create(s"http://127.0.0.1:${gw.port}/modlypass/v1/chat/completions"))
        .POST(HttpRequest.BodyPublishers.ofString(chatBody)).build(), HttpResponse.BodyHandlers.ofInputStream())
      val r = w.nextRequest()
      w.send(ToGateway.Start(r.id, 200, "text/event-stream"))
      reply.get() // headers have arrived; the body is never read
      val big = "x" * 65536
      val deadline = System.nanoTime() + 20.seconds.toNanos
      var cancelled = false
      // Far more than socket buffers hold, so the gateway's writes to the client block.
      while !cancelled && System.nanoTime() < deadline do
        w.ws.sendText(Protocol.encode(ToGateway.Chunk(r.id, big)), true).get(5, java.util.concurrent.TimeUnit.SECONDS)
        cancelled = w.next(1.millis).contains(ToWorker.Cancel(r.id))
      assert(cancelled, "the gateway kept buffering")
      // The stalled client's slot is free at once, not after the write to it times out.
      val next = post(gw.port)
      val r2 = w.nextRequest()
      w.answer(r2.id, List("data: [DONE]")) // 3 events: must fit in the buffer of 4 even if nobody reads yet
      assertEquals(next.get().statusCode(), 200)
    }
  }

  test("with one slot a second request waits its turn, and a full queue answers 503 at once") {
    withGateway(WorkerHub.Limits(maxWaiting = 1)) { (gw, _) =>
      val w = connected(gw.port, slots = 1)
      val first = post(gw.port)
      val r1 = w.nextRequest()
      val second = post(gw.port)
      Thread.sleep(200) // let the second request join the queue
      assert(health(gw.port).contains(""""waiting":1"""))
      val third = post(gw.port).get()
      assertEquals(third.statusCode(), 503)
      assertEquals(w.next(200.millis), None, "nothing more reaches a busy worker")
      w.answer(r1.id, sse)
      assertEquals(first.get().statusCode(), 200)
      val r2 = w.nextRequest()
      w.answer(r2.id, sse)
      assertEquals(second.get().statusCode(), 200)
    }
  }

  test("a key with its most in flight waits, also with free slots, and others go past it") {
    withGateway(WorkerHub.Limits(maxPerKey = 1, maxWaitingPerKey = 1)) { (gw, _) =>
      val w = connected(gw.port, slots = 4)
      val (a, b) = (apiKey(gw.port, "a"), apiKey(gw.port, "b"))
      val a1 = post(gw.port, key = a)
      val r1 = w.nextRequest()
      val a2 = post(gw.port, key = a)
      assert(eventually(health(gw.port).contains(""""waiting":1""")))
      assertEquals(w.next(200.millis), None, "a's second request must wait")
      assertEquals(post(gw.port, key = a).get().statusCode(), 429)
      val b1 = post(gw.port, key = b)
      val r2 = w.nextRequest()
      w.answer(r2.id, sse)
      assertEquals(b1.get().statusCode(), 200)
      w.answer(r1.id, sse)
      assertEquals(a1.get().statusCode(), 200)
      w.answer(w.nextRequest().id, sse)
      assertEquals(a2.get().statusCode(), 200)
    }
  }

  test("a free slot goes to the key that waits its turn, not to the oldest request") {
    withGateway() { (gw, _) =>
      val w = connected(gw.port, slots = 1)
      val (a, b) = (apiKey(gw.port, "a"), apiKey(gw.port, "b"))
      def ask(key: String, text: String) = post(gw.port, s"""{"model":"m:1","messages":[{"role":"user","content":"$text"}]}""", key)
      def waiting(n: Int) = assert(eventually(health(gw.port).contains(s""""waiting":$n""")))
      ask(a, "a1")
      val first = w.nextRequest()
      ask(a, "a2"); waiting(1)
      ask(a, "a3"); waiting(2)
      ask(b, "b1"); waiting(3)
      w.answer(first.id, sse)
      val order = List.fill(3) { val r = w.nextRequest(); w.answer(r.id, sse); r.body("messages")(0)("content").str }
      assertEquals(order, List("b1", "a2", "a3"))
    }
  }

  test("a free slot goes to the key that has used the least, not the one whose turn was longest ago") {
    withGateway() { (gw, _) =>
      val w = connected(gw.port, slots = 1)
      val List(long, cut, short) = List("long", "cut", "short").map(apiKey(gw.port, _))
      def ask(key: String, text: String) = post(gw.port, s"""{"model":"m:1","messages":[{"role":"user","content":"$text"}]}""", key)
      def waiting(n: Int) = assert(eventually(health(gw.port).contains(s""""waiting":$n""")))
      def reply(tokens: Int) = List(s"""data: {"choices":[],"usage":{"prompt_tokens":100,"completion_tokens":$tokens}}""", "data: [DONE]")
      // One reply each: the first long, the second without token counts but in many pieces, the last short.
      for (key, sse) <- List(long -> reply(1000), cut -> List.fill(100)("data: {}"), short -> reply(5)) do
        val r = ask(key, "first")
        w.answer(w.nextRequest().id, sse)
        assertEquals(r.get().statusCode(), 200)
      val busy = ask("none", "busy")
      val first = w.nextRequest()
      ask(long, "long"); waiting(1)
      ask(cut, "cut"); waiting(2)
      ask(short, "short"); waiting(3)
      w.answer(first.id, sse)
      val order = List.fill(3) { val r = w.nextRequest(); w.answer(r.id, sse); r.body("messages")(0)("content").str }
      assertEquals(order, List("short", "cut", "long"))
      busy.get()
    }
  }

  test("MAX_SLOTS gives a worker fewer requests than it offers") {
    withGateway(WorkerHub.Limits(maxSlotsPerWorker = 1)) { (gw, _) =>
      val w = connected(gw.port, slots = 4)
      val first = post(gw.port)
      val r1 = w.nextRequest()
      val second = post(gw.port)
      assertEquals(w.next(300.millis), None)
      w.answer(r1.id, sse)
      w.answer(w.nextRequest().id, sse)
      assertEquals((first.get().statusCode(), second.get().statusCode()), (200, 200))
    }
  }

  test("a request that waits too long gets 503") {
    withGateway(WorkerHub.Limits(maxWait = 300.millis)) { (gw, _) =>
      val w = connected(gw.port, slots = 1)
      val first = post(gw.port)
      val r1 = w.nextRequest()
      assertEquals(post(gw.port).get().statusCode(), 503)
      w.answer(r1.id, sse)
      assertEquals(first.get().statusCode(), 200)
    }
  }

  test("requests are spread over two workers") {
    withGateway() { (gw, _) =>
      val a = connected(gw.port)
      val b = connected(gw.port)
      val p1 = post(gw.port)
      val p2 = post(gw.port)
      val r1 = a.nextRequest()
      val r2 = b.nextRequest()
      a.answer(r1.id, sse)
      b.answer(r2.id, sse)
      assertEquals((p1.get().statusCode(), p2.get().statusCode()), (200, 200))
    }
  }

  test("a worker lost before it starts the reply gives 502; health then counts no worker") {
    withGateway() { (gw, _) =>
      val w = connected(gw.port)
      val reply = post(gw.port)
      w.nextRequest()
      w.ws.sendClose(1000, "job ended").join()
      assertEquals(reply.get().statusCode(), 502)
      assert(health(gw.port).contains(""""workers":0"""))
    }
  }

  test("a failed request before start gives 502 with the worker's message") {
    withGateway() { (gw, _) =>
      val w = connected(gw.port)
      val reply = post(gw.port)
      val r = w.nextRequest()
      w.send(ToGateway.Failed(r.id, "model server unreachable"))
      val res = reply.get()
      assertEquals(res.statusCode(), 502)
      assert(res.body().contains("model server unreachable"))
    }
  }

  test("protocol errors close the connection with the codes in PROTOCOL.md") {
    withGateway() { (gw, _) =>
      val tooNew = FakeWorker(gw.port)
      tooNew.hello(protocol = 0)
      assertEquals(tooNew.awaitClose(), Some(4000))

      val early = FakeWorker(gw.port)
      early.send(ToGateway.End(1))
      assertEquals(early.awaitClose(), Some(1002))

      val garbage = FakeWorker(gw.port)
      garbage.sendRaw("not json")
      assertEquals(garbage.awaitClose(), Some(1002))

      val tooMany = FakeWorker(gw.port)
      tooMany.hello(slots = 0)
      assertEquals(tooMany.awaitClose(), Some(1002))
    }
  }

  test("worker keys: none, wrong, an API key and a revoked key are refused with 401; the log never holds a key") {
    withGateway() { (gw, logFile) =>
      val k = keys.get(gw.port).get
      assertEquals(tryConnect(gw.port, Some(k.key)), Right(()))
      assertEquals(tryConnect(gw.port, None), Left(401))
      assertEquals(tryConnect(gw.port, Some(k.key + "x")), Left(401))
      val apiKey = KeyStore.create(k.store, Keys.Kind.Api, "student01").toOption.get
      assertEquals(tryConnect(gw.port, Some(apiKey)), Left(401))
      KeyStore.revoke(k.store, Keys.Kind.Worker, "test")
      assertEquals(tryConnect(gw.port, Some(k.key)), Left(401))
      val log = Files.readString(logFile)
      assert(log.contains("WORKER refused status=401 reason=unknown_worker_key"), log)
      assert(log.contains("reason=no_worker_key"))
      assert(!log.contains(k.key) && !log.contains(apiKey))
    }
  }

  test("a key store that others can read refuses every worker (503)") {
    withGateway() { (gw, _) =>
      val k = keys.get(gw.port).get
      Files.setPosixFilePermissions(k.store, java.nio.file.attribute.PosixFilePermissions.fromString("rw-r--r--"))
      assertEquals(tryConnect(gw.port, Some(k.key)), Left(503))
    }
  }

  test("a worker that sends no hello is closed with 1008") {
    withGateway(WorkerHub.Limits(helloWithin = 200.millis)) { (gw, _) =>
      val silent = FakeWorker(gw.port)
      assertEquals(silent.awaitClose(), Some(1008))
    }
  }

  // ---------- clients that leave, workers that vanish ----------

  /** A raw client whose hang-up is under the test's control. */
  def raw(port: Int, key: String): java.net.Socket =
    val so = java.net.Socket("127.0.0.1", port)
    val b = chatBody.getBytes("UTF-8")
    so.getOutputStream.write((s"POST /modlypass/v1/chat/completions HTTP/1.1\r\nHost: x\r\nAuthorization: Bearer $key\r\nContent-Type: application/json\r\nContent-Length: ${b.length}\r\n\r\n").getBytes ++ b)
    so.getOutputStream.flush()
    so
  def rst(so: java.net.Socket): Unit = { so.setSoLinger(true, 0); so.close() }

  for (how, hang) <- List[(String, java.net.Socket => Unit)]("FIN" -> (_.close()), "RST" -> rst) do
    test(s"client closes with $how: hang up while waiting leaves the queue") {
      withHub() { (port, hub) =>
        val w = connected(port); val a = apiKey(port, "a")
        post(port, key = apiKey(port, "b")); w.nextRequest()
        val so = raw(port, a)
        assert(eventually(hub.status.waiting == 1))
        hang(so)
        assert(eventually(hub.status.waiting == 0, 6.seconds), "still waiting after 6 s")
      }
    }
    test(s"client closes with $how: hang up with a slot but before Start frees the slot") {
      withHub() { (port, hub) =>
        val w = connected(port); val so = raw(port, apiKey(port, "a"))
        w.nextRequest(); hang(so)
        assert(eventually(hub.views.head.busy == 0, 6.seconds), "slot still held after 6 s")
      }
    }
    test(s"client closes with $how: hang up before Start, then the worker starts: it gets a cancel") {
      withHub() { (port, hub) =>
        val w = connected(port); val so = raw(port, apiKey(port, "a"))
        val r = w.nextRequest(); hang(so); Thread.sleep(300)
        w.send(ToGateway.Start(r.id, 200, "text/event-stream"))
        var got = Option.empty[ToWorker]
        for _ <- 1 to 30 if got.isEmpty do { w.send(ToGateway.Chunk(r.id, "data: x\n\n")); got = w.next(100.millis) }
        assertEquals(got, Some(ToWorker.Cancel(r.id)))
      }
    }

  test("GET models with the key at its cap answers although slots are free") {
    withHub() { (port, _) =>
      val w = connected(port, 8); val a = apiKey(port, "a")
      post(port, key = a); post(port, key = a); w.nextRequest(); w.nextRequest()
      http.sendAsync(HttpRequest.newBuilder(URI.create(s"http://127.0.0.1:$port/modlypass/v1/models")).header("Authorization", s"Bearer $a").build(), HttpResponse.BodyHandlers.ofString())
      assert(w.next(3.seconds).isDefined, "models request held back")
    }
  }

  test("a client known to be gone does not take a slot") {
    withHub() { (port, hub) =>
      val w = connected(port); assert(eventually(hub.status.workers == 1))
      assertEquals(hub.acquire(Some("a"), () => true).isLeft, true)
    }
  }

  test("worker lost mid-stream: client sees an error, usage does not count it as answered") {
    withGateway() { (gw, log) =>
      val w = connected(gw.port); val reply = post(gw.port, key = apiKey(gw.port, "a"))
      val r = w.nextRequest()
      w.send(ToGateway.Start(r.id, 200, "text/event-stream")); w.send(ToGateway.Chunk(r.id, sse.head + "\n\n"))
      Thread.sleep(200); w.ws.sendClose(1000, "x").join()
      assert(eventually(Files.exists(log) && Files.readString(log).contains("user=a")))
      val s = Usage.sums(Files.readString(log).linesIterator.flatMap(Usage.parse).toList, None)
      assertEquals(s.head.answered, 0)
    }
  }

  test("worker lost with a full event buffer: Lost still arrives") {
    withHub(WorkerHub.Limits(maxBufferedEvents = 4)) { (port, hub) =>
      val w = connected(port); assert(eventually(hub.status.workers == 1))
      val slot = hub.acquire(Some("a"), () => false).toOption.get
      val (id, ev) = hub.submit(slot, "POST", "/v1/x", ujson.Null)
      w.send(ToGateway.Start(id, 200, "t")); for _ <- 1 to 3 do w.send(ToGateway.Chunk(id, "x"))
      assert(eventually(ev.size == 4)); w.ws.sendClose(1000, "x").join()
      assert(eventually(hub.status.workers == 0)); Thread.sleep(200)
      assert(ev.drain().contains(WorkerHub.Event.Lost))
    }
  }

  test("stress: caps hold, all are served, nothing leaks, also with workers coming and going") {
    withHub() { (port, hub) =>
      val w = connected(port, 3); val churn = connected(port, 2)
      assert(eventually(hub.status.workers == 2))
      val now = java.util.concurrent.ConcurrentHashMap[String, java.util.concurrent.atomic.AtomicInteger]()
      val over = java.util.concurrent.atomic.AtomicInteger(); val got = java.util.concurrent.atomic.AtomicInteger(); val not = java.util.concurrent.atomic.AtomicInteger()
      val ts = for k <- 1 to 10; t <- 1 to 5 yield Concurrent.run {
        val rnd = scala.util.Random(k * 100 + t); val n = now.computeIfAbsent(s"k$k", _ => java.util.concurrent.atomic.AtomicInteger())
        for _ <- 1 to 40 do
          val gone = rnd.nextInt(10) == 0
          hub.acquire(Some(s"k$k"), () => gone) match
            case Right(s) =>
              if n.incrementAndGet() > 2 then over.incrementAndGet()
              Thread.sleep(rnd.nextInt(4)); n.decrementAndGet(); hub.release(s); hub.release(s); got.incrementAndGet()
            case Left(_) => not.incrementAndGet()
      }
      Thread.sleep(300); churn.ws.sendClose(1000, "x").join(); val again = connected(port, 2)
      ts.foreach(_.join(60000))
      assertEquals((over.get, got.get + not.get, hub.status.waiting, hub.views.map(_.busy).sum), (0, 2000, 0, 0))
      for k <- 1 to 10 do
        val s = List.fill(2)(hub.acquire(Some(s"k$k"), () => false)); assert(s.forall(_.isRight), s"k$k leaked"); s.foreach(_.foreach(hub.release))
    }
  }

  test("two hang-ups before Start: the key's next request gets a free slot") {
    withHub() { (port, hub) =>
      val w = connected(port, 8); val a = apiKey(port, "a")
      for _ <- 1 to 2 do { val so = raw(port, a); w.nextRequest(); so.close() }
      post(port, key = a)
      var next = Option.empty[ToWorker]
      for _ <- 1 to 6 if !next.exists(_.isInstanceOf[ToWorker.Request]) do next = w.next(1.second)
      assert(next.exists(_.isInstanceOf[ToWorker.Request]))
    }
  }
  test("eight hang-ups while waiting: the key's next request is not refused") {
    withHub() { (port, hub) =>
      val w = connected(port, 1); val a = apiKey(port, "a")
      post(port, key = apiKey(port, "b")); w.nextRequest()
      for _ <- 1 to 8 do raw(port, a).close()
      Thread.sleep(2500)
      val r = post(port, key = a)
      val st = scala.util.Try(r.get(2, java.util.concurrent.TimeUnit.SECONDS).statusCode())
      assert(st.isFailure, st)
    }
  }

  for (how, hang) <- List[(String, java.net.Socket => Unit)]("FIN" -> (_.close()), "RST" -> rst) do
    test(s"client closes with $how: after the reply began but before any token, the worker gets a cancel and the slot is free") {
      withHub() { (port, hub) =>
        val w = connected(port); val so = raw(port, apiKey(port, "a"))
        val r = w.nextRequest()
        w.send(ToGateway.Start(r.id, 200, "text/event-stream"))
        so.getInputStream.read() // the headers have come
        hang(so)
        assertEquals(w.next(6.seconds), Some(ToWorker.Cancel(r.id)))
        assert(eventually(hub.views.head.busy == 0))
      }
    }

  test("a client that waits in silence is not taken for one that left") {
    withHub() { (port, hub) =>
      val w = connected(port); val a = apiKey(port, "a")
      val first = post(port, key = a); val r1 = w.nextRequest()
      val second = post(port, key = a)
      Thread.sleep(2500) // several looks at both connections
      assertEquals((hub.status.waiting, hub.views.head.busy), (1, 1))
      w.answer(r1.id, sse); w.answer(w.nextRequest().id, sse)
      assertEquals((first.get().body(), second.get().body()), (sse.map(_ + "\n\n").mkString, sse.map(_ + "\n\n").mkString))
    }
  }
}
