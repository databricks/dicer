package com.databricks.dicer.external

import java.net.URI

import com.databricks.dicer.external.ResourceAddress.isStrictEqEnabled

/**
 * REQUIRES: `uri` is non-empty.
 *
 * A routable address for a resource within a target that is sharded by Dicer (a target may be a k8s
 * StatefulSet for instance). The resource is always a k8s pod at present. In the future, support
 * might be extended to targets that (say) span multiple clusters in which case the addressed
 * resource might still be a pod, or something else.
 *
 * Addresses compare as URIs, unless [[ResourceAddressConf.enableResourceAddressStrictEq]] is set,
 * in which case they compare as the exact strings `uri` was created from.
 * With strict equality enabled, callers must use the same exact address string for the same
 * resource.
 * TODO(<internal bug>): Roll out `enableResourceAddressStrictEq` everywhere.
 *
 * @param uri the address for the resource, used to route messages to it.
 */
final class ResourceAddress private (val uri: URI) extends Ordered[ResourceAddress] {
  require(uri.toString.nonEmpty, "URI must not be empty")

  override def toString: String = uri.toString

  override def compare(that: ResourceAddress): Int = {
    if (isStrictEqEnabled) {
      // `uri.toString` is the exact string `uri` was created from.
      uri.toString.compareTo(that.uri.toString)
    } else {
      uri.compareTo(that.uri)
    }
  }

  override def hashCode(): Int = {
    if (isStrictEqEnabled) uri.toString.hashCode() else uri.hashCode()
  }

  override def equals(obj: Any): Boolean = obj match {
    case that: ResourceAddress =>
      if (isStrictEqEnabled) {
        this.uri.toString == that.uri.toString
      } else {
        this.uri == that.uri
      }
    case _ => false
  }
}

/** Companion object for [[ResourceAddress]]. */
private[dicer] object ResourceAddress {

  /**
   * Creates a [[ResourceAddress]] for `uri`.
   *
   * PRECONDITION: `uri` is non-empty.
   */
  def apply(uri: URI): ResourceAddress = new ResourceAddress(uri)

  /** See [[ResourceAddressConf.enableResourceAddressStrictEq]]. */
  @inline
  private def isStrictEqEnabled: Boolean =
    ResourceAddressConf.enableResourceAddressStrictEq.staticValue
}
