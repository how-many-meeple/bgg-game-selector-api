package bgg.bggapi

import bgg.TestFixtures
import bgg.domain.{GameData, GameId, SearchHit}
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

class SearchRankingSpec extends AnyWordSpec with Matchers:

  private def hits(names: String*): List[SearchHit] =
    names.toList.zipWithIndex.map((name, index) => SearchHit(GameId(index + 1), name))

  private def candidateNames(query: String, names: String*): List[String] =
    val found = hits(names*)
    SearchRanking.candidates(query, found).flatMap(hit => found.find(_.id == hit.id)).map(_.name)

  private def game(id: Int, name: String, usersRated: Option[Int]): GameData =
    TestFixtures.testGame(id, name).copy(usersRated = usersRated)

  "candidates" should:
    "put exact titles first, then titles starting with the query, then containing it, then the rest" in:
      candidateNames("Clue", "10 Clues", "The Classic Clue Game", "Clue Junior", "Clue") shouldBe
        List("Clue", "Clue Junior", "The Classic Clue Game", "10 Clues")

    "ignore case, accents, punctuation and a leading article when matching" in:
      candidateNames("orleans", "Orleans Stories", "The Orléans!") shouldBe List("The Orléans!", "Orleans Stories")

    "match titles in other alphabets" in:
      candidateNames("Катан", "Игра Катан", "Катан") shouldBe List("Катан", "Игра Катан")

    "keep a title that is only an article" in:
      candidateNames("The", "Them", "The") shouldBe List("The", "Them")

    "put shorter titles first when they match equally well" in:
      candidateNames("Catan", "Catan Dice Game Deluxe", "Catan Junior") shouldBe
        List("Catan Junior", "Catan Dice Game Deluxe")

    "keep an exact title that BGG lists beyond the candidate limit" in:
      val found = hits((1 to 200).map(i => s"Expansion $i for Risk")*) :+ SearchHit(GameId(181), "Risk")

      val candidates = SearchRanking.candidates("Risk", found)

      candidates should have size SearchRanking.CandidateLimit
      candidates.head.id shouldBe GameId(181)

    "list a game once when BGG returns it under several names" in:
      val found = List(SearchHit(GameId(1), "Cluedo Classic"), SearchHit(GameId(1), "Cluedo"))

      SearchRanking.candidates("Cluedo", found) shouldBe List(SearchHit(GameId(1), "Cluedo"))

  "rank" should:
    "put exact titles before more popular games" in:
      val games = List(game(1, "Lost Cities", Some(50000)), game(2, "Cities", Some(5000)))

      SearchRanking.rank("Cities", hits("Lost Cities", "Cities"), games).map(_.name) shouldBe
        List("Cities", "Lost Cities")

    "order the remaining games by number of ratings, with unrated games last" in:
      val games = List(game(1, "Risk A", None), game(2, "Risk B", Some(10)), game(3, "Risk C", Some(900)))

      SearchRanking.rank("Risk", hits("Risk A", "Risk B", "Risk C"), games).map(_.name) shouldBe
        List("Risk C", "Risk B", "Risk A")

    "rank an alternate-title match by popularity when another game has that main title" in:
      val games = List(
        game(1, "Spill and Spell", Some(163)),
        game(2, "Risk Legacy", Some(9000)),
        game(3, "Risk", Some(39000))
      )

      SearchRanking.rank("Risk", hits("Risk", "Risk Legacy", "Risk"), games).map(_.name) shouldBe
        List("Risk", "Risk Legacy", "Spill and Spell")

    "put an alternate-title match first when no game has that main title" in:
      val games = List(game(1, "Clue: Harry Potter", Some(90000)), game(2, "Clue", Some(20000)))

      SearchRanking.rank("Cluedo", hits("Cluedo: Harry Potter", "Cluedo"), games).map(_.name) shouldBe
        List("Clue", "Clue: Harry Potter")

    "return at most the result limit" in:
      val names = (1 to 60).map(i => s"Game $i")
      val games = names.zipWithIndex.map((name, index) => game(index + 1, name, Some(index))).toList

      SearchRanking.rank("Game", hits(names*), games) should have size SearchRanking.ResultLimit
