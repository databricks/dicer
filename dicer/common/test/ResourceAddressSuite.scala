package com.databricks.dicer.common

import com.databricks.dicer.external.{ResourceAddress, ResourceAddressConf}
import com.databricks.caching.util.TestUtils.{
  assertThrow,
  checkComparisons,
  checkEquality,
  loadTestData
}
import com.databricks.dicer.common.test.ResourceAddressTestDataP
import com.databricks.dicer.common.test.ResourceAddressTestDataP.{
  UnsupportedResourceAddressUriP,
  EqualityGroupP
}
import com.databricks.testing.DatabricksTest

import java.net.URI

/** Tests for [[ResourceAddress]] ordering, equality (including strict mode) and URI validation. */
class ResourceAddressSuite extends DatabricksTest {

  /** Test data loaded from textproto. */
  private val testData: ResourceAddressTestDataP =
    loadTestData[ResourceAddressTestDataP](
      "dicer/common/test/data/resource_address_test_data.textproto"
    )

  /** Helper creating a resource from the string representation of its URI. */
  private def resource(uri: String): ResourceAddress = ResourceAddress(new URI(uri))

  test("ResourceAddress compare") {
    // Test plan: verify that comparison operations work as expected for ResourceAddress instances.
    val orderedResources: IndexedSeq[ResourceAddress] =
      testData.orderedUris.map { uri: String =>
        resource(uri)
      }.toIndexedSeq
    checkComparisons(orderedResources)
  }

  test("ResourceAddress equality") {
    // Test plan: define groups of equivalent resources and verify that equals and hashCode work as
    // expected using test data.
    val equalityGroups: Seq[Seq[ResourceAddress]] =
      testData.equalityGroups.map((_: EqualityGroupP).uris.map { uri: String =>
        resource(uri)
      })
    checkEquality(equalityGroups)
  }

  test("ResourceAddress compare with strict equality") {
    // Test plan: verify that with strict equality enabled, ResourceAddress instances compare as the
    // exact strings they were created from. Do this by checking comparisons over the strict
    // equality test data, which is in increasing string order (e.g. with ports in lexicographic
    // rather than numeric order) and includes URIs that are equal as URIs.
    ResourceAddressConf.enableResourceAddressStrictEq.withTestOnlyOverride(true) {
      val orderedResources: IndexedSeq[ResourceAddress] =
        testData.strictEqDistinctUris.map { uri: String =>
          resource(uri)
        }.toIndexedSeq
      checkComparisons(orderedResources)
    }
  }

  test("ResourceAddress equality with strict equality") {
    // Test plan: verify that with strict equality enabled, a ResourceAddress compares as the exact
    // string it was created from. Do this by putting each URI from the strict equality test data,
    // including ones that are equal as URIs, in its own group with two addresses created from it.
    ResourceAddressConf.enableResourceAddressStrictEq.withTestOnlyOverride(true) {
      val equalityGroups: Seq[Seq[ResourceAddress]] = testData.strictEqDistinctUris.map {
        uri: String =>
          Seq.fill(2)(resource(uri))
      }
      checkEquality(equalityGroups)
    }
  }

  test("ResourceAddress unsupported URI") {
    // Test plan: verify that an IllegalArgumentException is thrown when constructing a
    // ResourceAddress from unsupported URIs.
    for (unsupportedCase: UnsupportedResourceAddressUriP <- testData.unsupportedUriCases) {
      val uri = URI.create(unsupportedCase.getUri) // URI itself is valid, but is not supported.
      assertThrow[IllegalArgumentException](unsupportedCase.getExpectedErrorMessage) {
        ResourceAddress(uri)
      }
    }
  }
}
