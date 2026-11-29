import java.net.URI
import java.net.http.{HttpClient, HttpRequest, HttpResponse}
import Server.*

class ServerTest extends munit.FunSuite {

  val client: HttpClient = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build()

  def get(port: Int, path: String, method: String = "GET", body: String = ""): HttpResponse[String] =
    val pub = if body.isEmpty then HttpRequest.BodyPublishers.noBody() else HttpRequest.BodyPublishers.ofString(body)
    client.send(HttpRequest.newBuilder(URI.create(s"http://127.0.0.1:$port$path")).method(method, pub).build(),
      HttpResponse.BodyHandlers.ofString())

  /** Start a server on a free port, run `f`, always stop it. */
  def withServer[A](routes: Seq[Route])(f: Running => A): A =
    val running = Server.start("127.0.0.1", 0, routes)
    try f(running) finally running.stop()

  test("routeFor: the longest matching prefix wins") {
    val h: Handler = _ => ()
    val routes: Seq[Route] = Seq((prefix = "/", handler = h), (prefix = "/a", handler = h), (prefix = "/a/b", handler = h))
    assertEquals(routeFor(routes, "/a/b/c").map(_.prefix), Some("/a/b"))
    assertEquals(routeFor(routes, "/a/x").map(_.prefix), Some("/a"))
    assertEquals(routeFor(routes, "/z").map(_.prefix), Some("/"))
    assertEquals(routeFor(routes.drop(1), "/z"), None)
  }

  test("respond, request facts, body, HEAD and 404 for unrouted paths") {
    val routes: Seq[Route] = Seq((prefix = "/echo", handler = ex =>
      val body = new String(ex.readBody(), "UTF-8")
      ex.respond(201, "text/plain", s"${ex.method} ${ex.path} ${ex.rawQuery.getOrElse("-")} ${ex.header("X-Test").getOrElse("-")} ${ex.remoteAddress.isLoopbackAddress} $body")
    ))
    withServer(routes) { r =>
      val req = HttpRequest.newBuilder(URI.create(s"http://127.0.0.1:${r.port}/echo/x?q=1")).header("X-Test", "yes")
        .POST(HttpRequest.BodyPublishers.ofString("hello")).build()
      val res = client.send(req, HttpResponse.BodyHandlers.ofString())
      assertEquals(res.statusCode(), 201)
      assertEquals(res.body(), "POST /echo/x q=1 yes true hello")
      assertEquals(res.headers().firstValue("Content-Type").orElse(""), "text/plain")
      assert(res.headers().firstValue("Server").isEmpty, "no server version is announced")

      val head = get(r.port, "/echo", method = "HEAD")
      assertEquals(head.statusCode(), 201)
      assertEquals(head.body(), "")

      assertEquals(get(r.port, "/other").statusCode(), 404)
    }
  }

  test("redirect") {
    withServer(Seq((prefix = "/", handler = ex => ex.redirect(302, "/there")))) { r =>
      val res = get(r.port, "/")
      assertEquals(res.statusCode(), 302)
      assertEquals(res.headers().firstValue("Location").orElse(""), "/there")
    }
  }

  test("a stream reaches the client piece by piece, before the reply is complete") {
    val release = java.util.concurrent.CountDownLatch(1)
    val routes: Seq[Route] = Seq((prefix = "/s", handler = ex =>
      val out = ex.startStream(200, Seq("Content-Type" -> "text/event-stream"))
      out.write("first\n".getBytes); out.flush()
      release.await(5, java.util.concurrent.TimeUnit.SECONDS)
      out.write("second\n".getBytes); out.flush()
    ))
    withServer(routes) { r =>
      val res = client.send(HttpRequest.newBuilder(URI.create(s"http://127.0.0.1:${r.port}/s")).build(),
        HttpResponse.BodyHandlers.ofInputStream())
      val in = java.io.BufferedReader(java.io.InputStreamReader(res.body()))
      assertEquals(in.readLine(), "first") // arrives while the handler still waits
      release.countDown()
      assertEquals(in.readLine(), "second")
      assertEquals(in.readLine(), null)
    }
  }

  test("a stream's status and headers reach the client before the first piece") {
    val release = java.util.concurrent.CountDownLatch(1)
    val routes: Seq[Route] = Seq((prefix = "/s", handler = ex =>
      val out = ex.startStream(200, Seq("Content-Type" -> "text/event-stream"))
      release.await(5, java.util.concurrent.TimeUnit.SECONDS)
      out.write("late\n".getBytes); out.flush()
    ))
    withServer(routes) { r =>
      val res = client.sendAsync(HttpRequest.newBuilder(URI.create(s"http://127.0.0.1:${r.port}/s")).build(),
        HttpResponse.BodyHandlers.ofInputStream()).get(3, java.util.concurrent.TimeUnit.SECONDS)
      assertEquals(res.statusCode(), 200) // before the handler has written anything
      release.countDown()
      res.body().close()
    }
  }

  test("a handler that throws gives a server error, and the server keeps serving") {
    val routes: Seq[Route] = Seq(
      (prefix = "/boom", handler = _ => throw RuntimeException("boom")),
      (prefix = "/ok", handler = ex => ex.respond(200, "text/plain", "ok"))
    )
    withServer(routes) { r =>
      assertEquals(get(r.port, "/boom").statusCode(), 500)
      assertEquals(get(r.port, "/ok").body(), "ok")
    }
  }
}
