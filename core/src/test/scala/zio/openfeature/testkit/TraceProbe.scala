package zio.openfeature.testkit

import dev.openfeature.sdk.{FeatureProvider => OFFeatureProvider, ProviderState}
import zio._
import zio.openfeature.ProviderStatus
import zio.openfeature.internal.{LifecycleProbe, ManagedProvider, ProviderNames}
import zio.openfeature.internal.LifecycleProbe.Point

import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path, Paths}
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicLong
import scala.jdk.CollectionConverters._

/** Records the lifecycle probe points a run passes, one JSON line each, for `formal/lifecycle/validate.py`, which
  * checks the run is a behaviour of the TLA+ lifecycle model, for a `fromAcquireAsync` run, for
  * `formal/acquire/validate.py`, for a run of several instances on one API, for `formal/registry/validate.py`, and for
  * a multi-provider chain's run, for `formal/multiprovider/validate.py`. Lines carry a sequence number taken when the
  * point is reached, since several threads record; `begin` marks the moment the instance is built and the run starts.
  */
final class TraceProbe private () extends LifecycleProbe {
  private val seq     = new AtomicLong(0)
  private val records = new ConcurrentLinkedQueue[(Long, String)]()
  // Held across a step's effect and its record, by every instance's probe of this run, so the steps' records come in
  // the order their effects happened: a mark and a sibling's read of it cannot be recorded the other way round.
  private val permit = Unsafe.unsafe(implicit u => Semaphore.unsafe.make(1))

  def at(point: Point): UIO[Unit] =
    ZIO.succeed(record(point.name, TraceProbe.argument(point), TraceProbe.identityFields(point)))

  override def step[A](effect: UIO[A])(point: A => Point): UIO[A] =
    permit.withPermit(effect.tap(a => at(point(a))))

  /** The probe of one of several instances on one API: its points go into this run's sequence, each line tagged
    * `"instance": tag`. A provider's wrapper records with the probe of the instance that first wrapped it.
    */
  def forInstance(tag: String): LifecycleProbe =
    new LifecycleProbe {
      def at(point: Point): UIO[Unit] =
        ZIO.succeed(
          record(point.name, TraceProbe.argument(point), TraceProbe.identityFields(point) :+ ("instance" -> tag))
        )
      override def step[A](effect: UIO[A])(point: A => Point): UIO[A] =
        permit.withPermit(effect.tap(a => at(point(a))))
    }

  /** A line the test records itself, on the thread it is on. */
  private[openfeature] def note(point: String, fields: (String, String)*): Unit =
    record(point, "", fields.toList)

  /** A step the test itself takes on the API, outside the library, recorded once it has happened: `UserBind`, binding
    * `provider` to `domain`'s slot; `UserApiShutdown`, the API's own shutdown; `UserRetryInit`, the SDK initializing a
    * slot's failed provider again.
    */
  private[openfeature] def environment(
    step: String,
    domain: Option[String] = None,
    provider: Option[OFFeatureProvider] = None
  ): UIO[Unit] =
    ZIO.succeed(
      record(
        step,
        "",
        domain.map("domain" -> _).toList ++ provider.toList.flatMap(TraceProbe.named("provider", "providerInstance", _))
      )
    )

  /** How many lines the run has recorded so far. */
  private[openfeature] def size: Int = records.size()

  /** The instance is built on `initial`: what follows is the run. The line's `arg` is `pending` when the initial
    * provider's `initialize()` has not settled yet, so the run starts like the model's async build; a quick async build
    * that settled first starts like a sync one. `pins` says the run records every `initialize()` outcome.
    */
  def begin(initial: OFFeatureProvider): UIO[Unit] =
    ZIO.succeed {
      val who     = TraceProbe.Who.of(initial)
      val pending = ManagedProvider.existing(initial).exists(_.initsInFlightAnywhere > 0)
      record(
        "Begin",
        if (pending) "pending" else "",
        // `pins`: this recorder records every initialize() outcome, so the check may pin the model's to them.
        List("provider" -> who.name, "providerInstance" -> who.instance, "pins" -> "inits")
      )
    }

  /** The run starts before its instance is built: a synchronous build is about to register `initial` and wait on its
    * `initialize()`, and its points follow, as the model's build that has registered and waits. [[buildReturned]] marks
    * the build's return.
    */
  def beginBuilding(initial: OFFeatureProvider): UIO[Unit] =
    ZIO.succeed {
      val who = TraceProbe.Who.of(initial)
      record(
        "Begin",
        "building",
        List("provider" -> who.name, "providerInstance" -> who.instance, "pins" -> "inits")
      )
    }

  /** The synchronous build a [[beginBuilding]] run started returned the instance, whose status is then `status`. */
  def buildReturned(status: ProviderStatus): UIO[Unit] =
    ZIO.succeed(record("BuildReturned", status.toString, Nil))

  /** A `fromAcquireAsync` run starts, on an instance that shuts its API down on release (`owning`), with an `acquire`
    * whose own finalizer shuts the provider down too (`userShuts`).
    */
  def beginAcquire(owning: Boolean, userShuts: Boolean): UIO[Unit] =
    ZIO.succeed(record("Begin", "", List("owning" -> owning.toString, "userShuts" -> userShuts.toString)))

  /** A `fromAcquireAsync` run is over: the `shutdown()` calls each of `shuts` received; those the composed stack
    * received (`stack`); whether a resource `acquire` registered has closed (`closed`), and whether a provider was shut
    * down after it closed (`shutAfterClose`). Only what the run observed: each left out is unconstrained.
    */
  def endAcquire(
    shuts: List[(OFFeatureProvider, Int)],
    stack: Option[Int],
    closed: Option[Boolean],
    shutAfterClose: Option[Boolean]
  ): UIO[Unit] =
    ZIO.succeed(
      record(
        "End",
        "",
        List(
          "shuts"          -> shuts.map { case (p, n) => s"${TraceProbe.Who.of(p).instance}:$n" }.mkString(","),
          "stack"          -> stack.fold("")(_.toString),
          "closed"         -> closed.fold("")(_.toString),
          "shutAfterClose" -> shutAfterClose.fold("")(_.toString)
        )
      )
    )

  /** Write the run to `<dir>/<name>.ndjson`. A failure to write is reported, never thrown. */
  def write(name: String): UIO[Unit] = write(name, TraceProbe.directory)

  private[openfeature] def write(name: String, dir: Path): UIO[Unit] =
    ZIO
      .attemptBlocking {
        Files.createDirectories(dir)
        val lines = records.asScala.toList.sortBy(_._1).map(_._2)
        Files.write(dir.resolve(s"$name.ndjson"), lines.asJava, StandardCharsets.UTF_8)
        ()
      }
      .catchAllCause(c => ZIO.logWarningCause(s"could not write the lifecycle trace '$name'", c))

  private def record(point: String, arg: String, extra: List[(String, String)]): Unit = {
    val n      = seq.getAndIncrement()
    val fields = extra.map { case (k, v) => s""","$k":"${TraceProbe.escape(v)}"""" }.mkString
    records.add(n -> s"""{"seq":$n,"point":"$point","arg":"${TraceProbe.escape(arg)}"$fields}""")
    ()
  }
}

object TraceProbe {

  /** Whether runs are recorded: `ZOF_TRACE=1`. */
  val enabled: Boolean = sys.env.get("ZOF_TRACE").contains("1")

  /** Where runs are written: `ZOF_TRACE_DIR`, else `target/traces` under the test's working directory. */
  def directory: Path = Paths.get(sys.env.getOrElse("ZOF_TRACE_DIR", "target/traces"))

  /** A recorder whatever `ZOF_TRACE` says, for testing the recorder itself; `make` is the gated one. */
  private[openfeature] def recording: TraceProbe = new TraceProbe()

  /** A recorder when tracing is enabled. */
  def make: UIO[Option[TraceProbe]] = ZIO.succeed(if (enabled) Some(new TraceProbe()) else None)

  /** `probe`, also recording into `trace` when there is one. */
  def alongside(probe: LifecycleProbe, trace: Option[TraceProbe]): LifecycleProbe = trace match {
    case None    => probe
    case Some(t) =>
      new LifecycleProbe {
        def at(point: Point): UIO[Unit] = t.at(point) *> probe.at(point)
        // The test's probe runs once the step is recorded and the permit released, so one that holds a fiber there
        // does not hold up the other instances' steps.
        override def step[A](effect: UIO[A])(point: A => Point): UIO[A] =
          t.step(effect)(point).tap(a => probe.at(point(a)))
      }
  }

  /** A provider a point names: `instance` tells apart providers that share a name, which the SDK's events cannot. */
  final case class Who(name: String, instance: String)

  object Who {
    def of(provider: OFFeatureProvider): Who =
      Who(
        ProviderNames.of(provider),
        Integer.toHexString(java.lang.System.identityHashCode(ManagedProvider.unwrap(provider)))
      )
  }

  private[openfeature] def named(nameKey: String, instanceKey: String, p: OFFeatureProvider): List[(String, String)] = {
    val who = Who.of(p)
    List(nameKey -> who.name, instanceKey -> who.instance)
  }

  private def attempt(scope: Scope): (String, String) =
    "attempt" -> Integer.toHexString(java.lang.System.identityHashCode(scope))

  private def chainStep(cycle: Int, status: ProviderState): List[(String, String)] =
    List("cycle" -> cycle.toString, "status" -> status.toString)

  private def member(position: Int): (String, String) = "member" -> position.toString

  private def chainFields(point: Point): List[(String, String)] = point match {
    case Point.ChainBegin(c, joined, s)           => chainStep(c, s) :+ ("joined" -> joined.toString)
    case Point.ChainAttached(c, m, kept, s)       => chainStep(c, s) ++ List(member(m), "kept" -> kept.toString)
    case Point.ChainNotAttached(c, m, refused, s) => chainStep(c, s) ++ List(member(m), "refused" -> refused.toString)
    case Point.ChainMemberStart(c, m, refused, s) => chainStep(c, s) ++ List(member(m), "refused" -> refused.toString)
    case Point.ChainMemberReturned(c, m, ok)      => List("cycle" -> c.toString, member(m), "ok" -> ok.toString)
    case Point.ChainMemberNoted(c, m, s)          => chainStep(c, s) :+ member(m)
    case Point.ChainInitEnd(c, ok, s)             => chainStep(c, s) :+ ("ok"     -> ok.toString)
    case Point.ChainClaim(c, ends, members, failed, again, interrupted, s) =>
      chainStep(c, s) ++ List(
        "ends"        -> ends.toString,
        "members"     -> members.mkString(","),
        "failed"      -> failed.toString,
        "again"       -> again.toString,
        "interrupted" -> interrupted.toString
      )
    case Point.ChainMemberShutdown(c, m, returned, s) =>
      chainStep(c, s) ++ List(member(m), "returned" -> returned.toString)
    case Point.ChainLanesClosed(c, round)  => List("cycle" -> c.toString, "round" -> round.toString)
    case Point.ChainShutdownReturned(c, s) => chainStep(c, s)
    case Point.ChainEvent(c, m, kind, s)   => chainStep(c, s) ++ List(member(m), "kind" -> kind)
    case Point.ChainEmit(c, kind, due, s)  => chainStep(c, s) ++ List("kind" -> kind, "due" -> due.toString)
    case _                                 => Nil
  }

  private def identityFields(point: Point): List[(String, String)] = point match {
    case Point.SwapStart(p)                    => named("provider", "providerInstance", p)
    case Point.OrphanResolved(previous, watch) =>
      named("provider", "providerInstance", previous) ++ named("watch", "watchInstance", watch)
    case Point.OrphanDropped(previous, watch) =>
      named("provider", "providerInstance", previous) ++ named("watch", "watchInstance", watch)
    case Point.InitOutcome(p, _)                 => named("provider", "providerInstance", p)
    case Point.DeliverEvent(_, provider)         => List("provider" -> provider)
    case Point.ProviderShutDown(_, p, caller)    => named("provider", "providerInstance", p) :+ ("caller" -> caller)
    case Point.AcquireAttemptStart(a)            => List(attempt(a))
    case Point.AcquireVerifyFailed(a)            => List(attempt(a))
    case Point.AcquireFailed(a)                  => List(attempt(a))
    case Point.AcquireAbandoned(a, _)            => List(attempt(a))
    case Point.AcquireAccepted(a, p)             => attempt(a) :: named("provider", "providerInstance", p)
    case Point.AcquireRejected(a, p)             => attempt(a) :: named("provider", "providerInstance", p)
    case Point.AcquireLateArrival(a, p)          => attempt(a) :: named("provider", "providerInstance", p)
    case Point.AcquireComposed(p)                => named("provider", "providerInstance", p)
    case Point.AcquireReleaseOwned(held)         => held.toList.flatMap(named("provider", "providerInstance", _))
    case Point.BuildBind(p, domain, owns, async) =>
      named("provider", "providerInstance", p) ++ domain.map("domain" -> _).toList ++
        List("owns" -> owns.toString, "async" -> async.toString)
    case Point.FailedRegistration(p) => named("provider", "providerInstance", p)
    case Point.FailDecided(p, _)     => named("provider", "providerInstance", p)
    case Point.RegistryInsert(d)     => d.map("domain" -> _).toList
    case Point.RegistryComplete(d)   => d.map("domain" -> _).toList
    case other                       => chainFields(other)
  }

  private def argument(point: Point): String = point match {
    case Point.ApplySignal(signal)          => signal.toString
    case Point.StatusWritten(status)        => status.toString
    case Point.DeliverEvent(event, _)       => event
    case Point.ProviderShutDown(call, _, _) => call.toString
    case Point.ShutdownReturned(call, ok)   => s"$call $ok"
    case Point.InitOutcome(_, ok)           => ok.toString
    case Point.AcquireAbandoned(_, i)       => i.toString
    case Point.AcquireStackInit(ok)         => ok.toString
    case Point.AcquireSwitched(ok)          => ok.toString
    case Point.FailDecided(_, shut)         => shut.toString
    case _                                  => ""
  }

  private def escape(s: String): String = s.flatMap {
    case '"'          => "\\\""
    case '\\'         => "\\\\"
    case c if c < ' ' => f"\\u${c.toInt}%04x"
    case c            => c.toString
  }
}
