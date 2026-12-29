package loadtest

import com.sun.net.httpserver.{HttpExchange, HttpServer}
import java.net.InetSocketAddress
import java.util.concurrent.LinkedBlockingQueue

/** A model server without a model or a GPU (PRD: Feature fakeModelServer): it answers the OpenAI
  * requests a worker or a coding agent sends, as slowly as GpuSim says. If the request offers a shell
  * tool, it asks for one command per user message; otherwise it answers in words. Loopback only.
  *
  * Known difference from a real server: it notices that a client has gone only when it writes, so an
  * abandoned request that has no token yet keeps its place until then. */
final class FakeModel(config: GpuSim.Config = GpuSim.Config(), requestedPort: Int = 0, name: String = "fake") {
  import FakeModel.*

  private val lock = Object()
  // Guarded by lock:
  private var state = GpuSim.State()
  private val listeners = scala.collection.mutable.Map.empty[GpuSim.JobId, LinkedBlockingQueue[Int]]
  private var lastId = 0L

  private val server = HttpServer.create(InetSocketAddress("127.0.0.1", requestedPort), 0)
  server.setExecutor(java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor())
  server.createContext("/health", ex => try json(ex, 200, ujson.Obj()) finally ex.close())
  server.createContext("/v1/models", ex => try json(ex, 200, ujson.Obj("object" -> "list", "data" -> ujson.Arr(
    ujson.Obj("id" -> name, "object" -> "model", "max_model_len" -> config.context)))) finally ex.close())
  server.createContext("/v1/chat/completions", ex => try chat(ex) finally ex.close())
  server.start()
  val port: Int = server.getAddress.getPort
  val url: String = s"http://127.0.0.1:$port"

  private val clock = Thread.ofVirtual().start { () =>
    var last = System.nanoTime()
    try while true do
      Thread.sleep(10)
      val now = System.nanoTime()
      lock.synchronized {
        val r = GpuSim.step(state, config, (now - last) / 1e9)
        state = r.state
        for j <- r.worked; q <- listeners.get(j.id) if j.tokens > 0 do q.put(j.tokens)
      }
      last = now
    catch case _: InterruptedException => ()
  }

  /** Requests worked on and waiting, now. */
  def load: (running: Int, waiting: Int) = lock.synchronized((running = state.running.size, waiting = state.waiting.size))

  /** Wait for the reply's tokens; `onTokens` gets how many are new, each time there are some. */
  private def generate(prompt: Int, output: Int)(onTokens: Int => Unit): Unit =
    val q = LinkedBlockingQueue[Int]()
    val id = lock.synchronized {
      lastId += 1
      listeners(lastId) = q
      state = state.add(lastId, prompt, output, config)
      lastId
    }
    try
      var made = 0
      while made < output do
        val now = q.take()
        if now > made then { onTokens(now - made); made = now }
    finally lock.synchronized { listeners.remove(id); state = state.remove(id) }

  private def chat(ex: HttpExchange): Unit =
    val request = ujson.read(ex.getRequestBody.readAllBytes())
    val prompt = promptTokens(request)
    val most = maxTokens(request)
    checkThinking(request).flatMap(_ => GpuSim.checkContext(prompt, most, config)) match
      case Left(message) => json(ex, 400, ujson.Obj("error" -> ujson.Obj(
        "message" -> message, "type" -> "BadRequestError", "param" -> ujson.Null, "code" -> 400)))
      case Right(_) =>
        val output = math.max(1, math.min(config.output, most.getOrElse(config.output)))
        val usage = ujson.Obj("prompt_tokens" -> prompt, "completion_tokens" -> output, "total_tokens" -> (prompt + output))
        if request.obj.get("stream").exists(_.bool) then stream(ex, prompt, output, usage, shellCall(request))
        else
          generate(prompt, output)(_ => ())
          json(ex, 200, ujson.Obj("id" -> "f", "object" -> "chat.completion", "created" -> 0, "model" -> name,
            "choices" -> ujson.Arr(ujson.Obj("index" -> 0, "finish_reason" -> "stop",
              "message" -> ujson.Obj("role" -> "assistant", "content" -> words(1, output)))), "usage" -> usage))

  private def stream(ex: HttpExchange, prompt: Int, output: Int, usage: ujson.Obj, call: Option[ujson.Obj]): Unit =
    ex.getResponseHeaders.set("Content-Type", "text/event-stream")
    ex.sendResponseHeaders(200, 0)
    val out = ex.getResponseBody
    def event(s: String): Unit = { out.write(s"data: $s\n\n".getBytes("UTF-8")); out.flush() }
    def chunk(choices: ujson.Arr, extra: (String, ujson.Value)*): Unit =
      event(ujson.Obj.from(Seq[(String, ujson.Value)]("id" -> "f", "object" -> "chat.completion.chunk", "created" -> 0,
        "model" -> name, "choices" -> choices) ++ extra).render())
    def delta(d: ujson.Obj, finish: ujson.Value = ujson.Null): Unit =
      chunk(ujson.Arr(ujson.Obj("index" -> 0, "delta" -> d, "finish_reason" -> finish)))
    var made = 0
    generate(prompt, output) { n =>
      if call.isEmpty then delta(ujson.Obj("role" -> "assistant", "content" -> words(made + 1, made + n)))
      made += n
    }
    call.foreach(c => delta(ujson.Obj("role" -> "assistant", "tool_calls" -> ujson.Arr(c))))
    delta(ujson.Obj(), if call.isDefined then "tool_calls" else "stop")
    chunk(ujson.Arr(), "usage" -> usage)
    event("[DONE]")

  def stop(): Unit = { clock.interrupt(); server.stop(0) }

  /** Until the program is stopped. */
  def join(): Unit = clock.join()
}

object FakeModel {
  /** Pure: a rough count, about 4 characters per token of the whole request. */
  def promptTokens(request: ujson.Value): Int = request.render().length / 4

  def maxTokens(request: ujson.Value): Option[Int] =
    List("max_completion_tokens", "max_tokens").flatMap(request.obj.get).collectFirst { case ujson.Num(n) => n.toInt }

  /** Pure: vLLM refuses a request that turns thinking off and also says how much to think. */
  def checkThinking(request: ujson.Value): Either[String, Unit] =
    val isOff = request.obj.get("chat_template_kwargs").flatMap(_.objOpt).flatMap(_.get("enable_thinking")).contains(ujson.False)
    request.obj.get("reasoning_effort").flatMap(_.strOpt) match
      case Some(effort) if isOff => Left(s"conflict thinking settings: enable_thinking=False reasoning_effort='$effort'")
      case _ => Right(())

  private def words(from: Int, to: Int): String = (from to to).map(i => s"word$i ").mkString

  /** A call of the shell tool, if there is one and a user (not a tool) spoke last. */
  private def shellCall(request: ujson.Value): Option[ujson.Obj] =
    for
      tool <- request.obj.get("tools").toList.flatMap(_.arr).map(_("function")("name").str).find(n => n == "bash" || n == "shell")
      if request("messages").arr.last("role").str == "user"
    yield
      val args = ujson.Obj("command" -> "echo made-in-sandbox > made.txt; java -version", "description" -> "Test the shell").render()
      ujson.Obj("index" -> 0, "id" -> s"c${System.nanoTime()}", "type" -> "function",
        "function" -> ujson.Obj("name" -> tool, "arguments" -> args))

  private def json(ex: HttpExchange, status: Int, body: ujson.Value): Unit =
    val bytes = body.render().getBytes("UTF-8")
    ex.getResponseHeaders.set("Content-Type", "application/json")
    ex.sendResponseHeaders(status, bytes.length)
    ex.getResponseBody.write(bytes)

  val usage: String =
    """       loadtest fake-model [options]            only the fake model server, until Ctrl-C
      |  --port N            on 127.0.0.1 (default 8100)
      |  --name NAME         the model name it lists (default fake)
      |  --per-request N     tokens/s for one reply (default 50)
      |  --total N           tokens/s for all replies together (default 400)
      |  --prefill N         prompt tokens/s, all together (default 5000)
      |  --base-ms N         before a request starts (default 200)
      |  --context N         the most tokens in one request (default 65536)
      |  --running N         requests worked on at once (default 16)
      |  --output N          tokens in a reply (default 40)""".stripMargin

  type Start = (config: GpuSim.Config, port: Int, name: String)

  /** Pure: the settings from `--name value` pairs; every number must be above 0. */
  def settings(o: Map[String, String]): Either[String, Start] =
    val d = GpuSim.Config()
    val known = Set("port", "name", "per-request", "total", "prefill", "base-ms", "context", "running", "output")
    def num(k: String, default: Double): Either[String, Double] = o.get(k) match
      case None => Right(default)
      case Some(v) => v.toDoubleOption.filter(x => x > 0 && x < 1e9).toRight(s"--$k must be a number above 0, got $v")
    def int(k: String, default: Int): Either[String, Int] =
      num(k, default).flatMap(x => Either.cond(x.isWhole, x.toInt, s"--$k must be a whole number"))
    for
      _ <- (o.keySet -- known).headOption.map(k => s"unknown option --$k").toLeft(())
      perRequest <- num("per-request", d.perRequest)
      total <- num("total", d.total)
      prefill <- num("prefill", d.prefill)
      base <- num("base-ms", d.baseSeconds * 1000)
      context <- int("context", d.context)
      running <- int("running", d.running)
      output <- int("output", d.output)
      port <- int("port", 8100)
      _ <- Either.cond(port < 65536, (), s"--port must be below 65536, got $port")
    yield (config = GpuSim.Config(perRequest, total, prefill, base / 1000, context, running, output),
      port = port, name = o.getOrElse("name", "fake"))
}
