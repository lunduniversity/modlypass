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

  test("backend down: relay answers 502 and health 503") {
    val logFile = Files.createTempDirectory("modlypass-gw").resolve("gateway.log")
    val gw = Gateway.serve(Gateway.Settings("127.0.0.1", 0, URI.create("http://127.0.0.1:1"), logFile))
    try
      assertEquals(send(gw.port, "/modlypass/v1/chat/completions", "POST", "{}").statusCode(), 502)
      assertEquals(send(gw.port, "/modlypass/health").statusCode(), 503)
    finally gw.stop()
  }
}
