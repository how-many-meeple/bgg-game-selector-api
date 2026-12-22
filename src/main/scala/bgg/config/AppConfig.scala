package bgg.config

// Config loaded from application.conf / environment variables at startup.
// Validated on load — invalid config fails fast rather than at first use.
case class AppConfig(
    bgg: BggConfig,
    cache: CacheConfig,
    aws: AwsConfig,
    server: ServerConfig,
    guides: GuidesConfig
)

case class BggConfig(
    accessToken: String,
    timeoutSeconds: Int,
    retries: Int,
    retryDelaySeconds: Int
)

enum CacheBackend:
  case DynamoDB, SQLite, Memory

case class CacheConfig(
    backend: CacheBackend,
    requestCacheTtlSeconds: Int,
    gameCacheTtlSeconds: Int,
    vectorMinRatings: Int,
    sqliteRequestCachePath: String,
    sqliteGameCachePath: String,
    sqliteVectorStorePath: String,
    sqlitePrefetchStatusPath: String
)

case class AwsConfig(
    region: String,
    dynamoRequestTable: String,
    dynamoGameTable: String,
    dynamoVectorTable: String,
    dynamoPrefetchTable: String,
    dynamoPlaysTable: String,
    dynamoGuidesTable: String,
    prefetchSqsUrl: String,
    prefetchStateMachineArn: String
)

case class ServerConfig(
    host: String,
    port: Int,
    allowedOrigins: List[String]
)

// Finding rulebooks and videos. Searches cost money, so nothing is searched unless both a key and
// a daily limit are set. A deployed key is read from the Secrets Manager secret anthropicKeySecretId
// names (see bgg.guides.AnthropicKey); anthropicApiKey is for local runs.
case class GuidesConfig(
    anthropicApiKey: String,
    dailyLimit: Int,
    cardsDailyLimit: Int,
    trustedHosts: List[String],
    anthropicKeySecretId: String = "",
    // Publish links the crawler is sure of without review. Off: every link waits for a person.
    autoPublish: Boolean = false,
    // YouTube channels whose videos are never offered, such as AI-narrated ones.
    blockedVideoChannels: List[String] = Nil
):
  def searchesPerDay: Int = if anthropicApiKey.isEmpty then 0 else dailyLimit
  def cardsPerDay: Int = if anthropicApiKey.isEmpty then 0 else cardsDailyLimit

object AppConfig:
  def load(): AppConfig =
    import com.typesafe.config.ConfigFactory
    import scala.jdk.CollectionConverters.*
    val c = ConfigFactory.load()

    val bgg = BggConfig(
      accessToken = c.getString("bgg.accessToken"),
      timeoutSeconds = c.getInt("bgg.timeoutSeconds"),
      retries = c.getInt("bgg.retries"),
      retryDelaySeconds = c.getInt("bgg.retryDelaySeconds")
    )

    val backendStr = c.getString("cache.backend")
    val backend = backendStr match
      case "dynamodb" => CacheBackend.DynamoDB
      case "sqlite"   => CacheBackend.SQLite
      case _          => CacheBackend.Memory

    val cache = CacheConfig(
      backend = backend,
      requestCacheTtlSeconds = c.getInt("cache.requestCacheTtlSeconds"),
      gameCacheTtlSeconds = c.getInt("cache.gameCacheTtlSeconds"),
      vectorMinRatings = c.getInt("cache.vectorMinRatings"),
      sqliteRequestCachePath = c.getString("cache.sqliteRequestCachePath"),
      sqliteGameCachePath = c.getString("cache.sqliteGameCachePath"),
      sqliteVectorStorePath = c.getString("cache.sqliteVectorStorePath"),
      sqlitePrefetchStatusPath = c.getString("cache.sqlitePrefetchStatusPath")
    )

    val aws = AwsConfig(
      region = c.getString("aws.region"),
      dynamoRequestTable = c.getString("aws.dynamoRequestTable"),
      dynamoGameTable = c.getString("aws.dynamoGameTable"),
      dynamoVectorTable = c.getString("aws.dynamoVectorTable"),
      dynamoPrefetchTable = c.getString("aws.dynamoPrefetchTable"),
      dynamoPlaysTable = c.getString("aws.dynamoPlaysTable"),
      dynamoGuidesTable = c.getString("aws.dynamoGuidesTable"),
      prefetchSqsUrl = c.getString("aws.prefetchSqsUrl"),
      prefetchStateMachineArn = c.getString("aws.prefetchStateMachineArn")
    )

    val server = ServerConfig(
      host = c.getString("server.host"),
      port = c.getInt("server.port"),
      allowedOrigins = c.getStringList("server.allowedOrigins").asScala.toList
    )

    val guides = GuidesConfig(
      anthropicApiKey = c.getString("guides.anthropicApiKey"),
      dailyLimit = c.getInt("guides.dailyLimit"),
      cardsDailyLimit = c.getInt("guides.cardsDailyLimit"),
      trustedHosts = c.getStringList("guides.trustedHosts").asScala.toList,
      anthropicKeySecretId = c.getString("guides.anthropicKeySecretId"),
      autoPublish = c.getBoolean("guides.autoPublish"),
      blockedVideoChannels = c.getStringList("guides.blockedVideoChannels").asScala.toList
    )

    AppConfig(bgg, cache, aws, server, guides)
