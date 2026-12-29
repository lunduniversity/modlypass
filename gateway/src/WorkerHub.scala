import java.util.concurrent.locks.ReentrantLock
import scala.concurrent.duration.*
import Protocol.{RequestId, ToGateway, ToWorker}
import Routing.{Admission, KeyName, Load, Waiting, WorkerId}

/** The gateway's side of the worker connections (PROTOCOL.md; PRD: workerRouting,
  * requestCancel): accepts workers over WebSocket, hands out their slots to requests in
  * turn between API keys (Routing.nextInLine), and passes each request's replies back as events.
  *
  * Threads: WebSocket callbacks deliver messages; each client request runs on its own virtual
  * thread and waits in `acquire` for a slot, then reads its events. The worker list and the
  * queue of waiting requests are guarded by one lock.
  */
final class WorkerHub(limits: WorkerHub.Limits = WorkerHub.Limits(), log: String => Unit = _ => ()) {
  import WorkerHub.*

  private val lock = ReentrantLock()
  private val changed = lock.newCondition()
  // Guarded by lock:
  private val workers = scala.collection.mutable.LinkedHashMap.empty[WorkerId, Worker]
  private var queue = Vector.empty[Waiting] // oldest first
  private var inFlight = Map.empty[KeyName, Int] // only keys with at least one
  private var lastTurn = Map.empty[KeyName, Long] // at most one entry per key in the key store
  private var turns = 0L
  private var used = Map.empty[KeyName, Cost.Used] // as lastTurn

  private val tickets = Concurrent.Counter()
  private val workerNumbers = Concurrent.Counter()
  private val requestIds = Concurrent.Counter()

  private def locked[A](body: => A): A =
    lock.lock()
    try body
    finally lock.unlock()

  /** Workers that take requests, workers that are loading their model, and waiting requests, for the health check. */
  def status: (workers: Int, loading: Int, waiting: Int) = locked {
    val ready = workers.values.count(_.isReady)
    (workers = ready, loading = workers.size - ready, waiting = queue.size)
  }

  /** What the admin page shows about each connected worker (no keys, no content). */
  def views: List[WorkerView] = locked(workers.values.toList.map(w =>
    WorkerView(w.id, w.hello, w.protocol, w.keyName, w.from, w.connectedAt, w.busy, w.latest.map(_.status), w.latest.map(_.at), w.readyAt)))

  /** Only workers that are ready: one that loads its model gets no requests (PROTOCOL.md rule 1). */
  private def loads: List[Load] = workers.values.filter(_.isReady).map(w => Load(w.id, math.min(w.hello.slots, limits.maxSlotsPerWorker), w.busy)).toList

  private def take(id: WorkerId, key: KeyName): Slot =
    val w = workers(id)
    w.busy += 1
    inFlight += key -> (inFlight.getOrElse(key, 0) + 1)
    turns += 1
    lastTurn += key -> turns
    Slot(w, key)

  /** The worker for this waiting request, if one is free and it is the request's turn. */
  private def turnFor(me: Waiting): Option[WorkerId] =
    Routing.chooseWorker(loads).filter { _ =>
      val time = seconds
      val usedNow = used.map((key, u) => key -> u.now(time, halfLife))
      Routing.nextInLine(queue, inFlight, lastTurn, limits.maxPerKey, usedNow).contains(me)
    }

  private def seconds: Double = System.nanoTime() / 1e9
  private val halfLife: Double = limits.usageHalfLife.toMillis / 1000.0

  /** Count what a request cost against its key. Call it before `release`, so that it counts when the
    * free slot is given to the next one. */
  def charge(key: KeyName, cost: Double): Unit = locked {
    used += key -> used.getOrElse(key, Cost.Nothing).plus(cost, seconds, halfLife)
  }

  /** The gateway is stopping: close every worker connection with 1001 (PROTOCOL.md, sequence 5). */
  def shutdown(): Unit =
    val all = locked(workers.values.toList)
    all.foreach(w => w.ws.close(1001, "gateway restarting"))

  // ---------- the relay's side ----------

  /** A slot on a worker for a request with this API key, waiting for its turn if none is free or
    * the key has its most in flight. The caller must `release` it. */
  def acquire(key: KeyName, clientGone: () => Boolean): Either[Refusal, Slot] = locked {
    val me = Waiting(tickets.inc(), key)
    val before = queue
    queue = queue :+ me
    try
      Routing.admit(workers.values.count(_.isReady), turnFor(me).isDefined, before.size, limits.maxWaiting,
          key.isDefined, before.count(_.key == key), limits.maxWaitingPerKey) match
        case Admission.NoWorker => Left(Refusal.NoWorker)
        case Admission.Busy => Left(Refusal.Busy)
        case Admission.KeyBusy => Left(Refusal.KeyBusy)
        case Admission.Go | Admission.Wait => await(me, clientGone)
    finally
      queue = queue.filter(_ != me)
      changed.signalAll() // the next in line may go now
  }

  /** Wait in the queue until it is this request's turn. Called with the lock held; waiting releases it. */
  private def await(me: Waiting, clientGone: () => Boolean): Either[Refusal, Slot] =
    val deadline = System.nanoTime() + limits.maxWait.toNanos
    // Local mutation: a wait loop on a condition, the standard shape for this.
    var result: Option[Either[Refusal, Slot]] = None
    while result.isEmpty do
      result = if clientGone() then Some(Left(Refusal.ClientGone)) else turnFor(me) match
        case Some(id) => Some(Right(take(id, me.key)))
        case None =>
          val left = deadline - System.nanoTime()
          if left <= 0 then Some(Left(Refusal.TimedOut))
          else
            changed.await(math.min(left, 1.second.toNanos), java.util.concurrent.TimeUnit.NANOSECONDS)
            None
    result.get

  /** Give the slot back. Safe to call more than once: only the first call counts, so a slot can be
    * freed early (a client that stopped reading) and again when the handler finishes.
    */
  def release(slot: Slot): Unit =
    if slot.released.compareAndSet(false, true) then locked {
      slot.worker.busy -= 1
      inFlight = inFlight.updatedWith(slot.key)(_.map(_ - 1).filter(_ > 0))
      changed.signalAll()
    }

  /** Send a request to the worker; its replies arrive as events in the returned queue. */
  def submit(slot: Slot, method: String, path: String, body: ujson.Value): (id: RequestId, events: Concurrent.Fifo[Event]) =
    val w = slot.worker
    val id = requestIds.inc()
    // Bounded: a client that reads more slowly than the model writes must not fill the memory.
    val events = Concurrent.Fifo[Event](limits.maxBufferedEvents)
    w.inFlight.put(id, InFlight(events, slot))
    if w.gone || !w.ws.send(Protocol.encode(ToWorker.Request(id, method, path, body))) then
      w.inFlight.remove(id)
      events.tryPut(Event.Lost)
    (id = id, events = events)

  /** The client went away: tell the worker to stop, and forget the id (PROTOCOL.md rule 4). */
  def cancel(w: Worker, id: RequestId): Unit =
    if w.inFlight.remove(id).isDefined && !w.gone then w.ws.send(Protocol.encode(ToWorker.Cancel(id)))

  /** Forget an id whose reply ended on the gateway's side, for example after a timeout. */
  def forget(w: Worker, id: RequestId): Unit = w.inFlight.remove(id)

  // ---------- the workers' side ----------

  /** The callbacks for one worker connection, accepted with the worker key named `keyName`. */
  def endpoint(keyName: String = "-", from: String = "-"): Server.Endpoint = new Server.Endpoint {
    @volatile private var ws: Server.WebSocket = null
    @volatile private var me: Option[Worker] = None

    def onOpen(socket: Server.WebSocket): Unit =
      ws = socket
      Concurrent.run {
        Thread.sleep(limits.helloWithin.toMillis)
        if me.isEmpty && ws.isOpen then ws.close(1008, "no hello in time")
      }

    def onText(text: String): Unit =
      Protocol.decodeToGateway(text) match
        case Left(_) => ws.close(1002, "bad message")
        case Right(h: ToGateway.Hello) =>
          if me.isDefined then ws.close(1002, "hello sent twice") else welcome(h)
        case Right(m) =>
          me match
            case None => ws.close(1002, "hello must come first")
            case Some(w) if !Protocol.allowedIn(w.protocol, m) => ws.close(1002, s"not in protocol version ${w.protocol}")
            case Some(w) => deliver(w, m)

    override def onPong(): Unit = me.foreach(_.lastPong = System.nanoTime())

    def onClose(code: Int, reason: String): Unit = me.foreach(w => lost(w, s"closed with $code"))

    private def welcome(h: ToGateway.Hello): Unit =
      (Protocol.negotiate(h.protocol, Protocol.LowestVersion, limits.highestProtocol), Routing.checkSlots(h.slots)) match
        case (None, _) => ws.close(4000, s"accepted protocol versions: ${Protocol.LowestVersion} to ${limits.highestProtocol}")
        case (_, Left(m)) => ws.close(1002, m)
        case (Some(v), Right(_)) =>
          val w = Worker(s"w${workerNumbers.inc()}", h, ws, v, keyName, from)
          // Welcome first: no request may reach the worker before it (PROTOCOL.md rule 1).
          if ws.send(Protocol.encode(ToWorker.Welcome(w.id, v))) then
            me = Some(w)
            locked {
              if !w.gone then workers(w.id) = w // it may have closed again already
              changed.signalAll()
            }
            log(s"worker ${w.id} connected: key=${Gateway.safeToken(keyName)} from=${Gateway.safeToken(from)} model=${Gateway.safeToken(h.model)} slots=${h.slots} node=${Gateway.safeToken(h.node)} gpu=${Gateway.safeToken(h.gpu.trim.replace(' ', '_'))} protocol=$v ${if w.isReady then "ready" else "loading"}")
            heartbeat(w)
  }

  private def deliver(w: Worker, m: ToGateway): Unit =
    m match
      case ToGateway.Start(id, status, contentType) => offer(w, id, Event.Started(status, contentType))
      case ToGateway.Chunk(id, data) => offer(w, id, Event.Data(data))
      case ToGateway.End(id) => offer(w, id, Event.Done); w.inFlight.remove(id)
      case ToGateway.Failed(id, message) => offer(w, id, Event.Failed(message)); w.inFlight.remove(id)
      case s: ToGateway.Status => w.latest = Some((status = s, at = java.time.Instant.now()))
      case _: ToGateway.Ready => becameReady(w)
      case _: ToGateway.Hello => () // handled before

  private def becameReady(w: Worker): Unit =
    val first = locked {
      val was = w.isReady
      if !was then w.readyAt = Some(java.time.Instant.now())
      changed.signalAll() // requests may wait for a free slot on another worker
      !was
    }
    if first then log(s"worker ${w.id} ready after ${java.time.Duration.between(w.connectedAt, java.time.Instant.now()).toSeconds} s")
    else w.ws.close(1002, "ready sent twice")

  /** Pass an event on. If the client has fallen too far behind, stop the request on the worker
    * and end the reply, rather than buffering without limit.
    */
  private def offer(w: Worker, id: RequestId, event: Event): Unit =
    w.inFlight.get(id).foreach { entry =>
      if !entry.events.tryPut(event) then
        // Called from a WebSocket callback, which must not wait: send the cancel elsewhere.
        // The slot is freed now, not when the handler's blocked write to the client gives up.
        Concurrent.run(cancel(w, id))
        release(entry.slot)
        entry.events.drain()
        entry.events.tryPut(Event.Failed("the client reads too slowly"))
        log(s"request $id on worker ${w.id} cancelled: the client reads too slowly")
    }

  /** The worker is gone: no new requests, and every request in flight learns it. */
  private def lost(w: Worker, why: String): Unit =
    val first = locked {
      val was = !w.gone
      w.gone = true
      workers.remove(w.id)
      changed.signalAll()
      was
    }
    if first then
      w.inFlight.snapshot.foreach((id, entry) => {
        w.inFlight.remove(id)
        // A full buffer must not hide the loss: its handler would wait for events that never come.
        if !entry.events.tryPut(Event.Lost) then { entry.events.drain(); entry.events.tryPut(Event.Lost) }
      })
      log(s"worker ${w.id} lost: $why")

  /** Ping regularly; a worker that does not answer in time counts as lost (PROTOCOL.md rule 5). */
  private def heartbeat(w: Worker): Unit = Concurrent.run {
    while !w.gone do
      Thread.sleep(limits.pingEvery.toMillis)
      if !w.gone then
        if System.nanoTime() - w.lastPong > limits.pongTimeout.toNanos then
          w.ws.close(1008, "no pong in time")
          lost(w, "no pong in time")
        else w.ws.ping()
  }
}

object WorkerHub {

  final case class Limits(
    maxWaiting: Int = 100,
    maxWaitingPerKey: Int = 8, // so that one key cannot fill the queue
    maxPerKey: Int = 2, // in flight; a coding agent asks for a session title beside its first answer
    maxSlotsPerWorker: Int = Routing.MaxSlots, // lower to give a worker fewer requests than it offers
    maxWait: FiniteDuration = 5.minutes,
    // How fast it is forgotten what a key has used. Longer than this did not make the sharing fairer in
    // FairQueueSim, but made a key that had worked alone wait longer when the others came.
    usageHalfLife: FiniteDuration = 1.minute,
    helloWithin: FiniteDuration = 10.seconds,
    pingEvery: FiniteDuration = 20.seconds,
    pongTimeout: FiniteDuration = 60.seconds,
    firstEventWithin: FiniteDuration = 10.minutes,
    betweenEvents: FiniteDuration = 10.minutes,
    maxBufferedEvents: Int = 4096, // per request; chunks are small, so this is a few MB at most
    highestProtocol: Int = Protocol.Version // lower only in tests of an older gateway
  )

  /** A connected worker as the admin page sees it. */
  final case class WorkerView(
    id: WorkerId,
    hello: ToGateway.Hello,
    protocol: Int,
    keyName: String,
    from: String,
    connectedAt: java.time.Instant,
    busy: Int,
    status: Option[ToGateway.Status],
    statusAt: Option[java.time.Instant],
    readyAt: Option[java.time.Instant] // None while it loads its model
  )

  /** Why a request got no slot. */
  enum Refusal { case NoWorker, Busy, KeyBusy, TimedOut, ClientGone }

  /** What happens to one request on a worker. */
  enum Event {
    case Started(status: Int, contentType: String)
    case Data(text: String)
    case Done
    case Failed(message: String)
    case Lost
  }

  /** A connected worker. Mutable parts are guarded by the hub's lock or are thread-safe. */
  final class Worker private[WorkerHub] (val id: WorkerId, val hello: ToGateway.Hello, private[WorkerHub] val ws: Server.WebSocket,
      val protocol: Int, val keyName: String, val from: String) {
    val connectedAt: java.time.Instant = java.time.Instant.now()
    @volatile private[WorkerHub] var latest: Option[(status: ToGateway.Status, at: java.time.Instant)] = None
    private[WorkerHub] var busy = 0
    // Before version 3 a worker connects when its model is ready.
    private[WorkerHub] var readyAt: Option[java.time.Instant] = Option.when(protocol < Protocol.ReadySince)(connectedAt)
    private[WorkerHub] def isReady: Boolean = readyAt.isDefined
    @volatile private[WorkerHub] var gone = false
    @volatile private[WorkerHub] var lastPong: Long = System.nanoTime()
    private[WorkerHub] val inFlight = Concurrent.KeyValueStore[RequestId, InFlight]()
  }

  /** One request's use of one of a worker's slots; released exactly once. */
  final class Slot private[WorkerHub] (val worker: Worker, val key: KeyName) {
    private[WorkerHub] val released = java.util.concurrent.atomic.AtomicBoolean(false)
  }

  /** A request on its way: where its events go, and the slot it holds. */
  private[WorkerHub] final case class InFlight(events: Concurrent.Fifo[Event], slot: Slot)
}
