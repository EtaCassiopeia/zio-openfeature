package zio.openfeature.extras

import zio._
import zio.test._
import zio.openfeature.{FeatureFlagError, FeatureFlagRegistry, FeatureFlags, FeatureFlagsConfig, ProviderStatus}
import zio.openfeature.internal.ProviderEvaluations
import dev.openfeature.sdk.{
  EvaluationContext => OFEvaluationContext,
  ErrorCode,
  FeatureProvider,
  ImmutableContext,
  Metadata,
  ProviderEvaluation,
  ProviderState,
  Value
}
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.{AtomicInteger, AtomicReference}

object DeferredProviderSpec extends ZIOSpecDefault {

  private val ctx: OFEvaluationContext = new ImmutableContext()

  /** A ready delegate answering a fixed boolean; records its initialize() thread and shutdown() count. */
  private class RecordingProvider(
    value: Boolean,
    shutdowns: AtomicInteger = new AtomicInteger(0),
    initThread: AtomicReference[String] = new AtomicReference[String](null)
  ) extends FeatureProvider {
    @scala.annotation.nowarn("msg=deprecated")
    override def getMetadata: Metadata                    = new Metadata { override def getName: String = "delegate" }
    override def getState: ProviderState                  = ProviderState.READY
    override def initialize(c: OFEvaluationContext): Unit = { initThread.set(Thread.currentThread().getName); () }
    override def shutdown(): Unit                         = { shutdowns.incrementAndGet(); () }
    def shutdownCount: Int                                = shutdowns.get()
    def initThreadName: String                            = initThread.get()
    override def getBooleanEvaluation(k: String, d: java.lang.Boolean, c: OFEvaluationContext) =
      ProviderEvaluations.of(java.lang.Boolean.valueOf(value), "STATIC")
    override def getStringEvaluation(k: String, d: String, c: OFEvaluationContext) =
      ProviderEvaluations.of(d, "DEFAULT")
    override def getIntegerEvaluation(k: String, d: java.lang.Integer, c: OFEvaluationContext) =
      ProviderEvaluations.of(d, "DEFAULT")
    override def getDoubleEvaluation(k: String, d: java.lang.Double, c: OFEvaluationContext) =
      ProviderEvaluations.of(d, "DEFAULT")
    override def getObjectEvaluation(k: String, d: Value, c: OFEvaluationContext) = ProviderEvaluations.of(d, "DEFAULT")
  }

  def spec = suite("DeferredProviderSpec")(
    test("reports not domain-scoped until its provider is built, so two domains can bind it; then the provider's") {
      val building = new CountDownLatch(1)
      val proceed  = new CountDownLatch(1)
      val deferred = new DeferredProvider("deferred")(() => {
        building.countDown()
        proceed.await()
        new RecordingProvider(true) { override def isDomainScoped(): Boolean = true }
      })
      val api = dev.openfeature.sdk.OpenFeatureAPI.createIsolated()
      for {
        before <- ZIO.succeed(deferred.isDomainScoped())
        _      <- ZIO.attemptBlocking(api.setProvider("a", deferred))
        _      <- ZIO.attemptBlocking(building.await())
        // Still building: the SDK's domain-scoped check lets the same instance into a second domain.
        bound <- ZIO.attemptBlocking(api.setProvider("b", deferred)).either
        _     <- ZIO.succeed(proceed.countDown())
        _     <- ZIO.succeed(deferred.isDomainScoped()).repeatUntil(identity).timeout(10.seconds)
        after <- ZIO.succeed(deferred.isDomainScoped())
        _     <- ZIO.attemptBlocking(api.shutdown())
      } yield assertTrue(!before, bound.isRight, after)
    } @@ TestAspect.withLiveClock,
    test("a registry whose default is a chain with a domain-scoped DeferredProvider refuses a second domain") {
      val deferred = DeferredProvider("deferred")(() =>
        new RecordingProvider(true) { override def isDomainScoped(): Boolean = true }
      )
      val chain = FeatureFlags.multiProvider(List[FeatureProvider](deferred))
      ZIO.scoped {
        for {
          registry <- FeatureFlagRegistry.fromProvider(chain).build.map(_.get[FeatureFlagRegistry])
          first    <- registry.getClient("checkout")
          status   <- first.providerStatus
          second   <- registry.getClient("search").either
          value    <- first.boolean("flag", false)
        } yield assertTrue(
          status == ProviderStatus.Ready,
          second.left.exists(_.isInstanceOf[FeatureFlagError.ProviderInitializationFailed]),
          value
        )
      }
    } @@ TestAspect.withLiveClock,
    test("initialize after shutdown fails with FatalError instead of silently reporting ready") {
      val dp = DeferredProvider("d")(() => new RecordingProvider(true))
      dp.initialize(ctx)
      dp.shutdown()
      val thrown = scala.util.Try(dp.initialize(ctx)).failed.toOption
      assertTrue(thrown.exists(_.isInstanceOf[dev.openfeature.sdk.exceptions.FatalError]))
    },
    test("initialize after a failed start fails with FatalError") {
      val attempts = new AtomicInteger(0)
      val dp       = DeferredProvider("d") { () =>
        attempts.incrementAndGet()
        throw new RuntimeException("construction boom")
      }
      val first  = scala.util.Try(dp.initialize(ctx)).failed.toOption
      val second = scala.util.Try(dp.initialize(ctx)).failed.toOption
      assertTrue(
        first.exists(_.getMessage == "construction boom"),
        second.exists(_.isInstanceOf[dev.openfeature.sdk.exceptions.FatalError]),
        attempts.get() == 1
      )
    },
    test("a second initialize while active is still a no-op") {
      val inits = new AtomicInteger(0)
      val dp    = DeferredProvider("d") { () => inits.incrementAndGet(); new RecordingProvider(true) }
      dp.initialize(ctx)
      dp.initialize(ctx)
      assertTrue(inits.get() == 1, dp.getBooleanEvaluation("flag", false, ctx).getValue.booleanValue())
    },
    test("re-registering a shut-down DeferredProvider does not leave the layer Ready") {
      val dp = DeferredProvider("d")(() => new RecordingProvider(true))
      dp.initialize(ctx)
      dp.shutdown()
      ZIO.scoped(FeatureFlags.fromProvider(dp, FeatureFlagsConfig.default).build).either.map(r => assertTrue(r.isLeft))
    },
    // AC5: no NPE pre-construction; typed PROVIDER_NOT_READY
    test("pre-construction evaluation returns a typed PROVIDER_NOT_READY, not an NPE") {
      val dp   = DeferredProvider("d")(() => new RecordingProvider(true))
      val eval = dp.getBooleanEvaluation("flag", false, ctx)
      assertTrue(
        eval.getErrorCode == ErrorCode.PROVIDER_NOT_READY,
        !eval.getValue.booleanValue(),
        dp.getState == ProviderState.NOT_READY,
        dp.getMetadata.getName == "d"
      )
    },
    // AC5: shutdown() racing an in-flight initialize() shuts the delegate down exactly once
    test("shutdown during initialize shuts the freshly built delegate down once") {
      val constructing = new CountDownLatch(1)
      val release      = new CountDownLatch(1)
      val delegate     = new RecordingProvider(true)
      val dp           = DeferredProvider("d") { () =>
        constructing.countDown()
        release.await()
        delegate
      }
      for {
        fiber <- ZIO.attemptBlocking(dp.initialize(ctx)).fork
        _     <- ZIO.attemptBlocking(constructing.await())
        _     <- ZIO.succeed(dp.shutdown())
        _     <- ZIO.succeed(release.countDown())
        init  <- fiber.join.either
        sd    <- ZIO.succeed(delegate.shutdownCount)
        st    <- ZIO.succeed(dp.getState)
      } yield assertTrue(
        sd == 1,
        st == ProviderState.NOT_READY,
        // The overtaken initialize must not report success, or the SDK would mark the provider ready.
        init.left.toOption.exists(_.isInstanceOf[dev.openfeature.sdk.exceptions.FatalError])
      )
    } @@ TestAspect.withLiveClock,
    // AC5: delegate.initialize throwing shuts the delegate down once and does not wedge in Constructing
    test("delegate.initialize throwing shuts the delegate down and reports not-ready") {
      val delegateShutdowns = new AtomicInteger(0)
      val delegate          = new RecordingProvider(true, delegateShutdowns) {
        override def initialize(c: OFEvaluationContext): Unit = throw new RuntimeException("init boom")
      }
      val dp = DeferredProvider("d")(() => delegate)
      for {
        res <- ZIO.attempt(dp.initialize(ctx)).either
        sd  <- ZIO.succeed(delegateShutdowns.get())
        st  <- ZIO.succeed(dp.getState)
      } yield assertTrue(res.isLeft, sd == 1, st == ProviderState.NOT_READY)
    },
    test("a delegate whose shutdown also fails after a failed initialize still fails with the initialize error") {
      // Caught by hand: a StackOverflowError would be fatal inside ZIO.attempt or Try.
      def initializeThrown(shutdownError: Throwable): Throwable = {
        val delegate = new RecordingProvider(true) {
          override def initialize(c: OFEvaluationContext): Unit = throw new RuntimeException("init boom")
          override def shutdown(): Unit                         = throw shutdownError
        }
        try { DeferredProvider("d")(() => delegate).initialize(ctx); null }
        catch { case t: Throwable => t }
      }
      for {
        overflow <- ZIO.succeed(initializeThrown(new StackOverflowError("shutdown overflow")))
        failure  <- ZIO.succeed(initializeThrown(new IllegalStateException("shutdown failed")))
      } yield assertTrue(
        overflow.getMessage == "init boom",
        overflow.getSuppressed.map(_.getMessage).toList == List("shutdown overflow"),
        failure.getMessage == "init boom",
        failure.getSuppressed.map(_.getMessage).toList == List("shutdown failed")
      )
    },
    // AC5: works through fromProviderAsync; initialize runs off the caller thread (on the SDK executor)
    test("works through fromProviderAsync and constructs off the caller thread") {
      val delegate = new RecordingProvider(true)
      val dp       = DeferredProvider("deferred")(() => delegate)
      for {
        callerThread <- ZIO.succeed(Thread.currentThread().getName)
        result       <- ZIO.scoped {
          FeatureFlags.fromProviderAsync(dp).build.map(_.get[FeatureFlags]).flatMap { ff =>
            for {
              status <- ff.awaitReady(10.seconds)
              v      <- ff.boolean("flag", false)
              it     <- ZIO.succeed(delegate.initThreadName)
            } yield assertTrue(
              status == ProviderStatus.Ready,
              v,                 // delegate answers true once active
              it != null,        // initialize actually ran
              it != callerThread // ...on the SDK executor, not the caller's thread
            )
          }
        }
      } yield result
    } @@ TestAspect.withLiveClock,
    // AC5: works through an async multi-provider config layer
    test("works through an async multi-provider config layer") {
      val delegate = new RecordingProvider(true)
      val dp       = DeferredProvider("deferred-multi")(() => delegate)
      val other    = new RecordingProvider(false)
      ZIO.scoped {
        FeatureFlags
          .fromProvider(FeatureFlags.multiProvider(List(dp, other)), FeatureFlagsConfig.default.withAsyncInit)
          .build
          .map(_.get[FeatureFlags])
          .flatMap { ff =>
            for {
              status <- ff.awaitReady(10.seconds)
              v      <- ff.boolean("flag", false)
            } yield assertTrue(status == ProviderStatus.Ready, v)
          }
      }
    } @@ TestAspect.withLiveClock
  ) @@ TestAspect.sequential
}
