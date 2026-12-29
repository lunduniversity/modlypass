package loadtest

import java.net.URI
import java.net.http.{HttpClient, HttpRequest, HttpResponse}

/** How a gateway shares a model between API keys (PRD: Test greedyKey): one greedy client with many
  * requests at once and some ordinary ones with one each, all asking again as soon as they get an
  * answer. Plain requests without a coding agent, so many clients cost little. */
object Share {
  /** One key's use of the model: its name in the table, requests at the same time, and the most tokens in a reply. */
  case class Client(name: String, key: String, atOnce: Int, maxTokens: Int)

  /** One client asks again and again until the time is up; only whole replies and refusals count. */
  private def ask(http: HttpClient, gateway: String, model: String, c: Client, until: Long, promptTokens: Int): List[Record] =
    def body = ujson.Obj("model" -> model, "stream" -> true, "stream_options" -> ujson.Obj("include_usage" -> true),
      "max_tokens" -> c.maxTokens, "chat_template_kwargs" -> ujson.Obj("enable_thinking" -> false),
      "messages" -> ujson.Arr(ujson.Obj("role" -> "user", "content" ->
        ("Explain in detail, method by method, what this code does.\n" + Main.filler(promptTokens, System.nanoTime()))))).render()
    // A new prompt each time, or a real server would reuse the last one from its prefix cache.
    def request = HttpRequest.newBuilder(URI.create(s"$gateway/v1/chat/completions")).timeout(java.time.Duration.ofMinutes(10))
      .header("Content-Type", "application/json").header("Authorization", s"Bearer ${c.key}")
      .POST(HttpRequest.BodyPublishers.ofString(body)).build()
    val records = List.newBuilder[Record]
    while System.nanoTime() < until do
      val startMs = System.currentTimeMillis()
      val t0 = System.nanoTime()
      def ms = (System.nanoTime() - t0) / 1000000
      var status = 0; var first = 0L; var tail = ""; var end = "broken"
      try
        val res = http.send(request, HttpResponse.BodyHandlers.ofInputStream())
        status = res.statusCode()
        scala.util.Using.resource(res.body()) { in =>
          val buf = new Array[Byte](8192)
          var n = in.read(buf)
          first = ms
          while n >= 0 do { tail = (tail + String(buf, 0, n, "UTF-8")).takeRight(4096); n = in.read(buf) }
        }
        end = if tail.contains("[DONE]") then "done" else "no-done"
      catch case e: java.io.IOException => end = e.getClass.getSimpleName
      val u = Stats.usage(tail)
      // A reply that ends after the time is up would favour whoever holds many places then.
      if System.nanoTime() < until then records += Record("share", c.name, startMs, status, first, ms, u.prompt, u.completion, end)
      if status != 200 then Thread.sleep(1000) // as a coding agent waits before it tries again
    records.result()

  def run(gateway: String, model: String, clients: List[Client], seconds: Double, promptTokens: Int): List[Record] =
    val http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).connectTimeout(java.time.Duration.ofSeconds(10)).build()
    val until = System.nanoTime() + (seconds * 1e9).toLong
    val pool = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()
    try
      val all = for c <- clients; _ <- 1 to c.atOnce yield
        pool.submit[List[Record]](() => ask(http, gateway, model, c, until, promptTokens))
      all.flatMap(_.get())
    finally pool.shutdown()

  /** Pure: per client, what it got and how long it waited. */
  def report(clients: List[Client], records: List[Record]): String =
    def f(x: Option[Double]) = x.fold("-")(v => String.format(java.util.Locale.ROOT, "%.1f", v))
    val total = records.filter(_.ok).map(_.completionTokens).sum
    val rows = clients.map { c =>
      val mine = records.filter(_.session == c.name)
      val ok = mine.filter(_.ok)
      val first = ok.map(_.firstMs / 1000.0)
      val tokens = ok.map(_.completionTokens).sum
      List(c.name, c.atOnce.toString, ok.size.toString, mine.count(!_.ok).toString, f(Stats.percentile(first, 50)),
        f(Stats.percentile(first, 95)), tokens.toString, if total == 0 then "-" else s"${math.round(100.0 * tokens / total)}%")
    }
    val header = List("client", "at once", "answers", "refused", "first token s, median", "p95", "reply tokens", "share")
    (header :: List.fill(header.size)("---") :: rows).map(_.mkString("| ", " | ", " |")).mkString("", "\n", "\n")

  val usage: String =
    """       loadtest share --gateway URL --key-dir DIR --model NAME [options]     fairness between keys
      |  --key-dir DIR       one file per API key (mode 600), named by client
      |  --greedy N          a greedy client's requests at once (default 12); the others have one
      |  --greedy-clients N  how many of the clients, first by name, are greedy (default 1)
      |  --seconds N         default 30
      |  --prompt-tokens N   about how long each prompt is (default 500)
      |  --max-tokens N      the most tokens in a reply, so that a turn costs about the same (default 200)
      |  --greedy-max-tokens N  the same for the greedy clients (default as the others)""".stripMargin

  def start(o: Map[String, String]): Either[String, Unit] =
    for
      gateway <- o.get("gateway").map(_.stripSuffix("/")).toRight("--gateway is missing")
      model <- o.get("model").toRight("--model is missing")
      dir <- o.get("key-dir").map(os.Path(_, os.pwd)).filter(os.isDir(_)).toRight("--key-dir must be a directory")
      greedy <- o.getOrElse("greedy", "12").toIntOption.filter(_ > 0).toRight("--greedy must be a whole number above 0")
      greedyClients <- o.getOrElse("greedy-clients", "1").toIntOption.filter(_ >= 0).toRight("--greedy-clients must be a whole number")
      seconds <- o.getOrElse("seconds", "30").toDoubleOption.filter(_ > 0).toRight("--seconds must be a number above 0")
      prompt <- o.getOrElse("prompt-tokens", "500").toIntOption.filter(_ > 0).toRight("--prompt-tokens must be a whole number above 0")
      most <- o.getOrElse("max-tokens", "200").toIntOption.filter(_ > 0).toRight("--max-tokens must be a whole number above 0")
      greedyMost <- o.getOrElse("greedy-max-tokens", most.toString).toIntOption.filter(_ > 0).toRight("--greedy-max-tokens must be a whole number above 0")
      files = os.list(dir).filter(os.isFile(_)).sortBy(_.last).toList
      _ <- Either.cond(files.size >= 2, (), s"$dir needs at least two key files")
      keys <- files.foldLeft[Either[String, List[(String, String)]]](Right(Nil))((acc, p) =>
        acc.flatMap(ks => Main.readKey(p).map(k => ks :+ (p.last -> k))))
    yield
      val clients = keys.zipWithIndex.map { case ((name, key), i) => if i < greedyClients then Client(name, key, greedy, greedyMost) else Client(name, key, 1, most) }
      println(report(clients, run(gateway, model, clients, seconds, prompt)))
}
