package com.databricks.caching.util
import com.databricks.caching.util.TestUtils.assertThrow
import com.databricks.testing.DatabricksTest

class UnixTimeVersionSuite extends DatabricksTest {
  test("toString contains number and instant representation") {
    // Test plan: verify that UnixTimeVersion.toString contains both the underlying number and its
    // datetime representation when interpreted as milliseconds since the Unix epoch.
    val version = UnixTimeVersion(1716528871000L)

    // Note that we do not specify the exact format of the datetime representation because it's
    // unimportant; we only assert that Instant.toString's representation is included in the debug
    // string. If it were to change underneath one day, this test would be the same.
    assert(version.toString == s"1716528871000 (2024-05-24T05:34:31Z)")
  }

  test("UnixTimeVersion rejects negative values") {
    // Test plan: verify that a UnixTimeVersion can hold zero but not a negative value. Do this by
    // creating versions from `Long` and `Int` values at and below zero.
    assertResult(UnixTimeVersion.MIN)(UnixTimeVersion(value = 0L))
    assertResult(0L)(UnixTimeVersion(value = 0).value)
    assertThrow[IllegalArgumentException]("Unix time version must be non-negative") {
      UnixTimeVersion(value = -1L)
    }
    assertThrow[IllegalArgumentException]("Unix time version must be non-negative") {
      UnixTimeVersion(value = Long.MinValue)
    }
    assertThrow[IllegalArgumentException]("Unix time version must be non-negative") {
      UnixTimeVersion(value = -1)
    }
  }
}
