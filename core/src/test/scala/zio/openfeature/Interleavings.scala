package zio.openfeature

import zio._

import java.util.concurrent.atomic.AtomicInteger

/** Lands a write between any two operations of an effect, without relying on timing. Only interleavings between ZIO
  * operations are covered: reads made inside one `ZIO.succeed` are not split.
  */
object Interleavings {

  /** Runs `write` just before the `at`-th operation the supervised effect executes, on the thread executing it: the
    * interleaving a concurrent writer reaches when it gets in between those two operations.
    */
  final private class WriteBeforeStep(at: Int, write: UIO[Unit]) extends Supervisor[Unit] {
    private val steps    = new AtomicInteger(0)
    def written: Boolean = steps.get() >= at

    def value(implicit trace: Trace): UIO[Unit] = ZIO.unit

    def onStart[R, E, A](
      environment: ZEnvironment[R],
      effect: ZIO[R, E, A],
      parent: Option[Fiber.Runtime[Any, Any]],
      fiber: Fiber.Runtime[E, A]
    )(implicit unsafe: Unsafe): Unit = ()

    def onEnd[R, E, A](value: Exit[E, A], fiber: Fiber.Runtime[E, A])(implicit unsafe: Unsafe): Unit = ()

    override def onEffect[E, A](fiber: Fiber.Runtime[E, A], effect: ZIO[_, _, _])(implicit unsafe: Unsafe): Unit =
      if (steps.incrementAndGet() == at) Runtime.default.unsafe.run(write).getOrThrowFiberFailure()
  }

  /** Repeats `reset *> run` with `write` landing before the first operation of `run`, then before the second, and so on
    * until `run` ends before the write is due. Returns what each run that had a write observed.
    */
  def atEveryStep[A](reset: UIO[Unit], write: UIO[Unit])(run: Task[A]): Task[List[A]] = {
    def from(step: Int, seen: List[A]): Task[List[A]] =
      ZIO.suspendSucceed {
        val writer = new WriteBeforeStep(step, write)
        reset *> run.supervised(writer).withRuntimeFlags(RuntimeFlags.enable(RuntimeFlag.OpSupervision)).flatMap { a =>
          if (writer.written) from(step + 1, a :: seen) else ZIO.succeed(seen.reverse)
        }
      }
    from(1, Nil)
  }
}
