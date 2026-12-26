class CheckTest extends munit.FunSuite {
  import Check.*

  test("--check takes no value, anywhere among the options") {
    assert(!Worker.parseArgs(Nil).toOption.get.check)
    assert(Worker.parseArgs(Seq("--check")).toOption.get.check)
    val s = Worker.parseArgs(Seq("--port", "12000", "--check", "--slots", "20")).toOption.get
    assertEquals((s.check, s.port, s.slots), (true, 12000, 20))
  }

  test("the health page belongs to the address workers connect to") {
    assertEquals(healthUrl("wss://gw.example.org/modlypass/worker"), Some("https://gw.example.org/modlypass/health"))
    assertEquals(healthUrl("ws://127.0.0.1:8099/modlypass/worker"), Some("http://127.0.0.1:8099/modlypass/health"))
    assertEquals(healthUrl("wss://gw.example.org/other"), None)
  }

  test("a gateway without workers is fine; one that cannot be reached is only a warning") {
    val none = """{"service":"modlypass-gateway","status":"degraded","workers":0}"""
    assertEquals(gatewayOutcome("u", Right((status = 503, body = none))).level, Level.Ok)
    assertEquals(gatewayOutcome("u", Right((status = 200, body = "<html>"))).level, Level.Warn)
    assertEquals(gatewayOutcome("u", Left("ConnectException")).level, Level.Warn)
  }

  test("Java older than the worker is compiled for fails") {
    assertEquals(javaOutcome(21, "/j").level, Level.Fail)
    assertEquals(javaOutcome(25, "/j").level, Level.Ok)
    assertEquals(javaOutcome(27, "/j").level, Level.Ok)
  }

  test("all items run and are reported, also after a failure or an exception") {
    val items = Seq(
      Item("a", () => (level = Level.Fail, detail = "no")),
      Item("b", () => throw java.io.IOException("boom")),
      Item("c", () => (level = Level.Warn, detail = "hm")),
      Item("d", () => (level = Level.Ok, detail = "yes")))
    val seen = collection.mutable.Buffer[String]()
    val all = runAll(items, o => seen += line(o))
    assertEquals(seen.toList, List("FAIL a: no", "FAIL b: IOException: boom", "WARN c: hm", "OK   d: yes"))
    assertEquals(summary(all), "the worker would not work: 1 ok, 1 warnings, 2 failed")
    assertEquals(exitCode(all), 1)
    assertEquals(exitCode(all.drop(2)), 0, "warnings alone do not fail the check")
  }

  test("the container is checked with the same options and folders as vllm serve") {
    val s = Worker.parseArgs(Seq("--engine", "vllm", "--vllm-sif", "/i/v.sif", "--vllm-model", "/m/Q", "--model", "Q")).toOption.get
    val (sif, dir) = (s.vllm.sif.get, s.vllm.modelDir.get)
    val check = inContainer(s, sif, dir, "true")
    assertEquals(check.last, "true")
    assert(Worker.vllmCommand(s, sif, dir).startsWith(check.init))
  }
}
