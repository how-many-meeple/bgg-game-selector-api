package bgg.guides

import bgg.bggapi.{BggVideo, GameWithVideos, VideoSource}
import bgg.domain.{Fail, GameData}
import com.typesafe.scalalogging.StrictLogging

import java.time.temporal.ChronoUnit
import java.time.{Duration, Instant}

case class CrawlSummary(searched: Int, published: Int, forReview: Int, costUsd: BigDecimal)

/** Looks for the guides of a few stored games at a time, most rated first.
  *
  * Searches cost money, so no more than dailyLimit games are searched in a UTC day, however often it runs: every search
  * is recorded before it starts, and one that can't be recorded isn't made.
  */
class GuideCrawler(
    games: StoredGames,
    store: GuideStore,
    videos: VideoSource,
    finder: GuideFinder,
    checker: LinkChecker,
    judge: GuideJudge,
    dailyLimit: Int,
    clock: () => Instant
) extends StrictLogging:
  import GuideCrawler.*

  def run(): CrawlSummary =
    val startedAt = clock()
    val due = if dailyLimit > 0 then selectDue(startedAt) else Nil
    val records = due.iterator
      .takeWhile(_ => Duration.between(startedAt, clock()).compareTo(StartWindow) < 0)
      .map(search)
      .takeWhile(_ != Outcome.Stop)
      .collect { case Outcome.Searched(record) => record }
      .toList
    summarise(records)

  private def selectDue(now: Instant): List[Due] =
    val records = store.loadAll().map(r => r.gameId -> r).toMap
    val today = now.truncatedTo(ChronoUnit.DAYS)
    val leftToday = dailyLimit - records.values.count(!_.searchedAt.isBefore(today))
    if leftToday <= 0 then Nil
    else
      games
        .all()
        .filter(_.usersRated >= MinRatings)
        .map(game => Due(game, records.get(game.id)))
        .filter(_.known.forall(isDue(_, now)))
        .sortBy(-_.game.usersRated)
        .take(leftToday)

  // With both links chosen by a person there is nothing left to find.
  private def isDue(record: GuideRecord, now: Instant): Boolean =
    !record.nextSearchAt.isAfter(now) && !(isPinned(record.rulebook) && isPinned(record.video))

  private def search(due: Due): Outcome =
    videos.fetchGameWithVideos(due.game.id) match
      case Left(Fail.BggRateLimited(reason)) =>
        logger.warn(s"BGG unavailable, stopping: $reason")
        Outcome.Stop
      case Left(fail) =>
        logger.warn(s"Skipping ${due.game.name}: $fail")
        Outcome.Skipped
      case Right(found) => findGuides(found, recordStart(due))

  private def recordStart(due: Due): GuideRecord =
    val now = clock()
    val started = due.known
      .getOrElse(GuideRecord(due.game.id, due.game.name, None, None, now, now))
      .copy(searchedAt = now, nextSearchAt = now.plus(RetryFailedAfter), costUsd = 0)
    store.save(started)
    started

  private def findGuides(found: GameWithVideos, known: GuideRecord): Outcome =
    val bggVideo = if isPinned(known.video) then None else findBggVideo(found, known)
    val videoNeed =
      if isPinned(known.video) || bggVideo.isDefined then VideoNeed.AlreadyFound else VideoNeed.Wanted
    if isPinned(known.rulebook) && videoNeed == VideoNeed.AlreadyFound then
      Outcome.Searched(finish(known, WebGuides(None, bggVideo, costUsd = 0, rulebookIsPdf = false)))
    else
      val rejected = List(known.rulebook, known.video).flatten.filter(_.status == GuideStatus.Rejected).map(_.url)
      searchWeb(GuideSearch(found.game, videoNeed, rejected), rulebookWanted = !isPinned(known.rulebook)) match
        case Left(GuideSearchFailure.Unavailable(reason)) =>
          logger.error(s"Search unavailable, stopping: $reason")
          Outcome.Stop
        case Left(GuideSearchFailure.NoAnswer(reason, cost)) =>
          logger.warn(s"No answer for ${known.name}: $reason")
          Outcome.Searched(recordFailure(known, bggVideo, cost))
        case Right(web) => Outcome.Searched(finish(known, web.copy(video = bggVideo.orElse(web.video))))

  private def findBggVideo(found: GameWithVideos, known: GuideRecord): Option[GuideLink] =
    found.videos.iterator
      .filter(isLesson(_, found.game))
      .flatMap(video => WebAddress.youTubeId(video.url).map(id => video -> WebAddress.youTube(id)))
      .filterNot((_, url) => isRejected(known.video, url))
      .take(MaxVideoChecks)
      .map((video, url) => (video, url, checker.check(url)))
      .collectFirst {
        // BGG's title and language may be a translation: YouTube's own title must teach in English too.
        case (_, url, LinkCheck.OpensVideo(title, channel))
            if VideoTitle.teaches(title, found.game.name) && !judge.isBlocked(channel) =>
          judge.found(url, confident = true, Some(channel), Some(title))
        // YouTube won't describe a video that can't be embedded, but it still plays there.
        case (video, url, LinkCheck.Blocked) => judge.found(url, confident = true, None, Some(video.title))
      }

  private def isLesson(video: BggVideo, game: GameData): Boolean =
    video.category == "instructional" && video.language == "English" && VideoTitle.teaches(video.title, game.name)

  // A second search is only worth paying for when the rulebook it may find would be used.
  private def searchWeb(search: GuideSearch, rulebookWanted: Boolean): Either[GuideSearchFailure, WebGuides] =
    finder.find(search).map { found =>
      val judged = judgeLinks(found, search)
      found.rulebook
        .filter(_ => rulebookWanted && !judged.rulebookIsPdf)
        .fold(judged)(first => searchAgain(search, judged, first.url))
    }

  // Once more, because the rulebook found doesn't open or isn't a PDF. What the first search did find
  // is kept, and a page it found stays unless a PDF replaces it.
  private def searchAgain(search: GuideSearch, first: WebGuides, unusedUrl: String): WebGuides =
    val videoNeed = if first.video.isDefined then VideoNeed.AlreadyFound else search.video
    val again = search.copy(video = videoNeed, avoid = unusedUrl :: search.avoid)
    finder.find(again) match
      case Right(found) =>
        val second = judgeLinks(found, again)
        val rulebook = if second.rulebookIsPdf then second.rulebook else first.rulebook.orElse(second.rulebook)
        WebGuides(
          rulebook,
          first.video.orElse(second.video),
          first.costUsd + second.costUsd,
          second.rulebookIsPdf
        )
      case Left(GuideSearchFailure.NoAnswer(reason, cost)) =>
        logger.warn(s"No answer to the second search for ${search.game.name}: $reason")
        first.copy(costUsd = first.costUsd + cost)
      case Left(GuideSearchFailure.Unavailable(reason)) =>
        logger.warn(s"Second search for ${search.game.name} unavailable: $reason")
        first

  private def judgeLinks(found: FoundGuides, search: GuideSearch): WebGuides =
    val rulebook = found.rulebook.map(r => r -> checker.check(r.url))
    WebGuides(
      rulebook = rulebook.flatMap((found, check) => judge.rulebook(found, check)),
      video = found.video
        .filter(_ => search.video == VideoNeed.Wanted)
        .flatMap(v => judge.video(v, checker.check(v.url), search.game.name)),
      costUsd = found.costUsd,
      rulebookIsPdf = rulebook.exists((_, check) => check == LinkCheck.OpensPdf)
    )

  // Keeps the early retry recordStart set, along with any video BGG gave.
  private def recordFailure(known: GuideRecord, bggVideo: Option[GuideLink], cost: BigDecimal): GuideRecord =
    val failed = known.copy(video = bggVideo.orElse(known.video), costUsd = cost)
    store.save(failed)
    failed

  private def finish(known: GuideRecord, found: WebGuides): GuideRecord =
    val rulebook = choose(known.rulebook, found.rulebook)
    val hasRulebook = rulebook.exists(_.status != GuideStatus.Rejected)
    val record = known.copy(
      rulebook = rulebook,
      video = choose(known.video, found.video),
      nextSearchAt = known.searchedAt.plus(if hasRulebook then RefreshAfter else RetryMissingAfter),
      costUsd = found.costUsd
    )
    store.save(record)
    logger.info(
      s"${record.name}: rulebook ${describe(record.rulebook)}, video ${describe(record.video)}, cost ${record.costUsd}"
    )
    record

  // What a person decided stands. A link already published is only replaced by another that can be
  // published, unless it no longer opens.
  private def choose(known: Option[GuideLink], found: Option[GuideLink]): Option[GuideLink] =
    val fresh = found.filterNot(link => isRejected(known, link.url))
    known match
      case Some(link) if link.status == GuideStatus.Pinned        => known
      case Some(link) if link.status == GuideStatus.Rejected      => fresh.orElse(known)
      case Some(_) if fresh.exists(_.status.isPublished)          => fresh
      case Some(link) if link.status.isPublished || fresh.isEmpty => if opens(link) then known else fresh
      case _                                                      => fresh

  private def opens(link: GuideLink): Boolean = checker.check(link.url) != LinkCheck.Broken

  private def summarise(records: List[GuideRecord]): CrawlSummary =
    val links = records.flatMap(r => List(r.rulebook, r.video).flatten)
    CrawlSummary(
      searched = records.size,
      published = links.count(_.status.isPublished),
      forReview = links.count(_.status == GuideStatus.Review),
      costUsd = records.map(_.costUsd).sum
    )

object GuideCrawler:
  // A game few people have rated rarely has guides to find.
  val MinRatings = 100
  // How long after starting a run another game may be started: the rest of the Lambda's 15 minutes
  // is for finishing it.
  val StartWindow: Duration = Duration.ofMinutes(7)
  val RefreshAfter: Duration = Duration.ofDays(365)
  val RetryMissingAfter: Duration = Duration.ofDays(120)
  val RetryFailedAfter: Duration = Duration.ofDays(7)
  private val MaxVideoChecks = 3

  private case class Due(game: StoredGame, known: Option[GuideRecord])
  private case class WebGuides(
      rulebook: Option[GuideLink],
      video: Option[GuideLink],
      costUsd: BigDecimal,
      rulebookIsPdf: Boolean
  )

  private enum Outcome:
    case Searched(record: GuideRecord)
    case Skipped, Stop

  private def isPinned(link: Option[GuideLink]): Boolean = link.exists(_.status == GuideStatus.Pinned)

  private def isRejected(known: Option[GuideLink], url: String): Boolean =
    known.exists(k => k.status == GuideStatus.Rejected && WebAddress.key(k.url) == WebAddress.key(url))

  private def describe(link: Option[GuideLink]): String = link.fold("none")(_.status.dbKey)
