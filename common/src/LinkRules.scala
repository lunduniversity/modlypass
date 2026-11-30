import language.experimental.safe

/** Pure rules for the worker's connection to the gateway (PROTOCOL.md, sequence 5). Compiled in
  * safe mode: no effects, no mutation. The effects live in WorkerLink.
  */
object LinkRules {

  /** Delay before reconnect attempt `attempt` (1, 2, 3 ...): 1, 2, 4 ... seconds, at most
    * `maxSeconds`, spread by a factor between 0.8 and 1.2 taken from `random` in [0, 1), so that
    * many workers do not all reconnect at the same moment.
    */
  def backoffMillis(attempt: Int, random: Double, maxSeconds: Int = 60): Long =
    val exponent = math.max(0, math.min(attempt - 1, 16))
    val seconds = math.min(maxSeconds.toDouble, math.pow(2, exponent))
    (seconds * 1000 * (0.8 + 0.4 * math.max(0.0, math.min(random, 1.0)))).toLong

  /** How long the worker keeps trying often after the gateway said it is restarting (1001). */
  val RestartGraceSeconds: Int = 60

  /** Delay before the next attempt. Right after the gateway closed with 1001 (restarting) it
    * comes back within seconds, so the worker tries about every 2 seconds for a while instead of
    * backing off; otherwise as `backoffMillis`.
    */
  def reconnectDelayMillis(attempt: Int, random: Double, gatewayRestarting: Boolean, maxSeconds: Int = 60): Long =
    if gatewayRestarting then backoffMillis(2, random, maxSeconds)
    else backoffMillis(attempt, random, maxSeconds)

  private val UrlPattern = """(wss?)://([^/:?#\s]+)(:\d{1,5})?(/[^\s]*)?""".r

  /** A gateway address the worker may use: ws:// or wss://, a host, an optional port and path. */
  def checkGatewayUrl(url: String): Either[String, String] =
    url.trim match
      case u @ UrlPattern(_, _, _, _) => Right(u)
      case other => Left(s"the gateway URL must look like wss://host/modlypass/worker, got '$other'")

  /** Plain ws:// to another machine sends the worker key and the prompts unencrypted. */
  def unencryptedToOtherHost(url: String): Boolean =
    url.trim match
      case UrlPattern("ws", host, _, _) => !(host == "localhost" || host == "127.0.0.1" || host == "[::1]")
      case _ => false
}
