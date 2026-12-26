import language.experimental.safe

/** What each user has used, summed from the metadata log (PRD: Feature perKeyUsage). Pure, in safe
  * mode; Gateway reads the file and prints the table. */
object Usage {

  /** One model request in the log. `user` is the API key's name, "-" without a key. */
  case class Request(day: String, user: String, status: Int, totalMs: Long, waitMs: Long, promptTokens: Long, completionTokens: Long)

  /** One user's sum. Slot seconds: how long the answered requests held a place on a worker. */
  case class Sum(user: String, answered: Int, refused: Int, failed: Int, promptTokens: Long, completionTokens: Long,
    slotSeconds: Long, medianWaitMs: Long, maxWaitMs: Long)

  /** A chat request's log line, or None for any other line. Lines from before the log had `wait` count as no wait. */
  def parse(line: String): Option[Request] =
    line.trim.split(' ').toList match
      case time :: "POST" :: path :: rest if path.endsWith("/v1/chat/completions") && time.length >= 10 =>
        val kv = rest.flatMap(p => p.split("=", 2).toList match { case List(k, v) => Some(k -> v); case _ => None }).toMap
        def number(name: String) = kv.get(name).flatMap(_.stripSuffix("ms").toLongOption).getOrElse(0L)
        kv.get("status").flatMap(_.toIntOption).map(status => Request(time.take(10), kv.getOrElse("user", "-"), status,
          number("total"), number("wait"), number("prompt_tokens"), number("completion_tokens")))
      case _ => None

  /** Per user, the one with the most slot seconds first. `since` is a UTC date, as in the log. */
  def sums(requests: List[Request], since: Option[String]): List[Sum] =
    requests.filter(r => since.forall(r.day >= _)).groupBy(_.user).toList.map { (user, rs) =>
      val ok = rs.filter(_.status == 200)
      val refused = rs.count(r => r.status == 429 || r.status == 503)
      val waits = ok.map(_.waitMs).sorted
      Sum(user, ok.size, refused, rs.size - ok.size - refused, ok.map(_.promptTokens).sum, ok.map(_.completionTokens).sum,
        ok.map(r => math.max(0L, r.totalMs - r.waitMs)).sum / 1000,
        waits.drop((waits.size - 1) / 2).headOption.getOrElse(0L), waits.lastOption.getOrElse(0L))
    }.sortBy(s => (-s.slotSeconds, s.user))

  /** The table, in tab-separated columns with a header. */
  def table(sums: List[Sum]): List[String] =
    val header = List("user", "answered", "refused", "failed", "prompt_tokens", "completion_tokens", "slot_s", "wait_median_ms", "wait_max_ms")
    header.mkString("\t") :: sums.map(s => List(s.user, s.answered, s.refused, s.failed, s.promptTokens, s.completionTokens,
      s.slotSeconds, s.medianWaitMs, s.maxWaitMs).mkString("\t"))

  /** A date such as 2027-01-18. */
  def checkDay(s: String): Either[String, String] =
    Either.cond(s.length == 10 && s.zipWithIndex.forall((c, i) => if i == 4 || i == 7 then c == '-' else c.isDigit), s,
      s"--since must be a date like 2027-01-18, got '$s'")
}
