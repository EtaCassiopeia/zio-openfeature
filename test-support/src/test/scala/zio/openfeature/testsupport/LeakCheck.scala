package zio.openfeature.testsupport

import scala.jdk.CollectionConverters._

import zio._

/** Leaks a test leaves behind: root fibers and live non-daemon threads that were not there when it took its baseline.
  *
  * Each leak is reported on one line with where it came from: a fiber with the place it was forked and the frames it is
  * at now, a thread with the first frames outside the JDK that it is running.
  */
object LeakCheck {

  final case class Baseline(fibers: Set[FiberId], threads: Set[Thread])

  final private case class Found(fibers: Chunk[Fiber.Runtime[_, _]], threads: List[Thread]) {
    def isEmpty: Boolean = fibers.isEmpty && threads.isEmpty
  }

  // How many frames of a leak's stack its report carries.
  private val Frames = 6

  private def liveNonDaemonThreads: UIO[Set[Thread]] =
    ZIO.succeed(Thread.getAllStackTraces.keySet.asScala.filter(t => t.isAlive && !t.isDaemon).toSet)

  private def liveRoots: UIO[Chunk[Fiber.Runtime[_, _]]] =
    Fiber.roots.flatMap(ZIO.filter(_)(_.status.map(_ != Fiber.Status.Done)))

  def snapshot: UIO[Baseline] =
    for {
      roots   <- liveRoots
      threads <- liveNonDaemonThreads
    } yield Baseline(roots.map(_.id).toSet, threads)

  private def found(baseline: Baseline): UIO[Found] =
    for {
      roots   <- liveRoots
      threads <- liveNonDaemonThreads
    } yield Found(roots.filterNot(f => baseline.fibers(f.id)), (threads -- baseline.threads).toList)

  // A fiber's stack is read without its cooperation, so a read that throws falls back to the fork site alone.
  private def describe(f: Fiber.Runtime[_, _]): UIO[String] = {
    val head = s"leaked fiber ${f.id.threadName} forked at ${f.location}"
    f.trace
      .map(_.stackTrace.take(Frames).map(_.toString).filter(_.nonEmpty))
      .map(frames => if (frames.isEmpty) head else frames.mkString(s"$head, now at ", " < ", ""))
      .catchAllDefect(_ => ZIO.succeed(head))
  }

  private def describe(t: Thread): String = {
    val stack = t.getStackTrace.toList
    val own   = stack.dropWhile(e => Jdk.exists(p => e.getClassName.startsWith(p)))
    val shown = (if (own.isEmpty) stack else own).take(Frames)
    val head  = s"leaked non-daemon thread '${t.getName}'"
    if (shown.isEmpty) head else shown.mkString(s"$head at ", " < ", "")
  }

  private val Jdk = List("java.", "javax.", "jdk.", "sun.", "com.sun.")

  // Only the leaks still alive when they are reported: a fiber that ended since it was found is not one.
  private def describe(leaks: Found): UIO[List[String]] =
    ZIO
      .filter(leaks.fibers)(_.status.map(_ != Fiber.Status.Done))
      .flatMap(ZIO.foreach(_)(describe))
      .map(_.toList ++ leaks.threads.filter(_.isAlive).map(describe))

  /** The leaks still present once `within` has passed, or none as soon as there are none. */
  def awaitNoLeaks(baseline: Baseline, within: Duration): UIO[List[String]] = {
    // A plain deadline loop: `timeout` races in forked root fibers, which the check itself would report.
    def loop(deadline: Long): UIO[List[String]] =
      found(baseline).flatMap { leaks =>
        if (leaks.isEmpty) ZIO.succeed(Nil)
        else
          Clock.nanoTime.flatMap(now => if (now >= deadline) describe(leaks) else loop(deadline).delay(50.millis))
      }
    Clock.nanoTime.flatMap(now => loop(now + within.toNanos))
  }
}
