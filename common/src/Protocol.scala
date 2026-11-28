import upickle.default.*
import upickle.implicits.{key, serializeDefaults}

/** Messages between gateway and worker, as specified in PROTOCOL.md.
  * Wire names are explicit (`@key`), so renaming a Scala case cannot change the protocol.
  * Defaults are the defaults in PROTOCOL.md and are always written (rule 5).
  */
object Protocol {
  type RequestId = Long
  val Version = 1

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
  }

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
