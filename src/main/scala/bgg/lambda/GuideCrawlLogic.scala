package bgg.lambda

import bgg.guides.GuideCrawler
import io.circe.Json

class GuideCrawlLogic(crawler: GuideCrawler):
  def handle(): String =
    val summary = crawler.run()
    Json
      .obj(
        "searched" -> Json.fromInt(summary.searched),
        "published" -> Json.fromInt(summary.published),
        "forReview" -> Json.fromInt(summary.forReview),
        "costUsd" -> Json.fromBigDecimal(summary.costUsd)
      )
      .noSpaces
