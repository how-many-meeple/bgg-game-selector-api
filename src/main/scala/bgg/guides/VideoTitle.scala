package bgg.guides

import java.text.Normalizer

// Judges from a title whether a video teaches a game. BGG's own "instructional" category isn't
// enough: it also holds painted miniatures, box inserts and single turns.
private[guides] object VideoTitle:
  private val Teaches =
    ("\\bhow to (\\w+ ){0,3}play\\b|\\blearn (how )?to play\\b|\\bteach\\b|\\btutorial\\b|" +
      "\\brules (explained|explanation|overview)\\b|\\brules$").r
  private val TeachesSomethingElse =
    ("\\b(reviews?|play ?through|unboxing|turns?|bga|board game arena|digital|steam|app|insert|painted|" +
      "trailer|multiplayer rules|strategy|expansions?|packs?|promos?)\\b").r
  // A spin-off or special edition is another game: "Azul Mini", "Patchwork Christmas Edition".
  private val SpinOff = "\\b(mini|junior|jr|kids|christmas|holiday|travel|legacy|duel|big box)\\b".r
  private val SoloOnly = "\\b(solo|automa)\\b".r
  private val NamesEdition = "\\b(expansion|edition)\\b".r

  def teaches(title: String, gameName: String): Boolean =
    // "King of Tokyo + Mindbug": a lesson in more than the game.
    val addsGames = title.contains('+') && !gameName.contains('+')
    val words = s" ${normalise(title)} "
    names(gameName).find(name => words.contains(s" $name ")).exists { name =>
      // Looked for outside the game's own name, which may hold any of these words.
      val rest = words.replace(s" $name ", " ").trim
      !addsGames && Teaches.findFirstIn(rest).isDefined && TeachesSomethingElse.findFirstIn(rest).isEmpty &&
      SpinOff.findFirstIn(rest).isEmpty &&
      (SoloOnly.findFirstIn(rest).isEmpty || rest.contains("multiplayer"))
    }

  // "SETI: Search for Extraterrestrial Intelligence" is usually just "SETI", but what follows the
  // colon of "Wingspan: European Expansion" or "Mansions of Madness: Second Edition" matters.
  private def names(gameName: String): List[String] =
    val full = normalise(gameName)
    val short = if NamesEdition.findFirstIn(full).isDefined then "" else normalise(gameName.takeWhile(_ != ':'))
    List(full, short).filter(_.nonEmpty).distinct

  private def normalise(text: String): String =
    Normalizer
      .normalize(text.replace("&", " and ").replaceAll("['’]", ""), Normalizer.Form.NFD)
      .replaceAll("\\p{M}", "")
      .toLowerCase
      .replaceAll("[^\\p{L}\\p{N}]+", " ")
      .trim
