package zio.openfeature.testkit

import dev.openfeature.sdk.{Answer, ChainRun, Emission, EventMember, Kind, Member, Moment}
import zio.{Runtime as _, System as _, *}
import zio.openfeature.MultiProviderStrategy
import zio.test.*

import scala.util.Random

/** Runs the multi-provider chain through the interleavings its model is about, and writes the trace of each run to
  * `<scenario>.ndjson` (see [[TraceProbe.directory]]). `d<n>` in a name is the row of the defect ledger whose trigger
  * path the scenario takes; the others cover the rest of the model.
  *
  * A scenario only drives the chain. Whether what the chain did is a behaviour of the model, and which properties it
  * breaks, is for `Trace.tla` to say.
  */
object MultiProviderTraceSpec extends ZIOSpecDefault:

  private def scenario(name: String)(drive: ChainRun => RIO[Scope, Any]) =
    test(name) {
      for
        run <- ChainRun.make
        _   <- drive(run)
        _   <- run.quiet
        _   <- run.write(name)
      yield assertCompletes
    }

  /** A scenario of a chain of two members that send events. */
  private def ofTwo(name: String)(drive: (ChainRun, EventMember, EventMember) => RIO[Scope, Any]) =
    scenario(name) { run =>
      for
        a <- run.member(1)
        b <- run.member(2)
        _ <- run.begin(a, b)
        _ <- drive(run, a, b)
      yield ()
    }

  private val fails = Fault.Throw(new RuntimeException("scripted"))

  /** A member the chain cannot attach to: another chain, say, that has not been initialized yet and that something else
    * listens to already.
    */
  private def notAttachable(run: ChainRun, number: Int): URIO[Scope, EventMember] =
    run.member(number, nameless = true).tap(_.holdElsewhere)

  // --- a shutdown() while the chain initializes

  private val duringInitialize = suite("shutdown() during initialize")(
    // The members of a chain that has been shut down come up, and the chain with them.
    ofTwo("d1-members-start") { (run, a, b) =>
      for
        _   <- a.faulty.script(Op.Initialize, Fault.HangUntilReleased)
        own <- run.initializing()
        _   <- a.faulty.awaitEntered(Op.Initialize) *> b.isUp
        _   <- run.shutdown
        _   <- a.faulty.release *> own.ended
        _   <- run.observe
        _   <- a.sends(Kind.Error)
      yield ()
    },
    // Both members are up already, and are shut down. The chain comes up without them.
    ofTwo("d1-before-final") { (run, a, b) =>
      for
        initialized <- run.hold
        _           <- b.at(Moment.Initialized)(initialized.pause())
        own         <- run.initializing()
        _           <- initialized.reached *> a.isUp
        _           <- run.shutdown
        _           <- initialized.release *> own.ended
        _           <- a.sends(Kind.Error)
      yield ()
    },
    // One of them comes up although the initialization fails: the SDK's own shutdown() does nothing any more.
    ofTwo("d2-one-fails") { (run, a, b) =>
      for
        _     <- a.faulty.script(Op.Initialize, Fault.HangUntilReleased)
        _     <- b.faulty.script(Op.Initialize, fails)
        bHeld <- run.hold
        _     <- b.at(Moment.Initializing)(bHeld.pause())
        own   <- run.initializing()
        _     <- a.faulty.awaitEntered(Op.Initialize) *> bHeld.reached
        _     <- run.shutdown
        _     <- a.faulty.release *> bHeld.release *> own.ended
        _     <- run.observe
        _     <- run.shutdown
      yield ()
    },
    // Member 1 goes on with its initialize() once its shutdown() is called. Which of the two ends last is a race, so
    // it ends up or down; the chain comes up either way.
    scenario("d1-hangs-until-shutdown") { run =>
      for
        a   <- run.member(1)
        b   <- run.member(2)
        _   <- a.faulty.script(Op.Initialize, Fault.HangUntilShutdown)
        _   <- run.beginWith(steps = false)(a, b)
        own <- run.initializing()
        _   <- a.faulty.awaitEntered(Op.Initialize) *> b.isUp
        _   <- run.shutdown
        _   <- own.ended
        _   <- run.observe
      yield ()
    },
    // The owner's shutdown() meets the flag of the cycle before.
    ofTwo("d4-before-reset") { (run, _, _) =>
      for
        _      <- run.initialize *> run.shutdown
        called <- run.hold
        own    <- run.initializing(called.pause())
        _      <- called.reached
        _      <- run.shutdown
        _      <- called.release *> own.ended
      yield ()
    },
    // On a new chain it shuts the members down, and the failed initialization does so again.
    ofTwo("d4-first-use") { (run, _, b) =>
      for
        _      <- b.faulty.script(Op.Initialize, fails)
        called <- run.hold
        own    <- run.initializing(called.pause())
        _      <- called.reached
        _      <- run.shutdown
        _      <- called.release *> own.ended
      yield ()
    },
    // It finds member 1 attached and not yet recorded, and leaves it attached.
    ofTwo("d5-attaching") { (run, a, b) =>
      for
        _        <- b.faulty.script(Op.Initialize, fails)
        attached <- run.hold
        _        <- a.at(Moment.Attached)(attached.pause())
        own      <- run.initializing()
        _        <- attached.reached
        _        <- run.shutdown
        _        <- attached.release *> own.ended
      yield ()
    },
    ofTwo("d5-reemits") { (run, a, _) =>
      for
        attached <- run.hold
        _        <- a.at(Moment.Attached)(attached.pause())
        own      <- run.initializing()
        _        <- attached.reached
        _        <- run.shutdown
        _        <- attached.release *> own.ended
        _        <- a.sends(Kind.Error)
        _        <- run.delivered(1)
      yield ()
    },
    // It returns while the SDK's own call still shuts member 1 down.
    ofTwo("d6-second-call") { (run, a, b) =>
      for
        _   <- b.faulty.script(Op.Initialize, fails)
        _   <- a.faulty.script(Op.Shutdown, Fault.HangUntilReleased)
        own <- run.initializing()
        _   <- a.faulty.awaitEntered(Op.Shutdown)
        _   <- run.shutdown
        _   <- run.observe
        _   <- a.faulty.release *> own.ended
      yield ()
    },
    // A failing attach undoes what the call has attached, but the shutdown() was faster.
    scenario("undo-overtaken") { run =>
      for
        a         <- run.member(1)
        b         <- run.member(2)
        c         <- notAttachable(run, 3)
        _         <- run.begin(a, b, c)
        attaching <- run.hold
        _         <- c.at(Moment.Attaching)(attaching.pause())
        own       <- run.initializing()
        _         <- attaching.reached
        _         <- run.shutdown
        _         <- attaching.release *> own.ended
      yield ()
    }
  )

  /** With two threads or more in the SDK's pool no member waits for another one's `initialize()`. */
  private val withOneProcessor = suite("one processor")(
    // Member 2 is initialized for the first time after the chain has been shut down.
    ofTwo("d3-pool1") { (run, a, _) =>
      for
        _   <- a.faulty.script(Op.Initialize, Fault.HangUntilReleased)
        own <- run.initializing()
        _   <- a.faulty.awaitEntered(Op.Initialize)
        _   <- run.shutdown
        _   <- a.faulty.release *> own.ended
      yield ()
    }
  )

  // --- events

  private val events = suite("events")(
    ofTwo("cycle") { (run, a, b) =>
      for
        _ <- run.initialize
        _ <- a.sends(Kind.Error) *> run.delivered(1)
        _ <- b.sends(Kind.Stale) // does not change the worst status
        _ <- b.sends(Kind.Fatal) *> run.delivered(2)
        _ <- a.sends(Kind.Config) *> run.delivered(3)
        _ <- b.sends(Kind.Ready) *> run.delivered(4)
        _ <- a.sends(Kind.Stale) *> run.delivered(5)
        _ <- run.observe
        _ <- run.shutdown
        _ <- run.initialize
        _ <- b.sends(Kind.Stale) *> run.delivered(6)
        _ <- run.shutdown
      yield ()
    },
    // The owner gets the second status before the first.
    ofTwo("d7-swapped") { (run, a, _) =>
      for
        _     <- run.initialize
        first <- run.hold
        _     <- run.beforeDelivery(a, 1)(first.pause())
        _     <- a.sends(Kind.Error)
        _     <- a.sends(Kind.Ready)
        _     <- run.delivered(1)
        _     <- first.release *> run.delivered(2)
      yield ()
    },
    // The same with one status of each member: the owner ends with the milder one.
    ofTwo("d7-two-members") { (run, a, b) =>
      for
        _     <- run.initialize
        first <- run.hold
        _     <- run.beforeDelivery(a, 1)(first.pause())
        _     <- a.sends(Kind.Stale)
        _     <- b.sends(Kind.Error)
        _     <- run.delivered(1)
        _     <- first.release *> run.delivered(2)
      yield ()
    },
    // Member 1 is up and reports a status while member 2 still initializes.
    ofTwo("d8-during-init") { (run, a, b) =>
      for
        _   <- b.faulty.script(Op.Initialize, Fault.HangUntilReleased)
        own <- run.initializing()
        _   <- b.faulty.awaitEntered(Op.Initialize) *> a.isUp
        _   <- a.sends(Kind.Fatal)
        _   <- a.sends(Kind.Config)
        _   <- b.faulty.release *> own.ended
      yield ()
    },
    // An event of one cycle is handled in the next.
    ofTwo("d9-cross-cycle") { (run, a, _) =>
      for
        _        <- run.initialize
        handling <- run.hold
        _        <- a.at(Moment.Handling(1))(handling.pause())
        sent     <- a.emits(Kind.Error)
        _        <- handling.reached
        _        <- run.initialize
        _        <- handling.release *> sent.handled
        _        <- run.delivered(1)
      yield ()
    },
    ofTwo("d9-after-shutdown") { (run, a, _) =>
      for
        _        <- run.initialize
        handling <- run.hold
        _        <- a.at(Moment.Handling(1))(handling.pause())
        sent     <- a.emits(Kind.Error)
        _        <- handling.reached
        _        <- run.shutdown *> run.initialize
        _        <- handling.release *> sent.handled
        _        <- run.delivered(1)
      yield ()
    },
    // The owner gets a status of a chain it has shut down, or initialized again.
    ofTwo("d10-late-delivery") { (run, a, _) =>
      for
        _          <- run.initialize
        delivering <- run.hold
        _          <- run.beforeDelivery(a, 1)(delivering.pause())
        _          <- a.sends(Kind.Stale)
        _          <- run.shutdown
        _          <- delivering.release *> run.delivered(1)
      yield ()
    },
    ofTwo("d10-next-cycle") { (run, a, _) =>
      for
        _          <- run.initialize
        delivering <- run.hold
        _          <- run.beforeDelivery(a, 1)(delivering.pause())
        _          <- a.sends(Kind.Error)
        _          <- run.initialize
        _          <- delivering.release *> run.delivered(1)
      yield ()
    }
  )

  // --- members and the chain's hold on them

  private val members = suite("members")(
    // One listed twice, one whose events go elsewhere at first, and one that sends none.
    scenario("twice-held-silent") { run =>
      for
        a <- run.member(1)
        c <- run.member(3)
        d <- run.silentMember(4)
        _ <- c.holdElsewhere
        _ <- run.begin(a, a, c, d)
        _ <- run.initialize
        _ <- a.sends(Kind.Error)
        _ <- c.sends(Kind.Fatal)
        _ <- c.releaseElsewhere
        _ <- run.delivered(1)
        _ <- run.observe
        _ <- run.initialize
        _ <- run.observe
        _ <- c.sends(Kind.Stale)
        _ <- a.sends(Kind.Ready)
        _ <- run.delivered(2)
        _ <- a.faulty.script(Op.Shutdown, fails)
        _ <- run.shutdown
      yield ()
    },
    // The chain runs without the events of any member, and shutdown() has nothing to detach.
    scenario("held-elsewhere") { run =>
      for
        a <- run.member(1)
        b <- run.member(2)
        _ <- a.holdElsewhere *> b.holdElsewhere
        _ <- run.begin(a, b)
        _ <- run.initialize
        _ <- a.sends(Kind.Error)
        _ <- run.shutdown
        _ <- a.releaseElsewhere
        _ <- run.initialize
        _ <- a.sends(Kind.Error)
        _ <- run.delivered(1)
        _ <- run.shutdown
      yield ()
    },
    scenario("attach-throws") { run =>
      for
        a <- run.member(1)
        b <- run.member(2)
        c <- notAttachable(run, 3)
        _ <- run.begin(a, b, c)
        _ <- run.initialize
        _ <- run.observe
        _ <- run.shutdown
        _ <- run.initialize
      yield ()
    },
    scenario("attach-throws-after-silent") { run =>
      for
        a <- run.member(1)
        b <- run.silentMember(2)
        c <- notAttachable(run, 3)
        _ <- run.begin(a, b, c)
        _ <- run.initialize
        _ <- run.shutdown
      yield ()
    }
  )

  // --- the members' own shutdown, and the next cycle

  private val membersShutdown = suite("shutting the members down")(
    // An old shutdown() goes on in the new cycle: member 1 is not attached, and both members end down.
    ofTwo("d19-new-cycle") { (run, a, b) =>
      for
        _         <- run.initialize
        detaching <- run.hold
        _         <- a.at(Moment.Detaching)(detaching.pause())
        old       <- run.shuttingDown()
        _         <- detaching.reached
        _         <- run.initialize
        _         <- run.observe
        _         <- detaching.release *> old.ended
        _         <- run.observe
        _         <- a.sends(Kind.Error)
        _         <- b.sends(Kind.Error)
      yield ()
    },
    // The old shutdown() waits for member 1 only, which the new cycle initializes and the old call then takes down.
    ofTwo("d19-member-going-down") { (run, a, _) =>
      for
        _   <- run.initialize
        _   <- a.faulty.script(Op.Shutdown, Fault.HangUntilReleased)
        old <- run.shuttingDown()
        _   <- a.faulty.awaitEntered(Op.Shutdown) *> run.recorded("MemberShutReturn")
        _   <- run.initialize
        _   <- a.faulty.release *> old.ended
      yield ()
    },
    // Member 2 fails while member 1 still initializes. The chain shuts itself down, the owner's shutdown() has nothing
    // left to do, and a second attempt succeeds.
    ofTwo("one-fails") { (run, a, b) =>
      for
        _   <- a.faulty.script(Op.Initialize, Fault.HangUntilReleased, Fault.Succeed)
        _   <- b.faulty.script(Op.Initialize, fails, Fault.Succeed)
        own <- run.initializing()
        _   <- a.faulty.awaitEntered(Op.Initialize) *> run.recorded("MemberInitThrow")
        _   <- a.faulty.release *> own.ended
        _   <- run.shutdown
        _   <- run.initialize
        _   <- run.shutdown
      yield ()
    },
    // The SDK stops waiting and shuts the members down while both still initialize. The interrupt ends member 2's
    // initialize(). Member 1 ignores it, and comes up after its shutdown().
    scenario("init-interrupted") { run =>
      for
        a       <- run.member(1, ignoresInterrupt = true)
        b       <- run.member(2)
        _       <- a.faulty.script(Op.Initialize, Fault.HangUntilReleased)
        _       <- b.faulty.script(Op.Initialize, Fault.HangUntilReleased)
        failing <- run.hold
        _       <- b.at(Moment.Failing)(failing.pause())
        _       <- run.begin(a, b)
        own     <- run.initializing()
        _       <- a.faulty.awaitEntered(Op.Initialize) *> b.faulty.awaitEntered(Op.Initialize)
        _       <- own.interrupt *> own.ended
        _       <- failing.release *> run.recorded("CancelledInitThrow")
        _       <- a.faulty.awaitEntered(Op.Initialize, 2) *> a.faulty.release *> a.isUp
      yield ()
    },
    // The owner is interrupted while member 1, listed twice, hangs, and member 2 fails.
    scenario("shutdown-interrupted") { run =>
      for
        a     <- run.member(1)
        b     <- run.member(2)
        c     <- run.member(3)
        _     <- run.begin(a, b, c, a)
        _     <- run.initialize
        _     <- a.faulty.script(Op.Shutdown, Fault.HangUntilReleased, Fault.Succeed)
        _     <- b.faulty.script(Op.Shutdown, fails)
        owner <- run.shuttingDown()
        _     <- a.faulty.awaitEntered(Op.Shutdown)
        _     <- owner.interrupt *> owner.ended
        _     <- run.observe
        _     <- run.initialize
        _     <- run.shutdown
      yield ()
    }
  )

  // --- steps that nothing the test owns runs after

  private val atTheLock = suite("at the chain's lock")(
    ofTwo("at-lock") { (run, a, b) =>
      for
        _            <- run.initialize *> run.shutdown
        initializing <- run.hold
        initialized  <- run.hold
        shuttingDown <- run.hold
        _            <- b.at(Moment.Initialized)(initialized.pause())
        own          <- run.initializing(initializing.pause())
        _            <- initializing.reached
        _            <- run.atLock(own, initializing)("InitReset", "")
        _            <- initialized.reached *> a.isUp
        _            <- run.atLock(own, initialized)("InitAllDone", "")
        _            <- own.ended
        owner        <- run.shuttingDown(beforeCall = shuttingDown.pause())
        _            <- shuttingDown.reached
        _            <- run.atLock(owner, shuttingDown)("ShutFlag", "owner")
        _            <- owner.ended
      yield ()
    }
  )

  // --- evaluations

  private val evaluations = suite("evaluations")(
    // Member 1 evaluates another flag from its getter, while a second caller is in it as well.
    ofTwo("evaluations") { (run, a, b) =>
      for
        _ <- a.answers(
          "nesting" -> Answer.NotFound,
          "nested"  -> Answer.NotFoundThrown,
          "direct"  -> Answer.Thrown,
          "absent"  -> Answer.NotFound
        )
        _      <- b.answers("nesting" -> Answer.Value, "nested" -> Answer.Error, "absent" -> Answer.NotFoundThrown)
        _      <- run.initialize
        asked  <- run.hold
        _      <- a.at(Moment.Asked("absent"))(asked.pause())
        _      <- a.at(Moment.Asked("nesting"))(run.evaluate("nested"))
        second <- run.on("caller-2")(run.evaluate("absent"))
        _      <- asked.reached
        first  <- run.on("caller-1") {
          run.evaluate("nesting")
          run.evaluateDirectly("direct")
        }
        _ <- first.ended
        _ <- asked.release *> second.ended
      yield ()
    },
    scenario("evaluations-first-successful") { run =>
      for
        a     <- run.member(1)
        b     <- run.silentMember(2)
        _     <- a.answers("second" -> Answer.Thrown, "none" -> Answer.Error, "first" -> Answer.Value)
        _     <- b.answers("second" -> Answer.Value, "none" -> Answer.NotFound)
        _     <- run.beginWith(MultiProviderStrategy.firstSuccessful)(a, b)
        _     <- run.initialize
        asked <- run.hold
        _     <- b.at(Moment.Asked("second"))(asked.pause())
        first <- run.on("caller-1") {
          run.evaluate("second")
          run.evaluateDirectly("none")
        }
        _      <- asked.reached
        second <- run.on("caller-2")(run.evaluate("first"))
        _      <- second.ended
        _      <- asked.release *> first.ended
      yield ()
    },
    // Member 1 hangs in its getter while the chain is shut down, is evaluated once more and is initialized again.
    ofTwo("evaluation-across-cycles") { (run, a, b) =>
      for
        _    <- a.answers("long" -> Answer.NotFound, "down" -> Answer.NotFound)
        _    <- b.answers("long" -> Answer.Value, "down" -> Answer.Value)
        _    <- run.initialize
        _    <- a.faulty.script(Op.EvaluateLong, Fault.HangUntilReleased, Fault.Succeed)
        long <- run.on("caller-1")(run.evaluate("long"))
        _    <- a.faulty.awaitEntered(Op.EvaluateLong)
        _    <- run.shutdown
        down <- run.on("caller-2")(run.evaluate("down"))
        _    <- down.ended
        _    <- run.initialize
        _    <- b.sends(Kind.Stale)
        _    <- run.delivered(1)
        _    <- a.faulty.release *> long.ended
      yield ()
    }
  )

  // --- nothing held

  private def spin(micros: Int): Unit =
    val end = System.nanoTime + micros * 1000L
    while System.nanoTime < end do Thread.onSpinWait()

  /** Every thread goes as it likes: two owners, one of them initializing, the members and two callers. Who they are and
    * how long each waits before its next step is drawn from the seed.
    */
  private def free(seed: Int) = scenario(s"free-$seed") { run =>
    val random = new Random(seed)

    // Everything is drawn before the threads start, so that a seed always gives the same run to begin with.
    def wait(most: Int): UIO[Unit] =
      val micros = random.nextInt(most)
      ZIO.succeed(spin(micros))

    def onceOrTwice(call: Task[Unit]): Task[Unit] =
      val (first, second, again) = (wait(500), wait(500), random.nextBoolean())
      first *> call *> (second *> call).when(again).unit

    def oneInThree(call: Task[Unit]): Task[Unit] =
      val (first, calls) = (wait(1000), random.nextInt(3) == 0)
      (first *> call).when(calls).unit

    def drawn(list: List[Member], position: Int): URIO[Scope, List[Member]] = random.nextInt(6) match
      case 0 if list.nonEmpty => ZIO.succeed(list :+ list.head)
      case 1                  => run.silentMember(position).map(list :+ _)
      case _                  => run.member(position).map(list :+ _)

    def scripted(member: Member): UIO[Unit] =
      val (starting, ending) = (random.nextInt(300), random.nextInt(300))
      val initialize         = random.nextInt(8) match
        case 0 => List(fails)
        case 1 => List(fails, Fault.Succeed)
        case _ => Nil
      val shutdown = if random.nextInt(8) == 0 then List(fails) else Nil
      member.at(Moment.Initializing)(spin(starting)) *> member.at(Moment.ShuttingDown)(spin(ending)) *>
        member.faulty.script(Op.Initialize, initialize*) *> member.faulty.script(Op.Shutdown, shutdown*) *>
        member.answers("one" -> drawnAnswer, "two" -> drawnAnswer)

    def drawnAnswer: Answer = Answer.fromOrdinal(random.nextInt(Answer.values.length))

    /** Its events, and those nobody has waited for. */
    def emitting(member: EventMember): Task[List[Emission]] =
      val kinds = List.fill(random.nextInt(3))(Kind.fromOrdinal(random.nextInt(Kind.values.length)))
      val waits = random.nextBoolean()
      val steps = kinds.map(kind => wait(400) *> member.emits(kind).tap(_.handled.when(waits)))
      member.faulty.awaitEntered(Op.Initialize) *> ZIO.collectAll(steps).map(if waits then _ => Nil else identity)

    for
      list <- ZIO.foldLeft(1 to 1 + random.nextInt(3))(List.empty[Member])(drawn)
      _    <- ZIO.foreachDiscard(list.distinct)(scripted)
      _    <- run.beginWith(steps = false)(list*)
      emitters = list.distinct.collect { case member: EventMember => emitting(member) }
      init     = onceOrTwice(run.initialize)
      owner    = onceOrTwice(run.shutdown)
      other    = oneInThree(run.shuttingDown("owner-2").flatMap(_.ended))
      callers  = List("one", "two").map(e => wait(1000) *> run.on(s"caller-$e")(run.evaluate(e)).flatMap(_.ended))
      left <- ZIO.collectAllPar(emitters) <& ZIO.collectAllParDiscard(init :: owner :: other :: callers)
      _    <- ZIO.foreachDiscard(left.flatten)(_.handled)
    yield ()
  }

  def spec =
    val scenarios =
      if Runtime.getRuntime.availableProcessors == 1 then withOneProcessor
      else
        suite("the chain")(
          duringInitialize,
          events,
          members,
          membersShutdown,
          atTheLock,
          evaluations,
          suite("free")((1 to 12).map(free)*)
        )
    scenarios @@ TestAspect.sequential @@ TestAspect.withLiveClock @@ TestAspect.timeout(60.seconds)
end MultiProviderTraceSpec
