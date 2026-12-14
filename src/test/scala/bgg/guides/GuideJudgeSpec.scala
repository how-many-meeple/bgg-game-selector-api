package bgg.guides

import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

class GuideJudgeSpec extends AnyWordSpec with Matchers:

  private val judge = GuideJudge(List("publisher.com"))
  private val good =
    FoundRulebook("https://publisher.com/r.pdf", "publisher", EditionMatch.ThisEdition, None, seen = true)

  private def status(found: FoundRulebook, check: LinkCheck = LinkCheck.Opens): Option[GuideStatus] =
    judge.rulebook(found, check).map(_.status)

  "A rulebook" should:
    "be published from a trusted site, even one that blocks scripts" in:
      status(good) shouldBe Some(GuideStatus.Live)
      status(good, LinkCheck.Blocked) shouldBe Some(GuideStatus.Live)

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

    "be published when its title says it teaches the game" in:
      videoStatus(LinkCheck.OpensVideo("How to play Catan", "T")) shouldBe Some(GuideStatus.Live)

    "wait for review when its title doesn't, or isn't known" in:
      videoStatus(LinkCheck.OpensVideo("Catan", "T")) shouldBe Some(GuideStatus.Review)
      videoStatus(LinkCheck.Blocked) shouldBe Some(GuideStatus.Review)

    "be dropped when it doesn't open" in:
      videoStatus(LinkCheck.Broken) shouldBe None

  "GuideStatus" should:
    "hold back a link whose status was mistyped" in:
      GuideStatus.fromDbKey("pined") shouldBe GuideStatus.Review
      GuideStatus.fromDbKey(" Pinned ") shouldBe GuideStatus.Pinned
