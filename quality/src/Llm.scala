package quality

import java.net.URI
import java.net.http.{HttpClient, HttpRequest, HttpResponse}
import java.time.Duration

/** A minimal client for an OpenAI-compatible chat API (vLLM serves one). The API key comes from
  * the environment, never from the command line. */
class Llm(base: String, apiKey: String, model: String) {
  // HTTP/1.1: the default (HTTP/2) sends an h2c upgrade over plain http, which vLLM's uvicorn
  // rejects with 400 Bad Request ("Unsupported upgrade request").
  private val http = HttpClient.newBuilder.version(HttpClient.Version.HTTP_1_1)
    .connectTimeout(Duration.ofSeconds(10)).build

  private def request(path: String, body: ujson.Value, timeoutS: Int): HttpRequest =
    HttpRequest.newBuilder(URI.create(base.stripSuffix("/") + path))
      .timeout(Duration.ofSeconds(timeoutS))
      .header("Content-Type", "application/json")
      .header("Authorization", s"Bearer $apiKey")
      .POST(HttpRequest.BodyPublishers.ofString(ujson.write(body)))
      .build

  def chatBody(messages: Seq[ujson.Value], maxTokens: Int, seed: Int, thinking: Boolean): ujson.Obj =
    ujson.Obj(
      "model" -> model,
      "messages" -> ujson.Arr.from(messages),
      "max_tokens" -> maxTokens,
      "seed" -> seed,
      "chat_template_kwargs" -> ujson.Obj("enable_thinking" -> thinking),
    )

  /** One chat completion; the whole response JSON. Throws on a non-200 answer. */
  def chat(body: ujson.Obj, timeoutS: Int = 3600): ujson.Value = {
    val res = http.send(request("/v1/chat/completions", body, timeoutS), HttpResponse.BodyHandlers.ofString)
    if res.statusCode != 200 then throw RuntimeException(s"HTTP ${res.statusCode}: ${res.body.take(500)}")
    ujson.read(res.body)
  }

  /** A streamed chat completion, to measure time to first token. */
  def stream(body: ujson.Obj, timeoutS: Int = 3600): Llm.Streamed = {
    import scala.jdk.CollectionConverters.*
    val b = body.copy()
    b("stream") = true
    b("stream_options") = ujson.Obj("include_usage" -> true)
    val t0 = System.nanoTime
    val res = http.send(request("/v1/chat/completions", b, timeoutS), HttpResponse.BodyHandlers.ofLines)
    if res.statusCode != 200 then
      throw RuntimeException(s"HTTP ${res.statusCode}: ${res.body.iterator.asScala.take(5).mkString(" ")}")
    var first = Option.empty[Double] // local mutation while reading the stream, not visible outside
    val text = StringBuilder()
    var promptTokens = 0
    var completionTokens = 0
    res.body.iterator.asScala.map(_.trim).filter(l => l.startsWith("data:") && l != "data: [DONE]").foreach { line =>
      val chunk = ujson.read(line.stripPrefix("data:").trim)
      for c <- chunk.obj.get("choices").toList.flatMap(_.arr) do
        def field(k: String): Option[String] = c.obj.get("delta").flatMap(_.obj.get(k)).flatMap(_.strOpt)
        val piece = List("content", "reasoning_content", "reasoning").flatMap(field).mkString
        if piece.nonEmpty && first.isEmpty then first = Some((System.nanoTime - t0) / 1e9)
        field("content").foreach(text.append)
      for u <- chunk.obj.get("usage") if !u.isNull do
        promptTokens = u("prompt_tokens").num.toInt
        completionTokens = u("completion_tokens").num.toInt
    }
    Llm.Streamed(first.getOrElse(-1), (System.nanoTime - t0) / 1e9, text.toString, promptTokens, completionTokens)
  }
}

object Llm {
  case class Streamed(ttftS: Double, totalS: Double, text: String, promptTokens: Int, completionTokens: Int)

  def message(role: String, content: String): ujson.Obj = ujson.Obj("role" -> role, "content" -> content)
}
