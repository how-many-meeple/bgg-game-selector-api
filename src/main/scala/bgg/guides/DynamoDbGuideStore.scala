package bgg.guides

import bgg.SafeOps.tryAwsCall
import bgg.domain.GameId
import com.typesafe.scalalogging.{Logger, StrictLogging}
import software.amazon.awssdk.services.dynamodb.DynamoDbClient
import software.amazon.awssdk.services.dynamodb.model.*

import java.time.Instant
import scala.jdk.CollectionConverters.*

// One flat attribute per field, rather than JSON, so links can be reviewed and corrected by hand
// in the DynamoDB console.
class DynamoDbGuideStore(client: DynamoDbClient, tableName: String) extends GuideStore with StrictLogging:

  private given Logger = logger
  private type Item = Map[String, AttributeValue]

  def load(id: GameId): Option[GuideRecord] =
    val request = GetItemRequest
      .builder()
      .tableName(tableName)
      .key(Map("game_id" -> AttributeValue.fromN(id.asString)).asJava)
      .build()
    tryAwsCall(
      Option(client.getItem(request)).filter(_.hasItem).map(response => toRecord(response.item().asScala.toMap)),
      s"Error loading guides for game ${id.value}"
    ).flatten

  def loadAll(): List[GuideRecord] =
    client
      .scanPaginator(ScanRequest.builder().tableName(tableName).consistentRead(true).build())
      .items()
      .asScala
      .map(item => toRecord(item.asScala.toMap))
      .toList

  def save(record: GuideRecord): Unit =
    val fields: Item = Map(
      "game_id" -> AttributeValue.fromN(record.gameId.asString),
      "name" -> AttributeValue.fromS(record.name),
      "searched_at" -> AttributeValue.fromS(record.searchedAt.toString),
      "next_search_at" -> AttributeValue.fromS(record.nextSearchAt.toString),
      "cost_usd" -> AttributeValue.fromN(record.costUsd.bigDecimal.toPlainString)
    )
    val item = fields ++ fromLink("rulebook", record.rulebook) ++ fromLink("video", record.video)
    client.putItem(PutItemRequest.builder().tableName(tableName).item(item.asJava).build()): Unit

  private def fromLink(prefix: String, link: Option[GuideLink]): Item =
    val fields = link.toList.flatMap { l =>
      List("url" -> Some(l.url), "status" -> Some(l.status.dbKey), "source" -> l.source, "detail" -> l.detail)
    }
    fields.collect { case (field, Some(value)) => s"${prefix}_$field" -> AttributeValue.fromS(value) }.toMap

  private def toLink(prefix: String, item: Item): Option[GuideLink] =
    def text(field: String): Option[String] =
      item.get(s"${prefix}_$field").flatMap(a => Option(a.s())).map(_.trim).filter(_.nonEmpty)
    text("url").map { url =>
      GuideLink(url, GuideStatus.fromDbKey(text("status").getOrElse("")), text("source"), text("detail"))
    }

  // Dates may be missing from a row added by hand; it then counts as searched long ago.
  private def toRecord(item: Item): GuideRecord =
    def instant(field: String): Instant = item.get(field).fold(Instant.EPOCH)(a => Instant.parse(a.s()))
    GuideRecord(
      gameId = GameId(item("game_id").n().toInt),
      name = item.get("name").fold("")(_.s()),
      rulebook = toLink("rulebook", item),
      video = toLink("video", item),
      searchedAt = instant("searched_at"),
      nextSearchAt = instant("next_search_at"),
      costUsd = item.get("cost_usd").fold(BigDecimal(0))(a => BigDecimal(a.n()))
    )
