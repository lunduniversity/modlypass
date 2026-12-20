package quality

/** The command line. A task set's own @main calls `Cli.main(taskSet, args)`.
  *
  *   run      --tasks <dir> --out <dir> --label <name> --url <base> --model <name>
  *            [--thinking on|off] [--parallel 8] [--answers n] [--only C1,R3] [--corpus <dir>]
  *            [sandbox options]                 (API key: environment variable VLLM_API_KEY)
  *   check    --tasks <dir> --out <dir> [--tt tt] [--parallel 4] [sandbox options]
  *   selftest --tasks <dir> [--tt tt] [sandbox options]   score reference answers in <tasks>/reference
  *   warm     [sandbox options]                 fill the sandbox's dependency cache
  *   judgepack --tasks <dir> --runs <out1>,<out2> --out <dir> [--only R1,R2] [--seed n]
  *            blinded pages per human-judged task + a code-to-run mapping to open afterwards
  *
  * Sandbox options: --sif <apptainer image> --cache <dir> [--no-network]; without --sif, scala-cli
  * runs directly (only for trusted answers, e.g. the self-test on a workstation).
  * --scala-cli <path> (default: scala-cli on PATH). */
object Cli {
  /** Pure: --key value pairs and bare --flags. */
  def parse(args: Seq[String]): Map[String, String] =
    args.toList.sliding(2, 1).toList.flatMap {
      case k :: v :: Nil if k.startsWith("--") && !v.startsWith("--") => List(k.drop(2) -> v)
      case k :: _ if k.startsWith("--")                               => List(k.drop(2) -> "true")
      case _                                                          => Nil
    }.toMap ++ args.lastOption.filter(_.startsWith("--")).map(k => k.drop(2) -> "true")

  def fail(msg: String): Nothing = {
    System.err.println(s"[quality] $msg")
    sys.exit(2)
  }

  def path(s: String): os.Path = os.Path(s, os.pwd)

  def scalaCliPath(o: Map[String, String]): String = o.getOrElse("scala-cli", {
    val r = os.proc("bash", "-c", "command -v scala-cli").call(check = false)
    val p = r.out.trim()
    if r.exitCode != 0 || p.isEmpty then fail("scala-cli not found; give --scala-cli <path>")
    os.Path(p).toNIO.toRealPath().toString // the binary itself, not a symlink, so it can be bound
  })

  def sandbox(o: Map[String, String]): Sandbox = o.get("sif") match {
    case Some(sif) =>
      val cache = path(o.getOrElse("cache", fail("--sif needs --cache <dir>")))
      os.makeDir.all(cache / "home")
      Sandbox.Apptainer(sif, scalaCliPath(o), cache, o.contains("no-network"))
    case None => Sandbox.Direct(scalaCliPath(o))
  }

  def main(ts: TaskSet, args: Seq[String]): Unit = {
    val o = parse(args.drop(1))
    def req(k: String) = o.getOrElse(k, fail(s"missing --$k"))
    args.headOption match {
      case Some("run") =>
        val key = sys.env.getOrElse("VLLM_API_KEY", fail("VLLM_API_KEY is not set"))
        val cfg = Runner.Config(
          tasksDir = path(req("tasks")),
          out = path(req("out")),
          label = req("label"),
          thinking = o.get("thinking").contains("on"),
          llm = Llm(req("url"), key, req("model")),
          parallel = o.get("parallel").fold(8)(_.toInt),
          answers = o.get("answers").fold(ts.answersPerTask)(_.toInt),
          only = o.get("only").fold(Set.empty[String])(_.split(",").map(_.trim).toSet),
          sandbox = sandbox(o),
          corpus = o.get("corpus").map(path),
        )
        Runner.run(cfg, ts)
      case Some("check") =>
        val cfg = Check.Config(path(req("tasks")), path(req("out")), sandbox(o), o.getOrElse("tt", "tt"),
          o.get("parallel").fold(4)(_.toInt))
        Check.run(cfg, ts)
      case Some("warm") =>
        // Fill the sandbox's dependency cache (Scala 3.10.1, JVM 21, munit) before anything is timed.
        val work = os.temp.dir(prefix = "quality-warm-")
        os.write(work / "Warm.test.scala",
          "//> using scala 3.10.1\n//> using jvm 21\n//> using test.dep org.scalameta::munit::1.3.7\n" +
            "class WarmTest extends munit.FunSuite:\n  test(\"warm\")(assert(true))\n")
        val r = Sandbox.run(sandbox(o), work, Seq("test", "--server=false", "."), 900)
        println(s"[quality] warm: exit ${r.exit} in ${r.seconds.round} s ${if r.exit != 0 then r.err.takeRight(500) else ""}")
        os.remove.all(work)
        sys.exit(if r.exit == 0 then 0 else 1)
      case Some("judgepack") =>
        val runs = req("runs").split(",").map(_.trim).filter(_.nonEmpty).map(path).toList
        Judge.write(path(req("tasks")), ts, runs, o.get("only").fold(Set.empty[String])(_.split(",").map(_.trim).toSet),
          path(req("out")), o.get("seed").fold(20261220L)(_.toLong))
      case Some("selftest") =>
        val ok = SelfTest.run(path(req("tasks")), ts, sandbox(o), o.getOrElse("tt", "tt"))
        sys.exit(if ok then 0 else 1)
      case _ =>
        println("usage: run | check | selftest | warm | judgepack (see quality/src/Cli.scala)")
        sys.exit(1)
    }
  }
}
