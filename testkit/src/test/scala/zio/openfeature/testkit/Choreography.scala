package zio.openfeature.testkit

import zio._
import zio.openfeature.internal.{LifecycleProbe, ProviderNames}
import zio.openfeature.internal.LifecycleProbe.Point
import zio.openfeature.testsupport.ModelBehaviours.Json

import java.util.concurrent.atomic.AtomicReference

/** A schedule forced on the real runtime: several lifecycle probe points held at once, and a script that drives the
  * instance and lets the held points go in a chosen order. The holds force the order, so a race that needs two or three
  * steps in one particular order reproduces every time, the SDK's threads included.
  *
  * A script is a list of [[Choreography.Step]]s. A `Drive` hands an input to the test's fixture (start a swap, emit an
  * event, let a hanging `initialize()` return). An `Await` waits until a reach of a point is parked and leaves it
  * there. A `Release` waits the same way, then lets the earliest parked reach go. `formal/lifecycle/choreography.py`
  * writes scripts from behaviours of the TLA+ model; `ChoreographyReplaySpec` runs the committed ones.
  */
object Choreography {

  /** Which reaches of a point park.
    *
    * @param point
    *   the point's name
    * @param provider
    *   the name of the provider the reach must concern; a hold that names one never parks a point that carries none
    * @param visit
    *   park only the n-th matching reach, counted from 1 once the probe is armed; every matching reach when absent
    * @param caller
    *   a prefix the calling thread's name must have, for a point that records its thread (`ProviderShutDown`)
    */
  final case class Hold(
    point: String,
    provider: Option[String] = None,
    visit: Option[Int] = None,
    caller: Option[String] = None
  ) {
    def matches(reach: Reach): Boolean =
      reach.point == point && provider.forall(reach.provider.contains) &&
        caller.forall(prefix => reach.caller.exists(_.startsWith(prefix)))
  }

  /** One time a point was reached: its name, the provider it concerns and the thread it records, where it has them. */
  final case class Reach(point: String, provider: Option[String], caller: Option[String])

  object Reach {
    def of(point: Point): Reach = point match {
      case Point.SwapStart(p)                => Reach(point.name, Some(ProviderNames.of(p)), None)
      case Point.InitOutcome(p, _)           => Reach(point.name, Some(ProviderNames.of(p)), None)
      case Point.ProviderShutDown(_, p, who) => Reach(point.name, Some(ProviderNames.of(p)), Some(who))
      case Point.DeliverEvent(_, provider)   => Reach(point.name, Some(provider), None)
      case Point.OrphanResolved(previous, _) => Reach(point.name, Some(ProviderNames.of(previous)), None)
      case Point.OrphanDropped(previous, _)  => Reach(point.name, Some(ProviderNames.of(previous)), None)
      case Point.FailedRegistration(p)       => Reach(point.name, Some(ProviderNames.of(p)), None)
      case Point.FailDecided(p, _)           => Reach(point.name, Some(ProviderNames.of(p)), None)
      case Point.BuildBind(p, _, _, _)       => Reach(point.name, Some(ProviderNames.of(p)), None)
      case _                                 => Reach(point.name, None, None)
    }
  }

  /** What a script asks the fixture to do. Providers are named as the fixture names them. */
  sealed trait Input extends Product with Serializable
  object Input {

    /** Start `setProvider` with this provider, without waiting for it. */
    final case class SetProvider(provider: String) extends Input

    /** Have this provider emit `event`. */
    final case class Emit(provider: String, event: String) extends Input

    /** Let this provider's hanging `initialize()` return. */
    final case class InitReturns(provider: String) extends Input

    /** Start `shutdown`, without waiting for it. */
    case object Shutdown extends Input
  }

  sealed trait Step extends Product with Serializable
  object Step {
    final case class Drive(input: Input) extends Step

    /** Wait until `parked` reaches of `point` (of `provider`, when named) are parked, and leave them parked. */
    final case class Await(point: String, provider: Option[String], parked: Int = 1) extends Step

    /** Wait until a reach of `point` is parked, then let the earliest one go. */
    final case class Release(point: String, provider: Option[String]) extends Step

    /** Give a step that has no point after it the time to take effect: a delivered event's status write. */
    case object Settle extends Step
  }

  /** A script stopped at `step` (its index): the point it waited for was not parked within the bound. `parked` are the
    * reaches held at that moment and `reached` every reach so far, in order.
    */
  final case class Divergence(step: Int, waitingFor: String, parked: Vector[Reach], reached: Vector[Reach]) {
    def render: String = {
      def show(reaches: Vector[Reach]): String =
        if (reaches.isEmpty) "none" else reaches.map(r => r.point + r.provider.fold("")("(" + _ + ")")).mkString(", ")
      s"step $step never reached $waitingFor; parked: ${show(parked)}; reached: ${show(reached)}"
    }
  }

  /** What the instance must report once the script has run: the status's name and the installed provider's. */
  final case class Expect(status: String, installed: String)

  /** A choreography file.
    *
    * @param invariant
    *   the model invariant the schedule broke in a model with a bug planted, which the code must keep
    * @param expect
    *   the model's last state, for a schedule taken from the model as it is
    */
  final case class Script(
    name: String,
    invariant: Option[String],
    expect: Option[Expect],
    holds: List[Hold],
    steps: List[Step]
  )

  /** Run `steps` in order. A step that waits for a point gives up after `bound` and ends the run with what it saw.
    * Holds no step lets go stay parked: the caller releases them, in a finalizer.
    */
  def run(steps: List[Step], probe: ChoreographyProbe, bound: Duration, settle: Duration)(
    drive: Input => UIO[Unit]
  ): UIO[Either[Divergence, Unit]] = {
    def parkedWithin(index: Int, point: String, provider: Option[String], atLeast: Int): IO[Divergence, Unit] =
      probe
        .awaitParked(point, provider, atLeast)
        .timeoutFail(Divergence(index, point, probe.parked, probe.reached))(bound)
    ZIO
      .foreachDiscard(steps.zipWithIndex) {
        case (Step.Drive(input), _)                       => drive(input)
        case (Step.Await(point, provider, parked), index) => parkedWithin(index, point, provider, parked)
        case (Step.Release(point, provider), index)       =>
          parkedWithin(index, point, provider, 1) *> probe.release(point, provider).unit
        case (Step.Settle, _) => ZIO.sleep(settle)
      }
      .either
  }

  // The file format, as formal/lifecycle/choreography.py writes it.

  def parse(text: String): Either[String, Script] =
    Json.parse(text).flatMap {
      case Json.Obj(fields) =>
        for {
          _         <- only(fields, "name", "source", "invariant", "expect", "holds", "steps")
          name      <- string(fields, "name")
          invariant <- optional(fields, "invariant")(asString("invariant"))
          expect    <- optional(fields, "expect")(asExpect)
          holds     <- array(fields, "holds").flatMap(sequence(_)((j, i) => asHold(j).left.map(e => s"hold $i: $e")))
          steps     <- array(fields, "steps").flatMap(sequence(_)((j, i) => asStep(j).left.map(e => s"step $i: $e")))
        } yield Script(name, invariant, expect, holds, steps)
      case _ => Left("not a JSON object")
    }

  private def sequence[A](items: Vector[Json])(read: (Json, Int) => Either[String, A]): Either[String, List[A]] =
    items.zipWithIndex
      .foldLeft[Either[String, Vector[A]]](Right(Vector.empty)) { case (acc, (j, i)) =>
        acc.flatMap(soFar => read(j, i).map(soFar :+ _))
      }
      .map(_.toList)

  // A key the reader does not know is a mistake, not something to skip: a misspelt `provider` would make a step wait
  // for any provider's reach.
  private def only(fields: Map[String, Json], known: String*): Either[String, Unit] =
    (fields.keySet -- known).toList.sorted match {
      case Nil     => Right(())
      case unknown => Left(s"unknown key ${unknown.mkString(", ")}")
    }

  private def asString(what: String)(json: Json): Either[String, String] = json match {
    case Json.Str(s) => Right(s)
    case _           => Left(s"$what is not a string")
  }

  private def asCount(what: String)(json: Json): Either[String, Int] = json match {
    case Json.Num(n) if n >= 1 && n <= Int.MaxValue => Right(n.toInt)
    case _                                          => Left(s"$what is not a count from 1")
  }

  private def string(fields: Map[String, Json], key: String): Either[String, String] =
    fields.get(key).toRight(s"no $key").flatMap(asString(key))

  private def optional[A](fields: Map[String, Json], key: String)(
    read: Json => Either[String, A]
  ): Either[String, Option[A]] =
    fields.get(key) match {
      case None | Some(Json.Null) => Right(None)
      case Some(json)             => read(json).map(Some(_))
    }

  private def array(fields: Map[String, Json], key: String): Either[String, Vector[Json]] =
    fields.get(key) match {
      case Some(Json.Arr(items)) => Right(items)
      case _                     => Left(s"no $key list")
    }

  private def asExpect(json: Json): Either[String, Expect] = json match {
    case Json.Obj(fields) =>
      for {
        _         <- only(fields, "status", "installed")
        status    <- string(fields, "status")
        installed <- string(fields, "installed")
      } yield Expect(status, installed)
    case _ => Left("expect is not an object")
  }

  private def asHold(json: Json): Either[String, Hold] = json match {
    case Json.Obj(fields) =>
      for {
        _        <- only(fields, "point", "provider", "caller", "visit")
        point    <- string(fields, "point")
        provider <- optional(fields, "provider")(asString("provider"))
        caller   <- optional(fields, "caller")(asString("caller"))
        visit    <- optional(fields, "visit")(asCount("visit"))
      } yield Hold(point, provider, visit, caller)
    case _ => Left("not an object")
  }

  private def asStep(json: Json): Either[String, Step] = json match {
    case Json.Obj(fields) =>
      val provider = optional(fields, "provider")(asString("provider"))
      def driven(known: String*)(input: => Either[String, Input]): Either[String, Step] =
        only(fields, ("drive" +: known): _*).flatMap(_ => input.map(Step.Drive(_)))
      // Exactly one of these says what the step is.
      List("drive", "await", "release", "settle").filter(fields.contains) match {
        case List("drive") =>
          string(fields, "drive").flatMap {
            case "SetProvider" => driven("provider")(string(fields, "provider").map(Input.SetProvider(_)))
            case "InitReturns" => driven("provider")(string(fields, "provider").map(Input.InitReturns(_)))
            case "Shutdown"    => driven()(Right(Input.Shutdown))
            case "Emit"        =>
              driven("provider", "event") {
                for { p <- string(fields, "provider"); e <- string(fields, "event") } yield Input.Emit(p, e)
              }
            case other => Left(s"unknown input $other")
          }
        case List("await") =>
          for {
            _      <- only(fields, "await", "provider", "parked")
            point  <- string(fields, "await")
            p      <- provider
            parked <- optional(fields, "parked")(asCount("parked"))
          } yield Step.Await(point, p, parked.getOrElse(1))
        case List("release") =>
          for {
            _     <- only(fields, "release", "provider")
            point <- string(fields, "release")
            p     <- provider
          } yield Step.Release(point, p)
        case List("settle") =>
          only(fields, "settle").flatMap { _ =>
            if (fields.get("settle").contains(Json.Bool(true))) Right(Step.Settle) else Left("settle is not true")
          }
        case Nil  => Left(s"not a drive, await, release or settle: ${fields.keys.toList.sorted.mkString(", ")}")
        case many => Left(s"more than one of ${many.mkString(", ")}")
      }
    case _ => Left("not an object")
  }
}

/** A lifecycle probe that parks the reaches its holds match, each until it is let go, and keeps every reach in order.
  * Reaches before [[arm]] (the build's own steps) are kept apart, never park and count as no visit.
  */
final class ChoreographyProbe private (holds: List[Choreography.Hold], armedAtStart: Boolean) extends LifecycleProbe {
  import Choreography.Reach
  import ChoreographyProbe.{Parked, State}

  private val state = new AtomicReference(
    State(armedAtStart, open = false, Vector.empty, Vector.empty, Map.empty, Vector.empty)
  )

  private def modify[A](f: State => (A, State)): A = {
    @annotation.tailrec
    def loop(): A = {
      val before       = state.get()
      val (out, after) = f(before)
      if (state.compareAndSet(before, after)) out else loop()
    }
    loop()
  }

  def at(point: Point): UIO[Unit] =
    ZIO.suspendSucceed {
      val reach = Reach.of(point)
      // Made before the state is swapped, so the swap itself has no effect to repeat.
      val gate   = Unsafe.unsafe(implicit u => Promise.unsafe.make[Nothing, Unit](FiberId.None))
      val parked = modify { s =>
        if (!s.armed) (false, s.copy(warmup = s.warmup :+ reach))
        else {
          val matching = holds.filter(_.matches(reach))
          val visits   = matching.foldLeft(s.visits)((v, h) => v.updated(h, v.getOrElse(h, 0) + 1))
          val park     = !s.open && matching.exists(h => h.visit.forall(_ == visits(h)))
          val next     = s.copy(reached = s.reached :+ reach, visits = visits)
          (park, if (park) next.copy(parked = next.parked :+ Parked(reach, gate)) else next)
        }
      }
      if (parked) gate.await else ZIO.unit
    }

  private def concerns(point: String, provider: Option[String])(p: Parked): Boolean =
    p.reach.point == point && provider.forall(p.reach.provider.contains)

  /** Ends once `atLeast` reaches of `point` (of `provider`, when named) are parked. */
  def awaitParked(point: String, provider: Option[String], atLeast: Int = 1): UIO[Unit] =
    ZIO
      .succeed(state.get().parked.count(concerns(point, provider)) >= atLeast)
      .repeat(Schedule.spaced(2.millis) && Schedule.recurUntil[Boolean](identity))
      .unit

  /** Let the earliest parked reach of `point` go; false when none is parked. */
  def release(point: String, provider: Option[String]): UIO[Boolean] =
    ZIO.suspendSucceed {
      modify { s =>
        s.parked.find(concerns(point, provider)) match {
          case Some(found) => (Some(found), s.copy(parked = s.parked.filterNot(_ eq found)))
          case None        => (None, s)
        }
      } match {
        case Some(found) => found.gate.succeed(()).as(true)
        case None        => ZIO.succeed(false)
      }
    }

  /** Let every parked reach go, and park none from here on. */
  def releaseAll: UIO[Unit] =
    ZIO.suspendSucceed {
      val freed = modify(s => (s.parked, s.copy(open = true, parked = Vector.empty)))
      ZIO.foreachDiscard(freed)(_.gate.succeed(()))
    }

  def arm: UIO[Unit] = ZIO.succeed(modify(s => ((), s.copy(armed = true))))

  /** The reaches parked now, earliest first. */
  def parked: Vector[Reach] = state.get().parked.map(_.reach)

  /** Every reach since the probe was armed, in order. */
  def reached: Vector[Reach] = state.get().reached

  /** The reaches before the probe was armed, in order. */
  def warmup: Vector[Reach] = state.get().warmup

  /** Arm once the build's READY has reached the bridge and been applied, so it is not what gets held. */
  def armAfterBuild(within: Duration): UIO[Boolean] =
    ZIO
      .succeed(warmup.map(_.point).toSet)
      .repeat(
        Schedule.spaced(10.millis) && Schedule.recurWhile[Set[String]](w => !w("DeliverEvent") || !w("ApplySignal"))
      )
      .timeout(within)
      .map(_.isDefined) <* arm
}

object ChoreographyProbe {
  import Choreography.{Hold, Reach}

  final private case class Parked(reach: Reach, gate: Promise[Nothing, Unit])

  final private case class State(
    armed: Boolean,
    open: Boolean,
    warmup: Vector[Reach],
    reached: Vector[Reach],
    visits: Map[Hold, Int],
    parked: Vector[Parked]
  )

  def make(holds: List[Hold], armed: Boolean): UIO[ChoreographyProbe] =
    ZIO.succeed(new ChoreographyProbe(holds, armed))
}
