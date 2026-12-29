import java.net.URI
import java.net.http.{HttpClient, HttpRequest, HttpResponse}
import java.nio.file.Files

/** The whole gateway in-process: a fake OpenAI-compatible backend (served by the same facade),
  * the gateway in front of it, and a client. No GPU or model server needed.
  */
class GatewayRelayTest extends munit.FunSuite {

  val client: HttpClient = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build()

  val sse: List[String] = List(
    """data: {"choices":[{"delta":{"content":"Hel"}}]}""",
    """data: {"choices":[{"delta":{"content":"lo"}}]}""",
    """data: {"choices":[],"usage":{"prompt_tokens":12,"completion_tokens":2}}""",
    "data: [DONE]"
  )

  val backendRoutes: Seq[Server.Route] = Seq(
    (prefix = "/v1/models", handler = ex => ex.respond(200, "application/json", """{"data":[]}""")),
    (prefix = "/v1/chat/completions", handler = ex =>
      ex.readBody()
      val out = ex.startStream(200, Seq("Content-Type" -> "text/event-stream"))
      sse.foreach { line => out.write((line + "\n\n").getBytes("UTF-8")); out.flush() }
    )
  )

  def send(port: Int, path: String, method: String = "GET", body: String = ""): HttpResponse[String] =
    val pub = if body.isEmpty then HttpRequest.BodyPublishers.noBody() else HttpRequest.BodyPublishers.ofString(body)
    client.send(HttpRequest.newBuilder(URI.create(s"http://127.0.0.1:$port$path"))
      .header("Content-Type", "application/json").method(method, pub).build(), HttpResponse.BodyHandlers.ofString())

  test("relay streams the backend's reply, and the log has metadata and token counts but no content") {
    val backend = Server.start("127.0.0.1", 0, backendRoutes)
    val logFile = Files.createTempDirectory("modlypass-gw").resolve("gateway.log")
    val gw = Gateway.serve(Gateway.Settings("127.0.0.1", 0, URI.create(s"http://127.0.0.1:${backend.port}"), logFile))
    try
      val res = send(gw.port, "/modlypass/v1/chat/completions", "POST",
        """{"model":"m:1","stream":true,"messages":[{"role":"user","content":"secret prompt"}]}""")
      assertEquals(res.statusCode(), 200)
      assertEquals(res.headers().firstValue("Content-Type").orElse(""), "text/event-stream")
      assertEquals(res.body(), sse.map(_ + "\n\n").mkString)

      val log = Files.readString(logFile)
      assert(log.contains("POST /modlypass/v1/chat/completions status=200"), log)
      assert(log.contains("model=m:1 stream=true prompt_tokens=12 completion_tokens=2"), log)
      assert(!log.contains("secret prompt"))
      assert(!log.contains("Hel"))

      assertEquals(send(gw.port, "/modlypass/health").statusCode(), 200)
      assertEquals(send(gw.port, "/modlypass/").statusCode(), 200)
      assertEquals(send(gw.port, "/").headers().firstValue("Location").orElse(""), "/modlypass/")
      assertEquals(send(gw.port, "/nothing").statusCode(), 404)
      assertEquals(send(gw.port, "/modlypass/v1/../x").statusCode() / 100, 4)
    finally
      gw.stop()
      backend.stop()
  }

  test("settings for OpenCode: with the public address, without a key, and only over HTTPS") {
    val log = Files.createTempDirectory("modlypass-gw").resolve("gateway.log")
    val settings = Gateway.Settings("127.0.0.1", 0, URI.create("http://127.0.0.1:1"), log, publicUrl = Some("https://gw.example/modlypass"))
    def on[A](s: Gateway.Settings)(use: Int => A): A =
      val gw = Gateway.serve(s)
      try use(gw.port) finally gw.stop()
    def get(port: Int, proto: String) = client.send(HttpRequest.newBuilder(URI.create(s"http://127.0.0.1:$port/modlypass/opencode.json"))
      .header("X-Forwarded-Proto", proto).build(), HttpResponse.BodyHandlers.ofString())
    on(settings.copy(trustedProxy = Some("127.0.0.1"))) { port =>
      val res = get(port, "https")
      assertEquals((res.statusCode(), res.headers().firstValue("Content-Type").orElse("")), (200, "application/json"))
      assert(res.body().contains("https://gw.example/modlypass/v1"), res.body())
      assertEquals(get(port, "http").statusCode(), 403)
      assertEquals(send(port, "/modlypass/opencode.json", "POST", "{}").statusCode(), 405)
      assertEquals(send(port, "/modlypass/opencode.jsonx").statusCode(), 404)
    }
    on(settings.copy(publicUrl = None))(port => assertEquals(send(port, "/modlypass/opencode.json").statusCode(), 404))
  }

  test("through the reverse proxy the API needs HTTPS and a valid API key; the log names the key, never shows it") {
    val backend = Server.start("127.0.0.1", 0, backendRoutes)
    val dir = Files.createTempDirectory("modlypass-gw")
    val keys = dir.resolve("keys")
    val key = KeyStore.create(keys, Keys.Kind.Api, "student01").toOption.get
    val workerKey = KeyStore.create(keys, Keys.Kind.Worker, "w").toOption.get
    // The test client connects from loopback, so loopback plays the reverse proxy here.
    val settings = Gateway.Settings("127.0.0.1", 0, URI.create(s"http://127.0.0.1:${backend.port}"), dir.resolve("gateway.log"),
      keysFile = keys, trustedProxy = Some("127.0.0.1"))
    val gw = Gateway.serve(settings)
    def post(headers: (String, String)*): HttpResponse[String] =
      val b = HttpRequest.newBuilder(URI.create(s"http://127.0.0.1:${gw.port}/modlypass/v1/chat/completions"))
        .header("Content-Type", "application/json")
      headers.foreach((k, v) => b.header(k, v))
      client.send(b.POST(HttpRequest.BodyPublishers.ofString("""{"model":"m:1","stream":true}""")).build(),
        HttpResponse.BodyHandlers.ofString())
    val https = "X-Forwarded-Proto" -> "https"
    val fwd = "X-Forwarded-For" -> "198.51.100.7"
    try
      assertEquals(post(https, fwd, "Authorization" -> s"Bearer $key").statusCode(), 200)
      assertEquals(post(https, fwd).statusCode(), 401)
      assertEquals(post(https, fwd, "Authorization" -> "Bearer mpk_wrong").statusCode(), 401)
      assert(post(https, fwd, "Authorization" -> s"Bearer ${key.dropRight(1)}").body().contains("mistyped API key"))
      val typed = "mpk_" + key.drop(4).toLowerCase.filterNot(_ == '-')
      assertNotEquals(post(https, fwd, "Authorization" -> s"Bearer $typed").statusCode(), 401)
      assertEquals(post(https, fwd, "Authorization" -> s"Bearer $workerKey").statusCode(), 401)
      assertEquals(post(fwd, "Authorization" -> s"Bearer $key").statusCode(), 403) // not HTTPS
      KeyStore.revoke(keys, Keys.Kind.Api, "student01")
      assertEquals(post(https, fwd, "Authorization" -> s"Bearer $key").statusCode(), 401)

      val log = Files.readString(dir.resolve("gateway.log"))
      assert(log.contains("status=200") && log.contains("from=198.51.100.7 user=student01"), log)
      assert(!log.contains(key) && !log.contains(workerKey), "keys never reach the log")
    finally
      gw.stop()
      backend.stop()
  }

  test("on loopback (the teacher's tunnel) no key is needed, but a wrong API key is refused") {
    val backend = Server.start("127.0.0.1", 0, backendRoutes)
    val dir = Files.createTempDirectory("modlypass-gw")
    val gw = Gateway.serve(Gateway.Settings("127.0.0.1", 0, URI.create(s"http://127.0.0.1:${backend.port}"),
      dir.resolve("gateway.log"), keysFile = dir.resolve("keys")))
    def post(auth: Option[String]): Int =
      val b = HttpRequest.newBuilder(URI.create(s"http://127.0.0.1:${gw.port}/modlypass/v1/chat/completions"))
      auth.foreach(a => b.header("Authorization", a))
      client.send(b.POST(HttpRequest.BodyPublishers.ofString("{}")).build(), HttpResponse.BodyHandlers.ofString()).statusCode()
    try
      assertEquals(post(None), 200)
      assertEquals(post(Some("Bearer none")), 200) // clients that need some key text, e.g. OpenCode's "none"
      assertEquals(post(Some("Bearer mpk_wrong")), 401)
    finally
      gw.stop()
      backend.stop()
  }

  test("no worker and no backend: relay answers 503 with a message a student understands, and health 503") {
    val logFile = Files.createTempDirectory("modlypass-gw").resolve("gateway.log")
    val gw = Gateway.serve(Gateway.Settings("127.0.0.1", 0, URI.create("http://127.0.0.1:1"), logFile))
    try
      for res <- List(send(gw.port, "/modlypass/v1/chat/completions", "POST", "{}"), send(gw.port, "/modlypass/v1/models")) do
        assertEquals(res.statusCode(), 503)
        assertEquals(ujson.read(res.body())("error").str, Gateway.NoModel)
        assert(!res.body().contains("Exception"))
      assertEquals(send(gw.port, "/modlypass/health").statusCode(), 503)
    finally gw.stop()
  }
}
