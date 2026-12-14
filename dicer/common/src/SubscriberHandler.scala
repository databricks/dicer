package com.databricks.dicer.common

import java.util.concurrent.TimeUnit
import javax.annotation.concurrent.{GuardedBy, NotThreadSafe, ThreadSafe}
import scala.collection.mutable
import scala.collection.mutable.ArrayBuffer
import scala.concurrent.duration._
import scala.concurrent.{Future, Promise}
import scala.util.Random
import com.databricks.dicer.common.TargetHelper.TargetOps
import com.github.blemale.scaffeine.{Cache, Scaffeine}
import io.grpc.{Status, StatusException}
import io.prometheus.client.{CollectorRegistry, Counter, Gauge, Histogram}
import com.databricks.api.proto.dicer.common.{ClientResponseP, SyncAssignmentStateP}
import com.databricks.caching.util.CachingErrorCode.SUBSCRIBER_HANDLER_ASSIGNMENT_CACHE_AHEAD_OF_SOURCE
import com.databricks.caching.util.CachingErrorCode.SUBSCRIBER_HANDLER_WATCH_RESPONSE_NEAR_OR_EXCEEDING_LIMIT
import com.databricks.caching.util.{
  Cancellable,
  KubernetesClusterUri,
  PrefixLogger,
  SequentialExecutionContext,
  Severity,
  TickerTime,
  TokenBucket,
  ValueStreamCallback
}
import com.databricks.common.instrumentation.SCaffeineCacheInfoExporter
import com.databricks.common.serviceidentity.ServiceIdentity
import com.databricks.dicer.common.Assignment.AssignmentValueCellConsumer
import com.databricks.dicer.common.SubscriberHandler.CachedSyncAssignmentState
import com.databricks.dicer.common.SubscriberHandler.{
  ClerkInfo,
  Location,
  MetricsKey,
  ResponseType,
  SliceletInfo,
  SubscriberInfo,
  WatchResponse
}
import com.databricks.dicer.external.{AppTarget, KubernetesTarget, Target}
import com.databricks.dicer.friend.Squid
import com.databricks.rpc.RPCContext
// The Scala and Rust subscriber handlers implement the same logic, including metric label values
// such as `UNKNOWN_SENDER_CLUSTER_URI`. The pairing therefore covers the whole handler.
/**
 * An abstraction that manages all the subscribers for a given sharded set of resources. It uses the
 * given `cell` to wait for changes to assignments and informs the pending RPC callers when the
 * assignment changes. `suggestedRpcTimeout` is the timeout that the subscriber handler informs the
 * RPC sender to use for its future RPCs. `handlerLocation` indicates where the handler is running.
 *
 * @param sec the sec that protects the internal state and schedules background tasks.
 * @param target the target for which this handler is serving.
 * @param getSuggestedClerkRpcTimeoutFn the function to dynamically get the suggested watch RPC
 *                                      timeout for [[Clerk]].
 * @param suggestedSliceletRpcTimeout the suggested watch RPC timeout for [[Slicelet]].
 * @param handlerLocation the location of this handler.
 * @param assignmentRequestsPerSecond the maximum requests for client assignments
 *                                   per second, with a burst of one second of requests.
 *                                   Use Long.MaxValue for no practical limit.
 * @param random the random number generator used for adding jitter to the watch request timeouts.
 * @throws IllegalArgumentException if `assignmentRequestsPerSecond` is not positive.
 */
@ThreadSafe
class SubscriberHandler private (
    sec: SequentialExecutionContext,
    target: Target,
    getSuggestedClerkRpcTimeoutFn: () => FiniteDuration,
    suggestedSliceletRpcTimeout: FiniteDuration,
    handlerLocation: Location,
    assignmentRequestsPerSecond: Long,
    random: Random) {

  import SubscriberHandler.AssignmentDistributionLatencyTracker

  require(
    assignmentRequestsPerSecond > 0,
    "assignmentRequestsPerSecond must be positive."
  )

  private val logger = PrefixLogger.create(this.getClass, target.getLoggerPrefix)

  /** Pre-computed metric children, cached to avoid repeated label hashing on every call. */
  private val loadShedCounterChild: Counter.Child =
    SubscriberHandlerMetrics.watchRequestsLoadShed.labels(
      target.getTargetClusterLabel,
      target.getTargetNameLabel,
      target.getTargetInstanceIdLabel
    )

  private val handlerLabels: Vector[String] = Vector(
    target.getTargetClusterLabel,
    target.getTargetNameLabel,
    target.getTargetInstanceIdLabel,
    handlerLocation.toString
  )
  private val clientResponseSizeChild: Histogram.Child =
    SubscriberHandlerMetrics.clientResponseSizeBytes.labels(handlerLabels: _*)
  private val watchResponseTypeChildren: Map[ResponseType, Counter.Child] =
    ResponseType.ALL.map { responseType: ResponseType =>
      responseType -> SubscriberHandlerMetrics.clientWatchResponseType.labels(
        (handlerLabels :+ responseType.metricLabel): _*
      )
    }.toMap
  private val serializedAssignmentSizeChild: Histogram.Child =
    SubscriberHandlerMetrics.serializedAssignmentSizeBytes.labels(handlerLabels: _*)
  private val lastSerializedAssignmentSizeChild: Gauge.Child =
    SubscriberHandlerMetrics.lastSerializedAssignmentSizeBytes.labels(handlerLabels: _*)
  private val speculativeDiffSizeChild: Histogram.Child =
    SubscriberHandlerMetrics.speculativeDiffAssignmentSizeBytes.labels(handlerLabels: _*)

  /**
   * Stores the assignment state proto and generation for the latest full assignment processed from
   * the assignment cell.
   * It is reused to avoid redundant proto conversions. The state is updated whenever a newer full
   * assignment is received with a higher generation number.
   */
  @GuardedBy("sec")
  private var cachedSyncAssignmentStateOpt: Option[CachedSyncAssignmentState] = None

  /**
   * Limits requests for client assignments. When the bucket is empty, messages to clients do not
   * attempt to prompt them for an assignment, even if their requests suggest that they have a more
   * recent one.
   */
  @GuardedBy("sec")
  private val assignmentRequestBucket: TokenBucket = TokenBucket.create(
    capacityInSecondsOfRate = 1,
    rate = assignmentRequestsPerSecond,
    initTime = sec.getClock.tickerTime()
  )

  /**
   * Subscriber debug name -> SubscriberInfo for those that have recently connected with the
   * SubscriberHandler.
   */
  @GuardedBy("sec")
  private val recentSubscribers: Cache[String, SubscriberInfo] =
    SCaffeineCacheInfoExporter.registerCache(
      "recent_subscribers",
      Scaffeine()
        .expireAfterAccess(SubscriberHandlerMetrics.EXPIRE_AFTER)
        .ticker(() => sec.getClock.tickerTime().nanos)
        .build()
    )

  /**
   * Handle for a repeating task that periodically updates the metrics in
   * `SubscriberHandlerMetrics`.
   *
   * Note that we do NOT just register a callback to perform clean-up before Prometheus collects
   * metrics: while the Prometheus .NET client supports registering for callbacks before metrics are
   * collected, we have no such facility in the Java client. Even if that facility existed, it would
   * be inconvenient to use as we'd need to maintain a global registry of [[SubscriberHandler]]
   * instances to figure out the latest counts per target.
   */
  private val backgroundUpdateMetricsHandle: Cancellable =
    sec.scheduleRepeating(
      "updateSubscriberMetrics",
      interval = SubscriberHandlerMetrics.EXPIRE_AFTER,
      () => {
        updateSubscriberMetrics()
      }
    )

  /**
   * Track the metric labels that we published previously, for this target. We need to track this to
   * stop publishing metrics for the keys that get removed.
   */
  @GuardedBy("sec")
  private var lastPublishedMetrics: mutable.Set[MetricsKey] = mutable.Set.empty

  /**
   * Tracks the time it takes for a new assignment to reach Slicelets. See
   * [[AssignmentDistributionLatencyTracker]] for details.
   */
  @GuardedBy("sec")
  private val assignmentDistributionLatencyTracker: AssignmentDistributionLatencyTracker =
    new AssignmentDistributionLatencyTracker(target)

  /**
   * Handles the watch request `req` and returns the response if and when it has newer information
   * about an assignment, based on `cell`. We will attempt to send a response before
   * `request.timeout` - if a newer assignment is not available then
   * [[SyncAssignmentState.KnownGeneration]] will be returned.
   *
   * @param redirect a redirect for the response that tells the sender to what is the next endpoint
   *                 to send the request to. This is defaulted to `Redirect.EMPTY` which means that
   *                 the sender should send the next request to a random endpoint.
   */
  // TODO(<internal bug>): Rework how the SubscriberHandler handles the assignment cell.
  def handleWatch(
      rpcContext: RPCContext,
      request: ClientRequest,
      cell: AssignmentValueCellConsumer,
      redirect: Redirect = Redirect.EMPTY): Future[ClientResponseP] = {
    // Explicitly store `startTime` before calling into `sec`, because the `sec` may have a queue
    // built up and we want to account for its scheduling delay. This should be the only thing we do
    // that is not performed on `sec`.
    val startTime: TickerTime = sec.getClock.tickerTime()

    sec
      .flatCall {
        // Get the caller service identity, currently for monitoring purposes and eventually for ACL
        // checking.
        val callerServiceNameOpt: Option[String] = getCallerServiceNameOpt(rpcContext)

        logger.info(
          s"Watch request: $callerServiceNameOpt, ${request.subscriberDebugName}, " +
          s"${request.subscriberData}",
          30.seconds
        )

        updateWatchMetrics(request, callerServiceNameOpt)

        if (!TargetHelper.shouldServeRequestTarget(target, request.target)) {
          // Implementation note: because of the way `SubscriberHandler` is used in the Assigner (a
          // `SubscriberHandler` is chosen to respond to a request based on a matching target), we
          // do not expect these errors to surface in the Assigner.
          Future.failed(
            new StatusException(
              Status.NOT_FOUND.withDescription(
                s"Request for target ${request.target} misrouted to handler for target $target. " +
                s"See 'Configuration: Clients' in <internal link>."
              )
            )
          )
        } else {
          replyFromCell(startTime, request, cell, redirect)
        }
      }
      .map { response: WatchResponse =>
        val responseP: ClientResponseP = response.proto
        val responseSizeBytes: Int = responseP.serializedSize
        clientResponseSizeChild.observe(responseSizeBytes.toDouble)
        watchResponseTypeChildren(response.responseType).inc()
        if (responseSizeBytes >= SubscriberHandler.WATCH_RESPONSE_SIZE_ALERT_THRESHOLD_BYTES) {
          logger.alert(
            Severity.DEGRADED,
            SUBSCRIBER_HANDLER_WATCH_RESPONSE_NEAR_OR_EXCEEDING_LIMIT,
            s"Watch response for target $target is $responseSizeBytes bytes, at or above " +
            s"${SubscriberHandler.WATCH_RESPONSE_SIZE_ALERT_THRESHOLD_BYTES} bytes (80% of the " +
            s"${WatchServerHelper.MAX_WATCH_MESSAGE_CONTENT_LENGTH_BYTES} byte limit). " +
            s"Responses exceeding the limit cause clients to receive RESOURCE_EXHAUSTED errors " +
            s"and fail to receive assignments.",
            every = 1.minute
          )
        }
        responseP
      }(sec)
  }

  /** Returns the information about the connect Clerks and Slicelets for the slicez Zpage. */
  def getSlicezData: Future[(Seq[SliceletSubscriberSlicezData], Seq[ClerkSubscriberSlicezData])] =
    sec.call {
      // Simply extract the relevant data from recentSlicelets and recentClerks.
      val sliceletData = new ArrayBuffer[SliceletSubscriberSlicezData]
      val clerkData = new ArrayBuffer[ClerkSubscriberSlicezData]
      recentSubscribers
        .asMap()
        .map(entry => {
          val (name, info): (String, SubscriberInfo) = entry
          info match {
            case SliceletInfo(_: Long, address: String) =>
              sliceletData.append(SliceletSubscriberSlicezData(name, address))
            case ClerkInfo(_: Long) =>
              clerkData.append(ClerkSubscriberSlicezData(name))
          }
        })

      (sliceletData.toSeq, clerkData.toSeq)
    }

  /** Resets metrics and stops background clean-up task. */
  def cancel(): Unit = sec.run {
    // Discard all cached debug entries.
    recentSubscribers.invalidateAll()
    updateSubscriberMetrics()

    // Stop periodically updating metrics.
    backgroundUpdateMetricsHandle.cancel(Status.CANCELLED)
  }

  /** Returns the service name of the caller that sent the RPC with `rpcContext`, if known. */
  private def getCallerServiceNameOpt(rpcContext: RPCContext): Option[String] = {
    val legacyCallerServiceNameOpt: Option[String] =
      rpcContext.getCallerIdentity.map((_: ServiceIdentity).serviceName)

    legacyCallerServiceNameOpt
  }

  /** Updates various metrics based on receiving the watch request `request`. */
  private def updateWatchMetrics(
      request: ClientRequest,
      callerServiceNameOpt: Option[String]): Unit = {
    val (subscriberInfo, isClerk): (SubscriberInfo, Boolean) = request.subscriberData match {
      case sliceletData: SliceletData =>
        // Slicelet-specific logic: update the assignment distribution latency tracker.
        assignmentDistributionLatencyTracker.onAssignmentStateReceived(
          sliceletData.squid,
          request.syncAssignmentState.getKnownGeneration,
          sec.getClock.tickerTime()
        )
        (SliceletInfo(request.version, sliceletData.squid.resourceAddress.toString), false)
      case ClerkData =>
        (ClerkInfo(request.version), true)
    }

    // Track this client in recent-subscribers collection.
    val previousValueOpt: Option[SubscriberInfo] = recentSubscribers
      .asMap()
      .put(request.subscriberDebugName, subscriberInfo)

    val metricsKey = MetricsKey(isClerk = isClerk, request.version)

    if (previousValueOpt.isEmpty) {
      // Newly inserted, eagerly update metric based on the target of the request.
      SubscriberHandlerMetrics
        .getNumSubscribersGauge(handlerLocation, request.target, metricsKey)
        .inc()
      lastPublishedMetrics.add(metricsKey)
    }

    SubscriberHandlerMetrics.incrementWatchRequestsReceived(
      handlerLocation,
      target,
      request.target,
      request.alternativeTargetOpt,
      request.clusterUriOpt,
      callerServiceNameOpt,
      metricsKey
    )
  }

  /**
   * Returns a Future which completes when an assignment useful to the `request` is available via
   * `cell`, or after the requested timeout elapses.
   */
  private def replyFromCell(
      startTime: TickerTime,
      request: ClientRequest,
      cell: AssignmentValueCellConsumer,
      redirect: Redirect): Future[WatchResponse] = {
    sec.assertCurrentContext()
    // The promise that is used to reply to the caller. Only completed on `sec`.
    val promise = Promise[WatchResponse]

    // Cancellable for the `watch` registered on `cell` below. Since we're running on the `sec`,
    // it will be initialized before being accessed in `streamCallback`.
    var streamCallbackCancellable: Cancellable = null

    // Watch the changes via the cell (e.g., the Assignment generator in the Assigner) and try to
    // complete the promise only when a higher generation assignment is available.
    val streamCallback = new ValueStreamCallback[Assignment](sec) {
      override def onSuccess(watchedAssignment: Assignment): Unit = {
        if (promise.isCompleted) {
          // If the promise is already completed, there is no point in doing anything. We don't
          // have to cancel `streamCallbackCancellable` here because it was already cancelled when
          // the promise was completed.
          logger.info(
            "Processing an assignment even though the watch response is already sent, this may " +
            "indicate the SEC is overloaded",
            every = 30.seconds
          )
        } else if (sec.getClock.tickerTime() > startTime + request.timeout) {
          // If we are past the request timeout, then it is possible the client has already timed
          // out its request (this is not always the case, since we leave some buffer in the
          // client-side RPC deadline, but we prefer to be conservative). Note that we are not
          // expected to reach here typically because we trigger a timeout below (and cancel the
          // watch) after `getWatchProcessingTimeout(request.timeout)`, which is
          // shorter than `request.timeout`. But if the `sec` is overloaded with watch requests,
          // we could end up here because we can't process the timeout soon enough.
          //
          // Thus, we focus on load shedding and simply send back
          // `SyncAssignmentState.KnownGeneration`. Why do we do this instead of trying to use the
          // cached `SyncAssignmentStateP`?
          // 1. Even with cached `SyncAssignmentStateP`, the RPC layer still has to do nontrivial
          //    work to marshal the response. Marshalling the generation alone is cheaper.
          // 2. It would add more branches and complexity to try to handle the case where we don't
          //    have the proto cached (especially once we have persistent assignments and do diffs
          //    with different generations).
          logger.info(
            "Processing an assignment after the request timeout, this may indicate the SEC is " +
            "overloaded. Returning just the known generation.",
            every = 30.seconds
          )
          loadShedCounterChild.inc()

          // TODO(<internal bug>): Consider sending
          // `max(request.getKnownGeneration, watchedAssignment.generation)` instead of
          // `watchedAssignment.generation`. If the client has a newer assignment, sending our true
          // generation here may prompt it to send its assignment back to us, inducing even more
          // work (though because this branch is taken when we're running slow, it's more likely
          // that a client-side timeout causes the client to discard the response we generate here).
          val response: WatchResponse =
            createKnownGenerationResponse(request, watchedAssignment.generation, redirect)

          // The promise is only modified on SEC, and we know above that `promise.isCompleted` was
          // false, so we can safely call `success` here.
          promise.success(response)
          streamCallbackCancellable.cancel(Status.CANCELLED)
        } else if (watchedAssignment.generation > request.getKnownGeneration) {
          // Note: The sync state is always derived from the full assignment. If we switch to
          // durable assignments in the future, the sync logic should be optimized to work with
          // partial assignment.
          val cachedState: CachedSyncAssignmentState =
            getOrUpdateCachedSyncAssignmentState(watchedAssignment)
          val (syncAssignmentStateP, responseType): (SyncAssignmentStateP, ResponseType) =
            if (cachedState.generation > watchedAssignment.generation) {
              // The cache is ahead of the watched assignment; reply with only its generation.
              (
                SyncAssignmentState.KnownGeneration(cachedState.generation).toProto,
                ResponseType.ReportServerGeneration
              )
            } else {
              val fullStateP: SyncAssignmentStateP = if (request.supportsSerializedAssignment) {
                cachedState.syncSerializedAssignmentStateP
              } else {
                cachedState.syncAssignmentStateP
              }
              // Record the full assignment size alongside the size of the diff against the
              // subscriber's known generation, to estimate the savings of distributing diffs.
              val assignmentSizeBytes: Double = fullStateP.serializedSize.toDouble
              serializedAssignmentSizeChild.observe(assignmentSizeBytes)
              lastSerializedAssignmentSizeChild.set(assignmentSizeBytes)
              speculativeDiffSizeChild.observe(
                cachedState.speculativeDiffSizeBytes(request.getKnownGeneration).toDouble
              )
              (fullStateP, ResponseType.Assignment)
            }
          val responseP: ClientResponseP = ClientResponse
            .createProtoWithSyncStateP(
              syncAssignmentStateP,
              getSuggestedRpcTimeout(request),
              redirect
            )

          // Record the time just before the assignment is sent out on the wire, so that we can
          // report it to the tracker.
          val preAssignmentDistributionTime: TickerTime = sec.getClock.tickerTime()
          promise.success(WatchResponse(responseP, responseType))
          logger.debug(s"New assignment from Watch cell: ${watchedAssignment.generation}")
          logger.info(
            s"Sending Watch reply with assignment generation ${watchedAssignment.generation} " +
            s"> request generation ${request.getKnownGeneration}",
            every = 30.seconds
          )
          // Notify the tracker if we're an Assigner distributing to a Slicelet.
          request.subscriberData match {
            case _: SliceletData =>
              assignmentDistributionLatencyTracker.onPreAssignmentDistribution(
                watchedAssignment,
                preAssignmentDistributionTime
              )
            case _ => ()
          }
          streamCallbackCancellable.cancel(Status.CANCELLED)
        }
      }
    }
    streamCallbackCancellable = cell.watch(streamCallback)

    // After starting to watch, schedule a function to cancel the watch if a new assignment is
    // not generated before the deadline expires (hence use a timeout lower than what the client
    // has indicated that it is using).
    //
    // Make sure we apply the timeout from `startTime` rather than the current time, since `sec`
    // may have a queue built up and delay the execution of this handler. But we still want to try
    // to respond to the client in time.
    val processingTimeout: FiniteDuration =
      getWatchProcessingTimeout(request.timeout)
    val elapsedTime: FiniteDuration = sec.getClock.tickerTime() - startTime
    val remainingTimeout: FiniteDuration = (processingTimeout - elapsedTime).max(0.millis)
    // Note that if we respond from the `streamCallback` above, we essentially end up leaking this
    // scheduled task. Check whether the promise completed before constructing a response, so
    // unused timers cannot consume tokens from the assignment request bucket.
    sec.schedule(
      s"$target: Watch timer",
      remainingTimeout,
      () => {
        if (!promise.isCompleted) {
          val knownGeneration: Generation =
            cell.getLatestValueOpt.map((_: Assignment).generation).getOrElse(Generation.EMPTY)
          val response: WatchResponse =
            createKnownGenerationResponse(request, knownGeneration, redirect)

          // Like above, writes to the promise are serialized through `sec`, so it follows from
          // `!promise.isCompleted` that `success` here is safe.
          promise.success(response)

          logger.info(
            s"Sending Watch reply before deadline with ${response.proto.getSyncAssignmentState}",
            every = 30.seconds
          )
          streamCallbackCancellable.cancel(Status.CANCELLED)
        }
      }
    )
    promise.future
  }

  /**
   * Creates a known-generation only response to `request` given `knownGeneration`.
   *
   * If `request` suggests that the client's assignment is more recent, the response may either
   * report `knownGeneration`, or echo the client's own generation back. The former case should
   * prompt the client to send an assignment back so that the server may catch up. The latter case
   * is used to control the potential flow of assignments into a server.
   * Echoing the client generation does not change the stored assignment or cached generation.
   */
  private def createKnownGenerationResponse(
      request: ClientRequest,
      knownGeneration: Generation,
      redirect: Redirect): WatchResponse = {
    sec.assertCurrentContext()
    val clientGeneration: Generation = request.getKnownGeneration
    val (generation, responseType): (Generation, ResponseType) =
      if (clientGeneration > knownGeneration) {
        // The client is ahead. If we've recently sent our true generation back to the maximum
        // number of clients (i.e., the bucket is empty), then just echo the client's own
        // generation. If we don't get an assignment from one of the earlier clients, we'll get
        // more opportunities to catch up when the bucket refills.
        assignmentRequestBucket.refill(sec.getClock.tickerTime())
        if (assignmentRequestBucket.tryAcquire(count = 1)) {
          (knownGeneration, ResponseType.ReportServerGeneration)
        } else {
          (clientGeneration, ResponseType.EchoClientGeneration)
        }
      } else {
        (knownGeneration, ResponseType.ReportServerGeneration)
      }
    val response = ClientResponse(
      SyncAssignmentState.KnownGeneration(generation),
      getSuggestedRpcTimeout(request),
      redirect
    )
    WatchResponse(response.toProto, responseType)
  }

  /**
   * Returns the [[CachedSyncAssignmentState]] for the given full `assignment`, updating
   * [[cachedSyncAssignmentStateOpt]] if `assignment` is newer than the cached state. The returned
   * state's generation is never less than `assignment.generation`; it is greater only if the cache
   * is ahead of `assignment` (unexpected, and alerted).
   */
  private def getOrUpdateCachedSyncAssignmentState(
      assignment: Assignment): CachedSyncAssignmentState = {
    sec.assertCurrentContext()
    // When a newer assignment is received, update the cached state as needed. Reuse it whenever
    // possible to avoid redundant proto conversions. This logic always assumes full assignments.
    // In the future, if we implement durable assignments (i.e., switch to a store backend that
    // uses non-loose incarnations), we could optimize by distributing partial diffs instead of
    // full assignments.

    // Update the cached state.
    val cachedState: CachedSyncAssignmentState = cachedSyncAssignmentStateOpt match {
      case None =>
        // First assignment received, update the cached state.
        updateCachedSyncAssignment(assignment)
      case Some(cachedState: CachedSyncAssignmentState) =>
        if (cachedState.generation < assignment.generation) {
          // Newer assignment received, update the cached state.
          updateCachedSyncAssignment(assignment)
        } else {
          // The cache is up-to-date, no update needed.
          // Note: `assignment` and the cached assignment may share the same
          // generation but theoretically have different content (e.g. if
          // different `cell`s are passed in different calls to `handleWatch`).
          // In such cases, `assignment` is ignored, which is fine - in various
          // places in the code we assume that equal generation means the
          // assignment is equal. In the worst case, subscribers will receive
          // the updated assignment when the next one is generated.
          cachedState
        }
    }
    if (cachedState.generation > assignment.generation) {
      // Stale assignment received. We don't expect this to ever actually occur given how the code
      // is currently structured, but we have added it to be defensive.
      logger.alert(
        Severity.DEGRADED,
        SUBSCRIBER_HANDLER_ASSIGNMENT_CACHE_AHEAD_OF_SOURCE,
        s"getOrUpdateCachedSyncAssignmentState got a stale assignment for $target (generation " +
        s"${assignment.generation} is less than cached generation " +
        s"${cachedState.generation}). Returning the newer cached generation instead.",
        every = 5.minutes
      )
    }
    cachedState
  }

  /** Creates and returns a [[CachedSyncAssignmentState]] from the given `assignment`. */
  private def updateCachedSyncAssignment(assignment: Assignment): CachedSyncAssignmentState = {
    val syncAssignmentState = CachedSyncAssignmentState.fromAssignment(assignment)
    cachedSyncAssignmentStateOpt = Some(syncAssignmentState)
    syncAssignmentState
  }

  /**
   * Update the gauge metrics tracking recent Clerks and Slicelets for [[target]]. Cleans up
   * subscribers that have not been recently seen from the [[recentSubscribers]] cache, since the
   * configured expiry time is otherwise only enforced lazily when individual keys are looked up.
   * Note that this is an expensive operation and should not be called too often.
   */
  private def updateSubscriberMetrics(): Unit = {
    sec.assertCurrentContext()
    recentSubscribers.cleanUp()

    // Count by (isClerk, version).
    val counts: mutable.Map[MetricsKey, Int] = mutable.Map.empty.withDefaultValue(0)
    val iterator: Iterator[(String, SubscriberInfo)] = recentSubscribers.asMap().iterator
    for (entry <- iterator) {
      val (_, info): (String, SubscriberInfo) = entry
      info match {
        case ClerkInfo(version: Long) =>
          counts(MetricsKey(isClerk = true, version)) += 1
        case SliceletInfo(version: Long, _: String) =>
          counts(MetricsKey(isClerk = false, version)) += 1
      }
    }

    // Update metrics based on `counts`.
    for (entry <- counts) {
      val (key, count): (MetricsKey, Int) = entry
      SubscriberHandlerMetrics.getNumSubscribersGauge(handlerLocation, target, key).set(count)
    }

    // Stop publishing metrics for labels that are no longer relevant.
    val currentMetrics: mutable.Set[MetricsKey] = mutable.Set(counts.keySet.toSeq: _*)
    val metricsToUnpublish: mutable.Set[MetricsKey] = lastPublishedMetrics.diff(currentMetrics)
    for (key: MetricsKey <- metricsToUnpublish) {
      SubscriberHandlerMetrics.removeNumSubscribersGauge(handlerLocation, target, key)
    }
    lastPublishedMetrics = currentMetrics
  }

  /**
   * The timeout on the server side so that the Watch RPC is "returned" rather than timed out. We
   * want to return the RPC with an empty message (no assignment) rather than let it time out since
   * a DEADLINE_EXCEEDED shows up as an error and can be confusing. Also, this model allows us to
   * return the known generation number for sync purposes.
   *
   * @param clientWatchRpcTimeout the watch RPC timeout chosen by the client, used to derive the
   *                              server-side processing timeout.
   */
  private def getWatchProcessingTimeout(clientWatchRpcTimeout: FiniteDuration): FiniteDuration = {
    // Set the server-side processing timeout before jitter as follows:
    // - If the client's watch RPC timeout is between 0 and 10 seconds, use
    //   50% of the client's watch RPC timeout. At most, this will be 5 seconds.
    // - If the client's watch RPC timeout exceeds 10 seconds, use the client's watch
    //   RPC timeout minus 5 seconds (this will be constant).
    //
    // These values are heuristic choices intended to leave enough time to successfully return
    // the RPC despite potential delays (e.g. networking delays).
    val maxClientWatchRpcTimeoutOffset: FiniteDuration = 5.seconds
    val clientWatchRpcTimeoutOffset: FiniteDuration =
      (clientWatchRpcTimeout / 2).min(maxClientWatchRpcTimeoutOffset)

    val processingTimeoutWithoutJitter: FiniteDuration =
      clientWatchRpcTimeout - clientWatchRpcTimeoutOffset

    // We add jitter to spread the periodic watch request cancellations across more CPU quota
    // periods to try to avoid processing most or all of them in synchronized bursts. Our load
    // tests have shown that this reduces CPU throttling in the Assigner, especially when
    // dealing with watch request cancellations for larger targets (i.e., 200+ Slicelets).
    //
    // NOTE: Cap the total jitter range at 5 seconds, so the jitter we apply will be at most
    // +/-2.5 seconds from the unjittered processing timeout calculated above. This cap ensures
    // that the server-side timeout, even with the maximum applicable jitter, is still guaranteed
    // to be earlier than the client's watch RPC timeout.
    //
    // Without this cap, for clients with sufficiently large watch RPC timeouts, applying jitter
    // could produce server-side timeouts that exceed the client's deadline, contrary to our
    // intent to return a response before that deadline.
    //
    // For example, with a jitter ratio of 40% (+/-20%) and a client watch RPC timeout of 35s:
    //
    //                             Server-side processing timeout:
    // Without jitter:             30s
    // With jitter, without cap:   [24s, 36s]     <-- can exceed the client's 35s deadline
    // With jitter, with cap:      [27.5s, 32.5s] <-- stays below the client's 35s deadline
    val jitterRange: Duration =
      (SubscriberHandler.PROCESSING_TIMEOUT_JITTER_RATIO * processingTimeoutWithoutJitter)
        .min(maxClientWatchRpcTimeoutOffset)

    // Sample jitter from the uniform distribution: U[-jitterRange/2, jitterRange/2).
    val jitter: Duration = (random.nextDouble() - 0.5) * jitterRange
    val processingTimeout: Duration = processingTimeoutWithoutJitter + jitter

    // NOTE: Multiplying by a Double returns a Duration. Although we expect the result to always
    // be a FiniteDuration, defensively fall back to the unjittered timeout if it is not.
    processingTimeout match {
      case processingTimeout: FiniteDuration => processingTimeout
      case _ => processingTimeoutWithoutJitter
    }
  }

  /** Returns the suggested RPC timeout. */
  private def getSuggestedRpcTimeout(clientRequest: ClientRequest): FiniteDuration = {
    clientRequest.getClientType match {
      case ClientType.Clerk => getSuggestedClerkRpcTimeoutFn()
      case ClientType.Slicelet => suggestedSliceletRpcTimeout
    }
  }
}

object SubscriberHandler {

  /**
   * Total jitter range relative to the chosen watch request processing timeout. A value of
   * 0.4 (40%) varies each request's timeout by up to 20% in either direction (+/-), which helps
   * spread out watch request cancellations for a target.
   */
  private val PROCESSING_TIMEOUT_JITTER_RATIO: Double = 0.4

  /**
   * Threshold (80% of the max watch message content length) at or above which we alert that a
   * watch response is near the limit clients enforce.
   */
  private val WATCH_RESPONSE_SIZE_ALERT_THRESHOLD_BYTES: Int =
    WatchServerHelper.MAX_WATCH_MESSAGE_CONTENT_LENGTH_BYTES * 4 / 5

  /** Response type with a fixed metric label. */
  private sealed abstract class ResponseType(val metricLabel: String)

  private object ResponseType {

    /** Carries an assignment, using either supported encoding. */
    case object Assignment extends ResponseType("Assignment")

    /** Reports the actual server generation, regardless of the client generation. */
    case object ReportServerGeneration extends ResponseType("ReportServerGeneration")

    /** Echoes the client generation because the rate limit suppresses an assignment request. */
    case object EchoClientGeneration extends ResponseType("EchoClientGeneration")

    /** All response types, used to initialize the counters. */
    val ALL: Vector[ResponseType] =
      Vector(Assignment, ReportServerGeneration, EchoClientGeneration)
  }

  /** Keeps the response type with the proto until the watch completes. */
  private case class WatchResponse(proto: ClientResponseP, responseType: ResponseType)

  /** The location of the handler. */
  sealed trait Location
  object Location {
    case object Assigner extends Location { override def toString: String = "Assigner" }

    case object Slicelet extends Location { override def toString: String = "Slicelet" }

    case object Clerk extends Location { override def toString: String = "Clerk" }
  }

  /**
   * Creates a subscriber handler with a fresh RNG for watch processing timeout jitter.
   *
   * @param sec the sec that protects the internal state and schedules background tasks.
   * @param target the target for which this handler is serving.
   * @param getSuggestedClerkRpcTimeoutFn the function to dynamically get the suggested watch RPC
   *                                      timeout for [[Clerk]].
   * @param suggestedSliceletRpcTimeout the suggested watch RPC timeout for [[Slicelet]].
   * @param handlerLocation the location of this handler.
   * @param assignmentRequestsPerSecond the maximum requests for client assignments
   *                                   per second, with a burst of one second of requests.
   *                                   Use Long.MaxValue for no practical limit.
   */
  @throws[IllegalArgumentException](
    "if assignmentRequestsPerSecond is not positive"
  )
  def create(
      sec: SequentialExecutionContext,
      target: Target,
      getSuggestedClerkRpcTimeoutFn: () => FiniteDuration,
      suggestedSliceletRpcTimeout: FiniteDuration,
      handlerLocation: Location,
      assignmentRequestsPerSecond: Long): SubscriberHandler = {
    new SubscriberHandler(
      sec,
      target,
      getSuggestedClerkRpcTimeoutFn,
      suggestedSliceletRpcTimeout,
      handlerLocation,
      assignmentRequestsPerSecond,
      random = new Random()
    )
  }

  /** Trait that stores information for either a Clerk or Slicelet, for metrics purposes. */
  sealed trait SubscriberInfo

  /** Track the client code version of Clerks. */
  case class ClerkInfo(version: Long) extends SubscriberInfo

  /** Track the code version and address of Slicelets. */
  case class SliceletInfo(version: Long, address: String) extends SubscriberInfo

  /**
   * Track the information relevant for metrics labels. If `isClerk` is false then it is a
   * Slicelet.
   */
  case class MetricsKey(isClerk: Boolean, version: Long) {

    /** The metric label value to use for the `type` label. */
    def typeLabel: String = if (isClerk) "Clerk" else "Slicelet"

    /** The metric label value to use for the `version` label. */
    def versionLabel: String = version.toString
  }

  /**
   * Attempts to provide a **rough** measure on assignment distribution latency from the Assigner to
   * Slicelets (the time it takes for all resources to sync on a new assignment). It is rough for
   * many reasons:
   *
   * 1. It is measured based only on what the Assigner observes. That is, a distribution time
   *    measurement begins when a new assignment with generation G is first sent to a subscriber,
   *    and ends when the Assigner has observed that all subscribers know generation G (note that
   *    reporting knowledge of a future generation G' > G does not prove receipt of G, since the
   *    subscriber may have skipped G, and therefore cancels the measurement). From this
   *    perspective, the estimate is conservative, since it includes delays due to network latency.
   * 2. Since the tracker cannot know if an unhealthy resource ever learns of an assignment, it only
   *    measures the distribution time to healthy resources (those in the assignment). From this
   *    perspective, the estimate can be optimistic, since in some cases an unhealthy (unassigned)
   *    resource may never learn of the new assignment.
   * 3. Since the tracker cannot know if the Assigner is split brained and another Assigner has sent
   *    out a given assignment first, the estimate can be optimistic in this case as well since the
   *    distribution began earlier than the tracker is aware of.
   * 4. At Assigner startup, the tracker may potentially track an assignment which is the existing
   *    assignment that is already distributed. A more complex implementation could minimize the
   *    probability of this happening, but the purpose of this tracker is provide rough estimates,
   *    so simplicity is preferred.
   */
  @NotThreadSafe
  private class AssignmentDistributionLatencyTracker(target: Target) {
    import AssignmentDistributionLatencyTracker.TrackerState._
    import AssignmentDistributionLatencyTracker._

    /** The latest assignment generation in existence that the tracker is aware of. */
    private var latestGeneration: Generation = Generation.EMPTY

    /** The current state of the tracker. */
    private var trackerState: TrackerState = AwaitingNewAssignmentDistribution

    /** The prometheus histogram for the given `target`. */
    private val distributionLatencyHistogram: Histogram.Child = {
      histogram.labels(
        target.getTargetClusterLabel,
        target.getTargetNameLabel,
        target.getTargetInstanceIdLabel
      )
    }

    /** Notifies the tracker that the resource with `squid` knows at least `knownGeneration`. */
    def onAssignmentStateReceived(
        squid: Squid,
        knownGeneration: Generation,
        tickerTime: TickerTime): Unit = {
      trackerState match {
        case AwaitingNewAssignmentDistribution => // Not tracking, no distribution to complete.
        case AwaitingDistributionCompletion(
            startTime: TickerTime,
            pendingResources: mutable.Set[Squid]
            ) =>
          if (knownGeneration == latestGeneration) {
            pendingResources.remove(squid)
            if (pendingResources.isEmpty) {
              val elapsedSeconds: Double = (tickerTime - startTime).toMicros / 1e6
              distributionLatencyHistogram.observe(elapsedSeconds)
              trackerState = AwaitingNewAssignmentDistribution
            }
          } else if (knownGeneration > latestGeneration) {
            // The resource is ahead of the assignment generation that we're tracking. This could be
            // because we're a new Assigner and not yet up to speed on the current assignment, or
            // maybe there's another Assigner that's advanced the assignment. Whatever the reason,
            // we can no longer track the distribution of `latestGeneration` since we don't know if
            // the resource ever received it (may have been skipped). Abort tracking.
            trackerState = AwaitingNewAssignmentDistribution
          }
      }

      // Advance `latestGeneration`, if needed.
      if (knownGeneration > latestGeneration) {
        latestGeneration = knownGeneration
      }
    }

    /**
     * Notifies the tracker about an assignment that is about to be distributed to a resource (`now`
     * should be a time just before the assignment is sent). The tracker detects if this marks the
     * beginning of a new assignment distribution (in its estimation, see next), and, if so, starts
     * tracking its progress. Note that even so, it's not necessarily the case that this Assigner is
     * the first to distribute the assignment to a subscriber, so in rare cases the tracker may
     * underestimate the distribution latency since the distribution began through another Assigner
     * before the tracking on this Assigner started.
     */
    def onPreAssignmentDistribution(assignment: Assignment, tickerTime: TickerTime): Unit = {
      // If `assignment` is newer than any the tracker is aware of, start tracking it. Note that
      // this may abort any outstanding tracking of an older assignment.
      if (assignment.generation > latestGeneration) {
        latestGeneration = assignment.generation
        trackerState = AwaitingDistributionCompletion(
          startTime = tickerTime,
          pendingResources = {
            mutable.HashSet[Squid]() ++= assignment.assignedResources
          }
        )
      }
    }
  }

  private object AssignmentDistributionLatencyTracker {

    private val histogram = Histogram
      .build()
      .name("dicer_assigner_assignment_distribution_latency_seconds")
      .help(
        "The time it takes for the Assigner to observe that all assigned resources " +
        "have received a newly distributed assignment."
      )
      .labelNames("targetCluster", "targetName", "targetInstanceId")
      .buckets({
        // Buckets are in seconds.
        val buckets = ArrayBuffer[Double]()
        // Initial measurements indicate that latencies are typically low 10s of milliseconds but
        // can reach up to low 100s of milliseconds. To get some reasonable visibility into this
        // range without excessive bucketing, we use a growth factor of 1.4 in the range
        // [2.744ms, 1s) (yielding 18 buckets), and then a growth factor of 2 beyond that in the
        // range [1s, 128s] (yielding 8 buckets), for a total of 27 buckets including +Inf. The
        // histogram is labeled per target, and assignment distribution is expected to take more
        // than 1.96ms and at most 128s, so finer low buckets or a longer tail only add series.
        // 2.744ms = 1ms * 1.4^3, so every boundary matches the earlier [1ms, 1024s] layout.
        var bucket: FiniteDuration = 2744.microseconds
        while (bucket < 1.second) {
          buckets.append(bucket.toUnit(TimeUnit.SECONDS))
          bucket = bucket.mul(1400).div(1000) // i.e. *= 1.4
        }
        bucket = 1.second
        while (bucket <= 128.seconds) {
          buckets.append(bucket.toUnit(TimeUnit.SECONDS))
          bucket *= 2
        }
        buckets.toSeq
      }: _*)
      .register(CollectorRegistry.defaultRegistry)

    /** State of the tracker. */
    sealed trait TrackerState

    private object TrackerState {

      /**
       * The tracker is waiting for the start of a new assignment distribution, which begins when
       * the Assigner distributes an assignment generation that is higher than any that the tracker
       * has seen before.
       */
      object AwaitingNewAssignmentDistribution extends TrackerState

      /**
       * The tracker is waiting for the completion of an assignment distribution which began at
       * `startTime` and has `pendingResources` left before distribution is complete. Distribution
       * concludes when all assigned resources report that they know exactly the assignment
       * generation that triggered the distribution tracking (i.e. `latestGeneration`).
       *
       * Invariant: `pendingResources` is non-empty.
       */
      case class AwaitingDistributionCompletion(
          startTime: TickerTime,
          pendingResources: mutable.Set[Squid])
          extends TrackerState
    }

    object forTest {

      /** Returns the assignment distribution latency histogram child for `target`. */
      def getHistogram(target: Target): Histogram.Child =
        histogram.labels(
          target.getTargetClusterLabel,
          target.getTargetNameLabel,
          target.getTargetInstanceIdLabel
        )
    }
  }

  /**
   * Stores the proto representation of [[SyncAssignmentState]] along with its generation.
   * It is used to avoid redundant proto conversions of the same assignment when handling watch
   * requests from different clients.
   *
   * @param syncAssignmentStateP The proto representation of the state containing a *full*
   *                             assignment. This is used when the client does not support receiving
   *                             a serialized assignment.
   * @param syncSerializedAssignmentStateP The proto representation of the state containing a
   *                                       *serialized full* assignment. This is used when the
   *                                       client supports receiving a serialized assignment.
   * @param generation The generation of the assignment.
   */
  private class CachedSyncAssignmentState private (
      assignment: Assignment,
      val syncAssignmentStateP: SyncAssignmentStateP,
      val syncSerializedAssignmentStateP: SyncAssignmentStateP,
      val generation: Generation
  ) {

    /**
     * Memoized speculative diff sizes, in bytes, for the current assignment, keyed by the
     * subscriber's known assignment generation.
     */
    private val speculativeDiffSizeMemo: mutable.Map[Generation, Int] = mutable.Map.empty

    /**
     * Returns the speculative diff size, in bytes, of the assignment against the given known
     * generation. Because it's expensive to compute, the result is memoized.
     */
    def speculativeDiffSizeBytes(knownGeneration: Generation): Int = {
      speculativeDiffSizeMemo.getOrElseUpdate(
        knownGeneration,
        assignment.speculativeDiffSizeBytes(knownGeneration)
      )
    }
  }

  private object CachedSyncAssignmentState {

    /**
     * Creates a [[CachedSyncAssignmentState]] from the given full `assignment`.
     *
     * Note: This method takes in an Assignment rather than a DiffAssignment because we only cache
     * full assignments, not partial ones. Revisit this if the cache logic needs to support partial
     * assignments.
     */
    def fromAssignment(assignment: Assignment): CachedSyncAssignmentState = {
      val diffAssignment: DiffAssignment = assignment.toDiff(Generation.EMPTY)
      val (newState, newSerializedState): (SyncAssignmentStateP, SyncAssignmentStateP) =
        SyncAssignmentState.KnownAssignment.toCachedProtos(diffAssignment)
      new CachedSyncAssignmentState(assignment, newState, newSerializedState, assignment.generation)
    }
  }

  object forTestStatic {

    /**
     * Creates a subscriber handler with the supplied RNG for watch processing timeout jitter.
     *
     * @param sec the sec that protects the internal state and schedules background tasks.
     * @param target the target for which this handler is serving.
     * @param getSuggestedClerkRpcTimeoutFn the function to dynamically get the suggested watch RPC
     *                                      timeout for [[Clerk]].
     * @param suggestedSliceletRpcTimeout the suggested watch RPC timeout for [[Slicelet]].
     * @param handlerLocation the location of this handler.
     * @param assignmentRequestsPerSecond the maximum requests for client assignments
     *                                   per second, with a burst of one second of requests.
     *                                   Use Long.MaxValue for no practical limit.
     * @param random the random number generator used for adding jitter to the watch request
     *               timeouts.
     */
    @throws[IllegalArgumentException](
      "if assignmentRequestsPerSecond is not positive"
    )
    def create(
        sec: SequentialExecutionContext,
        target: Target,
        getSuggestedClerkRpcTimeoutFn: () => FiniteDuration,
        suggestedSliceletRpcTimeout: FiniteDuration,
        handlerLocation: Location,
        assignmentRequestsPerSecond: Long,
        random: Random): SubscriberHandler = {
      new SubscriberHandler(
        sec,
        target,
        getSuggestedClerkRpcTimeoutFn,
        suggestedSliceletRpcTimeout,
        handlerLocation,
        assignmentRequestsPerSecond,
        random
      )
    }

    /** Returns the assignment distribution latency histogram child for `target`. */
    def getAssignmentDistributionLatencyHistogram(target: Target): Histogram.Child =
      AssignmentDistributionLatencyTracker.forTest.getHistogram(target)
  }
}

/** Prometheus metrics reported by [[SubscriberHandler]] instances in this process. */
object SubscriberHandlerMetrics {

  /**
   * The `senderClusterUri` label value used when a watch request did not carry a sender cluster
   * URI. Non-empty so that queries can tell it apart from a handler running a binary that predates
   * the label, whose series carry no `senderClusterUri` at all.
   */
  private val UNKNOWN_SENDER_CLUSTER_URI: String = "unknown"

  /**
   * Histogram buckets for serialized assignment and response sizes in bytes. These histograms are
   * labeled per target, so the bucket count is kept small: boundaries grow 4x from 1 KiB to 1 MiB,
   * which covers nearly all responses, then mark 2 MiB, 3 MiB and the gRPC limit (currently 4 MiB,
   * see [[WatchServerHelper.MAX_WATCH_MESSAGE_CONTENT_LENGTH]]), with one boundary beyond it to
   * capture outliers.
   */
  private val SERIALIZED_ASSIGNMENT_SIZE_BUCKETS: Array[Double] = {
    val kib: Double = 1024
    val mib: Double = 1024 * kib
    Array(kib, 4 * kib, 16 * kib, 64 * kib, 256 * kib, mib, 2 * mib, 3 * mib, 4 * mib, 8 * mib)
  }

  /**
   * Histogram of the sizes, in bytes, of the serialized assignment state protos distributed by
   * subscriber handlers, labeled by target and handler location.
   */
  private[common] val serializedAssignmentSizeBytes: Histogram = Histogram
    .build()
    .name("dicer_serialized_assignment_size_bytes_histogram")
    .help(
      "The size of serialized assignment state protos distributed by SubscriberHandler in bytes"
    )
    .labelNames("targetCluster", "targetName", "targetInstanceId", "handlerLocation")
    .buckets(SERIALIZED_ASSIGNMENT_SIZE_BUCKETS: _*)
    .register()

  /** Size in bytes of the last full assignment state sent for each target and handler location. */
  private[common] val lastSerializedAssignmentSizeBytes: Gauge = Gauge
    .build()
    .name("dicer_last_serialized_assignment_size_bytes")
    .help(
      "Size in bytes of the last serialized assignment state proto distributed by SubscriberHandler"
    )
    .labelNames("targetCluster", "targetName", "targetInstanceId", "handlerLocation")
    .register()

  /**
   * Histogram of the sizes, in bytes, of the [[ClientResponseP]] protos distributed by subscriber
   * handlers, labeled by target and handler location.
   */
  private[common] val clientResponseSizeBytes: Histogram = Histogram
    .build()
    .name("dicer_client_response_size_bytes_histogram")
    .help("Size of ClientResponseP protos distributed by SubscriberHandler in bytes")
    .labelNames("targetCluster", "targetName", "targetInstanceId", "handlerLocation")
    .buckets(SERIALIZED_ASSIGNMENT_SIZE_BUCKETS: _*)
    .register()

  /** Counts completed watch responses by target, handler location, and response type. */
  private[common] val clientWatchResponseType: Counter = Counter
    .build()
    .name("dicer_client_watch_response_type_total")
    .help("Number of completed watch responses by response type")
    .labelNames(
      "targetCluster",
      "targetName",
      "targetInstanceId",
      "handlerLocation",
      "responseType"
    )
    .register()

  /**
   * Histogram of the sizes, in bytes, of the diff assignment a subscriber handler would distribute
   * against each subscriber's known generation, labeled by target and handler location. Used to
   * estimate the savings of distributing diffs instead of full assignments.
   */
  private[common] val speculativeDiffAssignmentSizeBytes: Histogram = Histogram
    .build()
    .name("dicer_speculative_diff_assignment_size_bytes_histogram")
    .help(
      "Size in bytes of the incremental diff SubscriberHandler would distribute against each " +
      "subscriber's source generation; compare its sum rate to " +
      "dicer_serialized_assignment_size_bytes_histogram to estimate assignment-diff savings"
    )
    .labelNames("targetCluster", "targetName", "targetInstanceId", "handlerLocation")
    .buckets(SERIALIZED_ASSIGNMENT_SIZE_BUCKETS: _*)
    .register()

  /**
   * Named tuple for SubscriberHandler "matched-" metric labels.
   *
   * @param matchedName stringified boolean representing whether the handler's target name matched
   *                    the watch request's target name.
   * @param matchedCluster stringified boolean representing whether the handler's target cluster
   *                       matched the watch request's target cluster. If the handler target or
   *                       request target does not have an associated cluster, this field should
   *                       still be "true" if handler and request targets are equal.
   * @param matchedInstanceId stringified boolean representing whether the handler's target instance
   *                          ID matched the watch request's target instance ID. If the handler
   *                          target or request target does not have an associated instance ID, this
   *                          field should still be "true" if handler and request targets are equal.
   */
  private[common] case class TargetMatchedLabels(
      matchedName: String,
      matchedCluster: String,
      matchedInstanceId: String)

  /**
   * Minimum time after a subscriber last watched that it remains in the recent Clerks or Slicelets
   * caches. We expect subscriber entries to be cleared up within twice this interval in the general
   * case, as the contents of caches are lazily maintained on access and periodically cleaned up at
   * this same interval as a backstop.
   */
  private[common] val EXPIRE_AFTER: FiniteDuration = 10.minutes

  /**
   * Gauge of the number of Clerks and Slicelets that recently watched a subscriber handler, labeled
   * by target, subscriber type, client code version and handler location.
   */
  private val numSubscribers: Gauge = Gauge
    .build()
    .name("dicer_subscriber_num_subscribers")
    .labelNames(
      "targetCluster",
      "targetName",
      "targetInstanceId",
      "type",
      "version",
      "handlerLocation"
    )
    .help(
      "The number of Clerks/Slicelets connected with the SubscriberHandler in the last few " +
      "minutes, along with their client code version and the location of the handler"
    )
    .register()

  /**
   * A counter tracking the number of watch requests received by the subscriber handler.
   *
   * @note the counter has two additional labels: `matchedName` and `matchedCluster`, to track
   *       whether the target of the handler and the target specified in the client request
   *       matches. This greatly simplifies the logic of computing mismatches in the dashboard /
   *       alerts (otherwise we would need complex query to check inequality on the labels).
   * @note the counter also carries the request's optional `alternativeTarget` as the
   *       `alternativeTargetName` / `alternativeTargetInstanceId` labels (both empty when the
   *       request did not populate it). These labels allow us to detect whether all
   *       subscribers with a given `request.target` are sending the same
   *       `request.alternativeTargetOpt`.
   */
  private val watchRequestsReceived: Counter = Counter
    .build()
    .name("dicer_watch_requests_total")
    .help("The number of watch requests received by the SubscriberHandler")
    .labelNames(
      "handlerTargetCluster",
      "handlerTargetName",
      "handlerTargetInstanceId",
      "requestTargetCluster",
      "requestTargetName",
      "requestTargetInstanceId",
      "callerService",
      "type",
      "version",
      "handlerLocation",
      "matchedName",
      "matchedCluster",
      "matchedInstanceId",
      "alternativeTargetName",
      "alternativeTargetInstanceId",
      "senderClusterUri"
    )
    .register(CollectorRegistry.defaultRegistry)

  /**
   * A counter tracking the number of watch requests where we processed an assignment after the
   * timeout in the request. In these cases, we shed load and always return
   * [[SyncAssignmentState.KnownGeneration]] rather than the actual assignment. This likely
   * indicates the SEC is overloaded.
   */
  private[common] val watchRequestsLoadShed: Counter = Counter
    .build()
    .name("dicer_watch_requests_load_shed_total")
    .help(
      "The number of watch requests that took too long to process on the server and were " +
      "load shed"
    )
    .labelNames(
      "targetCluster",
      "targetName",
      "targetInstanceId"
    )
    .register(CollectorRegistry.defaultRegistry)

  /**
   * Returns the child of the number-of-subscribers gauge for subscribers of the type and version in
   * `metricsKey` watching the handler for `target` at `location`.
   */
  def getNumSubscribersGauge(
      location: SubscriberHandler.Location,
      target: Target,
      metricsKey: MetricsKey): Gauge.Child = {
    numSubscribers.labels(
      target.getTargetClusterLabel,
      target.getTargetNameLabel,
      target.getTargetInstanceIdLabel,
      metricsKey.typeLabel,
      metricsKey.versionLabel,
      location.toString
    )
  }

  /**
   * Removes the child of the number-of-subscribers gauge for subscribers of the type and version in
   * `metricsKey` watching the handler for `target` at `location`, so that it is no longer reported.
   */
  def removeNumSubscribersGauge(
      location: SubscriberHandler.Location,
      target: Target,
      metricsKey: MetricsKey): Unit = {
    numSubscribers.remove(
      target.getTargetClusterLabel,
      target.getTargetNameLabel,
      target.getTargetInstanceIdLabel,
      metricsKey.typeLabel,
      metricsKey.versionLabel,
      location.toString
    )
  }

  /** Increments the number of watch requests received by the handler. */
  def incrementWatchRequestsReceived(
      location: SubscriberHandler.Location,
      handlerTarget: Target,
      requestTarget: Target,
      alternativeTargetOpt: Option[AppTarget],
      senderClusterUriOpt: Option[KubernetesClusterUri],
      callerServiceNameOpt: Option[String],
      metricsKey: MetricsKey): Unit = {
    val callerService: String = callerServiceNameOpt.getOrElse("unknown")

    val matchedLabels: TargetMatchedLabels =
      getWatchRequestTargetMatchedLabels(handlerTarget, requestTarget)

    val (alternativeTargetName, alternativeTargetInstanceId): (String, String) =
      getAlternativeTargetLabels(alternativeTargetOpt)

    watchRequestsReceived
      .labels(
        handlerTarget.getTargetClusterLabel,
        handlerTarget.getTargetNameLabel,
        handlerTarget.getTargetInstanceIdLabel,
        requestTarget.getTargetClusterLabel,
        requestTarget.getTargetNameLabel,
        requestTarget.getTargetInstanceIdLabel,
        callerService,
        metricsKey.typeLabel,
        metricsKey.versionLabel,
        location.toString,
        matchedLabels.matchedName,
        matchedLabels.matchedCluster,
        matchedLabels.matchedInstanceId,
        alternativeTargetName,
        alternativeTargetInstanceId,
        getSenderClusterUriLabel(senderClusterUriOpt)
      )
      .inc()
  }

  /**
   * Returns the `(alternativeTargetName, alternativeTargetInstanceId)` label values for the given
   * optional alternativeTarget, or a pair of empty strings when it is absent.
   */
  private[common] def getAlternativeTargetLabels(
      alternativeTargetOpt: Option[AppTarget]): (String, String) = {
    alternativeTargetOpt
      .map { alternativeTarget: AppTarget =>
        (alternativeTarget.name, alternativeTarget.instanceId)
      }
      .getOrElse(("", ""))
  }

  /**
   * Returns the `senderClusterUri` label value for the given optional sender cluster URI, or
   * [[UNKNOWN_SENDER_CLUSTER_URI]] when it is absent.
   */
  private[common] def getSenderClusterUriLabel(
      senderClusterUriOpt: Option[KubernetesClusterUri]): String = {
    senderClusterUriOpt.map((_: KubernetesClusterUri).uri).getOrElse(UNKNOWN_SENDER_CLUSTER_URI)
  }

  /**
   * Returns a [[TargetMatchedLabels]] for the given `handlerTarget` and `requestTarget`. If the
   * names of the targets are the same, the return value has `matchedName = "true"`. Additionally,
   * the return value of this method has the property: `handlerTarget` = `requestTarget` iff for all
   * `member` in [[TargetMatchedLabels]], `member` = "true". More colloquially, this method returns
   * a [[TargetMatchedLabels]] with every member set to "true" if and only if the `handlerTarget`
   * and `requestTarget` are the same.
   *
   * @param handlerTarget target for the handler that received a watch request.
   * @param requestTarget target contained in the received watch request.
   */
  private[common] def getWatchRequestTargetMatchedLabels(
      handlerTarget: Target,
      requestTarget: Target): TargetMatchedLabels = {
    val matchedName: String = if (handlerTarget.name == requestTarget.name) "true" else "false"
    val matchedCluster: String = (handlerTarget, requestTarget) match {
      case (handlerKubernetesTarget: KubernetesTarget, requestKubernetesTarget: KubernetesTarget)
          if handlerKubernetesTarget.clusterOpt == requestKubernetesTarget.clusterOpt =>
        "true"
      case (_: AppTarget, _: AppTarget) if handlerTarget == requestTarget =>
        // If both Targets are AppTargets and they are equal, set the "matchedCluster" label to
        // "true" even though there is no cluster for either target. This is to remain consistent
        // with the property that: `handlerTarget` = `requestTarget` iff `matchedCluster` = "true".
        "true"
      case (_: Target, _: Target) => "false"
    }
    val matchedInstanceId: String = (handlerTarget, requestTarget) match {
      case (handlerAppTarget: AppTarget, requestAppTarget: AppTarget)
          if handlerAppTarget.instanceId == requestAppTarget.instanceId =>
        "true"
      case (_: KubernetesTarget, _: KubernetesTarget) if handlerTarget == requestTarget =>
        // If both Targets are KubernetesTargets and they are equal, set the "matchedInstanceId"
        // label to "true" even though there is no instance ID for either target. This is to remain
        // consistent with the property that: `handlerTarget` = `requestTarget` iff
        // `matchedInstanceId` = "true".
        "true"
      case (_: Target, _: Target) => "false"
    }
    TargetMatchedLabels(matchedName, matchedCluster, matchedInstanceId)
  }
}
