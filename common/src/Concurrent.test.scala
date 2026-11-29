import scala.concurrent.duration.*
import Concurrent.*

class ConcurrentTest extends munit.FunSuite {

  test("Fifo: first in, first out") {
    val q = Fifo[Int]()
    assert(q.tryPut(1) && q.tryPut(2) && q.tryPut(3))
    assertEquals(q.size, 3)
    assertEquals(q.take(), 1)
    assertEquals(q.drain(), List(2, 3))
    assert(q.isEmpty)
  }

  test("Fifo: a full queue refuses instead of blocking") {
    val q = Fifo[String](capacity = 2)
    assert(q.tryPut("a"))
    assert(q.tryPut("b"))
    assert(!q.tryPut("c"))
    assertEquals(q.size, 2)
  }

  test("Fifo: capacity must be positive") {
    intercept[IllegalArgumentException](Fifo[Int](capacity = 0))
  }

  test("Fifo: takeWithin gives None after the timeout, the element when there is one") {
    val q = Fifo[Int]()
    val t0 = System.nanoTime()
    assertEquals(q.takeWithin(50.millis), None)
    assert((System.nanoTime() - t0) >= 40.millis.toNanos)
    q.tryPut(7)
    assertEquals(q.takeWithin(1.second), Some(7))
  }

  test("Fifo: take waits for an element put by another thread") {
    val q = Fifo[Int]()
    Concurrent.run { Thread.sleep(20); q.tryPut(42) }
    assertEquals(q.takeWithin(5.seconds), Some(42))
  }

  test("Fifo: remove takes an element out of the middle") {
    val q = Fifo[String]()
    List("a", "b", "c").foreach(q.tryPut)
    assert(q.remove("b"))
    assert(!q.remove("x"))
    assertEquals(q.drain(), List("a", "c"))
  }

  test("Counter: many virtual threads counting at once lose no steps") {
    val c = Counter()
    val threads = (1 to 1000).map(_ => Concurrent.run(c.inc()))
    threads.foreach(_.join())
    assertEquals(c.get, 1000L)
    c.dec()
    assertEquals(c.get, 999L)
  }

  test("KeyValueStore: put, get, putIfAbsent, remove, snapshot") {
    val m = KeyValueStore[Long, String]()
    m.put(1L, "one")
    assert(m.putIfAbsent(2L, "two"))
    assert(!m.putIfAbsent(2L, "TWO"))
    assertEquals(m.get(2L), Some("two"))
    assertEquals(m.get(3L), None)
    val before = m.snapshot
    assertEquals(m.remove(1L), Some("one"))
    assertEquals(m.remove(1L), None)
    assertEquals(before, Map(1L -> "one", 2L -> "two"))
    assertEquals(m.size, 1)
  }
}
