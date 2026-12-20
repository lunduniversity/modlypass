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
      "# Scores",
      scoreTable(task.id, coded.map(_.code)),
    ).filter(_.nonEmpty).mkString("", "\n\n", "\n")
  }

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
      println(s"[quality] judgepack: ${t.id}: ${coded.size} answers -> ${out / s"${t.id}.md"}")
      coded.map(c => List(c.code, c.item.run, c.item.level, c.item.k.toString).mkString("\t"))
    }
    os.write.over(out / "mapping-OPEN-AFTER-JUDGING.tsv", ("code\trun\tlevel\tanswer" :: mapping).mkString("", "\n", "\n"))
    println(s"[quality] judgepack: mapping -> ${out / "mapping-OPEN-AFTER-JUDGING.tsv"} (seed $seed)")
  }
}
