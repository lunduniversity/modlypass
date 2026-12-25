package loadtest

/** What the proxy records about one request: numbers only, never prompts or replies. */
case class Record(stage: String, session: String, startMs: Long, status: Int, firstMs: Long, totalMs: Long,
    promptTokens: Int, completionTokens: Int, end: String) {
  /** Tokens per second after the first token; None when the reply is too short to tell. */
  def tokensPerSecond: Option[Double] =
    Option.when(ok && completionTokens >= 20 && totalMs > firstMs)((completionTokens - 1) * 1000.0 / (totalMs - firstMs))
  def ok: Boolean = status == 200 && end == "done"
  /** Cut by the test itself, when a stage ended: neither a success nor a failure. */
  def cut: Boolean = end == "cut"
  def tsv: String = List(stage, session, startMs, status, firstMs, totalMs, promptTokens, completionTokens, end).mkString("\t")
}

object Record {
  val Header = "stage\tsession\tstart_ms\tstatus\tfirst_ms\ttotal_ms\tprompt_tokens\tcompletion_tokens\tend"
  def parse(line: String): Option[Record] = line.split('\t') match
    case Array(st, se, a, b, c, d, e, f, g) if a.forall(_.isDigit) =>
      Some(Record(st, se, a.toLong, b.toInt, c.toLong, d.toLong, e.toInt, f.toInt, g))
    case _ => None
}

object Stats {
  /** Nearest-rank percentile. */
  def percentile(xs: Seq[Double], p: Double): Option[Double] =
    Option.when(xs.nonEmpty)(xs.sorted.apply(math.max(0, math.ceil(p / 100 * xs.size).toInt - 1)))

  /** The prompt and completion tokens in the end of a reply (a JSON body or server-sent events). */
  def usage(tail: String): (prompt: Int, completion: Int) =
    def last(name: String) = s"\"$name\"\\s*:\\s*(\\d+)".r.findAllMatchIn(tail).toList.lastOption.map(_.group(1).toInt).getOrElse(0)
    (prompt = last("prompt_tokens"), completion = last("completion_tokens"))

  def report(records: Seq[Record]): String = {
    def f(x: Option[Double], digits: Int = 1) = x.fold("-")(v => String.format(java.util.Locale.ROOT, s"%.${digits}f", v))
    val rows = records.map(_.stage).distinct.map { stage =>
      val all = records.filter(_.stage == stage)
      val ok = all.filter(_.ok)
      val first = ok.map(_.firstMs / 1000.0)
      val seconds = if all.isEmpty then 0.0 else (all.map(r => r.startMs + r.totalMs).max - all.map(_.startMs).min) / 1000.0
      List(stage, all.size.toString, all.count(r => !r.ok && !r.cut).toString, all.count(_.cut).toString,
        f(percentile(first, 50)), f(percentile(first, 95)), f(first.maxOption),
        f(percentile(ok.flatMap(_.tokensPerSecond), 50)), f(percentile(ok.flatMap(_.tokensPerSecond), 5)),
        f(Option.when(seconds > 0)(ok.map(_.completionTokens.toDouble).sum / seconds)),
        f(percentile(ok.map(_.promptTokens.toDouble), 50), 0), f(ok.map(_.promptTokens.toDouble).maxOption, 0))
    }
    val header = List("stage", "requests", "failed", "cut", "first token s, median", "p95", "max",
      "tok/s per request, median", "p5", "tok/s total", "prompt tokens, median", "max")
    (header :: List.fill(header.size)("---") :: rows.toList).map(_.mkString("| ", " | ", " |")).mkString("", "\n", "\n")
  }
}
