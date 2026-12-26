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

  /** A new key: the kind's prefix and 32 random bytes as URL-safe base64. */
  def newKey(kind: Kind): String =
    val bytes = new Array[Byte](32)
    random.nextBytes(bytes)
    kind.prefix + java.util.Base64.getUrlEncoder.withoutPadding.encodeToString(bytes)

  def sha256Hex(key: String): Keys.HashHex =
    java.security.MessageDigest.getInstance("SHA-256")
      .digest(key.getBytes(java.nio.charset.StandardCharsets.UTF_8))
      .map(b => f"${b & 0xff}%02x").mkString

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
      key = newKey(kind)
      created = java.time.Instant.now().truncatedTo(java.time.temporal.ChronoUnit.SECONDS).toString
      updated <- Keys.add(entries, Entry(kind, n, sha256Hex(key), created))
      _ <- save(file, updated)
    yield key
  }

  def revoke(file: Path, kind: Kind, name: String): Either[String, Unit] = exclusively(file) {
    for
      entries <- load(file)
      updated <- Keys.revoke(entries, kind, name)
      _ <- save(file, updated)
    yield ()
  }

  /** Revoke every key of this kind; keys of other kinds stay. The store as it was is first copied to
    * a file beside it, so that a mistake can be undone. Returns how many, and the copy.
    */
  def revokeAll(file: Path, kind: Kind): Either[String, (revoked: Int, copy: Path)] = exclusively(file) {
    for
      entries <- load(file)
      (gone, kept) = entries.partition(_.kind == kind)
      _ <- Either.cond(gone.nonEmpty, (), s"no ${kind.label} keys in $file")
      stamp = java.time.Instant.now().toString.filter(c => c.isLetterOrDigit)
      copy = file.resolveSibling(s"${file.getFileName}.before-revoke-all-$stamp")
      _ <- save(copy, entries)
      _ <- save(file, kept)
    yield (revoked = gone.size, copy = copy)
  }

  /** The entry a presented key belongs to, if it is a valid key of this kind. Reads the file
    * each time, so a revoked key stops working at the next attempt.
    */
  def check(file: Path, kind: Kind, presented: String): Either[String, Option[Entry]] =
    if !Keys.kindOf(presented).contains(kind) then Right(None)
    else load(file).map(entries => Keys.find(entries, kind, sha256Hex(presented)))

  // ---------- admin command ----------

  enum Admin {
    case New(kind: Kind, name: String)
    case ListKeys(kind: Kind)
    case Revoke(kind: Kind, name: String)
    case RevokeAll(kind: Kind, sure: Boolean)
  }

  val adminUsage: String =
    """usage: scala run gateway -- worker-key new NAME | worker-key list | worker-key revoke NAME [--keys FILE]
      |       api-key new NAME | api-key list | api-key revoke NAME [--keys FILE]   (one per student)
      |       admin-key new NAME | admin-key list | admin-key revoke NAME [--keys FILE]   (the admin page login)
      |       any kind: revoke-all shows how many keys it would revoke; revoke-all --yes revokes them,
      |       and leaves the other kinds and a copy of the old store
      |       default FILE ~/.config/modlypass/keys""".stripMargin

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
        case Seq("list") => Right(Admin.ListKeys(kind))
        case Seq("revoke", name) => Right(Admin.Revoke(kind, name))
        case Seq("revoke-all") => Right(Admin.RevokeAll(kind, sure = false))
        case Seq("revoke-all", "--yes") => Right(Admin.RevokeAll(kind, sure = true))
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
      case Admin.ListKeys(kind) =>
        load(file).map { es =>
          val mine = es.filter(_.kind == kind)
          if mine.isEmpty then List(s"no ${kind.label} keys in $file")
          else mine.map(e => s"${e.name}\tcreated ${e.created}")
        }
      case Admin.Revoke(kind, name) =>
        revoke(file, kind, name).map(_ => List(s"revoked ${kind.label} key '$name'"))
      case Admin.RevokeAll(kind, false) =>
        load(file).map(es => List(
          s"${es.count(_.kind == kind)} ${kind.label} key(s) in $file would be revoked; nothing is changed. To do it, add --yes"))
      case Admin.RevokeAll(kind, true) =>
        revokeAll(file, kind).map(r => List(
          s"revoked ${r.revoked} ${kind.label} key(s); requests already running or queued finish",
          s"the store as it was: ${r.copy} (move it back to undo)"))
}
