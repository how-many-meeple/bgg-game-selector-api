package bgg.cache

import bgg.domain.PlayData

import java.time.Instant
import scala.collection.mutable

// In-memory stand-ins for the external caches, for tests.

class MemoryPlaysCache(fresh: Boolean = false) extends PlaysCache:
  val store: mutable.Map[String, List[PlayData]] = mutable.Map.empty
  def save(username: String, plays: List[PlayData]): Unit = store(username) = plays
  def load(username: String): Option[List[PlayData]] = store.get(username)
  def isFresh(username: String, maxAgeSeconds: Long): Boolean = fresh && store.contains(username)
  def append(username: String, plays: List[PlayData]): Unit =
    store(username) = store.getOrElse(username, Nil) ++ plays
  def maxPlayId(username: String): Option[Int] = store.get(username).flatMap(_.map(_.playId).maxOption)
  def touch(username: String): Unit = ()
  val totals: mutable.Map[String, Int] = mutable.Map.empty
  val gaps: mutable.Map[String, Int] = mutable.Map.empty
  def clear(username: String): Unit =
    store.remove(username): Unit
    totals.remove(username): Unit
    gaps.remove(username): Unit
  def tally(username: String): Option[PlaysTally] =
    totals.get(username).map(PlaysTally(_, gaps.get(username)))
  def recordBggTotal(username: String, total: Int): Unit = totals(username) = total
  def recordFullScanGap(username: String, gap: Int): Unit = gaps(username) = gap

class MemoryRequestCache extends RequestCache:
  val store: mutable.Map[String, String] = mutable.Map.empty
  def load[T: io.circe.Decoder](key: String): Option[T] =
    store.get(key).flatMap(json => io.circe.parser.decode[T](json).toOption)
  def save[T: io.circe.Encoder](key: String, value: T, ttlSeconds: Long, now: Instant): Unit =
    store(key) = io.circe.syntax.EncoderOps(value).asJson.noSpaces
