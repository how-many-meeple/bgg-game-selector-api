package bgg.cache

import bgg.domain.PlayData

// How many plays BGG last said a player has, and how far short of that the cache fell after the
// last full scan (plays the parser skips, say). Plays are kept indefinitely and refreshed only by
// fetching new ones, so a gap that has moved since means cached plays were lost, or plays were
// deleted on BGG: either way, time for a full scan.
case class PlaysTally(bggTotal: Int, gapAtFullScan: Option[Int]):
  def drifted(cached: Int): Boolean = bggTotal - cached != gapAtFullScan.getOrElse(0)

trait PlaysCache:
  def save(username: String, plays: List[PlayData]): Unit
  def load(username: String): Option[List[PlayData]]
  def isFresh(username: String, maxAgeSeconds: Long): Boolean
  def append(username: String, plays: List[PlayData]): Unit
  def maxPlayId(username: String): Option[Int]
  def touch(username: String): Unit
  def clear(username: String): Unit
  def tally(username: String): Option[PlaysTally]
  def recordBggTotal(username: String, total: Int): Unit
  def recordFullScanGap(username: String, gap: Int): Unit

class NoOpPlaysCache extends PlaysCache:
  def save(username: String, plays: List[PlayData]): Unit = ()
  def load(username: String): Option[List[PlayData]] = None
  def isFresh(username: String, maxAgeSeconds: Long): Boolean = false
  def append(username: String, plays: List[PlayData]): Unit = ()
  def maxPlayId(username: String): Option[Int] = None
  def touch(username: String): Unit = ()
  def clear(username: String): Unit = ()
  def tally(username: String): Option[PlaysTally] = None
  def recordBggTotal(username: String, total: Int): Unit = ()
  def recordFullScanGap(username: String, gap: Int): Unit = ()
