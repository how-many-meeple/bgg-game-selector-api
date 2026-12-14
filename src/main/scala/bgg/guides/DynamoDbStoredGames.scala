package bgg.guides

import bgg.SafeOps.decodeJson
import com.typesafe.scalalogging.{Logger, StrictLogging}
import software.amazon.awssdk.services.dynamodb.DynamoDbClient
import software.amazon.awssdk.services.dynamodb.model.ScanRequest

import scala.jdk.CollectionConverters.*

class DynamoDbStoredGames(client: DynamoDbClient, gameTable: String) extends StoredGames with StrictLogging:
  private given Logger = logger

  def all(): List[StoredGame] =
    val request = ScanRequest
      .builder()
      .tableName(gameTable)
      .projectionExpression("#d")
      .expressionAttributeNames(Map("#d" -> "data").asJava)
      .build()
    client
      .scanPaginator(request)
      .items()
      .iterator()
      .asScala
      .flatMap(item => Option(item.get("data")))
      .flatMap(data => decodeJson[StoredGame](data.s(), "stored game"))
      .toList
