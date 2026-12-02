package com.databricks.dicer.friend.external

import com.databricks.dicer.client.RetryTokenImpl
import com.databricks.dicer.external.{Clerk, SliceKey}

/** Friend accessor for retry-aware Clerk routing. */
object StatefulRetryClerkAccessor {

  /**
   * A token passed to [[getNextStubForKey]] to get the next stub to try for a [[SliceKey]]. Pass
   * the token returned by one call to the next call for the same key and target.
   *
   * @param impl The retry progress for the key and target, used to choose the next stub to try.
   */
  final class RetryToken private[StatefulRetryClerkAccessor] (
      private[StatefulRetryClerkAccessor] val impl: RetryTokenImpl)

  /**
   * Returns the next stub to try for `key`, and the retry token to pass to the next call for the
   * same key and target. Pass `None` to start a new retry chain. No resources will be known until
   * the `clerk` has connected to the Slicelet and has received an initial assignment. You can
   * determine when the `clerk` has received an initial assignment by checking the value of the
   * [[Clerk.ready]] future.
   *
   * @return The next stub to try and the token to pass to the next call, or `None` if the Clerk has
   *         no assignment yet.
   */
  def getNextStubForKey[Stub <: AnyRef](
      clerk: Clerk[Stub],
      key: SliceKey,
      retryTokenOpt: Option[RetryToken]): Option[(Stub, RetryToken)] = {
    val retryTokenImplOpt: Option[RetryTokenImpl] = retryTokenOpt.map((_: RetryToken).impl)
    clerk.impl.getNextStubForKey(key, retryTokenImplOpt).map { next: (Stub, RetryTokenImpl) =>
      val (stub, nextRetryTokenImpl): (Stub, RetryTokenImpl) = next
      (stub, new RetryToken(nextRetryTokenImpl))
    }
  }
}
