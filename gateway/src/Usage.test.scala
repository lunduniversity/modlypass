class UsageTest extends munit.FunSuite {

  def line(user: String, status: Int = 200, day: String = "2027-01-18", total: Int = 3000, wait: String = "1000ms", tokens: String = "100") =
    s"${day}T10:00:00Z POST /modlypass/v1/chat/completions status=$status ttfb=1200ms total=${total}ms wait=$wait bytes=9 " +
      s"model=m stream=true prompt_tokens=$tokens completion_tokens=10 from=127.0.0.1 user=$user"

  test("only chat requests count, and the gateway's own log lines can be read back") {
    assertEquals(Usage.parse("2027-01-18T10:00:00Z GET /modlypass/v1/models status=200 total=1ms user=a"), None)
    assertEquals(Usage.parse("2027-01-18T10:00:00Z ADMIN login user=t from=127.0.0.1"), None)
    assertEquals(Usage.parse(""), None)
    val written = Gateway.logLine(Gateway.Entry(java.time.Instant.parse("2027-01-18T10:00:00Z"), "POST", "/modlypass/v1/chat/completions",
      200, 5, 900, 7, "127.0.0.1", usage = Some((promptTokens = 40, completionTokens = 6)), user = Some("s01"), waitMs = Some(300)))
    assertEquals(Usage.parse(written), Some(Usage.Request("2027-01-18", "s01", 200, 900, 300, 40, 6)))
  }

  test("sums per user: answered, refused and failed apart; waiting is not slot time; most slot time first") {
    val log = List(line("a"), line("a", total = 9000, wait = "5000ms"), line("a", 429, tokens = "-"), line("a", 502, tokens = "-"),
      line("b", total = 20000, wait = "0ms"), line("a", day = "2027-01-17"))
    assertEquals(Usage.sums(log.flatMap(Usage.parse), Some("2027-01-18")), List(
      Usage.Sum("b", 1, 0, 0, 0, 100, 10, 20, 0, 0),
      Usage.Sum("a", 2, 0, 1, 1, 200, 20, 6, 1000, 5000)))
    assertEquals(Usage.sums(log.flatMap(Usage.parse), None).find(_.user == "a").map(_.answered), Some(3))
  }

  test("a reply that was cut or that the user stopped is not an answer, but its slot time counts") {
    val log = List("done", "cut", "gone").map(e => line("a").replace(" bytes=9", s" bytes=9 end=$e")) :+ line("a", 499, total = 0, wait = "-", tokens = "-")
    assertEquals(Usage.sums(log.flatMap(Usage.parse), None).map(s => (s.answered, s.cut, s.slotSeconds)), List((1, 3, 6L)))
  }

  test("old log lines without wait, and an empty log") {
    val old = line("a").replace(" wait=1000ms", "")
    assertEquals(Usage.parse(old).map(_.waitMs), Some(0L))
    assertEquals(Usage.table(Usage.sums(Nil, None)).size, 1)
  }

  test("--since takes a date only") {
    assertEquals(Usage.checkDay("2027-01-18"), Right("2027-01-18"))
    for bad <- List("", "18/1", "2027-1-18", "2027-01-18T10") do assert(Usage.checkDay(bad).isLeft, bad)
  }
}
