package bgg.guides

import bgg.domain.GameId

import java.time.Instant

// What may be done with a link. The names are stored, and edited by hand in the table.
enum GuideStatus(val dbKey: String):
  // Published: set by a person, or by the crawler when it is sure and auto-publishing is on.
  case Live extends GuideStatus("live")
  // Approved or entered by a person: published, and never replaced by the crawler.
  case Pinned extends GuideStatus("pinned")
  // Waiting for a person to pin or reject it; not published.
  case Review extends GuideStatus("review")
  // Refused by a person: never published, and never offered again.
  case Rejected extends GuideStatus("rejected")

  def isPublished: Boolean = this == Live || this == Pinned

object GuideStatus:
  // A mistyped status must not publish a link, so anything unknown waits for review.
  def fromDbKey(key: String): GuideStatus = values.find(_.dbKey == key.trim.toLowerCase).getOrElse(Review)

/** A link to a rulebook or video.
  *
  * @param source
  *   who it comes from: a video's channel, or the kind of site holding a rulebook
  * @param detail
  *   a video's title, or a rulebook's edition where known
  * @param confident
  *   whether the crawler was sure of it: what it would publish by itself with auto-publishing on
  * @param foundUrl
  *   the address as the crawler found it, so a reviewer's correction of url shows it was wrong first time
  */
case class GuideLink(
    url: String,
    status: GuideStatus,
    source: Option[String] = None,
    detail: Option[String] = None,
    confident: Boolean = false,
    foundUrl: Option[String] = None
):
  /** Reviewed, and published at the address the crawler found. */
  def rightFirstTime: Boolean =
    status.isPublished && foundUrl.exists(found => WebAddress.key(found) == WebAddress.key(url))

/** What is known of one game's guides.
  *
  * @param searchedAt
  *   when the last search started; counts towards the daily limit
  * @param nextSearchAt
  *   when the crawler may search again
  * @param costUsd
  *   estimated cost of the last search
  * @param playCard
  *   the reminder card made from the rulebook, kept apart from searches: it has its own limit and costs
  */
case class GuideRecord(
    gameId: GameId,
    name: String,
    rulebook: Option[GuideLink],
    video: Option[GuideLink],
    searchedAt: Instant,
    nextSearchAt: Instant,
    costUsd: BigDecimal = 0,
    playCard: Option[PlayCardState] = None
)
