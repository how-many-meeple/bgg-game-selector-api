package bgg.guides

import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

class WebAddressSpec extends AnyWordSpec with Matchers:

  "parsePublic" should:
    "accept a public https address" in:
      WebAddress.parsePublic("https://cdn.1j1ju.com/medias/rules.pdf") shouldBe defined

    List(
      "http://example.com/rules.pdf",
      "https://localhost/rules",
      "https://127.0.0.1/rules",
      "https://169.254.169.254/latest/meta-data",
      "https://[::1]/rules",
      "https://router.local/rules",
      "https://example.com:8443/rules",
      "https://user:pass@example.com/rules",
      "javascript:alert(1)",
      "not an address"
    ).foreach(url => s"refuse $url" in (WebAddress.parsePublic(url) shouldBe None))

  "youTubeId" should:
    "read every usual spelling" in:
      List(
        "http://www.youtube.com/watch?v=qbun8S6aeTw",
        "https://m.youtube.com/watch?t=9&v=qbun8S6aeTw",
        "https://youtu.be/qbun8S6aeTw?t=9"
      ).map(WebAddress.youTubeId).distinct shouldBe List(Some("qbun8S6aeTw"))

    "ignore other addresses" in:
      List("https://youtube.com/@channel", "https://youtube.com.evil.com/watch?v=qbun8S6aeTw", "https://youtu.be/x")
        .flatMap(WebAddress.youTubeId) shouldBe Nil

  "key" should:
    "match spellings of one address" in:
      WebAddress.key("http://www.example.com/a%20b/") shouldBe WebAddress.key("https://example.com/a b")

    "cope with a stray percent sign" in:
      WebAddress.key("https://example.com/100%") shouldBe "example.com/100%"

  "isOn" should:
    "match a host and its subdomains, not lookalikes" in:
      val hosts = List("example.com")
      WebAddress.isOn(hosts, "https://www.example.com/a") shouldBe true
      WebAddress.isOn(hosts, "https://files.example.com/a") shouldBe true
      WebAddress.isOn(hosts, "https://notexample.com/a") shouldBe false
