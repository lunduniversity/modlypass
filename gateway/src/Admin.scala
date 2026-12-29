import java.time.Instant
import Server.Exchange

/** The admin page's effects (PRD: Feature adminPage): sessions, failed attempts, the key store,
  * the log file. The rules are in AdminAuth (pure, safe mode), the HTML in AdminPage (pure).
  *
  * Reachable like the API: on loopback, or through the trusted reverse proxy over HTTPS.
  * Read-only: nothing on the page changes the gateway.
  */
final class Admin(s: Gateway.Settings, hub: WorkerHub, startedAt: Instant, log: String => Unit) {
  import AdminAuth.*

  private val sessions = Concurrent.KeyValueStore[String, (name: String, expires: Long)]()
  private val failures = Concurrent.KeyValueStore[String, List[Long]]()
  private val random = java.security.SecureRandom()

  private def nowSeconds: Long = Instant.now().getEpochSecond

  private def newToken(): String =
    val bytes = new Array[Byte](32)
    random.nextBytes(bytes)
    java.util.Base64.getUrlEncoder.withoutPadding.encodeToString(bytes)

  /** Whether an admin key with this name still exists, so revoking the key ends its sessions. */
  private def adminExists(name: String): Boolean =
    KeyStore.load(s.keysFile).toOption.exists(_.exists(e => e.isActive && e.kind == Keys.Kind.Admin && e.name == name))

  /** The logged-in admin's name, if the request carries a valid session. */
  private def sessionUser(ex: Exchange): Option[String] =
    cookie(ex.header("Cookie"), CookieName).flatMap { token =>
      sessions.get(token) match
        case Some(sess) if sessionValid(sess.expires, nowSeconds) && adminExists(sess.name) => Some(sess.name)
        case Some(_) => sessions.remove(token); None
        case None => None
    }

  private def html(ex: Exchange, status: Int, body: String, extra: Seq[(String, String)] = Nil): (status: Int, bytes: Long) =
    (status = status, bytes = ex.respond(status, "text/html; charset=utf-8", body, securityHeaders ++ extra))

  private def seeOther(ex: Exchange, extra: Seq[(String, String)] = Nil): (status: Int, bytes: Long) =
    ex.redirect(303, CookiePath, securityHeaders ++ extra)
    (status = 303, bytes = 0L)

  /** The last lines of the metadata log (metadata only: it never holds content or keys). */
  /** Enough lines that 30 interesting ones usually remain after the page's filter. */
  private def logTail(lines: Int = 400): List[String] =
    try
      val file = s.logFile
      if !java.nio.file.Files.exists(file) then Nil
      else scala.util.Using.resource(java.io.RandomAccessFile(file.toFile, "r")) { raf =>
        val from = math.max(0L, raf.length() - 64 * 1024)
        val buf = new Array[Byte]((raf.length() - from).toInt)
        raf.seek(from)
        raf.readFully(buf)
        val all = new String(buf, java.nio.charset.StandardCharsets.UTF_8).linesIterator.toList
        (if from > 0 then all.drop(1) else all).takeRight(lines) // the first line may be cut
      }
    catch case _: java.io.IOException => Nil

  /** Handle a request under /modlypass/admin. Returns the status, body bytes and the admin's name. */
  def handle(ex: Exchange): (status: Int, bytes: Long, user: Option[String]) =
    val remote = ex.remoteAddress.getHostAddress
    val from = Access.realAddress(remote, ex.header("X-Forwarded-For"), s.trustedProxy)
    Access.checkApiOrigin(remote, ex.header("X-Forwarded-Proto"), s.trustedProxy) match
      case Left(_) =>
        val r = html(ex, 403, AdminPage.loginPage(Some("Use https:// through the gateway's public address.")))
        (status = r.status, bytes = r.bytes, user = None)
      case Right(_) =>
        val user = sessionUser(ex)
        val r = (ex.path.stripSuffix("/"), ex.method) match
          case (CookiePath, "GET" | "HEAD") =>
            user match
              case Some(name) =>
                html(ex, 200, AdminPage.page(AdminPage.View(Instant.now(), java.time.ZoneId.systemDefault(), name,
                  Gateway.Version, startedAt, hub.status.waiting, hub.views, logTail())))
              case None => html(ex, 200, AdminPage.loginPage())
          case (p, "POST") if p == s"$CookiePath/login" => login(ex, from)
          case (p, "POST") if p == s"$CookiePath/logout" =>
            cookie(ex.header("Cookie"), CookieName).foreach(sessions.remove)
            seeOther(ex, Seq("Set-Cookie" -> clearedCookie))
          case (p, _) if p == s"$CookiePath/login" || p == s"$CookiePath/logout" => seeOther(ex)
          case _ => html(ex, 404, AdminPage.loginPage(Some("No such page.")))
        (status = r.status, bytes = r.bytes, user = user)

  private def login(ex: Exchange, from: String): (status: Int, bytes: Long) =
    val now = nowSeconds
    val recent = recentFailures(failures.get(from).getOrElse(Nil), now)
    if !mayTry(recent, now) then
      html(ex, 429, AdminPage.loginPage(Some("Too many failed attempts. Wait 15 minutes and try again.")))
    else
      val form = AdminPage.parseForm(new String(ex.readBody(), java.nio.charset.StandardCharsets.UTF_8))
      val name = form.getOrElse("username", "").trim
      val key = form.getOrElse("password", "").trim
      KeyStore.check(s.keysFile, Keys.Kind.Admin, key) match
        case Right(Some(entry)) if entry.name == name =>
          failures.remove(from)
          sessions.snapshot.foreach((t, sess) => if !sessionValid(sess.expires, now) then sessions.remove(t))
          val token = newToken()
          sessions.put(token, (name = entry.name, expires = now + SessionSeconds))
          log(s"${Instant.now()} ADMIN login user=${Gateway.safeToken(entry.name)} from=${Gateway.safeToken(from)}")
          seeOther(ex, Seq("Set-Cookie" -> sessionCookie(token)))
        case Left(problem) =>
          log(s"key store problem: $problem")
          html(ex, 503, AdminPage.loginPage(Some("The gateway cannot check keys right now.")))
        case _ =>
          failures.put(from, now :: recent)
          // The typed user name is not logged: it might be a password typed into the wrong field.
          log(s"${Instant.now()} ADMIN login failed from=${Gateway.safeToken(from)}")
          html(ex, 401, AdminPage.loginPage(Some("Wrong user name or password.")))
}
