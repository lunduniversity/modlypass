import language.experimental.safe

/** Pure rules for the secrets the gateway accepts: worker keys (iteration 2) and API keys
  * (iteration 3). A key is a random secret with a prefix per kind; the gateway stores only its
  * SHA-256 hash. "Token" is kept for model tokens. Random generation, hashing and the file live
  * in the gateway's KeyStore. This file is compiled in safe mode: no effects, no mutation.
  */
object Keys {

  /** What a key may be used for. The prefix makes a leaked key easy to recognise. */
  enum Kind(val prefix: String, val label: String) {
    case Worker extends Kind("mpw_", "worker")
    case Api extends Kind("mpk_", "api")
    case Admin extends Kind("mpa_", "admin")
  }

  type Name = String
  /** SHA-256 of the key as 64 lowercase hexadecimal digits. */
  type HashHex = String

  /** One key that has been made. A name keeps all its keys, but at most one of them is active: the
    * others are revoked, and stay here only to tell which keys the name has had.
    */
  case class Entry(kind: Kind, name: Name, hash: HashHex, created: String, revoked: Option[String] = None):
    def isActive: Boolean = revoked.isEmpty

  val Header = "# modlypass key store: kind, name, SHA-256 of the key, created; tab-separated. Hashes only, never keys."

  /** A revoked key is written as a comment with the time last. So a gateway from before this was
    * added can still read the file, and skips the key instead of accepting it.
    */
  private val RevokedMark = "#revoked\t"

  def kindOf(key: String): Option[Kind] = Kind.values.find(k => key.startsWith(k.prefix))

  def kindByLabel(label: String): Option[Kind] = Kind.values.find(_.label == label)

  private val NamePattern = "[a-z0-9][a-z0-9._-]{0,39}".r
  private val HashPattern = "[0-9a-f]{64}".r

  def checkName(name: String): Either[String, Name] =
    if NamePattern.matches(name) then Right(name)
    else Left(s"a key name is 1 to 40 of a-z, 0-9, '.', '_', '-', starting with a letter or digit; got '$name'")

  def formatLine(e: Entry): String =
    val fields = s"${e.kind.label}\t${e.name}\t${e.hash}\t${e.created}"
    e.revoked.fold(fields)(at => s"$RevokedMark$fields\t$at")

  def parseLine(line: String, lineNo: Int): Either[String, Entry] =
    if line.startsWith(RevokedMark) then
      val fields = line.stripPrefix(RevokedMark)
      val lastTab = fields.lastIndexOf('\t')
      if lastTab < 0 then Left(s"line $lineNo: a revoked key without a time")
      else parseActive(fields.take(lastTab), lineNo).map(_.copy(revoked = Some(fields.drop(lastTab + 1))))
    else parseActive(line, lineNo)

  private def parseActive(line: String, lineNo: Int): Either[String, Entry] =
    line.split("\t", -1).toList match
      case List(label, name, hash, created) =>
        for
          kind <- kindByLabel(label).toRight(s"line $lineNo: unknown kind '$label'")
          n <- checkName(name).left.map(m => s"line $lineNo: $m")
          h <- Either.cond(HashPattern.matches(hash), hash, s"line $lineNo: not a SHA-256 hash")
        yield Entry(kind, n, h, created)
      case fields => Left(s"line $lineNo: expected 4 tab-separated fields, got ${fields.size}")

  /** Blank lines and comments are skipped. Two active keys with the same name are an error. */
  def parse(text: String): Either[String, List[Entry]] =
    val numbered = text.linesIterator.toList.zipWithIndex.map((l, i) => (l.trim, i + 1))
    val parsed = numbered.collect { case (l, n) if l.startsWith(RevokedMark) || (l.nonEmpty && !l.startsWith("#")) => parseLine(l, n) }
    parsed.collectFirst { case Left(m) => m } match
      case Some(m) => Left(m)
      case None =>
        val entries = parsed.collect { case Right(e) => e }
        val dup = entries.filter(_.isActive).groupBy(e => (e.kind, e.name)).collectFirst { case ((k, n), es) if es.size > 1 => s"${k.label} key '$n' appears ${es.size} times" }
        dup.toLeft(entries)

  def render(entries: List[Entry]): String = (Header :: entries.map(formatLine)).mkString("", "\n", "\n")

  private def hasActive(entries: List[Entry], kind: Kind, name: Name): Boolean =
    entries.exists(e => e.isActive && e.kind == kind && e.name == name)

  def add(entries: List[Entry], e: Entry): Either[String, List[Entry]] =
    if hasActive(entries, e.kind, e.name) then Left(s"a ${e.kind.label} key named '${e.name}' already exists")
    else Right(entries :+ e)

  def revoke(entries: List[Entry], kind: Kind, name: Name, at: String): Either[String, List[Entry]] =
    if !hasActive(entries, kind, name) then Left(s"no active ${kind.label} key named '$name'")
    else Right(entries.map(e => if e.isActive && e.kind == kind && e.name == name then e.copy(revoked = Some(at)) else e))

  /** Every active key that fits is revoked; the others are left as they are. */
  def revokeWhere(entries: List[Entry], at: String)(fits: Entry => Boolean): List[Entry] =
    entries.map(e => if e.isActive && fits(e) then e.copy(revoked = Some(at)) else e)

  /** A new key for a name that has one; the old key stops working. A name whose key is revoked is
    * refused, since that may have been done on purpose: it gets a key again only with `add`.
    */
  def rotate(entries: List[Entry], e: Entry): Either[String, List[Entry]] =
    revoke(entries, e.kind, e.name, e.created).flatMap(add(_, e))

  private val StudentId = "s([0-9]{1,6})".r

  /** An API key made for a student, told by its id. Teachers and assistants have other names. */
  def isStudent(e: Entry): Boolean = e.kind == Kind.Api && StudentId.matches(e.name)

  /** The next ids for students: s001, s002 and so on. A number is never used again, also when its
    * key is revoked, so an id in a list or in the usage log always means the same student.
    */
  def nextStudentIds(entries: List[Entry], n: Int): List[Name] =
    val used = entries.filter(_.kind == Kind.Api).map(_.name).collect { case StudentId(nr) => nr.toInt }
    val last = used.maxOption.getOrElse(0)
    List.tabulate(n)(i => f"s${last + 1 + i}%03d")

  /** A key file may be read and written by its owner only, as with ssh keys. `perms` is the
    * nine-character form such as "rw-------".
    */
  def ownerOnly(perms: String): Boolean =
    perms.length == 9 && perms.drop(2).forall(_ == '-') && perms.take(2).forall(c => c == 'r' || c == 'w' || c == '-')

  /** Equal hashes, comparing every character, so the time taken does not tell how much matched. */
  def sameHash(a: HashHex, b: HashHex): Boolean =
    a.length == b.length && a.indices.foldLeft(0)((acc, i) => acc | (a(i) ^ b(i))) == 0

  /** The active entry of this kind whose hash matches. Every such entry is compared. */
  def find(entries: List[Entry], kind: Kind, hash: HashHex): Option[Entry] =
    entries.filter(e => e.isActive && e.kind == kind).foldLeft(Option.empty[Entry]) { (found, e) =>
      if sameHash(e.hash, hash) && found.isEmpty then Some(e) else found
    }

  // ---------- short API keys, to be typed from paper ----------

  /** Crockford's base32: digits and capitals without I, L, O and U, which are easy to misread. */
  private val Digits = "0123456789ABCDEFGHJKMNPQRSTVWXYZ"
  private val NbrOfDigits = 16
  /** How many random bits a short key has: enough also if the hashes leak. */
  val ShortKeyBits = 80

  /** Finds every single wrong character, and every swap of two neighbours. */
  private def checkOf(digits: String): Int = digits.foldLeft(0)((acc, c) => (acc * 32 + Digits.indexOf(c)) % 37)

  /** A key with 16 digits in groups of four and last a check, `mpk_7K3D-9QXA-...`. None if the
    * check has no character of its own (5 of 37 numbers): then take another random number.
    */
  def shortKey(random: BigInt): Option[String] =
    val digits = List.tabulate(NbrOfDigits)(i => Digits((random >> (5 * (NbrOfDigits - 1 - i)) & 31).toInt)).mkString
    Digits.lift(checkOf(digits)).map(check => Kind.Api.prefix + digits.grouped(4).mkString("-") + s"-$check")

  /** A key as it is hashed. A short key may be typed with small letters, with or without dashes,
    * and with O for 0 and I or L for 1. All other keys are left as they are. Left: a short key with
    * a typing error.
    */
  def canonical(key: String): Either[String, String] =
    val typed = key.stripPrefix(Kind.Api.prefix).filterNot(_ == '-').map(_.toUpper).map {
      case 'O' => '0'
      case 'I' | 'L' => '1'
      case c => c
    }
    if !key.startsWith(Kind.Api.prefix) || typed.length > NbrOfDigits + 4 then Right(key)
    else if typed.length != NbrOfDigits + 1 then Left(s"it should have ${NbrOfDigits + 1} characters after ${Kind.Api.prefix}, not counting the dashes")
    else if !typed.forall(Digits.contains(_)) || Digits.indexOf(typed.last) != checkOf(typed.init) then Left("it has a wrong character")
    else Right(Kind.Api.prefix + typed)
}
