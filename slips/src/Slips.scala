import language.experimental.safe

/** Pure rules for the paper slips: from the rows of keys.csv and a LaTeX text to a document with one
  * sheet for each student. Messages name rows and ids, never keys. Compiled in safe mode: no effects.
  */
object Slips {

  type Student = (id: Keys.Name, key: String)

  val CsvHeader = "id,key"

  /** The rows of the file that `api-key new-students` prints. A mistyped key is found here, before
    * it is on paper.
    */
  def parseCsv(text: String): Either[String, List[Student]] =
    val lines = text.linesIterator.map(_.trim).zipWithIndex.map((l, i) => (line = l, nr = i + 1)).filter(_.line.nonEmpty).toList
    if !lines.headOption.exists(_.line == CsvHeader) then Left(s"the first line should be $CsvHeader")
    else
      val rows = lines.tail.map(l => parseRow(l.line, l.nr))
      val students = rows.collect { case Right(s) => s }
      rows.collectFirst { case Left(m) => m }
        .orElse(Option.when(students.isEmpty)("there are no keys"))
        .orElse(repeated(students.map(_.id)).map(id => s"the id $id is there twice"))
        .orElse(repeated(students.map(_.key)).map(k => s"two ids have the same key: ${students.filter(_.key == k).map(_.id).mkString(", ")}"))
        .toLeft(students)

  private def parseRow(line: String, nr: Int): Either[String, Student] =
    line.split(",", -1).toList match
      case List(id, key) =>
        for
          n <- Keys.checkName(id).left.map(m => s"line $nr: $m")
          _ <- Either.cond(Keys.kindOf(key).contains(Keys.Kind.Api), (), s"line $nr: the key of $id is not an API key")
          _ <- Keys.canonical(key).left.map(m => s"line $nr: the key of $id is mistyped: $m")
        yield (id = n, key = key)
      case fields => Left(s"line $nr: expected an id and a key, got ${fields.size} fields")

  private def repeated(values: List[String]): Option[String] = values.diff(values.distinct).headOption

  private val Placeholder = "@[a-z]+@".r
  private val Needed = List("@id@", "@key@", "@url@", "@contact@", "@course@", "@until@")

  /** At the beginning of a line, so that a comment can mention them. */
  private val (begin, end) = ("\n\\begin{document}", "\n\\end{document}")

  /** A LaTeX file: what comes before the students, what is repeated for each, and what comes after. */
  type Template = (before: String, each: String, after: String)

  /** The text must say all that a student needs, and have no misspelled placeholder. */
  def parseTemplate(text: String): Either[String, Template] =
    val (from, to) = (text.indexOf(begin), text.lastIndexOf(end))
    if from < 0 || to < from then Left(s"it should be a LaTeX file with ${begin.trim} and ${end.trim}, each first on a line")
    else
      val each = text.slice(from + begin.length, to)
      val found = Placeholder.findAllIn(each).toList
      found.find(!Needed.contains(_)).map(p => s"unknown $p; there are ${Needed.mkString(", ")}")
        .orElse(Needed.find(!found.contains(_)).map(p => s"$p is missing"))
        .toLeft((before = text.take(from + begin.length), each = each, after = text.drop(to)))

  /** Only HTTPS, since the key is sent with each request. */
  def checkUrl(url: String): Either[String, String] =
    if "https://[A-Za-z0-9.-]+(:[0-9]+)?/[A-Za-z0-9./_-]*v1".r.matches(url) then Right(url)
    else Left(s"the address should be like https://<public-host>/modlypass/v1; got '$url'")

  def checkCourse(page: String): Either[String, String] =
    if "https?://[A-Za-z0-9.-]+(:[0-9]+)?(/[A-Za-z0-9./_~-]*)?".r.matches(page) then Right(page)
    else Left(s"the course page should be a web address; got '$page'")

  def checkContact(mail: String): Either[String, String] =
    if "[A-Za-z0-9._+-]+@[A-Za-z0-9-]+(\\.[A-Za-z0-9-]+)+".r.matches(mail) then Right(mail)
    else Left(s"the contact should be an e-mail address; got '$mail'")

  /** Two-sided printing: the next student begins on a new sheet, also if a text has become longer
    * than two pages. Otherwise one student's key could be on the back of another's sheet.
    */
  private val newSheet = "\\clearpage\\ifodd\\value{page}\\else\\hbox{}\\newpage\\fi\n"

  /** The values are put in as they are: the checks above let through nothing that LaTeX could take
    * for a command, but an underscore needs \detokenize or verbatim around it.
    */
  def document(template: Template, url: String, contact: String, course: String, until: String,
      students: List[Student]): String =
    val sheets = students.map { s =>
      val values = Map("@id@" -> s.id, "@key@" -> s.key, "@url@" -> url, "@contact@" -> contact, "@course@" -> course, "@until@" -> until)
      Placeholder.replaceAllIn(template.each, m => scala.util.matching.Regex.quoteReplacement(values(m.matched)))
    }
    template.before + sheets.mkString(newSheet) + template.after
}
