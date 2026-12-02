package com.databricks.caching.util.javaapi;

import static org.assertj.core.api.Assertions.assertThat;

import com.google.protobuf.Message;
import com.google.protobuf.TextFormat;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import scala.jdk.javaapi.CollectionConverters;

/** Utility methods for Java-based tests in the caching module. */
public class TestUtils {
  private TestUtils() {}

  /**
   * Reads test data from a textproto into the provided builder. Callers should invoke {@code
   * builder.build()} after this returns to obtain the message.
   *
   * @param workspaceRelativePath The path relative to the Bazel workspace root.
   * @param builder A builder instance for the message type to populate.
   * @throws java.io.IOException if the file cannot be read.
   * @throws com.google.protobuf.TextFormat.ParseException if the textproto cannot be
   *     parsed.
   */
  public static void loadTestData(String workspaceRelativePath, Message.Builder builder)
      throws IOException {
    Path path =
        Paths.get(
            System.getenv("TEST_SRCDIR"), System.getenv("TEST_WORKSPACE"), workspaceRelativePath);
    String contents = String.join("\n", Files.readAllLines(path));
    TextFormat.merge(contents, builder);
  }

  /**
   * @see com.databricks.caching.util.TestUtils#checkEquality
   */
  public static void checkEquality(List<? extends List<?>> groups) {
    List<scala.collection.Seq<?>> scalaGroups = new ArrayList<>();
    for (List<?> group : groups) {
      scalaGroups.add(CollectionConverters.asScalaBuffer(group).toSeq());
    }
    com.databricks.caching.util.TestUtils.checkEquality(
        CollectionConverters.asScalaBuffer(scalaGroups).toSeq());
  }

  /**
   * REQUIRES: {@code sorted} is sorted in increasing order with distinct elements.
   *
   * <p>Checks equality and {@code compareTo} for every pair, including self-comparison.
   */
  public static <T extends Comparable<? super T>> void checkComparisons(List<T> sorted) {
    List<List<T>> groups = new ArrayList<>();
    for (T key : sorted) {
      groups.add(List.of(key));
    }
    checkComparisonGroups(groups);
  }

  /**
   * Checks equality and {@code compareTo} against groups in increasing order. Elements within a
   * group must be equal and compare as zero. Elements in different groups must be unequal and
   * follow the group order. Checks every pair, including self-comparison.
   *
   * @throws IllegalArgumentException if a group is empty.
   */
  public static <T extends Comparable<? super T>> void checkComparisonGroups(
      List<? extends List<T>> groups) {
    for (List<T> group : groups) {
      if (group.isEmpty()) {
        throw new IllegalArgumentException("Comparison groups must be nonempty");
      }
    }
    for (int i = 0; i < groups.size(); i++) {
      for (int j = 0; j < groups.size(); j++) {
        for (T a : groups.get(i)) {
          for (T b : groups.get(j)) {
            assertThat(a.equals(b)).as("Equality of %s and %s", a, b).isEqualTo(i == j);
            assertThat(Integer.signum(a.compareTo(b)))
                .as("Comparison of %s and %s", a, b)
                .isEqualTo(Integer.compare(i, j));
          }
        }
      }
    }
  }
}
