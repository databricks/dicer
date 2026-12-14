package com.databricks.dicer.common

import com.databricks.api.proto.dicer.common.DiffAssignmentP
import com.databricks.caching.util.TestUtils.{
  assertThrow,
  getAllVariantsOfEnumLikeTrait,
  loadTestData
}
import com.databricks.dicer.common.Assignment.DiffUnused
import com.databricks.dicer.common.testing.SliceTestUtils.{
  GenerationIncarnationFluent,
  LowInclusiveLongFluent,
  LowInclusiveStringFluent,
  SliceAssignmentSliceFluent,
  createAssignment,
  createLooseGeneration,
  createTestSquid,
  fp,
  identityKey,
  parseSimpleDiffAssignment,
  toSliceKey,
  toSquid,
  `∞`
}
import com.databricks.dicer.external.SliceKey
import com.databricks.dicer.friend.Squid
import com.databricks.testing.DatabricksTest
import com.databricks.dicer.common.test.AssignmentTestDataP
import com.databricks.dicer.common.test.AssignmentTestDataP.DiffUnusedP.DIFF_UNUSED_P_UNSPECIFIED
import com.databricks.dicer.common.test.AssignmentTestDataP.{
  AssignedResourcesTestCaseP,
  DiffUnusedP,
  FromDiffFailureTestCaseP,
  FromDiffWithLooseIncarnationDataP,
  GetAssignedSliceAssignmentsTestCaseP,
  GetSliceSetForResourceTestCaseP,
  IsAssignedKeyTestCaseP,
  ToDiffWithHigherDiffGenerationTestCaseP
}
import com.databricks.dicer.common.test.SimpleDiffAssignmentP
import com.databricks.dicer.common.test.SimpleDiffAssignmentP.SimpleSliceAssignmentP
import com.databricks.api.proto.dicer.friend.SliceP

/** Tests for [[Assignment]]: diffs, proto round-tripping, validation and key lookups. */
class AssignmentSuite extends DatabricksTest {

  /** Shared, language-neutral test data for [[Assignment]], from assignment_test_data.textproto. */
  private val TEST_DATA: AssignmentTestDataP =
    loadTestData[AssignmentTestDataP]("dicer/common/test/data/assignment_test_data.textproto")

  /**
   * A wrapper around [[parseSimpleDiffAssignment]] that converts the diff assignment to
   * an actual assignment.
   */
  private def parseSimpleAssignment(assignment: SimpleDiffAssignmentP): Assignment = {
    Assignment
      .fromDiff(
        knownAssignmentOpt = None,
        parseSimpleDiffAssignment(assignment)
      )
      .left
      .toOption
      .get
  }

  test("Assignment round-tripping with full diff") {
    // Test plan: Verify that an Assignment can be converted to a DiffAssignmentP and
    // back without loss in fidelity, where the diff is a full diff.

    // Converts `Assignment` to a [[DiffAssignment]] and then to a [[DiffAssignmentP]],
    // and reconstructed the [[DiffAssignment]] and [[Assignment]] back from the
    // protobuf message. Asserts that the re-constructed [[Assignment]] and
    // [[DiffAssignment]] have the same values as before.
    def testRoundTrip(assignment: Assignment): Unit = {
      // Check round-tripping via proto.
      val diffAssignment: DiffAssignment =
        assignment.toDiff(diffGeneration = Generation.EMPTY)
      val diffAssignmentP: DiffAssignmentP = diffAssignment.toProto
      val diffAssignmentFromProto = DiffAssignment.fromProto(diffAssignmentP)
      val assignmentAfterRoundTrip: Either[Assignment, DiffUnused] =
        Assignment.fromDiff(knownAssignmentOpt = None, diffAssignmentFromProto)

      assert(assignmentAfterRoundTrip == Left(assignment))
      assert(diffAssignmentFromProto == diffAssignment)
      assert(diffAssignmentFromProto.toProto == diffAssignmentP)
    }

    for (testCase: SimpleDiffAssignmentP <- TEST_DATA.fullDiffRoundTripTestCases) {
      val assignment: Assignment = parseSimpleAssignment(testCase)
      testRoundTrip(assignment)
    }
  }

  test("Assignment round-tripping with partial diff") {
    // Test plan: Verify that an Assignment can be converted to a
    // DiffAssignmentP and back without loss in fidelity, where the diff is a partial diff.

    def testRoundTripWithDiff(knownAssignment: Assignment, assignment: Assignment): Unit = {
      if (knownAssignment.generation < assignment.generation) {
        // If `knownAssignment` has less generation than `assignment`, asserts that `assignment` can
        // be serialized and de-serialized correctly based on the difference with `knownAssignment`.

        // Test round-trip via diff.
        val diffAssignment: DiffAssignment =
          assignment.toDiff(diffGeneration = knownAssignment.generation)
        val assignmentAfterDiffRoundTrip: Either[Assignment, DiffUnused] =
          Assignment.fromDiff(Some(knownAssignment), diffAssignment)
        assert(assignmentAfterDiffRoundTrip == Left(assignment))

        // Test round-trip via diff proto.
        val diffAssignmentP: DiffAssignmentP = diffAssignment.toProto
        val diffAssignmentFromProto = DiffAssignment.fromProto(diffAssignmentP)
        val assignmentAfterProtoRoundTrip: Either[Assignment, DiffUnused] =
          Assignment.fromDiff(Some(knownAssignment), diffAssignmentFromProto)
        assert(assignmentAfterProtoRoundTrip == Left(assignment))
      } else {
        // When the known assignment has a generation greater than or equal to that of the diff
        // assignment, `fromDiff` should report that the diff is unused and report the
        // difference in generation.
        val diff: DiffAssignment = assignment.toDiff(Generation.EMPTY)
        val roundtrip: Either[Assignment, DiffUnused] =
          Assignment.fromDiff(Some(knownAssignment), diff)

        val expectedReason: DiffUnused =
          if (knownAssignment.generation == assignment.generation) DiffUnused.DIFF_MATCHES_KNOWN
          else DiffUnused.TOO_STALE_DIFF
        assert(roundtrip == Right(expectedReason))
      }
    }

    val testAssignments: Seq[Assignment] =
      TEST_DATA.partialDiffRoundTripTestAssignments.map(parseSimpleAssignment)

    // Test round-trips for every 2 combination of the test assignments.
    for (knownAssignment: Assignment <- testAssignments) {
      for (assignment: Assignment <- testAssignments) {
        testRoundTripWithDiff(knownAssignment, assignment)
      }
    }
  }

  test("Assignment fromDiff loose incarnation") {
    // Test plan: Verify that Assignment.fromDiff works correctly in an unusual case
    // that arises when the supplier of the diffs believes that an assignment is in a non-loose
    // incarnation but the recipient believes that it is loose. The recipient can accept the diff,
    // but only if it contains all Slices. See <internal bug> for motivation of this scenario.

    val testData: FromDiffWithLooseIncarnationDataP = TEST_DATA.getFromDiffWithLooseIncarnationData
    for (looseIncarnation: Long <- testData.looseIncarnations) {
      // Sets the incarnation in all generations within the given assignment proto to
      // `looseIncarnation`.
      def populateIncarnation(assignment: SimpleDiffAssignmentP): SimpleDiffAssignmentP = {
        assignment
          .withGeneration(assignment.getGeneration.withIncarnation(looseIncarnation))
          .withSliceAssignments(assignment.sliceAssignments.map {
            sliceAssignment: SimpleSliceAssignmentP =>
              sliceAssignment.withGeneration(
                sliceAssignment.getGeneration.withIncarnation(looseIncarnation)
              )
          })
      }

      // Define an initial assignment.
      val initialAssignment: Assignment = parseSimpleAssignment(
        populateIncarnation(testData.getInitialAssignment)
      )

      // Define a successor assignment.
      val nextAssignment: Assignment =
        parseSimpleAssignment(populateIncarnation(testData.getNextAssignment))

      // Simulate an assignment supplier that believes the assignment is non-loose and would
      // produce an actual diff by modifying the resulting proto (which doesn't resemble a diff
      // because it does not define the `diff_generation` field) to resemble a diff (by setting a
      // `diff_generation` field).
      val diffProto: DiffAssignmentP = nextAssignment.toDiff(initialAssignment.generation).toProto
      assert(diffProto.diffGeneration.isEmpty)
      val hackedDiffProto: DiffAssignmentP =
        diffProto.withDiffGeneration(initialAssignment.generation.toProto)

      // Now attempt to round trip, using both the original diff proto and the modified diff
      // proto.
      val roundtrip: Either[Assignment, DiffUnused] =
        Assignment.fromDiff(
          Some(initialAssignment),
          DiffAssignment.fromProto(diffProto)
        )
      val modifiedRoundtrip: Either[Assignment, DiffUnused] =
        Assignment.fromDiff(
          Some(initialAssignment),
          DiffAssignment.fromProto(hackedDiffProto)
        )
      assert(roundtrip == Left(nextAssignment))
      assert(modifiedRoundtrip == Left(nextAssignment))
    }
  }

  test("Assignment fromDiff failure") {
    // Test plan: Verify that Assignment.fromDiff returns the expected DiffUnused reason (e.g.
    // INCONSISTENCY or TOO_STALE_DIFF) when a diff cannot be applied. Do this by parsing the known
    // and diff assignments of each shared failure test case and comparing the result with the
    // case's expected reason.

    for (testCase: FromDiffFailureTestCaseP <- TEST_DATA.fromDiffFailureTestCases) {
      val knownAssignmentOpt: Option[Assignment] =
        testCase.knownAssignment.map(parseSimpleAssignment)
      val diff: DiffAssignment = parseSimpleDiffAssignment(testCase.getDiff)
      val expectedDiffUnused: DiffUnused = testCase.getExpectedDiffUnused match {
        case DiffUnusedP.INCONSISTENCY => DiffUnused.INCONSISTENCY
        case DiffUnusedP.TOO_STALE_DIFF => DiffUnused.TOO_STALE_DIFF
        case DiffUnusedP.DIFF_MATCHES_KNOWN => DiffUnused.DIFF_MATCHES_KNOWN
        case DiffUnusedP.NO_KNOWN => DiffUnused.NO_KNOWN
        case DiffUnusedP.TOO_STALE_KNOWN => DiffUnused.TOO_STALE_KNOWN
        case DIFF_UNUSED_P_UNSPECIFIED =>
          throw new IllegalArgumentException("Invalid DiffUnusedP")
      }
      assert(Assignment.fromDiff(knownAssignmentOpt, diff) == Right(expectedDiffUnused))
    }
  }

  test("Assignment fromDiff rejects gaps that do not cover whole known Slices") {
    // Test plan: Verify that Assignment.fromDiff reports INCONSISTENCY, rather than throwing,
    // for a partial diff whose gaps do not line up with the Slices of the known assignment, and
    // that a diff whose gaps are exactly known Slices still merges. Do this by building newer
    // assignments whose Slice boundaries differ from the known assignment's inside a Slice left
    // unchanged since the diff generation, taking their diffs against the known generation, and
    // checking fromDiff's result for each.
    val knownAssignment: Assignment = createAssignment(
      2 ## 42,
      assignerServiceInfoOpt = None,
      ("" -- "Kili") @@ (2 ## 40) -> Seq("pod0"),
      ("Kili" -- ∞) @@ (2 ## 40) -> Seq("pod1")
    )
    val misalignedAssignments: Seq[(String, Assignment)] = Seq(
      "gap ends inside a known Slice" -> createAssignment(
        2 ## 47,
        assignerServiceInfoOpt = None,
        ("" -- "Fili") @@ (2 ## 40) -> Seq("pod0"),
        ("Fili" -- ∞) @@ (2 ## 47) -> Seq("pod2")
      ),
      "gap starts inside a known Slice" -> createAssignment(
        2 ## 47,
        assignerServiceInfoOpt = None,
        ("" -- "Fili") @@ (2 ## 47) -> Seq("pod2"),
        ("Fili" -- ∞) @@ (2 ## 40) -> Seq("pod1")
      ),
      "gap spans a known Slice boundary" -> createAssignment(
        2 ## 47,
        assignerServiceInfoOpt = None,
        ("" -- "Fili") @@ (2 ## 47) -> Seq("pod2"),
        ("Fili" -- "Nori") @@ (2 ## 40) -> Seq("pod0"),
        ("Nori" -- ∞) @@ (2 ## 47) -> Seq("pod2")
      )
    )
    for (entry <- misalignedAssignments) {
      val (description, newerAssignment): (String, Assignment) = entry
      withClue(description) {
        val diff: DiffAssignment = newerAssignment.toDiff(knownAssignment.generation)
        assert(Assignment.fromDiff(Some(knownAssignment), diff) == Right(DiffUnused.INCONSISTENCY))
      }
    }

    // A diff whose only gap is an unchanged known Slice merges into the newer assignment.
    val alignedAssignment: Assignment = createAssignment(
      2 ## 47,
      assignerServiceInfoOpt = None,
      ("" -- "Kili") @@ (2 ## 40) -> Seq("pod0"),
      ("Kili" -- ∞) @@ (2 ## 47) -> Seq("pod2")
    )
    val alignedDiff: DiffAssignment = alignedAssignment.toDiff(knownAssignment.generation)
    assert(Assignment.fromDiff(Some(knownAssignment), alignedDiff) == Left(alignedAssignment))
  }

  test("Assignment.toDiff higher diff generation") {
    // Test plan: Verify that Assignment.toDiff fails when the diff generation is
    // higher than assignment generation.

    val testCase: ToDiffWithHigherDiffGenerationTestCaseP =
      TEST_DATA.getToDiffWithHigherDiffGenerationTestCase
    val assignment: Assignment =
      parseSimpleAssignment(testCase.getAssignment)
    val diffGeneration: Generation = Generation.fromProto(testCase.getDiffGeneration)

    assertThrow[IllegalArgumentException](testCase.getExpectedError) {
      assignment.toDiff(diffGeneration = diffGeneration)
    }
  }

  test("Assignment.speculativeDiffSizeBytes for loose incarnations") {
    // Test plan: For a loose incarnation, toDiff emits a full assignment, but
    // speculativeDiffSizeBytes measures the smaller partial diff Dicer would distribute if loose
    // diffs were allowed. Build a loose assignment at generation 50 whose first Slice is unchanged
    // since 20 and whose second Slice changed at 50, and confirm the speculative diff against
    // generation 20 is smaller than the full assignment toDiff emits for the same generation, and
    // smaller than the speculative diff against an empty source generation (which includes every
    // Slice).
    val assignment: Assignment = createAssignment(
      50,
      assignerServiceInfoOpt = None,
      ("" -- 0) @@ 20 -> Seq("pod0"),
      (0 -- ∞) @@ 50 -> Seq("pod1")
    )

    assert(
      assignment.speculativeDiffSizeBytes(createLooseGeneration(20)) <
      assignment.toDiff(createLooseGeneration(20)).toProto.serializedSize
    )
    assert(
      assignment.speculativeDiffSizeBytes(createLooseGeneration(20)) <
      assignment.speculativeDiffSizeBytes(Generation.EMPTY)
    )
  }

  test("Assignment.speculativeDiffSizeBytes matches toDiff for non-loose incarnations") {
    // Test plan: Verify that for a non-loose incarnation (where toDiff already emits partial
    // diffs), speculativeDiffSizeBytes equals the serialized size of the real toDiff, confirming
    // the two share the same diff computation. Build a non-loose assignment at 2##50 whose first
    // Slice is unchanged since 2##20.
    val assignment: Assignment = createAssignment(
      2 ## 50,
      assignerServiceInfoOpt = None,
      ("" -- 0) @@ (2 ## 20) -> Seq("pod0"),
      (0 -- ∞) @@ (2 ## 50) -> Seq("pod1")
    )
    val sourceGeneration: Generation = 2 ## 20
    assertResult(assignment.toDiff(sourceGeneration).toProto.serializedSize)(
      assignment.speculativeDiffSizeBytes(sourceGeneration)
    )
  }

  test("Assignment.assignedResources shared test data") {
    // Test plan: Verify that assignedResources returns the expected values for shared test-data
    // assignments.
    for (testCase: AssignedResourcesTestCaseP <- TEST_DATA.assignedResourcesTestCases) {
      val assignment: Assignment = parseSimpleAssignment(testCase.getAssignment)
      val expectedAssignedResources: Set[Squid] = testCase.expectedAssignedResources.map {
        uri: String =>
          createTestSquid(uri)
      }.toSet
      assert(assignment.assignedResources == expectedAssignedResources)
    }
  }

  test("Assignment isAssignedKey") {
    // Test plan: Verify `isAssignedKey` returns correct results for Assignment.

    for (testCase: IsAssignedKeyTestCaseP <- TEST_DATA.isAssignedKeyTestCases) {
      val assignment: Assignment =
        parseSimpleAssignment(testCase.getAssignment)

      for (call: IsAssignedKeyTestCaseP.CallP <- testCase.calls) {
        val sliceKey: SliceKey = identityKey(call.getSliceKey)
        val resource: Squid = createTestSquid(call.getResource, call.getResourceCreationTimeOffset)
        assert(assignment.isAssignedKey(sliceKey, resource) == call.getExpectedResult)
      }
    }
  }

  test("Assignment getSliceSetForResource") {
    // Test plan: Verify that getSliceSetForResource returns the expected values for various
    // assignments and resources.

    for (testCase: GetSliceSetForResourceTestCaseP <- TEST_DATA.getSliceSetForResourceTestCases) {
      val assignment: Assignment =
        parseSimpleAssignment(testCase.getAssignment)
      for (call: GetSliceSetForResourceTestCaseP.CallP <- testCase.calls) {
        val resource: Squid = createTestSquid(call.getResource, call.getResourceCreationTimeOffset)
        val expectedAssignedSlices: SliceSetImpl = SliceSetImpl(
          call.expectedSlices.map((slice: SliceP) => SliceHelper.fromProto(slice))
        )
        assert(assignment.getSliceSetForResource(resource) == expectedAssignedSlices)
      }
    }
  }

  test("Assignment.getAssignedSliceAssignments") {
    // Test plan: Verify that Assignment.getAssignedSliceAssignments returns the
    // expected values for various assignments and resources.

    for (testCase <- TEST_DATA.getAssignedSliceAssignmentsTestCases) {
      // Create the input assignment by parsing the test proto data.
      val assignment: Assignment = createAssignment(
        generation = Generation.fromProto(testCase.getAssignment.getGeneration),
        assignerServiceInfoOpt = None,
        entries = testCase.getAssignment.sliceAssignments.map((proto: SimpleSliceAssignmentP) => {
          val sliceWithResources: SliceWithResources = SliceWithResources(
            slice = SliceHelper.fromProto(proto.getSlice),
            resources = proto.resources.map(createTestSquid(_)).toSet
          )
          SliceAssignment(
            sliceWithResources,
            Generation.fromProto(proto.getGeneration),
            subsliceAnnotationsByResource = Map.empty,
            primaryRateLoadOpt = proto.primaryRateLoadOpt
          )
        })
      )

      for (call: GetAssignedSliceAssignmentsTestCaseP.CallP <- testCase.calls) {
        val resource: Squid = createTestSquid(call.getResource)

        val expectedSliceAssignments: Vector[SliceAssignment] =
          call.expectedSliceAssignments.map { proto =>
            val generation: Generation = Generation.fromProto(proto.getGeneration)
            val sliceWithResources = SliceWithResources(
              slice = SliceHelper.fromProto(proto.getSlice),
              resources = proto.resources.map(createTestSquid(_)).toSet
            )
            val primaryRateLoad: Double = proto.getPrimaryRateLoadOpt

            SliceAssignment(
              sliceWithResources,
              generation,
              subsliceAnnotationsByResource = Map.empty,
              primaryRateLoadOpt = Some(primaryRateLoad)
            )
          }.toVector

        val actualSliceAssignments: Vector[SliceAssignment] =
          assignment.getAssignedSliceAssignments(resource)

        // Compare assignments - note that order matters for this method
        assert(
          actualSliceAssignments == expectedSliceAssignments,
          s"For resource ${call.getResource} -- " +
          s"expected: $expectedSliceAssignments, got: $actualSliceAssignments"
        )
      }
    }
  }

  test("Some edge case assignments") {
    // Test plan: Create some assignments, e.g., full range, no SliceMap and check that the
    // assignment and SliceMap are the same. Perform some lookups as well.

    // Full range.
    val assignment: Assignment = createAssignment(
      35 ## 64,
      assignerServiceInfoOpt = None,
      ("" -- ∞) @@ (35 ## 54) -> Seq("Pod4")
    )
    // Check some keys.
    val emptyKeyResources: Set[Squid] = assignment.sliceMap.lookUp(SliceKey.MIN).resourcesSet
    assert(emptyKeyResources == assignment.sliceAssignments.head.resourcesSet)
    val gandalfResources: Set[Squid] = assignment.sliceMap.lookUp(fp("Gandalf")).resourcesSet
    assert(gandalfResources == assignment.sliceAssignments.head.resourcesSet)
  }

  test("Assignment rejects invalid assignments") {
    // Test plan: Verify that `Assignment` rejects invalid assignments. Verify this by
    // creating an assignment with an empty generation number and checking that the constructor
    // throws an exception.

    // Empty generation number.
    assertThrow[IllegalArgumentException]("Assignment must have non-empty generation.") {
      createAssignment(
        generation = Generation.EMPTY,
        assignerServiceInfoOpt = None,
        ("" -- ∞) @@ 1 -> Seq("pod0")
      )
    }
  }

  test("DiffUnused.values contains all sealed trait variants") {
    // Test plan: Verify that DiffUnused.values stays in sync with the sealed trait. Use
    // reflection to enumerate every case object extending DiffUnused and assert that
    // values contains exactly that set, so a newly added case object that someone forgets
    // to register in values will fail this test.
    assert(DiffUnused.values.toSet == getAllVariantsOfEnumLikeTrait[DiffUnused])
  }
}
