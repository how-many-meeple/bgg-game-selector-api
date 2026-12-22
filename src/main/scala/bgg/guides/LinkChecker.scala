package bgg.guides

import io.circe.Decoder
import io.circe.parser.decode
import ox.either.catching
import sttp.client4.*
import sttp.model.{HeaderNames, StatusCode, Uri}

import java.io.InputStream
import java.nio.charset.StandardCharsets
import scala.annotation.tailrec
import scala.concurrent.duration.*

enum LinkCheck:
  case Opens
  // A rulebook players can read at once, rather than a page that offers one.
  case OpensPdf
  case OpensVideo(title: String, channel: String)
  // The site answers but turns scripts away, so a person's browser may well open it.
  case Blocked
  case Broken

trait LinkChecker:
  def check(url: String): LinkCheck

enum PdfCheck:
  case IsPdf, NotPdf

/** Whether an address serves a PDF, so a play card is only asked for when Claude has a rulebook to read. */
trait PdfProbe:
  def probe(url: String): PdfCheck

class HttpLinkChecker(backend: SyncBackend) extends LinkChecker with PdfProbe:
  import HttpLinkChecker.*

  def check(url: String): LinkCheck =
    WebAddress.youTubeId(url) match
      case Some(id) => checkVideo(WebAddress.youTube(id))
      case None     => checkPage(url, MaxRedirects)

  def probe(url: String): PdfCheck =
    if checkPage(url, MaxRedirects) == LinkCheck.OpensPdf then PdfCheck.IsPdf else PdfCheck.NotPdf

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

  private def checkPage(url: String, redirectsLeft: Int): LinkCheck =
    follow(url, redirectsLeft, readStart) match
      case Some((code, start)) if code.isSuccess =>
        if start.startsWith(PdfSignature) then LinkCheck.OpensPdf else LinkCheck.Opens
      case Some((code, _)) => failed(code)
      case None            => LinkCheck.Broken

  // Redirects are followed here, not by the HTTP client, so each address is checked to be public.
  // None when the address isn't public or can't be fetched.
  @tailrec
  private def follow[A](url: String, redirectsLeft: Int, read: InputStream => A): Option[(StatusCode, A)] =
    WebAddress.parsePublic(url).map(uri => uri -> fetch(uri, read)) match
      case Some((uri, Right((code, Some(location), _)))) if code.isRedirect && redirectsLeft > 0 =>
        follow(resolve(uri, location), redirectsLeft - 1, read)
      case Some((_, Right((code, _, body)))) => Some((code, body))
      case _                                 => None

  // An address that can't be read is returned as it is, and then refused by parsePublic.
  private def resolve(base: Uri, location: String): String =
    base.toJavaUri.resolve(location.replace(" ", "%20")).catching[IllegalArgumentException].fold(_ => "", _.toString)

  // read sees the body as a stream, so it can stop early: some rulebooks are very large.
  private def fetch[A](uri: Uri, read: InputStream => A): Either[SttpClientException, (StatusCode, Option[String], A)] =
    basicRequest
      .get(uri)
      .header(HeaderNames.UserAgent, UserAgent)
      .followRedirects(false)
      .readTimeout(Timeout)
      .response(asInputStreamAlways(read))
      .send(backend)
      .catching[SttpClientException]
      .map(response => (response.code, response.header(HeaderNames.Location), response.body))

  private def failed(code: StatusCode): LinkCheck =
    if BlockedCodes(code) then LinkCheck.Blocked else LinkCheck.Broken

object HttpLinkChecker:
  private val Timeout = 20.seconds
  private val MaxRedirects = 5
  private val UserAgent = "Mozilla/5.0 (compatible; LinkChecker/1.0)"
  private val PdfSignature = "%PDF-"
  private val BlockedCodes = Set(StatusCode.Unauthorized, StatusCode.Forbidden, StatusCode.TooManyRequests)

  private case class VideoDetails(title: String, channel: String)
  private def readStart(body: InputStream): String =
    String(body.readNBytes(PdfSignature.length), StandardCharsets.ISO_8859_1)

  private given Decoder[VideoDetails] = Decoder.forProduct2("title", "author_name")(VideoDetails.apply)
