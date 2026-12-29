import java.nio.file.{Files, Path, StandardCopyOption}
import java.nio.file.attribute.PosixFilePermissions

@main def runSlips(args: String*): Unit =
  SlipFiles.run(args) match
    case Right(lines) => lines.foreach(println)
    case Left(message) =>
      Console.err.println(message)
      sys.exit(1)

/** The effects: reads the keys and the text, and writes the document beside the keys. */
object SlipFiles {

  val usage: String =
    """usage: scala run slips -- KEYS.csv TEXT.tex URL CONTACT COURSE
      |  KEYS.csv  what `api-key new-students N` printed (id,key), readable only by you
      |  TEXT.tex  what a student gets, with @id@, @key@, @url@, @contact@ and @course@: slips/slip-sv.tex or your own
      |  URL       the address for the students' coding agents: https://<public-host>/modlypass/v1
      |  CONTACT   the e-mail address for a student who has lost a key
      |  COURSE    the address of the course's web page
      |Writes slips.tex beside KEYS.csv, one sheet for each student. Make a PDF of it with pdflatex.""".stripMargin

  private def read(file: Path): Either[String, String] =
    try Right(Files.readString(file))
    catch case e: java.io.IOException => Left(s"cannot read $file (${e.getClass.getSimpleName})")

  private def checkPrivate(file: Path): Either[String, Unit] =
    try
      Either.cond(Keys.ownerOnly(PosixFilePermissions.toString(Files.getPosixFilePermissions(file))), (),
        s"$file can be read or changed by others; run: chmod 600 $file")
    catch case e: java.io.IOException => Left(s"cannot read $file (${e.getClass.getSimpleName})")

  /** Readable only by the owner from the start, and moved into place when it is complete. */
  private def writePrivate(file: Path, text: String): Either[String, Unit] =
    try
      val tmp = Files.createTempFile(file.getParent, ".slips-", ".tmp",
        PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")))
      Files.writeString(tmp, text)
      Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
      Right(())
    catch case e: java.io.IOException => Left(s"cannot write $file (${e.getClass.getSimpleName})")

  def run(args: Seq[String]): Either[String, List[String]] =
    args match
      case Seq(keys, text, url, contact, course) =>
        val (keysFile, textFile) = (Path.of(keys).toAbsolutePath, Path.of(text))
        val out = keysFile.resolveSibling("slips.tex")
        for
          address <- Slips.checkUrl(url)
          mail <- Slips.checkContact(contact)
          page <- Slips.checkCourse(course)
          _ <- checkPrivate(keysFile)
          csv <- read(keysFile)
          students <- Slips.parseCsv(csv).left.map(m => s"$keysFile: $m")
          raw <- read(textFile)
          template <- Slips.parseTemplate(raw).left.map(m => s"$textFile: $m")
          _ <- writePrivate(out, Slips.document(template, address, mail, page, students))
        yield List(
          s"${students.size} sheet(s), ${students.head.id} to ${students.last.id}: $out",
          s"Next: cd ${out.getParent} && (umask 077; pdflatex slips.tex)",
          "Print two-sided. Then delete keys.csv and every file whose name begins with slips: they hold the keys.")
      case _ => Left(usage)
}
