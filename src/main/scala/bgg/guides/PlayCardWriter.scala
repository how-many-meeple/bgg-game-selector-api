package bgg.guides

import bgg.domain.GameId

case class CardRequest(gameId: GameId, name: String, rulebookUrl: String)

enum CardResult:
  def gameId: GameId
  def costUsd: BigDecimal

  case Written(gameId: GameId, card: PlayCard, costUsd: BigDecimal)
  // Refused, cut short, unreadable, or the rulebook couldn't be read. It may still have cost something.
  case NotWritten(gameId: GameId, reason: String, costUsd: BigDecimal)

enum BatchProgress:
  case Working
  case Ended(results: List[CardResult])

enum CardWriterFailure:
  // Nothing can be sent or read now: no credit, a bad key, or the service is down.
  case Unavailable(reason: String)

/** Writes play cards in batches: slower than asking directly, but half the price. */
trait PlayCardWriter:
  def submit(requests: List[CardRequest]): Either[CardWriterFailure, BatchId]
  def progress(batch: BatchId): Either[CardWriterFailure, BatchProgress]
