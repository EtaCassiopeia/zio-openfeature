package zio.openfeature.extras.trace

import dev.openfeature.sdk.{FeatureProvider, ProviderState, SdkInternals}
import zio.{durationInt, Exit, Runtime, Scope, Task, Unsafe}
import zio.openfeature.{FeatureFlags, ProviderStatus}
import zio.openfeature.internal.FeatureFlagsFactories
import zio.stream.SubscriptionRef
import zio.test._
import Recording.now

/** The instance under `FeatureFlags`, through the asynchronous build of `FeatureFlags.fromProviderAsync`.
  *
  * Core registers a wrapper of its own, so the SDK creates the state managers itself, and `InitCheck`, `InitGuard` and
  * `ClearInited` have no records.
  */
final class FlagsWorld(recording: Recording, starts: Starts)
    extends DeferredWorld(recording, starts, Stops.Returns, constructFails = false) {
  private def unsafeRun[A](z: Task[A]): A =
    Unsafe.unsafe(implicit u => Runtime.default.unsafe.run(z).getOrThrowFiberFailure())

  private val scope = unsafeRun(Scope.make)

  def bind(d: String, registered: FeatureProvider): FeatureFlags = {
    recordReady(d, registered.getMetadata.getName)
    val a     = now()
    val flags = unsafeRun(
      for {
        ref <- SubscriptionRef.make[ProviderStatus](ProviderStatus.NotReady)
        env <- scope.extend[Any](FeatureFlagsFactories.fromProviderWithDomainAsync(registered, d, ref, Some(api)).build)
      } yield env.get[FeatureFlags]
    )
    bound(d, a, now())
    flags
  }

  /** A chain of core's with the instance as its only member. */
  def chain(): FeatureProvider = FeatureFlags.multiProvider(List(provider))

  /** What the SDK has stored after the domain's start, seen from outside: some time between the start's last record and
    * now.
    */
  def settled(d: String): ProviderState = {
    val manager = managerOf(d)
    until(s"the SDK has stored how the start of $d ended")(SdkInternals.stateOf(manager) != ProviderState.NOT_READY)
    val seen  = now()
    val state = SdkInternals.stateOf(manager)
    recording.put(
      d,
      if (state == ProviderState.READY) "StoreReady" else "StoreFailed",
      recording.last(d),
      seen,
      "state" -> state.toString
    )
    state
  }

  def statusOf(flags: FeatureFlags): ProviderStatus   = unsafeRun(flags.providerStatus)
  def awaitReady(flags: FeatureFlags): ProviderStatus = unsafeRun(flags.awaitReady(5.seconds))

  def config: Seq[(String, Any)] = settings(Set("InitCheck", "InitGuard", "ClearInited"))

  recording.whenWritten {
    unsafeRun(scope.close(Exit.unit))
    api.shutdown()
  }
}

object FlagsScenarios {

  val all: Spec[Any, Throwable] = suite("DeferredProvider under FeatureFlags")(
    oneDomain("start-returns", Starts.Returns),
    oneDomain("start-fails", Starts.Throws),
    twoChains("start-returns", Starts.Returns),
    twoChains("start-fails", Starts.Throws)
  )

  private def oneDomain(name: String, starts: Starts) = Scenario(s"deferred-flags-one-domain-$name") { run =>
    val w = new FlagsWorld(run, starts)
    import w._
    val a = bind("a", provider)
    await("construct() has begun")(constructing)
    evaluate("e1", "a")
    built.countDown()
    val state = settled("a")
    if (starts == Starts.Returns) {
      handlersRan(1)
      need("FeatureFlags reports Ready")(awaitReady(a) == ProviderStatus.Ready)
    }
    evaluate("e2", "a")
    shutDownApi()
    evaluateDirectly("e3")
    look()
    need("the SDK stored the outcome")(
      state == (if (starts == Starts.Returns) ProviderState.READY else ProviderState.ERROR)
    )
    config
  }

  /** D-7 as a user meets it: two chains over one instance, each under a `FeatureFlags` of its own. */
  private def twoChains(name: String, starts: Starts) = Scenario(s"deferred-flags-two-chains-$name") { run =>
    val w = new FlagsWorld(run, starts)
    import w._
    bind("a", chain()): Unit
    await("construct() has begun")(constructing)
    val b = bind("b", chain())
    need("the SDK says READY for b during construct()")(settled("b") == ProviderState.READY)
    handlersRan(1)
    need("FeatureFlags says so too")(awaitReady(b) == ProviderStatus.Ready)
    evaluate("e1", "b")
    built.countDown()
    val state = settled("a")
    if (starts == Starts.Returns) handlersRan(2)
    evaluate("e2", "b")
    look()
    need("b answered PROVIDER_NOT_READY while it was Ready")(run.of("e1").last("answer") == "notReady")
    need("the SDK stored how a ended")(
      state == (if (starts == Starts.Returns) ProviderState.READY else ProviderState.ERROR)
    )
    need("b still says Ready")(statusOf(b) == ProviderStatus.Ready)
    config
  }
}
