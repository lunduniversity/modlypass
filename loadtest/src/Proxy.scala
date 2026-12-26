package loadtest

import com.sun.net.httpserver.{HttpExchange, HttpServer}
import java.net.{InetSocketAddress, StandardProtocolFamily, URI, UnixDomainSocketAddress}
import java.net.http.{HttpClient, HttpRequest, HttpResponse}
import java.nio.channels.{ServerSocketChannel, SocketChannel}

/** Between the containers and the gateway: adds the API key, which the containers never see, sets
  * what every request must have, and records times and token counts. A request's path is
  * /<token>/<session>/v1/...; the random token keeps other users of this machine out. */
final class Proxy(gateway: String, key: Option[String], thinking: Boolean, onRecord: Record => Unit) {
  val token: String = java.util.UUID.randomUUID().toString
  @volatile var stage: String = "-"
  /** True while the driver ends a stage: replies that break then are "cut", not failures. */
  @volatile var ending: Boolean = false

  private val client = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
    .connectTimeout(java.time.Duration.ofSeconds(10)).build()
  private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
  server.setExecutor(java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor())
  server.createContext("/", ex => try handle(ex) finally ex.close())
  server.start()
  val port: Int = server.getAddress.getPort

  def baseUrl(session: String, port: Int = port): String = s"http://127.0.0.1:$port/$token/$session/v1"

  private def handle(ex: HttpExchange): Unit = ex.getRequestURI.getPath.split("/", 4) match
    case Array("", `token`, session, rest) if rest.startsWith("v1/") => relay(ex, session, rest)
    case _ => ex.sendResponseHeaders(404, -1)

  private def relay(ex: HttpExchange, session: String, rest: String): Unit = {
    val myStage = stage
    val startMs = System.currentTimeMillis()
    val t0 = System.nanoTime()
    def ms = (System.nanoTime() - t0) / 1000000
    val chat = rest == "v1/chat/completions"
    var status = 0; var first = -1L; var tail = ""; var end = "broken"
    try {
      val body = ex.getRequestBody.readAllBytes()
      val out = if chat then Proxy.prepare(body, thinking) else body
      val b = HttpRequest.newBuilder(URI.create(s"$gateway/$rest")).timeout(java.time.Duration.ofMinutes(15))
        .header("Content-Type", "application/json")
        .method(ex.getRequestMethod, if out.isEmpty then HttpRequest.BodyPublishers.noBody() else HttpRequest.BodyPublishers.ofByteArray(out))
      key.foreach(k => b.header("Authorization", s"Bearer $k"))
      val res = client.send(b.build(), HttpResponse.BodyHandlers.ofInputStream())
      status = res.statusCode()
      res.headers().firstValue("Content-Type").ifPresent(ct => ex.getResponseHeaders.set("Content-Type", ct))
      ex.sendResponseHeaders(status, 0)
      val in = res.body(); val to = ex.getResponseBody
      val buf = new Array[Byte](8192)
      var n = in.read(buf)
      while n >= 0 do
        if n > 0 then
          if first < 0 then first = ms
          tail = (tail + String(buf, 0, n, "UTF-8")).takeRight(4096)
          to.write(buf, 0, n); to.flush()
        n = in.read(buf)
      end = if !tail.contains("data:") || tail.contains("[DONE]") then "done" else "no-done"
    } catch case e: java.io.IOException => end = e.getClass.getSimpleName
    finally if chat then
      val u = Stats.usage(tail)
      onRecord(Record(myStage, session, startMs, status, math.max(first, 0), ms, u.prompt, u.completion,
        if end != "done" && (ending || stage != myStage) then "cut" else end))
      if status != 200 && status != 0 then println(s"[loadtest] $session HTTP $status: ${tail.take(300)}")
  }

  /** Accept connections on a Unix socket and pass them on to this proxy. */
  def listenOn(socket: os.Path): AutoCloseable = {
    val s = ServerSocketChannel.open(StandardProtocolFamily.UNIX).bind(UnixDomainSocketAddress.of(socket.toNIO))
    Thread.ofVirtual().start { () =>
      try while true do
        val in = s.accept()
        val out = SocketChannel.open(InetSocketAddress("127.0.0.1", port))
        Thread.ofVirtual().start(() => Forward.copy(in, out))
        Thread.ofVirtual().start(() => Forward.copy(out, in))
      catch case _: java.io.IOException => ()
    }
    s
  }

  def stop(): Unit = server.stop(0)
}

object Proxy {
  /** Pure: ask for token counts in streams, and set thinking on or off. OpenCode sends reasoning_effort
    * in some requests; with thinking off vLLM refuses that as a conflict (HTTP 400), so it is dropped. */
  def prepare(body: Array[Byte], thinking: Boolean): Array[Byte] =
    val j = ujson.read(body)
    if j.obj.get("stream").exists(_.bool) then j("stream_options") = ujson.Obj("include_usage" -> true)
    j("chat_template_kwargs") = ujson.Obj("enable_thinking" -> thinking)
    if !thinking then j.obj.remove("reasoning_effort")
    ujson.writeToByteArray(j)
}
