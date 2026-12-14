package bgg.guides

import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec
import sttp.client4.*
import sttp.client4.testing.{ResponseStub, SyncBackendStub}
import sttp.model.{Header, StatusCode}

class HttpLinkCheckerSpec extends AnyWordSpec with Matchers:

  private def checker(answer: PartialFunction[String, (StatusCode, Option[String])]): LinkChecker =
    HttpLinkChecker(SyncBackendStub.whenRequestMatchesPartial {
      case r if answer.isDefinedAt(r.uri.toString) =>
        val (code, location) = answer(r.uri.toString)
        ResponseStub.adjust("", code, location.map(Header("Location", _)).toList)
    })

  private def checkVideo(body: String, code: StatusCode = StatusCode.Ok): LinkCheck =
    HttpLinkChecker(SyncBackendStub.whenAnyRequest.thenRespondAdjust(body, code)).check("https://youtu.be/aaaaaaaaaaa")

  "A page" should:
    "open, be blocked or be broken by its status" in:
      def check(code: StatusCode): LinkCheck =
        checker { case _ => (code, None) }.check("https://example.com/r")
      check(StatusCode.Ok) shouldBe LinkCheck.Opens
      check(StatusCode.Forbidden) shouldBe LinkCheck.Blocked
      check(StatusCode.NotFound) shouldBe LinkCheck.Broken

    "be followed through redirects" in:
      checker {
        case "https://example.com/a"     => (StatusCode.Found, Some("/b c"))
        case "https://example.com/b%20c" => (StatusCode.Ok, None)
      }.check("https://example.com/a") shouldBe LinkCheck.Opens

    "be broken when redirected somewhere private, nowhere readable, or for ever" in:
      List("http://127.0.0.1:9001/", "https://[", "https://example.com/a").foreach { location =>
        checker { case _ => (StatusCode.Found, Some(location)) }.check("https://example.com/a") shouldBe
          LinkCheck.Broken
      }

    "be broken when it can't be reached" in:
      val unreachable = SyncBackendStub.whenAnyRequest.thenThrow(
        SttpClientException.ConnectException(
          basicRequest.get(uri"https://example.com"),
          java.io.IOException("no route")
        )
      )
      HttpLinkChecker(unreachable).check("https://example.com/a") shouldBe LinkCheck.Broken
      HttpLinkChecker(unreachable).check("https://youtu.be/aaaaaaaaaaa") shouldBe LinkCheck.Broken

  "A YouTube video" should:
    "give its title and channel" in:
      checkVideo("""{"title": "How to play", "author_name": "Teacher"}""") shouldBe
        LinkCheck.OpensVideo("How to play", "Teacher")

    "be blocked when it can't be embedded, and broken when gone or unreadable" in:
      checkVideo("Unauthorized", StatusCode.Unauthorized) shouldBe LinkCheck.Blocked
      checkVideo("Not Found", StatusCode.NotFound) shouldBe LinkCheck.Broken
      checkVideo("oops") shouldBe LinkCheck.Broken
