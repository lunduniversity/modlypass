import java.net.URI
import java.net.http.{HttpClient, HttpRequest, HttpResponse, WebSocket}
import java.nio.file.Files
import scala.concurrent.duration.*
import Protocol.ToGateway

/** PRD Feature adminPage: the login rules, the HTML, and the whole flow against a running gateway. */
class AdminTest extends munit.FunSuite {
  import AdminAuth.*

  test("cookies: the right one from a Cookie header, nothing for empty values") {
    assertEquals(cookie(Some("a=1; modlypass_admin=tok; b=2"), CookieName), Some("tok"))
    assertEquals(cookie(Some("modlypass_admin="), CookieName), None)
    assertEquals(cookie(Some("xmodlypass_admin=tok"), CookieName), None)
    assertEquals(cookie(None, CookieName), None)
  }

  test("the session cookie is HttpOnly, Secure, SameSite=Strict, scoped to the admin path") {
    val c = sessionCookie("tok")
    for part <- List("HttpOnly", "Secure", "SameSite=Strict", s"Path=$CookiePath", s"Max-Age=$SessionSeconds") do
      assert(c.contains(part), c)
    assert(clearedCookie.contains("Max-Age=0"))
  }

  test("failed attempts: at most 5 per address in 15 minutes") {
    val now = 10000L
    assert(mayTry(Nil, now))
    assert(mayTry(List.fill(4)(now - 10), now))
    assert(!mayTry(List.fill(5)(now - 10), now))
    assert(mayTry(List.fill(5)(now - FailureWindowSeconds - 1), now), "old failures no longer count")
    assert(sessionValid(expires = now + 1, now) && !sessionValid(expires = now, now))
  }

  test("HTML escaping and form decoding") {
    assertEquals(AdminPage.escape("""<b a="x">&'"""), "&lt;b a=&quot;x&quot;&gt;&amp;&#39;")
    assertEquals(AdminPage.parseForm("username=bj%C3%B6rn&password=mpa_a%2Bb%3D&x"),
      Map("username" -> "björn", "password" -> "mpa_a+b=", "x" -> ""))
  }

  test("the login form is an ordinary user name and password form that browsers can save") {
    val p = AdminPage.loginPage()
    assert(p.contains("""autocomplete="username""""))
    assert(p.contains("""type="password" autocomplete="current-password""""))
    assert(p.contains("""method="post" action="/modlypass/admin/login""""))
    assert(!p.contains("<script"))
  }

  test("log rows: model requests and events are kept, the rest is left out") {
    val req = "2026-11-30T20:25:38.696Z POST /modlypass/v1/chat/completions status=200 ttfb=2265ms total=2339ms bytes=1095 " +
      "model=qwen3-coder:30b stream=true prompt_tokens=1529 completion_tokens=4 from=198.51.100.7 user=bjorn"
    assertEquals(AdminPage.logRow(req),
      Some(AdminPage.LogRow("2026-11-30T20:25:38.696Z", "POST /v1/chat/completions", "200", "2265ms", "1529 / 4", "bjorn", "198.51.100.7")))
    assertEquals(AdminPage.logRow("2026-11-30T20:27:21Z ADMIN login user=teacher from=198.51.100.7").map(_.what), Some("ADMIN login"))
    assertEquals(AdminPage.logRow("2026-11-30T20:27:21Z ADMIN login failed from=1.2.3.4").map(_.what), Some("ADMIN login failed"))
    assertEquals(AdminPage.logRow("2026-11-30T18:58:24Z WORKER refused status=401 reason=no_worker_key from=130.0.0.9")
      .map(r => (r.what, r.status)), Some(("WORKER refused", "401")))
    for skipped <- List(
        "2026-11-30T20:06:02Z GET /modlypass/ status=200 ttfb=0ms total=0ms bytes=983 model=- stream=- from=1.2.3.4 user=-",
        "2026-11-30T20:06:02Z GET /modlypass/admin status=200 ttfb=0ms total=0ms bytes=1510 from=1.2.3.4 user=-",
        "2026-11-30T20:06:02Z GET /modlypass/health status=200 from=1.2.3.4", "", "garbage") do
      assertEquals(AdminPage.logRow(skipped), None, skipped)
  }

  // ---------- the whole flow ----------

  val http: HttpClient = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build()

  def get(port: Int, path: String, cookie: Option[String] = None, headers: Seq[(String, String)] = Nil): HttpResponse[String] =
    val b = HttpRequest.newBuilder(URI.create(s"http://127.0.0.1:$port$path"))
    cookie.foreach(c => b.header("Cookie", c))
    headers.foreach((k, v) => b.header(k, v))
    http.send(b.GET().build(), HttpResponse.BodyHandlers.ofString())

  def postForm(port: Int, path: String, form: String, cookie: Option[String] = None): HttpResponse[String] =
    val b = HttpRequest.newBuilder(URI.create(s"http://127.0.0.1:$port$path"))
      .header("Content-Type", "application/x-www-form-urlencoded")
    cookie.foreach(c => b.header("Cookie", c))
    http.send(b.POST(HttpRequest.BodyPublishers.ofString(form)).build(), HttpResponse.BodyHandlers.ofString())

  def enc(s: String): String = java.net.URLEncoder.encode(s, java.nio.charset.StandardCharsets.UTF_8)

  /** The session cookie a login reply sets, as a Cookie header value. */
  def sessionFrom(res: HttpResponse[String]): Option[String] =
    val c = res.headers().firstValue("Set-Cookie").orElse("").takeWhile(_ != ';')
    if c.length > CookieName.length + 1 then Some(c) else None

  /** A gateway with an admin key "bjorn" and a worker key; `f` gets the port, the log file, the
    * key store and both keys. */
  def withGateway[A](f: (Int, java.nio.file.Path, java.nio.file.Path, String, String) => A): A =
    val dir = Files.createTempDirectory("modlypass-gw")
    val keys = dir.resolve("keys")
    val adminKey = KeyStore.create(keys, Keys.Kind.Admin, "bjorn").toOption.get
    val workerKey = KeyStore.create(keys, Keys.Kind.Worker, "cosmos").toOption.get
    val logFile = dir.resolve("gateway.log")
    val gw = Gateway.serve(Gateway.Settings("127.0.0.1", 0, URI.create("http://127.0.0.1:1"), logFile, keysFile = keys))
    try f(gw.port, logFile, keys, adminKey, workerKey) finally gw.stop()

  test("login, the page with a worker's status, logout; no key ever shown or logged") {
    withGateway { (port, logFile, _, adminKey, workerKey) =>
      assertEquals(get(port, "/modlypass/admin").statusCode(), 200) // the login form
      assert(get(port, "/modlypass/admin").body().contains("current-password"))

      // a protocol 2 worker with a status, and a node name that tries to inject HTML
      val ws = http.newWebSocketBuilder().header("Authorization", s"Bearer $workerKey")
        .buildAsync(URI.create(s"ws://127.0.0.1:$port/modlypass/worker"), new WebSocket.Listener {}).join()
      ws.sendText(Protocol.encode(ToGateway.Hello(2, "m:1", "<script>x</script>", "NVIDIA A40", 1)), true).join()
      ws.sendText(Protocol.encode(new ToGateway.Status(gpuUtilPercent = 42, gpuMemUsedMiB = 24680, gpuMemTotalMiB = 46068,
        model = "m:1", jobId = "4711", queue = List(Protocol.QueuedJob("4712", "PENDING", "gpua100i", "")))), true).join()

      val wrong = postForm(port, "/modlypass/admin/login", s"username=bjorn&password=${enc("mpa_wrong")}")
      assertEquals(wrong.statusCode(), 401)
      assertEquals(sessionFrom(wrong), None)
      val wrongName = postForm(port, "/modlypass/admin/login", s"username=other&password=${enc(adminKey)}")
      assertEquals(wrongName.statusCode(), 401, "the key must belong to the given user name")

      val ok = postForm(port, "/modlypass/admin/login", s"username=bjorn&password=${enc(adminKey)}")
      assertEquals(ok.statusCode(), 303)
      val session = sessionFrom(ok)
      assert(session.isDefined, ok.headers())
      assert(ok.headers().firstValue("Set-Cookie").orElse("").contains("HttpOnly"))

      Thread.sleep(300) // let the status arrive
      val page = get(port, "/modlypass/admin", session)
      assertEquals(page.statusCode(), 200)
      val body = page.body()
      assert(body.contains("42 %") && body.contains("24.1 of 45.0 GiB") && body.contains("4711") && body.contains("4712"), body)
      assert(body.contains("&lt;script&gt;") && !body.contains("<script>"), "values are escaped")
      assert(!body.contains(adminKey) && !body.contains(workerKey), "keys are never shown")
      assert(page.headers().firstValue("Content-Security-Policy").orElse("").contains("default-src 'none'"))
      assertEquals(page.headers().firstValue("Cache-Control").orElse(""), "no-store")

      get(port, "/modlypass/admin", session) // a reload, as the page does every 30 s
      val log = Files.readString(logFile)
      assert(log.contains("ADMIN login user=bjorn") && log.contains("ADMIN login failed"), log)
      assert(!log.linesIterator.exists(l => l.contains("GET /modlypass/admin status=200") && l.endsWith("user=bjorn")),
        "a logged-in admin's page views are not logged")
      assert(log.linesIterator.exists(l => l.contains("GET /modlypass/admin status=200") && l.endsWith("user=-")),
        "the login form shown to someone not logged in is logged")
      assert(!log.contains(adminKey) && !log.contains("mpa_wrong"), "no key, right or wrong, reaches the log")

      val out = postForm(port, "/modlypass/admin/logout", "", session)
      assertEquals(out.statusCode(), 303)
      assert(out.headers().firstValue("Set-Cookie").orElse("").contains("Max-Age=0"))
      assert(get(port, "/modlypass/admin", session).body().contains("current-password"), "logged out")
      ws.abort()
    }
  }

  test("the page tells a worker that is loading its model from one that is ready") {
    val at = java.time.Instant.parse("2026-12-28T12:00:00Z")
    def worker(id: String, readyAt: Option[java.time.Instant]) = WorkerHub.WorkerView(id,
      new ToGateway.Hello(3, "m:1", "node01", "NVIDIA A40"), 3, "cosmos", "198.51.100.7", at, 0, None, None, readyAt)
    def page(workers: WorkerHub.WorkerView*) = AdminPage.page(AdminPage.View(at.plusSeconds(60), java.time.ZoneOffset.UTC,
      "bjorn", "0", at, 0, workers.toList, Nil))
    val both = page(worker("w1", Some(at)), worker("w2", None))
    assert(both.contains("1 worker(s) ready") && both.contains("1 worker(s) loading the model"), both)
    assert(both.contains("""<b>w1</b> · <span class="ok">ready"""), both)
    assert(both.contains("""<b>w2</b> · <span class="warn">loading the model"""), both)
    val loading = page(worker("w2", None))
    assert(!loading.contains("worker(s) ready") && !loading.contains("no worker connected"), loading)
  }

  test("revoking the admin key ends its sessions") {
    withGateway { (port, _, keys, adminKey, _) =>
      val session = sessionFrom(postForm(port, "/modlypass/admin/login", s"username=bjorn&password=${enc(adminKey)}"))
      assert(get(port, "/modlypass/admin", session).body().contains("Logged in as bjorn"))
      assertEquals(KeyStore.revoke(keys, Keys.Kind.Admin, "bjorn"), Right(()))
      assert(get(port, "/modlypass/admin", session).body().contains("current-password"), "back to the login form")
    }
  }

  test("after 5 failed attempts the address must wait, even with the right key") {
    withGateway { (port, _, _, adminKey, _) =>
      for _ <- 1 to 5 do assertEquals(postForm(port, "/modlypass/admin/login", "username=bjorn&password=mpa_x").statusCode(), 401)
      assertEquals(postForm(port, "/modlypass/admin/login", s"username=bjorn&password=${enc(adminKey)}").statusCode(), 429)
    }
  }

  test("through the reverse proxy the admin page needs HTTPS") {
    val dir = Files.createTempDirectory("modlypass-gw")
    val gw = Gateway.serve(Gateway.Settings("127.0.0.1", 0, URI.create("http://127.0.0.1:1"), dir.resolve("gateway.log"),
      keysFile = dir.resolve("keys"), trustedProxy = Some("127.0.0.1")))
    try
      assertEquals(get(gw.port, "/modlypass/admin").statusCode(), 403)
      assertEquals(get(gw.port, "/modlypass/admin", headers = Seq("X-Forwarded-Proto" -> "https")).statusCode(), 200)
    finally gw.stop()
  }
}
