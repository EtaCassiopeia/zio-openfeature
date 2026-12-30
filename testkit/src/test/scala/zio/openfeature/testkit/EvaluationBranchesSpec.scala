package zio.openfeature.testkit

import dev.openfeature.sdk.OpenFeatureAPI
import dev.openfeature.sdk.exceptions.ProviderNotReadyError
import zio._
import zio.openfeature._
import zio.openfeature.internal.FeatureFlagsFactories
import zio.openfeature.internal.EvaluationProbe.Point
import zio.openfeature.testkit.EvaluationRecording.{Answer, Run, Stage}
import zio.test._

/** Drives the branches of the evaluation path that `formal/evaluation`'s models have: the transaction's cache under
  * concurrent reads, blocks across fibers, the hooks and contexts a read is given while other code changes them, hooks
  * that die, the timed call and what the provider can answer. Each test asserts what its reads were given; with
  * `ZOF_TRACE=1` it also records its run, which `formal/evaluation/validate.py` checks against the models.
  *
  * The order between fibers comes from the evaluation probe's points, promises and the provider's gates.
  */
object EvaluationBranchesSpec extends ZIOSpecDefault {

  private val Key = "evaluated"

  /** Long enough for a call to reach the point its test holds it at before the timer fires. */
  private val Brief   = 2.seconds
  private val Patient = 30.seconds

  sealed private trait Kind
  private case object Str  extends Kind
  private case object Bool extends Kind

  /** Flag types whose values cannot be read: the decode throws, or dies as a linkage error does. */
  final private case class Unread(value: String)
  final private case class Broken(value: String)

  private val unread: FlagType[Unread] =
    FlagType.mapped[Unread, String]("Unread", Unread("dflt"))(
      _ => throw new IllegalStateException("no decoding"),
      _.value
    )

  private val broken: FlagType[Broken] =
    FlagType.mapped[Broken, String]("Broken", Broken("dflt"))(
      _ => throw new ExceptionInInitializerError("companion failed"),
      _.value
    )

  final private class Env(
    val rec: Run,
    val ff: FeatureFlagsLive,
    val provider: FaultyProvider[TestFeatureProvider],
    val h1: Run#Hook,
    val h2: Run#Hook
  ) {

    /** One read, as a string: what the caller was given. */
    def read(
      kind: Kind = Str,
      timeout: Option[Duration] = None,
      total: Boolean = false,
      unint: Boolean = false
    ): UIO[String] = {
      val options = timeout.fold(EvaluationOptions.empty)(EvaluationOptions.empty.withTimeout(_))
      val timed   = timeout.isDefined
      def of[A](r: FlagResolution[A]): Answer =
        Answer(r.value, r.errorCode, Some(r.reason == ResolutionReason.Cached))
      def shown[A](read: IO[FeatureFlagError, FlagResolution[A]]): UIO[String] = read.exit.map(summary(_))
      kind match {
        case Str if total =>
          shown(rec.evaluation("S", timed, unint)(ff.resolveOrDefault[String](Key, "dflt", _, options))(of(_)))
        case Str  => shown(rec.evaluation("S", timed, unint)(ff.stringDetails(Key, "dflt", _, options))(of(_)))
        case Bool => shown(rec.evaluation("B", timed, unint)(ff.booleanDetails(Key, false, _, options))(of(_)))
      }
    }

    /** A read through a flag type of the test's own. */
    def readAs[A](default: A, flagType: FlagType[A]): UIO[String] = {
      implicit val ft: FlagType[A] = flagType
      rec
        .evaluation("S", timed = false)(ff.valueDetails[A](Key, default, _, EvaluationOptions.empty))(r =>
          Answer(r.value, r.errorCode)
        )
        .exit
        .map(summary(_))
    }

    def setFlag(value: String): UIO[Unit] = rec.change("flag")(provider.delegate.setFlag(Key, value))

    def setGlobal(name: String): UIO[Unit] =
      rec.change("global", "value" -> name)(ff.setGlobalContext(context("g", name)))

    def setClient(name: String): UIO[Unit] =
      rec.change("client", "value" -> name)(ff.setClientContext(context("c", name)))

    def addApiHook: UIO[Unit]    = rec.change("hook1", "on" -> "true")(ff.addZioApiHook(h1))
    def clearApiHooks: UIO[Unit] = rec.change("hook1", "on" -> "false")(ff.clearZioApiHooks)
    def addHook: UIO[Unit]       = rec.change("hook2", "on" -> "true")(ff.addHook(h2))
    def clearHooks: UIO[Unit]    = rec.change("hook2", "on" -> "false")(ff.clearHooks)
    def teardown: UIO[Unit]      = rec.change("teardown")(ff.shutdown)

    def abandoned: UIO[Int] = rec.abandoned(ff.abandonedCallCount)

    /** The count once it has come down to zero. */
    def settled: UIO[Int] =
      ZIO.succeed(ff.abandonedCallCount).repeatUntil(_ == 0).timeout(10.seconds) *> abandoned

    def entered: UIO[Int] = provider.entered(Op.EvaluateString)

    def release: UIO[Unit] = rec.release(provider.release)

    private def context(attribute: String, name: String): EvaluationContext =
      EvaluationContext.empty.withAttribute(attribute, AttributeValue.StringValue(name))
  }

  private def summary[A](exit: Exit[FeatureFlagError, FlagResolution[A]]): String =
    exit match {
      case Exit.Success(r) =>
        val value = String.valueOf(r.value)
        r.errorCode match {
          case Some(code)                                  => s"$value ${wire(code)}"
          case None if r.reason == ResolutionReason.Cached => s"$value cached"
          case None                                        => value
        }
      case Exit.Failure(cause) =>
        cause.failureOption match {
          case Some(e) =>
            val why = e match {
              case FeatureFlagError.ProviderError(_: java.util.concurrent.TimeoutException)           => " timeout"
              case FeatureFlagError.ProviderError(_: java.util.concurrent.RejectedExecutionException) => " rejected"
              case _                                                                                  => ""
            }
            s"failed ${wire(FeatureFlagError.toErrorCode(e))}$why"
          case None if cause.dieOption.isDefined => "died"
          case None                              => "interrupted"
        }
    }

  private def wire(code: ErrorCode): String =
    zio.openfeature.internal.ErrorCodeConverter.toJava(code).name()

  /** One instance on an isolated API over a provider holding `v1`, with a recording hook at the API level (`api`), the
    * client level (`client`), both or neither. Calls are timed only when a read says so.
    */
  private def scenario(name: String, api: Boolean = false, client: Boolean = false, cap: Int = 100)(
    body: Env => ZIO[Scope, Throwable, TestResult]
  ) =
    test(name) {
      EvaluationRecording.recorded(name, Key) { rec =>
        ZIO.scoped {
          for {
            provider <- FaultyProvider.scoped(Map(Key -> "v1"), name = "branches")
            h1 = rec.hook("h1")
            h2 = rec.hook("h2")
            ff <- FeatureFlagsFactories.build(
              rec.provider(provider),
              domain = Some(s"branches-${java.util.UUID.randomUUID()}"),
              version = None,
              initialHooks = if (client) List(h2) else Nil,
              statusRef = None,
              addShutdownFinalizer = true,
              apiOverride = Some(OpenFeatureAPI.createIsolated()),
              evaluationTimeout = None,
              maxAbandonedCalls = cap,
              evaluationProbe = rec
            )
            _      <- ZIO.when(api)(ff.addZioApiHook(h1))
            _      <- rec.setup(cap, api, client)
            result <- body(new Env(rec, ff, provider, h1, h2))
            _      <- rec.end(ff.abandonedCallCount)
          } yield result
        }
      }
    }

  // ---- the transaction's cache ----

  private val cache = List(
    scenario("two overlapping reads of a transaction are served the first one's answer") { env =>
      import env._
      for {
        held <- rec.hold("A", Point.StatusGate)
        got  <- rec.transaction(ff) {
          for {
            a     <- rec.fork("A")(read())
            _     <- held.reached.await
            first <- read()
            _     <- setFlag("v2")
            _     <- held.resume
            other <- rec.join("A", a)
            again <- read()
            _     <- rec.observe(ff)
          } yield (first, other, again)
        }
      } yield assertTrue(got == Some(("v1", "v1 cached", "v1 cached")))
    },
    scenario("a read as another type leaves a transaction's value in place", client = true) { env =>
      import env._
      rec
        .transaction(ff) {
          for {
            first <- read()
            other <- read(Bool)
            _     <- setFlag("v2")
            again <- read()
            _     <- rec.observe(ff)
          } yield (first, other, again)
        }
        .map(got => assertTrue(got == Some(("v1", "failed TYPE_MISMATCH", "v1 cached"))))
    },
    scenario("an override answers a transaction's reads", client = true) { env =>
      import env._
      rec
        .transaction(ff, overrides = Map(Key -> "ov"))(read().zip(read()) <* rec.observe(ff))
        .map(got => assertTrue(got == Some(("ov cached", "ov cached"))))
    },
    scenario("a reused transaction serves and records, and a second one is refused", api = true) { env =>
      import env._
      rec
        .transaction(ff) {
          for {
            first  <- read()
            reused <- rec.transaction(ff, reuse = true)(read())
            second <- rec.transaction(ff)(ZIO.unit)
            _      <- rec.observe(ff)
          } yield (first, reused, second)
        }
        .map(got => assertTrue(got == Some(("v1", Some("v1 cached"), None))))
    },
    scenario("an after hook that dies leaves the next read to ask the provider", client = true) { env =>
      import env._
      rec
        .transaction(ff) {
          for {
            _      <- h2.dieAt(Stage.After)
            first  <- read()
            _      <- rec.observe(ff)
            second <- read()
            _      <- rec.observe(ff)
            calls  <- entered
          } yield (first, second, calls)
        }
        .map(got => assertTrue(got == Some(("died", "v1", 2))))
    }
  )

  // ---- blocks across fibers ----

  private val fibers = List(
    scenario("a fiber forked in a transaction has none once the block has closed") { env =>
      import env._
      for {
        closed <- Promise.make[Nothing, Unit]
        child  <- rec.transaction(ff) {
          rec.fork("C") {
            for {
              _     <- closed.await
              seen  <- rec.observe(ff)
              value <- read()
              own   <- rec.transaction(ff)(ZIO.unit)
            } yield (seen.map(_.size), value, own)
          }
        }
        running <- ZIO.fromOption(child).orDieWith(_ => new IllegalStateException("the transaction was refused"))
        _       <- closed.succeed(())
        got     <- running.join
        after   <- rec.observe(ff)
      } yield assertTrue(got == ((None, "v1", Some(()))), after.map(_.size) == None)
    },
    scenario("a fiber that joins another block's child keeps its own transaction", client = true) { env =>
      import env._
      for {
        child <- Promise.make[Nothing, Fiber.Runtime[Nothing, String]]
        done  <- Promise.make[Nothing, Unit]
        other <- rec.root("F") {
          rec.transaction(ff) {
            for {
              c     <- child.await
              _     <- done.await
              _     <- rec.join("C", c)
              value <- read()
              _     <- rec.observe(ff)
            } yield value
          }
        }
        inChild <- rec.transaction(ff, overrides = Map(Key -> "ov")) {
          rec.withContext(ff, "cP") {
            rec.fork("C")(read()).flatMap(c => child.succeed(c) *> c.await)
          }
        }
        _ <- done.succeed(())
        f <- other.join
      } yield assertTrue(inChild == Some(Exit.succeed("ov cached")), f == Some("v1"))
    },
    scenario("children joined after the blocks bring back no transaction and no context", client = true) { env =>
      import env._
      for {
        first <- Promise.make[Nothing, Unit]
        kids  <- rec.transaction(ff) {
          rec.withContext(ff, "cP") {
            for {
              c1 <- rec.fork("C1")(read() <* first.succeed(()))
              c2 <- rec.fork("C2")(first.await *> rec.withContext(ff, "cC")(read()))
              _  <- c1.await
              _  <- c2.await
            } yield (c1, c2)
          }
        }
        pair  <- ZIO.fromOption(kids).orDieWith(_ => new IllegalStateException("the transaction was refused"))
        one   <- rec.join("C1", pair._1)
        _     <- rec.observe(ff)
        two   <- rec.join("C2", pair._2)
        later <- read()
        _     <- rec.observe(ff)
        saw   <- h2.befores
      } yield assertTrue(
        one == "v1",
        two == "v1 cached",
        later == "v1",
        saw.map(_._3) == Vector("cP", "cC", "")
      )
    }
  )

  // ---- hooks and contexts ----

  private val registrations = List(
    scenario("a read runs the hooks that were registered when it took them", api = true) { env =>
      import env._
      // How many `before`s each hook has run.
      val ran = h1.befores.map(_.size).zip(h2.befores.map(_.size))
      for {
        atBefore <- rec.hold("A", Point.BeforeHooks)
        a        <- rec.root("A")(read())
        _        <- atBefore.reached.await
        _        <- addHook
        _        <- atBefore.resume
        _        <- a.join
        one      <- ran
        _        <- read()
        two      <- ran
        atMerged <- rec.hold("B", Point.ContextMerged)
        b        <- rec.root("B")(read())
        _        <- atMerged.reached.await
        _        <- clearApiHooks
        _        <- atMerged.resume
        _        <- b.join
        three    <- ran
        atSelect <- rec.hold("C", Point.ContextMerged)
        c        <- rec.root("C")(read())
        _        <- atSelect.reached.await
        _        <- h2.supports(Set(FlagValueType.Boolean))
        _        <- atSelect.resume
        _        <- c.join
        four     <- ran
        _        <- h2.supports(FlagValueType.allTypes)
        _        <- clearHooks
        _        <- read()
        five     <- ran
        _        <- addApiHook
        _        <- read()
        six      <- ran
      } yield assertTrue(
        one == ((1, 0)),
        two == ((2, 1)),
        three == ((2, 2)),
        four == ((2, 2)),
        five == ((2, 2)),
        six == ((3, 2))
      )
    },
    scenario("a read keeps the context levels it merged", client = true) { env =>
      import env._
      for {
        _    <- setGlobal("g1")
        _    <- setClient("c1")
        _    <- rec.withContext(ff, "cP")(rec.withContext(ff, "cC")(read()))
        held <- rec.hold("A", Point.ContextMerged)
        a    <- rec.root("A")(read())
        _    <- held.reached.await
        _    <- setGlobal("g2")
        _    <- held.resume
        _    <- a.join
        _    <- setClient("c2")
        _    <- read()
        saw  <- h2.befores
      } yield assertTrue(saw == Vector(("g1", "c1", "cC"), ("g1", "c1", ""), ("g2", "c2", "")))
    },
    scenario("a teardown refuses a read under way and leaves overrides served", client = true) { env =>
      import env._
      for {
        _        <- setGlobal("g1")
        _        <- setClient("c1")
        held     <- rec.hold("A", Point.StatusGate)
        a        <- rec.root("A")(read())
        _        <- held.reached.await
        _        <- teardown
        _        <- held.resume
        inFlight <- a.join
        later    <- read()
        before   <- h2.befores
        _        <- addHook
        total    <- read(total = true)
        tx       <- rec.transaction(ff, overrides = Map(Key -> "ov"))(read())
      } yield assertTrue(
        inFlight == "failed PROVIDER_NOT_READY",
        later == "failed PROVIDER_NOT_READY",
        before.size == 1,
        total == "dflt PROVIDER_NOT_READY",
        tx == Some("ov cached")
      )
    },
    scenario("a hook that dies in any stage", api = true, client = true) { env =>
      import env._
      for {
        _      <- h1.dieAt(Stage.Before)
        before <- read()
        _      <- h2.dieAt(Stage.After)
        after  <- read(total = true)
        _      <- h2.dieAt(Stage.Error)
        error  <- read(Bool)
        _      <- h2.dieAt(Stage.Finally)
        last   <- read()
        _      <- provider.script(Op.EvaluateString, Fault.Throw(new AssertionError("scripted failure")))
        _      <- h2.dieAt(Stage.Error)
        thrown <- read()
      } yield assertTrue(
        before == "died",
        after == "dflt GENERAL",
        error == "failed TYPE_MISMATCH",
        last == "v1",
        thrown == "failed GENERAL"
      )
    }
  )

  // ---- the timed call ----

  private val timed = List(
    scenario("a call that times out before it reaches the provider stays counted", client = true) { env =>
      import env._
      for {
        forked   <- rec.hold("A", Point.CallForked)
        returned <- rec.hold("A", Point.CallReturned)
        _        <- rec.timerDue("A")
        a        <- rec.root("A")(read(timeout = Some(Brief)))
        _        <- forked.reached.await
        _        <- returned.reached.await
        counted  <- abandoned
        _        <- forked.resume
        cleared  <- settled
        _        <- returned.resume
        got      <- a.join
        calls    <- entered
      } yield assertTrue(got == "failed GENERAL timeout", counted == 1, cleared == 0, calls == 1)
    },
    scenario("a call that reaches the provider after its caller has its timeout", client = true) { env =>
      import env._
      for {
        forked  <- rec.hold("A", Point.CallForked)
        _       <- rec.timerDue("A")
        a       <- rec.root("A")(read(timeout = Some(Brief)))
        _       <- forked.reached.await
        got     <- a.join
        counted <- abandoned
        _       <- forked.resume
        cleared <- settled
        calls   <- entered
      } yield assertTrue(got == "failed GENERAL timeout", counted == 1, cleared == 0, calls == 1)
    },
    scenario("a call hung in the provider times out and is counted until it returns", client = true) { env =>
      import env._
      for {
        _       <- provider.script(Op.EvaluateString, Fault.HangUntilReleased)
        _       <- rec.timerDue("A")
        a       <- rec.root("A")(read(timeout = Some(Brief)))
        _       <- provider.awaitEntered(Op.EvaluateString, 1)
        got     <- a.join
        counted <- abandoned
        _       <- release
        cleared <- settled
      } yield assertTrue(got == "failed GENERAL timeout", counted == 1, cleared == 0)
    },
    scenario("an uninterruptible timed read is served the answer", client = true) { env =>
      import env._
      for {
        got     <- read(timeout = Some(Patient), unint = true)
        counted <- abandoned
        calls   <- entered
      } yield assertTrue(got == "v1", counted == 0, calls == 1)
    },
    scenario("an uninterruptible timed read times out too", client = true) { env =>
      import env._
      for {
        forked  <- rec.hold("A", Point.CallForked)
        _       <- rec.timerDue("A")
        a       <- rec.root("A")(read(timeout = Some(Brief), unint = true))
        _       <- forked.reached.await
        got     <- a.join
        counted <- abandoned
        _       <- forked.resume
        cleared <- settled
        calls   <- entered
      } yield assertTrue(got == "failed GENERAL timeout", counted == 1, cleared == 0, calls == 1)
    },
    scenario("a caller interrupted while its call is hung leaves it counted", client = true) { env =>
      import env._
      for {
        _    <- provider.script(Op.EvaluateString, Fault.HangUntilReleased, Fault.Succeed)
        seen <- rec.transaction(ff) {
          for {
            c       <- rec.fork("C")(read(timeout = Some(Patient)))
            _       <- provider.awaitEntered(Op.EvaluateString, 1)
            _       <- rec.interrupting("C")(c.interrupt)
            exit    <- c.await
            counted <- abandoned
            _       <- rec.observe(ff)
          } yield (exit.isInterrupted, counted)
        }
        _       <- release
        cleared <- settled
      } yield assertTrue(seen == Some((true, 1)), cleared == 0)
    },
    scenario("the cap refuses a timed read while a call is abandoned", client = true, cap = 1) { env =>
      import env._
      for {
        _       <- provider.script(Op.EvaluateString, Fault.HangUntilReleased, Fault.Succeed)
        _       <- rec.timerDue("P")
        first   <- read(timeout = Some(Brief))
        _       <- provider.awaitEntered(Op.EvaluateString, 1)
        counted <- abandoned
        second  <- read(timeout = Some(Patient))
        _       <- release
        cleared <- settled
        third   <- read(timeout = Some(Patient))
        calls   <- entered
      } yield assertTrue(
        first == "failed GENERAL timeout",
        counted == 1,
        second == "failed GENERAL rejected",
        cleared == 0,
        third == "v1",
        calls == 2
      )
    }
  )

  // ---- what the provider answers ----

  private val answers = List(
    scenario("a throw, a value of the wrong box and then answers", client = true) { env =>
      import env._
      for {
        _ <- provider.script(
          Op.EvaluateString,
          Fault.Throw(new AssertionError("scripted failure")),
          Fault.Answer(AnswerShape.WrongBox),
          Fault.Succeed
        )
        one   <- read()
        two   <- read(timeout = Some(Patient))
        three <- read(timeout = Some(Patient))
        four  <- read(total = true)
        calls <- entered
      } yield assertTrue(
        one == "failed GENERAL",
        two == "failed TYPE_MISMATCH",
        three == "v1",
        four == "v1",
        calls == 4
      )
    },
    scenario("a value its flag type cannot read", client = true) { env =>
      import env._
      for {
        mismatch <- readAs(Unread("dflt"), unread)
        defect   <- readAs(Broken("dflt"), broken)
      } yield assertTrue(mismatch == "failed TYPE_MISMATCH", defect == "died")
    },
    scenario("a provider that is not ready fails each read and records none", client = true) { env =>
      import env._
      val notReady = Fault.Throw(new ProviderNotReadyError("scripted not ready"))
      for {
        _     <- provider.script(Op.EvaluateString, notReady, notReady, notReady, Fault.Succeed)
        one   <- read()
        two   <- read(total = true, timeout = Some(Patient))
        tx    <- rec.transaction(ff)(read().zip(read()) <* rec.observe(ff))
        calls <- entered
      } yield assertTrue(
        one == "failed PROVIDER_NOT_READY",
        two == "dflt PROVIDER_NOT_READY",
        tx == Some(("failed PROVIDER_NOT_READY", "v1")),
        calls == 4
      )
    },
    scenario("an untimed read waits for a hung provider", client = true) { env =>
      import env._
      for {
        _      <- provider.script(Op.EvaluateString, Fault.HangUntilReleased, Fault.Succeed)
        a      <- rec.root("A")(read())
        _      <- provider.awaitEntered(Op.EvaluateString, 1)
        _      <- release
        first  <- a.join
        second <- read()
        calls  <- entered
      } yield assertTrue(first == "v1", second == "v1", calls == 2)
    }
  )

  def spec = suite("EvaluationBranchesSpec")(
    suite("the transaction's cache")(cache: _*),
    suite("blocks across fibers")(fibers: _*),
    suite("hooks and contexts")(registrations: _*),
    suite("the timed call")(timed: _*),
    suite("what the provider answers")(answers: _*)
  ) @@ TestAspect.withLiveClock @@ TestAspect.sequential @@ TestAspect.timeout(2.minutes)
}
