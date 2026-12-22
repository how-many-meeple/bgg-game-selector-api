package bgg.guides

// Decides which links the crawler is sure of, which it is not, and which are dropped. Every link waits
// for a person unless autoPublish is on, when the ones it is sure of are published at once. Either
// way each link records whether the crawler was sure, so reviews show how often it is right.
//
// Videos from blockedChannels are never offered: people asked for real presenters, not AI-narrated ones.
class GuideJudge(trustedHosts: List[String], autoPublish: Boolean = false, blockedChannels: List[String] = Nil):
  private val blocked = blockedChannels.map(_.trim.toLowerCase).toSet

  def isBlocked(channel: String): Boolean = blocked(channel.trim.toLowerCase)

  /** A link as found, published at once only if the crawler is sure and may publish by itself. */
  def found(url: String, confident: Boolean, source: Option[String], detail: Option[String]): GuideLink =
    val status = if confident && autoPublish then GuideStatus.Live else GuideStatus.Review
    GuideLink(url, status, source, detail, confident, Some(url))

  def rulebook(found: FoundRulebook, check: LinkCheck): Option[GuideLink] =
    // Only a PDF it opened: a page may hold only a download link that expires, or none at all.
    val sure = found.seen && found.edition == EditionMatch.ThisEdition && check == LinkCheck.OpensPdf &&
      WebAddress.isOn(trustedHosts, found.url)
    Option.when(isReal(found.seen, check))(this.found(found.url, sure, Some(found.source), found.editionDetail))

  // A YouTube address is stored in one spelling, without the tracking parts searches add.
  def video(found: FoundVideo, check: LinkCheck, gameName: String): Option[GuideLink] =
    val url = WebAddress.youTubeId(found.url).fold(found.url)(WebAddress.youTube)
    check match
      case LinkCheck.OpensVideo(_, channel) if isBlocked(channel) => None
      case LinkCheck.OpensVideo(title, channel) =>
        Some(this.found(url, VideoTitle.teaches(title, gameName), Some(channel), Some(title)))
      case _ => Option.when(isReal(found.seen, check))(this.found(url, confident = false, None, None))

  // An address that was never in a search result, and can't be opened to check, may be made up.
  private def isReal(seen: Boolean, check: LinkCheck): Boolean = check match
    case LinkCheck.Broken  => false
    case LinkCheck.Blocked => seen
    case _                 => true
