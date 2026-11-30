import LinkRules.*

class LinkRulesTest extends munit.FunSuite {

  test("backoff doubles from 1 s, stops at the maximum, and is spread by ±20 %") {
    assertEquals(backoffMillis(1, 0.5), 1000L)
    assertEquals(backoffMillis(2, 0.5), 2000L)
    assertEquals(backoffMillis(3, 0.5), 4000L)
    assertEquals(backoffMillis(7, 0.5), 60000L)
    assertEquals(backoffMillis(100, 0.5), 60000L)
    assertEquals(backoffMillis(1, 0.0), 800L)
    assertEquals(backoffMillis(1, 0.999999), 1199L)
    assertEquals(backoffMillis(0, 0.5), 1000L)
    assertEquals(backoffMillis(5, 0.5, maxSeconds = 3), 3000L)
    // after the gateway said it is restarting: about every 2 s, whatever the attempt
    assertEquals(reconnectDelayMillis(6, 0.5, gatewayRestarting = true), 2000L)
    assertEquals(reconnectDelayMillis(6, 0.5, gatewayRestarting = false), 32000L)
  }

  test("gateway URLs") {
    assertEquals(checkGatewayUrl("wss://gw.example.org/modlypass/worker"), Right("wss://gw.example.org/modlypass/worker"))
    assert(checkGatewayUrl("ws://127.0.0.1:8099/modlypass/worker").isRight)
    assert(checkGatewayUrl("https://gw.example.org/x").isLeft)
    assert(checkGatewayUrl("ws://").isLeft)
    assert(checkGatewayUrl("wss://a b/").isLeft)
  }

  test("plain ws to another host is flagged, loopback and wss are not") {
    assert(unencryptedToOtherHost("ws://gw.example.org:8099/modlypass/worker"))
    assert(!unencryptedToOtherHost("ws://127.0.0.1:8099/modlypass/worker"))
    assert(!unencryptedToOtherHost("ws://localhost/modlypass/worker"))
    assert(!unencryptedToOtherHost("wss://gw.example.org/modlypass/worker"))
  }
}
