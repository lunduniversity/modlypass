package quality

import java.util.concurrent.Executors
import scala.concurrent.{Await, ExecutionContext, Future}
import scala.concurrent.duration.Duration

/** Scores saved answers: compiles and runs code in the sandbox, parses reqT with tt, checks
  * release plans, and collects what a human must judge. Writes scores.tsv, report.md, judge.md. */
object Check {
  case class Config(tasksDir: os.Path, out: os.Path, sandbox: Sandbox, tt: String, parallel: Int)

  /** One scored answer. `points` is None for human-judged tasks. */
  case class Scored(task: String, level: String, k: Int, points: Option[Double], max: Double, details: List[(String, String)])

  def workDir(cfg: Config, task: String, level: String, k: Int): os.Path = {
    val d = cfg.out / "work" / task / level / s"a$k"
    os.remove.all(d)
    os.makeDir.all(d)
    d
  }

  def compile(cfg: Config, ts: TaskSet, work: os.Path, test: Boolean): Sandbox.Result =
    Sandbox.run(cfg.sandbox, work, Seq("compile", "--server=false") ++ (if test then Seq("--test") else Nil) ++ Seq("."),
      ts.compileTimeoutS)

  def common(code: String): List[(String, String)] =
    List("scala-pin" -> Score.scalaPin(code).getOrElse("none"), "style" -> Score.styleFlags(code).mkString(","))

  def scoreRuns(cfg: Config, ts: TaskSet, runs: List[RunSpec], code: String, work: os.Path): (Double, List[(String, String)]) = {
    os.write.over(work / "Main.scala", code)
    val c = compile(cfg, ts, work, test = false)
    if c.exit != 0 then (0.0, List("compile" -> "FAIL", "error" -> c.err.linesIterator.take(5).mkString(" | ")))
    else {
      val results = runs.zipWithIndex.map { (spec, i) =>
        val in = work / s"in$i"
        os.makeDir.all(in)
        spec.files.foreach((n, t) => os.write.over(in / n, t))
        val args = spec.args.map(_.replace("{dir}", Sandbox.seen(cfg.sandbox, work, in)))
        val r = Sandbox.run(cfg.sandbox, work, Seq("run", "--server=false", "--quiet", ".", "--") ++ args, ts.runTimeoutS, spec.stdin)
        val outOk = spec.stdout.forall(e => Score.normalize(r.out) == Score.normalize(e))
        val errOk = spec.stderrContains.forall(e => r.err.contains(e))
        val ok = !r.timedOut && r.exit == spec.exit && outOk && errOk
        val err = r.err.linesIterator.map(_.trim).filter(_.nonEmpty).toList.takeRight(3).mkString(" | ").take(300)
        (ok, s"run$i" -> (if ok then "OK" else s"FAIL exit=${r.exit}${if r.timedOut then " timeout" else ""} out=${r.out.take(120).replace('\n', '/')} err=$err"))
      }
      (if results.forall(_._1) then 2.0 else 1.0, ("compile" -> "OK") :: results.map(_._2) ::: common(code))
    }
  }

  def scoreTests(cfg: Config, ts: TaskSet, hidden: String, minOwn: Int, code: String, work: os.Path): (Double, List[(String, String)]) = {
    val own = work / "own"
    os.makeDir.all(own)
    os.write.over(own / "Answer.test.scala", code)
    val c = compile(cfg, ts, own, test = true)
    if c.exit != 0 then (0.0, List("compile" -> "FAIL", "error" -> c.err.linesIterator.take(5).mkString(" | ")))
    else {
      val o = Sandbox.run(cfg.sandbox, own, Seq("test", "--server=false", "."), ts.compileTimeoutS)
      val ot = Score.munitTotals(o.out + o.err)
      val hid = work / "hidden"
      os.makeDir.all(hid)
      os.write.over(hid / "Answer.test.scala", code)
      os.write.over(hid / "Hidden.test.scala", os.read(cfg.tasksDir / os.RelPath(hidden)))
      val h = Sandbox.run(cfg.sandbox, hid, Seq("test", "--server=false", "."), ts.compileTimeoutS)
      val ht = Score.munitTotals(h.out + h.err)
      val ownOk = o.exit == 0 && ot.exists(t => t.failed == 0 && t.total >= minOwn)
      val hiddenOk = h.exit == 0 && ht.exists(_.failed == 0)
      val details = List(
        "compile" -> "OK",
        "own-tests" -> ot.fold("did not run")(t => s"${t.total} total, ${t.failed} failed"),
        "hidden" -> (if hiddenOk then "OK" else ht.fold(s"did not run: ${h.err.linesIterator.take(3).mkString(" | ")}")(t => s"${t.failed} failed")),
      )
      (if ownOk && hiddenOk then 2.0 else 1.0, details ::: common(code))
    }
  }

  def scoreToolLoop(cfg: Config, ts: TaskSet, tl: Scoring.ToolLoop, a: ujson.Value): (Double, List[(String, String)]) = {
    val trace = a.obj.get("trace").map(_.arr.toList).getOrElse(Nil)
      .map(t => (tool = t("tool").str, path = t("path").str))
    val files = a.obj.get("files").map(_.obj.map((n, c) => n -> c.str).toMap).getOrElse(Map.empty)
    val firstRead = trace.indexWhere(t => t.tool == "read_file" && t.path == tl.target)
    val firstWrite = trace.indexWhere(t => t.tool == "write_file" && t.path == tl.target)
    val lastWrite = trace.lastIndexWhere(_.tool == "write_file")
    val readBefore = firstRead >= 0 && (firstWrite < 0 || firstRead < firstWrite)
    val ranAfter = lastWrite >= 0 && trace.lastIndexWhere(_.tool == "run") > lastWrite
    val r = Runner.runTests(cfg.sandbox, files, ts.compileTimeoutS)
    val passes = r.exit == 0 && Score.munitTotals(r.out + r.err).exists(_.failed == 0)
    val points = List(readBefore, passes && firstWrite >= 0, ranAfter).count(identity).toDouble
    (points, List("read-before-write" -> readBefore.toString, "tests-pass-after-fix" -> passes.toString,
      "ran-after-write" -> ranAfter.toString, "turns" -> a.obj.get("turns").fold("?")(_.num.toInt.toString),
      "trace" -> trace.map(t => s"${t.tool}(${t.path})").mkString(" ")))
  }

  def scoreReqt(cfg: Config, content: String, work: os.Path): (Double, List[(String, String)]) = {
    val model = Answers.codeBlock(content, "reqt", anyBlock = true).getOrElse(content)
    os.write.over(work / "model.md", model)
    val r = os.proc(cfg.tt, "parsereqt", "parse", work / "model.md").call(check = false, stderr = os.Pipe)
    val out = r.out.text()
    val parses = r.exitCode == 0 && out.contains("Model(")
    val n = Score.reqtCounts(out)
    val sg = parses && n.stakeholders >= 1 && n.goals >= 2
    val tv = parses && n.targetVerifiesGoal >= 1
    val points = List(parses, sg, tv).count(identity) + (if parses then n.helpsShare else 0.0)
    (points, List("parses" -> parses.toString, "stakeholders" -> n.stakeholders.toString, "goals" -> n.goals.toString,
      "features" -> n.features.toString, "helps-share" -> f"${n.helpsShare}%.2f", "target-verifies-goal" -> n.targetVerifiesGoal.toString,
      "camel-share" -> f"${n.camelShare}%.2f", "coverage" -> "judge (judge.md)"))
  }

  def scorePlan(rp: Scoring.ReleasePlan, content: String): (Double, List[(String, String)]) = {
    val plan = Score.extractPlan(content, rp.features, rp.releases)
    val s = Score.scorePlan(plan, rp.features, rp.capacity, rp.optimum)
    val points = List(s.capacityOk, s.depsOk).count(identity) + s.share
    (points, List("plan" -> plan.map(_.mkString(",")).mkString(" | "), "capacity" -> s.capacityOk.toString,
      "deps" -> s.depsOk.toString, "disjoint" -> s.disjoint.toString, "value" -> f"${s.value}%.1f",
      "share" -> f"${s.share}%.2f", "reasons" -> "judge (judge.md)", "extraction" -> "heuristic: verify in judge.md"))
  }

  def maxPoints(s: Scoring): Double = s match {
    case _: Scoring.Runs        => 2
    case _: Scoring.Tests       => 2
    case _: Scoring.ToolLoop    => 3
    case Scoring.ReqT           => 4
    case _: Scoring.ReleasePlan => 3
    case _: Scoring.Manual      => 0
  }

  def scoreOne(cfg: Config, ts: TaskSet, task: Task, level: Level, k: Int): Option[Scored] =
    Answers.read(Answers.file(cfg.out, task.id, level, k)).map { a =>
      val meta = List("tokens" -> a.obj.get("completion_tokens").fold("?")(_.num.toInt.toString),
        "finish" -> a.obj.get("finish_reason").flatMap(_.strOpt).getOrElse("?"))
      if a.obj.contains("error") then Scored(task.id, level.label, k, Some(0), maxPoints(task.scoring), List("error" -> a("error").str))
      else {
        val content = Answers.content(a)
        val work = workDir(cfg, task.id, level.label, k)
        def code(f: String => (Double, List[(String, String)])) =
          Answers.codeBlock(content, "scala").fold((0.0, List("code" -> "no code")))(f)
        val (pts, details) = task.scoring match {
          case Scoring.Runs(runs)           => code(c => scoreRuns(cfg, ts, runs, c, work))
          case Scoring.Tests(hidden, min)   => code(c => scoreTests(cfg, ts, hidden, min, c, work))
          case tl: Scoring.ToolLoop         => scoreToolLoop(cfg, ts, tl, a)
          case Scoring.ReqT                 => scoreReqt(cfg, content, work)
          case rp: Scoring.ReleasePlan      => scorePlan(rp, content)
          case Scoring.Manual(_)            => (Double.NaN, List("judge" -> "judge.md"))
        }
        Scored(task.id, level.label, k, if pts.isNaN then None else Some(pts), maxPoints(task.scoring), details ::: meta)
      }
    }

  def run(cfg: Config, ts: TaskSet): List[Scored] = {
    val jobs = for task <- ts.tasks; level <- task.levels; k <- 1 to ts.answersPerTask yield (task, level, k)
    val pool = Executors.newFixedThreadPool(cfg.parallel)
    given ExecutionContext = ExecutionContext.fromExecutor(pool)
    val scored =
      try Await.result(Future.traverse(jobs)((t, l, k) => Future(scoreOne(cfg, ts, t, l, k))), Duration.Inf).flatten
      finally pool.shutdown()
    Report.write(cfg, ts, scored)
    scored
  }
}
