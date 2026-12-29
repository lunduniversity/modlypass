import Keys.*

class KeysTest extends munit.FunSuite {
  val h1 = "a" * 64
  val h2 = "b" * 64
  val w = Entry(Kind.Worker, "cosmos", h1, "2026-11-29T12:00:00Z")
  val a = Entry(Kind.Api, "student01", h2, "2026-11-29T12:00:00Z")

  test("kind from the key's prefix; the prefixes differ") {
    assertEquals(kindOf("mpw_abc"), Some(Kind.Worker))
    assertEquals(kindOf("mpk_abc"), Some(Kind.Api))
    assertEquals(kindOf("sk-abc"), None)
    assertEquals(Kind.values.map(_.prefix).distinct.size, Kind.values.size)
  }

  test("names: short, lowercase, no spaces or tabs") {
    assertEquals(checkName("cosmos"), Right("cosmos"))
    assertEquals(checkName("student-01.ht27"), Right("student-01.ht27"))
    assert(checkName("").isLeft)
    assert(checkName("Cosmos").isLeft)
    assert(checkName("a b").isLeft)
    assert(checkName("a\tb").isLeft)
    assert(checkName("-x").isLeft)
    assert(checkName("x" * 41).isLeft)
  }

  test("render and parse round-trip, with header, blank and comment lines skipped") {
    val text = render(List(w, a))
    assert(text.startsWith("# "))
    assertEquals(parse(text), Right(List(w, a)))
    assertEquals(parse("\n# comment\n" + formatLine(w) + "\n\n"), Right(List(w)))
    assertEquals(parse(""), Right(Nil))
  }

  test("parse errors name the line and never echo a hash") {
    assert(parse("worker\tcosmos").left.exists(_.startsWith("line 1: expected 4")))
    assert(parse(s"robot\tcosmos\t$h1\tx").left.exists(_.contains("unknown kind")))
    val bad = parse("worker\tcosmos\tnot-a-hash\tx")
    assert(bad.left.exists(m => m.contains("line 1") && !m.contains("not-a-hash")))
    assert(parse(render(List(w, w.copy(hash = h2)))).left.exists(_.contains("appears 2 times")))
  }

  test("the same name may exist once per kind") {
    assertEquals(add(List(w), a), Right(List(w, a)))
    assert(add(List(w), w.copy(hash = h2)).isLeft)
    assert(add(List(w), Entry(Kind.Api, "cosmos", h2, "t")).isRight)
  }

  test("revoke marks only that kind and name") {
    val both = List(w, Entry(Kind.Api, "cosmos", h2, "t"))
    assertEquals(revoke(both, Kind.Worker, "cosmos", "later"), Right(List(w.copy(revoked = Some("later")), both(1))))
    assert(revoke(both, Kind.Worker, "nope", "later").isLeft)
  }

  test("sameHash compares whole strings") {
    assert(sameHash(h1, "a" * 64))
    assert(!sameHash(h1, "a" * 63 + "b"))
    assert(!sameHash(h1, "a" * 63))
  }

  test("ownerOnly: only the owner may read or write") {
    assert(ownerOnly("rw-------"))
    assert(ownerOnly("r--------"))
    assert(!ownerOnly("rw-r--r--"))
    assert(!ownerOnly("rw----r--"))
    assert(!ownerOnly("rwx------"))
    assert(!ownerOnly("rw-"))
  }

  test("find matches only keys of the asked kind") {
    val es = List(w, a)
    assertEquals(find(es, Kind.Worker, h1), Some(w))
    assertEquals(find(es, Kind.Api, h1), None)
    assertEquals(find(es, Kind.Api, h2), Some(a))
    assertEquals(find(Nil, Kind.Worker, h1), None)
  }

  test("a revoked key stays in the file, is not accepted, and is only a comment to an older gateway") {
    val old = a.copy(revoked = Some("2027-01-20T12:00:00Z"))
    val fresh = a.copy(hash = h1)
    assertEquals(rotate(List(w, a), fresh.copy(created = "2027-01-20T12:00:00Z")).map(_(1)), Right(old))
    assertEquals(parse(render(List(w, old, fresh))), Right(List(w, old, fresh)))
    assert(formatLine(old).startsWith("#"))
    assertEquals(find(List(old), Kind.Api, h2), None)
    assert(rotate(List(w, old), fresh).isLeft, "a revoked name is not given a key by rotate")
    assertEquals(add(List(old), fresh), Right(List(old, fresh)), "but by add")
    assert(revoke(List(old), Kind.Api, "student01", "t").isLeft)
  }

  test("ids for students go on from the highest, and are never used again") {
    assertEquals(nextStudentIds(Nil, 3), List("s001", "s002", "s003"))
    def key(name: String, kind: Kind = Kind.Api) = Entry(kind, name, h1, "t")
    val revoked = key("s007").copy(revoked = Some("t"))
    assertEquals(nextStudentIds(List(key("s002"), revoked, key("bjorn"), key("s099", Kind.Worker)), 1), List("s008"))
    assertEquals(nextStudentIds(List(key("s999")), 2), List("s1000", "s1001"))
  }

  private val shortKeys = (1 to 200).flatMap(i => shortKey(BigInt(i) * BigInt("123456789123456789123") % (BigInt(1) << 80)))

  test("a short key: groups of four and a check, the same however it is typed") {
    assert(shortKeys.size > 100)
    for k <- shortKeys do
      assert(k.matches("mpk_([0-9A-HJKMNP-TV-Z]{4}-){4}[0-9A-HJKMNP-TV-Z]"), k)
      val plain = "mpk_" + k.drop(4).filterNot(_ == '-')
      assertEquals(canonical(k), Right(plain))
      assertEquals(canonical(plain), Right(plain))
      assertEquals(canonical("mpk_" + k.drop(4).toLowerCase.replace('0', 'o').replace('1', 'l')), Right(plain))
  }

  test("every wrong character and every swap of neighbours in a short key is found") {
    for k <- shortKeys.take(20) do
      val typed = canonical(k).toOption.get.drop(4)
      for i <- typed.indices; c <- "0123456789ABCDEFGHJKMNPQRSTVWXYZ" if c != typed(i) do
        assert(canonical("mpk_" + typed.updated(i, c)).isLeft)
      for i <- 1 until typed.length if typed(i) != typed(i - 1) do
        assert(canonical("mpk_" + typed.updated(i, typed(i - 1)).updated(i - 1, typed(i))).isLeft)
      assert(canonical("mpk_" + typed.init).left.exists(_.contains("17 characters")))
  }

  test("keys that are not short are left as they are") {
    val long = "mpk_" + "aO-l_" * 8 + "xyz"
    assertEquals(canonical(long), Right(long))
    assertEquals(canonical("mpw_abc"), Right("mpw_abc"))
  }
}
