package bgg.bggapi

import bgg.domain.{Fail, GameData, GameId}

// A video BGG lists for a game, as its uploader described it.
case class BggVideo(title: String, category: String, language: String, url: String)

case class GameWithVideos(game: GameData, videos: List[BggVideo])

trait VideoSource:
  // The game with the newest 15 of its videos: BGG gives no more, and no way to page through them.
  def fetchGameWithVideos(id: GameId): Either[Fail, GameWithVideos]
