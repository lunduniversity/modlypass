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

  // ---- dependencies, fetched before model code runs without network ----

  private val DepLine =
    """^\s*//>\s*using\s+(test\.)?(?:dep|deps|dependency|dependencies)\s+(.+?)\s*$""".r
  private val ScalaLine = """^\s*//>\s*using\s+scala\s+"?([0-9][0-9A-Za-z.\-]*)"?\s*$""".r
  /** A plain coordinate: org, name and version, with : or :: (or :::), nothing else (no url=). */
  private val Coordinate = """[A-Za-z0-9_.\-]+:{1,3}[A-Za-z0-9_.\-]+:{1,2}[A-Za-z0-9_.\-]+""".r

  /** Pure: a source file with only the dependency directives of the given sources (and their Scala
    * version), for fetching the declared jars with network while no model code is compiled or run.
    * Only `dep` and `test.dep` lines with plain coordinates are kept; everything else is dropped
    * (`plugin`, which would run code during compilation, `repository`, coordinates with `url=`).
    * None if no source declares a dependency. */
  def prefetchSource(sources: Seq[String]): Option[String] = {
    val lines = sources.flatMap(_.linesIterator)
    val deps = lines.flatMap {
      case DepLine(test, values) =>
        // a comma between values is a separator; a comma inside a value starts parameters
        // (url=...), so such a value is dropped whole, not cut down to a plain coordinate
        values.split("""\s+""").map(_.stripSuffix(",").stripPrefix("\"").stripSuffix("\""))
          .filter(Coordinate.matches).map(c => s"//> using ${if test == null then "" else "test."}dep $c")
      case _ => Nil
    }.distinct
    val scala = lines.collectFirst { case ScalaLine(v) => s"//> using scala $v" }
    if deps.isEmpty then None else Some((scala.toList ++ deps).mkString("", "\n", "\n"))
  }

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
  def mentions(text: String, fs: List[PlanFeature]): List[String] = positions(text, fs).map(_._1)

  /** Pure: the features a text mentions with where each is first mentioned, in text order. */
  def positions(text: String, fs: List[PlanFeature]): List[(String, Int)] =
    fs.flatMap { f =>
      val kw = f.name.split("\\s+").head.toLowerCase.stripSuffix("s")
      val byKw = Some(text.toLowerCase.indexOf(kw)).filter(_ >= 0)
      val byId = s"""(?<![A-Za-z])${f.id}(?=\\s*[:),\\]–-]|\\s*$$)|\\(${f.id}\\b""".r.findFirstMatchIn(text).map(_.start)
      (byKw.toList ++ byId.toList).minOption.map(f.id -> _)
    }.sortBy(_._2)

  private val ListItem = """^\s*(?:[-*+]|\d+[.)])\s.*""".r

  /** Pure: the features one line of a release section puts in the release, so that features named
    * only in a reason ("requires B") do not count: in a table row the first cell that names
    * features; in a list item the first feature named; in any other line all features named. */
  def lineItems(line: String, fs: List[PlanFeature]): List[String] =
    if line.trim.startsWith("|") then
      line.split('|').iterator.map(positions(_, fs)).find(_.nonEmpty).fold(Nil)(_.map(_._1))
    else if ListItem.matches(line) then positions(line, fs).headOption.map(_._1).toList
    else positions(line, fs).map(_._1)

  /** Pure: the markdown heading level of a line (number of leading #), 0 if it is no heading. */
  def headingLevel(line: String): Int = {
    val n = line.takeWhile(_ == '#').length
    if n > 0 && line.drop(n).startsWith(" ") then n else 0
  }

  private val Rule = """^\s*(?:-{3,}|\*{3,}|_{3,})\s*$""".r
  private val LeftOut =
    """(?i)^\W*(?:features?\s+)?(?:deferred|not\s+(?:scheduled|included|planned)|unscheduled|excluded|left\s+out|backlog|postponed|dependency\s+check).*""".r

  /** Pure: a plan extracted from the answer: for each release, the features of the last line that
    * starts with "Release i" or "Ri" and mentions features; if no such line mentions any, the
    * items of its section (`lineItems`). A section ends at the next release heading, a markdown heading of the
    * same or a higher level (any heading if the release line is none), a rule (---), or a line
    * that starts a list of features left out (deferred, backlog, dependency check, ...).
    * Heuristic: the report asks for a human check. */
  def extractPlan(text: String, fs: List[PlanFeature], releases: Int): List[List[String]] = {
    val lines = text.linesIterator.toVector
    def heading(i: Int) = s"""(?i)^\\W*(?:release\\s*$i|r$i)\\b.*""".r
    def ends(level: Int)(line: String): Boolean = {
      val h = headingLevel(line)
      (1 to releases).exists(r => heading(r).matches(line)) ||
      (h > 0 && (level == 0 || h <= level)) || Rule.matches(line) || LeftOut.matches(line)
    }
    (1 to releases).toList.map { i =>
      val hs = lines.indices.filter(j => heading(i).matches(lines(j)))
      val inline = hs.reverse.map(j => mentions(lines(j), fs)).find(_.nonEmpty)
      inline.getOrElse {
        hs.lastOption.fold(Nil) { j =>
          val next = lines.indices.drop(j + 1).find(n => ends(headingLevel(lines(j)))(lines(n)))
          lines.slice(j + 1, next.getOrElse(lines.size)).toList.flatMap(lineItems(_, fs)).distinct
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
