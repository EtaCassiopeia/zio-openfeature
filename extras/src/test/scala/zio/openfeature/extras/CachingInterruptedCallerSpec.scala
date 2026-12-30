package zio.openfeature.extras

import dev.openfeature.sdk.{EvaluationContext => OFEvaluationContext, ImmutableContext, Reason}
import dev.openfeature.sdk.exceptions.OpenFeatureError
import java.util.concurrent.TimeUnit
import zio._
import zio.test._

/** An interrupted caller keeps its thread's interrupt flag, and an evaluation that fails because of the interrupt fails
  * with an `OpenFeatureError`, as every other failure does. Only a caller that would have to wait fails.
  */
object CachingInterruptedCallerSpec extends ZIOSpecDefault {
  import CachingSpecSupport._

  private val ctx = new ImmutableContext("user-1")

  private def read(cache: CachingProvider): BooleanEval = cache.getBooleanEvaluation("flag", false, ctx)

  /** Records the thread of the last call and whether it was interrupted. */
  final private class Recording extends CachingInvalidationRaceSpec.GatedProvider {
    @volatile var thread: Option[Thread] = None
    @volatile var sawInterrupt           = false

    override def getBooleanEvaluation(
      key: String,
      default: java.lang.Boolean,
      context: OFEvaluationContext
    ): BooleanEval = {
      calls.incrementAndGet()
      thread = Some(Thread.currentThread())
      sawInterrupt = Thread.currentThread().isInterrupted
      trueWith(Reason.STATIC)
    }
  }

  private def interrupted(caller: Caller[BooleanEval]): (Boolean, Option[String], Boolean) =
    (caller.error.exists(_.isInstanceOf[OpenFeatureError]), caller.error.map(_.getMessage), caller.flagKept)

  private def perConstruction = constructions.map { case (name, build) =>
    suite(name)(
      test("a cached value is served on an interrupted thread, and the flag stays set") {
        val delegate = new Recording
        ZIO.scoped {
          build(delegate).flatMap { cache =>
            ZIO.attemptBlocking {
              val _      = read(cache)
              val reader = callInterrupted(read(cache))
              val got    = reader.value.map(r => (r.getValue.booleanValue(), r.getReason))
              assertTrue(got == Some((true, "CACHED")), reader.flagKept, delegate.calls.get() == 1)
            }
          }
        }
      },
      test("with nothing cached, the delegate runs on the interrupted thread and its answer is kept") {
        val delegate = new Recording
        ZIO.scoped {
          build(delegate).flatMap { cache =>
            ZIO.attemptBlocking {
              val reader = callInterrupted(read(cache))
              val got    = reader.value.map(r => (r.getValue.booleanValue(), r.getReason))
              val kept   = reader.flagKept
              val onIt   = delegate.thread == Some(reader.thread)
              val next   = read(cache).getReason
              assertTrue(got == Some((true, "STATIC")), kept, onIt, delegate.sawInterrupt) &&
              assertTrue(next == "CACHED", delegate.calls.get() == 1)
            }
          }
        }
      },
      test("an interrupted waiter, and a caller interrupted before it joins, fail and leave the call shared") {
        val delegate = new CachingInvalidationRaceSpec.GatedProvider
        ZIO.scoped {
          build(delegate).flatMap { cache =>
            ZIO
              .attemptBlocking {
                delegate.arm()
                def hits    = cache.probe("flag", "boolean", ctx).hits
                val a       = call(read(cache))
                val aCalled = delegate.entered.await(5, TimeUnit.SECONDS)
                val b       = call(read(cache))
                val bJoined = await(hits >= 1 && b.parked)
                b.thread.interrupt()
                val waiting = interrupted(b)
                val late    = interrupted(callInterrupted(read(cache)))
                val d       = call(read(cache))
                val dJoined = await(hits >= 3 && d.parked)
                val calls   = delegate.calls.get()
                delegate.gate.countDown()
                val shared   = d.value.map(_.getReason)
                val expected = (true, Some("Evaluation was interrupted"), true)
                assertTrue(aCalled, bJoined, dJoined, calls == 1) &&
                assertTrue(waiting == expected, late == expected, shared == Some("CACHED"), a.result.isDefined)
              }
              .ensuring(ZIO.succeed(delegate.gate.countDown()))
          }
        }
      }
    )
  }

  def spec = suite("CachingInterruptedCallerSpec")(
    Seq(
      test("building the wrapper on an interrupted thread works and leaves the flag set") {
        ZIO.attemptBlocking {
          val builder = callInterrupted(CachingProvider(new Recording))
          assertTrue(builder.value.isDefined, builder.flagKept)
        }
      }
    ) ++ perConstruction: _*
  ) @@ TestAspect.withLiveClock @@ TestAspect.timeout(60.seconds)
}
