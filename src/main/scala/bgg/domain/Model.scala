package bgg.domain

import io.circe.{Codec, Decoder, Encoder}

// Opaque types for domain identifiers — prevents mixing up raw Int/String values
opaque type GameId = Int
object GameId:
  def apply(value: Int): GameId = value
  def unapply(id: GameId): Some[Int] = Some(id)
  extension (id: GameId)
    def value: Int = id
    def asString: String = id.toString
  given Codec[GameId] = Codec.from(Decoder.decodeInt.map(GameId(_)), Encoder.encodeInt.contramap(_.value))

opaque type GeekListId = String
object GeekListId:
  def apply(value: String): GeekListId = value
  extension (id: GeekListId) def value: String = id

opaque type Username = String
object Username:
  def apply(value: String): Username = value
  extension (u: Username) def value: String = u

// lastModified lives here rather than on GameData because GameData is cached globally per
// game, whereas the collection date is per-user.
case class CollectionItem(id: GameId, lastModified: Option[String])

object CollectionItem:
  // Dates keyed by GameId for in-memory use; items without a date are omitted.
  def datesByGameId(items: List[CollectionItem]): Map[GameId, String] =
    items.flatMap(item => item.lastModified.map(item.id -> _)).toMap

  // GameId is opaque over Int, so the cache persists dates with String keys instead.
  def datesByIdString(items: List[CollectionItem]): Map[String, String] =
    items.flatMap(item => item.lastModified.map(item.id.asString -> _)).toMap

// How much of a source a response holds: all of it, or what a running prefetch has cached so far.
enum Coverage:
  case Complete
  // total is None where the full size isn't known yet (plays arrive a page at a time)
  case Partial(loaded: Int, total: Option[Int])

// One BGG search result. The name is the title that matched, which may be an alternate one.
case class SearchHit(id: GameId, name: String) derives Codec.AsObject

case class CollectionResult(games: List[GameData], lastModifiedByGame: Map[GameId, String]):
  // How many of this collection's expansions expand each base game. Games with none are absent.
  def ownedExpansionCounts: Map[GameId, Int] =
    games
      .filter(_.expansion)
      .flatMap(_.expands.distinct)
      .groupMapReduce(identity)(_ => 1)(_ + _)

enum SourceType:
  case Collection, GeeKList, Hot, Plays
  def toPathSegment: String = this match
    case Collection => "collection"
    case GeeKList   => "geeklist"
    case Hot        => "hot"
    case Plays      => "plays"

object SourceType:
  def fromString(s: String): Either[String, SourceType] = s.toLowerCase match
    case "collection" => Right(Collection)
    case "geeklist"   => Right(GeeKList)
    case "hot"        => Right(Hot)
    case "plays"      => Right(Plays)
    case other        => Left(s"Invalid source_type '$other'. Must be one of: collection, geeklist, hot, plays")

// Core game data model — mirrors the Python BoardGame.data() dict shape for cache compatibility
case class GameData(
    id: GameId,
    name: String,
    yearPublished: Option[Int],
    minPlayers: Option[Int],
    maxPlayers: Option[Int],
    minPlayingTime: Option[Int],
    maxPlayingTime: Option[Int],
    playingTime: Option[Int],
    ratingAverage: Option[Double],
    ratingAverageWeight: Option[Double],
    expansion: Boolean,
    mechanics: List[String],
    categories: List[String],
    playerSuggestions: List[PlayerSuggestion],
    usersRated: Option[Int],
    image: Option[String] = None,
    thumbnail: Option[String] = None,
    // For an expansion, the base games it expands (BGG's inbound boardgameexpansion links)
    expands: List[GameId] = Nil,
    // For a base game, every expansion BGG lists for it (its outbound boardgameexpansion links).
    // None when unknown: cached before this field existed, so refetch from BGG to learn it.
    expansionIds: Option[List[GameId]] = None,
    description: Option[String] = None,
    // None when unknown: cached before descriptions and publishers were recorded, so refetch
    // from BGG to learn both.
    publishers: Option[List[String]] = None
):
  def toJson: io.circe.Json = GameData.encoder(this)
  def hasDetails: Boolean = publishers.isDefined

object GameData:
  // Long fields, sent only to callers that name them in their field whitelist.
  val DetailFields: Set[String] = Set("description", "publishers")

  given encoder: Encoder[GameData] = Encoder.instance { g =>
    import io.circe.Json
    val suggestions = Json.obj(
      "results" -> Json.fromFields(g.playerSuggestions.map { ps =>
        ps.numericPlayerCount.toString -> Json.obj(
          "best_rating" -> Json.fromInt(ps.best),
          "recommended_rating" -> Json.fromInt(ps.recommended),
          "not_recommended_rating" -> Json.fromInt(ps.notRecommended)
        )
      }),
      "total_votes" -> Json.fromInt(g.playerSuggestions.map(ps => ps.best + ps.recommended + ps.notRecommended).sum)
    )
    Json.obj(
      "id" -> Encoder[GameId].apply(g.id),
      "name" -> Json.fromString(g.name),
      "yearpublished" -> g.yearPublished.fold(Json.Null)(Json.fromInt),
      "minplayers" -> g.minPlayers.fold(Json.Null)(Json.fromInt),
      "maxplayers" -> g.maxPlayers.fold(Json.Null)(Json.fromInt),
      "minplaytime" -> g.minPlayingTime.fold(Json.Null)(Json.fromInt),
      "maxplaytime" -> g.maxPlayingTime.fold(Json.Null)(Json.fromInt),
      "playingtime" -> g.playingTime.fold(Json.Null)(Json.fromInt),
      "expansion" -> Json.fromBoolean(g.expansion),
      "mechanics" -> Json.fromValues(g.mechanics.map(Json.fromString)),
      "categories" -> Json.fromValues(g.categories.map(Json.fromString)),
      "stats" -> Json.obj(
        "average" -> g.ratingAverage.fold(Json.Null)(Json.fromDoubleOrNull),
        "averageweight" -> g.ratingAverageWeight.fold(Json.Null)(Json.fromDoubleOrNull),
        "usersrated" -> g.usersRated.fold(Json.Null)(Json.fromInt)
      ),
      "suggested_players" -> suggestions,
      "image" -> g.image.fold(Json.Null)(Json.fromString),
      "thumbnail" -> g.thumbnail.fold(Json.Null)(Json.fromString),
      "expands" -> Json.fromValues(g.expands.map(Encoder[GameId].apply)),
      "expansion_ids" -> g.expansionIds.fold(Json.Null)(ids => Json.fromValues(ids.map(Encoder[GameId].apply))),
      "description" -> g.description.fold(Json.Null)(Json.fromString),
      "publishers" -> g.publishers.fold(Json.Null)(names => Json.fromValues(names.map(Json.fromString)))
    )
  }

  given decoder: Decoder[GameData] = Decoder.instance { c =>
    for
      id <- c.downField("id").as[GameId]
      name <- c.downField("name").as[String]
      yearPublished <- c.downField("yearpublished").as[Option[Int]]
      minPlayers <- c.downField("minplayers").as[Option[Int]]
      maxPlayers <- c.downField("maxplayers").as[Option[Int]]
      minPlayingTime <- c.downField("minplaytime").as[Option[Int]]
      maxPlayingTime <- c.downField("maxplaytime").as[Option[Int]]
      playingTime <- c.downField("playingtime").as[Option[Int]]
      expansion <- c.downField("expansion").as[Boolean]
      mechanics <- c.downField("mechanics").as[Option[List[String]]]
      categories <- c.downField("categories").as[Option[List[String]]]
      stats = c.downField("stats")
      ratingAverage <- stats.downField("average").as[Option[Double]]
      ratingAverageWeight <- stats.downField("averageweight").as[Option[Double]]
      usersRated <- stats.downField("usersrated").as[Option[Int]]
      suggestedPlayers <- c
        .downField("suggested_players")
        .downField("results")
        .as[Option[Map[String, PlayerResult]]]
      image <- c.downField("image").as[Option[String]]
      thumbnail <- c.downField("thumbnail").as[Option[String]]
      // Absent on games cached before this field existed
      expands <- c.downField("expands").as[Option[List[GameId]]]
      // Absent (unknown) on games cached before this field existed
      expansionIds <- c.downField("expansion_ids").as[Option[List[GameId]]]
      // Both absent (unknown) on games cached before these fields existed
      description <- c.downField("description").as[Option[String]]
      publishers <- c.downField("publishers").as[Option[List[String]]]
    yield
      val playerSuggestions = suggestedPlayers
        .getOrElse(Map.empty)
        .flatMap { (key, result) =>
          key.toIntOption.map(count =>
            PlayerSuggestion(count, result.best_rating, result.recommended_rating, result.not_recommended_rating)
          )
        }
        .toList
        .sortBy(_.numericPlayerCount)
      GameData(
        id,
        name,
        yearPublished,
        minPlayers,
        maxPlayers,
        minPlayingTime,
        maxPlayingTime,
        playingTime,
        ratingAverage,
        ratingAverageWeight,
        expansion,
        mechanics.getOrElse(Nil),
        categories.getOrElse(Nil),
        playerSuggestions,
        usersRated,
        image,
        thumbnail,
        expands.getOrElse(Nil),
        expansionIds,
        description,
        publishers
      )
  }

  private case class PlayerResult(best_rating: Int, recommended_rating: Int, not_recommended_rating: Int)
  private given Decoder[PlayerResult] = io.circe.generic.semiauto.deriveDecoder

// Community-recommended player counts from BGG voting data
case class PlayerSuggestion(
    numericPlayerCount: Int,
    best: Int,
    recommended: Int,
    notRecommended: Int
)
object PlayerSuggestion

case class PlayPlayer(
    username: String,
    name: String,
    score: Option[String],
    win: Boolean
)

// One page of a player's plays, with BGG's count of all their plays when it gives one.
case class PlaysPage(plays: List[PlayData], total: Option[Int])

case class PlayData(
    playId: Int,
    gameId: GameId,
    gameName: String,
    date: String,
    quantity: Int,
    length: Int,
    players: List[PlayPlayer]
)

object PlayData:
  given encoder: Encoder[PlayData] = Encoder.instance { p =>
    import io.circe.Json
    Json.obj(
      "play_id" -> Json.fromInt(p.playId),
      "game_id" -> Encoder[GameId].apply(p.gameId),
      "game_name" -> Json.fromString(p.gameName),
      "date" -> Json.fromString(p.date),
      "quantity" -> Json.fromInt(p.quantity),
      "length" -> Json.fromInt(p.length),
      "players" -> Json.fromValues(p.players.map { pl =>
        Json.obj(
          "username" -> Json.fromString(pl.username),
          "name" -> Json.fromString(pl.name),
          "score" -> pl.score.filter(_.nonEmpty).fold(Json.Null)(Json.fromString),
          "win" -> Json.fromBoolean(pl.win)
        )
      })
    )
  }

// Filters extracted from request headers
case class GameFilters(
    playerCount: Option[Int],
    useRecommendedPlayers: Boolean,
    minDuration: Option[Int],
    maxDuration: Option[Int],
    complexity: Option[Double],
    minRating: Option[Double],
    mechanics: List[String],
    includeExpansions: Boolean,
    fieldWhitelist: Option[List[String]]
)

object GameFilters:
  val default: GameFilters = GameFilters(
    playerCount = None,
    useRecommendedPlayers = true,
    minDuration = None,
    maxDuration = None,
    complexity = None,
    minRating = None,
    mechanics = Nil,
    includeExpansions = false,
    fieldWhitelist = None
  )
