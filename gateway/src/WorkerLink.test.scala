import java.net.URI
import java.net.http.{HttpClient, HttpRequest, HttpResponse}
import java.nio.file.Files
import scala.concurrent.duration.*
import Protocol.ToGateway

/** The real worker link against the real gateway, with a fake model server on this machine.
  * Client -> gateway -> WebSocket -> WorkerLink -> fake model server, and back.
  */
class WorkerLinkTest extends munit.FunSuite {

  val http: HttpClient = HttpClient.newHttpClient()

  val sse: List[String] = List(
    """data: {"choices":[{"delta":{"content":"Hej"}}]}""",
    """data: {"choices":[],"usage":{"prompt_tokens":5,"completion_tokens":1}}""",
    "data: [DONE]"
  )

  /** A fake model server. `gone` counts replies whose client (the worker) went away mid-stream. */
  final class FakeModel {
    val gone = Concurrent.Counter()
    val slowChunks = Concurrent.Counter()
    val running: Server.Running = Server.start("127.0.0.1", 0, Seq(
      (prefix = "/v1/models", handler = ex => ex.respond(200, "application/json", """{"object":"list","data":[{"id":"m:1"}]}""")),
      (prefix = "/v1/chat/completions", handler = ex =>
        val body = new String(ex.readBody(), "UTF-8")
        val out = ex.startStream(200, Seq("Content-Type" -> "text/event-stream"))
        if body.contains("slow") then
          // Streams until the reader goes away, as a model does with a long answer.
          try
            for _ <- 1 to 200 do
              out.write("data: {\"choices\":[{\"delta\":{\"content\":\"x\"}}]}\n\n".getBytes); out.flush()
              slowChunks.inc()
              Thread.sleep(50)
          catch case _: java.io.IOException => gone.inc()
        else sse.foreach { l => out.write((l + "\n\n").getBytes("UTF-8")); out.flush() }
      ),
      (prefix = "/v1/fail", handler = ex => ex.respond(400, "application/json", """{"error":"bad request"}"""))
    ))
    def url = s"http://127.0.0.1:${running.port}"
    def stop(): Unit = running.stop()
  }

  def hello: ToGateway.Hello = ToGateway.Hello(Protocol.Version, "m:1", "node01", "test gpu", 1).asInstanceOf[ToGateway.Hello]

  /** One key store for all gateways in this test class, with one worker key. */
  val store: java.nio.file.Path = Files.createTempDirectory("modlypass-keys").resolve("keys")
  val workerKey: String = KeyStore.create(store, Keys.Kind.Worker, "test").toOption.get

  def startGateway(port: Int = 0, limits: WorkerHub.Limits = WorkerHub.Limits()): (Server.Running, java.nio.file.Path) =
    val logFile = Files.createTempDirectory("modlypass-gw").resolve("gateway.log")
    (Gateway.serve(Gateway.Settings("127.0.0.1", port, URI.create("http://127.0.0.1:1"), logFile, keysFile = store), limits), logFile)

  def link(gwPort: Int, model: FakeModel, pingTimeout: FiniteDuration = 60.seconds, key: Option[String] = Some(workerKey)): WorkerLink.Running =
    WorkerLink.start(
      WorkerLink.Config(URI.create(s"ws://127.0.0.1:$gwPort/modlypass/worker"), key, model.url, hello,
        pingTimeout = pingTimeout, maxBackoffSeconds = 1),
      line => println(s"[worker] $line"))

  def health(port: Int): String =
    http.send(HttpRequest.newBuilder(URI.create(s"http://127.0.0.1:$port/modlypass/health")).build(),
      HttpResponse.BodyHandlers.ofString()).body()

  def awaitTrue(within: FiniteDuration)(cond: => Boolean): Boolean =
    val deadline = System.nanoTime() + within.toNanos
    while !cond && System.nanoTime() < deadline do Thread.sleep(20)
    cond

  /** The gateway has got `ready` from a worker. A little later than the link's own workerId. */
  def awaitReady(port: Int): Boolean = awaitTrue(5.seconds)(health(port).contains("\"workers\":1"))

  def chat(port: Int, content: String = "hi") =
    http.send(HttpRequest.newBuilder(URI.create(s"http://127.0.0.1:$port/modlypass/v1/chat/completions"))
      .header("Content-Type", "application/json")
      .POST(HttpRequest.BodyPublishers.ofString(s"""{"model":"m:1","stream":true,"messages":[{"role":"user","content":"$content"}]}""")).build(),
      HttpResponse.BodyHandlers.ofString())

  test("end to end: client, gateway, worker link, model server") {
    val model = FakeModel()
    val (gw, logFile) = startGateway()
    val w = link(gw.port, model)
    try
      assert(awaitReady(gw.port), "worker did not connect")
      val res = chat(gw.port)
      assertEquals(res.statusCode(), 200)
      assertEquals(res.body(), sse.map(_ + "\n\n").mkString)
      val models = http.send(HttpRequest.newBuilder(URI.create(s"http://127.0.0.1:${gw.port}/modlypass/v1/models")).build(),
        HttpResponse.BodyHandlers.ofString())
      assertEquals(models.statusCode(), 200)
      assert(models.body().contains("m:1"))
      assert(Files.readString(logFile).contains("prompt_tokens=5 completion_tokens=1"))
    finally
      w.stop(); gw.stop(); model.stop()
  }

  test("an error status from the model server is passed on unchanged") {
    val model = FakeModel()
    val (gw, _) = startGateway()
    val w = link(gw.port, model)
    try
      assert(awaitReady(gw.port))
      val res = http.send(HttpRequest.newBuilder(URI.create(s"http://127.0.0.1:${gw.port}/modlypass/v1/fail"))
        .POST(HttpRequest.BodyPublishers.ofString("{}")).build(), HttpResponse.BodyHandlers.ofString())
      assertEquals(res.statusCode(), 400)
      assertEquals(res.body(), """{"error":"bad request"}""")
    finally
      w.stop(); gw.stop(); model.stop()
  }

  test("the model server's key goes with each request, and several slots run at the same time") {
    val keys = java.util.concurrent.ConcurrentLinkedQueue[String]()
    val together = java.util.concurrent.CyclicBarrier(3) // opens only when three requests are in progress at once
    val model = Server.start("127.0.0.1", 0, Seq((prefix = "/v1/chat/completions", handler = ex =>
      keys.add(ex.header("Authorization").getOrElse("none"))
      together.await(10, java.util.concurrent.TimeUnit.SECONDS)
      ex.respond(200, "application/json", "{}"))))
    val (gw, _) = startGateway()
    val threeSlots = ToGateway.Hello(Protocol.Version, "m:1", "node01", "test gpu", 3).asInstanceOf[ToGateway.Hello]
    val w = WorkerLink.start(WorkerLink.Config(URI.create(s"ws://127.0.0.1:${gw.port}/modlypass/worker"), Some(workerKey),
      s"http://127.0.0.1:${model.port}", threeSlots, backendKey = Some("k1")), line => println(s"[worker] $line"))
    try
      assert(awaitReady(gw.port))
      val codes = java.util.concurrent.ConcurrentLinkedQueue[Int]()
      val clients = List.fill(3)(Thread.ofVirtual().start(() => codes.add(chat(gw.port).statusCode())))
      clients.foreach(_.join())
      assertEquals(codes.toArray.toList, List[Any](200, 200, 200))
      assertEquals(keys.toArray.toList, List[Any]("Bearer k1", "Bearer k1", "Bearer k1"))
    finally
      w.stop(); gw.stop(); model.stop()
  }

  test("a model server that is down gives 502") {
    val model = FakeModel()
    model.stop()
    val (gw, _) = startGateway()
    val w = link(gw.port, model)
    try
      assert(awaitReady(gw.port))
      assertEquals(chat(gw.port).statusCode(), 502)
    finally
      w.stop(); gw.stop()
  }

  test("a client that goes away stops the model server's reply") {
    val model = FakeModel()
    val (gw, _) = startGateway()
    val w = link(gw.port, model)
    try
      assert(awaitReady(gw.port))
      val reply = http.send(HttpRequest.newBuilder(URI.create(s"http://127.0.0.1:${gw.port}/modlypass/v1/chat/completions"))
        .POST(HttpRequest.BodyPublishers.ofString("""{"model":"m:1","stream":true,"messages":[{"role":"user","content":"slow"}]}""")).build(),
        HttpResponse.BodyHandlers.ofInputStream())
      val in = reply.body()
      in.read()
      in.close()
      assert(awaitTrue(5.seconds)(model.gone.get == 1L), "the model server kept streaming")
      assert(model.slowChunks.get < 200L)
    finally
      w.stop(); gw.stop(); model.stop()
  }

  test("the worker reconnects after the gateway restarts on the same port") {
    val model = FakeModel()
    val (gw1, _) = startGateway()
    val port = gw1.port
    val w = link(port, model)
    try
      assert(awaitTrue(5.seconds)(w.workerId.isDefined))
      gw1.stop()
      assert(awaitTrue(5.seconds)(w.workerId.isEmpty), "the worker did not notice")
      val (gw2, _) = startGateway(port)
      try
        assert(awaitTrue(10.seconds)(w.workerId.isDefined), "the worker did not reconnect")
        assert(awaitReady(port))
        assertEquals(chat(port).statusCode(), 200)
      finally gw2.stop()
    finally
      w.stop(); model.stop()
  }

  test("pings keep the connection; the JDK answers them with pongs by itself") {
    val model = FakeModel()
    val (gw, _) = startGateway(limits = WorkerHub.Limits(pingEvery = 100.millis, pongTimeout = 500.millis))
    val w = link(gw.port, model, pingTimeout = 1.second)
    try
      assert(awaitTrue(5.seconds)(w.workerId.isDefined))
      val id = w.workerId
      Thread.sleep(2000) // several ping rounds, longer than both timeouts
      assertEquals(w.workerId, id, "the connection was replaced")
      assert(health(gw.port).contains(""""workers":1"""))
    finally
      w.stop(); gw.stop(); model.stop()
  }

  test("a worker without a valid key keeps retrying and never counts as connected") {
    val model = FakeModel()
    val (gw, logFile) = startGateway()
    val w = link(gw.port, model, key = Some("mpw_wrong"))
    try
      Thread.sleep(1500)
      assertEquals(w.workerId, None)
      assert(health(gw.port).contains(""""workers":0"""))
      assert(Files.readString(logFile).contains("WORKER refused status=401"))
    finally
      w.stop(); gw.stop(); model.stop()
  }

  test("protocol 2: the real link reports its status, with served requests filled in") {
    val model = FakeModel()
    val logFile = Files.createTempDirectory("modlypass-gw").resolve("gateway.log")
    val gw = Gateway.serveWithHub(Gateway.Settings("127.0.0.1", 0, URI.create("http://127.0.0.1:1"), logFile, keysFile = store))
    val w = WorkerLink.start(
      WorkerLink.Config(URI.create(s"ws://127.0.0.1:${gw.running.port}/modlypass/worker"), Some(workerKey), model.url, hello,
        status = () => new ToGateway.Status(gpuUtilPercent = 12, model = "m:1"), statusEvery = 200.millis),
      line => println(s"[worker] $line"))
    try
      assert(awaitTrue(5.seconds)(gw.hub.views.headOption.flatMap(_.status).isDefined), "no status arrived")
      assertEquals(gw.hub.views.head.protocol, Protocol.Version)
      assert(awaitReady(gw.running.port))
      assertEquals(chat(gw.running.port).statusCode(), 200)
      assert(awaitTrue(5.seconds)(gw.hub.views.head.status.exists(s => s.served >= 1 && s.gpuUtilPercent == 12)),
        gw.hub.views.head.status)
    finally
      w.stop(); gw.running.stop(); model.stop()
  }

  test("protocol 2 link with an older gateway (version 1 only): no status is sent, everything else works") {
    val model = FakeModel()
    val logFile = Files.createTempDirectory("modlypass-gw").resolve("gateway.log")
    val gw = Gateway.serveWithHub(Gateway.Settings("127.0.0.1", 0, URI.create("http://127.0.0.1:1"), logFile, keysFile = store),
      WorkerHub.Limits(highestProtocol = 1))
    val w = WorkerLink.start(
      WorkerLink.Config(URI.create(s"ws://127.0.0.1:${gw.running.port}/modlypass/worker"), Some(workerKey), model.url, hello,
        statusEvery = 100.millis),
      line => println(s"[worker] $line"))
    try
      assert(awaitTrue(5.seconds)(w.workerId.isDefined))
      val id = w.workerId
      Thread.sleep(500) // several status periods: a status sent anyway would close the connection with 1002
      assertEquals(w.workerId, id, "the connection was replaced")
      assertEquals(gw.hub.views.head.protocol, 1)
      assertEquals(gw.hub.views.head.status, None)
      assertEquals(chat(gw.running.port).statusCode(), 200)
    finally
      w.stop(); gw.running.stop(); model.stop()
  }

  /** A link whose model is loaded when the test opens the latch, and a gateway that speaks up to this version. */
  def withLoadingLink(highestProtocol: Int)(f: (Gateway.Settings, WorkerHub, Int, WorkerLink.Running, java.util.concurrent.CountDownLatch, FakeModel) => Unit): Unit =
    val model = FakeModel()
    val logFile = Files.createTempDirectory("modlypass-gw").resolve("gateway.log")
    val settings = Gateway.Settings("127.0.0.1", 0, URI.create("http://127.0.0.1:1"), logFile, keysFile = store)
    val gw = Gateway.serveWithHub(settings, WorkerHub.Limits(highestProtocol = highestProtocol))
    val loaded = java.util.concurrent.CountDownLatch(1)
    val w = WorkerLink.start(
      WorkerLink.Config(URI.create(s"ws://127.0.0.1:${gw.running.port}/modlypass/worker"), Some(workerKey), model.url, hello,
        modelReady = loaded, statusEvery = 100.millis, maxBackoffSeconds = 1),
      line => println(s"[worker] $line"))
    try f(settings, gw.hub, gw.running.port, w, loaded, model)
    finally { w.stop(); gw.running.stop(); model.stop() }

  test("the link connects while the model is loading, and gets requests when it is ready, in the same connection") {
    withLoadingLink(highestProtocol = 3) { (_, hub, port, w, loaded, _) =>
      assert(awaitTrue(5.seconds)(hub.views.headOption.exists(_.status.isDefined)), "no status while the model is loading")
      val id = w.workerId
      assertEquals((hub.status.workers, hub.status.loading), (0, 1))
      assertEquals(chat(port).statusCode(), 503)
      loaded.countDown()
      assert(awaitReady(port), "the gateway was not told that the model is ready")
      assertEquals(chat(port).statusCode(), 200)
      assertEquals(w.workerId, id, "the connection was replaced")
    }
  }

  test("with a gateway that speaks only protocol 2 the link stays away until the model is ready") {
    withLoadingLink(highestProtocol = 2) { (_, hub, port, w, loaded, _) =>
      Thread.sleep(1500) // longer than the longest backoff
      assertEquals((w.workerId, hub.views), (None, Nil))
      loaded.countDown()
      assert(awaitReady(port), "the worker did not come back")
      assertEquals(hub.views.head.protocol, 2)
      assertEquals(w.workerId, Some("w2"), "it came back before the model was ready")
      assertEquals(chat(port).statusCode(), 200)
    }
  }

  test("a link that waits for the model can be stopped, whatever the gateway speaks") {
    for version <- List(2, 3) do
      withLoadingLink(highestProtocol = version) { (_, hub, _, w, _, _) =>
        Thread.sleep(500)
        val t0 = System.nanoTime()
        w.stop()
        assert(System.nanoTime() - t0 < 2.seconds.toNanos, "stop took too long")
        assert(awaitTrue(5.seconds)(hub.views.isEmpty), "the gateway still has the worker")
      }
  }

  test("stop closes normally and the gateway counts no worker") {
    val model = FakeModel()
    val (gw, _) = startGateway()
    val w = link(gw.port, model)
    try
      assert(awaitTrue(5.seconds)(w.workerId.isDefined))
      w.stop()
      assert(awaitTrue(5.seconds)(health(gw.port).contains(""""workers":0""")))
    finally
      gw.stop(); model.stop()
  }
}
