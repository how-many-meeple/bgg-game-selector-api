package bgg.guides

import bgg.TestFixtures.testCard
import bgg.domain.GameId
import bgg.guides.PlayCardState.*
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

import java.time.{Duration, Instant}
import scala.collection.mutable

class PlayCardMakerSpec extends AnyWordSpec with Matchers:

  private val now = Instant.parse("2026-12-15T12:00:00Z")
  private val rules = "https://publisher.com/rules.pdf"
  private val newRules = "https://publisher.com/rules-v2.pdf"
  private val batch = BatchId("batch_1")

  private def record(
      id: Int = 1,
      rulebook: Option[GuideLink] = Some(GuideLink(rules, GuideStatus.Live)),
      card: Option[PlayCardState] = None,
      searchedAt: Instant = now.minus(Duration.ofDays(2))
  ): GuideRecord = GuideRecord(GameId(id), s"Game $id", rulebook, None, searchedAt, now, playCard = card)

  private class Scenario(
      records: List[GuideRecord],
      dailyLimit: Int = 10,
      submitted: Either[CardWriterFailure, BatchId] = Right(BatchId("batch_2")),
      batchProgress: Either[CardWriterFailure, BatchProgress] = Right(BatchProgress.Working),
      notPdf: Set[String] = Set.empty
  ):
    val store: GuideStore = MemoryGuideStore()
    records.foreach(store.save)
    val requests: mutable.ListBuffer[List[CardRequest]] = mutable.ListBuffer.empty

    private val writer = new PlayCardWriter:
      def submit(asked: List[CardRequest]): Either[CardWriterFailure, BatchId] =
        // Every request is recorded before it is sent
        asked.foreach(r => store.load(r.gameId).flatMap(_.playCard).map(_.requestedAt) shouldBe Some(now))
        requests += asked
        submitted
      def progress(b: BatchId): Either[CardWriterFailure, BatchProgress] = batchProgress

    private val probe = new PdfProbe:
      def probe(url: String): PdfCheck = if notPdf(url) then PdfCheck.NotPdf else PdfCheck.IsPdf

    def run(): CardSummary = PlayCardMaker(store, writer, probe, dailyLimit, () => now).run()
    def asked: List[Int] = requests.toList.flatten.map(_.gameId.value)
    def card(id: Int = 1): Option[PlayCardState] = store.load(GameId(id)).flatMap(_.playCard)

  "Asking for cards" should:
    "send one batch for every game with a published rulebook and no card" in:
      val scenario = Scenario(List(record(1), record(2)))
      scenario.run() shouldBe CardSummary(collected = 0, requested = 2, costUsd = 0)
      scenario.requests.toList shouldBe List(
        List(CardRequest(GameId(1), "Game 1", rules), CardRequest(GameId(2), "Game 2", rules))
      )
      scenario.card(1) shouldBe Some(Requested(rules, now, BatchId("batch_2")))

    "ask for nothing without a published rulebook" in:
      val scenario = Scenario(
        List(record(1, rulebook = None), record(2, rulebook = Some(GuideLink(rules, GuideStatus.Review))))
      )
      scenario.run()
      scenario.requests shouldBe empty

    "ask for the earliest searched first, within what is left of the daily limit" in:
      val today = Requested(rules, now.minus(Duration.ofHours(1)), batch)
      val scenario = Scenario(
        List(
          record(1, searchedAt = now.minus(Duration.ofDays(1))),
          record(2, searchedAt = now.minus(Duration.ofDays(3))),
          record(3, searchedAt = now.minus(Duration.ofDays(2))),
          record(4, rulebook = None, card = Some(today))
        ),
        dailyLimit = 3
      )
      scenario.run()
      scenario.asked shouldBe List(2, 3)

    "ask for nothing when the daily limit is 0" in:
      val scenario = Scenario(List(record()), dailyLimit = 0)
      scenario.run()
      scenario.requests shouldBe empty

    "make a card again when the published rulebook changes, unless a person pinned it" in:
      def made(status: GuideStatus) = Made(rules, now.minus(Duration.ofDays(9)), testCard, status, 0)
      val newRulebook = Some(GuideLink(newRules, GuideStatus.Live))
      val scenario = Scenario(
        List(
          record(1, rulebook = newRulebook, card = Some(made(GuideStatus.Live))),
          record(2, rulebook = newRulebook, card = Some(made(GuideStatus.Pinned))),
          record(3, card = Some(made(GuideStatus.Live))),
          record(4, card = Some(made(GuideStatus.Rejected)))
        )
      )
      scenario.run()
      scenario.asked shouldBe List(1)
      scenario.requests.head.head.rulebookUrl shouldBe newRules

    "try a failed card again only after a while" in:
      def failed(at: Instant) = Failed(rules, at, "errored", 0)
      val scenario = Scenario(
        List(
          record(1, card = Some(failed(now.minus(PlayCardMaker.RetryFailedAfter)))),
          record(2, card = Some(failed(now.minus(Duration.ofDays(29)))))
        )
      )
      scenario.run()
      scenario.asked shouldBe List(1)

    "record a rulebook that isn't a PDF as failed, without asking" in:
      val scenario = Scenario(List(record()), notPdf = Set(rules))
      scenario.run()
      scenario.requests shouldBe empty
      scenario.card() shouldBe Some(Failed(rules, now, "not a PDF", 0))

    "put records back as they were when the batch is refused" in:
      val scenario = Scenario(List(record()), submitted = Left(CardWriterFailure.Unavailable("no credit")))
      scenario.run().requested shouldBe 0
      scenario.card() shouldBe None

  "Collecting cards" should:
    "keep each written card for review, and record what wasn't written" in:
      val waiting = Requested(rules, now.minus(Duration.ofDays(1)), batch)
      val results = List(
        CardResult.Written(GameId(1), testCard, BigDecimal("0.08")),
        CardResult.NotWritten(GameId(2), "stopped early", BigDecimal("0.02"))
      )
      val scenario = Scenario(
        List(record(1, card = Some(waiting)), record(2, card = Some(waiting)), record(3, card = Some(waiting))),
        dailyLimit = 0,
        batchProgress = Right(BatchProgress.Ended(results))
      )
      scenario.run() shouldBe CardSummary(collected = 3, requested = 0, costUsd = BigDecimal("0.10"))
      scenario.card(1) shouldBe Some(
        Made(rules, waiting.requestedAt, testCard, GuideStatus.Review, BigDecimal("0.08"), firstDraft = Some(testCard))
      )
      scenario.card(2) shouldBe Some(Failed(rules, waiting.requestedAt, "stopped early", BigDecimal("0.02")))
      scenario.card(3) shouldBe Some(Failed(rules, waiting.requestedAt, "no result", 0))

    "leave cards waiting while the batch works, or can't be checked" in:
      val waiting = Some(Requested(rules, now.minus(Duration.ofDays(1)), batch))
      List(Right(BatchProgress.Working), Left(CardWriterFailure.Unavailable("down"))).foreach { progress =>
        val scenario = Scenario(List(record(card = waiting)), batchProgress = progress)
        scenario.run() shouldBe CardSummary(0, 0, 0)
        scenario.card() shouldBe waiting
      }
