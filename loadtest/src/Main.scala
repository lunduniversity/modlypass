package loadtest

import java.util.concurrent.ConcurrentHashMap

object Main {
  val usage: String =
    """usage: loadtest run --gateway URL --key-file FILE --model NAME --out DIR [options]
      |       loadtest dry-run --out DIR [options]     the same with a fake model: no key, no GPU
      |       loadtest report --out DIR                the table again, from requests.tsv
      |  --gateway URL       up to but not including /v1, e.g. https://host/modlypass
      |  --levels 1,2,4,8    sessions at the same time, one stage each (default 1)
      |  --minutes N         per stage (default 10)
      |  --long-level N      a last stage with N sessions and one very long prompt (default none)
      |  --long-tokens N     about how long (default 50000)
      |  --context N         the most tokens per request, as the server has it (default 65536)
      |  --thinking on|off   default off
      |  --opencode FILE     the OpenCode binary (default ~/.opencode/bin/opencode)
      |""".stripMargin + FakeModel.usage + "\n" + Share.usage

  /** Pure: `--name value` pairs. */
  def options(args: Seq[String]): Either[String, Map[String, String]] = args match
    case Seq() => Right(Map.empty)
    case Seq(k, v, rest*) if k.startsWith("--") => options(rest).map(m => Map(k.drop(2) -> v) ++ m)
    case Seq(other, _*) => Left(s"unexpected: $other\n$usage")

  /** Pure: Java-like filler, about 2.25 characters per token, that starts differently each time so
    * that the server's prefix cache does not help. */
  def filler(tokens: Int, seed: Long): String =
    val sb = StringBuilder(s"// file $seed\n")
    var i = 0
    while sb.length < tokens * 9 / 4 do { i += 1; sb ++= s"int step$i(int x) { return x * $i + ${i % 7}; } // step $i\n" }
    sb.toString

  def say(s: String): Unit = println(s"[loadtest] ${java.time.LocalTime.now().withNano(0)} $s")

  def readKey(file: os.Path): Either[String, String] =
    if !os.isFile(file) then Left(s"no key file $file")
    else if os.perms(file).toString.drop(3).exists(_ != '-') then Left(s"$file can be read by others; run: chmod 600 $file")
    else Right(os.read(file).trim)

  def run(o: Map[String, String], fake: Boolean): Either[String, Unit] = {
    val out = os.Path(o.getOrElse("out", "loadtest-out"), os.pwd)
    val fakeModel = Option.when(fake)(FakeModel())
    for
      gateway <- fakeModel.map(_.url).orElse(o.get("gateway").map(_.stripSuffix("/"))).toRight(s"--gateway is missing\n$usage")
      key <- if fake then Right(None) else o.get("key-file").toRight("--key-file is missing").flatMap(f => readKey(os.Path(f, os.pwd))).map(Some(_))
      model <- if fake then Right("fake") else o.get("model").toRight("--model is missing")
      opencode = o.get("opencode").fold(os.home / ".opencode" / "bin" / "opencode")(os.Path(_, os.pwd))
      _ <- Either.cond(os.isFile(opencode), (), s"no OpenCode binary $opencode")
      _ <- Either.cond(!os.exists(out / "requests.tsv"), (), s"$out already holds a run; choose another --out")
    yield {
      os.makeDir.all(out)
      val tsv = out / "requests.tsv"
      os.write(tsv, Record.Header + "\n")
      val proxy = Proxy(gateway, key, o.get("thinking").contains("on"), r => tsv.synchronized(os.write.append(tsv, r.tsv + "\n")))
      val minutes = o.getOrElse("minutes", "10").toDouble
      val context = o.getOrElse("context", "65536").toInt
      val levels = o.getOrElse("levels", "1").split(',').map(_.trim.toInt).toList
      def stage(name: String, n: Int, long: Option[Int]): Unit = {
        proxy.stage = name; proxy.ending = false
        val until = System.nanoTime() + (minutes * 60e9).toLong
        say(s"stage $name: $n session(s) for $minutes minutes")
        val sessions = (1 to n).toList.map(i => Session(f"$name-s$i%02d", i, out / name / f"s$i%02d", proxy, model, context, opencode))
        try
          val threads = sessions.map(s => Thread.ofVirtual().start(() => s.work(until)))
          val longOne = long.map(t => Thread.ofVirtual().start { () =>
            Thread.sleep((minutes * 60000 / 2).toLong)
            say(s"stage $name: one prompt of about $t tokens")
            longPrompt(proxy, model, t)
          })
          while System.nanoTime() < until && threads.exists(_.isAlive) do Thread.sleep(500)
          proxy.ending = true
          sessions.foreach(_.stop())
          (threads ++ longOne).foreach(_.join(20000))
        finally { proxy.ending = true; sessions.foreach(_.stop()) }
        say(s"stage $name: ${sessions.map(_.prompts).sum} prompts finished, ${sessions.map(_.failed).sum} agent runs failed")
      }

      try
        for n <- levels do stage(s"n$n", n, None)
        o.get("long-level").foreach(n => stage(s"n$n+long", n.toInt, Some(o.getOrElse("long-tokens", "50000").toInt)))
      finally { proxy.stop(); fakeModel.foreach(_.stop()) }
      val table = Stats.report(os.read.lines(tsv).flatMap(Record.parse))
      os.write.over(out / "report.md", table)
      println(table)
    }
  }

  def longPrompt(proxy: Proxy, model: String, tokens: Int): Unit =
    val body = ujson.Obj("model" -> model, "stream" -> true, "max_tokens" -> 200, "messages" -> ujson.Arr(
      ujson.Obj("role" -> "user", "content" -> ("Summarize this code in five sentences.\n" + filler(tokens, System.nanoTime()))))).render()
    val req = java.net.http.HttpRequest.newBuilder(java.net.URI.create(proxy.baseUrl("long") + "/chat/completions"))
      .POST(java.net.http.HttpRequest.BodyPublishers.ofString(body)).build()
    try java.net.http.HttpClient.newHttpClient().send(req, java.net.http.HttpResponse.BodyHandlers.discarding())
    catch case e: java.io.IOException => say(s"the long prompt failed: $e")

  def fakeModel(s: FakeModel.Start): Either[String, Unit] =
    try
      val m = FakeModel(s.config, s.port, s.name)
      say(s"fake model '${s.name}' at ${m.url}: ${s.config}")
      Right(m.join())
    catch case e: java.net.BindException => Left(s"port ${s.port} on 127.0.0.1: ${e.getMessage}")

  def apply(args: Seq[String]): Int =
    val result = args match
      case Seq("run", rest*) => options(rest).flatMap(run(_, fake = false))
      case Seq("dry-run", rest*) => options(rest).flatMap(run(_, fake = true))
      case Seq("fake-model", rest*) => options(rest).flatMap(FakeModel.settings).flatMap(fakeModel)
      case Seq("share", rest*) => options(rest).flatMap(Share.start)
      case Seq("report", rest*) => options(rest).map(o =>
        println(Stats.report(os.read.lines(os.Path(o.getOrElse("out", "."), os.pwd) / "requests.tsv").flatMap(Record.parse))))
      case _ => Left(usage)
    result.fold(m => { System.err.println(m); 1 }, _ => 0)
}

/** One simulated user: a container in which OpenCode gets one prompt after another. */
final class Session(name: String, number: Int, dir: os.Path, proxy: Proxy, model: String, context: Int, opencode: os.Path) {
  private val container = s"loadtest-$name".replace('+', '-')
  @volatile var prompts = 0
  @volatile var failed = 0
  @volatile private var stopped = false
  private var socket: Option[AutoCloseable] = None

  def work(until: Long): Unit =
    try {
      List("in", "sock", "work").foreach(d => os.makeDir.all(dir / d))
      os.write(dir / "in" / "Forward.java", os.read(os.resource / "Forward.java"))
      os.write(dir / "in" / "opencode.json", Sandbox.config(proxy.baseUrl(name, Sandbox.Port), model, context))
      socket = Some(proxy.listenOn(dir / "sock" / "s"))
      Thread.sleep((number - 1) * 1000L) // users do not all press Enter at once
      val up = os.proc(Sandbox.runCommand(container, dir, opencode)).call(check = false, mergeErrIntoOut = true)
      if up.exitCode != 0 then { failed += 1; Main.say(s"$name: container did not start: ${up.out.text()}") }
      else
        Thread.sleep(2000) // the forwarder compiles itself
        var round = 0
        while !stopped && System.nanoTime() < until do
          val task = Tasks.all((number - 1 + round) % Tasks.all.size)
          val folder = s"${task.name}$round"
          os.makeDir.all(dir / "work" / folder)
          for (prompt, i) <- task.prompts.zipWithIndex if !stopped && System.nanoTime() < until do
            val r = os.proc(Sandbox.agentCommand(container, folder, model, prompt, continue = i > 0))
              .call(check = false, stdin = "", stdout = os.Pipe, stderr = os.Pipe)
            os.write.append(dir / "agent.jsonl", r.out.text())
            os.write.append(dir / "agent.err", r.err.text())
            if r.exitCode == 0 then prompts += 1
            else if !stopped then { failed += 1; Main.say(s"$name: agent exit ${r.exitCode}: ${r.err.text().take(300)}"); Thread.sleep(3000) }
          round += 1
    } catch case e: Exception => if !stopped then { failed += 1; Main.say(s"$name: $e") }

  def stop(): Unit = if !stopped then
    stopped = true
    os.proc("podman", "rm", "--force", "--time", "1", container).call(check = false, stdout = os.Pipe, stderr = os.Pipe)
    socket.foreach(_.close())
}

@main def runLoadtest(args: String*): Unit = sys.exit(Main(args))
