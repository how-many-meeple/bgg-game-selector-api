package bgg.routes

import bgg.TestFixtures.{stubClient, testCard, testConfig, testGame}
import bgg.bggapi.{BggClient, GameService, OnCacheMiss}
import bgg.cache.{CacheKeys, MemoryGameCache, MemoryPlaysCache, MemoryRequestCache, TestCacheProvider}
import bgg.domain.*
import bgg.guides.{GuideLink, GuideRecord, GuideStatus, MemoryGuideStore, PlayCardState}
import bgg.prefetch.{PrefetchStatus, SqlitePrefetchStatusStore}
import bgg.store.{SqliteVectorStore, StoredVector}
import bgg.vector.VectorMath
import io.circe.Json
import io.circe.parser.{parse => parseJson}
import org.scalatest.BeforeAndAfterEach
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec
import sttp.client4.*
import sttp.client4.testing.BackendStub
import sttp.model.StatusCode
import sttp.monad.IdentityMonad
import sttp.shared.Identity
import sttp.tapir.server.stub4.TapirStubInterpreter

import java.util.Base64

import java.nio.file.{Files, Paths}
import java.time.Instant
import scala.collection.mutable

class ApiEndpointsSpec extends AnyWordSpec with Matchers with BeforeAndAfterEach:

  private val prefetchDb = "test_endpoints_prefetch.sqlite"
  private val vectorDb = "test_endpoints_vectors.sqlite"
  private var prefetchStore: SqlitePrefetchStatusStore = _
  private var vectorStore: SqliteVectorStore = _
  private var gameCache: MemoryGameCache = _
  private var guideStore: MemoryGuideStore = _

  override def beforeEach(): Unit =
    Files.deleteIfExists(Paths.get(prefetchDb)): Unit
    Files.deleteIfExists(Paths.get(vectorDb)): Unit
    prefetchStore = SqlitePrefetchStatusStore(prefetchDb)
    vectorStore = SqliteVectorStore(vectorDb)
    gameCache = MemoryGameCache()
    guideStore = MemoryGuideStore()

  override def afterEach(): Unit =
    prefetchStore.close()
    vectorStore.close()
    Files.deleteIfExists(Paths.get(prefetchDb)): Unit
    Files.deleteIfExists(Paths.get(vectorDb)): Unit

  private def makeEndpoints(bggClient: BggClient): ApiEndpoints =
    val gameService = GameService(bggClient, TestCacheProvider(gameCache, vectorStore), 50, () => Instant.now())
    ApiEndpoints(gameService, gameCache, vectorStore, prefetchStore, NoOpPrefetchTrigger(), testConfig, guideStore)

  private def makeBackend(endpoints: ApiEndpoints): Backend[Identity] =
    TapirStubInterpreter(BackendStub(IdentityMonad))
      .whenServerEndpointsRunLogic(endpoints.all)
      .backend()

  // Stands in for the Step Functions pipeline: records what it was asked to prefetch.
  private class BackgroundTrigger extends PrefetchTrigger:
    val triggered: mutable.ListBuffer[(SourceType, String)] = mutable.ListBuffer.empty
    def trigger(sourceType: SourceType, sourceId: String): Unit = triggered += ((sourceType, sourceId))
    val onCacheMiss: OnCacheMiss = OnCacheMiss.Defer

  private def backgroundBackend(
      bggClient: BggClient,
      trigger: PrefetchTrigger,
      requestCache: MemoryRequestCache = MemoryRequestCache(),
      playsCache: MemoryPlaysCache = MemoryPlaysCache()
  ): Backend[Identity] =
    val caches = TestCacheProvider(gameCache, vectorStore, requestCache, playsCache)
    val gameService = GameService(bggClient, caches, 50, () => Instant.now())
    makeBackend(ApiEndpoints(gameService, gameCache, vectorStore, prefetchStore, trigger, testConfig, guideStore))

  private def get(backend: Backend[Identity], path: String*): Identity[Response[String]] =
    basicRequest
      .get(uri"http://test/$path")
      .header("Bgg-Plays-Meta", "true") // ignored by all but /plays
      .header("Bgg-Accept-Partial", "true") // ignored by all but collections and geeklists
      .response(asStringAlways)
      .send(backend)

  private def partlyCachedCollection(
      cachedIds: Range,
      cachedGames: Range,
      trigger: PrefetchTrigger = BackgroundTrigger()
  ): Backend[Identity] =
    val requestCache = MemoryRequestCache()
    requestCache.save(CacheKeys.collectionIds("testuser"), cachedIds.toList, 60, Instant.now())
    cachedGames.foreach(id => gameCache.save(testGame(id, s"Game $id"), Instant.now()))
    backgroundBackend(stubClient(), trigger, requestCache)

  private val play = PlayData(1, GameId(1), "Catan", "2026-03-01", 1, 60, Nil)

  "GET /game/:id/guides" should:
    def record(rulebook: GuideStatus, video: GuideStatus): GuideRecord =
      GuideRecord(
        GameId(1),
        "Catan",
        Some(GuideLink("https://example.com/rules.pdf", rulebook, Some("publisher"), Some("2020"))),
        Some(GuideLink("https://www.youtube.com/watch?v=aaaaaaaaaaa", video)),
        Instant.EPOCH,
        Instant.EPOCH
      )

    "give the published links, to be cached for an hour" in:
      guideStore.save(record(GuideStatus.Live, GuideStatus.Pinned))
      val response = get(makeBackend(makeEndpoints(stubClient())), "game", "1", "guides")
      response.header("Cache-Control") shouldBe Some("public, max-age=3600")
      parseJson(response.body) shouldBe parseJson(
        """{"rulebook": {"url": "https://example.com/rules.pdf", "source": "publisher", "detail": "2020"},
          | "how_to_play": {"url": "https://www.youtube.com/watch?v=aaaaaaaaaaa", "source": null, "detail": null},
          | "play_card": null}""".stripMargin
      )

    "hide links that wait for review or were rejected" in:
      guideStore.save(record(GuideStatus.Review, GuideStatus.Rejected))
      val response = get(makeBackend(makeEndpoints(stubClient())), "game", "1", "guides")
      parseJson(response.body) shouldBe parseJson("""{"rulebook": null, "how_to_play": null, "play_card": null}""")

    "answer with nulls for a game never searched" in:
      val response = get(makeBackend(makeEndpoints(stubClient())), "game", "2", "guides")
      response.code shouldBe StatusCode.Ok
      parseJson(response.body) shouldBe parseJson("""{"rulebook": null, "how_to_play": null, "play_card": null}""")

    "give a published card made from the published rulebook, or pinned" in:
      def cardShown(rulebook: GuideStatus, cardStatus: GuideStatus, madeFrom: String): Boolean =
        val made = PlayCardState.Made(madeFrom, Instant.EPOCH, testCard, cardStatus, 0)
        guideStore.save(record(rulebook, GuideStatus.Live).copy(playCard = Some(made)))
        val body = parseJson(get(makeBackend(makeEndpoints(stubClient())), "game", "1", "guides").body).toOption.get
        !body.hcursor.downField("play_card").focus.exists(_.isNull)
      val rules = "https://example.com/rules.pdf"
      cardShown(GuideStatus.Live, GuideStatus.Live, rules) shouldBe true
      cardShown(GuideStatus.Live, GuideStatus.Review, rules) shouldBe false
      cardShown(GuideStatus.Live, GuideStatus.Live, "https://example.com/old.pdf") shouldBe false
      cardShown(GuideStatus.Live, GuideStatus.Pinned, "https://example.com/old.pdf") shouldBe true
      cardShown(GuideStatus.Review, GuideStatus.Pinned, rules) shouldBe false

    "write the card in snake case" in:
      val made = PlayCardState.Made("https://example.com/rules.pdf", Instant.EPOCH, testCard, GuideStatus.Live, 0)
      guideStore.save(record(GuideStatus.Live, GuideStatus.Live).copy(playCard = Some(made)))
      val body = parseJson(get(makeBackend(makeEndpoints(stubClient())), "game", "1", "guides").body).toOption.get
      body.hcursor.downField("play_card").downField("game_end").get[Int]("page") shouldBe Right(12)

  "With a background prefetch pipeline" should:
    "queue an uncached collection and answer 202 without loading it" in:
      val trigger = BackgroundTrigger()
      val client =
        stubClient(collectionResult = Right(List(GameId(1))), gamesResult = Right(List(testGame(1, "Catan"))))
      val backend = backgroundBackend(client, trigger)

      get(backend, "collection", "testuser").code shouldBe StatusCode.Accepted
      trigger.triggered.toList shouldBe List((SourceType.Collection, "testuser"))
      prefetchStore.get(SourceType.Collection, "testuser").map(_.status) shouldBe Some(PrefetchStatus.Pending)

    "not queue a collection again while it loads" in:
      val trigger = BackgroundTrigger()
      val backend = backgroundBackend(stubClient(), trigger)

      get(backend, "collection", "testuser").code shouldBe StatusCode.Accepted
      get(backend, "collection", "testuser").code shouldBe StatusCode.Accepted
      trigger.triggered should have size 1

    "serve a cached collection" in:
      val requestCache = MemoryRequestCache()
      requestCache.save(CacheKeys.collectionIds("testuser"), List(1), 60, Instant.now())
      gameCache.save(testGame(1, "Catan"), Instant.now())
      val trigger = BackgroundTrigger()
      val backend = backgroundBackend(stubClient(), trigger, requestCache)

      val response = get(backend, "collection", "testuser")
      response.code shouldBe StatusCode.Ok
      response.header("Bgg-Complete") shouldBe None
      trigger.triggered shouldBe empty

    "fetch the games still missing inline after a completed prefetch" in:
      val requestCache = MemoryRequestCache()
      requestCache.save(CacheKeys.collectionIds("testuser"), (1 to 41).toList, 60, Instant.now())
      prefetchStore.set(SourceType.Collection, "testuser", PrefetchStatus.Completed)
      val games = (1 to 41).toList.map(id => testGame(id, s"Game $id"))
      val trigger = BackgroundTrigger()
      val backend = backgroundBackend(stubClient(gamesResult = Right(games)), trigger, requestCache)

      val response = get(backend, "collection", "testuser")
      response.code shouldBe StatusCode.Ok
      parseJson(response.body).toOption.flatMap(_.asArray).map(_.size) shouldBe Some(41)

    "queue an uncached geeklist and answer 202 without loading it" in:
      val trigger = BackgroundTrigger()
      val backend = backgroundBackend(stubClient(geeklistResult = Right(List(GameId(1)))), trigger)

      get(backend, "geeklist", "99999").code shouldBe StatusCode.Accepted
      trigger.triggered.toList shouldBe List((SourceType.GeeKList, "99999"))

    "queue uncached plays and answer 202 without loading them" in:
      val trigger = BackgroundTrigger()
      val backend = backgroundBackend(stubClient(playsResult = Right(List(play))), trigger)

      get(backend, "plays", "testuser").code shouldBe StatusCode.Accepted
      trigger.triggered.toList shouldBe List((SourceType.Plays, "testuser"))

    "serve the plays cached so far while their prefetch runs" in:
      val playsCache = MemoryPlaysCache()
      playsCache.save("testuser", List(play))
      prefetchStore.set(SourceType.Plays, "testuser", PrefetchStatus.Processing)
      val backend = backgroundBackend(stubClient(), BackgroundTrigger(), playsCache = playsCache)

      val response = get(backend, "plays", "testuser")
      response.code shouldBe StatusCode.Ok
      parseJson(response.body).toOption.flatMap(_.hcursor.downField("meta").get[Boolean]("complete").toOption) shouldBe
        Some(false)
      response.header("Bgg-Complete") shouldBe Some("false")
      response.header("Retry-After") shouldBe Some("30")
      response.header("Bgg-Progress") shouldBe None // how many pages remain isn't known

    "serve fetched plays as a bare list, unflagged, when meta isn't asked for" in:
      val playsCache = MemoryPlaysCache()
      playsCache.save("testuser", List(play))
      prefetchStore.set(SourceType.Plays, "testuser", PrefetchStatus.Completed)
      val backend = backgroundBackend(stubClient(), BackgroundTrigger(), playsCache = playsCache)

      val response = basicRequest.get(uri"http://test/plays/testuser").response(asStringAlways).send(backend)
      response.code shouldBe StatusCode.Ok
      parseJson(response.body).toOption.flatMap(_.asArray).map(_.size) shouldBe Some(1)
      response.header("Bgg-Complete") shouldBe None

    "serve the games cached so far while a collection prefetch runs" in:
      val backend = partlyCachedCollection(cachedIds = 1 to 3, cachedGames = 1 to 2)
      prefetchStore.set(SourceType.Collection, "testuser", PrefetchStatus.Processing)

      val response = get(backend, "collection", "testuser")
      response.code shouldBe StatusCode.Ok
      parseJson(response.body).toOption.flatMap(_.asArray).map(_.size) shouldBe Some(2)
      response.header("Bgg-Complete") shouldBe Some("false")
      response.header("Bgg-Progress") shouldBe Some("2/3")
      response.header("Retry-After") shouldBe Some("30")

    "serve the games cached so far when too many are missing to fetch inline" in:
      val trigger = BackgroundTrigger()
      val backend = partlyCachedCollection(cachedIds = 1 to 43, cachedGames = 1 to 2, trigger)

      val response = get(backend, "collection", "testuser")
      response.code shouldBe StatusCode.Ok
      response.header("Bgg-Progress") shouldBe Some("2/43")
      trigger.triggered.toList shouldBe List((SourceType.Collection, "testuser"))

    "keep a client that doesn't accept partial results waiting" in:
      val backend = partlyCachedCollection(cachedIds = 1 to 3, cachedGames = 1 to 2)
      prefetchStore.set(SourceType.Collection, "testuser", PrefetchStatus.Processing)

      basicRequest
        .get(uri"http://test/collection/testuser")
        .response(asStringAlways)
        .send(backend)
        .code shouldBe StatusCode.Accepted

    "keep collection analytics waiting until the whole collection is cached" in:
      val backend = partlyCachedCollection(cachedIds = 1 to 3, cachedGames = 1 to 2)
      prefetchStore.set(SourceType.Collection, "testuser", PrefetchStatus.Processing)

      get(backend, "collection", "testuser", "analytics").code shouldBe StatusCode.Accepted

    "serve the games cached so far while a geeklist prefetch runs" in:
      val requestCache = MemoryRequestCache()
      requestCache.save(CacheKeys.geeklistIds("99999"), List(1, 2), 60, Instant.now())
      gameCache.save(testGame(1, "Catan"), Instant.now())
      prefetchStore.set(SourceType.GeeKList, "99999", PrefetchStatus.Processing)
      val backend = backgroundBackend(stubClient(), BackgroundTrigger(), requestCache)

      val response = get(backend, "geeklist", "99999")
      response.code shouldBe StatusCode.Ok
      response.header("Bgg-Progress") shouldBe Some("1/2")

  "GET /health" should:
    "return 200 with status ok" in:
      val endpoints = makeEndpoints(stubClient())
      val backend = makeBackend(endpoints)
      val response = basicRequest
        .get(uri"http://test/health")
        .response(asStringAlways)
        .send(backend)

      response.code shouldBe StatusCode.Ok
      val json = parseJson(response.body).getOrElse(Json.Null)
      json.hcursor.get[String]("status").toOption shouldBe Some("ok")

  "GET /collection/:username" should:
    "return 200 with games on success" in:
      val games = List(testGame(1, "Catan"), testGame(2, "Pandemic"))
      val client = stubClient(
        collectionResult = Right(List(GameId(1), GameId(2))),
        gamesResult = Right(games)
      )
      val endpoints = makeEndpoints(client)
      val backend = makeBackend(endpoints)
      val response = basicRequest
        .get(uri"http://test/collection/testuser")
        .response(asStringAlways)
        .send(backend)

      response.code shouldBe StatusCode.Ok
      val json = parseJson(response.body).getOrElse(Json.Null)
      json.asArray.map(_.size) shouldBe Some(2)

    "include lastmodified date per game by default" in:
      val client = stubClient(
        collectionItems =
          Some(Right(List(CollectionItem(GameId(1), Some("2022-03-15")), CollectionItem(GameId(2), None)))),
        gamesResult = Right(List(testGame(1, "Catan"), testGame(2, "Pandemic")))
      )
      val endpoints = makeEndpoints(client)
      val backend = makeBackend(endpoints)
      val response = basicRequest
        .get(uri"http://test/collection/testuser")
        .response(asStringAlways)
        .send(backend)

      response.code shouldBe StatusCode.Ok
      val games = parseJson(response.body).getOrElse(Json.Null).asArray.get
      val byId = games.map(g => g.hcursor.get[Int]("id").toOption.get -> g).toMap
      byId(1).hcursor.get[String]("lastmodified").toOption shouldBe Some("2022-03-15")
      byId(2).hcursor.get[Json]("lastmodified").toOption shouldBe Some(Json.Null)

    "omit lastmodified when a field whitelist excludes it" in:
      val client = stubClient(
        collectionItems = Some(Right(List(CollectionItem(GameId(1), Some("2022-03-15"))))),
        gamesResult = Right(List(testGame(1, "Catan")))
      )
      val endpoints = makeEndpoints(client)
      val backend = makeBackend(endpoints)
      val response = basicRequest
        .get(uri"http://test/collection/testuser")
        .header("Bgg-Field-Whitelist", "id,name")
        .response(asStringAlways)
        .send(backend)

      response.code shouldBe StatusCode.Ok
      val json = parseJson(response.body).getOrElse(Json.Null).asArray.get.head
      json.hcursor.keys.map(_.toList) shouldBe Some(List("id", "name"))

    "include lastmodified when the whitelist requests it" in:
      val client = stubClient(
        collectionItems = Some(Right(List(CollectionItem(GameId(1), Some("2022-03-15"))))),
        gamesResult = Right(List(testGame(1, "Catan")))
      )
      val endpoints = makeEndpoints(client)
      val backend = makeBackend(endpoints)
      val response = basicRequest
        .get(uri"http://test/collection/testuser")
        .header("Bgg-Field-Whitelist", "id,lastmodified")
        .response(asStringAlways)
        .send(backend)

      response.code shouldBe StatusCode.Ok
      val json = parseJson(response.body).getOrElse(Json.Null).asArray.get.head
      json.hcursor.get[String]("lastmodified").toOption shouldBe Some("2022-03-15")

    "count each game's owned expansions, including expansions filtered out of the list" in:
      val wingspan = testGame(1, "Wingspan")
      val catan = testGame(2, "Catan")
      def expansion(id: Int, expands: Int*) =
        testGame(id, s"Expansion $id").copy(expansion = true, expands = expands.map(GameId(_)).toList)
      val client = stubClient(
        collectionItems = Some(Right(List(1, 2, 10, 11, 12).map(id => CollectionItem(GameId(id), None)))),
        gamesResult = Right(List(wingspan, catan, expansion(10, 1), expansion(11, 1), expansion(12, 99)))
      )
      val endpoints = makeEndpoints(client)
      val backend = makeBackend(endpoints)
      val response = basicRequest
        .get(uri"http://test/collection/testuser")
        .header("Bgg-Field-Whitelist", "id,owned_expansions")
        .response(asStringAlways)
        .send(backend)

      response.code shouldBe StatusCode.Ok
      val games = parseJson(response.body).getOrElse(Json.Null).asArray.get
      val counts =
        games.map(g => g.hcursor.get[Int]("id").toOption.get -> g.hcursor.get[Int]("owned_expansions").toOption).toMap
      counts shouldBe Map(1 -> Some(2), 2 -> Some(0))

    "return 404 when user not found" in:
      val client = stubClient(collectionResult = Left(Fail.BggUserNotFound("ghost")))
      val endpoints = makeEndpoints(client)
      val backend = makeBackend(endpoints)
      val response = basicRequest
        .get(uri"http://test/collection/ghost")
        .response(asStringAlways)
        .send(backend)

      response.code shouldBe StatusCode.NotFound
      val json = parseJson(response.body).getOrElse(Json.Null)
      json.hcursor.get[String]("error").toOption.get should include("ghost")

    "return 503 when BGG rate limits" in:
      val client = stubClient(collectionResult = Left(Fail.BggRateLimited("Too many requests")))
      val endpoints = makeEndpoints(client)
      val backend = makeBackend(endpoints)
      val response = basicRequest
        .get(uri"http://test/collection/testuser")
        .response(asStringAlways)
        .send(backend)

      response.code shouldBe StatusCode.ServiceUnavailable

    "return 202 when prefetch is pending" in:
      prefetchStore.set(SourceType.Collection, "testuser", PrefetchStatus.Pending)
      val endpoints = makeEndpoints(stubClient())
      val backend = makeBackend(endpoints)
      val response = basicRequest
        .get(uri"http://test/collection/testuser")
        .response(asStringAlways)
        .send(backend)

      response.code shouldBe StatusCode.Accepted

    "return 202 when prefetch is processing" in:
      prefetchStore.set(SourceType.Collection, "testuser", PrefetchStatus.Processing)
      val endpoints = makeEndpoints(stubClient())
      val backend = makeBackend(endpoints)
      val response = basicRequest
        .get(uri"http://test/collection/testuser")
        .response(asStringAlways)
        .send(backend)

      response.code shouldBe StatusCode.Accepted

    "return 404 when prefetch result is not_found" in:
      prefetchStore.set(
        SourceType.Collection,
        "missinguser",
        PrefetchStatus.NotFound,
        "No user found called 'missinguser'"
      )
      val endpoints = makeEndpoints(stubClient())
      val backend = makeBackend(endpoints)
      val response = basicRequest
        .get(uri"http://test/collection/missinguser")
        .response(asStringAlways)
        .send(backend)

      response.code shouldBe StatusCode.NotFound
      val json = parseJson(response.body).getOrElse(Json.Null)
      json.hcursor.get[String]("error").toOption.get should include("missinguser")

    "return 503 when prefetch failed" in:
      prefetchStore.set(SourceType.Collection, "testuser", PrefetchStatus.Failed, "BGG timed out")
      val endpoints = makeEndpoints(stubClient())
      val backend = makeBackend(endpoints)
      val response = basicRequest
        .get(uri"http://test/collection/testuser")
        .response(asStringAlways)
        .send(backend)

      response.code shouldBe StatusCode.ServiceUnavailable
      val json = parseJson(response.body).getOrElse(Json.Null)
      json.hcursor.get[String]("error").toOption.get should include("BGG timed out")

    "proceed normally when prefetch is completed" in:
      prefetchStore.set(SourceType.Collection, "testuser", PrefetchStatus.Completed)
      val client = stubClient(
        collectionResult = Right(List(GameId(1))),
        gamesResult = Right(List(testGame(1, "Catan")))
      )
      val endpoints = makeEndpoints(client)
      val backend = makeBackend(endpoints)
      val response = basicRequest
        .get(uri"http://test/collection/testuser")
        .response(asStringAlways)
        .send(backend)

      response.code shouldBe StatusCode.Ok

  "GET /collection/:username/analytics" should:
    "return 200 with an analytics summary" in:
      val client = stubClient(
        collectionResult = Right(List(GameId(1), GameId(2))),
        gamesResult = Right(List(testGame(1, "Catan"), testGame(2, "Pandemic")))
      )
      val endpoints = makeEndpoints(client)
      val backend = makeBackend(endpoints)
      val response = basicRequest
        .get(uri"http://test/collection/testuser/analytics")
        .response(asStringAlways)
        .send(backend)

      response.code shouldBe StatusCode.Ok
      val json = parseJson(response.body).getOrElse(Json.Null)
      json.hcursor.downField("summary").get[Int]("total_games").toOption shouldBe Some(2)

    "block with 202 when a prefetch is in progress" in:
      prefetchStore.set(SourceType.Collection, "testuser", PrefetchStatus.Processing)
      val endpoints = makeEndpoints(stubClient())
      val backend = makeBackend(endpoints)
      val response = basicRequest
        .get(uri"http://test/collection/testuser/analytics")
        .response(asStringAlways)
        .send(backend)

      response.code shouldBe StatusCode.Accepted

    "return 404 when the user is not found" in:
      val client = stubClient(collectionResult = Left(Fail.BggUserNotFound("ghost")))
      val endpoints = makeEndpoints(client)
      val backend = makeBackend(endpoints)
      val response = basicRequest
        .get(uri"http://test/collection/ghost/analytics")
        .response(asStringAlways)
        .send(backend)

      response.code shouldBe StatusCode.NotFound

  "GET /hot" should:
    "return 200 with hot games" in:
      val games = List(testGame(1, "Catan"), testGame(2, "Pandemic"))
      val client = stubClient(
        hotResult = Right(List(GameId(1), GameId(2))),
        gamesResult = Right(games)
      )
      val endpoints = makeEndpoints(client)
      val backend = makeBackend(endpoints)
      val response = basicRequest
        .get(uri"http://test/hot")
        .response(asStringAlways)
        .send(backend)

      response.code shouldBe StatusCode.Ok
      val json = parseJson(response.body).getOrElse(Json.Null)
      json.asArray.map(_.size) shouldBe Some(2)

    "apply filter headers to hot games" in:
      val games = List(
        testGame(1, "Catan").copy(minPlayers = Some(3), maxPlayers = Some(4)),
        testGame(2, "Pandemic").copy(minPlayers = Some(2), maxPlayers = Some(4))
      )
      val client = stubClient(
        hotResult = Right(List(GameId(1), GameId(2))),
        gamesResult = Right(games)
      )
      val endpoints = makeEndpoints(client)
      val backend = makeBackend(endpoints)
      val response = basicRequest
        .get(uri"http://test/hot")
        .header("Bgg-Filter-Player-Count", "2")
        .response(asStringAlways)
        .send(backend)

      response.code shouldBe StatusCode.Ok
      val json = parseJson(response.body).getOrElse(Json.Null)
      json.asArray.map(_.size) shouldBe Some(1)

    "return empty list when BGG returns no hot games" in:
      val client = stubClient(hotResult = Right(Nil))
      val endpoints = makeEndpoints(client)
      val backend = makeBackend(endpoints)
      val response = basicRequest
        .get(uri"http://test/hot")
        .response(asStringAlways)
        .send(backend)

      response.code shouldBe StatusCode.Ok
      val json = parseJson(response.body).getOrElse(Json.Null)
      json.asArray.map(_.size) shouldBe Some(0)

    "return 503 when BGG rate limits" in:
      val client = stubClient(hotResult = Left(Fail.BggRateLimited("Too many requests")))
      val endpoints = makeEndpoints(client)
      val backend = makeBackend(endpoints)
      val response = basicRequest
        .get(uri"http://test/hot")
        .response(asStringAlways)
        .send(backend)

      response.code shouldBe StatusCode.ServiceUnavailable

  "GET /game/:id" should:
    "return 200 with game data from cache" in:
      val game = testGame(42, "Catan")
      gameCache.save(game, Instant.now())
      val endpoints = makeEndpoints(stubClient())
      val backend = makeBackend(endpoints)
      val response = basicRequest
        .get(uri"http://test/game/42")
        .response(asStringAlways)
        .send(backend)

      response.code shouldBe StatusCode.Ok
      val json = parseJson(response.body).getOrElse(Json.Null)
      json.hcursor.get[String]("name").toOption shouldBe Some("Catan")

    "return 200 fetching from BGG when not in cache" in:
      val game = testGame(7, "Pandemic")
      val client = stubClient(gamesResult = Right(List(game)))
      val endpoints = makeEndpoints(client)
      val backend = makeBackend(endpoints)
      val response = basicRequest
        .get(uri"http://test/game/7")
        .response(asStringAlways)
        .send(backend)

      response.code shouldBe StatusCode.Ok
      val json = parseJson(response.body).getOrElse(Json.Null)
      json.hcursor.get[String]("name").toOption shouldBe Some("Pandemic")

    "return 404 when game not found anywhere" in:
      val client = stubClient(gamesResult = Right(Nil))
      val endpoints = makeEndpoints(client)
      val backend = makeBackend(endpoints)
      val response = basicRequest
        .get(uri"http://test/game/99999")
        .response(asStringAlways)
        .send(backend)

      response.code shouldBe StatusCode.NotFound

    "respect field whitelist header" in:
      val game = testGame(42, "Catan")
      gameCache.save(game, Instant.now())
      val endpoints = makeEndpoints(stubClient())
      val backend = makeBackend(endpoints)
      val response = basicRequest
        .get(uri"http://test/game/42")
        .header("Bgg-Field-Whitelist", "name,id")
        .response(asStringAlways)
        .send(backend)

      response.code shouldBe StatusCode.Ok
      val json = parseJson(response.body).getOrElse(Json.Null)
      json.hcursor.get[String]("name").toOption shouldBe Some("Catan")
      json.hcursor.keys.map(_.toSet) shouldBe Some(Set("name", "id"))

    "learn the description of a game cached without one when asked for it" in:
      gameCache.save(testGame(42, "Catan"), Instant.now())
      val detailed = testGame(42, "Catan").copy(description = Some("Trade wood"), publishers = Some(Nil))
      val backend = makeBackend(makeEndpoints(stubClient(gamesResult = Right(List(detailed)))))
      val response = basicRequest
        .get(uri"http://test/game/42")
        .header("Bgg-Field-Whitelist", "id,description")
        .response(asStringAlways)
        .send(backend)

      parseJson(response.body).flatMap(_.hcursor.get[String]("description")) shouldBe Right("Trade wood")

  "GET /game/:id/expansions" should:
    "return the game's expansions sorted by name, honouring the field whitelist" in:
      gameCache.save(testGame(10, "Wingspan").copy(expansionIds = Some(List(GameId(21), GameId(20)))), Instant.now())
      gameCache.save(testGame(20, "Wingspan: European").copy(expansion = true), Instant.now())
      gameCache.save(testGame(21, "Wingspan: Oceania").copy(expansion = true), Instant.now())
      val backend = makeBackend(makeEndpoints(stubClient()))
      val response = basicRequest
        .get(uri"http://test/game/10/expansions")
        .header("Bgg-Field-Whitelist", "id,name")
        .response(asStringAlways)
        .send(backend)

      response.code shouldBe StatusCode.Ok
      val games = parseJson(response.body).flatMap(_.as[List[Json]]).getOrElse(Nil)
      games.flatMap(_.hcursor.get[String]("name").toOption) shouldBe List("Wingspan: European", "Wingspan: Oceania")
      games.flatMap(_.hcursor.keys.map(_.toSet)) shouldBe List(Set("id", "name"), Set("id", "name"))

    "return an empty list for a game without expansions" in:
      gameCache.save(testGame(1, "Solo").copy(expansionIds = Some(Nil)), Instant.now())
      val backend = makeBackend(makeEndpoints(stubClient()))
      val response = basicRequest
        .get(uri"http://test/game/1/expansions")
        .response(asStringAlways)
        .send(backend)

      response.code shouldBe StatusCode.Ok
      response.body shouldBe "[]"

    "return 404 when the game is not found anywhere" in:
      val backend = makeBackend(makeEndpoints(stubClient(gamesResult = Right(Nil))))
      val response = basicRequest
        .get(uri"http://test/game/99999/expansions")
        .response(asStringAlways)
        .send(backend)

      response.code shouldBe StatusCode.NotFound

  "GET /search/:query" should:
    def searchFor(whitelist: Option[String]): Json =
      gameCache.save(
        testGame(13, "Catan").copy(description = Some("Trade wood"), publishers = Some(Nil)),
        Instant.now()
      )
      val base = stubClient()
      val client = new BggClient:
        export base.{fetchCollection, fetchGeeklist, fetchHotGames, fetchPlays, fetchGamesByIds}
        def searchGames(query: String): Either[Fail, List[SearchHit]] = Right(List(SearchHit(GameId(13), "Catan")))
      val response = basicRequest
        .get(uri"http://test/search/catan")
        .headers(whitelist.map("Bgg-Field-Whitelist" -> _).toMap)
        .response(asStringAlways)
        .send(makeBackend(makeEndpoints(client)))
      parseJson(response.body).toOption.flatMap(_.asArray).flatMap(_.headOption).getOrElse(Json.Null)

    "return only the fields asked for, including the description" in:
      searchFor(Some("name,description")) shouldBe
        Json.obj("name" -> Json.fromString("Catan"), "description" -> Json.fromString("Trade wood"))

    "leave out the description unless asked for it" in:
      val fields = searchFor(None).hcursor.keys.map(_.toSet).getOrElse(Set.empty)

      fields should contain allOf ("id", "name", "stats")
      fields should not contain "description"

  "GET /geeklist/:id" should:
    "return 200 with games on success" in:
      val client = stubClient(
        geeklistResult = Right(List(GameId(10))),
        gamesResult = Right(List(testGame(10, "Chess")))
      )
      val endpoints = makeEndpoints(client)
      val backend = makeBackend(endpoints)
      val response = basicRequest
        .get(uri"http://test/geeklist/12345")
        .response(asStringAlways)
        .send(backend)

      response.code shouldBe StatusCode.Ok

    "return 202 when prefetch is pending" in:
      prefetchStore.set(SourceType.GeeKList, "99999", PrefetchStatus.Pending)
      val endpoints = makeEndpoints(stubClient())
      val backend = makeBackend(endpoints)
      val response = basicRequest
        .get(uri"http://test/geeklist/99999")
        .response(asStringAlways)
        .send(backend)

      response.code shouldBe StatusCode.Accepted

    "return 404 when geeklist not found via prefetch" in:
      prefetchStore.set(SourceType.GeeKList, "99999", PrefetchStatus.NotFound, "List not found")
      val endpoints = makeEndpoints(stubClient())
      val backend = makeBackend(endpoints)
      val response = basicRequest
        .get(uri"http://test/geeklist/99999")
        .response(asStringAlways)
        .send(backend)

      response.code shouldBe StatusCode.NotFound

    "return 503 when geeklist prefetch failed" in:
      prefetchStore.set(SourceType.GeeKList, "99999", PrefetchStatus.Failed, "Timeout")
      val endpoints = makeEndpoints(stubClient())
      val backend = makeBackend(endpoints)
      val response = basicRequest
        .get(uri"http://test/geeklist/99999")
        .response(asStringAlways)
        .send(backend)

      response.code shouldBe StatusCode.ServiceUnavailable

  "POST /prefetch" should:
    "return 202 and queue a new prefetch" in:
      val endpoints = makeEndpoints(stubClient())
      val backend = makeBackend(endpoints)
      val response = basicRequest
        .post(uri"http://test/prefetch")
        .body("""{"source_type":"collection","source_id":"testuser"}""")
        .contentType("application/json")
        .response(asStringAlways)
        .send(backend)

      response.code shouldBe StatusCode.Accepted
      prefetchStore.get(SourceType.Collection, "testuser").map(_.status) shouldBe Some(PrefetchStatus.Pending)

    "return 200 when already pending" in:
      prefetchStore.set(SourceType.Collection, "testuser", PrefetchStatus.Pending)
      val endpoints = makeEndpoints(stubClient())
      val backend = makeBackend(endpoints)
      val response = basicRequest
        .post(uri"http://test/prefetch")
        .body("""{"source_type":"collection","source_id":"testuser"}""")
        .contentType("application/json")
        .response(asStringAlways)
        .send(backend)

      response.code shouldBe StatusCode.Ok

    "return 202 when re-queuing after failure" in:
      prefetchStore.set(SourceType.Collection, "testuser", PrefetchStatus.Failed)
      val endpoints = makeEndpoints(stubClient())
      val backend = makeBackend(endpoints)
      val response = basicRequest
        .post(uri"http://test/prefetch")
        .body("""{"source_type":"collection","source_id":"testuser"}""")
        .contentType("application/json")
        .response(asStringAlways)
        .send(backend)

      response.code shouldBe StatusCode.Accepted

    "return 400 for invalid source_type" in:
      val endpoints = makeEndpoints(stubClient())
      val backend = makeBackend(endpoints)
      val response = basicRequest
        .post(uri"http://test/prefetch")
        .body("""{"source_type":"invalid","source_id":"testuser"}""")
        .contentType("application/json")
        .response(asStringAlways)
        .send(backend)

      response.code shouldBe StatusCode.BadRequest

    "return 400 for empty source_id" in:
      val endpoints = makeEndpoints(stubClient())
      val backend = makeBackend(endpoints)
      val response = basicRequest
        .post(uri"http://test/prefetch")
        .body("""{"source_type":"collection","source_id":"  "}""")
        .contentType("application/json")
        .response(asStringAlways)
        .send(backend)

      response.code shouldBe StatusCode.BadRequest

  "GET /prefetch/status/:sourceType/:sourceId" should:
    "return 200 with current status" in:
      prefetchStore.set(SourceType.Collection, "testuser", PrefetchStatus.Processing)
      val endpoints = makeEndpoints(stubClient())
      val backend = makeBackend(endpoints)
      val response = basicRequest
        .get(uri"http://test/prefetch/status/collection/testuser")
        .response(asStringAlways)
        .send(backend)

      response.code shouldBe StatusCode.Ok
      val json = parseJson(response.body).getOrElse(Json.Null)
      json.hcursor.get[String]("status").toOption shouldBe Some("processing")

    "return 404 when no prefetch run exists" in:
      val endpoints = makeEndpoints(stubClient())
      val backend = makeBackend(endpoints)
      val response = basicRequest
        .get(uri"http://test/prefetch/status/collection/unknownuser")
        .response(asStringAlways)
        .send(backend)

      response.code shouldBe StatusCode.NotFound

    "return 400 for invalid source_type" in:
      val endpoints = makeEndpoints(stubClient())
      val backend = makeBackend(endpoints)
      val response = basicRequest
        .get(uri"http://test/prefetch/status/invalid/testuser")
        .response(asStringAlways)
        .send(backend)

      response.code shouldBe StatusCode.BadRequest

  "POST /recommendations/from-games" should:
    "return recommendations when games are in cache" in:
      val g1 = testGame(1, "Catan")
      val g2 = testGame(2, "Pandemic")
      gameCache.save(g1, Instant.now())
      gameCache.save(g2, Instant.now())
      vectorStore.save(StoredVector(GameId(1), "Catan", VectorMath.generateGameVector(g1), Instant.now()))
      vectorStore.save(StoredVector(GameId(2), "Pandemic", VectorMath.generateGameVector(g2), Instant.now()))

      val endpoints = makeEndpoints(stubClient())
      val backend = makeBackend(endpoints)
      val response = basicRequest
        .post(uri"http://test/recommendations/from-games")
        .body("""{"game_ids":[1],"limit":5}""")
        .contentType("application/json")
        .response(asStringAlways)
        .send(backend)

      response.code shouldBe StatusCode.Ok
      val json = parseJson(response.body).getOrElse(Json.Null)
      json.hcursor.get[Int]("input_games_count").toOption shouldBe Some(1)

    "return 404 when no input games found in cache" in:
      val endpoints = makeEndpoints(stubClient())
      val backend = makeBackend(endpoints)
      val response = basicRequest
        .post(uri"http://test/recommendations/from-games")
        .body("""{"game_ids":[999],"limit":5}""")
        .contentType("application/json")
        .response(asStringAlways)
        .send(backend)

      response.code shouldBe StatusCode.NotFound

  "GET /recommendations/schema" should:
    "return schema with dimensions info" in:
      val endpoints = makeEndpoints(stubClient())
      val backend = makeBackend(endpoints)
      val response = basicRequest
        .get(uri"http://test/recommendations/schema")
        .response(asStringAlways)
        .send(backend)

      response.code shouldBe StatusCode.Ok
      val json = parseJson(response.body).getOrElse(Json.Null)
      json.hcursor.get[Int]("total_dimensions").toOption shouldBe Some(155)

  "GET /cors-proxy/:b64url" should:
    def makeProxyEndpoints(): ApiEndpoints =
      val client = stubClient()
      val gameService = GameService(client, TestCacheProvider(gameCache, vectorStore), 50, () => Instant.now())
      ApiEndpoints(gameService, gameCache, vectorStore, prefetchStore, NoOpPrefetchTrigger(), testConfig, guideStore)

    "return 400 for invalid base64 input" in:
      val endpoints = makeProxyEndpoints()
      val backend = makeBackend(endpoints)
      val response = basicRequest
        .get(uri"http://test/cors-proxy/_!!!not-valid-base64!!!")
        .response(asStringAlways)
        .send(backend)

      response.code shouldBe StatusCode.BadRequest
      val json = parseJson(response.body).getOrElse(Json.Null)
      json.hcursor.get[String]("error").toOption.get should include("Unable to decode")

    "return 400 when decoded string is not a URL" in:
      val notAUrl = "not-a-url"
      val encoded = "_" + Base64.getUrlEncoder.withoutPadding.encodeToString(notAUrl.getBytes("UTF-8"))
      val endpoints = makeProxyEndpoints()
      val backend = makeBackend(endpoints)
      val response = basicRequest
        .get(uri"http://test/cors-proxy/$encoded")
        .response(asStringAlways)
        .send(backend)

      response.code shouldBe StatusCode.BadRequest
      val json = parseJson(response.body).getOrElse(Json.Null)
      json.hcursor.get[String]("error").toOption.get should include("Not a valid URL")

  "GET /cors-proxy/game/:id" should:
    def b64(u: String) = Base64.getUrlEncoder.withoutPadding.encodeToString(u.getBytes("UTF-8"))
    val img = "https://cf.geekdo-images.com/full.jpg"
    val thumb = "https://cf.geekdo-images.com/thumb.jpg"

    def get(path: String, game: Option[GameData] = None) =
      game.foreach(gameCache.save(_, Instant.now()))
      basicRequest
        .get(uri"http://test/cors-proxy/game".addPath(path.split('/').toSeq))
        .followRedirects(false)
        .response(asStringAlways)
        .send(makeBackend(makeEndpoints(stubClient(gamesResult = Right(Nil)))))

    "302 to the proxied image with a 30-day cache" in:
      val r = get("42", Some(testGame(42, "Catan").copy(image = Some(img), thumbnail = Some(thumb))))
      r.code shouldBe StatusCode.Found
      r.header("Location") shouldBe Some(s"/cors-proxy/${b64(img)}")
      r.header("Cache-Control") shouldBe Some("public, max-age=2592000")

    "302 to the thumbnail for /thumbnail" in:
      val r = get("42/thumbnail", Some(testGame(42, "Catan").copy(image = Some(img), thumbnail = Some(thumb))))
      r.code shouldBe StatusCode.Found
      r.header("Location") shouldBe Some(s"/cors-proxy/${b64(thumb)}")

    "fall back to the other variant when one is missing" in:
      get("42", Some(testGame(42, "Catan").copy(image = None, thumbnail = Some(thumb))))
        .header("Location") shouldBe Some(s"/cors-proxy/${b64(thumb)}")
      get("43/thumbnail", Some(testGame(43, "Azul").copy(image = Some(img), thumbnail = None)))
        .header("Location") shouldBe Some(s"/cors-proxy/${b64(img)}")

    "404 when the game has no image at all" in:
      get("42", Some(testGame(42, "Catan").copy(image = None, thumbnail = None))).code shouldBe StatusCode.NotFound

    "404 for an unknown id, 400 for a non-numeric id" in:
      get("99999").code shouldBe StatusCode.NotFound
      get("abc").code shouldBe StatusCode.BadRequest
