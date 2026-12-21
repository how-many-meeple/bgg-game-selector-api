package bgg.guides

import io.circe.derivation.{Configuration, ConfiguredCodec}

import java.time.Instant

private given Configuration = Configuration.default.withSnakeCaseMemberNames

/** One line of a play card, with the rulebook page it comes from (1 = the PDF's first page). */
case class CardLine(text: String, page: Int) derives ConfiguredCodec

case class CardPhase(name: String, steps: List[CardLine]) derives ConfiguredCodec

/** A reminder of how a game plays, for people who have learned it, made from its rulebook.
  *
  * @param uncertain
  *   what the rulebook left unclear; for whoever reviews the card, not for players
  */
case class PlayCard(
    edition: String,
    players: String,
    goal: String,
    gameEnd: CardLine,
    setup: List[CardLine],
    turnSummary: String,
    phases: List[CardPhase],
    scoring: List[CardLine],
    oftenForgotten: List[CardLine],
    uncertain: List[String]
) derives ConfiguredCodec

opaque type BatchId = String

object BatchId:
  def apply(value: String): BatchId = value
  extension (id: BatchId) def value: String = id

/** Where a game's play card has got to. Each state names the rulebook it was, or is being, made from, so a card is made
  * again when the published rulebook changes.
  */
enum PlayCardState:
  def rulebookUrl: String
  // Counts towards the daily limit.
  def requestedAt: Instant

  // Sent to Claude in a batch, which may take up to a day.
  case Requested(rulebookUrl: String, requestedAt: Instant, batch: BatchId)

  // Published only once a person sets status to live or pinned. firstDraft is the card as Claude
  // wrote it, kept so a reviewer's corrections to card show it was wrong first time.
  case Made(
      rulebookUrl: String,
      requestedAt: Instant,
      card: PlayCard,
      status: GuideStatus,
      costUsd: BigDecimal,
      firstDraft: Option[PlayCard] = None
  )

  case Failed(rulebookUrl: String, requestedAt: Instant, reason: String, costUsd: BigDecimal)
