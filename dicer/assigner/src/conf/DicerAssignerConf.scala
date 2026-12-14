package com.databricks.dicer.assigner.conf

import scala.concurrent.duration._
import scala.util.control.NonFatal

import com.databricks.caching.util.AssertMacros.iassert
import com.databricks.caching.util.SafeConfigUtil.DICER_TARGET_CONFIG_FLAGS_NAME_PREFIX
import com.databricks.caching.util.{
  CachingErrorCode,
  ClusterConfigScope,
  PrefixLogger,
  SafeBatchFlagHelper,
  ServerConf,
  Severity
}
import com.databricks.conf.trusted.{LocationConf, ProjectConfByName}
import com.databricks.conf.{Config, ConfigParser, DbConf}
import com.databricks.dicer.assigner.conf.DicerAssignerConf.ExecutionMode
import com.databricks.dicer.common.{CommonSslConf, Incarnation, WatchServerConf}
import com.databricks.featureflag.client.utils.RuntimeContext
import com.databricks.featureflag.client.{DynamicConf, FeatureFlagDefinition}
import com.databricks.rpc.DatabricksObjectMapper
import com.databricks.rpc.tls.{TLSOptions, TLSOptionsMigration}

/** Configuration parameters for Assignment Generator. */
trait GeneratorConf extends DbConf {

  /** The generator only observes and generates assignments with this store incarnation. */
  def storeIncarnation: Incarnation = Incarnation(storeIncarnationFlag)

  /** Flag for [[storeIncarnation]]. */
  private val storeIncarnationFlag: Long =
    configure[Long]("databricks.dicer.assigner.storeIncarnation", 0)
}

/** Configuration parameters for HealthWatcher. */
trait HealthConf extends DbConf {

  /**
   * The delay before the first health report is emitted. Note that in the absence of observing an
   * initial set of assigned resources with which to bootstrap health status, this delay is used to
   * ensure the watcher has collected sufficient signals before emitting its first health report.
   */
  val initialHealthReportDelayPeriod: FiniteDuration =
    configure[Long]("databricks.dicer.assigner.initialHealthReportDelayPeriodSeconds", 30).seconds

  /**
   * If a heartbeat is not received from a resource in this period, the health watcher declares that
   * resource as unhealthy.
   */
  val unhealthyTimeoutPeriod: FiniteDuration =
    configure[Long]("databricks.dicer.assigner.unhealthyTimeoutPeriodSeconds", 30).seconds

  /**
   * Timeout for Terminating state in HealthWatcher. Once this expires, Dicer forgets about the
   * pod entirely. We set this to 6 hours (21600s) because some pods may never receive a SIGTERM
   * (e.g. due to a kubelet bug or network partition) and remain alive long after Kubernetes has
   * marked them as Terminating. Forgetting about such a pod too early would cause Dicer to lose
   * track of an active resource, which can lead to incorrect assignment decisions.
   *
   * For the same reason, if this value is set to less than the Kubernetes termination grace period,
   * a pod that is still sending heartbeats may be forgotten and then re-admitted as healthy.
   */
  val terminatingTimeoutPeriod: FiniteDuration =
    configure[Long]("databricks.dicer.assigner.terminatingTimeoutPeriod", 21600).seconds

  /**
   * Flapping protection timeout for the NotReady state in HealthWatcher. A Slicelet in the NotReady
   * state will not be allowed to transition to Running until this duration has elapsed since the
   * last NOT_READY heartbeat (each NOT_READY heartbeat resets the timer). The default of 10s
   * corresponds to roughly 3 heartbeat intervals: if we have not heard NOT_READY in that time, the
   * Slicelet is likely healthy again and safe to transition to Running when the Slicelet's next
   * reported state is `RUNNING`. If the Slicelet is unresponsive rather than recovered, the
   * `unhealthyTimeoutPeriod` will expire and the Slicelet will be removed from the Assignment
   * regardless.
   */
  val notReadyTimeoutPeriod: FiniteDuration =
    configure[Long]("databricks.dicer.assigner.notReadyTimeoutPeriodSeconds", 10).seconds
}

/** Configuration parameters for the LoadWatcher. */
trait LoadWatcherConf extends DbConf {

  /**
   * Whether to allow targets to use top key information reported by the Slicelet. It still has to
   * be enabled in each target's `LoadWatcherConfigP.use_top_keys` - this config can be set to false
   * as a killswitch to disable top keys across all targets.
   * TODO(<internal bug>): Remove this config once we are confident in top key handling.
   */
  val allowTopKeys: Boolean = configure[Boolean]("databricks.dicer.assigner.allowTopKeys", true)
}

/** Configuration parameters for the preferred assigner. */
trait PreferredAssignerConf extends DbConf {

  /** Whether preferred assigner mode is enabled. */
  val preferredAssignerEnabled: Boolean =
    configure("databricks.dicer.assigner.preferredAssigner.modeEnabled", false)

  /**
   * The store incarnation for the preferred assigner store.
   */
  val preferredAssignerStoreIncarnation: Long =
    configure("databricks.dicer.assigner.preferredAssigner.storeIncarnation", 1L)

  /**
   * The port of a second Assigner RPC server that serves only `PreferredAssignerService`. Every
   * Assigner starts this server. The server has its own request admission, so Watch requests
   * cannot use up its capacity. Zero selects an ephemeral port.
   *
   * Starting the server does not change where standbys send heartbeats: they still use the port in
   * the preferred assigner's published URI, which the main RPC server serves.
   */
  val preferredAssignerRpcPort: Int =
    configure("databricks.dicer.assigner.preferredAssigner.rpcPort", 24502)
  require(
    preferredAssignerRpcPort >= 0 && preferredAssignerRpcPort <= 65535,
    s"preferredAssignerRpcPort must be between 0 and 65535: $preferredAssignerRpcPort"
  )
}

/**
 * REQUIRES: `replicaCount` > 0
 * REQUIRES: `replicaCount` == 1 when `PreferredAssignerConf.preferredAssignerEnabled` is false.
 *
 * Configuration for assigner. Dependencies:
 *
 *  - `ProjectConf`: Enables project-specific configuration overrides in static configuration. See
 *    usage in [[ProjectConf]] comment.
 *  - `ServerConf`: Configuration for RPC client and server.
 *  - `LocationConf`: Configuration capturing shard context for the server.
 *  - `HealthConf`: Configuration for Health watcher.
 *  - `GeneratorConf`: Configuration for Assignment Generator.
 *  - `WatchServerConf`: Configuration for the Assignment Watch server.
 *  - `CommonSslConf`: SSL configuration for Assigner servers.
 *  - `PreferredAssignerConf`: Configuration for the preferred assigner.
 *  - `DynamicConf`: Support dynamic configuration of Dicer targets using SAFE.
 */
class DicerAssignerConf(config: Config)
    extends ProjectConfByName("dicer-assigner", config)
    with ServerConf
    with LocationConf
    with HealthConf
    with LoadWatcherConf
    with WatchServerConf
    with CommonSslConf
    with PreferredAssignerConf
    with GeneratorConf
    with DynamicConf {

  /**
   * Path to target config directory in the container. This should contain the contents of
   * (the appropriate one of) `dicer/external/config/(dev|staging|prod)` in universe.
   */
  val targetConfigDirectory: String =
    configure("databricks.dicer.assigner.targetConfigDirectory", "")

  /**
   * Path to advanced target config directory in the container. This should contain the contents of
   * (the appropriate one of) `dicer/assigner/advanced_config/(dev|staging|prod)` in universe.
   */
  val advancedTargetConfigDirectory: String =
    configure("databricks.dicer.assigner.advancedTargetConfigDirectory", "")

  /**
   * Duration after which a generator with zero active watch requests will be considered inactive
   * and garbage collected by shutting it down. It should be set to a high value (e.g., 5 minutes)
   * to avoid premature cleanup during temporary outages.
   *
   * Note that generator inactivity checks happen periodically based on `inactivityScanInterval`,
   * therefore, the actual time a generator is shut down after the last active watch request may be
   * in [`generatorInactivityDeadline`, `generatorInactivityDeadline + inactivityScanInterval`].
   */
  val generatorInactivityDeadline: FiniteDuration =
    configure[Long](
      "databricks.dicer.assigner.generatorInactivityDeadlineSeconds",
      300
    ).seconds
  require(generatorInactivityDeadline.toSeconds > 0)

  /** The interval at which the Assigner periodically checks if it has inactive generators. */
  val generatorInactivityScanInterval: FiniteDuration =
    configure[Long](
      "databricks.dicer.assigner.generatorInactivityScanIntervalSeconds",
      60
    ).seconds
  require(generatorInactivityScanInterval.toSeconds > 0)

  /**
   * The number of assigner replicas. This must be greater than 0, and must not be greater than 1
   * when not in Preferred Assigner mode.
   */
  val replicaCount: Int = configure("databricks.dicer.assigner.replicaCount", 1)
  require(replicaCount > 0, "replicaCount must be greater than 0.")
  if (!preferredAssignerEnabled) {
    require(
      replicaCount == 1,
      "replicaCount must be 1 if not preferredAssignerEnabled."
    )
  }
  require(
    preferredAssignerRpcPort == 0 || preferredAssignerRpcPort != dicerAssignerRpcPort,
    s"preferredAssignerRpcPort must differ from dicerAssignerRpcPort ($dicerAssignerRpcPort)."
  )

  /**
   * The number of threads in the [[SequentialExecutionContextPool]] backing the Assigner's
   * per-target SECs (generators, subscriber handlers, and other components). Each deployment
   * is expected to set this in its service-conf; see e.g.
   * `dicer/production/assigner/deploy/conf/service-conf.jsonnet` for the rationale behind
   * the default value.
   */
  val secPoolThreadCount: Int =
    configure("databricks.dicer.assigner.secPoolThreadCount", 8)
  require(secPoolThreadCount > 0, "secPoolThreadCount must be greater than 0.")

  /**
   * Determines whether to have Assigner apply configs from the dynamic config (Default OFF).
   */
  @FeatureFlagDefinition(team = "platform-team")
  protected val enableDynamicConfig: FeatureFlag[Boolean] =
    FeatureFlag("databricks.dicer.enableDynamicConfig", false)

  /** Controls removal of state transfers between trailing-slash aliases of the same SQUID. */
  @FeatureFlagDefinition(team = "platform-team")
  private val filterSelfTransfersFlag: FeatureFlag[Boolean] =
    FeatureFlag("databricks.dicer.assigner.filterSelfTransfers", false)

  /**
   * Dynamic Dicer target configurations via SAFE batch feature flag. Each target has its own sub-
   * flag, where the key is of the form "databricks.dicer.assigner.targetConfig.${target.name}".
   *
   * The value is a json-serialized [[InternalTargetConfigP]] instance.
   */
  @FeatureFlagDefinition(
    team = "platform-team",
    description = "The batch flag for Dicer target dynamic configurations"
  )
  protected val targetConfigBatchFlag: BatchFeatureFlag = BatchFeatureFlag(
    "databricks.dicer.assigner.targetConfig.batchFlag"
  )
  iassert(
    targetConfigBatchFlag.flagName == DICER_TARGET_CONFIG_FLAGS_NAME_PREFIX + "batchFlag",
    "we must use a literal in the BatchFeatureFlag initializer, but that literal value must be " +
    "consistent with our expected prefix"
  )

  /**
   * Safe batch flag does not give push notification when value gets changed. Assigner will
   * periodically poll the flag value and the `pollInterval` variable specifies the interval between
   * two consecutive polls.
   */
  val dynamicConfigPollInterval: FiniteDuration =
    configure[FiniteDuration]("databricks.dicer.assigner.dynamicConfigPollInterval", 120.seconds)

  /**
   * Determines whether to enforce the use of static configuration for dicer-assigner service.
   * If set to true, dynamic configuration for ALL targets will be ignored (regardless of whether
   * `enableDynamicConfig` is true).
   */
  private val forceDisableDynamicConfig: Boolean =
    configure("databricks.dicer.assigner.forceDisableDynamicConfig", false)

  /** The watch RPC timeout that the Assigner suggests to Clerks that directly connect to it. */
  @FeatureFlagDefinition(
    team = "platform-team",
    description = "The RPC timeout that the assigner suggests clerks to use in their watch calls."
  )
  private val assignerSuggestedClerkWatchTimeout: FeatureFlag[Int] =
    FeatureFlag("databricks.dicer.assigner.assignerSuggestedClerkWatchTimeoutSeconds", 5)

  /**
   * Whether the Assigner should use [[InternalTargetConfig.DEFAULT_FOR_EXPERIMENTAL_TARGETS]] for
   * targets that do not have a checked-in config. When enabled, watch requests for unconfigured
   * targets will use this default config instead of being rejected. This is intended for allowing
   * experimentation with Dicer in dev environments without needing to check in target configs.
   */
  val allowDefaultTargetConfigForExperimentalTargets: Boolean =
    configure("databricks.dicer.assigner.allowDefaultTargetConfigForExperimentalTargets", false)

  /**
   * Whether to log AssignmentGenerator events to Lumberjack for replay by the Dicer Simulator.
   * When enabled, all replayable events are logged.
   */
  val enableDicerSimulatorEventLogging: Boolean =
    configure("databricks.dicer.assigner.enableDicerSimulatorEventLogging", false)

  /**
   * Whether a standby Assigner reports the client's own generation, instead of the empty
   * generation, in the redirect it returns. See the standby case in `Assigner.handleWatch`.
   * Set to false to restore the empty generation.
   */
  val standbyEchoesClientGeneration: Boolean =
    configure("databricks.dicer.assigner.standbyEchoesClientGeneration", true)

  /**
   * Maximum requests for client assignments per second per target, with a burst of one second of
   * requests. Use Long.MaxValue for no practical limit. Clients above the limit receive their own
   * generation in the response. These clients omit assignments from their next requests.
   */
  val assignmentRequestsPerSecond: Long =
    configure("databricks.dicer.assigner.assignmentRequestsPerSecond", Long.MaxValue)
  require(
    assignmentRequestsPerSecond > 0,
    "assignmentRequestsPerSecond must be positive."
  )

  /**
   * SAFE feature flag for the AssignerProtoLogger generation sample fraction.
   *
   * Controls what fraction of assignment generations are sampled for proto logging events.
   *
   * Sampling is performed by generation number, meaning we sample assignments across all targets
   * rather than sampling a subset of targets. For example, with a 0.1 (10%) sample fraction,
   * approximately 10% of assignment generations will be logged across ALL targets.
   *
   * Value should be between [0.0, 1.0]. Default is 0.0 (disabled).
   */
  @FeatureFlagDefinition(
    team = "platform-team",
    description = "Assignment Generation sampling fraction for Assigner Proto Logger (0.0 to 1.0)"
  )
  final val protoLoggerGenerationSampleFractionFlag: FeatureFlag[Double] =
    FeatureFlag("databricks.dicer.assigner.protoLogger.dynamicGenerationSampleFraction", 0.0)

  /**
   * Selects whether the application runs the Assigner service or the etcd bootstrapper task. See
   * [[ExecutionMode]]. Defaults to [[ExecutionMode.ASSIGNER_SERVICE]]. The configured value must
   * be the name of an [[ExecutionMode]]; parsing fails otherwise (see [[ExecutionMode.fromName]]).
   */
  val executionMode: ExecutionMode =
    configure[ExecutionMode](
      propertyName = "databricks.dicer.assigner.executionMode",
      defaultValue = ExecutionMode.ASSIGNER_SERVICE,
      parser = new ConfigParser[ExecutionMode] {
        override def parse(mapper: DatabricksObjectMapper, json: String): ExecutionMode = {
          ExecutionMode.fromName(mapper.readValue[String](json))
        }
      }
    )

  /** Endpoints of the etcd cluster, including support for deployments using the original key. */
  val etcdEndpoints: Seq[String] = {
    // TODO(<internal bug>): Drop this fallback once all supported manifests provide the shared key.
    val legacyEndpoints =
      configure("databricks.dicer.assigner.preferredAssigner.etcd.endpoints", Seq.empty[String])
    configure("databricks.dicer.assigner.etcd.endpoints", legacyEndpoints)
  }

  /**
   * Configures the etcd client within the Assigner to use SSL to establish a connection to etcd.
   *
   * TODO(<internal bug>): Merge `etcdSslEnabled` and the SSL arguments into one field.
   */
  val etcdSslEnabled: Boolean = {
    // TODO(<internal bug>): Drop this fallback once all supported manifests provide the shared key.
    val legacySslEnabled =
      configure("databricks.dicer.assigner.preferredAssigner.etcd.sslEnabled", true)
    configure("databricks.dicer.assigner.etcd.sslEnabled", legacySslEnabled)
  }

  /**
   * Store namespace prefix used to construct a store namespace in which the assigner stores data.
   * This value must be unique per deployed assigner service to ensure that separate deployments do
   * not overwrite each other's data, which could result in undefined behavior and lead to an
   * outage.
   */
  val storeNamespacePrefix: String =
    configure(
      "databricks.dicer.assigner.storeNamespacePrefix",
      defaultValue = ""
    )

  /**
   * Incarnation used for etcd Assigner membership versions, independent of the assignment and
   * preferred-assigner store incarnations. Versions with greater incarnations supersede those from
   * the previous incarnation.
   */
  val assignerMembershipStoreIncarnation: Long =
    configure("databricks.dicer.assigner.assignerMembership.storeIncarnation", 0L)

  /** Incarnation used for the AssignerConfig namespace, independent of the other stores. */
  val assignerConfigStoreIncarnation: Long =
    configure("databricks.dicer.assigner.assignerConfig.storeIncarnation", 0L)

  /**
   * Whether the assigner performs validation of the target in a watch request using App
   * Identifier headers attached to the request.
   *
   * When this is false, the assigner trusts the client (Clerk or Slicelet) to truthfully populate
   * the `target` field of the `ClientRequest` with the target of the application on behalf of which
   * the client is acting.
   *
   * When this is true and the assigner receives a request from a service, the assigner requires
   * that the value of the `target` field matches the value implied by the App Identifier
   * headers attached to the request. This implies that all KubernetesTargets are rejected.
   * AppTarget WatchRequests are exempt from this check when their app name header names a
   * service in trustedWatchAnyTargetServices.  See `Assigner.validateTarget` for more details.
   */
  val enableTargetValidationViaAppIdentifierHeaders: Boolean =
    configure(
      "databricks.dicer.assigner.enableTargetValidationViaAppIdentifierHeaders",
      defaultValue = false
    )

  /**
   * Whether the Assigner enforces rate limiting for watch requests.
   *
   * The watch-request rate limiter is always installed at the HTTP layer and records rate-limit
   * decision metrics regardless of this flag. This flag controls only whether those decisions are
   * enforced: when true, requests exceeding their target's configured limit are rejected; when
   * false, the rate limiter runs in shadow mode and admits requests it would otherwise reject. Rate
   * limits for targets can be individually and dynamically configured via
   * `InternalTargetConfig.TargetWatchRequestRateLimitConfig`.
   */
  val enableWatchRequestRateLimiting: Boolean =
    configure(
      "databricks.dicer.assigner.enableWatchRequestRateLimiting",
      defaultValue = false
    )

  /**
   * Set of services that are allowed to send watch requests to the assigner for any target. The
   * services in this set are specified by their App Name (<internal link>). If
   * the assigner receives a request from a service with a App Name that is not in this
   * set and [[enableTargetValidationViaAppIdentifierHeaders]] is true, then the request's target is
   * not trusted at face value and the assigner uses App Identifier headers attached to the
   * request to validate the target. See `Assigner.validateTarget` for more details.
   */
  val trustedWatchAnyTargetServices: Set[String] = configure(
    "databricks.dicer.assigner.trustedWatchAnyTargetServices",
    defaultValue = Set.empty[String]
  )

  final override def dicerTlsOptions: Option[TLSOptions] =
    TLSOptionsMigration.convert(sslArgs)

  /** Whether newly committed assignments should omit self-transfers between URI aliases. */
  def filterSelfTransfers: Boolean =
    filterSelfTransfersFlag.getCurrentValue(runtimeContext = RuntimeContext.EMPTY)

  /**
   * Gets the latest dynamic target configurations from the
   * "databricks.dicer.assigner.targetConfig.batchFlag" batch feature flag.
   */
  def getDynamicTargetConfigs: Map[String, String] = {
    // We want to return the latest known configuration on every call independent of the current
    // runtime context. None of the contextual information exposed by the runtime context (e.g.,
    // workspaceId, accountId, etc.) determines which configuration should be used. We also do not
    // want to use a background context because we do not want to "pin" the returned configuration
    // for the lifetime of that context.
    targetConfigBatchFlag.getSubFlagValues(runtimeContext = None).flatMap {
      case (key: String, value: String) =>
        // Drops malformed sub-flag values so they don't break the rest of the batch.
        // Drops emit a metric that pages SAFE oncall.
        SafeBatchFlagHelper
          .parseSubFlag[String](
            targetConfigBatchFlag.flagName,
            key,
            DicerAssignerConf.TARGET_CONFIG_CONSUMER_SITE,
            value
          )
          .map { parsed: String =>
            key -> parsed
          }
    }
  }

  /** Gets the runtime value of `enableDynamicConfig`. */
  def dynamicConfigEnabled: Boolean = {
    if (forceDisableDynamicConfig) {
      false
    } else {
      // The `enableDynamicConfig` is independent of `RuntimeContext` (i.e., workspaceId, accountId,
      // requestId, subscriptionId), and we do not utilize customDimensions (instead, we use the
      // standard dimensions defined by SAFE (<internal link>)). Therefore,
      // we set `runtimeContext` to `RuntimeContext.EMPTY` here.
      enableDynamicConfig.getCurrentValue(runtimeContext = RuntimeContext.EMPTY)
    }
  }

  /**
   * Tries to derive [[ClusterConfigScope]] from `conf`. Returns `Some` scope if successful; if
   * there is a failure, returns `None`.
   */
  def getConfigScope: Option[ClusterConfigScope] = {
    try {
      Some(ClusterConfigScope.fromLocationConf(this))
    } catch {
      case NonFatal(e) =>
        DicerAssignerConf.logger.alert(
          Severity.DEGRADED,
          CachingErrorCode.BAD_SHARD_CONFIGURATION,
          s"Failed to parse config scope information from the configuration: ${e.getMessage}"
        )
        None
    }
  }

  /**
   * Returns the current watch RPC timeout that the Assigner suggests to Clerks that directly
   * connect to it. This value may change over the lifetime of the Assigner via dynamic config
   * updates.
   */
  def getAssignerSuggestedClerkWatchTimeout: FiniteDuration = {
    assignerSuggestedClerkWatchTimeout.getCurrentValue().seconds
  }
}

object DicerAssignerConf {

  /**
   * `consumer_site` metric label for the SAFE batch-flag parse-failure counter at the
   * `targetConfigBatchFlag` consumer site. The `batch_flag` label is the real flag's
   * `flagName` (read at runtime from `targetConfigBatchFlag.flagName`). The
   * `SafeBatchFlagEvaluationParseFailure` alert keys on `(batch_flag, consumer_site)`.
   */
  private val TARGET_CONFIG_CONSUMER_SITE: String = "dicer_assigner_target_config"

  /**
   * The type determining what functionality the dicer assigner application will perform - either
   * starting and running the dicer assigner service, or executing an etcd bootstrapping task.
   */
  sealed trait ExecutionMode {

    /** Stable string identifier used in static config and logs. */
    def name: String
  }

  object ExecutionMode {

    /**
     * The dicer assigner application will start and keep running the assigner service that
     * generates assignments and responds to watch requests.
     */
    case object ASSIGNER_SERVICE extends ExecutionMode {
      override val name: String = "assigner_service"
    }

    /**
     * The dicer assigner application will start the etcd bootstrapper task that writes initial
     * metadata to the etcd cluster, and exit after it finishes. We use this configuration to
     * leverage the existing Assigner service (including its ability to talk to the dicer-etcd
     * cluster) during new region bring-up to initialize dicer-etcd, and so avoid creating a whole
     * new service just for etcd initialization. In the future if we have a separate 'aux service',
     * we can move etcd initialization functionality there
     */
    case object ETCD_BOOTSTRAPPER extends ExecutionMode {
      override val name: String = "etcd_bootstrapper"
    }

    /** All cases of [[ExecutionMode]]. */
    val values: Vector[ExecutionMode] = Vector(ASSIGNER_SERVICE, ETCD_BOOTSTRAPPER)

    /**
     * Parses a string to the [[ExecutionMode]] whose value matches.
     * @param name string to parse.
     * @return value matching to `name`.
     * @throws IllegalArgumentException if `name` does not match any value
     */
    @throws[IllegalArgumentException]("if `name` does not match any value")
    def fromName(name: String): ExecutionMode =
      values
        .find((_: ExecutionMode).name == name)
        .getOrElse(
          throw new IllegalArgumentException(s"$name does not match a value of ExecutionMode")
        )
  }

  /** Logger for alerts raised while [[DicerAssignerConf]] interprets its configuration. */
  private[conf] val logger: PrefixLogger = PrefixLogger.create(this.getClass, "")
}
