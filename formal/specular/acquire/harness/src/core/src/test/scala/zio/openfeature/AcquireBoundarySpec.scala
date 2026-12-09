package zio.openfeature

import java.util.concurrent.{ConcurrentLinkedQueue, CountDownLatch, TimeUnit}
import java.util.concurrent.atomic.{AtomicBoolean, AtomicInteger, AtomicLong, AtomicReference}

import zio._
import zio.test._
import zio.openfeature.AcquireRecording.{recorded, Run}
import zio.openfeature.internal.{FeatureFlagsFactories, LifecycleProbe, ProviderEvaluations}
import zio.openfeature.internal.LifecycleProbe.Point
import dev.openfeature.sdk.{EvaluationContext => OFEvaluationContext, EventProvider, FeatureProvider, Metadata, Value}

import scala.jdk.CollectionConverters._

/** Provider acquisition at its boundary with the lifecycle, recorded for trace validation (`spec/Trace.tla`) when
  * `ZOF_TRACE=1`: a rejected candidate's release outliving its attempt, the fresh fallback's Scope at release, the SDK
  * shutting the acquired stack down after a swap or past its own wait, and the instance's shutdown, the API owner's
  * teardown and a second acquisition layer around construction. Instances are built through the factories, as in
  * `AcquireOwnershipSpec`. Timing comes from latches, holds at probe points and the test clock, never from sleeps. The
  * assertions check what each scenario has to reach; the traces carry the rest.
  *
  * The shared-API scenarios use the process-global `OpenFeatureAPI`, each on a domain of its own, so this spec runs on
  * its own (`testOnly`), not alongside other specs that use the global API.
  */
object AcquireBoundarySpec extends ZIOSpecDefault {

  private type Trail    = ConcurrentLinkedQueue[String]
  private type Instance = FeatureFlags with FeatureFlagsAdmin with AcquireStatus

  private val bound          = 10.seconds
  private val attemptTimeout = 5.seconds

  /** Waits for `latch` through interrupts, as a provider call the SDK's `shutdownNow()` interrupts would, for at most
    * a minute, so a failed test strands no thread.
    */
  private def awaitThroughInterrupts(latch: CountDownLatch): Unit = {
    val deadline = java.lang.System.nanoTime() + 60.seconds.toNanos
    var open     = false
    while (!open && java.lang.System.nanoTime() < deadline)
      try open = latch.await(100, TimeUnit.MILLISECONDS)
      catch { case _: InterruptedException => () }
  }

  /** Counts `shutdown()` on entry and writes `<name>.shutdown` on `trail` when it returns. `initialize()` waits for
    * `initGate`, which `shutdown()` opens so a discarded provider strands no init thread; `shutdown()` waits for
    * `shutdownGate`, through interrupts.
    */
  private class Tracked(
    name: String,
    trail: Trail = new ConcurrentLinkedQueue[String](),
    initGate: Option[CountDownLatch] = None,
    shutdownGate: Option[CountDownLatch] = None
  ) extends EventProvider {
    val shutdowns       = new AtomicInteger(0)
    val initStarted     = new CountDownLatch(1)
    val shutdownEntered = new CountDownLatch(1)

    @scala.annotation.nowarn("msg=deprecated")
    override def getMetadata: Metadata                      = new Metadata { def getName: String = name }
    override def initialize(ctx: OFEvaluationContext): Unit = {
      initStarted.countDown()
      initGate.foreach(awaitThroughInterrupts)
    }
    override def shutdown(): Unit = {
      shutdowns.incrementAndGet()
      shutdownEntered.countDown()
      initGate.foreach(_.countDown())
      shutdownGate.foreach(awaitThroughInterrupts)
      stopping()
      super.shutdown()
      trail.add(s"$name.shutdown")
      ()
    }

    /** What shuts down with this provider: a stack's members. */
    protected def stopping(): Unit = ()

    override def getBooleanEvaluation(k: String, d: java.lang.Boolean, c: OFEvaluationContext) =
      ProviderEvaluations.of(d, "DEFAULT")
    override def getStringEvaluation(k: String, d: String, c: OFEvaluationContext) =
      ProviderEvaluations.of(name, "STATIC")
    override def getIntegerEvaluation(k: String, d: java.lang.Integer, c: OFEvaluationContext) =
      ProviderEvaluations.of(d, "DEFAULT")
    override def getDoubleEvaluation(k: String, d: java.lang.Double, c: OFEvaluationContext) =
      ProviderEvaluations.of(d, "DEFAULT")
    override def getObjectEvaluation(k: String, d: Value, c: OFEvaluationContext) =
      ProviderEvaluations.of(d, "DEFAULT")
  }

  /** A stack that shuts down what it was composed from on its first shutdown, as the default chain does. */
  private class Stack(
    real: FeatureProvider,
    fresh: FeatureProvider,
    initGate: Option[CountDownLatch],
    shutdownGate: Option[CountDownLatch]
  ) extends Tracked("stack", initGate = initGate, shutdownGate = shutdownGate) {
    private val stopped                     = new AtomicBoolean(false)
    override protected def stopping(): Unit =
      if (stopped.compareAndSet(false, true)) {
        real.shutdown()
        fresh.shutdown()
      }
  }

  /** `compose`, making a [[Stack]] of the real provider and the fresh fallback. */
  private final class Composer(initGate: Option[CountDownLatch] = None, shutdownGate: Option[CountDownLatch] = None) {
    private val made     = new AtomicReference[Stack]()
    private val composed = new CountDownLatch(1)

    val compose: (FeatureProvider, FeatureProvider) => FeatureProvider = { (real, fresh) =>
      val stack = new Stack(real, fresh, initGate, shutdownGate)
      made.set(stack)
      composed.countDown()
      stack
    }

    def stack: Task[Stack]               = awaitLatch(composed, "compose").as(made.get)
    def is(p: FeatureProvider): Boolean  = Option(made.get).exists(_ eq p)
    def shuts: Int                       = Option(made.get).fold(0)(_.shutdowns.get())
  }

  /** `fallback`: the first provider it makes is the one the layer is built on; the second is the fresh fallback the
    * construction fiber composes, whose Scope finalizer writes `FreshFallbackClosed` into the run and `fresh.closed`
    * on `trail`, then runs `onClose`.
    */
  private final class Fallbacks(run: Run, onClose: UIO[Unit] = ZIO.unit) {
    val trail        = new ConcurrentLinkedQueue[String]()
    val fresh        = new Tracked("fresh", trail)
    private val made = new AtomicInteger(0)

    val effect: URIO[Scope, FeatureProvider] =
      ZIO.suspendSucceed {
        if (made.getAndIncrement() == 0) ZIO.succeed(new Tracked("fb"): FeatureProvider)
        else
          ZIO.acquireRelease(ZIO.succeed(fresh: FeatureProvider)) { _ =>
            ZIO.succeed(trail.add(AcquireRecording.FreshClosed)) *> run.environment("FreshFallbackClosed") *> onClose
          }
      }
  }

  /** A hold at a probe point: the fiber that gets there completes `reached`, then waits for `release`, at most `bound`
    * on the live clock so a failed test strands no fiber.
    */
  private final class Hold(reached: Promise[Nothing, Unit], proceed: Promise[Nothing, Unit]) {
    def here: UIO[Unit]                        =
      reached.succeed(()) *> ZIO.withClock(Clock.ClockLive)(proceed.await.timeout(bound)).unit
    def awaitReached(what: String): Task[Unit] = awaitPromise(reached, what)
    def release: UIO[Unit]                     = proceed.succeed(()).unit
  }

  private object Hold {
    def make: UIO[Hold] = Promise.make[Nothing, Unit].zipWith(Promise.make[Nothing, Unit])(new Hold(_, _))
  }

  /** The test's probe: `on` runs at the points it covers, once the point is recorded. */
  private def holding(on: PartialFunction[Point, UIO[Unit]]): LifecycleProbe =
    new LifecycleProbe {
      def at(point: Point): UIO[Unit] = on.applyOrElse(point, (_: Point) => ZIO.unit)
    }

  /** Completes `returned` when the switch's shutdown of the stack returns: the `ShutdownReturned` of the call whose
    * `ProviderShutDown` named the stack.
    */
  private final class StackShutdown(composer: Composer, returned: Promise[Nothing, Unit]) {
    private val call                           = new AtomicLong(-1L)
    val on: PartialFunction[Point, UIO[Unit]] = {
      case Point.ProviderShutDown(n, p, _) if composer.is(p) => ZIO.succeed(call.set(n))
      case Point.ShutdownReturned(n, _) if call.get == n     => returned.succeed(()).unit
    }
  }

  private def awaitPromise(p: Promise[Nothing, Unit], what: String): Task[Unit] =
    ZIO.withClock(Clock.ClockLive)(p.await.timeoutFail(new RuntimeException(s"timed out waiting for $what"))(bound))

  private def awaitLatch(latch: CountDownLatch, what: String): Task[Unit] =
    ZIO.attemptBlocking(latch.await(bound.toMillis, TimeUnit.MILLISECONDS)).flatMap { ok =>
      ZIO.unless(ok)(ZIO.fail(new RuntimeException(s"timed out waiting for $what"))).unit
    }

  private def awaitOutcome(env: ZEnvironment[AcquireStatus]): Task[AcquireState] =
    ZIO.withClock(Clock.ClockLive)(
      env
        .get[AcquireStatus]
        .changes
        .filter(_ != AcquireState.Constructing)
        .runHead
        .someOrFail(new RuntimeException("acquire state stream ended"))
        .timeoutFail(new RuntimeException("no acquire outcome"))(bound)
    )

  /** Once the test clock has a sleep of `d` from now scheduled: the running attempt's timeout. */
  private def awaitSleep(d: Duration): Task[Unit] =
    for {
      now     <- Clock.currentTime(TimeUnit.MILLISECONDS)
      deadline = java.lang.System.nanoTime() + bound.toNanos
      found   <- (ZIO.yieldNow *> TestClock.sleeps)
                   .map(_.exists(_.toEpochMilli == now + d.toMillis))
                   .repeatUntil(found => found || java.lang.System.nanoTime() > deadline)
      _       <- ZIO.unless(found)(ZIO.fail(new RuntimeException(s"no sleep of $d scheduled")))
    } yield ()

  private val isolated = FeatureFlagsConfig.default.withIsolatedApi

  /** An instance on the process-global API that does not own it, on a domain of its own. */
  private def shared(what: String): FeatureFlagsConfig =
    FeatureFlagsConfig.default
      .withApiOwnership(ApiOwnership.Shared)
      .withDomain(s"acquire-$what-${java.util.UUID.randomUUID().toString.take(8)}")

  private val noRetry = AcquireConfig.default.withConstructionRetry(Schedule.stop)

  private val rejects: FeatureProvider => Task[Unit] = _ => ZIO.fail(new RuntimeException("verify boom"))

  /** `real`, with a resource that records its close on `trail`. */
  private def withResource(trail: Trail, real: FeatureProvider): RIO[Scope, FeatureProvider] =
    ZIO.acquireRelease(ZIO.unit)(_ => ZIO.succeed(trail.add("resource.closed"))).as(real)

  /** `real`, with a resource whose close completes `closing`, then waits for `gate` before it records its close on
    * `trail`. The fiber closing it is suspended meanwhile, not blocked in a call, so the test clock can still move:
    * `TestClock.adjust` waits until every fiber of the test is suspended or done.
    */
  private def withHeldResource(
    trail: Trail,
    real: FeatureProvider,
    closing: Promise[Nothing, Unit],
    gate: Promise[Nothing, Unit]
  ): RIO[Scope, FeatureProvider] =
    ZIO
      .acquireRelease(ZIO.unit)(_ =>
        closing.succeed(()) *> ZIO.withClock(Clock.ClockLive)(gate.await.timeout(bound)) *>
          ZIO.succeed(trail.add("resource.closed"))
      )
      .as(real)

  /** Builds the layer in its own scope and closes that scope after `during` has run. */
  private def buildAndRelease[A](layer: ULayer[Instance])(during: ZEnvironment[Instance] => Task[A]): Task[A] =
    ZIO.scoped(layer.build.flatMap(during))

  /** The process-global API's owner, on its default slot, recording into `run` as `owner`. */
  private def owner(run: Run): ZLayer[Any, Throwable, FeatureFlags with FeatureFlagsAdmin] =
    FeatureFlagsFactories.fromProvider(
      new Tracked("owner"),
      FeatureFlagsConfig.default.withApiOwnership(ApiOwnership.Owned),
      None,
      probe = run.forInstance("owner")
    )

  /** The owner's `shutdown()`: it retires the other instances on the API, then shuts the API down. */
  private def ownerTearsDown(run: Run, env: ZEnvironment[FeatureFlagsAdmin]): UIO[Unit] =
    env.get[FeatureFlagsAdmin].shutdown *> run.environment("OwnerTornDown")

  /** `run.end` with everything a run whose `compose` made a [[Stack]] observes. */
  private def endStacked(run: Run, real: Tracked, trail: Trail, composer: Composer, fallbacks: Fallbacks): UIO[Unit] =
    run.end(
      shuts = List(real -> real.shutdowns.get()),
      stack = Some(composer.shuts),
      trail = Some(trail.asScala.toList),
      fbShuts = Some(fallbacks.fresh.shutdowns.get()),
      fbTrail = Some(fallbacks.trail.asScala.toList)
    )

  def spec = suite("AcquireBoundarySpec")(
    suite("verify rejects, and the rejected provider's release outlives its attempt")(
      // The release is held in the rejected attempt's Scope close, after the provider's shutdown: a shutdown() blocked
      // in a call would keep TestClock.adjust waiting (it waits for every fiber of the test to suspend). The layer
      // release below holds it in the shutdown itself.
      test("the attempt times out while the rejected candidate is still being released") {
        val trail    = new ConcurrentLinkedQueue[String]()
        val rejected = new Tracked("rejected", trail)
        val config   = noRetry.withConstructionTimeout(attemptTimeout).withVerify(rejects)
        recorded("timeout-during-rejection-release") { run =>
          for {
            closing  <- Promise.make[Nothing, Unit]
            gate     <- Promise.make[Nothing, Unit]
            released <- Promise.make[Nothing, Unit]
            hold      = holding { case _: Point.AcquireRejected => released.succeed(()).unit }
            fallbacks = new Fallbacks(run)
            acquire   = withHeldResource(trail, rejected, closing, gate)
            state    <- buildAndRelease(run.fromAcquireAsync(acquire, fallbacks.effect, isolated, config, hold)) { env =>
                          (for {
                            _     <- awaitPromise(closing, "the rejected attempt's Scope to close")
                            _     <- awaitSleep(attemptTimeout)
                            _     <- TestClock.adjust(attemptTimeout)
                            state <- awaitOutcome(env)
                            _     <- gate.succeed(())
                            _     <- awaitPromise(released, "the rejected provider's release")
                          } yield state).ensuring(gate.succeed(()))
                        }
            _        <- run.end(shuts = List(rejected -> rejected.shutdowns.get()), trail = Some(trail.asScala.toList))
          } yield assertTrue(state.isInstanceOf[AcquireState.Failed], rejected.shutdowns.get() == 1)
        }
      },
      test("the attempt times out during that release, and the retry goes live before it is over") {
        val trail    = new ConcurrentLinkedQueue[String]()
        val rejected = new Tracked("rejected", trail)
        val accepted = new Tracked("accepted")
        val runs     = new AtomicInteger(0)
        val composer = new Composer()
        val config   = AcquireConfig.default
          .withConstructionRetry(Schedule.recurs(1))
          .withConstructionTimeout(attemptTimeout)
          .withVerify(p => ZIO.when(p eq rejected)(ZIO.fail(new RuntimeException("verify boom"))).unit)
          .withCompose(composer.compose)
        recorded("retry-during-rejection-release") { run =>
          for {
            closing  <- Promise.make[Nothing, Unit]
            gate     <- Promise.make[Nothing, Unit]
            released <- Promise.make[Nothing, Unit]
            hold      = holding { case _: Point.AcquireRejected => released.succeed(()).unit }
            fallbacks = new Fallbacks(run)
            acquire   = ZIO.suspendSucceed {
                          if (runs.getAndIncrement() == 0) withHeldResource(trail, rejected, closing, gate)
                          else (ZIO.succeed(accepted): RIO[Scope, FeatureProvider])
                        }
            state    <- buildAndRelease(run.fromAcquireAsync(acquire, fallbacks.effect, isolated, config, hold)) { env =>
                          (for {
                            _     <- awaitPromise(closing, "the rejected attempt's Scope to close")
                            _     <- awaitSleep(attemptTimeout)
                            _     <- TestClock.adjust(attemptTimeout)
                            state <- awaitOutcome(env)
                            _     <- gate.succeed(())
                            _     <- awaitPromise(released, "the rejected provider's release")
                          } yield state).ensuring(gate.succeed(()))
                        }
            _        <- run.end(
                          shuts = List(rejected -> rejected.shutdowns.get(), accepted -> accepted.shutdowns.get()),
                          stack = Some(composer.shuts),
                          trail = Some(trail.asScala.toList),
                          fbShuts = Some(fallbacks.fresh.shutdowns.get()),
                          fbTrail = Some(fallbacks.trail.asScala.toList)
                        )
          } yield assertTrue(
            state == AcquireState.Live,
            rejected.shutdowns.get() == 1,
            accepted.shutdowns.get() == 1
          )
        }
      },
      test("the layer is released while the rejected provider is still being shut down") {
        val gate     = new CountDownLatch(1)
        val rejected = new Tracked("rejected", shutdownGate = Some(gate))
        val config   = noRetry.withVerify(rejects)
        recorded("release-during-rejection-release") { run =>
          (for {
            released <- Promise.make[Nothing, Unit]
            hold      = holding { case _: Point.AcquireRejected => released.succeed(()).unit }
            fallbacks = new Fallbacks(run)
            _        <- buildAndRelease(
                          run.fromAcquireAsync(ZIO.succeed(rejected), fallbacks.effect, isolated, config, hold)
                        )(_ => awaitLatch(rejected.shutdownEntered, "the rejected provider's shutdown"))
            _        <- ZIO.succeed(gate.countDown())
            _        <- awaitPromise(released, "the rejected provider's release")
            _        <- run.end(shuts = List(rejected -> rejected.shutdowns.get()))
          } yield assertTrue(rejected.shutdowns.get() == 1)).ensuring(ZIO.succeed(gate.countDown()))
        }
      }
    ),
    suite("the fresh fallback's Scope")(
      test("an owning instance whose stack serves is released") {
        val trail    = new ConcurrentLinkedQueue[String]()
        val real     = new Tracked("real", trail)
        val composer = new Composer()
        val config   = noRetry.withCompose(composer.compose)
        recorded("live-release-fresh-fallback") { run =>
          val fallbacks = new Fallbacks(run)
          for {
            state <- buildAndRelease(
                       run.fromAcquireAsync(withResource(trail, real), fallbacks.effect, isolated, config)
                     )(awaitOutcome(_))
            _     <- endStacked(run, real, trail, composer, fallbacks)
          } yield assertTrue(state == AcquireState.Live, real.shutdowns.get() == 1, composer.shuts == 1)
        }
      },
      test("the layer is released while the stack initializes") {
        val trail    = new ConcurrentLinkedQueue[String]()
        val real     = new Tracked("real", trail)
        val initGate = new CountDownLatch(1)
        val composer = new Composer(initGate = Some(initGate))
        val config   = noRetry.withCompose(composer.compose)
        recorded("release-during-stack-init") { run =>
          val fallbacks = new Fallbacks(run)
          (for {
            _ <- buildAndRelease(
                   run.fromAcquireAsync(withResource(trail, real), fallbacks.effect, isolated, config)
                 )(_ => composer.stack.flatMap(s => awaitLatch(s.initStarted, "the stack's initialize")))
            _ <- endStacked(run, real, trail, composer, fallbacks)
          } yield assertTrue(real.shutdowns.get() == 1, composer.shuts == 1))
            .ensuring(ZIO.succeed(initGate.countDown()))
        }
      },
      test("the switch lands after the release began") {
        val trail    = new ConcurrentLinkedQueue[String]()
        val real     = new Tracked("real", trail)
        val composer = new Composer()
        val config   = noRetry.withCompose(composer.compose)
        recorded("switch-after-release-began") { run =>
          for {
            atInit   <- Hold.make
            switched <- Promise.make[Nothing, Unit]
            hold      = holding {
                          case Point.AcquireStackInit(true) => atInit.here
                          case Point.AcquireSwitched(_)     => switched.succeed(()).unit
                        }
            // The release's first finalizer lets the fiber on to the switch, and waits for it to land.
            fallbacks = new Fallbacks(run, onClose = atInit.release *> awaitPromise(switched, "the switch").ignore)
            _        <- buildAndRelease(
                          run.fromAcquireAsync(withResource(trail, real), fallbacks.effect, isolated, config, hold)
                        )(_ => atInit.awaitReached("the stack's initialization"))
            _        <- endStacked(run, real, trail, composer, fallbacks)
          } yield assertTrue(real.shutdowns.get() == 1, composer.shuts == 1)
        }
      },
      test("compose throws") {
        val real   = new Tracked("real")
        val config = noRetry.withCompose((_, _) => throw new RuntimeException("compose boom"))
        recorded("compose-throws-fresh-fallback") { run =>
          val fallbacks = new Fallbacks(run)
          for {
            state <- buildAndRelease(
                       run.fromAcquireAsync(ZIO.succeed(real), fallbacks.effect, isolated, config)
                     )(awaitOutcome(_))
            _     <- run.end(
                       shuts = List(real -> real.shutdowns.get()),
                       fbShuts = Some(fallbacks.fresh.shutdowns.get()),
                       fbTrail = Some(fallbacks.trail.asScala.toList)
                     )
          } yield assertTrue(
            state.isInstanceOf[AcquireState.Failed],
            real.shutdowns.get() == 1,
            fallbacks.fresh.shutdowns.get() == 1
          )
        }
      }
    ),
    suite("the SDK shuts the acquired stack down")(
      test("after a user swap on a shared-API instance, still running when the layer is released") {
        val trail    = new ConcurrentLinkedQueue[String]()
        val real     = new Tracked("real", trail)
        val gate     = new CountDownLatch(1)
        val composer = new Composer(shutdownGate = Some(gate))
        val config   = noRetry.withCompose(composer.compose)
        recorded("user-swap-after-live-shared") { run =>
          (for {
            returned <- Promise.make[Nothing, Unit]
            hold      = holding(new StackShutdown(composer, returned).on)
            fallbacks = new Fallbacks(run)
            state    <- buildAndRelease(
                          run.fromAcquireAsync(withResource(trail, real), fallbacks.effect, shared("swap"), config, hold)
                        ) { env =>
                          for {
                            state <- awaitOutcome(env)
                            _     <- env.get[FeatureFlagsAdmin].setProvider(new Tracked("other"))
                            stack <- composer.stack
                            _     <- awaitLatch(stack.shutdownEntered, "the SDK's shutdown of the stack")
                          } yield state
                        }
            _        <- ZIO.succeed(gate.countDown())
            _        <- awaitPromise(returned, "the stack's shutdown")
            _        <- endStacked(run, real, trail, composer, fallbacks)
          } yield assertTrue(state == AcquireState.Live, real.shutdowns.get() == 1, composer.shuts == 1))
            .ensuring(ZIO.succeed(gate.countDown()))
        }
      },
      test("at an owning release, past the SDK's own wait for it") {
        val trail    = new ConcurrentLinkedQueue[String]()
        val real     = new Tracked("real", trail)
        val gate     = new CountDownLatch(1)
        val composer = new Composer(shutdownGate = Some(gate))
        val config   = noRetry.withCompose(composer.compose)
        recorded("api-wait-elapses") { run =>
          (for {
            returned <- Promise.make[Nothing, Unit]
            hold      = holding(new StackShutdown(composer, returned).on)
            fallbacks = new Fallbacks(run)
            state    <- buildAndRelease(
                          run.fromAcquireAsync(withResource(trail, real), fallbacks.effect, isolated, config, hold)
                        )(awaitOutcome(_))
            _        <- ZIO.succeed(gate.countDown())
            _        <- awaitPromise(returned, "the stack's shutdown")
            _        <- endStacked(run, real, trail, composer, fallbacks)
          } yield assertTrue(state == AcquireState.Live, real.shutdowns.get() == 1, composer.shuts == 1))
            .ensuring(ZIO.succeed(gate.countDown()))
        }
      }
    ),
    suite("the instance's shutdown and the API owner's teardown")(
      test("shutdown() on an owning instance while the stack initializes") {
        val trail    = new ConcurrentLinkedQueue[String]()
        val real     = new Tracked("real", trail)
        val composer = new Composer()
        val config   = noRetry.withCompose(composer.compose)
        recorded("user-shutdown-before-switch") { run =>
          for {
            atInit   <- Hold.make
            hold      = holding { case Point.AcquireStackInit(true) => atInit.here }
            fallbacks = new Fallbacks(run)
            state    <- buildAndRelease(
                          run.fromAcquireAsync(withResource(trail, real), fallbacks.effect, isolated, config, hold)
                        ) { env =>
                          for {
                            _     <- atInit.awaitReached("the stack's initialization")
                            _     <- env.get[FeatureFlagsAdmin].shutdown
                            _     <- atInit.release
                            state <- awaitOutcome(env)
                          } yield state
                        }
            _        <- endStacked(run, real, trail, composer, fallbacks)
          } yield assertTrue(state.isInstanceOf[AcquireState.Failed], real.shutdowns.get() == 1, composer.shuts == 1)
        }
      },
      test("shutdown() on a shared-API instance while the stack initializes") {
        val trail    = new ConcurrentLinkedQueue[String]()
        val real     = new Tracked("real", trail)
        val composer = new Composer()
        val config   = noRetry.withCompose(composer.compose)
        recorded("shared-user-shutdown-before-switch") { run =>
          for {
            atInit   <- Hold.make
            hold      = holding { case Point.AcquireStackInit(true) => atInit.here }
            fallbacks = new Fallbacks(run)
            state    <- buildAndRelease(
                          run.fromAcquireAsync(withResource(trail, real), fallbacks.effect, shared("down"), config, hold)
                        ) { env =>
                          for {
                            _     <- atInit.awaitReached("the stack's initialization")
                            _     <- env.get[FeatureFlagsAdmin].shutdown
                            _     <- atInit.release
                            state <- awaitOutcome(env)
                          } yield state
                        }
            _        <- endStacked(run, real, trail, composer, fallbacks)
          } yield assertTrue(state.isInstanceOf[AcquireState.Failed], real.shutdowns.get() == 1, composer.shuts == 1)
        }
      },
      test("shutdown() on an owning instance whose stack serves") {
        val trail    = new ConcurrentLinkedQueue[String]()
        val real     = new Tracked("real", trail)
        val composer = new Composer()
        val config   = noRetry.withCompose(composer.compose)
        recorded("user-shutdown-after-live") { run =>
          val fallbacks = new Fallbacks(run)
          for {
            state <- buildAndRelease(
                       run.fromAcquireAsync(withResource(trail, real), fallbacks.effect, isolated, config)
                     )(env => awaitOutcome(env) <* env.get[FeatureFlagsAdmin].shutdown)
            _     <- endStacked(run, real, trail, composer, fallbacks)
          } yield assertTrue(state == AcquireState.Live, real.shutdowns.get() == 1, composer.shuts == 1)
        }
      },
      test("the owner tears the API down while a sibling's stack initializes") {
        val trail    = new ConcurrentLinkedQueue[String]()
        val real     = new Tracked("real", trail)
        val composer = new Composer()
        val config   = noRetry.withCompose(composer.compose)
        recorded("owner-teardown-before-switch") { run =>
          for {
            atInit   <- Hold.make
            hold      = holding { case Point.AcquireStackInit(true) => atInit.here }
            fallbacks = new Fallbacks(run)
            state    <- ZIO.scoped {
                          owner(run).build.flatMap { owned =>
                            buildAndRelease(
                              run.fromAcquireAsync(
                                withResource(trail, real),
                                fallbacks.effect,
                                shared("retire"),
                                config,
                                hold
                              )
                            ) { env =>
                              for {
                                _     <- atInit.awaitReached("the stack's initialization")
                                _     <- ownerTearsDown(run, owned)
                                _     <- atInit.release
                                state <- awaitOutcome(env)
                              } yield state
                            }
                          }
                        }
            _        <- endStacked(run, real, trail, composer, fallbacks)
          } yield assertTrue(state.isInstanceOf[AcquireState.Failed], real.shutdowns.get() == 1, composer.shuts == 1)
        }
      },
      test("the owner tears the API down while a sibling's stack serves") {
        val trail    = new ConcurrentLinkedQueue[String]()
        val real     = new Tracked("real", trail)
        val composer = new Composer()
        val config   = noRetry.withCompose(composer.compose)
        recorded("owner-teardown-of-live-sibling") { run =>
          val fallbacks = new Fallbacks(run)
          for {
            state <- ZIO.scoped {
                       owner(run).build.flatMap { owned =>
                         buildAndRelease(
                           run.fromAcquireAsync(withResource(trail, real), fallbacks.effect, shared("live"), config)
                         )(env => awaitOutcome(env) <* ownerTearsDown(run, owned))
                       }
                     }
            _     <- endStacked(run, real, trail, composer, fallbacks)
          } yield assertTrue(state == AcquireState.Live, real.shutdowns.get() == 1, composer.shuts == 1)
        }
      },
      test("the owner tears the API down after a sibling's release") {
        val trail    = new ConcurrentLinkedQueue[String]()
        val real     = new Tracked("real", trail)
        val composer = new Composer()
        val config   = noRetry.withCompose(composer.compose)
        recorded("owner-teardown-after-release") { run =>
          val fallbacks = new Fallbacks(run)
          for {
            state <- ZIO.scoped {
                       owner(run).build.flatMap { owned =>
                         buildAndRelease(
                           run.fromAcquireAsync(withResource(trail, real), fallbacks.effect, shared("late"), config)
                         )(awaitOutcome(_)) <* ownerTearsDown(run, owned)
                       }
                     }
            _     <- endStacked(run, real, trail, composer, fallbacks)
          } yield assertTrue(state == AcquireState.Live, real.shutdowns.get() == 1, composer.shuts == 1)
        }
      },
      test("two acquisition layers on one shared API: releasing one leaves the other's stack serving") {
        val trail         = new ConcurrentLinkedQueue[String]()
        val real          = new Tracked("real", trail)
        val composer      = new Composer()
        val config        = noRetry.withCompose(composer.compose)
        val otherComposer = new Composer()
        recorded("two-acquisition-layers") { run =>
          val fallbacks = new Fallbacks(run)
          for {
            outcome <- ZIO.scoped {
                         FeatureFlagsFactories
                           .fromAcquireAsync(
                             ZIO.succeed(new Tracked("otherReal"): FeatureProvider),
                             ZIO.succeed(new Tracked("otherFb"): FeatureProvider),
                             shared("b"),
                             noRetry.withCompose(otherComposer.compose),
                             run.forInstance("b")
                           )
                           .build
                           .flatMap { other =>
                             for {
                               _      <- awaitOutcome(other)
                               state  <- buildAndRelease(
                                           run.fromAcquireAsync(
                                             withResource(trail, real),
                                             fallbacks.effect,
                                             shared("a"),
                                             config
                                           )
                                         )(awaitOutcome(_))
                               status <- other.get[FeatureFlags].providerStatus
                             } yield (state, otherComposer.shuts, status)
                           }
                       }
            _       <- endStacked(run, real, trail, composer, fallbacks)
          } yield assertTrue(
            outcome._1 == AcquireState.Live,
            outcome._2 == 0,
            outcome._3 == ProviderStatus.Ready
          )
        }
      }
    )
  ) @@ TestAspect.sequential @@ TestAspect.timeout(120.seconds)
}
