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

  test("revoke removes only that kind and name") {
    val both = List(w, Entry(Kind.Api, "cosmos", h2, "t"))
    assertEquals(revoke(both, Kind.Worker, "cosmos"), Right(List(both(1))))
    assert(revoke(both, Kind.Worker, "nope").isLeft)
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
}
