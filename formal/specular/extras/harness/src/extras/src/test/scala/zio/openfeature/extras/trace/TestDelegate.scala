package zio.openfeature.extras.trace

import dev.openfeature.sdk._
import java.util.Optional
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger
import zio.openfeature.internal.ProviderEvaluations
import Recording.now

/** How the delegate's `initialize()` behaves: the `mode` of `StartDelegate`. */
sealed abstract class Starts(val mode: String)
object Starts {
  case object Returns       extends Starts("returns")
  case object Throws        extends Starts("throws")
  case object UntilReleased extends Starts("untilReleased") // blocks until the scenario lets go
  case object UntilShutdown extends Starts("untilShutdown") // blocks until its own shutdown() is called
}

/** How the delegate's `shutdown()` behaves: the `mode` of `TeardownStart` and `ShutdownDelegateStart`. */
sealed abstract class Stops(val mode: String)
object Stops {
  case object Returns extends Stops("returns")
  case object Throws  extends Stops("throws")
  case object Blocks  extends Stops("blocks")
}

/** The provider that a `DeferredProvider` builds. It stands for a vendor's: the class under test calls it, and it
  * records when that happens.
  */
final class TestDelegate(run: Recording, starts: Starts, stops: Stops) extends FeatureProvider {
  val release             = new CountDownLatch(1)
  val started, stopping   = new CountDownLatch(1)
  private val ownShutdown = new CountDownLatch(1)
  private val shutdowns   = new AtomicInteger

  def shutdownCalls: Int = shutdowns.get

  /** When the scenario called `api.shutdown()`, whose interrupt is the only one there is. */
  @volatile var apiShutdownAt: Option[Long] = None

  /** Blocks as a vendor's call may, until the latch opens or the SDK interrupts the thread. */
  def block(latch: CountDownLatch): Unit =
    try latch.await()
    catch {
      case e: InterruptedException =>
        val t = now()
        for { asked <- apiShutdownAt; work <- Work.current }
          run.put("pool", "Interrupt", asked, t, "thread" -> work.tid)
        throw e
    }

  @scala.annotation.nowarn("msg=deprecated")
  override def getMetadata: Metadata = new Metadata { override def getName: String = "delegate" }

  override def initialize(context: EvaluationContext): Unit = {
    Work.current.foreach(_.since("StartDelegate", "mode" -> starts.mode))
    started.countDown()
    starts match {
      case Starts.Returns       => ()
      case Starts.Throws        => throw new IllegalStateException("the delegate did not start")
      case Starts.UntilReleased => block(release)
      case Starts.UntilShutdown => block(ownShutdown)
    }
  }

  override def shutdown(): Unit = {
    val calls = shutdowns.incrementAndGet()
    Work.current.foreach { w =>
      w.since(
        if (w.role == Role.Stop) "ShutdownDelegateStart" else "TeardownStart",
        "mode"  -> stops.mode,
        "calls" -> calls
      )
    }
    ownShutdown.countDown()
    stopping.countDown()
    stops match {
      case Stops.Returns => ()
      case Stops.Throws  => throw new IllegalStateException("the delegate did not stop")
      case Stops.Blocks  => block(release)
    }
  }

  private val hook = new BooleanHook {
    override def before(
      c: HookContext[java.lang.Boolean],
      hints: java.util.Map[String, Object]
    ): Optional[EvaluationContext] = {
      Work.current.foreach(_.hookRan = true)
      Optional.empty()
    }
  }
  override def getProviderHooks: java.util.List[Hook[_]] = java.util.List.of(hook)

  /** The delegate's answer is TRUE; whoever evaluates gives FALSE as the default. */
  override def getBooleanEvaluation(
    key: String,
    default: java.lang.Boolean,
    context: EvaluationContext
  ): ProviderEvaluation[java.lang.Boolean] = {
    val a = now()
    Work.current.foreach(w => run.reached(w.tid, TestDelegate.InGetter))
    val answer = ProviderEvaluations.of(java.lang.Boolean.TRUE, "STATIC")
    Work.current.foreach(_.getter = Some((a, now())))
    answer
  }

  private def notAsked = throw new UnsupportedOperationException("the scenarios evaluate a boolean flag")
  override def getStringEvaluation(k: String, d: String, c: EvaluationContext): ProviderEvaluation[String]    = notAsked
  override def getIntegerEvaluation(k: String, d: Integer, c: EvaluationContext): ProviderEvaluation[Integer] = notAsked
  override def getDoubleEvaluation(
    k: String,
    d: java.lang.Double,
    c: EvaluationContext
  ): ProviderEvaluation[java.lang.Double] =
    notAsked
  override def getObjectEvaluation(k: String, d: Value, c: EvaluationContext): ProviderEvaluation[Value] = notAsked
}

object TestDelegate {

  /** Where an evaluation can be held besides at its records, see `Recording.hold`. */
  val InGetter = "inside the delegate's getter"
}
