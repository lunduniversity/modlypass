import java.nio.file.{Files, Path}
import java.nio.file.attribute.PosixFilePermissions
import Keys.Kind
import KeyStore.*

class KeyStoreTest extends munit.FunSuite {

  def tempStore(): Path = Files.createTempDirectory("modlypass-keys").resolve("keys")

  test("a new key has the kind's prefix, is long, and differs every time") {
    val k1 = newKey(Kind.Worker)
    val k2 = newKey(Kind.Worker)
    assert(k1.startsWith("mpw_"))
    assert(newKey(Kind.Api).startsWith("mpk_"))
    assert(k1.length >= 4 + 43)
    assertNotEquals(k1, k2)
  }

  test("sha256Hex gives the known hash") {
    assertEquals(sha256Hex("abc"), "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad")
  }

  test("create, check, list, revoke; the file holds the hash but never the key") {
    val f = tempStore()
    val key = create(f, Kind.Worker, "cosmos").toOption.get
    val text = Files.readString(f)
    assert(!text.contains(key))
    assert(text.contains(sha256Hex(key)))
    assertEquals(PosixFilePermissions.toString(Files.getPosixFilePermissions(f)), "rw-------")

    assertEquals(check(f, Kind.Worker, key).map(_.map(_.name)), Right(Some("cosmos")))
    assertEquals(check(f, Kind.Worker, key + "x"), Right(None))
    assertEquals(check(f, Kind.Api, key), Right(None), "a worker key is no API key")
    assert(create(f, Kind.Worker, "cosmos").isLeft, "names are unique per kind")

    assertEquals(revoke(f, Kind.Worker, "cosmos"), Right(()))
    assertEquals(check(f, Kind.Worker, key), Right(None))
    assert(revoke(f, Kind.Worker, "cosmos").isLeft)
  }

  test("revoke-all: only that kind, only with --yes, and a copy that undoes it") {
    val f = tempStore()
    val students = List("s01", "s02").map(n => create(f, Kind.Api, n).toOption.get)
    val worker = create(f, Kind.Worker, "w").toOption.get
    val before = Files.readString(f)

    assert(runAdmin(Admin.RevokeAll(Group.OfKind(Kind.Api), sure = false), f).toOption.get.head.startsWith("2 "))
    assertEquals(Files.readString(f), before, "without --yes nothing changes")

    val done = revokeAll(f, Group.OfKind(Kind.Api)).toOption.get
    assertEquals(done.revoked, 2)
    for k <- students do assertEquals(check(f, Kind.Api, k), Right(None))
    assertEquals(check(f, Kind.Worker, worker).map(_.map(_.name)), Right(Some("w")))
    assertEquals(PosixFilePermissions.toString(Files.getPosixFilePermissions(done.copy)), "rw-------")
    assert(revokeAll(f, Group.OfKind(Kind.Api)).isLeft, "nothing left to revoke")

    Files.move(done.copy, f, java.nio.file.StandardCopyOption.REPLACE_EXISTING)
    for k <- students do assert(check(f, Kind.Api, k).toOption.flatten.isDefined)
  }

  test("a missing file is an empty store") {
    assertEquals(load(tempStore()), Right(Nil))
  }

  test("a key file that others can read is refused") {
    val f = tempStore()
    create(f, Kind.Worker, "cosmos")
    Files.setPosixFilePermissions(f, PosixFilePermissions.fromString("rw-r--r--"))
    assert(load(f).left.exists(_.contains("chmod 600")))
  }

  test("admin arguments") {
    assertEquals(parseAdmin(Seq("--port", "8099")), None)
    assertEquals(parseAdmin(Nil), None)
    assertEquals(parseAdmin(Seq("worker-key", "new", "cosmos")),
      Some(Right((admin = Admin.New(Kind.Worker, "cosmos"), file = defaultFile))))
    assertEquals(parseAdmin(Seq("worker-key", "list", "--keys", "/tmp/k")),
      Some(Right((admin = Admin.ListKeys(Kind.Worker), file = Path.of("/tmp/k")))))
    assertEquals(parseAdmin(Seq("api-key", "revoke", "s1")).flatMap(_.toOption).map(_.admin),
      Some(Admin.Revoke(Kind.Api, "s1")))
    assertEquals(parseAdmin(Seq("api-key", "revoke-all")).flatMap(_.toOption).map(_.admin), Some(Admin.RevokeAll(Group.OfKind(Kind.Api), false)))
    assertEquals(parseAdmin(Seq("api-key", "revoke-all", "--yes", "--keys", "/tmp/k")),
      Some(Right((admin = Admin.RevokeAll(Group.OfKind(Kind.Api), true), file = Path.of("/tmp/k")))))
    assert(parseAdmin(Seq("api-key", "revoke-all", "yes")).exists(_.isLeft))
    assert(parseAdmin(Seq("worker-key", "delete", "x")).exists(_.isLeft))
    assert(parseAdmin(Seq("worker-key")).exists(_.isLeft))
  }

  test("runAdmin prints the new key once and lists names without hashes") {
    val f = tempStore()
    val out = runAdmin(Admin.New(Kind.Worker, "cosmos"), f).toOption.get
    assert(out.last.startsWith("mpw_"))
    val listed = runAdmin(Admin.ListKeys(Kind.Worker), f).toOption.get
    assertEquals(listed.size, 1)
    assert(listed.head.startsWith("cosmos\tcreated "))
    assert(!listed.head.contains(sha256Hex(out.last)))
  }

  test("a key made while revoke-all runs: neither lost nor are revoked keys back") {
    var lost = 0; var back = 0
    for _ <- 1 to 50 do
      val f = Files.createTempDirectory("ks").resolve("keys")
      for i <- 1 to 25 do create(f, Kind.Api, s"s$i")
      val t = Concurrent.run { create(f, Kind.Worker, "w") }
      revokeAll(f, Group.OfKind(Kind.Api)); t.join()
      val es = load(f).toOption.get
      if !es.exists(_.name == "w") then lost += 1
      if es.exists(e => e.isActive && e.kind == Kind.Api) then back += 1
    assertEquals((lost, back), (0, 0))
  }

  test("keys for students: as CSV, all work, and only the hashes are stored") {
    val f = tempStore()
    val out = runAdmin(Admin.NewStudents(3), f).toOption.get
    assertEquals(out.map(_.takeWhile(_ != ',')), List("id", "s001", "s002", "s003"))
    val keys = out.tail.map(_.dropWhile(_ != ',').drop(1))
    for (k, id) <- keys.zip(List("s001", "s002", "s003")) do
      assertEquals(check(f, Kind.Api, k).map(_.map(_.name)), Right(Some(id)))
      assertEquals(check(f, Kind.Api, "mpk_" + k.drop(4).toLowerCase.filterNot(_ == '-')).map(_.map(_.name)), Right(Some(id)))
      assert(!Files.readString(f).contains(k.drop(4)))
    revoke(f, Kind.Api, "s003")
    assertEquals(runAdmin(Admin.NewStudents(1), f).toOption.get.last.take(4), "s004")
  }

  test("rotate: the new key works and not the old one, under the same id") {
    val f = tempStore()
    val first = create(f, Kind.Api, "s001").toOption.get
    val second = rotate(f, Kind.Api, "s001").toOption.get
    assertEquals(check(f, Kind.Api, first), Right(None))
    assertEquals(check(f, Kind.Api, second).map(_.map(_.name)), Right(Some("s001")))
    assertEquals(load(f).map(_.map(_.isActive)), Right(List(false, true)))
    assert(runAdmin(Admin.ListKeys(Kind.Api), f).toOption.get.head.endsWith("older keys: 1"))
    revoke(f, Kind.Api, "s001")
    assert(rotate(f, Kind.Api, "s001").isLeft)
    assert(rotate(f, Kind.Api, "s002").isLeft)
  }

  test("a long API key from before still works") {
    val f = tempStore()
    val old = "mpk_" + "aO-l_" * 8 + "xyz"
    save(f, List(Keys.Entry(Kind.Api, "s01", sha256Hex(old), "t")))
    assertEquals(check(f, Kind.Api, old).map(_.map(_.name)), Right(Some("s01")))
  }

  test("arguments for students and rotation") {
    def admin(args: String*) = parseAdmin(args).flatMap(_.toOption).map(_.admin)
    assertEquals(admin("api-key", "new-students", "25"), Some(Admin.NewStudents(25)))
    assertEquals(admin("api-key", "rotate", "s001"), Some(Admin.Rotate(Kind.Api, "s001")))
    for bad <- List("0", "501", "x") do assertEquals(admin("api-key", "new-students", bad), None)
    assertEquals(admin("worker-key", "new-students", "2"), None)
  }

  test("revoke-students: the students' keys, and not those of teachers, workers or the admin") {
    val f = tempStore()
    val students = runAdmin(Admin.NewStudents(2), f).toOption.get.tail.map(_.drop("s001,".length))
    val others = List((Kind.Api, "sofia"), (Kind.Api, "s1-ta"), (Kind.Worker, "s001"), (Kind.Admin, "s002"))
      .map((kind, name) => (kind, create(f, kind, name).toOption.get))
    val args = Seq("api-key", "revoke-students", "--keys", f.toString)
    def run(args: Seq[String]) = parseAdmin(args).get.flatMap(c => runAdmin(c.admin, c.file))

    assert(run(args).toOption.get.head.startsWith("2 student key(s)"))
    for k <- students do assert(check(f, Kind.Api, k).toOption.flatten.isDefined, "without --yes nothing changes")

    assert(run(args.patch(2, Seq("--yes"), 0)).toOption.get.head.startsWith("revoked 2 student key(s)"))
    for k <- students do assertEquals(check(f, Kind.Api, k), Right(None))
    for (kind, k) <- others do assert(check(f, kind, k).toOption.flatten.isDefined)
    assert(run(args.patch(2, Seq("--yes"), 0)).isLeft, "nothing left to revoke")
    assert(parseAdmin(Seq("worker-key", "revoke-students")).exists(_.isLeft))
  }
}
