//> using scala 3.10.1
//> using jvm 25
//> using options -experimental
//> using javaOpt --sun-misc-unsafe-memory-access=allow
//> using dep com.lihaoyi::os-lib:0.11.10
//> using test.dep org.scalameta::munit:1.3.6

// The modlypass build: checks the tools, then cleans, compiles and tests the projects.
// Run from anywhere:
//   scala /path/to/modlypass/build.scala                        compile + test everything
//   scala build.scala -- clean test                             from a clean state
//   scala build.scala -- test worker client                     some projects
//   scala build.scala -- help
// Commands run in the order clean, compile, test. Exit code 0 if every step succeeded.

@main def buildModlypass(args: String*): Unit = sys.exit(Build.run(args))

object Build {
  enum Command { case Clean, Compile, Test }

  /** A project and the scala-cli inputs it is built from, relative to the repository root. */
  case class Project(name: String, inputs: List[String])

  val Projects: List[Project] = List(
    Project("common", List("common")),
    Project("worker", List("worker")),
    Project("gateway", List("gateway")),
    Project("client", List("client")),
    Project("quality", List("quality")),
    Project("loadtest", List("loadtest")),
    Project("slips", List("slips")),
    Project("build", List("build.scala", "build.test.scala")),
  )
  /** The Java on PATH, checked before anything runs. The projects themselves run on the JVM their
    * `using jvm` directive names (25), which scala-cli downloads when needed. */
  val MinJava = 21

  val usage: String =
    s"""usage: scala build.scala -- [command...] [project...]
       |  commands: clean, compile, test (default: compile test); run in that order
       |  projects: ${Projects.map(_.name).mkString(", ")} (default: all)
       |  example:  scala build.scala -- clean test worker""".stripMargin

  type Plan = (commands: List[Command], projects: List[Project])

  /** Pure: what to do, from the command line. Left is a message to print (usage or an error). */
  def parseArgs(args: Seq[String]): Either[String, Plan] =
    val commandNames = Command.values.map(c => c.toString.toLowerCase -> c).toMap
    val projectNames = Projects.map(p => p.name -> p).toMap
    if args.exists(a => a == "help" || a == "--help" || a == "-h") then Left(usage)
    else
      val unknown = args.filterNot(a => commandNames.contains(a) || projectNames.contains(a))
      if unknown.nonEmpty then Left(s"unknown argument(s): ${unknown.mkString(", ")}\n$usage")
      else
        val commands = args.flatMap(commandNames.get).distinct.sortBy(_.ordinal).toList
        val projects = args.flatMap(projectNames.get).distinct.toList
        Right((
          commands = if commands.isEmpty then List(Command.Compile, Command.Test) else commands,
          projects = if projects.isEmpty then Projects else Projects.filter(projects.contains),
        ))

  /** Pure: Java's major version from `java -version` output, e.g. `openjdk version "21.0.5"`. */
  def javaMajor(versionOutput: String): Option[Int] =
    """version "(\d+)(?:\.(\d+))?""".r.findFirstMatchIn(versionOutput).flatMap { m =>
      val first = m.group(1).toInt
      if first == 1 then Option(m.group(2)).map(_.toInt) // old style "1.8.0"
      else Some(first)
    }

  // ---- effectful driver below ----

  type Outcome = (project: String, command: Command, ok: Boolean)

  /** The scala-cli command: `scala` (Scala 3.5 and later) or `scala-cli`. */
  def scalaCommand: Option[String] =
    List("scala", "scala-cli").find { cmd =>
      try os.proc(cmd, "--version").call(check = false, stderr = os.Pipe).exitCode == 0
      catch case _: Exception => false
    }

  def checkTools(): Either[String, String] =
    val java =
      try Right(os.proc("java", "-version").call(mergeErrIntoOut = true).out.text())
      catch case _: Exception => Left("java not found on PATH")
    for
      out <- java
      major <- javaMajor(out).toRight(s"cannot read the Java version from: ${out.linesIterator.nextOption().getOrElse("")}")
      _ <- Either.cond(major >= MinJava, (), s"Java $major found, need $MinJava or later")
      scala <- scalaCommand.toRight("neither scala nor scala-cli found on PATH")
    yield
      println(s"[build] java $major, ${os.proc(scala, "--version").call().out.lines().headOption.getOrElse(scala)}")
      scala

  def isRepoRoot(d: os.Path): Boolean = os.isFile(d / "build.scala") && os.isDir(d / "common")

  /** The repository root: the current directory or one above it, else the directory of the
    * sources scala-cli was started with (system property scala.sources). */
  def findRoot(): Option[os.Path] =
    val upwards = Iterator.iterate(os.pwd)(d => if d == os.root then d else d / os.up)
      .take(os.pwd.segmentCount + 1)
    val fromSources = sys.props.get("scala.sources").iterator
      .flatMap(_.split(java.io.File.pathSeparator))
      .map(s => os.Path(s, os.pwd))
      .map(p => if os.isDir(p) then p else p / os.up)
    (upwards ++ fromSources).find(isRepoRoot)

  def runStep(scala: String, root: os.Path, p: Project, c: Command): Outcome =
    val cmd = c.toString.toLowerCase
    println(s"[build] $cmd ${p.name}")
    val res = os.proc(scala, cmd, p.inputs.map(i => (root / os.RelPath(i)).toString))
      .call(cwd = root, check = false, stdout = os.Inherit, stderr = os.Inherit)
    (project = p.name, command = c, ok = res.exitCode == 0)

  def run(args: Seq[String]): Int =
    parseArgs(args) match
      case Left(message) =>
        println(message)
        if message == usage then 0 else 1
      case Right(plan) =>
        val ready = for
          root <- findRoot().toRight("cannot find the repository root; run from inside the modlypass repository")
          scala <- checkTools()
        yield (root, scala)
        ready match
          case Left(problem) =>
            println(s"[build] $problem")
            1
          case Right((root, scala)) =>
            // Cleaning the build script itself would remove the program that is running.
            val outcomes = for
              c <- plan.commands
              p <- plan.projects if !(c == Command.Clean && p.name == "build")
            yield runStep(scala, root, p, c)
            println()
            for o <- outcomes do
              println(f"[build] ${o.project}%-8s ${o.command.toString.toLowerCase}%-8s ${if o.ok then "OK" else "FAILED"}")
            val failed = outcomes.count(!_.ok)
            println(if failed == 0 then "[build] all OK" else s"[build] $failed step(s) FAILED")
            if failed == 0 then 0 else 1
}
