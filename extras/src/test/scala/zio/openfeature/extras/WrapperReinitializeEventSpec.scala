package zio.openfeature.extras

import dev.openfeature.sdk.{
  ErrorCode,
  EvaluationContext => OFEvaluationContext,
  EventProvider,
  EventProviderAccess,
  EventProviderBridge,
  FeatureProvider,
  HeldEventProvider,
  ImmutableContext,
  Metadata,
  OpenFeatureAPI,
  ProviderEvent,
  ProviderEventDetails,
  ProviderState,
  Value
}
import java.util.concurrent.{ConcurrentLinkedQueue, CountDownLatch, Semaphore, TimeUnit}
import java.util.concurrent.atomic.{AtomicBoolean, AtomicReference}
import scala.jdk.CollectionConverters._
import zio._
import zio.openfeature.{FeatureFlags, FeatureFlagsAdmin, FeatureFlagsConfig, ProviderStatus}
import zio.openfeature.internal.ProviderEvaluations
import zio.test._

/** What a wrapper does with its provider's events once it has been initialized again: a status reported before that
  * does not count, a configuration change does.
  */
object WrapperReinitializeEventSpec extends ZIOSpecDefault {

  import ProviderEvent.{
    PROVIDER_CONFIGURATION_CHANGED => Changed,
    PROVIDER_ERROR => Error,
    PROVIDER_READY => Ready,
    PROVIDER_STALE => Stale
  }

  private val ctx = new ImmutableContext("user-1")

  /** What `provider` sends, in order. With `holdFirst` the first event stays in delivery until `release`. */
  final private class Sent(provider: FeatureProvider, holdFirst: Boolean = false) {
    private val events  = new ConcurrentLinkedQueue[ProviderEvent]()
    private val changes = new Semaphore(0)
    private val first   = new AtomicBoolean(holdFirst)
    private val entered = new CountDownLatch(1)
    private val free    = new CountDownLatch(1)

    EventProviderAccess.attach(
      provider,
      (event, _) => {
        val _ = events.add(event)
        if (first.getAndSet(false)) {
          entered.countDown()
          val _ = free.await(10, TimeUnit.SECONDS)
        }
        if (event == Changed) changes.release()
      }
    )

    def all: List[ProviderEvent]      = events.asScala.toList
    def awaitHeld(): Boolean          = entered.await(5, TimeUnit.SECONDS)
    def release(): Unit               = free.countDown()
    def awaitChanges(n: Int): Boolean = changes.tryAcquire(n, 10, TimeUnit.SECONDS)

    // A configuration change takes the same way as every status, so whatever was sent before it has arrived.
    def flush(delegate: HeldEventProvider): Boolean = {
      delegate.report(Changed).await()
      awaitChanges(1)
    }
  }

  private type Wrap = FeatureProvider => EventProvider

  private val caching: Wrap  = d => CachingProvider(d)
  private val breaking: Wrap = d => CircuitBreakerProvider(d)

  private val wrappers = List("CachingProvider" -> caching, "CircuitBreakerProvider" -> breaking)

  private val stacks = wrappers ++ List[(String, Wrap)](
    "a cache around a breaker" -> (d => CachingProvider(CircuitBreakerProvider(d))),
    "a breaker around a cache" -> (d => CircuitBreakerProvider(CachingProvider(d)))
  )

  private def plain = ProviderEventDetails.builder().build()
  private def fatal = ProviderEventDetails.builder().errorCode(ErrorCode.PROVIDER_FATAL).build()

  // None when the read is refused, as by an open circuit.
  private def read(provider: FeatureProvider): Option[Boolean] =
    scala.util.Try(provider.getBooleanEvaluation("flag", false, ctx).getValue.booleanValue).toOption

  private def lateStatusDropped(name: String, wrap: Wrap, event: ProviderEvent, details: ProviderEventDetails) =
    test(name) {
      ZIO.attemptBlocking {
        val delegate = new HeldEventProvider
        val wrapper  = wrap(delegate)
        val sent     = new Sent(wrapper)
        wrapper.initialize(ctx)
        val held     = delegate.holdNext(event)
        val reported = delegate.report(event, details)
        val reached  = held.awaitReached()
        wrapper.initialize(ctx)
        held.release()
        reported.await()
        val flushed = sent.flush(delegate)
        assertTrue(reached, flushed, sent.all == List(Changed), read(wrapper) == Some(false))
      }
    }

  private def lateReady(name: String, wrap: Wrap, expected: Option[Boolean]) =
    test(s"a late READY does not hide an ERROR reported since: $name") {
      ZIO.attemptBlocking {
        val delegate = new HeldEventProvider
        val wrapper  = wrap(delegate)
        val sent     = new Sent(wrapper)
        wrapper.initialize(ctx)
        val held     = delegate.holdNext(Ready)
        val reported = delegate.report(Ready)
        val reached  = held.awaitReached()
        wrapper.initialize(ctx)
        delegate.report(Error).await()
        held.release()
        reported.await()
        val flushed = sent.flush(delegate)
        assertTrue(reached, flushed, sent.all == List(Error, Changed), read(wrapper) == expected)
      }
    }

  private def waitingOnTheLane(name: String, wrap: Wrap) =
    test(s"a status waiting on the lane is dropped, and a configuration change behind it is sent: $name") {
      ZIO.attemptBlocking {
        val delegate = new HeldEventProvider
        val wrapper  = wrap(delegate)
        val sent     = new Sent(wrapper, holdFirst = true)
        wrapper.initialize(ctx)
        delegate.report(Changed).await()
        val parked = sent.awaitHeld()
        delegate.report(Error).await()
        delegate.report(Changed).await()
        wrapper.initialize(ctx)
        sent.release()
        delegate.report(Changed).await()
        val arrived = sent.awaitChanges(3)
        assertTrue(parked, arrived, sent.all == List(Changed, Changed, Changed))
      }
    }

  private def takenInTheGap(name: String, wrap: Wrap) =
    test(s"whoever takes the channel while it is taken again keeps it, and the initialize() fails: $name") {
      ZIO.attemptBlocking {
        val delegate = new HeldEventProvider
        val wrapper  = wrap(delegate)
        val owner    = new ConcurrentLinkedQueue[ProviderEvent]()
        wrapper.initialize(ctx)
        delegate.onDetach = () => {
          delegate.onDetach = () => ()
          EventProviderBridge.attach(delegate, (event, _) => { val _ = owner.add(event) })
        }
        val second = scala.util.Try(wrapper.initialize(ctx))
        val served = read(wrapper)
        wrapper.shutdown()
        delegate.report(Changed).await()
        assertTrue(
          second.failed.toOption.exists(_.isInstanceOf[IllegalStateException]),
          served == Some(false),
          owner.asScala.toList == List(Changed)
        )
      }
    }

  final private class Broken extends CachingInvalidationRaceSpec.GatedProvider {
    override def initialize(ctx: OFEvaluationContext): Unit = throw new RuntimeException("cannot start")
  }

  private def failedSwapAfterFatal(name: String, wrap: Wrap) =
    test(s"a failed swap with a fatal ERROR still on its way ends Ready, and reads work: $name") {
      val delegate = new HeldEventProvider
      ZIO.scoped {
        for {
          env <- FeatureFlags
            .fromProvider(
              wrap(delegate),
              FeatureFlagsConfig.default,
              statusRef = None,
              apiOverride = Some(OpenFeatureAPI.createIsolated())
            )
            .build
          flags = env.get[FeatureFlags]
          held     <- ZIO.succeed(delegate.holdNext(Error))
          reported <- ZIO.attemptBlocking(delegate.report(Error, fatal).await()).fork
          reached  <- ZIO.attemptBlocking(held.awaitReached())
          swap     <- env.get[FeatureFlagsAdmin].setProvider(new Broken).either
          before   <- flags.providerStatus
          _        <- ZIO.succeed(held.release())
          _        <- reported.join
          after    <- flags.providerStatus.repeatUntil(_ != ProviderStatus.Ready).timeout(1.second)
          value    <- flags.boolean("flag", true).either
        } yield assertTrue(reached, swap.isLeft, before == ProviderStatus.Ready, after.isEmpty, value == Right(false))
      }
    }

  @scala.annotation.nowarn("msg=deprecated")
  private def stateOf(provider: FeatureProvider): ProviderState = provider.getState

  private def chainMember(name: String, wrap: Wrap) =
    test(s"a late ERROR is dropped by a chain's member: $name") {
      ZIO.attemptBlocking {
        val delegate = new HeldEventProvider
        val chain    = FeatureFlags.multiProvider(List[FeatureProvider](wrap(delegate)))
        val sent     = new Sent(chain)
        chain.initialize(ctx)
        val held     = delegate.holdNext(Error)
        val reported = delegate.report(Error)
        val reached  = held.awaitReached()
        chain.initialize(ctx)
        held.release()
        reported.await()
        val flushed = sent.flush(delegate)
        assertTrue(reached, flushed, sent.all == List(Changed), stateOf(chain) == ProviderState.READY)
      }
    }

  private def lateChange(name: String, wrap: Wrap, before: Int, after: Int) =
    test(s"a late configuration change is passed on and clears the cache: $name") {
      ZIO.attemptBlocking {
        val delegate = new HeldEventProvider
        val wrapper  = wrap(delegate)
        val sent     = new Sent(wrapper)
        wrapper.initialize(ctx)
        val held     = delegate.holdNext(Changed)
        val reported = delegate.report(Changed)
        val reached  = held.awaitReached()
        wrapper.initialize(ctx)
        val _          = (read(wrapper), read(wrapper))
        val callsFirst = delegate.calls.get()
        held.release()
        reported.await()
        val arrived = sent.awaitChanges(1)
        val _       = read(wrapper)
        assertTrue(reached, arrived, sent.all == List(Changed), callsFirst == before, delegate.calls.get() == after)
      }
    }

  private def statusDuringInitialize(name: String, wrap: Wrap) =
    test(s"a status reported inside the provider's initialize() counts, however late it arrives: $name") {
      ZIO.attemptBlocking {
        val delegate = new HeldEventProvider
        val wrapper  = wrap(delegate)
        val sent     = new Sent(wrapper)
        val held     = new AtomicReference[HeldEventProvider.Held]()
        val reported = new AtomicReference[dev.openfeature.sdk.Awaitable]()
        wrapper.initialize(ctx)
        delegate.onInitialize = () => {
          held.set(delegate.holdNext(Error))
          reported.set(delegate.report(Error))
        }
        wrapper.initialize(ctx)
        val reached = held.get().awaitReached()
        held.get().release()
        reported.get().await()
        val flushed = sent.flush(delegate)
        assertTrue(reached, flushed, sent.all == List(Error, Changed))
      }
    }

  private def failedInitialize(name: String, wrap: Wrap) =
    test(s"a provider whose initialize() fails is still heard, before and after the next one: $name") {
      ZIO.attemptBlocking {
        val delegate = new HeldEventProvider
        val wrapper  = wrap(delegate)
        val sent     = new Sent(wrapper)
        delegate.onInitialize = () => throw new RuntimeException("cannot start")
        val first = scala.util.Try(wrapper.initialize(ctx))
        delegate.report(Error).await()
        val heardBefore = sent.flush(delegate)
        delegate.onInitialize = () => ()
        wrapper.initialize(ctx)
        delegate.report(Error).await()
        val heardAfter = sent.flush(delegate)
        assertTrue(first.isFailure, heardBefore, heardAfter, sent.all == List(Error, Changed, Error, Changed))
      }
    }

  private def shutdownSends(name: String, wrap: Wrap) =
    test(s"a shutdown sends what waits on the lane: $name") {
      ZIO.attemptBlocking {
        val delegate = new HeldEventProvider
        val wrapper  = wrap(delegate)
        val sent     = new Sent(wrapper, holdFirst = true)
        wrapper.initialize(ctx)
        delegate.report(Changed).await()
        val parked = sent.awaitHeld()
        delegate.report(Error).await()
        delegate.onDetach = () => sent.release()
        wrapper.shutdown()
        assertTrue(parked, sent.all == List(Changed, Error))
      }
    }

  /** A provider that is not an `EventProvider`. */
  final private class Silent extends FeatureProvider {
    @scala.annotation.nowarn("msg=deprecated")
    override def getMetadata: Metadata = new Metadata { override def getName: String = "silent" }
    override def getBooleanEvaluation(k: String, d: java.lang.Boolean, c: OFEvaluationContext) =
      ProviderEvaluations.of[java.lang.Boolean](java.lang.Boolean.TRUE, "STATIC")
    override def getStringEvaluation(k: String, d: String, c: OFEvaluationContext) = ProviderEvaluations.of(d, "STATIC")
    override def getIntegerEvaluation(k: String, d: java.lang.Integer, c: OFEvaluationContext) =
      ProviderEvaluations.of(d, "STATIC")
    override def getDoubleEvaluation(k: String, d: java.lang.Double, c: OFEvaluationContext) =
      ProviderEvaluations.of(d, "STATIC")
    override def getObjectEvaluation(k: String, d: Value, c: OFEvaluationContext) = ProviderEvaluations.of(d, "STATIC")
  }

  private def silentTwice(name: String, wrap: Wrap) =
    test(s"a provider that sends no events can be initialized twice: $name") {
      ZIO.attemptBlocking {
        val wrapper = wrap(new Silent)
        wrapper.initialize(ctx)
        wrapper.initialize(ctx)
        assertTrue(read(wrapper) == Some(true))
      }
    }

  // The provider's configuration changes while its channel is being taken again, so that nobody hears it; when the
  // channel is not taken again, inside its next initialize().
  private def changeInTheGap(name: String, wrap: Wrap) =
    test(s"a configuration change lost while the channel is taken again is not hidden by the cache: $name") {
      ZIO.attemptBlocking {
        val delegate = new HeldEventProvider
        val wrapper  = wrap(delegate)
        wrapper.initialize(ctx)
        val before             = read(wrapper)
        val change: () => Unit = () =>
          if (!delegate.flag) {
            delegate.flag = true
            delegate.report(Changed).await()
          }
        delegate.onDetach = change
        delegate.onInitialize = change
        wrapper.initialize(ctx)
        assertTrue(before == Some(false), read(wrapper) == Some(true))
      }
    }

  def spec = suite("WrapperReinitializeEventSpec")(
    suite("a status from before the second initialize() is dropped, and the circuit stays closed")(
      wrappers.flatMap { case (name, wrap) =>
        List(
          lateStatusDropped(s"$name: an ERROR", wrap, Error, plain),
          lateStatusDropped(s"$name: a fatal ERROR", wrap, Error, fatal),
          lateStatusDropped(s"$name: a STALE", wrap, Stale, plain)
        )
      }: _*
    ),
    lateReady("CachingProvider", caching, Some(false)),
    lateReady("CircuitBreakerProvider", breaking, None),
    suite("on the lane")(wrappers.map { case (name, wrap) => waitingOnTheLane(name, wrap) }: _*),
    suite("the gap")(wrappers.map { case (name, wrap) => takenInTheGap(name, wrap) }: _*),
    suite("a failed swap")(wrappers.map { case (name, wrap) => failedSwapAfterFatal(name, wrap) }: _*),
    suite("nested")(
      stacks.drop(2).map { case (name, wrap) => lateStatusDropped(name, wrap, Error, plain) }: _*
    ),
    suite("a chain's member")(wrappers.map { case (name, wrap) => chainMember(name, wrap) }: _*),
    lateChange("CachingProvider", caching, before = 1, after = 2),
    lateChange("CircuitBreakerProvider", breaking, before = 2, after = 3),
    suite("during initialize()")(wrappers.map { case (name, wrap) => statusDuringInitialize(name, wrap) }: _*),
    suite("after a failed initialize()")(wrappers.map { case (name, wrap) => failedInitialize(name, wrap) }: _*),
    suite("shutdown")(wrappers.map { case (name, wrap) => shutdownSends(name, wrap) }: _*),
    suite("no events")(wrappers.map { case (name, wrap) => silentTwice(name, wrap) }: _*),
    changeInTheGap("the cache's own", caching),
    changeInTheGap("a breaker inside it", d => CachingProvider(CircuitBreakerProvider(d))),
    changeInTheGap(
      "a breaker in a chain inside it",
      d => CachingProvider(FeatureFlags.multiProvider(List[FeatureProvider](CircuitBreakerProvider(d))))
    )
  ) @@ TestAspect.withLiveClock @@ TestAspect.sequential @@ TestAspect.timeout(60.seconds)
}
