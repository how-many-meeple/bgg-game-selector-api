package bgg.guides

import bgg.domain.GameId

import scala.collection.concurrent.TrieMap

trait GuideStore:
  /** None when there is no record, or it can't be read: a page without links beats a failed page. */
  def load(id: GameId): Option[GuideRecord]

  /** Throws when the records can't be read. The crawler must not mistake that for "nothing searched yet", or it would
    * pay for every search again.
    */
  def loadAll(): List[GuideRecord]

  /** Throws when the record can't be written, for the same reason. */
  def save(record: GuideRecord): Unit

// For local development and tests.
class MemoryGuideStore extends GuideStore:
  private val records = TrieMap.empty[GameId, GuideRecord]
  def load(id: GameId): Option[GuideRecord] = records.get(id)
  def loadAll(): List[GuideRecord] = records.values.toList
  def save(record: GuideRecord): Unit = records.update(record.gameId, record)
