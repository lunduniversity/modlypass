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

    assert(runAdmin(Admin.RevokeAll(Kind.Api, sure = false), f).toOption.get.head.startsWith("2 "))
    assertEquals(Files.readString(f), before, "without --yes nothing changes")

    val done = revokeAll(f, Kind.Api).toOption.get
    assertEquals(done.revoked, 2)
    for k <- students do assertEquals(check(f, Kind.Api, k), Right(None))
    assertEquals(check(f, Kind.Worker, worker).map(_.map(_.name)), Right(Some("w")))
    assertEquals(PosixFilePermissions.toString(Files.getPosixFilePermissions(done.copy)), "rw-------")
    assert(revokeAll(f, Kind.Api).isLeft, "nothing left to revoke")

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
    assertEquals(parseAdmin(Seq("api-key", "revoke-all")).flatMap(_.toOption).map(_.admin), Some(Admin.RevokeAll(Kind.Api, false)))
    assertEquals(parseAdmin(Seq("api-key", "revoke-all", "--yes", "--keys", "/tmp/k")),
      Some(Right((admin = Admin.RevokeAll(Kind.Api, true), file = Path.of("/tmp/k")))))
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
      revokeAll(f, Kind.Api); t.join()
      val es = load(f).toOption.get
      if !es.exists(_.name == "w") then lost += 1
      if es.exists(_.kind == Kind.Api) then back += 1
    assertEquals((lost, back), (0, 0))
  }
}
