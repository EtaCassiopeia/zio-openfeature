package zio.openfeature

import java.util.concurrent.{CountDownLatch, TimeUnit}
import java.util.concurrent.atomic.{AtomicBoolean, AtomicInteger, AtomicReference}
import java.util.concurrent.locks.LockSupport

import scala.jdk.CollectionConverters._

import zio._
import zio.test._
import zio.openfeature.internal.LongAwareMultiProvider
import dev.openfeature.sdk.{
  EvaluationContext,
  FeatureProvider,
  ImmutableContext,
  OpenFeatureAPI,
  ProviderState,
  SdkPackageChild
}

/** A chain's `shutdown()` that finds members already being shut down waits for them: what it waits for, what an
  * interrupt of it does, and the calls that must not wait.
  *
  * Shared (cross-compiled) test source dir: braces only.
  */
object MultiProviderShutdownWaitSpec extends ZIOSpecDefault {

  private val recording = new ChainRecording("shutdown-wait")

  /** Counts its calls. `onInit` and `onDown` are given the number of the call, from 1. */
  final private class Member(name: String, onInit: Int => Unit = _ => (), onDown: Int => Unit = _ => ())
      extends SdkPackageChild(name) {
    val inits = new AtomicInteger(0)
    val downs = new AtomicInteger(0)

    override def initialize(ctx: EvaluationContext, domain: String): Unit = onInit(inits.incrementAndGet())
    override def shutdown(): Unit                                         = onDown(downs.incrementAndGet())
  }

  /** A call on a thread of its own. */
  final private class Call(body: => Unit) {
    private val result = new AtomicReference[Option[Throwable]](None)
    private val flag   = new AtomicBoolean(false)
    val thread         = new Thread(() => {
      result.set(failureOf(body))
      flag.set(Thread.currentThread().isInterrupted)
    })
    thread.setDaemon(true)
    thread.start()

    /** Whether it returned, normally or not. */
    def ended(): Boolean           = { thread.join(5000); !thread.isAlive }
    def failure: Option[Throwable] = result.get()

    /** Whether its interrupt flag was set when it returned. */
    def flagged: Boolean = flag.get()
  }

  private def failureOf(body: => Unit): Option[Throwable] =
    try { body; None }
    catch { case e: Throwable => Some(e) }

  private def chainOf(members: FeatureProvider*): LongAwareMultiProvider =
    recording.chain(members: _*)

  private def init(chain: FeatureProvider): Unit = chain.initialize(new ImmutableContext())

  private def reached(latch: CountDownLatch): Boolean = latch.await(5, TimeUnit.SECONDS)

  private def hold(latch: CountDownLatch): Unit = latch.await(10, TimeUnit.SECONDS): Unit

  // Waits for `release`; an interrupt ends the wait.
  private def untilInterrupted(release: CountDownLatch, onInterrupt: () => Unit): Unit =
    try hold(release)
    catch { case _: InterruptedException => onInterrupt() }

  // Waits for `release` whatever interrupts arrive.
  private def throughInterrupts(release: CountDownLatch, onInterrupt: () => Unit): Unit =
    try hold(release)
    catch {
      case _: InterruptedException =>
        onInterrupt()
        throughInterrupts(release, onInterrupt)
    }

  private def eventually(condition: => Boolean): Boolean = {
    val deadline                      = java.lang.System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
    def loop(holds: Boolean): Boolean =
      holds || (java.lang.System.nanoTime() < deadline && { Thread.sleep(5); loop(condition) })
    loop(condition)
  }

  private def isWaiting(thread: Thread): Boolean = {
    val state = thread.getState
    state == Thread.State.WAITING || state == Thread.State.BLOCKED
  }

  // Whether the call comes to wait, rather than return.
  private def waits(call: Call): Boolean =
    eventually(!call.thread.isAlive || isWaiting(call.thread)) && call.thread.isAlive

  // Whether an interrupted thread has taken its interrupt and waits again.
  private def waitsAgain(thread: Thread): Boolean =
    eventually(!thread.isAlive || (!thread.isInterrupted && isWaiting(thread))) && thread.isAlive

  // What a thread is parked on: a latch for a call that waits for a round another call runs.
  private def parkedOn(call: Call): Option[AnyRef] = Option(LockSupport.getBlocker(call.thread))

  // Whether the call, parked on `before`, comes to park on something else rather than return.
  private def movesOn(call: Call, before: Option[AnyRef]): Boolean =
    eventually(!call.thread.isAlive || parkedOn(call).exists(now => before.forall(_ ne now))) && call.thread.isAlive

  // Whether the thread `call`'s round started for `member` comes to wait for that member's turn.
  private def waitsForTurn(call: Call, member: String): Boolean = {
    val name = s"${call.thread.getName}/multi-provider-shutdown-$member"
    eventually(
      Thread.getAllStackTraces.keySet.asScala.exists(t => t.getName == name && t.getState == Thread.State.BLOCKED)
    )
  }

  // Whether a thread that `caller`'s round started, other than the one for `beside`, waits.
  private def roundWaits(caller: String, beside: String): Boolean =
    Thread.getAllStackTraces.keySet.asScala.exists { t =>
      t.getName.startsWith(s"$caller/multi-provider-shutdown-") && !t.getName.endsWith(s"-$beside") &&
      t.getState == Thread.State.WAITING
    }

  @scala.annotation.nowarn("msg=deprecated")
  private def isReady(chain: FeatureProvider): Boolean = chain.getState == ProviderState.READY

  // `body` blocks on latches; whatever happens, `latches` are opened after it.
  private def blocking(latches: CountDownLatch*)(body: => TestResult): Task[TestResult] =
    ZIO.attemptBlocking {
      try body
      finally latches.foreach(l => (1L to l.getCount).foreach(_ => l.countDown()))
    }

  // A stuck member beside `others`, and an interrupt of a call that waits for it.
  private def interruptReaches(others: List[Member]): Task[TestResult] = {
    val entered    = new CountDownLatch(1)
    val release    = new CountDownLatch(1)
    val interrupts = new AtomicInteger(0)
    val stuck      = new Member(
      "stuck",
      onDown = _ => {
        entered.countDown()
        untilInterrupted(release, () => interrupts.incrementAndGet(): Unit)
      }
    )
    val chain = chainOf(stuck :: others: _*)
    blocking(release) {
      init(chain)
      val first   = new Call(chain.shutdown())
      val in      = reached(entered)
      val second  = new Call(chain.shutdown())
      val waiting = waits(second)
      second.thread.interrupt()
      val ended = List(second.ended(), first.ended())
      assertTrue(
        in,
        waiting,
        ended == List(true, true),
        interrupts.get() == 1,
        second.flagged,
        !first.flagged,
        first.failure.isEmpty,
        second.failure.isEmpty,
        stuck.downs.get() == 1,
        others.forall(_.downs.get() == 1)
      )
    }
  }

  // The member's first shutdown() calls that of the outermost chain `chain` builds around it, and stays inside.
  private def callsBack(chain: Member => (LongAwareMultiProvider, List[Member])): Task[TestResult] = {
    val target   = new AtomicReference[LongAwareMultiProvider]()
    val returned = new CountDownLatch(1)
    val release  = new CountDownLatch(1)
    val member   = new Member(
      "member",
      onDown = n =>
        if (n == 1) {
          target.get().shutdown()
          returned.countDown()
          hold(release)
        }
    )
    val (outermost, others) = chain(member)
    target.set(outermost)
    blocking(release) {
      init(outermost)
      val first  = new Call(outermost.shutdown())
      val back   = reached(returned)
      val inside = first.thread.isAlive
      release.countDown()
      val ended = first.ended()
      assertTrue(
        back,
        inside,
        ended,
        first.failure.isEmpty,
        member.downs.get() == 1,
        others.forall(_.downs.get() == 1)
      )
    }
  }

  /** A member whose first `initialize()` waits for `answer`, so that it comes up after a `shutdown()`. Its first
    * `shutdown()` returns at once, and `onSecond` runs in its second.
    */
  final private class Late(onSecond: () => Unit) {
    val starting  = new CountDownLatch(1)
    val answer    = new CountDownLatch(1)
    val firstDown = new CountDownLatch(1)
    val secondIn  = new CountDownLatch(1)
    val member    = new Member(
      "late",
      onInit = _ => { starting.countDown(); hold(answer) },
      onDown = n =>
        if (n == 1) firstDown.countDown()
        else {
          secondIn.countDown()
          onSecond()
        }
    )
  }

  def spec = suite("MultiProviderShutdownWaitSpec")(
    test("a call waits for the shutdown a failed initialize() makes, and a later call returns at once") {
      val entered = new CountDownLatch(1)
      val release = new CountDownLatch(1)
      val member  = new Member(
        "member",
        onInit = _ => throw new RuntimeException("did not start"),
        onDown = _ => { entered.countDown(); hold(release) }
      )
      val chain = chainOf(member)
      blocking(release) {
        val start   = new Call(init(chain))
        val in      = reached(entered)
        val call    = new Call(chain.shutdown())
        val waiting = waits(call)
        release.countDown()
        val ended = List(start.ended(), call.ended())
        val later = new Call(chain.shutdown())
        val done  = later.ended()
        assertTrue(
          in,
          waiting,
          ended == List(true, true),
          done,
          start.failure.isDefined,
          call.failure.isEmpty,
          later.failure.isEmpty,
          member.downs.get() == 1
        )
      }
    },
    test("only the call that shut the members down throws their failure") {
      val entered = new CountDownLatch(1)
      val release = new CountDownLatch(1)
      val boom    = new RuntimeException("shutdown fails")
      val member  = new Member("member", onDown = _ => { entered.countDown(); hold(release); throw boom })
      val chain   = chainOf(member)
      blocking(release) {
        init(chain)
        val first   = new Call(chain.shutdown())
        val in      = reached(entered)
        val second  = new Call(chain.shutdown())
        val waiting = waits(second)
        release.countDown()
        val ended = List(first.ended(), second.ended())
        assertTrue(
          in,
          waiting,
          ended == List(true, true),
          first.failure.exists(_ eq boom),
          second.failure.isEmpty
        )
      }
    },
    test("an interrupt of a waiting call reaches a stuck member of a chain of two") {
      interruptReaches(List(new Member("other")))
    },
    test("an interrupt of a waiting call reaches the stuck member of a chain of one") {
      interruptReaches(Nil)
    },
    test("a waiting call outlasts a member that ignores the interrupt") {
      val entered     = new CountDownLatch(1)
      val release     = new CountDownLatch(1)
      val interrupted = new CountDownLatch(1)
      val member      = new Member(
        "member",
        onDown = _ => { entered.countDown(); throughInterrupts(release, () => interrupted.countDown()) }
      )
      val chain = chainOf(member)
      blocking(release) {
        init(chain)
        val first   = new Call(chain.shutdown())
        val in      = reached(entered)
        val second  = new Call(chain.shutdown())
        val waiting = waits(second)
        second.thread.interrupt()
        val reachedMember = reached(interrupted)
        val stillWaiting  = waitsAgain(second.thread)
        release.countDown()
        val ended = List(first.ended(), second.ended())
        assertTrue(
          in,
          waiting,
          reachedMember,
          stillWaiting,
          ended == List(true, true),
          second.flagged,
          !first.flagged
        )
      }
    },
    test("two interrupted waiting calls reach a member once") {
      val entered      = new CountDownLatch(1)
      val release      = new CountDownLatch(1)
      val interrupted  = new CountDownLatch(1)
      val interrupts   = new AtomicInteger(0)
      val memberThread = new AtomicReference[Thread]()
      val member       = new Member(
        "member",
        onDown = _ => {
          memberThread.set(Thread.currentThread())
          entered.countDown()
          throughInterrupts(release, () => { interrupts.incrementAndGet(); interrupted.countDown() })
        }
      )
      val chain = chainOf(member)
      blocking(release) {
        init(chain)
        val first   = new Call(chain.shutdown())
        val in      = reached(entered)
        val others  = List(new Call(chain.shutdown()), new Call(chain.shutdown()))
        val waiting = others.map(waits)
        others.head.thread.interrupt()
        val reachedMember = reached(interrupted)
        val firstAgain    = waitsAgain(others.head.thread)
        others(1).thread.interrupt()
        val secondAgain = waitsAgain(others(1).thread)
        // A second interrupt would have been taken, and counted, before the member waits again. Its wait has a bound.
        val memberAgain = eventually {
          val thread = memberThread.get()
          !thread.isInterrupted && thread.getState == Thread.State.TIMED_WAITING
        }
        val counted = interrupts.get()
        release.countDown()
        val ended = (first :: others).map(_.ended())
        assertTrue(
          in,
          waiting == List(true, true),
          reachedMember,
          firstAgain,
          secondAgain,
          memberAgain,
          counted == 1,
          ended == List(true, true, true),
          others.map(_.flagged) == List(true, true),
          !first.flagged
        )
      }
    },
    test("an interrupted call that waits for two rounds reaches the members of both") {
      val release          = new CountDownLatch(1)
      val stuckStarting    = new CountDownLatch(1)
      val stuckIn          = new CountDownLatch(1)
      val stuckInterrupted = new CountDownLatch(1)
      val lateInterrupted  = new CountDownLatch(1)
      val late             = new Late(() => untilInterrupted(release, () => lateInterrupted.countDown()))
      val stuck            = new Member(
        "stuck",
        onInit = _ => stuckStarting.countDown(),
        onDown = n =>
          if (n == 1) {
            stuckIn.countDown()
            untilInterrupted(release, () => stuckInterrupted.countDown())
          }
      )
      val chain = chainOf(late.member, stuck)
      blocking(release, late.answer) {
        val start   = new Call(init(chain))
        val running = reached(late.starting) && reached(stuckStarting)
        val first   = new Call(chain.shutdown())
        val in      = reached(stuckIn) && reached(late.firstDown)
        late.answer.countDown()
        val started = start.ended()
        val second  = new Call(chain.shutdown())
        val inLate  = reached(late.secondIn)
        val third   = new Call(chain.shutdown())
        val waiting = waits(third)
        third.thread.interrupt()
        val reachedBoth = reached(stuckInterrupted) && reached(lateInterrupted)
        val ended       = List(first.ended(), second.ended(), third.ended())
        assertTrue(
          running,
          in,
          started,
          inLate,
          waiting,
          reachedBoth,
          ended == List(true, true, true),
          third.flagged,
          !first.flagged,
          !second.flagged
        )
      }
    },
    test("an interrupt of a call waiting for a member's turn reaches the member in the earlier round") {
      val starting    = new CountDownLatch(1)
      val answer      = new CountDownLatch(1)
      val entered     = new CountDownLatch(1)
      val release     = new CountDownLatch(1)
      val interrupted = new CountDownLatch(1)
      val member      = new Member(
        "member",
        onInit = _ => { starting.countDown(); hold(answer) },
        onDown = n =>
          if (n == 1) {
            entered.countDown()
            untilInterrupted(release, () => interrupted.countDown())
          }
      )
      val chain = chainOf(member)
      blocking(release, answer) {
        val start   = new Call(init(chain))
        val running = reached(starting)
        val first   = new Call(chain.shutdown())
        val in      = reached(entered)
        answer.countDown()
        val started = start.ended()
        val second  = new Call(chain.shutdown())
        val queued  = waitsForTurn(second, "member")
        second.thread.interrupt()
        val reachedMember = reached(interrupted)
        val ended         = List(first.ended(), second.ended())
        assertTrue(
          running,
          in,
          started,
          queued,
          reachedMember,
          ended == List(true, true),
          second.flagged,
          !first.flagged,
          member.downs.get() == 2
        )
      }
    },
    test("an interrupt of a later initialization's shutdown() reaches a member stuck in the earlier one's") {
      val entered     = new CountDownLatch(1)
      val release     = new CountDownLatch(1)
      val interrupted = new CountDownLatch(1)
      val member      = new Member(
        "member",
        onDown = n =>
          if (n == 1) {
            entered.countDown()
            untilInterrupted(release, () => interrupted.countDown())
          }
      )
      val chain = chainOf(member)
      blocking(release) {
        init(chain)
        val first = new Call(chain.shutdown())
        val in    = reached(entered)
        init(chain)
        val second = new Call(chain.shutdown())
        val queued = waitsForTurn(second, "member")
        second.thread.interrupt()
        val reachedMember = reached(interrupted)
        val ended         = List(first.ended(), second.ended())
        assertTrue(
          in,
          queued,
          reachedMember,
          ended == List(true, true),
          second.flagged,
          !first.flagged,
          member.inits.get() == 2,
          member.downs.get() == 2
        )
      }
    },
    test("the only member's shutdown() calling the chain's returns at once") {
      callsBack(member => (chainOf(member), Nil))
    },
    test("a member's shutdown() calling the chain's returns at once in a chain of two") {
      callsBack { member =>
        val other = new Member("other")
        (chainOf(member, other), List(other))
      }
    },
    test("a nested member's shutdown() calling the outer chain's returns at once") {
      callsBack { member =>
        val beside = new Member("beside")
        val other  = new Member("other")
        (chainOf(chainOf(member, beside), other), List(beside, other))
      }
    },
    test("a member that comes up while a call waits is shut down before that call returns") {
      val release       = new CountDownLatch(1)
      val releaseLate   = new CountDownLatch(1)
      val stuckStarting = new CountDownLatch(1)
      val stuckIn       = new CountDownLatch(1)
      val late          = new Late(() => hold(releaseLate))
      val stuck         = new Member(
        "stuck",
        onInit = _ => stuckStarting.countDown(),
        onDown = n => if (n == 1) { stuckIn.countDown(); hold(release) }
      )
      val chain = chainOf(late.member, stuck)
      blocking(release, releaseLate, late.answer) {
        val start   = new Call(init(chain))
        val running = reached(late.starting) && reached(stuckStarting)
        val first   = new Call(chain.shutdown())
        val in      = reached(stuckIn) && reached(late.firstDown)
        val second  = new Call(chain.shutdown())
        val waiting = waits(second)
        late.answer.countDown()
        val started = start.ended()
        release.countDown()
        val inLate       = reached(late.secondIn)
        val stillWaiting = waits(second)
        releaseLate.countDown()
        val ended = List(first.ended(), second.ended())
        assertTrue(
          running,
          in,
          waiting,
          started,
          inLate,
          stillWaiting,
          ended == List(true, true),
          late.member.downs.get() == 2
        )
      }
    },
    test("a third call waits for the second round after the first has ended") {
      val release = new CountDownLatch(1)
      val late    = new Late(() => hold(release))
      val chain   = chainOf(late.member)
      blocking(release, late.answer) {
        val start   = new Call(init(chain))
        val running = reached(late.starting)
        val first   = new Call(chain.shutdown())
        val done    = first.ended()
        late.answer.countDown()
        val started = start.ended()
        val second  = new Call(chain.shutdown())
        val inLate  = reached(late.secondIn)
        val third   = new Call(chain.shutdown())
        val waiting = waits(third)
        release.countDown()
        val ended = List(second.ended(), third.ended())
        assertTrue(running, done, started, inLate, waiting, ended == List(true, true), late.member.downs.get() == 2)
      }
    },
    test("calls waiting for the first round also wait for a second one made meanwhile") {
      val release       = new CountDownLatch(1)
      val releaseLate   = new CountDownLatch(1)
      val stuckStarting = new CountDownLatch(1)
      val stuckIn       = new CountDownLatch(1)
      val late          = new Late(() => hold(releaseLate))
      val stuck         = new Member(
        "stuck",
        onInit = _ => stuckStarting.countDown(),
        onDown = n => if (n == 1) { stuckIn.countDown(); hold(release) }
      )
      val chain = chainOf(late.member, stuck)
      blocking(release, releaseLate, late.answer) {
        val start    = new Call(init(chain))
        val running  = reached(late.starting) && reached(stuckStarting)
        val first    = new Call(chain.shutdown())
        val in       = reached(stuckIn) && reached(late.firstDown)
        val second   = new Call(chain.shutdown())
        val waiting  = waits(first) && waits(second) && eventually(parkedOn(second).isDefined)
        val firstOn  = parkedOn(first)
        val secondOn = parkedOn(second)
        late.answer.countDown()
        val started = start.ended()
        val third   = new Call(chain.shutdown())
        val inLate  = reached(late.secondIn)
        release.countDown()
        val secondStays = movesOn(second, secondOn)
        val firstStays  = movesOn(first, firstOn)
        releaseLate.countDown()
        val ended = List(first.ended(), second.ended(), third.ended())
        assertTrue(
          running,
          in,
          waiting,
          started,
          inLate,
          secondStays,
          firstStays,
          ended == List(true, true, true)
        )
      }
    },
    test("an initialize() that starts meanwhile neither holds a waiting call nor is ended by it") {
      val entered = new CountDownLatch(1)
      val release = new CountDownLatch(1)
      val again   = new CountDownLatch(1)
      val answer  = new CountDownLatch(1)
      val member  = new Member(
        "member",
        onInit = n => if (n == 2) { again.countDown(); hold(answer) },
        onDown = n => if (n == 1) { entered.countDown(); hold(release) }
      )
      val chain = chainOf(member)
      blocking(release, answer) {
        init(chain)
        val first   = new Call(chain.shutdown())
        val in      = reached(entered)
        val second  = new Call(chain.shutdown())
        val waiting = waits(second)
        val newer   = new Call(init(chain))
        val started = reached(again)
        release.countDown()
        val ended    = List(first.ended(), second.ended())
        val starting = newer.thread.isAlive
        answer.countDown()
        val done = newer.ended()
        assertTrue(
          in,
          waiting,
          started,
          ended == List(true, true),
          starting,
          done,
          newer.failure.isEmpty,
          isReady(chain),
          member.downs.get() == 1
        )
      }
    },
    test("a member that calls api.shutdown() is held for about 3 seconds, not for good") {
      val api    = OpenFeatureAPI.createIsolated()
      val took   = new AtomicReference[Option[Duration]](None)
      val member = new Member(
        "member",
        onDown = n =>
          if (n == 1) {
            val start = java.lang.System.nanoTime()
            try api.shutdown()
            finally {
              took.set(Some(Duration.fromNanos(java.lang.System.nanoTime() - start)))
              // The interrupt that ends the wait may still be pending here.
              Thread.interrupted(): Unit
            }
          }
      )
      val chain = chainOf(member)
      blocking() {
        api.setProviderAndWait(chain)
        val call = new Call(chain.shutdown())
        call.thread.join(8000)
        val ended = !call.thread.isAlive
        assertTrue(
          ended,
          call.failure.isEmpty,
          took.get().exists(d => d.toMillis >= 2500 && d.toMillis < 6000),
          member.downs.get() == 1
        )
      }
    },
    test("a nested member's shutdown() after a failed start can call the outer chain's while that one waits for it") {
      val target  = new AtomicReference[LongAwareMultiProvider]()
      val stopper = new AtomicReference[Option[String]](None)
      val entered = new CountDownLatch(1)
      val outerIn = new AtomicBoolean(false)
      val member  = new Member(
        "member",
        onInit = _ => throw new RuntimeException("did not start"),
        onDown = n =>
          if (n == 1) {
            entered.countDown()
            // The other thread's round is waiting for the nested chain, which waits for this call.
            outerIn.set(eventually(stopper.get().exists(roundWaits(_, "beside"))))
            target.get().shutdown()
          }
      )
      val outer = chainOf(chainOf(member), new Member("beside"))
      target.set(outer)
      // Every thread here is bounded or a daemon: a deadlock between the two calls fails the test by these bounds.
      blocking() {
        val start = new Call(init(outer))
        val in    = reached(entered)
        val call  = new Call({
          stopper.set(Some(Thread.currentThread().getName))
          outer.shutdown()
        })
        val ended  = List(start.ended(), call.ended())
        val waited = outerIn.get()
        val downs  = member.downs.get()
        assertTrue(
          in,
          waited,
          ended == List(true, true),
          start.failure.isDefined,
          call.failure.isEmpty,
          downs == 1
        )
      }
    },
    test("the outer chain's shutdown() waits for a nested chain that failed to start again on its own") {
      val entered = new CountDownLatch(1)
      val release = new CountDownLatch(1)
      val down    = new AtomicBoolean(false)
      val after   = new AtomicBoolean(false)
      val member  = new Member(
        "member",
        onInit = n => if (n == 2) throw new RuntimeException("did not start again"),
        onDown = n => if (n == 2) { entered.countDown(); hold(release); down.set(true) }
      )
      val inner = chainOf(member)
      val outer = chainOf(inner, new Member("beside"))
      blocking(release) {
        init(outer)
        outer.shutdown()
        val start   = new Call(init(inner))
        val in      = reached(entered)
        val call    = new Call({ outer.shutdown(); after.set(down.get()) })
        val waiting = waits(call)
        release.countDown()
        val ended     = List(start.ended(), call.ended())
        val afterDown = after.get()
        val downs     = member.downs.get()
        assertTrue(
          in,
          waiting,
          ended == List(true, true),
          afterDown,
          start.failure.isDefined,
          call.failure.isEmpty,
          downs == 2
        )
      }
    }
  ) @@ TestAspect.withLiveClock @@ TestAspect.timeout(60.seconds) @@ recording.written
}
