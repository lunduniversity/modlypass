package loadtest

/** Pure rules for how a model server on one GPU shares its time between requests (PRD: Feature
  * fakeModelServer). Time is an argument, so tests run without waiting. It imitates vLLM's
  * continuous batching roughly: enough to test queues and fair sharing, not to predict a real GPU. */
object GpuSim {
  type JobId = Long

  /** The defaults are guesses, to be set from measurements on a real GPU. Rates are tokens per second. */
  case class Config(
    perRequest: Double = 50,   // the fastest one reply is written
    total: Double = 400,       // the most all replies together get
    prefill: Double = 5000,    // reading prompts, all together
    baseSeconds: Double = 0.2, // before anything happens to a request
    context: Int = 65536,      // the most tokens in one request, prompt and reply
    running: Int = 16,         // requests worked on at once; the rest wait
    output: Int = 40           // the length of a reply, unless the request asks for less
  )

  case class Job(id: JobId, output: Int, baseLeft: Double, promptLeft: Double, made: Double = 0) {
    /** Whole tokens written so far; the margin hides rounding errors. */
    def tokens: Int = math.min(output, (made + 1e-6).toInt)
    def done: Boolean = tokens >= output
    def writing: Boolean = baseLeft <= 0 && promptLeft <= 0
  }

  /** Both in order of arrival. */
  case class State(running: Vector[Job] = Vector.empty, waiting: Vector[Job] = Vector.empty) {
    def add(id: JobId, prompt: Int, output: Int, c: Config): State =
      copy(waiting = waiting :+ Job(id, output, c.baseSeconds, prompt))
    def remove(id: JobId): State = State(running.filter(_.id != id), waiting.filter(_.id != id))
  }

  /** Let `dt` seconds pass. `worked` holds every job that was running, finished ones included;
    * those are gone from the new state. Prompts are read one at a time in order of arrival, and
    * the replies being written share the total rate equally. */
  def step(s: State, c: Config, dt: Double): (state: State, worked: Vector[Job]) =
    val (enter, stay) = s.waiting.splitAt(math.max(0, c.running - s.running.size))
    val active = s.running ++ enter
    val rate = math.min(c.perRequest, c.total / math.max(1, active.count(_.writing)))
    val (_, worked) = active.foldLeft((c.prefill * dt, Vector.empty[Job])) { case ((budget, acc), j) =>
      if j.writing then (budget, acc :+ j.copy(made = j.made + rate * dt))
      else if j.baseLeft > 0 then (budget, acc :+ j.copy(baseLeft = j.baseLeft - dt))
      else
        val read = math.min(budget, j.promptLeft)
        (budget - read, acc :+ j.copy(promptLeft = j.promptLeft - read))
    }
    (state = State(worked.filterNot(_.done), stay), worked = worked)

  /** Refuse what a real server refuses: a prompt, or a prompt and the reply asked for, that is too long. */
  def checkContext(prompt: Int, maxTokens: Option[Int], c: Config): Either[String, Unit] =
    val asked = prompt + maxTokens.getOrElse(1)
    Either.cond(asked <= c.context, (), s"This model's maximum context length is ${c.context} tokens. However, you requested " +
      s"$asked tokens ($prompt in the messages, ${maxTokens.getOrElse(1)} in the completion).")
}
