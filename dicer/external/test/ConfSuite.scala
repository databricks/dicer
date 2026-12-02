package com.databricks.dicer.external

import java.util.UUID

import com.databricks.conf.Configs
import com.databricks.conf.trusted.ProjectConfByName
import com.databricks.conf.trusted.RPCPortConf
import com.databricks.rpc.tls.TLSOptions
import com.databricks.testing.DatabricksTest

/** Tests for the [[ClerkConf]] and [[DicerClientConf]] accessors. */
class ConfSuite extends DatabricksTest {

  /** Assigner RPC port configured in the confs under test. */
  private val FAKE_ASSIGNER_PORT = 80

  /** Slicelet watch RPC port configured in the confs under test. */
  private val FAKE_SLICELET_PORT = 86

  /** Client UUID configured in the confs under test. */
  private val FAKE_CLIENT_UUID: String = "00000000-0000-0000-0000-000000000002"

  /**
   * Creates a ClerkConf configuration where the slicelet watch RPC port is always set to the value
   * of FAKE_SLICELET_PORT. Also sets a client UUID for rate limiting tests.
   *
   * These tests only need those values, so other config values keep their defaults.
   */
  private def createClerkConf(): ClerkConf = {
    val clerkConfig = Configs.parseMap(
      "databricks.dicer.slicelet.rpc.port" -> FAKE_SLICELET_PORT,
      "databricks.dicer.assigner.rpc.port" -> FAKE_ASSIGNER_PORT,
      "databricks.dicer.internal.cachingteamonly.clientUuid" -> FAKE_CLIENT_UUID
    )

    new ProjectConfByName("test", clerkConfig) with ClerkConf with RPCPortConf {
      override protected def dicerTlsOptions: Option[TLSOptions] = None
    }
  }

  test("getSliceletWatchAddress appends the port to ordinary hostnames") {
    // Test plan: Verify that the Clerk preserves its scheme-less hostname/port address format.
    val sliceletHostName = "localhost"
    val conf = createClerkConf()
    assertResult(s"$sliceletHostName:$FAKE_SLICELET_PORT")(
      conf.getSliceletWatchAddress(sliceletHostName).address
    )
  }

  test("clientUuidOpt reads from config when set") {
    // Test plan: Verify that DicerClientConf.clientUuidOpt returns the configured UUID value.
    val clerkConfig = Configs.parseMap(
      "databricks.dicer.slicelet.rpc.port" -> FAKE_SLICELET_PORT,
      "databricks.dicer.assigner.rpc.port" -> FAKE_ASSIGNER_PORT,
      "databricks.dicer.internal.cachingteamonly.clientUuid" -> FAKE_CLIENT_UUID
    )
    val conf = new ProjectConfByName("test", clerkConfig) with ClerkConf with RPCPortConf {
      override protected def dicerTlsOptions: Option[TLSOptions] = None
    }
    assertResult(Some(FAKE_CLIENT_UUID))(conf.clientUuidOpt)
  }

  test("clientUuidOpt reads from POD_UID environment variable") {
    // Test plan: Verify that DicerClientConf.clientUuidOpt returns the value from the POD_UID
    // environment variable when the config key is not explicitly set.
    val podUid = UUID.randomUUID().toString
    val configWithoutUuid = Configs.parseMap(
      "databricks.dicer.slicelet.rpc.port" -> FAKE_SLICELET_PORT,
      "databricks.dicer.assigner.rpc.port" -> FAKE_ASSIGNER_PORT
    )

    val conf = new ProjectConfByName("test", configWithoutUuid) with ClerkConf with RPCPortConf {
      override protected def dicerTlsOptions: Option[TLSOptions] = None
      override def envVars: Map[String, String] = super.envVars ++ Map("POD_UID" -> podUid)
    }

    assertResult(Some(podUid))(conf.clientUuidOpt)
  }

  test("clientUuidOpt returns None when neither config nor POD_UID is set") {
    // Test plan: Verify that DicerClientConf.clientUuidOpt returns None when neither the config
    // key nor the POD_UID environment variable is present.
    val configWithoutUuid = Configs.parseMap(
      "databricks.dicer.slicelet.rpc.port" -> FAKE_SLICELET_PORT,
      "databricks.dicer.assigner.rpc.port" -> FAKE_ASSIGNER_PORT
    )

    val conf = new ProjectConfByName("test", configWithoutUuid) with ClerkConf with RPCPortConf {
      override protected def dicerTlsOptions: Option[TLSOptions] = None
      override def envVars: Map[String, String] = Map.empty
    }

    assertResult(None)(conf.clientUuidOpt)
  }
}
