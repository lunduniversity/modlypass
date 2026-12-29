import Routing.*

/** A queue in virtual time, to compare rules for whose turn it is without waiting for real replies.
  * Each client asks again `pause` seconds after its last answer. A reply takes as long as its tokens
  * at a fixed speed: enough to compare rules, not to predict a GPU.
  */
object FairQueueSim {
  /** @param atOnce how many requests the client keeps going @param reply tokens in each reply */
  case class Client(key: String, atOnce: Int, reply: Int, pause: Double = 0.1, prompt: Int = 20000)

  case class Result(tokens: Int, waits: Vector[Double]) {
    def longestWait: Double = waits.maxOption.getOrElse(0.0)
    def medianWait: Double = if waits.isEmpty then 0.0 else waits.sorted.apply(waits.size / 2)
  }

  private val TokensPerSecond = 36.0

  private case class Running(client: Client, ends: Double, cost: Double)

  /** `halfLife` None: only turns count, as before the usage was counted. */
  def run(clients: List[Client], slots: Int, seconds: Double, halfLife: Option[Double], from: Map[String, Double] = Map.empty): Map[String, Result] = {
    // Local mutation: an event loop, private to this function.
    var time = 0.0
    var ticket = 0L
    var turns = 0L
    var asks = clients.flatMap(c => List.fill(c.atOnce)((at = from.getOrElse(c.key, 0.0), client = c)))
    var queue = Vector.empty[(waiting: Waiting, client: Client, since: Double)]
    var running = List.empty[Running]
    var lastTurn = Map.empty[KeyName, Long]
    var used = Map.empty[KeyName, Cost.Used]
    var results = clients.map(c => c.key -> Result(0, Vector.empty)).toMap
    while time < seconds do
      val (now, later) = asks.partition(_.at <= time)
      asks = later
      for a <- now do
        ticket += 1
        queue = queue :+ (waiting = Waiting(ticket, Some(a.client.key)), client = a.client, since = time)
      def next = nextInLine(queue.map(_.waiting), running.groupMapReduce(r => Option(r.client.key))(_ => 1)(_ + _), lastTurn, 2,
        halfLife.fold(Map.empty)(h => used.map((k, u) => k -> u.now(time, h))))
      var turn = if running.size < slots then next else None
      while turn.isDefined do
        val q = queue.find(_.waiting == turn.get).get
        queue = queue.filter(_ != q)
        turns += 1
        lastTurn += q.waiting.key -> turns
        running = Running(q.client, time + 0.5 + q.client.reply / TokensPerSecond, Cost.of(q.client.prompt, None, q.client.reply)) :: running
        results = results.updatedWith(q.client.key)(_.map(r => r.copy(waits = r.waits :+ (time - q.since))))
        turn = if running.size < slots then next else None
      time = (running.map(_.ends) ++ asks.map(_.at)).filter(_ > time).minOption.getOrElse(seconds)
      val (done, left) = running.partition(_.ends <= time)
      running = left
      for d <- done do
        val key = Option(d.client.key)
        halfLife.foreach(h => used += key -> used.getOrElse(key, Cost.Nothing).plus(d.cost, time, h))
        results = results.updatedWith(d.client.key)(_.map(r => r.copy(tokens = r.tokens + d.client.reply)))
        asks = (at = time + d.client.pause, client = d.client) :: asks
    results
  }
}

class FairQueueSimTest extends munit.FunSuite {
  import FairQueueSim.*
  /** Asks for five times as long replies as the others, two at a time. */
  val heavy = Client("heavy", 2, 1000)
  val students = (1 to 15).map(i => Client(f"s$i%03d", 1, 200)).toList
  val all = heavy :: students
  val halfLife = Some(WorkerHub.Limits().usageHalfLife.toSeconds.toDouble)

  def share(r: Map[String, Result], key: String): Double = r(key).tokens.toDouble / r.values.map(_.tokens).sum

  test("long replies give much less than with turns only, and the total is about the same") {
    val turns = run(all, 4, 1800, None)
    val tokens = run(all, 4, 1800, halfLife)
    assert(share(turns, "heavy") > 0.2, turns)
    assert(share(tokens, "heavy") < 0.13, tokens)
    assert(tokens.values.map(_.tokens).sum > 0.97 * turns.values.map(_.tokens).sum)
  }

  test("who has worked alone does not wait too long when the class comes") {
    val r = run(all, 8, 1800, halfLife, from = students.map(_.key -> 900.0).toMap)
    assert(r("heavy").longestWait < 0.6 * WorkerHub.Limits().maxWait.toSeconds, r("heavy").longestWait)
    assert(students.forall(s => r(s.key).longestWait < 15), r)
  }

  test("what is free is still used: few clients keep all slots busy") {
    val few = heavy :: students.take(2)
    val r = run(few, 4, 1800, halfLife)
    assertEquals(r("heavy").longestWait, 0.0)
  }
}

class CostTest extends munit.FunSuite {
  import Cost.*

  test("a reply token costs much more than a new prompt token, and a cached one little") {
    assertEquals(of(1000, Some(0), 0), 1000.0)
    assertEqualsDouble(of(1000, Some(1000), 0), 100.0, 1e-9)
    assertEquals(of(0, None, 10), 120.0)
    assertEqualsDouble(of(1000, None, 0), 145.0, 1e-9) // mostly cached, as with coding agents
    assertEqualsDouble(of(100, Some(500), 0), 10.0, 1e-9) // never less than nothing
  }

  test("half of what is used is forgotten in each half-life") {
    val u = Nothing.plus(100, 10, 60)
    assertEqualsDouble(u.now(10, 60), 100, 1e-9)
    assertEqualsDouble(u.now(70, 60), 50, 1e-9)
    assertEqualsDouble(u.plus(10, 130, 60).now(130, 60), 35, 1e-9)
    assertEqualsDouble(u.now(0, 60), 100, 1e-9) // a clock that goes back changes nothing
  }
}
