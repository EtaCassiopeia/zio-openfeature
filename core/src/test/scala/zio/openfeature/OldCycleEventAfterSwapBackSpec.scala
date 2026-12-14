package zio.openfeature

import java.util.concurrent.{CopyOnWriteArrayList, CountDownLatch, TimeUnit}
import java.util.concurrent.atomic.{AtomicBoolean, AtomicInteger, AtomicReference}

import dev.openfeature.sdk.{
  Awaitable,
  EvaluationContext => OFEvaluationContext,
  EventProvider,
  Metadata,
  OpenFeatureAPI,
  ProviderEvaluation,
  ProviderEvent => OFProviderEvent,
  ProviderEventDetails,
  ProviderState,
  Value
}
import zio._
import zio.test._
import zio.openfeature.internal.{ManagedProvider, ProviderEvaluations}

/** An event a provider reported in an earlier cycle of its wrapper belongs to that cycle: once a swap away from the
  * provider has ended that cycle and a swap back has started a new one, the old event must not reach the new
  * registration.
  */
object OldCycleEventAfterSwapBackSpec extends ZIOSpecDefault {

  /** Emits on the test's cue. Its `shutdown()` leaves the SDK emitter alone, like the testkit's providers, and can run
    * a hook. Its second `initialize()` can be gated.
    */
  final class Cue(name: String) extends EventProvider {
    val inits          = new AtomicInteger(0)
    val shutdowns      = new AtomicInteger(0)
    val onNextShutdown = new AtomicReference[() => Unit](null)

    override def getMetadata: Metadata                      = new Metadata { override def getName: String = name }
    override def initialize(ctx: OFEvaluationContext): Unit = { inits.incrementAndGet(); () }
    override def shutdown(): Unit                           = {
      shutdowns.incrementAndGet()
      Option(onNextShutdown.getAndSet(null)).foreach(_.apply())
    }

    def reportError(details: ProviderEventDetails): Awaitable = emit(OFProviderEvent.PROVIDER_ERROR, details)

    def reportMarker(): Awaitable =
      emit(
        OFProviderEvent.PROVIDER_CONFIGURATION_CHANGED,
        ProviderEventDetails.builder().flagsChanged(java.util.List.of(Marker)).build()
      )

    override def getBooleanEvaluation(k: String, d: java.lang.Boolean, c: OFEvaluationContext) =
      ProviderEvaluations.of[java.lang.Boolean](java.lang.Boolean.TRUE, "STATIC")
    override def getStringEvaluation(k: String, d: String, c: OFEvaluationContext): ProviderEvaluation[String] =
      ProviderEvaluations.of[String](d, "DEFAULT")
    override def getIntegerEvaluation(k: String, d: java.lang.Integer, c: OFEvaluationContext) =
      ProviderEvaluations.of[java.lang.Integer](d, "DEFAULT")
    override def getDoubleEvaluation(k: String, d: java.lang.Double, c: OFEvaluationContext) =
      ProviderEvaluations.of[java.lang.Double](d, "DEFAULT")
    override def getObjectEvaluation(k: String, d: Value, c: OFEvaluationContext): ProviderEvaluation[Value] =
      ProviderEvaluations.of[Value](d, "DEFAULT")
  }

  /** `initialize()` waits for `gate`, so the swap to it is in flight while the test acts. */
  final class Gated(name: String) extends EventProvider {
    val entered = new CountDownLatch(1)
    val gate    = new CountDownLatch(1)

    override def getMetadata: Metadata                      = new Metadata { override def getName: String = name }
    override def initialize(ctx: OFEvaluationContext): Unit = {
      entered.countDown(); gate.await(10, TimeUnit.SECONDS); ()
    }
    override def shutdown(): Unit = gate.countDown()

    override def getBooleanEvaluation(k: String, d: java.lang.Boolean, c: OFEvaluationContext) =
      ProviderEvaluations.of[java.lang.Boolean](d, "DEFAULT")
    override def getStringEvaluation(k: String, d: String, c: OFEvaluationContext): ProviderEvaluation[String] =
      ProviderEvaluations.of[String](d, "DEFAULT")
    override def getIntegerEvaluation(k: String, d: java.lang.Integer, c: OFEvaluationContext) =
      ProviderEvaluations.of[java.lang.Integer](d, "DEFAULT")
    override def getDoubleEvaluation(k: String, d: java.lang.Double, c: OFEvaluationContext) =
      ProviderEvaluations.of[java.lang.Double](d, "DEFAULT")
    override def getObjectEvaluation(k: String, d: Value, c: OFEvaluationContext): ProviderEvaluation[Value] =
      ProviderEvaluations.of[Value](d, "DEFAULT")
  }

  /** An error's details whose first `getMessage()` parks the calling thread until `release`: the wrapper's event
    * callback reads the message before it checks its cycle and the provider, so the hold spans the swap back.
    */
  final class HeldDetails(message: String) extends ProviderEventDetails(ProviderEventDetails.builder()) {
    setMessage(message)
    val reached                     = new CountDownLatch(1)
    val release                     = new CountDownLatch(1)
    private val armed               = new AtomicBoolean(true)
    override def getMessage: String = {
      if (armed.compareAndSet(true, false)) {
        reached.countDown()
        release.await(10, TimeUnit.SECONDS)
      }
      super.getMessage
    }
  }

  private val Marker = "after-the-stale-event"

  private def await(l: CountDownLatch): UIO[Boolean] =
    ZIO.attemptBlocking(l.await(10, TimeUnit.SECONDS)).orDie

  // Awaitable.await() ignores interrupts.
  private def awaitDone(a: => Awaitable): UIO[Unit] =
    ZIO.attemptBlocking(a.await()).orDie.disconnect.timeout(10.seconds).unit

  // The swap away has ended x's cycle: the SDK's shutdown reached x and the wrapper closed that cycle's lane.
  private def oldCycleEnded(x: Cue): UIO[Boolean] =
    Live.live(
      ZIO
        .succeed(
          x.shutdowns.get() >= 1 && ManagedProvider.existing(x).exists(w => w.shutDownInCycle && !w.shutDownRunning)
        )
        .repeatUntil(identity)
        .timeout(10.seconds)
        .map(_.isDefined)
    )

  private def build(x: Cue, api: OpenFeatureAPI): ZIO[Scope, Throwable, (FeatureFlags, FeatureFlagsAdmin)] =
    FeatureFlags
      .fromProvider(x, FeatureFlagsConfig.default.withIsolatedApi, statusRef = None, apiOverride = Some(api))
      .build
      .map(env => (env.get[FeatureFlags], env.get[FeatureFlagsAdmin]))

  /** After the swap back: release the held callback, then let x report a marker through its new cycle. The marker
    * follows anything the old callback put on the new cycle's lane, so once its handler ran that event has been
    * applied.
    */
  private def releaseThenDrain(
    ff: FeatureFlags,
    admin: FeatureFlagsAdmin,
    x: Cue,
    held: HeldDetails,
    reported: => Awaitable
  ): ZIO[Scope, Nothing, (ProviderStatus, Int)] =
    for {
      errors <- ZIO.succeed(new CopyOnWriteArrayList[String]())
      _    <- ZIO.acquireRelease(admin.onProviderError((t, _) => ZIO.succeed(errors.add(t.getMessage)).unit))(identity)
      seen <- Promise.make[Nothing, Unit]
      _    <- ZIO.acquireRelease(
        admin.onConfigurationChanged((flags, _) => seen.succeed(()).when(flags.contains(Marker)).unit)
      )(identity)
      _      <- ZIO.succeed(held.release.countDown())
      _      <- awaitDone(reported)
      _      <- ZIO.succeed(x.reportMarker())
      _      <- seen.await.timeout(10.seconds)
      status <- ff.providerStatus
      count  <- ZIO.succeed(errors.size)
    } yield (status, count)

  def spec = suite("OldCycleEventAfterSwapBackSpec")(
    test("an error reported while being swapped out, applied after the swap back, leaves the provider Ready") {
      val api  = OpenFeatureAPI.createIsolated()
      val x    = new Cue("x")
      val y    = new Gated("y")
      val held = new HeldDetails("x: connection lost while being swapped out")
      ZIO.scoped {
        for {
          _     <- ZIO.addFinalizer(ZIO.succeed { y.gate.countDown(); held.release.countDown() })
          built <- build(x, api)
          (ff, admin) = built
          swap               <- admin.setProvider(y).either.fork
          _                  <- await(y.entered)
          reported           <- ZIO.succeed(x.reportError(held))
          inCallback         <- await(held.reached)
          _                  <- ZIO.succeed(y.gate.countDown())
          away               <- swap.join
          ended              <- oldCycleEnded(x)
          back               <- admin.setProvider(x).either
          readyAfterSwapBack <- ff.providerStatus
          drained            <- releaseThenDrain(ff, admin, x, held, reported)
          (status, errorsDelivered) = drained
          slot <- ZIO.succeed(api.getClient().getProviderState)
        } yield assertTrue(
          inCallback,
          away.isRight,
          ended,
          back.isRight,
          readyAfterSwapBack == ProviderStatus.Ready,
          slot == ProviderState.READY,
          status == ProviderStatus.Ready,
          errorsDelivered == 0
        )
      }
    },
    test("an error reported from the provider's shutdown, applied after the swap back, leaves the provider Ready") {
      val api      = OpenFeatureAPI.createIsolated()
      val x        = new Cue("x")
      val y        = new Gated("y")
      val held     = new HeldDetails("x: connection closed by shutdown()")
      val reported = new AtomicReference[Awaitable](Awaitable.FINISHED)
      x.onNextShutdown.set(() => reported.set(x.reportError(held)))
      ZIO.scoped {
        for {
          _     <- ZIO.addFinalizer(ZIO.succeed { y.gate.countDown(); held.release.countDown() })
          built <- build(x, api)
          (ff, admin) = built
          _                  <- ZIO.succeed(y.gate.countDown())
          away               <- admin.setProvider(y).either
          inCallback         <- await(held.reached)
          ended              <- oldCycleEnded(x)
          back               <- admin.setProvider(x).either
          readyAfterSwapBack <- ff.providerStatus
          drained            <- releaseThenDrain(ff, admin, x, held, reported.get())
          (status, errorsDelivered) = drained
          slot <- ZIO.succeed(api.getClient().getProviderState)
        } yield assertTrue(
          inCallback,
          away.isRight,
          ended,
          back.isRight,
          readyAfterSwapBack == ProviderStatus.Ready,
          slot == ProviderState.READY,
          status == ProviderStatus.Ready,
          errorsDelivered == 0
        )
      }
    }
  ) @@ TestAspect.sequential @@ TestAspect.withLiveClock @@ TestAspect.timeout(60.seconds)
}
