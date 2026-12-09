package com.databricks.dicer.client.testing

/**
 * The language of a Dicer client library implementation that a test exercises through a
 * [[ClerkHarness]] or [[SliceletHarness]].
 */
sealed trait ClientLanguage

object ClientLanguage {

  /** The Scala implementation, which runs in the test's JVM. */
  case object Scala extends ClientLanguage

}
