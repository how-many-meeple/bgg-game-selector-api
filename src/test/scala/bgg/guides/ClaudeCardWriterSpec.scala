package bgg.guides

import bgg.TestFixtures.testCard
import bgg.domain.GameId
import io.circe.Json
import io.circe.parser.parse
import io.circe.syntax.*
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec
import sttp.client4.*
import sttp.client4.testing.{ResponseStub, SyncBackendStub}
import sttp.model.StatusCode

import scala.collection.mutable

class ClaudeCardWriterSpec extends AnyWordSpec with Matchers:

  private val resultsUrl = "https://api.anthropic.com/v1/messages/batches/batch_1/results"

  private class Api(answer: PartialFunction[String, (String, StatusCode)]):
    val requests: mutable.ListBuffer[(String, Option[String], String)] = mutable.ListBuffer.empty
    private val backend = SyncBackendStub.whenRequestMatchesPartial {
      case r if answer.isDefinedAt(r.uri.toString) =>
        val body = r.body match
          case StringBody(s, _, _) => s
          case _                   => ""
        requests += ((r.uri.toString, r.header("x-api-key"), body))
        val (reply, code) = answer(r.uri.toString)
        ResponseStub.adjust(reply, code)
    }
    val writer: ClaudeCardWriter = ClaudeCardWriter("key-1", backend)

  private def message(stop: String, text: String): Json = Json.obj(
    "content" -> Json.arr(Json.obj("type" -> "text".asJson, "text" -> text.asJson)),
    "stop_reason" -> stop.asJson,
    "usage" -> Json.obj("input_tokens" -> 30000.asJson, "output_tokens" -> 2000.asJson)
  )

  private def line(customId: String, result: Json): String =
    Json.obj("custom_id" -> customId.asJson, "result" -> result).noSpaces

  private def ended: (String, StatusCode) =
    (Json.obj("processing_status" -> "ended".asJson, "results_url" -> resultsUrl.asJson).noSpaces, StatusCode.Ok)

  "Submitting" should:
    "send one request a game, pointing Claude at the rulebook's address" in:
      val api = Api { case _ => ("""{"id": "batch_1"}""", StatusCode.Ok) }
      api.writer.submit(List(CardRequest(GameId(13), "Catan", "https://publisher.com/r.pdf"))) shouldBe
        Right(BatchId("batch_1"))
      val (address, key, body) = api.requests.head
      address shouldBe "https://api.anthropic.com/v1/messages/batches"
      key shouldBe Some("key-1")
      val entry = parse(body).toOption.get.hcursor.downField("requests").downArray
      entry.get[String]("custom_id") shouldBe Right("game-13")
      val document = entry.downField("params").downField("messages").downArray.downField("content").downArray
      document.downField("source").get[String]("url") shouldBe Right("https://publisher.com/r.pdf")

    "ask for the turn order, rules and symbols, following the rulebook's own reference" in:
      val api = Api { case _ => ("""{"id": "batch_1"}""", StatusCode.Ok) }
      api.writer.submit(List(CardRequest(GameId(13), "Catan", "https://publisher.com/r.pdf")))
      val params = parse(api.requests.head._3).toOption.get.hcursor.downField("requests").downArray.downField("params")
      val schema = params.downField("output_config").downField("format").downField("schema")
      schema.get[List[String]]("required").map(_.toSet) shouldBe Right(
        Set(
          "edition",
          "players",
          "goal",
          "game_end",
          "turn_summary",
          "sequences",
          "rules",
          "symbols",
          "setup",
          "scoring",
          "often_forgotten",
          "uncertain"
        )
      )
      val sequence = schema.downField("properties").downField("sequences").downField("items")
      sequence.downField("properties").downField("order").get[List[String]]("enum") shouldBe
        Right(List("in_order", "any_order", "choose"))
      val system = params.get[String]("system").getOrElse("")
      system should include("own quick reference")
      system should include("symbols")

    "read back a card in the new shape" in:
      parse(testCard.asJson.noSpaces).flatMap(_.as[PlayCard]) shouldBe Right(testCard)

    "report an error status as unavailable" in:
      Api { case _ => ("no credit", StatusCode.BadRequest) }.writer.submit(Nil) shouldBe
        Left(CardWriterFailure.Unavailable("HTTP 400: no credit"))

  "Checking a batch" should:
    "say it is still working" in:
      Api { case _ => ("""{"processing_status": "in_progress"}""", StatusCode.Ok) }.writer
        .progress(BatchId("batch_1")) shouldBe Right(BatchProgress.Working)

    "read each game's card, or why there is none, and what it cost" in:
      val results = List(
        line(
          "game-1",
          Json.obj("type" -> "succeeded".asJson, "message" -> message("end_turn", testCard.asJson.noSpaces))
        ),
        line("game-2", Json.obj("type" -> "succeeded".asJson, "message" -> message("refusal", ""))),
        line("game-3", Json.obj("type" -> "succeeded".asJson, "message" -> message("end_turn", "sorry"))),
        line(
          "game-4",
          Json.obj(
            "type" -> "errored".asJson,
            "error" -> Json.obj("error" -> Json.obj("message" -> "could not fetch url".asJson))
          )
        ),
        line("game-5", Json.obj("type" -> "expired".asJson)),
        line("someone-else", Json.obj("type" -> "expired".asJson))
      )
      val api = Api {
        case u if u == resultsUrl => (results.mkString("\n") + "\n", StatusCode.Ok)
        case _                    => ended
      }
      // 30,000 tokens in and 2,000 out, at half of $4 and $20 a million
      val cost = BigDecimal("0.08")
      api.writer.progress(BatchId("batch_1")) shouldBe Right(
        BatchProgress.Ended(
          List(
            CardResult.Written(GameId(1), testCard, cost),
            CardResult.NotWritten(GameId(2), "stopped early", cost),
            CardResult.NotWritten(GameId(3), "unreadable card", cost),
            CardResult.NotWritten(GameId(4), "errored: could not fetch url", 0),
            CardResult.NotWritten(GameId(5), "expired", 0)
          )
        )
      )
      api.requests.map(_._2).toList shouldBe List(Some("key-1"), Some("key-1"))

    "report a lost connection as unavailable" in:
      val lost = SyncBackendStub.whenAnyRequest.thenThrow(
        SttpClientException.ReadException(basicRequest.get(uri"https://a.com"), java.io.IOException("reset"))
      )
      ClaudeCardWriter("k", lost).progress(BatchId("b")) should matchPattern {
        case Left(_: CardWriterFailure.Unavailable) =>
      }
