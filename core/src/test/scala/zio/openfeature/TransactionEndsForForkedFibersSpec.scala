package zio.openfeature

import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicReference

import zio._
import zio.test._
import zio.openfeature.SharedApiFixtures._
import zio.openfeature.internal.ProviderEvaluations
import dev.openfeature.sdk.{EvaluationContext => OFEvaluationContext, OpenFeatureAPI}

/** A transaction ends when its block returns, for the fibers forked in it too: one still running then is outside any
  * transaction, so it reads from the provider and can open a transaction of its own.
  *
  * Shared (cross-compiled) test source dir: braces only.
  */
object TransactionEndsForForkedFibersSpec extends ZIOSpecDefault {

  // Answers "<flag>:<targeting key it was asked with>", "nobody" when there is none. A read of "held" waits in the
  // provider until `release`.
  final private class EchoesFlagAndTarget extends Gated(open = true) {
    val flag    = new AtomicReference("v1")
    val entered = new CountDownLatch(1)
    val release = new CountDownLatch(1)

    override def getStringEvaluation(k: String, d: String, c: OFEvaluationContext) = {
      if (k == "held") {
        entered.countDown()
        release.await()
      }
      val target = Option(c.getTargetingKey).filter(_.nonEmpty).getOrElse("nobody")
      ProviderEvaluations.of(s"${flag.get()}:$target", "STATIC")
    }
  }

  private val alice = EvaluationContext("alice")

  private def withFlags[A](use: (FeatureFlags, EchoesFlagAndTarget) => ZIO[Any, Any, A]): ZIO[Any, Any, A] =
    ZIO.scoped {
      ZIO.suspendSucceed {
        val provider = new EchoesFlagAndTarget
        for {
          ff  <- syncBuild(OpenFeatureAPI.createIsolated(), provider, Some("tx"), 5.seconds, owns = true)
          _   <- ZIO.addFinalizer(ZIO.succeed(provider.release.countDown()))
          out <- use(ff, provider)
        } yield out
      }
    }

  /** Opens a transaction that overrides "overridden" and reads "cached", forks `late` in it, and lets `late` run once
    * the block has returned and the flag has changed from "v1" to "v2".
    */
  private def afterTheBlock[A](late: FeatureFlags => ZIO[Any, Any, A]): ZIO[Any, Any, A] =
    withFlags { (ff, provider) =>
      for {
        returned <- Promise.make[Nothing, Unit]
        tx       <- ff.transactionEither(overrides = Map("overridden" -> "override"), context = alice) {
          ff.string("cached", "default") *> (returned.await *> late(ff)).fork
        }
        _   <- ZIO.succeed(provider.flag.set("v2"))
        _   <- returned.succeed(())
        out <- tx.result.join
      } yield out
    }

  // inTransaction, the keys of transactionEvaluations and of currentEvaluatedFlags, "overridden", "cached"
  private type Seen = (Boolean, Option[Set[String]], Set[String], String, String)

  private def observe(ff: FeatureFlags): ZIO[Any, Any, Seen] =
    for {
      inTransaction <- ff.inTransaction
      evaluations   <- ff.transactionEvaluations
      current       <- ff.currentEvaluatedFlags
      overridden    <- ff.string("overridden", "default")
      cached        <- ff.string("cached", "default")
    } yield (inTransaction, evaluations.map(_.keySet), current.keySet, overridden, cached)

  private val outside: Seen = (false, None, Set.empty[String], "v2:nobody", "v2:nobody")

  /** Ends a transaction's block with `end`, `finish` waiting for or interrupting its fiber, then lets a fiber forked in
    * the block observe. Returns how the block ended (failed, died, interrupted; `None` for success) and what the fork
    * saw.
    */
  private def survivorOf(
    end: IO[String, Unit],
    finish: Fiber[Any, Any] => UIO[Exit[Any, Any]]
  ): ZIO[Any, Any, (Option[(Boolean, Boolean, Boolean)], Seen)] =
    withFlags { (ff, provider) =>
      for {
        returned <- Promise.make[Nothing, Unit]
        handed   <- Promise.make[Nothing, Fiber[Any, Seen]]
        owner    <- ff
          .transactionEither(overrides = Map("overridden" -> "override"), context = alice) {
            ff.string("cached", "default") *>
              (returned.await *> observe(ff)).forkDaemon.flatMap(handed.succeed(_)) *> end
          }
          .fork
        fork <- handed.await
        exit <- finish(owner)
        _    <- ZIO.succeed(provider.flag.set("v2"))
        _    <- returned.succeed(())
        seen <- fork.join
      } yield (exit.causeOption.map(c => (c.failureOption.isDefined, c.dieOption.isDefined, c.isInterrupted)), seen)
    }

  def spec = suite("TransactionEndsForForkedFibersSpec")(
    test("a fiber that outlives the block is in no transaction") {
      afterTheBlock(ff => ff.inTransaction.zip(ff.transactionEvaluations.map(_.map(_.keySet)))).map {
        case (inTransaction, evaluated) => assertTrue(!inTransaction, evaluated.isEmpty)
      }
    },
    test("a fiber that outlives the block reads from the provider, not the override or the cache") {
      afterTheBlock(ff => ff.string("overridden", "default").zip(ff.string("cached", "default"))).map {
        case (overridden, cached) => assertTrue(overridden == "v2:nobody", cached == "v2:nobody")
      }
    },
    test("a fiber that outlives the block can open its own transaction") {
      afterTheBlock { ff =>
        ff.transactionEither(overrides = Map("overridden" -> "own"))(ff.string("overridden", "default")).either
      }.map(own => assertTrue(own.map(_.result) == Right("own")))
    },
    test("the transaction ends when the block succeeds") {
      survivorOf(ZIO.unit, _.await).map { case (ended, seen) =>
        assertTrue(ended == None, seen == outside)
      }
    },
    test("the transaction ends when the block fails") {
      survivorOf(ZIO.fail("boom"), _.await).map { case (ended, seen) =>
        assertTrue(ended == Some((true, false, false)), seen == outside)
      }
    },
    test("the transaction ends when the block dies") {
      survivorOf(ZIO.die(new RuntimeException("defect")), _.await).map { case (ended, seen) =>
        assertTrue(ended == Some((false, true, false)), seen == outside)
      }
    },
    test("the transaction ends when the block is interrupted") {
      survivorOf(ZIO.never, _.interrupt).map { case (ended, seen) =>
        assertTrue(ended == Some((false, false, true)), seen == outside)
      }
    },
    test("a read waiting for the provider when the block ends returns its own answer and is not recorded") {
      withFlags { (ff, provider) =>
        for {
          // The reusing call builds its result after the read, so a late record would show in it.
          outer <- ff.transactionEither() {
            ff.transactionEither(nested = NestedPolicy.Reuse)(ff.stringDetails("held", "default")).forkDaemon <*
              ZIO.attemptBlockingInterrupt(provider.entered.await()).orDie
          }
          _    <- ZIO.succeed(provider.release.countDown())
          late <- outer.result.join
        } yield assertTrue(
          late.result.value == "v1:nobody",
          late.result.reason == ResolutionReason.Static,
          late.allFlagKeys.isEmpty,
          outer.allFlagKeys.isEmpty
        )
      }
    },
    test("a read in a before hook when the block ends gets the provider's answer and keeps the merged context") {
      withFlags { (ff, provider) =>
        for {
          entered  <- Promise.make[Nothing, Unit]
          returned <- Promise.make[Nothing, Unit]
          hook = new FeatureHook {
            override def before(ctx: HookContext, hints: HookHints): UIO[Option[EvaluationContext]] =
              entered.succeed(()) *> returned.await.as(None)
          }
          tx <- ff.transactionEither(overrides = Map("overridden" -> "override"), context = alice) {
            ff.addHook(hook) *> ff.stringDetails("overridden", "default").forkDaemon <* entered.await
          }
          _    <- ZIO.succeed(provider.flag.set("v2"))
          _    <- returned.succeed(())
          read <- tx.result.join
        } yield assertTrue(
          read.value == "v2:alice",
          read.reason == ResolutionReason.Static,
          tx.allFlagKeys.isEmpty
        )
      }
    },
    test("a fork in a reusing call leaves the transaction when the outer block ends") {
      withFlags { (ff, provider) =>
        for {
          cachedRead <- Promise.make[Nothing, Unit]
          returned   <- Promise.make[Nothing, Unit]
          outer      <- ff.transactionEither(overrides = Map("overridden" -> "override"), context = alice) {
            ff.transactionEither(
              overrides = Map("overridden" -> "inner", "late" -> "inner"),
              nested = NestedPolicy.Reuse
            ) {
              for {
                cached     <- ff.string("cached", "default")
                _          <- cachedRead.succeed(())
                _          <- returned.await
                late       <- ff.string("late", "default")
                overridden <- ff.string("overridden", "default")
              } yield (cached, late, overridden)
            }.forkDaemon <* cachedRead.await
          }
          _     <- ZIO.succeed(provider.flag.set("v2"))
          _     <- returned.succeed(())
          inner <- outer.result.join
        } yield assertTrue(
          inner.result == (("v1:alice", "v2:nobody", "v2:nobody")),
          inner.allFlagKeys == Set("cached")
        )
      }
    },
    test("a reusing call that returns does not end the outer transaction") {
      withFlags { (ff, provider) =>
        ff.transactionEither(overrides = Map("overridden" -> "override")) {
          for {
            _             <- ff.string("cached", "default")
            _             <- ff.transactionEither(nested = NestedPolicy.Reuse)(ZIO.unit)
            _             <- ZIO.succeed(provider.flag.set("v2"))
            inTransaction <- ff.inTransaction
            overridden    <- ff.string("overridden", "default")
            cached        <- ff.string("cached", "default")
          } yield (inTransaction, overridden, cached)
        }.map(tx => assertTrue(tx.result == ((true, "override", "v1:nobody"))))
      }
    }
  ) @@ TestAspect.withLiveClock @@ TestAspect.timeout(60.seconds)
}
