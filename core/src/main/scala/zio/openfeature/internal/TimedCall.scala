package zio.openfeature.internal

import java.util.concurrent.atomic.{AtomicInteger, AtomicReference}
import java.util.function.UnaryOperator

/** One timed provider call, as its fiber and its caller see it, for the abandoned-call cap. `abandoned` counts the
  * calls still running for a caller that gave up.
  *
  * The caller giving up is one atomic change of state. The count follows it in a second step, so a call that ends in
  * between takes itself off before it was added: the count reads one too low for that instant and then settles.
  *
  * `onAbandon` is the change the caller makes; tests replace it to move the call while the caller is deciding.
  */
final private[openfeature] class TimedCall(
  abandoned: AtomicInteger,
  onAbandon: UnaryOperator[TimedCall.State] = TimedCall.onAbandon
) {
  import TimedCall.State

  private val state = new AtomicReference[State](State.NotStarted)

  /** False once the caller has given up: the provider must not be called. */
  def start(): Boolean = state.compareAndSet(State.NotStarted, State.Running)

  /** The caller gives up; a second call changes nothing. */
  def abandon(): Unit =
    if (state.getAndUpdate(onAbandon) == State.Running) abandoned.incrementAndGet(): Unit

  /** The call's fiber is done, whether or not it started the call. */
  def end(): Unit =
    if (!state.compareAndSet(State.Running, State.Done) && state.get() == State.Abandoned)
      abandoned.decrementAndGet(): Unit
}

private[openfeature] object TimedCall {

  sealed trait State

  object State {
    case object NotStarted extends State
    case object Running    extends State
    case object Done       extends State
    case object Abandoned  extends State
    case object Skipped    extends State
  }

  val onAbandon: UnaryOperator[State] = (state: State) =>
    state match {
      case State.NotStarted => State.Skipped
      case State.Running    => State.Abandoned
      case other            => other
    }
}
