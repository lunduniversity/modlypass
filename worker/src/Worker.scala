// modlypass worker: starts a model server on an HPC GPU node: Ollama (default; it also checks that
// the model really is on the GPU), or vLLM from an Apptainer image (--engine vllm). With Ollama, run
// it inside a Slurm job AFTER `module load ollama/...` (module is a shell function, so it cannot be
// called from here). With --gateway (or GATEWAY_URL in the settings file) it then
// connects out to the gateway over WebSocket (PROTOCOL.md, common/src/WorkerLink.scala); without
// it, it prints the SSH tunnel command as in iterations 0 and 1. With --attach it uses a model
// server that already runs instead of starting one.
//
//   scala run worker -- [--bind 127.0.0.1|0.0.0.0] [--port N] [--model NAME] [--ctx N] ...
//   scala run worker -- --gateway wss://host/modlypass/worker [--key-file FILE]
//   scala run worker -- --attach http://127.0.0.1:11434 --gateway ws://127.0.0.1:8099/modlypass/worker
//
// Pure core (argument parsing, JSON interpretation, hint text) is separated from the effectful
// driver (`start`), which spawns processes with os-lib and probes Ollama with the JDK HttpClient.

import java.net.URI
import java.net.http.{HttpClient, HttpRequest, HttpResponse}
import java.time.Duration

@main def startModelWorker(args: String*): Unit = Worker.run(args)

object Worker {

  type Host = String
  type Port = Int
  type ModelName = String

  /** Runtime files (log, info) go to the XDG state directory, never into a git clone such as ~/modlypass. */
  def stateDir: os.Path =
    sys.env.get("XDG_STATE_HOME").filter(_.startsWith("/")).map(os.Path(_)).getOrElse(os.home / ".local" / "state") / "modlypass"

  /** The model server the worker starts. */
  enum Engine { case Ollama, Vllm }

  /** What only the vLLM engine needs (PRD: Idea engineOption). `modelDir` holds the weights; the
    * model name users see is Settings.model. */
  case class Vllm(
    sif: Option[os.Path] = None,
    modelDir: Option[os.Path] = None,
    cacheDir: os.Path = os.home / "vllm_cache",
    args: List[String] = Nil // passed on to `vllm serve` as they are
  )

  case class Settings(
    bind: Host = "127.0.0.1",
    port: Port = 11500,
    model: ModelName = "qwen3-coder:30b",
    contextLength: Int = 65536,
    keepAlive: String = "1h",
    modelsDir: os.Path = os.home / ".ollama" / "models",
    logFile: os.Path = Worker.stateDir / "ollama.log",
    infoFile: os.Path = Worker.stateDir / "worker.properties",
    loginHost: Host = "cosmos.lunarc.lu.se",
    warmUpTokens: Int = 4000,
    gateway: Option[String] = None,
    keyFile: os.Path = os.home / ".config" / "modlypass" / "worker-key",
    attach: Option[String] = None,
    slots: Int = 1,
    engine: Engine = Engine.Ollama,
    vllm: Vllm = Vllm(),
    check: Boolean = false
  )

  /** One settings file shared by all modlypass parts (KEY=value lines). */
  def configFile: os.Path = os.home / ".config" / "modlypass" / "settings.conf"

  val usage: String =
    """usage: scala run worker -- [options]
      |  --check            check what the worker needs (Java, key, gateway, GPU, files, container), one line
      |                     each, then stop without loading a model; exit code 1 if something failed
      |  --bind HOST        127.0.0.1 (default, needs ssh to the node) or 0.0.0.0 (reachable by all cluster users)
      |  --port N           Ollama port on the node (default 11500; not 11434, the node may be shared)
      |  --model NAME       model to load (default qwen3-coder:30b)
      |  --ctx N            context length in tokens (default 65536)
      |  --keep-alive DUR   how long Ollama keeps the model loaded when idle (default 1h)
      |  --models-dir DIR   OLLAMA_MODELS (default ~/.ollama/models)
      |  --log FILE         Ollama server log (default ~/.local/state/modlypass/ollama.log)
      |  --info FILE        where node and port are written (default ~/.local/state/modlypass/worker.properties)
      |  --login-host HOST  HPC login node, used in the printed tunnel command (default cosmos.lunarc.lu.se)
      |  --warm-up-tokens N size of the warm-up chat request sent before ready (default 4000, 0 = none)
      |  --gateway URL      connect out to the gateway, e.g. wss://host/modlypass/worker (settings: GATEWAY_URL);
      |                     without it the worker prints an SSH tunnel command instead
      |  --key-file FILE    worker key, readable by you only (default ~/.config/modlypass/worker-key; settings: WORKER_KEY_FILE)
      |  --attach URL       use a model server that already runs, e.g. http://127.0.0.1:11434,
      |                     instead of starting Ollama on a GPU (needs --gateway)
      |  --slots N          how many requests the gateway may send at once (default 1; for vLLM e.g. 16)
      |  --engine NAME      ollama (default) or vllm
      |with --engine vllm (then --model is the name users see, --ctx the most tokens per request):
      |  --vllm-sif FILE    the Apptainer image
      |  --vllm-model DIR   the model's weights
      |  --vllm-cache DIR   vLLM's cache (default ~/vllm_cache)
      |  --vllm-args ARGS   more options for vllm serve, in one string, separated by spaces""".stripMargin

  // ---------- pure core ----------

  def parseArgs(args: Seq[String], base: Settings = Settings()): Either[String, Settings] =
    args match
      case Seq() => Right(base)
      case Seq("--help", _*) | Seq("-h", _*) => Left(usage)
      case Seq("--check", rest*) => parseArgs(rest, base.copy(check = true))
      case Seq(flag) => Left(s"missing value for $flag\n$usage")
      case Seq(flag, value, rest*) => applyFlag(base, flag, value).flatMap(parseArgs(rest, _))

  private def applyFlag(s: Settings, flag: String, value: String): Either[String, Settings] =
    flag match
      case "--bind" =>
        if value == "127.0.0.1" || value == "0.0.0.0" then Right(s.copy(bind = value))
        else Left(s"--bind must be 127.0.0.1 or 0.0.0.0, got $value")
      case "--port" =>
        value.toIntOption.filter(p => p > 1024 && p < 65536)
          .toRight(s"--port must be a number in 1025..65535, got $value")
          .map(p => s.copy(port = p))
      case "--model" => Right(s.copy(model = value))
      case "--ctx" =>
        value.toIntOption.filter(_ >= 2048)
          .toRight(s"--ctx must be a number >= 2048, got $value")
          .map(n => s.copy(contextLength = n))
      case "--keep-alive" => Right(s.copy(keepAlive = value))
      case "--models-dir" => Right(s.copy(modelsDir = os.Path(value, os.pwd)))
      case "--log" => Right(s.copy(logFile = os.Path(value, os.pwd)))
      case "--info" => Right(s.copy(infoFile = os.Path(value, os.pwd)))
      case "--login-host" => Right(s.copy(loginHost = value))
      case "--warm-up-tokens" =>
        value.toIntOption.filter(n => n >= 0 && n <= s.contextLength / 2)
          .toRight(s"--warm-up-tokens must be a number in 0..${s.contextLength / 2}, got $value")
          .map(n => s.copy(warmUpTokens = n))
      case "--gateway" => LinkRules.checkGatewayUrl(value).map(u => s.copy(gateway = Some(u)))
      case "--key-file" => Right(s.copy(keyFile = os.Path(value, os.pwd)))
      case "--attach" => checkAttachUrl(value).map(u => s.copy(attach = Some(u)))
      case "--slots" =>
        value.toIntOption.filter(n => n >= 1 && n <= MaxSlots)
          .toRight(s"--slots must be a number in 1..$MaxSlots, got $value")
          .map(n => s.copy(slots = n))
      case "--engine" =>
        Engine.values.find(_.toString.toLowerCase == value)
          .toRight(s"--engine must be ollama or vllm, got $value")
          .map(e => s.copy(engine = e))
      case "--vllm-sif" => Right(s.copy(vllm = s.vllm.copy(sif = Some(os.Path(value, os.pwd)))))
      case "--vllm-model" => Right(s.copy(vllm = s.vllm.copy(modelDir = Some(os.Path(value, os.pwd)))))
      case "--vllm-cache" => Right(s.copy(vllm = s.vllm.copy(cacheDir = os.Path(value, os.pwd))))
      case "--vllm-args" => Right(s.copy(vllm = s.vllm.copy(args = value.split("\\s+").filter(_.nonEmpty).toList)))
      case other => Left(s"unknown option $other\n$usage")

  val MaxSlots = 64

  /** What to do when the worker has no key: the gateway refuses every worker without one. */
  def missingKeyHint(keyFile: os.Path): String =
    s"""no worker key in $keyFile; the gateway refuses workers without one.
       |On the gateway host:  scala run gateway -- worker-key new <name>
       |then put the key it prints into $keyFile here and run:  chmod 600 $keyFile""".stripMargin

  /** An already running model server: http(s), no trailing slash. */
  def checkAttachUrl(url: String): Either[String, String] =
    val u = url.trim.stripSuffix("/")
    if u.matches("""https?://[^/\s]+""") then Right(u)
    else Left(s"--attach must look like http://127.0.0.1:11434, got '$url'")

  /** Settings from the shared settings file; command-line flags are applied after these. */
  def fromConfig(conf: Map[String, String], base: Settings = Settings()): Either[String, Settings] =
    for
      withGateway <- conf.get("GATEWAY_URL").map(_.trim).filter(_.nonEmpty) match
        case Some(u) => LinkRules.checkGatewayUrl(u).map(g => base.copy(gateway = Some(g))).left.map(m => s"GATEWAY_URL: $m")
        case None => Right(base)
      withKey = conf.get("WORKER_KEY_FILE").map(_.trim).filter(_.startsWith("/"))
        .fold(withGateway)(f => withGateway.copy(keyFile = os.Path(f)))
    yield withKey

  /** Arguments that only make sense together. */
  def checkCombination(s: Settings): Either[String, Settings] =
    if s.attach.isDefined && s.gateway.isEmpty then Left("--attach needs --gateway (or GATEWAY_URL)")
    else if s.engine == Engine.Vllm && s.attach.isEmpty && (s.vllm.sif.isEmpty || s.vllm.modelDir.isEmpty) then
      Left("--engine vllm needs --vllm-sif and --vllm-model")
    else if s.engine == Engine.Vllm && s.bind != "127.0.0.1" then
      Left("--engine vllm listens on 127.0.0.1 only")
    else Right(s)

  /** The hello this worker sends (PROTOCOL.md). One slot by default: Ollama runs one request at a
    * time unless OLLAMA_NUM_PARALLEL says otherwise; vLLM batches many, so give it more (--slots).
    */
  def helloFor(s: Settings, node: Host, gpu: String): Protocol.ToGateway.Hello =
    Protocol.ToGateway.Hello(Protocol.Version, s.model, node, gpu, s.slots).asInstanceOf[Protocol.ToGateway.Hello]

  /** Environment for `ollama serve`. OLLAMA_HOST decides both bind address and port. */
  def ollamaEnv(s: Settings): Map[String, String] = Map(
    "OLLAMA_HOST" -> s"${s.bind}:${s.port}",
    "OLLAMA_MODELS" -> s.modelsDir.toString,
    "OLLAMA_CONTEXT_LENGTH" -> s.contextLength.toString,
    "OLLAMA_KEEP_ALIVE" -> s.keepAlive
  )

  /** The command that starts vLLM. The API key is not here: other users of a shared node can see
    * command lines with ps, so it goes in the environment (vllmEnv). */
  def vllmCommand(s: Settings, sif: os.Path, modelDir: os.Path): Seq[String] =
    containerCommand(s, sif, modelDir) ++ Seq("vllm", "serve", "/model", "--served-model-name", s.model, "--host", "127.0.0.1", "--port", s.port.toString,
      "--max-model-len", s.contextLength.toString, "--enable-prefix-caching", "--enable-auto-tool-choice")
      ++ s.vllm.args

  /** The image with the GPU, the cache and the model; the command to run in it comes after this. */
  def containerCommand(s: Settings, sif: os.Path, modelDir: os.Path): Seq[String] =
    Seq("apptainer", "exec", "--nv", "--bind", s"${s.vllm.cacheDir}:/cache", "--bind", s"$modelDir:/model:ro", sif.toString)

  /** Apptainer passes APPTAINERENV_X into the container as X. */
  def vllmEnv(apiKey: String): Map[String, String] = Map(
    "APPTAINERENV_VLLM_API_KEY" -> apiKey,
    "APPTAINERENV_HF_HOME" -> "/cache/hf",
    "APPTAINERENV_HF_HUB_OFFLINE" -> "1",
    "APPTAINERENV_VLLM_CACHE_ROOT" -> "/cache/vllm"
  )

  /** Is `model` among the models in an OpenAI /v1/models reply? */
  def servesModel(modelsJson: String, model: ModelName): Either[String, Boolean] =
    try Right(ujson.read(modelsJson)("data").arr.exists(_("id").str == model))
    catch case e: Exception => Left(s"unparseable /v1/models reply: ${e.getMessage}")

  /** Ollama names without a tag mean `:latest`. */
  def sameModel(a: ModelName, b: ModelName): Boolean =
    def norm(m: ModelName) = if m.contains(':') then m else s"$m:latest"
    norm(a) == norm(b)

  private def field(m: ujson.Value, key: String): Option[ujson.Value] = m.obj.get(key)

  private def names(m: ujson.Value): List[ModelName] =
    List("name", "model").flatMap(k => field(m, k).map(_.str))

  /** Is `model` among the models in an /api/tags reply? */
  def hasModel(tagsJson: String, model: ModelName): Either[String, Boolean] =
    try Right(ujson.read(tagsJson)("models").arr.exists(m => names(m).exists(sameModel(_, model))))
    catch case e: Exception => Left(s"unparseable /api/tags reply: ${e.getMessage}")

  /** Share of the loaded model that sits in GPU memory (1.0 = fully on GPU), from an /api/ps reply. */
  def gpuShare(psJson: String, model: ModelName): Either[String, Double] =
    try
      ujson.read(psJson)("models").arr.find(m => names(m).exists(sameModel(_, model))) match
        case None => Left(s"model $model is not loaded")
        case Some(m) =>
          val size = field(m, "size").map(_.num).getOrElse(0.0)
          val vram = field(m, "size_vram").map(_.num).getOrElse(0.0)
          if size <= 0 then Left("Ollama reports model size 0") else Right(vram / size)
    catch case e: Exception => Left(s"unparseable /api/ps reply: ${e.getMessage}")

  /** The SSH command to run on the gateway host to reach this worker. */
  def tunnelCommand(user: String, node: Host, s: Settings): String =
    if s.bind == "127.0.0.1" then s"ssh -N -L ${s.port}:localhost:${s.port} -J $user@${s.loginHost} $user@$node"
    else s"ssh -N -L ${s.port}:$node:${s.port} $user@${s.loginHost}"

  /** Body of the warm-up request: an OpenAI chat completion whose prompt is roughly `tokens`
    * tokens of Scala-like filler, asking for a one-word reply. This filler is about 2.25
    * characters per token (measured with a Qwen tokenizer: 4000 characters gave 1767 tokens).
    * The first real request after loading a model was slow (25 s to the first token on an A40),
    * later ones fast; this request takes that cost before any user does. */
  def warmUpRequest(model: ModelName, tokens: Int): String =
    val targetChars = tokens * 9 / 4
    val lines = Iterator.from(1).map(i => s"def step$i(x: Int): Int = x * $i + ${i % 7} // step $i of the warm-up")
    val code = lines.scanLeft(("", 0)) { case ((_, n), l) => (l, n + l.length + 1) }
      .drop(1).takeWhile(_._2 <= targetChars).map(_._1).mkString("\n")
    ujson.Obj(
      "model" -> model,
      "stream" -> false,
      "max_tokens" -> 8,
      "temperature" -> 0,
      "messages" -> ujson.Arr(
        ujson.Obj("role" -> "system", "content" -> "You are a terse assistant."),
        ujson.Obj("role" -> "user", "content" -> s"Read this Scala code and reply with the single word OK.\n\n$code")
      )
    ).render()

  /** Token counts from the `usage` field of an OpenAI chat completion reply. */
  def usageOf(replyJson: String): Either[String, (promptTokens: Int, completionTokens: Int)] =
    try
      val u = ujson.read(replyJson)("usage")
      Right((promptTokens = u("prompt_tokens").num.toInt, completionTokens = u("completion_tokens").num.toInt))
    catch case e: Exception => Left(s"no usage in chat reply: ${e.getMessage}")

  /** Contents of the info file that tells the gateway side where the worker is. */
  def infoText(node: Host, s: Settings, startedAt: String): String =
    List(
      s"node=$node",
      s"bind=${s.bind}",
      s"port=${s.port}",
      s"model=${s.model}",
      s"contextLength=${s.contextLength}",
      s"startedAt=$startedAt"
    ).mkString("", "\n", "\n")

  // ---------- effectful driver ----------

  def run(args: Seq[String]): Unit =
    val settings = for
      conf <- readConfig()
      base <- fromConfig(conf)
      s <- parseArgs(args, base)
      ok <- checkCombination(s)
    yield ok
    settings match
      case Left(msg) => fail(msg)
      case Right(s) if s.check => Check.run(s, say)
      case Right(s) if s.attach.isDefined => attach(s)
      case Right(s) => start(s)

  private def readConfig(): Either[String, Map[String, String]] =
    if !os.exists(configFile) then Right(Map.empty)
    else
      try
        val p = java.util.Properties()
        scala.util.Using.resource(java.nio.file.Files.newBufferedReader(configFile.toNIO))(p.load)
        import scala.jdk.CollectionConverters.*
        Right(p.asScala.toMap.map((k, v) => k.trim -> v.trim.stripPrefix("\"").stripSuffix("\"")))
      catch case e: java.io.IOException => Left(s"cannot read $configFile: ${e.getMessage}")

  /** The worker key, if the file exists. Refuses a file that others can read, as ssh does. */
  def readKey(file: os.Path): Either[String, Option[String]] =
    if !os.exists(file) then Right(None)
    else
      val perms = java.nio.file.attribute.PosixFilePermissions.toString(java.nio.file.Files.getPosixFilePermissions(file.toNIO))
      if !Keys.ownerOnly(perms) then Left(s"$file can be read by others; run: chmod 600 $file")
      else
        val key = os.read(file).trim
        if Keys.kindOf(key).contains(Keys.Kind.Worker) then Right(Some(key))
        else Left(s"$file does not hold a worker key (it should start with ${Keys.Kind.Worker.prefix})")

  /** Connect out to the gateway and relay to `backend`. Returns the running link. */
  private def connectOut(s: Settings, gatewayUrl: String, backend: String, node: Host, gpu: String,
      status: () => Protocol.ToGateway.Status = () => new Protocol.ToGateway.Status(),
      backendKey: Option[String] = None): WorkerLink.Running =
    val key = readKey(s.keyFile) match
      case Left(msg) => fail(msg)
      case Right(None) => fail(missingKeyHint(s.keyFile))
      case Right(k) => k
    if LinkRules.unencryptedToOtherHost(gatewayUrl) then
      say("WARNING: plain ws:// to another host: the worker key and prompts travel unencrypted (allowed only until HTTPS works)")
    say(s"connecting out to the gateway at $gatewayUrl")
    val link = WorkerLink.start(
      WorkerLink.Config(URI.create(gatewayUrl), key, backend, helloFor(s, node, gpu), status = status, backendKey = backendKey),
      line => say(line))
    // Ctrl-C or the end of the Slurm job: close normally (1000) so the gateway knows at once.
    Runtime.getRuntime.addShutdownHook(Thread(() => link.stop()))
    link

  /** Use a model server that already runs (no GPU check, no Ollama start), e.g. for local tests. */
  private def attach(s: Settings): Unit =
    val node = java.net.InetAddress.getLocalHost.getHostName
    val backend = s.attach.get
    Http.get(s"$backend/v1/models", Duration.ofSeconds(10)) match
      case Left(msg) => fail(s"the model server at $backend does not answer: $msg")
      case Right(_) =>
        say(s"attached to the model server at $backend")
        connectOut(s, s.gateway.get, backend, node, "attached", statusSource(s, None)).join()

  /** The end time Slurm prints with `squeue -o %e` (local time, no zone), or None for UNLIMITED,
   *  N/A or anything else that is not a time. */
  def parseSlurmTime(text: String, zone: java.time.ZoneId): Option[java.time.Instant] =
    try Some(java.time.LocalDateTime.parse(text.trim).atZone(zone).toInstant)
    catch case _: java.time.format.DateTimeParseException => None

  /** How long to wait so the worker stops `margin` before the job ends (zero if that is past). */
  def stopDelay(end: java.time.Instant, now: java.time.Instant, margin: Duration): Duration =
    val d = Duration.between(now, end.minus(margin))
    if d.isNegative then Duration.ZERO else d

  /** One line of `nvidia-smi --query-gpu=utilization.gpu,memory.used,memory.total
   *  --format=csv,noheader,nounits`, e.g. "37, 24680, 46068". */
  def parseGpuUse(line: String): Option[(utilPercent: Int, usedMiB: Long, totalMiB: Long)] =
    line.split(',').map(_.trim).toList match
      case List(u, used, total) =>
        for
          a <- u.toIntOption
          b <- used.toLongOption
          c <- total.toLongOption
        yield (utilPercent = a, usedMiB = b, totalMiB = c)
      case _ => None

  /** The output of `squeue -h -u USER -o %i|%T|%P|%S`: job id, state, partition, and the start
   *  time (expected start for a waiting job; N/A when Slurm does not know), as UTC instants. */
  def parseQueue(text: String, zone: java.time.ZoneId): List[Protocol.QueuedJob] =
    text.linesIterator.map(_.trim).filter(_.nonEmpty).flatMap { line =>
      line.split('|').toList match
        case List(id, state, partition, start) if id.nonEmpty =>
          Some(Protocol.QueuedJob(id, state, partition, parseSlurmTime(start, zone).map(_.toString).getOrElse("")))
        case _ => None
    }.toList

  /** How often the worker asks Slurm for its queue: rarely, to spare the Slurm controller. */
  val QueueEvery: Duration = Duration.ofMinutes(5)

  /** Run a command quietly; its output, or None if it fails or is missing. */
  private def runQuiet(cmd: String*): Option[String] =
    try
      val r = os.proc(cmd).call(check = false, timeout = 10000, stderr = os.Pipe)
      if r.exitCode == 0 then Some(r.out.text()) else None
    catch case scala.util.control.NonFatal(_) => None

  /** What the worker reports in its status messages (protocol version 2). GPU use is read at
   *  each call; the Slurm queue at most every QueueEvery. */
  private def statusSource(s: Settings, end: Option[java.time.Instant]): () => Protocol.ToGateway.Status =
    val zone = java.time.ZoneId.systemDefault()
    val user = System.getProperty("user.name")
    val queueCache = java.util.concurrent.atomic.AtomicReference[(at: Long, jobs: List[Protocol.QueuedJob])](
      (at = System.nanoTime() - QueueEvery.toNanos - 1, jobs = Nil))
    () =>
      val gpu = runQuiet("nvidia-smi", "--query-gpu=utilization.gpu,memory.used,memory.total", "--format=csv,noheader,nounits")
        .flatMap(t => parseGpuUse(t.linesIterator.nextOption().getOrElse("")))
      val cached = queueCache.get()
      val jobs =
        if System.nanoTime() - cached.at < QueueEvery.toNanos then cached.jobs
        else
          val fresh = runQuiet("squeue", "-h", "-u", user, "-o", "%i|%T|%P|%S").map(parseQueue(_, zone)).getOrElse(Nil)
          queueCache.set((at = System.nanoTime(), jobs = fresh))
          fresh
      new Protocol.ToGateway.Status(
        gpuUtilPercent = gpu.map(_.utilPercent).getOrElse(-1),
        gpuMemUsedMiB = gpu.map(_.usedMiB).getOrElse(-1L),
        gpuMemTotalMiB = gpu.map(_.totalMiB).getOrElse(-1L),
        model = s.model,
        contextLength = s.contextLength,
        jobId = sys.env.getOrElse("SLURM_JOB_ID", ""),
        jobEnds = end.map(_.toString).getOrElse(""),
        queue = jobs)

  /** Stop margin before the job's time limit, the same as --signal=TERM@120 in submit.sh. */
  val StopMargin: Duration = Duration.ofSeconds(120)

  /** The end time of the Slurm job this runs in, if any (asks squeue; None outside Slurm). */
  private def jobEnd(): Option[java.time.Instant] =
    sys.env.get("SLURM_JOB_ID").flatMap { id =>
      try
        val r = os.proc("squeue", "-h", "-j", id, "-o", "%e").call(check = false, timeout = 10000)
        if r.exitCode == 0 then parseSlurmTime(r.out.text(), java.time.ZoneId.systemDefault()) else None
      catch case scala.util.control.NonFatal(_) => None
    }

  /** Safety net besides Slurm's TERM signal: close the gateway connection normally (1000) and stop
   *  Ollama `StopMargin` before the job's time limit, so the gateway stops sending requests in time
   *  even if the signal does not reach this JVM. */
  /** A time as the reader's wall clock shows it, e.g. 2026-11-30 19:48:00. */
  def localTime(t: java.time.Instant, zone: java.time.ZoneId): String =
    java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss").withZone(zone).format(t)

  /** Set when the worker stops on purpose (Ctrl-C, Slurm's signal, the job's end), so that
   *  Ollama ending then is not reported as a failure. */
  private val stopping = java.util.concurrent.atomic.AtomicBoolean(false)

  private def stopBeforeJobEnd(jobEnds: Option[java.time.Instant], link: Option[WorkerLink.Running], proc: os.SubProcess): Unit =
    jobEnds.foreach { end =>
      val delay = stopDelay(end, java.time.Instant.now(), StopMargin)
      say(s"the Slurm job ends at ${localTime(end, java.time.ZoneId.systemDefault())}; the worker stops ${StopMargin.toSeconds} s before that")
      Thread.ofVirtual().start { () =>
        try
          Thread.sleep(delay.toMillis)
          stopping.set(true)
          say("the Slurm job ends soon: closing the gateway connection and stopping the model server")
          link.foreach(_.stop())
          proc.destroy()
        catch case _: InterruptedException => ()
      }
    }

  private def say(msg: String): Unit = println(s"[worker] $msg")

  private def fail(msg: String): Nothing =
    System.err.println(s"[worker] $msg")
    sys.exit(1)

  private def start(s: Settings): Unit = {
    val node = sys.env.getOrElse("SLURMD_NODENAME", java.net.InetAddress.getLocalHost.getHostName)
    say(s"node $node, Slurm job ${sys.env.getOrElse("SLURM_JOB_ID", "(none)")}")
    // Check the key before spending GPU time on loading a model the gateway would never get.
    if s.gateway.isDefined then
      readKey(s.keyFile) match
        case Left(msg) => fail(msg)
        case Right(None) => fail(missingKeyHint(s.keyFile))
        case Right(Some(_)) => ()

    val preflight = for
      gpus <- gpuNames()
      _ = gpus.foreach(g => say(s"GPU: $g"))
      _ <- s.engine match
        case Engine.Ollama => ollamaVersion().map(v => say(s"ollama: $v"))
        case Engine.Vllm => vllmFiles(s)
      _ <- portFree(s.bind, s.port)
    yield gpus
    val gpu = preflight match
      case Left(msg) => fail(msg)
      case Right(gpus) => gpus.headOption.map(_.takeWhile(_ != ',').trim).getOrElse("unknown")

    val base = s"http://127.0.0.1:${s.port}"
    val server = s.engine match
      case Engine.Ollama => startOllama(s, base)
      case Engine.Vllm => startVllm(s, base)
    val proc = server.proc

    server.ready match
      case Left(msg) =>
        proc.destroy()
        fail(msg)
      case Right(()) =>
        os.write.over(s.infoFile, infoText(node, s, java.time.Instant.now().toString), createFolders = true)
        val user = System.getProperty("user.name")
        say(s"ready: OpenAI-compatible API at $base/v1 on $node")
        say(s"info written to ${s.infoFile}")
        if s.bind == "0.0.0.0" then say("NOTE: bound to 0.0.0.0, so other cluster users can reach this server while it runs")
        val jobEnds = jobEnd()
        val link = s.gateway.map(g => connectOut(s, g, base, node, gpu, statusSource(s, jobEnds), server.apiKey))
        if link.isEmpty then say(s"on the gateway host, run:  ${tunnelCommand(user, node, s)}")
        // Only in a terminal; in a batch job Slurm's time limit ends the worker.
        if Option(System.console()).exists(_.isTerminal) then say(s"Ctrl-C stops the worker and ${s.engine}")
        stopBeforeJobEnd(jobEnds, link, proc)
        // On Ctrl-C or Slurm's TERM, shutdown hooks run at the same time: this one marks the stop
        // as wanted, os-lib's destroyOnExit hook stops the model server, which ends waitFor below.
        Runtime.getRuntime.addShutdownHook(Thread(() => stopping.set(true)))
        proc.waitFor()
        Thread.sleep(200) // let a shutdown in progress set the flag first
        link.foreach(_.stop())
        if stopping.get() then say(s"stopped; ${s.engine} stopped too")
        else
          say(s"${s.engine} exited unexpectedly with code ${proc.exitCode()}; see ${s.logFile}")
          sys.exit(1)
  }

  /** A model server that has been started: its process, whether it became ready, and its key. */
  private type Started = (proc: os.SubProcess, ready: Either[String, Unit], apiKey: Option[String])

  private def startOllama(s: Settings, base: String): Started =
    os.makeDir.all(s.logFile / os.up)
    say(s"starting ollama serve on ${s.bind}:${s.port}, log: ${s.logFile}")
    // destroyOnExit (os-lib default) stops the server when this JVM exits, e.g. on Ctrl-C.
    val proc = os.proc("ollama", "serve").spawn(env = ollamaEnv(s), stdout = s.logFile, mergeErrIntoOut = true)
    val ready = for
      _ <- waitUntilUp(proc, "ollama serve", s"$base/api/version", s.logFile, Duration.ofSeconds(60))
      tags <- Http.get(s"$base/api/tags", Duration.ofSeconds(10))
      present <- hasModel(tags, s.model)
      _ <- if present then Right(()) else Left(missingModelHint(s))
      loadSeconds <- loadModel(base, s)
      _ = say(f"model ${s.model} loaded in $loadSeconds%.1f s")
      ps <- Http.get(s"$base/api/ps", Duration.ofSeconds(10))
      share <- gpuShare(ps, s.model)
      _ <- warmUp(base, s, None)
    yield
      if share >= 0.99 then say(f"${share * 100}%.0f%% of the model is on the GPU")
      else say(f"WARNING: only ${share * 100}%.0f%% of the model is on the GPU; the rest runs on CPU and will be slow")
    (proc = proc, ready = ready, apiKey = None)

  /** vLLM loads the model at start, minutes for a large one, and answers /health when ready. */
  private val VllmStartWithin: Duration = Duration.ofMinutes(20)

  private def startVllm(s: Settings, base: String): Started =
    val key = java.util.UUID.randomUUID().toString // from SecureRandom; lives as long as this job
    os.makeDir.all(s.logFile / os.up)
    os.makeDir.all(s.vllm.cacheDir)
    val cmd = vllmCommand(s, s.vllm.sif.get, s.vllm.modelDir.get) // checked in checkCombination
    say(s"starting vllm serve on 127.0.0.1:${s.port} (takes minutes), log: ${s.logFile}")
    say(s"command: ${cmd.mkString(" ")}")
    val t0 = System.nanoTime()
    val proc = os.proc(cmd).spawn(env = vllmEnv(key), stdout = s.logFile, mergeErrIntoOut = true)
    val ready = for
      _ <- waitUntilUp(proc, "vllm serve", s"$base/health", s.logFile, VllmStartWithin)
      _ = say(f"vllm is up after ${(System.nanoTime() - t0) / 1e9}%.0f s")
      models <- Http.get(s"$base/v1/models", Duration.ofSeconds(10), Some(key))
      serves <- servesModel(models, s.model)
      _ <- if serves then Right(()) else Left(s"vllm does not serve ${s.model}: $models")
      _ <- if Http.get(s"$base/v1/models", Duration.ofSeconds(10)).isLeft then Right(())
           else Left("vllm answers without its API key; not connecting it to the gateway")
      _ <- warmUp(base, s, Some(key))
    yield ()
    (proc = proc, ready = ready, apiKey = Some(key))

  def vllmFiles(s: Settings): Either[String, Unit] =
    val problems = List(
      s.vllm.sif.filterNot(os.isFile(_)).map(f => s"no image $f"),
      s.vllm.modelDir.filterNot(d => os.isFile(d / "config.json")).map(d => s"no model in $d (config.json is missing)")
    ).flatten
    if problems.isEmpty then Right(()) else Left(problems.mkString("; "))

  def gpuNames(): Either[String, List[String]] =
    try
      val r = os.proc("nvidia-smi", "--query-gpu=name,memory.total", "--format=csv,noheader")
        .call(check = false, stderr = os.Pipe)
      val lines = r.out.lines().map(_.trim).filter(_.nonEmpty).toList
      if r.exitCode == 0 && lines.nonEmpty then Right(lines)
      else Left(s"nvidia-smi found no GPU (exit ${r.exitCode}): ${r.err.text().trim}")
    catch case e: java.io.IOException => Left(s"nvidia-smi not available, is this a GPU node? (${e.getMessage})")

  def ollamaVersion(): Either[String, String] =
    try
      val r = os.proc("ollama", "--version").call(check = false, mergeErrIntoOut = true)
      // Without a running server, ollama also prints a "could not connect" warning; keep the version line.
      val line = r.out.lines().find(_.contains("version")).getOrElse(r.out.text().trim)
      Right(line.trim.stripPrefix("Warning:").trim)
    catch case e: java.io.IOException => Left(s"ollama not found on PATH; run `module load ollama/<version>` first (${e.getMessage})")

  def portFree(bind: Host, port: Port): Either[String, Unit] =
    try
      java.net.ServerSocket(port, 1, java.net.InetAddress.getByName(bind)).close()
      Right(())
    catch case e: java.io.IOException => Left(s"port $port on $bind is taken; choose another with --port (${e.getMessage})")

  private def waitUntilUp(proc: os.SubProcess, name: String, url: String, log: os.Path, timeout: Duration): Either[String, Unit] =
    val deadline = System.nanoTime() + timeout.toNanos
    def tailOfLog = if os.exists(log) then os.read.lines(log).takeRight(15).mkString("\n") else "(no log)"
    @annotation.tailrec
    def loop(): Either[String, Unit] =
      if !proc.isAlive() then Left(s"$name exited with code ${proc.exitCode()}; last log lines:\n$tailOfLog")
      else if Http.get(url, Duration.ofSeconds(2)).isRight then Right(())
      else if System.nanoTime() > deadline then Left(s"$name did not answer within ${timeout.toSeconds} s; last log lines:\n$tailOfLog")
      else
        Thread.sleep(500)
        loop()
    loop()

  private def loadModel(base: String, s: Settings): Either[String, Double] =
    // A generate request without a prompt only loads the model; it can take minutes from disk.
    val body = ujson.Obj("model" -> s.model, "keep_alive" -> s.keepAlive, "stream" -> false).render()
    val t0 = System.nanoTime()
    Http.postJson(s"$base/api/generate", body, Duration.ofMinutes(10)).map(_ => (System.nanoTime() - t0) / 1e9)

  /** Sends the warm-up request through the OpenAI-compatible API, the same path users take.
    * A failure here means the chat API does not work, so the worker must not report ready. */
  private def warmUp(base: String, s: Settings, apiKey: Option[String]): Either[String, Unit] =
    if s.warmUpTokens == 0 then
      say("warm-up skipped (--warm-up-tokens 0)")
      Right(())
    else
      say(s"warm-up: chat request of about ${s.warmUpTokens} tokens ...")
      val t0 = System.nanoTime()
      for
        reply <- Http.postJson(s"$base/v1/chat/completions", warmUpRequest(s.model, s.warmUpTokens), Duration.ofMinutes(5), apiKey)
          .left.map(e => s"warm-up request failed, so the chat API does not work: $e")
        seconds = (System.nanoTime() - t0) / 1e9
        usage = usageOf(reply)
      yield usage match
        case Right(u) =>
          say(f"warm-up done in $seconds%.1f s (${u.promptTokens} prompt tokens, ${u.promptTokens / seconds}%.0f tokens/s)")
        case Left(_) =>
          say(f"warm-up done in $seconds%.1f s (no token counts in the reply)")

  private def missingModelHint(s: Settings): String =
    s"""model ${s.model} not found in ${s.modelsDir}.
       |Pull it into that directory, e.g. on the login node (needs internet):
       |  OLLAMA_MODELS=${s.modelsDir} ollama serve &   then   ollama pull ${s.model}""".stripMargin

  /** Thin JDK HttpClient wrapper. Left carries the reason; a non-2xx status is a failure, never data. */
  object Http {
    private val client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build()

    def get(url: String, timeout: Duration, key: Option[String] = None): Either[String, String] =
      send(request(url, timeout, key).GET().build())

    private def request(url: String, timeout: Duration, key: Option[String]): HttpRequest.Builder =
      val b = HttpRequest.newBuilder(URI.create(url)).timeout(timeout)
      key.foreach(k => b.header("Authorization", s"Bearer $k"))
      b

    def postJson(url: String, body: String, timeout: Duration, key: Option[String] = None): Either[String, String] =
      send(request(url, timeout, key)
        .header("Content-Type", "application/json")
        .POST(HttpRequest.BodyPublishers.ofString(body)).build())

    /** The reply whatever its status, for a caller that wants to look at e.g. a 503. */
    def getAny(url: String, timeout: Duration): Either[String, (status: Int, body: String)] =
      reply(request(url, timeout, None).GET().build())

    private def send(req: HttpRequest): Either[String, String] =
      reply(req).flatMap { r =>
        if r.status / 100 == 2 then Right(r.body)
        else Left(s"${req.method()} ${req.uri()} -> HTTP ${r.status}: ${r.body.take(300)}")
      }

    private def reply(req: HttpRequest): Either[String, (status: Int, body: String)] =
      try
        val res = client.send(req, HttpResponse.BodyHandlers.ofString())
        Right((status = res.statusCode(), body = res.body()))
      catch case e: Exception => Left(s"${req.method()} ${req.uri()} -> ${e.getClass.getSimpleName}: ${e.getMessage}")
  }
}
