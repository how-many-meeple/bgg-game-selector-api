package bgg.lambda

import bgg.bggapi.BggXmlClient
import bgg.cache.DynamoDbCacheProvider
import bgg.config.AppConfig
import bgg.guides.*
import bgg.prefetch.DynamoDbPrefetchStatusStore
import bgg.routes.ApiEndpoints
import io.circe.generic.auto.*
import io.circe.parser.{decode as jsonDecode, parse}
import io.circe.syntax.*
import software.amazon.awssdk.http.urlconnection.UrlConnectionHttpClient
import software.amazon.awssdk.regions.Region
import software.amazon.awssdk.services.dynamodb.DynamoDbClient
import software.amazon.awssdk.services.secretsmanager.SecretsManagerClient
import sttp.client4.DefaultSyncBackend
import sttp.tapir.serverless.aws.lambda.*

import java.io.ByteArrayOutputStream
import java.net.{HttpURLConnection, URI}
import java.nio.charset.StandardCharsets
import java.time.Instant
import java.util.Base64
import java.util.zip.GZIPOutputStream

object NativeBootstrap:

  private lazy val runtimeApi = sys.env("AWS_LAMBDA_RUNTIME_API")
  private lazy val handler = sys.env.getOrElse("LAMBDA_HANDLER", "api")
  private lazy val route = handler match
    case h if h.contains("PrefetchWorker") => buildWorkerRoute()
    case "CollectionFetch"                 => buildCollectionFetchRoute()
    case "PlaysFetchPage"                  => buildPlaysFetchPageRoute()
    case "GameFetch"                       => buildGameFetchRoute()
    case "BatchPreparer"                   => buildBatchPreparerRoute()
    case "StatusUpdater"                   => buildStatusUpdaterRoute()
    case "GuideCrawl"                      => buildGuideCrawlRoute()
    case _                                 => buildApiRoute()

  private val corsHeaders = Map(
    "Access-Control-Allow-Origin" -> "*",
    "Access-Control-Allow-Methods" -> "GET, HEAD, POST, OPTIONS",
    "Access-Control-Allow-Headers" -> "Content-Type, Bgg-Filter-Player-Count, Bgg-Filter-Using-Recommended-Players, Bgg-Filter-Min-Duration, Bgg-Filter-Max-Duration, Bgg-Filter-Complexity, Bgg-Filter-Min-Rating, Bgg-Filter-Mechanic, Bgg-Include-Expansions, Bgg-Field-Whitelist, Bgg-Plays-Meta, Bgg-Accept-Partial",
    "Access-Control-Expose-Headers" -> s"${ApiEndpoints.CompleteHeader}, ${ApiEndpoints.ProgressHeader}, Retry-After",
    "Access-Control-Max-Age" -> "86400",
    "Vary" -> "Accept-Encoding"
  )

  private def buildApiRoute(): String => String =
    val endpoints = ApiLambdaHandler.buildEndpoints()
    val interpreter = AwsSyncServerInterpreter(AwsSyncServerOptions.default)
    val apiRoute = interpreter.toRoute(endpoints.all)
    eventJson =>
      val isOptions = parse(eventJson).toOption
        .flatMap(_.hcursor.downField("httpMethod").as[String].toOption)
        .contains("OPTIONS")

      if isOptions then
        AwsResponse(
          isBase64Encoded = false,
          statusCode = 200,
          headers = corsHeaders,
          body = ""
        ).asJson.noSpaces
      else
        val acceptsGzip = parse(eventJson).toOption
          .flatMap(_.hcursor.downField("headers").as[Map[String, String]].toOption)
          .exists(h => h.getOrElse("Accept-Encoding", h.getOrElse("accept-encoding", "")).contains("gzip"))

        val response = jsonDecode[AwsRequestV1](eventJson) match
          case Right(v1) => apiRoute(v1.toV2)
          case Left(err) =>
            AwsResponse(
              isBase64Encoded = false,
              statusCode = 500,
              headers = Map("Content-Type" -> "application/json"),
              body = s"""{"error":"Failed to parse event: ${err.getMessage}"}"""
            )
        val withCors = response.copy(headers = response.headers ++ corsHeaders)
        val isJsonResponse = withCors.headers.get("Content-Type").exists(_.contains("application/json"))
        val compressed =
          if acceptsGzip && isJsonResponse && withCors.body.length > 1024 then gzipResponse(withCors)
          else withCors
        compressed.asJson.noSpaces

  private def buildWorkerRoute(): String => String =
    val worker = PrefetchWorkerLogic.create()
    eventJson => worker.handleSqsEvent(eventJson)

  private def buildCollectionFetchRoute(): String => String =
    val config = AppConfig.load()
    val httpBackend = DefaultSyncBackend()
    val bggClient = BggXmlClient(config.bgg, httpBackend)
    val dynamo = DynamoDbClient
      .builder()
      .region(Region.of(config.aws.region))
      .httpClient(UrlConnectionHttpClient.create())
      .build()
    val requestCache = bgg.cache.DynamoDbRequestCache(dynamo, config.aws.dynamoRequestTable)
    val logic = CollectionFetchLogic(bggClient, config.bgg.retries, Some(requestCache))
    eventJson => logic.handle(eventJson)

  private def buildPlaysFetchPageRoute(): String => String =
    val config = AppConfig.load()
    val httpBackend = DefaultSyncBackend()
    val bggClient = BggXmlClient(config.bgg, httpBackend)
    val dynamo = DynamoDbClient
      .builder()
      .region(Region.of(config.aws.region))
      .httpClient(UrlConnectionHttpClient.create())
      .build()
    val caches = DynamoDbCacheProvider(dynamo, config.aws)
    val prefetchStore = DynamoDbPrefetchStatusStore(dynamo, config.aws.dynamoPrefetchTable)
    val logic = PlaysFetchPageLogic(bggClient, caches.playsCache, prefetchStore)
    eventJson => logic.handle(eventJson)

  private def buildGameFetchRoute(): String => String =
    val config = AppConfig.load()
    val httpBackend = DefaultSyncBackend()
    val bggClient = BggXmlClient(config.bgg, httpBackend)
    val dynamo = DynamoDbClient
      .builder()
      .region(Region.of(config.aws.region))
      .httpClient(UrlConnectionHttpClient.create())
      .build()
    val caches = DynamoDbCacheProvider(dynamo, config.aws)
    val logic = GameFetchLogic(bggClient, caches, config.cache.vectorMinRatings, () => Instant.now())
    eventJson => logic.handle(eventJson)

  private def buildBatchPreparerRoute(): String => String =
    val config = AppConfig.load()
    val dynamo = DynamoDbClient
      .builder()
      .region(Region.of(config.aws.region))
      .httpClient(UrlConnectionHttpClient.create())
      .build()
    val caches = DynamoDbCacheProvider(dynamo, config.aws)
    val logic = BatchPreparerLogic(caches.gameCache)
    eventJson => logic.handle(eventJson)

  private def buildStatusUpdaterRoute(): String => String =
    val config = AppConfig.load()
    val dynamo = DynamoDbClient
      .builder()
      .region(Region.of(config.aws.region))
      .httpClient(UrlConnectionHttpClient.create())
      .build()
    val prefetchStore = DynamoDbPrefetchStatusStore(dynamo, config.aws.dynamoPrefetchTable)
    val logic = StatusUpdaterLogic(prefetchStore)
    eventJson => logic.handle(eventJson)

  private def buildGuideCrawlRoute(): String => String =
    val config = AppConfig.load()
    val httpBackend = DefaultSyncBackend()
    val dynamo = DynamoDbClient
      .builder()
      .region(Region.of(config.aws.region))
      .httpClient(UrlConnectionHttpClient.create())
      .build()
    val guides = AnthropicKey.resolve(config.guides, readSecret(config.aws.region))
    val store = DynamoDbGuideStore(dynamo, config.aws.dynamoGuidesTable)
    val checker = HttpLinkChecker(httpBackend)
    val cards = PlayCardMaker(
      store = store,
      writer = ClaudeCardWriter(guides.anthropicApiKey, httpBackend),
      probe = checker,
      dailyLimit = guides.cardsPerDay,
      clock = () => Instant.now()
    )
    val crawler = GuideCrawler(
      games = DynamoDbStoredGames(dynamo, config.aws.dynamoGameTable),
      store = store,
      videos = BggXmlClient(config.bgg, httpBackend),
      finder = ClaudeGuideFinder(guides.anthropicApiKey, httpBackend),
      checker = checker,
      judge = GuideJudge(guides.trustedHosts, guides.autoPublish, guides.blockedVideoChannels),
      dailyLimit = guides.searchesPerDay,
      clock = () => Instant.now()
    )
    val logic = GuideCrawlLogic(cards, crawler, store)
    // Started on a schedule: the event says nothing of use
    _ => logic.handle()

  // Builds the Secrets Manager client only when a secret is actually read.
  private def readSecret(region: String): SecretReader = id =>
    val client = SecretsManagerClient
      .builder()
      .region(Region.of(region))
      .httpClient(UrlConnectionHttpClient.create())
      .build()
    try AnthropicKey.secretsManager(client)(id)
    finally client.close()

  def main(args: Array[String]): Unit =
    System.err.println(s"[bootstrap] Starting handler=$handler")
    pollLoop()

  @scala.annotation.tailrec
  private def pollLoop(): Nothing =
    val (requestId, event) = nextInvocation()
    try
      val response = route(event)
      postResponse(requestId, response)
    catch
      case e: Exception =>
        System.err.println(s"[bootstrap] Error processing $requestId: ${e.getMessage}")
        e.printStackTrace(System.err)
        postError(requestId, e)
    pollLoop()

  private def nextInvocation(): (String, String) =
    withConnection(s"http://$runtimeApi/2018-06-01/runtime/invocation/next", "GET") { conn =>
      val requestId = conn.getHeaderField("Lambda-Runtime-Aws-Request-Id")
      val body = readBody(conn)
      (requestId, body)
    }

  private def postResponse(requestId: String, body: String): Unit =
    withConnection(s"http://$runtimeApi/2018-06-01/runtime/invocation/$requestId/response", "POST") { conn =>
      writeBody(conn, body)
      conn.getResponseCode: Unit
    }

  private def postError(requestId: String, e: Exception): Unit =
    withConnection(s"http://$runtimeApi/2018-06-01/runtime/invocation/$requestId/error", "POST") { conn =>
      val errorBody = s"""{"errorMessage":"${Option(e.getMessage).getOrElse(
          e.getClass.getName
        )}","errorType":"${e.getClass.getName}"}"""
      writeBody(conn, errorBody)
      conn.getResponseCode: Unit
    }

  private def gzipResponse(response: AwsResponse): AwsResponse =
    val rawBytes =
      if response.isBase64Encoded then Base64.getDecoder.decode(response.body)
      else response.body.getBytes(StandardCharsets.UTF_8)
    val baos = ByteArrayOutputStream()
    val gzip = GZIPOutputStream(baos)
    gzip.write(rawBytes)
    gzip.close()
    response.copy(
      isBase64Encoded = true,
      headers = response.headers + ("Content-Encoding" -> "gzip"),
      body = Base64.getEncoder.encodeToString(baos.toByteArray)
    )

  private def withConnection[T](url: String, method: String)(f: HttpURLConnection => T): T =
    val conn = URI.create(url).toURL.openConnection().asInstanceOf[HttpURLConnection]
    conn.setRequestMethod(method)
    try f(conn)
    finally conn.disconnect()

  private def writeBody(conn: HttpURLConnection, body: String): Unit =
    conn.setDoOutput(true)
    conn.setRequestProperty("Content-Type", "application/json")
    val os = conn.getOutputStream
    os.write(body.getBytes(StandardCharsets.UTF_8))
    os.close()

  private def readBody(conn: HttpURLConnection): String =
    val source = scala.io.Source.fromInputStream(conn.getInputStream, "UTF-8")
    try source.mkString
    finally source.close()
