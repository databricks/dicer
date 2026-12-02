package com.databricks.dicer.assigner

import java.util.UUID

/** A target to begin watching. */
private[assigner] sealed trait WatchTarget

private[assigner] object WatchTarget {

  /**
   * Identifies the pods of a Dicer target on Kubernetes to watch.
   *
   * @param appName value of the `app` label that the target's pods carry.
   * @param namespace Kubernetes namespace that the target's pods run in.
   */
  case class Kubernetes(appName: String, namespace: String) extends WatchTarget
}

/**
 * Watches pods for a specific target.
 *
 * A target watcher can be started and stopped based on the lifecycle of a target.
 */
trait TargetWatcher {

  /**
   * Starts watching the target, invoking `invalidationCallback` when the result of
   * [[getTerminatingPods]] may have changed. Invocations may be "squelched" (the callback may fire
   * once for several changes) and may include "spurious wakeups" (no actual change), but a caller
   * that reads [[getTerminatingPods]] after the receipt of an upcall observes the latest state. It
   * may also be invoked concurrently, so it must be thread-safe.
   */
  def start(invalidationCallback: () => Unit): Unit

  /**
   * Stops watching the target. The watcher may not be started again, and the result of subsequent
   * calls to [[getTerminatingPods]] is unspecified.
   */
  def stop(): Unit

  /**
   * Returns the UUIDs of all target pods that are currently terminating.
   *
   * Returns an empty result before the watcher starts or while it is starting.
   */
  def getTerminatingPods(): Set[UUID]
}
