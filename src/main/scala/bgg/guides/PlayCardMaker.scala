package bgg.guides

import bgg.guides.PlayCardState.*
import com.typesafe.scalalogging.StrictLogging

import java.time.temporal.ChronoUnit
import java.time.{Duration, Instant}

case class CardSummary(collected: Int, requested: Int, costUsd: BigDecimal)

/** Makes play cards from published rulebooks, in two steps a run apart: it collects the cards of batches that have
  * finished, then sends a batch for games that need one.
  *
  * Cards cost money, so no more than dailyLimit are asked for in a UTC day. Each request is recorded before it is sent,
  * so a request that can't be recorded isn't made. A card waits for a person to publish it.
  */
class PlayCardMaker(
    store: GuideStore,
    writer: PlayCardWriter,
    probe: PdfProbe,
    dailyLimit: Int,
    clock: () => Instant
) extends StrictLogging:
  import PlayCardMaker.*

  def run(): CardSummary =
    val records = store.loadAll()
    val collected = collect(records)
    val requested = if dailyLimit > 0 then request(records, clock()) else Nil
    CardSummary(collected.size, requested.size, collected.map(_.costUsd).sum)

  private def collect(records: List[GuideRecord]): List[CardResult] =
    records
      .flatMap(r => r.playCard.collect { case waiting: Requested => (waiting.batch, r) })
      .groupMap(_._1)(_._2)
      .toList
      .flatMap((batch, waiting) => collectBatch(batch, waiting))

  private def collectBatch(batch: BatchId, waiting: List[GuideRecord]): List[CardResult] =
    writer.progress(batch) match
      case Left(CardWriterFailure.Unavailable(reason)) =>
        logger.warn(s"Can't check card batch ${batch.value}: $reason")
        Nil
      case Right(BatchProgress.Working) => Nil
      case Right(BatchProgress.Ended(results)) =>
        val byGame = results.map(r => r.gameId -> r).toMap
        waiting.map { record =>
          val result = byGame.getOrElse(record.gameId, CardResult.NotWritten(record.gameId, "no result", 0))
          store.save(withResult(record, result))
          result
        }

  private def withResult(record: GuideRecord, result: CardResult): GuideRecord =
    val asked = record.playCard.getOrElse(sys.error("collected a card that was never requested"))
    val state = result match
      case CardResult.Written(_, card, cost) =>
        Made(asked.rulebookUrl, asked.requestedAt, card, GuideStatus.Review, cost, firstDraft = Some(card))
      case CardResult.NotWritten(_, reason, cost) =>
        logger.warn(s"No card for ${record.name}: $reason")
        Failed(asked.rulebookUrl, asked.requestedAt, reason, cost)
    record.copy(playCard = Some(state))

  private def request(records: List[GuideRecord], now: Instant): List[GuideRecord] =
    val today = now.truncatedTo(ChronoUnit.DAYS)
    val leftToday = dailyLimit - records.count(_.playCard.exists(!_.requestedAt.isBefore(today)))
    // The crawler searches the most rated games first, so the earliest searched come first here too.
    val wanted = records
      .sortBy(_.searchedAt)
      .iterator
      .filter(_ => leftToday > 0)
      .flatMap(record => publishedRulebook(record).filter(url => needsCard(record, url, now)).map(record -> _))
      .filter((record, url) => isPdf(record, url, now))
      .take(leftToday)
      .toList
    if wanted.isEmpty then Nil else send(wanted, now)

  private def isPdf(record: GuideRecord, url: String, now: Instant): Boolean =
    probe.probe(url) match
      case PdfCheck.IsPdf => true
      case PdfCheck.NotPdf =>
        logger.info(s"No card for ${record.name}: the rulebook isn't a PDF")
        store.save(record.copy(playCard = Some(Failed(url, now, NotPdfReason, 0))))
        false

  // Recorded as failed first, so a request that is sent but never recorded can't be sent again
  // before RetryFailedAfter. Put back as it was if the batch is refused, since nothing was spent.
  private def send(wanted: List[(GuideRecord, String)], now: Instant): List[GuideRecord] =
    wanted.foreach((record, url) => store.save(record.copy(playCard = Some(Failed(url, now, SendingReason, 0)))))
    val requests = wanted.map((record, url) => CardRequest(record.gameId, record.name, url))
    writer.submit(requests) match
      case Left(CardWriterFailure.Unavailable(reason)) =>
        logger.error(s"Can't send cards: $reason")
        wanted.foreach((record, _) => store.save(record))
        Nil
      case Right(batch) =>
        logger.info(s"Asked for ${wanted.size} cards in batch ${batch.value}")
        wanted.map { (record, url) =>
          val requested = record.copy(playCard = Some(Requested(url, now, batch)))
          store.save(requested)
          requested
        }

object PlayCardMaker:
  val RetryFailedAfter: Duration = Duration.ofDays(30)
  private val NotPdfReason = "not a PDF"
  private val SendingReason = "sending"

  private def publishedRulebook(record: GuideRecord): Option[String] =
    record.rulebook.filter(_.status.isPublished).map(_.url)

  // A card a person chose stands. Otherwise a card is made once per rulebook, and a failure is
  // tried again after a while.
  private def needsCard(record: GuideRecord, rulebookUrl: String, now: Instant): Boolean =
    record.playCard match
      case None                                                  => true
      case Some(_: Requested)                                    => false
      case Some(made: Made) if made.status == GuideStatus.Pinned => false
      case Some(failed: Failed) if failed.rulebookUrl == rulebookUrl =>
        !failed.requestedAt.plus(RetryFailedAfter).isAfter(now)
      case Some(state) => state.rulebookUrl != rulebookUrl
