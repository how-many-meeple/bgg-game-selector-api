package bgg.lambda

import bgg.guides.{GuideCrawler, PlayCardMaker}
import io.circe.Json

// Cards first: they take seconds, and the crawl uses up whatever time the run has left.
class GuideCrawlLogic(cards: PlayCardMaker, crawler: GuideCrawler):
  def handle(): String =
    val cardSummary = cards.run()
    val summary = crawler.run()
    Json
      .obj(
        "searched" -> Json.fromInt(summary.searched),
        "published" -> Json.fromInt(summary.published),
        "forReview" -> Json.fromInt(summary.forReview),
        "costUsd" -> Json.fromBigDecimal(summary.costUsd),
        "cardsCollected" -> Json.fromInt(cardSummary.collected),
        "cardsRequested" -> Json.fromInt(cardSummary.requested),
        "cardsCostUsd" -> Json.fromBigDecimal(cardSummary.costUsd)
      )
      .noSpaces
