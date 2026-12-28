package zio.openfeature

import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.{AtomicBoolean, AtomicReference}

import zio._
import zio.test._
import zio.openfeature.SharedApiFixtures._
import zio.openfeature.internal.ProviderEvaluations
import dev.openfeature.sdk.{
  EvaluationContext => OFEvaluationContext,
  FlagEvaluationDetails,
  HookContext => JavaHookContext,
  OpenFeatureAPI,
  Value
}

/** An `after` hook that dies replaces the provider's answer with the caller's default and a `General` error code. The
  * transaction records that, as it records any read that got an error code, and does not serve the replaced answer to a
  * later read. An answer that another read was served stays.
  *
  * Shared (cross-compiled) test source dir: braces only.
  */
object TransactionFailedAfterHookSpec extends ZIOSpecDefault {

  // The string flag is `flag`, the double one `ratio`, the integer one 7, the boolean one `true` and the object one
  // "obj". The first object call waits until `release`.
  private class OneFlag extends Gated(open = true) {
    val flag              = new AtomicReference("v1")
    val ratio             = new AtomicReference(2.5)
    val objectEntered     = new CountDownLatch(1)
    val release           = new CountDownLatch(1)
    private val heldCalls = new AtomicBoolean(false)

    override def getStringEvaluation(k: String, d: String, c: OFEvaluationContext) =
      ProviderEvaluations.of(flag.get(), "STATIC")
    override def getDoubleEvaluation(k: String, d: java.lang.Double, c: OFEvaluationContext) =
      ProviderEvaluations.of(java.lang.Double.valueOf(ratio.get()), "STATIC")
    override def getIntegerEvaluation(k: String, d: java.lang.Integer, c: OFEvaluationContext) =
      ProviderEvaluations.of(java.lang.Integer.valueOf(7), "STATIC")
    override def getBooleanEvaluation(k: String, d: java.lang.Boolean, c: OFEvaluationContext) =
      ProviderEvaluations.of(java.lang.Boolean.TRUE, "STATIC")
    override def getObjectEvaluation(k: String, d: Value, c: OFEvaluationContext) = {
      if (heldCalls.compareAndSet(false, true)) {
        objectEntered.countDown()
        release.await()
      }
      ProviderEvaluations.of(new Value("obj"), "STATIC")
    }
  }

  // A provider whose own `after` hook throws.
  final private class ThrowingProviderHook extends OneFlag {
    private val hook = new dev.openfeature.sdk.Hook[String] {
      override def after(
        ctx: JavaHookContext[String],
        details: FlagEvaluationDetails[String],
        hints: java.util.Map[String, AnyRef]
      ): Unit = throw new RuntimeException("provider after boom")
    }

    override def getProviderHooks(): java.util.List[dev.openfeature.sdk.Hook[_]] =
      java.util.Collections.singletonList[dev.openfeature.sdk.Hook[_]](hook)
  }

  // Resolved on the object path, and accepts a string, so a read of it can be served the value of a string read.
  final private case class Label(text: String)

  implicit private val labelFlagType: FlagType[Label] =
    FlagType.from[Label](
      "Label",
      Label("none"),
      {
        case s: String => Right(Label(s))
        case other     => Left("not a label: " + other)
      },
      (label: Label) => label.text
    )

  // A string-backed type that throws when asked to encode anything but its default.
  final private case class Tag(text: String)

  implicit private val tagFlagType: FlagType[Tag] =
    FlagType.mapped[Tag, String]("Tag", Tag("none"))(
      Tag(_),
      tag => if (tag.text == "none") tag.text else throw new IllegalStateException(s"no encoding for $tag")
    )

  private def onAfter(effect: UIO[Unit]): FeatureHook = new FeatureHook {
    override def after[A](ctx: HookContext, details: FlagResolution[A], hints: HookHints): UIO[Unit] = effect
  }

  private val boom: UIO[Unit] = ZIO.die(new RuntimeException("after boom"))

  private def withHooks(hooks: FeatureHook*): EvaluationOptions =
    hooks.foldLeft(EvaluationOptions.empty)(_.withHook(_))

  private val dyingAfter: EvaluationOptions = withHooks(onAfter(boom))

  private def readWithDyingHook(ff: FeatureFlags): UIO[FlagResolution[String]] =
    ff.resolveOrDefault[String]("flag", "default", EvaluationContext.empty, dyingAfter)

  private def read(ff: FeatureFlags) = ff.stringDetails("flag", "default")

  // The value and error code the transaction shows for the flag.
  private def recorded(ff: FeatureFlags): UIO[Option[(Any, Option[ErrorCode])]] =
    ff.currentEvaluatedFlags.map(_.get("flag").map(e => (e.value: Any, e.resolution.errorCode)))

  private val replaced: Option[(Any, Option[ErrorCode])] = Some(("default", Some(ErrorCode.General)))
  private val kept: Option[(Any, Option[ErrorCode])]     = Some(("v1", None))

  // A read that waits in its `after` hook until `release`, then runs the rest of the hook.
  final private case class HeldRead[A](
    fiber: Fiber.Runtime[Nothing, FlagResolution[A]],
    release: Promise[Nothing, Unit]
  ) {
    def finish: UIO[FlagResolution[A]] = release.succeed(()) *> fiber.join
  }

  private def holdInAfter(ff: FeatureFlags, rest: UIO[Unit]): UIO[HeldRead[String]] =
    holdInAfterOf[String](ff, "default", rest)

  private def holdInAfterOf[A: FlagType](ff: FeatureFlags, default: A, rest: UIO[Unit]): UIO[HeldRead[A]] =
    for {
      entered <- Promise.make[Nothing, Unit]
      release <- Promise.make[Nothing, Unit]
      options = withHooks(onAfter(entered.succeed(()) *> release.await *> rest))
      fiber <- ff.resolveOrDefault[A]("flag", default, EvaluationContext.empty, options).fork
      _     <- entered.await
    } yield HeldRead(fiber, release)

  private def withProvider[P <: OneFlag, A](provider: => P)(
    f: (FeatureFlags, P) => ZIO[Any, Any, A]
  ): ZIO[Any, Any, A] =
    ZIO.scoped {
      ZIO.suspendSucceed {
        val p = provider
        for {
          ff  <- syncBuild(OpenFeatureAPI.createIsolated(), p, Some("tx"), 5.seconds, owns = true)
          _   <- ZIO.addFinalizer(ZIO.succeed(p.release.countDown()))
          out <- f(ff, p)
        } yield out
      }
    }

  private def withFlag[A](f: (FeatureFlags, OneFlag) => ZIO[Any, Any, A]): ZIO[Any, Any, A] =
    withProvider(new OneFlag)(f)

  // Two overlapping reads of one value, both of which die: the second is served the first one's answer from the cache.
  private def bothDie(recorderFirst: Boolean) =
    withFlag { (ff, provider) =>
      ff.transactionEither() {
        for {
          recorder <- holdInAfter(ff, boom)
          cached   <- holdInAfter(ff, boom)
          (first, second) = if (recorderFirst) (recorder, cached) else (cached, recorder)
          _       <- first.finish
          between <- recorded(ff)
          _       <- second.finish
          after   <- recorded(ff)
          _       <- ZIO.succeed(provider.flag.set("v2"))
          next    <- read(ff)
        } yield (between, after, next)
      }.map { tx =>
        val (between, after, next) = tx.result
        assertTrue(
          between == kept,
          after == replaced,
          next.value == "v2",
          next.reason == ResolutionReason.Static
        )
      }
    }

  def spec = suite("TransactionFailedAfterHookSpec")(
    test("the transaction records the default and error code the caller was served") {
      withFlag { (ff, _) =>
        ff.transactionEither()(readWithDyingHook(ff)).map { tx =>
          val served        = tx.result
          val recordedValue = tx.toValueMap.get("flag")
          val recordedCode  = tx.getEvaluation("flag").flatMap(_.resolution.errorCode)
          assertTrue(
            served.value == "default",
            served.errorCode == Some(ErrorCode.General),
            recordedValue == Some(served.value),
            recordedCode == served.errorCode
          )
        }
      }
    },
    test("the next read asks the provider instead of serving the answer the failed hook replaced") {
      withFlag { (ff, provider) =>
        ff.transactionEither() {
          readWithDyingHook(ff) *> ZIO.succeed(provider.flag.set("v2")) *> ff.stringDetails("flag", "default")
        }.map { tx =>
          val next = tx.result
          assertTrue(next.value == "v2", next.reason == ResolutionReason.Static)
        }
      }
    },
    test("a cached re-read whose hook dies leaves the answer the first read was served") {
      withFlag { (ff, provider) =>
        ff.transactionEither() {
          for {
            _      <- read(ff)
            _      <- ZIO.succeed(provider.flag.set("v2"))
            failed <- readWithDyingHook(ff)
            next   <- read(ff)
          } yield (failed, next)
        }.map { tx =>
          val (failed, next) = tx.result
          assertTrue(
            failed.value == "default",
            next.value == "v1",
            next.reason == ResolutionReason.Cached,
            tx.toValueMap.get("flag") == Some("v1")
          )
        }
      }
    },
    test("the recording read's hook dying leaves the answer a read from the cache was served") {
      withFlag { (ff, provider) =>
        ff.transactionEither() {
          for {
            recorder <- holdInAfter(ff, boom)
            other    <- read(ff)
            failed   <- recorder.finish
            _        <- ZIO.succeed(provider.flag.set("v2"))
            next     <- read(ff)
          } yield (other, failed, next)
        }.map { tx =>
          val (other, failed, next) = tx.result
          assertTrue(
            other.value == "v1",
            other.reason == ResolutionReason.Cached,
            failed.value == "default",
            next.value == "v1",
            next.reason == ResolutionReason.Cached,
            tx.toValueMap.get("flag") == Some("v1")
          )
        }
      }
    },
    test("two reads that both die replace the answer once the recording one, then the cached one, has") {
      bothDie(recorderFirst = true)
    },
    test("two reads that both die replace the answer once the cached one, then the recording one, has") {
      bothDie(recorderFirst = false)
    },
    test("a read interrupted in its hooks keeps the answer when another read of it dies") {
      withFlag { (ff, provider) =>
        ff.transactionEither() {
          for {
            interrupted <- holdInAfter(ff, ZIO.unit)
            _           <- readWithDyingHook(ff)
            _           <- interrupted.fiber.interrupt
            _           <- ZIO.succeed(provider.flag.set("v2"))
            next        <- read(ff)
          } yield next
        }.map { tx =>
          val next = tx.result
          assertTrue(next.value == "v1", next.reason == ResolutionReason.Cached)
        }
      }
    },
    test("an answer an after hook read stays when a later hook dies") {
      withFlag { (ff, provider) =>
        ff.transactionEither() {
          for {
            seen <- Ref.make(Option.empty[String])
            // `after` runs in reverse order: the read first, then the defect.
            reading = onAfter(ff.string("flag", "default").orDie.flatMap(v => seen.set(Some(v))))
            options = withHooks(onAfter(boom), reading)
            _      <- ff.resolveOrDefault[String]("flag", "default", EvaluationContext.empty, options)
            inHook <- seen.get
            _      <- ZIO.succeed(provider.flag.set("v2"))
            next   <- read(ff)
          } yield (inHook, next)
        }.map { tx =>
          val (inHook, next) = tx.result
          assertTrue(inHook == Some("v1"), next.value == "v1", next.reason == ResolutionReason.Cached)
        }
      }
    },
    test("an override read whose hook dies is recorded as the default, and the next read gets the override") {
      withFlag { (ff, _) =>
        ff.transactionEither(overrides = Map("flag" -> "forced")) {
          for {
            _     <- readWithDyingHook(ff)
            entry <- ff.currentEvaluatedFlags.map(_.get("flag"))
            next  <- read(ff)
          } yield (entry, next)
        }.map { tx =>
          val (entry, next) = tx.result
          assertTrue(
            entry.map(e => e.value: Any) == Some("default"),
            entry.flatMap(_.resolution.errorCode) == Some(ErrorCode.General),
            entry.map(_.wasOverridden) == Some(true),
            next.value == "forced",
            tx.toValueMap.get("flag") == Some("forced"),
            tx.overriddenFlags == Set("flag")
          )
        }
      }
    },
    test("with caching off, a read's own entry is corrected") {
      withFlag { (ff, _) =>
        ff.transactionEither(cacheEvaluations = false)(readWithDyingHook(ff) *> recorded(ff)).map { tx =>
          assertTrue(tx.result == replaced)
        }
      }
    },
    test("with caching off, a later read's entry is not corrected by an earlier one") {
      withFlag { (ff, provider) =>
        ff.transactionEither(cacheEvaluations = false) {
          for {
            earlier <- holdInAfter(ff, boom)
            _       <- ZIO.succeed(provider.flag.set("v2"))
            _       <- read(ff)
            _       <- earlier.finish
            entry   <- recorded(ff)
          } yield entry
        }.map(tx => assertTrue(tx.result == Some(("v2", None))))
      }
    },
    test("a read that could not use the answer does not keep it") {
      withFlag { (ff, provider) =>
        ff.transactionEither() {
          for {
            ratio <- holdInAfterOf[Double](ff, 0.0, boom)
            // Numeric reads share an entry, but 2.5 is no `Int`: this one gets the provider's own answer.
            whole <- ff.resolveOrDefault[Int]("flag", 0)
            _     <- ratio.finish
            entry <- recorded(ff)
            _     <- ZIO.succeed(provider.ratio.set(3.5))
            next  <- ff.resolveOrDefault[Double]("flag", 0.0)
          } yield (whole, entry, next)
        }.map { tx =>
          val (whole, entry, next) = tx.result
          assertTrue(
            whole.value == 7,
            entry == Some((0.0, Some(ErrorCode.General))),
            next.value == 3.5,
            next.reason == ResolutionReason.Static
          )
        }
      }
    },
    test("a failed read of another type leaves the answer of the first type") {
      withFlag { (ff, provider) =>
        ff.transactionEither() {
          for {
            _       <- ff.boolean("flag", default = false)
            _       <- readWithDyingHook(ff)
            entry   <- recorded(ff)
            _       <- ZIO.succeed(provider.flag.set("v2"))
            text    <- read(ff)
            boolean <- ff.booleanDetails("flag", default = false)
          } yield (entry, text, boolean)
        }.map { tx =>
          val (entry, text, boolean) = tx.result
          assertTrue(
            entry == Some((true, None)),
            text.value == "v2",
            text.reason == ResolutionReason.Static,
            boolean.value,
            boolean.reason == ResolutionReason.Cached
          )
        }
      }
    },
    test("a read that has its own entry and was served another one gives both back when it dies") {
      withFlag { (ff, provider) =>
        ff.transactionEither() {
          for {
            // Both reads look the key up before either is recorded; the string read is recorded first.
            label <- ff
              .resolveOrDefault[Label]("flag", Label("default"), EvaluationContext.empty, dyingAfter)
              .fork
            _       <- ZIO.attemptBlockingInterrupt(provider.objectEntered.await()).orDie
            text    <- holdInAfter(ff, boom)
            _       <- ZIO.succeed(provider.release.countDown())
            _       <- label.join
            between <- recorded(ff)
            _       <- text.finish
            after   <- recorded(ff)
          } yield (between, after)
        }.map { tx =>
          val (between, after) = tx.result
          assertTrue(between == kept, after == replaced)
        }
      }
    },
    test("the typed tier dies with the hook's defect, and the later stages see the default in the transaction") {
      withFlag { (ff, _) =>
        for {
          seen <- Ref.make(Chunk.empty[(String, Option[(Any, Option[ErrorCode])])])
          see  = (stage: String) => recorded(ff).flatMap(entry => seen.update(_ :+ ((stage, entry))))
          hook = new FeatureHook {
            override def after[A](ctx: HookContext, details: FlagResolution[A], hints: HookHints): UIO[Unit] = boom
            override def error(ctx: HookContext, err: FeatureFlagError, hints: HookHints): UIO[Unit] = see("error")
            override def finallyAfter(
              ctx: HookContext,
              details: Option[FlagResolution[_]],
              hints: HookHints
            ): UIO[Unit] = see("finally")
          }
          tx <- ff.transactionEither() {
            ff.stringDetails("flag", "default", EvaluationContext.empty, withHooks(hook)).exit
          }
          stages <- seen.get
        } yield assertTrue(
          tx.result.causeOption.flatMap(_.dieOption).map(_.getMessage) == Some("after boom"),
          stages == Chunk(("error", replaced), ("finally", replaced)),
          tx.toValueMap.get("flag") == Some("default")
        )
      }
    },
    test("the answer is replaced whether the dying hook runs before or after another") {
      withFlag { (ff, _) =>
        val quiet = onAfter(ZIO.unit)
        ff.transactionEither() {
          ff.resolveOrDefault[String]("a", "default", EvaluationContext.empty, withHooks(onAfter(boom), quiet)) *>
            ff.resolveOrDefault[String]("b", "default", EvaluationContext.empty, withHooks(quiet, onAfter(boom)))
        }.map { tx =>
          assertTrue(tx.toValueMap == Map[String, Any]("a" -> "default", "b" -> "default"))
        }
      }
    },
    test("a read whose before hook dies records nothing") {
      withFlag { (ff, _) =>
        val dyingBefore = new FeatureHook {
          override def before(ctx: HookContext, hints: HookHints): UIO[Option[EvaluationContext]] =
            ZIO.die(new RuntimeException("before boom"))
        }
        ff.transactionEither() {
          ff.resolveOrDefault[String]("flag", "default", EvaluationContext.empty, withHooks(dyingBefore))
        }.map(tx => assertTrue(tx.result.value == "default", tx.evaluatedFlags.isEmpty))
      }
    },
    test("a provider's after hook that throws is recorded as the default with a General code") {
      withProvider(new ThrowingProviderHook) { (ff, _) =>
        ff.transactionEither() {
          ff.resolveOrDefault[String]("flag", "default") *> recorded(ff)
        }.map(tx => assertTrue(tx.result == replaced))
      }
    },
    test("a value that cannot be encoded is replaced when its own read dies, and stays when a later one does") {
      withFlag { (ff, provider) =>
        def tagWithDyingHook = ff.resolveOrDefault[Tag]("flag", Tag("none"), EvaluationContext.empty, dyingAfter)
        ff.transactionEither() {
          for {
            _      <- tagWithDyingHook
            failed <- recorded(ff)
            first  <- ff.resolveOrDefault[Tag]("flag", Tag("none"))
            _      <- ZIO.succeed(provider.flag.set("v2"))
            _      <- tagWithDyingHook
            entry  <- recorded(ff)
          } yield (failed, first, entry)
        }.map { tx =>
          val (failed, first, entry) = tx.result
          assertTrue(
            failed == Some((Tag("none"), Some(ErrorCode.General))),
            first.value == Tag("v1"),
            entry == Some((Tag("v1"), None))
          )
        }
      }
    },
    test("a hook that dies after the block has ended does not change the result") {
      withFlag { (ff, _) =>
        for {
          tx     <- ff.transactionEither()(holdInAfter(ff, boom))
          served <- tx.result.finish
        } yield assertTrue(
          served.value == "default",
          tx.toValueMap.get("flag") == Some("v1"),
          tx.getEvaluation("flag").flatMap(_.resolution.errorCode) == None
        )
      }
    }
  ) @@ TestAspect.withLiveClock @@ TestAspect.timeout(60.seconds)
}
