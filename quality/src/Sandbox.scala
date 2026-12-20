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

  /** Pure: options right after the scala-cli subcommand (args start with it). `--workspace /work`
    * keeps .scala-build in the answer's own work folder: without it scala-cli builds in a
    * "virtual project" under the shared cache, keyed by the path it sees, which is /work for
    * every answer, so parallel answers overwrote each other's classes (smoke job 4667205). */
  def withJavaHome(args: Seq[String]): Seq[String] =
    args.take(1) ++ Seq("--java-home", ImageJavaHome, "--workspace", "/work") ++ args.drop(1)

  /** Pure: the full command line for running `scala-cli <args>` in `work`. */
  def command(sb: Sandbox, work: os.Path, args: Seq[String]): (cmd: Seq[String], cwd: os.Path) = sb match {
    case Direct(scalaCli) =>
      (cmd = scalaCli +: args, cwd = work)
    case Apptainer(sif, scalaCli, cache, noNetwork) =>
      val net = if noNetwork then Seq("--net", "--network", "none") else Nil
      val env = Seq(
        "COURSIER_CACHE=/cache/coursier",
        "SCALA_CLI_HOME=/cache/scala-cli",
        "NO_COLOR=1",
      )
      // Apptainer refuses HOME in --env; --home mounts the cache's own empty home folder instead
      // of the user's (so no ssh keys, settings or clones are visible).
      val cmd = Seq("apptainer", "exec", "--containall", "--home", s"${cache / "home"}:/home/sandbox",
        "--cleanenv", "--writable-tmpfs")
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

  /** Without network, the jars that the code in `work` declares (`//> using dep` / `test.dep`) must
    * already be in the cache. So first compile a file holding only those directives
    * (`Score.prefetchSource`), in the same sandbox but with network: this downloads exactly the
    * declared jars and compiles or runs no model code. If the fetch fails (say, a version that does
    * not exist), the real compile fails offline with its own error. */
  def prefetch(sb: Sandbox, work: os.Path, timeoutS: Int): Unit = sb match {
    case a: Apptainer if a.noNetwork =>
      val sources = os.list(work).filter(p => os.isFile(p) && p.ext == "scala").map(os.read(_))
      Score.prefetchSource(sources).foreach { src =>
        val dir = os.temp.dir(prefix = "quality-prefetch-")
        try {
          os.write(dir / "Prefetch.test.scala", src)
          run(a.copy(noNetwork = false), dir, Seq("compile", "--test", "--server=false", "."), timeoutS)
        } finally os.remove.all(dir)
      }
    case _ => ()
  }

  /** Run scala-cli in `work` with a time limit, after fetching declared jars (`prefetch`). The
    * bloop server is not used, so nothing keeps running after the call returns. */
  def run(sb: Sandbox, work: os.Path, args: Seq[String], timeoutS: Int, stdin: String = ""): Result = {
    prefetch(sb, work, timeoutS)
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
