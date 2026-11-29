// modlypass gateway: a byte pipe from /modlypass/v1/* to an OpenAI-compatible backend,
// streaming replies back chunk by chunk, plus a health check, a public info page and a
// metadata log. com.sun.net.httpserver + java.net.http with virtual threads; ujson for reading
// the model name and token counts.
//
//   scala run gateway -- [--bind 127.0.0.1|0.0.0.0] [--port N] [--backend URL] [--log FILE] [--config FILE]
//   scala run gateway -- worker-key new NAME | worker-key list | worker-key revoke NAME [--keys FILE]
//
// Settings: command line > config file (~/.config/modlypass/settings.conf, KEY=value) > defaults.
// Security (iterations 0 to 2): listens on 127.0.0.1 by default. With --bind 0.0.0.0 (so that
// the department's reverse proxy can reach it) the info page and health check are public, but
// the relay still refuses every non-loopback client, so nobody but local users (and SSH
// tunnels) can spend the HPC allocation.

import java.net.{InetAddress, InetSocketAddress, URI}
import java.net.http.{HttpClient, HttpRequest, HttpResponse}
import java.time.{Duration, Instant}
import com.sun.net.httpserver.{HttpExchange, HttpServer}

@main def runModelGateway(args: String*): Unit = Gateway.run(args)

object Gateway {

  /** Development versions are 0.0.x until 0.1.0-alpha; see the Roadmap in PRD.md. */
  val Version = "0.0.2"
  val Prefix = "/modlypass"
  val RelayPrefix = s"$Prefix/v1/"
  val RepoUrl = "https://github.com/lunduniversity/modlypass"

  type Port = Int

  case class Settings(bind: String, port: Port, backend: URI, logFile: java.nio.file.Path)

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
    "LOG" -> defaultLogFile.toString
  )

  val usage: String =
    """usage: scala run gateway -- [--bind 127.0.0.1|0.0.0.0] [--port N] [--backend URL] [--log FILE] [--config FILE]
      |  config file keys: BIND, PORT, BACKEND, LOG (default file ~/.config/modlypass/settings.conf)
      |  --bind 0.0.0.0 lets a reverse proxy on another host connect; the relay stays loopback-only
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
    yield Settings(bind, port, backend, log)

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
    usage: Option[(promptTokens: Int, completionTokens: Int)] = None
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
      s"bytes=${e.bytes}",
      s"model=${e.model.map(safeToken).getOrElse("-")}",
      s"stream=${e.stream.map(_.toString).getOrElse("-")}",
      s"prompt_tokens=${e.usage.map(_.promptTokens.toString).getOrElse("-")}",
      s"completion_tokens=${e.usage.map(_.completionTokens.toString).getOrElse("-")}",
      s"from=${safeToken(e.from)}"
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
       |<li>Health: <a href="$Prefix/health"><code>$Prefix/health</code></a></li>
       |<li>Source code and design: <a href="$RepoUrl">$RepoUrl</a></li>
       |</ul>
       |<p><small>modlypass gateway $Version</small></p>
       |</body></html>
       |""".stripMargin

  def healthJson(backendUp: Either[String, Unit], uptimeSeconds: Long): String =
    val status = backendUp match
      case Right(_) => """"status":"ok","backend_reachable":true"""
      case Left(err) => s""""status":"degraded","backend_reachable":false,"error":${jsonString(err)}"""
    s"""{"service":"modlypass-gateway","version":"$Version",$status,"uptime_seconds":$uptimeSeconds}"""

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
      case None => runServer(args)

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
      case Right(s) => serve(s)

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
    usage: Option[(promptTokens: Int, completionTokens: Int)] = None
  )

  private def serve(s: Settings): Unit =
    java.nio.file.Files.createDirectories(s.logFile.getParent)
    val server = HttpServer.create(InetSocketAddress(InetAddress.getByName(s.bind), s.port), 0)
    server.setExecutor(java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor())
    // The longest matching context wins: / catches what /modlypass does not, and so on.
    server.createContext("/", ex => handle(ex, s)(root(ex)))
    server.createContext(Prefix, ex => handle(ex, s)(infoPage(ex)))
    server.createContext(s"$Prefix/health", ex => handle(ex, s)(health(ex, s)))
    server.createContext(RelayPrefix, ex => handle(ex, s)(relay(ex, s)))
    server.start()
    println(s"[gateway] modlypass gateway $Version on http://${s.bind}:${s.port}$Prefix/  backend ${s.backend}")
    if s.bind != "127.0.0.1" then
      println(s"[gateway] NOTE: bound to ${s.bind}: info page and health are reachable from the network; the relay stays loopback-only")
    println(s"[gateway] OpenAI base URL: http://localhost:${s.port}${RelayPrefix.stripSuffix("/")}")
    println(s"[gateway] metadata log: ${s.logFile}")

  /** Every request is logged as one metadata line (never content), and never leaks an exception. */
  private def handle(ex: HttpExchange, s: Settings)(body: => Outcome): Unit =
    val t0 = System.nanoTime()
    val result =
      try body
      catch case e: Exception =>
        try respond(ex, 500, s"""{"error":${jsonString(e.getClass.getSimpleName)}}""") catch case _: Exception => ()
        Outcome(status = 500, bytes = 0L, firstByteMs = -1L)
    val line = logLine(Entry(
      time = Instant.now(),
      method = ex.getRequestMethod,
      path = ex.getRequestURI.getPath,
      status = result.status,
      firstByteMs = result.firstByteMs,
      totalMs = (System.nanoTime() - t0) / 1000000,
      bytes = result.bytes,
      from = ex.getRemoteAddress.getAddress.getHostAddress,
      model = result.model,
      stream = result.stream,
      usage = result.usage
    ))
    println(s"[gateway] $line")
    appendLog(s.logFile, line)
    ex.close()

  private val logLock = new Object

  /** Append one line; a failing log write is reported on the console but never fails a request. */
  private def appendLog(file: java.nio.file.Path, line: String): Unit =
    import java.nio.file.{Files, StandardOpenOption}
    try logLock.synchronized {
      Files.writeString(file, line + "\n", StandardOpenOption.CREATE, StandardOpenOption.APPEND)
    }
    catch case e: java.io.IOException => println(s"[gateway] cannot write log $file: ${e.getMessage}")

  private def respond(ex: HttpExchange, status: Int, json: String): Outcome =
    send(ex, status, "application/json", json)

  private def send(ex: HttpExchange, status: Int, contentType: String, text: String): Outcome =
    val bytes = text.getBytes("UTF-8")
    ex.getResponseHeaders.set("Content-Type", contentType)
    if ex.getRequestMethod == "HEAD" then
      ex.sendResponseHeaders(status, -1) // -1: no body
      Outcome(status = status, bytes = 0L, firstByteMs = 0L)
    else
      ex.sendResponseHeaders(status, bytes.length.toLong)
      ex.getResponseBody.write(bytes)
      Outcome(status = status, bytes = bytes.length.toLong, firstByteMs = 0L)

  /** A bare host name (e.g. behind a reverse proxy with its own name) leads to the info page. */
  private def root(ex: HttpExchange): Outcome =
    if ex.getRequestURI.getPath != "/" then respond(ex, 404, """{"error":"not found"}""")
    else
      ex.getResponseHeaders.set("Location", s"$Prefix/")
      ex.sendResponseHeaders(302, -1)
      Outcome(status = 302, bytes = 0L, firstByteMs = 0L)

  private def infoPage(ex: HttpExchange): Outcome =
    val path = ex.getRequestURI.getPath
    if path != Prefix && path != s"$Prefix/" then respond(ex, 404, """{"error":"not found"}""")
    else if ex.getRequestMethod != "GET" && ex.getRequestMethod != "HEAD" then respond(ex, 405, """{"error":"method not allowed"}""")
    else send(ex, 200, "text/html; charset=utf-8", infoPageHtml)

  private def health(ex: HttpExchange, s: Settings): Outcome =
    val probe: Either[String, Unit] =
      try
        val req = HttpRequest.newBuilder(URI.create(s"${s.backend}/v1/models")).timeout(Duration.ofSeconds(5)).GET().build()
        val res = client.send(req, HttpResponse.BodyHandlers.discarding())
        if res.statusCode() / 100 == 2 then Right(()) else Left(s"backend answered HTTP ${res.statusCode()}")
      catch case e: Exception => Left(s"backend unreachable: ${e.getClass.getSimpleName}")
    val uptime = Duration.between(startedAt, Instant.now()).toSeconds
    respond(ex, if probe.isRight then 200 else 503, healthJson(probe, uptime))

  private def relay(ex: HttpExchange, s: Settings): Outcome =
    val uri = ex.getRequestURI
    if !isLoopback(ex.getRemoteAddress.getAddress) then respond(ex, 403, """{"error":"relay is loopback-only"}""")
    else backendUri(s.backend, uri.getPath, Option(uri.getRawQuery)) match
      case None => respond(ex, 404, """{"error":"not found"}""")
      case Some(target) => forward(ex, target)

  private def forward(ex: HttpExchange, target: URI): Outcome =
    val t0 = System.nanoTime()
    val requestBody = ex.getRequestBody.readAllBytes()
    val facts = requestFacts(requestBody)
    val builder = HttpRequest.newBuilder(target)
      .timeout(Duration.ofMinutes(10)) // until response headers arrive; a cold model load can take minutes
      .method(ex.getRequestMethod,
        if requestBody.isEmpty then HttpRequest.BodyPublishers.noBody() else HttpRequest.BodyPublishers.ofByteArray(requestBody))
    forwardedHeaders.foreach(h => Option(ex.getRequestHeaders.getFirst(h)).foreach(v => builder.header(h, v)))

    val response =
      try Right(client.send(builder.build(), HttpResponse.BodyHandlers.ofInputStream()))
      catch case e: Exception => Left(s"backend unreachable: ${e.getClass.getSimpleName}: ${e.getMessage}")

    response match
      case Left(err) => respond(ex, 502, s"""{"error":${jsonString(err)}}""").copy(model = facts.model, stream = facts.stream)
      case Right(res) =>
        res.headers().firstValue("Content-Type").ifPresent(ct => ex.getResponseHeaders.set("Content-Type", ct))
        ex.getResponseHeaders.set("Cache-Control", "no-cache")
        ex.sendResponseHeaders(res.statusCode(), 0) // 0 = chunked: stream without knowing the length
        val firstByteMs = (System.nanoTime() - t0) / 1000000
        val piped = scala.util.Using.resource(res.body())(in => pipe(in, ex.getResponseBody))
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
