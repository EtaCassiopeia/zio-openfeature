package zio.openfeature.extras

import zio.openfeature.FeatureFlags
import zio.openfeature.testsupport.Quiescence

import zio.openfeature.internal.ProviderEvaluations

import dev.openfeature.sdk.{
  EvaluationContext => OFEvaluationContext,
  EventProvider,
  EventProviderAccess,
  EventProviderBridge,
  FeatureProvider,
  ImmutableContext,
  Metadata,
  ProviderEvent,
  ProviderEventDetails,
  ProviderState,
  Value
}
import zio._
import zio.test._
import java.util.concurrent.CopyOnWriteArrayList

// The wrappers' event plumbing — shutdown must stop their own emitter, and a failed attach must not later detach
// the wrapper that legitimately owns the delegate.
object WrapperEventChannelSpec extends ZIOSpecDefault {

  /** An event-emitting delegate whose shutdown() leaves its own emitter alive, so it can still emit afterwards. */
  private class EmittingDelegate extends EventProvider {
    @scala.annotation.nowarn("msg=deprecated")
    override def getMetadata: Metadata                      = new Metadata { override def getName: String = "delegate" }
    override def getState: ProviderState                    = ProviderState.READY
    override def initialize(ctx: OFEvaluationContext): Unit = ()
    override def shutdown(): Unit                           = ()
    override def getBooleanEvaluation(k: String, d: java.lang.Boolean, c: OFEvaluationContext) =
      ProviderEvaluations.of[java.lang.Boolean](d, "STATIC")
    override def getStringEvaluation(k: String, d: String, c: OFEvaluationContext) = ProviderEvaluations.of(d, "STATIC")
    override def getIntegerEvaluation(k: String, d: java.lang.Integer, c: OFEvaluationContext) =
      ProviderEvaluations.of(d, "STATIC")
    override def getDoubleEvaluation(k: String, d: java.lang.Double, c: OFEvaluationContext) =
      ProviderEvaluations.of(d, "STATIC")
    override def getObjectEvaluation(k: String, d: Value, c: OFEvaluationContext) = ProviderEvaluations.of(d, "STATIC")

    def configChanged(): Unit = {
      emitProviderConfigurationChanged(ProviderEventDetails.builder().build()).await()
      ()
    }
  }

  private val ctx = new ImmutableContext()

  /** Events the wrapper re-emits, observed the way the SDK would observe them. */
  private def record(wrapper: EventProvider): CopyOnWriteArrayList[ProviderEvent] = {
    val seen = new CopyOnWriteArrayList[ProviderEvent]()
    EventProviderBridge.attach(wrapper, (event, _) => { seen.add(event); () })
    seen
  }

  private def shutdownStopsEmission(wrapper: EventProvider with FeatureProvider): Task[TestResult] =
    for {
      seen    <- ZIO.succeed(record(wrapper))
      _       <- ZIO.attemptBlocking(wrapper.shutdown())
      emitted <- ZIO.attemptBlocking(wrapper.emitProviderReady(ProviderEventDetails.builder().build()).await()).either
      _       <- Live.live(ZIO.sleep(200.millis)) // a dispatch, if one was accepted, has run by now
    } yield assertTrue(emitted.isLeft || seen.isEmpty)

  /** The wrapper's ordered lane is running once it has forwarded an event, and its thread is gone after shutdown. */
  private def shutdownStopsLane[W <: EventProvider with FeatureProvider](
    make: EmittingDelegate => W
  )(running: W => Boolean): Task[TestResult] =
    for {
      delegate  <- ZIO.succeed(new EmittingDelegate)
      wrapper   <- ZIO.succeed(make(delegate))
      seen      <- ZIO.succeed(record(wrapper))
      _         <- ZIO.attemptBlocking(wrapper.initialize(ctx))
      _         <- ZIO.attemptBlocking(delegate.configChanged())
      forwarded <- Live.live(
        ZIO
          .succeed(seen.contains(ProviderEvent.PROVIDER_CONFIGURATION_CHANGED))
          .repeatUntil(identity)
          .timeout(5.seconds)
      )
      runningBefore = running(wrapper)
      _       <- ZIO.attemptBlocking(wrapper.shutdown())
      stopped <- Live.live(ZIO.succeed(!running(wrapper)).repeatUntil(identity).timeout(5.seconds))
    } yield assertTrue(forwarded.contains(true), runningBefore, stopped.contains(true))

  private def failedAttachKeepsOwner(make: EmittingDelegate => EventProvider with FeatureProvider): Task[TestResult] =
    for {
      delegate  <- ZIO.succeed(new EmittingDelegate)
      owner     <- ZIO.succeed(make(delegate))
      intruder  <- ZIO.succeed(make(delegate))
      _         <- ZIO.attemptBlocking(owner.initialize(ctx))
      seen      <- ZIO.succeed(record(owner))
      second    <- ZIO.attemptBlocking(intruder.initialize(ctx)).either // the delegate is already attached
      _         <- ZIO.attemptBlocking(intruder.shutdown())
      _         <- ZIO.attemptBlocking(delegate.configChanged())
      reEmitted <- Live.live(
        ZIO
          .succeed(seen.contains(ProviderEvent.PROVIDER_CONFIGURATION_CHANGED))
          .repeatUntil(identity)
          .timeout(5.seconds)
      )
    } yield assertTrue(second.isLeft, reEmitted.contains(true))

  // The chain has no metadata: it has never initialized.
  private def refusesTakenChain(make: FeatureProvider => FeatureProvider): Task[TestResult] = {
    val chain = FeatureFlags.multiProvider(List[FeatureProvider](new EmittingDelegate))
    for {
      _       <- ZIO.attempt(EventProviderAccess.attach(chain, (_, _) => ()))
      wrapper <- ZIO.succeed(make(chain))
      refused <- ZIO.attemptBlocking(wrapper.initialize(ctx)).either
      _       <- ZIO.attemptBlocking(wrapper.shutdown())
    } yield assertTrue(refused.left.exists(_.isInstanceOf[IllegalStateException]))
  }

  def spec = suite("WrapperEventChannelSpec")(
    test("CachingProvider.shutdown stops its own event emitter") {
      shutdownStopsEmission(CachingProvider(new EmittingDelegate))
    },
    test("CircuitBreakerProvider.shutdown stops its own event emitter") {
      shutdownStopsEmission(CircuitBreakerProvider(new EmittingDelegate))
    },
    test("CachingProvider.shutdown stops its ordered emission lane") {
      shutdownStopsLane(d => CachingProvider(d))(_.laneRunning)
    },
    test("CircuitBreakerProvider.shutdown stops its ordered emission lane") {
      shutdownStopsLane(d => CircuitBreakerProvider(d))(_.laneRunning)
    },
    test("a CachingProvider whose attach failed does not detach the wrapper that owns the delegate") {
      failedAttachKeepsOwner(d => CachingProvider(d))
    },
    test("a CircuitBreakerProvider whose attach failed does not detach the wrapper that owns the delegate") {
      failedAttachKeepsOwner(d => CircuitBreakerProvider(d))
    },
    test("a CachingProvider over a taken, never initialized chain is refused with an IllegalStateException") {
      refusesTakenChain(d => CachingProvider(d))
    },
    test("a CircuitBreakerProvider over a taken, never initialized chain is refused with an IllegalStateException") {
      refusesTakenChain(d => CircuitBreakerProvider(d))
    },
    test("a faulty provider's scripted emissions are awaited until the SDK has taken them") {
      ZIO.scoped {
        for {
          inner <- zio.openfeature.testkit.FaultyProvider.scoped(Map("flag" -> true), name = "inner")
          held  <- ZIO.acquireRelease(ZIO.succeed(new java.util.concurrent.CountDownLatch(1)))(l =>
            ZIO.succeed(l.countDown())
          )
          _ <- ZIO.succeed(EventProviderBridge.attach(inner, (_, _) => { held.await(); () }))
          _ <- inner.script(
            zio.openfeature.testkit.Op.EvaluateBoolean,
            zio.openfeature.testkit.Fault.Emit(ProviderEvent.PROVIDER_STALE, ProviderEventDetails.builder().build())
          )
          _ <- ZIO.attemptBlocking(inner.getBooleanEvaluation("flag", false, new ImmutableContext())).orDie
          // The SDK's await ignores interrupts: disconnected, the timeout returns while the wait stays parked.
          waiting <- inner.awaitScriptedEmissions.disconnect.timeout(300.millis)
          _       <- ZIO.succeed(held.countDown())
          taken   <- inner.awaitScriptedEmissions.disconnect.timeout(5.seconds)
        } yield assertTrue(waiting.isEmpty, taken.isDefined)
      }
    } @@ TestAspect.withLiveClock,
    test("a faulty provider with no scripted emissions does not wait for any") {
      ZIO.scoped {
        zio.openfeature.testkit.FaultyProvider
          .scoped(Map("flag" -> true), name = "inner")
          .flatMap(_.awaitScriptedEmissions.disconnect.timeout(1.second))
          .map(done => assertTrue(done.isDefined))
      }
    } @@ TestAspect.withLiveClock
  ) @@ TestAspect.sequential @@ TestAspect.timeout(60.seconds) @@ Quiescence.aspect
}
