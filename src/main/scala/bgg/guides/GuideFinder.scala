package bgg.guides

import bgg.domain.GameData

enum EditionMatch(val key: String):
  case ThisEdition extends EditionMatch("this_edition")
  case Unsure extends EditionMatch("unsure")
  case DifferentEdition extends EditionMatch("different_edition")

object EditionMatch:
  def fromKey(key: String): EditionMatch = values.find(_.key == key).getOrElse(Unsure)

// seen: the address was in a search result, so wasn't made up.
case class FoundRulebook(
    url: String,
    source: String,
    edition: EditionMatch,
    editionDetail: Option[String],
    seen: Boolean
)
case class FoundVideo(url: String, seen: Boolean)

case class FoundGuides(rulebook: Option[FoundRulebook], video: Option[FoundVideo], costUsd: BigDecimal)

enum VideoNeed:
  case Wanted, AlreadyFound

/** @param avoid
  *   addresses that don't open, or that a person has rejected
  */
case class GuideSearch(game: GameData, video: VideoNeed, avoid: List[String])

enum GuideSearchFailure:
  // Nothing more can be searched now: no credit, a bad key, or the service is down.
  case Unavailable(reason: String)
  // This search went wrong, though it may have cost something; others may work.
  case NoAnswer(reason: String, costUsd: BigDecimal)

trait GuideFinder:
  def find(search: GuideSearch): Either[GuideSearchFailure, FoundGuides]
