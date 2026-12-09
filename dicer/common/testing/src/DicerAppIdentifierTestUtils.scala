package com.databricks.dicer.common.testing

import com.databricks.dicer.common.DicerAppIdentifier

/** Process-wide test utilities for [[DicerAppIdentifier]]. */
private[dicer] object DicerAppIdentifierTestUtils {

  /**
   * Configures the process-wide app identifier source with the given `name` and `instanceId`.
   */
  def configureForTest(name: String, instanceId: String): Unit = {
    DicerAppIdentifier.setInstanceForTest(nameOpt = Some(name), instanceIdOpt = Some(instanceId))
  }

  /**
   * Does the same as [[configureForTest]]. Open source gets no [[DicerAppIdentifier]] from the
   * process environment, so every process uses the configured one.
   */
  def configureIfTestProcess(name: String, instanceId: String): Unit = {
    configureForTest(name, instanceId)
  }

  /** Configures the process-wide app identifier source to return no [[DicerAppIdentifier]]. */
  def clearForTest(): Unit = {
    DicerAppIdentifier.setInstanceForTest(nameOpt = None, instanceIdOpt = None)
  }
}
