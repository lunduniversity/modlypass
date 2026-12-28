import java.net.URI
import java.net.http.{HttpClient, HttpRequest, HttpResponse, WebSocket}
import java.util.concurrent.{CompletionStage, CountDownLatch, TimeUnit}
import java.util.concurrent.atomic.AtomicReference
import scala.concurrent.duration.*
import scala.util.control.NonFatal
import Protocol.{RequestId, ToGateway, ToWorker}

/** The worker's side of PROTOCOL.md: connects out to the gateway over WebSocket, relays each
  * request to an OpenAI-compatible model server on this machine, streams the reply back, and
  * reconnects with backoff when the connection is lost (sequence 5).
  *
  * Depends only on the JDK, uPickle and the shared Protocol, so that it can later move to a
  * small library of its own. The rules (backoff, URL check) are pure, in LinkRules.
  *
  * Threads: the JDK delivers incoming messages on its own threads; each request runs on a
  * virtual thread; one sender thread writes all outgoing messages, because the JDK WebSocket
  * allows only one send at a time.
  */
object WorkerLink {

  final case class Config(
    gateway: URI,
    key: Option[String],
    backend: String,                  // e.g. http://127.0.0.1:11500, without a trailing slash
    hello: ToGateway.Hello,
    pingTimeout: FiniteDuration = 60.seconds,
    connectTimeout: FiniteDuration = 10.seconds,
    requestTimeout: FiniteDuration = 10.minutes,
    maxBackoffSeconds: Int = 60,
    // Version 2: what the worker reports about its node; the link fills in served and uptime.
    status: () => ToGateway.Status = () => new ToGateway.Status(), // `new` keeps the case's own type
    statusEvery: FiniteDuration = 30.seconds,
    backendKey: Option[String] = None, // the model server's own API key, sent on each request, never logged
    // Version 3: opens when the model server is ready. The link connects before that, so that the
    // gateway can show that a worker is on its way. Open from the start if nothing is to be awaited.
    modelReady: CountDownLatch = CountDownLatch(0)
  )

  private val startedAt = System.nanoTime()
  private val served = Concurrent.Counter()

  /** A running link. `stop` closes the connection normally (1000) and ends the reconnect loop. */
  final class Running private[WorkerLink] (thread: Thread, stopped: java.util.concurrent.atomic.AtomicBoolean, current: AtomicReference[WebSocket]) {
    @volatile private[WorkerLink] var connectedAs: Option[String] = None

    /** The id the gateway gave this worker, while connected. */
    def workerId: Option[String] = connectedAs

    /** Wait until the link has been stopped. */
    def join(): Unit = thread.join()

    def stop(): Unit =
      stopped.set(true)
      Option(current.get()).foreach { ws =>
        try ws.sendClose(1000, "worker stopping").get(5, TimeUnit.SECONDS)
        catch case NonFatal(_) => ws.abort()
      }
      thread.interrupt()
      thread.join(5000)
  }

  private val http: HttpClient = HttpClient.newBuilder()
    .connectTimeout(java.time.Duration.ofSeconds(10))
    .version(HttpClient.Version.HTTP_1_1)
    .build()

  /** Start connecting in the background. */
  def start(cfg: Config, log: String => Unit): Running =
    val stopped = java.util.concurrent.atomic.AtomicBoolean(false)
    val current = AtomicReference[WebSocket]()
    // The loop thread needs the Running object (to publish the worker id), and Running needs the
    // thread; a holder breaks the cycle.
    val holder = AtomicReference[Running]()
    val thread = Thread.ofVirtual().unstarted(() => loop(cfg, log, stopped, current, holder))
    val running = Running(thread, stopped, current)
    holder.set(running)
    thread.start()
    running

  private def loop(cfg: Config, log: String => Unit, stopped: java.util.concurrent.atomic.AtomicBoolean,
      current: AtomicReference[WebSocket], holder: AtomicReference[Running]): Unit =
    // Local mutation: the attempt counter of a reconnect loop.
    var attempt = 0
    var restartGraceUntil = 0L // nanoTime until which the gateway is taken to be restarting
    while !stopped.get() do
      val t0 = System.nanoTime()
      val (reason, gatewayRestarting, tooEarly) = session(cfg, log, current, holder)
      holder.get().connectedAs = None
      if tooEarly && !stopped.get() then
        log(s"$reason; connecting again when the model is ready")
        try cfg.modelReady.await() catch case _: InterruptedException => ()
        attempt = 0
      else if !stopped.get() then
        if System.nanoTime() - t0 > 60.seconds.toNanos then attempt = 0 // it worked for a while
        if gatewayRestarting then restartGraceUntil = System.nanoTime() + LinkRules.RestartGraceSeconds.seconds.toNanos
        attempt += 1
        val inGrace = System.nanoTime() < restartGraceUntil
        val delay = LinkRules.reconnectDelayMillis(attempt, scala.util.Random.nextDouble(), inGrace, cfg.maxBackoffSeconds)
        log(f"gateway connection ended ($reason); next attempt in ${delay / 1000.0}%.1f s")
        try Thread.sleep(delay) catch case _: InterruptedException => ()

  /** One request in progress. Cancelling closes the model server's reply, which ends the HTTP
    * request so the model server stops generating.
    */
  private final class Job {
    @volatile var cancelled = false
    @volatile private var body: java.io.InputStream = null

    def attach(in: java.io.InputStream): Unit =
      body = in
      if cancelled then closeQuietly(in)

    def cancel(): Unit =
      cancelled = true
      Option(body).foreach(closeQuietly)
  }

  private def closeQuietly(c: AutoCloseable): Unit = try c.close() catch case NonFatal(_) => ()

  /** One connection, from the upgrade until it ends. Returns why it ended, whether the gateway
    * said it is restarting (close code 1001), and whether it is too old to be told that the model
    * is not ready yet. */
  private def session(cfg: Config, log: String => Unit, current: AtomicReference[WebSocket],
      holder: AtomicReference[Running]): (reason: String, gatewayRestarting: Boolean, tooEarly: Boolean) =
    val outbox = Concurrent.Fifo[String]()
    val jobs = Concurrent.KeyValueStore[RequestId, Job]()
    val ended = CountDownLatch(1)
    val why = AtomicReference[String]("ended")
    val restarting = java.util.concurrent.atomic.AtomicBoolean(false)
    val tooEarly = java.util.concurrent.atomic.AtomicBoolean(false)
    @volatile var welcomed = false
    @volatile var lastPing = System.nanoTime()

    def end(reason: String): Unit =
      why.compareAndSet("ended", reason)
      ended.countDown()

    def send(m: ToGateway): Unit = outbox.tryPut(Protocol.encode(m))

    def relay(id: RequestId, method: String, path: String, body: ujson.Value, job: Job): Unit =
      try
        val publisher =
          if body == ujson.Null then HttpRequest.BodyPublishers.noBody()
          else HttpRequest.BodyPublishers.ofString(body.render())
        val builder = HttpRequest.newBuilder(URI.create(cfg.backend + path))
          .timeout(java.time.Duration.ofNanos(cfg.requestTimeout.toNanos))
          .header("Content-Type", "application/json")
        cfg.backendKey.foreach(k => builder.header("Authorization", s"Bearer $k"))
        val req = builder.method(method, publisher).build()
        val res = http.send(req, HttpResponse.BodyHandlers.ofInputStream())
        job.attach(res.body())
        if !job.cancelled then
          val contentType = res.headers().firstValue("Content-Type").orElse("application/octet-stream")
          send(ToGateway.Start(id, res.statusCode(), contentType))
          val reader = java.io.InputStreamReader(res.body(), java.nio.charset.StandardCharsets.UTF_8)
          val buf = new Array[Char](8192)
          // Local mutation: a read loop; the reader decodes UTF-8 across buffer boundaries.
          var n = reader.read(buf)
          while n >= 0 && !job.cancelled do
            if n > 0 then send(ToGateway.Chunk(id, String(buf, 0, n)))
            n = reader.read(buf)
          if !job.cancelled then
            send(ToGateway.End(id))
            served.inc()
      catch case NonFatal(e) =>
        // After cancel the gateway has forgotten the id, so nothing more is sent (rule 4).
        if !job.cancelled then send(ToGateway.Failed(id, s"model server unreachable or failed: ${e.getClass.getSimpleName}"))
      finally jobs.remove(id)

    def handle(text: String): Unit =
      Protocol.decodeToWorker(text) match
        case Left(_) =>
          Option(current.get()).foreach(_.sendClose(1002, "bad message"))
          end("the gateway sent a message this worker does not understand")
        case Right(ToWorker.Welcome(_, version)) if version < Protocol.ReadySince && cfg.modelReady.getCount > 0 =>
          // This gateway would send requests at once, and the model cannot answer them yet.
          tooEarly.set(true)
          Option(current.get()).foreach(_.sendClose(1000, "the model is not ready yet"))
          end(s"the gateway speaks only protocol $version")
        case Right(ToWorker.Welcome(workerId, version)) =>
          welcomed = true
          holder.get().connectedAs = Some(workerId)
          log(s"connected to the gateway as $workerId (protocol $version)")
          if version >= Protocol.StatusSince then
            Concurrent.run {
              try
                while ended.getCount > 0 do
                  val s = try cfg.status() catch case NonFatal(_) => new ToGateway.Status()
                  send(s.copy(served = served.get,
                    uptimeSeconds = (System.nanoTime() - startedAt) / 1000000000L))
                  ended.await(cfg.statusEvery.toMillis, TimeUnit.MILLISECONDS)
              catch case _: InterruptedException => ()
            }
          if version >= Protocol.ReadySince then
            Concurrent.run {
              // Local mutation: wait for the model, but not longer than the connection lasts.
              var ready = false
              while !ready && ended.getCount > 0 do ready = cfg.modelReady.await(200, TimeUnit.MILLISECONDS)
              if ready && ended.getCount > 0 then send(ToGateway.Ready())
            }
        case Right(ToWorker.Request(id, method, path, body)) =>
          if welcomed then
            val job = Job()
            jobs.put(id, job)
            Concurrent.run(relay(id, method, path, body, job))
        case Right(ToWorker.Cancel(id)) =>
          jobs.remove(id).foreach(_.cancel())

    val listener = new WebSocket.Listener {
      private val partial = StringBuilder()
      override def onOpen(ws: WebSocket): Unit = ws.request(1)
      override def onText(ws: WebSocket, data: CharSequence, last: Boolean): CompletionStage[?] =
        partial.append(data)
        if last then
          val text = partial.toString
          partial.clear()
          handle(text)
        ws.request(1)
        null
      override def onPing(ws: WebSocket, message: java.nio.ByteBuffer): CompletionStage[?] =
        lastPing = System.nanoTime()
        ws.request(1) // the JDK answers with a pong by itself
        null
      override def onClose(ws: WebSocket, code: Int, reason: String): CompletionStage[?] =
        if code == 1001 then restarting.set(true)
        end(s"closed by the gateway with $code${if reason.nonEmpty then s" ($reason)" else ""}")
        null
      override def onError(ws: WebSocket, error: Throwable): Unit =
        end(s"connection error: ${error.getClass.getSimpleName}")
    }

    val builder = http.newWebSocketBuilder().connectTimeout(java.time.Duration.ofNanos(cfg.connectTimeout.toNanos))
    cfg.key.foreach(k => builder.header("Authorization", s"Bearer $k"))
    val connected =
      try Right(builder.buildAsync(cfg.gateway, listener).get(cfg.connectTimeout.toSeconds + 5, TimeUnit.SECONDS))
      catch case NonFatal(e) => Left(describeConnectFailure(e))
    connected match
      case Left(reason) => (reason = reason, gatewayRestarting = false, tooEarly = false)
      case Right(ws) =>
        current.set(ws)
        send(cfg.hello) // hello first (rule 1)
        Concurrent.run {
          try
            while ended.getCount > 0 do
              outbox.takeWithin(500.millis).foreach(m => ws.sendText(m, true).get(30, TimeUnit.SECONDS))
          catch case NonFatal(e) => end(s"cannot send to the gateway: ${e.getClass.getSimpleName}")
        }
        Concurrent.run {
          while ended.getCount > 0 do
            Thread.sleep(1000)
            if System.nanoTime() - lastPing > cfg.pingTimeout.toNanos then end("no ping from the gateway in time")
        }
        try ended.await()
        catch case _: InterruptedException => end("worker stopping")
        // The connection is gone: stop everything in flight (sequence 5) and close what is left.
        jobs.snapshot.values.foreach(_.cancel())
        ws.abort()
        current.set(null)
        (reason = why.get(), gatewayRestarting = restarting.get(), tooEarly = tooEarly.get())

  /** A short, content-free reason, e.g. "refused by the gateway: HTTP 401". */
  def describeConnectFailure(e: Throwable): String =
    val cause = Iterator.iterate(e)(_.getCause).takeWhile(_ != null).toList
    cause.collectFirst { case h: java.net.http.WebSocketHandshakeException => h } match
      case Some(h) => s"refused by the gateway: HTTP ${h.getResponse.statusCode()}"
      case None => cause.lastOption.getOrElse(e) match
        case _: java.net.ConnectException | _: java.nio.channels.ClosedChannelException |
            _: java.net.http.HttpConnectTimeoutException =>
          "the gateway does not answer (down or restarting)"
        case root => s"cannot connect: ${root.getClass.getSimpleName}"
}
