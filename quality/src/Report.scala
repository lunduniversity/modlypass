package quality

/** Writes scores.tsv (one row per answer), report.md (summary) and judge.md (for a human). */
object Report {
  def tsv(scored: List[Check.Scored]): String = {
    val rows = scored.sortBy(s => (s.task, s.level, s.k)).map { s =>
      val details = s.details.map((k, v) => s"$k=${v.replace('\t', ' ').replace('\n', ' ')}").mkString("; ")
      List(s.task, s.level, s.k.toString, s.points.fold("judge")(p => f"$p%.2f"), f"${s.max}%.1f", details).mkString("\t")
    }
    ("task\tlevel\tanswer\tpoints\tmax\tdetails" :: rows).mkString("", "\n", "\n")
  }

  /** Pure: mean points per task and level, as a markdown table. */
  def table(ts: TaskSet, scored: List[Check.Scored]): String = {
    val head = "| Task | Max | none | short | full |\n|---|---|---|---|---|"
    val rows = ts.tasks.map { t =>
      def cell(l: Level) = {
        val ps = scored.filter(s => s.task == t.id && s.level == l.label)
        if ps.isEmpty then "" else if ps.exists(_.points.isEmpty) then "judge"
        else f"${ps.flatMap(_.points).sum / ps.size}%.2f (n=${ps.size})"
      }
      s"| ${t.id} ${t.title} | ${Check.maxPoints(t.scoring)} | ${cell(Level.Bare)} | ${cell(Level.Short)} | ${cell(Level.Full)} |"
    }
    (head :: rows).mkString("\n")
  }

  def answerStats(cfg: Check.Config, ts: TaskSet): String = {
    val files = if os.exists(cfg.out / "answers") then os.walk(cfg.out / "answers").filter(_.ext == "json").toList else Nil
    val as = files.flatMap(f => Answers.read(f))
    val ok = as.filterNot(_.obj.contains("error"))
    val tokens = ok.flatMap(_.obj.get("completion_tokens").map(_.num))
    val secs = ok.flatMap(_.obj.get("seconds").map(_.num))
    val cut = ok.count(_.obj.get("finish_reason").flatMap(_.strOpt).contains("length"))
    def mean(xs: List[Double]) = if xs.isEmpty then 0.0 else xs.sum / xs.size
    f"Answers: ${as.size}, errors: ${as.size - ok.size}, cut at max tokens: $cut; " +
      f"completion tokens mean ${mean(tokens)}%.0f, max ${tokens.maxOption.getOrElse(0.0)}%.0f; " +
      f"seconds per answer mean ${mean(secs)}%.1f"
  }

  def longPrompts(cfg: Check.Config, ts: TaskSet): String =
    ts.longPrompts.flatMap(lp => Answers.read(Answers.longFile(cfg.out, lp.id)).map { a =>
      if a.obj.contains("error") then s"- ${lp.id}: ERROR ${a("error").str}"
      else {
        def turn(k: String) = {
          val t = a(k)
          f"ttft ${t("ttft_s").num}%.2f s, total ${t("total_s").num}%.2f s, correct ${t("correct").bool}"
        }
        s"- ${lp.id}: ${a("prompt_tokens").num.toInt} prompt tokens; turn 1 ${turn("turn1")}; turn 2 (same prefix) ${turn("turn2")}"
      }
    }).mkString("\n")

  def judge(cfg: Check.Config, ts: TaskSet): String = {
    val needs = ts.tasks.filter(t => t.scoring match {
      case _: Scoring.Manual | Scoring.ReqT | _: Scoring.ReleasePlan => true
      case _ => false
    })
    needs.map { t =>
      val key = t.scoring match {
        case Scoring.Manual(Some(k)) => s"Key: `$k` (in the tasks directory).\n"
        case Scoring.ReqT            => "Judge: key needs covered (list in the task file).\n"
        case _: Scoring.ReleasePlan  => "Judge: a reason for every feature; check the extracted plan in scores.tsv.\n"
        case _                       => ""
      }
      val answers = for level <- t.levels; k <- 1 to ts.answersPerTask
        a <- Answers.read(Answers.file(cfg.out, t.id, level, k)).toList
      yield s"### ${t.id} ${level.label} a$k\n\n${Answers.content(a).trim}\n"
      s"## ${t.id} ${t.title}\n\n$key\n${answers.mkString("\n")}"
    }.mkString("# Answers to judge\n\n", "\n", "")
  }

  def write(cfg: Check.Config, ts: TaskSet, scored: List[Check.Scored]): Unit = {
    val run = Answers.read(cfg.out / "run.json")
    val label = run.flatMap(_.obj.get("label").flatMap(_.strOpt)).getOrElse("?")
    val thinking = run.flatMap(_.obj.get("thinking").map(_.bool.toString)).getOrElse("?")
    os.write.over(cfg.out / "scores.tsv", tsv(scored))
    // Not stripMargin: it would also strip the leading | of the interpolated table's lines.
    val md = List(
      s"# ${ts.name}: $label (thinking $thinking)",
      answerStats(cfg, ts),
      "Mean points per answer (judge = human-judged, see judge.md):",
      table(ts, scored),
      s"Long prompts:\n${longPrompts(cfg, ts)}",
      "Details per answer: scores.tsv. Work folders: work/.",
    ).mkString("", "\n\n", "\n")
    os.write.over(cfg.out / "report.md", md)
    os.write.over(cfg.out / "judge.md", judge(cfg, ts))
    println(md)
  }
}
