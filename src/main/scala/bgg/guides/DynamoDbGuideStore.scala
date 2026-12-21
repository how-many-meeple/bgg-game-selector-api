package bgg.guides

import bgg.SafeOps.tryAwsCall
import bgg.domain.GameId
import com.typesafe.scalalogging.{Logger, StrictLogging}
import io.circe.parser.decode
import io.circe.syntax.*
import software.amazon.awssdk.services.dynamodb.DynamoDbClient
import software.amazon.awssdk.services.dynamodb.model.*

import java.time.Instant
import scala.jdk.CollectionConverters.*
import scala.util.Try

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
    val item = fields ++ fromLink("rulebook", record.rulebook) ++ fromLink("video", record.video) ++
      record.playCard.fold(Map.empty)(fromCard)
    client.putItem(PutItemRequest.builder().tableName(tableName).item(item.asJava).build()): Unit

  private def fromLink(prefix: String, link: Option[GuideLink]): Item =
    val fields = link.toList.flatMap { l =>
      List(
        "url" -> Some(l.url),
        "status" -> Some(l.status.dbKey),
        "source" -> l.source,
        "detail" -> l.detail,
        "found_url" -> l.foundUrl
      )
    }
    val texts = fields.collect { case (field, Some(value)) => s"${prefix}_$field" -> AttributeValue.fromS(value) }
    (texts ++ link.map(l => s"${prefix}_confident" -> AttributeValue.fromBool(l.confident))).toMap

  private def toLink(prefix: String, item: Item): Option[GuideLink] =
    def text(field: String): Option[String] =
      item.get(s"${prefix}_$field").flatMap(a => Option(a.s())).map(_.trim).filter(_.nonEmpty)
    // A link added by hand has neither: the crawler was not sure of it, and did not find it.
    val confident = item.get(s"${prefix}_confident").flatMap(a => Option(a.bool())).exists(_.booleanValue)
    text("url").map { url =>
      GuideLink(
        url,
        GuideStatus.fromDbKey(text("status").getOrElse("")),
        text("source"),
        text("detail"),
        confident,
        text("found_url")
      )
    }

  // The card itself is JSON, but its status is a field of its own, so publishing a card is one edit.
  private def fromCard(state: PlayCardState): Item =
    val common = Map(
      "card_rulebook_url" -> AttributeValue.fromS(state.rulebookUrl),
      "card_requested_at" -> AttributeValue.fromS(state.requestedAt.toString)
    )
    val specific = state match
      case PlayCardState.Requested(_, _, batch) =>
        Map("card_state" -> "requested", "card_batch_id" -> batch.value).view.mapValues(AttributeValue.fromS).toMap
      case PlayCardState.Made(_, _, card, status, cost, firstDraft) =>
        Map(
          "card_state" -> AttributeValue.fromS("made"),
          "card_json" -> AttributeValue.fromS(card.asJson.noSpaces),
          "card_status" -> AttributeValue.fromS(status.dbKey),
          "card_cost_usd" -> AttributeValue.fromN(cost.bigDecimal.toPlainString)
        ) ++ firstDraft.map(draft => "card_first_json" -> AttributeValue.fromS(draft.asJson.noSpaces))
      case PlayCardState.Failed(_, _, reason, cost) =>
        Map(
          "card_state" -> AttributeValue.fromS("failed"),
          "card_reason" -> AttributeValue.fromS(reason),
          "card_cost_usd" -> AttributeValue.fromN(cost.bigDecimal.toPlainString)
        )
    common ++ specific

  // A card that can't be read counts as none, and is made again.
  private def toCard(item: Item): Option[PlayCardState] =
    def text(field: String): Option[String] = item.get(field).flatMap(a => Option(a.s())).filter(_.nonEmpty)
    def cost: BigDecimal = item.get("card_cost_usd").flatMap(a => Option(a.n())).fold(BigDecimal(0))(BigDecimal(_))
    for
      url <- text("card_rulebook_url")
      requestedAt <- text("card_requested_at").flatMap(t => Try(Instant.parse(t)).toOption)
      state <- text("card_state").flatMap {
        case "requested" => text("card_batch_id").map(id => PlayCardState.Requested(url, requestedAt, BatchId(id)))
        case "made" =>
          text("card_json").flatMap(decode[PlayCard](_).toOption).map { card =>
            val status = GuideStatus.fromDbKey(text("card_status").getOrElse(""))
            val firstDraft = text("card_first_json").flatMap(decode[PlayCard](_).toOption)
            PlayCardState.Made(url, requestedAt, card, status, cost, firstDraft)
          }
        case "failed" => Some(PlayCardState.Failed(url, requestedAt, text("card_reason").getOrElse(""), cost))
        case _        => None
      }
    yield state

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
      costUsd = item.get("cost_usd").fold(BigDecimal(0))(a => BigDecimal(a.n())),
      playCard = toCard(item)
    )
