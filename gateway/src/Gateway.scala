// modlypass gateway: a byte pipe from /modlypass/v1/* to an OpenAI-compatible backend,
// streaming replies back chunk by chunk, plus a health check, a public info page and a
// metadata log. Jetty 12 behind the facade in Server.scala, java.net.http to the backend,
// virtual threads; ujson for reading the model name and token counts.
//
//   scala run gateway -- [--bind 127.0.0.1|0.0.0.0] [--port N] [--backend URL] [--log FILE] [--config FILE]
//   scala run gateway -- usage [--since YYYY-MM-DD] [--log FILE] [--config FILE]    what each key has used
//   scala run gateway -- worker-key new NAME | worker-key list | worker-key revoke NAME | worker-key revoke-all [--keys FILE]
//
// Settings: command line > config file (~/.config/modlypass/settings.conf, KEY=value) > defaults.
// Security (iterations 0 to 2): listens on 127.0.0.1 by default. With --bind 0.0.0.0 (so that
// the department's reverse proxy can reach it) the info page and health check are public, but
// the relay still refuses every non-loopback client, so nobody but local users (and SSH
// tunnels) can spend the HPC allocation.

import java.net.{InetAddress, URI}
import java.net.http.{HttpClient, HttpRequest, HttpResponse}
import java.time.{Duration, Instant}
import scala.concurrent.duration.FiniteDuration
import Server.Exchange

@main def runModelGateway(args: String*): Unit = Gateway.run(args)

object Gateway {

  /** Development versions are 0.0.x until 0.1.0-alpha; see the Roadmap in PRD.md. */
  val Version = "0.0.4"
  val Prefix = "/modlypass"
  val RelayPrefix = s"$Prefix/v1/"
  val SettingsPath = s"$Prefix/opencode.json"
  val WorkerPath = s"$Prefix/worker"
  val RepoUrl = "https://github.com/lunduniversity/modlypass"

  type Port = Int

  case class Settings(
    bind: String,
    port: Port,
    backend: URI,
    logFile: java.nio.file.Path,
    keysFile: java.nio.file.Path = KeyStore.defaultFile,
    workerNets: List[Access.Net] = Nil,     // besides loopback; e.g. the HPC centre's range
    trustedProxy: Option[String] = None,    // the reverse proxy whose X-Forwarded-For is believed
    plainWorkers: Boolean = false,          // allow workers over plain HTTP (only until HTTPS works)
    maxPerKey: Int = WorkerHub.Limits().maxPerKey, // requests in flight per API key
    maxSlots: Int = Routing.MaxSlots,       // requests in flight per worker, if it offers more
    maxWaitingPerKey: Int = WorkerHub.Limits().maxWaitingPerKey, // requests in the queue per API key
    thinking: Thinking.Mode = Thinking.Mode.Client, // whether the model may think before it answers
    publicUrl: Option[String] = None        // the gateway's address in the settings that students fetch
  )

  /** Loopback only (the default), or all interfaces so a reverse proxy on another host can connect. */
  val BindChoices: List[String] = List("127.0.0.1", "0.0.0.0")

  /** One settings file shared by all modlypass parts (KEY=value lines). */
  val defaultConfigFile: java.nio.file.Path =
    java.nio.file.Path.of(System.getProperty("user.home"), ".config", "modlypass", "settings.conf")

  /** Runtime files go to the XDG state directory, as for the worker. */
  val defaultLogFile: java.nio.file.Path =
    sys.env.get("XDG_STATE_HOME").filter(_.startsWith("/")).map(java.nio.file.Path.of(_))
      .getOrElse(java.nio.file.Path.of(System.getProperty("user.home"), ".local", "state"))
      .resolve("modlypass").resolve("gateway.log")

  /** Tolerate shell-style quoting (KEY="value"), which java.util.Properties would keep as part of the value. */
  def unquote(v: String): String =
    val t = v.trim
    if t.length >= 2 && (t.head == '"' || t.head == '\'') && t.last == t.head then t.substring(1, t.length - 1) else t

  val defaults: Map[String, String] = Map(
    "BIND" -> "127.0.0.1",
    "PORT" -> "8099",
    "BACKEND" -> "http://127.0.0.1:11500",
    "LOG" -> defaultLogFile.toString,
    "KEYS" -> KeyStore.defaultFile.toString,
    "WORKER_NETS" -> "",
    "TRUSTED_PROXY" -> "",
    "PLAIN_WORKERS" -> "false",
    "MAX_PER_KEY" -> WorkerHub.Limits().maxPerKey.toString,
    "MAX_SLOTS" -> Routing.MaxSlots.toString,
    "MAX_WAITING_PER_KEY" -> WorkerHub.Limits().maxWaitingPerKey.toString,
    "THINKING" -> Thinking.Mode.Client.label,
    "PUBLIC_URL" -> ""
  )

  val usage: String =
    """usage: scala run gateway -- [--bind 127.0.0.1|0.0.0.0] [--port N] [--backend URL] [--log FILE] [--config FILE]
      |  config file keys: BIND, PORT, BACKEND, LOG (default file ~/.config/modlypass/settings.conf)
      |  workers: KEYS (key store), WORKER_NETS (e.g. 192.0.2.0/24; empty = loopback only),
      |           TRUSTED_PROXY (reverse proxy address), PLAIN_WORKERS (true only until HTTPS works)
      |  sharing: MAX_PER_KEY (requests at once per API key, default 2; more wait for their turn),
      |           MAX_WAITING_PER_KEY (then refused with 429, default 8),
      |           MAX_SLOTS (at most this many at once per worker, also if it offers more)
      |  model:   THINKING (off: no thinking before the answer, for everybody; client: each request decides, default)
      |  clients: PUBLIC_URL (https://<public-host>/modlypass: then students can fetch /modlypass/opencode.json)
      |  --bind 0.0.0.0 lets a reverse proxy on another host connect; the API then needs an API key
      |  through the proxy over HTTPS (TRUSTED_PROXY), and stays open without a key on loopback only
      |  usage [--since YYYY-MM-DD] sums the log per API key
      |  keys: worker-key / api-key new NAME | list | revoke NAME
      |  default log: ~/.local/state/modlypass/gateway.log""".stripMargin

  // ---------- pure core ----------

  /** Command-line flags as config keys, plus an optional --config path. */
  def parseArgs(args: Seq[String]): Either[String, (overrides: Map[String, String], configFile: Option[String])] =
    @annotation.tailrec
    def loop(rest: Seq[String], acc: Map[String, String], cfg: Option[String]): Either[String, (overrides: Map[String, String], configFile: Option[String])] =
      rest match
        case Seq() => Right((overrides = acc, configFile = cfg))
        case Seq("--help", _*) | Seq("-h", _*) => Left(usage)
        case Seq(flag) => Left(s"missing value for $flag\n$usage")
        case Seq("--bind", v, more*) => loop(more, acc + ("BIND" -> v), cfg)
        case Seq("--port", v, more*) => loop(more, acc + ("PORT" -> v), cfg)
        case Seq("--backend", v, more*) => loop(more, acc + ("BACKEND" -> v), cfg)
        case Seq("--log", v, more*) => loop(more, acc + ("LOG" -> v), cfg)
        case Seq("--config", v, more*) => loop(more, acc, Some(v))
        case Seq(other, _*) => Left(s"unknown option $other\n$usage")
    loop(args, Map.empty, None)

  /** Later maps win: defaults, then config file, then command line. */
  def resolve(layers: Map[String, String]*): Either[String, Settings] =
    val merged = layers.foldLeft(Map.empty[String, String])(_ ++ _)
    for
      bind <- merged.get("BIND").map(_.trim).filter(BindChoices.contains)
        .toRight(s"BIND must be ${BindChoices.mkString(" or ")}, got ${merged.getOrElse("BIND", "(none)")}")
      port <- merged.get("PORT").flatMap(_.trim.toIntOption).filter(p => p > 1024 && p < 65536)
        .toRight(s"PORT must be a number in 1025..65535, got ${merged.getOrElse("PORT", "(none)")}")
      backend <- parseBackend(merged.getOrElse("BACKEND", ""))
      log <- merged.get("LOG").map(_.trim).filter(_.startsWith("/")).map(java.nio.file.Path.of(_))
        .toRight(s"LOG must be an absolute file path, got ${merged.getOrElse("LOG", "(none)")}")
      keys <- merged.get("KEYS").map(_.trim).filter(_.startsWith("/")).map(java.nio.file.Path.of(_))
        .toRight(s"KEYS must be an absolute file path, got ${merged.getOrElse("KEYS", "(none)")}")
      nets <- Access.parseNets(merged.getOrElse("WORKER_NETS", "")).left.map(m => s"WORKER_NETS: $m")
      proxy <- merged.get("TRUSTED_PROXY").map(_.trim).filter(_.nonEmpty) match
        case None => Right(None)
        case Some(p) => Access.ipv4(p).map(_ => Some(p)).toRight(s"TRUSTED_PROXY must be an IPv4 address, got '$p'")
      plain <- merged.getOrElse("PLAIN_WORKERS", "false").trim.toLowerCase match
        case "true" => Right(true)
        case "false" => Right(false)
        case other => Left(s"PLAIN_WORKERS must be true or false, got '$other'")
      perKey <- number(merged, "MAX_PER_KEY")
      slots <- number(merged, "MAX_SLOTS")
      waiting <- number(merged, "MAX_WAITING_PER_KEY")
      thinking <- Thinking.parse(merged.getOrElse("THINKING", ""))
      publicUrl <- ClientSettings.parsePublicUrl(merged.getOrElse("PUBLIC_URL", ""))
    yield Settings(bind, port, backend, log, keys, nets, proxy, plain, perKey, slots, waiting, thinking, publicUrl)

  /** A setting from 1 to the most slots a worker may have. */
  private def number(settings: Map[String, String], name: String): Either[String, Int] =
    val v = settings.getOrElse(name, defaults(name))
    v.trim.toIntOption.filter(n => n >= 1 && n <= Routing.MaxSlots).toRight(s"$name must be a number in 1..${Routing.MaxSlots}, got '$v'")

  private def parseBackend(s: String): Either[String, URI] =
    try
      val u = URI.create(s.trim.stripSuffix("/"))
      if (u.getScheme == "http" || u.getScheme == "https") && u.getHost != null then Right(u)
      else Left(s"BACKEND must be an http(s) URL, got '$s'")
    catch case _: IllegalArgumentException => Left(s"BACKEND is not a valid URL: '$s'")

  /** Map a gateway request path to the backend: /modlypass/v1/x?q -> BACKEND/v1/x?q. None if outside the relay. */
  def backendUri(backend: URI, path: String, rawQuery: Option[String]): Option[URI] =
    if !path.startsWith(RelayPrefix) || path.contains("..") then None
    else
      val suffix = path.stripPrefix(Prefix) // keeps the leading /v1/
      Some(URI.create(backend.toString + suffix + rawQuery.map("?" + _).getOrElse("")))

  def isLoopback(addr: InetAddress): Boolean = addr.isLoopbackAddress

  /** Request headers worth forwarding. Hop-by-hop and restricted ones (Host, Content-Length, ...) are not. */
  val forwardedHeaders: List[String] = List("Content-Type", "Accept")

  def jsonString(s: String): String =
    val escaped = s.flatMap {
      case '"' => "\\\""
      case '\\' => "\\\\"
      case '\n' => "\\n"
      case '\r' => "\\r"
      case '\t' => "\\t"
      case c if c < ' ' => f"\\u${c.toInt}%04x"
      case c => c.toString
    }
    s"\"$escaped\""

  /** What the log records about one request: metadata only, never prompts, code or replies. */
  case class Entry(
    time: Instant,
    method: String,
    path: String,
    status: Int,
    firstByteMs: Long,
    totalMs: Long,
    bytes: Long,
    from: String,
    model: Option[String] = None,
    stream: Option[Boolean] = None,
    usage: Option[(promptTokens: Int, completionTokens: Int)] = None,
    user: Option[String] = None, // the API key's name, never the key
    end: Option[String] = None, // how a worker's reply ended: done, gone or cut
    waitMs: Option[Long] = None // in the queue, part of totalMs; None if the request never reached a worker
  )

  /** Client-supplied text may reach the log only as a short run of harmless characters,
    * so nobody can forge log lines (a newline) or bloat the log. */
  def safeToken(s: String): String =
    val kept = s.filter(c => c.isLetterOrDigit || "._:/-+".contains(c)).take(80)
    if kept.isEmpty then "-" else kept

  /** One line of key=value pairs; `-` where a value is unknown. */
  def logLine(e: Entry): String =
    List(
      e.time.toString,
      e.method,
      safeToken(e.path),
      s"status=${e.status}",
      s"ttfb=${e.firstByteMs}ms",
      s"total=${e.totalMs}ms",
      s"wait=${e.waitMs.map(ms => s"${ms}ms").getOrElse("-")}",
      s"bytes=${e.bytes}",
      s"end=${e.end.getOrElse("-")}",
      s"model=${e.model.map(safeToken).getOrElse("-")}",
      s"stream=${e.stream.map(_.toString).getOrElse("-")}",
      s"prompt_tokens=${e.usage.map(_.promptTokens.toString).getOrElse("-")}",
      s"completion_tokens=${e.usage.map(_.completionTokens.toString).getOrElse("-")}",
      s"from=${safeToken(e.from)}",
      s"user=${e.user.map(safeToken).getOrElse("-")}"
    ).mkString(" ")

  /** The model name and stream flag from an OpenAI request body; nothing else is read. */
  def requestFacts(body: Array[Byte]): (model: Option[String], stream: Option[Boolean]) =
    try
      val obj = ujson.read(body).obj
      (model = obj.get("model").flatMap(_.strOpt), stream = obj.get("stream").flatMap(_.boolOpt))
    catch case _: Exception => (model = None, stream = None)

  private val PromptTokens = """"prompt_tokens"\s*:\s*(\d+)""".r
  private val CompletionTokens = """"completion_tokens"\s*:\s*(\d+)""".r

  /** Token counts from the end of a reply (a JSON body, or server-sent events whose last
    * chunk carries `usage`). Only the numbers are taken; the text around them is discarded. */
  def usageFromTail(tail: String): Option[(promptTokens: Int, completionTokens: Int)] =
    for
      p <- PromptTokens.findAllMatchIn(tail).toList.lastOption
      c <- CompletionTokens.findAllMatchIn(tail).toList.lastOption
    yield (promptTokens = p.group(1).toInt, completionTokens = c.group(1).toInt)

  private val CachedTokens = """"cached_tokens"\s*:\s*(\d+)""".r

  /** How much of the prompt was in the model server's prefix cache, if it says so (vLLM does with
    * --enable-prompt-tokens-details). */
  def cachedFromTail(tail: String): Option[Int] =
    CachedTokens.findAllMatchIn(tail).toList.lastOption.flatMap(_.group(1).toIntOption)

  /** Pieces of a streamed reply in this text: about one per token. */
  def piecesIn(text: String): Int = "data: ".r.findAllIn(text).size

  /** The public info page. It names no hosts, nodes or users. */
  def infoPageHtml: String =
    s"""<!doctype html>
       |<html lang="en"><head><meta charset="utf-8">
       |<meta name="viewport" content="width=device-width, initial-scale=1">
       |<title>modlypass</title>
       |<style>body{font-family:system-ui,sans-serif;max-width:40em;margin:2em auto;padding:0 1em;line-height:1.5}
       |code{background:#eee;padding:0 .2em}</style></head>
       |<body>
       |<h1>modlypass</h1>
       |<p>An OpenAI-compatible gateway that lets students in a course use an open-weight coding
       |model, running on GPUs at an HPC centre, from a coding agent such as OpenCode.</p>
       |<p>This is a <strong>pilot</strong> at Lund University, not an official university service.
       |Access needs a personal key from the course teacher; the API is not open to the public.</p>
       |<ul>
       |<li>Settings for OpenCode: <a href="$SettingsPath"><code>$SettingsPath</code></a></li>
       |<li>Health: <a href="$Prefix/health"><code>$Prefix/health</code></a></li>
       |<li>Source code and design: <a href="$RepoUrl">$RepoUrl</a></li>
       |</ul>
       |<p><small>modlypass gateway $Version</small></p>
       |</body></html>
       |""".stripMargin

  /** Ok when a worker is ready or the fallback backend answers. Names no hosts or nodes.
    * `workers` are those that take requests, `loading` those that are loading their model. */
  def healthJson(backendUp: Either[String, Unit], uptimeSeconds: Long, workers: Int = 0, loading: Int = 0, waiting: Int = 0): String =
    val ok = workers > 0 || backendUp.isRight
    val backend = backendUp match
      case Right(_) => """"backend_reachable":true"""
      case Left(err) => s""""backend_reachable":false,"error":${jsonString(err)}"""
    val status = if ok then "ok" else "degraded"
    s"""{"service":"modlypass-gateway","version":"$Version","status":"$status","workers":$workers,"loading":$loading,"waiting":$waiting,$backend,"uptime_seconds":$uptimeSeconds}"""

  // ---------- effectful driver ----------

  private val startedAt = Instant.now()

  private val client: HttpClient =
    HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).version(HttpClient.Version.HTTP_1_1).build()

  def run(args: Seq[String]): Unit =
    KeyStore.parseAdmin(args) match
      case Some(Left(msg)) =>
        System.err.println(msg)
        sys.exit(1)
      case Some(Right(cmd)) =>
        KeyStore.runAdmin(cmd.admin, cmd.file) match
          case Right(lines) => lines.foreach(println)
          case Left(msg) =>
            System.err.println(s"[gateway] $msg")
            sys.exit(1)
      case None if args.headOption.contains("usage") =>
        usageTable(args.drop(1)) match
          case Right(lines) => lines.foreach(println)
          case Left(msg) =>
            System.err.println(s"[gateway] $msg")
            sys.exit(1)
      case None => runServer(args)

  /** What each user has used, from the log the settings point at. */
  private def usageTable(args: Seq[String]): Either[String, List[String]] =
    val (since, rest) = args match
      case Seq("--since", day, more*) => (Some(day), more)
      case _ => (None, args)
    for
      day <- since.fold[Either[String, Option[String]]](Right(None))(d => Usage.checkDay(d).map(Some(_)))
      parsed <- parseArgs(rest)
      file <- readConfig(parsed.configFile)
      s <- resolve(defaults, file, parsed.overrides)
      requests <-
        try Right(scala.util.Using.resource(scala.io.Source.fromFile(s.logFile.toFile, "UTF-8"))(_.getLines().flatMap(Usage.parse).toList))
        catch case e: java.io.IOException => Left(s"cannot read ${s.logFile}: ${e.getMessage}")
    yield Usage.table(Usage.sums(requests, day))

  private def runServer(args: Seq[String]): Unit =
    val settings = for
      parsed <- parseArgs(args)
      file <- readConfig(parsed.configFile)
      s <- resolve(defaults, file, parsed.overrides)
    yield s
    settings match
      case Left(msg) =>
        System.err.println(s"[gateway] $msg")
        sys.exit(1)
      case Right(s) =>
        val running = serve(s, WorkerHub.Limits(maxPerKey = s.maxPerKey, maxSlotsPerWorker = s.maxSlots,
          maxWaitingPerKey = s.maxWaitingPerKey))
        // Ctrl-C: tell the workers the gateway is going away (1001) instead of just vanishing.
        Runtime.getRuntime.addShutdownHook(Thread(() => running.stop()))
        running.join()

  private def readConfig(explicit: Option[String]): Either[String, Map[String, String]] =
    val path = explicit.map(java.nio.file.Path.of(_)).getOrElse(defaultConfigFile)
    if !java.nio.file.Files.exists(path) then
      if explicit.isDefined then Left(s"config file not found: $path") else Right(Map.empty)
    else
      try
        val p = java.util.Properties()
        scala.util.Using.resource(java.nio.file.Files.newBufferedReader(path))(p.load)
        import scala.jdk.CollectionConverters.*
        Right(p.asScala.toMap.map((k, v) => k.trim -> unquote(v)))
      catch case e: java.io.IOException => Left(s"cannot read $path: ${e.getMessage}")

  /** What a handler found out, for the log. */
  private case class Outcome(
    status: Int,
    bytes: Long,
    firstByteMs: Long,
    model: Option[String] = None,
    stream: Option[Boolean] = None,
    usage: Option[(promptTokens: Int, completionTokens: Int)] = None,
    user: Option[String] = None,
    waitMs: Option[Long] = None,
    end: Option[String] = None,
    cost: Double = 0, // see Cost
    quiet: Boolean = false // not logged: the admin page reloading itself
  )

  /** Start serving; returns at once with the running server. The port in the settings may be 0
    * (any free port, for tests); the actual one is Running.port.
    */
  def serve(s: Settings, limits: WorkerHub.Limits = WorkerHub.Limits()): Server.Running =
    serveWithHub(s, limits).running

  /** As `serve`, and also the worker hub, for tests that look at the workers' state. */
  def serveWithHub(s: Settings, limits: WorkerHub.Limits = WorkerHub.Limits()): (running: Server.Running, hub: WorkerHub) =
    java.nio.file.Files.createDirectories(s.logFile.getParent)
    val hub = WorkerHub(limits, line => println(s"[gateway] $line"))
    val admin = Admin(s, hub, Instant.now(), line =>
      println(s"[gateway] $line")
      if line.contains(" ADMIN ") then appendLog(s.logFile, line))
    // The longest matching prefix wins: / catches what /modlypass does not, and so on.
    val routes: List[Server.Route] = List(
      (prefix = "/", handler = ex => handle(ex, s)(root(ex))),
      (prefix = Prefix, handler = ex => handle(ex, s)(infoPage(ex))),
      (prefix = s"$Prefix/health", handler = ex => handle(ex, s)(health(ex, s, hub))),
      (prefix = SettingsPath, handler = ex => handle(ex, s)(clientSettings(ex, s))),
      (prefix = RelayPrefix, handler = ex => handle(ex, s)(relay(ex, s, hub, limits))),
      (prefix = AdminAuth.CookiePath, handler = ex => handle(ex, s) {
        val r = admin.handle(ex)
        // A logged-in admin's page views are not logged: the page reloads every 30 s and would
        // fill the log. Logins, failed logins, logouts and everything else are logged.
        val pageView = r.user.isDefined && r.status == 200 && (ex.method == "GET" || ex.method == "HEAD")
        Outcome(status = r.status, bytes = r.bytes, firstByteMs = 0L, user = r.user, quiet = pageView)
      })
    )
    val webSockets: List[Server.WebSocketRoute] = List((path = WorkerPath, accept = up => acceptWorker(up, s, hub)))
    val running = Server.start(s.bind, s.port, routes, webSockets)
    running.addStopHook(() => hub.shutdown())
    println(s"[gateway] modlypass gateway $Version on http://${s.bind}:${running.port}$Prefix/  backend ${s.backend}")
    if s.bind != "127.0.0.1" then
      println(s"[gateway] NOTE: bound to ${s.bind}: info page and health are reachable from the network")
    val api = s.trustedProxy.fold("loopback only (set TRUSTED_PROXY to serve it through a reverse proxy)")(p =>
      s"loopback without a key, and with an API key through $p over HTTPS")
    println(s"[gateway] API: $api")
    println(s"[gateway] OpenAI base URL: http://localhost:${running.port}${RelayPrefix.stripSuffix("/")}")
    println(s"[gateway] metadata log: ${s.logFile}")
    val nets = if s.workerNets.isEmpty then "loopback only" else s"loopback and ${s.workerNets.size} network(s) from WORKER_NETS"
    val proxy = s.trustedProxy.fold("")(p => s"; behind the reverse proxy $p (TRUSTED_PROXY)")
    println(s"[gateway] workers: $nets; key store ${s.keysFile}$proxy${if s.plainWorkers then "; PLAIN_WORKERS=true (unencrypted workers allowed until HTTPS works)" else ""}")
    (running = running, hub = hub)

  /** Checks at the WebSocket upgrade, in the order of PROTOCOL.md: address (403), encryption
    * (403), then the worker key (401). A refusal is logged with time, address and the failed
    * check; the key never appears in any log.
    */
  private def acceptWorker(up: Server.Upgrade, s: Settings, hub: WorkerHub): Either[Int, Server.Endpoint] =
    val remote = up.remoteAddress.getHostAddress
    val origin = Access.checkWorkerOrigin(remote, up.header("X-Forwarded-For"), up.header("X-Forwarded-Proto"),
      s.trustedProxy, s.workerNets, s.plainWorkers)
    def refuse(status: Int, from: String, why: String): Either[Int, Server.Endpoint] =
      val line = s"${Instant.now()} WORKER refused status=$status reason=${safeToken(why.replace(' ', '_'))} from=${safeToken(from)}"
      println(s"[gateway] $line")
      appendLog(s.logFile, line)
      Left(status)
    origin match
      case Left(refused) => refuse(refused.status, Access.realAddress(remote, up.header("X-Forwarded-For"), s.trustedProxy), refused.reason)
      case Right(from) =>
        Access.bearer(up.header("Authorization")) match
          case None => refuse(401, from, "no worker key")
          case Some(key) =>
            KeyStore.check(s.keysFile, Keys.Kind.Worker, key) match
              case Left(problem) =>
                println(s"[gateway] key store problem: $problem")
                refuse(503, from, "key store unreadable")
              case Right(None) => refuse(401, from, "unknown worker key")
              case Right(Some(entry)) => Right(hub.endpoint(entry.name, from))

  /** Every request is logged as one metadata line (never content), and never leaks an exception. */
  private def handle(ex: Exchange, s: Settings)(body: => Outcome): Unit =
    val t0 = System.nanoTime()
    val result =
      try body
      catch case e: Exception =>
        try respond(ex, 500, s"""{"error":${jsonString(e.getClass.getSimpleName)}}""") catch case _: Exception => ()
        Outcome(status = 500, bytes = 0L, firstByteMs = -1L)
    if !result.quiet then logRequest(ex, s, t0, result)

  private def logRequest(ex: Exchange, s: Settings, t0: Long, result: Outcome): Unit =
    val line = logLine(Entry(
      time = Instant.now(),
      method = ex.method,
      path = ex.path,
      status = result.status,
      firstByteMs = result.firstByteMs,
      totalMs = (System.nanoTime() - t0) / 1000000,
      bytes = result.bytes,
      from = Access.realAddress(ex.remoteAddress.getHostAddress, ex.header("X-Forwarded-For"), s.trustedProxy),
      model = result.model,
      stream = result.stream,
      usage = result.usage,
      user = result.user,
      waitMs = result.waitMs,
      end = result.end
    ))
    println(s"[gateway] $line")
    appendLog(s.logFile, line)

  private val logLock = new Object

  /** Append one line; a failing log write is reported on the console but never fails a request. */
  private def appendLog(file: java.nio.file.Path, line: String): Unit =
    import java.nio.file.{Files, StandardOpenOption}
    try logLock.synchronized {
      Files.writeString(file, line + "\n", StandardOpenOption.CREATE, StandardOpenOption.APPEND)
    }
    catch case e: java.io.IOException => println(s"[gateway] cannot write log $file: ${e.getMessage}")

  private def respond(ex: Exchange, status: Int, json: String): Outcome =
    send(ex, status, "application/json", json)

  private def send(ex: Exchange, status: Int, contentType: String, text: String): Outcome =
    Outcome(status = status, bytes = ex.respond(status, contentType, text), firstByteMs = 0L)

  /** A bare host name (e.g. behind a reverse proxy with its own name) leads to the info page. */
  private def root(ex: Exchange): Outcome =
    if ex.path != "/" then respond(ex, 404, """{"error":"not found"}""")
    else
      ex.redirect(302, s"$Prefix/")
      Outcome(status = 302, bytes = 0L, firstByteMs = 0L)

  private def infoPage(ex: Exchange): Outcome =
    val path = ex.path
    if path != Prefix && path != s"$Prefix/" then respond(ex, 404, """{"error":"not found"}""")
    else if ex.method != "GET" && ex.method != "HEAD" then respond(ex, 405, """{"error":"method not allowed"}""")
    else send(ex, 200, "text/html; charset=utf-8", infoPageHtml)

  /** From client/opencode, which is in the gateway's jar. */
  lazy val settingsTemplate: String =
    scala.util.Using.resource(getClass.getResourceAsStream("/opencode.json"))(in => String(in.readAllBytes(), "UTF-8"))

  /** Settings for the students' coding agent. They hold no key, so none is asked for. Only over HTTPS:
    * someone who could change the address on the way would get the keys.
    */
  private def clientSettings(ex: Exchange, s: Settings): Outcome =
    if ex.path != SettingsPath then respond(ex, 404, """{"error":"not found"}""")
    else if ex.method != "GET" && ex.method != "HEAD" then respond(ex, 405, """{"error":"method not allowed"}""")
    else (Access.checkApiOrigin(ex.remoteAddress.getHostAddress, ex.header("X-Forwarded-Proto"), s.trustedProxy), s.publicUrl) match
      case (Left(_), _) => respond(ex, 403, """{"error":"use https:// through the gateway's public address"}""")
      case (_, None) => respond(ex, 404, """{"error":"PUBLIC_URL is not set in the gateway's settings"}""")
      case (_, Some(url)) => respond(ex, 200, ClientSettings.fill(settingsTemplate, url))

  private def health(ex: Exchange, s: Settings, hub: WorkerHub): Outcome =
    val probe: Either[String, Unit] =
      try
        val req = HttpRequest.newBuilder(URI.create(s"${s.backend}/v1/models")).timeout(Duration.ofSeconds(5)).GET().build()
        val res = client.send(req, HttpResponse.BodyHandlers.discarding())
        if res.statusCode() / 100 == 2 then Right(()) else Left(s"backend answered HTTP ${res.statusCode()}")
      catch case e: Exception => Left(s"backend unreachable: ${e.getClass.getSimpleName}")
    val uptime = Duration.between(startedAt, Instant.now()).toSeconds
    val st = hub.status
    respond(ex, if st.workers > 0 || probe.isRight then 200 else 503, healthJson(probe, uptime, st.workers, st.loading, st.waiting))

  /** Who may use the API (PRD: Feature apiKeys): through the reverse proxy over HTTPS with a valid
    * API key; on loopback (the teacher's SSH tunnel) without one. A key that looks like an API key
    * is always checked, also on loopback, so a wrong key shows at once. Right: the key's name.
    */
  private def apiAccess(ex: Exchange, s: Settings): Either[Outcome, Option[String]] =
    val remote = ex.remoteAddress.getHostAddress
    Access.checkApiOrigin(remote, ex.header("X-Forwarded-Proto"), s.trustedProxy) match
      case Left(_) =>
        Left(respond(ex, 403, """{"error":"use https:// through the gateway's public address"}"""))
      case Right(keyRequired) =>
        val presented = Access.bearer(ex.header("Authorization")).filter(k => keyRequired || Keys.kindOf(k).isDefined)
        presented match
          case None if keyRequired =>
            Left(respond(ex, 401, """{"error":"missing API key; send it as Authorization: Bearer mpk_..."}"""))
          case None => Right(None)
          case Some(key) =>
            KeyStore.check(s.keysFile, Keys.Kind.Api, key) match
              case Left(problem) =>
                println(s"[gateway] key store problem: $problem")
                Left(respond(ex, 503, """{"error":"the gateway cannot check keys right now"}"""))
              case Right(None) =>
                val problem = Keys.canonical(key).fold(typo => s"mistyped API key: $typo", _ => "unknown or revoked API key")
                Left(respond(ex, 401, s"""{"error":${jsonString(problem)}}"""))
              case Right(Some(entry)) => Right(Some(entry.name))

  private def relay(ex: Exchange, s: Settings, hub: WorkerHub, limits: WorkerHub.Limits): Outcome =
    apiAccess(ex, s) match
      case Left(refused) => refused
      case Right(user) => relayAllowed(ex, s, hub, limits, user).copy(user = user)

  /** A worker first; the backend URL (the SSH tunnel) only when no worker is ready. */
  private def relayAllowed(ex: Exchange, s: Settings, hub: WorkerHub, limits: WorkerHub.Limits, user: Option[String]): Outcome =
    (backendUri(s.backend, ex.path, ex.rawQuery), Routing.workerPath(Prefix, ex.path, ex.rawQuery)) match
      case (Some(target), Some(workerPath)) =>
        val t0 = System.nanoTime()
        val requestBody = Thinking.settleBytes(ex.path, ex.readBody(), s.thinking)
        val facts = requestFacts(requestBody)
        def withFacts(o: Outcome) = o.copy(model = facts.model, stream = facts.stream)
        val got = hub.acquire(if ex.method == "GET" then None else user, () => ex.clientGone) // the model list is not held by the cap
        val waitMs = (System.nanoTime() - t0) / 1000000
        got match
          case Left(WorkerHub.Refusal.NoWorker) =>
            forward(ex, target, requestBody, facts, ifNothingThere = if hub.status.loading > 0 then ModelLoading else NoModel)
          case Left(WorkerHub.Refusal.Busy) =>
            withFacts(respond(ex, 503, """{"error":"all model slots are busy and the queue is full; try again in a minute"}"""))
          case Left(WorkerHub.Refusal.KeyBusy) =>
            withFacts(respond(ex, 429, """{"error":"too many requests at once with this API key; wait for some of them to finish"}"""))
          case Left(WorkerHub.Refusal.TimedOut) =>
            withFacts(respond(ex, 503, """{"error":"waited too long for a free model slot; try again in a minute"}"""))
          case Left(WorkerHub.Refusal.ClientGone) =>
            withFacts(Outcome(status = 499, bytes = 0L, firstByteMs = -1L)) // 499: client closed, as nginx logs it
          case Right(slot) =>
            try
              val outcome = viaWorker(ex, hub, slot, workerPath, requestBody, limits, t0)
              if outcome.cost > 0 then hub.charge(slot.key, outcome.cost)
              withFacts(outcome).copy(waitMs = Some(waitMs))
            finally hub.release(slot)
      case _ => respond(ex, 404, """{"error":"not found"}""")

  /** Run the request on a worker and stream its events to the client. */
  private def viaWorker(ex: Exchange, hub: WorkerHub, slot: WorkerHub.Slot, path: String,
      requestBody: Array[Byte], limits: WorkerHub.Limits, t0: Long): Outcome =
    import WorkerHub.Event
    val worker = slot.worker
    val body =
      if requestBody.isEmpty then Right(ujson.Null)
      else try Right(ujson.read(requestBody)) catch case scala.util.control.NonFatal(_) => Left("request body is not JSON")
    body match
      case Left(msg) => respond(ex, 400, s"""{"error":${jsonString(msg)}}""")
      case Right(json) =>
        val (id, events) = hub.submit(slot, ex.method, path, json)
        val clientLeft = Outcome(status = 499, bytes = 0L, firstByteMs = -1L, cost = Cost.guess(requestBody.length, 0))
        try nextEvent(ex, events, limits.firstEventWithin) match
          case None if ex.clientGone =>
            hub.cancel(worker, id)
            clientLeft
          case None =>
            hub.cancel(worker, id)
            respond(ex, 504, """{"error":"the model did not answer in time"}""")
          case Some(Event.Lost) => respond(ex, 502, """{"error":"the model worker was lost"}""")
          case Some(Event.Failed(message)) => respond(ex, 502, s"""{"error":${jsonString(message)}}""")
          case Some(Event.Started(status, contentType)) =>
            val out = ex.startStream(status, Seq("Content-Type" -> contentType, "Cache-Control" -> "no-cache"))
            val firstByteMs = (System.nanoTime() - t0) / 1000000
            val streamed = streamEvents(ex, events, out, limits.betweenEvents, () => hub.cancel(worker, id))
            val usage = usageFromTail(streamed.tail)
            val cost =
              if ex.method != "POST" || status != 200 then 0.0
              else usage.fold(Cost.guess(requestBody.length, streamed.pieces))(u => Cost.of(u.promptTokens, cachedFromTail(streamed.tail), u.completionTokens))
            Outcome(status = status, bytes = streamed.total, firstByteMs = firstByteMs, usage = usage, end = Some(streamed.end), cost = cost)
          case Some(_) =>
            // Data or Done before Started breaks PROTOCOL.md rule 3.
            hub.cancel(worker, id)
            respond(ex, 502, """{"error":"the model worker broke the protocol"}""")
        catch case _: java.io.IOException => // the client left just as the reply began
          hub.cancel(worker, id)
          clientLeft

  /** The next event, or None when `within` has passed or the client has left, whichever is first. */
  private def nextEvent(ex: Exchange, events: Concurrent.Fifo[WorkerHub.Event], within: FiniteDuration): Option[WorkerHub.Event] =
    val deadline = System.nanoTime() + within.toNanos
    @annotation.tailrec
    def loop(): Option[WorkerHub.Event] =
      val left = deadline - System.nanoTime()
      if left <= 0 then None
      else events.takeWithin(FiniteDuration(math.min(left, 1000000000L), "ns")) match
        case None => if ex.clientGone then None else loop()
        case event => event
    loop()

  /** Write Data events to the client until Done; stop early (and cancel) if the client is gone,
    * the worker fails or is lost, or nothing arrives in time. Keeps the end of the reply for
    * the token counts, the number of pieces, and how it ended: done, gone (the client left) or cut (anything else).
    */
  private def streamEvents(ex: Exchange, events: Concurrent.Fifo[WorkerHub.Event], out: java.io.OutputStream,
      within: FiniteDuration, cancel: () => Unit): (total: Long, tail: String, pieces: Int, end: String) =
    import WorkerHub.Event
    // Local mutation: a read-and-write loop, as in pipe.
    var total = 0L
    var tail = ""
    var pieces = 0
    var end = ""
    while end.isEmpty do
      nextEvent(ex, events, within) match
        case Some(Event.Data(text)) =>
          val bytes = text.getBytes(java.nio.charset.StandardCharsets.UTF_8)
          try
            out.write(bytes)
            out.flush()
            total += bytes.length
            tail = (tail + text).takeRight(TailBytes)
            pieces += piecesIn(text)
          catch case _: java.io.IOException =>
            cancel()
            end = "gone"
        case Some(Event.Done) => end = "done"
        case Some(_) => end = "cut" // Failed or Lost after the start: the reply is cut short
        case None =>
          cancel()
          end = if ex.clientGone then "gone" else "cut"
    (total = total, tail = tail, pieces = pieces, end = end)

  /** What a user sees in the coding agent when no worker is connected and nothing listens at the
    * fallback backend: a normal state, since the model runs as a batch job. */
  val NoModel = "No model is running right now. It runs at a computing centre and is not always up; please try again later."

  /** The same while a worker is loading its model. */
  val ModelLoading = "The model is being loaded right now. That takes some minutes; please try again soon."

  private def forward(ex: Exchange, target: URI, requestBody: Array[Byte], facts: (model: Option[String], stream: Option[Boolean]),
      ifNothingThere: String): Outcome =
    val t0 = System.nanoTime()
    val builder = HttpRequest.newBuilder(target)
      .timeout(Duration.ofMinutes(10)) // until response headers arrive; a cold model load can take minutes
      .method(ex.method,
        if requestBody.isEmpty then HttpRequest.BodyPublishers.noBody() else HttpRequest.BodyPublishers.ofByteArray(requestBody))
    forwardedHeaders.foreach(h => ex.header(h).foreach(v => builder.header(h, v)))

    val response =
      try Right(client.send(builder.build(), HttpResponse.BodyHandlers.ofInputStream()))
      catch
        case _: java.net.ConnectException => Left((status = 503, message = ifNothingThere))
        case e: Exception =>
          println(s"[gateway] fallback backend failed: ${e.getClass.getSimpleName}: ${e.getMessage}")
          Left((status = 502, message = "the model server failed to answer; try again in a minute"))

    response match
      case Left(err) => respond(ex, err.status, s"""{"error":${jsonString(err.message)}}""").copy(model = facts.model, stream = facts.stream)
      case Right(res) =>
        val contentType = res.headers().firstValue("Content-Type").map(ct => Seq("Content-Type" -> ct)).orElse(Seq())
        val out = ex.startStream(res.statusCode(), contentType :+ ("Cache-Control" -> "no-cache"))
        val firstByteMs = (System.nanoTime() - t0) / 1000000
        val piped = scala.util.Using.resource(res.body())(in => pipe(in, out))
        Outcome(
          status = res.statusCode(),
          bytes = piped.total,
          firstByteMs = firstByteMs,
          model = facts.model,
          stream = facts.stream,
          usage = usageFromTail(piped.tail)
        )

  private val TailBytes = 8192

  /** Copy and flush after every read, so each streamed chunk reaches the client at once.
    * Keeps the last few kB of the reply so that token counts can be read from it afterwards. */
  private def pipe(in: java.io.InputStream, out: java.io.OutputStream): (total: Long, tail: String) =
    val buf = new Array[Byte](8192)
    // Local mutation: a tight copy loop, clearer than a fold over an iterator.
    var total = 0L
    var tail = Array.emptyByteArray
    var n = in.read(buf)
    while n >= 0 do
      if n > 0 then
        out.write(buf, 0, n)
        out.flush()
        total += n
        val joined = tail ++ buf.take(n)
        tail = joined.drop(math.max(0, joined.length - TailBytes))
      n = in.read(buf)
    (total = total, tail = new String(tail, java.nio.charset.StandardCharsets.UTF_8))
}
