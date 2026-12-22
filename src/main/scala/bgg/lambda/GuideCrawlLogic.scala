package bgg.lambda

import bgg.guides.{GuideCrawler, GuideStore, PlayCardMaker, ReviewTally, Tally}
import com.typesafe.scalalogging.StrictLogging
import io.circe.Json

import scala.util.{Failure, Success, Try}

// Cards first: they take seconds, and the crawl uses up whatever time the run has left. Ends with how
// often the crawler has been right first time, from what has been reviewed so far.
class GuideCrawlLogic(cards: PlayCardMaker, crawler: GuideCrawler, store: GuideStore) extends StrictLogging:
  def handle(): String =
    val cardSummary = cards.run()
    val summary = crawler.run()
    val ran = List(
      "searched" -> Json.fromInt(summary.searched),
      "published" -> Json.fromInt(summary.published),
      "forReview" -> Json.fromInt(summary.forReview),
      "costUsd" -> Json.fromBigDecimal(summary.costUsd),
      "cardsCollected" -> Json.fromInt(cardSummary.collected),
      "cardsRequested" -> Json.fromInt(cardSummary.requested),
      "cardsCostUsd" -> Json.fromBigDecimal(cardSummary.costUsd)
    )
    // The run's work is saved by now, so a tally that can't be read is only left out.
    Try(ReviewTally.of(store.loadAll())) match
      case Success(tally) => Json.fromFields(ran :+ ("reviewed" -> toJson(tally))).noSpaces
      case Failure(e) =>
        logger.warn(s"Could not tally reviews: ${e.getMessage}")
        Json.fromFields(ran).noSpaces

  private def toJson(tally: ReviewTally): Json =
    def one(t: Tally) =
      Json.obj("reviewed" -> Json.fromInt(t.reviewed), "rightFirstTime" -> Json.fromInt(t.rightFirstTime))
    Json.obj("sure" -> one(tally.sure), "unsure" -> one(tally.unsure), "cards" -> one(tally.cards))
