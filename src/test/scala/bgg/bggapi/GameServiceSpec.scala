package bgg.bggapi

import bgg.TestFixtures.testGame
import bgg.cache.{CacheKeys, MemoryGameCache, MemoryPlaysCache, MemoryRequestCache, TestCacheProvider}
import bgg.domain.*
import bgg.store.SqliteVectorStore
import org.scalatest.BeforeAndAfterEach
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

import java.nio.file.{Files, Paths}
import java.time.Instant
import scala.collection.mutable
import scala.concurrent.duration.*

class GameServiceSpec extends AnyWordSpec with Matchers with BeforeAndAfterEach:

  private val vectorDb = "test_game_service_vectors.sqlite"
  private var vectorStore: SqliteVectorStore = _
  private var gameCache: MemoryGameCache = _

  override def beforeEach(): Unit =
    Files.deleteIfExists(Paths.get(vectorDb)): Unit
    vectorStore = SqliteVectorStore(vectorDb)
    gameCache = MemoryGameCache()

  override def afterEach(): Unit =
    vectorStore.close()
    Files.deleteIfExists(Paths.get(vectorDb)): Unit

  private val testPlay = PlayData(
    playId = 1,
    gameId = GameId(13),
    gameName = "Catan",
    date = "2024-03-15",
    quantity = 1,
    length = 60,
    players = List(PlayPlayer("alice", "Alice", Some("10"), win = true))
  )

  private def stubClient(
      playsPage1: Either[Fail, List[PlayData]] = Right(Nil)
  ): BggClient = new BggClient:
    def fetchCollection(username: String, retries: Int): Either[Fail, List[CollectionItem]] = Right(Nil)
    def fetchGeeklist(listId: String): Either[Fail, List[GameId]] = Right(Nil)
    def fetchHotGames(): Either[Fail, List[GameId]] = Right(Nil)
    def fetchGamesByIds(ids: List[GameId]): Either[Fail, List[GameData]] = Right(Nil)
    def searchGames(query: String): Either[Fail, List[SearchHit]] = Right(Nil)
    def fetchPlays(username: String, page: Int): Either[Fail, List[PlayData]] =
      if page == 1 then playsPage1 else Right(Nil)

  "resolvePlays" should:
    "serve from cache when plays are cached" in:
      val playsCache = MemoryPlaysCache()
      playsCache.save("alice", List(testPlay))
      val caches = TestCacheProvider(gameCache, vectorStore, playsCache = playsCache)
      val service = GameService(stubClient(), caches, 50, () => Instant.now())

      val result = service.resolvePlays("alice")

      result shouldBe Right(List(testPlay))

    "fetch from BGG and cache when no cached plays" in:
      val playsCache = MemoryPlaysCache()
      val caches = TestCacheProvider(gameCache, vectorStore, playsCache = playsCache)
      val client = stubClient(playsPage1 = Right(List(testPlay)))
      val service = GameService(client, caches, 50, () => Instant.now())

      val result = service.resolvePlays("bob")

      result shouldBe Right(List(testPlay))
      playsCache.store.get("bob") shouldBe Some(List(testPlay))

    "return error when BGG fetch fails and no cache" in:
      val playsCache = MemoryPlaysCache()
      val caches = TestCacheProvider(gameCache, vectorStore, playsCache = playsCache)
      val client = stubClient(playsPage1 = Left(Fail.BggUserNotFound("ghost")))
      val service = GameService(client, caches, 50, () => Instant.now())

      val result = service.resolvePlays("ghost")

      result shouldBe Left(Fail.BggUserNotFound("ghost"))

    "paginate until empty page" in:
      var pageRequests = List.empty[Int]
      val client = new BggClient:
        def fetchCollection(username: String, retries: Int): Either[Fail, List[CollectionItem]] = Right(Nil)
        def fetchGeeklist(listId: String): Either[Fail, List[GameId]] = Right(Nil)
        def fetchHotGames(): Either[Fail, List[GameId]] = Right(Nil)
        def fetchGamesByIds(ids: List[GameId]): Either[Fail, List[GameData]] = Right(Nil)
        def searchGames(query: String): Either[Fail, List[SearchHit]] = Right(Nil)
        def fetchPlays(username: String, page: Int): Either[Fail, List[PlayData]] =
          pageRequests = pageRequests :+ page
          if page <= 2 then Right(List(testPlay.copy(playId = page)))
          else Right(Nil)

      val playsCache = MemoryPlaysCache()
      val caches = TestCacheProvider(gameCache, vectorStore, playsCache = playsCache)
      val service = GameService(client, caches, 50, () => Instant.now())

      val result = service.resolvePlays("paginated")

      result.isRight shouldBe true
      result.toOption.get should have size 2
      pageRequests shouldBe List(1, 2, 3)

    "stop pagination on error after first page" in:
      var pageRequests = List.empty[Int]
      val client = new BggClient:
        def fetchCollection(username: String, retries: Int): Either[Fail, List[CollectionItem]] = Right(Nil)
        def fetchGeeklist(listId: String): Either[Fail, List[GameId]] = Right(Nil)
        def fetchHotGames(): Either[Fail, List[GameId]] = Right(Nil)
        def fetchGamesByIds(ids: List[GameId]): Either[Fail, List[GameData]] = Right(Nil)
        def searchGames(query: String): Either[Fail, List[SearchHit]] = Right(Nil)
        def fetchPlays(username: String, page: Int): Either[Fail, List[PlayData]] =
          pageRequests = pageRequests :+ page
          if page == 1 then Right(List(testPlay))
          else Left(Fail.BggRateLimited("rate limited"))

      val playsCache = MemoryPlaysCache()
      val caches = TestCacheProvider(gameCache, vectorStore, playsCache = playsCache)
      val service = GameService(client, caches, 50, () => Instant.now())

      val result = service.resolvePlays("ratelimited")

      result shouldBe Right(List(testPlay))

    "defer, without fetching, when nothing is cached and asked to" in:
      val playsCache = MemoryPlaysCache()
      val caches = TestCacheProvider(gameCache, vectorStore, playsCache = playsCache)
      val service = GameService(stubClient(playsPage1 = Right(List(testPlay))), caches, 50, () => Instant.now())

      service.resolvePlays("bob", OnCacheMiss.Defer) shouldBe Left(Fail.NotCached("plays bob"))
      playsCache.store shouldBe empty

  "fetchAndCachePlays" should:
    "fetch and save plays to cache when not cached" in:
      val playsCache = MemoryPlaysCache()
      val caches = TestCacheProvider(gameCache, vectorStore, playsCache = playsCache)
      val client = stubClient(playsPage1 = Right(List(testPlay)))
      val service = GameService(client, caches, 50, () => Instant.now())

      service.fetchAndCachePlays("dave")

      playsCache.store.get("dave") shouldBe Some(List(testPlay))

    "skip fetch when cache is fresh" in:
      var fetchCount = 0
      val client = new BggClient:
        def fetchCollection(username: String, retries: Int): Either[Fail, List[CollectionItem]] = Right(Nil)
        def fetchGeeklist(listId: String): Either[Fail, List[GameId]] = Right(Nil)
        def fetchHotGames(): Either[Fail, List[GameId]] = Right(Nil)
        def fetchGamesByIds(ids: List[GameId]): Either[Fail, List[GameData]] = Right(Nil)
        def searchGames(query: String): Either[Fail, List[SearchHit]] = Right(Nil)
        def fetchPlays(username: String, page: Int): Either[Fail, List[PlayData]] =
          fetchCount += 1
          Right(List(testPlay))

      val playsCache = MemoryPlaysCache(fresh = true)
      playsCache.save("dave", List(testPlay))
      val caches = TestCacheProvider(gameCache, vectorStore, playsCache = playsCache)
      val service = GameService(client, caches, 50, () => Instant.now())

      service.fetchAndCachePlays("dave")

      fetchCount shouldBe 0

    "not crash when fetch fails" in:
      val playsCache = MemoryPlaysCache()
      val caches = TestCacheProvider(gameCache, vectorStore, playsCache = playsCache)
      val client = stubClient(playsPage1 = Left(Fail.BggUserNotFound("ghost")))
      val service = GameService(client, caches, 50, () => Instant.now())

      noException should be thrownBy service.fetchAndCachePlays("ghost")
      playsCache.store.get("ghost") shouldBe None

  "search" should:
    def searchClient(
        hits: List[SearchHit],
        fetch: List[GameId] => Either[Fail, List[GameData]]
    ): BggClient =
      val base = stubClient()
      new BggClient:
        export base.{fetchCollection, fetchGeeklist, fetchHotGames, fetchPlays}
        def searchGames(query: String): Either[Fail, List[SearchHit]] = Right(hits)
        def fetchGamesByIds(ids: List[GameId]): Either[Fail, List[GameData]] = fetch(ids)

    def searchService(client: BggClient, requestCache: MemoryRequestCache = MemoryRequestCache()): GameService =
      val caches = TestCacheProvider(gameCache, vectorStore, requestCache = requestCache)
      GameService(client, caches, 50, () => Instant.now())

    def numberedHits(count: Int): List[SearchHit] =
      (1 to count).toList.map(i => SearchHit(GameId(i), s"Risk $i"))

    "find an exact title that BGG lists after a hundred others" in:
      val hits = (1 to 100).toList.map(i => SearchHit(GameId(i), s"Expansion $i for Risk")) :+
        SearchHit(GameId(181), "Risk")
      val batchSizes = java.util.concurrent.ConcurrentLinkedQueue[Int]()
      val client = searchClient(
        hits,
        ids =>
          batchSizes.add(ids.size): Unit
          Right(ids.map(id => testGame(id.value, hits.find(_.id == id).fold("")(_.name))))
      )

      val games = searchService(client).search("risk").toOption.get

      games.head.name shouldBe "Risk"
      games should have size 20
      batchSizes.toArray.toList shouldBe List(20, 20, 20)

    "ask BGG only for games that aren't cached, and cache those" in:
      gameCache.save(testGame(1, "Risk"), Instant.now())
      var requested = List.empty[GameId]
      val client = searchClient(
        List(SearchHit(GameId(1), "Risk"), SearchHit(GameId(2), "Risk Legacy")),
        ids =>
          requested = ids
          Right(List(testGame(2, "Risk Legacy")))
      )

      searchService(client).search("risk").map(_.map(_.name)) shouldBe Right(List("Risk", "Risk Legacy"))
      requested shouldBe List(GameId(2))
      gameCache.loadBatch(List(GameId(2))).map(_.name) shouldBe List("Risk Legacy")

    "fail when BGG rate-limits the lookup of the best matches" in:
      val limited = Left(Fail.BggRateLimited("slow down"))
      val client = searchClient(numberedHits(40), ids => if ids.contains(GameId(1)) then limited else Right(Nil))

      searchService(client).search("risk") shouldBe limited

    "still return the best matches when the lookup of the others fails" in:
      val client = searchClient(
        numberedHits(40),
        ids => if ids.contains(GameId(1)) then Right(List(testGame(1, "Risk 1"))) else Left(Fail.BggRateLimited("no"))
      )

      searchService(client).search("risk").map(_.map(_.name)) shouldBe Right(List("Risk 1"))

    "not wait for a slow lookup of the other matches" in:
      val client = searchClient(
        numberedHits(40),
        ids =>
          if !ids.contains(GameId(1)) then Thread.sleep(30000)
          Right(ids.map(id => testGame(id.value, s"Risk ${id.value}")))
      )
      val service =
        GameService(client, TestCacheProvider(gameCache, vectorStore), 50, () => Instant.now(), 50.millis)

      val started = System.nanoTime()
      val games = service.search("risk").toOption.get

      games.map(_.id.value).toSet shouldBe (1 to 20).toSet
      (System.nanoTime() - started).nanos should be < 10.seconds

    "remember BGG's matches for a repeat of the query, whatever its casing" in:
      var searches = 0
      val client = searchClient(List(SearchHit(GameId(1), "Risk")), _ => Right(List(testGame(1, "Risk"))))
      val counting = new BggClient:
        export client.{fetchCollection, fetchGeeklist, fetchHotGames, fetchPlays, fetchGamesByIds}
        def searchGames(query: String): Either[Fail, List[SearchHit]] =
          searches += 1
          client.searchGames(query)
      val service = searchService(counting, MemoryRequestCache())

      service.search("Risk").map(_.map(_.name)) shouldBe Right(List("Risk"))
      service.search(" risk ").map(_.map(_.name)) shouldBe Right(List("Risk"))
      searches shouldBe 1

    "ask BGG again after a search that found nothing" in:
      val requestCache = MemoryRequestCache()

      searchService(searchClient(Nil, _ => Right(Nil)), requestCache).search("new game") shouldBe Right(Nil)

      requestCache.store shouldBe empty

    "return nothing when BGG finds nothing" in:
      val client = searchClient(Nil, _ => fail("should not look up any games"))

      searchService(client).search("zzqqxx") shouldBe Right(Nil)

  "resolveHotGames" should:
    "cache result in request cache and serve from cache on second call" in:
      var fetchCount = 0
      val client = new BggClient:
        def fetchCollection(username: String, retries: Int): Either[Fail, List[CollectionItem]] = Right(Nil)
        def fetchGeeklist(listId: String): Either[Fail, List[GameId]] = Right(Nil)
        def fetchHotGames(): Either[Fail, List[GameId]] =
          fetchCount += 1
          Right(List(GameId(1)))
        def fetchGamesByIds(ids: List[GameId]): Either[Fail, List[GameData]] = Right(List(testGame(1, "Catan")))
        def searchGames(query: String): Either[Fail, List[SearchHit]] = Right(Nil)
        def fetchPlays(username: String, page: Int): Either[Fail, List[PlayData]] = Right(Nil)

      val reqCache = MemoryRequestCache()
      val caches = TestCacheProvider(gameCache, vectorStore, requestCache = reqCache)
      val service = GameService(client, caches, 50, () => Instant.now())

      val result1 = service.resolveHotGames()
      val result2 = service.resolveHotGames()

      result1.isRight shouldBe true
      result2.isRight shouldBe true
      fetchCount shouldBe 1

  "resolveCollection" should:
    "return games with their per-user lastmodified dates" in:
      val client = new BggClient:
        def fetchCollection(username: String, retries: Int): Either[Fail, List[CollectionItem]] =
          Right(List(CollectionItem(GameId(1), Some("2022-03-15")), CollectionItem(GameId(2), None)))
        def fetchGeeklist(listId: String): Either[Fail, List[GameId]] = Right(Nil)
        def fetchHotGames(): Either[Fail, List[GameId]] = Right(Nil)
        def fetchGamesByIds(ids: List[GameId]): Either[Fail, List[GameData]] =
          Right(List(testGame(1, "Catan"), testGame(2, "Pandemic")))
        def searchGames(query: String): Either[Fail, List[SearchHit]] = Right(Nil)
        def fetchPlays(username: String, page: Int): Either[Fail, List[PlayData]] = Right(Nil)

      val caches = TestCacheProvider(gameCache, vectorStore, requestCache = MemoryRequestCache())
      val service = GameService(client, caches, 50, () => Instant.now())

      val result = service.resolveCollection("alice").toOption.get
      result.games.map(_.id) should contain allOf (GameId(1), GameId(2))
      result.lastModifiedByGame shouldBe Map(GameId(1) -> "2022-03-15")

    "serve dates from cache on subsequent calls without refetching" in:
      var fetchCount = 0
      val client = new BggClient:
        def fetchCollection(username: String, retries: Int): Either[Fail, List[CollectionItem]] =
          fetchCount += 1
          Right(List(CollectionItem(GameId(1), Some("2022-03-15"))))
        def fetchGeeklist(listId: String): Either[Fail, List[GameId]] = Right(Nil)
        def fetchHotGames(): Either[Fail, List[GameId]] = Right(Nil)
        def fetchGamesByIds(ids: List[GameId]): Either[Fail, List[GameData]] = Right(List(testGame(1, "Catan")))
        def searchGames(query: String): Either[Fail, List[SearchHit]] = Right(Nil)
        def fetchPlays(username: String, page: Int): Either[Fail, List[PlayData]] = Right(Nil)

      val caches = TestCacheProvider(gameCache, vectorStore, requestCache = MemoryRequestCache())
      val service = GameService(client, caches, 50, () => Instant.now())

      service.resolveCollection("bob"): Unit
      val result = service.resolveCollection("bob").toOption.get

      fetchCount shouldBe 1
      result.lastModifiedByGame shouldBe Map(GameId(1) -> "2022-03-15")

    "return empty dates when ids are cached but dates were never stored" in:
      val requestCache = MemoryRequestCache()
      requestCache.save("collection-ids:carol", List(1), 3600L, Instant.now())
      val client = new BggClient:
        def fetchCollection(username: String, retries: Int): Either[Fail, List[CollectionItem]] =
          fail("should not fetch when ids are cached")
        def fetchGeeklist(listId: String): Either[Fail, List[GameId]] = Right(Nil)
        def fetchHotGames(): Either[Fail, List[GameId]] = Right(Nil)
        def fetchGamesByIds(ids: List[GameId]): Either[Fail, List[GameData]] = Right(List(testGame(1, "Catan")))
        def searchGames(query: String): Either[Fail, List[SearchHit]] = Right(Nil)
        def fetchPlays(username: String, page: Int): Either[Fail, List[PlayData]] = Right(Nil)

      val caches = TestCacheProvider(gameCache, vectorStore, requestCache = requestCache)
      val service = GameService(client, caches, 50, () => Instant.now())

      val result = service.resolveCollection("carol").toOption.get
      result.games.map(_.id) shouldBe List(GameId(1))
      result.lastModifiedByGame shouldBe Map.empty

    "treat usernames case-insensitively when reading cached ids" in:
      val requestCache = MemoryRequestCache()
      // Stored under normalized (lowercase) key, as the fetch path would write it.
      requestCache.save("collection-ids:dave", List(1), 3600L, Instant.now())
      val client = new BggClient:
        def fetchCollection(username: String, retries: Int): Either[Fail, List[CollectionItem]] =
          fail("should not fetch — a differently-cased username must hit the same cache key")
        def fetchGeeklist(listId: String): Either[Fail, List[GameId]] = Right(Nil)
        def fetchHotGames(): Either[Fail, List[GameId]] = Right(Nil)
        def fetchGamesByIds(ids: List[GameId]): Either[Fail, List[GameData]] = Right(List(testGame(1, "Catan")))
        def searchGames(query: String): Either[Fail, List[SearchHit]] = Right(Nil)
        def fetchPlays(username: String, page: Int): Either[Fail, List[PlayData]] = Right(Nil)

      val caches = TestCacheProvider(gameCache, vectorStore, requestCache = requestCache)
      val service = GameService(client, caches, 50, () => Instant.now())

      val result = service.resolveCollection("  DaVe ").toOption.get
      result.games.map(_.id) shouldBe List(GameId(1))

  "resolveCollection with OnCacheMiss.Defer" should:
    def cachedCollection(ids: Range, client: BggClient): GameService =
      val requestCache = MemoryRequestCache()
      requestCache.save(CacheKeys.collectionIds("alice"), ids.toList, 60, Instant.now())
      GameService(client, TestCacheProvider(gameCache, vectorStore, requestCache), 50, () => Instant.now())

    "defer a collection that isn't cached" in:
      val caches = TestCacheProvider(gameCache, vectorStore, requestCache = MemoryRequestCache())
      val service = GameService(stubClient(), caches, 50, () => Instant.now())

      service.resolveCollection("alice", OnCacheMiss.Defer) shouldBe Left(Fail.NotCached("collection alice"))

    "fetch a few missing games inline" in:
      val games = List(testGame(1, "Catan"), testGame(2, "Pandemic"))
      val service = cachedCollection(1 to 2, bgg.TestFixtures.stubClient(gamesResult = Right(games)))

      service.resolveCollection("alice", OnCacheMiss.Defer).map(_.games.map(_.id)) shouldBe
        Right(List(GameId(1), GameId(2)))

    "defer when more games are missing than one request should fetch" in:
      val service = cachedCollection(1 to 41, bgg.TestFixtures.stubClient())

      service.resolveCollection("alice", OnCacheMiss.Defer) shouldBe Left(Fail.NotCached("41 games"))

  "cachedCollection" should:
    "have nothing before the collection's ids are cached" in:
      val caches = TestCacheProvider(gameCache, vectorStore, requestCache = MemoryRequestCache())

      GameService(stubClient(), caches, 50, () => Instant.now()).cachedCollection("alice") shouldBe None

    "have the cached games, out of all the collection's" in:
      val requestCache = MemoryRequestCache()
      requestCache.save(CacheKeys.collectionIds("alice"), List(1, 2, 2, 3), 60, Instant.now())
      gameCache.save(testGame(1, "Catan"), Instant.now())
      val service =
        GameService(stubClient(), TestCacheProvider(gameCache, vectorStore, requestCache), 50, () => Instant.now())

      service.cachedCollection("alice").map((result, coverage) => (result.games.map(_.id), coverage)) shouldBe
        Some((List(GameId(1)), Coverage.Partial(1, Some(3))))

  private def byIdClient(games: GameData*)(onFetch: List[GameId] => Unit = _ => ()): BggClient = new BggClient:
    private val byId = games.map(g => g.id -> g).toMap
    def fetchCollection(username: String, retries: Int): Either[Fail, List[CollectionItem]] = Right(Nil)
    def fetchGeeklist(listId: String): Either[Fail, List[GameId]] = Right(Nil)
    def fetchHotGames(): Either[Fail, List[GameId]] = Right(Nil)
    def fetchGamesByIds(ids: List[GameId]): Either[Fail, List[GameData]] =
      onFetch(ids)
      Right(ids.flatMap(byId.get))
    def searchGames(query: String): Either[Fail, List[SearchHit]] = Right(Nil)
    def fetchPlays(username: String, page: Int): Either[Fail, List[PlayData]] = Right(Nil)

  "resolveExpansions" should:
    val base = testGame(10, "Wingspan").copy(expansionIds = Some(List(GameId(21), GameId(20))))
    val europe = testGame(20, "Wingspan: European").copy(expansion = true, expands = List(GameId(10)))
    val oceania = testGame(21, "Wingspan: Oceania").copy(expansion = true, expands = List(GameId(10)))

    "return every expansion a cached base game lists, sorted by name" in:
      gameCache.save(base, Instant.now())
      val service =
        GameService(byIdClient(europe, oceania)(), TestCacheProvider(gameCache, vectorStore), 50, () => Instant.now())

      service.resolveExpansions(GameId(10)).map(_.map(_.name)) shouldBe
        Right(List("Wingspan: European", "Wingspan: Oceania"))

    "refetch a base game cached before its expansion list was recorded" in:
      gameCache.save(base.copy(expansionIds = None), Instant.now())
      val fetched = mutable.ListBuffer.empty[List[GameId]]
      val client = byIdClient(base, europe, oceania)(ids => fetched += ids)
      val service = GameService(client, TestCacheProvider(gameCache, vectorStore), 50, () => Instant.now())

      service.resolveExpansions(GameId(10)).map(_.map(_.id)) shouldBe Right(List(GameId(20), GameId(21)))
      fetched.head shouldBe List(GameId(10))
      gameCache.loadBatch(List(GameId(10))).head.expansionIds shouldBe base.expansionIds

    "return nothing for a game with no expansions" in:
      gameCache.save(testGame(1, "Solo").copy(expansionIds = Some(Nil)), Instant.now())
      val service = GameService(byIdClient()(), TestCacheProvider(gameCache, vectorStore), 50, () => Instant.now())

      service.resolveExpansions(GameId(1)) shouldBe Right(Nil)

    "fail with NotFound for an unknown game" in:
      val service = GameService(byIdClient()(), TestCacheProvider(gameCache, vectorStore), 50, () => Instant.now())

      service.resolveExpansions(GameId(404)) shouldBe a[Left[?, ?]]
      service.resolveExpansions(GameId(404)).left.toOption.get shouldBe a[Fail.NotFound]

  "resolveGameWithDetails" should:
    val detailed = testGame(1, "Catan").copy(description = Some("Trade wood"), publishers = Some(List("KOSMOS")))

    def serviceCounting(fetched: mutable.ListBuffer[List[GameId]]): GameService =
      GameService(
        byIdClient(detailed)(ids => fetched += ids),
        TestCacheProvider(gameCache, vectorStore),
        50,
        () => Instant.now()
      )

    "refetch a game cached without details, once" in:
      gameCache.save(testGame(1, "Catan"), Instant.now())
      val fetched = mutable.ListBuffer.empty[List[GameId]]
      val service = serviceCounting(fetched)

      service.resolveGameWithDetails(GameId(1)) shouldBe Right(detailed)
      service.resolveGameWithDetails(GameId(1)) shouldBe Right(detailed)
      fetched.toList shouldBe List(List(GameId(1)))

    "not be needed for a caller that did not ask for details" in:
      gameCache.save(testGame(1, "Catan"), Instant.now())
      val fetched = mutable.ListBuffer.empty[List[GameId]]

      serviceCounting(fetched).resolveGame(GameId(1)) shouldBe Right(testGame(1, "Catan"))
      fetched shouldBe empty

  "resolveGameIds (vectorize paths)" should:
    "vectorize a mature game with enough ratings" in:
      val matureGame = testGame(1, "Old Classic").copy(yearPublished = Some(2010), usersRated = Some(1000))
      val client = new BggClient:
        def fetchCollection(username: String, retries: Int): Either[Fail, List[CollectionItem]] = Right(Nil)
        def fetchGeeklist(listId: String): Either[Fail, List[GameId]] = Right(Nil)
        def fetchHotGames(): Either[Fail, List[GameId]] = Right(Nil)
        def fetchGamesByIds(ids: List[GameId]): Either[Fail, List[GameData]] = Right(List(matureGame))
        def searchGames(query: String): Either[Fail, List[SearchHit]] = Right(Nil)
        def fetchPlays(username: String, page: Int): Either[Fail, List[PlayData]] = Right(Nil)

      val caches = TestCacheProvider(gameCache, vectorStore)
      val service = GameService(client, caches, 50, () => Instant.now())

      service.resolveGameIds(List(GameId(1)))

      vectorStore.load(GameId(1)) should be(defined)

    "not vectorize a mature game with too few ratings" in:
      val lowRated = testGame(2, "Obscure").copy(yearPublished = Some(2010), usersRated = Some(5))
      val client = new BggClient:
        def fetchCollection(username: String, retries: Int): Either[Fail, List[CollectionItem]] = Right(Nil)
        def fetchGeeklist(listId: String): Either[Fail, List[GameId]] = Right(Nil)
        def fetchHotGames(): Either[Fail, List[GameId]] = Right(Nil)
        def fetchGamesByIds(ids: List[GameId]): Either[Fail, List[GameData]] = Right(List(lowRated))
        def searchGames(query: String): Either[Fail, List[SearchHit]] = Right(Nil)
        def fetchPlays(username: String, page: Int): Either[Fail, List[PlayData]] = Right(Nil)

      val caches = TestCacheProvider(gameCache, vectorStore)
      val service = GameService(client, caches, 50, () => Instant.now())

      service.resolveGameIds(List(GameId(2)))

      vectorStore.load(GameId(2)) shouldBe None

    "vectorize a new game with minimum ratings" in:
      val currentYear = java.time.Year.now(java.time.ZoneOffset.UTC).getValue
      val newGame = testGame(3, "Brand New").copy(yearPublished = Some(currentYear), usersRated = Some(15))
      val client = new BggClient:
        def fetchCollection(username: String, retries: Int): Either[Fail, List[CollectionItem]] = Right(Nil)
        def fetchGeeklist(listId: String): Either[Fail, List[GameId]] = Right(Nil)
        def fetchHotGames(): Either[Fail, List[GameId]] = Right(Nil)
        def fetchGamesByIds(ids: List[GameId]): Either[Fail, List[GameData]] = Right(List(newGame))
        def searchGames(query: String): Either[Fail, List[SearchHit]] = Right(Nil)
        def fetchPlays(username: String, page: Int): Either[Fail, List[PlayData]] = Right(Nil)

      val caches = TestCacheProvider(gameCache, vectorStore)
      val service = GameService(client, caches, 50, () => Instant.now())

      service.resolveGameIds(List(GameId(3)))

      vectorStore.load(GameId(3)) should be(defined)

    "not vectorize a new game with too few ratings" in:
      val currentYear = java.time.Year.now(java.time.ZoneOffset.UTC).getValue
      val tooNew = testGame(4, "Too New").copy(yearPublished = Some(currentYear), usersRated = Some(3))
      val client = new BggClient:
        def fetchCollection(username: String, retries: Int): Either[Fail, List[CollectionItem]] = Right(Nil)
        def fetchGeeklist(listId: String): Either[Fail, List[GameId]] = Right(Nil)
        def fetchHotGames(): Either[Fail, List[GameId]] = Right(Nil)
        def fetchGamesByIds(ids: List[GameId]): Either[Fail, List[GameData]] = Right(List(tooNew))
        def searchGames(query: String): Either[Fail, List[SearchHit]] = Right(Nil)
        def fetchPlays(username: String, page: Int): Either[Fail, List[PlayData]] = Right(Nil)

      val caches = TestCacheProvider(gameCache, vectorStore)
      val service = GameService(client, caches, 50, () => Instant.now())

      service.resolveGameIds(List(GameId(4)))

      vectorStore.load(GameId(4)) shouldBe None

    "not vectorize an expansion even with plenty of ratings" in:
      val expansion =
        testGame(5, "Big Box Expansion").copy(yearPublished = Some(2010), usersRated = Some(1000), expansion = true)
      val client = new BggClient:
        def fetchCollection(username: String, retries: Int): Either[Fail, List[CollectionItem]] = Right(Nil)
        def fetchGeeklist(listId: String): Either[Fail, List[GameId]] = Right(Nil)
        def fetchHotGames(): Either[Fail, List[GameId]] = Right(Nil)
        def fetchGamesByIds(ids: List[GameId]): Either[Fail, List[GameData]] = Right(List(expansion))
        def searchGames(query: String): Either[Fail, List[SearchHit]] = Right(Nil)
        def fetchPlays(username: String, page: Int): Either[Fail, List[PlayData]] = Right(Nil)

      val caches = TestCacheProvider(gameCache, vectorStore)
      val service = GameService(client, caches, 50, () => Instant.now())

      service.resolveGameIds(List(GameId(5)))

      vectorStore.load(GameId(5)) shouldBe None
