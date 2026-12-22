package bgg.bggapi

import bgg.config.BggConfig
import bgg.domain.*
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec
import sttp.client4.testing.{ResponseStub, SyncBackendStub}
import sttp.model.StatusCode

class BggXmlClientSpec extends AnyWordSpec with Matchers:

  private val defaultConfig = BggConfig(
    accessToken = "",
    timeoutSeconds = 10,
    retries = 3,
    retryDelaySeconds = 0
  )

  private val authenticatedConfig = defaultConfig.copy(accessToken = "test-token-123")

  private def stubBackend(
      statusCode: StatusCode = StatusCode.Ok,
      body: String = "<items></items>"
  ) =
    SyncBackendStub.whenAnyRequest
      .thenRespondAdjust(body, statusCode)

  private val collectionXml =
    """<items totalitems="3">
      |  <item objecttype="thing" objectid="174430" subtype="boardgame">
      |    <name sortindex="1">Gloomhaven</name>
      |    <status own="1" lastmodified="2022-03-15 08:21:49" />
      |  </item>
      |  <item objecttype="thing" objectid="167791" subtype="boardgame">
      |    <name sortindex="1">Terraforming Mars</name>
      |    <status own="1" lastmodified="2020-01-02 05:45:43" />
      |  </item>
      |  <item objecttype="thing" objectid="169786" subtype="boardgame">
      |    <name sortindex="1">Scythe</name>
      |  </item>
      |</items>""".stripMargin

  private val emptyCollectionXml = """<items totalitems="0"></items>"""

  private val geeklistXml =
    """<geeklist>
      |  <item objecttype="thing" objectid="174430" subtype="boardgame">
      |    <body>Great game</body>
      |  </item>
      |  <item objecttype="thing" objectid="167791" subtype="boardgame">
      |    <body>Also great</body>
      |  </item>
      |  <item objecttype="comment" objectid="99999">
      |    <body>This is a comment, not a game</body>
      |  </item>
      |</geeklist>""".stripMargin

  private val emptyGeeklistXml =
    """<geeklist>
      |  <item objecttype="comment" objectid="99999">
      |    <body>Only comments here</body>
      |  </item>
      |</geeklist>""".stripMargin

  private val thingXml =
    """<items>
      |  <item type="boardgame" id="174430">
      |    <name type="primary" value="Gloomhaven"/>
      |    <yearpublished value="2017"/>
      |    <minplayers value="1"/>
      |    <maxplayers value="4"/>
      |    <minplaytime value="60"/>
      |    <maxplaytime value="120"/>
      |    <playingtime value="120"/>
      |    <link type="boardgamemechanic" value="Hand Management"/>
      |    <link type="boardgamecategory" value="Adventure"/>
      |    <statistics>
      |      <ratings>
      |        <average value="8.7"/>
      |        <averageweight value="3.86"/>
      |        <usersrated value="50000"/>
      |      </ratings>
      |    </statistics>
      |  </item>
      |</items>""".stripMargin

  "fetchCollection" should:
    "parse game IDs from collection XML" in:
      val backend = stubBackend(body = collectionXml)
      val client = BggXmlClient(defaultConfig, backend)

      val result = client.fetchCollection("testuser")

      result.map(_.map(_.id)) shouldBe Right(List(GameId(174430), GameId(167791), GameId(169786)))

    "parse status/@lastmodified as a YYYY-MM-DD date, dropping the time" in:
      val backend = stubBackend(body = collectionXml)
      val client = BggXmlClient(defaultConfig, backend)

      val result = client.fetchCollection("testuser").toOption.get

      result.find(_.id == GameId(174430)).flatMap(_.lastModified) shouldBe Some("2022-03-15")
      result.find(_.id == GameId(167791)).flatMap(_.lastModified) shouldBe Some("2020-01-02")

    "return None for lastModified when the item has no status element" in:
      val backend = stubBackend(body = collectionXml)
      val client = BggXmlClient(defaultConfig, backend)

      val result = client.fetchCollection("testuser").toOption.get

      result.find(_.id == GameId(169786)).flatMap(_.lastModified) shouldBe None

    "return None for lastModified when status carries a blank date" in:
      val blankDateXml =
        """<items totalitems="1">
          |  <item objecttype="thing" objectid="1" subtype="boardgame">
          |    <name sortindex="1">Blank</name>
          |    <status own="1" lastmodified="" />
          |  </item>
          |</items>""".stripMargin
      val client = BggXmlClient(defaultConfig, stubBackend(body = blankDateXml))

      val result = client.fetchCollection("testuser").toOption.get

      result.head.lastModified shouldBe None

    "use correct URL with query params" in:
      var capturedUrl = ""
      val backend = SyncBackendStub
        .whenRequestMatchesPartial { request =>
          capturedUrl = request.uri.toString
          ResponseStub.adjust(collectionXml, StatusCode.Ok)
        }
      val client = BggXmlClient(defaultConfig, backend)

      client.fetchCollection("myuser")

      capturedUrl should include("xmlapi2/collection")
      capturedUrl should include("username=myuser")
      capturedUrl should include("own=1")
      // Expansions are fetched so analytics can count them; ExpansionsFilter drops them from listings.
      capturedUrl should not include "excludesubtype"

    "return BggUserNotFound when items are empty" in:
      val backend = stubBackend(body = emptyCollectionXml)
      val client = BggXmlClient(defaultConfig, backend)

      val result = client.fetchCollection("unknownuser")

      result shouldBe Left(Fail.BggUserNotFound("unknownuser"))

  "fetchGeeklist" should:
    "parse game IDs filtering by objecttype=thing" in:
      val backend = stubBackend(body = geeklistXml)
      val client = BggXmlClient(defaultConfig, backend)

      val result = client.fetchGeeklist("12345")

      result shouldBe Right(List(GameId(174430), GameId(167791)))

    "use URL path based on list ID" in:
      var capturedUrl = ""
      val backend = SyncBackendStub
        .whenRequestMatchesPartial { request =>
          capturedUrl = request.uri.toString
          ResponseStub.adjust(geeklistXml, StatusCode.Ok)
        }
      val client = BggXmlClient(defaultConfig, backend)

      client.fetchGeeklist("54321")

      capturedUrl should include("xmlapi/geeklist/54321")

    "return BggListNotFound when no thing items exist" in:
      val backend = stubBackend(body = emptyGeeklistXml)
      val client = BggXmlClient(defaultConfig, backend)

      val result = client.fetchGeeklist("99999")

      result shouldBe Left(Fail.BggListNotFound("99999"))

  "fetchGamesByIds" should:
    "parse game data from thing XML" in:
      val backend = stubBackend(body = thingXml)
      val client = BggXmlClient(defaultConfig, backend)

      val result = client.fetchGamesByIds(List(GameId(174430)))

      result.isRight shouldBe true
      val games = result.toOption.get
      games should have size 1
      games.head.id shouldBe GameId(174430)
      games.head.name shouldBe "Gloomhaven"
      games.head.yearPublished shouldBe Some(2017)
      games.head.minPlayers shouldBe Some(1)
      games.head.maxPlayers shouldBe Some(4)
      games.head.minPlayingTime shouldBe Some(60)
      games.head.maxPlayingTime shouldBe Some(120)
      games.head.ratingAverage shouldBe Some(8.7)
      games.head.ratingAverageWeight shouldBe Some(3.86)
      games.head.mechanics shouldBe List("Hand Management")
      games.head.categories shouldBe List("Adventure")

    "batch IDs into groups of 20" in:
      var requestCount = 0
      val backend = SyncBackendStub
        .whenRequestMatchesPartial { _ =>
          requestCount += 1
          ResponseStub.adjust(thingXml, StatusCode.Ok)
        }
      val client = BggXmlClient(defaultConfig, backend)

      val ids = (1 to 45).map(GameId(_)).toList
      client.fetchGamesByIds(ids)

      requestCount shouldBe 3

    "join IDs with commas in the request" in:
      var capturedUrl = ""
      val backend = SyncBackendStub
        .whenRequestMatchesPartial { request =>
          capturedUrl = request.uri.toString
          ResponseStub.adjust(thingXml, StatusCode.Ok)
        }
      val client = BggXmlClient(defaultConfig, backend)

      client.fetchGamesByIds(List(GameId(100), GameId(200), GameId(300)))

      capturedUrl should include("xmlapi2/thing")
      capturedUrl should include("id=100,200,300")
      capturedUrl should include("stats=1")

    "propagate rate limit error after retries exhausted" in:
      val backend = stubBackend(statusCode = StatusCode.TooManyRequests)
      val client = BggXmlClient(defaultConfig.copy(retries = 1, retryDelaySeconds = 0), backend)

      val result = client.fetchGamesByIds(List(GameId(1)))

      result shouldBe Left(Fail.BggRateLimited("BGG rate limit exceeded after retries"))

  "fetchHotGames" should:
    "parse game IDs from hot games XML" in:
      val hotXml =
        """<items>
          |  <item id="174430" rank="1"/>
          |  <item id="167791" rank="2"/>
          |</items>""".stripMargin
      val backend = stubBackend(body = hotXml)
      val client = BggXmlClient(defaultConfig, backend)

      val result = client.fetchHotGames()

      result shouldBe Right(List(GameId(174430), GameId(167791)))

    "return empty list on empty hot games response" in:
      val backend = stubBackend(body = "<items></items>")
      val client = BggXmlClient(defaultConfig, backend)

      val result = client.fetchHotGames()

      result shouldBe Right(Nil)

  "searchGames" should:
    "return empty list for queries shorter than 3 characters" in:
      val backend = stubBackend()
      val client = BggXmlClient(defaultConfig, backend)

      client.searchGames("ab") shouldBe Right(Nil)
      client.searchGames("a") shouldBe Right(Nil)
      client.searchGames("") shouldBe Right(Nil)

    "search with correct URL params" in:
      var capturedUrl = ""
      val backend = SyncBackendStub
        .whenRequestMatchesPartial { request =>
          capturedUrl = request.uri.toString
          ResponseStub.adjust("<items></items>", StatusCode.Ok)
        }
      val client = BggXmlClient(defaultConfig, backend)

      client.searchGames("gloomhaven")

      capturedUrl should include("xmlapi2/search")
      capturedUrl should include("query=gloomhaven")
      capturedUrl should include("type=boardgame")

    "return every matching title without looking up the games" in:
      val searchXml =
        """<items>
          |  <item type="boardgame" id="352413"><name type="primary" value="10 Clues"/></item>
          |  <item type="boardgame" id="1294"><name type="alternate" value="Cluedo"/></item>
          |</items>""".stripMargin
      var requestCount = 0
      val backend = SyncBackendStub
        .whenRequestMatchesPartial { _ =>
          requestCount += 1
          ResponseStub.adjust(searchXml, StatusCode.Ok)
        }
      val client = BggXmlClient(defaultConfig, backend)

      client.searchGames("clue") shouldBe
        Right(List(SearchHit(GameId(352413), "10 Clues"), SearchHit(GameId(1294), "Cluedo")))
      requestCount shouldBe 1

    "ignore results without a usable id or a name" in:
      val searchXml =
        """<items>
          |  <item id="1"/>
          |  <item id="none"><name value="Bad id"/></item>
          |  <item id="174430"><name value="Gloomhaven"/></item>
          |</items>""".stripMargin
      val client = BggXmlClient(defaultConfig, stubBackend(body = searchXml))

      client.searchGames("gloomhaven") shouldBe Right(List(SearchHit(GameId(174430), "Gloomhaven")))

    "propagate a rate-limit failure rather than swallowing it" in:
      val client = BggXmlClient(defaultConfig, stubBackend(statusCode = StatusCode.TooManyRequests))

      client.searchGames("game") shouldBe Left(Fail.BggRateLimited("BGG rate limit exceeded after retries"))

  "fetchPlays" should:
    "parse plays from XML response" in:
      val playsXml =
        """<plays total="2" page="1">
          |  <play id="100" date="2024-01-01" quantity="1" length="45">
          |    <item name="Pandemic" objecttype="thing" objectid="30549"/>
          |    <players>
          |      <player username="alice" name="Alice" score="10" win="1"/>
          |    </players>
          |  </play>
          |  <play id="101" date="2024-01-02" quantity="2" length="60">
          |    <item name="Catan" objecttype="thing" objectid="13"/>
          |  </play>
          |</plays>""".stripMargin
      val backend = stubBackend(body = playsXml)
      val client = BggXmlClient(defaultConfig, backend)

      val result = client.fetchPlays("testuser", 1)

      result.isRight shouldBe true
      val plays = result.toOption.get
      plays should have size 2
      plays.head.gameId shouldBe GameId(30549)
      plays.head.players should have size 1

    "read BGG's count of all the player's plays alongside a page" in:
      val backend = stubBackend(body =
        """<plays total="8172" page="3"><play id="1" date="2024-01-01" quantity="1" length="0"><item name="X" objecttype="thing" objectid="1"/></play></plays>"""
      )
      val client = BggXmlClient(defaultConfig, backend)

      client.fetchPlaysPage("testuser", 3).map(_.total) shouldBe Right(Some(8172))

    "use correct URL with username and page params" in:
      var capturedUrl = ""
      val backend = SyncBackendStub
        .whenRequestMatchesPartial { request =>
          capturedUrl = request.uri.toString
          ResponseStub.adjust(
            """<plays total="1" page="1"><play id="1" date="2024-01-01" quantity="1" length="0"><item name="X" objecttype="thing" objectid="1"/></play></plays>""",
            StatusCode.Ok
          )
        }
      val client = BggXmlClient(defaultConfig, backend)

      client.fetchPlays("myuser", 3)

      capturedUrl should include("xmlapi2/plays")
      capturedUrl should include("username=myuser")
      capturedUrl should include("page=3")

    "return empty list when total is 0" in:
      val backend = stubBackend(body = """<plays total="0" page="1"></plays>""")
      val client = BggXmlClient(defaultConfig, backend)

      val result = client.fetchPlays("nobody", 1)

      result shouldBe Right(Nil)

  "retry logic" should:
    "retry on 202 responses" in:
      var requestCount = 0
      val backend = SyncBackendStub
        .whenRequestMatchesPartial { _ =>
          requestCount += 1
          if requestCount < 3 then ResponseStub.adjust("", StatusCode.Accepted)
          else ResponseStub.adjust(collectionXml, StatusCode.Ok)
        }
      val client = BggXmlClient(defaultConfig, backend)

      val result = client.fetchCollection("testuser")

      result.isRight shouldBe true
      requestCount shouldBe 3

    "return BggRateLimited after exhausting retries on 202" in:
      val backend = stubBackend(statusCode = StatusCode.Accepted, body = "")
      val client = BggXmlClient(defaultConfig.copy(retries = 2), backend)

      val result = client.fetchCollection("testuser")

      result shouldBe a[Left[?, ?]]
      result.left.toOption.get shouldBe a[Fail.BggRateLimited]

    "return BggRateLimited on 429 response" in:
      val backend = stubBackend(statusCode = StatusCode.TooManyRequests, body = "")
      val client = BggXmlClient(defaultConfig, backend)

      val result = client.fetchCollection("testuser")

      result shouldBe a[Left[?, ?]]
      result.left.toOption.get shouldBe a[Fail.BggRateLimited]

    "return IncorrectInput on unexpected status codes" in:
      val backend = stubBackend(statusCode = StatusCode.InternalServerError, body = "")
      val client = BggXmlClient(defaultConfig, backend)

      val result = client.fetchCollection("testuser")

      result shouldBe a[Left[?, ?]]
      result.left.toOption.get shouldBe a[Fail.IncorrectInput]

  "auth headers" should:
    "send Bearer token when accessToken is non-empty" in:
      var capturedHeaders: Map[String, String] = Map.empty
      val backend = SyncBackendStub
        .whenRequestMatchesPartial { request =>
          capturedHeaders = request.headers.map(h => h.name -> h.value).toMap
          ResponseStub.adjust(collectionXml, StatusCode.Ok)
        }
      val client = BggXmlClient(authenticatedConfig, backend)

      client.fetchCollection("testuser")

      capturedHeaders should contain("Authorization" -> "Bearer test-token-123")

    "not send Authorization header when accessToken is empty" in:
      var capturedHeaders: Map[String, String] = Map.empty
      val backend = SyncBackendStub
        .whenRequestMatchesPartial { request =>
          capturedHeaders = request.headers.map(h => h.name -> h.value).toMap
          ResponseStub.adjust(collectionXml, StatusCode.Ok)
        }
      val client = BggXmlClient(defaultConfig, backend)

      client.fetchCollection("testuser")

      capturedHeaders should not contain key("Authorization")

  "fetchGameWithVideos" should:
    "give the game and the videos BGG lists for it" in:
      val xml =
        """<items><item type="boardgame" id="13"><name type="primary" value="Catan"/>
          |<link type="boardgamepublisher" id="37" value="KOSMOS"/>
          |<videos total="1"><video id="1" title="How to play Catan" category="instructional" language="English"
          |link="http://www.youtube.com/watch?v=aaaaaaaaaaa" username="u" userid="1" postdate="2026-01-01"/></videos>
          |</item></items>""".stripMargin
      val found = BggXmlClient(defaultConfig, stubBackend(body = xml)).fetchGameWithVideos(GameId(13))
      found.map(_.game.publishers) shouldBe Right(Some(List("KOSMOS")))
      found.map(_.videos) shouldBe Right(
        List(BggVideo("How to play Catan", "instructional", "English", "http://www.youtube.com/watch?v=aaaaaaaaaaa"))
      )

    "fail when BGG doesn't know the game" in:
      BggXmlClient(defaultConfig, stubBackend()).fetchGameWithVideos(GameId(13)) shouldBe
        Left(Fail.NotFound("Game 13 not found"))
