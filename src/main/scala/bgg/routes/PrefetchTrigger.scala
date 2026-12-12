package bgg.routes

import bgg.bggapi.OnCacheMiss
import bgg.domain.SourceType
import com.typesafe.scalalogging.StrictLogging
import io.circe.Json
import software.amazon.awssdk.services.sfn.SfnClient
import software.amazon.awssdk.services.sfn.model.StartExecutionRequest

import java.time.Instant

trait PrefetchTrigger:
  def trigger(sourceType: SourceType, sourceId: String): Unit

  /** How requests should treat data that isn't cached: deferred to this trigger's background prefetch where there is
    * one, else fetched inline.
    */
  def onCacheMiss: OnCacheMiss

class StepFunctionsTrigger(sfnClient: SfnClient, stateMachineArn: String) extends PrefetchTrigger with StrictLogging:
  val onCacheMiss: OnCacheMiss = OnCacheMiss.Defer

  def trigger(sourceType: SourceType, sourceId: String): Unit =
    val input = Json
      .obj(
        "sourceType" -> Json.fromString(sourceType.toPathSegment),
        "sourceId" -> Json.fromString(sourceId)
      )
      .noSpaces
    val sanitizedId = sourceId.replaceAll("[^a-zA-Z0-9_-]", "_")
    val name = s"${sourceType.toPathSegment}-${sanitizedId}-${Instant.now().toEpochMilli}"
    sfnClient.startExecution(
      StartExecutionRequest
        .builder()
        .stateMachineArn(stateMachineArn)
        .name(name)
        .input(input)
        .build()
    )
    logger.debug(s"Started Step Functions execution for ${sourceType.toPathSegment}/$sourceId")

// Local backends have no prefetch pipeline: requests load what they need themselves.
class NoOpPrefetchTrigger extends PrefetchTrigger:
  def trigger(sourceType: SourceType, sourceId: String): Unit = ()
  val onCacheMiss: OnCacheMiss = OnCacheMiss.FetchLive
