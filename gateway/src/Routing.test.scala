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
    assertEquals(admit(0, freeSlot = false, waiting = 0, maxWaiting = 20), Admission.NoWorker)
    assertEquals(admit(1, freeSlot = true, waiting = 0, maxWaiting = 20), Admission.Go)
    assertEquals(admit(1, freeSlot = true, waiting = 3, maxWaiting = 20), Admission.Wait) // no overtaking
    assertEquals(admit(1, freeSlot = false, waiting = 19, maxWaiting = 20), Admission.Wait)
    assertEquals(admit(1, freeSlot = false, waiting = 20, maxWaiting = 20), Admission.Busy)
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
