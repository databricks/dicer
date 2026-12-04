package com.databricks.dicer.assigner

import java.util.UUID

/** Provides [[newFactory]], which returns a factory of no-op [[TargetWatcher]]s. */
object KubernetesTargetWatcher {

  /** Factory for [[TargetWatcher]]s. */
  trait Factory {

    /**
     * Creates a [[TargetWatcher]] for a given [[WatchTarget.Kubernetes]].
     *
     * @param kubernetesWatchTarget Kubernetes target that watcher will be created for.
     */
    def create(kubernetesWatchTarget: WatchTarget.Kubernetes): TargetWatcher
  }

  /** Factory that returns no-op watchers. */
  object NoOpFactory extends Factory {
    override def create(kubernetesWatchTarget: WatchTarget.Kubernetes): TargetWatcher =
      new TargetWatcher {
        override def start(invalidationCallback: () => Unit): Unit = {}
        override def stop(): Unit = {}
        override def getTerminatingPods(): Set[UUID] = Set.empty
      }
  }

  /** Returns a [[Factory]] for no-op [[TargetWatcher]]s. */
  def newFactory(apiClientFactory: KubernetesApiClientFactory): Factory = NoOpFactory
}
