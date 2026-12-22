package bgg.guides

import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

class GuideJudgeSpec extends AnyWordSpec with Matchers:

  private val judge = GuideJudge(List("publisher.com"))
  private val autoJudge = GuideJudge(List("publisher.com"), autoPublish = true)
  private val good =
    FoundRulebook("https://publisher.com/r.pdf", "publisher", EditionMatch.ThisEdition, None, seen = true)

  private def status(found: FoundRulebook, check: LinkCheck = LinkCheck.OpensPdf): Option[GuideStatus] =
    judge.rulebook(found, check).map(_.status)

  "A rulebook" should:
    "wait for review, even one the crawler is sure of, unless auto-publishing is on" in:
      status(good) shouldBe Some(GuideStatus.Review)
      judge.rulebook(good, LinkCheck.OpensPdf).map(_.confident) shouldBe Some(true)

    "be published from a trusted site with auto-publishing on" in:
      autoJudge.rulebook(good, LinkCheck.OpensPdf).map(_.status) shouldBe Some(GuideStatus.Live)

    "not be sure of a page, or of a file it can't open to see is a PDF" in:
      autoJudge.rulebook(good, LinkCheck.Opens).map(l => (l.status, l.confident)) shouldBe
        Some((GuideStatus.Review, false))
      autoJudge.rulebook(good, LinkCheck.Blocked).map(_.confident) shouldBe Some(false)

    "record the address it was found at" in:
      judge.rulebook(good, LinkCheck.OpensPdf).flatMap(_.foundUrl) shouldBe Some(good.url)

    "not be sure when the site, edition or address is in doubt" in:
      val doubtful = List(
        good.copy(url = "https://elsewhere.com/r.pdf"),
        good.copy(edition = EditionMatch.Unsure),
        good.copy(edition = EditionMatch.DifferentEdition),
        good.copy(seen = false)
      )
      doubtful.flatMap(autoJudge.rulebook(_, LinkCheck.OpensPdf)).map(_.confident).distinct shouldBe List(false)

    "wait for review when the site, edition or address is in doubt" in:
      status(good.copy(url = "https://elsewhere.com/r.pdf")) shouldBe Some(GuideStatus.Review)
      status(good.copy(edition = EditionMatch.Unsure)) shouldBe Some(GuideStatus.Review)
      status(good.copy(edition = EditionMatch.DifferentEdition)) shouldBe Some(GuideStatus.Review)
      status(good.copy(seen = false)) shouldBe Some(GuideStatus.Review)

    "be dropped when it doesn't open, or may be made up" in:
      status(good, LinkCheck.Broken) shouldBe None
      status(good.copy(seen = false), LinkCheck.Blocked) shouldBe None

  "A video" should:
    val found = FoundVideo("https://www.youtube.com/watch?v=aaaaaaaaaaa", seen = true)
    def videoStatus(check: LinkCheck): Option[GuideStatus] = judge.video(found, check, "Catan").map(_.status)

    "be sure of it when its title says it teaches the game, publishing it only with auto-publishing on" in:
      val teaches = LinkCheck.OpensVideo("How to play Catan", "T")
      judge.video(found, teaches, "Catan").map(l => (l.status, l.confident)) shouldBe Some((GuideStatus.Review, true))
      autoJudge.video(found, teaches, "Catan").map(_.status) shouldBe Some(GuideStatus.Live)

    "wait for review when its title doesn't, or isn't known" in:
      videoStatus(LinkCheck.OpensVideo("Catan", "T")) shouldBe Some(GuideStatus.Review)
      videoStatus(LinkCheck.Blocked) shouldBe Some(GuideStatus.Review)

    "be dropped when it doesn't open" in:
      videoStatus(LinkCheck.Broken) shouldBe None

    "be dropped when it comes from a blocked channel, however it is spelt" in:
      val blocking = GuideJudge(Nil, blockedChannels = List("The Rulebook Explainer"))
      blocking.video(
        found,
        LinkCheck.OpensVideo("How to play Catan", " the rulebook explainer "),
        "Catan"
      ) shouldBe None
      blocking.video(found, LinkCheck.OpensVideo("How to play Catan", "Teacher"), "Catan") should not be empty

    "be stored at its plain YouTube address" in:
      val tracked = FoundVideo("https://youtube.com/watch?noredirect=1&v=HGnwIlCn0EQ&pp=0gcJ", seen = true)
      val link = judge.video(tracked, LinkCheck.OpensVideo("How to play Dominion", "T"), "Dominion")
      link.map(l => (l.url, l.foundUrl)) shouldBe
        Some(("https://www.youtube.com/watch?v=HGnwIlCn0EQ", Some("https://www.youtube.com/watch?v=HGnwIlCn0EQ")))

  "GuideStatus" should:
    "hold back a link whose status was mistyped" in:
      GuideStatus.fromDbKey("pined") shouldBe GuideStatus.Review
      GuideStatus.fromDbKey(" Pinned ") shouldBe GuideStatus.Pinned
