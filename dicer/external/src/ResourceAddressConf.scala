package com.databricks.dicer.external

import com.databricks.conf.StaticFlag

/** Static configuration for [[ResourceAddress]]. */
private[dicer] object ResourceAddressConf {

  /**
   * Whether [[ResourceAddress]] instances compare as the exact strings they were created from, so
   * that e.g. `https://host:443` and `https://HOST:443` are different. When false, they compare as
   * URIs.
   */
  val enableResourceAddressStrictEq: StaticFlag[Boolean] =
    StaticFlag("databricks.dicer.enableResourceAddressStrictEq", false)
}
