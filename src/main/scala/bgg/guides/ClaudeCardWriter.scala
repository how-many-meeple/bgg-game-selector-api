package bgg.guides

import bgg.domain.GameId
import io.circe.parser.parse
import io.circe.syntax.*
import io.circe.{ACursor, Decoder, Json}
import ox.either.catching
import sttp.client4.*
import sttp.model.{StatusCode, Uri}

import scala.concurrent.duration.*

/** Has Claude read each rulebook (by its address, so the PDF never passes through here) and write a play card, using
  * the Message Batches API. Plain HTTP, like ClaudeGuideFinder.
  */
class ClaudeCardWriter(apiKey: String, backend: SyncBackend) extends PlayCardWriter:
  import ClaudeCardWriter.*

  def submit(requests: List[CardRequest]): Either[CardWriterFailure, BatchId] =
    val body = Json.obj("requests" -> requests.map(batchEntry).asJson)
    call(basicRequest.post(BatchesUri).contentType("application/json").body(body.noSpaces))
      .flatMap(json => json.hcursor.get[String]("id").left.map(e => unreadable(e.getMessage)))
      .map(BatchId(_))

  def progress(batch: BatchId): Either[CardWriterFailure, BatchProgress] =
    call(basicRequest.get(uri"$BatchesUri/${batch.value}")).flatMap { json =>
      val cursor = json.hcursor
      cursor.get[String]("processing_status") match
        case Right("ended") =>
          cursor.get[String]("results_url").left.map(e => unreadable(e.getMessage)).flatMap(fetchResults)
        case Right(_) => Right(BatchProgress.Working)
        case Left(e)  => Left(unreadable(e.getMessage))
    }

  private def fetchResults(address: String): Either[CardWriterFailure, BatchProgress] =
    Uri
      .parse(address)
      .left
      .map(unreadable)
      .flatMap(uri => send(basicRequest.get(uri)))
      .map(lines => BatchProgress.Ended(lines.linesIterator.filter(_.trim.nonEmpty).flatMap(readResult).toList))

  private def call(request: Request[Either[String, String]]): Either[CardWriterFailure, Json] =
    send(request).flatMap(body => parse(body).left.map(e => unreadable(e.getMessage)))

  private def send(request: Request[Either[String, String]]): Either[CardWriterFailure, String] =
    request
      .header("x-api-key", apiKey)
      .header("anthropic-version", ApiVersion)
      .readTimeout(Timeout)
      .response(asStringAlways)
      .send(backend)
      .catching[SttpClientException]
      .left
      .map(e => CardWriterFailure.Unavailable(s"request failed: ${e.getMessage}"))
      .flatMap { response =>
        if response.code == StatusCode.Ok then Right(response.body)
        else Left(CardWriterFailure.Unavailable(s"HTTP ${response.code}: ${response.body.take(300)}"))
      }

object ClaudeCardWriter:
  private val BatchesUri = uri"https://api.anthropic.com/v1/messages/batches"
  private val ApiVersion = "2023-06-01"
  private val Model = "claude-opus-5-5"
  private val MaxTokens = 16000
  private val Timeout = 1.minute
  private val IdPrefix = "game-"
  // Claude Opus 5.5 at the batch discount: half of $4 and $20 a million tokens.
  private val InputPrice = BigDecimal("0.000002")
  private val OutputPrice = BigDecimal("0.00001")

  private def unreadable(reason: String): CardWriterFailure =
    CardWriterFailure.Unavailable(s"unreadable reply: $reason")

  private[guides] val Instructions: String =
    """You write player-aid reference cards for board games.
      |
      |You are given one rulebook as a PDF. Build the card ONLY from that rulebook. Do not use anything you know about the game from elsewhere; if the rulebook does not say something, leave it out.
      |
      |The card is a reminder for people who have already learned the game and are mid-play. It is not a tutorial.
      |- Write every item in your own words. Never copy sentences from the rulebook; a few words of game terms (card names, action names) are fine.
      |- Keep each item to one short line, at most 20 words.
      |- Put turn structure in the order it happens. Name phases and actions as the rulebook names them.
      |- Include every cost and resource an action needs: a missing cost is a wrong rule.
      |- "often_forgotten" is for rules that players commonly miss or get wrong: exceptions, limits, timing, end-of-round upkeep. Pick at most 6, the ones that matter most.
      |- Give the PDF page number (1 = first page of the file) each item comes from.
      |- If something in the rulebook is ambiguous or you could not find it, say so in "uncertain" rather than guessing.
      |- If the document is not a rulebook for this game, return empty lists and say so in "uncertain".""".stripMargin

  private def batchEntry(request: CardRequest): Json =
    val document = Json.obj(
      "type" -> "document".asJson,
      "source" -> Json.obj("type" -> "url".asJson, "url" -> request.rulebookUrl.asJson)
    )
    val ask = Json.obj("type" -> "text".asJson, "text" -> s"Make the reference card for ${request.name}.".asJson)
    val params = Json.obj(
      "model" -> Model.asJson,
      "max_tokens" -> MaxTokens.asJson,
      "system" -> Instructions.asJson,
      "messages" -> Json.arr(Json.obj("role" -> "user".asJson, "content" -> Json.arr(document, ask))),
      "output_config" -> Json.obj(
        "effort" -> "medium".asJson,
        "format" -> Json.obj("type" -> "json_schema".asJson, "schema" -> CardSchema.value)
      )
    )
    Json.obj("custom_id" -> s"$IdPrefix${request.gameId.value}".asJson, "params" -> params)

  // A line whose game can't be told is skipped: its game stays requested until the batch's
  // missing results are given up on.
  private def readResult(line: String): Option[CardResult] =
    for
      json <- parse(line).toOption
      cursor = json.hcursor
      gameId <- cursor.get[String]("custom_id").toOption.flatMap(idOf)
      result = cursor.downField("result")
    yield result.get[String]("type") match
      case Right("succeeded") => readMessage(gameId, result.downField("message"))
      case Right("errored") =>
        val reason = result.downField("error").downField("error").get[String]("message").getOrElse("unknown")
        CardResult.NotWritten(gameId, s"errored: $reason", 0)
      case Right(other) => CardResult.NotWritten(gameId, other, 0)
      case Left(_)      => CardResult.NotWritten(gameId, "unreadable result", 0)

  private def idOf(customId: String): Option[GameId] =
    customId.stripPrefix(IdPrefix).toIntOption.map(GameId(_))

  private def readMessage(gameId: GameId, message: ACursor): CardResult =
    val cost = message.get[Usage]("usage").fold(_ => BigDecimal(0), _.costUsd)
    val card =
      for
        _ <- message.get[String]("stop_reason").toOption.filter(_ == "end_turn").toRight("stopped early")
        text <- textOf(message).toRight("no text")
        card <- parse(text).flatMap(_.as[PlayCard]).left.map(_ => "unreadable card")
      yield card
    card.fold(reason => CardResult.NotWritten(gameId, reason, cost), CardResult.Written(gameId, _, cost))

  private def textOf(message: ACursor): Option[String] =
    message
      .get[List[Json]]("content")
      .toOption
      .flatMap(_.flatMap(block => block.hcursor.get[String]("text").toOption).lastOption)

  private case class Usage(inputTokens: Long, outputTokens: Long):
    def costUsd: BigDecimal = inputTokens * InputPrice + outputTokens * OutputPrice

  private given Decoder[Usage] = Decoder.instance { c =>
    for
      input <- c.get[Long]("input_tokens")
      cacheRead <- c.get[Option[Long]]("cache_read_input_tokens")
      cacheWrite <- c.get[Option[Long]]("cache_creation_input_tokens")
      output <- c.get[Long]("output_tokens")
    yield Usage(input + cacheRead.getOrElse(0L) + cacheWrite.getOrElse(0L), output)
  }

/** The JSON schema Claude's answer must follow: PlayCard's fields. */
private object CardSchema:
  private def obj(fields: (String, Json)*): Json = Json.obj(
    "type" -> "object".asJson,
    "additionalProperties" -> false.asJson,
    "required" -> fields.map(_._1).asJson,
    "properties" -> Json.fromFields(fields)
  )
  private def list(item: Json): Json = Json.obj("type" -> "array".asJson, "items" -> item)
  private val text: Json = Json.obj("type" -> "string".asJson)
  private val line: Json = obj("text" -> text, "page" -> Json.obj("type" -> "integer".asJson))

  val value: Json = obj(
    "edition" -> text,
    "players" -> text,
    "goal" -> text,
    "game_end" -> line,
    "setup" -> list(line),
    "turn_summary" -> text,
    "phases" -> list(obj("name" -> text, "steps" -> list(line))),
    "scoring" -> list(line),
    "often_forgotten" -> list(line),
    "uncertain" -> list(text)
  )
