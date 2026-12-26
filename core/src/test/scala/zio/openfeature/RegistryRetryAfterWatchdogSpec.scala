package zio.openfeature

import zio._
import zio.test._
import zio.openfeature.SharedApiFixtures._
import zio.openfeature.internal.{ManagedProvider, ProviderEvaluations, ProviderRegistration}
import dev.openfeature.sdk.{
  EvaluationContext => OFEvaluationContext,
  EventProvider,
  Metadata,
  OpenFeatureAPI,
  ProviderEvent,
  ProviderEventDetails,
  ProviderState,
  Value
}
import java.util.concurrent.{CountDownLatch, TimeUnit}
import java.util.concurrent.atomic.AtomicInteger

/** A registry build whose provider outlasts its init timeout fails, and the init watchdog may shut that provider down
  * while its `initialize()` still runs. When that call then returns normally, the SDK records the registration READY. A
  * later `getClient` must not hand out a Ready client served by a provider shut down since it last initialized: it
  * initializes the provider again, or fails. The watchdog is fired with the `TestClock`; whether its shutdown wins the
  * race with the build's release is not this spec's concern, so each test shuts the provider down itself as the
  * watchdog does (a no-op when the watchdog already did).
  */
object RegistryRetryAfterWatchdogSpec extends ZIOSpecDefault {

  // initialize() #1 waits for `release` (the gate, which shutdown() opens, unless given another), then returns
  // normally; any later one returns at once.
  class SlowFirstStart(release: Option[CountDownLatch] = None) extends Gated {
    val inits                                               = new AtomicInteger(0)
    val returned                                            = new CountDownLatch(1)
    override def initialize(ctx: OFEvaluationContext): Unit =
      if (inits.incrementAndGet() == 1) { release.getOrElse(gate).await(); returned.countDown() }
  }

  // shutdown() blocks until `finish`; initialize() #1 returns once shutdown() has been entered.
  final class SlowShutdown extends SlowFirstStart() {
    val finish                    = new CountDownLatch(1)
    override def shutdown(): Unit = { super.shutdown(); finish.await(10, TimeUnit.SECONDS): Unit }
  }

  // initialize() waits for `release`; `report` emits PROVIDER_ERROR meanwhile, so the slot leaves NOT_READY.
  final class ReportsErrorThenWaits extends EventProvider {
    val inits   = new AtomicInteger(0)
    val release = new CountDownLatch(1)
    @scala.annotation.nowarn("msg=deprecated")
    override def getMetadata: Metadata                      = new Metadata { override def getName: String = "reports" }
    override def initialize(ctx: OFEvaluationContext): Unit = {
      inits.incrementAndGet()
      release.await(10, TimeUnit.SECONDS): Unit
    }
    def report(): Unit = { emit(ProviderEvent.PROVIDER_ERROR, ProviderEventDetails.builder().build()).await(); () }
    override def getBooleanEvaluation(k: String, d: java.lang.Boolean, c: OFEvaluationContext) =
      ProviderEvaluations.of[java.lang.Boolean](d, "STATIC")
    override def getStringEvaluation(k: String, d: String, c: OFEvaluationContext) = ProviderEvaluations.of(d, "STATIC")
    override def getIntegerEvaluation(k: String, d: java.lang.Integer, c: OFEvaluationContext) =
      ProviderEvaluations.of(d, "STATIC")
    override def getDoubleEvaluation(k: String, d: java.lang.Double, c: OFEvaluationContext) =
      ProviderEvaluations.of(d, "STATIC")
    override def getObjectEvaluation(k: String, d: Value, c: OFEvaluationContext) = ProviderEvaluations.of(d, "STATIC")
  }

  private val initTimeout = 1.minute

  private def until(label: String)(cond: => Boolean): IO[String, Unit] =
    Live.live(
      ZIO
        .succeed(cond)
        .repeat(Schedule.spaced(5.millis) *> Schedule.recurUntil[Boolean](identity))
        .unit
        .timeoutFail(label)(10.seconds)
    )

  // The wrapper of `provider`, bound in `api`'s slot "x", once the slot reads `state`.
  private def bound(api: OpenFeatureAPI, provider: dev.openfeature.sdk.FeatureProvider, state: ProviderState) = {
    val wrapper = ManagedProvider(provider)
    ZIO.attemptBlocking(api.setProvider("x", wrapper)) *>
      until(s"slot not $state")(api.getClient("x").getProviderState == state).as(wrapper)
  }

  private def stateOf(api: OpenFeatureAPI) = api.getClient("x").getProviderState

  private def registry =
    RegistryRecording.registryProbe.flatMap(probe =>
      FeatureFlagRegistry
        .fromProvider(new Gated(open = true), FeatureFlagsConfig.default.withInitTimeout(initTimeout), probe)
        .build
        .map(_.get[FeatureFlagRegistry])
    )

  // A shutdown before initialize() is entered ends no cycle of it: the call then starts a fresh one, and a retry has
  // nothing to initialize again.
  private def entered(provider: SlowFirstStart) =
    until("initialize() not entered")(provider.inits.get == 1)

  // The first getClient, failed by the watchdog once the provider's initialize() has been entered.
  private def timedOut(reg: FeatureFlagRegistry, provider: SlowFirstStart) =
    reg
      .getClient("payments")
      .either
      .fork
      .flatMap(fiber =>
        entered(provider) *> (TestClock.adjust(initTimeout) *> fiber.poll).repeatUntil(_.isDefined) *> fiber.join
      )

  private def shutDownAsWatchdog(provider: Gated) =
    ZIO.attemptBlocking(ManagedProvider.existing(provider).foreach(_.shutDownByLibrary()))

  private def returned(provider: SlowFirstStart) =
    ZIO.attemptBlocking(provider.returned.await(10, TimeUnit.SECONDS))

  private def failedWith(result: Either[FeatureFlagError, FeatureFlags])(p: Throwable => Boolean) =
    result.left.exists {
      case FeatureFlagError.ProviderInitializationFailed(cause) => p(cause)
      case _                                                    => false
    }

  def spec = suite("RegistryRetryAfterWatchdogSpec")(
    test("getClient after the init watchdog shut a domain's provider down initializes it again before serving it") {
      val provider = new SlowFirstStart
      ZIO.scoped {
        for {
          reg    <- registry
          _      <- reg.setProvider("payments", provider)
          first  <- timedOut(reg, provider)
          _      <- shutDownAsWatchdog(provider)
          back   <- returned(provider)
          second <- reg.getClient("payments").either
          status <- ZIO.foreach(second.toOption)(_.providerStatus)
          counts = (provider.inits.get, provider.shutdowns.get)
        } yield assertTrue(first.isLeft, back, status.contains(ProviderStatus.Ready), counts == ((2, 1)))
      }
    },
    test(
      "a retry while the shut-down provider's first initialize() still runs fails, and the next one initializes it again"
    ) {
      val release  = new CountDownLatch(1)
      val provider = new SlowFirstStart(Some(release))
      ZIO.scoped {
        for {
          reg    <- registry
          _      <- reg.setProvider("payments", provider)
          first  <- timedOut(reg, provider)
          _      <- shutDownAsWatchdog(provider)
          during <- reg.getClient("payments").either
          initsDuring = provider.inits.get
          _      <- ZIO.succeed(release.countDown())
          back   <- returned(provider)
          after  <- reg.getClient("payments").either
          status <- ZIO.foreach(after.toOption)(_.providerStatus)
          counts = (provider.inits.get, provider.shutdowns.get)
        } yield assertTrue(
          first.isLeft,
          failedWith(during)(_.isInstanceOf[ProviderRegistration.StillInitializing]),
          initsDuring == 1,
          back,
          status.contains(ProviderStatus.Ready),
          counts == ((2, 1))
        )
      }
    },
    suite("retryWrapped")(
      test("a wrapper never shut down is left as it is: no reset, no second initialize()") {
        val provider = new Counting(open = true)
        val api      = OpenFeatureAPI.createIsolated()
        for {
          wrapper <- bound(api, provider, ProviderState.READY)
          _ <- ZIO.attemptBlocking(ProviderRegistration.retryWrapped(api, "x", wrapper, wrapper.shutdownsReceived))
          after = (provider.inits.get, stateOf(api))
          _ <- ZIO.attemptBlocking(api.shutdown())
        } yield assertTrue(after == ((1, ProviderState.READY)))
      },
      test("a retry fenced by a shutdown after it began leaves the registration as it is") {
        val provider = new Counting(open = true)
        val api      = OpenFeatureAPI.createIsolated()
        for {
          wrapper <- bound(api, provider, ProviderState.READY)
          seen = wrapper.shutdownsReceived
          _     <- ZIO.attemptBlocking(wrapper.shutDownByLibrary())
          retry <- ZIO.attemptBlocking(ProviderRegistration.retryWrapped(api, "x", wrapper, seen)).either
          after = (provider.inits.get, stateOf(api))
          _ <- ZIO.attemptBlocking(api.shutdown())
        } yield assertTrue(
          retry.left.exists(_.isInstanceOf[ManagedProvider.ShutDownBeforeInitialize]),
          after == ((1, ProviderState.READY))
        )
      },
      test("a shut-down wrapper whose initialize() still runs is refused although its slot left NOT_READY") {
        val provider = new ReportsErrorThenWaits
        val api      = OpenFeatureAPI.createIsolated()
        for {
          wrapper <- bound(api, provider, ProviderState.NOT_READY)
          _       <- until("initialize() not entered")(provider.inits.get == 1)
          _       <- ZIO.attemptBlocking(provider.report())
          _       <- until("slot not ERROR")(stateOf(api) == ProviderState.ERROR)
          _       <- ZIO.attemptBlocking(wrapper.shutDownByLibrary())
          retry   <- ZIO
            .attemptBlocking(ProviderRegistration.retryWrapped(api, "x", wrapper, wrapper.shutdownsReceived))
            .either
          initsDuring = provider.inits.get
          _ <- ZIO.succeed(provider.release.countDown())
          _ <- until("initialize() still running")(!wrapper.initUnfinished)
          _ <- ZIO.attemptBlocking(ProviderRegistration.retryWrapped(api, "x", wrapper, wrapper.shutdownsReceived))
          after = provider.inits.get
          _ <- ZIO.attemptBlocking(api.shutdown())
        } yield assertTrue(
          retry.left.exists(_.isInstanceOf[ProviderRegistration.StillInitializing]),
          initsDuring == 1,
          after == 2
        )
      },
      test(
        "a retry while the wrapper's shutdown() still runs is refused, and one after it returns initializes it again"
      ) {
        val provider = new SlowShutdown
        val api      = OpenFeatureAPI.createIsolated()
        for {
          wrapper  <- bound(api, provider, ProviderState.NOT_READY)
          _        <- entered(provider)
          shutting <- ZIO.attemptBlocking(wrapper.shutDownByLibrary()).fork
          back     <- returned(provider)
          _        <- until("slot not READY")(stateOf(api) == ProviderState.READY)
          during   <- ZIO
            .attemptBlocking(ProviderRegistration.retryWrapped(api, "x", wrapper, wrapper.shutdownsReceived))
            .either
          initsDuring = provider.inits.get
          _ <- ZIO.succeed(provider.finish.countDown())
          _ <- shutting.join
          _ <- ZIO.attemptBlocking(ProviderRegistration.retryWrapped(api, "x", wrapper, wrapper.shutdownsReceived))
          after = (provider.inits.get, stateOf(api))
          _ <- ZIO.attemptBlocking(api.shutdown())
        } yield assertTrue(
          back,
          during.left.exists(_.getMessage.contains("still shutting down")),
          initsDuring == 1,
          after == ((2, ProviderState.READY))
        )
      },
      test("a provider registered without the library's wrapper is not reset") {
        val provider = new Counting(open = true)
        val api      = OpenFeatureAPI.createIsolated()
        for {
          _ <- ZIO.attemptBlocking(api.setProvider("x", provider))
          _ <- until("slot not READY")(stateOf(api) == ProviderState.READY)
          _ <- ProviderRegistration.retryFailedInitialization(api, Some("x"), provider, 5.seconds, () => false)
          after = (provider.inits.get, stateOf(api))
          _ <- ZIO.attemptBlocking(api.shutdown())
        } yield assertTrue(after == ((1, ProviderState.READY)))
      }
    )
  ) @@ TestAspect.sequential @@ TestAspect.timeout(2.minutes)
}
