package zio.openfeature

import java.util.concurrent.atomic.{AtomicInteger, AtomicReference}

import zio._
import zio.test._
import zio.openfeature.SharedApiFixtures._
import zio.openfeature.internal.ProviderEvaluations
import dev.openfeature.sdk.{ErrorCode => OFErrorCode, EvaluationContext => OFEvaluationContext, OpenFeatureAPI}
import dev.openfeature.sdk.{ImmutableStructure, Value}

/** A key read as another type goes to the provider, and leaves the value the transaction already served for that key in
  * place: a later read of the first type still gets it, whatever the provider answered the other type and whatever the
  * flag has become. Each kind of read keeps its own value.
  *
  * Shared (cross-compiled) test source dir: braces only.
  */
object TransactionRereadAfterCrossTypeReadSpec extends ZIOSpecDefault {

  // One flag holding a string. A boolean read of it is a TYPE_MISMATCH, or is converted when `converts` is set.
  final private class OneStringFlag(converts: Boolean) extends Gated(open = true) {
    val flag = new AtomicReference("true")

    override def getStringEvaluation(k: String, d: String, c: OFEvaluationContext) =
      ProviderEvaluations.of(flag.get(), "STATIC")
    override def getBooleanEvaluation(k: String, d: java.lang.Boolean, c: OFEvaluationContext) =
      if (converts) ProviderEvaluations.of(java.lang.Boolean.valueOf(flag.get()), "STATIC")
      else ProviderEvaluations.error(d, OFErrorCode.TYPE_MISMATCH, s"$k is a string flag")
  }

  // A flag that answers each type on its own terms, and differently on every call of one type.
  final private class Changing extends Gated(open = true) {
    val booleanCalls = new AtomicInteger(0)
    val stringCalls  = new AtomicInteger(0)
    val objectCalls  = new AtomicInteger(0)

    override def getBooleanEvaluation(k: String, d: java.lang.Boolean, c: OFEvaluationContext) =
      ProviderEvaluations.of(java.lang.Boolean.valueOf(booleanCalls.incrementAndGet() == 1), "STATIC")
    override def getStringEvaluation(k: String, d: String, c: OFEvaluationContext) =
      ProviderEvaluations.of(s"s${stringCalls.incrementAndGet()}", "STATIC")
    override def getObjectEvaluation(k: String, d: Value, c: OFEvaluationContext) = {
      val value  = new Value(s"o${objectCalls.incrementAndGet()}")
      val fields = java.util.Collections.singletonMap("v", value)
      ProviderEvaluations.of(new Value(new ImmutableStructure(fields)), "STATIC")
    }
  }

  final private case class Phase(name: String)

  // Rejects the first string `Rephased` serves and accepts the later ones. The name makes it a string read.
  implicit private val phaseFlagType: FlagType[Phase] = FlagType.from[Phase](
    "String",
    Phase("phase-0"),
    {
      case name: String if name.startsWith("phase-") => Right(Phase(name))
      case other                                     => Left(s"not a phase: $other")
    },
    _.name
  )

  final private class Rephased extends Gated(open = true) {
    val stringCalls = new AtomicInteger(0)

    override def getStringEvaluation(k: String, d: String, c: OFEvaluationContext) = {
      val call = stringCalls.incrementAndGet()
      ProviderEvaluations.of(if (call == 1) "plain" else s"phase-$call", "STATIC")
    }
  }

  // A string flag: every boolean read of it is a TYPE_MISMATCH.
  final private class Mismatching extends Gated(open = true) {
    val booleanCalls = new AtomicInteger(0)
    val stringCalls  = new AtomicInteger(0)

    override def getStringEvaluation(k: String, d: String, c: OFEvaluationContext) =
      ProviderEvaluations.of(s"s${stringCalls.incrementAndGet()}", "STATIC")
    override def getBooleanEvaluation(k: String, d: java.lang.Boolean, c: OFEvaluationContext) = {
      booleanCalls.incrementAndGet()
      ProviderEvaluations.error(d, OFErrorCode.TYPE_MISMATCH, s"$k is a string flag")
    }
  }

  private def withFlags[E, A](provider: Gated)(use: FeatureFlags => ZIO[Any, E, A]): ZIO[Any, Any, A] =
    ZIO.scoped {
      syncBuild(OpenFeatureAPI.createIsolated(), provider, Some("tx"), 5.seconds, owns = true).flatMap(use(_))
    }

  private def reread(converts: Boolean): ZIO[Any, Any, TestResult] = {
    val provider = new OneStringFlag(converts)
    withFlags(provider) { ff =>
      ff.transactionEither() {
        for {
          first  <- ff.string("flag", "default")
          other  <- ff.boolean("flag", default = false).either
          _      <- ZIO.succeed(provider.flag.set("changed"))
          second <- ff.stringDetails("flag", "default")
        } yield (first, other.isRight, second)
      }
    }.map { tx =>
      val (first, converted, second) = tx.result
      assertTrue(
        first == "true",
        converted == converts,
        second.value == first,
        second.reason == ResolutionReason.Cached
      )
    }
  }

  // The error codes `finallyAfter` saw, one per read.
  private def recordingHook(seen: Ref[Chunk[Option[ErrorCode]]]): FeatureHook =
    new FeatureHook {
      override def finallyAfter(ctx: HookContext, details: Option[FlagResolution[_]], hints: HookHints): UIO[Unit] =
        ZIO.foreachDiscard(details)(d => seen.update(_ :+ d.errorCode))
    }

  def spec = suite("TransactionRereadAfterCrossTypeReadSpec")(
    test("a string flag keeps its value after a boolean read of it was a type mismatch")(reread(converts = false)),
    test("a string flag keeps its value after a boolean read of it was answered")(reread(converts = true)),
    test("a string read after a boolean read is cached for the next string read") {
      val provider = new Changing
      withFlags(provider) { ff =>
        ff.transactionEither() {
          ff.boolean("flag", default = false) *>
            ff.stringDetails("flag", "default").zip(ff.stringDetails("flag", "default"))
        }
      }.map { tx =>
        val (first, second) = tx.result
        assertTrue(
          first.value == "s1",
          second.value == "s1",
          second.reason == ResolutionReason.Cached,
          provider.stringCalls.get() == 1
        )
      }
    },
    test("an object read after a boolean read is cached for the next object read") {
      val provider = new Changing
      withFlags(provider) { ff =>
        ff.transactionEither() {
          ff.boolean("flag", default = false) *>
            ff.objDetails("flag", Map.empty[String, Any]).zip(ff.objDetails("flag", Map.empty[String, Any]))
        }
      }.map { tx =>
        val (first, second) = tx.result
        assertTrue(
          first.value == Map[String, Any]("v" -> "o1"),
          second.value == Map[String, Any]("v" -> "o1"),
          second.reason == ResolutionReason.Cached,
          provider.objectCalls.get() == 1
        )
      }
    },
    test("alternating boolean and string reads call the provider once per type") {
      val provider = new Changing
      withFlags(provider) { ff =>
        ff.transactionEither() {
          for {
            b1 <- ff.boolean("flag", default = false)
            s1 <- ff.string("flag", "default")
            b2 <- ff.boolean("flag", default = false)
            s2 <- ff.string("flag", "default")
          } yield (b1, s1, b2, s2)
        }
      }.map { tx =>
        assertTrue(
          tx.result == ((true, "s1", true, "s1")),
          provider.booleanCalls.get() == 1,
          provider.stringCalls.get() == 1
        )
      }
    },
    test("a good answer after a type mismatch replaces it and is cached") {
      val provider = new Mismatching
      withFlags(provider) { ff =>
        for {
          seen <- Ref.make(Chunk.empty[Option[ErrorCode]])
          _    <- ff.addHook(recordingHook(seen))
          tx   <- ff.transactionEither() {
            for {
              bool   <- ff.boolean("flag", default = false).either
              first  <- ff.string("flag", "default")
              second <- ff.stringDetails("flag", "default")
            } yield (bool.isLeft, first, second)
          }
          codes <- seen.get
        } yield (tx, codes)
      }.map { case (tx, codes) =>
        val (mismatched, first, second) = tx.result
        assertTrue(
          mismatched,
          first == "s1",
          second.value == "s1",
          second.reason == ResolutionReason.Cached,
          tx.toValueMap.get("flag") == Some("s1"),
          codes == Chunk[Option[ErrorCode]](Some(ErrorCode.TypeMismatch), None, None)
        )
      }
    },
    test("a type mismatch after a good answer is served but not recorded, and asking again calls the provider") {
      val provider = new Mismatching
      withFlags(provider) { ff =>
        for {
          seen <- Ref.make(Chunk.empty[Option[ErrorCode]])
          _    <- ff.addHook(recordingHook(seen))
          tx   <- ff.transactionEither() {
            for {
              first  <- ff.string("flag", "default")
              bool   <- ff.boolean("flag", default = false).either
              again  <- ff.boolean("flag", default = false).either
              second <- ff.stringDetails("flag", "default")
            } yield (first, bool.isLeft, again.isLeft, second)
          }
          codes <- seen.get
        } yield (tx, codes)
      }.map { case (tx, codes) =>
        val (first, mismatched, mismatchedAgain, second) = tx.result
        val recorded                                     = tx.evaluatedFlags.get("flag")
        assertTrue(
          first == "s1",
          mismatched,
          mismatchedAgain,
          second.value == "s1",
          second.reason == ResolutionReason.Cached,
          provider.booleanCalls.get() == 2,
          recorded.map(e => e.value: Any) == Some("s1"),
          recorded.flatMap(_.resolution.errorCode) == None,
          codes == Chunk[Option[ErrorCode]](None, Some(ErrorCode.TypeMismatch), Some(ErrorCode.TypeMismatch), None)
        )
      }
    },
    test("with caching off each read of either type gets its own answer and the last one is reported") {
      val provider = new Changing
      withFlags(provider) { ff =>
        ff.transactionEither(cacheEvaluations = false) {
          for {
            first  <- ff.string("flag", "default")
            bool   <- ff.boolean("flag", default = false)
            second <- ff.string("flag", "default")
          } yield (first, bool, second)
        }
      }.map { tx =>
        assertTrue(tx.result == (("s1", true, "s2")), tx.toValueMap.get("flag") == Some("s2"))
      }
    },
    test("a type that rejects the held string asks the provider every time and leaves the held value in place") {
      val provider = new Rephased
      withFlags(provider) { ff =>
        ff.transactionEither() {
          for {
            held   <- ff.string("flag", "default")
            first  <- ff.valueDetails[Phase]("flag", Phase("phase-0"))
            second <- ff.valueDetails[Phase]("flag", Phase("phase-0"))
            again  <- ff.stringDetails("flag", "default")
          } yield (held, first, second, again)
        }
      }.map { tx =>
        val (held, first, second, again) = tx.result
        assertTrue(
          held == "plain",
          first.value == Phase("phase-2"),
          second.value == Phase("phase-3"),
          second.reason == ResolutionReason.Static,
          again.value == "plain",
          again.reason == ResolutionReason.Cached,
          tx.toValueMap.get("flag") == Some("plain")
        )
      }
    },
    test("the result shows the first clean answer when two types were read") {
      val provider = new Changing
      withFlags(provider) { ff =>
        ff.transactionEither() {
          ff.boolean("flag", default = false) *> ff.string("flag", "default")
        }
      }.map { tx =>
        assertTrue(tx.result == "s1", tx.flagCount == 1, tx.toValueMap.get("flag") == Some(true))
      }
    }
  ) @@ TestAspect.withLiveClock @@ TestAspect.timeout(60.seconds)
}
