package bgg.guides

import bgg.TestFixtures.testGame
import io.circe.Json
import io.circe.parser.parse
import io.circe.syntax.*
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec
import sttp.client4.*
import sttp.client4.testing.{ResponseStub, SyncBackendStub}
import sttp.model.StatusCode

import scala.collection.mutable

class ClaudeGuideFinderSpec extends AnyWordSpec with Matchers:

  private val search =
    GuideSearch(testGame(13, "Catan").copy(publishers = Some(List("KOSMOS"))), VideoNeed.Wanted, Nil)
  private val rules = "https://publisher.com/r.pdf"
  private val video = "https://www.youtube.com/watch?v=aaaaaaaaaaa"

  private val answerText: Json =
    val answer = Json.obj(
      "rulebook_url" -> rules.asJson,
      "rulebook_source" -> "publisher".asJson,
      "rulebook_edition" -> "2020".asJson,
      "edition_match" -> "this_edition".asJson,
      "video_url" -> video.asJson,
      "notes" -> "Sure.".asJson
    )
    Json.obj("type" -> "text".asJson, "text" -> answer.noSpaces.asJson)

  private val result = Json.obj(
    "type" -> "web_search_tool_result".asJson,
    "content" -> Json.arr(Json.obj("type" -> "web_search_result".asJson, "url" -> rules.asJson))
  )

  private val printed = Json.obj(
    "type" -> "code_execution_tool_result".asJson,
    "content" -> Json.obj("stdout" -> s"Rules: $rules".asJson)
  )

  // Costs 4.6 cents unless given more input: 4 searches, and 0.6 cents of tokens
  private def reply(stop: String, content: List[Json], inputTokens: Int = 50_000): (String, StatusCode) =
    val usage = Json.obj(
      "input_tokens" -> inputTokens.asJson,
      "output_tokens" -> 2000.asJson,
      "server_tool_use" -> Json.obj("web_search_requests" -> 4.asJson)
    )
    val body = Json.obj(
      "content" -> content.asJson,
      "stop_reason" -> stop.asJson,
      "container" -> Json.obj("id" -> "container_1".asJson),
      "usage" -> usage
    )
    (body.noSpaces, StatusCode.Ok)

  private class Api(replies: (String, StatusCode)*):
    val requests: mutable.ListBuffer[Json] = mutable.ListBuffer.empty
    val keys: mutable.ListBuffer[Option[String]] = mutable.ListBuffer.empty
    private val backend = SyncBackendStub.whenRequestMatchesPartial { case r =>
      keys += r.header("x-api-key")
      requests += parse(r.body.asInstanceOf[StringBody].s).toOption.get
      val (body, code) = replies(requests.size - 1)
      ResponseStub.adjust(body, code)
    }
    def find(): Either[GuideSearchFailure, FoundGuides] = ClaudeGuideFinder("key-1", backend).find(search)

  "ClaudeGuideFinder" should:
    "give the links found, whether each was in a result, and the cost" in:
      val api = Api(reply("end_turn", List(result, answerText)))
      api.find() shouldBe Right(
        FoundGuides(
          Some(FoundRulebook(rules, "publisher", EditionMatch.ThisEdition, Some("2020"), seen = true)),
          Some(FoundVideo(video, seen = false)),
          BigDecimal("0.046")
        )
      )
      api.keys.toList shouldBe List(Some("key-1"))

    "count an address Claude printed from its results as seen" in:
      Api(reply("end_turn", List(printed, answerText))).find().map(_.rulebook.map(_.seen)) shouldBe Right(Some(true))

    "charge five times the token price for a prompt over 100K tokens" in:
      Api(reply("end_turn", List(answerText), inputTokens = 200_000)).find().map(_.costUsd) shouldBe
        Right(BigDecimal("0.145"))

    "carry on a search handed back part way" in:
      val api = Api(reply("pause_turn", List(result)), reply("end_turn", List(answerText)))
      val found = api.find()
      found.map(_.costUsd) shouldBe Right(BigDecimal("0.092"))
      found.map(_.rulebook.map(_.seen)) shouldBe Right(Some(true))
      val second = api.requests(1).hcursor
      second.get[String]("container") shouldBe Right("container_1")
      second.downField("messages").values.map(_.size) shouldBe Some(2)

    "give up, keeping the cost, when a search never ends or is refused" in:
      val paused = reply("pause_turn", List(result))
      Api(paused, paused, paused, paused).find() shouldBe
        Left(GuideSearchFailure.NoAnswer("stopped: pause_turn", BigDecimal("0.184")))
      Api(reply("refusal", Nil)).find() shouldBe
        Left(GuideSearchFailure.NoAnswer("stopped: refusal", BigDecimal("0.046")))

    "report an answer or a reply it can't read" in:
      Api(reply("end_turn", List(Json.obj("text" -> "sorry".asJson)))).find() shouldBe
        Left(GuideSearchFailure.NoAnswer("unreadable answer", BigDecimal("0.046")))
      Api(("<html>", StatusCode.Ok)).find() should matchPattern { case Left(_: GuideSearchFailure.NoAnswer) => }

    "report the service as unavailable on an error status" in:
      Api(("no credit", StatusCode.BadRequest)).find() shouldBe
        Left(GuideSearchFailure.Unavailable("HTTP 400: no credit"))

    "report a lost connection as no answer, so other games are still tried" in:
      val lost = SyncBackendStub.whenAnyRequest.thenThrow(
        SttpClientException.ReadException(basicRequest.get(uri"https://a.com"), java.io.IOException("reset"))
      )
      ClaudeGuideFinder("k", lost).find(search) should matchPattern { case Left(_: GuideSearchFailure.NoAnswer) => }

  "GuidePrompt" should:
    "name the game and its publisher, and ask for both links" in:
      val prompt = GuidePrompt(search)
      prompt should include("Name: Catan")
      prompt should include("Publisher: KOSMOS")
      prompt should include("A video spoken in English")
      prompt should include("Link the PDF file itself")
      prompt should include("never a BoardGameGeek download link")
      (prompt should not).include("no use")

    "ask for no video when one is known, and name addresses to avoid" in:
      val prompt = GuidePrompt(search.copy(video = VideoNeed.AlreadyFound, avoid = List("https://a.com/r")))
      prompt should include("No video is needed")
      prompt should include("find others: https://a.com/r")

    "say so when the publisher and year are unknown" in:
      val prompt = GuidePrompt(search.copy(game = testGame(1, "X").copy(yearPublished = None)))
      prompt should include("First published: unknown")
      prompt should include("Publisher: unknown")
