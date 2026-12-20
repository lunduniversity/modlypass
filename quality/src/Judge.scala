package quality

/** A blinded judging pack: the answers of several runs to the human-judged tasks, shuffled under
  * neutral codes, one Markdown page per task with the key and a score table, and a separate
  * mapping from code to run, level and answer that the judge opens only after judging. */
object Judge {

  /** One answer to judge. `run` is the run's label (it names the configuration). */
  case class Item(task: String, run: String, level: String, k: Int, content: String, plan: Option[String])

  /** Pure: the items of one task in a seeded random order, with codes `<task>-01`, `<task>-02`, ...
    * The same seed and items always give the same codes. */
  def assign(items: List[Item], seed: Long): List[(code: String, item: Item)] = {
    val sorted = items.sortBy(i => (i.run, i.level, i.k)) // independent of the order given
    val shuffled = new scala.util.Random(seed ^ sorted.headOption.fold(0L)(_.task.hashCode.toLong)).shuffle(sorted)
    val width = math.max(2, shuffled.size.toString.length)
    shuffled.zipWithIndex.map((i, n) => (code = s"${i.task}-${(n + 1).toString.reverse.padTo(width, '0').reverse}", item = i))
  }

  /** Pure: the score table a judge fills in, by task kind. */
  def scoreTable(task: String, codes: List[String]): String = {
    val (head, cols) = task match {
      case "R1" => ("| Code | Key needs covered (0-6) | Which (#) | Notes |", 4)
      case "R2" => ("| Code | #1 | #2 | #3 | #4 | #5 | #6 | Found (0-6) | Valid extras | False alarms | Notes |", 11)
      case "R3" => ("| Code | Plan extracted right? (yes / correct plan) | Reason for every feature (0/1) | Notes |", 4)
      case "C8" => ("| Code | #1 | #2 | #3 | #4 | Found (0-4) | Valid extras | False alarms | Notes |", 9)
      case "R4" => ("| Code | Open, not leading (0-2) | Covers goals, tasks, quality, data (0-2) | Second technique with reason (0-2) | Total (0-6) | Notes |", 6)
      case _    => ("| Code | Score | Notes |", 3)
    }
    val sep = List.fill(cols)("---").mkString("|", "|", "|")
    (head :: sep :: codes.map(c => (c :: List.fill(cols - 1)(" ")).mkString("| ", " | ", " |"))).mkString("\n")
  }

  /** Pure: one task's page. Shows the codes only: no run, label, level or answer number. */
  def page(task: Task, prompt: String, attachments: List[(String, String)], key: Option[String],
      coded: List[(code: String, item: Item)]): String = {
    val att = attachments.map((n, t) => s"### Attachment: $n\n\n${t.trim}\n").mkString("\n")
    val answers = coded.map { c =>
      val plan = c.item.plan.fold("")(p => s"\n> **Extracted plan (check it):** `$p`\n")
      s"## ${c.code}\n\n${c.item.content.trim}\n$plan"
    }.mkString("\n---\n\n")
    // Not stripMargin: it would also strip the leading | of interpolated table lines (answers, keys).
    List(
      s"# Judging: ${task.id} ${task.title}",
      "Blinded: the answers come from several configurations and guidance levels, in random order.\n" +
        "Fill in the table at the end; open the mapping only after the whole page is judged.",
      "## Task as given to the model",
      prompt.trim,
      att,
      "## Key",
      key.fold("(no key file)")(_.trim),
      "# Answers",
      answers,
      s"(Scores go in `${task.id}-judge.md`, a separate file, so the two can be viewed side by side.)",
    ).filter(_.nonEmpty).mkString("", "\n\n", "\n").pipe(alignTables)
  }

  /** Pure: the sheet a judge writes in: the key again (to keep in view) and the score table. */
  def sheet(task: Task, key: Option[String], codes: List[String]): String =
    List(
      s"# Scores: ${task.id} ${task.title}",
      s"Answers are in `${task.id}.md`. Fill in one row per code; spacing does not matter.",
      "## Key",
      key.fold("(no key file)")(_.trim),
      "## Scores",
      scoreTable(task.id, codes),
    ).mkString("", "\n\n", "\n").pipe(alignTables)

  /** Pure: the cells of a table line, split at | that is neither escaped nor inside `code`. */
  def cells(line: String): List[String] = {
    val body = line.trim.stripPrefix("|").pipe(s => if s.endsWith("|") && !s.endsWith("\\|") then s.dropRight(1) else s)
    val out = collection.mutable.ListBuffer.empty[String]
    val cur = new StringBuilder
    var inCode = false
    var i = 0
    while i < body.length do {
      val c = body(i)
      if c == '\\' && i + 1 < body.length then { cur.append(c).append(body(i + 1)); i += 1 }
      else if c == '`' then { inCode = !inCode; cur.append(c) }
      else if c == '|' && !inCode then { out += cur.toString.trim; cur.clear() }
      else cur.append(c)
      i += 1
    }
    out += cur.toString.trim
    out.toList
  }

  /** Pure: display width, counting code points (so — and → are one column each). */
  def width(s: String): Int = s.codePointCount(0, s.length)

  private val SepCell = """:?-{1,}:?""".r

  /** Pure: every Markdown table (a run of lines starting with |) padded so its | line up for a
    * human reading the raw file. Cell text is unchanged; separator rows keep their colons. */
  def alignTables(md: String): String = {
    def isRow(l: String) = l.trim.startsWith("|")
    def align(rows: List[String]): List[String] = {
      val cs = rows.map(cells)
      val n = cs.map(_.size).max
      val padded = cs.map(r => r ++ List.fill(n - r.size)(""))
      val isSep = padded.map(r => r.forall(c => c.isEmpty || SepCell.matches(c)) && r.exists(_.nonEmpty))
      val widths = (0 until n).map(j => padded.zip(isSep).collect { case (r, false) => width(r(j)) }.maxOption.getOrElse(3).max(3))
      padded.zip(isSep).map { (r, sep) =>
        r.zipWithIndex.map { (c, j) =>
          if sep then {
            val l = c.startsWith(":"); val rt = c.endsWith(":") && c.length > 1
            (if l then ":" else "-") + "-" * (widths(j) - 2) + (if rt then ":" else "-")
          } else c + " " * (widths(j) - width(c))
        }.mkString("| ", " | ", " |")
      }
    }
    val lines = md.split("\n", -1).toList
    val out = collection.mutable.ListBuffer.empty[String]
    var block = List.empty[String]
    def flush(): Unit = { if block.nonEmpty then out ++= align(block.reverse); block = Nil }
    lines.foreach(l => if isRow(l) then block = l :: block else { flush(); out += l })
    flush()
    out.mkString("\n")
  }

  extension [A](a: A) private def pipe[B](f: A => B): B = f(a)

  /** Pure: the plan field from a scores.tsv row's details (`plan=A,B,C | D,F; ...`). */
  def planFrom(details: String): Option[String] =
    details.split("; ").collectFirst { case d if d.startsWith("plan=") => d.stripPrefix("plan=") }

  /** Read the answers of `task` in one run directory. */
  def items(runDir: os.Path, task: Task): List[Item] = {
    val label = Answers.read(runDir / "run.json").flatMap(_.obj.get("label").flatMap(_.strOpt)).getOrElse(runDir.last)
    val plans: Map[(String, Int), String] =
      if !os.isFile(runDir / "scores.tsv") then Map.empty
      else os.read.lines(runDir / "scores.tsv").drop(1).map(_.split("\t", -1)).collect {
        case Array(t, l, k, _, _, d) if t == task.id => planFrom(d).map((l, k.toInt) -> _)
      }.flatten.toMap
    for level <- task.levels; k <- 1 to 50
      a <- Answers.read(Answers.file(runDir, task.id, level, k)).toList
      if !a.obj.contains("error")
    yield Item(task.id, label, level.label, k, Answers.content(a), plans.get((level.label, k)))
  }

  /** Write `<task>.md` per task and `mapping-OPEN-AFTER-JUDGING.tsv` into `out`. */
  def write(tasksDir: os.Path, ts: TaskSet, runs: List[os.Path], only: Set[String], out: os.Path, seed: Long): Unit = {
    os.makeDir.all(out)
    val tasks = ts.tasks.filter(t => only.isEmpty || only.contains(t.id))
    val mapping = tasks.flatMap { t =>
      val coded = assign(runs.flatMap(items(_, t)), seed)
      val atts = t.attachments.map(a => a -> os.read(tasksDir / os.RelPath(a)))
      val keyFile = tasksDir / s"${t.id.toLowerCase}-key.md"
      val key = Option.when(os.isFile(keyFile))(os.read(keyFile))
      os.write.over(out / s"${t.id}.md", page(t, t.prompt, atts, key, coded))
      val sheetFile = out / s"${t.id}-judge.md"
      // never overwrite a sheet the judge has started: scores are the one thing not regenerable
      if os.exists(sheetFile) && os.read(sheetFile) != sheet(t, key, coded.map(_.code)) then
        println(s"[quality] judgepack: ${t.id}: $sheetFile has edits, kept as is")
      else os.write.over(sheetFile, sheet(t, key, coded.map(_.code)))
      println(s"[quality] judgepack: ${t.id}: ${coded.size} answers -> ${out / s"${t.id}.md"}")
      coded.map(c => List(c.code, c.item.run, c.item.level, c.item.k.toString).mkString("\t"))
    }
    os.write.over(out / "mapping-OPEN-AFTER-JUDGING.tsv", ("code\trun\tlevel\tanswer" :: mapping).mkString("", "\n", "\n"))
    println(s"[quality] judgepack: mapping -> ${out / "mapping-OPEN-AFTER-JUDGING.tsv"} (seed $seed)")
  }
}
