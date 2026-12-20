package quality

/** Where answers live: `<out>/answers/<task>/<level>/a<k>.json`, plus `<out>/long/<id>.json`. */
object Answers {
  def file(out: os.Path, task: String, level: Level, k: Int): os.Path =
    out / "answers" / task / level.label / s"a$k.json"

  def longFile(out: os.Path, id: String): os.Path = out / "long" / s"$id.json"

  def write(p: os.Path, v: ujson.Value): Unit = os.write.over(p, ujson.write(v, indent = 2), createFolders = true)

  def read(p: os.Path): Option[ujson.Value] = if os.isFile(p) then Some(ujson.read(os.read(p))) else None

  /** The visible answer text of a saved answer ("" if none). */
  def content(v: ujson.Value): String = v.obj.get("content").flatMap(_.strOpt).getOrElse("")

  private val Fence = """(?ms)^[ \t]*```[ \t]*([A-Za-z0-9_+-]*)[^\n]*\n(.*?)^[ \t]*```[ \t]*$""".r

  /** Pure: all fenced code blocks as (language tag in lower case, body). A block opened with ```
    * (and maybe a language tag) runs to the next line that is only ```. */
  def blocks(text: String): List[(lang: String, body: String)] =
    Fence.findAllMatchIn(text).map(m => (lang = m.group(1).toLowerCase, body = m.group(2).stripTrailing)).toList

  /** Pure: the first block in language `lang`; with `anyBlock`, else the first block of any kind. */
  def codeBlock(text: String, lang: String, anyBlock: Boolean = false): Option[String] = {
    val bs = blocks(text)
    bs.find(_.lang == lang).orElse(if anyBlock then bs.headOption else None).map(_.body)
  }
}
