package zio.openfeature.internal

import zio.test._

import java.util.concurrent.atomic.{AtomicBoolean, AtomicInteger, AtomicReference}
import java.util.function.UnaryOperator

/** The abandoned-call count of one timed call, for every order of the call's two moves (`start`, `end`) around the
  * caller giving up, the middle of the caller's step included. Everything runs on one thread: the function the caller's
  * step applies to the state is replaced by one that makes the call's moves right there.
  */
object TimedCallSpec extends ZIOSpecDefault {

  sealed private trait Phase
  private case object Before extends Phase
  private case object During extends Phase
  private case object After  extends Phase

  /** `counted` is the count once the caller has given up, `atEnd` the count once the call has also ended and the caller
    * has given up a second time, `inside` the moves that ran in the middle of the caller's step.
    */
  final private case class Observed(started: Boolean, counted: Int, atEnd: Int, inside: List[String])

  private def observe(startAt: Phase, endAt: Phase): Observed = {
    val abandoned = new AtomicInteger(0)
    val started   = new AtomicBoolean(false)
    val inside    = new AtomicReference[List[String]](Nil)
    // The step's function runs again when the state moved under it; the call moves only the first time.
    val pending = new AtomicBoolean(true)

    lazy val call: TimedCall = {
      val moving: UnaryOperator[TimedCall.State] = (state: TimedCall.State) => {
        if (pending.compareAndSet(true, false)) moves(During)
        TimedCall.onAbandon.apply(state)
      }
      new TimedCall(abandoned, moving)
    }

    def moves(phase: Phase): Unit = {
      if (startAt == phase) {
        if (phase == During) inside.updateAndGet(_ :+ "start")
        started.set(call.start())
      }
      if (endAt == phase) {
        if (phase == During) inside.updateAndGet(_ :+ "end")
        call.end()
      }
    }

    moves(Before)
    call.abandon()
    val counted = abandoned.get()
    moves(After)
    call.abandon()
    Observed(started.get(), counted, abandoned.get(), inside.get())
  }

  def spec = suite("TimedCallSpec")(
    test("a call that starts and ends before the caller gives up is not counted") {
      assertTrue(observe(Before, Before) == Observed(started = true, counted = 0, atEnd = 0, inside = Nil))
    },
    test("a call that ends while the caller is giving up is not counted") {
      assertTrue(observe(Before, During) == Observed(started = true, counted = 0, atEnd = 0, inside = List("end")))
    },
    test("a call still running once the caller has given up is counted until it ends") {
      assertTrue(observe(Before, After) == Observed(started = true, counted = 1, atEnd = 0, inside = Nil))
    },
    test("a call that starts and ends while the caller is giving up is not counted") {
      assertTrue(
        observe(During, During) == Observed(started = true, counted = 0, atEnd = 0, inside = List("start", "end"))
      )
    },
    test("a call that starts while the caller is giving up is counted until it ends") {
      assertTrue(observe(During, After) == Observed(started = true, counted = 1, atEnd = 0, inside = List("start")))
    },
    test("a call the caller gave up on before it started is skipped and not counted") {
      assertTrue(observe(After, After) == Observed(started = false, counted = 0, atEnd = 0, inside = Nil))
    },
    test("start() is true on a fresh call and false once the caller has given up") {
      val fresh     = new TimedCall(new AtomicInteger(0))
      val abandoned = new TimedCall(new AtomicInteger(0))
      abandoned.abandon()
      assertTrue(fresh.start(), !abandoned.start())
    }
  )
}
