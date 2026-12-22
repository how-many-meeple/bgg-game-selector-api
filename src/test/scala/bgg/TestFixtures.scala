package bgg

import bgg.bggapi.BggClient
import bgg.config.*
import bgg.domain.*

object TestFixtures:

  val testCard: bgg.guides.PlayCard = bgg.guides.PlayCard(
    edition = "2nd edition",
    players = "3-4",
    goal = "Reach 10 points.",
    gameEnd = bgg.guides.CardLine("Ends on your turn at 10 points.", 12),
    turnSummary = "Clockwise; roll, trade, then build.",
    sequences = List(
      bgg.guides.CardSequence(
        name = "Turn",
        appliesTo = "",
        order = "in_order",
        choose = "",
        steps = List(
          bgg.guides.CardStep("Roll 2 dice; matching hexes produce.", "active player", "", false, 5, Nil, Nil),
          bgg.guides.CardStep("Trade and build", "", "in any order", false, 7, Nil, List("Build"))
        )
      )
    ),
    rules = List(bgg.guides.CardEntry("Robber", "Blocks its hex from producing.", 6)),
    symbols = List(bgg.guides.CardEntry("Harbour", "Trade at the shown rate.", 9)),
    setup = List(bgg.guides.CardLine("Each player takes 2 settlements.", 3)),
    scoring = List(bgg.guides.CardLine("Settlement 1, city 2.", 11)),
    oftenForgotten = List(bgg.guides.CardLine("On a 7, discard half of over 7 cards.", 6)),
    uncertain = Nil
  )

  def testGame(id: Int, name: String): GameData = GameData(
    id = GameId(id),
    name = name,
    yearPublished = Some(2020),
    minPlayers = Some(2),
    maxPlayers = Some(4),
    minPlayingTime = Some(30),
    maxPlayingTime = Some(60),
    playingTime = Some(60),
    ratingAverage = Some(7.5),
    ratingAverageWeight = Some(2.5),
    expansion = false,
    mechanics = List("Hand Management"),
    categories = List("Fantasy"),
    playerSuggestions = Nil,
    usersRated = Some(500)
  )

  def stubClient(
      collectionResult: Either[Fail, List[GameId]] = Right(Nil),
      collectionItems: Option[Either[Fail, List[CollectionItem]]] = None,
      geeklistResult: Either[Fail, List[GameId]] = Right(Nil),
      hotResult: Either[Fail, List[GameId]] = Right(Nil),
      gamesResult: Either[Fail, List[GameData]] = Right(Nil),
      playsResult: Either[Fail, List[PlayData]] = Right(Nil)
  ): BggClient = new BggClient:
    def fetchCollection(username: String, retries: Int): Either[Fail, List[CollectionItem]] =
      collectionItems.getOrElse(collectionResult.map(_.map(id => CollectionItem(id, None))))
    def fetchGeeklist(listId: String): Either[Fail, List[GameId]] = geeklistResult
    def fetchHotGames(): Either[Fail, List[GameId]] = hotResult
    def fetchGamesByIds(ids: List[GameId]): Either[Fail, List[GameData]] = gamesResult
    def searchGames(query: String): Either[Fail, List[SearchHit]] = Right(Nil)
    def fetchPlays(username: String, page: Int): Either[Fail, List[PlayData]] = playsResult

  val testConfig: AppConfig = AppConfig(
    bgg = BggConfig(accessToken = "", timeoutSeconds = 10, retries = 3, retryDelaySeconds = 1),
    cache = CacheConfig(
      backend = CacheBackend.Memory,
      requestCacheTtlSeconds = 60,
      gameCacheTtlSeconds = 3600,
      vectorMinRatings = 50,
      sqliteRequestCachePath = "",
      sqliteGameCachePath = "",
      sqliteVectorStorePath = "",
      sqlitePrefetchStatusPath = ""
    ),
    aws = AwsConfig(
      region = "us-east-1",
      dynamoRequestTable = "",
      dynamoGameTable = "",
      dynamoVectorTable = "",
      dynamoPrefetchTable = "",
      dynamoPlaysTable = "",
      dynamoGuidesTable = "",
      prefetchSqsUrl = "",
      prefetchStateMachineArn = ""
    ),
    server = ServerConfig(host = "0.0.0.0", port = 8080, allowedOrigins = List("*")),
    guides = GuidesConfig(anthropicApiKey = "", dailyLimit = 0, cardsDailyLimit = 0, trustedHosts = Nil)
  )
