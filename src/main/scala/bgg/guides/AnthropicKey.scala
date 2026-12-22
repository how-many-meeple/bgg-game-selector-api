package bgg.guides

import bgg.config.GuidesConfig
import com.typesafe.scalalogging.StrictLogging
import software.amazon.awssdk.services.secretsmanager.SecretsManagerClient
import software.amazon.awssdk.services.secretsmanager.model.GetSecretValueRequest

import scala.util.Try

/** Reads a secret's text, or says why it could not. */
type SecretReader = String => Either[String, String]

/** Where the crawler's Anthropic key comes from. A key set directly (ANTHROPIC_API_KEY, for local runs) wins; otherwise
  * it is read from the Secrets Manager secret the config names, so a deployed key never sits in the template or the
  * function's settings. A secret that is missing, empty or can't be read leaves the key empty, which turns crawling off
  * rather than failing the run.
  */
object AnthropicKey extends StrictLogging:

  def resolve(guides: GuidesConfig, read: SecretReader): GuidesConfig =
    if guides.anthropicApiKey.nonEmpty || guides.anthropicKeySecretId.isEmpty then guides
    else
      read(guides.anthropicKeySecretId) match
        case Right(key) => guides.copy(anthropicApiKey = key)
        case Left(reason) =>
          logger.warn(s"No Anthropic key, so guides are off: $reason")
          guides

  /** Reads secrets with [[client]]. Never puts a secret's value in a message. */
  def secretsManager(client: SecretsManagerClient): SecretReader = id =>
    Try(client.getSecretValue(GetSecretValueRequest.builder().secretId(id).build()).secretString()).toEither.left
      .map(e => s"could not read secret $id (${e.getClass.getSimpleName})")
      .flatMap(text => Option(text).map(_.trim).filter(_.nonEmpty).toRight(s"secret $id is empty"))
