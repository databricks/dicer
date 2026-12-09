package com.databricks.dicer.external

import scala.collection.mutable
import scala.concurrent.duration._
import scala.util.Random
import com.google.common.primitives.Longs
import com.databricks.caching.util.{AssertionWaiter, TestUtils}
import com.databricks.conf.Configs
import com.databricks.dicer.assigner.conf.DicerAssignerConf
import com.databricks.dicer.assigner.config.InternalTargetConfig.{
  LoadBalancingConfig,
  LoadBalancingMetricConfig,
  LoadWatcherTargetConfig
}
import com.databricks.dicer.assigner.config.{InternalTargetConfig, InternalTargetConfigMap}
import com.databricks.dicer.assigner.config.testing.ConfigTestUtils
import com.databricks.dicer.client.testing.SliceletHarness
import com.databricks.dicer.common.SliceletData.LoadDistribution
import com.databricks.dicer.common.{Assignment, ClientRequest, SliceletData, TargetName}
import com.databricks.dicer.common.testing.{InternalDicerTestEnvironment, TestAssigner}
import com.databricks.dicer.common.testing.SliceTestUtils.identityKey
import com.databricks.dicer.friend.Squid
import com.databricks.testing.DatabricksTest
import com.databricks.rpc.RequestHeaders

/**
 * Integration test verifying that fine-grained load distribution reporting improves load balancing
 * in the presence of hot ranges.
 */
abstract class RangeShardingIntegrationSuiteBase extends DatabricksTest {

  /**
   * The targets used by the hot-range scenarios. They must be defined in advance to inject
   * TargetConfig into the test Assigner.
   */
  private val SINGLE_HOT_RANGE_TARGET: Target = Target("range-sharding-single-hot-range")
  private val MULTIPLE_HOT_RANGES_TARGET: Target = Target("range-sharding-multiple-hot-ranges")

  /**
   * How often the Assigner runs load balancing for the test targets. Override it to be smaller than
   * the production value (1 minute) to avoid this test running too long.
   */
  private val LOAD_BALANCING_INTERVAL: FiniteDuration = 3.seconds

  /** The static Dicer Assigner Conf used in this suite. */
  private val assignerConf = new DicerAssignerConf(
    Configs.parseMap(
      // Set a smaller watch request timeout than production value (5s) so that the Slicelets
      // can send sufficient watch requests to the Assigner in the smaller load balancing
      // interval used in this suite.
      "databricks.dicer.internal.cachingteamonly.watchServerSuggestedRpcTimeoutMillis" -> 500
    )
  )

  /** Target config with necessary overrides to enable range sharding and speed up the test. */
  private val targetConfig = InternalTargetConfig.forTest.DEFAULT.copy(
    loadWatcherConfig = LoadWatcherTargetConfig(
      // Incorporate load reports regardless of how short their window is.
      minDuration = 1.nanosecond,
      maxAge = 5.minutes,
      // Disable top keys so that the load distribution alone drives splitting.
      useTopKeys = false,
      useLoadDistribution = true
    ),
    loadBalancingConfig = LoadBalancingConfig(
      loadBalancingInterval = LOAD_BALANCING_INTERVAL,
      // No churn penalty: this test is about placement, not churn minimization.
      ConfigTestUtils.ZERO_PENALTY_CHURN_CONFIG,
      // A small max load hint, so that the imbalance tolerance scales with the observed load.
      LoadBalancingMetricConfig(maxLoadHint = 1)
    )
  )

  /** The test environment used for all tests with the configs above injected. */
  protected val testEnv: InternalDicerTestEnvironment = InternalDicerTestEnvironment.create(
    numAssigners = 0,
    config = TestAssigner.Config.create(assignerConf),
    targetConfigMap = InternalTargetConfigMap.create(
      clusterConfigScopeOpt = None,
      Seq(SINGLE_HOT_RANGE_TARGET, MULTIPLE_HOT_RANGES_TARGET).map { target: Target =>
        TargetName.forTarget(target) -> targetConfig
      }.toMap
    )
  )

  /** Creates an unstarted Slicelet with load distribution reporting enabled. */
  protected def createSlicelet(target: Target, selfPort: Int): SliceletHarness

  override def beforeEach(): Unit = {
    super.beforeEach()
    testEnv.addAssigner(TestAssigner.Config.create(assignerConf))
  }

  override def afterEach(): Unit = {
    try {
      testEnv.clear()
    } finally {
      super.afterEach()
    }
  }

  override def afterAll(): Unit = {
    try {
      testEnv.stop()
    } finally {
      super.afterAll()
    }
  }

  /**
   * Creates and starts a Slicelet for `target` with load distribution reporting enabled.
   * Returns the harness to communicate with the Slicelet.
   *
   * @param target The target the Slicelet serves.
   * @param selfPort The port the Slicelet advertises; must be unique per Slicelet so that each
   *                 Slicelet is a distinct resource.
   */
  private def createAndStartSlicelet(target: Target, selfPort: Int): SliceletHarness = {
    val slicelet: SliceletHarness = createSlicelet(target, selfPort)
    slicelet.start(selfPort, listenerOpt = None)
    slicelet
  }

  /**
   * Creates `count` unique, ascending SliceKeys that share the 8-byte big-endian encoding of
   * `sharedPrefix` as a prefix, each followed by the 8-byte big-endian encoding of its index.
   */
  private def createSliceKeys(sharedPrefix: Long, count: Int): Seq[SliceKey] = {
    (0 until count).map { index: Int =>
      identityKey(Longs.toByteArray(sharedPrefix) ++ Longs.toByteArray(index.toLong))
    }
  }

  /**
   * Given the load distribution in `loadRates`, asserts that Dicer can balance the load on
   * `numSlicelets` Slicelets below `maxLoadImbalanceRatio` within reasonable time (a few rounds of
   * load balancing). With some skewed hot ranges in `loadRates`, this function will time out if
   * load distribution is not enabled.
   *
   * @param target The target the Slicelets serve. Each test uses its own target, so that load
   *               reports from earlier tests do not carry over.
   * @param numSlicelets The number of Slicelets the load is balanced across.
   * @param loadRates The relative rate of load for each SliceKey that the test is going to
   *                  increment load for. This load is relative and doesn't represent the absolute
   *                  values of primary rate load, but this should not affect the load balancing
   *                  behavior as long as it's far above the max load hint.
   * @param maxLoadImbalanceRatio The maximum allowed ratio of the most-loaded Slicelet's load to
   *                              the average.
   */
  private def assertHotRangesBalancedWithinShortTime(
      target: Target,
      numSlicelets: Int,
      loadRates: Seq[(SliceKey, Int)],
      maxLoadImbalanceRatio: Double): Unit = {

    // Setup: Create `numSlicelets` Slicelets from scratch.

    // The port advertised by the first Slicelet; each subsequent Slicelet uses the next port.
    val baseSliceletPort: Int = 10000

    val totalLoad: Int = loadRates.map { case (_: SliceKey, weight: Int) => weight }.sum

    val slicelets: Seq[SliceletHarness] =
      (0 until numSlicelets).map { index: Int =>
        createAndStartSlicelet(target, selfPort = baseSliceletPort + index)
      }
    val sliceletSquids: Set[Squid] = slicelets.map { slicelet: SliceletHarness =>
      slicelet.squid
    }.toSet

    // Setup: Wait until every Slicelet is assigned, so that later assignment changes come from load
    // balancing rather than from Slicelets joining.
    AssertionWaiter("Wait for all Slicelets to be assigned").await {
      val assignmentOpt: Option[Assignment] =
        TestUtils.awaitResult(testEnv.testAssigner.getAssignment(target), Duration.Inf)
      // Assignment contains all Slicelets.
      assert(assignmentOpt.exists((_: Assignment).assignedResources == sliceletSquids))
    }

    // Setup: Open a handle for every hot key on every Slicelet up front.
    val sliceKeyHandles: Map[(Squid, SliceKey), SliceletHarness.SliceKeyHandle] = (for {
      slicelet: SliceletHarness <- slicelets
      (key: SliceKey, _: Int) <- loadRates
    } yield (slicelet.squid, key) -> slicelet.createHandle(key)).toMap

    // Drive load until the known per-key load is balanced.
    try {
      AssertionWaiter(
        "Wait for the hot range load to be balanced",
        // We wait for 10 seconds of timeout. With LB interval of 3 seconds, it allows about 3
        // rounds of load balancing to bring load imbalance ratio down below
        // `maxLoadImbalanceRatio`.
        timeout = 10.seconds,
        // The poll interval should be well below the LB interval.
        pollInterval = 200.milliseconds
      ).await {
        val assignmentOpt: Option[Assignment] =
          TestUtils.awaitResult(testEnv.testAssigner.getAssignment(target), Duration.Inf)
        assert(assignmentOpt.isDefined)
        // Wait until all Slicelets received the latest assignment.
        for (slicelet: SliceletHarness <- slicelets) {
          assert(slicelet.latestAssignmentOpt == assignmentOpt)
        }

        // Increment the load based on the hot ranges and the latest assignment. Record the total
        // incremented load for each Slicelet in this round.
        val loadBySquid: mutable.Map[Squid, Int] = mutable.Map[Squid, Int]().withDefaultValue(0)
        for (keyWeight: (SliceKey, Int) <- loadRates) {
          val (key, weight): (SliceKey, Int) = keyWeight
          val owners: Set[Squid] = assignmentOpt.get.sliceMap.lookUp(key).resourcesSet
          // Key replication is disabled, so every key has exactly one owner.
          assert(owners.size == 1, s"Expected exactly one owner for $key, but got $owners")
          sliceKeyHandles((owners.head, key)).incrementLoadBy(weight)
          loadBySquid(owners.head) += weight
        }

        // Check reports while traffic is active; a later empty report can replace the latest CDF.
        assert {
          slicelets.exists { slicelet: SliceletHarness =>
            val watchRequestOpt: Option[(RequestHeaders, ClientRequest)] =
              testEnv.testAssigner.getLatestSliceletWatchRequest(target, slicelet.squid)
            watchRequestOpt.exists {
              case (_: RequestHeaders, request: ClientRequest) =>
                request.subscriberData match {
                  case sliceletData: SliceletData =>
                    sliceletData.attributedMetrics.exists { metrics: SliceletData.SliceMetrics =>
                      metrics.loadDistributionOpt.exists((_: LoadDistribution).points.nonEmpty)
                    }
                  case _ => false
                }
            }
          }
        }

        // Wait until the load imbalance ratio is below maxLoadImbalanceRatio. 1.0 is perfectly
        // balanced.
        val averageLoad: Double = totalLoad.toDouble / numSlicelets
        assert(loadBySquid.values.max / averageLoad <= maxLoadImbalanceRatio)
      }
    } finally {
      for (handle: SliceletHarness.SliceKeyHandle <- sliceKeyHandles.values) {
        handle.close()
      }
    }
  }

  test("Assigner balances a narrow, unevenly loaded hot range within a few rounds") {
    // Test plan: Verify that the Assigner uses Slicelet-reported load distributions to balance a
    // hot key range in a few rounds. The hot key range is far narrower than any Slice the Assigner
    // would split in reasonable time (e.g. 64 LB rounds) by assuming uniform load.

    // Setup: Create the load recorded per round for each hot key. The narrow hot range has an
    // 8-byte shared prefix, so it occupies 1/2^64 of the Slice space.

    val numKeysPerSubRange: Int = 64
    // To improve fidelity, the hot range consists of three sub-ranges with differently skewed load:
    // 1. linearly increasing (1000 to 64000),
    val linearWeights: Seq[Int] = 1000 to numKeysPerSubRange * 1000 by 1000
    // 2. exponentially increasing (doubling every 8 keys, from 1000 to 235000),
    val exponentialWeights: Seq[Int] = (0 until numKeysPerSubRange).map { index: Int =>
      math.round(math.pow(2, index / 8.0) * 1000).toInt
    }
    // 3. random (100 to 6400)
    val random: Random = TestUtils.newRandomWithLoggedSeed()
    val randomWeights: Seq[Int] = Seq.fill(numKeysPerSubRange) {
      (1 + random.nextInt(numKeysPerSubRange)) * 100
    }
    // Splitting the hot range into equal key counts (as a uniform-load assumption would) leaves it
    // badly imbalanced.
    val keysInHotRange: Seq[SliceKey] =
      createSliceKeys(sharedPrefix = 0x4242424242424242L, count = 3 * numKeysPerSubRange)
    // The load rates combine 3 different load distributions.
    val loadRates: Seq[(SliceKey, Int)] =
      keysInHotRange.take(numKeysPerSubRange).zip(linearWeights) ++
      keysInHotRange.slice(numKeysPerSubRange, 2 * numKeysPerSubRange).zip(exponentialWeights) ++
      keysInHotRange.takeRight(numKeysPerSubRange).zip(randomWeights)

    assertHotRangesBalancedWithinShortTime(
      SINGLE_HOT_RANGE_TARGET,
      numSlicelets = 4,
      loadRates = loadRates,
      // The Assigner aims for at most 10% above the average of its estimated load (the default
      // imbalance tolerance), but the Assigner Algorithm is only best-effort and doesn't guarantee
      // the imbalance ratio. So we verify for at most 40% above the average within a few rounds.
      maxLoadImbalanceRatio = 1.4
    )
  }

  test("Assigner balances multiple hot ranges with different loads within a few rounds") {
    // Test plan: Verify that the Assigner uses Slicelet-reported load distributions to balance
    // several narrow hot ranges at once, when the ranges differ in both total load and in how load
    // is distributed within them.

    // Heavy, exponentially increasing load (doubling every 16 keys, from 1 to 245); total ~5.8K,
    // about 1.7x the average per-Slicelet load.
    val exponentialWeights: Seq[Int] = (0 until 128).map { index: Int =>
      math.round(math.pow(2, index / 16.0)).toInt
    }
    // Heavy, linearly decreasing load (192 down to 3); total ~6.2K, about 1.8x the average.
    val decreasingWeights: Seq[Int] = (64 to 1 by -1).map { index: Int =>
      3 * index
    }
    // Light, uniform load; total 640.
    val uniformWeights: Seq[Int] = Seq.fill(32)(20)
    // Light, random load (1 to 32)
    val random: Random = TestUtils.newRandomWithLoggedSeed()
    val randomWeights: Seq[Int] = Seq.fill(64)(1 + random.nextInt(32))

    // The load rates combine 4 different load distributions with different prefixes.
    val loadRates: Seq[(SliceKey, Int)] =
      createSliceKeys(0x2222222222222222L, exponentialWeights.size).zip(exponentialWeights) ++
      createSliceKeys(0x6666666666666666L, decreasingWeights.size).zip(decreasingWeights) ++
      createSliceKeys(0xAAAAAAAAAAAAAAAAL, uniformWeights.size).zip(uniformWeights) ++
      createSliceKeys(0xDDDDDDDDDDDDDDDDL, randomWeights.size).zip(randomWeights)

    assertHotRangesBalancedWithinShortTime(
      MULTIPLE_HOT_RANGES_TARGET,
      numSlicelets = 4,
      loadRates = loadRates,
      // 50% imbalance headroom for the multi-range case. Leaving either heavy range unsplit would
      // exceed this.
      maxLoadImbalanceRatio = 1.5
    )
  }

}
