/** Whether the model may think (reason at length) before it answers (PRD: Feature thinkingSetting).
  * Pure rules on the request; the gateway applies them before a request is relayed.
  */
object Thinking {

  enum Mode(val label: String) {
    /** The client decides, and only a contradiction in its request is removed. */
    case Client extends Mode("client")
    /** Off for everybody, whatever the client asks for. */
    case Off extends Mode("off")
  }

  def parse(s: String): Either[String, Mode] =
    Mode.values.find(_.label == s.trim.toLowerCase)
      .toRight(s"THINKING must be ${Mode.values.map(_.label).mkString(" or ")}, got '$s'")

  private val Template = "chat_template_kwargs"
  private val Enable = "enable_thinking"
  private val Effort = "reasoning_effort"

  /** The request as it is to be relayed. Coding agents send reasoning_effort on their own (OpenCode
    * at the start of a session), and vLLM refuses that together with thinking turned off (HTTP 400).
    * So it is dropped whenever thinking is off. A body that is not a JSON object is left as it is,
    * for the model server to refuse.
    */
  def settle(body: ujson.Value, mode: Mode): ujson.Value =
    body.objOpt.fold(body) { request =>
      val template = request.get(Template).flatMap(_.objOpt).map(_.toSeq).getOrElse(Seq.empty)
      val isOffByClient = template.contains(Enable -> ujson.False)
      mode match
        case Mode.Client if !isOffByClient => body
        case Mode.Client => ujson.Obj.from(request.toSeq.filterNot(_(0) == Effort))
        case Mode.Off =>
          val off = ujson.Obj.from(template.filterNot(_(0) == Enable) :+ (Enable -> ujson.False))
          ujson.Obj.from(request.toSeq.filterNot((k, _) => k == Effort || k == Template) :+ (Template -> off))
    }

  /** As `settle`, for the bytes of a chat request. Other requests, and those with nothing to change, are the same bytes. */
  def settleBytes(path: String, body: Array[Byte], mode: Mode): Array[Byte] =
    if !path.endsWith("/chat/completions") then body
    else
      try
        val request = ujson.read(body)
        val settled = settle(request, mode)
        if settled == request then body else ujson.writeToByteArray(settled)
      catch case scala.util.control.NonFatal(_) => body // not JSON
}
