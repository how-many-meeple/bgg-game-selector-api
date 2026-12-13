package bgg.bggapi

import bgg.cache.{CacheKeys, CacheProvider}
import bgg.domain.{CollectionItem, CollectionResult, Coverage, Fail, GameData, GameId, PlayData, SearchHit}
import bgg.store.StoredVector
import bgg.vector.VectorMath
import com.typesafe.scalalogging.StrictLogging
import ox.*

import java.time.{Instant, Year}
import scala.concurrent.duration.*

class GameService(
    bggClient: BggClient,
    caches: CacheProvider,
    vectorMinRatings: Int,
    clock: () => Instant,
    searchExtrasLimit: FiniteDuration = 5.seconds
) extends StrictLogging:

  private val gameCache = caches.gameCache
  private val vectorStore = caches.vectorStore
  private val requestCache = caches.requestCache
  private val playsCache = caches.playsCache

  // With Defer, a few missing games are still fetched inline: only more than one request's
  // worth is left to the background.
  def resolveGameIds(ids: List[GameId], onMiss: OnCacheMiss = OnCacheMiss.FetchLive): Either[Fail, List[GameData]] =
    val (cached, missing) = partitionCached(ids)
    if missing.isEmpty then Right(cached.sortBy(_.name))
    else
      val missRule = if missing.sizeIs > MaxInlineGameFetch then onMiss else OnCacheMiss.FetchLive
      orDefer(missRule, s"${missing.size} games"):
        bggClient.fetchGamesByIds(missing).map { fetched =>
          cacheAndSyncAll(fetched)
          (cached ++ fetched).sortBy(_.name)
        }

  // Two BGG thing batches: comfortably inside one request.
  private val MaxInlineGameFetch = 40

  private def orDefer[A](onMiss: OnCacheMiss, what: => String)(fetch: => Either[Fail, A]): Either[Fail, A] =
    onMiss match
      case OnCacheMiss.FetchLive => fetch
      case OnCacheMiss.Defer     => Left(Fail.NotCached(what))

  def resolveGame(id: GameId): Either[Fail, GameData] = resolveGameHaving(id)(_ => true)

  // As resolveGame, but a game cached before descriptions and publishers were recorded is
  // refetched to learn them.
  def resolveGameWithDetails(id: GameId): Either[Fail, GameData] = resolveGameHaving(id)(_.hasDetails)

  // Every expansion BGG lists for a base game, sorted by name. A base game cached before its
  // expansion list was recorded is refetched from BGG (and re-cached) to learn it.
  def resolveExpansions(id: GameId): Either[Fail, List[GameData]] =
    resolveGameHaving(id)(_.expansionIds.isDefined).flatMap { game =>
      game.expansionIds match
        case Some(ids) if ids.nonEmpty => resolveGameIds(ids.distinct)
        case _                         => Right(Nil)
    }

  // The cached game if it has what the caller needs, else fetched from BGG and re-cached.
  private def resolveGameHaving(id: GameId)(isComplete: GameData => Boolean): Either[Fail, GameData] =
    gameCache.loadBatch(List(id)).find(isComplete) match
      case Some(game) => Right(game)
      case None =>
        bggClient.fetchGamesByIds(List(id)).flatMap {
          case game :: _ =>
            // replace, not save: an entry cached before a needed field existed must be upgraded
            gameCache.replace(game, clock())
            syncVector(game)
            Right(game)
          case Nil => Left(Fail.NotFound(s"Game ${id.value} not found"))
        }

  private val CacheSyncParallelism = 8
  private val CollectionIdsTtlSeconds = 24L * 3600

  // Per-user collection metadata (lastModified date) is kept separate from the globally-shared
  // GameData cache so one user's dates never leak into another's collection or /hot.
  def resolveCollection(
      username: String,
      onMiss: OnCacheMiss = OnCacheMiss.FetchLive
  ): Either[Fail, CollectionResult] =
    val idsKey = CacheKeys.collectionIds(username)
    val datesKey = CacheKeys.collectionDates(username)
    requestCache.load[List[Int]](idsKey) match
      case Some(ids) =>
        logger.debug(s"Collection IDs for $username served from request cache (${ids.size} ids)")
        val lastModified = loadCachedDates(datesKey)
        resolveGameIds(ids.map(GameId(_)), onMiss).map(games => CollectionResult(games, lastModified))
      case None =>
        orDefer(onMiss, s"collection $username"):
          bggClient.fetchCollection(username).flatMap { items =>
            requestCache.save(idsKey, items.map(_.id.value), CollectionIdsTtlSeconds, clock())
            requestCache.save(datesKey, CollectionItem.datesByIdString(items), CollectionIdsTtlSeconds, clock())
            val lastModified = CollectionItem.datesByGameId(items)
            resolveGameIds(items.map(_.id)).map(games => CollectionResult(games, lastModified))
          }

  // The part of a collection cached so far, while its prefetch fills in the rest: cached games
  // only, no BGG calls. None until the prefetch has cached the collection's ids.
  def cachedCollection(username: String): Option[(CollectionResult, Coverage)] =
    cachedSoFar(CacheKeys.collectionIds(username)).map { (games, coverage) =>
      CollectionResult(games, loadCachedDates(CacheKeys.collectionDates(username))) -> coverage
    }

  // As cachedCollection, for a geeklist.
  def cachedGeeklist(listId: String): Option[(List[GameData], Coverage)] =
    cachedSoFar(CacheKeys.geeklistIds(listId))

  private def cachedSoFar(idsKey: String): Option[(List[GameData], Coverage)] =
    requestCache.load[List[Int]](idsKey).map { ids =>
      val distinct = ids.distinct
      val games = gameCache.loadBatch(distinct.map(GameId(_))).sortBy(_.name)
      games -> Coverage.Partial(games.size, Some(distinct.size))
    }

  private def loadCachedDates(key: String): Map[GameId, String] =
    requestCache
      .load[Map[String, String]](key)
      .getOrElse(Map.empty)
      .flatMap((idString, date) => idString.toIntOption.map(id => GameId(id) -> date))

  def resolveGeeklist(listId: String, onMiss: OnCacheMiss = OnCacheMiss.FetchLive): Either[Fail, List[GameData]] =
    val cacheKey = CacheKeys.geeklistIds(listId)
    requestCache.load[List[Int]](cacheKey) match
      case Some(ids) =>
        logger.debug(s"Geeklist IDs for $listId served from request cache (${ids.size} ids)")
        resolveGameIds(ids.map(GameId(_)), onMiss)
      case None =>
        orDefer(onMiss, s"geeklist $listId"):
          bggClient.fetchGeeklist(listId).flatMap { ids =>
            requestCache.save(cacheKey, ids.map(_.value), CollectionIdsTtlSeconds, clock())
            resolveGameIds(ids)
          }

  private val HotListCacheKey = "hot:trending"
  private val HotListTtlSeconds = 7L * 24 * 3600

  def resolveHotGames(): Either[Fail, List[GameData]] =
    requestCache.load[List[GameData]](HotListCacheKey) match
      case Some(games) =>
        logger.debug(s"Hot list served from request cache (${games.size} games)")
        Right(games)
      case None =>
        bggClient.fetchHotGames().flatMap(resolveGameIds(_)).map { games =>
          requestCache.save(HotListCacheKey, games, HotListTtlSeconds, clock())
          logger.info(s"Fetched and cached hot list with ${games.size} games")
          games
        }

  def search(query: String): Either[Fail, List[GameData]] =
    for
      candidates <- searchCandidates(query)
      games <- resolveCandidates(candidates)
    yield SearchRanking.rank(query, candidates, games)

  private val SearchHitsTtlSeconds = 24L * 3600

  // BGG's search can take longer than one request allows, so its answer is kept for a day. An empty
  // one isn't: the game may be about to be added.
  private def searchCandidates(query: String): Either[Fail, List[SearchHit]] =
    val key = CacheKeys.searchHits(query)
    requestCache.load[List[SearchHit]](key) match
      case Some(candidates) => Right(candidates)
      case None =>
        bggClient.searchGames(query).map { hits =>
          val candidates = SearchRanking.candidates(query, hits)
          if candidates.nonEmpty then requestCache.save(key, candidates, SearchHitsTtlSeconds, clock())
          candidates
        }

  private val SearchFetchBatchSize = 20

  // Candidates arrive best match first, so only the first batch has to succeed.
  private def resolveCandidates(candidates: List[SearchHit]): Either[Fail, List[GameData]] =
    val (cached, missing) = partitionCached(candidates.map(_.id))
    missing.grouped(SearchFetchBatchSize).toList match
      case Nil => Right(cached)
      case best :: others =>
        fetchTogether(best, others).map { fetched =>
          cacheAndSyncAll(fetched)
          cached ++ fetched
        }

  // BGG can take many seconds over a batch it hasn't served lately: one after another, batches
  // could outlast the request.
  private def fetchTogether(best: List[GameId], others: List[List[GameId]]): Either[Fail, List[GameData]] =
    supervised:
      val extras = others.map(ids => forkUnsupervised(fetchWithinLimit(ids)))
      bggClient.fetchGamesByIds(best).map(_ ++ extras.flatMap(_.join()))

  private def fetchWithinLimit(ids: List[GameId]): List[GameData] =
    timeoutOption(searchExtrasLimit)(bggClient.fetchGamesByIds(ids)) match
      case Some(Right(games)) => games
      case Some(Left(err)) =>
        logger.warn(s"Search continues without ${ids.size} weaker matches: $err")
        Nil
      case None =>
        logger.info(s"Search continues without ${ids.size} weaker matches: no answer within $searchExtrasLimit")
        Nil

  def resolvePlays(username: String, onMiss: OnCacheMiss = OnCacheMiss.FetchLive): Either[Fail, List[PlayData]] =
    playsCache.load(username) match
      case Some(plays) =>
        logger.debug(s"Plays for $username served from cache (${plays.size} plays)")
        Right(plays)
      case None =>
        orDefer(onMiss, s"plays $username"):
          fetchAllPlays(username).map { plays =>
            playsCache.save(username, plays)
            plays
          }

  private val PlaysCacheTtlSeconds = 24L * 3600

  def fetchAndCachePlays(username: String): Unit =
    if playsCache.isFresh(username, PlaysCacheTtlSeconds) then
      logger.debug(s"Plays cache for $username is fresh, skipping fetch")
    else
      fetchAllPlays(username) match
        case Right(plays) =>
          playsCache.save(username, plays)
          logger.info(s"Fetched and cached ${plays.size} plays for $username")
        case Left(err) =>
          logger.warn(s"Failed to fetch plays for $username: $err")

  private val MaxPlayPages = 200

  private def fetchAllPlays(username: String): Either[Fail, List[PlayData]] =
    @scala.annotation.tailrec
    def loop(page: Int, acc: List[List[PlayData]]): Either[Fail, List[PlayData]] =
      if page > MaxPlayPages then
        logger.warn(s"Hit max page limit ($MaxPlayPages) fetching plays for $username")
        Right(acc.reverse.flatten)
      else
        bggClient.fetchPlays(username, page) match
          case Left(err) if page == 1        => Left(err)
          case Left(_)                       => Right(acc.reverse.flatten)
          case Right(plays) if plays.isEmpty => Right(acc.reverse.flatten)
          case Right(plays)                  => loop(page + 1, plays :: acc)
    loop(1, Nil)

  private def partitionCached(ids: List[GameId]): (List[GameData], List[GameId]) =
    val cached = gameCache.loadBatch(ids)
    val cachedIds = cached.map(_.id).toSet
    val missing = ids.filterNot(cachedIds.contains)
    (cached, missing)

  // Each game's cache write + vector sync is independent I/O, so run them in bounded parallel
  // rounds rather than one-at-a-time. No BGG calls here, so no rate-limit delay is needed.
  private def cacheAndSyncAll(games: List[GameData]): Unit =
    if games.sizeIs <= 1 then games.foreach(cacheAndSync)
    else
      supervised:
        games.grouped(CacheSyncParallelism).foreach { round =>
          round.map(g => forkUnsupervised(cacheAndSync(g))).foreach(_.join())
        }

  private def cacheAndSync(game: GameData): Unit =
    gameCache.save(game, clock())
    syncVector(game)

  private def syncVector(game: GameData): Unit =
    val (shouldSync, reason) = shouldVectorize(game)
    if shouldSync then
      val vector = VectorMath.generateGameVector(game)
      vectorStore.save(
        StoredVector(
          gameId = game.id,
          name = game.name,
          vector = vector,
          updatedAt = clock()
        )
      )
      logger.debug(s"Synced vector for game ${game.id.value} (${game.name}) — $reason")
    else logger.debug(s"Skipping vector for game ${game.id.value} (${game.name}) — $reason")

  private val NewGameThresholdYears = 1
  private val NewGameMinRatings = 10

  private def shouldVectorize(game: GameData): (Boolean, String) =
    val usersRated = game.usersRated.getOrElse(0)
    val currentYear = Year.now(java.time.ZoneOffset.UTC).getValue
    val yearsOld = game.yearPublished.map(y => currentYear - y).getOrElse(Int.MaxValue)

    if game.expansion then (false, "expansion — excluded from recommendations")
    else if yearsOld <= NewGameThresholdYears then
      if usersRated >= NewGameMinRatings then (true, s"new game with $usersRated ratings")
      else (false, s"new game but only $usersRated ratings (min: $NewGameMinRatings)")
    else if usersRated >= vectorMinRatings then (true, s"$usersRated ratings")
    else (false, s"only $usersRated ratings (min: $vectorMinRatings)")
