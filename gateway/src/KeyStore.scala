import java.nio.file.{Files, Path, StandardCopyOption}
import java.nio.file.attribute.{PosixFilePermission, PosixFilePermissions}
import Keys.{Entry, Kind}

/** The gateway's key store: one file with the hashes of all worker keys and API keys, and the
  * admin commands that create, list and revoke keys. The rules are in Keys (pure, safe mode);
  * this object does the effects: random numbers, hashing, the file.
  */
object KeyStore {

  val defaultFile: Path = Path.of(System.getProperty("user.home"), ".config", "modlypass", "keys")

  private val random = java.security.SecureRandom()

  private def randomBytes(n: Int): Array[Byte] =
    val bytes = new Array[Byte](n)
    random.nextBytes(bytes)
    bytes

  /** A new key: for the API a short one that can be typed from paper, for the other kinds the
    * prefix and 32 random bytes as URL-safe base64.
    */
  def newKey(kind: Kind): String = kind match
    case Kind.Api =>
      Iterator.continually(Keys.shortKey(BigInt(1, randomBytes(Keys.ShortKeyBits / 8)))).flatten.next()
    case _ => kind.prefix + java.util.Base64.getUrlEncoder.withoutPadding.encodeToString(randomBytes(32))

  def sha256Hex(key: String): Keys.HashHex =
    java.security.MessageDigest.getInstance("SHA-256")
      .digest(key.getBytes(java.nio.charset.StandardCharsets.UTF_8))
      .map(b => f"${b & 0xff}%02x").mkString

  /** The hash that is stored for a key, the same however a short key is typed. Left: a typing error. */
  def hashOf(key: String): Either[String, Keys.HashHex] = Keys.canonical(key).map(sha256Hex)

  private def now(): String = java.time.Instant.now().truncatedTo(java.time.temporal.ChronoUnit.SECONDS).toString

  /** A new key and its entry for the store. */
  private def make(kind: Kind, name: Keys.Name): Either[String, (key: String, entry: Entry)] =
    val key = newKey(kind)
    hashOf(key).map(hash => (key = key, entry = Entry(kind, name, hash, now())))

  private val ownerOnly = PosixFilePermissions.fromString("rw-------")

  /** Pure: a key file must not be readable or writable by anyone but its owner, as with ssh keys. */
  def tooOpen(perms: Set[PosixFilePermission]): Boolean =
    perms.exists(p => !Set(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE).contains(p))

  /** All entries; a missing file is an empty store. Refuses a file that others can read. */
  def load(file: Path): Either[String, List[Entry]] =
    if !Files.exists(file) then Right(Nil)
    else
      try
        import scala.jdk.CollectionConverters.*
        val perms = Files.getPosixFilePermissions(file).asScala.toSet
        if tooOpen(perms) then Left(s"$file can be read or changed by others; run: chmod 600 $file")
        else Keys.parse(Files.readString(file)).left.map(m => s"$file: $m")
      catch case e: java.io.IOException => Left(s"cannot read $file: ${e.getMessage}")

  /** Write the whole store at once: a new file readable only by the owner, then moved into place,
    * so a gateway reading at the same time sees either the old or the new store.
    */
  def save(file: Path, entries: List[Entry]): Either[String, Unit] =
    try
      Files.createDirectories(file.getParent)
      val tmp = Files.createTempFile(file.getParent, ".keys-", ".tmp", PosixFilePermissions.asFileAttribute(ownerOnly))
      Files.writeString(tmp, Keys.render(entries))
      Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
      Right(())
    catch case e: java.io.IOException => Left(s"cannot write $file: ${e.getMessage}")

  /** Change the store with nobody else changing it: the key commands run as separate programs, and
    * without this a key made during revoke-all could bring the revoked ones back. The lock is on a
    * file of its own, since the store itself is replaced at each change. Readers need no lock.
    */
  private def exclusively[A](file: Path)(change: => Either[String, A]): Either[String, A] = synchronized {
    try
      Files.createDirectories(file.getParent)
      val lockFile = file.resolveSibling(s"${file.getFileName}.lock")
      scala.util.Using.resource(java.nio.channels.FileChannel.open(lockFile,
        java.util.Set.of(java.nio.file.StandardOpenOption.CREATE, java.nio.file.StandardOpenOption.WRITE),
        PosixFilePermissions.asFileAttribute(ownerOnly))) { channel =>
        channel.lock() // until the channel is closed
        change
      }
    catch case e: java.io.IOException => Left(s"cannot lock $file: ${e.getMessage}")
  }

  /** Create a key and store its hash; the key itself is returned once and never stored. */
  def create(file: Path, kind: Kind, name: String): Either[String, String] = exclusively(file) {
    for
      n <- Keys.checkName(name)
      entries <- load(file)
      made <- make(kind, n)
      updated <- Keys.add(entries, made.entry)
      _ <- save(file, updated)
    yield made.key
  }

  /** A new key for a name that has one. The old key stops working, and its hash is kept as revoked. */
  def rotate(file: Path, kind: Kind, name: String): Either[String, String] = exclusively(file) {
    for
      entries <- load(file)
      made <- make(kind, name)
      updated <- Keys.rotate(entries, made.entry)
      _ <- save(file, updated)
    yield made.key
  }

  /** API keys for n new students, with the next free ids. All are saved, or none. */
  def createStudents(file: Path, n: Int): Either[String, List[(id: Keys.Name, key: String)]] = exclusively(file) {
    for
      entries <- load(file)
      (updated, students) <- Keys.nextStudentIds(entries, n)
        .foldLeft[Either[String, (List[Entry], List[(id: Keys.Name, key: String)])]](Right((entries, Nil))) { (acc, id) =>
          for
            (es, done) <- acc
            made <- make(Kind.Api, id)
            more <- Keys.add(es, made.entry)
          yield (more, done :+ (id = id, key = made.key))
        }
      _ <- save(file, updated)
    yield students
  }

  def revoke(file: Path, kind: Kind, name: String): Either[String, Unit] = exclusively(file) {
    for
      entries <- load(file)
      updated <- Keys.revoke(entries, kind, name, now())
      _ <- save(file, updated)
    yield ()
  }

  /** Which keys a command that revokes many is about, with words for the messages. */
  enum Group(val label: String, val fits: Entry => Boolean) {
    case OfKind(kind: Kind) extends Group(kind.label, _.kind == kind)
    case Students extends Group("student", Keys.isStudent)
  }

  private def nbrOfActive(entries: List[Entry], group: Group): Int = entries.count(e => e.isActive && group.fits(e))

  /** Revoke every key in the group; the others stay. The store as it was is first copied to a file
    * beside it, so that a mistake can be undone. Returns how many, and the copy.
    */
  def revokeAll(file: Path, group: Group): Either[String, (revoked: Int, copy: Path)] = exclusively(file) {
    for
      entries <- load(file)
      n = nbrOfActive(entries, group)
      _ <- Either.cond(n > 0, (), s"no active ${group.label} keys in $file")
      stamp = java.time.Instant.now().toString.filter(c => c.isLetterOrDigit)
      copy = file.resolveSibling(s"${file.getFileName}.before-revoke-all-$stamp")
      _ <- save(copy, entries)
      _ <- save(file, Keys.revokeWhere(entries, now())(group.fits))
    yield (revoked = n, copy = copy)
  }

  /** The entry a presented key belongs to, if it is a valid key of this kind. Reads the file
    * each time, so a revoked key stops working at the next attempt.
    */
  def check(file: Path, kind: Kind, presented: String): Either[String, Option[Entry]] =
    if !Keys.kindOf(presented).contains(kind) then Right(None)
    else load(file).map(entries => hashOf(presented).toOption.flatMap(hash => Keys.find(entries, kind, hash)))

  // ---------- admin command ----------

  enum Admin {
    case New(kind: Kind, name: String)
    case NewStudents(n: Int)
    case Rotate(kind: Kind, name: String)
    case ListKeys(kind: Kind)
    case Revoke(kind: Kind, name: String)
    case RevokeAll(group: Group, sure: Boolean)
  }

  val adminUsage: String =
    """usage: scala run gateway -- worker-key new NAME | worker-key list | worker-key revoke NAME [--keys FILE]
      |       api-key new NAME | api-key list | api-key revoke NAME [--keys FILE]   (one per student)
      |       admin-key new NAME | admin-key list | admin-key revoke NAME [--keys FILE]   (the admin page login)
      |       api-key new-students N   makes N keys with the next free ids (s001, s002, ...) and prints id,key as CSV
      |       api-key revoke-students   as revoke-all, but only the keys with such ids: other names keep theirs
      |       any kind: rotate NAME makes a new key for NAME, and its old key stops working
      |       any kind: revoke-all shows how many keys it would revoke; revoke-all --yes revokes them,
      |       and leaves the other kinds and a copy of the old store
      |       default FILE ~/.config/modlypass/keys""".stripMargin

  val MaxStudentsAtOnce = 500

  private val kindWords: Map[String, Kind] =
    Map("worker-key" -> Kind.Worker, "api-key" -> Kind.Api, "admin-key" -> Kind.Admin)

  /** Pure: None if the arguments are not an admin command (so the gateway starts as a server). */
  def parseAdmin(args: Seq[String]): Option[Either[String, (admin: Admin, file: Path)]] =
    args.headOption.flatMap(kindWords.get).map { kind =>
      val (rest, file) = args.drop(1) match
        case Seq(r*) if r.size >= 2 && r(r.size - 2) == "--keys" => (r.dropRight(2), Path.of(r.last))
        case r => (r, defaultFile)
      val admin = rest match
        case Seq("new", name) => Right(Admin.New(kind, name))
        case Seq("new-students", n) if kind == Kind.Api =>
          n.toIntOption.filter(i => i >= 1 && i <= MaxStudentsAtOnce).map(Admin.NewStudents(_))
            .toRight(s"new-students takes a number from 1 to $MaxStudentsAtOnce; got '$n'")
        case Seq("rotate", name) => Right(Admin.Rotate(kind, name))
        case Seq("list") => Right(Admin.ListKeys(kind))
        case Seq("revoke", name) => Right(Admin.Revoke(kind, name))
        case Seq("revoke-all") => Right(Admin.RevokeAll(Group.OfKind(kind), sure = false))
        case Seq("revoke-all", "--yes") => Right(Admin.RevokeAll(Group.OfKind(kind), sure = true))
        case Seq("revoke-students") if kind == Kind.Api => Right(Admin.RevokeAll(Group.Students, sure = false))
        case Seq("revoke-students", "--yes") if kind == Kind.Api => Right(Admin.RevokeAll(Group.Students, sure = true))
        case _ => Left(adminUsage)
      admin.map(a => (admin = a, file = file))
    }

  /** Run an admin command; returns the lines to print, or an error. */
  def runAdmin(admin: Admin, file: Path): Either[String, List[String]] =
    admin match
      case Admin.New(kind, name) =>
        create(file, kind, name).map(key => List(
          s"new ${kind.label} key '$name' (shown only now; store it where only you can read it):",
          key))
      case Admin.NewStudents(n) =>
        createStudents(file, n).map(made => "id,key" :: made.map(s => s"${s.id},${s.key}"))
      case Admin.Rotate(kind, name) =>
        rotate(file, kind, name).map(key => List(
          s"new ${kind.label} key '$name', and the old one is revoked (shown only now; store it where only you can read it):",
          key))
      case Admin.ListKeys(kind) =>
        load(file).map { es =>
          val mine = es.filter(_.kind == kind)
          if mine.isEmpty then List(s"no ${kind.label} keys in $file")
          else mine.map(_.name).distinct.map { name =>
            val (active, revoked) = mine.filter(_.name == name).partition(_.isActive)
            val state = active.headOption.map(e => s"created ${e.created}")
              .getOrElse(s"revoked ${revoked.last.revoked.getOrElse("")}")
            val older = revoked.size - (if active.isEmpty then 1 else 0)
            s"$name\t$state" + (if older > 0 then s"\tolder keys: $older" else "")
          }
        }
      case Admin.Revoke(kind, name) =>
        revoke(file, kind, name).map(_ => List(s"revoked ${kind.label} key '$name'"))
      case Admin.RevokeAll(group, false) =>
        load(file).map(es => List(
          s"${nbrOfActive(es, group)} ${group.label} key(s) in $file would be revoked; nothing is changed. To do it, add --yes"))
      case Admin.RevokeAll(group, true) =>
        revokeAll(file, group).map(r => List(
          s"revoked ${r.revoked} ${group.label} key(s); requests already running or queued finish",
          s"the store as it was: ${r.copy} (move it back to undo)"))
}
