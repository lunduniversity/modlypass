package quality

import java.util.concurrent.Executors
import scala.concurrent.{Await, ExecutionContext, Future}
import scala.concurrent.duration.Duration

/** Asks the model every task (and the long prompts) and saves the answers. */
object Runner {
  case class Config(
      tasksDir: os.Path,
      out: os.Path,
      label: String,
      thinking: Boolean,
      llm: Llm,
      parallel: Int,
      answers: Int,
      only: Set[String],
      sandbox: Sandbox,
      corpus: Option[os.Path],
  )

  /** Pure: a file shown to the model, as a fenced block named after the file. */
  def attachment(name: String, text: String): String = {
    val lang = name.split('.').lastOption match {
      case Some("scala") => "scala"
      case _             => "text"
    }
    s"\n\n$name:\n```$lang\n${text.stripTrailing}\n```"
  }

  /** Pure: the system prompt with optional guidance text. */
  def systemPrompt(base: String, guidance: Option[String]): String =
    guidance.filter(_.trim.nonEmpty).fold(base)(g => s"$base\n\n## Guidance\n\n${g.stripTrailing}")

  def guidanceText(dir: os.Path, task: Task, level: Level): Option[String] = (task.guidance, level) match {
    case (Some(g), Level.Short) => Some(os.read(dir / os.RelPath(g.short)))
    case (Some(g), Level.Full)  => Some(os.read(dir / os.RelPath(g.full)))
    case _                      => None
  }

  def userPrompt(dir: os.Path, task: Task): String =
    task.prompt + task.attachments.map(a => attachment(a.split('/').last, os.read(dir / os.RelPath(a)))).mkString

  def maxTokens(ts: TaskSet, thinking: Boolean): Int =
    if thinking then ts.maxTokensThinkingOn else ts.maxTokensThinkingOff

  /** Pure: what to save from a chat response. */
  def summary(r: ujson.Value, seconds: Double): ujson.Obj = {
    val choice = r("choices")(0)
    val msg = choice("message")
    def str(k: String) = msg.obj.get(k).flatMap(_.strOpt).getOrElse("")
    ujson.Obj(
      "content" -> str("content"),
      "reasoning" -> (str("reasoning_content") + str("reasoning")),
      "finish_reason" -> choice.obj.get("finish_reason").flatMap(_.strOpt).getOrElse(""),
      "prompt_tokens" -> r("usage")("prompt_tokens"),
      "completion_tokens" -> r("usage")("completion_tokens"),
      "seconds" -> seconds,
    )
  }

  def answerOne(cfg: Config, ts: TaskSet, task: Task, level: Level, k: Int): Unit = {
    val target = Answers.file(cfg.out, task.id, level, k)
    // already answered: a rerun continues where it stopped
    if !os.exists(target) then answerNew(cfg, ts, task, level, k, target)
  }

  private def answerNew(cfg: Config, ts: TaskSet, task: Task, level: Level, k: Int, target: os.Path): Unit = {
    val system = systemPrompt(ts.system, guidanceText(cfg.tasksDir, task, level))
    val t0 = System.nanoTime
    val saved =
      try {
        task.scoring match {
          case tl: Scoring.ToolLoop => toolLoop(cfg, ts, task, tl, system, k)
          case _ =>
            val msgs = List(Llm.message("system", system), Llm.message("user", userPrompt(cfg.tasksDir, task)))
            val r = cfg.llm.chat(cfg.llm.chatBody(msgs, maxTokens(ts, cfg.thinking), k, cfg.thinking))
            summary(r, (System.nanoTime - t0) / 1e9)
        }
      } catch {
        case e: Exception => ujson.Obj("error" -> e.toString, "seconds" -> (System.nanoTime - t0) / 1e9)
      }
    saved("task") = task.id
    saved("level") = level.label
    saved("seed") = k
    saved("thinking") = cfg.thinking
    Answers.write(target, saved)
    println(s"[quality] ${task.id} ${level.label} a$k ${saved.obj.get("error").fold("ok")(e => "ERROR " + e.str.take(300))}")
  }

  // ---- the multi-step tool loop ----

  val toolDefs: ujson.Arr = ujson.Arr(
    tool("read_file", "Read a text file and return its contents", "path" -> "Path of the file"),
    tool("write_file", "Write (replace) a text file", "path" -> "Path of the file", "content" -> "The new contents"),
    tool("run", "Run a shell command in the project directory and return its output", "command" -> "The command"),
  )

  private def tool(name: String, description: String, params: (String, String)*): ujson.Obj =
    ujson.Obj(
      "type" -> "function",
      "function" -> ujson.Obj(
        "name" -> name,
        "description" -> description,
        "parameters" -> ujson.Obj(
          "type" -> "object",
          "properties" -> ujson.Obj.from(params.map((p, d) => p -> ujson.Obj("type" -> "string", "description" -> d))),
          "required" -> ujson.Arr.from(params.map(_._1)),
        ),
      ),
    )

  /** Pure: a path as the model wrote it, reduced to a file name in the flat project. */
  def fileName(path: String): String = path.trim.split('/').filter(_.nonEmpty).lastOption.getOrElse("")

  /** Run the project's tests on the given files, in the sandbox. The output is shortened. */
  def runTests(sandbox: Sandbox, files: Map[String, String], timeoutS: Int): Sandbox.Result = {
    val work = os.temp.dir(prefix = "quality-tool-")
    try {
      files.foreach((n, c) => os.write.over(work / n, c))
      Sandbox.run(sandbox, work, Seq("test", "--server=false", "."), timeoutS)
    } finally os.remove.all(work)
  }

  def toolLoop(cfg: Config, ts: TaskSet, task: Task, tl: Scoring.ToolLoop, system: String, seed: Int): ujson.Obj = {
    var files = tl.files.map((name, f) => name -> os.read(cfg.tasksDir / os.RelPath(f))) // local state of the loop
    val msgs = collection.mutable.ArrayBuffer[ujson.Value](Llm.message("system", system), Llm.message("user", task.prompt))
    val trace = ujson.Arr()
    var turns = 0
    var last = ujson.Obj()
    var done = false
    val t0 = System.nanoTime
    while !done && turns < tl.maxTurns do {
      turns += 1
      val body = cfg.llm.chatBody(msgs.toSeq, maxTokens(ts, cfg.thinking), seed, cfg.thinking)
      body("tools") = toolDefs
      val r = cfg.llm.chat(body)
      last = summary(r, (System.nanoTime - t0) / 1e9)
      val msg = r("choices")(0)("message")
      val calls = msg.obj.get("tool_calls").filterNot(_.isNull).map(_.arr.toList).getOrElse(Nil)
      val echo = ujson.Obj("role" -> "assistant", "content" -> msg.obj.get("content").filterNot(_.isNull).fold("")(_.str))
      if calls.nonEmpty then echo("tool_calls") = ujson.Arr.from(calls)
      msgs += echo
      if calls.isEmpty then done = true
      for c <- calls do {
        val name = c("function")("name").str
        val args = scala.util.Try(ujson.read(c("function")("arguments").str)).getOrElse(ujson.Obj())
        def arg(k: String) = args.obj.get(k).flatMap(_.strOpt).getOrElse("")
        val result = name match {
          case "read_file" =>
            files.get(fileName(arg("path"))).getOrElse(s"error: no such file: ${arg("path")}")
          case "write_file" =>
            files = files.updated(fileName(arg("path")), arg("content"))
            "ok"
          case "run" =>
            val res = runTests(cfg.sandbox, files, ts.compileTimeoutS)
            val text = (res.out + "\n" + res.err).linesIterator.toList.takeRight(60).mkString("\n")
            s"(ran the project's tests; exit code ${res.exit})\n$text"
          case other => s"error: unknown tool $other"
        }
        trace.arr += ujson.Obj("turn" -> turns, "tool" -> name, "path" -> fileName(arg("path")), "command" -> arg("command"))
        msgs += ujson.Obj("role" -> "tool", "tool_call_id" -> c.obj.get("id").fold("")(_.str), "content" -> result)
      }
    }
    last("turns") = turns
    last("trace") = trace
    last("files") = ujson.Obj.from(files.map((n, c) => n -> ujson.Str(c)))
    last
  }

  // ---- long prompts ----

  /** Pure: files of the corpus concatenated, each with a header line, cycling until `chars`;
    * the needle line is put at the given depth. Returns the text and the first file's name. */
  def corpusText(files: List[(String, String)], chars: Int, needle: String, depth: Double): (text: String, first: String) = {
    require(files.nonEmpty, "empty corpus")
    val sb = StringBuilder() // local buffer, built once
    val it = Iterator.continually(files).flatten
    while sb.length < chars do {
      val (n, c) = it.next()
      sb.append(s"=== file: $n ===\n$c\n")
    }
    val text = sb.toString.take(chars)
    val cut = text.lastIndexOf('\n', (text.length * depth).toInt) + 1
    (text = text.substring(0, cut) + needle + "\n" + text.substring(cut), first = files.head._1)
  }

  def corpusFiles(root: os.Path, exts: List[String]): List[(String, String)] =
    os.walk(root, skip = p => p.last.startsWith(".") || p.last == "target")
      .filter(p => os.isFile(p) && exts.contains(p.ext))
      .sortBy(_.relativeTo(root).toString)
      .map(p => (p.relativeTo(root).toString, os.read(p)))
      .toList

  def longPrompts(cfg: Config, ts: TaskSet): Unit = cfg.corpus.foreach { root =>
    val files = corpusFiles(root, ts.corpusExtensions)
    for lp <- ts.longPrompts if cfg.only.isEmpty || cfg.only(lp.id) do {
      val target = Answers.longFile(cfg.out, lp.id)
      if !os.exists(target) then {
        // ~3.5 characters per token for code and markdown; the real count is saved (prompt_tokens)
        val (text, first) = corpusText(files, (lp.targetTokens * 3.5).toInt, lp.needle, lp.depth)
        val turn1 = List(Llm.message("system", ts.system), Llm.message("user", s"$text\n\n${lp.question}"))
        val saved =
          try {
            val a = cfg.llm.stream(cfg.llm.chatBody(turn1, 256, 1, thinking = false))
            val q2 = "Which file comes first in the text above?"
            val turn2 = turn1 ++ List(Llm.message("assistant", a.text), Llm.message("user", q2))
            val b = cfg.llm.stream(cfg.llm.chatBody(turn2, 256, 1, thinking = false))
            ujson.Obj(
              "id" -> lp.id, "prompt_tokens" -> a.promptTokens,
              "turn1" -> ujson.Obj("ttft_s" -> a.ttftS, "total_s" -> a.totalS, "text" -> a.text,
                "correct" -> a.text.contains(lp.answer)),
              "turn2" -> ujson.Obj("ttft_s" -> b.ttftS, "total_s" -> b.totalS, "text" -> b.text,
                "correct" -> b.text.contains(first), "expected" -> first),
            )
          } catch { case e: Exception => ujson.Obj("id" -> lp.id, "error" -> e.toString) }
        Answers.write(target, saved)
        println(s"[quality] long ${lp.id} ${saved.obj.get("error").fold("ok")(_ => "ERROR")}")
      }
    }
  }

  // ---- everything ----

  def run(cfg: Config, ts: TaskSet): Unit = {
    val jobs = for
      task <- ts.tasks if cfg.only.isEmpty || cfg.only(task.id)
      level <- task.levels
      k <- 1 to cfg.answers
    yield (task, level, k)
    println(s"[quality] ${ts.name}: ${jobs.size} answers, label ${cfg.label}, thinking ${cfg.thinking}, ${cfg.parallel} in parallel")
    val pool = Executors.newFixedThreadPool(cfg.parallel)
    given ExecutionContext = ExecutionContext.fromExecutor(pool)
    val t0 = System.nanoTime
    try {
      val all = Future.traverse(jobs)((t, l, k) => Future(answerOne(cfg, ts, t, l, k)))
      Await.result(all, Duration.Inf)
    } finally pool.shutdown()
    println(f"[quality] answers done in ${(System.nanoTime - t0) / 1e9}%.0f s")
    longPrompts(cfg, ts)
    Answers.write(cfg.out / "run.json", ujson.Obj("label" -> cfg.label, "thinking" -> cfg.thinking,
      "answers" -> cfg.answers, "tasks" -> ujson.Arr.from(ts.tasks.map(_.id)), "finished" -> java.time.Instant.now.toString))
  }
}
