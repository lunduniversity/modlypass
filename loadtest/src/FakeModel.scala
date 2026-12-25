package loadtest

import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress

/** Stands in for gateway and model in a dry run: asks for one shell command per user message, then
  * answers in words, about 50 tokens per second. */
final class FakeModel {
  private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
  server.setExecutor(java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor())
  server.createContext("/v1/chat/completions", ex =>
    try {
      val j = ujson.read(ex.getRequestBody.readAllBytes())
      ex.getResponseHeaders.set("Content-Type", "text/event-stream")
      ex.sendResponseHeaders(200, 0)
      val out = ex.getResponseBody
      def event(s: String) = { out.write(s"data: $s\n\n".getBytes("UTF-8")); out.flush() }
      def delta(d: ujson.Obj, finish: ujson.Value = ujson.Null) = event(ujson.Obj("id" -> "f", "object" -> "chat.completion.chunk",
        "created" -> 0, "model" -> "fake", "choices" -> ujson.Arr(ujson.Obj("index" -> 0, "delta" -> d, "finish_reason" -> finish))).render())
      val shell = j.obj.get("tools").toList.flatMap(_.arr).map(_("function")("name").str).find(n => n == "bash" || n == "shell")
      Thread.sleep(200)
      if shell.isDefined && j("messages").arr.last("role").str == "user" then
        val args = ujson.Obj("command" -> "echo made-in-sandbox > made.txt; java -version", "description" -> "Test the shell").render()
        delta(ujson.Obj("role" -> "assistant", "tool_calls" -> ujson.Arr(ujson.Obj("index" -> 0, "id" -> s"c${System.nanoTime()}",
          "type" -> "function", "function" -> ujson.Obj("name" -> shell.get, "arguments" -> args)))))
        delta(ujson.Obj(), "tool_calls")
      else
        for i <- 1 to 40 do { delta(ujson.Obj("role" -> "assistant", "content" -> s"word$i ")); Thread.sleep(20) }
        delta(ujson.Obj(), "stop")
      event(s"""{"id":"f","object":"chat.completion.chunk","created":0,"model":"fake","choices":[],"usage":{"prompt_tokens":${j.render().length / 4},"completion_tokens":40,"total_tokens":0}}""")
      event("[DONE]")
    } finally ex.close())
  server.start()
  val url: String = s"http://127.0.0.1:${server.getAddress.getPort}"
  def stop(): Unit = server.stop(0)
}
