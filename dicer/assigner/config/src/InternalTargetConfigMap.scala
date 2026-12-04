package com.databricks.dicer.assigner.config

import java.io.File

import com.databricks.caching.util.ClusterConfigScope
import com.databricks.dicer.assigner.config.TargetConfigReader.readScopeConfigMapFromDirectories
import com.databricks.dicer.common.TargetName

/**
 * The abstraction that tracks the configuration for each sharded target.
 */
private[dicer] trait InternalTargetConfigMap {

  /**
   * Cluster scope used to resolve this map's configs, if one was supplied.
   */
  val clusterConfigScopeOpt: Option[ClusterConfigScope]

  /** Returns the number of targets in this config map. */
  def size: Int

  /** Returns the set of target names in this config map. */
  def targetNames: Set[TargetName]

  /** Returns an iterator over all (targetName, config) entries in this map. */
  def iterator: Iterator[(TargetName, InternalTargetConfig)]

  /**
   * Returns the config for the given target name, scoped to [[clusterConfigScopeOpt]], if it
   * exists.
   */
  def getClusterScoped(targetName: TargetName): Option[InternalTargetConfig]
}

object InternalTargetConfigMap {

  /**
   * The implementation of InternalTargetConfigMap.
   *
   * @param clusterConfigScopeOpt cluster scope used to resolve this map's configs, if one was
   *                              supplied.
   * @param configMap map from target name to its config. Configs are shared for all targets with
   *                  the same name, regardless of their cluster.
   */
  private final class InternalTargetConfigMapImpl(
      val clusterConfigScopeOpt: Option[ClusterConfigScope],
      private val configMap: Map[TargetName, InternalTargetConfig])
      extends InternalTargetConfigMap {

    override def size: Int = configMap.size

    override def targetNames: Set[TargetName] = configMap.keySet

    override def iterator: Iterator[(TargetName, InternalTargetConfig)] = configMap.iterator

    override def getClusterScoped(targetName: TargetName): Option[InternalTargetConfig] =
      configMap.get(targetName)

    override def equals(other: Any): Boolean = other match {
      case that: InternalTargetConfigMapImpl =>
        clusterConfigScopeOpt == that.clusterConfigScopeOpt && configMap == that.configMap
      case _ => false
    }

    override def hashCode(): Int = (clusterConfigScopeOpt, configMap).hashCode()

    override def toString: String = {
      s"InternalTargetConfigMap(" +
      s"clusterConfigScopeOpt=$clusterConfigScopeOpt, ${configMap.values.mkString(", ")})"
    }
  }

  /**
   * Extracts configurations, optionally merging overrides for the given `clusterConfigScopeOpt`, by
   * reading the config files from the given `targetConfigDirectory` and
   * `advancedTargetConfigDirectory` paths. These paths should contain the contents of (the
   * appropriate one of) `dicer/external/config/(dev|staging|prod)` in universe.
   *
   * @param clusterConfigScopeOpt scope of the configs exposed by the map.
   * @param targetConfigDirectory Contains a copy of the files at
   *                              //universe/dicer/external/config/(dev|staging|prod)
   * @param advancedTargetConfigDirectory Contains a copy of the files at
   *                                      //universe/dicer/assigner/config/(dev|staging|prod)
   */
  @throws[IllegalArgumentException](
    "if the config directories contain invalid, duplicated or unparsable configs"
  )
  def create(
      clusterConfigScopeOpt: Option[ClusterConfigScope],
      targetConfigDirectory: File,
      advancedTargetConfigDirectory: File): InternalTargetConfigMap = {
    val targetConfigMap: Map[TargetName, InternalTargetConfig] = readScopeConfigMapFromDirectories(
      clusterConfigScopeOpt,
      targetConfigDirectory,
      advancedTargetConfigDirectory
    )
    new InternalTargetConfigMapImpl(clusterConfigScopeOpt, targetConfigMap)
  }

  /**
   * Creates a InternalTargetConfigMap based on a mapping from target names to InternalTargetConfig.
   */
  def create(
      clusterConfigScopeOpt: Option[ClusterConfigScope],
      targetConfigMap: Map[TargetName, InternalTargetConfig]): InternalTargetConfigMap =
    new InternalTargetConfigMapImpl(clusterConfigScopeOpt, targetConfigMap)
}
