package com.databricks.dicer.common

import scala.util.Random

import com.databricks.caching.util.TestUtils.assertApproxEqual
import com.databricks.dicer.assigner.ProposedSliceAssignment
import com.databricks.dicer.assigner.algorithm.LoadMap
import com.databricks.dicer.common.testing.{SliceTestUtils}
import com.databricks.dicer.common.testing.SliceTestUtils.{
  GenerationIncarnationFluent,
  LowInclusiveLongFluent,
  LowInclusiveSliceKeyFluent,
  LowInclusiveStringFluent,
  ProposedSliceAssignmentFluent,
  SliceAssignmentSliceFluent,
  createAssignment,
  createLooseGeneration,
  createProposal,
  createProposedSliceAssignmentAssumingUniformLoad,
  createRandomLoadMap,
  createSliceAssignmentAssumingUniformLoad,
  fp,
  identityKey,
  toProposedAssignmentEntry,
  toSliceKey,
  toSquid,
  `∞`,
  ProposedAssignmentEntry
}
import com.databricks.dicer.external.{Slice, SliceKey}
import com.databricks.testing.DatabricksTest

class SliceTestUtilsSuite extends DatabricksTest {

  /** Checks slice coverage, total load, and density bounds in a generated load map. */
  private def assertRandomLoadMapProperties(
      loadMap: LoadMap,
      totalLoad: Double,
      numSlices: Int,
      maxToMinDensityRatio: Double): Unit = {
    val entries: Vector[LoadMap.Entry] = loadMap.sliceMap.entries
    assert(entries.size == numSlices)
    assert(entries.head.slice.lowInclusive == SliceKey.MIN)
    assert(entries.last.slice.highExclusive == ∞)
    for (entry: LoadMap.Entry <- entries) {
      assert(entry.slice.lowInclusive < entry.slice.highExclusive)
      assert(!entry.load.isNaN && !entry.load.isInfinity)
      assert(entry.load >= 0.0)
    }
    for ((left, right) <- entries.zip(entries.tail)) {
      assert(left.slice.highExclusive == right.slice.lowInclusive)
    }

    // Allow for rounding when the map adds loads from many slices.
    val tolerance: Double = math.max(1.0, totalLoad) * 1e-12
    assertApproxEqual(loadMap.getLoad(Slice.FULL), totalLoad, tolerance)
    if (totalLoad == 0.0) {
      assert(entries.forall(_.load == 0.0))
    } else {
      val densities: Vector[Double] = entries.map { entry: LoadMap.Entry =>
        entry.load / LoadMap.UNIFORM_LOAD_MAP.getLoad(entry.slice)
      }
      assert(densities.forall(density => density > 0.0 && !density.isInfinity))
      val densityRatio: Double = densities.max / densities.min
      assert(densityRatio <= maxToMinDensityRatio * (1.0 + 1e-12))
      if (maxToMinDensityRatio == 1.0) {
        for (density: Double <- densities) {
          assertApproxEqual(density, totalLoad, tolerance)
        }
      }
    }
  }

  gridTest("createRandomLoadMap preserves slices, total load, and density bounds")(
    for {
      seed <- Seq(0L, 42L)
      totalLoad <- Seq(0.0, 0.5, 100.0)
      numSlices <- Seq(1, 3, 128)
      maxToMinDensityRatio <- Seq(1.0, 1.2, 4.0)
    } yield (seed, totalLoad, numSlices, maxToMinDensityRatio)
  ) {
    case (seed, totalLoad, numSlices, maxToMinDensityRatio) =>
      // Test plan: Check the load map contract across fixed seeds and input values.
      // Check coverage, load, and density on the returned entries,
      // including zero load and one slice.
      val loadMap: LoadMap =
        createRandomLoadMap(new Random(seed), totalLoad, numSlices, maxToMinDensityRatio)
      assertRandomLoadMapProperties(loadMap, totalLoad, numSlices, maxToMinDensityRatio)
  }

  gridTest("createRandomLoadMap uses the default slice count and density ratio")(Seq(0L, 42L)) {
    seed: Long =>
      // Test plan: Omit both optional arguments and check the documented defaults.
      val loadMap: LoadMap = createRandomLoadMap(new Random(seed), totalLoad = 100.0)
      val explicitDefaults: LoadMap = createRandomLoadMap(
        new Random(seed),
        totalLoad = 100.0,
        numSlices = 128,
        maxToMinDensityRatio = 4.0
      )
      assert(loadMap == explicitDefaults)
      assertRandomLoadMapProperties(
        loadMap,
        totalLoad = 100.0,
        numSlices = 128,
        maxToMinDensityRatio = 4.0
      )
  }

  test("Slice examples") {
    // Test plan: illustrate shorthands supporting the creation of `Slice` instances and validate
    // they have the expected expansions.
    assert(
      ("" -- "b")
      == Slice(SliceKey.MIN, identityKey("b"))
    )
    assert(
      ("a" -- "b")
      == Slice(identityKey("a"), identityKey("b"))
    )
    assert(
      ("a" -- ∞)
      == Slice.atLeast(identityKey("a"))
    )
    assert(
      (fp("Fili") -- fp("Kili"))
      == Slice(fp("Fili"), fp("Kili"))
    )
  }

  test("Generation example") {
    // Test plan: illustrate shorthands supporting the creation of `Generation` instances and
    // validate they have the expected expansions.
    assert(
      42 ## 47
      == Generation(Incarnation(42), 47)
    )
    assert(
      (42: Generation) == Generation(SliceTestUtils.LOOSE_INCARNATION, 42)
    )
  }

  test("ProposedSliceAssignmentexamples") {
    // Test plan: illustrate shorthands supporting the creation of `ProposedSliceAssignment`
    // instances and validate they have the expected expansions.
    assert(
      ("" -- "b") -> Seq("resource1", "resource2")
      ==
      createProposedSliceAssignmentAssumingUniformLoad(
        "" -- "b",
        Set("resource1", "resource2")
      )
    )

    assert(
      ((10 -- 20) -> Seq("pod-0")).withPrimaryRateLoad(40)
      ==
      ProposedSliceAssignment(
        10 -- 20,
        Set("pod-0"),
        primaryRateLoadOpt = Some(40)
      )
    )
  }

  test("SliceAssignment examples") {
    // Test plan: illustrate shorthands supporting the creation of `SliceAssignment` instances and
    // validate their expected long-form equivalents.
    assert(
      ("Fili" -- ∞) @@ 42 -> Seq("resource1", "resource2")
      == createSliceAssignmentAssumingUniformLoad(
        "Fili" -- ∞,
        generation = 42,
        Set("resource1", "resource2"),
        subsliceAnnotationsByResource = Map.empty
      )
    )

    assert(
      (fp("Fili") -- ∞) @@ 42 -> Seq("resource2")
      == createSliceAssignmentAssumingUniformLoad(
        fp("Fili") -- ∞,
        generation = 42,
        Set("resource2"),
        subsliceAnnotationsByResource = Map.empty
      )
    )
    assert(
      ("a" -- "b") @@ (42 ## 47) -> Seq("resource1")
      == createSliceAssignmentAssumingUniformLoad(
        "a" -- "b",
        generation = 42 ## 47,
        Set("resource1"),
        subsliceAnnotationsByResource = Map.empty
      )
    )
  }

  test("SliceMap[ProposedSliceAssignment] examples") {
    // Test plan: illustrate `createProposal` helper and document the expected expansion of various
    // shorthand notations for proposed (Slice) assignments.
    assert(
      createProposal(
        ("" -- 42) -> Seq("resource1"),
        ((42 -- 52) -> Seq("resource3")).subdivide(2),
        (52 -- ∞) -> Seq("resource2", "resource3")
      )
      == ProposedSliceAssignment.createSliceMap(
        Vector(
          createProposedSliceAssignmentAssumingUniformLoad(
            Slice(SliceKey.MIN, toSliceKey(42)),
            Set("resource1")
          ),
          createProposedSliceAssignmentAssumingUniformLoad(
            Slice(toSliceKey(42), toSliceKey(47)),
            Set("resource3")
          ),
          createProposedSliceAssignmentAssumingUniformLoad(
            Slice(toSliceKey(47), toSliceKey(52)),
            Set("resource3")
          ),
          createProposedSliceAssignmentAssumingUniformLoad(
            Slice.atLeast(toSliceKey(52)),
            Set("resource2", "resource3")
          )
        )
      )
    )
  }

  test("ProposedSliceAssignment subdivide example") {
    // Test plan: illustrate `subdivide` helper and test expected longform equivalents.

    // Example 1: with load
    {
      val sliceAssignment: ProposedSliceAssignment =
        (("" -- 9) -> Seq("resource0")).withPrimaryRateLoad(9)
      val subdividedSliceAssignment: SliceTestUtils.ProposedAssignmentEntry.Subdivided =
        sliceAssignment.subdivide(3)
      assert(
        subdividedSliceAssignment.toSliceAssignments == Seq(
          (("" -- 3) -> Seq("resource0")).withPrimaryRateLoad(3),
          ((3 -- 6) -> Seq("resource0")).withPrimaryRateLoad(3),
          ((6 -- 9) -> Seq("resource0")).withPrimaryRateLoad(3)
        )
      )
    }
    // Example 2: without load
    {
      val sliceAssignment: ProposedSliceAssignment = (256 -- 512) -> Seq("resource0")
      val subdividedSliceAssignment: ProposedAssignmentEntry.Subdivided =
        sliceAssignment.subdivide(4)
      assert(
        subdividedSliceAssignment.toSliceAssignments == Seq(
          (256 -- 320) -> Seq("resource0"),
          (320 -- 384) -> Seq("resource0"),
          (384 -- 448) -> Seq("resource0"),
          (448 -- 512) -> Seq("resource0")
        )
      )
    }
    // Example 3: with load per slice
    {
      val sliceAssignment: ProposedSliceAssignment = ("" -- 9) -> Seq("resource0")
      val subdividedSliceAssignment: ProposedAssignmentEntry.Subdivided =
        sliceAssignment.subdivide(3, primaryRateLoadPerSlice = 10)
      assert(
        subdividedSliceAssignment.toSliceAssignments == Seq(
          (("" -- 3) -> Seq("resource0")).withPrimaryRateLoad(10),
          ((3 -- 6) -> Seq("resource0")).withPrimaryRateLoad(10),
          ((6 -- 9) -> Seq("resource0")).withPrimaryRateLoad(10)
        )
      )
    }
    // Example 3: with multiple resources per slice.
    {
      val sliceAssignment: ProposedSliceAssignment = ("" -- 9) -> Seq(
          "resource0",
          "resource1"
        )
      val subdividedSliceAssignment: ProposedAssignmentEntry.Subdivided =
        sliceAssignment.subdivide(3, primaryRateLoadPerSlice = 10)
      assert(
        subdividedSliceAssignment.toSliceAssignments == Seq(
          (("" -- 3) -> Seq("resource0", "resource1")).withPrimaryRateLoad(10),
          ((3 -- 6) -> Seq("resource0", "resource1")).withPrimaryRateLoad(10),
          ((6 -- 9) -> Seq("resource0", "resource1")).withPrimaryRateLoad(10)
        )
      )
    }
  }

  test("createAssignment") {
    // Test plan: illustrate use of the `createAssignment` helper and related shorthand notations
    // for Slice assignments. Validate they have the expected expansions.

    // Test case 1: sequential slice assignments.
    assert(
      createAssignment(
        42 ## 47,
        assignerServiceInfoOpt = None,
        ("" -- fp("Balin")) @@ (42 ## 47) -> Seq("resource1"),
        (fp("Balin") -- ∞) @@ (42 ## 42) -> Seq("resource2", "resource3")
      )
      == Assignment(
        isFrozen = false,
        Generation(Incarnation(42), 47),
        SliceMapHelper.ofSliceAssignments(
          Vector(
            createSliceAssignmentAssumingUniformLoad(
              Slice(SliceKey.MIN, fp("Balin")),
              Generation(Incarnation(42), 47),
              Set("resource1"),
              subsliceAnnotationsByResource = Map.empty
            ),
            createSliceAssignmentAssumingUniformLoad(
              Slice.atLeast(fp("Balin")),
              Generation(Incarnation(42), 42),
              Set("resource2", "resource3"),
              subsliceAnnotationsByResource = Map.empty
            )
          )
        ),
        assignerServiceInfoOpt = None
      )
    )

    // Test case 2: sequence of slice assignments + assigner service info.
    assert(
      createAssignment(
        42 ## 47,
        assignerServiceInfoOpt =
          Some(AssignerServiceInfo(name = "test-assigner", instanceId = "test-instance")),
        Seq(
          ("" -- fp("Balin")) @@ (42 ## 47) -> Seq("resource1"),
          (fp("Balin") -- ∞) @@ (42 ## 42) -> Seq("resource2", "resource3")
        )
      )
      == Assignment(
        isFrozen = false,
        Generation(Incarnation(42), 47),
        SliceMapHelper.ofSliceAssignments(
          Vector(
            createSliceAssignmentAssumingUniformLoad(
              Slice(SliceKey.MIN, fp("Balin")),
              Generation(Incarnation(42), 47),
              Set("resource1"),
              subsliceAnnotationsByResource = Map.empty
            ),
            createSliceAssignmentAssumingUniformLoad(
              Slice.atLeast(fp("Balin")),
              Generation(Incarnation(42), 42),
              Set("resource2", "resource3"),
              subsliceAnnotationsByResource = Map.empty
            )
          )
        ),
        Some(AssignerServiceInfo(name = "test-assigner", instanceId = "test-instance"))
      )
    )
  }
}
