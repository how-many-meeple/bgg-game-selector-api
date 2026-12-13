package bgg.bggapi

import bgg.domain.{CollectionItem, Fail, GameData, GameId, PlayData, PlaysPage, SearchHit}

trait BggClient:
  def fetchGamesByIds(ids: List[GameId]): Either[Fail, List[GameData]]
  def fetchCollection(username: String, retries: Int = 6): Either[Fail, List[CollectionItem]]
  def fetchGeeklist(listId: String): Either[Fail, List[GameId]]
  def fetchHotGames(): Either[Fail, List[GameId]]
  // Titles only, in BGG's roughly alphabetical order: BGG's search gives no popularity.
  def searchGames(query: String): Either[Fail, List[SearchHit]]
  def fetchPlays(username: String, page: Int): Either[Fail, List[PlayData]]
  // As fetchPlays, with BGG's count of all the player's plays where the client reads it.
  def fetchPlaysPage(username: String, page: Int): Either[Fail, PlaysPage] =
    fetchPlays(username, page).map(PlaysPage(_, None))
