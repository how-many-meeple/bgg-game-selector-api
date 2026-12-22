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
    """You write player-aid quick references for board games.
      |
      |You are given one rulebook as a PDF. Build the reference ONLY from that rulebook. Do not use anything you know about the game from elsewhere; if the rulebook does not say something, leave it out.
      |
      |The reference is for people who have already learned the game and are mid-play. It is not a tutorial. Wherever the rulebook allows, it explains three things:
      |1. Turn order, in "sequences": the round, the turn, its phases, and any sequence of its own such as combat or end of round.
      |2. The rules needed mid-game, in "rules": how a key thing works (combat strength, adjacency, hand limit, ties), each as a name and one line.
      |3. What the game's symbols mean, in "symbols": icons, tokens and keywords on the board, cards and pieces, each as a name and one line.
      |
      |First look for the rulebook's own quick reference, turn summary or player aid page. If it has one, follow its structure: the same sequences, steps, order and names. Only build your own structure where it has none.
      |
      |Sequences:
      |- Put steps in the order they happen, numbered as the rulebook does. Name rounds, phases and actions as the rulebook names them.
      |- Use "who" for who acts ("each player", "attacker", "A then H") and "condition" for when or how a step applies ("skipped on round 1", "if applicable"). Set "optional" for steps players may skip.
      |- Use "details" for a step's sub-steps, in order, or for an option's add-ons, starting "Optional:" where they are optional.
      |- When a group of steps can be done in any order, make them a sequence with order "any_order". When players pick from options, make the options a sequence with order "choose" and say how many in "choose" ("up to 1", "exactly 2").
      |- When a step is spelled out by its own sequence, such as a phase, put that sequence's name in the step's "expands", and add the sequence.
      |- Use "applies_to" when a sequence holds only for part of the game: some chapters, scenarios, player counts or variants.
      |
      |Everything:
      |- Write every item in your own words. Never copy sentences from the rulebook; a few words of game terms (card names, action names, symbol names) are fine.
      |- Keep each item to one short line, at most 20 words.
      |- Include every cost and resource an action needs: a missing cost is a wrong rule.
      |- "often_forgotten" is for rules that players commonly miss or get wrong: exceptions, limits, timing, end-of-round upkeep. Pick at most 6, the ones that matter most.
      |- "goal" and "game_end" are one line each. "setup" and "scoring" stay short: the reference is mostly for play.
      |- Give the PDF page number (1 = first page of the file) each item comes from, or 0 if it has none.
      |- Leave text fields empty and lists empty where the rulebook says nothing.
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
  private val page: Json = Json.obj("type" -> "integer".asJson)
  private val line: Json = obj("text" -> text, "page" -> page)
  private val entry: Json = obj("name" -> text, "text" -> text, "page" -> page)
  private val step: Json = obj(
    "text" -> text,
    "who" -> text,
    "condition" -> text,
    "optional" -> Json.obj("type" -> "boolean".asJson),
    "page" -> page,
    "details" -> list(line),
    "expands" -> list(text)
  )
  private val sequence: Json = obj(
    "name" -> text,
    "applies_to" -> text,
    "order" -> Json.obj("type" -> "string".asJson, "enum" -> List("in_order", "any_order", "choose").asJson),
    "choose" -> text,
    "steps" -> list(step)
  )

  val value: Json = obj(
    "edition" -> text,
    "players" -> text,
    "goal" -> text,
    "game_end" -> line,
    "turn_summary" -> text,
    "sequences" -> list(sequence),
    "rules" -> list(entry),
    "symbols" -> list(entry),
    "setup" -> list(line),
    "scoring" -> list(line),
    "often_forgotten" -> list(line),
    "uncertain" -> list(text)
  )
