package zio.openfeature.extras

import dev.openfeature.sdk.{ErrorCode, ProviderEvaluation, Reason}
import java.util.concurrent.{CountDownLatch, TimeUnit}
import java.util.concurrent.atomic.AtomicInteger
import zio._
import zio.openfeature.internal.ProviderEvaluations
import zio.test._

object AnswerCacheSpec extends ZIOSpecDefault {
  import CachingSpecSupport._

  private type Eval = ProviderEvaluation[Any]

  private def key(name: String): CacheKey = CacheKey(name, "string", "")

  private def answer(value: String, reason: Reason = Reason.STATIC): Eval =
    ProviderEvaluations.of[Any](value, reason.toString)

  private def cache(maxEntries: Int = 10, ttl: Duration = 1.minute): UIO[AnswerCache] =
    ZIO.clockWith(clock => ZIO.succeed(new AnswerCache(maxEntries, ttl, clock)))

  private def read(answers: AnswerCache, name: String): AnswerCache.Found = answers.get(key(name))(answer(name))

  private def made(found: AnswerCache.Found): Boolean = found match {
    case AnswerCache.Called(_) => true
    case _                     => false
  }

  private def held(answers: AnswerCache, name: String): Boolean = answers.stats(key(name)).held

  /** A call that waits to be released. */
  final private class Held(result: () => Eval) {
    private val entered = new CountDownLatch(1)
    private val gate    = new CountDownLatch(1)

    def run(): Eval = {
      entered.countDown()
      val _ = gate.await(10, TimeUnit.SECONDS)
      result()
    }
    def awaitEntered(): Boolean = entered.await(5, TimeUnit.SECONDS)
    def release(): Unit         = gate.countDown()
  }

  private def sharedValue(found: Option[AnswerCache.Found]): Option[Any] = found.flatMap {
    case AnswerCache.Shared(Right(r)) => Some(r.getValue)
    case _                            => None
  }

  def spec = suite("AnswerCacheSpec")(
    test("the least recently read entry is dropped first, and a read counts as use") {
      cache(maxEntries = 2).map { answers =>
        val _ = read(answers, "a")
        val _ = read(answers, "b")
        val _ = read(answers, "a")
        val _ = read(answers, "c")
        assertTrue(held(answers, "a"), !held(answers, "b"), held(answers, "c"), answers.stats(key("a")).size == 2)
      }
    },
    test("an entry is served until exactly the ttl has passed, and loaded again after it") {
      for {
        answers <- cache(ttl = 1.minute)
        first   <- ZIO.succeed(made(read(answers, "a")))
        _       <- TestClock.adjust(1.minute)
        atTtl   <- ZIO.succeed(made(read(answers, "a")))
        _       <- TestClock.adjust(1.nanosecond)
        after   <- ZIO.succeed(made(read(answers, "a")))
      } yield assertTrue(first, !atTtl, after)
    },
    test("a thrown, error-code, DEFAULT or null answer leaves no entry") {
      cache().map { answers =>
        val calls: List[() => Eval] = List(
          () => throw new RuntimeException("boom"),
          () => ProviderEvaluations.error[Any]("x", ErrorCode.GENERAL, "unavailable"),
          () => answer("x", Reason.DEFAULT),
          () => null
        )
        val left = calls.map { call =>
          val found = answers.get(key("a"))(call())
          (made(found), answers.stats(key("a")).size)
        }
        assertTrue(left == List.fill(4)((true, 0)))
      }
    },
    test("a call whose entry was cleared answers its waiters and is not put back") {
      cache().flatMap { answers =>
        val first = new Held(() => answer("old"))
        ZIO
          .attemptBlocking {
            val a       = call(answers.get(key("a"))(first.run()))
            val entered = first.awaitEntered()
            val b       = call(read(answers, "a"))
            val joined  = await(answers.stats(key("a")).hits == 1 && b.parked)
            answers.clear()
            first.release()
            val shared = sharedValue(b.value)
            assertTrue(entered, joined, a.value.isDefined, shared == Some("old"), !held(answers, "a"))
          }
          .ensuring(ZIO.succeed(first.release()))
      }
    },
    test("the bad answer of a cleared call leaves the next caller's entry alone") {
      cache().flatMap { answers =>
        val first  = new Held(() => answer("x", Reason.DEFAULT))
        val second = new Held(() => answer("new"))
        ZIO
          .attemptBlocking {
            val a        = call(answers.get(key("a"))(first.run()))
            val aEntered = first.awaitEntered()
            answers.clear()
            val b        = call(answers.get(key("a"))(second.run()))
            val bEntered = second.awaitEntered()
            first.release()
            val aEnded  = a.value.isDefined
            val pending = held(answers, "a")
            second.release()
            val bEnded = b.value.isDefined
            assertTrue(aEntered, bEntered, aEnded, pending, bEnded, held(answers, "a"))
          }
          .ensuring(ZIO.succeed { first.release(); second.release() })
      }
    },
    test("a fatal error reaches the caller that made the call, and its waiters are answered") {
      cache().flatMap { answers =>
        val error = new OutOfMemoryError("simulated")
        val first = new Held(() => throw error)
        ZIO
          .attemptBlocking {
            val a       = call(answers.get(key("a"))(first.run()))
            val entered = first.awaitEntered()
            val b       = call(read(answers, "a"))
            val joined  = await(answers.stats(key("a")).hits == 1 && b.parked)
            first.release()
            val own    = a.error.exists(_ eq error)
            val shared = b.value
            assertTrue(entered, joined, own, shared == Some(AnswerCache.Shared(Left(error))), !held(answers, "a"))
          }
          .ensuring(ZIO.succeed(first.release()))
      }
    },
    test("eight threads reading a key that is never kept do not overlap two calls") {
      cache().flatMap { answers =>
        val running      = new AtomicInteger(0)
        val overlap      = new AtomicInteger(0)
        def load(): Eval = {
          overlap.accumulateAndGet(running.incrementAndGet(), (a, b) => math.max(a, b))
          Thread.`yield`()
          running.decrementAndGet()
          answer("x", Reason.DEFAULT)
        }
        ZIO.attemptBlocking {
          val callers = (1 to 8).map(_ => call((1 to 2000).foreach(_ => answers.get(key("a"))(load()))))
          val ended   = callers.forall(_.value.isDefined)
          assertTrue(ended, overlap.get() == 1)
        }
      }
    },
    test("a call may read another key of the same cache") {
      cache().map { answers =>
        val found = answers.get(key("outer")) {
          val _ = read(answers, "inner")
          answer("outer")
        }
        assertTrue(made(found), held(answers, "outer"), held(answers, "inner"))
      }
    }
  ) @@ TestAspect.timeout(60.seconds)
}
