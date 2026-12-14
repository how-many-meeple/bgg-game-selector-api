package bgg.bggapi

import bgg.domain.{GameData, GameId, PlayData, PlayPlayer, PlayerSuggestion, PlaysPage, SearchHit}

import scala.util.matching.Regex
import scala.xml.parsing.XhtmlEntities
import scala.xml.{Node, NodeSeq}

// Parses BGG XML API v2 /thing responses into GameData
private[bggapi] object XmlParser:

  def parseSearchHits(xml: scala.xml.Elem): List[SearchHit] =
    (xml \ "item").toList.flatMap { item =>
      for
        id <- (item \ "@id").headOption.flatMap(_.text.toIntOption)
        name <- (item \ "name" \ "@value").headOption
      yield SearchHit(GameId(id), name.text)
    }

  def parseThings(xml: scala.xml.Elem): List[GameData] =
    (xml \ "item").toList.flatMap(parseItem)

  def parseGameWithVideos(xml: scala.xml.Elem): Option[GameWithVideos] =
    (xml \ "item").headOption.flatMap { item =>
      parseItem(item).map(GameWithVideos(_, (item \ "videos" \ "video").toList.map(parseVideo)))
    }

  private def parseVideo(video: Node): BggVideo =
    BggVideo(
      title = (video \ "@title").text,
      category = (video \ "@category").text,
      language = (video \ "@language").text,
      url = (video \ "@link").text
    )

  private def parseItem(item: Node): Option[GameData] =
    val idOpt = (item \ "@id").headOption.map(_.text.toInt)
    idOpt.map { id =>
      val name = (item \ "name")
        .find(n => (n \ "@type").text == "primary")
        .map(n => (n \ "@value").text)
        .getOrElse("")
      val yearPublished = intAttr(item \ "yearpublished", "@value")
      val minPlayers = intAttr(item \ "minplayers", "@value")
      val maxPlayers = intAttr(item \ "maxplayers", "@value")
      val minPlayTime = intAttr(item \ "minplaytime", "@value")
      val maxPlayTime = intAttr(item \ "maxplaytime", "@value")
      val playTime = intAttr(item \ "playingtime", "@value")
      val expansion = (item \ "@type").text == "boardgameexpansion"
      val mechanics = attrValues(item \ "link", "boardgamemechanic")
      val categories = attrValues(item \ "link", "boardgamecategory")
      val expands = expandedBaseGames(item \ "link")
      val expansionIds = ownExpansions(item \ "link")
      val suggestions = parsePollSuggestions(item)

      val stats = (item \ "statistics" \ "ratings").headOption
      val ratingAvg = stats.flatMap(s => doubleAttr(s \ "average", "@value"))
      val ratingWeight = stats.flatMap(s => doubleAttr(s \ "averageweight", "@value"))
      val usersRated = stats.flatMap(s => intAttr(s \ "usersrated", "@value"))
      val image = (item \ "image").headOption.map(_.text.trim).filter(_.nonEmpty)
      val thumbnail = (item \ "thumbnail").headOption.map(_.text.trim).filter(_.nonEmpty)

      GameData(
        id = GameId(id),
        name = name,
        yearPublished = yearPublished,
        minPlayers = minPlayers,
        maxPlayers = maxPlayers,
        minPlayingTime = minPlayTime,
        maxPlayingTime = maxPlayTime,
        playingTime = playTime,
        ratingAverage = ratingAvg,
        ratingAverageWeight = ratingWeight,
        expansion = expansion,
        mechanics = mechanics,
        categories = categories,
        playerSuggestions = suggestions,
        usersRated = usersRated,
        image = image,
        thumbnail = thumbnail,
        expands = expands,
        expansionIds = Some(expansionIds),
        description = parseDescription(item),
        publishers = Some(attrValues(item \ "link", "boardgamepublisher"))
      )
    }

  private def parseDescription(item: Node): Option[String] =
    (item \ "description").headOption.map(n => decodeEntities(n.text).trim).filter(_.nonEmpty)

  private val EntityPattern: Regex = "&(?:#(\\d+)|(\\w+));".r

  // BGG escapes descriptions twice, so the text of the parsed XML still holds entities such as
  // "&#10;" and "&mdash;". Anything unrecognised is left as it is.
  private def decodeEntities(text: String): String =
    EntityPattern.replaceAllIn(text, m => Regex.quoteReplacement(decodeEntity(m).getOrElse(m.matched)))

  private def decodeEntity(entity: Regex.Match): Option[String] =
    Option(entity.group(1)) match
      case Some(code) => code.toIntOption.filter(Character.isValidCodePoint).map(Character.toString)
      case None       => XhtmlEntities.entMap.get(entity.group(2)).map(_.toString)

  private def parsePollSuggestions(item: Node): List[PlayerSuggestion] =
    val poll = (item \ "poll").find(n => (n \ "@name").text == "suggested_numplayers")
    poll.toList.flatMap { p =>
      (p \ "results").toList.flatMap { results =>
        val playerCount = (results \ "@numplayers").text
        // Skip ranges like "4+" which can't be parsed as Int
        val countOpt = playerCount.toIntOption
        countOpt.map { count =>
          val votes = (results \ "result")
          def votesFor(v: String) = votes
            .find(n => (n \ "@value").text == v)
            .map(n => (n \ "@numvotes").text.toIntOption.getOrElse(0))
            .getOrElse(0)
          PlayerSuggestion(
            numericPlayerCount = count,
            best = votesFor("Best"),
            recommended = votesFor("Recommended"),
            notRecommended = votesFor("Not Recommended")
          )
        }
      }
    }

  def parsePlaysPage(xml: scala.xml.Elem): PlaysPage =
    PlaysPage(parsePlays(xml), (xml \ "@total").headOption.flatMap(_.text.toIntOption))

  def parsePlays(xml: scala.xml.Elem): List[PlayData] =
    (xml \ "play").toList.flatMap(parsePlay)

  private def parsePlay(play: Node): Option[PlayData] =
    val playId = (play \ "@id").headOption.flatMap(_.text.toIntOption)
    val item = (play \ "item").headOption
    val gameId = item.flatMap(i => (i \ "@objectid").headOption.flatMap(_.text.toIntOption))
    val gameName = item.map(i => (i \ "@name").text).getOrElse("")

    for
      pid <- playId
      gid <- gameId
    yield
      val date = (play \ "@date").text
      val quantity = (play \ "@quantity").text.toIntOption.getOrElse(1)
      val length = (play \ "@length").text.toIntOption.getOrElse(0)
      val players = (play \ "players" \ "player").toList.map { p =>
        PlayPlayer(
          username = (p \ "@username").text,
          name = (p \ "@name").text,
          score = Option((p \ "@score").text).filter(_.nonEmpty),
          win = (p \ "@win").text == "1"
        )
      }
      PlayData(
        playId = pid,
        gameId = GameId(gid),
        gameName = gameName,
        date = date,
        quantity = quantity,
        length = length,
        players = players
      )

  private def intAttr(nodes: NodeSeq, attr: String): Option[Int] =
    nodes.headOption.flatMap(n => (n \ attr).text.toIntOption)

  private def doubleAttr(nodes: NodeSeq, attr: String): Option[Double] =
    nodes.headOption.flatMap(n => (n \ attr).text.toDoubleOption)

  // On an expansion, inbound boardgameexpansion links name the base games it expands. A base
  // game's own (outbound) links list its expansions instead, so they are skipped.
  private def expandedBaseGames(links: NodeSeq): List[GameId] =
    links
      .filter(n => (n \ "@type").text == "boardgameexpansion" && (n \ "@inbound").text == "true")
      .flatMap(n => (n \ "@id").text.toIntOption)
      .map(GameId(_))
      .toList

  // A base game's outbound boardgameexpansion links list every expansion BGG knows for it.
  private def ownExpansions(links: NodeSeq): List[GameId] =
    links
      .filter(n => (n \ "@type").text == "boardgameexpansion" && (n \ "@inbound").text != "true")
      .flatMap(n => (n \ "@id").text.toIntOption)
      .map(GameId(_))
      .toList

  private def attrValues(links: NodeSeq, linkType: String): List[String] =
    links.filter(n => (n \ "@type").text == linkType).map(n => (n \ "@value").text).toList
