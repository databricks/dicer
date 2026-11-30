package com.databricks.caching.util

import java.lang.Integer

import com.databricks.testing.DatabricksTest

class ComparisonTestUtilsSuite extends DatabricksTest {

  /** Orders keys by the value used in equality. */
  private case class Key(value: Int) extends Ordered[Key] {
    override def compare(that: Key): Int = Integer.compare(value, that.value)
  }

  /** Deliberately separates equal keys using a field excluded from equality. */
  private case class RankedKey(value: Int)(val rank: Int) extends Ordered[RankedKey] {
    override def compare(that: RankedKey): Int = Integer.compare(rank, that.rank)
  }

  test("Comparison helpers accept sorted distinct samples and empty samples") {
    // Test plan: Verify that both helpers accept sorted distinct keys and empty samples.
    val sorted: IndexedSeq[Key] = Vector(Key(Int.MinValue), Key(0), Key(Int.MaxValue))
    TestUtils.checkComparisons(sorted)
    TestUtils.checkComparer(sorted, (a: Key, b: Key) => a.compare(b))
    TestUtils.checkComparisons(Vector.empty[Key])
    TestUtils.checkComparer(Vector.empty[Int], Integer.compare)
  }

  test("Grouped comparison helpers accept separate equal instances") {
    // Test plan: Verify that both grouped helpers accept equal instances within ordered groups,
    // including a single group and no groups. Verify that hash collisions do not affect comparison.
    val groups: IndexedSeq[Seq[Key]] = Vector(Seq(Key(0), Key(0)), Seq(Key(1), Key(1)))
    for (sample: IndexedSeq[Seq[Key]] <- Seq(
        groups,
        Vector(Seq(Key(0), Key(0))),
        Vector(Seq(Key(0))),
        Vector.empty
      )) {
      TestUtils.checkComparisonGroups(sample)
      TestUtils.checkComparerGroups(sample, (a: Key, b: Key) => a.compare(b))
    }
    TestUtils.checkComparerGroups(
      Vector(Seq("Aa"), Seq("BB"), Seq("a", new String(Array('a')))),
      (a: String, b: String) => a.compareTo(b)
    )
  }

  test("Flat comparison helpers reject equal instances") {
    // Test plan: Verify that flat input requires distinct elements.
    val keys = Vector(Key(0), Key(0))
    assertThrows[AssertionError] {
      TestUtils.checkComparisons(keys)
    }
    assertThrows[AssertionError] {
      TestUtils.checkComparer(keys, (a: Key, b: Key) => a.compare(b))
    }
  }

  test("Grouped comparison helpers reject incorrect equality groups") {
    // Test plan: Verify that both helpers reject unequal values in one group and equal values
    // in different groups, even when comparison agrees with the supplied equality implementation.
    for (groups: IndexedSeq[Seq[Key]] <- Seq(
        Vector(Seq(Key(0), Key(1))),
        Vector(Seq(Key(0)), Seq(Key(0)))
      )) {
      assertThrows[AssertionError] {
        TestUtils.checkComparisonGroups(groups)
      }
      assertThrows[AssertionError] {
        TestUtils.checkComparerGroups(groups, (a: Key, b: Key) => a.compare(b))
      }
    }
  }

  test("Grouped comparison helpers reject empty groups") {
    // Test plan: Verify that both helpers reject a group with no samples.
    val groups: IndexedSeq[Seq[Key]] = Vector(Seq.empty[Key])
    assertThrows[IllegalArgumentException] {
      TestUtils.checkComparisonGroups(groups)
    }
    assertThrows[IllegalArgumentException] {
      TestUtils.checkComparerGroups(groups, (a: Key, b: Key) => a.compare(b))
    }
  }

  test("Comparison helpers reject incorrect order") {
    // Test plan: Verify that both helpers reject input inconsistent with the comparison order.
    // Verify that checkComparer rejects a cyclic comparison.
    val sorted = Vector(Key(0), Key(1))
    assertThrows[AssertionError] {
      TestUtils.checkComparisons(sorted.reverse)
    }
    assertThrows[AssertionError] {
      TestUtils.checkComparer(sorted.reverse, (a: Key, b: Key) => a.compare(b))
    }
    assertThrows[AssertionError] {
      TestUtils.checkComparer(
        Vector(0, 1, 2),
        (a: Int, b: Int) => if (a == b) 0 else if ((a + 1) % 3 == b) -1 else 1
      )
    }
  }

  test("Comparison helpers reject comparisons that separate equal instances") {
    // Test plan: Verify that both helpers reject nonzero comparisons between equal keys.
    val keys = Vector(RankedKey(1)(0), RankedKey(1)(1))
    assertThrows[AssertionError] {
      TestUtils.checkComparisonGroups(Vector(keys))
    }
    assertThrows[AssertionError] {
      TestUtils.checkComparerGroups(Vector(keys), (a: RankedKey, b: RankedKey) => a.compare(b))
    }
  }

  test("Comparisons reject zero for unequal keys") {
    // Test plan: Verify that both helpers reject zero comparisons between unequal keys,
    // whether caused by hash collisions or fields omitted from comparison.
    assertThrows[AssertionError] {
      TestUtils.checkComparer(
        Vector("Aa", "BB"),
        (a: String, b: String) => Integer.compare(a.hashCode, b.hashCode)
      )
    }
    assertThrows[AssertionError] {
      TestUtils.checkComparisons(Vector(RankedKey(1)(0), RankedKey(2)(0)))
    }
  }
}
