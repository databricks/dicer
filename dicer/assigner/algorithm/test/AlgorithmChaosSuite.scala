package com.databricks.dicer.assigner.algorithm

import scala.collection.mutable
import scala.collection.immutable.SortedMap
import scala.concurrent.duration._
import scala.util.Random

import com.databricks.api.proto.dicer.external.LoadBalancingMetricConfigP.{
  ImbalanceToleranceHintP,
  ReservationHintP
}
import com.databricks.caching.util.AsciiTable
import com.databricks.dicer.assigner.AssignmentStats.AssignmentLoadStats
import com.databricks.dicer.assigner.config.{ChurnConfig, InternalTargetConfig}
import com.databricks.dicer.assigner.config.testing.{ConfigTestUtils}
import com.databricks.dicer.assigner.config.InternalTargetConfig.{
  KeyReplicationConfig,
  LoadBalancingMetricConfig
}
import com.databricks.dicer.assigner.config.InternalTargetConfig.ReplicationThresholdOverride
import com.databricks.dicer.common.Assignment
import com.databricks.dicer.common.SliceKeyHelper.RichSliceKey
import com.databricks.dicer.common.testing.SliceTestUtils.{
  assertDesirableAssignmentProperties,
  createRandomLoadMap
}
import com.databricks.dicer.external.{Slice, SliceKey}
import com.databricks.dicer.friend.Squid

/** Chaos tests for the Algorithm. */
class AlgorithmChaosSuite extends AlgorithmSuiteBase {
  private case class DiscreteInverseCdf(points: SortedMap[Double, Double]) {
    private var previousValue = Double.MinValue
    for (entry <- points) {
      val (cumulativeProbability, value): (Double, Double) = entry
      require(0.0 <= cumulativeProbability && cumulativeProbability <= 1.0)
      require(value >= previousValue)
      previousValue = value
    }
  }

  /** How Slice sizes relate to Slice loads in a size-limit chaos scenario. */
  private sealed trait SizeCorrelation

  private object SizeCorrelation {

    /** Sizes are drawn from a random size map generated independently of the load map. */
    case object Independent extends SizeCorrelation

    /** Sizes are proportional to load (excluding any hot key, which has negligible size). */
    case object ProportionalToLoad extends SizeCorrelation
  }

  /**
   * Parameters for chaos test cases with size limits.
   *
   * @param sizeCorrelation How sizes relate to loads in each round.
   * @param sizeOvershootRatioIcdfBound An expected upper bound of the ICDF for the distribution of
   *        the ratio by which the maximum resource size exceeds the maximum desired size per
   *        resource, i.e. `maxSize / maxDesiredSize - 1` (negative when all resources are within
   *        the maximum desired size). See [[ChaosTestCase.minToAvgImbalanceRatioIcdfBound]] for the
   *        meaning of "bound".
   */
  private case class SizeLimitChaosScenario(
      sizeCorrelation: SizeCorrelation,
      sizeOvershootRatioIcdfBound: DiscreteInverseCdf)

  /**
   * Case class encapsulating the configurable parameters for the parameterized chaos test below.
   *
   * @param churnConfig The churn config used for generating new assignment in the chaos test.
   * @param minToAvgImbalanceRatioIcdfBound
   *        An expected upper bound of the ICDF for the distribution of the imbalance ratio that the
   *        minimum resource load can deviate from the average resource load when verifying the
   *        generated assignments. The ratio is relative to the max load hint or average resource
   *        load, whichever is larger. The "bound" means, for each (p, V_bound) in the ICDF bound,
   *        the measured pth percentile imbalance ratio V_measured must be less than or equal to
   *        V_bound.
   * @param avgToMaxImbalanceRatioIcdfBound
   *        Same as [[minToAvgImbalanceRatioIcdfBound]], but bounds the imbalance ratio that the
   *        maximum resource load can deviate from the average resource load.
   * @param sizeLimitScenarioOpt When defined, each round configures a size limit and a random size
   *        map as described by the scenario.
   * @param replicationThresholdOverride The replication threshold override the Assigner runs with.
   *        The randomized scenarios are identical across overrides; only the threshold used to
   *        decide when to replicate a key differs.
   */
  private case class ChaosTestCase(
      churnConfig: ChurnConfig,
      minToAvgImbalanceRatioIcdfBound: DiscreteInverseCdf,
      avgToMaxImbalanceRatioIcdfBound: DiscreteInverseCdf,
      sizeLimitScenarioOpt: Option[SizeLimitChaosScenario],
      replicationThresholdOverride: ReplicationThresholdOverride
  )

  /** The parameters for the chaos test. */
  private val chaosTestCases: Seq[ChaosTestCase] = {
    // Relaxes a DiscreteInverseCdf of imbalance ratios by adding a 10% buffer to the original
    // bounds and rounding them up to a 2-digit decimal number. The buffer is 10% of the magnitude,
    // so that negative bounds (size overshoot at low percentiles) loosen rather than tighten.
    def relax(original: DiscreteInverseCdf): DiscreteInverseCdf = {
      DiscreteInverseCdf(
        points = original.points.mapValues { originalValue: Double =>
          Math.ceil((originalValue + 0.1 * Math.abs(originalValue)) * 100) / 100
        }
      )
    }

    // The hard-coded values of ICDF bounds of imbalance ratio below are collected from an
    // experiment where the Algorithm is run for 1 million times, and are then applied to `relax()`
    // function to make sure the test is non-flaky. Note these numbers are meaningful only based on
    // the fact that the chaos test is using TIGHT imbalance tolerance config.
    Seq(
      ChaosTestCase(
        churnConfig = ChurnConfig.DEFAULT,
        // The imbalance ratio bounds for DEFAULT churn config. As a theoretical justification of
        // these numbers, consider the Algorithm is run with configured imbalance tolerance being
        // 2.5%, and the max churn penalty ratio being 25%. Let Lavg be the average resource load,
        // AdjustedLoadHint be the adjusted max load hint (the maximum between max load hint and
        // Lavg), we can compute the actual imbalance tolerance ratio we should use to account for
        // a worst case scenario to be bounded above by 0.22:
        // ImbalanceRatioMinToAvg = (Lavg - EffectiveMinDesiredLoad) / AdjustedLoadHint
        //                        = (Lavg - (MinDesiredLoad / 1.25)) / AdjustedLoadHint
        //                        = (Lavg - ((AdjustedLoadHint * 0.975) / 1.25)) / AdjustedLoadHint
        //                       <= 1.0 - (AdjustedLoadHint / AdjustedLoadHint) * (0.975 / 1.25)
        //                        = 1.0 - 0.975 / 1.25
        //                        = 0.22
        // And note the actual maximum imbalance tolerance ratio we measured is 19%, which is
        // roughly consistent with the theoretical analysis. Similar reasoning applies to
        // `avgToMaxImbalanceRatioIcdfBound` below.
        minToAvgImbalanceRatioIcdfBound = relax(
          DiscreteInverseCdf(
            points = SortedMap(
              0.10 -> 0.014879,
              0.50 -> 0.051279,
              0.90 -> 0.110634,
              0.95 -> 0.127504,
              0.99 -> 0.154700,
              1.00 -> 0.187780
            )
          )
        ),
        avgToMaxImbalanceRatioIcdfBound = relax(
          DiscreteInverseCdf(
            points = SortedMap(
              0.10 -> 0.015682,
              0.50 -> 0.051687,
              0.90 -> 0.117491,
              0.95 -> 0.135936,
              0.99 -> 0.163192,
              1.00 -> 0.206915
            )
          )
        ),
        sizeLimitScenarioOpt = None,
        replicationThresholdOverride = ReplicationThresholdOverride.MaxDesiredLoadBased
      ),
      ChaosTestCase(
        churnConfig = ConfigTestUtils.ZERO_PENALTY_CHURN_CONFIG,
        // When using the zero churn penalty, we should almost always be able to satisfy the ideal
        // 2.5% imbalance tolerance target, so we can observe the p99 imbalance ratio bound is
        // about 2.5%. But given that the replication case makes the Algorithm more restricted,
        // the actual maximum imbalance ratio can be high above 2.5%, so we see the p100 imbalance
        // ratio we measured is more than 7%. Similar reasoning applies to
        // `avgToMaxImbalanceRatioIcdfBound` below.
        minToAvgImbalanceRatioIcdfBound = relax(
          DiscreteInverseCdf(
            points = SortedMap(
              0.10 -> 0.000554,
              0.50 -> 0.011322,
              0.99 -> 0.024884,
              1.00 -> 0.073433
            )
          )
        ),
        avgToMaxImbalanceRatioIcdfBound = relax(
          DiscreteInverseCdf(
            points = SortedMap(
              0.10 -> 0.005380,
              0.50 -> 0.011299,
              0.99 -> 0.024903,
              1.00 -> 0.108964
            )
          )
        ),
        sizeLimitScenarioOpt = None,
        replicationThresholdOverride = ReplicationThresholdOverride.MaxDesiredLoadBased
      ),
      // A max-load-hint-based replication threshold test case.
      ChaosTestCase(
        churnConfig = ConfigTestUtils.ZERO_PENALTY_CHURN_CONFIG,
        // Same randomized scenarios as the ZERO_PENALTY_CHURN_CONFIG case above, but with the
        // max-load-hint-based replication threshold. Because that threshold (at least
        // 0.6 * maxLoadHint) is higher than the average-load-based one, hot keys are replicated
        // less aggressively, so the imbalance ratios are larger and heavier-tailed. As with the
        // ZERO_PENALTY_CHURN_CONFIG case, we bound only the 10th, 50th, 99th and 100th percentiles.
        // These bounds are the worst value observed at each percentile across 1,000 independent
        // runs of 1,000 assignment generations, rounded up to six decimal places. `relax()` then
        // buffers them by a further 10%.
        minToAvgImbalanceRatioIcdfBound = relax(
          DiscreteInverseCdf(
            points = SortedMap(
              0.10 -> 0.002726,
              0.50 -> 0.013682,
              0.99 -> 0.083836,
              1.00 -> 0.102329
            )
          )
        ),
        avgToMaxImbalanceRatioIcdfBound = relax(
          DiscreteInverseCdf(
            points = SortedMap(
              0.10 -> 0.002767,
              0.50 -> 0.014280,
              0.99 -> 0.208611,
              1.00 -> 0.438409
            )
          )
        ),
        sizeLimitScenarioOpt = None,
        replicationThresholdOverride = ReplicationThresholdOverride.MaxLoadHintBased
      ),
      // Size-limit test cases. Balancing heat rather than load costs some load balance, so the load
      // imbalance bounds are higher than above. Each round of the algorithm gets a new random size
      // map, so the algorithm has a single round to converge on size.
      // These bounds are the worst value observed at each percentile across 120 independent runs,
      // which `relax()` then buffers by a further 10%.
      // DEFAULT churn penalty, sizes independent of load.
      ChaosTestCase(
        churnConfig = ChurnConfig.DEFAULT,
        minToAvgImbalanceRatioIcdfBound = relax(
          DiscreteInverseCdf(
            points = SortedMap(
              0.1 -> 0.015954,
              0.5 -> 0.059791,
              0.9 -> 0.14555,
              0.95 -> 0.188965,
              0.99 -> 0.280336,
              1.0 -> 0.456278
            )
          )
        ),
        avgToMaxImbalanceRatioIcdfBound = relax(
          DiscreteInverseCdf(
            points = SortedMap(
              0.1 -> 0.016221,
              0.5 -> 0.056821,
              0.9 -> 0.173731,
              0.95 -> 0.24277,
              0.99 -> 0.327915,
              1.0 -> 0.420079
            )
          )
        ),
        sizeLimitScenarioOpt = Some(
          SizeLimitChaosScenario(
            SizeCorrelation.Independent,
            sizeOvershootRatioIcdfBound = relax(
              DiscreteInverseCdf(
                points = SortedMap(
                  0.1 -> -0.795106,
                  0.5 -> -0.154754,
                  0.9 -> 0.252446,
                  0.95 -> 0.307752,
                  0.99 -> 0.369135,
                  1.0 -> 0.426708
                )
              )
            )
          )
        ),
        replicationThresholdOverride = ReplicationThresholdOverride.MaxDesiredLoadBased
      ),
      // Zero churn penalty, sizes independent of load.
      ChaosTestCase(
        churnConfig = ConfigTestUtils.ZERO_PENALTY_CHURN_CONFIG,
        minToAvgImbalanceRatioIcdfBound = relax(
          DiscreteInverseCdf(
            points = SortedMap(
              0.1 -> 0.002791,
              0.5 -> 0.016352,
              0.99 -> 0.327223,
              1.0 -> 0.469334
            )
          )
        ),
        avgToMaxImbalanceRatioIcdfBound = relax(
          DiscreteInverseCdf(
            points = SortedMap(
              0.1 -> 0.002607,
              0.5 -> 0.015975,
              0.99 -> 0.263106,
              1.0 -> 0.305799
            )
          )
        ),
        sizeLimitScenarioOpt = Some(
          SizeLimitChaosScenario(
            SizeCorrelation.Independent,
            sizeOvershootRatioIcdfBound = relax(
              DiscreteInverseCdf(
                points = SortedMap(
                  0.1 -> -0.807889,
                  0.5 -> -0.172728,
                  0.9 -> 0.169473,
                  0.99 -> 0.238844,
                  1.0 -> 0.273631
                )
              )
            )
          )
        ),
        replicationThresholdOverride = ReplicationThresholdOverride.MaxDesiredLoadBased
      ),
      // Zero churn penalty, sizes proportional to load.
      ChaosTestCase(
        churnConfig = ConfigTestUtils.ZERO_PENALTY_CHURN_CONFIG,
        minToAvgImbalanceRatioIcdfBound = relax(
          DiscreteInverseCdf(
            points = SortedMap(
              0.1 -> 0.002644,
              0.5 -> 0.01551,
              0.99 -> 0.264666,
              1.0 -> 0.291508
            )
          )
        ),
        avgToMaxImbalanceRatioIcdfBound = relax(
          DiscreteInverseCdf(
            points = SortedMap(
              0.1 -> 0.002944,
              0.5 -> 0.015257,
              0.99 -> 0.257913,
              1.0 -> 0.302221
            )
          )
        ),
        sizeLimitScenarioOpt = Some(
          SizeLimitChaosScenario(
            SizeCorrelation.ProportionalToLoad,
            sizeOvershootRatioIcdfBound = relax(
              DiscreteInverseCdf(
                points = SortedMap(
                  0.1 -> -0.819878,
                  0.5 -> -0.188971,
                  0.9 -> 0.158988,
                  0.99 -> 0.22723,
                  1.0 -> 0.237555
                )
              )
            )
          )
        ),
        replicationThresholdOverride = ReplicationThresholdOverride.MaxDesiredLoadBased
      )
    )
  }

  gridTest("Chaos test")(chaosTestCases) { chaosTestCase: ChaosTestCase =>
    // Test plan: Verify that the algorithm generates reasonable assignments across many rounds of
    // generation. The test begins with an initial assignment, then updates the assignment 1000
    // times, each time with a random set of input parameters. The test verifies that all the
    // produced assignments meet the expected properties, and that the distribution of imbalance
    // ratios (and, for size-limit scenarios, of size overshoot ratios) does not exceed the expected
    // upper bounds at various quantiles (see `ChaosTestCase`).
    //
    // The range of randomized inputs for each round are as follows:
    // - Number of resources: uniformly distributed between 6 and 8 (in each round, we pick a random
    //   subset of between 6 and 8 resources from a stable set of 8 resources, simulating random
    //   resources in the set going down/up).
    // - Uniform load reservation: uniformly distributed over all options
    // - Min replicas: uniformly distributed over the set {1, 2, 3}
    // - Max replicas: uniformly distributed over the set minReplicas + {0, 2, Inf}
    // - Total load: uniformly distributed between 0 and 1000.0 * numResources * 1.2 (i.e. can be up
    //   to 20% over total capacity).
    // - Whether there's a hot key. If there's a hot key, it has load equal to 50% of the
    //   total load.
    // - For size-limit scenarios (see `SizeLimitChaosScenario`): total size (summed over Slices,
    //   before replication) uniformly distributed between 0 and 120% of the size limit hint across
    //   all resources divided by the minimum number of replicas, so that the size limit hint is
    //   sometimes relaxed. Sizes are either independent of or proportional to load.
    //   - Note: We intentionally do not attempt to simulate multiple hot keys, since when we do,
    //     sometimes those two hot keys end up being on the same resource before the algo runs. When
    //     this happens, neither key can be moved to another resource without making the target
    //     hotter than the source, so the algo can't do anything, causing the resulting assignment
    //     to be highly load imbalanced and forces the test to relax the imbalance tolerance to such
    //     a degree that the check becomes almost meaningless.
    val rng: Random = createRng()

    // Number of rounds of assignment generation
    val generationRounds: Int = 1000
    // Max load hint for all rounds (we vary the total load in each round, instead of this)
    val maxLoadHint: Double = 1000.0
    // The percentage of total load that each hot key in the test accounts for
    val hotKeyLoadFraction: Double = 0.5
    // The number of slices to include in the load maps
    val loadMapNumSlices: Int = 128
    // Max to min load density constraint for generating random load maps
    val loadMapMaxToMinDensityRatio: Double = 4.0
    // Use a TIGHT imbalance tolerance (2.5%) to stress the migration phase of the algorithm.
    val loadImbalanceToleranceHintP: ImbalanceToleranceHintP = ImbalanceToleranceHintP.TIGHT
    // Size limit hint for all rounds of size-limit scenarios (we vary the total size instead)
    val sizeLimitHint: Double = 1000.0
    // Total set of resources to choose from to be "healthy" in any given round
    val allResources: Resources = createNResources(8)

    // Pick a random subset of between 6 and 8 resources to be the set of healthy resources
    def pickSubsetOfResources(): Resources = {
      Resources.create(rng.shuffle(allResources.availableResources.toSeq).take(rng.nextInt(3) + 6))
    }
    // Choose the uniform load reservation hint uniformly at random among all available options
    def pickUniformLoadReservationHintP: ReservationHintP = ReservationHintP.values(
      rng.nextInt(ReservationHintP.values.length)
    )
    // Choose between {1,2,3} min replicas and max replicas in the range [minReplicas,
    // numResources]. If there is a hot key in this test, this method ensures that maxReplicas is
    // high enough that the hot key can be replicated sufficiently to meet load balancing
    // constraints. In particular, given the hot key load fraction, the maxReplicas is set to be at
    // least the same fraction of available resources:
    //
    // minimum max replicas
    // = Math.ceil(totalLoad * hotKeyLoadFraction / maxDesiredLoad)
    // < Math.ceil(totalLoad * hotKeyLoadFraction / averageLoad)
    // = Math.ceil(totalLoad * hotKeyLoadFraction / (totalLoad / numResources))
    // = Math.ceil(numResources * hotKeyLoadFraction)
    def pickKeyReplicationConfig(numResources: Int, hasHotKey: Boolean): KeyReplicationConfig = {
      val minReplicas: Int = 1 + rng.nextInt(3)
      val maxReplicaMinBound: Int = if (hasHotKey) {
        Math.ceil(numResources * hotKeyLoadFraction).toInt
      } else {
        1
      }
      val maxReplicas: Int =
        (minReplicas + rng.nextInt(numResources - minReplicas + 1)).max(maxReplicaMinBound)
      KeyReplicationConfig(
        minReplicas = minReplicas,
        maxReplicas = maxReplicas
      )
    }
    // Choose a total load that is anywhere between 0% and 120% of the max capacity
    def pickTotalLoad(numResources: Int): Double = {
      rng.nextDouble() * 1.2 * maxLoadHint * numResources
    }
    // Choose whether this round will have a hot key
    def pickHasHotKey: Boolean = rng.nextBoolean()

    // Start with an initial assignment over a random subset of resources
    var previousAssignment: Assignment =
      generateInitialAssignment(
        target,
        pickSubsetOfResources(),
        KeyReplicationConfig.DEFAULT_SINGLE_REPLICA
      )

    // ArrayBuffers to track the imbalance ratios as the Algorithm iterates:
    // each time a new assignment is generated, the measured min imbalance ratio
    // (i.e. (avg - min)/ adjustedMaxLoadHint) and max imbalance ratio
    // (i.e. (max - avg) / adjustedMaxLoadHint) is recorded in these arrays.
    val minLoadImbalanceRatios = mutable.ArrayBuffer[Double]()
    val maxLoadImbalanceRatios = mutable.ArrayBuffer[Double]()
    // For size-limit scenarios, the measured size overshoot ratio (i.e.
    // maxSize / maxDesiredSize - 1) of each generated assignment.
    val sizeOvershootRatios = mutable.ArrayBuffer[Double]()

    for (_: Int <- 0 until generationRounds) {
      val resources: Resources = pickSubsetOfResources()
      val hasHotKey: Boolean = pickHasHotKey
      val totalLoad: Double = pickTotalLoad(resources.availableResources.size)
      // Without a hot key, the base load map is the load map. With a hot key, it bears
      // (1 - `hotKeyLoadFraction`) of the total load, and the hot key's load is added separately
      // below.
      val baseLoadMap: LoadMap = createRandomLoadMap(
        rng,
        totalLoad = if (hasHotKey) totalLoad * (1.0 - hotKeyLoadFraction) else totalLoad,
        numSlices = loadMapNumSlices,
        maxToMinDensityRatio = loadMapMaxToMinDensityRatio
      )
      val loadMap: LoadMap = if (!hasHotKey) {
        baseLoadMap
      } else {
        // Include a hot key in the load map by picking some random slice's low-key in the base
        // load map to be the hot key, and splicing it out from the load map to assign it
        // `hotKeyLoadFraction` of the total load, then re-build the load map with this new single
        // hot key slice.
        val hotKey: SliceKey =
          baseLoadMap.sliceMap
            .entries(rng.nextInt(baseLoadMap.sliceMap.entries.size))
            .slice
            .lowInclusive
        val entries: Vector[LoadMap.Entry] = baseLoadMap.sliceMap.entries.flatMap {
          (loadMapEntry: LoadMap.Entry) =>
            if (loadMapEntry.slice.lowInclusive == hotKey) {
              val slice: Slice = loadMapEntry.slice
              val key: SliceKey = slice.lowInclusive
              val left: LoadMap.Entry =
                LoadMap.Entry(Slice(key, key.successor()), totalLoad * hotKeyLoadFraction)
              val right: LoadMap.Entry =
                LoadMap.Entry(Slice(key.successor(), slice.highExclusive), loadMapEntry.load)
              Vector(left, right)
            } else {
              Vector(loadMapEntry)
            }
        }
        LoadMap.newBuilder().putLoad(entries: _*).build()
      }
      val baseConfig = createConfigForLoadBalancing(
        chaosTestCase.churnConfig,
        maxLoadHint,
        imbalanceToleranceHint = loadImbalanceToleranceHintP,
        uniformLoadReservationHint = pickUniformLoadReservationHintP
      )
      val targetConfig = baseConfig.copy(
        loadBalancingConfig = baseConfig.loadBalancingConfig.copy(
          replicationThresholdOverride = chaosTestCase.replicationThresholdOverride
        ),
        keyReplicationConfig =
          pickKeyReplicationConfig(resources.availableResources.size, hasHotKey)
      )
      // For size-limit scenarios, configure the size limit and pick a random size map.
      val sizeMapOpt: Option[SizeMap] = chaosTestCase.sizeLimitScenarioOpt.map {
        scenario: SizeLimitChaosScenario =>
          // The total size of the size map. Each replica holds a full copy, so the total target
          // size is up to `minReplicas` times larger; dividing by it keeps that total within 120%
          // of the hint across all resources.
          val totalSize: Double = rng.nextDouble() * 1.2 * sizeLimitHint *
            resources.availableResources.size / targetConfig.keyReplicationConfig.minReplicas
          scenario.sizeCorrelation match {
            case SizeCorrelation.Independent =>
              createRandomSizeMap(
                rng,
                totalSize,
                numSlices = loadMapNumSlices,
                maxToMinDensityRatio = loadMapMaxToMinDensityRatio
              )
            case SizeCorrelation.ProportionalToLoad =>
              // Proportional to the base load map, which excludes the hot key: the hot key bears
              // `hotKeyLoadFraction` (half) of the load, and that share of the size on one
              // unsplittable key would overshoot any size limit on its own.
              val baseTotalLoad: Double = baseLoadMap.getLoad(Slice.FULL)
              val sizePerLoad: Double = if (baseTotalLoad > 0) totalSize / baseTotalLoad else 0
              val entries: Vector[SizeMap.Entry] = baseLoadMap.sliceMap.entries.map {
                entry: LoadMap.Entry =>
                  SizeMap.Entry(entry.slice, entry.load * sizePerLoad)
              }
              SizeMap.newBuilder().putSize(entries: _*).build()
          }
      }
      val sizedTargetConfig: InternalTargetConfig =
        if (sizeMapOpt.isDefined) withSizeLimit(targetConfig, sizeLimitHint) else targetConfig
      // Advance the fakeClock by a random duration between 1 and the churn duration so that slices
      // moved in the previous round have some churn decay.
      val churnDurationSeconds: Int = chaosTestCase.churnConfig.duration.toSeconds.toInt
      if (churnDurationSeconds > 0) {
        fakeClock.advanceBy((1 + rng.nextInt(churnDurationSeconds)).seconds)
      }
      val newAssignment: Assignment = generateAssignmentWithSizes(
        target,
        sizedTargetConfig,
        resources,
        previousAssignment,
        loadMap,
        sizeMapOpt
      )

      val metric: LoadBalancingMetricConfig = targetConfig.loadBalancingConfig.primaryRateMetric
      val totalRawLoad: Double =
        newAssignment.sliceMap.entries.map(_.primaryRateLoadOpt.getOrElse(0.0)).sum
      val totalReservedLoad: Double = targetConfig.loadBalancingConfig.primaryRateMetric
        .getUniformReservedLoad(
          availableResourceCount = newAssignment.assignedResources.size
        )
      val totalReservationAdjustedLoad: Double = totalRawLoad + totalReservedLoad
      val averageReservationAdjustedLoad
          : Double = totalReservationAdjustedLoad / resources.availableResources.size
      val adjustedMaxLoadHint: Double = metric.maxLoadHint.max(averageReservationAdjustedLoad)

      // Verify that the assignment is reasonable. However, we don't care about the imbalance
      // verification inside `assertDesirableAssignmentProperties`, as we are performing more
      // fine-grained verification later based on statistics. So we just pass in an
      // `imbalanceToleranceOverrideOpt` that is large enough to pass
      // `assertDesirableAssignmentProperties`.
      assertDesirableAssignmentProperties(
        targetConfig,
        newAssignment,
        resources,
        imbalanceToleranceOverrideOpt = Some(adjustedMaxLoadHint)
      )

      // Calculate the reservation adjusted load for each resource in the new assigment, and then
      // record the minimum and maximum values of them for statistics verification.
      val reservationAdjustedLoadStats: AssignmentLoadStats =
        AssignmentLoadStats.calculateSelfTrackedAdjustedLoadStats(
          newAssignment,
          targetConfig.loadBalancingConfig
        )
      val reservationAdjustedLoadByResource: Map[Squid, Double] =
        reservationAdjustedLoadStats.loadByResource
      minLoadImbalanceRatios +=
      (averageReservationAdjustedLoad - reservationAdjustedLoadByResource.values.min) /
      adjustedMaxLoadHint
      maxLoadImbalanceRatios +=
      (reservationAdjustedLoadByResource.values.max - averageReservationAdjustedLoad) /
      adjustedMaxLoadHint
      for (sizeMap: SizeMap <- sizeMapOpt) {
        val maxDesiredSize: Double =
          getMaxDesiredSize(sizeLimitHint, resources, newAssignment, sizeMap)
        val maxSize: Double = getSizeByResource(newAssignment, sizeMap).values.max
        sizeOvershootRatios += maxSize / maxDesiredSize - 1
      }

      previousAssignment = newAssignment
    }

    // Finished all iterations of assignment generation. Verify the imbalance ratio statistics.
    // Without a size limit, there are no size overshoot ratios and nothing to check.
    val sizeOvershootRatioIcdfBound: DiscreteInverseCdf = chaosTestCase.sizeLimitScenarioOpt
      .map { scenario: SizeLimitChaosScenario =>
        scenario.sizeOvershootRatioIcdfBound
      }
      .getOrElse(DiscreteInverseCdf(points = SortedMap.empty))
    for (entry <- Seq(
        // The Strings indicating ratio types used in debug messages.
        (minLoadImbalanceRatios, chaosTestCase.minToAvgImbalanceRatioIcdfBound, "min load"),
        (maxLoadImbalanceRatios, chaosTestCase.avgToMaxImbalanceRatioIcdfBound, "max load"),
        (sizeOvershootRatios, sizeOvershootRatioIcdfBound, "size overshoot")
      )) {
      val (actualImbalanceRatios, imbalanceRatioBound, imbalanceRatioType): (
          Seq[Double],
          DiscreteInverseCdf,
          String) = entry
      val sortedImbalanceRatios: Seq[Double] = actualImbalanceRatios.sorted
      for (entry <- imbalanceRatioBound.points) {
        val (cumulativeProbability, imbalanceRatioBound): (Double, Double) = entry
        val indexAtCumulativeProbability: Int =
          ((sortedImbalanceRatios.size - 1) * cumulativeProbability).toInt
        val measuredImbalanceRatio: Double = sortedImbalanceRatios(indexAtCumulativeProbability)
        def getDebugMessageTable: AsciiTable = {
          new AsciiTable(
            AsciiTable.Header("percentile"),
            AsciiTable.Header(s"measured $imbalanceRatioType imbalance ratio"),
            AsciiTable.Header(s"$imbalanceRatioType imbalance ratio bound")
          ).appendRow(
            (cumulativeProbability * 100).toInt.toString,
            measuredImbalanceRatio.toString,
            imbalanceRatioBound.toString
          )
        }
        assert(
          sortedImbalanceRatios(indexAtCumulativeProbability) <= imbalanceRatioBound,
          s"\n$getDebugMessageTable\n" // Insert newlines to show the table in a clear format.
        )
      }
    }
  }
}
