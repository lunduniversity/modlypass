package quality

/** How much guidance goes into the system prompt. The labels are the ones used in reports. */
enum Level(val label: String) {
  case Bare extends Level("none")
  case Short extends Level("short")
  case Full extends Level("full")
}

object Level {
  def fromLabel(s: String): Option[Level] = values.find(_.label == s)
}

/** Guidance texts for a task, as file names relative to the tasks directory. */
case class Guidance(short: String, full: String)

/** One run of a compiled answer: arguments, standard input, input files written next to it, and
  * what is expected. `{dir}` in an argument is replaced by the directory holding the input files. */
case class RunSpec(
    args: List[String] = Nil,
    stdin: String = "",
    files: Map[String, String] = Map.empty,
    stdout: Option[String] = None,
    exit: Int = 0,
    stderrContains: Option[String] = None,
)

/** A feature in a release-planning task. */
case class PlanFeature(id: String, name: String, cost: Int, values: List[Int], requires: List[String])

/** How the answers of a task are scored. */
enum Scoring {
  /** Compile the first scala block, then run it once per spec. */
  case Runs(runs: List[RunSpec])
  /** The answer is a test file: its own tests must pass (at least `minOwnTests`), and so must
    * the hidden test file (relative to the tasks directory) compiled together with it. */
  case Tests(hidden: String, minOwnTests: Int)
  /** A multi-step tool loop over the given files (name -> file in the tasks directory). After the
    * loop, `scala-cli test` on the files as the model left them must pass. */
  case ToolLoop(files: Map[String, String], target: String, maxTurns: Int)
  /** The answer is a reqT model: parse it with `tt parsereqt parse` and count its structure. */
  case ReqT
  /** The answer is a release plan; scored against capacity, dependencies and the optimum. */
  case ReleasePlan(features: List[PlanFeature], capacity: Int, releases: Int, optimum: Double)
  /** Judged by a human with the key (relative to the tasks directory) beside the answers. */
  case Manual(key: Option[String])
}

/** A task: the prompt, files shown with it (relative to the tasks directory), the guidance it can
  * get, and how it is scored. Tasks without guidance are asked at level `none` only. */
case class Task(
    id: String,
    title: String,
    prompt: String,
    attachments: List[String] = Nil,
    guidance: Option[Guidance] = None,
    scoring: Scoring,
) {
  def levels: List[Level] = if guidance.isDefined then Level.values.toList else List(Level.Bare)
}

/** A long-prompt test: a corpus of about `targetTokens` tokens with a needle at `depth`. */
case class LongPrompt(
    id: String,
    targetTokens: Int,
    needle: String,
    question: String,
    answer: String,
    depth: Double = 0.7,
)

/** Everything a run needs. */
case class TaskSet(
    name: String,
    system: String,
    tasks: List[Task],
    longPrompts: List[LongPrompt] = Nil,
    corpusExtensions: List[String] = List("scala", "md"),
    answersPerTask: Int = 3,
    maxTokensThinkingOff: Int = 4096,
    maxTokensThinkingOn: Int = 16384,
    runTimeoutS: Int = 60,
    compileTimeoutS: Int = 180,
)
