package com.databricks.dicer.external

import com.databricks.dicer.client.featurerollouts.DicerClientFeatureRolloutFlag
import com.databricks.dicer.client.testing.{ScalaSliceletHarness, SliceletHarness}

/** Runs the shared range-sharding tests with in-process Scala Slicelets. */
private class ScalaRangeShardingIntegrationSuite extends RangeShardingIntegrationSuiteBase {

  override protected def createSlicelet(target: Target, selfPort: Int): SliceletHarness = {
    val flag = new DicerClientFeatureRolloutFlag {
      override def isEnabled(flagName: String, target: Target): Boolean =
        flagName == DicerClientFeatureRolloutFlag.SLICELET_LOAD_DISTRIBUTION_REPORT_FLAG_NAME
    }
    val slicelet: Slicelet = testEnv.createSlicelet(
      target,
      initialAssignerIndex = 0,
      watchFromDataPlane = false,
      featureRolloutFlagOpt = Some(flag)
    )
    new ScalaSliceletHarness(slicelet, fakeReadinessProviderOpt = None)
  }

}
