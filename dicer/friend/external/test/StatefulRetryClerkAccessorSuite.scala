package com.databricks.dicer.friend.external

import scala.concurrent.duration.Duration

import com.databricks.caching.util.{AssertionWaiter, TestUtils}
import com.databricks.dicer.common.Assignment
import com.databricks.dicer.common.testing.InternalDicerTestEnvironment
import com.databricks.dicer.common.testing.SliceTestUtils.{
  LowInclusiveStringFluent,
  SliceAssignmentSliceFluent,
  createProposal,
  toProposedAssignmentEntry,
  toResourceAddress,
  toSliceKey,
  toSquid,
  `∞`
}
import com.databricks.dicer.external.{Clerk, ResourceAddress, SliceKey, Slicelet, Target}
import com.databricks.dicer.friend.external.StatefulRetryClerkAccessor.RetryToken
import com.databricks.testing.DatabricksTest

/** Tests for [[StatefulRetryClerkAccessor.getNextStubForKey]] retry-chain behavior. */
class StatefulRetryClerkAccessorSuite extends DatabricksTest with TestUtils.TestName {

  /** The test environment used in this suite. */
  private val testEnv: InternalDicerTestEnvironment = InternalDicerTestEnvironment.create()

  /** Stops the test environment after all tests. */
  override def afterAll(): Unit = testEnv.stop()

  test("getNextStubForKey returns an unassigned resource after exhausting the assigned resources") {
    // Test plan: Verify that once getNextStubForKey has returned every resource assigned to a key,
    // the next call for the same key returns a resource that is not assigned to the key. Assign the
    // key's slice to Pod1 and Pod2 and the rest of the key space to Pod3. Call getNextStubForKey
    // three times for the key, starting without a token. Check that the first two calls return
    // Pod1 and Pod2 in either order, and that the third call returns Pod3.
    val target = Target(getSafeName)
    val slicelet: Slicelet =
      testEnv.createSlicelet(target).start(selfPort = 1234, listenerOpt = None)
    val clerk: Clerk[ResourceAddress] = testEnv.createClerk(slicelet)
    val assignment: Assignment = TestUtils.awaitResult(
      testEnv.setAndFreezeAssignment(
        target,
        createProposal(("" -- "Fili") -> Seq("Pod1", "Pod2"), ("Fili" -- ∞) -> Seq("Pod3"))
      ),
      Duration.Inf
    )
    AssertionWaiter("Wait for the assignment to reach the Clerk").await {
      val latestAssignmentOpt: Option[Assignment] = clerk.impl.forTest.getLatestAssignmentOpt
      assert(latestAssignmentOpt.exists((_: Assignment).generation == assignment.generation))
    }

    // "Balin" is in ["", "Fili"), so the key is assigned to Pod1 and Pod2.
    val key: SliceKey = toSliceKey("Balin")
    val (firstStub, firstRetryToken): (ResourceAddress, RetryToken) = StatefulRetryClerkAccessor
      .getNextStubForKey(clerk, key, retryTokenOpt = None)
      .getOrElse(throw new AssertionError("Expected a stub for the first call"))
    val (secondStub, secondRetryToken): (ResourceAddress, RetryToken) = StatefulRetryClerkAccessor
      .getNextStubForKey(clerk, key, Some(firstRetryToken))
      .getOrElse(throw new AssertionError("Expected a stub for the second call"))
    // The assigned resources are picked at random, so they may come back in either order.
    assert(Set(firstStub, secondStub) == Set(toResourceAddress("Pod1"), toResourceAddress("Pod2")))

    val (thirdStub, _): (ResourceAddress, RetryToken) = StatefulRetryClerkAccessor
      .getNextStubForKey(clerk, key, Some(secondRetryToken))
      .getOrElse(throw new AssertionError("Expected a stub for the third call"))
    assert(thirdStub == toResourceAddress("Pod3"))
  }
}
