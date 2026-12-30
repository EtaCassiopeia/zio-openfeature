package zio.openfeature.extras

import dev.openfeature.sdk.{
  ErrorCode,
  EvaluationContext => OFEvaluationContext,
  ImmutableContext,
  ProviderEvaluation,
  Reason
}
import dev.openfeature.sdk.exceptions.OpenFeatureError
import zio._
import zio.openfeature.internal.ProviderEvaluations
import zio.test._

/** A `DEFAULT` or error answer is never cached, also when the thread of the caller that got it is interrupted by the
  * time the delegate returns. The next caller asks the delegate and gets an answer built from its own default. An
  * interrupted caller keeps what the delegate gave it, and its thread's flag.
  */
object CachingInterruptedResultSpec extends ZIOSpecDefault {
  import CachingSpecSupport._

  private val ctx = new ImmutableContext("user-1")

  private type Answer = java.lang.Boolean => ProviderEvaluation[java.lang.Boolean]

  /** The first call leaves its thread interrupted, as a client that restores the flag does, and still answers. */
  final private class Delegate(answer: Answer) extends CachingInvalidationRaceSpec.GatedProvider {
    override def getBooleanEvaluation(
      key: String,
      default: java.lang.Boolean,
      context: OFEvaluationContext
    ): ProviderEvaluation[java.lang.Boolean] = {
      if (calls.incrementAndGet() == 1) Thread.currentThread().interrupt()
      answer(default)
    }
  }

  private def afterInterruptedCaller(answer: Answer) = {
    val delegate = new Delegate(answer)
    val cache    = CachingProvider(delegate)
    ZIO.attemptBlocking {
      val ended = call(cache.getBooleanEvaluation("flag", true, ctx)).result.isDefined
      val next  = cache.getBooleanEvaluation("flag", false, ctx)
      (ended, next.getValue.booleanValue(), next.getReason, delegate.calls.get())
    }
  }

  private def perConstruction = constructions.map { case (name, build) =>
    suite(name)(
      test("an owner interrupted during its call gets the answer, keeps its flag, and the answer is cached") {
        val delegate = new Delegate(_ => trueWith(Reason.STATIC))
        ZIO.scoped {
          build(delegate).flatMap { cache =>
            ZIO.attemptBlocking {
              val owner = call(cache.getBooleanEvaluation("flag", false, ctx))
              val got   = owner.value.map(r => (r.getValue.booleanValue(), r.getReason))
              val kept  = owner.flagKept
              val next  = cache.getBooleanEvaluation("flag", false, ctx).getReason
              assertTrue(got == Some((true, "STATIC")), kept, next == "CACHED", delegate.calls.get() == 1)
            }
          }
        }
      },
      test("an owner whose call throws InterruptedException gets an OpenFeatureError and has its flag set") {
        val delegate = new HeldDelegate(0, _ => throw new InterruptedException("stopped"))
        ZIO.scoped {
          build(delegate).flatMap { cache =>
            ZIO.attemptBlocking {
              val owner = call(cache.getBooleanEvaluation("flag", false, ctx))
              val typed = owner.error.exists(_.isInstanceOf[OpenFeatureError])
              assertTrue(typed, owner.flagKept)
            }
          }
        }
      }
    )
  }

  def spec = suite("CachingInterruptedResultSpec")(
    Seq(
      test("a DEFAULT answer to an interrupted caller is not served to the next one") {
        afterInterruptedCaller(d => ProviderEvaluations.of(d, Reason.DEFAULT.toString)).map {
          case (ended, value, reason, calls) => assertTrue(ended, !value, reason == "DEFAULT", calls == 2)
        }
      },
      test("an error answer to an interrupted caller is not served to the next one") {
        afterInterruptedCaller(d => ProviderEvaluations.error(d, ErrorCode.GENERAL, "unavailable")).map {
          case (ended, value, reason, calls) => assertTrue(ended, !value, reason != "CACHED", calls == 2)
        }
      }
    ) ++ perConstruction: _*
  ) @@ TestAspect.withLiveClock @@ TestAspect.timeout(30.seconds)
}
