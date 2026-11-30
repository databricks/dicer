package com.databricks.dicer.assigner.algorithm

import java.time.Instant

import scala.concurrent.duration._
import scala.collection.immutable.SortedMap

import com.databricks.caching.util.FakeTypedClock
import com.databricks.caching.util.TestUtils.assertThrow
import com.databricks.dicer.assigner.config.{ChurnConfig}
import com.databricks.dicer.assigner.config.testing.{ConfigTestUtils}
import com.databricks.dicer.common.SliceKeyHelper.RichSliceKey
import com.databricks.dicer.common.testing.SliceTestUtils.{
  LowInclusiveLongFluent,
  LowInclusiveSliceKeyFluent,
  LowInclusiveStringFluent,
  SliceAssignmentFluet,
  SliceAssignmentSliceFluent,
  createAssignment,
  createResources,
  toSliceKey,
  toSquid,
  toSquidWithValue,
  `∞`
}
import com.databricks.dicer.common.{Assignment, Generation, SliceWithResources, SubsliceAnnotation}
import com.databricks.dicer.common.testing.{SliceTestUtils}
import com.databricks.dicer.external.{Slice, SliceKey}
import com.databricks.dicer.friend.{SliceMap, Squid}
import com.databricks.caching.util.UnixTimeVersion
import com.databricks.testing.DatabricksTest

class MutableAssignmentSuite extends DatabricksTest {

  /**
   * Returns the [[MutableAssignment.ResourceState]] instance inside `mutableAssignment` for
   * `resource`.
   */
  @throws[NoSuchElementException]("If the desired ResourceState doesn't exist.")
  private def getResourceState(
      mutableAssignment: MutableAssignment,
      resource: Squid): mutableAssignment.ResourceState = {
    mutableAssignment
      .resourceStatesIteratorFromColdest()
      .find((_: mutableAssignment.ResourceState).resource == resource)
      .get
  }

  test("A MutableAssignment can be correctly created from an immutable Assignment") {
    // Test plan: Verify that a MutableAssignment can be correctly created from an existing
    // immutable Assignment and LoadMap, and can be correctly converted to immutable
    // SliceWithResources. Verify this by creating a MutableAssignment from an existing Assignment
    // and LoadMap, inspecting and verifying its MutableSliceAssignments have correct Slices and
    // load, then converting the MutableAssignment into a SliceMap of immutable SliceWithResources
    // and verifying the SliceWithResources are as expected.

    val clock = new FakeTypedClock
    val generation: Generation = SliceTestUtils.createLooseGeneration(clock.instant().toEpochMilli)
    val predecessor: Assignment = createAssignment(
      generation,
      assignerServiceInfoOpt = None,
      ("" -- 10) @@ generation -> Seq("resource0"),
      (10 -- 20) @@ generation -> Seq("resource1"),
      (20 -- ∞) @@ generation -> Seq("resource0", "resource1", "resource2")
    )
    // The LoadMap has different load distribution than the predecessor assignment above.
    val loadMap: LoadMap = LoadMap
      .newBuilder()
      .putLoad(
        LoadMap.Entry("" -- 10, 10),
        LoadMap.Entry(10 -- 20, 20),
        LoadMap.Entry(20 -- ∞, 30)
      )
      .build()
    val resources: Resources =
      createResources("resource0", "resource1", "resource2")
    val mutableAssignment = new MutableAssignment(
      clock.instant(),
      predecessor.sliceMap,
      resources,
      loadMap,
      sizeMapOpt = None,
      ConfigTestUtils.ZERO_PENALTY_CHURN_CONFIG
    )
    mutableAssignment.forTest.checkInvariants()

    // The MutableAssignment should contain the same number of MutableSliceAssignments as the
    // predecessor Assignment's SliceAssignment.
    val mutableSliceAssignments: Vector[mutableAssignment.MutableSliceAssignment] =
      mutableAssignment.sliceAssignmentsIterator.toVector
    assert(mutableSliceAssignments.size == 3)

    // Each MutableSliceAssignment should have correct Slice, number of replicas, and load. The load
    // should be in accordance with the LoadMap, rather than the load in the predecessor Assignment.

    val mutableSliceAssignment0: mutableAssignment.MutableSliceAssignment =
      mutableSliceAssignments(0)
    assert(mutableSliceAssignment0.slice == "" -- 10)
    assert(mutableSliceAssignment0.currentNumReplicas == 1)
    assert(mutableSliceAssignment0.currentNumUnallocatedReplicas == 0)
    assert(mutableSliceAssignment0.rawLoad == 10)
    assert(mutableSliceAssignment0.rawLoadPerReplica == 10)
    assert(mutableSliceAssignment0.effectiveLoadOnReplica("resource0") == 10)

    val mutableSliceAssignment1: mutableAssignment.MutableSliceAssignment =
      mutableSliceAssignments(1)
    assert(mutableSliceAssignment1.slice == 10 -- 20)
    assert(mutableSliceAssignment1.currentNumReplicas == 1)
    assert(mutableSliceAssignment1.currentNumUnallocatedReplicas == 0)
    assert(mutableSliceAssignment1.rawLoad == 20)
    assert(mutableSliceAssignment1.rawLoadPerReplica == 20)
    assert(mutableSliceAssignment1.effectiveLoadOnReplica("resource1") == 20)

    val mutableSliceAssignment2: mutableAssignment.MutableSliceAssignment =
      mutableSliceAssignments(2)
    assert(mutableSliceAssignment2.slice == 20 -- ∞)
    assert(mutableSliceAssignment2.currentNumReplicas == 3)
    assert(mutableSliceAssignment2.currentNumUnallocatedReplicas == 0)
    assert(mutableSliceAssignment2.rawLoad == 30)
    assert(mutableSliceAssignment2.rawLoadPerReplica == 10)
    assert(mutableSliceAssignment2.effectiveLoadOnReplica("resource0") == 10)
    assert(mutableSliceAssignment2.effectiveLoadOnReplica("resource1") == 10)
    assert(mutableSliceAssignment2.effectiveLoadOnReplica("resource2") == 10)

    // Without any mutation to the MutableAssignment, convert it to immutable SliceWithResources.
    // They should contain the same Slices and assigned resources as the predecessor Assignment.
    assert(
      mutableAssignment.toSliceAssignments == new SliceMap(
        Vector(
          SliceWithResources("" -- 10, Set("resource0")),
          SliceWithResources(10 -- 20, Set("resource1")),
          SliceWithResources(20 -- ∞, Set("resource0", "resource1", "resource2"))
        ),
        (_: SliceWithResources).slice
      )
    )
  }

  test(
    "MutableSliceAssignment.{de}allocateResource works correctly, and doesn't change slice load " +
    "and number of replicas"
  ) {
    // Test plan: Verify that MutableSliceAssignment.allocateResource correctly allocates a resource
    // to a Slice, and MutableSliceAssignment.deallocateResource correctly deallocates a resource
    // from a Slice. In addition, verify that the allocation or de-allocation operation doesn't
    // change the number of replicas, total load and per-replica load of a Slice.

    val clock = new FakeTypedClock()
    val generation: Generation =
      SliceTestUtils.createLooseGeneration(clock.instant().toEpochMilli)
    val predecessor: Assignment = createAssignment(
      generation,
      assignerServiceInfoOpt = None,
      ("" -- 10) @@ generation -> Seq("resource0", "resource1"),
      (10 -- ∞) @@ generation -> Seq("resource0", "resource1", "resource2")
    )
    val loadMap: LoadMap = LoadMap
      .newBuilder()
      .putLoad(
        LoadMap.Entry("" -- 10, 10),
        LoadMap.Entry(10 -- ∞, 30)
      )
      .build()
    val resources: Resources =
      createResources("resource0", "resource1", "resource2", "resource3", "resource4")
    val mutableAssignment = new MutableAssignment(
      clock.instant(),
      predecessor.sliceMap,
      resources,
      loadMap,
      sizeMapOpt = None,
      ConfigTestUtils.ZERO_PENALTY_CHURN_CONFIG
    )
    mutableAssignment.forTest.checkInvariants()

    val mutableSliceAssignments: Vector[mutableAssignment.MutableSliceAssignment] =
      mutableAssignment.sliceAssignmentsIterator.toVector
    // There are 2 base slices in the predecessor assignment.
    assert(mutableSliceAssignments.size == 2)
    val mutableSliceAssignment0: mutableAssignment.MutableSliceAssignment =
      mutableSliceAssignments(0)
    val mutableSliceAssignment1: mutableAssignment.MutableSliceAssignment =
      mutableSliceAssignments(1)

    val resourceState0: mutableAssignment.ResourceState =
      getResourceState(mutableAssignment, "resource0")
    val resourceState1: mutableAssignment.ResourceState =
      getResourceState(mutableAssignment, "resource1")
    val resourceState2: mutableAssignment.ResourceState =
      getResourceState(mutableAssignment, "resource2")
    val resourceState3: mutableAssignment.ResourceState =
      getResourceState(mutableAssignment, "resource3")
    val resourceState4: mutableAssignment.ResourceState =
      getResourceState(mutableAssignment, "resource4")

    // Sanity check the allocation state before starting de-allocation.
    assert(mutableSliceAssignment0.currentNumUnallocatedReplicas == 0)
    assert(mutableSliceAssignment1.currentNumUnallocatedReplicas == 0)
    assert(resourceState0.isAssigned(mutableSliceAssignment0))
    assert(resourceState1.isAssigned(mutableSliceAssignment0))
    assert(!resourceState2.isAssigned(mutableSliceAssignment0))
    assert(!resourceState3.isAssigned(mutableSliceAssignment0))
    assert(!resourceState4.isAssigned(mutableSliceAssignment0))
    assert(resourceState0.isAssigned(mutableSliceAssignment1))
    assert(resourceState1.isAssigned(mutableSliceAssignment1))
    assert(resourceState2.isAssigned(mutableSliceAssignment1))
    assert(!resourceState3.isAssigned(mutableSliceAssignment1))
    assert(!resourceState4.isAssigned(mutableSliceAssignment1))
    assert(mutableSliceAssignment0.isAllocatedToResource("resource0"))
    assert(mutableSliceAssignment0.isAllocatedToResource("resource1"))
    assert(!mutableSliceAssignment0.isAllocatedToResource("resource2"))
    assert(!mutableSliceAssignment0.isAllocatedToResource("resource3"))
    assert(!mutableSliceAssignment0.isAllocatedToResource("resource4"))
    assert(mutableSliceAssignment1.isAllocatedToResource("resource0"))
    assert(mutableSliceAssignment1.isAllocatedToResource("resource1"))
    assert(mutableSliceAssignment1.isAllocatedToResource("resource2"))
    assert(!mutableSliceAssignment1.isAllocatedToResource("resource3"))
    assert(!mutableSliceAssignment1.isAllocatedToResource("resource4"))

    // deallocateResource() can deallocate a resource from the Slice, but doesn't change its number
    // of replicas and load.

    mutableSliceAssignment0.deallocateResource(resourceState1)
    assert(resourceState0.isAssigned(mutableSliceAssignment0))
    assert(!resourceState1.isAssigned(mutableSliceAssignment0))
    assert(mutableSliceAssignment0.isAllocatedToResource("resource0"))
    assert(!mutableSliceAssignment0.isAllocatedToResource("resource1"))

    assert(mutableSliceAssignment0.currentNumUnallocatedReplicas == 1)
    assert(mutableSliceAssignment0.currentNumReplicas == 2)
    assert(mutableSliceAssignment0.rawLoad == 10)
    assert(mutableSliceAssignment0.rawLoadPerReplica == 5)

    // Further calls of deallocateResource().
    mutableSliceAssignment1.deallocateResource(resourceState0)
    mutableSliceAssignment1.deallocateResource(resourceState1)
    mutableSliceAssignment1.deallocateResource(resourceState2)
    assert(!resourceState0.isAssigned(mutableSliceAssignment1))
    assert(!resourceState1.isAssigned(mutableSliceAssignment1))
    assert(!resourceState2.isAssigned(mutableSliceAssignment1))
    assert(!mutableSliceAssignment1.isAllocatedToResource("resource0"))
    assert(!mutableSliceAssignment1.isAllocatedToResource("resource1"))
    assert(!mutableSliceAssignment1.isAllocatedToResource("resource2"))

    assert(mutableSliceAssignment1.currentNumReplicas == 3)
    assert(mutableSliceAssignment1.currentNumUnallocatedReplicas == 3)
    assert(mutableSliceAssignment1.rawLoad == 30)
    assert(mutableSliceAssignment1.rawLoadPerReplica == 10)

    // allocateResource() can allocate a resource to the Slice, but doesn't change its number of
    // replicas and load.

    mutableSliceAssignment0.allocateResource(resourceState3)
    assert(resourceState3.isAssigned(mutableSliceAssignment0))
    assert(mutableSliceAssignment0.isAllocatedToResource("resource0"))
    assert(!mutableSliceAssignment0.isAllocatedToResource("resource1"))
    assert(mutableSliceAssignment0.isAllocatedToResource("resource3"))
    assert(mutableSliceAssignment0.currentNumUnallocatedReplicas == 0)
    assert(mutableSliceAssignment0.currentNumReplicas == 2)
    assert(mutableSliceAssignment0.rawLoadPerReplica == 5)

    mutableSliceAssignment1.allocateResource(resourceState2)
    assert(mutableSliceAssignment1.currentNumUnallocatedReplicas == 2)
    mutableSliceAssignment1.allocateResource(resourceState3)
    assert(mutableSliceAssignment1.currentNumUnallocatedReplicas == 1)
    mutableSliceAssignment1.allocateResource(resourceState4)
    assert(mutableSliceAssignment1.currentNumUnallocatedReplicas == 0)

    assert(resourceState2.isAssigned(mutableSliceAssignment1))
    assert(resourceState3.isAssigned(mutableSliceAssignment1))
    assert(resourceState4.isAssigned(mutableSliceAssignment1))
    assert(!mutableSliceAssignment1.isAllocatedToResource("resource0"))
    assert(!mutableSliceAssignment1.isAllocatedToResource("resource1"))
    assert(mutableSliceAssignment1.isAllocatedToResource("resource2"))
    assert(mutableSliceAssignment1.isAllocatedToResource("resource3"))
    assert(mutableSliceAssignment1.isAllocatedToResource("resource4"))

    mutableAssignment.forTest.checkInvariants()

    // Eventually, convert the MutableAssignment into SliceWithResources and verify the new
    // allocation end-to-end.
    assert(
      mutableAssignment.toSliceAssignments == new SliceMap(
        Vector(
          SliceWithResources("" -- 10, Set("resource0", "resource3")),
          SliceWithResources(10 -- ∞, Set("resource2", "resource3", "resource4"))
        ),
        (_: SliceWithResources).slice
      )
    )
  }

  test("MutableAssignment correctly returns coldest resource (iterator)") {
    // Test plan: Verify that MutableAssignment.coldestResourceState() correctly returns the
    // resource with the lowest effective load, and
    // MutableAssignment.resourceStatesIteratorFromColdest() iterates resources from ones with the
    // lowest effective load to ones with the highest. Verify this by creating a MutableAssigment,
    // allocating and deallocating the resources to/from Slices in various ways to change their
    // effective load, and after each change, verifying
    // MutableAssignment.resourceStatesIteratorFromColdest() and coldestResourceState() returns
    // expected results.

    val clock = new FakeTypedClock()
    val generation: Generation =
      SliceTestUtils.createLooseGeneration(clock.instant().toEpochMilli)
    val predecessor: Assignment = createAssignment(
      generation,
      assignerServiceInfoOpt = None,
      ("" -- 10) @@ generation -> Seq("resource0", "resource1"),
      (10 -- ∞) @@ generation -> Seq("resource1", "resource2")
    )
    val loadMap: LoadMap = LoadMap
      .newBuilder()
      .putLoad(
        LoadMap.Entry("" -- 10, 10),
        LoadMap.Entry(10 -- ∞, 100)
      )
      .build()
    val resources: Resources =
      createResources("resource0", "resource1", "resource2")
    val mutableAssignment = new MutableAssignment(
      clock.instant(),
      predecessor.sliceMap,
      resources,
      loadMap,
      sizeMapOpt = None,
      ConfigTestUtils.ZERO_PENALTY_CHURN_CONFIG
    )
    mutableAssignment.forTest.checkInvariants()

    val mutableSliceAssignments: Vector[mutableAssignment.MutableSliceAssignment] =
      mutableAssignment.sliceAssignmentsIterator.toVector
    val mutableSliceAssignment0: mutableAssignment.MutableSliceAssignment =
      mutableSliceAssignments(0)
    val mutableSliceAssignment1: mutableAssignment.MutableSliceAssignment =
      mutableSliceAssignments(1)

    val resourceState0: mutableAssignment.ResourceState =
      getResourceState(mutableAssignment, "resource0")
    val resourceState1: mutableAssignment.ResourceState =
      getResourceState(mutableAssignment, "resource1")
    val resourceState2: mutableAssignment.ResourceState =
      getResourceState(mutableAssignment, "resource2")

    // Without any mutation to the predecessor assignment, check the results of
    // coldestResourceState() and resourceStatesIteratorFromColdest().
    assert(resourceState0.getEffectiveLoad == 5)
    assert(resourceState1.getEffectiveLoad == 55)
    assert(resourceState2.getEffectiveLoad == 50)
    assert(mutableAssignment.coldestResourceState == resourceState0)
    assert(
      mutableAssignment
        .resourceStatesIteratorFromColdest()
        .toVector == Vector(resourceState0, resourceState2, resourceState1)
    )

    // De-allocate a resource from a slice, check the results of coldestResourceState() and
    // resourceStatesIteratorFromColdest().
    mutableSliceAssignment1.deallocateResource(resourceState2)
    assert(resourceState0.getEffectiveLoad == 5)
    assert(resourceState1.getEffectiveLoad == 55)
    assert(resourceState2.getEffectiveLoad == 0)
    assert(mutableAssignment.coldestResourceState == resourceState2)
    assert(
      mutableAssignment
        .resourceStatesIteratorFromColdest()
        .toVector == Vector(resourceState2, resourceState0, resourceState1)
    )

    // Change allocation again and verify.
    mutableSliceAssignment0.deallocateResource(resourceState1)
    mutableSliceAssignment1.deallocateResource(resourceState1)
    mutableSliceAssignment1.allocateResource(resourceState2)
    assert(resourceState0.getEffectiveLoad == 5)
    assert(resourceState1.getEffectiveLoad == 0)
    assert(resourceState2.getEffectiveLoad == 50)
    assert(mutableAssignment.coldestResourceState == resourceState1)
    assert(
      mutableAssignment
        .resourceStatesIteratorFromColdest()
        .toVector == Vector(resourceState1, resourceState0, resourceState2)
    )

    // Change allocation one more time and verify.
    mutableSliceAssignment1.allocateResource(resourceState0)
    mutableSliceAssignment0.allocateResource(resourceState1)
    assert(resourceState0.getEffectiveLoad == 55)
    assert(resourceState1.getEffectiveLoad == 5)
    assert(resourceState2.getEffectiveLoad == 50)
    assert(mutableAssignment.coldestResourceState == resourceState1)
    assert(
      mutableAssignment
        .resourceStatesIteratorFromColdest()
        .toVector == Vector(resourceState1, resourceState2, resourceState0)
    )

    mutableAssignment.forTest.checkInvariants()
  }

  test("Unhealthy resources are returned and treated correctly by MutableAssignment") {
    // Test plan: Verify that MutableAssignment.getUnhealthyResourceStates() correctly returns the
    // set of unhealthy resources, and MutableAssignment.resourceStatesIteratorFromColdest() doesn't
    // contain the unhealthy resources.

    val clock = new FakeTypedClock
    val generation: Generation = SliceTestUtils.createLooseGeneration(clock.instant().toEpochMilli)
    val predecessor: Assignment = createAssignment(
      generation,
      assignerServiceInfoOpt = None,
      ("" -- ∞) @@ generation -> Seq(
        "resource0",
        "resource1",
        "resourceUnhealthy0",
        "resourceUnhealthy1"
      )
    )
    val resources: Resources = createResources("resource0", "resource1")
    val mutableAssignment = new MutableAssignment(
      clock.instant(),
      predecessor.sliceMap,
      resources,
      LoadMap.UNIFORM_LOAD_MAP,
      sizeMapOpt = None,
      ConfigTestUtils.ZERO_PENALTY_CHURN_CONFIG
    )
    mutableAssignment.forTest.checkInvariants()

    assert(
      mutableAssignment.getUnhealthyResourceStates
        .map((_: mutableAssignment.ResourceState).resource.resourceAddress.toString)
        .toSet == Set("resourceUnhealthy0", "resourceUnhealthy1")
    )

    assert(
      mutableAssignment
        .resourceStatesIteratorFromColdest()
        .map((_: mutableAssignment.ResourceState).resource.resourceAddress.toString)
        .toSet == Set("resource0", "resource1")
    )
  }

  test("Churn penalty is considered for effective load") {
    // Test plan: Verify that:
    // - churn penalty is considered in effective load;
    // - different allocated resources for the same slice may have different churn penalties;
    // - re-assigned resource has maximum possible churn penalty.
    // Verify these by creating a MutableAssignment from a predecessor assignment whose slices and
    // resources have various continuously assigned durations, and verifying the effective load on
    // slice replicas and resource states in the mutable assignment is as expected. Then
    // re-allocating a resource, and verifying maximum churn penalty is applied.

    val now: Instant = (new FakeTypedClock).instant()
    val predecessor: Assignment = createAssignment(
      SliceTestUtils.createLooseGeneration(now.toEpochMilli),
      assignerServiceInfoOpt = None,
      // Full churn penalty.
      ("" -- 10) @@ SliceTestUtils
        .createLooseGeneration(now.toEpochMilli) -> Seq("resource0"),
      (10 -- ∞) @@ SliceTestUtils.createLooseGeneration(now.toEpochMilli) -> Seq(
        "resource1",
        "resource2"
      ) | Map(
        // Half churn penalty.
        "resource1" -> Vector(
          SubsliceAnnotation(
            10 -- ∞,
            UnixTimeVersion(now.toEpochMilli - 1.minute.toMillis),
            stateTransferOpt = None
          )
        ),
        // No churn penalty.
        "resource2" -> Vector(
          SubsliceAnnotation(
            10 -- ∞,
            UnixTimeVersion(now.toEpochMilli - 2.minute.toMillis),
            stateTransferOpt = None
          )
        )
      )
    )
    val loadMap: LoadMap = LoadMap
      .newBuilder()
      .putLoad(
        LoadMap.Entry("" -- 10, 10), // 10 load each replica.
        LoadMap.Entry(10 -- ∞, 20) // 10 load each replica.
      )
      .build()
    val resources: Resources =
      createResources("resource0", "resource1", "resource2")
    val mutableAssignment = new MutableAssignment(
      now,
      predecessor.sliceMap,
      resources,
      loadMap,
      sizeMapOpt = None,
      ChurnConfig.DEFAULT
    )
    mutableAssignment.forTest.checkInvariants()

    val mutableSliceAssignments: Vector[mutableAssignment.MutableSliceAssignment] =
      mutableAssignment.sliceAssignmentsIterator.toVector
    val mutableSliceAssignment0: mutableAssignment.MutableSliceAssignment =
      mutableSliceAssignments(0)
    val mutableSliceAssignment1: mutableAssignment.MutableSliceAssignment =
      mutableSliceAssignments(1)

    assert(mutableSliceAssignment0.effectiveLoadOnReplica("resource0") == 12.5) // Full churn.
    assert(mutableSliceAssignment1.effectiveLoadOnReplica("resource1") == 11.25) // Half churn.
    assert(mutableSliceAssignment1.effectiveLoadOnReplica("resource2") == 10.0) // No churn penalty.

    val resourceState0: mutableAssignment.ResourceState =
      getResourceState(mutableAssignment, "resource0")
    val resourceState1: mutableAssignment.ResourceState =
      getResourceState(mutableAssignment, "resource1")
    val resourceState2: mutableAssignment.ResourceState =
      getResourceState(mutableAssignment, "resource2")

    // This additionally checks that the results of ResourceState.getEffectiveLoad consist of the
    // results of MutableSliceAssignment.effectiveLoadOnReplica from the Slices assigned with the
    // resource.
    assert(resourceState0.getEffectiveLoad == 12.5) // Full churn penalty (25%).
    assert(resourceState1.getEffectiveLoad == 11.25) // Half churn penalty (12.5%).
    assert(resourceState2.getEffectiveLoad == 10.0) // No churn penalty.

    // Re-assign resource0 to slice1, and re-assign resource2 to slice0.
    mutableSliceAssignment0.deallocateResource(resourceState0)
    mutableSliceAssignment1.deallocateResource(resourceState2)
    mutableSliceAssignment0.allocateResource(resourceState2)
    mutableSliceAssignment1.allocateResource(resourceState0)

    assert(mutableSliceAssignment0.effectiveLoadOnReplica("resource2") == 12.5)
    assert(mutableSliceAssignment1.effectiveLoadOnReplica("resource1") == 11.25)
    assert(mutableSliceAssignment1.effectiveLoadOnReplica("resource0") == 12.5)

    assert(resourceState0.getEffectiveLoad == 12.5)
    assert(resourceState1.getEffectiveLoad == 11.25)
    assert(resourceState2.getEffectiveLoad == 12.5) // Re-assigned resource has full churn penalty.
  }

  test("Resource can be excluded") {
    // Test plan: Verify that resources can be excluded from the results of
    // MutableAssignment.resourceStatesIteratorFromColdest() and MutableAssigment.coldestResource()
    // by calling ResourceState.exclude(). Verify this by creating a MutableAssignment, call
    // ResourceState.exclude() for each of the resources, and verify
    // MutableAssignment.resourceStatesIteratorFromColdest() and MutableAssigment.coldestResource()
    // returns expected results after each calling. In addition, checking that excluding a Resource
    // doesn't change any other properties of the MutableAssignment (e.g. number of replicas,
    // slice/resource load, allocation states). Finally, materializing the MutableAssignment to
    // a SliceMap to verify that the excluded resources are not actually removed from the
    // assignment.

    val clock = new FakeTypedClock()
    val generation: Generation =
      SliceTestUtils.createLooseGeneration(clock.instant().toEpochMilli)
    val predecessor: Assignment = createAssignment(
      generation,
      assignerServiceInfoOpt = None,
      ("" -- 10) @@ generation -> Seq("resource0", "resource1"),
      (10 -- ∞) @@ generation -> Seq("resource1", "resource2")
    )
    val loadMap: LoadMap = LoadMap
      .newBuilder()
      .putLoad(
        LoadMap.Entry("" -- 10, 10),
        LoadMap.Entry(10 -- ∞, 100)
      )
      .build()
    val resources: Resources =
      createResources("resource0", "resource1", "resource2")
    val mutableAssignment = new MutableAssignment(
      clock.instant(),
      predecessor.sliceMap,
      resources,
      loadMap,
      sizeMapOpt = None,
      ConfigTestUtils.ZERO_PENALTY_CHURN_CONFIG
    )
    mutableAssignment.forTest.checkInvariants()

    val mutableSliceAssignments: Vector[mutableAssignment.MutableSliceAssignment] =
      mutableAssignment.sliceAssignmentsIterator.toVector
    assert(mutableSliceAssignments.size == 2)
    val mutableSliceAssignment0: mutableAssignment.MutableSliceAssignment =
      mutableSliceAssignments(0)

    val resourceState0: mutableAssignment.ResourceState =
      getResourceState(mutableAssignment, "resource0")
    val resourceState1: mutableAssignment.ResourceState =
      getResourceState(mutableAssignment, "resource1")
    val resourceState2: mutableAssignment.ResourceState =
      getResourceState(mutableAssignment, "resource2")

    resourceState0.exclude()
    assert(mutableAssignment.coldestResourceState == resourceState2)
    assert(
      mutableAssignment
        .resourceStatesIteratorFromColdest()
        .toVector == Vector(resourceState2, resourceState1)
    )
    // Verify that excluding a resource doesn't change any other properties of the assignment.
    assert(mutableSliceAssignment0.slice == "" -- 10)
    assert(mutableSliceAssignment0.rawLoad == 10)
    assert(mutableSliceAssignment0.currentNumReplicas == 2)
    assert(mutableSliceAssignment0.currentNumUnallocatedReplicas == 0)
    assert(resourceState0.isAssigned(mutableSliceAssignment0))

    // Further rounds of exclusion and verification.

    resourceState1.exclude()
    assert(mutableAssignment.coldestResourceState == resourceState2)
    assert(
      mutableAssignment
        .resourceStatesIteratorFromColdest()
        .toVector == Vector(resourceState2)
    )

    resourceState2.exclude()
    assert(!mutableAssignment.eligibleResourcesRemain)
    assert(
      mutableAssignment.resourceStatesIteratorFromColdest().toVector == Vector.empty
    )

    // While excluded resources won't show up in resourceStatesIteratorFromColdest() or
    // coldestResourceState(), they are not actually removed from the assignment.
    assert(
      mutableAssignment.toSliceAssignments == new SliceMap(
        Vector(
          SliceWithResources("" -- 10, Set("resource0", "resource1")),
          SliceWithResources(10 -- ∞, Set("resource1", "resource2"))
        ),
        (_: SliceWithResources).slice
      )
    )
  }

  test("MutableSliceAssignment.adjustReplicas() works correctly") {
    // Test plan: Verify that MutableSliceAssignment.adjustReplicas()
    // - can increase the number of replicas but doesn't allocate the new replicas to any resources,
    // - can decrease the number of replicas and de-allocate the redundant resources with most churn
    //   penalties to fit the new number of replicas,
    // - updates the per-slice-replica load based on the new number of replicas,
    // - maintains the load on the allocated resources based on the updated per-slice-replica load.
    // Verify these by creating a MutableAssignment, calling adjustReplicas() multiple times, and
    // verifying the facts above.

    val clock = new FakeTypedClock()
    val now: Instant = clock.instant()
    val generationNow: Generation =
      SliceTestUtils.createLooseGeneration(now.toEpochMilli)
    val generation2MinutesAgo: Generation =
      SliceTestUtils.createLooseGeneration(now.toEpochMilli - 2.minute.toMillis)
    val predecessor: Assignment = createAssignment(
      generationNow,
      assignerServiceInfoOpt = None,
      ("" -- 10) @@ generationNow -> Seq("resource0", "resource1", "resource2", "resource3") | Map(
        // resource0 and resource1 have full churn penalty.
        // resource2 has half churn penalty.
        "resource2" -> Vector(
          SubsliceAnnotation(
            "" -- 10,
            UnixTimeVersion(now.toEpochMilli - 1.minute.toMillis),
            stateTransferOpt = None
          )
        ),
        // resource3 has no churn penalty.
        "resource3" -> Vector(
          SubsliceAnnotation(
            "" -- 10,
            generation2MinutesAgo.number,
            stateTransferOpt = None
          )
        )
      ),
      (10 -- 20) @@ generation2MinutesAgo -> Seq("resource0"),
      (20 -- 30) @@ generation2MinutesAgo -> Seq("resource1"),
      (30 -- 40) @@ generation2MinutesAgo -> Seq("resource2"),
      (40 -- ∞) @@ generation2MinutesAgo -> Seq("resource3")
    )
    val loadMap: LoadMap = LoadMap
      .newBuilder()
      .putLoad(
        LoadMap.Entry("" -- 10, 12),
        LoadMap.Entry(10 -- 20, 10),
        LoadMap.Entry(20 -- 30, 20),
        LoadMap.Entry(30 -- 40, 30),
        LoadMap.Entry(40 -- ∞, 40)
      )
      .build()
    val resources: Resources =
      createResources("resource0", "resource1", "resource2", "resource3", "resource4")
    val mutableAssignment = new MutableAssignment(
      clock.instant(),
      predecessor.sliceMap,
      resources,
      loadMap,
      sizeMapOpt = None,
      ChurnConfig.DEFAULT
    )
    mutableAssignment.forTest.checkInvariants()

    val resourceState0: mutableAssignment.ResourceState =
      getResourceState(mutableAssignment, "resource0")
    val resourceState1: mutableAssignment.ResourceState =
      getResourceState(mutableAssignment, "resource1")
    val resourceState2: mutableAssignment.ResourceState =
      getResourceState(mutableAssignment, "resource2")
    val resourceState3: mutableAssignment.ResourceState =
      getResourceState(mutableAssignment, "resource3")

    // Sanity check the order of effective loads on each resource to verify the setup.
    assert(resourceState0.getEffectiveLoad == 13.75) // 12 / 4 * 1.25 + 10
    assert(resourceState1.getEffectiveLoad == 23.75) // 12 / 4 * 1.25 + 20
    assert(resourceState2.getEffectiveLoad == 33.375) // 12 / 4 * 1.125 + 30
    assert(resourceState3.getEffectiveLoad == 43) // 12 / 4 + 40

    val mutableSliceAssignment0: mutableAssignment.MutableSliceAssignment =
      mutableAssignment.sliceAssignmentsIterator.next()
    assert(mutableSliceAssignment0.currentNumReplicas == 4)
    assert(mutableSliceAssignment0.isAllocatedToResource("resource0"))
    assert(mutableSliceAssignment0.isAllocatedToResource("resource1"))
    assert(mutableSliceAssignment0.isAllocatedToResource("resource2"))
    assert(mutableSliceAssignment0.isAllocatedToResource("resource3"))
    assert(!mutableSliceAssignment0.isAllocatedToResource("resource4"))

    // Adjust the number of replicas from 4 to 3, and 1 resource will be evicted.
    mutableSliceAssignment0.adjustReplicas(newNumReplicas = 3)
    mutableAssignment.forTest.checkInvariants()
    assert(mutableSliceAssignment0.currentNumReplicas == 3)
    // We will first evict resources with larger churn penalties on the slice. For resources
    // with the same churn penalties, we prefer to evict ones with higher total effective load.
    // Both resource0 and resource1 have full churn penalty on slice ["", 10), but resource1 has
    // more effective load than resource0, so resource1 is evicted.
    assert(
      mutableAssignment.toSliceAssignments.entries.head == SliceWithResources(
        "" -- 10,
        Set("resource0", "resource2", "resource3")
      )
    )
    assert(mutableSliceAssignment0.isAllocatedToResource("resource0"))
    assert(!mutableSliceAssignment0.isAllocatedToResource("resource1"))
    assert(mutableSliceAssignment0.isAllocatedToResource("resource2"))
    assert(mutableSliceAssignment0.isAllocatedToResource("resource3"))
    // Per-slice-replica load is correctly updated
    assert(mutableSliceAssignment0.rawLoadPerReplica == 4) // 12 / 3
    assert(mutableSliceAssignment0.effectiveLoadOnReplica("resource0") == 5) // 12 / 3 * 1.25
    assert(mutableSliceAssignment0.effectiveLoadOnReplica("resource2") == 4.5) // 12 / 3 * 1.125
    assert(mutableSliceAssignment0.effectiveLoadOnReplica("resource3") == 4) // 12 / 3
    // Effective load on each resource is correctly maintained.
    assert(resourceState0.getEffectiveLoad == 15.0) // 12 / 3 * 1.25 + 10
    assert(resourceState1.getEffectiveLoad == 20.0) // Not allocated on ["", 10) anymore.
    assert(resourceState2.getEffectiveLoad == 34.5) // 12 / 3 * 1.125 + 30
    assert(resourceState3.getEffectiveLoad == 44) // 12 / 3 + 40

    // Further de-replicate the slice from 3 to 2.
    mutableSliceAssignment0.adjustReplicas(newNumReplicas = 2)
    mutableAssignment.forTest.checkInvariants()
    assert(mutableSliceAssignment0.currentNumReplicas == 2)
    // Now resource0 has the most churn penalty ratio. Despite resource0 has less total effective
    // load, it is evicted.
    assert(
      mutableAssignment.toSliceAssignments.entries.head == SliceWithResources(
        "" -- 10,
        Set("resource2", "resource3")
      )
    )
    assert(!mutableSliceAssignment0.isAllocatedToResource("resource0"))
    assert(!mutableSliceAssignment0.isAllocatedToResource("resource1"))
    assert(mutableSliceAssignment0.isAllocatedToResource("resource2"))
    assert(mutableSliceAssignment0.isAllocatedToResource("resource3"))
    // Per-slice-replica load is correctly updated
    assert(mutableSliceAssignment0.rawLoadPerReplica == 6) // 12 / 2
    assert(mutableSliceAssignment0.effectiveLoadOnReplica("resource2") == 6.75) // 12 / 2 * 1.125
    assert(mutableSliceAssignment0.effectiveLoadOnReplica("resource3") == 6) // 12 / 2
    // Effective load on each resource is correctly maintained.
    assert(resourceState0.getEffectiveLoad == 10.0) // Not allocated on ["", 10) anymore.
    assert(resourceState1.getEffectiveLoad == 20.0) // Not allocated on ["", 10) anymore.
    assert(resourceState2.getEffectiveLoad == 36.75) // 12 / 2 * 1.125 + 30
    assert(resourceState3.getEffectiveLoad == 46) // 12 / 2 + 40

    // Further de-replicate the slice from 2 to 1.
    mutableSliceAssignment0.adjustReplicas(newNumReplicas = 1)
    mutableAssignment.forTest.checkInvariants()
    assert(mutableSliceAssignment0.currentNumReplicas == 1)
    // Now resource2 has the most churn penalty ratio, so it is evicted.
    assert(
      mutableAssignment.toSliceAssignments.entries.head == SliceWithResources(
        "" -- 10,
        Set("resource3")
      )
    )
    assert(!mutableSliceAssignment0.isAllocatedToResource("resource0"))
    assert(!mutableSliceAssignment0.isAllocatedToResource("resource1"))
    assert(!mutableSliceAssignment0.isAllocatedToResource("resource2"))
    assert(mutableSliceAssignment0.isAllocatedToResource("resource3"))
    // Per-slice-replica load is correctly updated
    assert(mutableSliceAssignment0.rawLoadPerReplica == 12)
    assert(mutableSliceAssignment0.effectiveLoadOnReplica("resource3") == 12)
    // Effective load on each resource is correctly maintained.
    assert(resourceState0.getEffectiveLoad == 10.0) // Not allocated on ["", 10) anymore.
    assert(resourceState1.getEffectiveLoad == 20.0) // Not allocated on ["", 10) anymore.
    assert(resourceState2.getEffectiveLoad == 30.0) // Not allocated on ["", 10) anymore.
    assert(resourceState3.getEffectiveLoad == 52) // 12  + 40

    // Replicate the slice from 1 to 4.
    mutableSliceAssignment0.adjustReplicas(newNumReplicas = 4)
    mutableAssignment.forTest.checkInvariants()
    assert(mutableSliceAssignment0.currentNumReplicas == 4)
    assert(mutableSliceAssignment0.currentNumUnallocatedReplicas == 3)
    assert(!mutableSliceAssignment0.isAllocatedToResource("resource0"))
    assert(!mutableSliceAssignment0.isAllocatedToResource("resource1"))
    assert(!mutableSliceAssignment0.isAllocatedToResource("resource2"))
    assert(mutableSliceAssignment0.isAllocatedToResource("resource3"))
    // Per-slice-replica load is correctly updated
    assert(mutableSliceAssignment0.rawLoadPerReplica == 3) // 12 / 4
    assert(mutableSliceAssignment0.effectiveLoadOnReplica("resource3") == 3) // 12 / 4
    // Effective load on each resource is correctly maintained.
    assert(resourceState0.getEffectiveLoad == 10.0) // Not allocated on ["", 10)
    assert(resourceState1.getEffectiveLoad == 20.0) // Not allocated on ["", 10)
    assert(resourceState2.getEffectiveLoad == 30.0) // Not allocated on ["", 10)
    assert(resourceState3.getEffectiveLoad == 43) // 12 / 4  + 40

    // Verify the toString output.
    assert(mutableSliceAssignment0.toString.contains("numReplicas=4"))
    assert(mutableSliceAssignment0.toString.contains("allocatedResources=1"))
    assert(mutableSliceAssignment0.toString.contains("slice=[\"\" .. 0x000000000000000a)"))
    assert(resourceState0.toString.contains("resource0"))
    assert(resourceState0.toString.contains("effectiveLoad=10.0"))
    assert(resourceState0.toString.contains("numAssignedSlices=1"))
  }

  test("MutableSliceAssignment.mergeWithSuccessor() works correctly") {
    // Test plan: Verify that MutableSliceAssignment.mergeWithSuccessor() creates a merged Slice
    // with desired number of replicas, chooses resources to achieve minimized churn (breaking ties
    // by choosing the least loaded resources), and doesn't choose unhealthy resources. In addition,
    // verify that correct churn penalties are applied to the resources after mering.

    val clock = new FakeTypedClock()
    val generationNow: Generation =
      SliceTestUtils.createLooseGeneration(clock.instant().toEpochMilli)
    val generation1MinuteAgo: Generation =
      SliceTestUtils.createLooseGeneration(generationNow.number.value - 1.minute.toMillis)
    val generation2MinutesAgo: Generation =
      SliceTestUtils.createLooseGeneration(generationNow.number.value - 2.minute.toMillis)
    val predecessor: Assignment = createAssignment(
      generationNow,
      assignerServiceInfoOpt = None,
      // ["", 10) and [10, 20) are the slices to be merged.
      ("" -- 10) @@ generationNow -> Seq("resource0", "resource2", "resourceUnhealthy") | Map(
        // resource0 has no churn penalty on ["", 10).
        "resource0" -> Vector(
          SubsliceAnnotation("" -- 10, generation2MinutesAgo.number, stateTransferOpt = None)
        ),
        // resource2 has no churn penalty on ["", 10).
        "resource2" -> Vector(
          SubsliceAnnotation("" -- 10, generation2MinutesAgo.number, stateTransferOpt = None)
        )
      ),
      (10 -- 20) @@ generationNow -> Seq("resource1", "resource2", "resourceUnhealthy") | Map(
        // resource1 has no churn penalty on [10, 20).
        "resource1" -> Vector(
          SubsliceAnnotation(10 -- 20, generation2MinutesAgo.number, stateTransferOpt = None)
        ),
        // resource2 has half churn penalty on [10, 20).
        "resource2" -> Vector(
          SubsliceAnnotation(10 -- 20, generation1MinuteAgo.number, stateTransferOpt = None)
        )
      ),
      (20 -- ∞) @@ generationNow -> Seq("resource1")
    )
    val loadMap: LoadMap = LoadMap
      .newBuilder()
      .putLoad(
        LoadMap.Entry("" -- 10, 30),
        LoadMap.Entry(10 -- 20, 30),
        LoadMap.Entry(20 -- ∞, 100)
      )
      .build()
    val resources: Resources =
      createResources("resource0", "resource1", "resource2")
    val mutableAssignment = new MutableAssignment(
      clock.instant(),
      predecessor.sliceMap,
      resources,
      loadMap,
      sizeMapOpt = None,
      ChurnConfig.DEFAULT
    )
    mutableAssignment.forTest.checkInvariants()

    mutableAssignment.sliceAssignmentsIterator.next().mergeWithSuccessor(numReplicas = 2)

    val mutableSliceAssignments: Vector[mutableAssignment.MutableSliceAssignment] =
      mutableAssignment.sliceAssignmentsIterator.toVector
    assert(mutableSliceAssignments.size == 2)
    val mutableSliceAssignment0: mutableAssignment.MutableSliceAssignment =
      mutableSliceAssignments.head

    // Verify the slice, raw load, and number of replicas after merge.
    assert(mutableSliceAssignment0.slice == "" -- 20)
    assert(mutableSliceAssignment0.rawLoad == 60)
    assert(mutableSliceAssignment0.currentNumReplicas == 2)

    // Verify the resources after merge: resource2 shares the most common load on ["", 10) and
    // [10, 20), so it is chosen as one of the resources after merge. resourceUnhealthy shares the
    // same amount of common load as resource2, but it is not chosen because it is not healthy.
    // Resource0 and resource1 share the same amount of common load, but resource0 has less total
    // effective load than resource1, so resource0 is chosen.
    assert(
      mutableAssignment.toSliceAssignments.entries.head == SliceWithResources(
        "" -- 20,
        Set("resource2", "resource0")
      )
    )

    // Half churn penalty is applied on resource2, as we apply the larger churn penalty that the
    // resource had on the two previous slices being merged.
    assert(mutableSliceAssignment0.effectiveLoadOnReplica("resource2") == 33.75) // 60 / 2 * 1.125
    // Maximum churn penalty is applied if a resource is only assigned in one of the two previous
    // slices.
    assert(mutableSliceAssignment0.effectiveLoadOnReplica("resource0") == 37.5) // 60 / 2 * 1.25
  }

  test(
    "Split can isolate hot key, and doesn't change the number of replicas and assigned resources"
  ) {
    // Test plan: Verify that `MutableSliceAssignment.split()` can isolate a hot key within a Slice,
    // and doesn't change the number of replicas and allocated resources. Verify this by creating a
    // MutableAssignment with a LoadMap where most of the load is concentrated in a single SliceKey,
    // splitting the Slice twice, and verify that the result contains just the hot key, i.e.
    // the slice `[hotKey, hotKey.successor())`. Verify that the allocated resources are not changed
    // by the split, and that the Slice cannot be split further. Note that this is mostly testing
    // the behavior of `LoadMap.getSplit()` but in the way that it is exercised in Algorithm.scala.
    val clock = new FakeTypedClock
    val generation = SliceTestUtils.createLooseGeneration(clock.instant().toEpochMilli)
    val predecessor: Assignment = createAssignment(
      generation,
      assignerServiceInfoOpt = None,
      "".andGreater @@ generation -> Seq("pod0", "pod1")
    )
    val hotKey: SliceKey = "a"
    val hotKeyLoad: Double = 10.0
    val loadMap: LoadMap = LoadMap
      .newBuilder()
      .putLoad(
        LoadMap.Entry("".andGreater, 1.0),
        SortedMap(hotKey -> hotKeyLoad)
      )
      .build()
    val resources: Resources = createResources("pod0", "pod1")
    val mutableAssignment =
      new MutableAssignment(
        clock.instant(),
        predecessor.sliceMap,
        resources,
        loadMap,
        sizeMapOpt = None,
        ChurnConfig.DEFAULT
      )

    val resourceState0: mutableAssignment.ResourceState =
      getResourceState(mutableAssignment, "pod0")
    val resourceState1: mutableAssignment.ResourceState =
      getResourceState(mutableAssignment, "pod1")

    // Get the one MutableSliceAssignment in the MutableAssignment and split it.
    val sliceAsns: Seq[mutableAssignment.MutableSliceAssignment] =
      mutableAssignment.sliceAssignmentsIterator.toSeq
    assert(sliceAsns.size == 1)
    val sliceAsn: mutableAssignment.MutableSliceAssignment = sliceAsns.head
    val split: Option[
      (mutableAssignment.MutableSliceAssignment, mutableAssignment.MutableSliceAssignment)] =
      sliceAsn.split(MutableAssignment.Metric.Load)
    assert(split.isDefined)

    /** Return the `MutableSliceAssignment` with the higher `rawLoad`. */
    def getHigherLoadAsn(
        tuple: (mutableAssignment.MutableSliceAssignment, mutableAssignment.MutableSliceAssignment))
        : mutableAssignment.MutableSliceAssignment = {
      val (left, right) = tuple
      if (left.rawLoad >= right.rawLoad) {
        left
      } else {
        right
      }
    }

    // Slice with higher load should contain the hot key. Since the load map contains some
    // background load over the Slice, not just from the hot key, the overall Slice's load should be
    // strictly greater than the hot key's load.
    val higherLoadAsn: mutableAssignment.MutableSliceAssignment = getHigherLoadAsn(split.get)
    assert(higherLoadAsn.slice.contains(hotKey))
    assert(higherLoadAsn.rawLoad > hotKeyLoad)
    // Number of replicas is not changed.
    assert(higherLoadAsn.currentNumReplicas == 2)
    // Allocated resources are not changed.
    assert(higherLoadAsn.currentNumUnallocatedReplicas == 0)
    assert(resourceState0.isAssigned(higherLoadAsn))
    assert(resourceState1.isAssigned(higherLoadAsn))
    assert(higherLoadAsn.isAllocatedToResource("pod0"))
    assert(higherLoadAsn.isAllocatedToResource("pod1"))

    // We can split the higher load `MutableSliceAssignment` again and it should now isolate the hot
    // key.
    val split2: Option[
      (mutableAssignment.MutableSliceAssignment, mutableAssignment.MutableSliceAssignment)] =
      higherLoadAsn.split(MutableAssignment.Metric.Load)
    assert(split2.isDefined)
    val higherLoadAsn2: mutableAssignment.MutableSliceAssignment = getHigherLoadAsn(split2.get)
    assert(higherLoadAsn2.slice == (hotKey -- hotKey.successor()))
    assert(higherLoadAsn2.rawLoad == hotKeyLoad)
    // Number of replicas is not changed.
    assert(higherLoadAsn2.currentNumReplicas == 2)
    // Allocated resources are not changed.
    assert(higherLoadAsn2.currentNumUnallocatedReplicas == 0)
    assert(resourceState0.isAssigned(higherLoadAsn2))
    assert(resourceState1.isAssigned(higherLoadAsn2))
    assert(higherLoadAsn2.isAllocatedToResource("pod0"))
    assert(higherLoadAsn2.isAllocatedToResource("pod1"))

    // Since the Slice consists of a single key, it cannot be split further.
    assert(higherLoadAsn2.split(MutableAssignment.Metric.Load).isEmpty)
  }

  test("Returns correct total number of slice replicas") {
    // Test plan: Verify that the number of total slice replicas in MutableAssignment can be
    // maintained and queried correctly.

    val clock = new FakeTypedClock
    val generation: Generation = SliceTestUtils.createLooseGeneration(clock.instant().toEpochMilli)
    val predecessor: Assignment = createAssignment(
      generation,
      assignerServiceInfoOpt = None,
      ("" -- 10) @@ generation -> Seq("resource0"),
      (10 -- 20) @@ generation -> Seq("resource1", "resource2"),
      (20 -- ∞) @@ generation -> Seq("resource0", "resource1", "resource2")
    )
    // The LoadMap has different load distribution than the predecessor assignment above.
    val resources: Resources =
      createResources("resource0", "resource1", "resource2", "resource3")
    val mutableAssignment = new MutableAssignment(
      clock.instant(),
      predecessor.sliceMap,
      resources,
      LoadMap.UNIFORM_LOAD_MAP,
      sizeMapOpt = None,
      ConfigTestUtils.ZERO_PENALTY_CHURN_CONFIG
    )
    mutableAssignment.forTest.checkInvariants()
    assert(mutableAssignment.currentNumTotalSliceReplicas == 6)

    // Split increases total number of slice replicas.
    mutableAssignment.sliceAssignmentsIterator.toVector(0).split(MutableAssignment.Metric.Load)
    mutableAssignment.forTest.checkInvariants()
    assert(mutableAssignment.currentNumTotalSliceReplicas == 7)
    mutableAssignment.sliceAssignmentsIterator.toVector.last.split(MutableAssignment.Metric.Load)
    mutableAssignment.forTest.checkInvariants()
    assert(mutableAssignment.currentNumTotalSliceReplicas == 10)

    // Merge decreases total number of slice replicas.
    mutableAssignment.sliceAssignmentsIterator.toVector(0).mergeWithSuccessor(numReplicas = 1)
    mutableAssignment.forTest.checkInvariants()
    assert(mutableAssignment.currentNumTotalSliceReplicas == 9)
    mutableAssignment.sliceAssignmentsIterator.toVector(0).mergeWithSuccessor(numReplicas = 1)
    mutableAssignment.forTest.checkInvariants()
    assert(mutableAssignment.currentNumTotalSliceReplicas == 7)

    // adjustReplicas changes total number of slice replicas.
    mutableAssignment.sliceAssignmentsIterator.toVector(0).adjustReplicas(2)
    mutableAssignment.forTest.checkInvariants()
    assert(mutableAssignment.currentNumTotalSliceReplicas == 8)

    // adjustReplicas changes total number of slice replicas.
    mutableAssignment.sliceAssignmentsIterator.toVector(0).adjustReplicas(5)
    mutableAssignment.forTest.checkInvariants()
    assert(mutableAssignment.currentNumTotalSliceReplicas == 11)

    // Allocate replicas doesn't change total number of slice replicas.
    val sliceToAllocate: mutableAssignment.MutableSliceAssignment =
      mutableAssignment.sliceAssignmentsIterator.toVector(0)
    sliceToAllocate.allocateResource(getResourceState(mutableAssignment, "resource3"))
    mutableAssignment.forTest.checkInvariants()
    assert(sliceToAllocate.isAllocatedToResource("resource3"))
    assert(mutableAssignment.currentNumTotalSliceReplicas == 11)

    // Deallocate replicas doesn't change total number of slice replicas.
    val sliceToDeallocate: mutableAssignment.MutableSliceAssignment =
      mutableAssignment.sliceAssignmentsIterator.toVector.last
    sliceToDeallocate.deallocateResource(getResourceState(mutableAssignment, "resource0"))
    mutableAssignment.forTest.checkInvariants()
    assert(!sliceToDeallocate.isAllocatedToResource("resource0"))
    assert(mutableAssignment.currentNumTotalSliceReplicas == 11)
  }

  test("Size is tracked, split by, and included in heat once size limits are enabled") {
    // Test plan: Verify that MutableAssignment tracks Slice and resource sizes and the total
    // target size, splits Slices by size (apportioning load), and orders resources by heat
    // once size limits are enabled. Do this by creating an assignment where one resource is hotter
    // by load and the other by size, checking sizes and the hottest resource before and after
    // enabling size limits, then splitting the size-heavy Slice by size and adjusting replicas.
    val clock = new FakeTypedClock
    val generation: Generation = SliceTestUtils.createLooseGeneration(clock.instant().toEpochMilli)
    val predecessor: Assignment = createAssignment(
      generation,
      assignerServiceInfoOpt = None,
      ("" -- 0x4000000000000000L) @@ generation -> Seq("resource0"),
      (0x4000000000000000L -- ∞) @@ generation -> Seq("resource1")
    )
    val loadMap: LoadMap = LoadMap
      .newBuilder()
      .putLoad(
        LoadMap.Entry("" -- 0x4000000000000000L, 10),
        LoadMap.Entry(0x4000000000000000L -- ∞, 30)
      )
      .build()
    // Size within the first Slice is skewed towards its first half.
    val sizeMap: SizeMap = SizeMap
      .newBuilder()
      .putSize(
        SizeMap.Entry("" -- 0x2000000000000000L, 90),
        SizeMap.Entry(0x2000000000000000L -- 0x4000000000000000L, 10)
      )
      .build()
    val mutableAssignment = new MutableAssignment(
      clock.instant(),
      predecessor.sliceMap,
      createResources("resource0", "resource1"),
      loadMap,
      Some(sizeMap),
      ConfigTestUtils.ZERO_PENALTY_CHURN_CONFIG
    )
    mutableAssignment.lockReplicaCounts()
    mutableAssignment.forTest.checkInvariants()
    assert(mutableAssignment.currentTotalTargetSize == 100)
    assert(getResourceState(mutableAssignment, "resource0").getSize == 100)
    assert(getResourceState(mutableAssignment, "resource1").getSize == 0)

    // Until size limits are enabled, heat is load, so resource1 is the hottest.
    assert(mutableAssignment.hottestResourceState.resource == toSquid("resource1"))
    assert(getResourceState(mutableAssignment, "resource0").getEffectiveHeat == 10)

    // With a factor of 40 / 100, resource0 has heat max(10, 100 * 0.4) = 40 > 30.
    mutableAssignment.enableSizeLimit(maxDesiredLoad = 40, maxDesiredSize = 100)
    mutableAssignment.forTest.checkInvariants()
    assert(mutableAssignment.hottestResourceState.resource == toSquid("resource0"))
    assert(getResourceState(mutableAssignment, "resource0").getEffectiveHeat == 40)
    val sizeHeavySlice: mutableAssignment.MutableSliceAssignment =
      mutableAssignment.sliceAssignmentsIterator.find {
        (_: mutableAssignment.MutableSliceAssignment).slice == "" -- 0x4000000000000000L
      }.get
    assert(sizeHeavySlice.rawHeatPerReplica == 40)
    assert(sizeHeavySlice.dominantMetric == MutableAssignment.Metric.Size)

    // Splitting by size yields halves of equal size; load is apportioned by the load map, so the
    // first half (a smaller key range) has less of the load.
    val (left, right): (
        mutableAssignment.MutableSliceAssignment,
        mutableAssignment.MutableSliceAssignment) =
      sizeHeavySlice.split(MutableAssignment.Metric.Size).get
    mutableAssignment.forTest.checkInvariants()
    assert(Math.abs(left.rawSize - 50) < 1e-3, s"$left")
    assert(Math.abs(right.rawSize - 50) < 1e-3, s"$right")
    assert(left.rawLoad < right.rawLoad)
    assert(Math.abs(left.rawLoad + right.rawLoad - 10) < 1e-6)
    assert(Math.abs(mutableAssignment.currentTotalTargetSize - 100) < 1e-6)
  }

  test("Heat stays finite when the maximum desired size is tiny") {
    // Test plan: Verify that heat is finite and well-defined even when the maximum desired load
    // divided by the maximum desired size is too large for a Double. Do this by enabling size
    // limits with a huge maximum desired load and a tiny maximum desired size, then checking that
    // a resource bearing exactly the maximum desired size has heat equal to the maximum desired
    // load, and that a resource with zero size has heat equal to its load (not NaN).
    val clock = new FakeTypedClock
    val generation: Generation = SliceTestUtils.createLooseGeneration(clock.instant().toEpochMilli)
    val predecessor: Assignment = createAssignment(
      generation,
      assignerServiceInfoOpt = None,
      ("" -- 0x4000000000000000L) @@ generation -> Seq("resource0"),
      (0x4000000000000000L -- ∞) @@ generation -> Seq("resource1")
    )
    val loadMap: LoadMap = LoadMap
      .newBuilder()
      .putLoad(
        LoadMap.Entry("" -- 0x4000000000000000L, 10),
        LoadMap.Entry(0x4000000000000000L -- ∞, 30)
      )
      .build()
    val maxDesiredLoad: Double = 1e200
    val maxDesiredSize: Double = 1e-200
    val sizeMap: SizeMap = SizeMap
      .newBuilder()
      .putSize(SizeMap.Entry("" -- 0x4000000000000000L, maxDesiredSize))
      .build()
    val mutableAssignment = new MutableAssignment(
      clock.instant(),
      predecessor.sliceMap,
      createResources("resource0", "resource1"),
      loadMap,
      Some(sizeMap),
      ConfigTestUtils.ZERO_PENALTY_CHURN_CONFIG
    )
    mutableAssignment.lockReplicaCounts()
    mutableAssignment.enableSizeLimit(maxDesiredLoad, maxDesiredSize)
    mutableAssignment.forTest.checkInvariants()

    assert(getResourceState(mutableAssignment, "resource0").getEffectiveHeat == maxDesiredLoad)
    assert(getResourceState(mutableAssignment, "resource1").getEffectiveHeat == 30)
    assert(mutableAssignment.hottestResourceState.resource == toSquid("resource0"))
    val zeroSizeSlice: mutableAssignment.MutableSliceAssignment =
      mutableAssignment.sliceAssignmentsIterator.find {
        (_: mutableAssignment.MutableSliceAssignment).slice == 0x4000000000000000L -- ∞
      }.get
    assert(zeroSizeSlice.rawHeatPerReplica == 30)
    assert(zeroSizeSlice.dominantMetric == MutableAssignment.Metric.Load)
  }

  test("Replica counts can be locked, after which heat is available") {
    // Test plan: Verify the two stages of MutableAssignment: before replica counts are locked,
    // replica counts may change (maintaining the total target size) but heat is unavailable;
    // after, heat is available but replica counts may not change. Do this by exercising the
    // guarded methods before and after calling `lockReplicaCounts`.
    val clock = new FakeTypedClock
    val generation: Generation = SliceTestUtils.createLooseGeneration(clock.instant().toEpochMilli)
    val predecessor: Assignment = createAssignment(
      generation,
      assignerServiceInfoOpt = None,
      ("" -- 10) @@ generation -> Seq("resource0"),
      (10 -- 20) @@ generation -> Seq("resource0", "resource1"),
      (20 -- ∞) @@ generation -> Seq("resource1")
    )
    val sizeMap: SizeMap = SizeMap.newBuilder().putSize(SizeMap.Entry(Slice.FULL, 100)).build()
    val mutableAssignment = new MutableAssignment(
      clock.instant(),
      predecessor.sliceMap,
      createResources("resource0", "resource1"),
      LoadMap.UNIFORM_LOAD_MAP,
      Some(sizeMap),
      ConfigTestUtils.ZERO_PENALTY_CHURN_CONFIG
    )
    val slices: Vector[mutableAssignment.MutableSliceAssignment] =
      mutableAssignment.sliceAssignmentsIterator.toVector
    val resource0: mutableAssignment.ResourceState =
      getResourceState(mutableAssignment, "resource0")

    // Before locking: replica counts may change, maintaining the total target size, but heat
    // is unavailable.
    val totalSizeBefore: Double = mutableAssignment.currentTotalTargetSize
    slices(0).adjustReplicas(2)
    mutableAssignment.forTest.checkInvariants()
    assert(
      Math.abs(mutableAssignment.currentTotalTargetSize - totalSizeBefore - slices(0).rawSize) <
      1e-6
    )
    slices(0).adjustReplicas(1)
    assertThrow[IllegalStateException]("only available once replica counts are locked") {
      slices(0).rawHeatPerReplica
    }
    assertThrow[IllegalStateException]("only available once replica counts are locked") {
      resource0.getEffectiveHeat
    }
    assertThrow[IllegalStateException]("only available once replica counts are locked") {
      mutableAssignment.enableSizeLimit(maxDesiredLoad = 1, maxDesiredSize = 1)
    }

    // After locking: heat is available, but replica counts may not change.
    mutableAssignment.lockReplicaCounts()
    assert(resource0.getEffectiveHeat == resource0.getEffectiveLoad)
    slices(0).adjustReplicas(1) // No change is allowed.
    assertThrow[IllegalStateException]("Replica counts are locked") {
      slices(0).adjustReplicas(2)
    }
    // `slices(0)` has one replica and its successor has two.
    assertThrow[IllegalStateException]("Replica counts are locked") {
      slices(0).mergeWithSuccessor(numReplicas = 1)
    }
    assertThrow[IllegalStateException]("already locked") {
      mutableAssignment.lockReplicaCounts()
    }
  }
}
