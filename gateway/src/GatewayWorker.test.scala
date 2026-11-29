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

  /** A worker played by the test: sends what the test says, records what the gateway sends. */
  final class FakeWorker(port: Int) {
    val received = Concurrent.Fifo[String]()
    @volatile var closeCode: Option[Int] = None
    private val partial = StringBuilder()
    val ws: WebSocket = http.newWebSocketBuilder().buildAsync(URI.create(s"ws://127.0.0.1:$port/modlypass/worker"),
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

  def post(port: Int, body: String = chatBody) =
    http.sendAsync(HttpRequest.newBuilder(URI.create(s"http://127.0.0.1:$port/modlypass/v1/chat/completions"))
      .header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(body)).build(),
      HttpResponse.BodyHandlers.ofString())

  def health(port: Int): String =
    http.send(HttpRequest.newBuilder(URI.create(s"http://127.0.0.1:$port/modlypass/health")).build(),
      HttpResponse.BodyHandlers.ofString()).body()

  /** A gateway whose fallback backend is unreachable, so every answer must come from a worker. */
  def withGateway[A](limits: WorkerHub.Limits = WorkerHub.Limits())(f: (Server.Running, java.nio.file.Path) => A): A =
    val logFile = Files.createTempDirectory("modlypass-gw").resolve("gateway.log")
    val gw = Gateway.serve(Gateway.Settings("127.0.0.1", 0, URI.create("http://127.0.0.1:1"), logFile), limits)
    try f(gw, logFile) finally gw.stop()

  def connected(port: Int, slots: Int = 1): FakeWorker =
    val w = FakeWorker(port)
    w.hello(slots)
    w.next() match
      case Some(ToWorker.Welcome(_, v)) => assertEquals(v, Protocol.Version)
      case other => fail(s"expected welcome, got $other")
    w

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

  test("a worker that sends no hello is closed with 1008") {
    withGateway(WorkerHub.Limits(helloWithin = 200.millis)) { (gw, _) =>
      val silent = FakeWorker(gw.port)
      assertEquals(silent.awaitClose(), Some(1008))
    }
  }
}
