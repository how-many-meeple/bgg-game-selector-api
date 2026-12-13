package bgg.bggapi

import bgg.domain.{GameData, SearchHit}

import java.text.Normalizer

/** Orders BGG search results, which arrive roughly alphabetically and can number in the hundreds.
  *
  * BGG's search gives no popularity, so this works in two steps: choose candidates by name alone, then order those by
  * popularity once their details have been fetched.
  */
private[bggapi] object SearchRanking:

  /** Details come from BGG 20 games at a time, so a search nobody has made before costs three extra requests. */
  val CandidateLimit = 60
  val ResultLimit = 20

  private val LeadingArticles = Set("the", "a", "an")

  // Best match first: the declaration order is the ranking order.
  private enum TitleMatch:
    case Exact, StartsWithQuery, ContainsQuery, Other

  def candidates(query: String, hits: List[SearchHit]): List[SearchHit] =
    val queryWords = titleWords(query)
    hits
      .map(hit => hit -> titleWords(hit.name))
      .sortBy((_, words) => (titleMatch(queryWords, words).ordinal, words.size))
      .map((hit, _) => hit)
      .distinctBy(_.id)
      .take(CandidateLimit)

  def rank(query: String, hits: List[SearchHit], games: List[GameData]): List[GameData] =
    val queryWords = titleWords(query)
    // A game's own name is its main title; a hit may instead have matched an alternate one. Alternate
    // matches lead only when no main title fits: "Cluedo" must find Clue, but "Risk" is not Spill and Spell.
    val mainMatches = games.filter(game => titleWords(game.name) == queryWords).map(_.id).toSet
    val leading =
      if mainMatches.nonEmpty then mainMatches
      else hits.filter(hit => titleWords(hit.name) == queryWords).map(_.id).toSet
    games
      .sortBy(game => (!leading.contains(game.id), -game.usersRated.getOrElse(0)))
      .take(ResultLimit)

  private def titleMatch(query: List[String], title: List[String]): TitleMatch =
    if title == query then TitleMatch.Exact
    else if title.startsWith(query) then TitleMatch.StartsWithQuery
    else if title.containsSlice(query) then TitleMatch.ContainsQuery
    else TitleMatch.Other

  private def titleWords(title: String): List[String] =
    val words = Normalizer
      .normalize(title, Normalizer.Form.NFD)
      .replaceAll("[\\p{M}'’]", "")
      .toLowerCase
      .split("[^\\p{L}\\p{N}]+")
      .toList
      .filter(_.nonEmpty)
    words match
      case article :: rest if rest.nonEmpty && LeadingArticles.contains(article) => rest
      case _                                                                     => words
