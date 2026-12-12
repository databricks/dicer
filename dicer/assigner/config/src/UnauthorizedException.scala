package com.databricks.dicer.assigner.config

import com.databricks.dicer.assigner.config.AuthorizerMetrics.WatchError

/** Thrown when a request is not authorized to register as a Dicer target. */
final class UnauthorizedException(val reason: WatchError, message: String)
    extends Exception(message)
