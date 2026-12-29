import Routing.*

class RoutingTest extends munit.FunSuite {

  test("chooseWorker: least busy relative to its slots, ties by id, none when all are full") {
    assertEquals(chooseWorker(Nil), None)
    assertEquals(chooseWorker(List(Load("a", 1, 1))), None)
    assertEquals(chooseWorker(List(Load("a", 4, 2), Load("b", 2, 0))), Some("b"))
    assertEquals(chooseWorker(List(Load("a", 4, 1), Load("b", 2, 1))), Some("a")) // 1/4 < 1/2
    assertEquals(chooseWorker(List(Load("b", 1, 0), Load("a", 1, 0))), Some("a"))
  }

  test("admit") {
    assertEquals(admit(0, myTurn = false, waiting = 0, maxWaiting = 20), Admission.NoWorker)
    assertEquals(admit(1, myTurn = true, waiting = 0, maxWaiting = 20), Admission.Go)
    assertEquals(admit(1, myTurn = true, waiting = 20, maxWaiting = 20), Admission.Go) // those before it are at their cap
    assertEquals(admit(1, myTurn = false, waiting = 19, maxWaiting = 20), Admission.Wait)
    assertEquals(admit(1, myTurn = false, waiting = 20, maxWaiting = 20), Admission.Busy)
    assertEquals(admit(1, myTurn = false, waiting = 8, maxWaiting = 20, hasKey = true, waitingOfKey = 8, maxWaitingPerKey = 8), Admission.KeyBusy)
    assertEquals(admit(1, myTurn = false, waiting = 8, maxWaiting = 20, hasKey = true, waitingOfKey = 7, maxWaitingPerKey = 8), Admission.Wait)
    // A full queue: a key that already waits is refused, one that does not may still join.
    assertEquals(admit(1, myTurn = false, waiting = 20, maxWaiting = 20, hasKey = true, waitingOfKey = 1, maxWaitingPerKey = 8), Admission.Busy)
    assertEquals(admit(1, myTurn = false, waiting = 20, maxWaiting = 20, hasKey = true, waitingOfKey = 0, maxWaitingPerKey = 8), Admission.Wait)
  }

  val (a, b, c) = (Option("a"), Option("b"), Option("c"))

  test("nextInLine: within a key the oldest; between keys the fewest in flight, then the longest since its turn") {
    val q = List(Waiting(1, a), Waiting(2, a), Waiting(3, b))
    assertEquals(nextInLine(Nil, Map.empty, Map.empty, 2), None)
    assertEquals(nextInLine(q, Map.empty, Map.empty, 2), Some(Waiting(1, a)))
    assertEquals(nextInLine(q, Map(a -> 1), Map(a -> 1L), 2), Some(Waiting(3, b)))
    assertEquals(nextInLine(q, Map(a -> 1, b -> 1), Map(a -> 1L, b -> 2L), 2), Some(Waiting(1, a)))
    assertEquals(nextInLine(q, Map.empty, Map(a -> 2L, b -> 1L), 2), Some(Waiting(3, b)))
  }

  test("nextInLine: with as many in flight, the key that has used the least; before its last turn") {
    val q = List(Waiting(1, a), Waiting(2, b))
    assertEquals(nextInLine(q, Map.empty, Map(a -> 1L, b -> 2L), 2, Map(a -> 500.0, b -> 20.0)), Some(Waiting(2, b)))
    assertEquals(nextInLine(q, Map(b -> 1), Map.empty, 2, Map(a -> 500.0, b -> 20.0)), Some(Waiting(1, a)), "fewest in flight goes first")
  }

  test("nextInLine: a key at its cap waits while others go; requests without a key have no cap") {
    assertEquals(nextInLine(List(Waiting(1, a)), Map(a -> 2), Map.empty, 2), None)
    assertEquals(nextInLine(List(Waiting(1, a), Waiting(2, b)), Map(a -> 2, b -> 1), Map.empty, 2), Some(Waiting(2, b)))
    assertEquals(nextInLine(List(Waiting(1, None)), Map(None -> 16), Map.empty, 2), Some(Waiting(1, None)))
  }

  test("nextInLine: however many requests one key has waiting, turns alternate between the keys") {
    val q = (1 to 50).map(i => Waiting(i, a)).toList ++ List(Waiting(51, b), Waiting(52, c), Waiting(53, b), Waiting(54, c))
    // One slot: each request finishes before the next is chosen.
    val served = Iterator.iterate((q, Map.empty[KeyName, Long], 1L, List.empty[KeyName])) { (left, last, turn, out) =>
      val w = nextInLine(left, Map.empty, last, 2).get
      (left.filter(_ != w), last + (w.key -> turn), turn + 1, out :+ w.key)
    }.drop(7).next()._4
    assertEquals(served, List(a, b, c, a, b, c, a))
  }

  test("checkSlots") {
    assertEquals(checkSlots(1), Right(1))
    assertEquals(checkSlots(MaxSlots), Right(MaxSlots))
    assert(checkSlots(0).isLeft)
    assert(checkSlots(MaxSlots + 1).isLeft)
  }

  test("workerPath keeps /v1/... and the query, refuses anything else") {
    assertEquals(workerPath("/modlypass", "/modlypass/v1/chat/completions", None), Some("/v1/chat/completions"))
    assertEquals(workerPath("/modlypass", "/modlypass/v1/models", Some("a=1")), Some("/v1/models?a=1"))
    assertEquals(workerPath("/modlypass", "/modlypass/health", None), None)
    assertEquals(workerPath("/modlypass", "/modlypass/v1/../x", None), None)
  }
}
