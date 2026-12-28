package zio.openfeature

import zio._
import zio.stream.ZStream
import zio.test._
import zio.openfeature.FeatureFlagError.EvaluationError
import zio.openfeature.SharedApiFixtures._
import zio.openfeature.internal.ProviderEvaluations
import dev.openfeature.sdk.{EvaluationContext => OFEvaluationContext, OpenFeatureAPI}

/** Joining a fiber gives the joiner that fiber's result, not its transaction or its scoped context: the joiner keeps
  * its own, or none.
  *
  * Shared (cross-compiled) test source dir: braces only.
  */
object FiberJoinIsolationSpec extends ZIOSpecDefault {

  // Answers with the targeting key it was asked with, "nobody" when there is none.
  final private class EchoesTarget extends Gated(open = true) {
    override def getStringEvaluation(k: String, d: String, c: OFEvaluationContext) =
      ProviderEvaluations.of(Option(c.getTargetingKey).filter(_.nonEmpty).getOrElse("nobody"), "TARGETING_MATCH")
  }

  private val alice = EvaluationContext("alice")
  private val bob   = EvaluationContext("bob")
  private val carol = EvaluationContext("carol")

  // Both suspended, so that every run has an API and a provider of its own: a suite passes one effect to all its tests.
  private def instance: ZIO[Scope, Throwable, FeatureFlags] =
    ZIO.suspendSucceed(
      syncBuild(OpenFeatureAPI.createIsolated(), new EchoesTarget, Some("join"), 5.seconds, owns = true)
    )

  private def registryInstances: ZIO[Scope, Throwable, FeatureFlagRegistry] =
    ZIO.suspendSucceed(
      FeatureFlagRegistry.fromProvider(new EchoesTarget).build.map(_.get[FeatureFlagRegistry])
    )

  /** Runs `body` with a finished fiber that was forked in another fiber's transaction, which overrides "flag", and in
    * its `withContext(alice)`. Both blocks stay open until `body` ends.
    */
  private def withForeignFiber[A](
    ff: FeatureFlags
  )(body: Fiber[EvaluationError, String] => ZIO[Any, Any, A]): ZIO[Any, Any, A] =
    for {
      handedOver <- Promise.make[Nothing, Fiber[EvaluationError, String]]
      done       <- Promise.make[Nothing, Unit]
      owner      <- ff
        .transactionEither(overrides = Map("flag" -> "foreign override")) {
          ff.withContext(alice) {
            ff.string("flag", "default").fork.tap(_.await).flatMap(handedOver.succeed(_)) *> done.await
          }
        }
        .fork
      out <- handedOver.await.flatMap(body).ensuring(done.succeed(()))
      _   <- owner.join
    } yield out

  // ---- every operator that runs part of the caller's effect on another fiber ----

  private type Step     = ZIO[Any, Any, Unit]
  private type Operator = (String, Step => Step)

  private def operator(name: String)(run: Step => Step): Operator = (name, run)

  private def operators(ff: FeatureFlags): List[Operator] = {
    // A fiber that rewrites the scoped context and then never completes: the side that loses or expires.
    val stuck: Step = ff.withContext(carol)(ZIO.never)
    // A sibling that rewrites the scoped context and completes.
    val sibling: Step = ff.withContext(carol)(ZIO.unit)
    List(
      operator("fork and join")(z => z.fork.flatMap(_.join)),
      operator("nested joins")(z => z.fork.flatMap(_.join).fork.flatMap(_.join)),
      operator("forkDaemon and inheritAll") { z =>
        z.forkDaemon.flatMap(f => f.await.flatMap(exit => f.inheritAll *> exit))
      },
      operator("forkScoped")(z => ZIO.scoped[Any](z.forkScoped.flatMap(_.join))),
      operator("race, left side")(z => z.race(ZIO.never)),
      operator("race, right side")(z => ZIO.never.race(z)),
      operator("race, lost")(z => stuck.race(ZIO.unit) *> z),
      operator("raceAll")(z => z.raceAll(List(ZIO.never))),
      operator("raceFirst")(z => z.raceFirst(ZIO.never)),
      operator("timeout, in time")(z => z.timeout(30.seconds).unit),
      operator("timeout, expired")(z => stuck.timeout(10.millis) *> z),
      operator("disconnect")(z => z.disconnect),
      operator("disconnect and timeout, in time")(z => z.disconnect.timeout(30.seconds).unit),
      operator("disconnect and timeout, expired")(z => stuck.disconnect.timeout(10.millis) *> z),
      operator("zipPar, left side")(z => z.zipPar(sibling).unit),
      operator("zipPar, right side")(z => sibling.zipPar(z).unit),
      operator("foreachPar, bounded")(z => ZIO.foreachParDiscard(List(1, 2, 3))(_ => z).withParallelism(2)),
      operator("foreachPar, unbounded")(z => ZIO.foreachParDiscard(List(1, 2, 3))(_ => z).withParallelismUnbounded),
      operator("ZStream mapZIOPar")(z => ZStream.succeed(1).mapZIOPar(2)(_ => z).runDrain),
      operator("ZStream buffer and merge")(z => ZStream.fromZIO(z).buffer(1).merge(ZStream.empty).runDrain),
      operator("ZStream toPull")(z => ZIO.scoped[Any](ZStream.fromZIO(z).buffer(1).toPull.flatMap(_.unsome)).unit),
      operator("layers built in parallel") { z =>
        ZIO.scoped[Any]((ZLayer.fromZIO(z) ++ ZLayer.fromZIO(sibling)).build).unit
      }
    )
  }

  // targeting key asked with, value of "flag", inTransaction
  private type Seen = (String, String, Boolean)

  private def read(ff: FeatureFlags): ZIO[Any, Any, Seen] =
    ff.string("targeted", "default").zip(ff.string("flag", "default")).zip(ff.inTransaction)

  // Applies `run` to `body` and returns the distinct values of every run of it.
  private def through[A](run: Step => Step)(body: ZIO[Any, Any, A]): ZIO[Any, Any, List[A]] =
    for {
      runs <- Ref.make(List.empty[A])
      _    <- run(body.flatMap(a => runs.update(a :: _)))
      all  <- runs.get
    } yield all.distinct

  /** Runs `shape` once per operator, each on a fresh fiber and with its own client, and returns the number of operators
    * run with the observations that differ from `expected`.
    */
  private def matrix[A](
    client: String => ZIO[Any, Any, FeatureFlags],
    expected: A
  )(shape: (FeatureFlags, Step => Step) => ZIO[Any, Any, A]): ZIO[Any, Any, (Int, List[(String, A)])] =
    client("names").flatMap { first =>
      ZIO
        .foreach(operators(first).map(_._1).zipWithIndex) { case (name, index) =>
          client(s"operator-$index")
            .flatMap(ff => shape(ff, operators(ff)(index)._2))
            .fork
            .flatMap(_.join)
            .map(name -> _)
        }
        .map(results => (results.size, results.filterNot(_._2 == expected)))
    }

  private def matrixSuite(
    label: String,
    clients: ZIO[Scope, Throwable, String => ZIO[Any, Any, FeatureFlags]]
  ) = {
    def check[A](expected: A)(shape: (FeatureFlags, Step => Step) => ZIO[Any, Any, A]) =
      ZIO.scoped {
        clients.flatMap(matrix(_, expected)(shape)).map { case (ran, wrong) =>
          assertTrue(ran == 22, wrong.isEmpty)
        }
      }

    def after(ff: FeatureFlags) = ff.string("targeted", "default").zip(ff.inTransaction)

    suite(s"operators carry the block to their fibers, $label client")(
      test("inside withContext") {
        check((List(("alice", "alice", false)), ("nobody", false))) { (ff, run) =>
          ff.withContext(alice)(through(run)(read(ff))).zip(after(ff))
        }
      },
      test("around withContext") {
        check((List(("alice", "alice", false)), ("nobody", false))) { (ff, run) =>
          through(run)(ff.withContext(alice)(read(ff))).zip(after(ff))
        }
      },
      test("between two nested withContext blocks") {
        check((List(("bob", "bob", false)), ("alice", false), ("nobody", false))) { (ff, run) =>
          ff.withContext(alice) {
            through(run)(ff.withContext(bob)(read(ff))).zip(after(ff))
          }.zip(after(ff))
        }
      },
      test("inside a transaction") {
        check((List(("bob", "own override", true)), Set("flag", "targeted"), ("nobody", false))) { (ff, run) =>
          ff.transactionEither(overrides = Map("flag" -> "own override"), context = bob) {
            through(run)(read(ff))
          }.flatMap(tx => after(ff).map(outside => (tx.result, tx.allFlagKeys, outside)))
        }
      },
      test("around a transaction") {
        check((List((("bob", "own override", true), Set("flag", "targeted"))), ("nobody", false))) { (ff, run) =>
          through(run) {
            ff.transactionEither(overrides = Map("flag" -> "own override"), context = bob)(read(ff))
              .map(tx => (tx.result, tx.allFlagKeys))
          }.zip(after(ff))
        }
      }
    )
  }

  def spec = suite("FiberJoinIsolationSpec")(
    test("a fiber in its own transaction and context keeps both after joining a fiber of another transaction") {
      ZIO.scoped {
        for {
          ff <- instance
          tx <- withForeignFiber(ff) { foreign =>
            ff.transactionEither(overrides = Map("flag" -> "own override")) {
              ff.withContext(bob) {
                foreign.join *> ff.string("flag", "default").zip(ff.string("targeted", "default"))
              }
            }
          }
          (overridden, targeted) = tx.result
        } yield assertTrue(
          overridden == "own override",
          targeted == "bob",
          tx.allFlagKeys == Set("flag", "targeted")
        )
      }
    },
    test("a fiber outside any transaction stays outside after joining a fiber of a transaction") {
      ZIO.scoped {
        for {
          ff  <- instance
          out <- withForeignFiber(ff)(_.join *> ff.inTransaction.zip(ff.string("flag", "default")))
          (inTransaction, value) = out
        } yield assertTrue(!inTransaction, value == "nobody")
      }
    },
    // A registry builds its clients on fibers of its own, so the reading fiber has no value of the scoped context
    // before or after the block, and a join has nothing of its own to keep.
    test("a scoped context ends with its block when the block's fibers are joined after it") {
      ZIO.scoped {
        for {
          registry <- registryInstances
          ff       <- registry.getClient("join")
          child    <- ff.withContext(alice) {
            ff.withContext(bob)(ff.string("flag", "default")).fork.tap(_.await)
          }
          before <- ff.string("flag", "default")
          _      <- child.join
          after  <- ff.string("flag", "default")
        } yield assertTrue(before == "nobody", after == "nobody")
      }
    },
    test("inheritAll on a running fiber leaves the caller outside that fiber's transaction and context") {
      ZIO.scoped {
        for {
          ff     <- instance
          inside <- Promise.make[Nothing, Unit]
          done   <- Promise.make[Nothing, Unit]
          child  <- ff
            .transactionEither(overrides = Map("flag" -> "child override")) {
              ff.withContext(alice)(inside.succeed(()) *> done.await)
            }
            .fork
          _             <- inside.await
          _             <- child.inheritAll
          inTransaction <- ff.inTransaction
          value         <- ff.string("flag", "default")
          _             <- done.succeed(())
          _             <- child.await
        } yield assertTrue(!inTransaction, value == "nobody")
      }
    },
    test("joining a fork that outlived its transaction keeps the joiner's own transaction") {
      ZIO.scoped {
        for {
          ff      <- instance
          release <- Promise.make[Nothing, Unit]
          // Another request's fiber opens the first transaction and leaves a fork behind.
          request <- ff
            .transactionEither(overrides = Map("flag" -> "first override")) {
              (release.await *> ff.string("flag", "default")).forkDaemon
            }
            .fork
          first <- request.await.flatMap(exit => exit)
          tx    <- ff.transactionEither(overrides = Map("flag" -> "second override")) {
            release.succeed(()) *> first.result.join.zip(ff.string("flag", "default"))
          }
          (forked, joiner) = tx.result
        } yield assertTrue(forked == "nobody", joiner == "second override", tx.allFlagKeys == Set("flag"))
      }
    },
    matrixSuite("a direct", instance.map(ff => (_: String) => Exit.succeed(ff))),
    matrixSuite("a registry", registryInstances.map(registry => (domain: String) => registry.getClient(domain)))
  ) @@ TestAspect.withLiveClock @@ TestAspect.timeout(60.seconds)
}
