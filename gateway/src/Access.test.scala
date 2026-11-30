import Access.*

class AccessTest extends munit.FunSuite {

  val hpc = parseNets("192.0.2.0/24").toOption.get

  test("IPv4 addresses and networks") {
    assertEquals(ipv4("192.0.2.53"), Some(192L * 16777216 + 0 * 65536 + 2 * 256 + 53))
    assertEquals(ipv4("256.1.1.1"), None)
    assertEquals(ipv4("1.2.3"), None)
    assertEquals(ipv4("a.b.c.d"), None)
    assert(inNet(ipv4("192.0.2.37").get, hpc.head))
    assert(!inNet(ipv4("192.0.3.1").get, hpc.head))
    assertEquals(parseNets(""), Right(Nil))
    assertEquals(parseNets("10.0.0.0/8, 192.0.2.0/24").map(_.size), Right(2))
    assert(parseNets("10.0.0.0/33").isLeft)
    assert(parseNets("hello").isLeft)
    assertEquals(parseNet("1.2.3.4"), Right(Net(ipv4("1.2.3.4").get, 32)))
    assert(inNet(ipv4("8.8.8.8").get, parseNet("0.0.0.0/0").toOption.get))
  }

  test("loopback") {
    assert(isLoopback("127.0.0.1") && isLoopback("127.1.2.3") && isLoopback("::1"))
    assert(!isLoopback("192.0.2.53"))
  }

  test("the forwarded address is believed only from the trusted proxy, and only its last entry") {
    assertEquals(realAddress("10.0.0.5", Some("1.2.3.4"), Some("10.0.0.5")), "1.2.3.4")
    assertEquals(realAddress("10.0.0.5", Some("6.6.6.6, 1.2.3.4"), Some("10.0.0.5")), "1.2.3.4")
    assertEquals(realAddress("9.9.9.9", Some("1.2.3.4"), Some("10.0.0.5")), "9.9.9.9")
    assertEquals(realAddress("9.9.9.9", Some("1.2.3.4"), None), "9.9.9.9")
  }

  test("worker origin: loopback always, the HPC range only, encrypted through the proxy") {
    // local, e.g. tests and SSH tunnels
    assertEquals(checkWorkerOrigin("127.0.0.1", None, None, None, Nil, plainAllowed = false), Right("127.0.0.1"))
    // through the proxy with HTTPS from the HPC range
    assertEquals(checkWorkerOrigin("10.0.0.5", Some("192.0.2.37"), Some("https"), Some("10.0.0.5"), hpc, false), Right("192.0.2.37"))
    // through the proxy, but from elsewhere
    assertEquals(checkWorkerOrigin("10.0.0.5", Some("8.8.8.8"), Some("https"), Some("10.0.0.5"), hpc, false), Left(Refused.Address))
    // a forged header from an untrusted host does not help
    assertEquals(checkWorkerOrigin("8.8.8.8", Some("192.0.2.37"), Some("https"), Some("10.0.0.5"), hpc, true), Left(Refused.Address))
    // directly from the HPC range over plain HTTP: only while plain is allowed (PRD iteration 2)
    assertEquals(checkWorkerOrigin("192.0.2.37", None, None, Some("10.0.0.5"), hpc, plainAllowed = false), Left(Refused.Unencrypted))
    assertEquals(checkWorkerOrigin("192.0.2.37", None, None, Some("10.0.0.5"), hpc, plainAllowed = true), Right("192.0.2.37"))
    // the proxy without HTTPS
    assertEquals(checkWorkerOrigin("10.0.0.5", Some("192.0.2.37"), Some("http"), Some("10.0.0.5"), hpc, false), Left(Refused.Unencrypted))
    // nobody from outside when no networks are configured
    assertEquals(checkWorkerOrigin("192.0.2.37", None, None, None, Nil, true), Left(Refused.Address))
    // a proxy on the same host: the forwarded address counts, not loopback
    assertEquals(checkWorkerOrigin("127.0.0.1", Some("8.8.8.8"), Some("https"), Some("127.0.0.1"), hpc, false), Left(Refused.Address))
  }

  test("API origin: a key through the proxy over HTTPS, none on loopback, nothing else") {
    assertEquals(checkApiOrigin("10.0.0.5", Some("https"), Some("10.0.0.5")), Right(true))
    assertEquals(checkApiOrigin("127.0.0.1", None, Some("10.0.0.5")), Right(false))
    assertEquals(checkApiOrigin("127.0.0.1", None, None), Right(false))
    // the proxy without HTTPS, and plain HTTP straight from the network
    assertEquals(checkApiOrigin("10.0.0.5", Some("http"), Some("10.0.0.5")), Left(Refused.Unencrypted))
    assertEquals(checkApiOrigin("10.0.0.5", None, Some("10.0.0.5")), Left(Refused.Unencrypted))
    assertEquals(checkApiOrigin("192.0.2.37", Some("https"), Some("10.0.0.5")), Left(Refused.Unencrypted))
    assertEquals(checkApiOrigin("192.0.2.37", Some("https"), None), Left(Refused.Unencrypted))
    // a proxy on the same host: requests through it need a key, although they come from loopback
    assertEquals(checkApiOrigin("127.0.0.1", Some("https"), Some("127.0.0.1")), Right(true))
  }

  test("bearer") {
    assertEquals(bearer(Some("Bearer mpw_abc")), Some("mpw_abc"))
    assertEquals(bearer(Some("Basic xyz")), None)
    assertEquals(bearer(Some("Bearer ")), None)
    assertEquals(bearer(None), None)
  }
}
