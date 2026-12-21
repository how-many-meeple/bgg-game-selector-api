package bgg.routes

import bgg.analytics.CollectionAnalytics
import bgg.bggapi.{GameService, OnCacheMiss}
import bgg.cache.{CacheKeys, GameCache}
import bgg.config.AppConfig
import bgg.domain.{CollectionResult, Coverage, Fail, GameData, GameFilters, GameId, SourceType}
import bgg.filter.GameFilter
import bgg.guides.{
  CardEntry,
  CardLine,
  CardSequence,
  CardStep,
  GuideLink,
  GuideRecord,
  GuideStatus,
  GuideStore,
  PlayCard,
  PlayCardState
}
import bgg.prefetch.{PrefetchRecord, PrefetchStatus, PrefetchStatusStore}
import bgg.recommendation.{RecommendationEngine, RecommendedGame}
import bgg.store.VectorStore
import bgg.vector.{VectorDimensions, VectorMath, MechanicVocabulary, CategoryVocabulary}
import com.typesafe.scalalogging.StrictLogging
import io.circe.derivation.{Configuration, ConfiguredCodec}
import io.circe.syntax.*
import io.circe.{Encoder, Json}
import sttp.model.{Header, HeaderNames, StatusCode}
import sttp.tapir.*
import sttp.tapir.generic.auto.*
import sttp.tapir.json.circe.*

import java.util.Base64

given Configuration = Configuration.default.withSnakeCaseMemberNames

case class PrefetchRequest(sourceType: String, sourceId: String) derives ConfiguredCodec
case class PrefetchResponse(status: String, message: String) derives ConfiguredCodec

case class RecommendRequest(gameIds: List[Int], limit: Option[Int], excludeIds: Option[List[Int]])
    derives ConfiguredCodec

case class RecommendResponse(
    recommendations: List[RecommendedGameJson],
    inputGamesCount: Int,
    tasteVectorDimensions: Int
) derives ConfiguredCodec

case class RecommendedGameJson(gameId: Int, name: String, similarityScore: Double, game: Option[Json])
    derives ConfiguredCodec

case class StatusResponse(status: String, sourceType: String, sourceId: String) derives ConfiguredCodec

case class GuideJson(url: String, source: Option[String], detail: Option[String]) derives ConfiguredCodec
// Derived one level at a time: deriving the card in one go nests past the compiler's inlining limit.
given Schema[CardLine] = Schema.derived
given Schema[CardStep] = Schema.derived
given Schema[CardSequence] = Schema.derived
given Schema[CardEntry] = Schema.derived
given Schema[PlayCard] = Schema.derived
case class GuidesResponse(rulebook: Option[GuideJson], howToPlay: Option[GuideJson], playCard: Option[PlayCard])
    derives ConfiguredCodec

class ApiEndpoints(
    gameService: GameService,
    gameCache: GameCache,
    vectorStore: VectorStore,
    prefetchStore: PrefetchStatusStore,
    prefetchTrigger: PrefetchTrigger,
    config: AppConfig,
    guideStore: GuideStore
) extends StrictLogging:

  import ErrorOutput.*
  import ApiEndpoints.*

  private val headers: EndpointInput[List[Header]] = extractFromRequest(_.headers.toList)
  private val responseHeaders: EndpointIO[List[Header]] = sttp.tapir.headers

  // GET /health
  val healthEndpoint = baseEndpoint.get
    .in("health")
    .out(jsonBody[Json])
    .handle { _ =>
      Right(
        Json.obj(
          "status" -> Json.fromString("ok"),
          "cache_backend" -> Json.fromString(config.cache.backend.toString.toLowerCase)
        )
      )
    }

  // GET /collection/:username
  // Does not share gameListEndpoint: the response is enriched with per-user lastModified dates.
  val collectionEndpoint = baseEndpoint.get
    .in("collection" / path[String]("id"))
    .in(headers)
    .out(jsonBody[List[Json]])
    .out(responseHeaders)
    .handle { (id, hdrs) =>
      val filters = HeaderFilters.fromHeaders(hdrs)
      resolveBlockable(SourceType.Collection, id, partialIfAccepted(hdrs)(gameService.cachedCollection(id)))(
        gameService.resolveCollection(id, _)
      )
        .map((result, coverage) => (collectionJson(result, filters), coverageHeaders(coverage)))
    }

  // Expansion counts are taken over the whole collection, before filtering, so a game still
  // reports the expansions its owner has even when expansions are filtered out of the list.
  private def collectionJson(result: CollectionResult, filters: GameFilters): List[Json] =
    val expansionCounts = result.ownedExpansionCounts
    val enriched = GameFilter(result.games, filters).map { game =>
      val lastModified = result.lastModifiedByGame.get(game.id).fold(Json.Null)(Json.fromString)
      game.toJson.deepMerge(
        Json.obj(
          "lastmodified" -> lastModified,
          "owned_expansions" -> Json.fromInt(expansionCounts.getOrElse(game.id, 0))
        )
      )
    }
    FieldReduction.filterFields(enriched, filters.fieldWhitelist)

  // GET /collection/:username/analytics — aggregate stats folded over the resolved collection.
  // Never partial: stats over part of a collection would mislead, so it waits (202) for all of it.
  val collectionAnalyticsEndpoint = baseEndpoint.get
    .in("collection" / path[String]("id") / "analytics")
    .out(jsonBody[Json])
    .handle { id =>
      resolveBlockable(SourceType.Collection, id)(gameService.resolveCollection(id, _))
        .map((result, _) => CollectionAnalytics.analyse(result).asJson)
    }

  // GET /geeklist/:id
  val geeklistEndpoint =
    gameListEndpoint("geeklist", SourceType.GeeKList, gameService.cachedGeeklist, gameService.resolveGeeklist)

  private def gameListEndpoint(
      segment: String,
      sourceType: SourceType,
      cachedSoFar: String => Option[(List[GameData], Coverage)],
      resolve: (String, OnCacheMiss) => Either[Fail, List[GameData]]
  ) =
    baseEndpoint.get
      .in(segment / path[String]("id"))
      .in(headers)
      .out(jsonBody[List[Json]])
      .out(responseHeaders)
      .handle { (id, hdrs) =>
        val filters = HeaderFilters.fromHeaders(hdrs)
        resolveBlockable(sourceType, id, partialIfAccepted(hdrs)(cachedSoFar(id)))(resolve(id, _)).map {
          (games, coverage) =>
            (FieldReduction(GameFilter(games, filters), filters.fieldWhitelist), coverageHeaders(coverage))
        }
      }

  // GET /hot
  val hotEndpoint = baseEndpoint.get
    .in("hot")
    .in(headers)
    .out(jsonBody[List[Json]])
    .handle { hdrs =>
      checkPrefetchBlock(SourceType.Hot, "trending")
        .map(Left(_))
        .getOrElse {
          val filters = HeaderFilters.fromHeaders(hdrs)
          gameService.resolveHotGames().map { games =>
            FieldReduction(GameFilter(games, filters), filters.fieldWhitelist)
          }
        }
    }

  // GET /game/:id
  val gameEndpoint = baseEndpoint.get
    .in("game" / path[Int]("id"))
    .in(headers)
    .out(jsonBody[Json])
    .handle { (id, hdrs) =>
      val filters = HeaderFilters.fromHeaders(hdrs)
      val game =
        if FieldReduction.wantsDetails(filters.fieldWhitelist) then gameService.resolveGameWithDetails(GameId(id))
        else gameService.resolveGame(GameId(id))
      game.map(g => FieldReduction(List(g), filters.fieldWhitelist).head)
    }

  // GET /game/:id/expansions — every expansion BGG lists for the game, sorted by name
  val gameExpansionsEndpoint = baseEndpoint.get
    .in("game" / path[Int]("id") / "expansions")
    .in(headers)
    .out(jsonBody[List[Json]])
    .handle { (id, hdrs) =>
      val filters = HeaderFilters.fromHeaders(hdrs)
      gameService.resolveExpansions(GameId(id)).map(FieldReduction(_, filters.fieldWhitelist))
    }

  // GET /game/:id/guides — its rulebook, a video teaching it, and a play card made from the rulebook,
  // each null until one is published.
  // Only reads what the crawler stored: asking never starts a search.
  val gameGuidesEndpoint = baseEndpoint.get
    .in("game" / path[Int]("id") / "guides")
    .out(jsonBody[GuidesResponse])
    .out(header[String]("Cache-Control"))
    .handle { id =>
      val record = guideStore.load(GameId(id))
      val guides = GuidesResponse(
        rulebook = record.flatMap(_.rulebook).flatMap(publishedGuide),
        howToPlay = record.flatMap(_.video).flatMap(publishedGuide),
        playCard = record.flatMap(publishedCard)
      )
      Right((guides, GuidesCacheControl))
    }

  private def publishedGuide(link: GuideLink): Option[GuideJson] =
    Option.when(link.status.isPublished)(GuideJson(link.url, link.source, link.detail))

  // A card's page numbers point into the rulebook it was made from, so it is shown only beside that
  // rulebook, unless a person pinned it.
  private def publishedCard(record: GuideRecord): Option[PlayCard] =
    val rulebook = record.rulebook.filter(_.status.isPublished).map(_.url)
    record.playCard.collect {
      case made: PlayCardState.Made
          if rulebook.isDefined && made.status.isPublished &&
            (made.status == GuideStatus.Pinned || rulebook.contains(made.rulebookUrl)) =>
        made.card
    }

  // GET /plays/:username
  val playsEndpoint = baseEndpoint.get
    .in("plays" / path[String]("username"))
    .in(headers)
    .out(jsonBody[Json])
    .out(responseHeaders)
    .handle { (username, hdrs) =>
      val includeMeta = hdrs.exists(_.name.equalsIgnoreCase("Bgg-Plays-Meta"))
      // Not blocked while a prefetch runs: plays cached so far are served, flagged incomplete
      // in the meta, and only a user with none cached yet gets the 202.
      val record = prefetchStore.get(SourceType.Plays, username)
      resolveSource(SourceType.Plays, username, record)(gameService.resolvePlays(username, _)).map { plays =>
        val coverage =
          if record.exists(_.status == PrefetchStatus.Processing) then Coverage.Partial(plays.size, None)
          else Coverage.Complete
        val groupedPlays = plays.groupBy(_.gameId).toList.map { (gameId, gamePlays) =>
          val totalPlays = gamePlays.map(_.quantity).sum
          val playsArray = Json.fromValues(gamePlays.map { p =>
            Json.obj(
              "play_id" -> Json.fromInt(p.playId),
              "date" -> Json.fromString(p.date),
              "length" -> Json.fromInt(p.length),
              "players" -> Json.fromValues(p.players.map { pl =>
                Json.obj(
                  "username" -> Json.fromString(pl.username),
                  "name" -> Json.fromString(pl.name),
                  "score" -> pl.score.filter(_.nonEmpty).fold(Json.Null)(Json.fromString),
                  "win" -> Json.fromBoolean(pl.win)
                )
              })
            )
          })
          Json.obj(
            "game_id" -> Encoder[GameId].apply(gameId),
            "game_name" -> Json.fromString(gamePlays.head.gameName),
            "total_plays" -> Json.fromInt(totalPlays),
            "plays" -> playsArray
          )
        }
        val body =
          if includeMeta then
            Json.obj(
              "plays" -> Json.fromValues(groupedPlays),
              "meta" -> playsMetadata(record)
            )
          else Json.fromValues(groupedPlays)
        (body, coverageHeaders(coverage))
      }
    }

  private def playsMetadata(record: Option[PrefetchRecord]): Json =
    record match
      case Some(record) if record.status == PrefetchStatus.Processing =>
        val pagesFetched = record.reason.stripPrefix("page:").toIntOption.getOrElse(0)
        Json.obj(
          "complete" -> Json.fromBoolean(false),
          "pages_fetched" -> Json.fromInt(pagesFetched),
          "retry_after_seconds" -> Json.fromInt(PartialRetryAfterSeconds)
        )
      case _ =>
        Json.obj("complete" -> Json.fromBoolean(true))

  // GET /search/:query
  val searchEndpoint = baseEndpoint.get
    .in("search" / path[String]("query"))
    .in(headers)
    .out(jsonBody[List[Json]])
    .handle { (query, hdrs) =>
      val filters = HeaderFilters.fromHeaders(hdrs)
      gameService.search(query).map(FieldReduction(_, filters.fieldWhitelist))
    }

  // POST /prefetch
  val prefetchEndpoint = baseEndpoint.post
    .in("prefetch")
    .in(jsonBody[PrefetchRequest])
    .out(statusCode and jsonBody[PrefetchResponse])
    .handle { req =>
      SourceType.fromString(req.sourceType) match
        case Left(e)           => Left(Fail.IncorrectInput(e))
        case Right(sourceType) =>
          // Normalize once at the entry point so the whole prefetch pipeline — Step Functions
          // input, status keys, and the downstream data caches — carries the same identifier.
          val sourceId = CacheKeys.normalize(req.sourceId)
          if sourceId.isEmpty then Left(Fail.IncorrectInput("source_id must not be empty"))
          else if !prefetchStore.isQueueable(sourceType, sourceId) then
            val status = prefetchStore.get(sourceType, sourceId).map(_.status.dbKey).getOrElse("pending")
            Right((StatusCode.Ok, PrefetchResponse(status, "Already queued or recently completed")))
          else
            queuePrefetch(sourceType, sourceId)
            Right((StatusCode.Accepted, PrefetchResponse("pending", "Queued for prefetch")))
    }

  // GET /prefetch/status/:sourceType/:sourceId
  val prefetchStatusEndpoint = baseEndpoint.get
    .in("prefetch" / "status" / path[String]("sourceType") / path[String]("sourceId"))
    .out(jsonBody[Json])
    .handle { (sourceTypeStr, sourceId) =>
      SourceType.fromString(sourceTypeStr) match
        case Left(e) => Left(Fail.IncorrectInput(e))
        case Right(sourceType) =>
          prefetchStore.get(sourceType, sourceId) match
            case None =>
              Left(Fail.NotFound(s"No prefetch run found for $sourceTypeStr/$sourceId"))
            case Some(record) =>
              Right(
                Json.obj(
                  "source_type" -> Json.fromString(sourceTypeStr),
                  "source_id" -> Json.fromString(sourceId),
                  "status" -> Json.fromString(record.status.dbKey),
                  "reason" -> Json.fromString(record.reason)
                )
              )
    }

  // POST /recommendations/from-games
  val recommendationsEndpoint = baseEndpoint.post
    .in("recommendations" / "from-games")
    .in(jsonBody[RecommendRequest])
    .in(headers)
    .out(jsonBody[RecommendResponse])
    .handle { (req, hdrs) =>
      val gameIds = req.gameIds.map(GameId(_))
      val limit = req.limit.getOrElse(DefaultRecommendationLimit)
      val excludeIds = req.excludeIds.getOrElse(Nil).map(GameId(_)).toSet ++ gameIds.toSet
      val filters = HeaderFilters.fromHeaders(hdrs)

      val games = resolveInputGames(gameIds)
      if games.isEmpty then Left(Fail.NotFound("None of the provided game IDs could be resolved"))
      else
        val tasteVector = VectorMath.buildTasteVector(games)
        val recommendations = RecommendationEngine.recommend(
          tasteVector = tasteVector,
          vectorStore = vectorStore,
          gameCache = gameCache,
          limit = limit,
          excludeIds = excludeIds,
          filters = filters
        )
        val enriched = enrichRecommendations(recommendations)
        Right(
          RecommendResponse(
            recommendations = enriched,
            inputGamesCount = games.size,
            tasteVectorDimensions = VectorDimensions
          )
        )
    }

  // GET /recommendations/schema
  val schemaEndpoint = baseEndpoint.get
    .in("recommendations" / "schema")
    .out(jsonBody[Json])
    .handle { _ =>
      Right(
        Json.obj(
          "total_dimensions" -> Json.fromInt(VectorDimensions),
          "mechanics" -> Json.obj(
            "start_index" -> Json.fromInt(0),
            "count" -> Json.fromInt(MechanicVocabulary.size),
            "vocabulary" -> MechanicVocabulary.asJson
          ),
          "categories" -> Json.obj(
            "start_index" -> Json.fromInt(MechanicVocabulary.size),
            "count" -> Json.fromInt(CategoryVocabulary.size),
            "vocabulary" -> CategoryVocabulary.asJson
          )
        )
      )
    }

  // GET /cors-proxy/:b64url
  val corsProxyEndpoint = baseEndpoint.get
    .in("cors-proxy" / path[String]("b64url"))
    .out(byteArrayBody)
    .out(header[String]("Content-Type"))
    .out(header[String]("Cache-Control"))
    .handle { b64url =>
      decodeProxyUrl(b64url) match
        case Left(e) => Left(Fail.IncorrectInput(e))
        case Right(url) =>
          try
            val conn = java.net.URI.create(url).toURL.openConnection().asInstanceOf[java.net.HttpURLConnection]
            conn.setRequestMethod("GET")
            conn.setConnectTimeout(10000)
            conn.setReadTimeout(10000)
            try
              val contentType = Option(conn.getContentType).getOrElse("application/octet-stream")
              val is = conn.getInputStream
              val baos = new java.io.ByteArrayOutputStream()
              val buf = new Array[Byte](8192)
              var n = is.read(buf)
              while n >= 0 do
                baos.write(buf, 0, n)
                n = is.read(buf)
              Right((baos.toByteArray, contentType, ImmutableCacheControl))
            finally conn.disconnect()
          catch
            case e: Exception =>
              logger.error(s"CORS proxy failed for $url", e)
              Left(Fail.IncorrectInput(s"Proxy request failed: ${e.getClass.getName}: ${e.getMessage}"))
    }

  // 302 to the b64url proxy so image bytes are cached once, under the URL the frontend already uses
  private def gameImageRedirect(id: Int, preferThumbnail: Boolean): Either[Fail, (String, String)] =
    gameService.resolveGameIds(List(GameId(id))).flatMap {
      case game :: _ =>
        val imageUrl = if preferThumbnail then game.thumbnail.orElse(game.image) else game.image.orElse(game.thumbnail)
        imageUrl
          .map(url => (s"/cors-proxy/${encodeProxyUrl(url)}", GameImageCacheControl))
          .toRight(Fail.NotFound(s"Game $id has no image"))
      case Nil => Left(Fail.NotFound(s"Game $id not found"))
    }

  private val gameImageBase = baseEndpoint.get
    .in("cors-proxy" / "game" / path[Int]("id"))
    .out(statusCode(StatusCode.Found))
    .out(header[String]("Location"))
    .out(header[String]("Cache-Control"))

  // GET /cors-proxy/game/:id
  val corsProxyGameImageEndpoint = gameImageBase
    .handle(id => gameImageRedirect(id, preferThumbnail = false))

  // GET /cors-proxy/game/:id/thumbnail
  val corsProxyGameThumbnailEndpoint = gameImageBase
    .in("thumbnail")
    .handle(id => gameImageRedirect(id, preferThumbnail = true))

  private def resolveGamesAsMap(ids: List[GameId]): Map[GameId, GameData] =
    gameService.resolveGameIds(ids) match
      case Right(games) => games.map(g => (g.id, g)).toMap
      case Left(_)      => gameCache.loadBatch(ids).map(g => (g.id, g)).toMap

  private def resolveInputGames(gameIds: List[GameId]): List[GameData] =
    resolveGamesAsMap(gameIds).values.toList

  private def enrichRecommendations(recommendations: List[RecommendedGame]): List[RecommendedGameJson] =
    val gameMap = resolveGamesAsMap(recommendations.map(_.gameId))

    recommendations.map { r =>
      RecommendedGameJson(
        r.gameId.value,
        r.name,
        math.round(r.similarityScore * ScorePrecision) / ScorePrecision,
        gameMap.get(r.gameId).map(g => FieldReduction.withoutDetails(g.toJson))
      )
    }

  // Checks if a prefetch result blocks the main collection/geeklist request.
  // Returns Some(result) if the request should be blocked, None to continue normally.
  // Some(fail) short-circuits the request; None means serve. Callers wrap in Left themselves.
  private def checkPrefetchBlock(sourceType: SourceType, sourceId: String): Option[Fail] =
    prefetchStore.get(sourceType, sourceId).flatMap(prefetchBlock(sourceId, _))

  private def prefetchBlock(sourceId: String, record: PrefetchRecord): Option[Fail] =
    record.status match
      case PrefetchStatus.Pending | PrefetchStatus.Processing =>
        Some(Fail.PrefetchInProgress(record.status.dbKey))
      case PrefetchStatus.NotFound =>
        Some(Fail.BggUserNotFound(sourceId))
      case PrefetchStatus.Failed =>
        Some(Fail.BggRateLimited(record.reason.ifEmpty(s"Previous attempt to load '$sourceId' failed")))
      case PrefetchStatus.Completed => None

  // A source blocked after its prefetch failed (see prefetchBlock), else resolved as
  // resolveSource does. While it is loading in the background (a prefetch running, or one just
  // queued), whatever cachedSoFar has is served, marked partial, rather than a 202.
  private def resolveBlockable[A](
      sourceType: SourceType,
      sourceId: String,
      cachedSoFar: => Option[(A, Coverage)] = None
  )(resolve: OnCacheMiss => Either[Fail, A]): Either[Fail, (A, Coverage)] =
    val record = prefetchStore.get(sourceType, sourceId)
    val resolved = record.flatMap(prefetchBlock(sourceId, _)).toLeft(()).flatMap { _ =>
      resolveSource(sourceType, sourceId, record)(resolve).map(_ -> Coverage.Complete)
    }
    resolved match
      case Left(loading: Fail.PrefetchInProgress) => cachedSoFar.toRight(loading)
      case other                                  => other

  // Partial collections and geeklists are opt-in: a client that doesn't ask would take a part
  // for the whole, so it keeps getting 202 until everything is cached.
  private def partialIfAccepted[A](hdrs: List[Header])(cachedSoFar: => Option[A]): Option[A] =
    if hdrs.exists(_.name.equalsIgnoreCase(AcceptPartialHeader)) then cachedSoFar else None

  // Partial responses say so in headers, so every endpoint's body keeps its shape. Complete
  // ones carry none.
  private def coverageHeaders(coverage: Coverage): List[Header] = coverage match
    case Coverage.Complete => Nil
    case Coverage.Partial(loaded, total) =>
      List(
        Header(CompleteHeader, "false"),
        Header(HeaderNames.RetryAfter, PartialRetryAfterSeconds.toString)
      ) ++ total.map(total => Header(ProgressHeader, s"$loaded/$total"))

  // Data not yet cached is never loaded inline where a background prefetch can load it (a big
  // history takes minutes; API Gateway gives a request 29s): its prefetch is queued instead and
  // the request answers 202, for the client to retry. After a completed prefetch, whatever is
  // still missing is fetched inline: it is small (a few evicted games), or legitimately absent
  // (a user with no plays caches nothing), where deferring again would answer 202 forever.
  // NotCached never leaves here: unhandled, it would be a 500, not a silent endless retry.
  private def resolveSource[A](sourceType: SourceType, sourceId: String, record: Option[PrefetchRecord])(
      resolve: OnCacheMiss => Either[Fail, A]
  ): Either[Fail, A] =
    val onMiss =
      if record.exists(_.status == PrefetchStatus.Completed) then OnCacheMiss.FetchLive
      else prefetchTrigger.onCacheMiss
    resolve(onMiss) match
      case Left(Fail.NotCached(what)) =>
        logger.info(s"$what not cached; loading it in the background")
        Left(record.flatMap(prefetchBlock(sourceId, _)).getOrElse {
          queuePrefetch(sourceType, sourceId)
          Fail.PrefetchInProgress(PrefetchStatus.Pending.dbKey)
        })
      case result => result

  // Starts a background prefetch of the source unless one is already under way.
  private def queuePrefetch(sourceType: SourceType, sourceId: String): Unit =
    val id = CacheKeys.normalize(sourceId)
    if prefetchStore.isQueueable(sourceType, id) then
      prefetchTrigger.trigger(sourceType, id)
      prefetchStore.set(sourceType, id, PrefetchStatus.Pending)

  val all: List[sttp.tapir.server.ServerEndpoint[Any, sttp.shared.Identity]] = List(
    healthEndpoint,
    collectionEndpoint,
    collectionAnalyticsEndpoint,
    geeklistEndpoint,
    hotEndpoint,
    gameEndpoint,
    gameExpansionsEndpoint,
    gameGuidesEndpoint,
    playsEndpoint,
    searchEndpoint,
    prefetchEndpoint,
    prefetchStatusEndpoint,
    recommendationsEndpoint,
    schemaEndpoint,
    corsProxyEndpoint,
    corsProxyGameImageEndpoint,
    corsProxyGameThumbnailEndpoint
  )

object ApiEndpoints:
  val DefaultRecommendationLimit = 10
  val ScorePrecision = 10000.0
  val ImmutableCacheControl = "public, max-age=31536000, immutable"
  // 30 days: a game's BGG image can change, so the id -> image mapping isn't immutable
  val GameImageCacheControl = "public, max-age=2592000"
  // An hour, so a link withdrawn after review soon stops being offered
  val GuidesCacheControl = "public, max-age=3600"
  // Marking a partial response (see coverageHeaders); browsers need them in
  // Access-Control-Expose-Headers to read them
  val AcceptPartialHeader = "Bgg-Accept-Partial"
  val CompleteHeader = "Bgg-Complete"
  val ProgressHeader = "Bgg-Progress"
  val PartialRetryAfterSeconds = 30

private def encodeProxyUrl(url: String): String =
  Base64.getUrlEncoder.withoutPadding.encodeToString(url.getBytes("UTF-8"))

private def decodeProxyUrl(raw: String): Either[String, String] =
  // Strip leading underscore added by HMM frontend, restore base64url padding
  val stripped = raw.stripPrefix("_")
  val padded = stripped + "=" * ((-stripped.length) % 4)
  try
    val decoded = new String(Base64.getUrlDecoder.decode(padded))
    if decoded.startsWith("http://") || decoded.startsWith("https://") then Right(decoded)
    else Left("Not a valid URL to proxy")
  catch case _: Exception => Left("Unable to decode requested proxy item")

extension (s: String) private def ifEmpty(fallback: String): String = if s.isEmpty then fallback else s
