import upickle.default.*
import upickle.implicits.{key, serializeDefaults}

/** Messages between gateway and worker, as specified in PROTOCOL.md.
  * Wire names are explicit (`@key`), so renaming a Scala case cannot change the protocol.
  * Defaults are the defaults in PROTOCOL.md and are always written (rule 5).
  */
object Protocol {
  type RequestId = Long

  /** The highest version this code speaks, and the lowest the gateway still accepts (rule 6). */
  val Version = 3
  val LowestVersion = 1

  /** The first version with the status message. */
  val StatusSince = 2

  /** The first version where a worker connects before its model is loaded, and says when it is ready. */
  val ReadySince = 3

  /** One of the project user's own Slurm jobs, as the worker sees it in the queue. Empty text
    * means unknown. */
  @serializeDefaults(true)
  case class QueuedJob(id: String, state: String, partition: String = "", start: String = "") derives ReadWriter

  /** Gateway → worker. */
  @key("type")
  enum ToWorker derives ReadWriter {
    @serializeDefaults(true) @key("welcome")
    case Welcome(workerId: String, protocol: Int)
    @serializeDefaults(true) @key("request")
    case Request(id: RequestId, method: String, path: String, body: ujson.Value = ujson.Null)
    @serializeDefaults(true) @key("cancel")
    case Cancel(id: RequestId)
  }

  /** Worker → gateway. */
  @key("type")
  enum ToGateway derives ReadWriter {
    @serializeDefaults(true) @key("hello")
    case Hello(protocol: Int, model: String, node: String, gpu: String, slots: Int = 1)
    @serializeDefaults(true) @key("start")
    case Start(id: RequestId, status: Int, contentType: String)
    @serializeDefaults(true) @key("chunk")
    case Chunk(id: RequestId, data: String)
    @serializeDefaults(true) @key("end")
    case End(id: RequestId)
    @serializeDefaults(true) @key("failed")
    case Failed(id: RequestId, message: String)
    /** Version 2: the worker's state, sent after welcome and then regularly. -1 or empty text
      * means unknown. Never prompt or reply content, never other users' jobs. */
    @serializeDefaults(true) @key("status")
    case Status(
      gpuUtilPercent: Int = -1,
      gpuMemUsedMiB: Long = -1,
      gpuMemTotalMiB: Long = -1,
      model: String = "",
      contextLength: Int = -1,
      jobId: String = "",
      jobEnds: String = "",
      queue: List[QueuedJob] = Nil,
      served: Long = 0,
      uptimeSeconds: Long = 0
    )
    /** Version 3: the model server answers, so requests may come. Sent once in each connection. */
    @serializeDefaults(true) @key("ready")
    case Ready()
  }

  /** Whether a message may be sent once `version` has been agreed. */
  def allowedIn(version: Int, m: ToGateway): Boolean = m match
    case _: ToGateway.Status => version >= StatusSince
    case _: ToGateway.Ready => version >= ReadySince
    case _ => true

  def encode(m: ToWorker): String = write(m)
  def encode(m: ToGateway): String = write(m)

  /** Decoding never throws; a bad message gives a reason (without echoing its content). */
  def decodeToWorker(json: String): Either[String, ToWorker] = decode[ToWorker](json)
  def decodeToGateway(json: String): Either[String, ToGateway] = decode[ToGateway](json)

  private def decode[T: Reader](json: String): Either[String, T] =
    try Right(read[T](json))
    catch case e: Exception => Left(s"cannot decode message of ${json.length} chars: ${e.getClass.getSimpleName}")

  /** The version both sides use, given the worker's highest and the gateway's supported range. */
  def negotiate(workerHighest: Int, gatewayLowest: Int, gatewayHighest: Int): Option[Int] =
    val v = math.min(workerHighest, gatewayHighest)
    if v >= gatewayLowest then Some(v) else None
}
