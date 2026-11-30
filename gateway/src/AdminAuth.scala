import language.experimental.safe

/** Pure rules for the admin page's login (PRD: Feature adminPage). Compiled in safe mode. The
  * effects (random session tokens, the key store, the clock) live in the gateway.
  */
object AdminAuth {

  val CookieName = "modlypass_admin"
  val CookiePath = "/modlypass/admin"

  /** How long a login lasts, and how many failed attempts an address gets per window. */
  val SessionSeconds: Long = 12 * 3600
  val MaxFailures = 5
  val FailureWindowSeconds: Long = 15 * 60

  /** The value of one cookie in a Cookie header ("a=1; b=2"). */
  def cookie(header: Option[String], name: String): Option[String] =
    header.toList.flatMap(_.split(';').toList).map(_.trim).collectFirst {
      case c if c.startsWith(name + "=") => c.drop(name.length + 1)
    }.filter(_.nonEmpty)

  /** The session cookie: not readable by scripts, sent only over HTTPS (browsers treat localhost
    * as secure too) and never along with requests from other sites. */
  def sessionCookie(token: String): String =
    s"$CookieName=$token; Path=$CookiePath; Max-Age=$SessionSeconds; HttpOnly; Secure; SameSite=Strict"

  def clearedCookie: String =
    s"$CookieName=; Path=$CookiePath; Max-Age=0; HttpOnly; Secure; SameSite=Strict"

  /** The failures still inside the window, in seconds since some epoch. */
  def recentFailures(failures: List[Long], now: Long): List[Long] =
    failures.filter(t => now - t < FailureWindowSeconds)

  /** Whether an address may try to log in now. */
  def mayTry(failures: List[Long], now: Long): Boolean =
    recentFailures(failures, now).size < MaxFailures

  /** A session is valid until it expires; `expires` and `now` in seconds. */
  def sessionValid(expires: Long, now: Long): Boolean = now < expires

  /** Headers for every admin reply: never cached, never framed, nothing loaded from elsewhere,
    * no scripts at all, forms only to this site. */
  val securityHeaders: Seq[(String, String)] = Seq(
    "Cache-Control" -> "no-store",
    "Content-Security-Policy" ->
      "default-src 'none'; style-src 'unsafe-inline'; form-action 'self'; frame-ancestors 'none'; base-uri 'none'",
    "X-Content-Type-Options" -> "nosniff",
    "Referrer-Policy" -> "no-referrer"
  )
}
