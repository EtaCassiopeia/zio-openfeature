package dev.openfeature.sdk

import java.util.concurrent.{CountDownLatch, TimeUnit}
import java.util.concurrent.atomic.{AtomicInteger, AtomicReference}

/** A provider whose next event of a type a test can hold on its way to whoever was attached when it was reported, and
  * which runs code when it is detached. It lives in the SDK's package for the package-private `detach` and listener.
  * Its `shutdown()` leaves its emitter running, so it can still report afterwards.
  */
class HeldEventProvider extends EventProvider {
  import HeldEventProvider.Held

  @volatile var onInitialize: () => Unit = () => ()
  @volatile var onDetach: () => Unit     = () => ()

  // What the boolean flag reads.
  @volatile var flag: Boolean = false

  val calls = new AtomicInteger(0)

  private val next = new AtomicReference[Held](null)

  setEventProviderListener { (event, _) =>
    val held = next.get()
    if (held != null && held.event == event && next.compareAndSet(held, null)) held.park()
  }

  def holdNext(event: ProviderEvent): Held = {
    val held = new Held(event)
    next.set(held)
    held
  }

  def report(event: ProviderEvent): Awaitable = report(event, ProviderEventDetails.builder().build())

  def report(event: ProviderEvent, details: ProviderEventDetails): Awaitable = emit(event, details)

  override private[sdk] def detach(): Unit = {
    super.detach()
    onDetach()
  }

  @scala.annotation.nowarn("msg=deprecated")
  override def getMetadata: Metadata = new Metadata { override def getName: String = "held-events" }

  override def initialize(ctx: EvaluationContext): Unit = onInitialize()

  override def shutdown(): Unit = ()

  override def getBooleanEvaluation(k: String, d: java.lang.Boolean, c: EvaluationContext) = {
    calls.incrementAndGet(): Unit
    new ProviderEvaluation[java.lang.Boolean](java.lang.Boolean.valueOf(flag), null, "STATIC", null, null, null)
  }
  override def getStringEvaluation(k: String, d: String, c: EvaluationContext) =
    new ProviderEvaluation[String](d, null, "DEFAULT", null, null, null)
  override def getIntegerEvaluation(k: String, d: java.lang.Integer, c: EvaluationContext) =
    new ProviderEvaluation[java.lang.Integer](d, null, "DEFAULT", null, null, null)
  override def getDoubleEvaluation(k: String, d: java.lang.Double, c: EvaluationContext) =
    new ProviderEvaluation[java.lang.Double](d, null, "DEFAULT", null, null, null)
  override def getObjectEvaluation(k: String, d: Value, c: EvaluationContext) =
    new ProviderEvaluation[Value](d, null, "DEFAULT", null, null, null)
}

object HeldEventProvider {

  final class Held(val event: ProviderEvent) {
    private val reached  = new CountDownLatch(1)
    private val released = new CountDownLatch(1)

    private[sdk] def park(): Unit = {
      reached.countDown()
      val _ = released.await(10, TimeUnit.SECONDS)
    }

    def awaitReached(): Boolean = reached.await(5, TimeUnit.SECONDS)
    def release(): Unit         = released.countDown()
  }
}
