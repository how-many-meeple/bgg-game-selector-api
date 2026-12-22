package bgg.guides

import bgg.config.GuidesConfig
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

class AnthropicKeySpec extends AnyWordSpec with Matchers:

  private def config(key: String = "", secretId: String = "") =
    GuidesConfig(
      anthropicApiKey = key,
      dailyLimit = 5,
      cardsDailyLimit = 5,
      trustedHosts = Nil,
      anthropicKeySecretId = secretId
    )

  private def failIfRead: SecretReader = id => fail(s"read $id")

  "AnthropicKey.resolve" should:
    "keep a key that was set directly, without reading the secret" in:
      AnthropicKey.resolve(config(key = "direct", secretId = "prod/key"), failIfRead).anthropicApiKey shouldBe "direct"

    "read the key from the named secret" in:
      var asked = List.empty[String]
      val reader: SecretReader = id =>
        asked = asked :+ id
        Right("from-secret")

      AnthropicKey.resolve(config(secretId = "prod/key"), reader).anthropicApiKey shouldBe "from-secret"
      asked shouldBe List("prod/key")

    "leave guides off when the secret can't be read" in:
      val resolved = AnthropicKey.resolve(config(secretId = "prod/key"), _ => Left("not found"))

      resolved.anthropicApiKey shouldBe ""
      resolved.searchesPerDay shouldBe 0
      resolved.cardsPerDay shouldBe 0

    "leave guides off when there is neither a key nor a secret" in:
      val resolved = AnthropicKey.resolve(config(), failIfRead)

      resolved.searchesPerDay shouldBe 0
      resolved.cardsPerDay shouldBe 0
