package com.databricks.dicer.assigner.config

import com.databricks.dicer.assigner.config.testing.{ConfigTestUtils}

import java.time.Instant
import scala.concurrent.duration._

import com.databricks.api.proto.dicer.assigner.config.{
  AdvancedTargetConfigFieldsP,
  HealthWatcherConfigP,
  InternalDicerTargetConfigP,
  LoadWatcherConfigP,
  ReplicationThresholdOverrideP,
  TargetWatchRequestRateLimitConfigP
}
import com.databricks.api.proto.dicer.external.LoadBalancingMetricConfigP.{
  ImbalanceToleranceHintP,
  ReservationHintP
}
import com.databricks.api.proto.dicer.external.{
  KeySensitivityConfigP,
  KeyReplicationConfigP,
  LoadBalancingMetricConfigP,
  TargetConfigFieldsP
}
import com.databricks.api.proto.dicer.external.KeySensitivityConfigP.SliceKeySensitivityP

import com.databricks.caching.util.TestUtils.assertThrow
import com.databricks.dicer.assigner.config.InternalTargetConfig.{
  HealthWatcherTargetConfig,
  KeyOfDeathProtectionConfig,
  KeyReplicationConfig,
  KeySensitivityConfig,
  LoadBalancingConfig,
  LoadBalancingMetricConfig,
  LoadWatcherTargetConfig,
  ReplicationThresholdOverride,
  SizeLimitMetricConfig,
  TargetWatchRequestRateLimitConfig
}
import com.databricks.dicer.common.SliceKeySensitivity
import com.databricks.dicer.common.TargetName
import com.databricks.dicer.common.testing.SliceTestUtils.{
  LowInclusiveLongFluent,
  SliceAssignmentFluet,
  SliceAssignmentSliceFluent,
  createLooseGeneration,
  createTestSquid,
  toSliceKey,
  toSquid,
  toSquidWithValue
}
import com.databricks.dicer.common.{SliceAssignment, SubsliceAnnotation}
import com.databricks.dicer.friend.Squid
import com.databricks.rpc.DatabricksObjectMapper
import com.databricks.testing.DatabricksTest
class InternalTargetConfigSuite extends DatabricksTest {

  test("LoadBalancingMetricConfig tolerance") {
    // Test plan: verify the expected imbalance tolerance ratios and values are returned for various
    // LoadBalancingMetric values.

    case class TestCase(
        metric: LoadBalancingMetricConfig,
        expectedRatio: Double,
        expectedValue: Double)
    val testCases = Seq(
      TestCase(
        LoadBalancingMetricConfig(maxLoadHint = 1000, ImbalanceToleranceHintP.DEFAULT),
        expectedRatio = 0.1,
        expectedValue = 100
      ),
      TestCase(
        LoadBalancingMetricConfig(maxLoadHint = 1000, ImbalanceToleranceHintP.TIGHT),
        expectedRatio = 0.025,
        expectedValue = 25
      ),
      TestCase(
        LoadBalancingMetricConfig(maxLoadHint = 1000, ImbalanceToleranceHintP.LOOSE),
        expectedRatio = 0.4,
        expectedValue = 400
      ),
      TestCase(
        LoadBalancingMetricConfig(maxLoadHint = 100, ImbalanceToleranceHintP.DEFAULT),
        expectedRatio = 0.1,
        expectedValue = 10
      ),
      TestCase(
        LoadBalancingMetricConfig(maxLoadHint = 100, ImbalanceToleranceHintP.TIGHT),
        expectedRatio = 0.025,
        expectedValue = 2.5
      ),
      TestCase(
        LoadBalancingMetricConfig(maxLoadHint = 100, ImbalanceToleranceHintP.LOOSE),
        expectedRatio = 0.4,
        expectedValue = 40
      )
    )
    for (testCase <- testCases) {
      val actualRatio = testCase.metric.imbalanceToleranceRatio
      val actualValue = testCase.metric.absoluteImbalanceTolerance
      assert(actualRatio == testCase.expectedRatio, s"for $testCase")
      assert(actualValue == testCase.expectedValue, s"for $testCase")
    }
  }

  test("SizeLimitMetricConfig accepts a positive, finite size limit hint") {
    // Test plan: Verify that a valid size limit hint is kept as given. Do this by creating configs
    // with a small and an ordinary positive hint and reading the hint back.
    assert(SizeLimitMetricConfig(sizeLimitHint = 1e-9).sizeLimitHint == 1e-9)
    assert(SizeLimitMetricConfig(sizeLimitHint = 100).sizeLimitHint == 100)
  }

  namedGridTest("SizeLimitMetricConfig rejects a size limit hint that isn't positive and finite")(
    Map(
      "zero" -> 0.0,
      "negative" -> -1.0,
      "NaN" -> Double.NaN,
      "infinite" -> Double.PositiveInfinity
    )
  ) { sizeLimitHint: Double =>
    // Test plan: Verify that invalid size limit hints are rejected. Do this by creating a config
    // with each invalid hint and expecting an IllegalArgumentException.
    assertThrow[IllegalArgumentException]("size limit hint must be a positive, finite number") {
      SizeLimitMetricConfig(sizeLimitHint)
    }
  }

  test("InternalTargetConfig.fromProto") {
    // Test plan: verify that parsing valid `TargetConfigP` protos yields the expected
    // `InternalTargetConfig` values.

    case class TestCase(
        proto: TargetConfigFieldsP,
        advancedProto: AdvancedTargetConfigFieldsP,
        expected: InternalTargetConfig)
    val testCases = Seq(
      TestCase(
        TargetConfigFieldsP(
          primaryRateMetricConfig = Some(
            LoadBalancingMetricConfigP(
              maxLoadHint = Some(1000)
            )
          )
        ),
        AdvancedTargetConfigFieldsP(),
        InternalTargetConfig(
          LoadWatcherTargetConfig.DEFAULT,
          LoadBalancingConfig(
            loadBalancingInterval = 1.minute,
            ChurnConfig.DEFAULT,
            LoadBalancingMetricConfig(1000, ImbalanceToleranceHintP.DEFAULT)
          ),
          KeyReplicationConfig.DEFAULT_SINGLE_REPLICA,
          HealthWatcherTargetConfig.DEFAULT,
          KeyOfDeathProtectionConfig.DEFAULT,
          TargetWatchRequestRateLimitConfig.DEFAULT,
          AuthorizerHelper.DEFAULT_AUTHORIZER,
          KeySensitivityConfig.DEFAULT,
          useAlternativeTarget = false,
          ownerTeamName = ""
        )
      ),
      TestCase(
        TargetConfigFieldsP(
          primaryRateMetricConfig = Some(
            LoadBalancingMetricConfigP(
              maxLoadHint = Some(1000)
            )
          )
        ),
        AdvancedTargetConfigFieldsP(
          loadWatcherConfig = Some(
            LoadWatcherConfigP(
              minDurationSeconds = Some(42),
              maxAgeSeconds = Some(47)
            )
          )
        ),
        InternalTargetConfig(
          LoadWatcherTargetConfig(
            minDuration = 42.seconds,
            maxAge = 47.seconds,
            useTopKeys = true,
            useLoadDistribution = false
          ),
          LoadBalancingConfig(
            loadBalancingInterval = 1.minute,
            ChurnConfig.DEFAULT,
            LoadBalancingMetricConfig(1000, ImbalanceToleranceHintP.DEFAULT)
          ),
          KeyReplicationConfig.DEFAULT_SINGLE_REPLICA,
          HealthWatcherTargetConfig.DEFAULT,
          KeyOfDeathProtectionConfig.DEFAULT,
          TargetWatchRequestRateLimitConfig.DEFAULT,
          AuthorizerHelper.DEFAULT_AUTHORIZER,
          KeySensitivityConfig.DEFAULT,
          useAlternativeTarget = false,
          ownerTeamName = ""
        )
      ),
      TestCase(
        TargetConfigFieldsP(
          primaryRateMetricConfig = Some(
            LoadBalancingMetricConfigP(
              maxLoadHint = Some(1000)
            )
          )
        ),
        AdvancedTargetConfigFieldsP(
          loadWatcherConfig = Some(
            LoadWatcherConfigP(useTopKeys = Some(true))
          )
        ),
        InternalTargetConfig(
          LoadWatcherTargetConfig.DEFAULT.copy(useTopKeys = true),
          LoadBalancingConfig(
            loadBalancingInterval = 1.minute,
            ChurnConfig.DEFAULT,
            LoadBalancingMetricConfig(1000, ImbalanceToleranceHintP.DEFAULT)
          ),
          KeyReplicationConfig.DEFAULT_SINGLE_REPLICA,
          HealthWatcherTargetConfig.DEFAULT,
          KeyOfDeathProtectionConfig.DEFAULT,
          TargetWatchRequestRateLimitConfig.DEFAULT,
          AuthorizerHelper.DEFAULT_AUTHORIZER,
          KeySensitivityConfig.DEFAULT,
          useAlternativeTarget = false,
          ownerTeamName = ""
        )
      ),
      TestCase(
        TargetConfigFieldsP(
          primaryRateMetricConfig = Some(
            LoadBalancingMetricConfigP(
              maxLoadHint = Some(1000)
            )
          )
        ),
        AdvancedTargetConfigFieldsP(
          loadWatcherConfig = Some(
            LoadWatcherConfigP(useLoadDistribution = Some(true))
          )
        ),
        InternalTargetConfig(
          LoadWatcherTargetConfig.DEFAULT.copy(useLoadDistribution = true),
          LoadBalancingConfig(
            loadBalancingInterval = 1.minute,
            ChurnConfig.DEFAULT,
            LoadBalancingMetricConfig(1000, ImbalanceToleranceHintP.DEFAULT)
          ),
          KeyReplicationConfig.DEFAULT_SINGLE_REPLICA,
          HealthWatcherTargetConfig.DEFAULT,
          KeyOfDeathProtectionConfig.DEFAULT,
          TargetWatchRequestRateLimitConfig.DEFAULT,
          AuthorizerHelper.DEFAULT_AUTHORIZER,
          KeySensitivityConfig.DEFAULT,
          useAlternativeTarget = false,
          ownerTeamName = ""
        )
      ),
      TestCase(
        TargetConfigFieldsP(
          primaryRateMetricConfig = Some(
            LoadBalancingMetricConfigP(
              maxLoadHint = Some(100),
              imbalanceToleranceHint = Some(ImbalanceToleranceHintP.TIGHT)
            )
          )
        ),
        AdvancedTargetConfigFieldsP(),
        InternalTargetConfig(
          LoadWatcherTargetConfig.DEFAULT,
          LoadBalancingConfig(
            loadBalancingInterval = 1.minute,
            ChurnConfig.DEFAULT,
            LoadBalancingMetricConfig(100, ImbalanceToleranceHintP.TIGHT)
          ),
          KeyReplicationConfig.DEFAULT_SINGLE_REPLICA,
          HealthWatcherTargetConfig.DEFAULT,
          KeyOfDeathProtectionConfig.DEFAULT,
          TargetWatchRequestRateLimitConfig.DEFAULT,
          AuthorizerHelper.DEFAULT_AUTHORIZER,
          KeySensitivityConfig.DEFAULT,
          useAlternativeTarget = false,
          ownerTeamName = ""
        )
      ),
      TestCase(
        TargetConfigFieldsP(
          primaryRateMetricConfig = Some(
            LoadBalancingMetricConfigP(
              maxLoadHint = Some(100),
              imbalanceToleranceHint = Some(ImbalanceToleranceHintP.TIGHT)
            )
          )
        ),
        AdvancedTargetConfigFieldsP(
          keyReplicationConfig = Some(
            KeyReplicationConfigP(minReplicas = Some(5), maxReplicas = Some(10))
          )
        ),
        InternalTargetConfig(
          LoadWatcherTargetConfig.DEFAULT,
          LoadBalancingConfig(
            loadBalancingInterval = 1.minute,
            ChurnConfig.DEFAULT,
            LoadBalancingMetricConfig(100, ImbalanceToleranceHintP.TIGHT)
          ),
          KeyReplicationConfig(minReplicas = 5, maxReplicas = 10),
          HealthWatcherTargetConfig.DEFAULT,
          KeyOfDeathProtectionConfig.DEFAULT,
          TargetWatchRequestRateLimitConfig.DEFAULT,
          AuthorizerHelper.DEFAULT_AUTHORIZER,
          KeySensitivityConfig.DEFAULT,
          useAlternativeTarget = false,
          ownerTeamName = ""
        )
      ),
      TestCase(
        TargetConfigFieldsP(
          primaryRateMetricConfig = Some(
            LoadBalancingMetricConfigP(
              maxLoadHint = Some(100),
              imbalanceToleranceHint = Some(ImbalanceToleranceHintP.TIGHT)
            )
          )
        ),
        AdvancedTargetConfigFieldsP(
          healthWatcherConfig = Some(
            HealthWatcherConfigP()
          )
        ),
        InternalTargetConfig(
          LoadWatcherTargetConfig.DEFAULT,
          LoadBalancingConfig(
            loadBalancingInterval = 1.minute,
            ChurnConfig.DEFAULT,
            LoadBalancingMetricConfig(100, ImbalanceToleranceHintP.TIGHT)
          ),
          KeyReplicationConfig.DEFAULT_SINGLE_REPLICA,
          HealthWatcherTargetConfig.DEFAULT,
          KeyOfDeathProtectionConfig.DEFAULT,
          TargetWatchRequestRateLimitConfig.DEFAULT,
          AuthorizerHelper.DEFAULT_AUTHORIZER,
          KeySensitivityConfig.DEFAULT,
          useAlternativeTarget = false,
          ownerTeamName = ""
        )
      ),
      TestCase(
        TargetConfigFieldsP(
          primaryRateMetricConfig = Some(
            LoadBalancingMetricConfigP(
              maxLoadHint = Some(100)
            )
          )
        ),
        AdvancedTargetConfigFieldsP(
          targetWatchRequestRateLimitConfig = Some(
            TargetWatchRequestRateLimitConfigP(
              clientRequestsPerSecond = Some(500L)
            )
          )
        ),
        InternalTargetConfig(
          LoadWatcherTargetConfig.DEFAULT,
          LoadBalancingConfig(
            loadBalancingInterval = 1.minute,
            ChurnConfig.DEFAULT,
            LoadBalancingMetricConfig(100, ImbalanceToleranceHintP.DEFAULT)
          ),
          KeyReplicationConfig.DEFAULT_SINGLE_REPLICA,
          HealthWatcherTargetConfig.DEFAULT,
          KeyOfDeathProtectionConfig.DEFAULT,
          TargetWatchRequestRateLimitConfig(clientRequestsPerSecond = 500L),
          AuthorizerHelper.DEFAULT_AUTHORIZER,
          KeySensitivityConfig.DEFAULT,
          useAlternativeTarget = false,
          ownerTeamName = ""
        )
      ),
      TestCase(
        TargetConfigFieldsP(
          primaryRateMetricConfig = Some(LoadBalancingMetricConfigP(maxLoadHint = Some(1000)))
        ),
        AdvancedTargetConfigFieldsP(),
        InternalTargetConfig(
          LoadWatcherTargetConfig.DEFAULT,
          LoadBalancingConfig(
            loadBalancingInterval = 1.minute,
            ChurnConfig.DEFAULT,
            LoadBalancingMetricConfig(1000, ImbalanceToleranceHintP.DEFAULT)
          ),
          KeyReplicationConfig.DEFAULT_SINGLE_REPLICA,
          HealthWatcherTargetConfig.DEFAULT,
          KeyOfDeathProtectionConfig.DEFAULT,
          TargetWatchRequestRateLimitConfig.DEFAULT,
          AuthorizerHelper.DEFAULT_AUTHORIZER,
          keySensitivityConfig = KeySensitivityConfig.DEFAULT,
          useAlternativeTarget = false,
          ownerTeamName = ""
        )
      ),
      TestCase(
        TargetConfigFieldsP(
          primaryRateMetricConfig = Some(LoadBalancingMetricConfigP(maxLoadHint = Some(1000))),
          keySensitivityConfig = Some(
            KeySensitivityConfigP(Some(SliceKeySensitivityP.SENSITIVE))
          )
        ),
        AdvancedTargetConfigFieldsP(),
        InternalTargetConfig(
          LoadWatcherTargetConfig.DEFAULT,
          LoadBalancingConfig(
            loadBalancingInterval = 1.minute,
            ChurnConfig.DEFAULT,
            LoadBalancingMetricConfig(1000, ImbalanceToleranceHintP.DEFAULT)
          ),
          KeyReplicationConfig.DEFAULT_SINGLE_REPLICA,
          HealthWatcherTargetConfig.DEFAULT,
          KeyOfDeathProtectionConfig.DEFAULT,
          TargetWatchRequestRateLimitConfig.DEFAULT,
          AuthorizerHelper.DEFAULT_AUTHORIZER,
          keySensitivityConfig =
            KeySensitivityConfig(sliceKeySensitivity = SliceKeySensitivity.Sensitive),
          useAlternativeTarget = false,
          ownerTeamName = ""
        )
      ),
      TestCase(
        TargetConfigFieldsP(
          primaryRateMetricConfig = Some(LoadBalancingMetricConfigP(maxLoadHint = Some(1000))),
          keySensitivityConfig = Some(
            KeySensitivityConfigP(Some(SliceKeySensitivityP.NON_SENSITIVE))
          )
        ),
        AdvancedTargetConfigFieldsP(),
        InternalTargetConfig(
          LoadWatcherTargetConfig.DEFAULT,
          LoadBalancingConfig(
            loadBalancingInterval = 1.minute,
            ChurnConfig.DEFAULT,
            LoadBalancingMetricConfig(1000, ImbalanceToleranceHintP.DEFAULT)
          ),
          KeyReplicationConfig.DEFAULT_SINGLE_REPLICA,
          HealthWatcherTargetConfig.DEFAULT,
          KeyOfDeathProtectionConfig.DEFAULT,
          TargetWatchRequestRateLimitConfig.DEFAULT,
          AuthorizerHelper.DEFAULT_AUTHORIZER,
          keySensitivityConfig =
            KeySensitivityConfig(sliceKeySensitivity = SliceKeySensitivity.NonSensitive),
          useAlternativeTarget = false,
          ownerTeamName = ""
        )
      ),
      // use_alternative_target is parsed from the advanced config; unset (above) yields false,
      // and an explicit true is reflected in the parsed InternalTargetConfig.
      TestCase(
        TargetConfigFieldsP(
          primaryRateMetricConfig = Some(LoadBalancingMetricConfigP(maxLoadHint = Some(1000)))
        ),
        AdvancedTargetConfigFieldsP(useAlternativeTarget = Some(true)),
        InternalTargetConfig(
          LoadWatcherTargetConfig.DEFAULT,
          LoadBalancingConfig(
            loadBalancingInterval = 1.minute,
            ChurnConfig.DEFAULT,
            LoadBalancingMetricConfig(1000, ImbalanceToleranceHintP.DEFAULT)
          ),
          KeyReplicationConfig.DEFAULT_SINGLE_REPLICA,
          HealthWatcherTargetConfig.DEFAULT,
          KeyOfDeathProtectionConfig.DEFAULT,
          TargetWatchRequestRateLimitConfig.DEFAULT,
          AuthorizerHelper.DEFAULT_AUTHORIZER,
          KeySensitivityConfig.DEFAULT,
          useAlternativeTarget = true,
          ownerTeamName = ""
        )
      )
    )
    for (testCase <- testCases) {
      val expected: InternalTargetConfig = testCase.expected
      val actual =
        InternalTargetConfig.fromProtos(
          testCase.proto,
          testCase.advancedProto,
          ownerTeamName = ""
        )
      assert(actual == expected, s"for $testCase")
    }
  }

  test("InternalTargetConfig.fromProto negative") {
    // Test plan: verify that parsing invalid `TargetConfigFieldsP` or `AdvancedTargetConfigFieldsP`
    // protos throws the expected exception.

    // In our test cases, we will alter a valid base protos to make them invalid.
    val validProto = TargetConfigFieldsP(
      primaryRateMetricConfig = Some(
        LoadBalancingMetricConfigP(
          maxLoadHint = Some(1000)
        )
      )
    )
    val validAdvancedProto = AdvancedTargetConfigFieldsP(
      loadWatcherConfig = Some(
        LoadWatcherConfigP(
          minDurationSeconds = Some(50)
        )
      )
    )
    // Verify that parsing valid protos does not throw.
    InternalTargetConfig.fromProtos(validProto, validAdvancedProto, ownerTeamName = "")

    case class TestCase(
        proto: TargetConfigFieldsP,
        advancedProto: AdvancedTargetConfigFieldsP,
        expectedErrorMessage: String)
    val testCases = Seq(
      TestCase(
        validProto.clearPrimaryRateMetricConfig,
        validAdvancedProto,
        "requirement failed: max load must be a positive, finite number"
      ),
      TestCase(
        validProto.withPrimaryRateMetricConfig(
          LoadBalancingMetricConfigP(
            maxLoadHint = Some(-1)
          )
        ),
        validAdvancedProto,
        "requirement failed: max load must be a positive, finite number"
      ),
      TestCase(
        validProto.withPrimaryRateMetricConfig(
          LoadBalancingMetricConfigP(
            maxLoadHint = Some(0)
          )
        ),
        validAdvancedProto,
        "requirement failed: max load must be a positive, finite number"
      ),
      TestCase(
        validProto.withPrimaryRateMetricConfig(
          LoadBalancingMetricConfigP(
            maxLoadHint = Some(Double.PositiveInfinity)
          )
        ),
        validAdvancedProto,
        "requirement failed: max load must be a positive, finite number"
      ),
      TestCase(
        validProto.withPrimaryRateMetricConfig(
          LoadBalancingMetricConfigP(
            maxLoadHint = Some(Double.NaN)
          )
        ),
        validAdvancedProto,
        "requirement failed: max load must be a positive, finite number"
      ),
      TestCase(
        validProto,
        validAdvancedProto.withKeyReplicationConfig(
          KeyReplicationConfigP(
            minReplicas = Some(-1),
            maxReplicas = Some(2)
          )
        ),
        "minReplicas -1 less than 1"
      ),
      TestCase(
        validProto,
        validAdvancedProto.withKeyReplicationConfig(KeyReplicationConfigP()),
        "minReplicas is not defined in proto"
      )
    )
    for (testCase <- testCases) {
      assertThrow[IllegalArgumentException](testCase.expectedErrorMessage) {
        InternalTargetConfig.fromProtos(
          testCase.proto,
          testCase.advancedProto,
          ownerTeamName = ""
        )
      }
    }
  }

  test("InternalTargetConfig use_alternative_target defaults false and serializes only when set") {
    // Test plan: verify that use_alternative_target defaults to false when unset in
    // AdvancedTargetConfigFieldsP, and that NamedInternalTargetConfig.toProto emits the field only
    // when it is enabled (so configs left at the default are not churned). Parse coverage for the
    // field lives in "InternalTargetConfig.fromProto" and toString coverage in
    // "InternalTargetConfig.toString".
    val targetConfig = TargetConfigFieldsP(
      primaryRateMetricConfig = Some(LoadBalancingMetricConfigP(maxLoadHint = Some(1000)))
    )
    val name = TargetName("softstore-storelet")

    // The default (unset) is false.
    val disabledConfig =
      InternalTargetConfig.fromProtos(
        targetConfig,
        AdvancedTargetConfigFieldsP(),
        ownerTeamName = ""
      )
    assert(!disabledConfig.useAlternativeTarget)

    val enabledConfig = InternalTargetConfig.fromProtos(
      targetConfig,
      AdvancedTargetConfigFieldsP(useAlternativeTarget = Some(true)),
      ownerTeamName = ""
    )

    // toProto emits the field only when enabled.
    assertResult(Some(true))(
      NamedInternalTargetConfig(
        targetName = name,
        config = enabledConfig,
        overrides = Map.empty
      ).toProto.getAdvancedConfig.useAlternativeTarget
    )
    assertResult(None)(
      NamedInternalTargetConfig(
        targetName = name,
        config = disabledConfig,
        overrides = Map.empty
      ).toProto.getAdvancedConfig.useAlternativeTarget
    )
  }

  test(
    "InternalTargetConfig replication_threshold_override defaults to Default and serializes only " +
    "when explicitly overridden"
  ) {
    // Test plan: verify that replication_threshold_override parses to Default when unset in
    // AdvancedTargetConfigFieldsP, parses to the corresponding case when set to MAX_LOAD_HINT_BASED
    // or MAX_DESIRED_LOAD_BASED, and that NamedInternalTargetConfig.toProto emits the field only
    // for an explicit override (so configs left at the default are not churned).
    val targetConfig = TargetConfigFieldsP(
      primaryRateMetricConfig = Some(LoadBalancingMetricConfigP(maxLoadHint = Some(1000)))
    )
    val name = TargetName("softstore-storelet")

    // The default (unset) parses to Default.
    val disabledConfig =
      InternalTargetConfig.fromProtos(
        targetConfig,
        AdvancedTargetConfigFieldsP(),
        ownerTeamName = ""
      )
    assertResult(ReplicationThresholdOverride.Default)(
      disabledConfig.loadBalancingConfig.replicationThresholdOverride
    )

    // MaxLoadHintBased overrides are parsed explicitly.
    val maxLoadHintConfig = InternalTargetConfig.fromProtos(
      targetConfig,
      AdvancedTargetConfigFieldsP(
        replicationThresholdOverride =
          Some(ReplicationThresholdOverrideP.REPLICATION_THRESHOLD_OVERRIDE_MAX_LOAD_HINT_BASED)
      ),
      ownerTeamName = ""
    )
    assertResult(ReplicationThresholdOverride.MaxLoadHintBased)(
      maxLoadHintConfig.loadBalancingConfig.replicationThresholdOverride
    )

    // MaxDesiredLoadBased overrides are parsed explicitly.
    val maxDesiredLoadConfig = InternalTargetConfig.fromProtos(
      targetConfig,
      AdvancedTargetConfigFieldsP(
        replicationThresholdOverride =
          Some(ReplicationThresholdOverrideP.REPLICATION_THRESHOLD_OVERRIDE_MAX_DESIRED_LOAD_BASED)
      ),
      ownerTeamName = ""
    )
    assertResult(ReplicationThresholdOverride.MaxDesiredLoadBased)(
      maxDesiredLoadConfig.loadBalancingConfig.replicationThresholdOverride
    )

    // toProto emits the field for an explicit override, but leaves it unset for the default.
    val namedMaxLoadHintConfig =
      NamedInternalTargetConfig(name, maxLoadHintConfig, overrides = Map.empty)
    val namedMaxDesiredLoadConfig =
      NamedInternalTargetConfig(name, maxDesiredLoadConfig, overrides = Map.empty)
    val namedDisabledConfig =
      NamedInternalTargetConfig(name, disabledConfig, overrides = Map.empty)
    assertResult(
      Some(ReplicationThresholdOverrideP.REPLICATION_THRESHOLD_OVERRIDE_MAX_LOAD_HINT_BASED)
    )(
      namedMaxLoadHintConfig.toProto.getAdvancedConfig.replicationThresholdOverride
    )
    assertResult(
      Some(ReplicationThresholdOverrideP.REPLICATION_THRESHOLD_OVERRIDE_MAX_DESIRED_LOAD_BASED)
    )(
      namedMaxDesiredLoadConfig.toProto.getAdvancedConfig.replicationThresholdOverride
    )
    assertResult(None)(
      namedDisabledConfig.toProto.getAdvancedConfig.replicationThresholdOverride
    )
  }

  test("NamedInternalTargetConfig.toProto serializes only the default config for empty overrides") {
    // Test plan: Verify that an empty `overrides` map serializes only the default config.
    // Verify this by setting explicit target and advanced field values, comparing the serialized
    // fields with expected protos, and checking that `overrides` is empty.
    val targetName: TargetName = TargetName("test-target")
    val defaultConfig: InternalTargetConfig = ConfigTestUtils
      .createConfig(
        primaryRateMaxLoadHint = 100,
        primaryRateImbalanceToleranceHintOpt = Some(ImbalanceToleranceHintP.DEFAULT),
        primaryRateReservationHintOpt = Some(ReservationHintP.NO_RESERVATION),
        watchMinDurationSecondsOpt = None
      )
      .copy(
        loadWatcherConfig = LoadWatcherTargetConfig(
          minDuration = 60.seconds,
          maxAge = 300.seconds,
          useTopKeys = true,
          useLoadDistribution = false
        )
      )
    val proto: InternalDicerTargetConfigP =
      NamedInternalTargetConfig(targetName, defaultConfig, overrides = Map.empty).toProto
    val expectedTargetConfig: TargetConfigFieldsP = TargetConfigFieldsP(
      primaryRateMetricConfig = Some(
        LoadBalancingMetricConfigP(
          maxLoadHint = Some(100),
          imbalanceToleranceHint = Some(ImbalanceToleranceHintP.DEFAULT),
          uniformLoadReservationHint = Some(ReservationHintP.NO_RESERVATION)
        )
      )
    )
    val expectedAdvancedConfig: AdvancedTargetConfigFieldsP = AdvancedTargetConfigFieldsP(
      loadWatcherConfig = Some(
        LoadWatcherConfigP(
          minDurationSeconds = Some(60),
          maxAgeSeconds = Some(300),
          useTopKeys = Some(true)
        )
      )
    )

    assertResult(Some(targetName.value))(proto.target)
    assertResult(Some(expectedTargetConfig))(proto.targetConfig)
    assertResult(Some(expectedAdvancedConfig))(proto.advancedConfig)
    assert(proto.overrides.isEmpty)
  }

  test("ChurnConfig getPenaltyRatioForExistingAssignment") {
    // Test plan: verify that `ChurnConfig.getPenaltyRatioForExistingAssignment` returns the
    // expected values based on the age of the existing assignment.

    // Helper creating a generation number representing a time at `offset` from `reassignmentTime`.
    val reassignmentTime = Instant.now()
    def gen(offset: FiniteDuration = Duration.Zero): Long = {
      reassignmentTime.plusNanos(offset.toNanos).toEpochMilli
    }

    // Create various Slice assignments that all have reassignment times equal to
    // `reassignmentTime`. Note that the reassignment time, as interpreted by ChurnConfig, is the
    // latest reassignment time for any subslice.
    val sliceAssignments = Seq[SliceAssignment](
      // No SubsliceAnnotation sub-slices, so the Slice assignment generation determines the
      // reassignment time.
      (0 -- 10) @@ gen() -> Seq("resource"),
      // Annotations cover only a portion of the Slice, so the Slice assignment generation
      // determines the reassignment time.
      (0 -- 10) @@ gen() -> Seq("resource") | Map(
        "resource" -> Seq(
          SubsliceAnnotation(2 -- 4, gen(-1.second), stateTransferOpt = None),
          SubsliceAnnotation(5 -- 8, gen(-2.seconds), stateTransferOpt = None)
        )
      ),
      // Gap variation with gap at end.
      (0 -- 10) @@ gen() -> Seq("resource") | Map(
        "resource" -> Seq(
          SubsliceAnnotation(0 -- 4, gen(-1.second), stateTransferOpt = None),
          SubsliceAnnotation(4 -- 8, gen(-2.seconds), stateTransferOpt = None)
        )
      ),
      // Gap variation with gap at beginning.
      (0 -- 10) @@ gen() -> Seq("resource") | Map(
        "resource" -> Seq(
          SubsliceAnnotation(2 -- 6, gen(-1.second), stateTransferOpt = None),
          SubsliceAnnotation(6 -- 10, gen(-2.seconds), stateTransferOpt = None)
        )
      ),
      // Annotations cover the entire Slice, so the latest SubsliceAnnotation determines
      // the reassignment time.
      (0 -- 10) @@ gen(1.second) -> Seq("resource") | Map(
        "resource" -> Seq(
          SubsliceAnnotation(0 -- 10, gen(), stateTransferOpt = None)
        )
      ),
      (0 -- 10) @@ gen(1.second) -> Seq("resource") | Map(
        "resource" -> Seq(
          SubsliceAnnotation(0 -- 5, gen(), stateTransferOpt = None),
          SubsliceAnnotation(5 -- 10, gen(-1.second), stateTransferOpt = None)
        )
      )
    )

    // List tests cases at for various assignment ages and ChurnConfig values.
    case class TestCase(assignmentAge: FiniteDuration, churnConfig: ChurnConfig, expected: Double)
    val customConfig = ChurnConfig(maxPenaltyRatio = 0.4, duration = 8.seconds)
    val testCases = Seq(
      // Verify that ZERO_PENALTY_CHURN_CONFIG config always results in zero penalty.
      TestCase(0.seconds, ConfigTestUtils.ZERO_PENALTY_CHURN_CONFIG, 0.0),
      TestCase(-1.second, ConfigTestUtils.ZERO_PENALTY_CHURN_CONFIG, 0.0),
      TestCase(1.second, ConfigTestUtils.ZERO_PENALTY_CHURN_CONFIG, 0.0),
      TestCase(1.hour, ConfigTestUtils.ZERO_PENALTY_CHURN_CONFIG, 0.0),
      // Verify that with the DEFAULT config, the penalty goes from 0.25 to 0 over 2 minutes.
      TestCase(-1.second, ChurnConfig.DEFAULT, 0.25), // clock skew example
      TestCase(0.seconds, ChurnConfig.DEFAULT, 0.25),
      TestCase(1.minute, ChurnConfig.DEFAULT, 0.125), // halfway
      TestCase(2.minutes, ChurnConfig.DEFAULT, 0),
      TestCase(2.hours, ChurnConfig.DEFAULT, 0),
      // Verify behavior of custom config, which has a max penalty of 0.4 dropping to 0 after
      // 8 seconds.
      TestCase(-1.second, customConfig, 0.4), // clock skew example
      TestCase(0.seconds, customConfig, 0.4),
      TestCase(4.seconds, customConfig, 0.2), // halfway
      TestCase(8.seconds, customConfig, 0),
      TestCase(2.hours, customConfig, 0)
    )
    for (testCase <- testCases) {
      // Set "now" to the `reassignmentTime` plus the desired assignment age.
      val now: Instant = reassignmentTime.plusNanos(testCase.assignmentAge.toNanos)
      val churnConfig: ChurnConfig = testCase.churnConfig
      for (sliceAssignment: SliceAssignment <- sliceAssignments) {
        val penaltyRatio: Double =
          churnConfig.getPenaltyRatioForExistingAssignment(
            now,
            sliceAssignment,
            createTestSquid("resource")
          )
        assert(penaltyRatio == testCase.expected, s", for $testCase and $sliceAssignment at $now")
      }
    }
  }

  test("ChurnConfig getPenaltyRatioForExistingAssignment multiple resources") {
    // Test plan: verify that `ChurnConfig.getPenaltyRatioForExistingAssignment` returns the
    // expected values based on the age of the existing assignment for various different reosurces.

    // Helper creating a generation number representing a time at `offset` from `now`.
    val now = Instant.now()
    def gen(offset: FiniteDuration = Duration.Zero): Long = {
      now.plusNanos(offset.toNanos).toEpochMilli
    }

    val sliceAssignment: SliceAssignment =
      (0 -- 10) @@ gen() -> Seq("resource0", "resource1", "resource2") | Map(
        // resource0's maximum continuous assigned time is `now` (note the subslice annotation
        // doesn't cover the full range for slice assignment).
        "resource0" -> Seq(SubsliceAnnotation(2 -- 6, gen(-1.second), stateTransferOpt = None)),
        // resource1's maximum continuous assigned time is 1 minute ago.
        "resource1" -> Seq(
          SubsliceAnnotation(0 -- 2, gen(-2.minute), stateTransferOpt = None),
          SubsliceAnnotation(2 -- 6, gen(-1.minute), stateTransferOpt = None),
          SubsliceAnnotation(6 -- 10, gen(-5.minute), stateTransferOpt = None)
        ),
        // resource2's maximum continuous assigned time is 2 minute ago.
        "resource2" -> Seq(
          SubsliceAnnotation(0 -- 2, gen(-2.minute), stateTransferOpt = None),
          SubsliceAnnotation(2 -- 10, gen(-1.hour), stateTransferOpt = None)
        )
      )

    // Test case: The `resource` on `sliceAssignment` should have `expectedChurnPenaltyRatio` as of
    // `assignmentAge`, based on `churnConfig`.
    case class TestCase(
        assignmentAge: FiniteDuration,
        churnConfig: ChurnConfig,
        resource: Squid,
        expectedChurnPenaltyRatio: Double)

    val testCases: Seq[TestCase] = Seq(
      // Verify that ZERO_PENALTY_CHURN_CONFIG config always results in zero penalty.
      TestCase(0.seconds, ConfigTestUtils.ZERO_PENALTY_CHURN_CONFIG, "resource0", 0.0),
      TestCase(1.minute, ConfigTestUtils.ZERO_PENALTY_CHURN_CONFIG, "resource1", 0.0),
      TestCase(2.minute, ConfigTestUtils.ZERO_PENALTY_CHURN_CONFIG, "resource2", 0.0),
      // Churn penalties decay for various resources as time going by.
      TestCase(0.seconds, ChurnConfig.DEFAULT, "resource0", 0.25),
      TestCase(0.seconds, ChurnConfig.DEFAULT, "resource1", 0.125),
      TestCase(0.seconds, ChurnConfig.DEFAULT, "resource2", 0.0),
      TestCase(1.minute, ChurnConfig.DEFAULT, "resource0", 0.125),
      TestCase(1.minute, ChurnConfig.DEFAULT, "resource1", 0.0),
      TestCase(1.minute, ChurnConfig.DEFAULT, "resource2", 0.0)
    )

    for (testCase: TestCase <- testCases) {
      assert(
        testCase.churnConfig.getPenaltyRatioForExistingAssignment(
          now.plusNanos(testCase.assignmentAge.toNanos),
          sliceAssignment,
          testCase.resource
        ) == testCase.expectedChurnPenaltyRatio
      )
    }
  }

  test("InternalTargetConfig.toString") {
    // Test plan: Verify that InternalTargetConfig.toString prints non-default configurations and
    // omits default ones. Verify this by checking the toString() results of 2 configs: the first
    // has non-default values for all fields (so useAlternativeTarget=true is surfaced),
    // and the second has the default KeyReplicationConfig and default useAlternativeTarget (both
    // omitted) with non-default values for other fields.

    val nonDefaultLoadBalancingConfig = LoadBalancingConfig(
      LoadBalancingConfig.DEFAULT_LOAD_BALANCING_INTERVAL + 1.minute,
      ChurnConfig.DEFAULT,
      LoadBalancingMetricConfig(maxLoadHint = 1.0)
    )
    val nonDefaultLoadWatcherConfig =
      LoadWatcherTargetConfig(
        minDuration = 2.minutes,
        maxAge = 20.minutes,
        useTopKeys = false,
        useLoadDistribution = true
      )
    val nonDefaultKeyReplicationConfig = KeyReplicationConfig(minReplicas = 5, maxReplicas = 10)
    val nonDefaultHealthWatcherConfig =
      HealthWatcherTargetConfig(
        observeSliceletReadinessOpt = Some(true),
        permitRunningToNotReady = true
      )
    val nonDefaultKeyOfDeathProtectionConfig =
      KeyOfDeathProtectionConfig(homomorphicGenerationEnabled = true)

    val nonDefaultTargetWatchRequestRateLimitConfig =
      TargetWatchRequestRateLimitConfig(clientRequestsPerSecond = 1000L)

    val internalTargetConfigWithAllNonDefault = InternalTargetConfig(
      nonDefaultLoadWatcherConfig,
      nonDefaultLoadBalancingConfig,
      nonDefaultKeyReplicationConfig,
      nonDefaultHealthWatcherConfig,
      nonDefaultKeyOfDeathProtectionConfig,
      nonDefaultTargetWatchRequestRateLimitConfig,
      AuthorizerHelper.DEFAULT_AUTHORIZER,
      keySensitivityConfig =
        KeySensitivityConfig(sliceKeySensitivity = SliceKeySensitivity.NonSensitive),
      useAlternativeTarget = true,
      ownerTeamName = "platform-team"
    )
    val expectedStringWithAllNonDefault = "InternalTargetConfig(, " +
      "LoadWatcherTargetConfig(minDuration=2 minutes, maxAge=20 minutes, useTopKeys=false, " +
      "useLoadDistribution=true), " +
      "LoadBalancingConfig(primaryRate=LoadBalancingMetricConfig(maxLoadHint=1.0), " +
      "LoadBalancingInterval=2 minutes), " +
      "KeyReplicationConfig(minReplicas=5, maxReplicas=10), " +
      "HealthWatcherConfig(observeSliceletReadiness=true, permitRunningToNotReady=true), " +
      "KeyOfDeathProtectionConfig(homomorphicGenerationEnabled=true), " +
      "TargetWatchRequestRateLimitConfig(clientRequestsPerSecond=1000, burstCapacity=10000), " +
      "KeySensitivityConfig(sliceKeySensitivity=NonSensitive), " +
      "useAlternativeTarget=true, ownerTeamName=platform-team)"
    assert(
      internalTargetConfigWithAllNonDefault.toString ==
      expectedStringWithAllNonDefault
    )

    val internalTargetConfigWithDefaultKeyReplication = InternalTargetConfig(
      nonDefaultLoadWatcherConfig,
      nonDefaultLoadBalancingConfig,
      KeyReplicationConfig.DEFAULT_SINGLE_REPLICA,
      nonDefaultHealthWatcherConfig,
      nonDefaultKeyOfDeathProtectionConfig,
      nonDefaultTargetWatchRequestRateLimitConfig,
      AuthorizerHelper.DEFAULT_AUTHORIZER,
      KeySensitivityConfig.DEFAULT,
      useAlternativeTarget = false,
      ownerTeamName = ""
    )
    val expectedStringWithDefaultKeyReplication = "InternalTargetConfig(, " +
      "LoadWatcherTargetConfig(minDuration=2 minutes, maxAge=20 minutes, useTopKeys=false, " +
      "useLoadDistribution=true), " +
      "LoadBalancingConfig(primaryRate=LoadBalancingMetricConfig(maxLoadHint=1.0), " +
      "LoadBalancingInterval=2 minutes), " +
      "HealthWatcherConfig(observeSliceletReadiness=true, permitRunningToNotReady=true), " +
      "KeyOfDeathProtectionConfig(homomorphicGenerationEnabled=true), " +
      "TargetWatchRequestRateLimitConfig(clientRequestsPerSecond=1000, burstCapacity=10000))"

    assert(
      internalTargetConfigWithDefaultKeyReplication.toString ==
      expectedStringWithDefaultKeyReplication
    )
  }

  test("KeyReplicationConfig verification and round-trip") {
    // Test plan: Verify that KeyReplicationConfig and KeyReplicationConfig.fromProto rejects
    // invalid parameters and protos, and that KeyReplicationConfig can be converted to proto and
    // back.

    assertThrow[IllegalArgumentException]("minReplicas -1 less than 1") {
      KeyReplicationConfig(minReplicas = -1, maxReplicas = 5)
    }
    assertThrow[IllegalArgumentException]("minReplicas 0 less than 1") {
      KeyReplicationConfig(minReplicas = 0, maxReplicas = 5)
    }
    assertThrow[IllegalArgumentException]("minReplicas 2 greater than maxReplicas 1") {
      KeyReplicationConfig(minReplicas = 2, maxReplicas = 1)
    }

    // Valid constructor parameters.
    KeyReplicationConfig(minReplicas = 1, maxReplicas = 5)
    KeyReplicationConfig(minReplicas = 4, maxReplicas = 5)
    KeyReplicationConfig(minReplicas = 1, maxReplicas = Int.MaxValue)

    val validProto: KeyReplicationConfigP =
      KeyReplicationConfig(minReplicas = 3, maxReplicas = 5).toProto
    assert(
      KeyReplicationConfig.fromProto(validProto) ==
      KeyReplicationConfig(minReplicas = 3, maxReplicas = 5)
    )

    assertThrow[IllegalArgumentException]("minReplicas is not defined in proto.") {
      KeyReplicationConfig.fromProto(validProto.clearMinReplicas)
    }
    assertThrow[IllegalArgumentException]("maxReplicas is not defined in proto.") {
      KeyReplicationConfig.fromProto(validProto.clearMaxReplicas)
    }
  }

  test("HealthWatcherTargetConfig verification and round-trip") {
    // Test plan: Verify that HealthWatcherTargetConfig enforces the invariant that
    // permitRunningToNotReady requires observeSliceletReadiness, can be converted to proto and
    // back, and that default values are handled correctly.

    // Test that an invalid config (permitRunningToNotReady=true with
    // observeSliceletReadiness=false) is rejected.
    assertThrow[IllegalArgumentException](
      "permitRunningToNotReady can only be true if observeSliceletReadiness is also true"
    ) {
      HealthWatcherTargetConfig(
        observeSliceletReadinessOpt = Some(false),
        permitRunningToNotReady = true
      )
    }

    // Test round-trip with non-default value (true).
    val config1 = HealthWatcherTargetConfig(
      observeSliceletReadinessOpt = Some(true),
      permitRunningToNotReady = true
    )
    val proto1: HealthWatcherConfigP = config1.toProto
    val roundTrippedConfig1 = HealthWatcherTargetConfig.fromProto(proto1)
    assertResult(config1)(roundTrippedConfig1)

    // Test round-trip with default value (false).
    val config2 = HealthWatcherTargetConfig.DEFAULT
    val proto2: HealthWatcherConfigP = config2.toProto
    val roundTrippedConfig2 = HealthWatcherTargetConfig.fromProto(proto2)
    assertResult(config2)(roundTrippedConfig2)

    // Test fromProto with empty proto (should return default).
    val emptyProto = HealthWatcherConfigP()
    assertResult(config2)(HealthWatcherTargetConfig.fromProto(emptyProto))

    // An explicit false must survive serialization even though it equals the implicit default.
    val explicitFalseProto = HealthWatcherConfigP(observeSliceletReadiness = Some(false))
    val explicitFalseConfig = HealthWatcherTargetConfig.fromProto(explicitFalseProto)
    assertResult(explicitFalseProto)(explicitFalseConfig.toProto)

    // Unset, explicit false, and explicit true retain their presence and effective behavior.
    for ((readinessOpt, expectedReadiness) <- Seq(
        (None, false),
        (Some(false), false),
        (Some(true), true)
      )) {
      val proto = HealthWatcherConfigP(observeSliceletReadiness = readinessOpt)
      val config = HealthWatcherTargetConfig.fromProto(proto)
      assertResult(expectedReadiness)(config.observeSliceletReadiness)
      assertResult(proto)(config.toProto)
    }
    assertThrow[IllegalArgumentException](
      "permitRunningToNotReady can only be true if observeSliceletReadiness is also true"
    ) {
      HealthWatcherTargetConfig(observeSliceletReadinessOpt = None, permitRunningToNotReady = true)
    }
  }

  test("KeySensitivityConfig verification and round-trip") {
    // Test plan: Verify that KeySensitivityConfig.fromProto maps each proto classification to
    // the corresponding SliceKeySensitivity (and an unset field to Unspecified), that only
    // NON_SENSITIVE decodes as non-sensitive, and that KeySensitivityConfig round-trips
    // through proto.

    // Only NON_SENSITIVE is treated as a non-sensitive attestation.
    assertResult(
      KeySensitivityConfig(sliceKeySensitivity = SliceKeySensitivity.NonSensitive)
    )(
      KeySensitivityConfig.fromProto(
        KeySensitivityConfigP(Some(SliceKeySensitivityP.NON_SENSITIVE))
      )
    )

    // An explicit SENSITIVE decodes as a sensitive attestation.
    assertResult(
      KeySensitivityConfig(sliceKeySensitivity = SliceKeySensitivity.Sensitive)
    )(
      KeySensitivityConfig.fromProto(
        KeySensitivityConfigP(Some(SliceKeySensitivityP.SENSITIVE))
      )
    )

    // UNSPECIFIED and an empty proto both decode to the default (no attestation).
    assertResult(KeySensitivityConfig.DEFAULT)(
      KeySensitivityConfig.fromProto(
        KeySensitivityConfigP(Some(SliceKeySensitivityP.UNSPECIFIED))
      )
    )
    assertResult(KeySensitivityConfig.DEFAULT)(
      KeySensitivityConfig.fromProto(KeySensitivityConfigP())
    )

    // The default config serializes as UNSPECIFIED, and the non-default config as NON_SENSITIVE.
    val nonSensitive =
      KeySensitivityConfig(sliceKeySensitivity = SliceKeySensitivity.NonSensitive)
    assertResult(Some(SliceKeySensitivityP.UNSPECIFIED))(
      KeySensitivityConfig.DEFAULT.toProto.sliceKeySensitivity
    )
    assertResult(Some(SliceKeySensitivityP.NON_SENSITIVE))(
      nonSensitive.toProto.sliceKeySensitivity
    )

    // Round-trip the default, the explicit sensitive, and the non-sensitive configs through proto.
    assertResult(KeySensitivityConfig.DEFAULT)(
      KeySensitivityConfig.fromProto(KeySensitivityConfig.DEFAULT.toProto)
    )
    val sensitive =
      KeySensitivityConfig(sliceKeySensitivity = SliceKeySensitivity.Sensitive)
    assertResult(sensitive)(KeySensitivityConfig.fromProto(sensitive.toProto))
    assertResult(nonSensitive)(KeySensitivityConfig.fromProto(nonSensitive.toProto))
  }

  test("InternalTargetConfig backward-compatability with proto") {
    // Test plan: Verify that InternalTargetConfig can still parse the deprecated
    // KeyReplicationConfigP field in advance config, and when the KeyReplicationConfigP field in
    // the external TargetConfigP is defined, the deprecated KeyReplicationConfigP in advanced
    // config is ignored.
    //
    // TODO(<internal bug>): Remove this test when the deprecated KeyReplicationConfigP in advanced
    //                  config is cleaned up everywhere.

    val validTargetConfigFieldsP = TargetConfigFieldsP(
      primaryRateMetricConfig = Some(
        LoadBalancingMetricConfigP(
          maxLoadHint = Some(1000)
        )
      )
    )
    val validAdvancedTargetConfigFieldsP = AdvancedTargetConfigFieldsP()

    // Deprecated proto can still be parsed.
    assert(
      InternalTargetConfig
        .fromProtos(
          validTargetConfigFieldsP,
          validAdvancedTargetConfigFieldsP.withKeyReplicationConfig(
            KeyReplicationConfigP().withMinReplicas(3).withMaxReplicas(5)
          ),
          ownerTeamName = ""
        )
        .keyReplicationConfig == KeyReplicationConfig(minReplicas = 3, maxReplicas = 5)
    )

    // Deprecated proto validation.
    assertThrow[IllegalArgumentException]("minReplicas is not defined") {
      InternalTargetConfig
        .fromProtos(
          validTargetConfigFieldsP,
          validAdvancedTargetConfigFieldsP.withKeyReplicationConfig(
            KeyReplicationConfigP().withMaxReplicas(3)
          ),
          ownerTeamName = ""
        )
    }
    assertThrow[IllegalArgumentException]("maxReplicas is not defined") {
      InternalTargetConfig
        .fromProtos(
          validTargetConfigFieldsP,
          validAdvancedTargetConfigFieldsP.withKeyReplicationConfig(
            KeyReplicationConfigP().withMinReplicas(3)
          ),
          ownerTeamName = ""
        )
    }

    // Deprecated KeyReplicationConfigP is ignored when the external KeyReplicationConfigP is
    // defined.
    assert(
      InternalTargetConfig
        .fromProtos(
          validTargetConfigFieldsP.withKeyReplicationConfig(
            KeyReplicationConfigP().withMinReplicas(10).withMaxReplicas(100)
          ),
          validAdvancedTargetConfigFieldsP.withKeyReplicationConfig(
            KeyReplicationConfigP().withMinReplicas(3).withMaxReplicas(5)
          ),
          ownerTeamName = ""
        )
        .keyReplicationConfig == KeyReplicationConfig(minReplicas = 10, maxReplicas = 100)
    )
  }

  test("InternalTargetConfig forward-compatability") {
    // Test plan: Verify that InternalTargetConfig can still generate dynamic config that can be
    // read by the old scala binary. This is basically to verify that the deprecated
    // KeyReplicationConfig field in advanced config can still be output in the proto and jsonnet,
    // so that during the migration of KeyReplicationConfig from advanced config to external config,
    // the KeyReplicationConfig can be recognized by old assigner binary that tries to read
    // KeyReplicationConfig only from advanced config but not external config.

    val keyReplicationConfig = KeyReplicationConfig(minReplicas = 4, maxReplicas = 5)
    val namedInternalTargetConfig = NamedInternalTargetConfig(
      TargetName("softstore-storelet"),
      InternalTargetConfig(
        LoadWatcherTargetConfig.DEFAULT,
        LoadBalancingConfig(
          loadBalancingInterval = 1.minute,
          ChurnConfig.DEFAULT,
          LoadBalancingMetricConfig(1000, ImbalanceToleranceHintP.DEFAULT)
        ),
        keyReplicationConfig,
        HealthWatcherTargetConfig.DEFAULT,
        KeyOfDeathProtectionConfig.DEFAULT,
        TargetWatchRequestRateLimitConfig.DEFAULT,
        AuthorizerHelper.DEFAULT_AUTHORIZER,
        KeySensitivityConfig.DEFAULT,
        useAlternativeTarget = false,
        ownerTeamName = ""
      ),
      overrides = Map.empty
    )
    // It's hard to access a real stale version of InternalTargetConfig in test and verify this in
    // scala class level, so we just verify the KeyReplicationConfig still exists in the advanced
    // config proto.
    assert(namedInternalTargetConfig.toProto.advancedConfig.get.keyReplicationConfig.isDefined)
  }

  test("TargetWatchRequestRateLimitConfig rejects negative clientRequestsPerSecond") {
    // Test plan: Verify that clientRequestsPerSecond must be >= 0.
    assertThrow[IllegalArgumentException]("clientRequestsPerSecond must be >= 0") {
      TargetWatchRequestRateLimitConfig(clientRequestsPerSecond = -1L)
    }
    // Verify that 0 is valid (used to disable traffic for a target).
    TargetWatchRequestRateLimitConfig(clientRequestsPerSecond = 0L)
  }

  test("TargetWatchRequestRateLimitConfig caps burstCapacity at Long.MaxValue on overflow") {
    // Test plan: Verify that overflow in burstCapacity calculation is capped at Long.MaxValue.

    // Long.MaxValue * 10 (BURST_CAPACITY_IN_SECONDS) will overflow, but should be capped.
    val config = TargetWatchRequestRateLimitConfig(clientRequestsPerSecond = Long.MaxValue)
    assert(config.burstCapacity == Long.MaxValue)
  }

  test("TargetWatchRequestRateLimitConfig.fromProto with empty proto uses DEFAULT values") {
    // Test plan: Verify that fromProto uses DEFAULT values when the proto is empty.
    val emptyProto = TargetWatchRequestRateLimitConfigP()
    val config = TargetWatchRequestRateLimitConfig.fromProto(emptyProto)
    assert(config == TargetWatchRequestRateLimitConfig.DEFAULT)
  }

  test("TargetWatchRequestRateLimitConfig toProto and fromProto round-trip") {
    // Test plan: Verify that clientRequestsPerSecond survives round-trip through proto.
    val config = TargetWatchRequestRateLimitConfig(clientRequestsPerSecond = 100L)
    val proto = config.toProto
    val roundTripped = TargetWatchRequestRateLimitConfig.fromProto(proto)
    assert(roundTripped == config)
  }

  test("TargetWatchRequestRateLimitConfig.fromProto rejects negative clientRequestsPerSecond") {
    // Test plan: Verify that fromProto rejects negative clientRequestsPerSecond values.
    val protoRateNegative =
      TargetWatchRequestRateLimitConfigP.of(clientRequestsPerSecond = Some(-1L))
    assertThrow[IllegalArgumentException]("clientRequestsPerSecond must be >= 0") {
      TargetWatchRequestRateLimitConfig.fromProto(protoRateNegative)
    }
  }

}
