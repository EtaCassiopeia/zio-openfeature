package zio.openfeature

import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.{AtomicBoolean, AtomicInteger}

import zio._
import zio.test._
import zio.openfeature.internal.{FeatureFlagsFactories, LifecycleProbe, ProviderEvaluations}
import dev.openfeature.sdk.{EvaluationContext => OFEvaluationContext, EventProvider, FeatureProvider, Metadata, Value}
import dev.openfeature.sdk.exceptions.FlagNotFoundError

import scala.jdk.CollectionConverters._

// A resource the fresh fallback keeps in the `Scope` that `fallback` is given closes only after the fallback has been
// shut down, as `acquire`'s does for the real provider, and not while the composed stack still serves from it.
object AcquireFreshFallbackScopeSpec extends ZIOSpecDefault {

  private type Trail = ConcurrentLinkedQueue[String]

  /** A resource the fallback reads its flags from, such as a client or a file. Reading it once closed throws. */
  final private class FlagStore(val name: String, trail: Trail) {
    @volatile private var open             = true
    def isOpen: Boolean                    = open
    def read(key: String): Option[Boolean] =
      if (!open) throw new IllegalStateException(s"$name: read after close")
      else if (key == "fallback-flag") Some(true)
      else None
    def close(): Unit = {
      open = false
      trail.add(s"$name.store.closed")
    }
  }

  /** Serves `fallback-flag` from its store; `shutdown()` records whether the store was still open. */
  final private class StoreFallback(store: FlagStore, trail: Trail) extends EventProvider {
    @scala.annotation.nowarn("msg=deprecated")
    override def getMetadata: Metadata                      = new Metadata { def getName: String = store.name }
    override def initialize(ctx: OFEvaluationContext): Unit = ()
    override def shutdown(): Unit                           = {
      trail.add(s"${store.name}.shutdown(store ${if (store.isOpen) "open" else "closed"})")
      super.shutdown()
    }
    override def getBooleanEvaluation(k: String, d: java.lang.Boolean, c: OFEvaluationContext) =
      store.read(k) match {
        case Some(v) => ProviderEvaluations.of(java.lang.Boolean.valueOf(v), "STATIC")
        case None    => throw new FlagNotFoundError(s"${store.name}: no flag $k")
      }
    override def getStringEvaluation(k: String, d: String, c: OFEvaluationContext) =
      ProviderEvaluations.of(d, "DEFAULT")
    override def getIntegerEvaluation(k: String, d: java.lang.Integer, c: OFEvaluationContext) =
      ProviderEvaluations.of(d, "DEFAULT")
    override def getDoubleEvaluation(k: String, d: java.lang.Double, c: OFEvaluationContext) =
      ProviderEvaluations.of(d, "DEFAULT")
    override def getObjectEvaluation(k: String, d: Value, c: OFEvaluationContext) =
      ProviderEvaluations.of(d, "DEFAULT")
  }

  /** Knows only `real-flag`, so the default first-successful chain answers `fallback-flag` from the fresh fallback.
    * `init` runs as its `initialize()`.
    */
  final private class RealProvider(trail: Trail, init: () => Unit = () => ()) extends EventProvider {
    @scala.annotation.nowarn("msg=deprecated")
    override def getMetadata: Metadata                      = new Metadata { def getName: String = "real" }
    override def initialize(ctx: OFEvaluationContext): Unit = init()
    override def shutdown(): Unit                           = {
      trail.add("real.shutdown")
      super.shutdown()
    }
    override def getBooleanEvaluation(k: String, d: java.lang.Boolean, c: OFEvaluationContext) =
      if (k == "real-flag") ProviderEvaluations.of(java.lang.Boolean.TRUE, "STATIC")
      else throw new FlagNotFoundError(s"real: no flag $k")
    override def getStringEvaluation(k: String, d: String, c: OFEvaluationContext) =
      ProviderEvaluations.of(d, "DEFAULT")
    override def getIntegerEvaluation(k: String, d: java.lang.Integer, c: OFEvaluationContext) =
      ProviderEvaluations.of(d, "DEFAULT")
    override def getDoubleEvaluation(k: String, d: java.lang.Double, c: OFEvaluationContext) =
      ProviderEvaluations.of(d, "DEFAULT")
    override def getObjectEvaluation(k: String, d: Value, c: OFEvaluationContext) =
      ProviderEvaluations.of(d, "DEFAULT")
  }

  /** A fresh fallback per run, each opening its store in the `Scope` it is given: `fb0` is the first fallback, `fb1`
    * the fresh one the composed stack holds.
    */
  final private class Fallbacks(trail: Trail, freshWaits: Option[Promise[Nothing, Unit]] = None) {
    private val runs                         = new AtomicInteger(0)
    val effect: URIO[Scope, FeatureProvider] =
      ZIO.suspendSucceed {
        val run  = runs.getAndIncrement()
        val name = s"fb$run"
        ZIO
          .acquireRelease(ZIO.succeed(new FlagStore(name, trail)))(store => ZIO.succeed(store.close()))
          .tap(_ =>
            ZIO.foreachDiscard(freshWaits.filter(_ => run > 0))(p =>
              ZIO.succeed(trail.add(s"$name.waiting")) *> p.await
            )
          )
          .map(store => new StoreFallback(store, trail): FeatureProvider)
      }
  }

  // The trail's entries for `name` once `done` holds of them, or the bound passes.
  private def entriesUntil(trail: Trail, name: String)(done: List[String] => Boolean): UIO[List[String]] = {
    val read = ZIO.succeed(trail.asScala.toList.filter(_.startsWith(s"$name.")))
    read.repeatUntil(done).timeout(bound) *> read
  }

  private def awaitState(env: Env)(p: AcquireState => Boolean): Task[AcquireState] =
    env
      .get[AcquireStatus]
      .changes
      .filter(p)
      .runHead
      .someOrFail(new RuntimeException("acquire state stream ended"))
      .timeoutFail(new RuntimeException("state not reached"))(bound)

  /** Holds the first fiber reaching `point` until `let` completes. */
  final private class Hold(
    point: LifecycleProbe.Point,
    val reached: Promise[Nothing, Unit],
    val let: Promise[Nothing, Unit]
  ) extends LifecycleProbe {
    private val armed                          = new AtomicBoolean(true)
    def at(p: LifecycleProbe.Point): UIO[Unit] =
      ZIO.suspendSucceed {
        if (p == point && armed.compareAndSet(true, false)) reached.succeed(()) *> let.await
        else ZIO.unit
      }
  }

  private val bound = 10.seconds

  private val isolated = FeatureFlagsConfig.default.withIsolatedApi

  private val noRetry = AcquireConfig.default.withConstructionRetry(Schedule.stop)

  private type Env = ZEnvironment[FeatureFlags with FeatureFlagsAdmin with AcquireStatus]

  private def awaitLive(env: Env): Task[Unit] =
    env
      .get[AcquireStatus]
      .changes
      .filter(_ == AcquireState.Live)
      .runHead
      .someOrFail(new RuntimeException("acquire state stream ended"))
      .timeoutFail(new RuntimeException("not Live"))(bound)
      .unit

  private def evaluate(env: Env, key: String): UIO[Either[String, Boolean]] =
    env.get[FeatureFlags].booleanDetails(key, false).mapBoth(_.toString, _.value).either

  /** The trail's entries for `name`, once its shutdown is recorded or the bound passes. */
  private def entriesOf(trail: Trail, name: String): UIO[List[String]] = {
    val read = ZIO.succeed(trail.asScala.toList.filter(_.startsWith(s"$name.")))
    read.repeatUntil(_.exists(_.startsWith(s"$name.shutdown"))).timeout(bound) *> read
  }

  def spec = suite("AcquireFreshFallbackScopeSpec")(
    test("a layer release shuts the fresh fallback down before a resource its fallback registered closes") {
      val trail     = new Trail
      val fallbacks = new Fallbacks(trail)
      val layer     =
        FeatureFlags.fromAcquireAsync(ZIO.succeed(new RealProvider(trail)), fallbacks.effect, isolated, noRetry)
      for {
        served <- ZIO.scoped(layer.build.flatMap(env => awaitLive(env) *> evaluate(env, "fallback-flag")))
        first  <- entriesOf(trail, "fb0")
        fresh  <- entriesOf(trail, "fb1")
      } yield assertTrue(
        served == Right(true),
        first == List("fb0.shutdown(store open)", "fb0.store.closed"),
        fresh == List("fb1.shutdown(store open)", "fb1.store.closed")
      )
    },
    test("during a layer release the composed stack keeps answering from the fresh fallback's resource") {
      val trail     = new Trail
      val fallbacks = new Fallbacks(trail)
      for {
        reached <- Promise.make[Nothing, Unit]
        let     <- Promise.make[Nothing, Unit]
        hold = new Hold(LifecycleProbe.Point.AcquireReleaseInterrupted, reached, let)
        scope <- Scope.make
        env   <- scope.extend[Any](
          FeatureFlagsFactories
            .fromAcquireAsync(ZIO.succeed(new RealProvider(trail)), fallbacks.effect, isolated, noRetry, hold)
            .build
        )
        _       <- awaitLive(env)
        before  <- evaluate(env, "fallback-flag")
        closing <- scope.close(Exit.unit).fork
        // The release is held after the construction fiber has ended and before the instance's own finalizer shuts
        // the API, and with it the composed stack, down: the stack is still the provider being served.
        _          <- reached.await.timeoutFail(new RuntimeException("the release never reached the hold"))(bound)
        state      <- env.get[AcquireStatus].get
        realDuring <- evaluate(env, "real-flag")
        during     <- evaluate(env, "fallback-flag")
        _          <- let.succeed(())
        _          <- closing.join
      } yield assertTrue(
        before == Right(true),
        state == AcquireState.Live,
        realDuring == Right(true),
        during == Right(true)
      )
    },
    test(
      "a compose that throws shuts the fresh fallback down, then closes its resource, before the layer is released"
    ) {
      val trail     = new Trail
      val fallbacks = new Fallbacks(trail)
      val throwing  = noRetry.withCompose((_, _) => throw new IllegalStateException("compose fails"))
      ZIO.scoped {
        for {
          env <- FeatureFlags
            .fromAcquireAsync(ZIO.succeed(new RealProvider(trail)), fallbacks.effect, isolated, throwing)
            .build
          _     <- awaitState(env)(_.isInstanceOf[AcquireState.Failed])
          fresh <- entriesUntil(trail, "fb1")(_.contains("fb1.store.closed"))
        } yield assertTrue(fresh == List("fb1.shutdown(store open)", "fb1.store.closed"))
      }
    },
    test("a stack whose initialize() fails shuts the fresh fallback down, then closes its resource, at once") {
      val trail     = new Trail
      val fallbacks = new Fallbacks(trail)
      val failing   = new RealProvider(trail, () => throw new IllegalStateException("real init fails"))
      ZIO.scoped {
        for {
          env   <- FeatureFlags.fromAcquireAsync(ZIO.succeed(failing), fallbacks.effect, isolated, noRetry).build
          _     <- awaitState(env)(_.isInstanceOf[AcquireState.Failed])
          fresh <- entriesUntil(trail, "fb1")(_.contains("fb1.store.closed"))
        } yield assertTrue(fresh == List("fb1.shutdown(store open)", "fb1.store.closed"))
      }
    },
    test("a release while the stack's initialize() runs shuts the fresh fallback down before its resource closes") {
      val trail     = new Trail
      val fallbacks = new Fallbacks(trail)
      val entered   = new java.util.concurrent.CountDownLatch(1)
      val leave     = new java.util.concurrent.CountDownLatch(1)
      val blocking  =
        new RealProvider(
          trail,
          () => { entered.countDown(); leave.await(5, java.util.concurrent.TimeUnit.SECONDS); () }
        )
      for {
        scope <- Scope.make
        _     <- scope.extend[Any](
          FeatureFlags.fromAcquireAsync(ZIO.succeed(blocking), fallbacks.effect, isolated, noRetry).build
        )
        _     <- ZIO.attemptBlocking(entered.await(10, java.util.concurrent.TimeUnit.SECONDS))
        _     <- scope.close(Exit.unit)
        _     <- ZIO.succeed(leave.countDown())
        fresh <- entriesOf(trail, "fb1")
      } yield assertTrue(fresh == List("fb1.shutdown(store open)", "fb1.store.closed"))
    },
    test("a release while the fresh fallback is still being made closes the resource it opened, shutting nothing") {
      val trail = new Trail
      for {
        never <- Promise.make[Nothing, Unit]
        fallbacks = new Fallbacks(trail, Some(never))
        scope <- Scope.make
        _     <- scope.extend[Any](
          FeatureFlags.fromAcquireAsync(ZIO.succeed(new RealProvider(trail)), fallbacks.effect, isolated, noRetry).build
        )
        _     <- entriesUntil(trail, "fb1")(_.contains("fb1.waiting"))
        _     <- scope.close(Exit.unit)
        fresh <- entriesUntil(trail, "fb1")(_.contains("fb1.store.closed"))
      } yield assertTrue(fresh == List("fb1.waiting", "fb1.store.closed"))
    },
    test("on an instance that does not own its API the fresh fallback's resource closes once, at layer release") {
      val trail     = new Trail
      val fallbacks = new Fallbacks(trail)
      val shared    =
        FeatureFlagsConfig.default
          .withDomain(s"fresh-${java.util.UUID.randomUUID()}")
          .withApiOwnership(ApiOwnership.Shared)
      for {
        scope <- Scope.make
        env   <- scope.extend[Any](
          FeatureFlags.fromAcquireAsync(ZIO.succeed(new RealProvider(trail)), fallbacks.effect, shared, noRetry).build
        )
        _      <- awaitLive(env)
        before <- ZIO.succeed(trail.asScala.toList.filter(_.startsWith("fb1.")))
        _      <- scope.close(Exit.unit)
        after  <- entriesUntil(trail, "fb1")(_.contains("fb1.store.closed"))
      } yield assertTrue(before.isEmpty, after.count(_ == "fb1.store.closed") == 1)
    }
  ) @@ TestAspect.sequential @@ TestAspect.withLiveClock @@ TestAspect.timeout(60.seconds)
}
