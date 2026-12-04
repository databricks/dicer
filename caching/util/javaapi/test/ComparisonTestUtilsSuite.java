package com.databricks.caching.util.javaapi;

import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.math.BigDecimal;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import org.junit.jupiter.api.Test;

/** Checks acceptance and rejection of comparison samples. */
public class ComparisonTestUtilsSuite {
  /** Deliberately separates equal keys using a field excluded from equality. */
  private static final class RankedKey implements Comparable<RankedKey> {
    private final int value;
    private final int rank;

    private RankedKey(int value, int rank) {
      this.value = value;
      this.rank = rank;
    }

    @Override
    public int compareTo(RankedKey that) {
      return Integer.compare(rank, that.rank);
    }

    @Override
    public boolean equals(Object other) {
      return other instanceof RankedKey && value == ((RankedKey) other).value;
    }

    @Override
    public int hashCode() {
      return Integer.hashCode(value);
    }
  }

  @Test
  public void acceptsSortedDistinctAndEmptySamples() {
    // Test plan: Verify that the helper accepts sorted distinct keys and empty samples.
    TestUtils.checkComparisons(Arrays.asList(Integer.MIN_VALUE, 0, Integer.MAX_VALUE));
    TestUtils.checkComparisons(Collections.<String>emptyList());
  }

  @Test
  public void acceptsSeparateEqualInstances() {
    // Test plan: Verify that the grouped helper accepts equal instances within ordered groups,
    // including a single group and no groups. Verify that hash collisions do not affect comparison.
    TestUtils.checkComparisonGroups(
        List.of(
            List.of(""),
            List.of("Aa"),
            List.of("BB"),
            List.of("a", new String(new char[] {'a'})),
            List.of("z")));
    TestUtils.checkComparisonGroups(List.of(List.of("a", new String(new char[] {'a'}))));
    TestUtils.checkComparisonGroups(List.of(List.of("a")));
    TestUtils.<String>checkComparisonGroups(List.of());
  }

  @Test
  public void rejectsEqualInstancesInFlatInput() {
    // Test plan: Verify that flat input requires distinct elements.
    assertThatThrownBy(() -> TestUtils.checkComparisons(List.of(0, 0)))
        .isInstanceOf(AssertionError.class);
  }

  @Test
  public void rejectsIncorrectEqualityGroups() {
    // Test plan: Verify that the helper rejects unequal values in one group and equal values
    // in different groups, even when comparison agrees with the supplied equality implementation.
    for (List<List<Integer>> groups :
        List.of(List.of(List.of(0, 1)), List.of(List.of(0), List.of(0)))) {
      assertThatThrownBy(() -> TestUtils.checkComparisonGroups(groups))
          .isInstanceOf(AssertionError.class);
    }
  }

  @Test
  public void rejectsEmptyGroups() {
    // Test plan: Verify that the helper rejects a group with no samples.
    assertThatThrownBy(() -> TestUtils.<Integer>checkComparisonGroups(List.of(List.of())))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  public void rejectsIncorrectOrder() {
    // Test plan: Verify that the helper rejects input inconsistent with the comparison order.
    assertThatThrownBy(() -> TestUtils.checkComparisons(Arrays.asList(1, 0)))
        .isInstanceOf(AssertionError.class);
  }

  @Test
  public void rejectsNonzeroForEqualKeys() {
    // Test plan: Verify that the helper rejects nonzero comparisons between equal keys.
    assertThatThrownBy(
            () ->
                TestUtils.checkComparisonGroups(
                    List.of(List.of(new RankedKey(1, 0), new RankedKey(1, 1)))))
        .isInstanceOf(AssertionError.class);
  }

  @Test
  public void rejectsZeroForUnequalKeys() {
    // Test plan: Verify that the helper rejects zero comparisons between unequal keys.
    // BigDecimal compares numerically, but equality also distinguishes scale.
    assertThatThrownBy(
            () ->
                TestUtils.checkComparisons(
                    Arrays.asList(new BigDecimal("1.0"), new BigDecimal("1.00"))))
        .isInstanceOf(AssertionError.class);
  }
}
