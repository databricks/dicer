package com.databricks.dicer.common

import com.databricks.caching.util.TestUtils.loadTestData
import com.databricks.dicer.common.test.ShouldServeRequestTargetTestDataP
import com.databricks.dicer.common.test.ShouldServeRequestTargetTestDataP.TestCaseP
import com.databricks.testing.DatabricksTest

/** Tests for [[TargetHelper.shouldServeRequestTarget]] over shared test data. */
class TargetHelperSuite extends DatabricksTest {

  /** Shared `shouldServeRequestTarget` test cases. */
  private val TEST_DATA: ShouldServeRequestTargetTestDataP =
    loadTestData[ShouldServeRequestTargetTestDataP](
      "dicer/common/test/data/should_serve_request_target_test_data.textproto"
    )

  test("shouldServeRequestTarget") {
    // Test plan: Verify that shouldServeRequestTarget returns the expected result for all
    // test cases defined in TEST_DATA.

    // Cases that should not be served.
    for (testCase: TestCaseP <- TEST_DATA.shouldNotServeTestCases) {
      val localTarget = TargetHelper.fromProto(testCase.getLocalTarget)
      val requestTarget = TargetHelper.fromProto(testCase.getRequestTarget)
      val description: String = testCase.description.getOrElse(
        throw new IllegalArgumentException("Require a description for test case")
      )

      val shouldServe: Boolean = TargetHelper.shouldServeRequestTarget(localTarget, requestTarget)
      assert(
        !shouldServe,
        s"Test case '$description': Expected shouldServeRequestTarget(" +
        s"$localTarget, $requestTarget) to be false, but got true"
      )
    }

    // Cases that should be served.
    for (testCase: TestCaseP <- TEST_DATA.shouldServeTestCases) {
      val localTarget = TargetHelper.fromProto(testCase.getLocalTarget)
      val requestTarget = TargetHelper.fromProto(testCase.getRequestTarget)
      val description: String = testCase.description.getOrElse(
        throw new IllegalArgumentException("Require a description for test case")
      )

      val shouldServe: Boolean = TargetHelper.shouldServeRequestTarget(localTarget, requestTarget)
      assert(
        shouldServe,
        s"Test case '$description': Expected shouldServeRequestTarget(" +
        s"$localTarget, $requestTarget) to be true, but got false"
      )
    }
  }
}
