package dev.openfeature.sdk

import java.nio.file.{Files, Path}
import java.time.Instant
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

import scala.collection.mutable
import scala.jdk.CollectionConverters.*

/** The trace of one run of the multi-provider chain: one JSON object per line, in the format of core's `TraceProbe`,
  * which `Trace.tla` reads.
  *
  * One lock orders the run. A record takes its number and reads the state under it. A step that cannot block happens
  * under it together with its record; a call that can block has one record before it and one after it. Lock order: this
  * lock first, then the chain's own (`instrumentation-spec.md`, 3.1 and 3.2).
  */
final class ChainTrace:
  private val lines                              = mutable.ArrayBuffer.empty[String]
  private val counts                             = mutable.Map.empty[String, Int].withDefaultValue(0)
  private var state: () => Seq[(String, String)] = () => Nil

  /** From now on every record also carries `fields`, read at the moment of the record. */
  def carrying(fields: () => Seq[(String, String)]): Unit = synchronized { state = fields }

  /** Runs `step` under the run's lock. */
  def locked[A](step: => A): A = synchronized(step)

  /** Records `point`. `by` is the recording thread; `code` is the line of the chain, the SDK's `MultiProvider` or its
    * strategy that led to the record, if one of them is on the stack.
    */
  def record(point: String, arg: Any, fields: (String, Any)*): Unit =
    recordAt(Origin.current.line, point, arg, fields*)

  /** [[record]], for a line another thread stands at. */
  def recordAt(code: Option[String], point: String, arg: Any, fields: (String, Any)*): Unit = synchronized {
    val envelope = Seq("point" -> point, "arg" -> arg, "tag" -> "trace", "ts" -> Instant.now()) ++
      Seq("by" -> Thread.currentThread().getName) ++ code.map("code" -> _)
    val text = (envelope ++ fields ++ state()).map((k, v) => s""""$k":"${ChainTrace.escape(v.toString)}"""")
    lines += text.mkString(s"""{"seq":${lines.size},""", ",", "}")
    counts(point) += 1
    notifyAll()
  }

  /** Blocks until `condition` holds. It is read under the run's lock, once per record. */
  def await(what: String)(condition: => Boolean): Unit = synchronized {
    val end = System.nanoTime + ChainTrace.Patience.toNanos
    while !condition do
      val left = TimeUnit.NANOSECONDS.toMillis(end - System.nanoTime)
      if left <= 0 then throw IllegalStateException(s"waited in vain for $what")
      wait(left)
  }

  /** How many records of `point` there are. */
  def count(point: String): Int = synchronized(counts(point))

  def write(file: Path): Unit = synchronized {
    Files.createDirectories(file.getParent)
    Files.write(file, lines.asJava)
  }
end ChainTrace

object ChainTrace:
  /** How long anything in a run may take before the scenario counts as stuck. */
  val Patience: java.time.Duration = java.time.Duration.ofSeconds(10)

  private def escape(s: String): String = s.flatMap {
    case '"'          => "\\\""
    case '\\'         => "\\\\"
    case c if c < ' ' => f"\\u${c.toInt}%04x"
    case c            => c.toString
  }

/** The lines of the chain, the SDK's `MultiProvider`, its strategy and the JDK's executor a call came through,
  * innermost first.
  */
final private[sdk] class Origin(frames: List[StackWalker.StackFrame]):

  /** `file:line` of the innermost one outside the JDK. */
  def line: Option[String] =
    frames.find(_.getFileName != Origin.JdkExecutor).map(f => s"${f.getFileName}:${f.getLineNumber}")

  /** Whether the innermost one is in one of `files`. */
  def isFrom(files: String*): Boolean = frames.headOption.exists(f => files.contains(f.getFileName))

  /** Whether the call came through `file`. */
  def isThroughFile(file: String): Boolean = frames.exists(_.getFileName == file)

  /** Whether the call came through `method` of the chain. */
  def isThrough(method: String): Boolean =
    frames.exists(f => f.getFileName == Origin.Chain && f.getMethodName.contains(method))

private[sdk] object Origin:
  val Chain            = "LongAwareMultiProvider.scala"
  val SdkMultiProvider = "MultiProvider.java"
  val SdkStrategies    = Seq("FirstMatchStrategy.java", "FirstSuccessfulStrategy.java")
  val JdkExecutor      = "AbstractExecutorService.java"

  private val files  = SdkStrategies.toSet + Chain + SdkMultiProvider + JdkExecutor
  private val walker = StackWalker.getInstance()

  def current: Origin = Origin(walker.walk(_.filter(f => files(f.getFileName)).toList).asScala.toList)

/** The chain's private fields (`LongAwareMultiProvider.scala:70-75`, `:184`), which only reflection can read. */
final private[sdk] class ChainFields(chain: EventProvider):
  // The compiler puts the class's name in front of a private field that an inner class reads (`captured`).
  private def read[A](name: String): A =
    val field = chain.getClass.getDeclaredFields
      .find(f => f.getName == name || f.getName.endsWith("$$" + name))
      .getOrElse(throw new NoSuchFieldException(name))
    field.setAccessible(true)
    field.get(chain).asInstanceOf[A]

  /** The lock that guards the statuses. */
  val lock: AnyRef = read("lock")

  def isRunning: Boolean = lock.synchronized(read[Boolean]("running"))

  /** All of them at one moment. The flags of `attachedTo` change outside the lock, but every loop writes them in
    * ascending order. Read from the last to the first, they fit the order in which each thread wrote them.
    */
  @scala.annotation.nowarn("msg=deprecated")
  def state: Seq[(String, String)] = lock.synchronized {
    val statuses = read[Array[ProviderState]]("childStates")
    val attached = read[Array[AtomicBoolean]]("attachedTo")
    Seq(
      "state"    -> chain.getState.toString,
      "running"  -> read[Boolean]("running").toString,
      "shutDown" -> read[AtomicBoolean]("shutDown").get().toString
    ) ++ statuses.indices.reverse.flatMap { i =>
      Seq(s"attached${i + 1}" -> attached(i).get().toString, s"child${i + 1}" -> statuses(i).toString)
    }
  }

  /** The domain of the client whose metadata the capture hook has left for the current thread, or `none`. */
  def captured: String =
    Option(read[ThreadLocal[AnyRef]]("captured").get()).fold("none") { found =>
      found.getClass.getMethod("metadata").invoke(found).asInstanceOf[ClientMetadata].getDomain
    }
