package zio.openfeature.extras

import dev.openfeature.sdk.{EventProvider, FeatureProvider, ImmutableContext, OpenFeatureAPI}
import dev.openfeature.sdk.exceptions.FatalError
import java.util.concurrent.{CountDownLatch, TimeUnit}
import java.util.concurrent.atomic.{AtomicInteger, AtomicReference}
import zio._
import zio.openfeature.{FeatureFlagError, FeatureFlags}
import zio.test._

/** A wrapper's `shutdown()` that finds another one shutting the delegate down waits for it: what it waits for, what an
  * interrupt of it does, what it does not hold up, and the calls that must not wait.
  */
object WrapperConcurrentShutdownSpec extends ZIOSpecDefault {
  import CachingSpecSupport.{await, call, Caller}

  private val ctx = new ImmutableContext("user-1")

  /** Its `shutdown()` runs `onShutdown`, which holds until `release` unless a test replaces it. */
  final private class Delegate extends CachingInvalidationRaceSpec.GatedProvider {
    val shutdowns                        = new AtomicInteger(0)
    val stopping                         = new CountDownLatch(1)
    val release                          = new CountDownLatch(1)
    @volatile var interrupted            = false
    @volatile var down                   = false
    @volatile var onShutdown: () => Unit = () => hold()

    def hold(): Unit =
      try { val _ = release.await(10, TimeUnit.SECONDS) }
      catch { case _: InterruptedException => interrupted = true }

    def reached(): Boolean = stopping.await(5, TimeUnit.SECONDS)

    override def shutdown(): Unit = {
      val _ = shutdowns.incrementAndGet()
      stopping.countDown()
      onShutdown()
      down = true
    }
  }

  final private case class Wrapper(
    name: String,
    apply: FeatureProvider => EventProvider,
    scoped: FeatureProvider => ZIO[Scope, Throwable, EventProvider]
  )

  private def thrown(e: FeatureFlagError.InvalidConfiguration): Throwable = new IllegalStateException(e.toString)

  private val wrappers = List(
    Wrapper("CachingProvider", p => CachingProvider(p), p => CachingProvider.scoped(p).mapError(thrown)),
    Wrapper(
      "CircuitBreakerProvider",
      p => CircuitBreakerProvider(p),
      p => CircuitBreakerProvider.scoped(p).mapError(thrown)
    )
  )

  // Whether the call comes to wait, rather than return.
  private def waits(caller: Caller[Unit]): Boolean = {
    val _ = await(!caller.thread.isAlive || caller.parked)
    caller.thread.isAlive && caller.parked
  }

  // Runs `body` with a delegate whose held shutdown() is let go afterwards, however the test ends.
  private def holding(body: Delegate => TestResult): Task[TestResult] =
    ZIO.suspend {
      val delegate = new Delegate
      ZIO.attemptBlocking(body(delegate)).ensuring(ZIO.succeed(delegate.release.countDown()))
    }

  private def waiting(wrapper: Wrapper) = List(
    test("a second shutdown() returns only once the first has ended") {
      holding { delegate =>
        val provider = wrapper.apply(delegate)
        val first    = call(provider.shutdown())
        val started  = delegate.reached()
        val second   = call(provider.shutdown())
        val waited   = waits(second)
        delegate.release.countDown()
        val firstDone  = first.value.isDefined
        val secondDone = second.value.isDefined
        val shutdowns  = delegate.shutdowns.get()
        assertTrue(started, waited, firstDone, secondDone, shutdowns == 1)
      }
    },
    test("an interrupted second shutdown() goes on waiting and keeps its flag, and interrupts nothing") {
      holding { delegate =>
        val provider = wrapper.apply(delegate)
        val first    = call(provider.shutdown())
        val started  = delegate.reached()
        val second   = call(provider.shutdown())
        val waited   = waits(second)
        second.thread.interrupt()
        // The interrupt is taken, and the thread waits again.
        val again       = await(!second.thread.isInterrupted && second.parked)
        val firstIsFree = !first.thread.isInterrupted
        delegate.release.countDown()
        val secondKept          = second.flagKept
        val firstDone           = first.value.isDefined
        val firstKept           = first.flagKept
        val delegateInterrupted = delegate.interrupted
        assertTrue(started, waited, again, firstIsFree, secondKept, firstDone, !firstKept, !delegateInterrupted)
      }
    },
    test("while a shutdown() waits, initialize() is refused at once and the delegate's events are not held up") {
      holding { delegate =>
        val provider = wrapper.apply(delegate)
        provider.initialize(ctx)
        val _       = call(provider.shutdown())
        val started = delegate.reached()
        val second  = call(provider.shutdown())
        val waited  = waits(second)
        val refused = call(provider.initialize(ctx)).error
        val emitted = call(delegate.configChanged()).value.isDefined
        val still   = second.thread.isAlive
        delegate.release.countDown()
        assertTrue(started, waited, refused.exists(_.isInstanceOf[FatalError]), emitted, still)
      }
    },
    test("a scope that closes while the SDK shuts the wrapper down closes the delegate's resources afterwards") {
      val delegate  = new Delegate
      val other     = new Delegate
      val closed    = new CountDownLatch(1)
      val downFirst = new AtomicReference[Option[Boolean]](None)
      val api       = OpenFeatureAPI.createIsolated()
      other.onShutdown = () => ()
      val scope = ZIO.scoped {
        for {
          // Stands for what the delegate uses: acquired before the wrapper, so released after it.
          _ <- ZIO.addFinalizer(ZIO.succeed {
            downFirst.set(Some(delegate.down))
            closed.countDown()
          })
          provider <- wrapper.scoped(delegate)
          _        <- ZIO.attemptBlocking(api.setProviderAndWait(provider))
          _        <- ZIO.attemptBlocking(api.setProviderAndWait(other))
          _        <- ZIO.attemptBlocking(delegate.reached())
        } yield ()
      }
      (for {
        closing <- scope.fork
        started <- ZIO.attemptBlocking(delegate.reached())
        early   <- ZIO.attemptBlocking(closed.await(1, TimeUnit.SECONDS))
        _       <- ZIO.succeed(delegate.release.countDown())
        _       <- closing.join
      } yield assertTrue(started, !early, downFirst.get() == Some(true)))
        .ensuring(ZIO.succeed(delegate.release.countDown()) *> ZIO.attemptBlocking(api.shutdown()).orDie)
    },
    test("the scope finalizer gives up at its bound, with a warning, while another shutdown() never ends") {
      val delegate = new Delegate
      val provider = wrapper.apply(delegate)
      (for {
        first    <- ZIO.succeed(call(provider.shutdown()))
        started  <- ZIO.attemptBlocking(delegate.reached())
        _        <- WrapperRelease.release(wrapper.name, 100.millis)(provider.shutdown())
        running  <- ZIO.succeed(first.thread.isAlive)
        warnings <- ZTestLogger.logOutput.map(_.filter(_.logLevel == LogLevel.Warning).map(_.message()))
      } yield assertTrue(
        started,
        running,
        warnings.exists(_.contains(s"${wrapper.name} shutdown did not finish within 100ms"))
      )).ensuring(ZIO.succeed(delegate.release.countDown()))
    },
    test("a delegate that waits for its own thread calling shutdown() is freed by an interrupt of the first caller") {
      holding { delegate =>
        val provider = wrapper.apply(delegate)
        val own      = new AtomicReference[Option[Caller[Unit]]](None)
        delegate.onShutdown = () => {
          val inner = call(provider.shutdown())
          own.set(Some(inner))
          try inner.thread.join(10000)
          catch { case _: InterruptedException => delegate.interrupted = true }
        }
        val first  = call(provider.shutdown())
        val waited = await(own.get().exists(_.parked))
        val held   = first.thread.isAlive
        first.thread.interrupt()
        val firstDone = first.value.isDefined
        val innerDone = own.get().exists(_.value.isDefined)
        val freed     = delegate.interrupted
        assertTrue(waited, held, firstDone, freed, innerDone)
      }
    }
  )

  private def returning(wrapper: Wrapper) = List(
    test("only the first shutdown() throws the delegate's failure") {
      holding { delegate =>
        val provider = wrapper.apply(delegate)
        val failure  = new IllegalStateException("shutdown failed")
        delegate.onShutdown = () => {
          delegate.hold()
          throw failure
        }
        val first   = call(provider.shutdown())
        val started = delegate.reached()
        val second  = call(provider.shutdown())
        val _       = await(!second.thread.isAlive || second.parked)
        delegate.release.countDown()
        val thrown = first.error
        val quiet  = second.value.isDefined
        assertTrue(started, thrown == Some(failure), quiet)
      }
    },
    test("a shutdown() from inside the delegate's shutdown() returns") {
      holding { delegate =>
        val provider = wrapper.apply(delegate)
        delegate.onShutdown = () => provider.shutdown()
        val done      = call(provider.shutdown()).value.isDefined
        val shutdowns = delegate.shutdowns.get()
        assertTrue(done, shutdowns == 1)
      }
    },
    test("a shutdown() from a member of a wrapped chain returns") {
      holding { delegate =>
        val provider = wrapper.apply(FeatureFlags.multiProvider(List[FeatureProvider](delegate)))
        delegate.onShutdown = () => provider.shutdown()
        val done      = call(provider.shutdown()).value.isDefined
        val shutdowns = delegate.shutdowns.get()
        assertTrue(done, shutdowns == 1)
      }
    },
    test("a shutdown() through a chain around the wrapper returns") {
      holding { delegate =>
        val provider = wrapper.apply(delegate)
        val chain    = FeatureFlags.multiProvider(List[FeatureProvider](provider))
        delegate.onShutdown = () => chain.shutdown()
        val done      = call(provider.shutdown()).value.isDefined
        val shutdowns = delegate.shutdowns.get()
        assertTrue(done, shutdowns == 1)
      }
    },
    test("a delegate that shuts down the API holding the wrapper is not held for good") {
      holding { delegate =>
        val provider = wrapper.apply(delegate)
        val api      = OpenFeatureAPI.createIsolated()
        api.setProviderAndWait(provider)
        delegate.onShutdown = () => api.shutdown()
        val first = call(provider.shutdown())
        // Longer than the SDK's own wait for the second shutdown(), which it starts.
        first.thread.join(20000)
        val done      = !first.thread.isAlive
        val shutdowns = delegate.shutdowns.get()
        assertTrue(done, shutdowns == 1)
      }
    }
  )

  def spec = suite("WrapperConcurrentShutdownSpec")(
    wrappers.map(wrapper => suite(wrapper.name)(waiting(wrapper) ++ returning(wrapper): _*)): _*
  ) @@ TestAspect.withLiveClock @@ TestAspect.timeout(60.seconds)
}
