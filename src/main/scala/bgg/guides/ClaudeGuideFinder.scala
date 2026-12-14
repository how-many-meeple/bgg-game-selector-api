package bgg.guides

import io.circe.parser.parse
import io.circe.syntax.*
import io.circe.{Decoder, Json}
import ox.either.catching
import sttp.client4.*
import sttp.model.StatusCode

import scala.annotation.tailrec
import scala.concurrent.duration.*

// Asks Claude to search the web for a game's rulebook and video. Uses plain HTTP because there is
// no Scala SDK, and the Java one needs far more reflection than suits the shared native image.
class ClaudeGuideFinder(apiKey: String, backend: SyncBackend) extends GuideFinder:
  import ClaudeGuideFinder.*

  def find(search: GuideSearch): Either[GuideSearchFailure, FoundGuides] =
    val question = Json.obj("role" -> "user".asJson, "content" -> GuidePrompt(search).asJson)
    converse(Conversation(List(question)), requestsLeft = MaxRequests)

  // A long search is handed back part way ("pause_turn"), to be continued by sending it again.
  @tailrec
  private def converse(soFar: Conversation, requestsLeft: Int): Either[GuideSearchFailure, FoundGuides] =
    send(soFar) match
      case Left(GuideSearchFailure.NoAnswer(reason, _)) => Left(GuideSearchFailure.NoAnswer(reason, soFar.costUsd))
      case Left(unavailable)                            => Left(unavailable)
      case Right(reply) =>
        val updated = soFar.add(reply)
        reply.stopReason match
          case "end_turn" =>
            readAnswer(reply, updated)
              .toRight(GuideSearchFailure.NoAnswer("unreadable answer", updated.costUsd))
          case "pause_turn" if requestsLeft > 1 => converse(updated, requestsLeft - 1)
          case other => Left(GuideSearchFailure.NoAnswer(s"stopped: $other", updated.costUsd))

  private def send(conversation: Conversation): Either[GuideSearchFailure, Reply] =
    basicRequest
      .post(uri"https://api.anthropic.com/v1/messages")
      .header("x-api-key", apiKey)
      .header("anthropic-version", "2023-06-01")
      .contentType("application/json")
      .body(requestBody(conversation).noSpaces)
      .readTimeout(Timeout)
      .response(asStringAlways)
      .send(backend)
      .catching[SttpClientException]
      .left
      .map(e => GuideSearchFailure.NoAnswer(s"request failed: ${e.getMessage}", 0))
      .flatMap(readReply)

  private def readReply(response: Response[String]): Either[GuideSearchFailure, Reply] =
    if response.code != StatusCode.Ok then
      Left(GuideSearchFailure.Unavailable(s"HTTP ${response.code}: ${response.body.take(300)}"))
    else
      parse(response.body)
        .flatMap(_.as[Reply])
        .left
        .map(e => GuideSearchFailure.NoAnswer(s"unreadable reply: ${e.getMessage}", 0))

  private def readAnswer(reply: Reply, conversation: Conversation): Option[FoundGuides] =
    val seen = SeenAddresses(conversation.replies)
    for
      text <- reply.content.flatMap(_.hcursor.get[String]("text").toOption).lastOption
      answer <- parse(text).flatMap(_.as[Answer]).toOption
    yield FoundGuides(
      rulebook = answer.rulebookUrl.map { url =>
        val edition = EditionMatch.fromKey(answer.editionMatch)
        FoundRulebook(url, answer.rulebookSource, edition, answer.rulebookEdition, seen.contains(url))
      },
      video = answer.videoUrl.map(url => FoundVideo(url, seen.contains(url))),
      costUsd = conversation.costUsd
    )

object ClaudeGuideFinder:
  private val Model = "claude-haiku-5-5"
  private val MaxSearches = 5
  private val MaxRequests = 4
  private val MaxTokens = 12000
  private val Timeout = 3.minutes

  private case class Conversation(
      messages: List[Json],
      replies: List[Json] = Nil,
      container: Option[String] = None,
      costUsd: BigDecimal = 0
  ):
    def add(reply: Reply): Conversation = Conversation(
      messages = messages :+ Json.obj("role" -> "assistant".asJson, "content" -> reply.content.asJson),
      replies = replies ++ reply.content,
      container = reply.container.orElse(container),
      costUsd = costUsd + reply.usage.costUsd
    )

  // Claude Haiku 5.5's prices, in dollars; a prompt over 100K tokens costs five times as much.
  private case class Usage(promptTokens: Long, outputTokens: Long, searches: Int):
    def costUsd: BigDecimal =
      val rate = if promptTokens > 100_000 then 5 else 1
      val tokens = promptTokens * BigDecimal("0.0000001") + outputTokens * BigDecimal("0.0000005")
      tokens * rate + searches * BigDecimal("0.01")

  private given Decoder[Usage] = Decoder.instance { c =>
    for
      input <- c.get[Long]("input_tokens")
      cacheRead <- c.get[Option[Long]]("cache_read_input_tokens")
      cacheWrite <- c.get[Option[Long]]("cache_creation_input_tokens")
      output <- c.get[Long]("output_tokens")
      searches = c.downField("server_tool_use").get[Int]("web_search_requests").getOrElse(0)
    yield Usage(input + cacheRead.getOrElse(0L) + cacheWrite.getOrElse(0L), output, searches)
  }

  private case class Reply(content: List[Json], stopReason: String, container: Option[String], usage: Usage)
  private given Decoder[Reply] = Decoder.instance { c =>
    for
      content <- c.get[List[Json]]("content")
      stopReason <- c.get[String]("stop_reason")
      usage <- c.get[Usage]("usage")
    yield Reply(content, stopReason, c.downField("container").get[String]("id").toOption, usage)
  }

  private case class Answer(
      rulebookUrl: Option[String],
      rulebookSource: String,
      rulebookEdition: Option[String],
      editionMatch: String,
      videoUrl: Option[String]
  )
  private given Decoder[Answer] =
    Decoder.forProduct5("rulebook_url", "rulebook_source", "rulebook_edition", "edition_match", "video_url")(
      Answer.apply
    )

  private val answerSchema: Json =
    val textOrNull = Json.obj("type" -> List("string", "null").asJson)
    def oneOf(values: String*): Json = Json.obj("type" -> "string".asJson, "enum" -> values.asJson)
    val fields = List(
      "rulebook_url" -> textOrNull,
      "rulebook_source" -> oneOf("publisher", "distributor_or_designer", "known_rules_host", "none"),
      "rulebook_edition" -> textOrNull,
      "edition_match" -> oneOf("this_edition", "unsure", "different_edition", "no_rulebook"),
      "video_url" -> textOrNull,
      "notes" -> Json.obj("type" -> "string".asJson)
    )
    Json.obj(
      "type" -> "object".asJson,
      "additionalProperties" -> false.asJson,
      "required" -> fields.map(_._1).asJson,
      "properties" -> Json.fromFields(fields)
    )

  private def requestBody(conversation: Conversation): Json =
    val webSearch = Json.obj(
      "type" -> "web_search_20260318".asJson,
      "name" -> "web_search".asJson,
      "max_uses" -> MaxSearches.asJson
    )
    val fields = List(
      "model" -> Model.asJson,
      "max_tokens" -> MaxTokens.asJson,
      "messages" -> conversation.messages.asJson,
      "tools" -> Json.arr(webSearch),
      "output_config" -> Json.obj(
        "effort" -> "medium".asJson,
        "format" -> Json.obj("type" -> "json_schema".asJson, "schema" -> answerSchema)
      )
    )
    Json.fromFields(fields ++ conversation.container.map("container" -> _.asJson))

/** The addresses the searches returned: as results, or quoted in what Claude printed while sifting them. */
private class SeenAddresses(replies: List[Json]):
  private val results: Set[String] =
    replies.flatMap(_.findAllByKey("url")).flatMap(_.asString).map(WebAddress.key).toSet
  private val printed: String = replies.flatMap(_.findAllByKey("stdout")).flatMap(_.asString).mkString("\n")

  def contains(url: String): Boolean = results(WebAddress.key(url)) || printed.contains(url)
