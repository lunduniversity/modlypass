import java.net.InetAddress
import org.eclipse.jetty.server.{Handler, HttpConfiguration, HttpConnectionFactory, Request, Response, ServerConnector}
import org.eclipse.jetty.io.Content
import org.eclipse.jetty.util.Callback
import org.eclipse.jetty.util.thread.QueuedThreadPool

/** A thin Scala facade over Jetty 12 with only what the gateway uses. No Jetty type appears
  * outside this file, so the gateway reads as plain Scala and another server would mean
  * rewriting this file only (PRD: Feature serverFacade, Design serverLib).
  *
  * Handlers are plain blocking functions that run on virtual threads. A handler gets an
  * Exchange, reads the request and sends exactly one reply: a whole text, a redirect, or a
  * stream that is written piece by piece.
  */
object Server {

  /** One request and its reply. Not thread-safe: used by the handler's own thread only. */
  final class Exchange private[Server] (request: Request, response: Response) {
    def method: String = request.getMethod
    def path: String = Request.getPathInContext(request)
    def rawQuery: Option[String] = Option(request.getHttpURI.getQuery)
    def header(name: String): Option[String] = Option(request.getHeaders.get(name))
    def remoteAddress: InetAddress = InetAddress.getByName(Request.getRemoteAddr(request))
    def readBody(): Array[Byte] = Content.Source.asInputStream(request).readAllBytes()

    /** A whole reply. For HEAD only the headers are sent. Returns the number of body bytes sent. */
    def respond(status: Int, contentType: String, body: String): Long =
      val bytes = body.getBytes(java.nio.charset.StandardCharsets.UTF_8)
      response.setStatus(status)
      response.getHeaders.put("Content-Type", contentType)
      response.getHeaders.put("Content-Length", bytes.length.toString)
      if method == "HEAD" then 0L
      else
        val out = Content.Sink.asOutputStream(response)
        out.write(bytes)
        out.close()
        bytes.length.toLong

    def redirect(status: Int, location: String): Unit =
      response.setStatus(status)
      response.getHeaders.put("Location", location)

    /** Start a reply of unknown length. Each write followed by flush reaches the client at once. */
    def startStream(status: Int, headers: Seq[(String, String)]): java.io.OutputStream =
      response.setStatus(status)
      headers.foreach((k, v) => response.getHeaders.put(k, v))
      Content.Sink.asOutputStream(response)
  }

  type Handler = Exchange => Unit

  /** A route: requests whose path starts with `prefix` go to `handler`; the longest prefix wins. */
  type Route = (prefix: String, handler: Handler)

  /** Pure: the route for a path, longest matching prefix first. */
  def routeFor(routes: Seq[Route], path: String): Option[Route] =
    routes.filter(r => path.startsWith(r.prefix)).maxByOption(_.prefix.length)

  final class Running private[Server] (jetty: org.eclipse.jetty.server.Server, connector: ServerConnector) {
    /** The port actually listened on (useful when started with port 0). */
    def port: Int = connector.getLocalPort
    def stop(): Unit = jetty.stop()
    /** Wait until the server stops. */
    def join(): Unit = jetty.join()
  }

  /** Start listening. `idleTimeoutMs` must exceed the longest silence in a reply, such as a
    * cold model load before the first token.
    */
  def start(bind: String, port: Int, routes: Seq[Route], idleTimeoutMs: Long = 10 * 60 * 1000): Running =
    val pool = QueuedThreadPool()
    pool.setName("gateway")
    pool.setVirtualThreadsExecutor(java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor())
    val jetty = org.eclipse.jetty.server.Server(pool)
    val config = HttpConfiguration()
    config.setSendServerVersion(false) // do not tell the world which server version runs
    val connector = ServerConnector(jetty, HttpConnectionFactory(config))
    connector.setHost(bind)
    connector.setPort(port)
    connector.setIdleTimeout(idleTimeoutMs)
    jetty.addConnector(connector)
    jetty.setHandler(new Handler.Abstract {
      override def handle(request: Request, response: Response, callback: Callback): Boolean =
        val ex = Exchange(request, response)
        routeFor(routes, ex.path) match
          case None => false // Jetty answers 404
          case Some(route) =>
            try
              route.handler(ex)
              callback.succeeded()
            catch case scala.util.control.NonFatal(e) => callback.failed(e)
            true
    })
    jetty.start()
    Running(jetty, connector)
}
