package bgg.guides

import io.circe.Decoder
import io.circe.parser.decode
import ox.either.catching
import sttp.client4.*
import sttp.model.{HeaderNames, StatusCode, Uri}

import scala.annotation.tailrec
import scala.concurrent.duration.*

enum LinkCheck:
  case Opens
  case OpensVideo(title: String, channel: String)
  // The site answers but turns scripts away, so a person's browser may well open it.
  case Blocked
  case Broken

trait LinkChecker:
  def check(url: String): LinkCheck

class HttpLinkChecker(backend: SyncBackend) extends LinkChecker:
  import HttpLinkChecker.*

  def check(url: String): LinkCheck =
    WebAddress.youTubeId(url) match
      case Some(id) => checkVideo(WebAddress.youTube(id))
      case None     => checkPage(url, MaxRedirects)

  private def checkVideo(url: String): LinkCheck =
    basicRequest
      .get(uri"https://www.youtube.com/oembed?url=$url&format=json")
      .readTimeout(Timeout)
      .response(asStringAlways)
      .send(backend)
      .catching[SttpClientException] match
      case Right(response) if response.code.isSuccess =>
        decode[VideoDetails](response.body)
          .fold(_ => LinkCheck.Broken, video => LinkCheck.OpensVideo(video.title, video.channel))
      case Right(response) => failed(response.code)
      case Left(_)         => LinkCheck.Broken

  // Redirects are followed here, not by the HTTP client, so each address is checked to be public.
  @tailrec
  private def checkPage(url: String, redirectsLeft: Int): LinkCheck =
    WebAddress.parsePublic(url).map(uri => uri -> fetchStatus(uri)) match
      case Some((uri, Right((code, Some(location))))) if code.isRedirect && redirectsLeft > 0 =>
        checkPage(resolve(uri, location), redirectsLeft - 1)
      case Some((_, Right((code, _)))) => if code.isSuccess then LinkCheck.Opens else failed(code)
      case _                           => LinkCheck.Broken

  // An address that can't be read is returned as it is, and then refused by parsePublic.
  private def resolve(base: Uri, location: String): String =
    base.toJavaUri.resolve(location.replace(" ", "%20")).catching[IllegalArgumentException].fold(_ => "", _.toString)

  // The body is left unread: some rulebooks are very large.
  private def fetchStatus(uri: Uri): Either[SttpClientException, (StatusCode, Option[String])] =
    basicRequest
      .get(uri)
      .header(HeaderNames.UserAgent, UserAgent)
      .followRedirects(false)
      .readTimeout(Timeout)
      .response(asInputStreamAlways(_ => ()))
      .send(backend)
      .catching[SttpClientException]
      .map(response => (response.code, response.header(HeaderNames.Location)))

  private def failed(code: StatusCode): LinkCheck =
    if BlockedCodes(code) then LinkCheck.Blocked else LinkCheck.Broken

object HttpLinkChecker:
  private val Timeout = 20.seconds
  private val MaxRedirects = 5
  private val UserAgent = "Mozilla/5.0 (compatible; LinkChecker/1.0)"
  private val BlockedCodes = Set(StatusCode.Unauthorized, StatusCode.Forbidden, StatusCode.TooManyRequests)

  private case class VideoDetails(title: String, channel: String)
  private given Decoder[VideoDetails] = Decoder.forProduct2("title", "author_name")(VideoDetails.apply)
