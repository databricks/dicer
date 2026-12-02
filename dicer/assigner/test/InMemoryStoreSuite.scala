package com.databricks.dicer.assigner

import com.databricks.caching.util.SequentialExecutionContext
import com.databricks.dicer.common.Incarnation

/** Runs the [[CommonStoreSuiteBase]] tests against [[InMemoryStore]]. */
class InMemoryStoreSuite extends CommonStoreSuiteBase {

  /** Returns a new [[InMemoryStore]] at the minimum incarnation. */
  override def createStore(sec: SequentialExecutionContext): Store =
    InMemoryStore(sec, Incarnation.MIN)

  /** No cleanup of resources for InMemoryStore. */
  override def destroyStore(store: Store): Unit = {}
}
