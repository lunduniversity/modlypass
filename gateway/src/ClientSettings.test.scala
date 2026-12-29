class ClientSettingsTest extends munit.FunSuite {
  import ClientSettings.*

  private val url = "https://gw.example/modlypass"

  test("PUBLIC_URL: HTTPS and the gateway's path, or nothing") {
    assertEquals(parsePublicUrl(""), Right(None))
    assertEquals(parsePublicUrl(s" $url/ "), Right(Some(url)))
    for bad <- List("http://gw.example/modlypass", "https://gw.example", s"$url/v1", TemplateUrl, "https://a\"b/modlypass") do
      assert(parsePublicUrl(bad).left.exists(_.startsWith("PUBLIC_URL")), bad)
  }

  test("the template becomes settings that allow only this gateway, and hold no key") {
    val text = fill(Gateway.settingsTemplate, url)
    assert(!text.contains("<") && !text.contains("mpk_"), text)
    val json = ujson.read(text)
    val providers = json("provider").obj
    assertEquals(providers.keys.toList, List("modlypass"))
    assertEquals(json("enabled_providers").arr.map(_.str).toList, List("modlypass"), "otherwise OpenCode may use a model in the cloud")
    val ours = providers("modlypass")
    assertEquals(ours("options")("baseURL").str, s"$url/v1")
    assertEquals(ours("options")("apiKey").str, "{file:./modlypass-key}")
    assertEquals(json("model").str, s"modlypass/${ours("models").obj.keys.head}")
  }
}
