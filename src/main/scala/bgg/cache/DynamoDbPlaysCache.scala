package bgg.cache

import bgg.SafeOps.{decodeJson, tryAwsCall}
import bgg.domain.PlayData
import com.typesafe.scalalogging.{Logger, StrictLogging}
import io.circe.syntax.*
import io.circe.{Decoder, Encoder}
import ox.*
import software.amazon.awssdk.services.dynamodb.DynamoDbClient
import software.amazon.awssdk.services.dynamodb.model.*

import java.time.Instant
import scala.jdk.CollectionConverters.*

class DynamoDbPlaysCache(client: DynamoDbClient, tableName: String, clock: () => Instant = () => Instant.now())
    extends PlaysCache
    with StrictLogging:

  private given Logger = logger
  private given Encoder[List[PlayData]] = Encoder.encodeList(PlayData.encoder)
  private given Decoder[List[PlayData]] = Decoder.decodeList(playDataDecoder)

  private val playDataDecoder: Decoder[PlayData] = Decoder.instance { c =>
    import bgg.domain.{GameId, PlayPlayer}
    for
      playId <- c.downField("play_id").as[Int]
      gameId <- c.downField("game_id").as[Int]
      gameName <- c.downField("game_name").as[String]
      date <- c.downField("date").as[String]
      quantity <- c.downField("quantity").as[Int]
      length <- c.downField("length").as[Int]
      players <- c.downField("players").as[List[PlayPlayer]]
    yield PlayData(playId, GameId(gameId), gameName, date, quantity, length, players)
  }

  private given Decoder[bgg.domain.PlayPlayer] = Decoder.instance { c =>
    for
      username <- c.downField("username").as[String]
      name <- c.downField("name").as[String]
      score <- c.downField("score").as[Option[String]]
      win <- c.downField("win").as[Boolean]
    yield bgg.domain.PlayPlayer(username, name, score, win)
  }

  // Plays rarely change once logged, and a refresh only fetches the new ones (by play id), so they
  // are kept indefinitely: rows carry no expiry. Lost or deleted plays show up as a gap against
  // BGG's count instead (see PlaysTally), which triggers a full scan.
  private val MetaPage = 0

  def save(rawUsername: String, plays: List[PlayData]): Unit =
    val username = CacheKeys.normalize(rawUsername)
    val now = clock()
    deleteAllPages(username)
    val maxId = plays.map(_.playId).maxOption.getOrElse(0)
    putPage(username, MetaPage, plays, now, maxId)

  def load(rawUsername: String): Option[List[PlayData]] =
    val username = CacheKeys.normalize(rawUsername)
    val request = QueryRequest
      .builder()
      .tableName(tableName)
      .keyConditionExpression("username = :u")
      .expressionAttributeValues(Map(":u" -> AttributeValue.fromS(username)).asJava)
      .build()

    tryAwsCall(queryAll(request), s"Error loading plays for $username")
      .map { items =>
        items
          .flatMap { item =>
            Option(item.get("data"))
              .flatMap(attr => decodeJson[List[PlayData]](attr.s(), s"plays chunk for $username"))
              .getOrElse(Nil)
          }
          // A page an earlier clear missed can hold plays a later scan wrote again: each play
          // counts once, or play counts (and the drift check against BGG's total) double up.
          .distinctBy(_.playId)
          .sortBy(_.playId)(Ordering[Int].reverse)
      }
      .filter(_.nonEmpty)

  def isFresh(rawUsername: String, maxAgeSeconds: Long): Boolean =
    val username = CacheKeys.normalize(rawUsername)
    val request = GetItemRequest
      .builder()
      .tableName(tableName)
      .key(
        Map(
          "username" -> AttributeValue.fromS(username),
          "page" -> AttributeValue.fromN(MetaPage.toString)
        ).asJava
      )
      .projectionExpression("cached_at")
      .build()

    tryAwsCall(client.getItem(request), s"Error checking freshness for $username")
      .filter(_.hasItem)
      .flatMap { response =>
        Option(response.item().get("cached_at")).map(_.n().toLong)
      }
      .exists { cachedAt =>
        val age = clock().getEpochSecond - cachedAt
        age < maxAgeSeconds
      }

  def append(rawUsername: String, plays: List[PlayData]): Unit =
    val username = CacheKeys.normalize(rawUsername)
    val now = clock()
    val nextPage = nextPageNumber(username)
    putPage(username, nextPage, plays, now)
    plays.map(_.playId).maxOption.foreach(updateMaxPlayId(username, _))

  def maxPlayId(rawUsername: String): Option[Int] =
    val username = CacheKeys.normalize(rawUsername)
    val request = GetItemRequest
      .builder()
      .tableName(tableName)
      .key(
        Map(
          "username" -> AttributeValue.fromS(username),
          "page" -> AttributeValue.fromN(MetaPage.toString)
        ).asJava
      )
      .projectionExpression("max_play_id")
      .build()

    tryAwsCall(client.getItem(request), s"Error getting maxPlayId for $username")
      .filter(_.hasItem)
      .flatMap(r => Option(r.item().get("max_play_id")))
      .map(_.n().toInt)
      .filter(_ > 0)

  // Marks the plays fresh, and strips the expiry rows were once written with (7 days, which lost
  // the older pages of active players while max_play_id still claimed them), so every page is kept.
  def touch(rawUsername: String): Unit =
    val username = CacheKeys.normalize(rawUsername)
    updateMeta(username, "SET cached_at = :now", Map(":now" -> AttributeValue.fromN(clock().getEpochSecond.toString)))
    pageNumbers(username).foreach { page =>
      // Only touches a page that still exists, so a concurrent save can't leave empty rows behind.
      updatePage(
        username,
        page,
        "REMOVE #t",
        names = Map("#t" -> "ttl"),
        condition = Some("attribute_exists(username)")
      )
    }

  def clear(rawUsername: String): Unit = deleteAllPages(CacheKeys.normalize(rawUsername))

  def tally(rawUsername: String): Option[PlaysTally] =
    val username = CacheKeys.normalize(rawUsername)
    val request = GetItemRequest
      .builder()
      .tableName(tableName)
      .key(metaKey(username))
      .projectionExpression("bgg_total, full_scan_gap")
      .build()
    tryAwsCall(client.getItem(request), s"Error getting plays tally for $username")
      .filter(_.hasItem)
      .flatMap { response =>
        val item = response.item()
        Option(item.get("bgg_total")).map { total =>
          PlaysTally(total.n().toInt, Option(item.get("full_scan_gap")).map(_.n().toInt))
        }
      }

  def recordBggTotal(rawUsername: String, total: Int): Unit =
    updateMeta(
      CacheKeys.normalize(rawUsername),
      "SET bgg_total = :v",
      Map(":v" -> AttributeValue.fromN(total.toString))
    )

  def recordFullScanGap(rawUsername: String, gap: Int): Unit =
    updateMeta(
      CacheKeys.normalize(rawUsername),
      "SET full_scan_gap = :v",
      Map(":v" -> AttributeValue.fromN(gap.toString))
    )

  private def metaKey(username: String): java.util.Map[String, AttributeValue] =
    Map("username" -> AttributeValue.fromS(username), "page" -> AttributeValue.fromN(MetaPage.toString)).asJava

  private def updateMeta(username: String, update: String, values: Map[String, AttributeValue]): Unit =
    updatePage(username, MetaPage, update, values = values)

  private def updatePage(
      username: String,
      page: Int,
      update: String,
      values: Map[String, AttributeValue] = Map.empty,
      names: Map[String, String] = Map.empty,
      condition: Option[String] = None
  ): Unit =
    val request = UpdateItemRequest
      .builder()
      .tableName(tableName)
      .key(
        Map(
          "username" -> AttributeValue.fromS(username),
          "page" -> AttributeValue.fromN(page.toString)
        ).asJava
      )
      .updateExpression(update)
      // DynamoDB rejects empty or unused name and value maps, so only send them when used.
      .pipe(builder => if names.isEmpty then builder else builder.expressionAttributeNames(names.asJava))
      .pipe(builder => if values.isEmpty then builder else builder.expressionAttributeValues(values.asJava))
      .pipe(builder => condition.fold(builder)(builder.conditionExpression))
      .build()
    try client.updateItem(request): Unit
    catch
      case _: ConditionalCheckFailedException => ()
      case e: Exception                       => logger.warn(s"Error updating page $page for $username", e)

  // The public methods normalize the username before delegating here, so these private helpers
  // receive an already-normalized key.
  private def putPage(
      username: String,
      page: Int,
      plays: List[PlayData],
      now: Instant,
      maxId: Int = 0
  ): Unit =
    val baseItem = Map(
      "username" -> AttributeValue.fromS(username),
      "page" -> AttributeValue.fromN(page.toString),
      "data" -> AttributeValue.fromS(plays.asJson.noSpaces),
      "cached_at" -> AttributeValue.fromN(now.getEpochSecond.toString)
    )
    val item =
      if maxId > 0 then baseItem + ("max_play_id" -> AttributeValue.fromN(maxId.toString))
      else baseItem

    val request = PutItemRequest.builder().tableName(tableName).item(item.asJava).build()
    try
      client.putItem(request)
      logger.debug(s"Cached ${plays.size} plays for $username (page $page)")
    catch
      case e: Exception =>
        logger.error(s"Error saving plays for $username page $page", e)

  private def updateMaxPlayId(username: String, newMaxId: Int): Unit =
    val request = UpdateItemRequest
      .builder()
      .tableName(tableName)
      .key(
        Map(
          "username" -> AttributeValue.fromS(username),
          "page" -> AttributeValue.fromN(MetaPage.toString)
        ).asJava
      )
      .updateExpression("SET max_play_id = :newMax")
      .conditionExpression("attribute_not_exists(max_play_id) OR max_play_id < :newMax")
      .expressionAttributeValues(Map(":newMax" -> AttributeValue.fromN(newMaxId.toString)).asJava)
      .build()
    try client.updateItem(request): Unit
    catch
      case _: ConditionalCheckFailedException => ()
      case e: Exception                       => logger.warn(s"Error updating maxPlayId for $username", e)

  private def nextPageNumber(username: String): Int =
    val request = QueryRequest
      .builder()
      .tableName(tableName)
      .keyConditionExpression("username = :u")
      .expressionAttributeValues(Map(":u" -> AttributeValue.fromS(username)).asJava)
      .projectionExpression("#p")
      .expressionAttributeNames(Map("#p" -> "page").asJava)
      .scanIndexForward(false)
      .limit(1)
      .build()

    tryAwsCall(client.query(request), s"Error getting next page for $username")
      .filter(r => r.hasItems && !r.items().isEmpty)
      .map(_.items().get(0).get("page").n().toInt + 1)
      .getOrElse(1)

  private def pageNumbers(username: String): List[Int] =
    val request = QueryRequest
      .builder()
      .tableName(tableName)
      .keyConditionExpression("username = :u")
      .expressionAttributeValues(Map(":u" -> AttributeValue.fromS(username)).asJava)
      .projectionExpression("#p")
      .expressionAttributeNames(Map("#p" -> "page").asJava)
      .build()

    tryAwsCall(queryAll(request), s"Error listing pages for $username").toList.flatten
      .map(_.get("page").n().toInt)

  // A query returns at most 1 MB per call, so a long play history spans several responses: the
  // paginator follows LastEvaluatedKey until every item for the player has been read.
  private def queryAll(request: QueryRequest): List[java.util.Map[String, AttributeValue]] =
    client.queryPaginator(request).items().asScala.toList

  private def deleteAllPages(username: String): Unit =
    pageNumbers(username).foreach { page =>
      val deleteReq = DeleteItemRequest
        .builder()
        .tableName(tableName)
        .key(
          Map(
            "username" -> AttributeValue.fromS(username),
            "page" -> AttributeValue.fromN(page.toString)
          ).asJava
        )
        .build()
      try client.deleteItem(deleteReq): Unit
      catch case e: Exception => logger.warn(s"Error deleting page for $username", e)
    }
