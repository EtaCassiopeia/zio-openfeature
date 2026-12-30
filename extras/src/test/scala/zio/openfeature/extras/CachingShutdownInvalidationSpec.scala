package zio.openfeature.extras

import dev.openfeature.sdk.{EventProviderBridge, ImmutableContext, InterruptingListener, ProviderEvent, Reason}
import java.util.concurrent.{CountDownLatch, TimeUnit}
import java.util.concurrent.atomic.{AtomicInteger, AtomicReference}
import zio._
import zio.test._

/** `shutdown()` reaches the delegate and then clears the cache, also on an interrupted thread. */
object CachingShutdownInvalidationSpec extends ZIOSpecDefault {
  import CachingSpecSupport._

  private val ctx = new ImmutableContext("user-1")

  private def read(cache: CachingProvider): BooleanEval = cache.getBooleanEvaluation("flag", false, ctx)

  private def answer(eval: BooleanEval): (Boolean, String) = (eval.getValue.booleanValue(), eval.getReason)

  /** Counts its shutdowns, records whether the last one saw the interrupt flag, and runs `onShutdown` during it. */
  final private class Delegate extends CachingInvalidationRaceSpec.GatedProvider {
    val shutdowns                        = new AtomicInteger(0)
    @volatile var sawInterrupt           = false
    @volatile var onShutdown: () => Unit = () => ()

    override def shutdown(): Unit = {
      val _ = shutdowns.incrementAndGet()
      sawInterrupt = Thread.currentThread().isInterrupted
      onShutdown()
    }
  }

  private def interruptedThread = constructions.map { case (name, build) =>
    test(s"$name: shutdown() on an interrupted thread reaches the delegate with the flag set, and keeps it") {
      val delegate = new Delegate
      ZIO.scoped {
        build(delegate).flatMap { cache =>
          ZIO.attemptBlocking {
            val caller = callInterrupted(cache.shutdown())
            val thrown = caller.error
            assertTrue(thrown.isEmpty, caller.value.isDefined, caller.flagKept) &&
            assertTrue(delegate.shutdowns.get() == 1, delegate.sawInterrupt)
          }
        }
      }
    }
  }

  def spec = suite("CachingShutdownInvalidationSpec")(
    interruptedThread ++ Seq(
      test("an interrupt that arrives while the lane drains does not keep shutdown() from the delegate") {
        val delegate = new Delegate
        val cache    = CachingProvider(delegate)
        val entered  = new CountDownLatch(1)
        val held     = new CountDownLatch(1)
        ZIO
          .attemptBlocking {
            // Holds the lane on the first event it forwards, so that closing it has to wait.
            EventProviderBridge.attach(cache, (_, _) => { entered.countDown(); held.await() })
            cache.initialize(ctx)
            delegate.configChanged()
            val forwarding = entered.await(5, TimeUnit.SECONDS)
            val caller     = call(cache.shutdown())
            val draining   = await(caller.parked)
            val before     = delegate.shutdowns.get()
            caller.thread.interrupt()
            val ended = caller.value.isDefined
            assertTrue(forwarding, draining, before == 0, ended, caller.flagKept) &&
            assertTrue(delegate.shutdowns.get() == 1, delegate.sawInterrupt)
          }
          .ensuring(ZIO.succeed(held.countDown()))
      },
      test("an answer the delegate gives during its shutdown() is not served afterwards") {
        val delegate = new Delegate
        val cache    = CachingProvider(delegate)
        val during   = new AtomicReference[Option[(Boolean, String)]](None)
        delegate.current.set(java.lang.Boolean.TRUE)
        delegate.onShutdown = () => during.set(Some(answer(read(cache))))
        ZIO.attemptBlocking {
          cache.shutdown()
          delegate.current.set(java.lang.Boolean.FALSE)
          val after = answer(read(cache))
          assertTrue(during.get() == Some((true, "STATIC")), after == ((false, "STATIC")))
        }
      },
      test("a configuration change on an interrupted delegate thread clears the cache and is passed on") {
        val delegate = new Delegate
        val cache    = CachingProvider(delegate)
        val passedOn = new CountDownLatch(1)
        ZIO
          .attemptBlocking {
            EventProviderBridge.attach(
              cache,
              (event, _) => if (event == ProviderEvent.PROVIDER_CONFIGURATION_CHANGED) passedOn.countDown()
            )
            cache.initialize(ctx)
            InterruptingListener.install(delegate)
            val _      = read(cache)
            val cached = read(cache).getReason
            delegate.current.set(java.lang.Boolean.TRUE)
            delegate.configChanged()
            val arrived = passedOn.await(5, TimeUnit.SECONDS)
            val after   = answer(read(cache))
            assertTrue(cached == "CACHED", arrived, after == ((true, "STATIC")))
          }
          .ensuring(ZIO.attemptBlocking(cache.shutdown()).orDie)
      },
      test("a lookup still running when shutdown() returns is not kept") {
        val delegate = new HeldDelegate(1, _ => trueWith(Reason.STATIC))
        val cache    = CachingProvider(delegate)
        ZIO
          .attemptBlocking {
            val reader = call(read(cache))
            val called = delegate.awaitCall(1)
            cache.shutdown()
            delegate.release(1)
            val got  = reader.value.map(answer)
            val held = cache.probe("flag", "boolean", ctx).held
            val next = read(cache).getReason
            assertTrue(called, got == Some((true, "STATIC")), !held, next == "STATIC", delegate.calls.get() == 2)
          }
          .ensuring(ZIO.succeed(delegate.releaseAll()))
      },
      test("when the delegate's shutdown() throws, the caller gets that failure and the cache is cleared") {
        val delegate = new Delegate
        val cache    = CachingProvider(delegate)
        val failure  = new IllegalStateException("shutdown failed")
        delegate.onShutdown = () => throw failure
        ZIO.attemptBlocking {
          val _      = read(cache)
          val caller = call(cache.shutdown())
          val thrown = caller.error
          val held   = cache.probe("flag", "boolean", ctx).held
          assertTrue(thrown == Some(failure), !held)
        }
      }
    ): _*
  ) @@ TestAspect.withLiveClock @@ TestAspect.timeout(60.seconds)
}
