package quality

/** Runs scala-cli on model-written code. Either directly (for the self-test on a workstation), or
  * inside an Apptainer container that sees only the work directory and a dedicated cache: no home
  * directory (so no ssh keys, settings or repository clones), a cleared environment (so no API
  * key), a temporary writable root, and optionally no network. */
enum Sandbox {
  case Direct(scalaCli: String)
  case Apptainer(sif: String, scalaCli: String, cache: os.Path, noNetwork: Boolean)
}

object Sandbox {
  case class Result(exit: Int, out: String, err: String, timedOut: Boolean, seconds: Double)

  private val Ansi = "\u001b\\[[0-9;]*[A-Za-z]".r
  def stripAnsi(s: String): String = Ansi.replaceAllIn(s, "")

  /** The JDK inside the eclipse-temurin image. Given to scala-cli as --java-home so that a
    * `//> using jvm 21` directive does not make it download a JDK with coursier. */
  val ImageJavaHome = "/opt/java/openjdk"

  /** Pure: `--java-home` right after the scala-cli subcommand (args start with it). */
  def withJavaHome(args: Seq[String]): Seq[String] =
    args.take(1) ++ Seq("--java-home", ImageJavaHome) ++ args.drop(1)

  /** Pure: the full command line for running `scala-cli <args>` in `work`. */
  def command(sb: Sandbox, work: os.Path, args: Seq[String]): (cmd: Seq[String], cwd: os.Path) = sb match {
    case Direct(scalaCli) =>
      (cmd = scalaCli +: args, cwd = work)
    case Apptainer(sif, scalaCli, cache, noNetwork) =>
      val net = if noNetwork then Seq("--net", "--network", "none") else Nil
      val env = Seq(
        "COURSIER_CACHE=/cache/coursier",
        "SCALA_CLI_HOME=/cache/scala-cli",
        "HOME=/cache/home",
        "NO_COLOR=1",
      )
      val cmd = Seq("apptainer", "exec", "--containall", "--no-home", "--cleanenv", "--writable-tmpfs")
        ++ net
        ++ Seq("--pwd", "/work", "--bind", s"$work:/work", "--bind", s"$cache:/cache",
          "--bind", s"$scalaCli:/opt/scala-cli:ro")
        ++ env.flatMap(e => Seq("--env", e))
        ++ Seq(sif, "/opt/scala-cli")
        ++ withJavaHome(args)
      (cmd = cmd, cwd = work)
  }

  /** Map a path under `work` to the path the command sees. */
  def seen(sb: Sandbox, work: os.Path, p: os.Path): String = sb match {
    case Direct(_)            => p.toString
    case Apptainer(_, _, _, _) => "/work/" + p.relativeTo(work).toString
  }

  def isContained(sb: Sandbox): Boolean = sb match {
    case _: Apptainer => true
    case _: Direct    => false
  }

  /** The environment apptainer itself is started with. Apptainer copies every APPTAINERENV_<X>
    * variable into the container as <X>, even with --cleanenv, and the vLLM job sets
    * APPTAINERENV_VLLM_API_KEY. So the sandbox is launched from a minimal environment. */
  def launchEnv(sb: Sandbox): Map[String, String] =
    if isContained(sb) then
      List("PATH", "HOME", "USER", "LANG").flatMap(k => sys.env.get(k).map(k -> _)).toMap
    else Map.empty

  /** Run scala-cli in `work` with a time limit. The bloop server is not used, so nothing keeps
    * running after the call returns. */
  def run(sb: Sandbox, work: os.Path, args: Seq[String], timeoutS: Int, stdin: String = ""): Result = {
    val (cmd, cwd) = command(sb, work, args)
    val t0 = System.nanoTime
    def elapsed = (System.nanoTime - t0) / 1e9
    // call() drains stdout and stderr while waiting, so a chatty program cannot block on a full pipe.
    try {
      val r = os.proc(cmd).call(cwd = cwd, stdin = stdin, stderr = os.Pipe, check = false,
        timeout = timeoutS * 1000L, env = launchEnv(sb), propagateEnv = !isContained(sb))
      Result(r.exitCode, stripAnsi(r.out.text()), stripAnsi(r.err.text()), timedOut = false, elapsed)
    } catch {
      case e: Exception =>
        val timedOut = elapsed >= timeoutS - 1
        Result(-1, "", if timedOut then s"timed out after $timeoutS s" else e.toString, timedOut, elapsed)
    }
  }
}
