package com.databricks.dicer.assigner.conf

import com.databricks.conf.Configs
import com.databricks.dicer.assigner.{
  Assigner,
  DisabledPreferredAssignerDriver,
  EtcdPreferredAssignerDriver
}
import com.databricks.dicer.common.Incarnation
import com.databricks.rpc.DatabricksObjectMapper
import com.databricks.testing.DatabricksTest

/**
 * Tests that [[Assigner]] creates the preferred assigner store and driver correctly from
 * [[DicerAssignerConf]].
 */
class PreferredAssignerStoreConfSuite extends DatabricksTest {

  /** A list of etcd endpoints to use for testing. */
  private val ETCD_ENDPOINTS: Seq[String] = Seq(
    "http://dicer-etcd-service.test-env-test.svc.cluster.local:2379"
  )

  /** Preferred assigner store incarnation used in every generated config. */
  private val STORE_INCARNATION: Incarnation = Incarnation(4)

  /**
   * Returns a config map that sets the preferred assigner mode, store incarnation and etcd
   * endpoints to the given values.
   */
  private def generateConfigMap(
      preferredAssignerEnabled: Boolean,
      preferredAssignerStoreIncarnation: Incarnation,
      etcdEndpoints: Seq[String]): Map[String, Any] = {
    val endpointsConfigString: String = DatabricksObjectMapper.toJson(etcdEndpoints)

    Map(
      "databricks.dicer.assigner.preferredAssigner.modeEnabled" ->
      preferredAssignerEnabled,
      "databricks.dicer.assigner.preferredAssigner.storeIncarnation" ->
      preferredAssignerStoreIncarnation.value,
      "databricks.dicer.assigner.etcd.endpoints" ->
      endpointsConfigString
    )
  }

  test("Shared etcd endpoints take precedence over the legacy PA endpoints") {
    // TODO(<internal bug>): Remove this test with the legacy key fallback.
    val legacyKey = "databricks.dicer.assigner.preferredAssigner.etcd.endpoints"
    val sharedKey = "databricks.dicer.assigner.etcd.endpoints"
    val legacy = Map(legacyKey -> DatabricksObjectMapper.toJson(ETCD_ENDPOINTS))
    assert(new DicerAssignerConf(Configs.parseMap(legacy)).etcdEndpoints == ETCD_ENDPOINTS)
    val both = legacy.updated(sharedKey, DatabricksObjectMapper.toJson(Seq.empty[String]))
    assert(new DicerAssignerConf(Configs.parseMap(both)).etcdEndpoints.isEmpty)
  }

  test("Etcd SSL defaults to enabled and the shared key takes precedence") {
    // Test plan: exercise the default, each key alone, and both conflicting value pairs.
    val sharedKey = "databricks.dicer.assigner.etcd.sslEnabled"
    def sslEnabled(settings: (String, Boolean)*): Boolean =
      new DicerAssignerConf(Configs.parseMap(settings.toMap)).etcdSslEnabled

    assert(sslEnabled())
    assert(!sslEnabled(sharedKey -> false))
    // TODO(<internal bug>): Remove the compatibility cases with the legacy key fallback.
    val legacyKey = "databricks.dicer.assigner.preferredAssigner.etcd.sslEnabled"
    assert(!sslEnabled(legacyKey -> false))
    assert(!sslEnabled(sharedKey -> false, legacyKey -> true))
    assert(sslEnabled(sharedKey -> true, legacyKey -> false))
  }

  test("Cannot create a PA store when the PA mode is disabled") {
    // Test plan: verify the preferred assigner store throws an exception when the preferred
    // assigner mode is disabled.
    assertThrows[IllegalArgumentException] {
      val confMap: Map[String, Any] = generateConfigMap(
        preferredAssignerEnabled = false,
        preferredAssignerStoreIncarnation = STORE_INCARNATION,
        etcdEndpoints = ETCD_ENDPOINTS
      )
      val assignerConf = new DicerAssignerConf(Configs.parseMap(confMap))
      Assigner.createPreferredAssignerStore(assignerConf)
    }
  }

  test("Cannot create a PA store when etcd endpoints are empty") {
    // Test plan: verify the preferred assigner store throws an exception when the preferred
    // assigner mode is enabled but etcd endpoints are empty.
    assertThrows[IllegalArgumentException] {
      val configMap: Map[String, Any] = generateConfigMap(
        preferredAssignerEnabled = true,
        preferredAssignerStoreIncarnation = STORE_INCARNATION,
        etcdEndpoints = Seq.empty
      )
      val assignerConf = new DicerAssignerConf(Configs.parseMap(configMap))
      Assigner.createPreferredAssignerStore(assignerConf)
    }
  }

  test("createPreferredAssignerDriver selects the driver by PA mode") {
    // Test plan: verify enabled PA mode creates an EtcdPreferredAssignerDriver and disabled PA mode
    // creates a DisabledPreferredAssignerDriver.
    val enabledConf = new DicerAssignerConf(
      Configs.parseMap(
        generateConfigMap(
          preferredAssignerEnabled = true,
          preferredAssignerStoreIncarnation = STORE_INCARNATION,
          etcdEndpoints = ETCD_ENDPOINTS
        )
      )
    )
    Assigner.createPreferredAssignerDriver(enabledConf) match {
      case _: EtcdPreferredAssignerDriver => // expected
      case driver => fail(s"expected EtcdPreferredAssignerDriver but got $driver")
    }

    val disabledConf = new DicerAssignerConf(
      Configs.parseMap(
        generateConfigMap(
          preferredAssignerEnabled = false,
          preferredAssignerStoreIncarnation = STORE_INCARNATION,
          etcdEndpoints = ETCD_ENDPOINTS
        )
      )
    )
    Assigner.createPreferredAssignerDriver(disabledConf) match {
      case _: DisabledPreferredAssignerDriver => // expected
      case driver => fail(s"expected DisabledPreferredAssignerDriver but got $driver")
    }
  }
}
