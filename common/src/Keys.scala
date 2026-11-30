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

  case class Entry(kind: Kind, name: Name, hash: HashHex, created: String)

  val Header = "# modlypass key store: kind, name, SHA-256 of the key, created; tab-separated. Hashes only, never keys."

  def kindOf(key: String): Option[Kind] = Kind.values.find(k => key.startsWith(k.prefix))

  def kindByLabel(label: String): Option[Kind] = Kind.values.find(_.label == label)

  private val NamePattern = "[a-z0-9][a-z0-9._-]{0,39}".r
  private val HashPattern = "[0-9a-f]{64}".r

  def checkName(name: String): Either[String, Name] =
    if NamePattern.matches(name) then Right(name)
    else Left(s"a key name is 1 to 40 of a-z, 0-9, '.', '_', '-', starting with a letter or digit; got '$name'")

  def formatLine(e: Entry): String = s"${e.kind.label}\t${e.name}\t${e.hash}\t${e.created}"

  def parseLine(line: String, lineNo: Int): Either[String, Entry] =
    line.split("\t", -1).toList match
      case List(label, name, hash, created) =>
        for
          kind <- kindByLabel(label).toRight(s"line $lineNo: unknown kind '$label'")
          n <- checkName(name).left.map(m => s"line $lineNo: $m")
          h <- Either.cond(HashPattern.matches(hash), hash, s"line $lineNo: not a SHA-256 hash")
        yield Entry(kind, n, h, created)
      case fields => Left(s"line $lineNo: expected 4 tab-separated fields, got ${fields.size}")

  /** Blank lines and lines starting with # are skipped. Duplicates are an error. */
  def parse(text: String): Either[String, List[Entry]] =
    val numbered = text.linesIterator.toList.zipWithIndex.map((l, i) => (l.trim, i + 1))
    val parsed = numbered.collect { case (l, n) if l.nonEmpty && !l.startsWith("#") => parseLine(l, n) }
    parsed.collectFirst { case Left(m) => m } match
      case Some(m) => Left(m)
      case None =>
        val entries = parsed.collect { case Right(e) => e }
        val dup = entries.groupBy(e => (e.kind, e.name)).collectFirst { case ((k, n), es) if es.size > 1 => s"${k.label} key '$n' appears ${es.size} times" }
        dup.toLeft(entries)

  def render(entries: List[Entry]): String = (Header :: entries.map(formatLine)).mkString("", "\n", "\n")

  def add(entries: List[Entry], e: Entry): Either[String, List[Entry]] =
    if entries.exists(x => x.kind == e.kind && x.name == e.name) then Left(s"a ${e.kind.label} key named '${e.name}' already exists")
    else Right(entries :+ e)

  def revoke(entries: List[Entry], kind: Kind, name: Name): Either[String, List[Entry]] =
    val (gone, kept) = entries.partition(e => e.kind == kind && e.name == name)
    if gone.isEmpty then Left(s"no ${kind.label} key named '$name'") else Right(kept)

  /** A key file may be read and written by its owner only, as with ssh keys. `perms` is the
    * nine-character form such as "rw-------".
    */
  def ownerOnly(perms: String): Boolean =
    perms.length == 9 && perms.drop(2).forall(_ == '-') && perms.take(2).forall(c => c == 'r' || c == 'w' || c == '-')

  /** Equal hashes, comparing every character, so the time taken does not tell how much matched. */
  def sameHash(a: HashHex, b: HashHex): Boolean =
    a.length == b.length && a.indices.foldLeft(0)((acc, i) => acc | (a(i) ^ b(i))) == 0

  /** The entry of this kind whose hash matches. Every entry of the kind is compared. */
  def find(entries: List[Entry], kind: Kind, hash: HashHex): Option[Entry] =
    entries.filter(_.kind == kind).foldLeft(Option.empty[Entry]) { (found, e) =>
      if sameHash(e.hash, hash) && found.isEmpty then Some(e) else found
    }
}
