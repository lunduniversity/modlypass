// --check: go through what the worker needs, one line per item, then stop without loading a model.
// It runs the same way as the real worker (worker/submit.sh --check, or worker/start-interactive.sh),
// so the start path itself is tried too. It checks what is used, not whether variables are set: a
// missing variable may be harmless, and a set one may point to nothing.

import java.time.Duration

object Check {

  enum Level { case Ok, Warn, Fail }

  case class Outcome(name: String, level: Level, detail: String)

  /** One thing to check. It runs when `run` is called, so that slow ones print as they finish. */
  case class Item(name: String, run: () => (level: Level, detail: String))

  // ---------- pure core ----------

  /** The Java the worker is compiled for (using jvm in project.scala). */
  val MinJava = 25

  def javaOutcome(feature: Int, home: String): (level: Level, detail: String) =
    if feature >= MinJava then (level = Level.Ok, detail = s"version $feature in $home")
    else (level = Level.Fail, detail = s"version $feature in $home, but the worker needs $MinJava or later")

  def line(o: Outcome): String =
    val mark = o.level match
      case Level.Ok => "OK  "
      case Level.Warn => "WARN"
      case Level.Fail => "FAIL"
    s"$mark ${o.name}: ${o.detail.trim.linesIterator.mkString("\n       ")}"

  def summary(all: Seq[Outcome]): String =
    def count(l: Level) = all.count(_.level == l)
    val verdict = if count(Level.Fail) == 0 then "the worker can start" else "the worker would not work"
    s"$verdict: ${count(Level.Ok)} ok, ${count(Level.Warn)} warnings, ${count(Level.Fail)} failed"

  /** 0 when nothing failed, so Slurm shows the job as COMPLETED; warnings do not count. */
  def exitCode(all: Seq[Outcome]): Int = if all.exists(_.level == Level.Fail) then 1 else 0

  /** The gateway's health page, from the address workers connect to: wss://host/modlypass/worker
    * becomes https://host/modlypass/health. */
  def healthUrl(gatewayUrl: String): Option[String] =
    val http =
      if gatewayUrl.startsWith("wss://") then Some("https://" + gatewayUrl.stripPrefix("wss://"))
      else if gatewayUrl.startsWith("ws://") then Some("http://" + gatewayUrl.stripPrefix("ws://"))
      else None
    http.filter(_.endsWith("/worker")).map(_.stripSuffix("/worker") + "/health")

  /** The gateway answers 503 when it has no worker, which is normal here. Not reaching it is a
    * warning, not a failure: the worker keeps trying, and a tunnel may be opened later. */
  def gatewayOutcome(url: String, reply: Either[String, (status: Int, body: String)]): (level: Level, detail: String) =
    reply match
      case Right(r) if r.body.contains("modlypass-gateway") => (level = Level.Ok, detail = s"answers at $url (the worker key is not tried)")
      case Right(r) => (level = Level.Warn, detail = s"$url answers HTTP ${r.status}, but not like a modlypass gateway")
      case Left(msg) => (level = Level.Warn, detail = s"no answer now; the worker keeps trying, e.g. until a tunnel is up ($msg)")

  /** Commands that run in the image with the same options and folders as `vllm serve`. */
  def inContainer(s: Worker.Settings, sif: os.Path, modelDir: os.Path, command: String*): Seq[String] =
    Worker.containerCommand(s, sif, modelDir) ++ command

  val torchScript: String =
    "import torch; assert torch.cuda.is_available(), 'torch finds no GPU'; torch.ones(1, device='cuda'); " +
      "print('torch', torch.__version__, 'on', torch.cuda.get_device_name(0))"

  /** Run every item in order, also after a failure, and tell `report` about each when it is done. */
  def runAll(items: Seq[Item], report: Outcome => Unit): Seq[Outcome] =
    items.map { i =>
      val r =
        try i.run()
        catch case scala.util.control.NonFatal(e) => (level = Level.Fail, detail = s"${e.getClass.getSimpleName}: ${e.getMessage}")
      val o = Outcome(i.name, r.level, r.detail)
      report(o)
      o
    }

  // ---------- effectful driver ----------

  private def item(name: String)(result: => Either[String, String]): Item =
    Item(name, () => result.fold(m => (level = Level.Fail, detail = m), d => (level = Level.Ok, detail = d)))

  def run(s: Worker.Settings, say: String => Unit): Nothing =
    say("check only: no model is loaded, and the gateway gets no worker")
    val all = runAll(items(s), o => say(line(o)))
    say(summary(all))
    sys.exit(exitCode(all))

  def items(s: Worker.Settings): Seq[Item] =
    val java = Item("java", () => javaOutcome(Runtime.version().feature(), System.getProperty("java.home")))
    val gateway = s.gateway.toList.flatMap { url =>
      item("worker key")(Worker.readKey(s.keyFile).flatMap(_.toRight(Worker.missingKeyHint(s.keyFile))).map(_ => s"in ${s.keyFile}, readable by you only")) ::
        healthUrl(url).map(h => Item("gateway", () => gatewayOutcome(h, Worker.Http.getAny(h, Duration.ofSeconds(10))))).toList
    }
    val server = s.attach match
      case Some(backend) =>
        List(item("model server")(Worker.Http.get(s"$backend/v1/models", Duration.ofSeconds(10)).map(_ => s"answers at $backend")))
      case None =>
        List(
          item("GPU")(Worker.gpuNames().map(_.mkString("; "))),
          item("port")(Worker.portFree(s.bind, s.port).map(_ => s"${s.port} on ${s.bind} is free")),
          item("log folder")(writable(s.logFile / os.up)),
          item("info folder")(writable(s.infoFile / os.up))
        ) ++ engineItems(s)
    java :: gateway ++ server

  private def engineItems(s: Worker.Settings): List[Item] =
    s.engine match
      case Worker.Engine.Ollama =>
        List(
          item("ollama")(Worker.ollamaVersion()),
          item("models folder")(if os.isDir(s.modelsDir) then Right(s"${s.modelsDir} (whether it has ${s.model} is seen at a real start)")
            else Left(s"no folder ${s.modelsDir}")))
      case Worker.Engine.Vllm =>
        val (sif, modelDir) = (s.vllm.sif.get, s.vllm.modelDir.get) // checked in checkCombination
        List(
          item("vLLM files")(Worker.vllmFiles(s).map(_ => s"$sif and $modelDir")),
          item("cache folder")(writable(s.vllm.cacheDir)),
          item("container")(output(inContainer(s, sif, modelDir, "sh", "-c",
            "test -r /model/config.json || { echo cannot read /model/config.json; exit 1; }; " +
              "test -w /cache || { echo cannot write in /cache; exit 1; }; echo starts, reads the model and can write in the cache")*)),
          item("GPU in the container")(output(inContainer(s, sif, modelDir, "python3", "-c", torchScript)*))
        )

  /** Can we write here? Creates the folder, as the real start does. */
  private def writable(dir: os.Path): Either[String, String] =
    try
      os.makeDir.all(dir)
      os.remove(os.temp(dir = dir, prefix = ".modlypass-check", deleteOnExit = false))
      Right(s"$dir is writable")
    catch case e: java.io.IOException => Left(s"cannot write in $dir (${e.getClass.getSimpleName}: ${e.getMessage})")

  /** The last lines a command prints, or why it failed. Starting a large image can take a minute. */
  private def output(cmd: String*): Either[String, String] =
    val within = Duration.ofMinutes(3) // two of these fit in the 10-minute job of worker/README.md
    try
      val r = os.proc(cmd).call(check = false, timeout = within.toMillis, mergeErrIntoOut = true)
      val lines = r.out.lines().filter(_.trim.nonEmpty)
      if r.exitCode == 0 then Right(lines.lastOption.getOrElse("ok"))
      else Left(s"exit code ${r.exitCode} (stopped if it took over ${within.toMinutes} minutes):\n${lines.takeRight(8).mkString("\n")}")
    catch case e: java.io.IOException => Left(s"cannot run ${cmd.head}: ${e.getMessage}")
}
