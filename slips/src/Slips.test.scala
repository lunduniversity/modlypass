import java.nio.file.{Files, Path}
import java.nio.file.attribute.PosixFilePermissions

class SlipsTest extends munit.FunSuite {

  private val url = "https://host.example/modlypass"
  /** Keys that belong to nobody, each from a number. */
  private val keys = Iterator.from(1).map(i => BigInt(7).pow(28) * i).flatMap(Keys.shortKey).take(9).toList
  private val students = keys.zipWithIndex.map((k, i) => (id = f"s${i + 1}%03d", key = k))
  private val csv = ("id,key" :: students.map(s => s"${s.id},${s.key}")).mkString("", "\n", "\n")

  private val contact = "teacher_1@host.example"
  private val course = "https://course.example/~kim/krav_1/"
  private val until = "2999-01-31"
  private val text = "% from \\begin{document} to \\end{document}\n\\documentclass{article}\n\\begin{document}\n@id@ @key@ @url@ @contact@ @course@ @until@ 5$ \\x\n\\end{document}\n"
  private def count(s: String, part: String) = s.sliding(part.length).count(_ == part)

  test("the rows of keys.csv, also with Windows line ends") {
    assertEquals(Slips.parseCsv(csv), Right(students))
    assertEquals(Slips.parseCsv(csv.replace("\n", "\r\n")), Right(students))
  }

  test("a file that is wrong is refused, and the message has no key") {
    val (a, b) = (keys(0), keys(1))
    val swapped = a.dropRight(1) + (if a.last == '7' then '8' else '7')
    for (bad, part) <- List(
        "" -> "first line",
        s"s001,$a" -> "first line",
        "id,key\n" -> "no keys",
        s"id,key\ns001,$a,Kim" -> "line 2: expected",
        s"id,key\ns001,$a\ns001,$b" -> "s001 is there twice",
        s"id,key\ns001,$a\ns002,$a" -> "same key: s001, s002",
        s"id,key\ns001,$swapped" -> "line 2: the key of s001 is mistyped",
        s"id,key\ns001,${a.replace("mpk_", "mpw_")}" -> "not an API key") do
      val message = Slips.parseCsv(bad).left.toOption.getOrElse(fail(s"accepted: $part"))
      assert(message.contains(part), message)
      for k <- List(a, b, swapped) do assert(!message.contains(k.drop(4)), "a key in a message")
  }

  test("a text is LaTeX with id, key, address and contact, and no other placeholder") {
    assert(Slips.parseTemplate(text).isRight)
    assertEquals(Slips.parseTemplate(text.replace("@key@", "")), Left("@key@ is missing"))
    assert(Slips.parseTemplate(text.replace("@id@", "@id@ @name@")).left.exists(_.contains("@name@")))
    assert(Slips.parseTemplate("@id@ @key@ @url@ @contact@ @course@ @until@").left.exists(_.contains("LaTeX")))
  }

  test("only an https address, and an e-mail address, with nothing that LaTeX could run") {
    assert(Slips.checkUrl(url).isRight)
    for bad <- List("http://host.example/modlypass", "https://<public-host>/modlypass", "https://host.example/modlypass/v1", course, "") do
      assert(Slips.checkUrl(bad).isLeft, bad)
    for good <- List(course, "https://course.example") do assert(Slips.checkCourse(good).isRight, good)
    for bad <- List("course.example", "https://c.example/\\x", "https://c.example/{a}", "") do assert(Slips.checkCourse(bad).isLeft, bad)
    assert(Slips.checkContact(contact).isRight)
    for bad <- List("teacher", "a@b", "a@b.se\\x", "a b@c.se", "") do assert(Slips.checkContact(bad).isLeft, bad)
  }

  test("the last day is a real date that has not passed") {
    val today = java.time.LocalDate.of(2027, 1, 18)
    for good <- List("2027-01-18", "2027-03-19") do assertEquals(SlipFiles.checkUntil(good, today), Right(good))
    for bad <- List("2027-01-17", "2027-02-30", "19 mars", "") do assert(SlipFiles.checkUntil(bad, today).isLeft, bad)
  }

  test("each student gets one sheet, with their own key only") {
    val template = Slips.parseTemplate(text).toOption.get
    val tex = Slips.document(template, url, contact, course, until, students)
    for s <- students do assertEquals(count(tex, s"${s.id} ${s.key} $url $contact $course $until 5$$ \\x"), 1)
    assertEquals(count(tex, "mpk_"), 9)
    assertEquals(count(tex, "\\clearpage"), 8)
    assertEquals(count(tex, "\n\\begin{document}"), 1)
    assert(tex.startsWith("% from") && tex.endsWith("\\end{document}\n"))
  }

  test("from files to a document that only the owner can read") {
    val dir = Files.createTempDirectory("slips-test")
    val file = Files.writeString(dir.resolve("keys.csv"), csv)
    def chmod(perms: String) = Files.setPosixFilePermissions(file, PosixFilePermissions.fromString(perms))
    val template = Files.writeString(dir.resolve("text.tex"), text)
    val args = Seq(file.toString, template.toString, url, contact, course, until)
    chmod("rw-r--r--")
    assert(SlipFiles.run(args).left.exists(_.contains("chmod 600")))
    chmod("rw-------")
    assert(SlipFiles.run(args).exists(_.head.startsWith("9 sheet(s), s001 to s009")))
    val out = dir.resolve("slips.tex")
    assertEquals(PosixFilePermissions.toString(Files.getPosixFilePermissions(out)), "rw-------")
    assert(SlipFiles.run(args.init).left.exists(_.startsWith("usage")))
    for f <- List(out, file, template, dir) do Files.delete(f)
  }

  test("the text that comes with modlypass can be used") {
    val f = Path.of("slips/slip-sv.tex")
    assume(Files.exists(f), s"run from the root of the repository to check $f")
    assert(Slips.parseTemplate(Files.readString(f)).isRight)
  }
}
