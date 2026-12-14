package zio.openfeature.extras

import zio.openfeature.internal.ProviderEvaluations
import zio.openfeature.{FeatureFlagError, FeatureFlags, FeatureFlagsAdmin, ProviderStatus}

import dev.openfeature.sdk.{
  EvaluationContext => OFEvaluationContext,
  EventProvider,
  FeatureProvider,
  Metadata,
  ProviderEvaluation,
  ProviderEventDetails,
  Value
}
import dev.openfeature.sdk.ImmutableContext
import dev.openfeature.sdk.exceptions.FatalError
import zio._
import zio.test._
import java.util.concurrent.atomic.AtomicInteger

// A CachingProvider or CircuitBreakerProvider is single-use: installed again after a shutdown, it refuses with a
// FatalError rather than serve without its delegate's events, and the instance keeps the provider it had.
object WrapperReinstallSpec extends ZIOSpecDefault {

  /** A restartable event-emitting delegate: initialize() after shutdown() serves again, and shutdown() leaves its own
    * emitter open so it can report in its next cycle.
    */
  final private class Restartable(name: String) extends EventProvider {
    val inits     = new AtomicInteger(0)
    val shutdowns = new AtomicInteger(0)

    @scala.annotation.nowarn("msg=deprecated")
    override def getMetadata: Metadata                      = new Metadata { override def getName: String = name }
    override def initialize(ctx: OFEvaluationContext): Unit = { inits.incrementAndGet(); () }
    override def shutdown(): Unit                           = { shutdowns.incrementAndGet(); () }

    override def getBooleanEvaluation(
      k: String,
      d: java.lang.Boolean,
      c: OFEvaluationContext
    ): ProviderEvaluation[java.lang.Boolean] =
      ProviderEvaluations.of[java.lang.Boolean](java.lang.Boolean.TRUE, "STATIC")
    override def getStringEvaluation(k: String, d: String, c: OFEvaluationContext): ProviderEvaluation[String] =
      ProviderEvaluations.of(d, "STATIC")
    override def getIntegerEvaluation(
      k: String,
      d: java.lang.Integer,
      c: OFEvaluationContext
    ): ProviderEvaluation[java.lang.Integer] = ProviderEvaluations.of(d, "STATIC")
    override def getDoubleEvaluation(
      k: String,
      d: java.lang.Double,
      c: OFEvaluationContext
    ): ProviderEvaluation[java.lang.Double] = ProviderEvaluations.of(d, "STATIC")
    override def getObjectEvaluation(k: String, d: Value, c: OFEvaluationContext): ProviderEvaluation[Value] =
      ProviderEvaluations.of(d, "STATIC")

    def reportError(): Task[Unit] =
      ZIO.attemptBlocking(
        emitProviderError(ProviderEventDetails.builder().message("backend unreachable").build()).await()
      )
  }

  /** How long a delegate event may take to reach the instance; delivery takes milliseconds when it is not dropped. */
  private val Delivery = 5.seconds

  private def shutdownsReach(delegate: Restartable, n: Int): UIO[Boolean] =
    ZIO
      .succeed(delegate.shutdowns.get() >= n)
      .repeatUntil(identity)
      .timeout(Delivery)
      .map(_.isDefined)

  private def setProvider(admin: FeatureFlagsAdmin, p: FeatureProvider): Task[Unit] =
    admin.setProvider(p).mapError(e => new RuntimeException(s"setProvider failed: $e"))

  private val Refusal = "was shut down; create a new instance"

  private def refused(e: FeatureFlagError): Boolean = e match {
    case FeatureFlagError.ProviderInitializationFailed(cause) =>
      cause.isInstanceOf[FatalError] && String.valueOf(cause.getMessage).contains(Refusal)
    case _ => false
  }

  final private case class SwapBack(
    refusal: Boolean,
    status: ProviderStatus,
    evaluation: Either[String, Boolean],
    inits: Int,
    shutdowns: Int
  )

  /** Install `wrapper`, swap to another provider, wait for the SDK to shut `wrapper` down, then try to swap back. */
  private def swapBack(delegate: Restartable, wrapper: FeatureProvider): Task[SwapBack] =
    ZIO.scoped {
      for {
        env <- FeatureFlags.fromProvider(wrapper).build
        ff    = env.get[FeatureFlags]
        admin = env.get[FeatureFlagsAdmin]
        _      <- setProvider(admin, new Restartable("other"))
        _      <- shutdownsReach(delegate, 1)
        back   <- admin.setProvider(wrapper).either
        status <- ff.providerStatus
        eval   <- ff.boolean("flag", default = false).mapError(_.toString).either
        inits  <- ZIO.succeed(delegate.inits.get())
        shuts  <- ZIO.succeed(delegate.shutdowns.get())
      } yield SwapBack(back.left.exists(refused), status, eval, inits, shuts)
    }

  /** Build on `wrapper` and release, then build on it again; returns whether the second build was refused. */
  private def rebuild(delegate: Restartable, wrapper: FeatureProvider): Task[(Boolean, Int)] =
    for {
      _     <- ZIO.scoped(FeatureFlags.fromProvider(wrapper).build.unit)
      _     <- shutdownsReach(delegate, 1)
      again <- ZIO.scoped(FeatureFlags.fromProvider(wrapper).build.unit).either
    } yield (
      // A build fails with what initialize() threw.
      again.left.exists {
        case e: FeatureFlagError => refused(e)
        case e: FatalError       => String.valueOf(e.getMessage).contains(Refusal)
        case _                   => false
      },
      delegate.inits.get()
    )

  /** initialize(), shutdown(), initialize() on the wrapper directly. */
  private def direct(wrapper: FeatureProvider): Task[Either[Throwable, Unit]] = {
    val ctx = new ImmutableContext()
    ZIO.attemptBlocking { wrapper.initialize(ctx); wrapper.shutdown() } *>
      ZIO.attemptBlocking(wrapper.initialize(ctx)).either.flatMap(r => ZIO.attemptBlocking(wrapper.shutdown()).as(r))
  }

  /** A plain provider, not an EventProvider. */
  final private class Plain extends FeatureProvider {
    val inits     = new AtomicInteger(0)
    val shutdowns = new AtomicInteger(0)
    @scala.annotation.nowarn("msg=deprecated")
    override def getMetadata: Metadata                      = new Metadata { override def getName: String = "plain" }
    override def initialize(ctx: OFEvaluationContext): Unit = { inits.incrementAndGet(); () }
    override def shutdown(): Unit                           = { shutdowns.incrementAndGet(); () }
    override def getBooleanEvaluation(k: String, d: java.lang.Boolean, c: OFEvaluationContext) =
      ProviderEvaluations.of[java.lang.Boolean](d, "STATIC")
    override def getStringEvaluation(k: String, d: String, c: OFEvaluationContext) = ProviderEvaluations.of(d, "STATIC")
    override def getIntegerEvaluation(k: String, d: java.lang.Integer, c: OFEvaluationContext) =
      ProviderEvaluations.of(d, "STATIC")
    override def getDoubleEvaluation(k: String, d: java.lang.Double, c: OFEvaluationContext) =
      ProviderEvaluations.of(d, "STATIC")
    override def getObjectEvaluation(k: String, d: Value, c: OFEvaluationContext) = ProviderEvaluations.of(d, "STATIC")
  }

  private def isRefusal(r: Either[Throwable, Unit]): Boolean =
    r.left.exists(e => e.isInstanceOf[FatalError] && String.valueOf(e.getMessage).contains(Refusal))

  def spec = suite("WrapperReinstallSpec")(
    test("a CachingProvider swapped back in after its shutdown is refused, and the instance keeps its provider") {
      val delegate = new Restartable("delegate")
      swapBack(delegate, CachingProvider(delegate)).map { r =>
        assertTrue(
          r.refusal,
          r.status == ProviderStatus.Ready,
          r.evaluation == Right(true),
          r.inits == 1,
          r.shutdowns == 1
        )
      }
    },
    test(
      "a CircuitBreakerProvider swapped back in after its shutdown is refused, and the instance keeps its provider"
    ) {
      val delegate = new Restartable("delegate")
      swapBack(delegate, CircuitBreakerProvider(delegate)).map { r =>
        assertTrue(
          r.refusal,
          r.status == ProviderStatus.Ready,
          r.evaluation == Right(true),
          r.inits == 1,
          r.shutdowns == 1
        )
      }
    },
    test("an instance rebuilt on a wrapper an earlier instance shut down is refused") {
      val (caching, breaking) = (new Restartable("caching"), new Restartable("breaking"))
      for {
        c <- rebuild(caching, CachingProvider(caching))
        b <- rebuild(breaking, CircuitBreakerProvider(breaking))
      } yield assertTrue(c == ((true, 1)), b == ((true, 1)))
    },
    test("initialize() after shutdown() refuses on the wrapper itself, and a second shutdown() stays a no-op") {
      val (events, plain)   = (new Restartable("events"), new Plain)
      val (events2, plain2) = (new Restartable("events2"), new Plain)
      for {
        a <- direct(CachingProvider(events))
        b <- direct(CachingProvider(plain))
        c <- direct(CircuitBreakerProvider(events2))
        d <- direct(CircuitBreakerProvider(plain2))
      } yield assertTrue(
        isRefusal(a),
        isRefusal(b),
        isRefusal(c),
        isRefusal(d),
        events.inits.get() == 1,
        events.shutdowns.get() == 1,
        plain.inits.get() == 1,
        plain.shutdowns.get() == 1,
        events2.inits.get() == 1,
        events2.shutdowns.get() == 1,
        plain2.inits.get() == 1,
        plain2.shutdowns.get() == 1
      )
    },
    test("a refusal leaves the delegate free: a new wrapper around it forwards its events") {
      val delegate = new Restartable("delegate")
      val old      = CachingProvider(delegate)
      for {
        refusal <- direct(old)
        status  <- ZIO.scoped {
          for {
            env <- FeatureFlags.fromProvider(CachingProvider(delegate)).build
            ff = env.get[FeatureFlags]
            _ <- delegate.reportError()
            s <- ff.providerStatus.repeatUntil(_ == ProviderStatus.Error).timeout(Delivery)
          } yield s
        }
      } yield assertTrue(isRefusal(refusal), status.contains(ProviderStatus.Error))
    },
    test("a CircuitBreakerProvider's refusal does not trip its breaker") {
      val breaker = CircuitBreakerProvider(new Restartable("delegate"))
      val ctx     = new ImmutableContext()
      for {
        _      <- ZIO.attemptBlocking { breaker.initialize(ctx); breaker.shutdown() }
        before <- ZIO.succeed(breaker.breaker.currentState)
        _      <- ZIO.attemptBlocking(breaker.initialize(ctx)).either
        after  <- ZIO.succeed(breaker.breaker.currentState)
      } yield assertTrue(before == after)
    }
  ) @@ TestAspect.withLiveClock @@ TestAspect.sequential @@ TestAspect.timeout(2.minutes)
}
