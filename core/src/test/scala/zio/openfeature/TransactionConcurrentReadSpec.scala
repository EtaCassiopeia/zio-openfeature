package zio.openfeature

import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.{AtomicBoolean, AtomicInteger}

import zio._
import zio.test._
import zio.openfeature.FeatureFlagError.EvaluationError
import zio.openfeature.SharedApiFixtures._
import zio.openfeature.internal.ProviderEvaluations
import dev.openfeature.sdk.{ErrorCode => OFErrorCode, EvaluationContext => OFEvaluationContext}
import dev.openfeature.sdk.{OpenFeatureAPI, ProviderEvaluation}

/** Two fibers of one transaction that read the same key at the same time are served one value, the one the transaction
  * reports, as two reads in sequence are.
  *
  * Shared (cross-compiled) test source dir: braces only.
  */
object TransactionConcurrentReadSpec extends ZIOSpecDefault {

  // The first call of the `held` type computes its answer, then holds it until `release`; the others answer at once.
  // `strings` is told which string call it answers, counted from 1.
  final private class HoldsAnAnswer(
    held: WireType,
    strings: (Int, OFEvaluationContext) => ProviderEvaluation[String]
  ) extends Gated(open = true) {
    val answered            = new CountDownLatch(1)
    val release             = new CountDownLatch(1)
    val stringCalls         = new AtomicInteger(0)
    private val holdsNoMore = new AtomicBoolean(false)

    private def holding[A](wire: WireType, answer: A): A = {
      if (wire == held && holdsNoMore.compareAndSet(false, true)) {
        answered.countDown()
        release.await()
      }
      answer
    }

    override def getStringEvaluation(k: String, d: String, c: OFEvaluationContext) =
      holding(WireType.String, strings(stringCalls.incrementAndGet(), c))
    override def getBooleanEvaluation(k: String, d: java.lang.Boolean, c: OFEvaluationContext) =
      holding(WireType.Boolean, ProviderEvaluations.error(d, OFErrorCode.TYPE_MISMATCH, s"$k is a string flag"))
    override def getIntegerEvaluation(k: String, d: java.lang.Integer, c: OFEvaluationContext) =
      holding(WireType.Int, ProviderEvaluations.of(java.lang.Integer.valueOf(1), "STATIC"))
    override def getLongEvaluation(k: String, d: java.lang.Long, c: OFEvaluationContext) =
      holding(WireType.Long, ProviderEvaluations.of(java.lang.Long.valueOf(2L), "STATIC"))
  }

  private def answer(value: String): ProviderEvaluation[String] = ProviderEvaluations.of(value, "STATIC")

  private def failed: ProviderEvaluation[String] =
    ProviderEvaluations.error("default", OFErrorCode.GENERAL, "boom")

  // The flag changes between the first provider call and the next.
  private def changing: HoldsAnAnswer =
    new HoldsAnAnswer(WireType.String, (call, _) => answer(if (call == 1) "v1" else "v2"))

  private def withFlags[E, A](provider: HoldsAnAnswer)(use: FeatureFlags => ZIO[Any, E, A]): ZIO[Any, Any, A] =
    ZIO.scoped {
      for {
        ff  <- syncBuild(OpenFeatureAPI.createIsolated(), provider, Some("tx"), 5.seconds, owns = true)
        _   <- ZIO.addFinalizer(ZIO.succeed(provider.release.countDown()))
        out <- use(ff)
      } yield out
    }

  // `first` is held in the provider with its answer computed while `second` runs to its end, so both looked the key up
  // before either was recorded, and `second` records first.
  private def overlapping[A, B](provider: HoldsAnAnswer)(
    first: IO[EvaluationError, A],
    second: IO[EvaluationError, B]
  ): IO[EvaluationError, (A, B)] =
    for {
      a      <- first.fork
      _      <- ZIO.attemptBlockingInterrupt(provider.answered.await()).orDie
      bValue <- second
      _      <- ZIO.succeed(provider.release.countDown())
      aValue <- a.join
    } yield (aValue, bValue)

  // What the stages that follow the provider call saw: the stage, the value, the reason and the error code.
  private def recordingHook(seen: Ref[Chunk[(String, Any, ResolutionReason, Option[ErrorCode])]]): FeatureHook =
    new FeatureHook {
      override def after[A](ctx: HookContext, details: FlagResolution[A], hints: HookHints): UIO[Unit] =
        seen.update(_ :+ (("after", details.value: Any, details.reason, details.errorCode)))
      override def error(ctx: HookContext, err: FeatureFlagError, hints: HookHints): UIO[Unit] =
        seen.update(_ :+ (("error", "": Any, ResolutionReason.Error, None)))
      override def finallyAfter(ctx: HookContext, details: Option[FlagResolution[_]], hints: HookHints): UIO[Unit] =
        ZIO.foreachDiscard(details)(d => seen.update(_ :+ (("finally", d.value: Any, d.reason, d.errorCode))))
    }

  def spec = suite("TransactionConcurrentReadSpec")(
    test("two overlapping reads of a flag that changes between them are served one value") {
      val provider = changing
      withFlags(provider) { ff =>
        ff.transactionEither() {
          for {
            both  <- overlapping(provider)(ff.string("flag", "default"), ff.string("flag", "default"))
            later <- ff.string("flag", "default")
          } yield (both._1, both._2, later)
        }
      }.map { tx =>
        val (first, second, later) = tx.result
        assertTrue(first == "v2", second == "v2", later == "v2", tx.toValueMap.get("flag") == Some("v2"))
      }
    },
    test("two overlapping reads of a flag in different contexts are served one value") {
      val provider = new HoldsAnAnswer(WireType.String, (_, c) => answer(c.getTargetingKey))
      withFlags(provider) { ff =>
        ff.transactionEither() {
          for {
            both <- overlapping(provider)(
              ff.string("flag", "default", EvaluationContext("alice")),
              ff.string("flag", "default", EvaluationContext("bob"))
            )
            later <- ff.string("flag", "default")
          } yield (both._1, both._2, later)
        }
      }.map { tx =>
        val (first, second, later) = tx.result
        assertTrue(first == "bob", second == "bob", later == "bob", tx.toValueMap.get("flag") == Some("bob"))
      }
    },
    test("the losing read's value, its hooks and the recorded value agree, and it is reported as cached") {
      val provider = changing
      withFlags(provider) { ff =>
        for {
          seen <- Ref.make(Chunk.empty[(String, Any, ResolutionReason, Option[ErrorCode])])
          _    <- ff.addHook(recordingHook(seen))
          tx   <- ff.transactionEither() {
            overlapping(provider)(ff.stringDetails("flag", "default"), ff.stringDetails("flag", "default"))
          }
          stages <- seen.get
        } yield (tx, stages)
      }.map { case (tx, stages) =>
        val (losing, winning) = tx.result
        val recorded          = tx.evaluatedFlags.get("flag")
        assertTrue(
          losing.value == "v2",
          losing.reason == ResolutionReason.Cached,
          winning.reason == ResolutionReason.Static,
          recorded.map(e => e.value: Any) == Some("v2"),
          recorded.map(_.resolution.reason) == Some(ResolutionReason.Static),
          stages == Chunk[(String, Any, ResolutionReason, Option[ErrorCode])](
            ("after", "v2", ResolutionReason.Static, None),
            ("finally", "v2", ResolutionReason.Static, None),
            ("after", "v2", ResolutionReason.Cached, None),
            ("finally", "v2", ResolutionReason.Cached, None)
          )
        )
      }
    },
    test("a losing answer with an error code is served the recorded value") {
      val provider = new HoldsAnAnswer(WireType.String, (call, _) => if (call == 1) failed else answer("v2"))
      withFlags(provider) { ff =>
        for {
          seen <- Ref.make(Chunk.empty[(String, Any, ResolutionReason, Option[ErrorCode])])
          _    <- ff.addHook(recordingHook(seen))
          tx   <- ff.transactionEither() {
            overlapping(provider)(ff.stringDetails("flag", "default"), ff.stringDetails("flag", "default"))
          }
          stages <- seen.get
        } yield (tx, stages.map(_._1))
      }.map { case (tx, stages) =>
        val (losing, _) = tx.result
        assertTrue(
          losing.value == "v2",
          losing.reason == ResolutionReason.Cached,
          losing.errorCode == None,
          tx.toValueMap.get("flag") == Some("v2"),
          stages == Chunk("after", "finally", "after", "finally")
        )
      }
    },
    test("a clean answer replaces an error-coded one recorded first") {
      val provider = new HoldsAnAnswer(WireType.String, (call, _) => if (call == 1) answer("v1") else failed)
      withFlags(provider) { ff =>
        ff.transactionEither() {
          for {
            both <- overlapping(provider)(
              ff.stringDetails("flag", "default"),
              ff.string("flag", "default").either
            )
            later <- ff.stringDetails("flag", "default")
          } yield (both._1, both._2.isLeft, later)
        }
      }.map { tx =>
        val (first, secondFailed, later) = tx.result
        assertTrue(
          first.value == "v1",
          first.reason == ResolutionReason.Static,
          secondFailed,
          later.value == "v1",
          later.reason == ResolutionReason.Cached,
          tx.toValueMap.get("flag") == Some("v1")
        )
      }
    },
    test("a losing boolean read of a string flag gets its own type mismatch and the string stays recorded") {
      val provider = new HoldsAnAnswer(WireType.Boolean, (_, _) => answer("v1"))
      withFlags(provider) { ff =>
        ff.transactionEither() {
          for {
            both <- overlapping(provider)(
              ff.boolean("flag", default = false).either,
              ff.string("flag", "default")
            )
            later <- ff.stringDetails("flag", "default")
          } yield (both._1, both._2, later)
        }
      }.map { tx =>
        val (bool, text, later) = tx.result
        val mismatched          = bool match {
          case Left(FeatureFlagError.TypeMismatch(key, _, _)) => key == "flag"
          case _                                              => false
        }
        assertTrue(
          mismatched,
          text == "v1",
          later.value == "v1",
          later.reason == ResolutionReason.Cached,
          tx.toValueMap.get("flag") == Some("v1")
        )
      }
    },
    test("with caching off each overlapping read gets its own answer and the last one recorded is reported") {
      val provider = changing
      withFlags(provider) { ff =>
        ff.transactionEither(cacheEvaluations = false) {
          overlapping(provider)(ff.stringDetails("flag", "default"), ff.stringDetails("flag", "default"))
        }
      }.map { tx =>
        val (first, second) = tx.result
        assertTrue(
          first.value == "v1",
          first.reason == ResolutionReason.Static,
          second.value == "v2",
          second.reason == ResolutionReason.Static,
          tx.toValueMap.get("flag") == Some("v1")
        )
      }
    },
    test("overlapping Int and Long reads of a flag are served one value") {
      val provider = new HoldsAnAnswer(WireType.Int, (_, _) => failed)
      withFlags(provider) { ff =>
        ff.transactionEither() {
          overlapping(provider)(ff.int("flag", 0), ff.long("flag", 0L))
        }
      }.map { tx =>
        val (int, long) = tx.result
        assertTrue(int == 2, long == 2L, tx.toValueMap.get("flag") == Some(2L))
      }
    },
    test("after a boolean read, two overlapping string reads are served one value") {
      val provider = changing
      withFlags(provider) { ff =>
        ff.transactionEither() {
          for {
            _     <- ff.boolean("flag", default = false).either
            both  <- overlapping(provider)(ff.string("flag", "default"), ff.string("flag", "default"))
            later <- ff.string("flag", "default")
          } yield (both._1, both._2, later)
        }
      }.map { tx =>
        val (first, second, later) = tx.result
        assertTrue(first == "v2", second == "v2", later == "v2", provider.stringCalls.get() == 2)
      }
    }
  ) @@ TestAspect.withLiveClock @@ TestAspect.timeout(60.seconds)
}
