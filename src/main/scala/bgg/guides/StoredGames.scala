package bgg.guides

import bgg.domain.GameId
import io.circe.Decoder

// Only what the crawler orders by, so a whole table of games stays small in memory.
case class StoredGame(id: GameId, name: String, usersRated: Int)

object StoredGame:
  given Decoder[StoredGame] = Decoder.instance { c =>
    for
      id <- c.downField("id").as[GameId]
      name <- c.downField("name").as[String]
      usersRated <- c.downField("stats").downField("usersrated").as[Option[Int]]
    yield StoredGame(id, name, usersRated.getOrElse(0))
  }

// The games players have looked up, which are the ones worth finding guides for.
trait StoredGames:
  def all(): List[StoredGame]
