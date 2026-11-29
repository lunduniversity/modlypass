import java.util.concurrent.{ConcurrentHashMap, LinkedBlockingQueue, TimeUnit}
import java.util.concurrent.atomic.AtomicLong
import scala.concurrent.duration.FiniteDuration

/** Thin Scala wrappers around the JDK's concurrency classes: only what the gateway and the
  * worker use. The JDK objects stay private, so callers cannot get around the wrapper.
  *
  * Adapted from Concurrent.scala in https://github.com/bjornregnell/snackomaten (Apache-2.0),
  * a small socket-based chat that demonstrates the same ideas.
  */
object Concurrent {

  /** Run `action` in a new virtual thread (Java 21 or later). */
  def run(action: => Unit): Thread = Thread.startVirtualThread(() => action)

  /** A number that several threads may change at once, one step at a time. */
  final class Counter(init: Long = 0) {
    private val underlying = AtomicLong(init)
    def get: Long = underlying.get()
    def inc(): Long = underlying.incrementAndGet()
    def dec(): Long = underlying.decrementAndGet()
  }

  /** First in, first out, with room for at most `capacity` elements. Adding to a full queue
    * is refused rather than blocking, so the caller can answer "busy" at once.
    */
  final class Fifo[E](val capacity: Int = Int.MaxValue) {
    require(capacity > 0, s"capacity must be positive, got $capacity")
    private val underlying = LinkedBlockingQueue[E](capacity)

    def size: Int = underlying.size()
    def isEmpty: Boolean = underlying.isEmpty

    /** Add at the end; false if the queue is full. */
    def tryPut(elem: E): Boolean = underlying.offer(elem)

    /** Take the first element, waiting as long as it takes for one. */
    def take(): E = underlying.take()

    /** Take the first element, waiting at most `timeout`; None if none arrived in time. */
    def takeWithin(timeout: FiniteDuration): Option[E] =
      Option(underlying.poll(timeout.toNanos, TimeUnit.NANOSECONDS))

    /** Remove an element wherever it is, e.g. a request whose client went away. */
    def remove(elem: E): Boolean = underlying.remove(elem)

    /** Remove and return everything, first element first. */
    def drain(): List[E] =
      import scala.jdk.CollectionConverters.*
      val buf = java.util.ArrayList[E]()
      underlying.drainTo(buf)
      buf.asScala.toList
  }

  /** A map that several threads may read and change at once. Neither keys nor values may be null. */
  final class KeyValueStore[K, V] {
    private val underlying = ConcurrentHashMap[K, V]()

    def size: Int = underlying.size()
    def put(key: K, value: V): Unit = underlying.put(key, value)

    /** Add only if the key is absent; true if it was added. */
    def putIfAbsent(key: K, value: V): Boolean = underlying.putIfAbsent(key, value) == null

    def get(key: K): Option[V] = Option(underlying.get(key))
    def remove(key: K): Option[V] = Option(underlying.remove(key))

    /** A copy of the current contents; later changes do not show in it. */
    def snapshot: Map[K, V] =
      import scala.jdk.CollectionConverters.*
      underlying.asScala.toMap
  }
}
