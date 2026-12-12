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

  // Plays rarely change once logged, and a refresh only fetches the new ones (by play id), so a
  // player's plays are kept for as long as they keep visiting: each refresh pushes every page's
  // expiry this far out (see touch). Only players who stop visiting age out.
  private val RetainDays = 180L

  private def expiryFrom(now: Instant): Long = now.plusSeconds(RetainDays * 24 * 3600).getEpochSecond
  private val MetaPage = 0

  def save(rawUsername: String, plays: List[PlayData]): Unit =
    val username = CacheKeys.normalize(rawUsername)
    val now = clock()
    val ttl = expiryFrom(now)
    deleteAllPages(username)
    val maxId = plays.map(_.playId).maxOption.getOrElse(0)
    putPage(username, MetaPage, plays, now, ttl, maxId)

  def load(rawUsername: String): Option[List[PlayData]] =
    val username = CacheKeys.normalize(rawUsername)
    val request = QueryRequest
      .builder()
      .tableName(tableName)
      .keyConditionExpression("username = :u")
      .expressionAttributeValues(Map(":u" -> AttributeValue.fromS(username)).asJava)
      .build()

    tryAwsCall(client.query(request), s"Error loading plays for $username")
      .filter(_.hasItems)
      .map { response =>
        response
          .items()
          .asScala
          .toList
          .flatMap { item =>
            Option(item.get("data"))
              .flatMap(attr => decodeJson[List[PlayData]](attr.s(), s"plays chunk for $username"))
              .getOrElse(Nil)
          }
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
    val ttl = expiryFrom(now)
    val nextPage = nextPageNumber(username)
    putPage(username, nextPage, plays, now, ttl)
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

  // Marks the plays fresh and renews the expiry of every page, not just the meta row: a page left
  // to expire would vanish while max_play_id still claims its plays are cached, so the incremental
  // refresh would never fetch them again.
  def touch(rawUsername: String): Unit =
    val username = CacheKeys.normalize(rawUsername)
    val now = clock()
    val ttl = expiryFrom(now)
    updatePage(
      username,
      MetaPage,
      "SET cached_at = :now, #t = :ttl",
      Map(":now" -> AttributeValue.fromN(now.getEpochSecond.toString), ":ttl" -> AttributeValue.fromN(ttl.toString))
    )
    pageNumbers(username).filter(_ != MetaPage).foreach { page =>
      // Only renews a page that still exists, so a concurrent save can't leave empty rows behind.
      updatePage(
        username,
        page,
        "SET #t = :ttl",
        Map(":ttl" -> AttributeValue.fromN(ttl.toString)),
        condition = Some("attribute_exists(username)")
      )
    }

  private def updatePage(
      username: String,
      page: Int,
      update: String,
      values: Map[String, AttributeValue],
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
      .expressionAttributeNames(Map("#t" -> "ttl").asJava)
      .expressionAttributeValues(values.asJava)
      .pipe(builder => condition.fold(builder)(builder.conditionExpression))
      .build()
    try client.updateItem(request): Unit
    catch
      case _: ConditionalCheckFailedException => ()
      case e: Exception                       => logger.warn(s"Error renewing page $page for $username", e)

  // The public methods normalize the username before delegating here, so these private helpers
  // receive an already-normalized key.
  private def putPage(
      username: String,
      page: Int,
      plays: List[PlayData],
      now: Instant,
      ttl: Long,
      maxId: Int = 0
  ): Unit =
    val baseItem = Map(
      "username" -> AttributeValue.fromS(username),
      "page" -> AttributeValue.fromN(page.toString),
      "data" -> AttributeValue.fromS(plays.asJson.noSpaces),
      "cached_at" -> AttributeValue.fromN(now.getEpochSecond.toString),
      "ttl" -> AttributeValue.fromN(ttl.toString)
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

    tryAwsCall(client.query(request), s"Error listing pages for $username")
      .filter(_.hasItems)
      .toList
      .flatMap(_.items().asScala.map(_.get("page").n().toInt))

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
