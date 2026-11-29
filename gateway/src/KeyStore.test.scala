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
}
