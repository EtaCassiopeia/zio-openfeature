package zio.openfeature.internal

import dev.openfeature.sdk.{FeatureProvider => OFFeatureProvider, ProviderEventDetails, ProviderState}

/** A provider that knows which status it came up with: a member of a multi-provider chain may report `ERROR` or `STALE`
  * while another one still starts. The SDK writes `READY` once `initialize()` has returned, whatever the provider
  * reported before, so whoever called `initialize()` asks for the status and passes it on.
  */
private[openfeature] trait StatusAfterInit {

  /** The status now, or `None` for a provider that makes no statement about it, or that is not initialized. Asked while
    * the caller holds a lock, so it must not block or call foreign code.
    */
  private[openfeature] def statusAfterInit: Option[StatusAfterInit.Status]

  /** Whether it states one whenever it is initialized. Never changes, and asked under a lock as well. */
  private[openfeature] def statesStatus: Boolean
}

private[openfeature] object StatusAfterInit {

  /** `details` and `message` are those of the report that led to `state`; `null` and `None` when nothing was reported.
    */
  final case class Status(state: ProviderState, details: ProviderEventDetails, message: Option[String])

  def of(provider: OFFeatureProvider): Option[Status] = provider match {
    case known: StatusAfterInit => known.statusAfterInit
    case _                      => None
  }

  def isStatedBy(provider: OFFeatureProvider): Boolean = provider match {
    case known: StatusAfterInit => known.statesStatus
    case _                      => false
  }
}
