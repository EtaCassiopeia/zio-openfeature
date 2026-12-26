package zio.openfeature

import java.util.concurrent.{CountDownLatch, ThreadFactory, ThreadPoolExecutor, TimeUnit}
import java.util.concurrent.atomic.{AtomicInteger, AtomicReference}

import zio._
import zio.test._
import zio.openfeature.SharedApiFixtures.{Hold, Holds}
import zio.openfeature.internal.{FeatureFlagsFactories, LifecycleProbe, ProviderEvaluations}
import dev.openfeature.sdk.{
  EvaluationContext => OFEvaluationContext,
  EventProvider,
  Metadata,
  OpenFeatureAPI,
  ProviderEvaluation,
  ProviderEventDetails,
  ProviderState,
  Value
}
import dev.openfeature.sdk.exceptions.{GeneralError, ProviderNotReadyError}

/** A provider event that reaches the SDK state manager a registration just created, before the SDK's init task has read
  * it, does not cost that registration its `initialize()`. The SDK calls `initialize()` only if the manager is still
  * NOT_READY when the task runs; a provider that reports its health from a thread of its own can move it first. The
  * tests start the SDK's init-task thread late, as a starved host would, and hold the swap at the library's probe
  * points; the event is the provider's own READY.
  */
object EventBeforeInitTaskSpec extends ZIOSpecDefault {

  private val InitTimeout = 2.seconds

  /** Loads its flags in `initialize()`; until then every evaluation fails with PROVIDER_NOT_READY. */
  final private class Loading(name: String, failInit: Boolean = false) extends EventProvider {
    val inits                                               = new AtomicInteger(0)
    val shutdowns                                           = new AtomicInteger(0)
    @volatile private var loaded                            = false
    override def getMetadata: Metadata                      = new Metadata { def getName: String = name }
    override def initialize(ctx: OFEvaluationContext): Unit = {
      inits.incrementAndGet()
      if (failInit) throw new GeneralError(s"$name: cannot connect")
      loaded = true
    }
    override def shutdown(): Unit = { shutdowns.incrementAndGet(); loaded = false; super.shutdown() }

    /** The provider's own READY, sent from the calling thread as from the provider's health reporter. */
    def reportReady: Task[Unit] =
      ZIO.attemptBlocking(emitProviderReady(ProviderEventDetails.builder().build()).await())

    private def answer[A](value: A): ProviderEvaluation[A] =
      if (!loaded) throw new ProviderNotReadyError(s"$name: no flags loaded")
      else ProviderEvaluations.of(value, "STATIC")

    override def getBooleanEvaluation(key: String, default: java.lang.Boolean, ctx: OFEvaluationContext) =
      answer(java.lang.Boolean.TRUE)
    override def getStringEvaluation(key: String, default: String, ctx: OFEvaluationContext) = answer(default)
    override def getIntegerEvaluation(key: String, default: java.lang.Integer, ctx: OFEvaluationContext) =
      answer(default)
    override def getDoubleEvaluation(key: String, default: java.lang.Double, ctx: OFEvaluationContext) =
      answer(default)
    override def getObjectEvaluation(key: String, default: Value, ctx: OFEvaluationContext) = answer(default)
  }

  /** The next thread the SDK's provider executor creates waits on a latch before it runs its task. Idle workers retire
    * at once, so the next task needs a new thread. Reflection on `ProviderRepository.taskExecutor`: only when a thread
    * starts moves, no SDK or library code changes.
    */
  final private class LateSdkThread(api: OpenFeatureAPI) {
    private val executor: ThreadPoolExecutor = {
      val repoField = classOf[OpenFeatureAPI].getDeclaredField("providerRepository")
      repoField.setAccessible(true)
      val repo    = repoField.get(api)
      val exField = repo.getClass.getDeclaredField("taskExecutor")
      exField.setAccessible(true)
      exField.get(repo).asInstanceOf[ThreadPoolExecutor]
    }
    private val original = executor.getThreadFactory
    private val armed    = new AtomicReference[(CountDownLatch, CountDownLatch)](null)

    executor.setKeepAliveTime(1, TimeUnit.MILLISECONDS)
    executor.setThreadFactory(new ThreadFactory {
      def newThread(r: Runnable): Thread =
        Option(armed.getAndSet(null)).fold(original.newThread(r)) { case (created, start) =>
          val t = original.newThread { () =>
            val _ = start.await(30, TimeUnit.SECONDS)
            r.run()
          }
          created.countDown()
          t
        }
    })

    /** Waits until no worker is left, then arms; the effect returned waits until the late thread exists, and the latch
      * returned starts it.
      */
    def arm: UIO[(UIO[Unit], CountDownLatch)] =
      Live.live(ZIO.succeed(executor.getPoolSize).repeatUntil(_ == 0).timeout(10.seconds)) *> ZIO.succeed {
        val created = new CountDownLatch(1)
        val start   = new CountDownLatch(1)
        armed.set((created, start))
        (ZIO.succeedBlocking(created.await(10, TimeUnit.SECONDS)).unit, start)
      }
  }

  /** Waits (live clock, at most two seconds) until the SDK's state for the default slot is READY: it is once the event
    * has reached the state manager the binding made, which only an event the wrapper did not hold back does.
    */
  private def slotReady(api: OpenFeatureAPI): UIO[Unit] =
    Live
      .live(ZIO.succeed(api.getClient().getProviderState).repeatUntil(_ == ProviderState.READY).timeout(2.seconds))
      .unit

  private def serving(provider: Loading, holds: Holds) = servingOn(OpenFeatureAPI.createIsolated(), provider, holds)

  private def servingOn(api: OpenFeatureAPI, provider: Loading, holds: Holds) =
    FeatureFlagsFactories
      .build(
        provider,
        domain = None,
        version = None,
        initialHooks = Nil,
        statusRef = None,
        addShutdownFinalizer = true,
        apiOverride = Some(api),
        initTimeout = InitTimeout,
        probe = holds
      )
      .map(ff => (ff, api))

  def spec = suite("EventBeforeInitTaskSpec")(
    test("a build whose provider reports READY before the SDK's init task runs still initializes it") {
      ZIO.scoped {
        val c    = new Loading("c")
        val api  = OpenFeatureAPI.createIsolated()
        val late = new LateSdkThread(api)
        for {
          atBind <- Hold {
            case _: LifecycleProbe.Point.BuildBind => true
            case _                                 => false
          }
          armed <- late.arm
          (created, start) = armed
          build <- servingOn(api, c, new Holds(List(atBind))).either.fork
          _     <- created
          _     <- atBind.reached.await
          // c is bound and its init task is queued; c reports READY meanwhile.
          _        <- c.reportReady
          _        <- slotReady(api)
          _        <- ZIO.succeed(start.countDown())
          released <- Clock.nanoTime
          _        <- atBind.go
          built    <- build.join
          settled  <- Clock.nanoTime
          inits    <- ZIO.succeed(c.inits.get())
          flag     <- ZIO.foreach(built.toOption)(_._1.boolean("flag", false).either)
        } yield assertTrue(
          built.isRight,
          inits == 1,
          Duration.fromNanos(settled - released) < InitTimeout,
          flag == Some(Right(true))
        )
      }
    },
    test("a swap whose new provider reports READY before the SDK's init task runs still initializes it") {
      ZIO.scoped {
        val a = new Loading("a")
        val b = new Loading("b")
        for {
          atBind <- Hold(_ == LifecycleProbe.Point.SdkBind)
          built  <- serving(a, new Holds(List(atBind)))
          (ff, api) = built
          late      = new LateSdkThread(api)
          armed <- late.arm
          (created, start) = armed
          swap <- ff.setProvider(b).either.fork
          _    <- created
          _    <- atBind.reached.await
          // b is bound under a new state manager and its init task is queued; b reports READY meanwhile.
          _       <- b.reportReady
          _       <- slotReady(api)
          _       <- ZIO.succeed(start.countDown())
          _       <- atBind.go
          swapped <- swap.join
          inits   <- ZIO.succeed(b.inits.get())
          status  <- ff.providerStatus
          flag    <- ff.boolean("flag", false).either
        } yield assertTrue(
          swapped.isRight,
          inits == 1,
          status == ProviderStatus.Ready,
          flag == Right(true)
        )
      }
    },
    test("a rollback whose restored provider reports READY before the SDK's init task runs still settles it") {
      ZIO.scoped {
        val x = new Loading("x")
        val y = new Loading("y", failInit = true)
        val z = new Loading("z", failInit = true)
        for {
          atRollback <- Hold(_ == LifecycleProbe.Point.SwapRollback)
          atRebind   <- Hold(_ == LifecycleProbe.Point.RollbackBind)
          built      <- serving(x, new Holds(List(atRollback, atRebind)))
          (ff, api) = built
          late <- ZIO.succeed(new LateSdkThread(api))
          swap <- ff.setProvider(y).either.fork
          // y's initialize() threw; the rollback has not bound x again yet.
          _     <- atRollback.reached.await
          armed <- late.arm
          (created, start) = armed
          _ <- atRollback.go
          _ <- created
          // The rollback bound x under a new state manager and queued its init task; x, still serving, reports READY.
          _        <- atRebind.reached.await
          _        <- x.reportReady
          _        <- slotReady(api)
          _        <- ZIO.succeed(start.countDown())
          released <- Clock.nanoTime
          _        <- atRebind.go
          failed   <- swap.join
          settled  <- Clock.nanoTime
          inits    <- ZIO.succeed(x.inits.get())
          toZ      <- ff.setProvider(z).either
          status   <- ff.providerStatus
          flag     <- ff.boolean("flag", false).either
        } yield {
          // From the release of the init task, so the wait for the slot above is not counted.
          val took = Duration.fromNanos(settled - released)
          assertTrue(
            failed.isLeft,
            inits == 2,
            took < InitTimeout,
            toZ.isLeft,
            status == ProviderStatus.Ready,
            flag == Right(true)
          )
        }
      }
    }
  ) @@ TestAspect.withLiveClock @@ TestAspect.sequential @@ TestAspect.timeout(60.seconds)
}
