package bgg.guides

/** Of what a person has reviewed, how much the crawler got right first time. */
case class Tally(reviewed: Int, rightFirstTime: Int)

/** How often the crawler is right first time, to judge when its links could be published without review.
  *
  * Counts only what a person has decided: a link published at the address the crawler found is right; one whose address
  * was corrected, or that was rejected, is wrong. A card is right when published as Claude wrote it. Anything waiting
  * for review, or added by hand, doesn't count. Links are split by whether the crawler was sure of them, since only
  * those would be published by themselves.
  *
  * With auto-publishing on, links it was sure of are published unreviewed and so count as right: read the tally from
  * runs with it off.
  */
case class ReviewTally(sure: Tally, unsure: Tally, cards: Tally)

object ReviewTally:
  def of(records: List[GuideRecord]): ReviewTally =
    val links = records
      .flatMap(record => List(record.rulebook, record.video).flatten)
      .filter(link => link.foundUrl.isDefined && link.status != GuideStatus.Review)
    val cards = records.flatMap(_.playCard).collect {
      case made: PlayCardState.Made if made.firstDraft.isDefined && made.status != GuideStatus.Review => made
    }
    ReviewTally(
      sure = linkTally(links.filter(_.confident)),
      unsure = linkTally(links.filterNot(_.confident)),
      cards = Tally(cards.size, cards.count(made => made.status.isPublished && made.firstDraft.contains(made.card)))
    )

  private def linkTally(links: List[GuideLink]): Tally = Tally(links.size, links.count(_.rightFirstTime))
