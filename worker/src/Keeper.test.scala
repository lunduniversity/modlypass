import java.time.{Instant, LocalDateTime, LocalTime, ZoneId}

/** worker/keeper.sh and submit.sh against a fake Slurm with one GPU and a clock of its own. The
  * scripts are the real ones; squeue, sbatch, scancel and at are small programs first on the PATH.
  */
class KeeperTest extends munit.FunSuite {

  // The simulation starts many small programs, which is slow on a busy computer.
  override val munitTimeout = scala.concurrent.duration.Duration(3, "min")

  private val zone = ZoneId.of("Europe/Stockholm")
  private def at(s: String): Long = LocalDateTime.parse(s).atZone(zone).toEpochSecond
  private def show(t: Long): String = LocalDateTime.ofInstant(Instant.ofEpochSecond(t), zone).toString
  private val (minute, hour, day) = (60L, 3600L, 86400L)

  private val scripts: Option[os.Path] =
    Iterator.iterate(os.pwd)(_ / os.up).take(os.pwd.segmentCount + 1).map(_ / "worker").find(d => os.exists(d / "keeper.sh"))

  case class Job(id: Int, submitted: Long, limit: Long, args: String, started: Option[Long] = None, ended: Option[Long] = None):
    def expectedEnd: Option[Long] = started.map(_ + limit)

  /** Starts the next job a minute after the GPU is free. `lifetime`: how long a job started at a time
    * lives before it crashes, if it does.
    */
  class Cluster(until: String, var now: Long, settings: String = "", lifetime: Long => Option[Long] = _ => None) {
    val dir: os.Path = os.temp.dir(prefix = "keeper-test")
    var jobs: List[Job] = Nil
    var down = false
    private val bin = dir / "bin"
    private val state = dir / "state" / "modlypass"
    os.makeDir.all(bin)
    private def program(name: String, body: String): Unit = os.write(bin / name, s"#!/bin/bash\ncd '$dir'\n$body\n", perms = "rwx------")
    program("squeue", "[[ ! -e down ]] || { echo 'slurm_load_jobs error' >&2; exit 1; }\ncat queue 2> /dev/null || true")
    program("sbatch", "[[ ! -e refuse ]] || { echo 'sbatch: error: invalid account' >&2; exit 1; }\necho \"$*\" > sbatch.args\ncat next-id")
    program("scancel", "echo \"$*\" >> scancel.args")
    program("at", "echo \"$*\" > at.when\ncat > at.job")
    program("sinfo", "true")
    program("projinfo", "true")
    os.write(dir / "settings.conf", s"ACCOUNTNAME=acc\nPARTITION=gpu-x\nRESERVATION=course\nGATEWAY_URL=wss://gw.example/modlypass/worker\nKEEPER_UNTIL=$until\n$settings")

    def running: Option[Job] = jobs.find(j => j.started.isDefined && j.ended.isEmpty)
    def waiting: List[Job] = jobs.filter(_.started.isEmpty)
    def log: String = os.read(state / "keeper.log")
    def lastJobId: String = os.read(state / "last-jobid").trim
    def cancelled: List[String] = if os.exists(dir / "scancel.args") then os.read.lines(dir / "scancel.args").toList else Nil

    /** Let time pass: jobs end at their limit or crash, and the next one starts. */
    def advance(to: Long): Unit =
      running match
        case Some(j) =>
          val start = j.started.get
          val end = start + (j.limit :: lifetime(start).toList).min
          if end <= to then
            jobs = jobs.map(x => if x.id == j.id then x.copy(ended = Some(end)) else x)
            startNext(end + minute, to)
          else now = to
        case None => startNext(now, to)

    private def startNext(when: Long, to: Long): Unit =
      waiting.headOption match
        case Some(j) if when.max(j.submitted) <= to =>
          jobs = jobs.map(x => if x.id == j.id then x.copy(started = Some(when.max(j.submitted))) else x)
          advance(to)
        case _ => now = to

    private def call(cmd: Seq[String]): os.CommandResult =
      os.write.over(dir / "queue", jobs.filter(_.ended.isEmpty).map { j =>
        val s = if j.started.isDefined then "RUNNING" else "PENDING"
        s"${j.id}|$s|${j.expectedEnd.fold("N/A")(e => show(e) + (if show(e).length == 16 then ":00" else ""))}\n"
      }.mkString)
      os.write.over(dir / "next-id", (jobs.size + 1).toString)
      if down then os.write.over(dir / "down", "") else os.remove(dir / "down")
      os.remove(dir / "sbatch.args")
      val res = os.proc(cmd).call(cwd = dir, check = false, mergeErrIntoOut = true, env = Map(
        "PATH" -> s"$bin:${sys.env("PATH")}", "HOME" -> dir.toString, "USER" -> "someone", "TZ" -> zone.getId,
        "XDG_STATE_HOME" -> (dir / "state").toString, "MODLYPASS_SETTINGS" -> (dir / "settings.conf").toString,
        "KEEPER_NOW" -> now.toString))
      if os.exists(dir / "sbatch.args") then
        val args = os.read(dir / "sbatch.args").trim
        val limit = """ -t (\d+):(\d\d):00 """.r.findFirstMatchIn(args).map(m => m.group(1).toLong * hour + m.group(2).toLong * minute)
        jobs = jobs :+ Job(jobs.size + 1, now, limit.getOrElse(fail(s"no time limit in: $args")), args)
      res

    def keeper(args: String*): os.CommandResult = call(Seq((scripts.get / "keeper.sh").toString) ++ args)
    def hasScheduled: Boolean = os.exists(dir / "at.job")
    /** What `at` does: runs what was scheduled, once. */
    def runScheduled(): os.CommandResult =
      val job = os.read(dir / "at.job")
      os.remove(dir / "at.job")
      call(Seq("bash", "-c", job))
  }

  private def cluster(until: String, now: String, settings: String = "", lifetime: Long => Option[Long] = _ => None)(use: Cluster => Unit): Unit =
    assume(scripts.isDefined, "run inside the repository")
    val c = Cluster(until, at(now), settings, lifetime)
    try use(c) finally os.remove.all(c.dir)

  test("start submits a job, and the next run one that waits for it, both ending at the handover time") {
    cluster("2027-03-21T00:00", "2027-01-11T09:00") { c =>
      val res = c.keeper("start", "--slots", "8", "--ctx", "65536")
      assertEquals(res.exitCode, 0, res.out.text())
      assertEquals(c.jobs.size, 1)
      val args = c.jobs.head.args
      for part <- List("--dependency=singleton", "--reservation=course", "-p gpu-x", "--slots 8 --ctx 65536") do assert(args.contains(part), args)
      assertEquals(os.read(c.dir / "at.when").trim, "now + 10 minutes")
      c.advance(c.now + 10 * minute)
      c.runScheduled()
      assertEquals(c.jobs.size, 2)
      assertEquals(show(c.running.get.expectedEnd.get), "2027-01-14T04:30")
      assertEquals(show(c.running.get.expectedEnd.get + c.waiting.head.limit), "2027-01-17T04:30")
      assert(c.waiting.head.args.contains("--slots 8 --ctx 65536"), "the options are the same in later runs")
      assertEquals(c.lastJobId, "1", "log.sh and stop.sh are about the job that runs")
      c.advance(c.now + 10 * minute)
      c.runScheduled()
      assertEquals(c.jobs.size, 2, "one that runs and one that waits are enough")
      assert(c.keeper("status").out.text().contains("running until 2027-03-21 00:00"))
    }
  }

  test("the whole course: one job at a time, handovers at night, back within minutes after a crash") {
    val crash = at("2027-01-20T14:00")
    // Between these times every job dies after five minutes.
    val (badFrom, badTo) = (at("2027-02-02T10:00"), at("2027-02-02T15:00"))
    def lifetime(start: Long): Option[Long] =
      if start < crash && start + 3 * day > crash && start > crash - 3 * day then Some(crash - start)
      else if start < badFrom && start + 3 * day > badFrom then Some(badFrom - start)
      else if start >= badFrom && start < badTo then Some(5 * minute)
      else None
    cluster("2027-03-21T00:00", "2027-01-11T00:00", lifetime = lifetime) { c =>
      c.keeper("start")
      val until = at("2027-03-21T00:00")
      while c.hasScheduled do
        // Every ten minutes when something happens; otherwise a day at a time, to save test time.
        val calm = c.waiting.nonEmpty && c.running.exists(j => c.now - j.started.get > 20 * minute)
        val nearBad = c.now >= badFrom - hour && c.now < badTo + 2 * hour
        val next = c.now + (if calm && !nearBad then day else 10 * minute)
        c.advance(if c.now < badFrom - hour then next.min(badFrom - hour) else next)
        c.runScheduled()
      assert(c.now >= until && c.log.contains("the keeper stops"), c.log)

      val ran = c.jobs.filter(_.started.isDefined).sortBy(_.started)
      for (a, b) <- ran.zip(ran.drop(1)) do assert(a.ended.exists(_ <= b.started.get), s"two jobs at once: ${a.id} and ${b.id}")
      for j <- ran do assert(j.started.get + j.limit <= until, s"job ${j.id} would outlast the reservation")
      for j <- c.jobs do assert(j.limit <= 72 * hour, s"job ${j.id} is longer than the partition allows")

      val gaps = ran.zip(ran.drop(1)).map((a, b) => (from = a.ended.get, length = b.started.get - a.ended.get))
      val (bad, normal) = gaps.partition(g => g.from >= badFrom && g.from <= badTo + 2 * hour)
      for g <- normal do assert(g.length <= 11 * minute, s"${g.length / 60} minutes without a job from ${show(g.from)}")
      assert(bad.map(_.length).max <= 71 * minute, "after the bad hours a job comes within about an hour")
      val duringBad = c.jobs.count(j => j.submitted >= badFrom && j.submitted <= badTo)
      assert(duringBad <= 10, s"$duringBad jobs while everything crashed")

      val planned = ran.filter(j => j.ended.exists(_ == j.started.get + j.limit)).map(_.ended.get).filter(_ < until - day)
      val atNight = planned.map(t => LocalTime.ofInstant(Instant.ofEpochSecond(t), zone)).count(t => !t.isBefore(LocalTime.of(4, 30)) && t.isBefore(LocalTime.of(4, 35)))
      assert(planned.size >= 18 && planned.size - atNight <= 2, planned.map(show).mkString(" "))
      println(s"[simulation] ${ran.size} jobs; longest time without a job ${normal.map(_.length).max / 60} min, in the bad hours ${bad.map(_.length).max / 60} min; $duringBad jobs in 5 bad hours; ${planned.size} planned ends, $atNight of them 04:30 to 04:35")
      assert(until - ran.last.ended.get <= hour, s"the last job ended ${show(ran.last.ended.get)}")
    }
  }

  test("when squeue does not answer, nothing is submitted, and it goes on when it does") {
    cluster("2027-03-21T00:00", "2027-01-11T09:00") { c =>
      c.keeper("start")
      c.down = true
      for _ <- 1 to 3 do
        c.advance(c.now + 10 * minute)
        c.runScheduled()
      assertEquals(c.jobs.size, 1)
      assertEquals("squeue does not answer".r.findAllIn(c.log).size, 1, "said once")
      c.down = false
      c.advance(c.now + 10 * minute)
      c.runScheduled()
      assertEquals(c.jobs.size, 2)
    }
  }

  test("when sbatch refuses, the reason is in the log, and it tries again") {
    cluster("2027-03-21T00:00", "2027-01-11T09:00") { c =>
      os.write(c.dir / "refuse", "")
      c.keeper("start")
      assert(c.log.contains("could not submit a job: sbatch: error: invalid account"), c.log)
      os.remove(c.dir / "refuse")
      c.advance(c.now + 10 * minute)
      c.runScheduled()
      assertEquals(c.jobs.size, 1)
    }
  }

  test("stop ends the chain, and a new start leaves only one") {
    cluster("2027-03-21T00:00", "2027-01-11T09:00") { c =>
      c.keeper("start")
      val old = os.read(c.dir / "at.job")
      c.now += 1
      c.keeper("start")
      val fresh = os.read(c.dir / "at.job")
      os.write.over(c.dir / "at.job", old)
      c.runScheduled()
      assert(!c.hasScheduled, "the old chain ends")
      os.write(c.dir / "at.job", fresh)
      c.runScheduled()
      assert(c.hasScheduled, "the new one goes on")
      c.keeper("stop", "--jobs")
      assertEquals(c.cancelled, List("-u someone -n modlypass-worker -t PENDING", "-u someone -n modlypass-worker"))
      val jobs = c.jobs.size
      c.runScheduled()
      assert(!c.hasScheduled && c.jobs.size == jobs)
      assert(c.keeper("status").out.text().contains("stopped"))
    }
  }

  test("status tells when the chain is broken, and start needs an end that has not passed") {
    cluster("2027-03-21T00:00", "2027-01-11T09:00") { c =>
      c.keeper("start")
      c.now += 2 * hour
      assert(c.keeper("status").out.text().contains("start it again"))
    }
    for until <- List("", "soon", "2027-01-01T00:00") do
      cluster(until, "2027-01-11T09:00") { c =>
        assertEquals(c.keeper("start").exitCode, 1, until)
        assert(c.jobs.isEmpty && !c.hasScheduled)
      }
  }
}
