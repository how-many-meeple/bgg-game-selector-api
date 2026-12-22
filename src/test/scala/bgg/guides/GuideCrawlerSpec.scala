package bgg.guides

import bgg.TestFixtures.testGame
import bgg.bggapi.{BggVideo, GameWithVideos, VideoSource}
import bgg.domain.{Fail, GameId}
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

import java.time.{Duration, Instant}
import scala.collection.mutable

class GuideCrawlerSpec extends AnyWordSpec with Matchers:

  private val now = Instant.parse("2026-12-14T12:00:00Z")
  private val rules = "https://publisher.com/rules.pdf"
  private val otherRules = "https://publisher.com/rules-v2.pdf"
  private val rulesPage = "https://publisher.com/catan"
  private val bggLesson =
    BggVideo("How to play Catan", "instructional", "English", "http://www.youtube.com/watch?v=bggbggbggbg")
  private val bggLessonUrl = "https://www.youtube.com/watch?v=bggbggbggbg"
  private val webLessonUrl = "https://www.youtube.com/watch?v=webwebwebwe"
  private val twoGames = List(StoredGame(GameId(1), "Catan", 300), StoredGame(GameId(2), "Azul", 200))

  private def foundRules(url: String = rules): FoundRulebook =
    FoundRulebook(url, "publisher", EditionMatch.ThisEdition, None, seen = true)

  private def answer(rulebook: Option[FoundRulebook], video: Option[FoundVideo] = None): FoundGuides =
    FoundGuides(rulebook, video, BigDecimal("0.05"))

  private class Scenario(
      stored: List[StoredGame] = List(StoredGame(GameId(1), "Catan", 5000)),
      bggVideos: List[BggVideo] = Nil,
      answers: List[Either[GuideSearchFailure, FoundGuides]] = Nil,
      checks: Map[String, LinkCheck] = Map.empty,
      dailyLimit: Int = 10,
      bggFailures: Map[Int, Fail] = Map.empty,
      searchTakes: Duration = Duration.ZERO,
      val store: GuideStore = MemoryGuideStore(),
      // Most of these tests are about which link wins, so the links the crawler is sure of publish.
      autoPublish: Boolean = true
  ):
    val searches: mutable.ListBuffer[GuideSearch] = mutable.ListBuffer.empty
    private var time = now

    private val videos = new VideoSource:
      def fetchGameWithVideos(id: GameId): Either[Fail, GameWithVideos] =
        val name = stored.find(_.id == id).fold("")(_.name)
        bggFailures.get(id.value).toLeft(GameWithVideos(testGame(id.value, name), bggVideos))

    private val finder = new GuideFinder:
      def find(search: GuideSearch): Either[GuideSearchFailure, FoundGuides] =
        // Every search is recorded before it is paid for
        store.load(search.game.id).map(_.searchedAt) shouldBe Some(time)
        searches += search
        time = time.plus(searchTakes)
        answers.lift(searches.size - 1).getOrElse(Right(answer(None)))

    private val checker = new LinkChecker:
      def check(url: String): LinkCheck =
        checks.getOrElse(url, if url.endsWith(".pdf") then LinkCheck.OpensPdf else LinkCheck.Opens)

    private val games = new StoredGames:
      def all(): List[StoredGame] = stored

    def run(): CrawlSummary =
      GuideCrawler(
        games,
        store,
        videos,
        finder,
        checker,
        GuideJudge(List("publisher.com"), autoPublish, blockedChannels = List("AI Explainer")),
        dailyLimit,
        () => time
      )
        .run()

    def searchedNames: List[String] = searches.toList.map(_.game.name)
    def saved: GuideRecord = store.load(GameId(1)).get

  private def known(
      rulebook: Option[GuideLink] = None,
      video: Option[GuideLink] = None,
      searchedAt: Instant = now.minus(Duration.ofDays(400)),
      nextSearchAt: Instant = now
  ): GuideRecord = GuideRecord(GameId(1), "Catan", rulebook, video, searchedAt, nextSearchAt)

  "Choosing games" should:
    "search the most rated first, up to the daily limit" in:
      val games = List(
        StoredGame(GameId(1), "Few", 200),
        StoredGame(GameId(2), "Most", 9000),
        StoredGame(GameId(3), "Middle", 800)
      )
      val s = Scenario(stored = games, dailyLimit = 2)
      s.run().searched shouldBe 2
      s.searchedNames shouldBe List("Most", "Middle")

    "count searches made earlier the same day" in:
      val s = Scenario(dailyLimit = 1)
      s.store.save(known(searchedAt = now.minusSeconds(3600)).copy(gameId = GameId(7)))
      s.run().searched shouldBe 0

    "search nothing with a limit of 0" in:
      Scenario(dailyLimit = 0).run() shouldBe CrawlSummary(0, 0, 0, 0)

    "leave out games few people have rated" in:
      Scenario(stored = List(StoredGame(GameId(1), "Obscure", 99))).run().searched shouldBe 0

    "leave out a game whose next search isn't due" in:
      val s = Scenario()
      s.store.save(known(nextSearchAt = now.plusSeconds(1)))
      s.run().searched shouldBe 0

    "leave out a game whose links were both chosen by a person" in:
      val s = Scenario()
      val pinned = Some(GuideLink(rules, GuideStatus.Pinned))
      s.store.save(known(pinned, pinned))
      s.run().searched shouldBe 0

    "start no more games once the run's time is nearly up" in:
      Scenario(stored = twoGames, searchTakes = GuideCrawler.StartWindow).run().searched shouldBe 1

  "Searching" should:
    "use BGG's video, and ask the web only for the rulebook" in:
      val s = Scenario(
        bggVideos = List(bggLesson),
        answers = List(Right(answer(Some(foundRules())))),
        checks = Map(bggLessonUrl -> LinkCheck.OpensVideo("How to play Catan", "Teacher"))
      )
      s.run() shouldBe CrawlSummary(1, published = 2, forReview = 0, BigDecimal("0.05"))
      s.searches.toList.map(_.video) shouldBe List(VideoNeed.AlreadyFound)
      s.saved.video shouldBe Some(
        GuideLink(bggLessonUrl, GuideStatus.Live, Some("Teacher"), Some("How to play Catan"), true, Some(bggLessonUrl))
      )
      s.saved.rulebook shouldBe Some(GuideLink(rules, GuideStatus.Live, Some("publisher"), None, true, Some(rules)))
      s.saved.nextSearchAt shouldBe now.plus(GuideCrawler.RefreshAfter)

    "hold every link for review unless auto-publishing is on, noting which it was sure of" in:
      val s = Scenario(
        bggVideos = List(bggLesson),
        answers = List(Right(answer(Some(foundRules())))),
        checks = Map(bggLessonUrl -> LinkCheck.OpensVideo("How to play Catan", "Teacher")),
        autoPublish = false
      )
      s.run() shouldBe CrawlSummary(1, published = 0, forReview = 2, BigDecimal("0.05"))
      s.saved.video.map(l => (l.status, l.confident, l.foundUrl)) shouldBe
        Some((GuideStatus.Review, true, Some(bggLessonUrl)))
      s.saved.rulebook.map(l => (l.status, l.confident, l.foundUrl)) shouldBe
        Some((GuideStatus.Review, true, Some(rules)))

    "pass over BGG videos that aren't English lessons, or are gone" in:
      val others = List(
        bggLesson.copy(language = "German"),
        bggLesson.copy(category = "review"),
        bggLesson.copy(title = "Catan painted miniatures"),
        bggLesson.copy(url = "https://vimeo.com/1"),
        bggLesson
      )
      val s = Scenario(bggVideos = others, checks = Map(bggLessonUrl -> LinkCheck.Broken))
      s.run()
      s.searches.head.video shouldBe VideoNeed.Wanted
      s.saved.video shouldBe None

    "pass over a BGG video whose YouTube title shows it isn't an English lesson" in:
      val secondUrl = "https://www.youtube.com/watch?v=secondsecon"
      val s = Scenario(
        bggVideos = List(bggLesson, bggLesson.copy(url = secondUrl)),
        checks = Map(
          bggLessonUrl -> LinkCheck.OpensVideo("Catan speluitleg: alle spelregels uitgelegd", "BRDGMZ"),
          secondUrl -> LinkCheck.OpensVideo("How to play Catan", "Teacher")
        )
      )
      s.run()
      s.saved.video.map(_.url) shouldBe Some(secondUrl)

    "pass over a BGG video from a blocked channel" in:
      val secondUrl = "https://www.youtube.com/watch?v=secondsecon"
      val s = Scenario(
        bggVideos = List(bggLesson, bggLesson.copy(url = secondUrl)),
        checks = Map(
          bggLessonUrl -> LinkCheck.OpensVideo("How to play Catan", "AI Explainer"),
          secondUrl -> LinkCheck.OpensVideo("How to play Catan", "Teacher")
        )
      )
      s.run()
      s.saved.video.map(_.url) shouldBe Some(secondUrl)

    "take a BGG video YouTube won't let be embedded" in:
      val s = Scenario(bggVideos = List(bggLesson), checks = Map(bggLessonUrl -> LinkCheck.Blocked))
      s.run()
      s.saved.video shouldBe Some(
        GuideLink(bggLessonUrl, GuideStatus.Live, None, Some("How to play Catan"), true, Some(bggLessonUrl))
      )

    "search again, avoiding a rulebook that doesn't open, and keep the first video" in:
      val s = Scenario(
        answers = List(
          Right(answer(Some(foundRules()), Some(FoundVideo(webLessonUrl, seen = true)))),
          Right(answer(Some(foundRules(otherRules))))
        ),
        checks = Map(rules -> LinkCheck.Broken, webLessonUrl -> LinkCheck.OpensVideo("Learn to play Catan", "T"))
      )
      s.run().costUsd shouldBe BigDecimal("0.10")
      s.searches.toList.map(x => (x.video, x.avoid)) shouldBe List(
        (VideoNeed.Wanted, Nil),
        (VideoNeed.AlreadyFound, List(rules))
      )
      s.saved.rulebook.map(_.url) shouldBe Some(otherRules)
      s.saved.video.map(_.url) shouldBe Some(webLessonUrl)

    "search again for a PDF when the rulebook found is a page, and take the PDF" in:
      val s = Scenario(
        answers = List(Right(answer(Some(foundRules(rulesPage)))), Right(answer(Some(foundRules(otherRules)))))
      )
      s.run().costUsd shouldBe BigDecimal("0.10")
      s.searches.toList.map(_.avoid) shouldBe List(Nil, List(rulesPage))
      s.saved.rulebook.map(l => (l.url, l.confident)) shouldBe Some((otherRules, true))

    "keep the page, unsure of it, when the second search finds no PDF" in:
      val anotherPage = "https://publisher.com/catan-rules"
      val s = Scenario(
        answers = List(Right(answer(Some(foundRules(rulesPage)))), Right(answer(Some(foundRules(anotherPage)))))
      )
      s.run()
      s.saved.rulebook.map(l => (l.url, l.status, l.confident)) shouldBe
        Some((rulesPage, GuideStatus.Review, false))

    "not search again for a rulebook a person pinned" in:
      val s = Scenario(answers = List(Right(answer(Some(foundRules(rulesPage))))))
      s.store.save(known(Some(GuideLink(rules, GuideStatus.Pinned))))
      s.run()
      s.searches.size shouldBe 1

    "count the cost of a second search that fails" in:
      val s = Scenario(
        answers = List(
          Right(answer(Some(foundRules()))),
          Left(GuideSearchFailure.NoAnswer("cut off", BigDecimal("0.02")))
        ),
        checks = Map(rules -> LinkCheck.Broken)
      )
      s.run().costUsd shouldBe BigDecimal("0.07")
      s.saved.rulebook shouldBe None

    "keep what it has when the second search is unavailable" in:
      val s = Scenario(
        answers = List(Right(answer(Some(foundRules()))), Left(GuideSearchFailure.Unavailable("HTTP 529"))),
        checks = Map(rules -> LinkCheck.Broken)
      )
      s.run().costUsd shouldBe BigDecimal("0.05")

    "try again in a few months when no rulebook is found" in:
      val s = Scenario()
      s.run()
      s.saved.nextSearchAt shouldBe now.plus(GuideCrawler.RetryMissingAfter)

  "Failures" should:
    "try a game again in a week, keeping the cost and BGG's video" in:
      val s = Scenario(
        bggVideos = List(bggLesson),
        answers = List(Left(GuideSearchFailure.NoAnswer("refusal", BigDecimal("0.03"))))
      )
      s.store.save(known())
      s.run()
      s.saved.nextSearchAt shouldBe now.plus(GuideCrawler.RetryFailedAfter)
      s.saved.costUsd shouldBe BigDecimal("0.03")

    "stop the run when searching is unavailable" in:
      val s = Scenario(stored = twoGames, answers = List(Left(GuideSearchFailure.Unavailable("HTTP 401"))))
      s.run().searched shouldBe 0
      s.searchedNames shouldBe List("Catan")

    "skip a game BGG doesn't have, but stop when BGG turns everything away" in:
      Scenario(stored = twoGames, bggFailures = Map(1 -> Fail.NotFound("Catan"))).run().searched shouldBe 1
      Scenario(stored = twoGames, bggFailures = Map(1 -> Fail.BggRateLimited("busy"))).run().searched shouldBe 0

    "search nothing when the search can't be recorded" in:
      val readOnly = new GuideStore:
        def load(id: GameId): Option[GuideRecord] = None
        def loadAll(): List[GuideRecord] = Nil
        def save(record: GuideRecord): Unit = throw RuntimeException("table unavailable")
      val s = Scenario(store = readOnly)
      a[RuntimeException] should be thrownBy s.run()
      s.searches shouldBe empty

  "An earlier link" should:
    val unsure = foundRules(otherRules).copy(edition = EditionMatch.Unsure)
    val live = GuideLink(rules, GuideStatus.Live)

    def rulebookAfter(
        before: GuideLink,
        found: Option[FoundRulebook],
        checks: Map[String, LinkCheck] = Map.empty
    ): Option[GuideLink] =
      val s = Scenario(answers = List(Right(answer(found))), checks = checks)
      s.store.save(known(Some(before)))
      s.run()
      s.saved.rulebook

    "stay when a person pinned it" in:
      val pinned = live.copy(status = GuideStatus.Pinned)
      rulebookAfter(pinned, Some(foundRules(otherRules))) shouldBe Some(pinned)

    "give way to a newer one fit to publish" in:
      rulebookAfter(live, Some(foundRules(otherRules))).map(_.url) shouldBe Some(otherRules)

    "stay published when the new one needs review" in:
      rulebookAfter(live, Some(unsure)) shouldBe Some(live)

    "give way to one needing review once it no longer opens" in:
      rulebookAfter(live, Some(unsure), Map(rules -> LinkCheck.Broken))
        .map(l => (l.url, l.status)) shouldBe Some((otherRules, GuideStatus.Review))

    "be dropped when it no longer opens and nothing replaces it" in:
      rulebookAfter(live, None, Map(rules -> LinkCheck.Broken)) shouldBe None

    "stay rejected when the same one is found again" in:
      val rejected = live.copy(status = GuideStatus.Rejected)
      rulebookAfter(rejected, Some(foundRules())) shouldBe Some(rejected)

    "be named as no use when rejected, and give way to another" in:
      val s = Scenario(answers = List(Right(answer(Some(foundRules(otherRules))))))
      s.store.save(known(Some(live.copy(status = GuideStatus.Rejected))))
      s.run()
      s.searches.head.avoid shouldBe List(rules)
      s.saved.rulebook.map(_.url) shouldBe Some(otherRules)

    "need no web search when the rulebook is pinned and BGG has a video" in:
      val s = Scenario(
        bggVideos = List(bggLesson),
        checks = Map(bggLessonUrl -> LinkCheck.OpensVideo("How to play Catan", "y"))
      )
      s.store.save(known(Some(live.copy(status = GuideStatus.Pinned))))
      s.run().costUsd shouldBe BigDecimal(0)
      s.searches shouldBe empty

    "not come back as BGG's video once rejected" in:
      val s = Scenario(bggVideos = List(bggLesson))
      s.store.save(known(video = Some(GuideLink(bggLessonUrl, GuideStatus.Rejected))))
      s.run()
      s.saved.video.map(_.status) shouldBe Some(GuideStatus.Rejected)
