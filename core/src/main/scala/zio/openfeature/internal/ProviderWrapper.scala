package zio.openfeature.internal

import java.util.{Collections, IdentityHashMap}

import dev.openfeature.sdk.{FeatureProvider => OFFeatureProvider}

import scala.annotation.tailrec

/** A provider of the library's own that answers through others, and shuts them down with itself. A provider that is
  * wrapped again must not be installed while an earlier `shutdown()` of its old wrapper has yet to reach it. A wrapper
  * the user wrote states nothing, so the library cannot see inside it.
  */
private[openfeature] trait ProviderWrapper {

  /** The providers this one wraps. */
  private[openfeature] def wrapped: List[OFFeatureProvider]

  /** Those a `shutdown()` of this one, running or still to come, has yet to finish shutting down. */
  private[openfeature] def yetToShutDown: List[OFFeatureProvider] = wrapped
}

/** A provider whose `shutdown()` does nothing, so one that is still to come cannot close it. */
private[openfeature] trait NothingToShutDown

private[openfeature] object ProviderWrapper {

  /** `provider` and everything inside it as `inside` sees it, each instance once, outermost first. A
    * [[ManagedProvider]] stands for its delegate, and a provider with nothing to shut down is left out.
    */
  def reach(provider: OFFeatureProvider)(
    inside: ProviderWrapper => List[OFFeatureProvider]
  ): List[OFFeatureProvider] = {
    val seen = Collections.newSetFromMap(new IdentityHashMap[OFFeatureProvider, java.lang.Boolean]())

    @tailrec
    def loop(todo: List[OFFeatureProvider], found: List[OFFeatureProvider]): List[OFFeatureProvider] =
      todo match {
        case Nil          => found.reverse
        case next :: rest =>
          next match {
            case _: NothingToShutDown     => loop(rest, found)
            case _ if !seen.add(next)     => loop(rest, found)
            case managed: ManagedProvider => loop(managed.delegate :: rest, found)
            case wrapper: ProviderWrapper => loop(inside(wrapper) ++ rest, next :: found)
            case _                        => loop(rest, next :: found)
          }
      }

    loop(List(provider), Nil)
  }
}
