package bgg.guides

import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

// Most of these are titles BGG and YouTube really give.
class VideoTitleSpec extends AnyWordSpec with Matchers:

  private val lessons = List(
    "7 Wonders" -> "How to Play 7 Wonders | Complete Rules Tutorial & Beginner’s Guide",
    "Wingspan" -> "How to Teach Wingspan",
    "Mansions of Madness" -> "How To Setup And Play Mansions of Madness",
    "Container" -> "All the Games with Steph: Container - Teach",
    "dnup" -> "dnup | Card Game | Rules",
    "Wingspan: European Expansion" -> "How to Play Wingspan: European Expansion Solo and Multiplayer",
    "War of the Ring: Second Edition" -> "How to Play War of the Ring: Second Edition in 28 Minutes",
    "SETI: Search for Extraterrestrial Intelligence" -> "SETI - How to Play",
    "Race for the Galaxy" -> "Race for the Galaxy - The Rules and Gameplay Tutorial",
    "Orléans" -> "Learn to play Orleans",
    "Digital Turn" -> "How to play Digital Turn",
    "7 Wonders Duel" -> "7 Wonders Duel - How To Play",
    "Patchwork" -> "How to Play Patchwork Board Game (An Uwe Rosenberg Game)",
    "King of Tokyo" -> "How to Play King of Tokyo in 3 Minutes - The Rules Girl"
  )

  private val others = List(
    "Mansions of Madness" -> "DIY Foam Core Box Insert for Mansions of Madness 1st Edition",
    "Mansions of Madness: Second Edition" -> "Mansions of Madness Second Edition",
    "War of the Ring" -> "How Multiplayer Rules Work in War of the Ring",
    "Rafter Five" -> "Rafter Five | Solo Board Game PaRTy!!! (Playthrough and Review/ Tutorial, yup!)",
    "7 Wonders: Leaders" -> "How to play on BGA",
    "Wingspan: European Expansion" -> "How to play Wingspan",
    "Wingspan" -> "How to play Wingspan solo",
    "Azul" -> "How to play Catan",
    "Azul" -> "How to Play Azul Mini in 5 minutes",
    "Patchwork" -> "How to Play Patchwork Christmas Edition",
    "7 Wonders" -> "How to play 7 Wonders Duel",
    "King of Tokyo" -> "How to play King of Tokyo + Mindbug + Even More Wicked + 5 Monster Packs",
    "Catan" -> "How to play Catan with the Seafarers expansion",
    "Catan" -> "Catan speluitleg (nieuwe editie): alle spelregels uitgelegd"
  )

  "VideoTitle.teaches" should:
    lessons.foreach((game, title) => s"accept '$title'" in (VideoTitle.teaches(title, game) shouldBe true))
    others.foreach((game, title) => s"refuse '$title' for $game" in (VideoTitle.teaches(title, game) shouldBe false))
