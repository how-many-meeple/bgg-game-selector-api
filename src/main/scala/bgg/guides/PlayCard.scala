package bgg.guides

import io.circe.derivation.{Configuration, ConfiguredCodec}

import java.time.Instant

private given Configuration = Configuration.default.withSnakeCaseMemberNames

/** One line of a play card, with the rulebook page it comes from (1 = the PDF's first page). */
case class CardLine(text: String, page: Int) derives ConfiguredCodec

/** One step of a sequence. Empty text fields and lists mean none; page 0 means unknown.
  *
  * @param who
  *   who acts, as the rulebook names them: "each player", "attacker", "A then H"
  * @param condition
  *   when it applies or how: "skipped on round 1", "if applicable", "in any order"
  * @param details
  *   sub-steps in order, or an option's add-ons ("Optional: discard 1 card to move 1 more")
  * @param expands
  *   names of other sequences that spell this step out, shown under it
  */
case class CardStep(
    text: String,
    who: String,
    condition: String,
    optional: Boolean,
    page: Int,
    details: List[CardLine],
    expands: List[String]
) derives ConfiguredCodec

/** A run of steps: a round, a turn, a phase, combat.
  *
  * @param appliesTo
  *   when this sequence is used, if not always: "chapters 3 and 4", "2 players", "with the expansion"
  * @param order
  *   "in_order", "any_order", or "choose": pick from the steps as options
  * @param choose
  *   with order "choose", how many: "up to 1", "exactly 2"
  */
case class CardSequence(name: String, appliesTo: String, order: String, choose: String, steps: List[CardStep])
    derives ConfiguredCodec

/** A rule, or a symbol's meaning: a name, and one line on it. */
case class CardEntry(name: String, text: String, page: Int) derives ConfiguredCodec

/** A reference for a game, for people who have learned it, made from its rulebook: the turn order, the rules needed
  * mid-game, and what its symbols mean, as far as the rulebook gives them.
  *
  * @param uncertain
  *   what the rulebook left unclear; for whoever reviews the card, not for players
  */
case class PlayCard(
    edition: String,
    players: String,
    goal: String,
    gameEnd: CardLine,
    turnSummary: String,
    sequences: List[CardSequence],
    rules: List[CardEntry],
    symbols: List[CardEntry],
    setup: List[CardLine],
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
