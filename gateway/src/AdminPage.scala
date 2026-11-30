import java.time.{Duration, Instant, ZoneId}
import java.time.format.DateTimeFormatter

/** The admin page's HTML (PRD: Feature adminPage). Pure: everything it shows comes in as
  * arguments, and every value is escaped. No scripts: the page reloads itself with a meta tag.
  */
object AdminPage {

  def escape(s: String): String =
    s.flatMap {
      case '&' => "&amp;"
      case '<' => "&lt;"
      case '>' => "&gt;"
      case '"' => "&quot;"
      case '\'' => "&#39;"
      case c => c.toString
    }

  /** The fields of an application/x-www-form-urlencoded body. */
  def parseForm(body: String): Map[String, String] =
    body.split('&').toList.filter(_.nonEmpty).flatMap { pair =>
      val (k, v) = pair.span(_ != '=')
      try Some(decode(k) -> decode(v.drop(1)))
      catch case _: IllegalArgumentException => None
    }.toMap

  private def decode(s: String): String = java.net.URLDecoder.decode(s, java.nio.charset.StandardCharsets.UTF_8)

  private val style =
    """body{font-family:system-ui,sans-serif;margin:0 auto;padding:16px;max-width:60rem;background:#fff;color:#111}
      |h1{font-size:1.3rem}h2{font-size:1.1rem;margin-top:1.5rem}
      |table{border-collapse:collapse;width:100%;font-size:.9rem}td,th{text-align:left;padding:4px 6px;border-bottom:1px solid #ddd;vertical-align:top}
      |pre{font-size:.75rem;overflow-x:auto;background:#f4f4f4;padding:8px}
      |.card{border:1px solid #ccc;border-radius:6px;padding:8px 12px;margin:8px 0}
      |.ok{color:#176f2c}.warn{color:#a15c00}.bad{color:#b00020}.muted{color:#666}
      |form.login{display:flex;flex-direction:column;gap:8px;max-width:22rem}
      |input{font-size:1rem;padding:6px}button{font-size:1rem;padding:6px 12px}
      |@media (prefers-color-scheme:dark){body{background:#121212;color:#eee}pre{background:#1e1e1e}td,th{border-color:#333}.card{border-color:#444}.muted{color:#aaa}.ok{color:#6fd18a}.warn{color:#f0b35a}.bad{color:#ff7b8a}}""".stripMargin

  private def layout(title: String, body: String, refreshSeconds: Option[Int] = None): String =
    val refresh = refreshSeconds.fold("")(s => s"""<meta http-equiv="refresh" content="$s">""")
    s"""<!doctype html><html lang="en"><head><meta charset="utf-8">
       |<meta name="viewport" content="width=device-width, initial-scale=1">$refresh
       |<title>${escape(title)}</title><style>$style</style></head><body>$body</body></html>""".stripMargin

  /** An ordinary user name and password form, so browsers and password managers offer to save
    * and fill it in. The user name is the admin key's name, the password the key. */
  def loginPage(message: Option[String] = None): String =
    val msg = message.fold("")(m => s"""<p class="bad">${escape(m)}</p>""")
    layout("modlypass admin login",
      s"""<h1>modlypass admin</h1>$msg
         |<form class="login" method="post" action="${AdminAuth.CookiePath}/login">
         |<label for="u">User name</label>
         |<input id="u" name="username" autocomplete="username" required autocapitalize="none" spellcheck="false">
         |<label for="p">Password (admin key)</label>
         |<input id="p" name="password" type="password" autocomplete="current-password" required>
         |<button type="submit">Log in</button>
         |</form>""".stripMargin)

  private def clock(t: Instant, zone: ZoneId): String =
    DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm").withZone(zone).format(t)

  private def ago(t: Instant, now: Instant): String =
    val s = math.max(0L, Duration.between(t, now).toSeconds)
    if s < 120 then s"$s s ago" else if s < 7200 then s"${s / 60} min ago" else s"${s / 3600} h ago"

  private def gib(mib: Long): String = if mib < 0 then "?" else f"${mib / 1024.0}%.1f"

  private def instantText(text: String, zone: ZoneId): String =
    if text.isEmpty then "?" else
      try clock(Instant.parse(text), zone) catch case _: java.time.format.DateTimeParseException => escape(text)

  /** What the page shows. */
  final case class View(
    now: Instant,
    zone: ZoneId,
    user: String,
    version: String,
    startedAt: Instant,
    waiting: Int,
    workers: List[WorkerHub.WorkerView],
    logTail: List[String]
  )

  def page(v: View): String =
    val up = Duration.between(v.startedAt, v.now)
    val summary =
      val state = if v.workers.isEmpty then """<span class="bad">no worker connected: start a job</span>"""
        else s"""<span class="ok">${v.workers.size} worker(s) connected</span>"""
      s"""<p>$state · ${v.waiting} request(s) waiting · gateway ${escape(v.version)}, up ${up.toHours} h ${up.toMinutesPart} min
         |· ${escape(clock(v.now, v.zone))}</p>""".stripMargin

    val workerCards = v.workers.map { w =>
      val st = w.status.fold("""<p class="muted">no status (protocol 1 worker, or none received yet)</p>""") { s =>
        val util = if s.gpuUtilPercent < 0 then "?" else s"${s.gpuUtilPercent} %"
        s"""<table>
           |<tr><th>GPU use</th><td>$util</td><th>GPU memory</th><td>${gib(s.gpuMemUsedMiB)} of ${gib(s.gpuMemTotalMiB)} GiB</td></tr>
           |<tr><th>Model</th><td>${escape(s.model)}</td><th>Context</th><td>${if s.contextLength < 0 then "?" else s.contextLength.toString}</td></tr>
           |<tr><th>Job</th><td>${escape(if s.jobId.isEmpty then "?" else s.jobId)}</td><th>Job ends</th><td>${instantText(s.jobEnds, v.zone)}</td></tr>
           |<tr><th>Served</th><td>${s.served}</td><th>Worker up</th><td>${s.uptimeSeconds / 3600} h ${(s.uptimeSeconds % 3600) / 60} min</td></tr>
           |</table>
           |<p class="muted">status ${w.statusAt.fold("?")(t => ago(t, v.now))}</p>""".stripMargin
      }
      s"""<div class="card"><b>${escape(w.id)}</b> · ${escape(w.hello.node)} · ${escape(w.hello.gpu)} ·
         |busy ${w.busy} of ${w.hello.slots} · protocol ${w.protocol} · key ${escape(w.keyName)} · from ${escape(w.from)} ·
         |connected ${ago(w.connectedAt, v.now)}$st</div>""".stripMargin
    }.mkString

    val jobs = v.workers.flatMap(_.status.toList.flatMap(_.queue)).distinctBy(_.id)
    val queue =
      if jobs.isEmpty then """<p class="muted">no jobs reported (needs a protocol 2 worker)</p>"""
      else
        val rows = jobs.map(j => s"<tr><td>${escape(j.id)}</td><td>${escape(j.state)}</td><td>${escape(j.partition)}</td><td>${instantText(j.start, v.zone)}</td></tr>").mkString
        s"<table><tr><th>Job</th><th>State</th><th>Partition</th><th>Start</th></tr>$rows</table>"

    val log = if v.logTail.isEmpty then """<p class="muted">empty</p>"""
      else s"<pre>${v.logTail.map(escape).mkString("\n")}</pre>"

    layout("modlypass admin",
      s"""<h1>modlypass admin</h1>$summary
         |<h2>Workers</h2>${if workerCards.isEmpty then "" else workerCards}
         |<h2>Your Slurm jobs</h2>$queue
         |<h2>Latest log lines</h2>$log
         |<form method="post" action="${AdminAuth.CookiePath}/logout"><p class="muted">Logged in as ${escape(v.user)} ·
         |reloads every 30 s · <button type="submit">Log out</button></p></form>""".stripMargin,
      refreshSeconds = Some(30))
}
