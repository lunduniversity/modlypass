package quality

class ScoreTest extends munit.FunSuite {
  test("codeBlock takes the first block in the language, or any block only when asked") {
    val text = "Intro\n```text\nnot code\n```\nThen\n```scala\n@main def a() = println(1)\n```\n```scala\nsecond\n```\n"
    assertEquals(Answers.codeBlock(text, "scala"), Some("@main def a() = println(1)"))
    assertEquals(Answers.codeBlock("```\nplain\n```", "scala"), None)
    assertEquals(Answers.codeBlock("```\nplain\n```", "reqt", anyBlock = true), Some("plain"))
    assertEquals(Answers.codeBlock("no blocks at all", "scala"), None)
  }

  test("styleFlags ignores comments and finds old syntax") {
    assertEquals(Score.styleFlags("val x = 1 // null here is a comment"), Nil)
    assertEquals(Score.styleFlags("if (x > 1) return null"), List("null", "return", "old-if"))
    assertEquals(Score.styleFlags("@main def run(): Unit = ()"), List("main-named-main-or-run"))
    assertEquals(Score.styleFlags("@main def runReport(): Unit = if x then 1 else 2"), Nil)
  }

  test("scalaPin reads the using directive") {
    assertEquals(Score.scalaPin("//> using scala 3.10.1\n//> using jvm 21"), Some("3.10.1"))
    assertEquals(Score.scalaPin("//> using scala \"3.3.4\""), Some("3.3.4"))
    assertEquals(Score.scalaPin("object A"), None)
  }

  test("normalize drops trailing spaces and empty lines") {
    assertEquals(Score.normalize("a  \r\nb\n\n\n"), "a\nb")
  }

  test("munitTotals sums suites and sees when nothing ran") {
    val out = "Test run A finished: 0 failed, 0 ignored, 4 total, 0.1s\nTest run B finished: 1 failed, 0 ignored, 2 total"
    assertEquals(Score.munitTotals(out), Some((total = 6, failed = 1)))
    assertEquals(Score.munitTotals("Compilation failed"), None)
  }

  test("reqtCounts counts entities, helps to goals and target verifies goal") {
    val model =
      """Model(Rel(Ent(Stakeholder,"kim"),Has,Model(Ent(Goal,"calmChannels"),Ent(Goal,"quickAnswers"))),""" +
        """Rel(Ent(Feature,"muteUser"),Helps,Model(Ent(Goal,"calmChannels"))),""" +
        """Rel(Ent(Feature,"Delete Msg"),Requires,Model(Ent(Feature,"muteUser"))),""" +
        """Rel(Ent(Target,"twoSeconds"),Verifies,Model(Ent(Goal,"quickAnswers"))))"""
    val n = Score.reqtCounts(model)
    assertEquals((n.stakeholders, n.goals, n.features, n.featuresHelpingGoal, n.targetVerifiesGoal), (1, 2, 2, 1, 1))
    assertEqualsDouble(n.helpsShare, 0.5, 1e-9)
    assertEqualsDouble(n.camelShare, 5.0 / 6, 1e-9) // "Delete Msg" is not camelCase
  }

  val fs = List(
    PlanFeature("A", "login", 3, List(5, 4), Nil),
    PlanFeature("B", "post message", 5, List(9, 8), List("A")),
    PlanFeature("C", "delete own message", 2, List(6, 7), List("B")),
    PlanFeature("D", "notifications", 3, List(4, 6), List("B")),
    PlanFeature("E", "usage statistics", 4, List(2, 5), Nil),
    PlanFeature("F", "calendar link", 5, List(7, 3), Nil),
  )

  test("extractPlan reads inline release lines, the last ones winning") {
    val text =
      """Release 1 could be A and B first.
        |Final plan:
        |**Release 1 (cost 10):** A (login), B (post message), C (delete own message)
        |**Release 2 (cost 8):** D (notifications), F (calendar link)
        |Deferred: E (usage statistics)""".stripMargin
    assertEquals(Score.extractPlan(text, fs, 2), List(List("A", "B", "C"), List("D", "F")))
  }

  test("extractPlan reads bullet lists under release headings") {
    val text = "## Release 1\n- Login\n- Post message\n- Delete own message\n\n## Release 2\n- Notifications\n- Calendar link\n"
    assertEquals(Score.extractPlan(text, fs, 2), List(List("A", "B", "C"), List("D", "F")))
  }

  test("extractPlan: tables under headings, reasons naming other features, deferred and check sections") {
    // the shape of a real answer (smoke job 4667205, R3): the old heuristic read B,D,E,F for release 2
    val text =
      """### Release 1 (Budget: 10)
        |
        || Order | Feature | Cost | Reason |
        ||-------|---------|------|--------|
        || 1 | **A — Login** | 3 | *Enabler.* Prerequisite for the two highest-value features (B, then C). |
        || 2 | **B — Post message** | 5 | *Highest value.* Unlocks further value via C and D in later releases. |
        || 3 | **C — Delete own message** | 2 | *Highest value/cost ratio* (3.25). Its dependency (B) is satisfied. |
        |
        |**Total: 3 + 5 + 2 = 10 cost units**
        |
        |---
        |
        |### Release 2 (Budget: 10)
        |
        || Order | Feature | Cost | Reason |
        ||-------|---------|------|--------|
        || 1 | **D — Notifications** | 3 | Dependency (B) satisfied; S2 strongly values it. |
        || 2 | **F — Calendar link** | 5 | The equal-weight average (5.0) exceeds that of E. |
        |
        |---
        |
        |### Features Deferred (none scheduled)
        |
        || **E — Usage statistics** | 4 | Lowest value/cost ratio (0.88). |
        |
        |### Dependency Check
        |
        |- **C** requires B → B is in Release 1 (earlier)
        |- **D** requires B → B is in Release 1 (earlier)""".stripMargin
    assertEquals(Score.extractPlan(text, fs, 2), List(List("A", "B", "C"), List("D", "F")))
    // the same with bullets whose reasons name other features, and a plain "Deferred:" line
    val bullets =
      "**Release 1**\n- A (login): needed by B\n- B (post message): top value\n- C (delete): requires B\n" +
        "**Release 2**\n- D (notifications): requires B\n- F (calendar link): better than E\nDeferred: E (usage statistics)\n"
    assertEquals(Score.extractPlan(bullets, fs, 2), List(List("A", "B", "C"), List("D", "F")))
  }

  test("scorePlan checks capacity, dependencies and value") {
    val good = Score.scorePlan(List(List("A", "B", "C"), List("D", "F")), fs, 10, 29.5)
    assertEquals((good.capacityOk, good.depsOk, good.disjoint), (true, true, true))
    assertEqualsDouble(good.share, 1.0, 1e-9)
    val bad = Score.scorePlan(List(List("B", "C", "D"), List("A", "F")), fs, 10, 29.5) // B before A
    assertEquals((bad.capacityOk, bad.depsOk), (true, false))
    val over = Score.scorePlan(List(List("A", "B", "D"), List("C", "E", "F")), fs, 10, 29.5)
    assertEquals(over.capacityOk, false)
  }

  test("corpusText cycles files, cuts to size and puts the needle at the depth") {
    val (text, first) = Runner.corpusText(List("a.md" -> "x" * 50, "b.md" -> "y" * 50), 400, "NEEDLE", 0.5)
    assertEquals(first, "a.md")
    assert(text.contains("NEEDLE"))
    assert(text.length <= 400 + "NEEDLE\n".length)
    val at = text.indexOf("NEEDLE").toDouble / text.length
    assert(at > 0.3 && at < 0.7, s"needle at $at")
  }

  test("prefetchSource keeps only plain dependency directives and the Scala version") {
    val answer =
      """//> using scala 3.10.1
        |//> using jvm 21
        |//> using test.dep org.scalameta::munit:1.0.0
        |//> using dep "com.lihaoyi::os-lib:0.11.4", com.lihaoyi::upickle:4.1.0
        |//> using plugin com.evil::plugin:1.0
        |//> using repository https://evil.example/repo
        |//> using dep org.x::y:1.0,url=https://evil.example/y.jar
        |class AnswerTest extends munit.FunSuite:
        |  test("x")(assert(sys.props("user.home") != null))""".stripMargin
    assertEquals(Score.prefetchSource(Seq(answer)), Some(
      """//> using scala 3.10.1
        |//> using test.dep org.scalameta::munit:1.0.0
        |//> using dep com.lihaoyi::os-lib:0.11.4
        |//> using dep com.lihaoyi::upickle:4.1.0
        |""".stripMargin))
    // no code ever reaches the prefetch file, and no source without dependencies needs one
    assert(!Score.prefetchSource(Seq(answer)).get.contains("class"))
    assertEquals(Score.prefetchSource(Seq("//> using scala 3.10.1\n@main def hi() = println(1)\n")), None)
    // deps from several files (an answer and the hidden tests) are merged without duplicates
    val two = Score.prefetchSource(Seq(answer, "//> using test.dep org.scalameta::munit:1.0.0\n")).get
    assertEquals(two.linesIterator.count(_.contains("munit")), 1)
  }

  test("Judge.assign: a reproducible permutation with unique codes, independent of input order") {
    val items = for run <- List("Model-thinking-off", "Model-thinking-on"); level <- List("none", "short", "full"); k <- 1 to 3
    yield Judge.Item("R1", run, level, k, s"answer $run $level $k", None)
    val a = Judge.assign(items, 20261220L)
    assertEquals(a.map(_.item).toSet, items.toSet)
    assertEquals(a.map(_.code).distinct.size, 18)
    assertEquals(a.head.code.take(4), "R1-0")
    assertEquals(Judge.assign(items.reverse, 20261220L), a) // same seed, any input order: same codes
    assertNotEquals(Judge.assign(items, 7L).map(_.item), a.map(_.item))
    assert(a.map(_.item.run).take(9).distinct.size == 2, "runs should be mixed in the first half")
  }

  test("Judge.page: shows codes only, never run labels, levels or answer numbers") {
    val items = List(
      Judge.Item("R3", "Model-thinking-off", "none", 1, "Release 1: A, B, C. Release 2: D, F.", Some("A,B,C | D,F")),
      Judge.Item("R3", "Model-thinking-on", "none", 2, "Plan: A, B | C, D, F", Some("A,B | C,D,F")),
    )
    val task = Task("R3", "Selection: release plan", "Plan two releases.", scoring = Scoring.Manual(None))
    val p = Judge.page(task, task.prompt, Nil, Some("| A | 4.5 |\nOptimum 29.5"), Judge.assign(items, 1L))
    assert(p.contains("| A   | 4.5 |"), "tables in keys and answers keep their leading | (and are aligned)")
    List("thinking", "Model-", "none", "a1", "a2").foreach(s => assert(!p.contains(s), s"page leaks '$s'"))
    assert(p.contains("R3-01") && p.contains("R3-02") && p.contains("Optimum 29.5"))
    assert(p.contains("`A,B,C | D,F`"), "extracted plan shown for checking")
    assert(!p.contains("| R3-01 |"), "no score table on the answers page")
    val s = Judge.sheet(task, Some("Optimum 29.5"), Judge.assign(items, 1L).map(_.code))
    assert(s.contains("| R3-01 |") && s.contains("| R3-02 |"), "score table row per code on the sheet")
    assert(s.contains("Optimum 29.5"), "key repeated on the sheet")
    List("thinking", "Model-", "none").foreach(x => assert(!s.contains(x), s"sheet leaks '$x'"))
  }

  test("Judge.alignTables pads cells so | line up, keeps text, colons and code with |") {
    val md =
      """Text before.
        || Code | #1 | Valid extras |
        ||---|:-:|---|
        || R2-01 | y | 2 (R8 → rationale) |
        || R2-10 |  |
        |Text after with a | pipe.
        || A | `x | y` |""".stripMargin
    val out = Judge.alignTables(md).split("\n").toList
    assertEquals(out.head, "Text before.")
    assertEquals(out(1), "| Code  | #1  | Valid extras       |")
    assertEquals(out(2), "| ----- | :-: | ------------------ |")
    assertEquals(out(3), "| R2-01 | y   | 2 (R8 → rationale) |")
    assertEquals(out(4), "| R2-10 |     |                    |") // short row padded with empty cells
    assertEquals(out(5), "Text after with a | pipe.")             // not a table line: unchanged
    assertEquals(out(6), "| A   | `x | y` |")                     // | inside code is not a separator
    val rows = out.slice(1, 5).map(_.length)
    assert(rows.distinct.size == 1, s"all rows of a table have one length: $rows")
  }

  test("Judge.scoreTable: C8 and R4 have their own columns, one row per code") {
    val c8 = Judge.scoreTable("C8", List("C8-01", "C8-02")).split("\n").toList
    assertEquals(Judge.cells(c8.head).size, 9)
    assert(c8.head.contains("#4") && c8.head.contains("False alarms"))
    assertEquals(c8.size, 4)
    assert(c8.drop(2).forall(r => Judge.cells(r).size == 9))
    val r4 = Judge.scoreTable("R4", List("R4-01")).split("\n").toList
    assertEquals(Judge.cells(r4.head).size, 6)
    assert(r4.head.contains("Second technique") && r4.head.contains("Total (0-6)"))
    assertEquals(Judge.cells(r4(2)).size, 6)
  }

  test("Judge.planFrom reads the plan field of a scores.tsv details cell") {
    assertEquals(Judge.planFrom("plan=A,B,C | D,F; capacity=true; deps=true"), Some("A,B,C | D,F"))
    assertEquals(Judge.planFrom("compile=OK; run0=OK"), None)
  }

  test("Cli.parse reads values and flags") {
    assertEquals(Cli.parse(Seq("--out", "x", "--no-network", "--answers", "1")),
      Map("out" -> "x", "no-network" -> "true", "answers" -> "1"))
    assertEquals(Cli.parse(Seq("--sif", "a.sif", "--no-network")), Map("sif" -> "a.sif", "no-network" -> "true"))
  }

  test("Sandbox command keeps home, environment and network out") {
    val sb = Sandbox.Apptainer("box.sif", "/bin/scala-cli", os.Path("/cache"), noNetwork = true)
    val (cmd, _) = Sandbox.command(sb, os.Path("/w"), Seq("run", "."))
    for flag <- List("--containall", "--cleanenv", "--network") do assert(cmd.contains(flag), flag)
    // home is the cache's own folder, never the user's
    assertEquals(cmd(cmd.indexOf("--home") + 1), "/cache/home:/home/sandbox")
    assert(!cmd.exists(_.startsWith("HOME=")))
    // each answer builds in its own work folder, not a shared virtual project in the cache
    assertEquals(cmd.takeRight(7),
      Seq("/opt/scala-cli", "run", "--java-home", Sandbox.ImageJavaHome, "--workspace", "/work", "."))
    assertEquals(Sandbox.seen(sb, os.Path("/w"), os.Path("/w/in0")), "/work/in0")
    assert(Sandbox.launchEnv(sb).keySet.subsetOf(Set("PATH", "HOME", "USER", "LANG")))
    assert(!Sandbox.launchEnv(sb).keys.exists(_.startsWith("APPTAINERENV")))
  }
}
