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

  /** What a new request does when it arrives. */
  enum Admission {
    case Go        // a worker has a free slot and nobody waits before it
    case Wait      // join the queue
    case Busy      // the queue is full: refuse at once
    case NoWorker  // no worker is connected: use the fallback backend, if any
  }

  def admit(workersConnected: Int, freeSlot: Boolean, waiting: Int, maxWaiting: Int): Admission =
    if workersConnected == 0 then Admission.NoWorker
    else if freeSlot && waiting == 0 then Admission.Go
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
