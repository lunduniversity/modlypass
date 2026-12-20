package quality

/** Checks the checker: scores reference answers in `<tasks>/reference/` and compares with what
  * they should get. A file `<task>.good[.x].md` must get full points; `<task>.bad[.x].md` must get
  * less. A `.json` file is a whole saved answer (needed for the tool loop: trace and files). */
object SelfTest {
  def run(tasksDir: os.Path, ts: TaskSet, sandbox: Sandbox, tt: String): Boolean = {
    val refDir = tasksDir / "reference"
    if !os.isDir(refDir) then Cli.fail(s"no reference answers in $refDir")
    val out = os.temp.dir(prefix = "quality-selftest-")
    val cfg = Check.Config(tasksDir, out, sandbox, tt, parallel = 1)
    val refs = os.list(refDir).filter(p => Set("md", "json")(p.ext)).sortBy(_.last).toList
    val results = refs.zipWithIndex.map { (f, i) =>
      val parts = f.last.split('.')
      val (taskId, kind) = (parts(0), parts.lift(1).getOrElse("?"))
      ts.tasks.find(_.id == taskId) match {
        case None => (false, s"${f.last}: no task $taskId")
        case Some(task) =>
          val answer = if f.ext == "json" then ujson.read(os.read(f)) else ujson.Obj("content" -> os.read(f))
          Answers.write(Answers.file(out, task.id, Level.Bare, i + 1), answer)
          val s = Check.scoreOne(cfg, ts, task, Level.Bare, i + 1)
          val pts = s.flatMap(_.points).getOrElse(-1.0)
          val max = Check.maxPoints(task.scoring)
          val ok = kind match {
            case "good" => pts >= max - 1e-9
            case "bad"  => pts >= 0 && pts < max - 1e-9
            case _      => false
          }
          val details = s.map(_.details.map((k, v) => s"$k=$v").mkString("; ")).getOrElse("")
          (ok, f"${if ok then "OK  " else "FAIL"} ${f.last}%-28s $pts%.2f / $max%.1f  $details")
      }
    }
    results.foreach(r => println(r._2))
    val failed = results.count(!_._1)
    println(if failed == 0 then s"[selftest] all ${results.size} OK" else s"[selftest] $failed of ${results.size} FAILED")
    println(s"[selftest] work folders: $out")
    failed == 0
  }
}
