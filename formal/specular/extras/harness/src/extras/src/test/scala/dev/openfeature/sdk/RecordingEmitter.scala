package dev.openfeature.sdk

import dev.openfeature.sdk.internal.{AutoCloseableReentrantReadWriteLock, TriConsumer}
import java.util.concurrent.{ConcurrentHashMap, CountDownLatch}
import zio.openfeature.extras.trace.{Recording, Work}
import Recording.now

/** The delegate of a channel: an `EventProvider` whose package-private `attach` and `detach` record what the original
  * did.
  *
  * The channel's name is the one that its call was given (`Work.channel`): the class under test does not know it.
  */
final class RecordingEmitter extends EventProvider {

  /** The callback of each attachment that was asked for, with the channel it belongs to. */
  private val owners = new ConcurrentHashMap[AnyRef, String]()

  /** Whose the attachment is at this moment. */
  def holder: String = SdkInternals.cell(this, classOf[EventProvider], "attachment") match {
    case null       => "none"
    case attachment => owners.get(SdkInternals.field[AnyRef](attachment, attachment.getClass, "onEmit"))
  }

  private def calling: Work =
    Work.current.getOrElse(sys.error("the delegate was called outside a call of the scenario"))

  override private[sdk] def attach(
    onEmit: TriConsumer[EventProvider, ProviderEvent, ProviderEventDetails],
    lock: AutoCloseableReentrantReadWriteLock
  ): Unit = {
    val work = calling
    owners.put(onEmit, work.channel)
    work.reachedDelegate = true
    val a = now()
    try super.attach(onEmit, lock)
    catch {
      case e: IllegalStateException =>
        work.put("AttachTake", a, now(), "ch" -> work.channel, "result" -> "refused"); throw e
    }
    work.put("AttachTake", a, now(), "ch" -> work.channel, "result" -> "took")
  }

  override private[sdk] def detach(): Unit = {
    val work = calling
    work.reachedDelegate = true
    val a = now()
    work.put("DetachClear", work.began, a, "ch" -> work.channel, "was" -> true)
    super.detach()
    val b     = now()
    val after = holder // the channel's monitor is still held
    work.put("DetachRelease", a, b, "ch" -> work.channel, "holder" -> after)
  }

  /** From now on an event waits on the emitter's thread before it is handed to the channel, until `go` opens. */
  def holdEvents(entered: CountDownLatch, go: CountDownLatch): Unit =
    setEventProviderListener { (_: ProviderEvent, _: ProviderEventDetails) => entered.countDown(); go.await() }

  @scala.annotation.nowarn("msg=deprecated")
  override def getMetadata: Metadata = new Metadata { override def getName: String = "emitter" }

  private def notAsked = throw new UnsupportedOperationException("the channel scenarios evaluate nothing")
  override def getBooleanEvaluation(
    k: String,
    d: java.lang.Boolean,
    c: EvaluationContext
  ): ProviderEvaluation[java.lang.Boolean] =
    notAsked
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
