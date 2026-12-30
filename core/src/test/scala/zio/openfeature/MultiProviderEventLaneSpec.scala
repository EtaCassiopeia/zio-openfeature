package zio.openfeature

import java.util.concurrent.{ConcurrentLinkedQueue, CountDownLatch, CyclicBarrier, Executors, Semaphore, TimeUnit}
import java.util.concurrent.atomic.{AtomicBoolean, AtomicInteger, AtomicLong, AtomicReference}

import scala.jdk.CollectionConverters._

import zio._
import zio.test._
import zio.openfeature.internal.LongAwareMultiProvider
import dev.openfeature.sdk.{
  EventProviderAccess,
  FeatureProvider,
  ImmutableContext,
  ProviderEvent => OFProviderEvent,
  ProviderEventDetails,
  ProviderState,
  RecordingChild,
  SdkPackageChild
}

/** A chain sends its events one at a time, on a lane per initialization, and every call that ends or starts one waits
  * for the event on its way to the owner, up to 3 seconds.
  *
  * Shared (cross-compiled) test source dir: braces only.
  */
object MultiProviderEventLaneSpec extends ZIOSpecDefault {

  private val recording = new ChainRecording("event-lane")

  import OFProviderEvent.{
    PROVIDER_CONFIGURATION_CHANGED => Changed,
    PROVIDER_ERROR => Errored,
    PROVIDER_READY => Ready,
    PROVIDER_STALE => Stale
  }

  // The lane gives the event on its way 3 s; the slack is for the clock's grain.
  private val stuckAtLeast = 2900L

  /** A call on a thread of its own. */
  final private class Call(body: => Unit) {
    private val result = new AtomicReference[Option[Throwable]](None)
    val thread         = new Thread(() => result.set(failureOf(body)))
    thread.setDaemon(true)
    thread.start()

    /** Whether it returned, normally or not. */
    def ended(): Boolean           = { thread.join(10000); !thread.isAlive }
    def failure: Option[Throwable] = result.get()

    /** Whether it is waiting for a lane to finish. */
    def closingLane(): Boolean =
      thread.getStackTrace.exists(f => f.getClassName.endsWith("OrderedEmitter") && f.getMethodName == "close")

    /** Whether it is waiting for another call that is closing lanes. */
    def behindAnotherClose(): Boolean =
      thread.getState == Thread.State.BLOCKED &&
        thread.getStackTrace.exists(_.getMethodName.contains("closeRetiredLanes"))
  }

  /** The chain's owner. `onFirst` runs in the callback of the first event it receives, before that one is recorded. */
  final private class Owner(chain: FeatureProvider, onFirst: () => Unit) {
    val holding       = new CountDownLatch(1)
    private val first = new AtomicBoolean(true)
    private val seen  = new ConcurrentLinkedQueue[OFProviderEvent]()

    recording.attach(
      chain,
      (event, _) => {
        if (first.compareAndSet(true, false)) {
          holding.countDown()
          onFirst()
        }
        seen.add(event)
        ()
      }
    )

    def received: List[OFProviderEvent] = seen.asScala.toList
  }

  private def holdingOwner(chain: FeatureProvider, release: CountDownLatch): Owner =
    new Owner(chain, () => release.await(10, TimeUnit.SECONDS): Unit)

  private def failureOf(body: => Unit): Option[Throwable] =
    try { body; None }
    catch { case e: Throwable => Some(e) }

  private def chainOf(members: FeatureProvider*): LongAwareMultiProvider =
    recording.chain(members: _*)

  // Not recorded: an owner stuck past the lane's bound or one that calls the chain back, an event delivered through a
  // released callback, and thousands of rounds are not runs the model check can take.
  private def unrecorded(members: FeatureProvider*): LongAwareMultiProvider =
    new LongAwareMultiProvider(members.toList.asJava, MultiProviderStrategy.FirstMatch)

  private def init(chain: FeatureProvider): Unit = chain.initialize(new ImmutableContext())

  // Returns once the chain has taken the event, which does not wait for the chain's owner.
  private def send(member: SdkPackageChild, event: OFProviderEvent): Unit =
    member.emit(event, ProviderEventDetails.builder().build()).await()

  private def reached(latch: CountDownLatch): Boolean = latch.await(10, TimeUnit.SECONDS)

  private def eventually(millis: Long)(condition: => Boolean): Boolean = {
    val deadline        = java.lang.System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(millis)
    def poll(): Boolean =
      condition || (java.lang.System.nanoTime() < deadline && { Thread.sleep(2); poll() })
    poll()
  }

  private def millisSince(start: Long): Long =
    TimeUnit.NANOSECONDS.toMillis(java.lang.System.nanoTime() - start)

  private def millisOf(call: => Unit): Long = {
    val start = java.lang.System.nanoTime()
    call
    millisSince(start)
  }

  @scala.annotation.nowarn("msg=deprecated")
  private def stateOf(chain: FeatureProvider): ProviderState = chain.getState

  // `body` blocks on latches; whatever happens, `latches` are opened after it.
  private def blocking(latches: CountDownLatch*)(body: => TestResult): Task[TestResult] =
    ZIO.attemptBlocking {
      try body
      finally latches.foreach(l => (1L to l.getCount).foreach(_ => l.countDown()))
    }

  // The owner holds a STALE, with `queued` behind it, while `ends` runs on a thread of its own. It is let go once that
  // call is waiting for the lane. The last value is what the owner had received when `ends` returned.
  private def endedWhileHeld(
    queued: List[OFProviderEvent],
    ends: LongAwareMultiProvider => Unit
  )(check: (SdkPackageChild, Owner, List[OFProviderEvent]) => TestResult): Task[TestResult] = {
    val release = new CountDownLatch(1)
    val member  = new SdkPackageChild("member")
    val chain   = chainOf(member)
    blocking(release) {
      val owner = holdingOwner(chain, release)
      init(chain)
      send(member, Stale)
      val held = reached(owner.holding)
      queued.foreach(send(member, _))
      val atReturn = new AtomicReference[List[OFProviderEvent]](Nil)
      val call     = new Call({
        ends(chain)
        atReturn.set(owner.received)
      })
      val waited = eventually(2000)(call.closingLane())
      release.countDown()
      val ended  = call.ended()
      val failed = call.failure
      assertTrue(held, waited, ended, failed.isEmpty) && check(member, owner, atReturn.get())
    }
  }

  // Two members report at once, round after round, each moving the chain's status. A configuration change sent after
  // both were taken is behind them on the lane, so its arrival means the owner has everything.
  private def contended(rounds: Int): Task[TestResult] = {
    val left    = new SdkPackageChild("left")
    val right   = new SdkPackageChild("right")
    val chain   = unrecorded(left, right)
    val drained = new Semaphore(0)
    val status  = new AtomicReference[OFProviderEvent](Ready)
    ZIO.attemptBlocking {
      EventProviderAccess.attach(
        chain,
        (event, _) => if (event == Changed) drained.release() else status.set(event)
      )
      init(chain)
      val pool                                                                = Executors.newFixedThreadPool(2)
      val barrier                                                             = new CyclicBarrier(2)
      def released(member: SdkPackageChild, event: OFProviderEvent): Runnable = () => {
        barrier.await(10, TimeUnit.SECONDS)
        send(member, event)
      }
      try {
        // (round, all delivered, the owner's last status, the chain's) of every round that ended with them apart.
        val wrong = (1 to rounds).iterator.flatMap { i =>
          val calls =
            if (i % 2 == 1) List(released(left, Errored), released(right, Stale))
            else List(released(left, Ready), released(right, Ready))
          calls.map(c => pool.submit(c)).foreach(_.get(10, TimeUnit.SECONDS))
          send(left, Changed)
          val all      = drained.tryAcquire(5, TimeUnit.SECONDS)
          val expected = if (i % 2 == 1) ProviderState.ERROR else ProviderState.READY
          val last     = status.get()
          val state    = stateOf(chain)
          val agrees   = last == (if (i % 2 == 1) Errored else Ready)
          if (all && agrees && state == expected) None else Some((i, all, last, state))
        }
        // Runs the rounds here: the pool and the chain are shut down before an assertion's arguments are evaluated.
        val firstWrong = wrong.take(1).toList
        assertTrue(firstWrong == Nil)
      } finally {
        pool.shutdownNow()
        chain.shutdown()
      }
    }
  }

  // The owner calls `call` on the chain from the callback of the chain's first event.
  private def fromTheCallback(
    call: LongAwareMultiProvider => Unit
  )(check: (LongAwareMultiProvider, SdkPackageChild, Owner) => TestResult): Task[TestResult] = {
    val member  = new SdkPackageChild("member")
    val chain   = unrecorded(member)
    val done    = new CountDownLatch(1)
    val failure = new AtomicReference[Option[Throwable]](None)
    blocking() {
      val owner = new Owner(
        chain,
        () => {
          failure.set(failureOf(call(chain)))
          done.countDown()
        }
      )
      init(chain)
      send(member, Stale)
      val returned = reached(done)
      val failed   = failure.get()
      assertTrue(returned, failed.isEmpty) && check(chain, member, owner)
    }
  }

  // Two initializations with `between` them, then a configuration change reported over the first one's attachment. A
  // STALE over the second's is behind it on the lane, so its arrival means the owner has everything.
  private def reportedOverTheFirstAttachment(
    between: LongAwareMultiProvider => Unit
  ): (Boolean, List[OFProviderEvent]) = {
    val member = new RecordingChild("member")
    val chain  = unrecorded(member)
    val owner  = new Owner(chain, () => ())
    init(chain)
    between(chain)
    init(chain)
    member.deliver(1, Changed, "changed")
    member.deliver(2, Stale, "stale")
    val arrived  = eventually(5000)(owner.received.contains(Stale))
    val received = owner.received
    chain.shutdown()
    (arrived, received)
  }

  // Runs `body` on a thread of `group`. A new thread joins its creator's group, so every thread the providers made in
  // `body` start, their lanes' included, is in that group too.
  private def within[A](group: ThreadGroup)(body: => A): Option[A] = {
    val result        = new AtomicReference[Option[A]](None)
    val run: Runnable = () => result.set(Some(body))
    val thread        = new Thread(group, run)
    thread.setDaemon(true)
    thread.start()
    thread.join(10000)
    result.get()
  }

  private def lanesIn(group: ThreadGroup): Set[Thread] =
    Thread.getAllStackTraces.keySet.asScala.toSet
      .filter(t => (t.getThreadGroup eq group) && t.getName == "zio-openfeature-emitter")

  def spec = suite("MultiProviderEventLaneSpec")(
    test("initialize() again delivers a queued configuration change before it returns and drops a queued status") {
      endedWhileHeld(List(Changed, Errored), init(_)) { (member, owner, atReturn) =>
        send(member, Stale)
        val next     = eventually(5000)(owner.received.size >= 3)
        val received = owner.received
        assertTrue(atReturn == List(Stale, Changed), next, received == List(Stale, Changed, Stale))
      }
    },
    test("shutdown() drops a queued configuration change and a queued status") {
      endedWhileHeld(List(Changed, Errored), _.shutdown()) { (_, owner, atReturn) =>
        val received = owner.received
        assertTrue(atReturn == List(Stale), received == List(Stale))
      }
    },
    test("with two members reporting at once the last status the owner receives is the chain's") {
      contended(1500)
    },
    test("a stuck owner holds shutdown() up for 3 s and the members' shutdown() not at all") {
      val release = new CountDownLatch(1)
      val down    = new AtomicLong(0L)
      val member  = new SdkPackageChild("member", onShutdown = () => down.set(java.lang.System.nanoTime()))
      val chain   = unrecorded(member)
      blocking(release) {
        val owner = holdingOwner(chain, release)
        init(chain)
        send(member, Stale)
        val held  = reached(owner.holding)
        val start = java.lang.System.nanoTime()
        chain.shutdown()
        val took       = millisSince(start)
        val memberDown = down.get()
        val memberTook = TimeUnit.NANOSECONDS.toMillis(memberDown - start)
        assertTrue(held, took >= stuckAtLeast, memberDown != 0L, memberTook < 2500L)
      }
    },
    test("a stuck owner holds the next initialize() up for 3 s and the one after that not") {
      val release = new CountDownLatch(1)
      val member  = new SdkPackageChild("member")
      val chain   = unrecorded(member)
      blocking(release) {
        val owner = holdingOwner(chain, release)
        init(chain)
        send(member, Stale)
        val held   = reached(owner.holding)
        val next   = millisOf(init(chain))
        val second = millisOf(init(chain))
        assertTrue(held, next >= stuckAtLeast, second < 2500L)
      }
    },
    test("an initialize() that overlaps a shutdown() waits for the event on its way as well") {
      val release = new CountDownLatch(1)
      val member  = new SdkPackageChild("member")
      val chain   = chainOf(member)
      blocking(release) {
        val owner = holdingOwner(chain, release)
        init(chain)
        send(member, Stale)
        val held       = reached(owner.holding)
        val stopping   = new Call(chain.shutdown())
        val closing    = eventually(2000)(stopping.closingLane())
        val deliveries = new AtomicInteger(-1)
        val starting   = new Call({
          init(chain)
          deliveries.set(owner.received.size)
        })
        eventually(2000)(!starting.thread.isAlive || starting.behindAnotherClose()): Unit
        val waiting = starting.thread.isAlive
        release.countDown()
        val ended     = List(stopping.ended(), starting.ended())
        val failures  = List(stopping.failure, starting.failure).flatten
        val delivered = deliveries.get()
        assertTrue(held, closing, waiting, ended == List(true, true), failures.isEmpty, delivered == 1)
      }
    },
    test("an owner that calls the chain's shutdown() from its callback gets it done") {
      fromTheCallback(_.shutdown()) { (chain, member, _) =>
        val state    = stateOf(chain)
        val attached = EventProviderAccess.attached(member)
        assertTrue(state == ProviderState.NOT_READY, !attached)
      }
    },
    test("an owner that calls the chain's initialize() from its callback gets it done") {
      fromTheCallback(init(_)) { (chain, member, owner) =>
        val ready = stateOf(chain)
        send(member, Stale)
        val both     = eventually(5000)(owner.received.size == 2)
        val received = owner.received
        chain.shutdown()
        assertTrue(ready == ProviderState.READY, both, received == List(Stale, Stale))
      }
    },
    test("an initialize() that joins a running one leaves the lane open") {
      val entered = new CountDownLatch(1)
      val answer  = new CountDownLatch(1)
      val release = new CountDownLatch(1)
      val inits   = new AtomicInteger(0)
      val member  = new SdkPackageChild(
        "member",
        onInitialize = () =>
          if (inits.incrementAndGet() == 1) {
            entered.countDown()
            answer.await(10, TimeUnit.SECONDS): Unit
          }
      )
      val chain = chainOf(member)
      blocking(answer, release) {
        val owner   = holdingOwner(chain, release)
        val first   = new Call(init(chain))
        val running = reached(entered)
        // Completes while the first call is still running, so the chain reports its members' events.
        init(chain)
        send(member, Stale)
        val held = reached(owner.holding)
        send(member, Errored)
        val joining = new Call(init(chain))
        joining.thread.join(2000)
        val returnedWhileHeld = !joining.thread.isAlive
        release.countDown()
        val joined = joining.ended()
        send(member, Stale)
        val all = eventually(5000)(owner.received.size >= 3)
        answer.countDown()
        val ended    = first.ended()
        val failures = List(first.failure, joining.failure).flatten
        val received = owner.received
        chain.shutdown()
        assertTrue(
          running,
          held,
          returnedWhileHeld,
          joined,
          ended,
          failures.isEmpty,
          all,
          received == List(Stale, Errored, Stale)
        )
      }
    },
    test("a nested chain's changes reach the outer chain's owner in order") {
      val release = new CountDownLatch(1)
      val member  = new SdkPackageChild("member")
      val outer   = chainOf(chainOf(member))
      blocking(release) {
        val owner = holdingOwner(outer, release)
        init(outer)
        send(member, Stale)
        val held = reached(owner.holding)
        send(member, Errored)
        send(member, Ready)
        // An ordered chain keeps both behind the STALE, so there this waits its second out.
        eventually(1000)(owner.received.nonEmpty): Unit
        release.countDown()
        val all  = eventually(5000)(owner.received.size >= 3)
        val seen = owner.received
        outer.shutdown()
        assertTrue(held, all, seen == List(Stale, Errored, Ready))
      }
    },
    test("a stuck owner of a nested chain costs its shutdown() one wait") {
      val release = new CountDownLatch(1)
      val member  = new SdkPackageChild("member")
      val outer   = unrecorded(unrecorded(member))
      blocking(release) {
        val owner = holdingOwner(outer, release)
        init(outer)
        send(member, Stale)
        val held = reached(owner.holding)
        val took = millisOf(outer.shutdown())
        // Two waits would take 6 s.
        assertTrue(held, took >= stuckAtLeast, took < 5500L)
      }
    },
    test("a configuration change over an earlier attachment is delivered unless the chain was shut down since") {
      ZIO.attemptBlocking {
        val again   = reportedOverTheFirstAttachment(_ => ())
        val stopped = reportedOverTheFirstAttachment(_.shutdown())
        assertTrue(again == ((true, List(Changed, Stale))), stopped == ((true, List(Stale))))
      }
    },
    test("a failed initialize() waits for the event on its way and drops the queued configuration change") {
      val entered = new CountDownLatch(1)
      val answer  = new CountDownLatch(1)
      val release = new CountDownLatch(1)
      val inits   = new AtomicInteger(0)
      val member  = new SdkPackageChild(
        "member",
        onInitialize = () =>
          if (inits.incrementAndGet() == 1) {
            entered.countDown()
            answer.await(10, TimeUnit.SECONDS)
            throw new RuntimeException("first start fails")
          }
      )
      val chain = chainOf(member)
      blocking(answer, release) {
        val owner    = holdingOwner(chain, release)
        val atReturn = new AtomicReference[List[OFProviderEvent]](Nil)
        val first    = new Call({
          try init(chain)
          finally atReturn.set(owner.received)
        })
        val running = reached(entered)
        // Joins the first call's cycle and succeeds, so the chain reports its members' events.
        init(chain)
        send(member, Stale)
        val held = reached(owner.holding)
        send(member, Changed)
        answer.countDown()
        val waited = eventually(2000)(first.closingLane())
        release.countDown()
        val ended    = first.ended()
        val failed   = first.failure.isDefined
        val returned = atReturn.get()
        val received = owner.received
        assertTrue(running, held, waited, ended, failed, returned == List(Stale), received == List(Stale))
      }
    },
    test("no lane thread is left after shutdown()") {
      // Other chains and wrappers in this JVM name their lanes alike, so only this group's threads are looked at.
      val group = new ThreadGroup("multi-provider-lane-spec")
      ZIO.attemptBlocking {
        val result = within(group) {
          val member = new SdkPackageChild("member")
          val chain  = chainOf(member)
          val owner  = new Owner(chain, () => ())
          init(chain)
          send(member, Stale)
          val first      = eventually(5000)(owner.received.size == 1)
          val firstLanes = lanesIn(group)
          init(chain)
          send(member, Errored)
          val second      = eventually(5000)(owner.received.size == 2)
          val secondLanes = lanesIn(group) -- firstLanes
          chain.shutdown()
          val lanes = firstLanes ++ secondLanes
          lanes.foreach(_.join(2000))
          (first && second, firstLanes.size, secondLanes.size, lanes.count(_.isAlive))
        }
        // (both delivered, lanes of the first initialization, new ones of the second, still alive)
        assertTrue(result == Some((true, 1, 1, 0)))
      }
    }
  ) @@ TestAspect.withLiveClock @@ TestAspect.timeout(60.seconds) @@ recording.written
}
