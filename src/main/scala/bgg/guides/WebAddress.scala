package bgg.guides

import sttp.model.Uri

import java.net.URLDecoder
import java.nio.charset.StandardCharsets.UTF_8
import scala.util.Try

private[guides] object WebAddress:
  private val YouTubeHosts = Set("youtube.com", "m.youtube.com")
  private val PrivateSuffixes = List(".local", ".internal", ".localhost")
  private val VideoId = "[A-Za-z0-9_-]{11}".r

  /** A public https address. Links come from web searches, so addresses of this machine or a private network, which a
    * link check would otherwise visit, are refused.
    */
  def parsePublic(url: String): Option[Uri] =
    Uri.parse(url).toOption.filter { uri =>
      uri.scheme.contains("https") && uri.port.forall(_ == 443) && uri.userInfo.isEmpty &&
      hostOf(uri).exists(isPublicName)
    }

  // The last part of a name is letters, or letters and digits for "xn--" names; an IP address's isn't.
  private def isPublicName(host: String): Boolean =
    host.contains('.') && host.split('.').lastOption.exists(_.headOption.exists(_.isLetter)) &&
      !PrivateSuffixes.exists(host.endsWith)

  private def hostOf(uri: Uri): Option[String] = uri.host.map(_.toLowerCase.stripPrefix("www."))

  def youTubeId(url: String): Option[String] =
    Uri
      .parse(url)
      .toOption
      .flatMap { uri =>
        hostOf(uri).flatMap {
          case host if YouTubeHosts(host) => uri.params.get("v")
          case "youtu.be"                 => uri.path.headOption
          case _                          => None
        }
      }
      .filter(VideoId.matches)

  def youTube(id: String): String = s"https://www.youtube.com/watch?v=$id"

  /** The same for two spellings of one address. */
  def key(url: String): String =
    youTubeId(url).map("youtube:" + _).getOrElse {
      val address = url.trim.replaceFirst("(?i)^https?://(www\\.)?", "")
      Try(URLDecoder.decode(address.replace("+", "%2B"), UTF_8)).getOrElse(address).stripSuffix("/")
    }

  /** Whether the address is on one of the hosts, or a subdomain of one. */
  def isOn(hosts: List[String], url: String): Boolean =
    parsePublic(url).flatMap(hostOf).exists(host => hosts.exists(h => host == h || host.endsWith("." + h)))
