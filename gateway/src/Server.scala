import java.net.{InetAddress, InetSocketAddress}
import scala.util.control.NonFatal
import org.eclipse.jetty.server.{Handler, HttpConfiguration, HttpConnectionFactory, Request, Response, ServerConnector}
import org.eclipse.jetty.io.Content
import org.eclipse.jetty.util.Callback
import org.eclipse.jetty.util.thread.QueuedThreadPool
import org.eclipse.jetty.websocket.api.{Session, Callback as WsCallback}
import org.eclipse.jetty.websocket.api.annotations.{OnWebSocketClose, OnWebSocketError, OnWebSocketMessage, OnWebSocketOpen, OnWebSocketPong, WebSocket as WebSocketAnnotation}
import org.eclipse.jetty.websocket.server.{ServerWebSocketContainer, WebSocketUpgradeHandler}

/** A thin Scala facade over Jetty 12 with only what the gateway uses. No Jetty type appears
  * outside this file, so the gateway reads as plain Scala and another server would mean
  * rewriting this file only (PRD: Feature serverFacade, Design serverLib).
  *
  * HTTP handlers are plain blocking functions that run on virtual threads. A handler gets an
  * Exchange, reads the request and sends exactly one reply: a whole text, a redirect, or a
  * stream that is written piece by piece.
  *
  * WebSocket endpoints are accepted or refused at the upgrade, then get callbacks for open,
  * text, pong and close. Callbacks should return quickly; the next message is delivered after.
  */
object Server {

  /** One request and its reply. Not thread-safe: used by the handler's own thread only. */
  final class Exchange private[Server] (request: Request, response: Response) {
    @volatile private var gone = false
    request.addFailureListener(_ => gone = true)

    def method: String = request.getMethod
    def path: String = Request.getPathInContext(request)
    def rawQuery: Option[String] = Option(request.getHttpURI.getQuery)
    def header(name: String): Option[String] = Option(request.getHeaders.get(name))
    def remoteAddress: InetAddress = InetAddress.getByName(Request.getRemoteAddr(request))
    def readBody(): Array[Byte] = Content.Source.asInputStream(request).readAllBytes()

    /** True if the client has closed the connection. Jetty does not tell while a handler is busy,
      * so this looks at the connection itself, without waiting. Call it only when the whole body has
      * been read. A client that sends its next request before this reply (HTTP pipelining, which
      * neither browsers, coding agents nor reverse proxies do) would lose a byte here, so its
      * connection is closed instead.
      */
    def clientGone: Boolean =
      if !gone then
        val end = request.getConnectionMetaData.getConnection.getEndPoint
        try
          val none = java.nio.ByteBuffer.allocate(1)
          none.limit(0) // empty, with room for one byte, as Jetty's fill wants it
          val n = end.fill(none)
          if n > 0 then end.close()
          gone = n != 0
        catch case _: java.io.IOException => gone = true
      gone

    /** A whole reply. For HEAD only the headers are sent. Returns the number of body bytes sent. */
    def respond(status: Int, contentType: String, body: String, headers: Seq[(String, String)] = Nil): Long =
      val bytes = body.getBytes(java.nio.charset.StandardCharsets.UTF_8)
      response.setStatus(status)
      headers.foreach((k, v) => response.getHeaders.add(k, v))
      response.getHeaders.put("Content-Type", contentType)
      response.getHeaders.put("Content-Length", bytes.length.toString)
      if method == "HEAD" then 0L
      else
        val out = Content.Sink.asOutputStream(response)
        out.write(bytes)
        out.close()
        bytes.length.toLong

    def redirect(status: Int, location: String, headers: Seq[(String, String)] = Nil): Unit =
      response.setStatus(status)
      headers.foreach((k, v) => response.getHeaders.add(k, v))
      response.getHeaders.put("Location", location)

    /** Start a reply of unknown length. The status and headers are sent at once, so the client
      * knows the reply has started even if the first piece takes long (a model loading). Each
      * write followed by flush reaches the client at once.
      */
    def startStream(status: Int, headers: Seq[(String, String)]): java.io.OutputStream =
      response.setStatus(status)
      headers.foreach((k, v) => response.getHeaders.put(k, v))
      val out = Content.Sink.asOutputStream(response)
      out.flush()
      out
  }

  type Handler = Exchange => Unit

  /** A route: requests whose path starts with `prefix` go to `handler`; the longest prefix wins. */
  type Route = (prefix: String, handler: Handler)

  /** Pure: the route for a path, longest matching prefix first. */
  def routeFor(routes: Seq[Route], path: String): Option[Route] =
    routes.filter(r => path.startsWith(r.prefix)).maxByOption(_.prefix.length)

  // ---------- WebSocket ----------

  /** What is known about a WebSocket upgrade request before it is accepted. */
  final class Upgrade private[Server] (request: Request) {
    def remoteAddress: InetAddress = InetAddress.getByName(Request.getRemoteAddr(request))
    def header(name: String): Option[String] = Option(request.getHeaders.get(name))
  }

  /** One open WebSocket. Safe to use from several threads; `send` blocks until the message is
    * written and returns false if it could not be.
    */
  final class WebSocket private[Server] (session: Session) {
    private val sendLock = new Object

    def send(text: String): Boolean =
      sendLock.synchronized {
        try
          WsCallback.Completable.`with`(c => session.sendText(text, c)).get(30, java.util.concurrent.TimeUnit.SECONDS)
          true
        catch case NonFatal(_) => false
      }

    def ping(): Unit = session.sendPing(java.nio.ByteBuffer.allocate(0), WsCallback.NOOP)
    def close(code: Int, reason: String): Unit = session.close(code, reason, WsCallback.NOOP)
    def isOpen: Boolean = session.isOpen
    def remoteAddress: Option[InetAddress] = session.getRemoteSocketAddress match
      case a: InetSocketAddress => Option(a.getAddress)
      case _ => None
  }

  /** Callbacks for one WebSocket connection. */
  trait Endpoint {
    def onOpen(ws: WebSocket): Unit
    def onText(text: String): Unit
    def onPong(): Unit = ()
    def onClose(code: Int, reason: String): Unit
  }

  /** A WebSocket route: an exact path, and a decision at the upgrade: an HTTP status to refuse
    * with, or the endpoint that handles the connection.
    */
  type WebSocketRoute = (path: String, accept: Upgrade => Either[Int, Endpoint])

  /** Connects Jetty's callbacks to an Endpoint. Uses Jetty's annotations rather than its
    * Session.Listener interface: Scala generates forwarders for the interface's default
    * methods, which Jetty then reads as conflicting frame and ping handlers.
    * Binary frames are a protocol error (PROTOCOL.md) and close the connection with 1002.
    */
  @WebSocketAnnotation
  final class JettyAdapter(ep: Endpoint) {
    @volatile private var session: Session = null

    @OnWebSocketOpen def onOpen(s: Session): Unit =
      session = s
      ep.onOpen(WebSocket(s))

    @OnWebSocketMessage def onText(text: String): Unit = ep.onText(text)

    @OnWebSocketMessage def onBinary(payload: java.nio.ByteBuffer, callback: WsCallback): Unit =
      callback.succeed()
      if session != null then session.close(1002, "binary frames are not allowed", WsCallback.NOOP)

    @OnWebSocketPong def onPong(payload: java.nio.ByteBuffer): Unit = ep.onPong()

    @OnWebSocketClose def onClose(code: Int, reason: String): Unit = ep.onClose(code, reason)

    @OnWebSocketError def onError(cause: Throwable): Unit = () // onClose follows
  }

  // ---------- start ----------

  final class Running private[Server] (jetty: org.eclipse.jetty.server.Server, connector: ServerConnector) {
    /** The port actually listened on (useful when started with port 0). */
    def port: Int = connector.getLocalPort
    private val stopHooks = java.util.concurrent.CopyOnWriteArrayList[() => Unit]()

    /** Run `hook` first when the server is stopped, e.g. to close WebSockets with a proper code. */
    def addStopHook(hook: () => Unit): Unit = stopHooks.add(hook)

    def stop(): Unit =
      stopHooks.forEach(h => try h() catch case NonFatal(_) => ())
      jetty.stop()
    /** Wait until the server stops. */
    def join(): Unit = jetty.join()
  }

  /** Start listening. `idleTimeoutMs` must exceed the longest silence in an HTTP reply, such as
    * a cold model load before the first token. WebSocket messages may be up to
    * `maxMessageBytes`; larger ones close the connection with 1009.
    */
  def start(
    bind: String,
    port: Int,
    routes: Seq[Route],
    webSockets: Seq[WebSocketRoute] = Nil,
    idleTimeoutMs: Long = 10 * 60 * 1000,
    maxMessageBytes: Long = 16L * 1024 * 1024,
    webSocketIdleTimeoutMs: Long = 90 * 1000
  ): Running =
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

    val httpHandler = new Handler.Abstract {
      override def handle(request: Request, response: Response, callback: Callback): Boolean =
        val ex = Exchange(request, response)
        routeFor(routes, ex.path) match
          case None => false // Jetty answers 404
          case Some(route) =>
            try
              route.handler(ex)
              callback.succeeded()
            catch case NonFatal(e) => callback.failed(e)
            true
    }

    val upgrades = WebSocketUpgradeHandler.from(jetty, (c: ServerWebSocketContainer) => {
      c.setMaxTextMessageSize(maxMessageBytes)
      c.setIdleTimeout(java.time.Duration.ofMillis(webSocketIdleTimeoutMs))
      webSockets.foreach { r =>
        c.addMapping(r.path, (req, res, cb) =>
          r.accept(Upgrade(req)) match
            case Left(status) =>
              Response.writeError(req, res, cb, status)
              null
            case Right(ep) => JettyAdapter(ep)
        )
      }
    })
    upgrades.setHandler(httpHandler)
    jetty.setHandler(upgrades)
    jetty.start()
    Running(jetty, connector)
}
