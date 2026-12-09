package bgg.cache

import bgg.domain.{GameData, GameId}

import java.time.Instant

trait GameCache:
  // Writes only when the game is not cached yet, so concurrent fetches never clobber each other.
  def save(game: GameData, now: Instant): Unit
  // Overwrites any cached entry, e.g. to upgrade one cached before a field existed.
  def replace(game: GameData, now: Instant): Unit
  def load(id: GameId): Option[GameData]
  def loadBatch(ids: List[GameId]): List[GameData] = ids.flatMap(load)
  def evictExpired(): Unit
