//> using scala 3.10.1
//> using jvm 21
//> using dep com.lihaoyi::os-lib:0.11.10

// Checks the tools, then compiles and tests every project in the repo.
// Usage, from anywhere:
//   scala build.sc                    all projects
//   scala build.sc -- worker client   only these (arguments go after --)
// Exit code 0 if everything compiled and all tests passed, 1 otherwise.

object Build {
  val Projects = List("common", "worker", "gateway", "client")
  val MinJava = 21

  type Outcome = (project: String, step: String, ok: Boolean)

  /** Java's major version from the first line of `java -version`, e.g. `openjdk version "21.0.5"`. */
  def javaMajor(versionOutput: String): Option[Int] =
    """version "(\d+)(?:\.(\d+))?""".r.findFirstMatchIn(versionOutput).flatMap { m =>
      val first = m.group(1).toInt
      if first == 1 then Option(m.group(2)).map(_.toInt) // old style "1.8.0"
      else Some(first)
    }

  /** The scala-cli command: `scala` (Scala 3.5+) or `scala-cli`. */
  def scalaCommand: Option[String] =
    List("scala", "scala-cli").find { cmd =>
      try os.proc(cmd, "--version").call(check = false, stderr = os.Pipe).exitCode == 0
      catch case _: Exception => false
    }

  def checkTools(): Either[String, String] =
    val java =
      try Right(os.proc("java", "-version").call(stderr = os.Pipe, mergeErrIntoOut = true).out.text())
      catch case _: Exception => Left("java not found on PATH")
    for
      out <- java
      major <- javaMajor(out).toRight(s"cannot read the Java version from: ${out.linesIterator.nextOption().getOrElse("")}")
      _ <- Either.cond(major >= MinJava, (), s"Java $major found, need $MinJava or later")
      scala <- scalaCommand.toRight("neither scala nor scala-cli found on PATH")
    yield
      println(s"[build] java $major, ${os.proc(scala, "--version").call().out.lines().headOption.getOrElse(scala)}")
      scala

  def runStep(scala: String, root: os.Path, project: String, step: String): Outcome =
    println(s"[build] $step $project")
    val res = os.proc(scala, step, (root / project).toString)
      .call(check = false, stdout = os.Inherit, stderr = os.Inherit)
    (project = project, step = step, ok = res.exitCode == 0)

  def run(root: os.Path, args: Seq[String]): Int =
    val unknown = args.filterNot(Projects.contains)
    if unknown.nonEmpty then
      println(s"[build] unknown project(s): ${unknown.mkString(", ")}; known: ${Projects.mkString(", ")}")
      return 1
    val selected = if args.isEmpty then Projects else args.toList
    checkTools() match
      case Left(problem) =>
        println(s"[build] $problem")
        1
      case Right(scala) =>
        val outcomes = for
          p <- selected
          step <- List("compile", "test")
        yield runStep(scala, root, p, step)
        println()
        for o <- outcomes do println(f"[build] ${o.project}%-8s ${o.step}%-8s ${if o.ok then "OK" else "FAILED"}")
        val failed = outcomes.count(!_.ok)
        println(if failed == 0 then "[build] all OK" else s"[build] $failed step(s) FAILED")
        if failed == 0 then 0 else 1
}

// scriptPath is provided by scala-cli: this file, so the repo root is its directory.
sys.exit(Build.run(os.Path(scriptPath, os.pwd) / os.up, args.toSeq))
