package bgg.lambda

import bgg.TestFixtures.stubClient
import bgg.bggapi.BggClient
import bgg.cache.{MemoryPlaysCache, PlaysTally}
import bgg.domain.*
import bgg.prefetch.{PrefetchStatus, SqlitePrefetchStatusStore}
import io.circe.parser.parse
import org.scalatest.BeforeAndAfterEach
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

import java.nio.file.{Files, Paths}

class PlaysFetchPageLogicSpec extends AnyWordSpec with Matchers with BeforeAndAfterEach:

  private val prefetchDb = "test_plays_fetch_prefetch.sqlite"
  private var prefetchStore: SqlitePrefetchStatusStore = _

  override def beforeEach(): Unit =
    Files.deleteIfExists(Paths.get(prefetchDb)): Unit
    prefetchStore = SqlitePrefetchStatusStore(prefetchDb)

  override def afterEach(): Unit =
    prefetchStore.close()
    Files.deleteIfExists(Paths.get(prefetchDb)): Unit

  private class TestPlaysCache extends MemoryPlaysCache:
    var touched: List[String] = Nil
    override def touch(username: String): Unit = touched = touched :+ username

  private val testPlay = PlayData(1, GameId(100), "Catan", "2024-01-01", 1, 60, Nil)

  private def play(id: Int): PlayData = PlayData(id, GameId(100), "Catan", "2024-01-01", 1, 60, Nil)

  // Serves the same page, with BGG's count of the player's plays, whatever is asked for.
  private def pagesOf(plays: List[PlayData], total: Int): BggClient =
    val base = stubClient(playsResult = Right(plays))
    new BggClient:
      export base.{fetchCollection, fetchGeeklist, fetchHotGames, fetchGamesByIds, searchGames, fetchPlays}
      override def fetchPlaysPage(username: String, page: Int): Either[Fail, PlaysPage] =
        Right(PlaysPage(plays, Some(total)))

  private def run(logic: PlaysFetchPageLogic, username: String, page: Int, cachedMaxPlayId: Int = -1) =
    val cached = if cachedMaxPlayId >= 0 then s""","cachedMaxPlayId":$cachedMaxPlayId""" else ""
    val input = s"""{"username":"$username","page":$page,"sourceType":"collection","sourceId":"$username"$cached}"""
    parse(logic.handle(input)).toOption.get

  "PlaysFetchPageLogic" should:

    "fetch first page and return not done" in:
      val client = stubClient(playsResult = Right(List(testPlay)))
      val playsCache = TestPlaysCache()
      val logic = PlaysFetchPageLogic(client, playsCache, prefetchStore)

      val input = """{"username":"alice","page":1,"sourceType":"collection","sourceId":"alice"}"""
      val result = parse(logic.handle(input)).toOption.get

      result.hcursor.downField("done").as[Boolean].toOption.get shouldBe false
      result.hcursor.downField("nextPage").as[Int].toOption.get shouldBe 2
      result.hcursor.downField("totalSoFar").as[Int].toOption.get shouldBe 1
      playsCache.store("alice") shouldBe List(testPlay)
      prefetchStore.get(SourceType.Plays, "alice").map(_.status) shouldBe Some(PrefetchStatus.Processing)

    "mark complete when empty page returned" in:
      val client = stubClient(playsResult = Right(Nil))
      val playsCache = TestPlaysCache()
      playsCache.save("bob", List(testPlay))
      val logic = PlaysFetchPageLogic(client, playsCache, prefetchStore)

      val input = """{"username":"bob","page":2,"sourceType":"collection","sourceId":"bob","cachedMaxPlayId":0}"""
      val result = parse(logic.handle(input)).toOption.get

      result.hcursor.downField("done").as[Boolean].toOption.get shouldBe true
      prefetchStore.get(SourceType.Plays, "bob").map(_.status) shouldBe Some(PrefetchStatus.Completed)
      playsCache.touched should contain("bob")

    "rescan in full when cached plays no longer add up to BGG's count" in:
      val playsCache = TestPlaysCache()
      // Plays 1-3 were cached, but a page of them has since gone missing.
      playsCache.save("henry", List(play(3)))
      playsCache.recordBggTotal("henry", 3)
      playsCache.recordFullScanGap("henry", 0)
      val logic = PlaysFetchPageLogic(pagesOf(List(play(4), play(3)), total = 4), playsCache, prefetchStore)

      val result = run(logic, "henry", page = 1)

      result.hcursor.downField("done").as[Boolean].toOption.get shouldBe false
      result.hcursor.downField("nextPage").as[Int].toOption.get shouldBe 1
      playsCache.load("henry") shouldBe None
      playsCache.touched shouldBe empty

    "finish as usual when cached plays add up, allowing for plays the parser skips" in:
      val playsCache = TestPlaysCache()
      playsCache.save("iris", List(play(3), play(2)))
      // One play BGG counts never parses: the gap the last full scan saw.
      playsCache.recordBggTotal("iris", 3)
      playsCache.recordFullScanGap("iris", 1)
      val logic = PlaysFetchPageLogic(pagesOf(List(play(4), play(3)), total = 4), playsCache, prefetchStore)

      val result = run(logic, "iris", page = 1)

      result.hcursor.downField("done").as[Boolean].toOption.get shouldBe true
      playsCache.touched should contain("iris")

    "note BGG's count and the gap a full scan ends with" in:
      val playsCache = TestPlaysCache()
      val firstPage = PlaysFetchPageLogic(pagesOf(List(play(2), play(1)), total = 3), playsCache, prefetchStore)
      run(firstPage, "jack", page = 1)
      val lastPage = PlaysFetchPageLogic(pagesOf(Nil, total = 3), playsCache, prefetchStore)

      run(lastPage, "jack", page = 2, cachedMaxPlayId = 0)

      playsCache.tally("jack") shouldBe Some(PlaysTally(3, Some(1)))

    "rescan in full when an incremental refresh runs out of pages short of BGG's count" in:
      val playsCache = TestPlaysCache()
      playsCache.save("kim", List(play(5)))
      playsCache.recordBggTotal("kim", 3)
      playsCache.recordFullScanGap("kim", 0)
      val logic = PlaysFetchPageLogic(pagesOf(Nil, total = 3), playsCache, prefetchStore)

      val result = run(logic, "kim", page = 2, cachedMaxPlayId = 5)

      result.hcursor.downField("done").as[Boolean].toOption.get shouldBe false
      result.hcursor.downField("nextPage").as[Int].toOption.get shouldBe 1
      playsCache.load("kim") shouldBe None

    "finish an incremental refresh that runs out of pages when the counts add up" in:
      val playsCache = TestPlaysCache()
      playsCache.save("leo", List(play(5), play(4)))
      playsCache.recordBggTotal("leo", 2)
      playsCache.recordFullScanGap("leo", 0)
      val logic = PlaysFetchPageLogic(pagesOf(Nil, total = 2), playsCache, prefetchStore)

      val result = run(logic, "leo", page = 2, cachedMaxPlayId = 5)

      result.hcursor.downField("done").as[Boolean].toOption.get shouldBe true
      playsCache.tally("leo") shouldBe Some(PlaysTally(2, Some(0)))

    "throw on first page failure" in:
      val client = stubClient(playsResult = Left(Fail.BggRateLimited("rate limited")))
      val playsCache = TestPlaysCache()
      val logic = PlaysFetchPageLogic(client, playsCache, prefetchStore)

      val input = """{"username":"charlie","page":1,"sourceType":"collection","sourceId":"charlie"}"""

      intercept[BggRateLimitedException](logic.handle(input))

    "mark complete on error after first page" in:
      val client = stubClient(playsResult = Left(Fail.BggRateLimited("rate limited")))
      val playsCache = TestPlaysCache()
      playsCache.save("dave", List(testPlay))
      val logic = PlaysFetchPageLogic(client, playsCache, prefetchStore)

      val input = """{"username":"dave","page":3,"sourceType":"collection","sourceId":"dave","cachedMaxPlayId":0}"""
      val result = parse(logic.handle(input)).toOption.get

      result.hcursor.downField("done").as[Boolean].toOption.get shouldBe true
      prefetchStore.get(SourceType.Plays, "dave").map(_.status) shouldBe Some(PrefetchStatus.Completed)

    "append plays to existing cache" in:
      val play2 = PlayData(2, GameId(200), "Pandemic", "2024-02-01", 1, 45, Nil)
      val client = stubClient(playsResult = Right(List(play2)))
      val playsCache = TestPlaysCache()
      playsCache.save("eve", List(testPlay))
      val logic = PlaysFetchPageLogic(client, playsCache, prefetchStore)

      val input = """{"username":"eve","page":2,"sourceType":"collection","sourceId":"eve","cachedMaxPlayId":0}"""
      logic.handle(input)

      playsCache.store("eve") should have size 2

    "short-circuit on page 1 when plays cache is fresh" in:
      val client = stubClient(playsResult = Right(List(testPlay)))
      val playsCache = new TestPlaysCache:
        override def isFresh(username: String, maxAgeSeconds: Long): Boolean = true
      playsCache.save("frank", List(testPlay))
      val logic = PlaysFetchPageLogic(client, playsCache, prefetchStore)

      val input = """{"username":"frank","page":1,"sourceType":"collection","sourceId":"frank"}"""
      val result = parse(logic.handle(input)).toOption.get

      result.hcursor.downField("done").as[Boolean].toOption.get shouldBe true
      result.hcursor.downField("totalSoFar").as[Int].toOption.get shouldBe 1
      prefetchStore.get(SourceType.Plays, "frank").map(_.status) shouldBe Some(PrefetchStatus.Completed)
      playsCache.store("frank") shouldBe List(testPlay)

    "stop fetching when hitting already-cached play ID" in:
      val existingPlay = PlayData(50, GameId(100), "Catan", "2024-01-01", 1, 60, Nil)
      val newPlay = PlayData(60, GameId(200), "Pandemic", "2024-02-01", 1, 45, Nil)
      val oldPlay = PlayData(40, GameId(300), "Ticket", "2023-12-01", 1, 90, Nil)
      val client = stubClient(playsResult = Right(List(newPlay, oldPlay)))
      val playsCache = TestPlaysCache()
      playsCache.save("grace", List(existingPlay))
      val logic = PlaysFetchPageLogic(client, playsCache, prefetchStore)

      val input = """{"username":"grace","page":2,"sourceType":"collection","sourceId":"grace","cachedMaxPlayId":50}"""
      val result = parse(logic.handle(input)).toOption.get

      result.hcursor.downField("done").as[Boolean].toOption.get shouldBe true
      playsCache.store("grace") should contain(newPlay)
      playsCache.store("grace") should not contain oldPlay
      playsCache.touched should contain("grace")

    "resolve cachedMaxPlayId on first page from existing cache" in:
      val existingPlay = PlayData(100, GameId(100), "Catan", "2024-01-01", 1, 60, Nil)
      val newPlay = PlayData(200, GameId(200), "Pandemic", "2024-02-01", 1, 45, Nil)
      val client = stubClient(playsResult = Right(List(newPlay)))
      val playsCache = TestPlaysCache()
      playsCache.save("heidi", List(existingPlay))
      val logic = PlaysFetchPageLogic(client, playsCache, prefetchStore)

      val input = """{"username":"heidi","page":1,"sourceType":"collection","sourceId":"heidi"}"""
      val result = parse(logic.handle(input)).toOption.get

      result.hcursor.downField("done").as[Boolean].toOption.get shouldBe false
      result.hcursor.downField("cachedMaxPlayId").as[Int].toOption.get shouldBe 100
      playsCache.store("heidi") should contain(newPlay)
      playsCache.store("heidi") should contain(existingPlay)

    "first-time fetch with no existing cache sets cachedMaxPlayId to 0" in:
      val newPlay = PlayData(10, GameId(100), "Catan", "2024-01-01", 1, 60, Nil)
      val client = stubClient(playsResult = Right(List(newPlay)))
      val playsCache = TestPlaysCache()
      val logic = PlaysFetchPageLogic(client, playsCache, prefetchStore)

      val input = """{"username":"ivan","page":1,"sourceType":"collection","sourceId":"ivan"}"""
      val result = parse(logic.handle(input)).toOption.get

      result.hcursor.downField("done").as[Boolean].toOption.get shouldBe false
      result.hcursor.downField("cachedMaxPlayId").as[Int].toOption.get shouldBe 0
      playsCache.store("ivan") shouldBe List(newPlay)

    "cachedMaxPlayId of 0 does not filter any plays" in:
      val play1 = PlayData(1, GameId(100), "Catan", "2024-01-01", 1, 60, Nil)
      val play2 = PlayData(2, GameId(200), "Pandemic", "2024-02-01", 1, 45, Nil)
      val client = stubClient(playsResult = Right(List(play2, play1)))
      val playsCache = TestPlaysCache()
      val logic = PlaysFetchPageLogic(client, playsCache, prefetchStore)

      val input = """{"username":"judy","page":2,"sourceType":"collection","sourceId":"judy","cachedMaxPlayId":0}"""
      val result = parse(logic.handle(input)).toOption.get

      result.hcursor.downField("done").as[Boolean].toOption.get shouldBe false
      playsCache.store("judy") should contain allOf (play1, play2)

    "does not append empty list when all plays on page are already cached" in:
      val existingPlay = PlayData(100, GameId(100), "Catan", "2024-01-01", 1, 60, Nil)
      val oldPlay1 = PlayData(50, GameId(200), "Pandemic", "2024-02-01", 1, 45, Nil)
      val oldPlay2 = PlayData(30, GameId(300), "Ticket", "2023-12-01", 1, 90, Nil)
      val client = stubClient(playsResult = Right(List(oldPlay1, oldPlay2)))
      val playsCache = TestPlaysCache()
      playsCache.save("kate", List(existingPlay))
      val logic = PlaysFetchPageLogic(client, playsCache, prefetchStore)

      val input = """{"username":"kate","page":2,"sourceType":"collection","sourceId":"kate","cachedMaxPlayId":100}"""
      val result = parse(logic.handle(input)).toOption.get

      result.hcursor.downField("done").as[Boolean].toOption.get shouldBe true
      playsCache.store("kate") shouldBe List(existingPlay)
