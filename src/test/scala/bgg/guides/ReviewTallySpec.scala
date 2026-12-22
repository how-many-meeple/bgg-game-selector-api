package bgg.guides

import bgg.TestFixtures.testCard
import bgg.domain.GameId
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

import java.time.Instant

class ReviewTallySpec extends AnyWordSpec with Matchers:

  private val url = "https://publisher.com/r.pdf"
  private val video = "https://www.youtube.com/watch?v=aaaaaaaaaaa"

  private def found(status: GuideStatus, confident: Boolean, at: String = url, foundAt: String = url) =
    GuideLink(at, status, confident = confident, foundUrl = Some(foundAt))

  private def record(
      rulebook: Option[GuideLink] = None,
      videoLink: Option[GuideLink] = None,
      card: Option[PlayCardState] = None
  ) =
    GuideRecord(GameId(1), "Catan", rulebook, videoLink, Instant.EPOCH, Instant.EPOCH, playCard = card)

  private def made(status: GuideStatus, edited: Boolean) =
    PlayCardState.Made(
      url,
      Instant.EPOCH,
      if edited then testCard.copy(goal = "Corrected") else testCard,
      status,
      0,
      firstDraft = Some(testCard)
    )

  "ReviewTally" should:
    "count a link published at the address found as right first time" in:
      val tally = ReviewTally.of(List(record(rulebook = Some(found(GuideStatus.Pinned, confident = true)))))
      tally.sure shouldBe Tally(reviewed = 1, rightFirstTime = 1)

    "count a corrected or rejected link as wrong" in:
      val tally = ReviewTally.of(
        List(
          record(rulebook = Some(found(GuideStatus.Live, confident = true, at = "https://publisher.com/v2.pdf"))),
          record(rulebook = Some(found(GuideStatus.Rejected, confident = true)))
        )
      )
      tally.sure shouldBe Tally(reviewed = 2, rightFirstTime = 0)

    "split links by whether the crawler was sure" in:
      val tally = ReviewTally.of(
        List(
          record(
            rulebook = Some(found(GuideStatus.Pinned, confident = true)),
            videoLink = Some(found(GuideStatus.Pinned, confident = false, at = video, foundAt = video))
          )
        )
      )
      tally.sure shouldBe Tally(1, 1)
      tally.unsure shouldBe Tally(1, 1)

    "leave out links waiting for review, and links added by hand" in:
      val tally = ReviewTally.of(
        List(
          record(rulebook = Some(found(GuideStatus.Review, confident = true))),
          record(rulebook = Some(GuideLink(url, GuideStatus.Pinned)))
        )
      )
      tally shouldBe ReviewTally(Tally(0, 0), Tally(0, 0), Tally(0, 0))

    "count a card as right only when published as written" in:
      val tally = ReviewTally.of(
        List(
          record(card = Some(made(GuideStatus.Live, edited = false))),
          record(card = Some(made(GuideStatus.Pinned, edited = true))),
          record(card = Some(made(GuideStatus.Rejected, edited = false))),
          record(card = Some(made(GuideStatus.Review, edited = false)))
        )
      )
      tally.cards shouldBe Tally(reviewed = 3, rightFirstTime = 1)
