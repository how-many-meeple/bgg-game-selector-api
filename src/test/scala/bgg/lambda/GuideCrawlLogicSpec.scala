package bgg.lambda

import bgg.bggapi.BggXmlClient
import bgg.TestFixtures.testConfig
import bgg.guides.*
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec
import sttp.client4.testing.SyncBackendStub

import java.time.Instant

class GuideCrawlLogicSpec extends AnyWordSpec with Matchers:
  "handle" should:
    "report what the run did" in:
      val noGames = new StoredGames:
        def all(): List[StoredGame] = Nil
      val crawler = GuideCrawler(
        noGames,
        MemoryGuideStore(),
        BggXmlClient(testConfig.bgg, SyncBackendStub),
        ClaudeGuideFinder("key", SyncBackendStub),
        HttpLinkChecker(SyncBackendStub),
        GuideJudge(Nil),
        dailyLimit = 5,
        () => Instant.EPOCH
      )
      val cards = PlayCardMaker(
        MemoryGuideStore(),
        ClaudeCardWriter("key", SyncBackendStub),
        HttpLinkChecker(SyncBackendStub),
        dailyLimit = 5,
        () => Instant.EPOCH
      )
      GuideCrawlLogic(cards, crawler, MemoryGuideStore()).handle() shouldBe
        """{"searched":0,"published":0,"forReview":0,"costUsd":0,"cardsCollected":0,"cardsRequested":0,"cardsCostUsd":0,"reviewed":{"sure":{"reviewed":0,"rightFirstTime":0},"unsure":{"reviewed":0,"rightFirstTime":0},"cards":{"reviewed":0,"rightFirstTime":0}}}"""
