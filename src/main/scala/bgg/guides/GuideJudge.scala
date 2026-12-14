package bgg.guides

// Decides which links are published without a person looking, which wait for one, and which are
// dropped.
class GuideJudge(trustedHosts: List[String]):

  def rulebook(found: FoundRulebook, check: LinkCheck): Option[GuideLink] =
    val sure = found.seen && found.edition == EditionMatch.ThisEdition && WebAddress.isOn(trustedHosts, found.url)
    val published = if sure then GuideStatus.Live else GuideStatus.Review
    Option.when(isReal(found.seen, check))(
      GuideLink(found.url, published, Some(found.source), found.editionDetail)
    )

  def video(found: FoundVideo, check: LinkCheck, gameName: String): Option[GuideLink] =
    check match
      case LinkCheck.OpensVideo(title, channel) =>
        val status = if VideoTitle.teaches(title, gameName) then GuideStatus.Live else GuideStatus.Review
        Some(GuideLink(found.url, status, Some(channel), Some(title)))
      case _ => Option.when(isReal(found.seen, check))(GuideLink(found.url, GuideStatus.Review))

  // An address that was never in a search result, and can't be opened to check, may be made up.
  private def isReal(seen: Boolean, check: LinkCheck): Boolean = check match
    case LinkCheck.Broken  => false
    case LinkCheck.Blocked => seen
    case _                 => true
