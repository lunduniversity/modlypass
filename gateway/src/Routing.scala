import language.experimental.safe

/** Pure rules for sending requests to workers (PRD: Feature workerRouting). Compiled in safe
  * mode: no effects, no mutation. The effects live in WorkerHub.
  */
object Routing {

  type WorkerId = String

  /** A connected worker as the router sees it: how many requests it takes, how many it has. */
  case class Load(id: WorkerId, slots: Int, busy: Int)

  /** The worker with a free slot that is least busy relative to its slots; ties by id, so the
    * choice is the same every time for the same loads.
    */
  def chooseWorker(loads: List[Load]): Option[WorkerId] =
    loads.filter(l => l.busy < l.slots)
      .sortBy(l => (l.busy.toDouble / l.slots, l.id))
      .headOption.map(_.id)

  /** The name of the API key a request came with; None for a request without a key (loopback). */
  type KeyName = Option[String]

  /** A request waiting for a slot. Tickets grow, so a lower one has waited longer. */
  case class Waiting(ticket: Long, key: KeyName)

  /** Who gets the next free slot (PRD: Features fairQueue, tokenFairQueue and perKeyConcurrency). Of
    * the keys that wait and have fewer than `maxPerKey` requests in flight: the one with the fewest
    * in flight, then the one that has used the least lately (Cost), then the one whose last turn was
    * longest ago; within a key, the oldest request. So a key gets no more by sending more requests,
    * nor by sending longer ones. Requests without a key count as one key and have no cap.
    */
  def nextInLine(waiting: Seq[Waiting], inFlight: Map[KeyName, Int], lastTurn: Map[KeyName, Long], maxPerKey: Int,
      used: Map[KeyName, Double] = Map.empty): Option[Waiting] =
    waiting.groupBy(_.key).values.toList.map(_.minBy(_.ticket))
      .filter(w => w.key.isEmpty || inFlight.getOrElse(w.key, 0) < maxPerKey)
      .minByOption(w => (inFlight.getOrElse(w.key, 0), used.getOrElse(w.key, 0.0), lastTurn.getOrElse(w.key, 0L), w.ticket))

  /** What a new request does when it arrives. */
  enum Admission {
    case Go        // a worker has a free slot and it is this request's turn
    case Wait      // join the queue
    case Busy      // the queue is full: refuse at once
    case KeyBusy   // this key has its share of the queue already: refuse at once
    case NoWorker  // no worker is ready: use the fallback backend, if any
  }

  /** `waiting` and `waitingOfKey` count the requests that waited before this one came. A key with
    * nothing in the queue may always join it, also when it is full: otherwise the keys that fill
    * the queue shut the others out. So the queue holds at most `maxWaiting` and one per key.
    */
  def admit(workersReady: Int, myTurn: Boolean, waiting: Int, maxWaiting: Int,
      hasKey: Boolean = false, waitingOfKey: Int = 0, maxWaitingPerKey: Int = Int.MaxValue): Admission =
    if workersReady == 0 then Admission.NoWorker
    else if myTurn then Admission.Go
    else if hasKey && waitingOfKey == 0 then Admission.Wait
    else if hasKey && waitingOfKey >= maxWaitingPerKey then Admission.KeyBusy
    else if waiting >= maxWaiting then Admission.Busy
    else Admission.Wait

  /** Slots a worker may announce: at least 1, and a sane upper bound. */
  val MaxSlots = 64

  def checkSlots(slots: Int): Either[String, Int] =
    if slots >= 1 && slots <= MaxSlots then Right(slots)
    else Left(s"slots must be 1 to $MaxSlots, got $slots")

  /** The path the worker forwards: the client's path below the gateway prefix, with its query. */
  def workerPath(prefix: String, path: String, rawQuery: Option[String]): Option[String] =
    if !path.startsWith(prefix + "/v1/") || path.contains("..") then None
    else Some(path.stripPrefix(prefix) + rawQuery.map("?" + _).getOrElse(""))
}
