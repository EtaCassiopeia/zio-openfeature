package zio.openfeature.testkit

import zio._
import zio.test._
import zio.test.TestAspect._
import zio.openfeature._
import zio.openfeature.internal.FeatureFlagsFactories
import zio.openfeature.internal.LifecycleProbe.Point
import zio.openfeature.testkit.Choreography._
import dev.openfeature.sdk.{FeatureProvider, OpenFeatureAPI}

/** The choreography probe and its runner: which reaches of a point park, in what order they are let go, and what a
  * script that cannot go on reports. The last test is a two-hold schedule on a real instance.
  */
object ChoreographySpec extends ZIOSpecDefault {

  private val Bound  = 5.seconds
  private val Short  = 300.millis
  private val Settle = 50.millis

  private val SdkThread = "openfeature-provider-thread-"

  private def armed(holds: Hold*): UIO[ChoreographyProbe] = ChoreographyProbe.make(holds.toList, armed = true)

  /** Whether `fiber` is still running after a moment: a parked reach does not end by itself. */
  private def stillRunning(fiber: Fiber[Nothing, Unit]): UIO[Boolean] =
    fiber.join.timeout(Short).map(_.isEmpty)

  private def within[A](what: String)(effect: UIO[A]): UIO[A] =
    effect.timeout(Bound).someOrElseZIO(ZIO.dieMessage(what))

  private def eventually(condition: => Boolean): UIO[Unit] =
    ZIO.succeed(condition).repeat(Schedule.spaced(2.millis) && Schedule.recurUntil[Boolean](met => met)).unit

  private def provider(name: String): URIO[Scope, FaultyProvider[FeatureProvider]] =
    FaultyProvider.scoped(Map("flag" -> true), name)

  private val probeSuite = suite("the probe")(
    test("a reach of a held point parks until it is released, and a point with no hold passes") {
      for {
        probe  <- armed(Hold("SwapBind"))
        _      <- within("an unheld point parked")(probe.at(Point.SdkBind))
        fiber  <- probe.at(Point.SwapBind).fork
        _      <- within("never parked")(probe.awaitParked("SwapBind", None))
        parked <- stillRunning(fiber)
        freed  <- probe.release("SwapBind", None)
        _      <- within("the release did not free it")(fiber.join)
      } yield assertTrue(
        parked,
        freed,
        probe.reached == Vector(Reach("SdkBind", None, None), Reach("SwapBind", None, None)),
        probe.parked.isEmpty
      )
    },
    test("a hold on visit 2 lets the first reach pass and parks the second") {
      for {
        probe  <- armed(Hold("SwapBind", visit = Some(2)))
        _      <- within("the first reach parked")(probe.at(Point.SwapBind))
        second <- probe.at(Point.SwapBind).fork
        _      <- within("the second reach never parked")(probe.awaitParked("SwapBind", None))
        third  <- probe.at(Point.SwapBind).timeout(Bound)
        _      <- probe.releaseAll *> second.join
      } yield assertTrue(third.isDefined)
    },
    test("a hold that names a provider parks that provider's reach only") {
      for {
        probe <- armed(Hold("DeliverEvent", provider = Some("p0")))
        other <- probe.at(Point.DeliverEvent("PROVIDER_READY", "p1")).timeout(Bound)
        fiber <- probe.at(Point.DeliverEvent("PROVIDER_READY", "p0")).fork
        _     <- within("p0's reach never parked")(probe.awaitParked("DeliverEvent", Some("p0")))
        wrong <- probe.release("DeliverEvent", Some("p1"))
        right <- probe.release("DeliverEvent", Some("p0"))
        _     <- fiber.join
      } yield assertTrue(other.isDefined, !wrong, right)
    },
    test("a hold that names a provider never parks a point that carries none") {
      for {
        probe  <- armed(Hold("InitEntering", provider = Some("p1")))
        passed <- probe.at(Point.InitEntering).timeout(Bound)
      } yield assertTrue(passed.isDefined, probe.parked.isEmpty)
    },
    test("a hold that names a caller parks a shutdown on that thread only") {
      ZIO.scoped {
        for {
          p1      <- provider("p1")
          probe   <- armed(Hold("ProviderShutDown", provider = Some("p1"), caller = Some(SdkThread)))
          library <- probe.at(Point.ProviderShutDown(1L, p1, "zio-default-blocking-4")).timeout(Bound)
          fiber   <- probe.at(Point.ProviderShutDown(2L, p1, SdkThread + "7")).fork
          _       <- within("never parked")(probe.awaitParked("ProviderShutDown", Some("p1")))
          now = probe.parked
          _ <- probe.releaseAll *> fiber.join
        } yield assertTrue(
          library.isDefined,
          now == Vector(Reach("ProviderShutDown", Some("p1"), Some(SdkThread + "7")))
        )
      }
    },
    test("a release lets the earliest parked reach go and leaves the later one parked") {
      for {
        probe  <- armed(Hold("DeliverEvent"))
        first  <- probe.at(Point.DeliverEvent("PROVIDER_ERROR", "p0")).fork
        _      <- within("never parked")(probe.awaitParked("DeliverEvent", None))
        second <- probe.at(Point.DeliverEvent("PROVIDER_STALE", "p0")).fork
        _      <- within("the second never parked")(eventually(probe.parked.size == 2))
        _      <- probe.release("DeliverEvent", None)
        _      <- within("the first reach was not the one released")(first.join)
        held   <- stillRunning(second)
        _      <- probe.releaseAll *> second.join
      } yield assertTrue(held)
    },
    test("a reach before the probe is armed is warm-up: it does not park and is no visit") {
      for {
        probe  <- ChoreographyProbe.make(List(Hold("SwapBind", visit = Some(1))), armed = false)
        early  <- probe.at(Point.SwapBind).timeout(Bound)
        _      <- probe.arm
        fiber  <- probe.at(Point.SwapBind).fork
        parked <- probe.awaitParked("SwapBind", None).timeout(Bound)
        _      <- probe.releaseAll *> fiber.join
      } yield assertTrue(
        early.isDefined,
        parked.isDefined,
        probe.warmup == Vector(Reach("SwapBind", None, None)),
        probe.reached == Vector(Reach("SwapBind", None, None))
      )
    },
    test("releaseAll frees every parked reach, and no later reach parks") {
      for {
        probe <- armed(Hold("SwapBind"), Hold("SdkBind"))
        a     <- probe.at(Point.SwapBind).fork
        b     <- probe.at(Point.SdkBind).fork
        _     <- within("both never parked")(eventually(probe.parked.size == 2))
        _     <- probe.releaseAll
        _     <- within("releaseAll left a reach parked")(a.join *> b.join)
        later <- probe.at(Point.SwapBind).timeout(Bound)
      } yield assertTrue(later.isDefined, probe.parked.isEmpty)
    }
  )

  /** A stand-in for the system: each input forks the reach of one point, as the code under a real drive would. */
  private def synthetic(probe: ChoreographyProbe, seen: Ref[Vector[Input]])(input: Input): UIO[Unit] =
    seen.update(_ :+ input) *> (input match {
      case Input.SetProvider(_) => (probe.at(Point.SwapBind) *> probe.at(Point.SdkBind)).forkDaemon.unit
      case Input.Emit(p, e)     => probe.at(Point.DeliverEvent(e, p)).forkDaemon.unit
      case _                    => ZIO.unit
    })

  private val runnerSuite = suite("the runner")(
    test("runs its steps in order: a release waits for its point, an await leaves it parked") {
      for {
        probe <- armed(Hold("SwapBind"), Hold("SdkBind"), Hold("DeliverEvent"))
        seen  <- Ref.make(Vector.empty[Input])
        steps = List(
          Step.Drive(Input.SetProvider("p1")),
          Step.Await("SwapBind", None),
          Step.Drive(Input.Emit("p0", "PROVIDER_READY")),
          Step.Release("DeliverEvent", Some("p0")),
          Step.Settle,
          Step.Release("SwapBind", None),
          Step.Await("SdkBind", None)
        )
        result <- Choreography.run(steps, probe, Bound, Settle)(synthetic(probe, seen))
        inputs <- seen.get
        parked = probe.parked
        _ <- probe.releaseAll
      } yield assertTrue(
        result == Right(()),
        inputs == Vector(Input.SetProvider("p1"), Input.Emit("p0", "PROVIDER_READY")),
        parked == Vector(Reach("SdkBind", None, None)),
        probe.reached == Vector(
          Reach("SwapBind", None, None),
          Reach("DeliverEvent", Some("p0"), None),
          Reach("SdkBind", None, None)
        )
      )
    },
    test("a point that is never reached ends the run with the step, what is parked and what was reached") {
      for {
        probe <- armed(Hold("SwapBind"), Hold("GateDown"))
        seen  <- Ref.make(Vector.empty[Input])
        steps = List(
          Step.Drive(Input.SetProvider("p1")),
          Step.Await("SwapBind", None),
          Step.Release("GateDown", None),
          Step.Drive(Input.Shutdown)
        )
        result <- Choreography.run(steps, probe, Short, Settle)(synthetic(probe, seen))
        inputs <- seen.get
        _      <- probe.releaseAll
      } yield assertTrue(
        result == Left(
          Divergence(
            step = 2,
            waitingFor = "GateDown",
            parked = Vector(Reach("SwapBind", None, None)),
            reached = Vector(Reach("SwapBind", None, None))
          )
        ),
        // The step after the one that diverged never ran.
        inputs == Vector(Input.SetProvider("p1")),
        result.left.exists(_.render.contains("step 2 never reached GateDown"))
      )
    },
    test("an await for two parked reaches is not met by one") {
      for {
        probe <- armed(Hold("DeliverEvent"))
        seen  <- Ref.make(Vector.empty[Input])
        one = List(Step.Drive(Input.Emit("p0", "PROVIDER_READY")), Step.Await("DeliverEvent", Some("p0"), parked = 2))
        early  <- Choreography.run(one, probe, Short, Settle)(synthetic(probe, seen))
        second <- Choreography.run(one, probe, Bound, Settle)(synthetic(probe, seen))
        _      <- probe.releaseAll
      } yield assertTrue(early.left.exists(_.step == 1), second == Right(()))
    },
    test("an empty script ends at once") {
      for {
        probe  <- armed()
        result <- Choreography.run(Nil, probe, Short, Settle)(_ => ZIO.unit)
      } yield assertTrue(result == Right(()))
    }
  )

  private val file =
    """{
      |  "name": "no-swap-gate",
      |  "source": "model mutant 'no swap gate'",
      |  "invariant": "NotReadyDuringSwap",
      |  "expect": null,
      |  "holds": [
      |    {"point": "SwapBind"},
      |    {"point": "ProviderShutDown", "caller": "openfeature-provider-thread-"},
      |    {"point": "InitEntering", "visit": 2},
      |    {"point": "DeliverEvent", "provider": "p0"}
      |  ],
      |  "steps": [
      |    {"drive": "SetProvider", "provider": "p1"},
      |    {"await": "SwapBind"},
      |    {"drive": "Emit", "provider": "p0", "event": "READY"},
      |    {"await": "DeliverEvent", "provider": "p0", "parked": 2},
      |    {"release": "DeliverEvent", "provider": "p0"},
      |    {"settle": true},
      |    {"drive": "InitReturns", "provider": "p1"},
      |    {"drive": "Shutdown"}
      |  ]
      |}""".stripMargin

  private val readerSuite = suite("the reader")(
    test("reads a choreography file") {
      assertTrue(
        Choreography.parse(file) == Right(
          Script(
            name = "no-swap-gate",
            invariant = Some("NotReadyDuringSwap"),
            expect = None,
            holds = List(
              Hold("SwapBind"),
              Hold("ProviderShutDown", caller = Some("openfeature-provider-thread-")),
              Hold("InitEntering", visit = Some(2)),
              Hold("DeliverEvent", provider = Some("p0"))
            ),
            steps = List(
              Step.Drive(Input.SetProvider("p1")),
              Step.Await("SwapBind", None),
              Step.Drive(Input.Emit("p0", "READY")),
              Step.Await("DeliverEvent", Some("p0"), parked = 2),
              Step.Release("DeliverEvent", Some("p0")),
              Step.Settle,
              Step.Drive(Input.InitReturns("p1")),
              Step.Drive(Input.Shutdown)
            )
          )
        )
      )
    },
    test("reads what the run must end in") {
      val text = """{"name": "n", "source": "s", "invariant": null,
                   | "expect": {"status": "Error", "installed": "p1"}, "holds": [], "steps": []}""".stripMargin
      assertTrue(
        Choreography.parse(text) == Right(Script("n", None, Some(Expect("Error", "p1")), Nil, Nil))
      )
    },
    test("refuses a step it does not know, naming it") {
      val text = """{"name": "n", "source": "s", "invariant": null, "expect": null, "holds": [],
                   | "steps": [{"rewind": "SwapBind"}]}""".stripMargin
      assertTrue(Choreography.parse(text) == Left("step 0: not a drive, await, release or settle: rewind"))
    },
    test("refuses an input it does not know, naming it") {
      val text = """{"name": "n", "source": "s", "invariant": null, "expect": null, "holds": [],
                   | "steps": [{"settle": true}, {"drive": "Reboot"}]}""".stripMargin
      assertTrue(Choreography.parse(text) == Left("step 1: unknown input Reboot"))
    },
    test("refuses a key it does not know, which would otherwise widen a step") {
      val step = """{"name": "n", "source": "s", "invariant": null, "expect": null, "holds": [],
                   | "steps": [{"await": "DeliverEvent", "provder": "p1"}]}""".stripMargin
      val hold = """{"name": "n", "source": "s", "invariant": null, "expect": null,
                   | "holds": [{"point": "SwapBind", "vist": 2}], "steps": []}""".stripMargin
      assertTrue(
        Choreography.parse(step) == Left("step 0: unknown key provder"),
        Choreography.parse(hold) == Left("hold 0: unknown key vist"),
        Choreography.parse("""{"name": "n", "steps": [], "holds": [], "note": 1}""") == Left("unknown key note")
      )
    },
    test("refuses a step that is two things, and a settle that is not true") {
      def one(step: String) =
        Choreography.parse(
          s"""{"name": "n", "source": "s", "invariant": null, "expect": null, "holds": [], "steps": [$step]}"""
        )
      assertTrue(
        one("""{"await": "SwapBind", "release": "SwapBind"}""") == Left("step 0: more than one of await, release"),
        one("""{"settle": false}""") == Left("step 0: settle is not true")
      )
    },
    test("refuses a count below one") {
      val text = """{"name": "n", "source": "s", "invariant": null, "expect": null,
                   | "holds": [{"point": "SwapBind", "visit": 0}], "steps": []}""".stripMargin
      assertTrue(Choreography.parse(text) == Left("hold 0: visit is not a count from 1"))
    },
    test("refuses text that is not a choreography") {
      assertTrue(Choreography.parse("[]") == Left("not a JSON object"), Choreography.parse("{").isLeft)
    }
  )

  // A shutdown that reaches a provider while the SDK's call of its initialize() is still on its way in. Both points
  // are held, and the shutdown's is let go first: the provider must never be initialized after it was shut down.
  private val twoHolds =
    test("two holds: a provider shut down before its queued initialize() enters is never initialized") {
      ZIO.scoped {
        for {
          probe <- ChoreographyProbe.make(
            List(Hold("InitEntering", visit = Some(1)), Hold("ProviderShutDown", provider = Some("p1"))),
            armed = false
          )
          p0 <- provider("p0")
          p1 <- provider("p1")
          ff <- FeatureFlagsFactories
            .build(
              p0,
              domain = Some(s"choreography-${java.util.UUID.randomUUID()}"),
              version = None,
              initialHooks = Nil,
              statusRef = None,
              addShutdownFinalizer = true,
              apiOverride = Some(OpenFeatureAPI.createIsolated()),
              initTimeout = 1.second,
              probe = probe
            )
            .orDie
          // After the build, so it runs before the instance closes: a teardown must not wait on a parked point.
          _     <- ZIO.addFinalizer(probe.releaseAll)
          _     <- probe.arm
          scope <- ZIO.scope
          drive = (input: Input) =>
            input match {
              case Input.SetProvider(_) => ff.setProvider(p1).either.forkIn(scope).unit
              case Input.Shutdown       => ff.shutdown.forkIn(scope).unit
              case other                => ZIO.dieMessage(s"not driven here: $other")
            }
          steps = List(
            Step.Drive(Input.SetProvider("p1")),
            Step.Await("InitEntering", None),
            Step.Drive(Input.Shutdown),
            Step.Release("ProviderShutDown", Some("p1"))
          )
          result <- Choreography.run(steps, probe, 10.seconds, Settle)(drive)
          // The provider's shutdown() has returned before the call of its initialize() is let in.
          _ <- within("the provider's shutdown() never returned")(
            p1.calls(Op.Shutdown)
              .map(_.nonEmpty)
              .repeat(Schedule.spaced(2.millis) && Schedule.recurUntil[Boolean](met => met))
          )
          enteredBefore <- p1.entered(Op.Initialize)
          released      <- probe.release("InitEntering", None)
          _ <- within("the held initialize() never ended")(eventually(probe.reached.exists(_.point == "InitOutcome")))
          entered   <- p1.entered(Op.Initialize)
          shutdowns <- p1.calls(Op.Shutdown)
        } yield assertTrue(
          result == Right(()),
          released,
          enteredBefore == 0,
          entered == 0,
          shutdowns.size == 1
        )
      }
    }

  def spec = suite("ChoreographySpec")(probeSuite, runnerSuite, readerSuite, twoHolds) @@
    withLiveClock @@ timeout(90.seconds) @@ sequential
}
