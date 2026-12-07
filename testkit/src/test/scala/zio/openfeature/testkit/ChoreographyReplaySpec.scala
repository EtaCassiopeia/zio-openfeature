package zio.openfeature.testkit

import zio._
import zio.test._
import zio.test.TestAspect._
import zio.openfeature._
import zio.openfeature.internal.FeatureFlagsFactories
import zio.openfeature.testkit.Choreography._
import dev.openfeature.sdk.{
  ErrorCode => OFErrorCode,
  FeatureProvider,
  OpenFeatureAPI,
  ProviderEvent => OFProviderEvent,
  ProviderEventDetails
}

import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Paths}
import scala.jdk.CollectionConverters._

/** Runs the committed choreographies (`src/test/resources/choreographies`), which `formal/lifecycle/choreography.py`
  * wrote from behaviours of the TLA+ lifecycle model, against a real instance.
  *
  * A choreography with an `invariant` is the schedule that breaks that invariant in a model with a bug planted: the
  * code must keep the invariant when the schedule is forced on it. `formal/lifecycle/codemutants.py` plants the same
  * bug in the code and requires this spec to turn red with the invariant named. A choreography with an `expect` is a
  * behaviour of the model as it is: the instance must end in the model's status and installed provider.
  *
  * The instance is built on `p0`, synchronously, and owns its API. `p1` to `p3` hang in `initialize()` until the
  * script's `InitReturns`.
  */
object ChoreographyReplaySpec extends ZIOSpecDefault {

  private val InitTimeout = 1.second
  private val HoldWait    = 3.seconds
  private val Bound       = 10.seconds
  private val Settle      = 300.millis

  /** The swap's points before its outcome: a swap parked at one is in flight, and has not applied an outcome. */
  private val BeforeOutcome = Set("SwapBind", "SdkBind")

  /** What breaks `invariant` in what the run shows now, if anything. `Left` for an invariant this spec cannot check, or
    * one the script's last state says nothing about.
    */
  def violation(invariant: String, parked: Vector[Reach], status: ProviderStatus): Either[String, Option[String]] =
    invariant match {
      // NotReadyDuringSwap == (swap # None /\ swap.phase # "reconcile") => status = "NotReady"
      case "NotReadyDuringSwap" =>
        parked.find(r => BeforeOutcome(r.point)) match {
          case None       => Left("NotReadyDuringSwap says nothing here: the script does not end inside a swap")
          case Some(held) =>
            Right(
              Option.when(status != ProviderStatus.NotReady)(
                s"model invariant: NotReadyDuringSwap: the status is $status while a swap is held at ${held.point}"
              )
            )
        }
      case other => Left(s"no check for the invariant $other")
    }

  private def emit(provider: FaultyProvider[FeatureProvider], event: String): UIO[Unit] = {
    def details(code: Option[OFErrorCode]): ProviderEventDetails = code match {
      case Some(c) => ProviderEventDetails.builder().message("choreography").errorCode(c).build()
      case None    => ProviderEventDetails.builder().message("choreography").build()
    }
    val sent = event match {
      case "READY" => Right((OFProviderEvent.PROVIDER_READY, details(None)))
      case "STALE" => Right((OFProviderEvent.PROVIDER_STALE, details(None)))
      case "ERROR" => Right((OFProviderEvent.PROVIDER_ERROR, details(Some(OFErrorCode.GENERAL))))
      case "FATAL" => Right((OFProviderEvent.PROVIDER_ERROR, details(Some(OFErrorCode.PROVIDER_FATAL))))
      case other   => Left(other)
    }
    sent match {
      case Right((kind, payload)) => ZIO.succeed { provider.emit(kind, payload); () }
      case Left(other)            => ZIO.dieMessage(s"the script emits an event the model does not have: $other")
    }
  }

  /** Run `script` on a fresh instance. What it found wrong, empty when the run agrees with the script. */
  def replay(script: Script): UIO[Chunk[String]] = {
    def run(probe: ChoreographyProbe, trace: Option[TraceProbe]): URIO[Scope, Chunk[String]] =
      for {
        p0    <- FaultyProvider.scoped(Map("flag" -> true), "p0")
        later <- ZIO.foreach(List("p1", "p2", "p3")) { id =>
          FaultyProvider
            .scoped(Map("flag" -> true), id)
            .tap(_.script(Op.Initialize, Fault.HangUntilReleased))
            .map(id -> _)
        }
        providers = later.toMap + ("p0" -> p0)
        ff <- FeatureFlagsFactories
          .build(
            p0,
            domain = Some(s"choreography-${java.util.UUID.randomUUID()}"),
            version = None,
            initialHooks = Nil,
            statusRef = None,
            addShutdownFinalizer = true,
            apiOverride = Some(OpenFeatureAPI.createIsolated()),
            initTimeout = InitTimeout,
            probe = TraceProbe.alongside(probe, trace)
          )
          .orDie
        warmed <- probe.armAfterBuild(HoldWait)
        _      <- ZIO.foreachDiscard(trace)(_.begin(p0))
        scope  <- ZIO.scope
        driven <- Ref.make(List.empty[(Input, Fiber.Runtime[Nothing, Any])])
        forked = (input: Input, operation: UIO[Any]) =>
          operation.forkIn(scope).flatMap(f => driven.update((input, f) :: _))
        named = (name: String) =>
          ZIO
            .fromOption(providers.get(name))
            .orElse(ZIO.dieMessage(s"the script names a provider there is none of: $name"))
        drive = (input: Input) =>
          input match {
            case Input.SetProvider(name) => named(name).flatMap(p => forked(input, ff.setProvider(p).either))
            case Input.Emit(name, event) => named(name).flatMap(emit(_, event))
            // A release reaches only a call that has entered, and no probe point marks the SDK's entry: wait for it.
            case Input.InitReturns(name) =>
              named(name).flatMap(p => p.awaitEntered(Op.Initialize).timeout(Bound) *> p.release)
            case Input.Shutdown => forked(input, ff.shutdown)
          }
        result <- if (warmed) Choreography.run(script.steps, probe, Bound, Settle)(drive) else ZIO.succeed(Right(()))
        cold     = if (warmed) Chunk.empty else Chunk("the build's READY never reached the bridge")
        diverged = result.fold(d => Chunk(d.render), _ => Chunk.empty)
        // The invariant must hold from the script's last step on, while its holds are still in place: polled over the
        // time a delivered event takes to move the status.
        broken <- ZIO.foreach(script.invariant.filter(_ => result.isRight && warmed)) { invariant =>
          ff.providerStatus
            .map(violation(invariant, probe.parked, _))
            .repeat(Schedule.spaced(10.millis) *> Schedule.recurWhile[Either[String, Option[String]]](_ == Right(None)))
            .timeout(Settle)
            .map(_.fold(Chunk.empty[String])(_.fold(Chunk(_), found => Chunk.fromIterable(found))))
        }
        wrong <- ZIO.foreach(script.expect.filter(_ => result.isRight && warmed)) { expect =>
          for {
            _      <- ZIO.sleep(Settle)
            status <- ff.providerStatus
            meta   <- ff.providerMetadata
            found = Expect(status.toString, meta.name)
          } yield if (found == expect) Chunk.empty[String] else Chunk(s"the run ends in $found, the model in $expect")
        }
        // Every hold goes before the scope closes: a teardown must not wait on a point the script left parked. Then
        // each operation the script started must end, and not by a defect, which nothing else would report.
        _     <- probe.releaseAll
        ended <- driven.get.flatMap(ZIO.foreach(_) { case (input, fiber) =>
          fiber.await.timeout(Bound).map(input -> _)
        })
        failed = Chunk.fromIterable(ended).collect {
          case (input, None)                      => s"$input did not end within $Bound once every hold was let go"
          case (input, Some(Exit.Failure(cause))) => s"$input died: ${cause.prettyPrint}"
        }
      } yield cold ++ diverged ++ broken.getOrElse(Chunk.empty) ++ wrong.getOrElse(Chunk.empty) ++ failed

    for {
      trace <- TraceProbe.make
      scope <- Scope.make
      probe <- ChoreographyProbe.make(script.holds, armed = false)
      ran   <- run(probe, trace).provideEnvironment(ZEnvironment[Scope](scope)).exit
      // Also when the run failed part-way: the scope's finalizers wait on whatever is still parked.
      _      <- probe.releaseAll
      closed <- scope.close(Exit.unit).timeout(Bound)
      _      <- ZIO.foreachDiscard(trace)(
        _.write(s"choreography-${script.name}-${java.util.UUID.randomUUID().toString.take(8)}")
      )
      hung  = if (closed.isEmpty) Chunk(s"the instance did not close within $Bound") else Chunk.empty
      found = ran match {
        case Exit.Success(found) => found
        case Exit.Failure(cause) => Chunk(s"the replay failed: ${cause.prettyPrint}")
      }
    } yield (found ++ hung).map(f => s"${script.name}: $f")
  }

  /** The committed files, by name. */
  private val committed: Task[List[(String, String)]] =
    ZIO.attemptBlocking {
      val url = Option(getClass.getClassLoader.getResource("choreographies"))
        .getOrElse(throw new IllegalStateException("no choreographies directory in the test resources"))
      val files = Files.list(Paths.get(url.toURI))
      try
        files
          .iterator()
          .asScala
          .toList
          .filter(_.getFileName.toString.endsWith(".json"))
          .sortBy(_.getFileName.toString)
          .map(p => p.getFileName.toString -> new String(Files.readAllBytes(p), StandardCharsets.UTF_8))
      finally files.close()
    }

  private val swap   = Vector(Reach("SwapBind", None, None))
  private val noSwap = Vector(Reach("DeliverEvent", Some("p0"), None))

  def spec = suite("ChoreographyReplaySpec")(
    suite("the invariant check")(
      test("NotReadyDuringSwap is broken by any other status while a swap is held before its outcome") {
        assertTrue(
          violation("NotReadyDuringSwap", swap, ProviderStatus.Ready) == Right(
            Some("model invariant: NotReadyDuringSwap: the status is Ready while a swap is held at SwapBind")
          ),
          violation("NotReadyDuringSwap", Vector(Reach("SdkBind", None, None)), ProviderStatus.Error)
            .exists(_.nonEmpty),
          violation("NotReadyDuringSwap", swap, ProviderStatus.NotReady) == Right(None)
        )
      },
      test("a script that does not end inside a swap cannot pass NotReadyDuringSwap by saying nothing") {
        assertTrue(
          violation("NotReadyDuringSwap", noSwap, ProviderStatus.Ready).isLeft,
          violation("NotReadyDuringSwap", Vector(Reach("GateDown", None, None)), ProviderStatus.Ready).isLeft
        )
      },
      test("an invariant with no check is refused by name") {
        assertTrue(
          violation("OneLockHolder", swap, ProviderStatus.Ready) == Left("no check for the invariant OneLockHolder")
        )
      }
    ),
    test("every committed choreography reads, and the regressions for the swap gate are among them") {
      for {
        files <- committed
        read = files.map { case (file, text) => file -> Choreography.parse(text) }
      } yield assertTrue(
        read.collect { case (file, Left(error)) => s"$file: $error" } == Nil,
        read.collect {
          case (_, Right(script)) if script.invariant.contains("NotReadyDuringSwap") => script.name
        }.toSet ==
          Set("no-swap-gate", "no-swap-gate-before-bind"),
        // Each says what the run is held to.
        read.collect { case (file, Right(script)) if script.invariant.isEmpty && script.expect.isEmpty => file } == Nil
      )
    },
    test("a run that ends in another state than the model's is reported") {
      replay(Script("wrong-end", None, Some(Expect("Ready", "p9")), Nil, Nil)).map { found =>
        assertTrue(found == Chunk("wrong-end: the run ends in Expect(Ready,p0), the model in Expect(Ready,p9)"))
      }
    },
    test("an invariant with no check is reported, not passed") {
      replay(Script("unchecked", Some("OneLockHolder"), None, Nil, Nil)).map { found =>
        assertTrue(found == Chunk("unchecked: no check for the invariant OneLockHolder"))
      }
    },
    test("a script that cannot go on is reported with where it stopped") {
      val stuck =
        Script("stuck", None, Some(Expect("Ready", "p0")), List(Hold("SwapBind")), List(Step.Release("GateDown", None)))
      replay(stuck).map { found =>
        assertTrue(found == Chunk("stuck: step 0 never reached GateDown; parked: none; reached: none"))
      }
    } @@ TestAspect.timeout(40.seconds),
    test("the code keeps to every committed choreography") {
      for {
        files <- committed
        scripts = files.map { case (file, text) => file -> Choreography.parse(text) }
        found <- ZIO.foreach(scripts.collect { case (_, Right(script)) => script })(replay)
      } yield assertTrue(
        scripts.map(_._1) == List(
          "no-swap-gate-before-bind.json",
          "no-swap-gate.json",
          "swap-then-stale.json",
          "timeout-then-late-init.json"
        ),
        scripts.forall(_._2.isRight),
        found.flatten == Nil
      )
    }
  ) @@ withLiveClock @@ timeout(3.minutes) @@ sequential
}
