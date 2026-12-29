import language.experimental.safe

/** The settings that the students' coding agent fetches from the gateway (PRD: Feature
  * clientSettings): the template client/opencode/opencode.json with the gateway's address filled in.
  * Pure, in safe mode; the gateway reads the template and answers.
  */
object ClientSettings {

  /** The address in the template. */
  val TemplateUrl = "https://<public-host>/modlypass"

  /** The gateway's address on the internet. HTTPS, since keys are sent there, and only characters
    * that need no escaping in JSON.
    */
  def parsePublicUrl(s: String): Either[String, Option[String]] =
    val url = s.trim.stripSuffix("/")
    if url.isEmpty then Right(None)
    else if "https://[A-Za-z0-9.-]+(:[0-9]+)?/modlypass".r.matches(url) then Right(Some(url))
    else Left(s"PUBLIC_URL must be like $TemplateUrl, got '$s'")

  def fill(template: String, publicUrl: String): String = template.replace(TemplateUrl, publicUrl)
}
