package zio.openfeature.extras.trace

import java.nio.file.Path
import java.util.concurrent.{CountDownLatch, TimeUnit}
import java.util.concurrent.atomic.{AtomicInteger, AtomicReference}
import zio.ZIO
import zio.test._
import Recording.now

/** One scenario: a test that drives the real code once and leaves the records of that run in a folder of its name. */
object Scenario {

  /** Where the runs go: `harness/run.sh` sets it. */
  private lazy val folder =
    Path.of(sys.env.getOrElse("ZOF_TRACE_RAW", sys.error("set ZOF_TRACE_RAW to the folder the recorded runs go to")))

  /** @param drive
    *   runs the scenario and returns the line with the run's settings. A run that does not show what the scenario is
    *   for fails the test, and leaves nothing behind.
    */
  def apply(name: String)(drive: Recording => Seq[(String, Any)]): Spec[Any, Throwable] =
    test(name)(
      ZIO.attemptBlocking(once(drive)((run, config) => run.write(folder.resolve(name), config))).as(assertCompletes)
    )

  /** For a scenario that depends on the threads meeting by themselves. It is run `rounds` times. The first half is for
    * the JVM to compile the code, which brings the steps from microseconds apart to tenths of one, and is thrown away.
    * Of the other runs that show what the scenario is for, the one whose records overlap most is left.
    */
  def busiest(name: String, rounds: Int)(drive: Recording => Seq[(String, Any)]): Spec[Any, Throwable] =
    test(name) {
      ZIO
        .attemptBlocking {
          val most = (1 to rounds).foldLeft(0.0) { (most, round) =>
            try
              once(drive) { (run, config) =>
                val overlap = if (round <= rounds / 2) 0.0 else run.overlap
                if (overlap > most) run.write(folder.resolve(name), config)
                overlap max most
              }
            catch { case _: NotShown => most }
          }
          if (most == 0) sys.error(s"in none of $rounds runs did the threads meet and show what the scenario is for")
        }
        .as(assertCompletes)
    }

  /** One run. `keep` has it before the scenario lets go of what it has left hanging. */
  private def once[A](drive: Recording => Seq[(String, Any)])(keep: (Recording, Seq[(String, Any)]) => A): A = {
    val run = Recording.begin()
    try {
      val config   = drive(run)
      val problems = run.problemsSoFar
      if (problems.nonEmpty) sys.error(problems.mkString("; "))
      keep(run, config)
    } finally {
      Recording.end()
      run.releaseAll()
    }
  }

  final class NotShown(what: String) extends RuntimeException(s"the run does not show this: $what")
}

/** What the scenarios drive the code with. A thread is held with a latch or a gate; nothing here sleeps to hold one. */
trait Driver {
  def recording: Recording

  /** A daemon thread, so that a call which the code leaves hanging does not keep the JVM alive. */
  def thread(body: => Unit): Thread = {
    val t = new Thread(() =>
      try body
      catch { case e: Throwable => recording.problem(s"a thread of the scenario failed: $e") }
    )
    t.setDaemon(true)
    t.start()
    t
  }

  /** Runs the bodies on a thread each and waits for them. The last thread to arrive sets the time at which all begin,
    * and they spin until then.
    */
  def together(bodies: (() => Unit)*): Unit = {
    val arrived = new AtomicInteger
    val start   = new AtomicReference[Option[Long]](None)
    bodies
      .map { body =>
        thread {
          recording.enter()
          if (arrived.incrementAndGet() == bodies.size) start.set(Some(now() + 20000))
          while (start.get.forall(now() < _)) Thread.onSpinWait()
          body()
        }
      }
      .foreach(ended)
  }

  def ended(t: Thread): Unit = {
    t.join(20000)
    if (t.isAlive) sys.error("a thread of the scenario did not end")
  }

  def await(what: String)(latch: CountDownLatch): Unit =
    if (!latch.await(20, TimeUnit.SECONDS)) sys.error(s"never: $what")

  /** For what a library's thread does without telling anyone. */
  def until(what: String)(p: => Boolean): Unit = {
    val end = System.nanoTime() + 20000000000L
    while (!p) {
      if (System.nanoTime() > end) sys.error(s"never: $what")
      Thread.sleep(1)
    }
  }

  /** One look of the scenario itself at a cell. */
  def probe[A](event: String)(read: => A)(fields: A => Seq[(String, Any)]): Unit = {
    val a     = now()
    val value = read
    recording.put("probe", event, a, now(), fields(value): _*)
  }

  /** What the scenario is for has to be in the run. */
  def need(what: String)(shown: Boolean): Unit = if (!shown) throw new Scenario.NotShown(what)
}
