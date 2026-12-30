package zio.openfeature.extras

import dev.openfeature.sdk.{
  ErrorCode,
  EvaluationContext => OFEvaluationContext,
  ImmutableContext,
  ProviderEvaluation,
  Reason
}
import java.util.concurrent.atomic.AtomicInteger
import zio._
import zio.openfeature.internal.ProviderEvaluations
import zio.test._

/** Only the caller whose own call produced an answer may drop the entry for it. A caller that shared another caller's
  * call, and was interrupted or got a `DEFAULT` answer or a failure from it, leaves the entry alone, so that concurrent
  * callers keep sharing one delegate call.
  */
object CachingSharedLookupRemovalSpec extends ZIOSpecDefault {
  import CachingSpecSupport._

  private val ctx = new ImmutableContext("user-1")

  private def read(cache: CachingProvider, key: String = "flag"): BooleanEval =
    cache.getBooleanEvaluation(key, false, ctx)

  private def hits(cache: CachingProvider): Long = cache.probe("flag", "boolean", ctx).hits

  private def defaultAnswer: BooleanEval = ProviderEvaluations.of(java.lang.Boolean.FALSE, Reason.DEFAULT.toString)

  private def errorAnswer: BooleanEval =
    ProviderEvaluations.error(java.lang.Boolean.FALSE, ErrorCode.GENERAL, "unavailable")

  /** The first call answers `first`, later ones `true`. */
  private def delegate(held: Int)(first: => BooleanEval): HeldDelegate =
    new HeldDelegate(held, number => if (number == 1) first else trueWith(Reason.STATIC))

  /** A makes the first call and B joins it. Returns both once B is waiting. */
  private def pair(cache: CachingProvider, d: HeldDelegate): (Caller[BooleanEval], Caller[BooleanEval], Boolean) =
    pair(cache, d, call(read(cache)))

  /** The same, with B made by `joiner`. */
  private def pair(
    cache: CachingProvider,
    d: HeldDelegate,
    joiner: => Caller[BooleanEval]
  ): (Caller[BooleanEval], Caller[BooleanEval], Boolean) = {
    val a       = call(read(cache))
    val aCalled = d.awaitCall(1)
    val b       = joiner
    val bJoined = await(hits(cache) >= 1 && b.parked)
    (a, b, aCalled && bJoined)
  }

  /** Flags named `absent*` get a `DEFAULT` answer; every call records how many run at once. */
  final private class Counting extends CachingInvalidationRaceSpec.GatedProvider {
    private val running = new AtomicInteger(0)
    val overlap         = new AtomicInteger(0)

    override def getBooleanEvaluation(
      key: String,
      default: java.lang.Boolean,
      context: OFEvaluationContext
    ): ProviderEvaluation[java.lang.Boolean] = {
      calls.incrementAndGet()
      overlap.accumulateAndGet(running.incrementAndGet(), (a, b) => math.max(a, b))
      Thread.`yield`()
      running.decrementAndGet()
      if (key.startsWith("absent")) defaultAnswer else trueWith(Reason.STATIC)
    }
  }

  def spec = suite("CachingSharedLookupRemovalSpec")(
    test("an interrupted caller that shared a call leaves it for the next caller to share") {
      val d     = delegate(1)(trueWith(Reason.STATIC))
      val cache = CachingProvider(d)
      ZIO
        .attemptBlocking {
          val (a, b, joined) = pair(cache, d)
          b.thread.interrupt()
          val bEnded  = b.result.isDefined
          val next    = call(read(cache))
          val settled = await(d.calls.get() > 1 || hits(cache) >= 2)
          val calls   = d.calls.get()
          d.releaseAll()
          assertTrue(joined, bEnded, settled, calls == 1, a.result.isDefined, next.result.isDefined)
        }
        .ensuring(ZIO.succeed(d.releaseAll()))
    },
    test("a caller that shared a DEFAULT answer does not drop the next call") {
      val d     = delegate(2)(defaultAnswer)
      val cache = CachingProvider(d)
      val hold  = new HoldAfterWait
      ZIO
        .attemptBlocking {
          val (a, b, joined) = pair(cache, d, call(hold.around(read(cache))))
          d.release(1)
          val aEnded = a.result.isDefined && hold.awaitWoken()
          // C's call is under way before B, which shared A's, goes on with the answer.
          val c       = call(read(cache))
          val cCalled = d.awaitCall(2)
          hold.release()
          val bEnded   = b.result.isDefined
          val hitsThen = hits(cache)
          val next     = call(read(cache))
          val settled  = await(d.calls.get() > 2 || hits(cache) > hitsThen)
          val calls    = d.calls.get()
          d.releaseAll()
          assertTrue(joined, aEnded, cCalled, bEnded, settled, calls == 2) &&
          assertTrue(c.result.isDefined, next.result.isDefined)
        }
        .ensuring(ZIO.succeed { hold.release(); d.releaseAll() })
    },
    test("a caller that shared a failed call does not drop the next call, before or after its own evaluation") {
      val d     = delegate(2)(throw new RuntimeException("connection reset"))
      val cache = CachingProvider(d)
      val hold  = new HoldAfterWait
      ZIO
        .attemptBlocking {
          val (a, b, joined) = pair(cache, d, call(hold.around(read(cache))))
          d.release(1)
          val aEnded  = a.result.isDefined && hold.awaitWoken()
          val c       = call(read(cache))
          val cCalled = d.awaitCall(2)
          hold.release()
          // B evaluates once more itself, which is the third call.
          val bEnded   = b.result.isDefined && d.calls.get() == 3
          val hitsThen = hits(cache)
          val next     = call(read(cache))
          val settled  = await(d.calls.get() > 3 || hits(cache) > hitsThen)
          val calls    = d.calls.get()
          d.releaseAll()
          assertTrue(joined, aEnded, cCalled, bEnded, settled, calls == 3) &&
          assertTrue(c.result.isDefined, next.result.isDefined)
        }
        .ensuring(ZIO.succeed { hold.release(); d.releaseAll() })
    },
    test("many threads reading an absent flag never overlap two delegate calls") {
      val d     = new Counting
      val cache = CachingProvider(d)
      ZIO.attemptBlocking {
        val callers = (1 to 8).map(_ => call((1 to 2000).foreach(_ => read(cache, "absent"))))
        val ended   = callers.forall(_.value.isDefined)
        assertTrue(ended, d.overlap.get() == 1)
      }
    },
    test("a caller that shared an error-code answer evaluates itself") {
      val d     = delegate(1)(errorAnswer)
      val cache = CachingProvider(d)
      ZIO
        .attemptBlocking {
          val (a, b, joined) = pair(cache, d)
          d.release(1)
          val shared = b.value.map(r => (r.getValue.booleanValue(), r.getReason))
          val own    = a.value.map(_.getErrorCode)
          assertTrue(joined, own == Some(ErrorCode.GENERAL), shared == Some((true, "STATIC")), d.calls.get() == 2)
        }
        .ensuring(ZIO.succeed(d.releaseAll()))
    },
    test("a caller that shared a DEFAULT answer gets it with reason DEFAULT, after one call") {
      val d     = delegate(1)(defaultAnswer)
      val cache = CachingProvider(d)
      ZIO
        .attemptBlocking {
          val (a, b, joined) = pair(cache, d)
          d.release(1)
          val reasons = (a.value.map(_.getReason), b.value.map(_.getReason))
          assertTrue(joined, reasons == ((Some("DEFAULT"), Some("DEFAULT"))), d.calls.get() == 1)
        }
        .ensuring(ZIO.succeed(d.releaseAll()))
    },
    test("answers that are not kept do not push kept ones out of the cache") {
      val d     = new Counting
      val cache = CachingProvider(d, CachingConfig.default.withMaxEntries(3))
      ZIO.attemptBlocking {
        val _ = read(cache, "kept-1")
        val _ = read(cache, "kept-2")
        (1 to 50).foreach(i => read(cache, s"absent-$i"))
        val reasons = (read(cache, "kept-1").getReason, read(cache, "kept-2").getReason)
        assertTrue(reasons == (("CACHED", "CACHED")), d.calls.get() == 52)
      }
    },
    test("invalidateAll frees a key whose call hangs") {
      val d     = delegate(1)(trueWith(Reason.STATIC))
      val cache = CachingProvider(d)
      for {
        a       <- ZIO.succeed(call(read(cache)))
        aCalled <- ZIO.attemptBlocking(d.awaitCall(1))
        _       <- cache.invalidateAll
        next    <- ZIO.attemptBlocking(call(read(cache)).value.map(_.getReason))
        hanging <- ZIO.succeed(a.thread.isAlive)
        _       <- ZIO.succeed(d.releaseAll())
        ended   <- ZIO.attemptBlocking(a.result.isDefined)
      } yield assertTrue(aCalled, next == Some("STATIC"), hanging, ended, d.calls.get() == 2)
    },
    test("a delegate that answers null does not strand a waiter") {
      val d     = delegate(1)(null)
      val cache = CachingProvider(d)
      ZIO
        .attemptBlocking {
          val (a, b, joined) = pair(cache, d)
          d.release(1)
          val own    = b.value.map(_.getValue.booleanValue())
          val aEnded = a.result.isDefined
          assertTrue(joined, aEnded, own == Some(true), d.calls.get() == 2)
        }
        .ensuring(ZIO.succeed(d.releaseAll()))
    }
  ) @@ TestAspect.sequential @@ TestAspect.withLiveClock @@ TestAspect.timeout(60.seconds)
}
