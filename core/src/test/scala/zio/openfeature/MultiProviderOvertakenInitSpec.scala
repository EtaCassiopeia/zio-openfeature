package zio.openfeature

import java.util.concurrent.{ConcurrentLinkedQueue, CountDownLatch, CyclicBarrier, Executors, TimeUnit}
import java.util.concurrent.atomic.{AtomicBoolean, AtomicReference}

import scala.jdk.CollectionConverters._

import zio._
import zio.test._
import zio.openfeature.SharedApiFixtures._
import zio.openfeature.internal.{LongAwareMultiProvider, ManagedProvider, ProviderRegistration}
import dev.openfeature.sdk.{
  EventProviderAccess,
  FeatureProvider,
  HeldAttachChild,
  ImmutableContext,
  OpenFeatureAPI,
  ProviderState,
  SdkPackageChild
}

/** An `initialize()` that a `shutdown()` overtook fails, and leaves the chain's status and its members' event channels
  * to whatever came after it.
  *
  * Shared (cross-compiled) test source dir: braces only.
  */
object MultiProviderOvertakenInitSpec extends ZIOSpecDefault {

  private val recording = new ChainRecording("overtaken-init")

  /** A call on a thread of its own. */
  final private class Call(body: => Unit) {
    private val result = new AtomicReference[Option[Throwable]](None)
    val thread         = new Thread(() => result.set(failureOf(body)))
    thread.setDaemon(true)
    thread.start()

    /** Whether it returned, normally or not. */
    def ended(): Boolean           = { thread.join(10000); !thread.isAlive }
    def failure: Option[Throwable] = result.get()
  }

  private def failureOf(body: => Unit): Option[Throwable] =
    try { body; None }
    catch { case e: Throwable => Some(e) }

  private def chainOf(members: FeatureProvider*): LongAwareMultiProvider =
    recording.chain(members: _*)

  private def init(chain: FeatureProvider): Unit = chain.initialize(new ImmutableContext())

  private def reached(latch: CountDownLatch): Boolean = latch.await(10, TimeUnit.SECONDS)

  @scala.annotation.nowarn("msg=deprecated")
  private def stateOf(chain: FeatureProvider): ProviderState = chain.getState

  private def overtakenError(failure: Option[Throwable]): Boolean =
    failure.exists(_.isInstanceOf[LongAwareMultiProvider.ShutDownDuringInitialize])

  // The call was overtaken before it started a member, so that member was refused.
  private def refusedMember(failure: Option[Throwable]): Boolean =
    failure.exists(_.isInstanceOf[ManagedProvider.ShutDownBeforeInitialize])

  // Whether the member's next event moves the chain's status, which it does only over a channel the chain holds.
  private def forwards(chain: FeatureProvider, member: SdkPackageChild): Boolean = {
    member.emitStale()
    stateOf(chain) == ProviderState.STALE
  }

  // `body` blocks on latches; whatever happens, `latches` are opened after it.
  private def blocking(latches: CountDownLatch*)(body: => TestResult): Task[TestResult] =
    ZIO.attemptBlocking {
      try body
      finally latches.foreach(l => (1L to l.getCount).foreach(_ => l.countDown()))
    }

  /** A member whose first `initialize()` waits for `answer`. */
  private def slowFirstStart(entered: CountDownLatch, answer: CountDownLatch): SdkPackageChild = {
    val first = new AtomicBoolean(true)
    new SdkPackageChild(
      "member",
      onInitialize = () =>
        if (first.compareAndSet(true, false)) {
          entered.countDown()
          answer.await()
        }
    )
  }

  // The first initialize() is held with the member's channel taken and not yet recorded, while `meanwhile` runs.
  private def heldAttach(
    meanwhile: LongAwareMultiProvider => Unit
  )(check: (LongAwareMultiProvider, SdkPackageChild, Call) => TestResult): Task[TestResult] = {
    val parked = new CountDownLatch(1)
    val resume = new CountDownLatch(1)
    val armed  = new AtomicBoolean(true)
    val member = new HeldAttachChild(
      "member",
      () =>
        if (armed.compareAndSet(true, false)) {
          parked.countDown()
          resume.await(10, TimeUnit.SECONDS): Unit
        }
    )
    val chain = chainOf(member)
    blocking(resume) {
      val first = new Call(init(chain))
      val held  = reached(parked)
      meanwhile(chain)
      resume.countDown()
      val ended = first.ended()
      assertTrue(held, ended) && check(chain, member, first)
    }
  }

  // One iteration per round: two initialize() and one shutdown(), released together.
  private def races(iterations: Int): Task[TestResult] = {
    val member = new SdkPackageChild("member")
    // Not recorded: thousands of rounds on one chain are too long a run to check.
    val chain = new LongAwareMultiProvider(List[FeatureProvider](member).asJava, MultiProviderStrategy.FirstMatch)
    ZIO.attemptBlocking {
      val pool                                 = Executors.newFixedThreadPool(3)
      val barrier                              = new CyclicBarrier(3)
      def released(call: () => Unit): Runnable = () => {
        barrier.await(10, TimeUnit.SECONDS)
        // The overtaken call throws; only what is left behind is checked.
        failureOf(call()): Unit
      }
      val calls = List(released(() => init(chain)), released(() => chain.shutdown()), released(() => init(chain)))
      try {
        // (iteration, attached, READY) of the first round that ended with the two disagreeing. Run here: an assertion
        // evaluates its arguments only once the test has ended.
        val wrong = (1 to iterations).iterator
          .flatMap { i =>
            calls.map(c => pool.submit(c)).foreach(_.get(10, TimeUnit.SECONDS))
            val attached = EventProviderAccess.attached(member)
            val ready    = stateOf(chain) == ProviderState.READY
            chain.shutdown()
            val kept = EventProviderAccess.attached(member)
            if (attached != ready || kept) Some((i, attached, ready)) else None
          }
          .take(1)
          .toList
        assertTrue(wrong == Nil)
      } finally pool.shutdownNow(): Unit
    }
  }

  private def slotState(api: OpenFeatureAPI, domain: String): UIO[ProviderState] =
    ZIO.succeed(api.getClient(domain).getProviderState)

  // A build that gives up on the chain's initialize(). Returns once the SDK has written the slot's state.
  private def timedOutBuild(
    api: OpenFeatureAPI,
    chain: FeatureProvider,
    domain: String
  ): UIO[(Boolean, ProviderState)] =
    for {
      first <- ZIO.scoped(syncBuild(api, chain, Some(domain), 300.millis)).either
      _     <- slotState(api, domain).repeatUntil(_ != ProviderState.NOT_READY).timeout(10.seconds)
      state <- slotState(api, domain)
    } yield (first.isLeft, state)

  // `slow`'s initialize() returns normally once shutdown() has been called.
  private def overChain(
    body: (OpenFeatureAPI, FeatureProvider, Counting) => Task[TestResult]
  ): Task[TestResult] = {
    val api   = OpenFeatureAPI.createIsolated()
    val slow  = new Counting()
    val chain = FeatureFlags.multiProvider(List[FeatureProvider](slow))
    body(api, chain, slow).ensuring(
      ZIO.succeed(slow.gate.countDown()) *> ZIO.attemptBlocking(api.shutdown()).ignore
    )
  }

  def spec = suite("MultiProviderOvertakenInitSpec")(
    test("an overtaken initialize() fails, and the chain can be initialized again and forwards events") {
      val entered = new CountDownLatch(1)
      val answer  = new CountDownLatch(1)
      val member  = slowFirstStart(entered, answer)
      val chain   = chainOf(member)
      blocking(answer) {
        val first   = new Call(init(chain))
        val running = reached(entered)
        chain.shutdown()
        answer.countDown()
        val ended = first.ended()
        val after = stateOf(chain)
        init(chain)
        val again = stateOf(chain)
        assertTrue(
          running,
          ended,
          overtakenError(first.failure),
          after == ProviderState.NOT_READY,
          again == ProviderState.READY,
          forwards(chain, member)
        )
      }
    },
    test("an initialize() overtaken by a shutdown() and a newer initialize() leaves the newer one's status") {
      val entered = new CountDownLatch(1)
      val answer  = new CountDownLatch(1)
      val member  = slowFirstStart(entered, answer)
      val chain   = chainOf(member)
      blocking(answer) {
        val first   = new Call(init(chain))
        val running = reached(entered)
        chain.shutdown()
        init(chain)
        answer.countDown()
        val ended = first.ended()
        assertTrue(
          running,
          ended,
          overtakenError(first.failure),
          stateOf(chain) == ProviderState.READY,
          EventProviderAccess.attached(member),
          forwards(chain, member)
        )
      }
    },
    test("a channel taken before a shutdown() is kept for the initialization that started since") {
      heldAttach { chain =>
        chain.shutdown()
        init(chain)
      } { (chain, member, first) =>
        val ready     = stateOf(chain)
        val forwarded = forwards(chain, member)
        chain.shutdown()
        assertTrue(
          refusedMember(first.failure),
          ready == ProviderState.READY,
          forwarded,
          !EventProviderAccess.attached(member)
        )
      }
    },
    test("a channel taken before a shutdown() is released when the newer initialization is shut down too") {
      heldAttach { chain =>
        chain.shutdown()
        init(chain)
        chain.shutdown()
      } { (chain, member, first) =>
        assertTrue(
          refusedMember(first.failure),
          stateOf(chain) == ProviderState.NOT_READY,
          !EventProviderAccess.attached(member)
        )
      }
    },
    test("an initialize() that starts while a shutdown() detaches a member still gets that member's events") {
      val chain  = new AtomicReference[LongAwareMultiProvider]()
      val second = new AtomicReference[Call]()
      val armed  = new AtomicBoolean(false)
      // Nothing here may wait for the chain: detach() runs while the chain holds its lock.
      val member = new SdkPackageChild(
        "member",
        onDetach = () =>
          if (armed.compareAndSet(true, false)) {
            val call = new Call(init(chain.get()))
            second.set(call)
            val deadline = java.lang.System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
            while (
              call.thread.isAlive && call.thread.getState != Thread.State.BLOCKED &&
              java.lang.System.nanoTime() < deadline
            ) Thread.sleep(1)
          }
      )
      chain.set(chainOf(member))
      blocking() {
        init(chain.get())
        armed.set(true)
        chain.get().shutdown()
        val call  = Option(second.get())
        val ended = call.exists(_.ended())
        assertTrue(
          ended,
          call.flatMap(_.failure).isEmpty,
          stateOf(chain.get()) == ProviderState.READY,
          EventProviderAccess.attached(member),
          forwards(chain.get(), member)
        )
      }
    },
    test("racing initialize(), shutdown() and initialize() leave the member attached exactly when READY") {
      races(3000)
    },
    test("a nested chain shut down through its outer chain fails the outer initialize()") {
      val entered = new CountDownLatch(1)
      val answer  = new CountDownLatch(1)
      val outer   = chainOf(chainOf(slowFirstStart(entered, answer)))
      blocking(answer) {
        val call    = new Call(init(outer))
        val running = reached(entered)
        outer.shutdown()
        answer.countDown()
        val ended = call.ended()
        assertTrue(
          running,
          ended,
          overtakenError(call.failure),
          stateOf(outer) == ProviderState.NOT_READY
        )
      }
    },
    test("setProviderAndWait on an overtaken chain throws, leaves the slot ERROR and emits only PROVIDER_ERROR") {
      val entered = new CountDownLatch(1)
      val answer  = new CountDownLatch(1)
      val chain   = chainOf(slowFirstStart(entered, answer))
      val api     = OpenFeatureAPI.createIsolated()
      val events  = new ConcurrentLinkedQueue[String]()
      val errored = new CountDownLatch(1)
      blocking(answer) {
        val client = api.getClient("d")
        client.onProviderReady { _ => events.add("PROVIDER_READY"); () }: Unit
        client.onProviderError { _ => events.add("PROVIDER_ERROR"); errored.countDown() }: Unit
        client.onProviderStale { _ => events.add("PROVIDER_STALE"); () }: Unit
        client.onProviderConfigurationChanged { _ => events.add("PROVIDER_CONFIGURATION_CHANGED"); () }: Unit
        val call    = new Call(api.setProviderAndWait("d", chain))
        val running = reached(entered)
        chain.shutdown()
        answer.countDown()
        val ended    = call.ended()
        val reported = reached(errored)
        // Nothing to wait for when no other event is due: settle for a bounded time.
        Thread.sleep(200)
        val seen  = events.asScala.toList
        val state = client.getProviderState
        api.shutdown()
        assertTrue(
          running,
          ended,
          reported,
          call.failure.isDefined,
          state == ProviderState.ERROR,
          seen == List("PROVIDER_ERROR")
        )
      }
    },
    test("after a timed-out build, an asynchronous build on the same domain does not become Ready") {
      overChain { (api, chain, _) =>
        for {
          first  <- timedOutBuild(api, chain, "async")
          second <- ZIO.scoped {
            asyncBuild(api, chain, "async", 10.seconds).flatMap(
              _.providerStatus
                .repeatUntil(s => s == ProviderStatus.Ready || s == ProviderStatus.Error)
                .timeout(5.seconds)
            )
          }.either
        } yield assertTrue(first == ((true, ProviderState.ERROR)), !second.exists(_.contains(ProviderStatus.Ready)))
      }
    },
    test("after a timed-out build, retryFailedInitialization initializes the chain again") {
      overChain { (api, chain, slow) =>
        for {
          first <- timedOutBuild(api, chain, "retry")
          // Refused while the shutdown() the build gave up with is still returning.
          _ <- ProviderRegistration
            .retryFailedInitialization(api, Some("retry"), chain, 10.seconds, () => false)
            .retry(Schedule.spaced(50.millis) && Schedule.recurs(100))
          state <- slotState(api, "retry")
          ready <- ZIO.succeed(stateOf(chain))
          inits <- ZIO.succeed(slow.inits.get())
        } yield assertTrue(
          first == ((true, ProviderState.ERROR)),
          state == ProviderState.READY,
          ready == ProviderState.READY,
          inits == 2
        )
      }
    }
  ) @@ TestAspect.withLiveClock @@ TestAspect.timeout(60.seconds) @@ recording.written
}
