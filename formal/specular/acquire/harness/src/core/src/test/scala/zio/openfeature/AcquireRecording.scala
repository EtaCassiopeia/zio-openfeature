package zio.openfeature

import dev.openfeature.sdk.FeatureProvider
import zio._
import zio.openfeature.internal.{FeatureFlagsFactories, LifecycleProbe}
import zio.openfeature.internal.LifecycleProbe.Point
import zio.openfeature.testkit.TraceProbe

/** Records one `fromAcquireAsync` run for `formal/acquire/validate.py` when `ZOF_TRACE=1`, under `acquire/` in the
  * trace directory. The body builds one layer with `run.fromAcquireAsync`, which records the run's start, and calls
  * `run.end` once with what it observed after the layer's release. With tracing off nothing is recorded.
  *
  * A body may also hold the layer's fibers at chosen points (`hold`, a test probe that runs once the point is
  * recorded), write test-side steps (`environment`), and give another instance on the same API a probe of its own
  * (`forInstance`), whose lines carry `"instance": tag`.
  */
private[openfeature] object AcquireRecording {

  final class Run private[AcquireRecording] (trace: Option[TraceProbe], userShuts: Boolean) {

    def fromAcquireAsync(
      acquire: RIO[Scope, FeatureProvider],
      fallback: URIO[Scope, FeatureProvider],
      config: FeatureFlagsConfig = FeatureFlagsConfig.default,
      acquireConfig: AcquireConfig = AcquireConfig.default,
      hold: LifecycleProbe = LifecycleProbe.none
    ): ULayer[FeatureFlags with FeatureFlagsAdmin with AcquireStatus] =
      ZLayer.fromZIO(
        ZIO.foreachDiscard(trace)(_.beginAcquire(FeatureFlagsFactories.ownsApiOf(config), userShuts))
      ) >>> FeatureFlagsFactories.fromAcquireAsync(
        acquire,
        fallback,
        config,
        acquireConfig,
        TraceProbe.alongside(hold, trace)
      )

    /** The probe of another instance on the same API: its lines go into this run, tagged `tag`, then `hold` runs. */
    def forInstance(tag: String, hold: LifecycleProbe = LifecycleProbe.none): LifecycleProbe =
      trace.fold(hold) { t =>
        val tagged = t.forInstance(tag)
        new LifecycleProbe {
          def at(point: Point): UIO[Unit] = tagged.at(point) *> hold.at(point)
          override def step[A](effect: UIO[A])(point: A => Point): UIO[A] =
            tagged.step(effect)(point).tap(a => hold.at(point(a)))
        }
      }

    /** A step the test observed, recorded once it has happened: `FreshFallbackClosed`, `OwnerTornDown`. */
    def environment(step: String): UIO[Unit] = ZIO.foreachDiscard(trace)(_.environment(step))

    /** The run is over: `shuts` are the `shutdown()` counts of the providers it counted, `stack` that of the composed
      * stack, and `trail` the order of the shutdowns and of the close of a resource `acquire` registered (or `closed`,
      * whether that resource closed). `fbShuts` and `fbTrail` are the fresh fallback's: its `shutdown()` count, and
      * the order of its Scope's close (`fresh.closed`) and of its shutdowns' returns (`fresh.shutdown`).
      */
    def end(
      shuts: List[(FeatureProvider, Int)] = Nil,
      stack: Option[Int] = None,
      trail: Option[List[String]] = None,
      closed: Option[Boolean] = None,
      fbShuts: Option[Int] = None,
      fbTrail: Option[List[String]] = None
    ): UIO[Unit] = {
      val closedAt   = trail.map(_.indexOf("resource.closed"))
      val fbClosedAt = fbTrail.map(_.indexOf(AcquireRecording.FreshClosed))
      ZIO.foreachDiscard(trace)(
        _.endAcquire(
          shuts,
          stack,
          closedAt.map(_ >= 0).orElse(closed),
          trail.zip(closedAt).map { case (t, at) => at >= 0 && t.drop(at + 1).exists(_.endsWith(".shutdown")) },
          fbShuts,
          fbClosedAt.map(_ >= 0),
          fbTrail.zip(fbClosedAt).map { case (t, at) =>
            at >= 0 && t.drop(at + 1).contains(AcquireRecording.FreshShutdown)
          }
        )
      )
    }
  }

  /** The fresh fallback's trail entries: its Scope finalizer ran; one of its `shutdown()` calls returned. */
  val FreshClosed   = "fresh.closed"
  val FreshShutdown = "fresh.shutdown"

  /** Run `body`, then write the run as `<name>-<id>`. A run whose body fails is not written. */
  def recorded[E, A](name: String, userShuts: Boolean = false)(body: Run => IO[E, A]): IO[E, A] =
    for {
      trace <- TraceProbe.make
      a     <- body(new Run(trace, userShuts))
      id = java.util.UUID.randomUUID().toString.take(8)
      _ <- ZIO.foreachDiscard(trace)(_.write(s"$name-$id", TraceProbe.directory.resolve("acquire")))
    } yield a
}
