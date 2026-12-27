package dev.openfeature.sdk

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicReference

import dev.openfeature.sdk.exceptions.FlagNotFoundError
import dev.openfeature.sdk.internal.{AutoCloseableReentrantReadWriteLock, TriConsumer}
import zio.*
import zio.openfeature.testkit.{FaultyProvider, TestFeatureProvider}

import scala.collection.mutable

/** The moments of a member at which a scenario can hold it, or do something else. */
enum Moment:
  /** Its `initialize()` has been entered. */
  case Initializing

  /** Its `initialize()` is over, but has not told the SDK yet. */
  case Initialized

  /** Its `initialize()` is about to end with an exception. */
  case Failing

  /** Its `shutdown()` has been entered. */
  case ShuttingDown

  /** The chain asks for its event channel. */
  case Attaching

  /** The chain has its event channel, and has not recorded that yet (:96-100). */
  case Attached

  /** The chain has unrecorded it, and still holds its channel (:148). */
  case Detaching

  /** Its `n`th event is about to reach the chain's callback. */
  case Handling(n: Int)

  /** Its getter has been entered for the evaluation named. */
  case Asked(evaluation: String)

/** What a member's getter does. */
enum Answer:
  case Value, NotFound, NotFoundThrown, Error, Thrown

/** A member of the chain whose calls are recorded. The scripts of `faulty` decide how a call goes; behind it stands a
  * [[TestFeatureProvider]], whose own status says whether the member is up.
  */
sealed trait Member(val id: Int, run: ChainRun, val faulty: FaultyProvider[Inner], ignoresInterrupt: Boolean)
    extends FeatureProvider:
  private val actions = new ConcurrentHashMap[Moment, () => Unit]

  /** Does `action` whenever this member comes to `moment`, on the thread that brings it there. */
  def at(moment: Moment)(action: => Unit): UIO[Unit] = ZIO.succeed(actions.put(moment, () => action)).unit

  protected def reach(moment: Moment): Unit = Option(actions.get(moment)).foreach(_())

  /** What this member's getter does in the evaluations named. In any other it answers `FLAG_NOT_FOUND`. */
  def answers(scripted: (String, Answer)*): UIO[Unit] =
    ZIO.foreachDiscard(scripted)((evaluation, answer) => faulty.delegate.answer(evaluation, answer))

  /** Waits until its `initialize()` has ended well. */
  def isUp: Task[Unit] = run.awaiting(s"member $id to be up")(faulty.delegate.isUp)

  /** What the trace says about this member in every record. */
  private[sdk] def state: Seq[(String, String)] = Seq(s"up$id" -> faulty.delegate.isUp.toString)

  /** What the trace's header says about it. */
  private[sdk] def setting: Seq[(String, String)]

  final override def initialize(ctx: EvaluationContext): Unit = initialize(ctx, null)

  final override def initialize(ctx: EvaluationContext, domain: String): Unit =
    run.trace.record("MemberInitEnter", id)
    reach(Moment.Initializing)
    val call = new InterruptibleCall(() => run.stepping(_.cancelling(id)))
    faulty.delegate.starting.set(call)
    try call.run(persistent = ignoresInterrupt)(faulty.initialize(ctx, domain))
    catch
      case e: Throwable =>
        reach(Moment.Failing)
        run.trace.record(if call.isInterrupted then "CancelledInitThrow" else "MemberInitThrow", id)
        throw new InitFailure(run, id, e)
    finally faulty.delegate.starting.remove()
    reach(Moment.Initialized)

  final override def shutdown(): Unit =
    val caller = ChainSteps.caller
    run.stepping { steps =>
      steps.memberShutDown()
      run.trace.record("MemberShutEnter", id, "caller" -> caller)
    }
    reach(Moment.ShuttingDown)
    val call = new InterruptibleCall(() => run.stepping(_.interrupting(caller)))
    try call.run(persistent = ignoresInterrupt)(faulty.shutdown())
    catch
      case e: Throwable =>
        faulty.delegate.goDown("MemberShutThrow")
        throw new ShutdownFailure(id, e)

  /** What `getMetadata` answers. */
  @scala.annotation.nowarn("msg=deprecated")
  protected def metadata: Metadata = () => s"member-$id"

  @scala.annotation.nowarn("msg=deprecated")
  final override def getMetadata: Metadata =
    run.named(id)
    metadata

  final override def getProviderHooks: java.util.List[Hook[?]] = run.memberHooks

  final override def getLongEvaluation(key: String, default: java.lang.Long, ctx: EvaluationContext) =
    run.asked(this, key) {
      reach(Moment.Asked(key))
      faulty.getLongEvaluation(key, default, ctx)
    }

  final override def getBooleanEvaluation(key: String, default: java.lang.Boolean, ctx: EvaluationContext) =
    faulty.getBooleanEvaluation(key, default, ctx)
  final override def getStringEvaluation(key: String, default: String, ctx: EvaluationContext) =
    faulty.getStringEvaluation(key, default, ctx)
  final override def getIntegerEvaluation(key: String, default: java.lang.Integer, ctx: EvaluationContext) =
    faulty.getIntegerEvaluation(key, default, ctx)
  final override def getDoubleEvaluation(key: String, default: java.lang.Double, ctx: EvaluationContext) =
    faulty.getDoubleEvaluation(key, default, ctx)
  final override def getObjectEvaluation(key: String, default: Value, ctx: EvaluationContext) =
    faulty.getObjectEvaluation(key, default, ctx)
end Member

/** A member that sends events. The chain attaches to it and not to `faulty`, so it sends them itself. */
final class EventMember private[sdk] (
  position: Int,
  run: ChainRun,
  provider: FaultyProvider[Inner],
  ignoresInterrupt: Boolean,
  nameless: Boolean
) extends EventProvider,
      Member(position, run, provider, ignoresInterrupt):
  private val sent                        = mutable.ArrayBuffer.empty[Sent]
  @volatile private var fromChain: AnyRef = new Object // the callback the chain has passed to `attach`

  /** Who holds the event channel, which is the SDK's private field `attachment` (`EventProvider.java:48`). */
  private def holder: String =
    val attachment = classOf[EventProvider].getDeclaredField("attachment")
    attachment.setAccessible(true)
    Option(attachment.get(this).asInstanceOf[AtomicReference[AnyRef]].get()).fold("free") { held =>
      val onEmit = held.getClass.getDeclaredField("onEmit")
      onEmit.setAccessible(true)
      if onEmit.get(held) eq fromChain then "chain" else "other"
    }

  override private[sdk] def state   = super.state :+ s"holder$id" -> holder
  override private[sdk] def setting =
    Seq("member" -> id.toString, "kind" -> "events", "holder" -> holder) :+
      "attach" -> (if nameless && holder == "other" then "throws" else "returns")

  @scala.annotation.nowarn("msg=deprecated")
  override protected def metadata: Metadata = if nameless then null else super.metadata

  /** Something other than the chain takes the event channel. */
  def holdElsewhere: UIO[Unit] =
    ZIO.succeed(super.attach((_, _, _) => (), new AutoCloseableReentrantReadWriteLock()))

  /** Whatever [[holdElsewhere]] stands for lets the channel go. */
  def releaseElsewhere: UIO[Unit] = ZIO.succeed(run.trace.locked {
    super.detach()
    run.trace.record("OtherRelease", id)
  })

  override private[sdk] def attach(
    onEmit: TriConsumer[EventProvider, ProviderEvent, ProviderEventDetails],
    lock: AutoCloseableReentrantReadWriteLock
  ): Unit =
    run.stepping(_.attaching(id))
    reach(Moment.Attaching)
    run.stepping { steps =>
      val recording: TriConsumer[EventProvider, ProviderEvent, ProviderEventDetails] =
        (provider, event, details) => handle(details)(onEmit.accept(provider, event, details))
      try super.attach(recording, lock)
      catch
        case e: IllegalStateException =>
          run.trace.record("InitAttachHeld", id)
          throw e
        case e: NullPointerException =>
          steps.attachThrew()
          run.trace.record("InitAttachThrow", id)
          throw e
      fromChain = recording
      steps.attached(id)
      run.trace.record("InitAttach", id)
    }
    reach(Moment.Attached)

  override private[sdk] def detach(): Unit =
    run.stepping(_.detaching(id))
    reach(Moment.Detaching)
    run.stepping { steps =>
      super.detach()
      steps.detached(id)
    }

  /** Hands an event to the chain's callback, on this member's emitter thread. */
  private def handle(details: ProviderEventDetails)(callback: => Unit): Unit =
    val event = run.trace.locked(sent(details.getMessage.split("#")(1).toInt - 1))
    reach(Moment.Handling(event.n))
    run.handling(event)(callback)

  /** Sends an event. `emit` only submits a task, so the event and its record are one step. */
  def emits(kind: Kind): UIO[Emission] = ZIO.succeed(run.trace.locked {
    val event = Sent(id, sent.size + 1, kind)
    sent += event
    run.trace.record("MemberEmit", id, "kind" -> kind.name, "n" -> event.n)
    val message = s"$id#${event.n}"
    val details = kind.code match
      case Some(code) => ProviderEventDetails.builder().message(message).errorCode(code).build()
      case None       => ProviderEventDetails.builder().message(message).build()
    new Emission(event, emit(kind.event, details), run)
  })

  /** Sends an event and waits until the chain has handled it. */
  def sends(kind: Kind): Task[Unit] = emits(kind).flatMap(_.handled)
end EventMember

/** An event that is on its way. */
final class Emission private[sdk] (event: Sent, awaitable: Awaitable, run: ChainRun):
  /** Waits until the chain's callback for it has ended. */
  def handled: Task[Unit] = ZIO.attemptBlocking {
    awaitable.await()
    run.trace.record("EmitHandled", event.member, "n" -> event.n)
  }

/** A member that is not an `EventProvider`. */
final class SilentMember private[sdk] (position: Int, run: ChainRun, provider: FaultyProvider[Inner])
    extends Member(position, run, provider, ignoresInterrupt = false):
  private[sdk] def setting =
    Seq("member" -> id.toString, "kind" -> "silent", "holder" -> "free", "attach" -> "returns")

/** What a member's calls reach once its [[FaultyProvider]] lets them through. A change of the provider's own status is
  * one step with the record of the call that makes it.
  */
final private[sdk] class Inner(id: Int, run: ChainRun, provider: TestFeatureProvider) extends FeatureProvider:
  private val thrown = new ConcurrentHashMap[String, () => RuntimeException]

  /** The call of `initialize()` the current thread is in. */
  val starting = new ThreadLocal[InterruptibleCall]

  def isUp: Boolean = provider.getState == ProviderState.READY

  override def initialize(ctx: EvaluationContext, domain: String): Unit = run.trace.locked {
    provider.initialize(ctx, domain)
    run.trace.record(if starting.get().isInterrupted then "CancelledInitReturn" else "MemberInitReturn", id)
  }

  override def shutdown(): Unit = goDown("MemberShutReturn")

  /** Shuts the provider down and records how the member's call of `shutdown()` ends. */
  def goDown(point: String): Unit = run.trace.locked {
    provider.shutdown()
    run.trace.record(point, id, "caller" -> ChainSteps.caller)
  }

  def answer(evaluation: String, answer: Answer): UIO[Unit] = answer match
    case Answer.Value          => provider.setFlag(evaluation, id.toLong)
    case Answer.NotFound       => provider.removeFlag(evaluation)
    case Answer.Error          => provider.setFlag(evaluation, "not a number")
    case Answer.NotFoundThrown => throwing(evaluation)(new FlagNotFoundError(s"member $id"))
    case Answer.Thrown         => throwing(evaluation)(new RuntimeException(s"member $id"))

  private def throwing(evaluation: String)(e: => RuntimeException): UIO[Unit] =
    ZIO.succeed(thrown.put(evaluation, () => e)).unit

  override def getLongEvaluation(key: String, default: java.lang.Long, ctx: EvaluationContext) =
    Option(thrown.get(key)).foreach(e => throw e())
    provider.getLongEvaluation(key, default, ctx)

  @scala.annotation.nowarn("msg=deprecated")
  override def getMetadata: Metadata = provider.getMetadata
  override def getBooleanEvaluation(key: String, default: java.lang.Boolean, ctx: EvaluationContext) =
    provider.getBooleanEvaluation(key, default, ctx)
  override def getStringEvaluation(key: String, default: String, ctx: EvaluationContext) =
    provider.getStringEvaluation(key, default, ctx)
  override def getIntegerEvaluation(key: String, default: java.lang.Integer, ctx: EvaluationContext) =
    provider.getIntegerEvaluation(key, default, ctx)
  override def getDoubleEvaluation(key: String, default: java.lang.Double, ctx: EvaluationContext) =
    provider.getDoubleEvaluation(key, default, ctx)
  override def getObjectEvaluation(key: String, default: Value, ctx: EvaluationContext) =
    provider.getObjectEvaluation(key, default, ctx)
end Inner

/** What a member's `initialize()` ends with when it fails. The JDK asks for its text where the SDK finds it
  * (`MultiProvider.java:157`), which shows that the SDK has.
  */
final private[sdk] class InitFailure(run: ChainRun, member: Int, cause: Throwable)
    extends RuntimeException(s"member $member", cause):
  override def toString: String =
    run.stepping(_.failureRead())
    super.toString

/** What a member's `shutdown()` ends with when it fails. */
final private[sdk] class ShutdownFailure(val member: Int, cause: Throwable)
    extends RuntimeException(s"member $member", cause)
