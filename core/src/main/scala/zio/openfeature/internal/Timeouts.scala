package zio.openfeature.internal

import zio._

/** Timeouts whose timer ends with the caller.
  *
  * ZIO's `timeoutFail` leaves its timer fiber sleeping until the timeout has passed when the caller is interrupted
  * meanwhile. A timed evaluation interrupted by its caller would leave one such fiber per call. A race interrupts both
  * sides when the caller is interrupted, so the timer goes with it.
  *
  * A race waits for the side it interrupts, and both sides start with the caller's runtime flags: in an uninterruptible
  * region (a finalizer, an `acquire`) the caller would wait for the slower one, the whole timeout or a call that never
  * returns. There the race runs interruptibly on a daemon fiber, which the caller joins. `.interruptible` alone is not
  * enough: a finalizer of an interrupted fiber carries that interrupt, which would fire on entering the region and skip
  * the effect.
  *
  * A `d` longer than `Duration.Infinity` means the same as it: `ZIO.sleep` overflows on a longer one.
  */
private[openfeature] object Timeouts {

  /** `effect.timeoutFail(error)(d)`: the first of `effect`'s outcome and `error` after `d`, the other side interrupted.
    */
  def failAfter[R, E, A](effect: ZIO[R, E, A], d: Duration, error: => E)(implicit trace: Trace): ZIO[R, E, A] =
    race(effect, ZIO.sleep(d.min(Duration.Infinity)) *> ZIO.fail(error))

  /** `effect.timeout(d)`: `effect`'s value, or `None` once `d` has passed, the other side interrupted. An infinite `d`
    * races nothing.
    */
  def within[R, E, A](effect: ZIO[R, E, A], d: Duration)(implicit trace: Trace): ZIO[R, E, Option[A]] =
    if (d >= Duration.Infinity) effect.map(Some(_))
    else race(effect.map(Some(_): Option[A]), ZIO.sleep(d).as(Option.empty[A]))

  private def race[R, E, A](effect: ZIO[R, E, A], timer: ZIO[R, E, A])(implicit trace: Trace): ZIO[R, E, A] =
    ZIO.checkInterruptible {
      case InterruptStatus.Interruptible   => effect.raceFirst(timer)
      case InterruptStatus.Uninterruptible => effect.raceFirst(timer).interruptible.forkDaemon.flatMap(_.join)
    }

  /** Bounds `effect` inside a scope finalizer: `Some` of its value, or `None` once `bound` has passed (after running
    * `onTimeout`) or when it failed. A failure is not logged here: a caller that wants it logged taps `effect`, which
    * also logs the eventual failure of a call the bound abandoned.
    *
    * A finalizer runs uninterruptibly, and so does everything it forks, so a plain `timeout` there cannot abandon the
    * call: once the bound passes, the timer waits to interrupt a side that cannot be interrupted, and a hung call hangs
    * the scope close with it. Here `effect` runs `.disconnect`ed, so the blocking call is left to finish in the
    * background, inside an `.interruptible` region, so the bound can abandon it. The whole thing runs on a daemon
    * fiber: a finalizer running because its fiber was interrupted (the normal application-shutdown path) carries that
    * pending interrupt, which would otherwise fire on entering the interruptible region and skip `effect` altogether.
    */
  def boundedFinalizer[A](effect: Task[A], bound: Duration)(onTimeout: => UIO[Any])(implicit
    trace: Trace
  ): UIO[Option[A]] =
    within(effect.disconnect, bound)
      .tap(result => ZIO.when(result.isEmpty)(onTimeout))
      .interruptible
      .forkDaemon
      .flatMap(_.join)
      .catchAllCause(_ => ZIO.none)
}
