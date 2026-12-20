package quality

/** Pure scoring helpers: no files, no processes. */
object Score {

  /** Pure: style findings in compiling code (reported, not scored). */
  def styleFlags(code: String): List[String] = {
    val noComments = code.linesIterator.map(l => l.replaceAll("//.*$", "")).mkString("\n")
    List(
      "null" -> """\bnull\b""",
      "return" -> """\breturn\b""",
      "asInstanceOf" -> """\.asInstanceOf\b""",
      "old-if" -> """\bif\s*\(""",
      "main-named-main-or-run" -> """@main\s+def\s+(main|run)\b""",
    ).collect { case (name, re) if re.r.findFirstIn(noComments).isDefined => name }
  }

  /** Pure: the Scala version an answer pins with `//> using scala`, if any. */
  def scalaPin(code: String): Option[String] =
    """(?m)^\s*//>\s*using\s+scala\s+"?([0-9][^\s"]*)"?""".r.findFirstMatchIn(code).map(_.group(1))

  /** Pure: output lines without trailing spaces and without trailing empty lines. */
  def normalize(s: String): String =
    s.replace("\r\n", "\n").linesIterator.map(_.stripTrailing).toList.reverse.dropWhile(_.isEmpty).reverse.mkString("\n")

  /** Pure: munit results from scala-cli test output: (total, failed), summed over suites; None if
    * no suite finished (the tests did not compile or did not run). */
  def munitTotals(out: String): Option[(total: Int, failed: Int)] = {
    val Fin = """finished:\s*(\d+)\s+failed,\s*(\d+)\s+ignored,\s*(\d+)\s+total""".r
    val ms = Fin.findAllMatchIn(out).toList
    if ms.isEmpty then None
    else Some((total = ms.map(_.group(3).toInt).sum, failed = ms.map(_.group(1).toInt).sum))
  }

  // ---- reqT ----

  case class ReqtCounts(
      stakeholders: Int,
      goals: Int,
      features: Int,
      featuresHelpingGoal: Int,
      targetVerifiesGoal: Int,
      ids: List[String],
  ) {
    def helpsShare: Double = if features == 0 then 0.0 else featuresHelpingGoal.toDouble / features
    def camelShare: Double = if ids.isEmpty then 0.0 else ids.count(isCamel).toDouble / ids.size
  }

  def isCamel(id: String): Boolean = id.matches("[a-z][A-Za-z0-9]*")

  /** Pure: counts from the `Model(...)` that `tt parsereqt parse` prints. */
  def reqtCounts(model: String): ReqtCounts = {
    def ids(kind: String) = s"""Ent\\($kind,"([^"]*)"\\)""".r.findAllMatchIn(model).map(_.group(1)).toList.distinct
    val features = ids("Feature")
    val helping = """Rel\(Ent\(Feature,"([^"]*)"\),Helps,Model\((.*?)\)\)""".r.findAllMatchIn(model)
      .collect { case m if m.group(2).contains("Ent(Goal,") => m.group(1) }.toList.distinct
    val verifies = """Rel\(Ent\(Target,"[^"]*"\),Verifies,Model\((.*?)\)\)""".r.findAllMatchIn(model)
      .count(_.group(1).contains("Ent(Goal,"))
    val allIds = """Ent\([A-Za-z]+,"([^"]*)"\)""".r.findAllMatchIn(model).map(_.group(1)).toList.distinct
    ReqtCounts(ids("Stakeholder").size, ids("Goal").size, features.size, helping.count(features.contains), verifies, allIds)
  }

  // ---- release plans ----

  /** Pure: which features a piece of text mentions, by keyword (first word of the name) or by an id
    * that stands alone as a label, e.g. "A)", "(A", "A:", "A," or "A -". */
  def mentions(text: String, fs: List[PlanFeature]): List[String] =
    fs.filter { f =>
      val kw = f.name.split("\\s+").head.toLowerCase.stripSuffix("s")
      text.toLowerCase.contains(kw) ||
      s"""(?<![A-Za-z])${f.id}(?=\\s*[:),\\]–-]|\\s*$$)|\\(${f.id}\\b""".r.findFirstIn(text).isDefined
    }.map(_.id)

  /** Pure: a plan extracted from the answer: for each release, the features of the last line that
    * starts with "Release i" or "Ri" and mentions features; if no such line mentions any, the
    * lines up to the next release heading. Heuristic: the report asks for a human check. */
  def extractPlan(text: String, fs: List[PlanFeature], releases: Int): List[List[String]] = {
    val lines = text.linesIterator.toVector
    def heading(i: Int) = s"""(?i)^\\W*(?:release\\s*$i|r$i)\\b.*""".r
    (1 to releases).toList.map { i =>
      val hs = lines.indices.filter(j => heading(i).matches(lines(j)))
      val inline = hs.reverse.map(j => mentions(lines(j), fs)).find(_.nonEmpty)
      inline.getOrElse {
        hs.lastOption.fold(Nil) { j =>
          val next = lines.indices.drop(j + 1).find(n => (1 to releases).exists(r => heading(r).matches(lines(n))))
          mentions(lines.slice(j + 1, next.getOrElse(lines.size)).mkString("\n"), fs)
        }
      }
    }
  }

  case class PlanScore(capacityOk: Boolean, depsOk: Boolean, disjoint: Boolean, value: Double, share: Double)

  /** Pure: a plan against capacity, dependencies and the optimum (mean of the stakeholders' values). */
  def scorePlan(plan: List[List[String]], fs: List[PlanFeature], capacity: Int, optimum: Double): PlanScore = {
    val byId = fs.map(f => f.id -> f).toMap
    def mean(f: PlanFeature) = f.values.sum.toDouble / f.values.size
    val placed = plan.flatten
    val releaseOf = plan.zipWithIndex.flatMap((r, i) => r.map(_ -> i)).toMap
    val capacityOk = plan.forall(r => r.flatMap(byId.get).map(_.cost).sum <= capacity)
    val depsOk = placed.flatMap(byId.get).forall(f => f.requires.forall(d => releaseOf.get(d).exists(_ <= releaseOf(f.id))))
    val value = placed.distinct.flatMap(byId.get).map(mean).sum
    PlanScore(capacityOk, depsOk, placed.distinct.size == placed.size, value, if optimum > 0 then value / optimum else 0)
  }
}
