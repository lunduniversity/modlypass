import language.experimental.safe

/** What a request costs, and how much a key has used lately (PRD: Feature tokenFairQueue). Pure
  * rules, compiled in safe mode. The unit is the work of reading one new prompt token.
  */
object Cost {

  /** Measured 2026-12-26 with Qwen4-35B-A3B-FP8 on one A40: about 5900 new prompt tokens per second
    * are read, and about 490 reply tokens per second are written, all requests together.
    */
  val PerReplyToken = 12.0

  /** A prompt token that the model server has in its prefix cache: little work, but it takes memory. */
  val PerCachedToken = 0.1

  /** Used when the model server does not say how much of the prompt was in its cache. With coding
    * agents, which send the whole conversation again each time, about 95% was, in the same measurement.
    */
  val UsualCachedShare = 0.95

  def of(promptTokens: Int, cachedTokens: Option[Int], replyTokens: Int): Double =
    val cached = cachedTokens.fold(promptTokens * UsualCachedShare)(c => math.min(c, promptTokens).toDouble)
    (promptTokens - cached) + cached * PerCachedToken + replyTokens * PerReplyToken

  /** When the reply has no token counts, for example since the client stopped it: about four
    * characters per token in the request, and one token per piece of the reply.
    */
  def guess(requestChars: Int, pieces: Int): Double = of(requestChars / 4, None, pieces)

  /** What a key had used at a time, in seconds. It fades: half of it is forgotten in each half-life. */
  case class Used(amount: Double, at: Double) {
    def now(time: Double, halfLife: Double): Double = amount * math.pow(0.5, math.max(0.0, time - at) / halfLife)
    def plus(cost: Double, time: Double, halfLife: Double): Used = Used(now(time, halfLife) + cost, time)
  }

  val Nothing: Used = Used(0, 0)
}
