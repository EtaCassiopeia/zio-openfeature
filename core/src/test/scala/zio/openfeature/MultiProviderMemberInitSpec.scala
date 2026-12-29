package zio.openfeature

import java.util.concurrent.{CountDownLatch, TimeUnit}
import java.util.concurrent.atomic.{AtomicInteger, AtomicReference}

import scala.jdk.CollectionConverters._

import zio._
import zio.test._
import zio.openfeature.internal.{LongAwareMultiProvider, ManagedProvider}
import dev.openfeature.sdk.multiprovider.{MultiProvider, MultiProviderMetadata}
import dev.openfeature.sdk.{EvaluationContext, FeatureProvider, ImmutableContext, ProviderState, SdkPackageChild}

/** Where each member's `initialize()` is decides what a chain's `shutdown()` does with it, and the chain initializes
  * its members as the SDK's `MultiProvider` does.
  *
  * Shared (cross-compiled) test source dir: braces only.
  */
object MultiProviderMemberInitSpec extends ZIOSpecDefault {

  private val recording = new ChainRecording("member-init")

  /** Counts its calls. `onInit` and `onDown` are given the number of the call, from 1. */
  final private class Member(name: String, onInit: Int => Unit = _ => (), onDown: Int => Unit = _ => ())
      extends SdkPackageChild(name) {
    val inits   = new AtomicInteger(0)
    val downs   = new AtomicInteger(0)
    val domains = new AtomicReference[List[String]](Nil)

    override def initialize(ctx: EvaluationContext, domain: String): Unit = {
      domains.updateAndGet(domain :: _)
      onInit(inits.incrementAndGet())
    }
    override def shutdown(): Unit = onDown(downs.incrementAndGet())
  }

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
  private def isReady(chain: FeatureProvider): Boolean = chain.getState == ProviderState.READY

  // The SDK initializes at most this many members at once: with one more, the last one waits for a thread.
  private val threads = MultiProvider.INIT_THREADS_COUNT

  private def refusedNaming(failure: Option[Throwable], name: String): Boolean =
    failure.exists {
      case e: ManagedProvider.ShutDownBeforeInitialize => e.getMessage.contains(name)
      case _                                           => false
    }

  // `body` blocks on latches; whatever happens, `latches` are opened after it.
  private def blocking(latches: CountDownLatch*)(body: => TestResult): Task[TestResult] =
    ZIO.attemptBlocking {
      try body
      finally latches.foreach(l => (1L to l.getCount).foreach(_ => l.countDown()))
    }

  private def overtaken(firstFails: Boolean): Task[TestResult] = {
    val entered = new CountDownLatch(1)
    val answer  = new CountDownLatch(1)
    val member  = new Member(
      "member",
      n =>
        if (n == 1) {
          entered.countDown()
          answer.await()
          if (firstFails) throw new RuntimeException("first start fails")
        }
    )
    val chain = chainOf(member)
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
        first.failure.exists(_.isInstanceOf[LongAwareMultiProvider.ShutDownDuringInitialize]) == !firstFails,
        first.failure.isDefined,
        member.downs.get() == 1,
        isReady(chain)
      )
    }
  }

  private def overlapping(firstToEnd: Int): Task[TestResult] = {
    val entered = new CountDownLatch(2)
    val answers = List(new CountDownLatch(1), new CountDownLatch(1))
    val member  = new Member("member", n => { entered.countDown(); answers(n - 1).await() })
    val chain   = chainOf(member)
    blocking(answers: _*) {
      val calls   = List(new Call(init(chain)), new Call(init(chain)))
      val running = reached(entered)
      answers(firstToEnd).countDown()
      val oneEnded = Iterator.continually(calls.exists(!_.thread.isAlive)).take(1000).exists { ended =>
        if (!ended) Thread.sleep(10)
        ended
      }
      val readyAfterOne = isReady(chain)
      answers(1 - firstToEnd).countDown()
      val ended = calls.map(_.ended())
      val ready = isReady(chain)
      chain.shutdown()
      assertTrue(
        running,
        oneEnded,
        readyAfterOne,
        ended == List(true, true),
        calls.forall(_.failure.isEmpty),
        ready,
        member.downs.get() == 1
      )
    }
  }

  // The member's first shutdown() calls `target`'s, which was initialized again meanwhile.
  private def callsBack(chain: Member => (LongAwareMultiProvider, List[Member])): Task[TestResult] = {
    val target = new AtomicReference[LongAwareMultiProvider]()
    val inside = new CountDownLatch(1)
    val goOn   = new CountDownLatch(1)
    val member = new Member(
      "member",
      onDown = n =>
        if (n == 1) {
          inside.countDown()
          goOn.await(10, TimeUnit.SECONDS)
          target.get().shutdown()
        }
    )
    val (outermost, others) = chain(member)
    target.set(outermost)
    blocking(goOn) {
      init(outermost)
      val first = new Call(outermost.shutdown())
      val in    = reached(inside)
      init(outermost)
      goOn.countDown()
      val ended = first.ended()
      assertTrue(
        in,
        ended,
        first.failure.isEmpty,
        isReady(outermost),
        member.downs.get() == 1,
        others.forall(_.downs.get() == 1)
      )
    }
  }

  private def names(provider: FeatureProvider): Option[(String, List[String])] =
    Option(provider.getMetadata).map {
      case m: MultiProviderMetadata => (m.getName, m.getOriginalMetadata.asScala.toList.map(_.getName))
      case m                        => (m.getName, Nil)
    }

  /** What a caller sees of a chain made by `make`, up to and after its `initialize()`. */
  private def observed(
    make: List[FeatureProvider] => FeatureProvider,
    failures: List[Option[Throwable]],
    call: FeatureProvider => Unit
  ): Observed = {
    val members = failures.zipWithIndex.map { case (failure, i) => new Member(s"m$i", _ => failure.foreach(throw _)) }
    val chain   = make(members)
    val before  = names(chain)
    val thrown  = failureOf(call(chain))
    Observed(
      before,
      names(chain),
      thrown.map(e => (e.getClass.getName, e.getMessage, e.getCause)),
      members.map(_.domains.get()),
      members.map(_.downs.get())
    )
  }

  final private case class Observed(
    before: Option[(String, List[String])],
    after: Option[(String, List[String])],
    thrown: Option[(String, String, Throwable)],
    domains: List[List[String]],
    downs: List[Int]
  )

  private def butForTheException(observed: Observed): Observed = observed.copy(thrown = None)

  private def asTheSdk(failures: List[Option[Throwable]], call: FeatureProvider => Unit): (Observed, Observed) =
    (
      observed(ps => new MultiProvider(ps.asJava), failures, call),
      observed(ps => FeatureFlags.multiProvider(ps), failures, call)
    )

  def spec = suite("MultiProviderMemberInitSpec")(
    test("a member initializing at the shutdown is shut down at once, and again only by a further shutdown()") {
      val entered = new CountDownLatch(1)
      val answer  = new CountDownLatch(1)
      val member  = new Member("member", _ => { entered.countDown(); answer.await() })
      val chain   = chainOf(member)
      blocking(answer) {
        val call    = new Call(init(chain))
        val running = reached(entered)
        chain.shutdown()
        val atOnce = member.downs.get()
        answer.countDown()
        val ended = call.ended()
        val upNow = member.downs.get()
        chain.shutdown()
        val further = member.downs.get()
        chain.shutdown()
        val last = member.downs.get()
        assertTrue(running, ended, atOnce == 1, upNow == 1, further == 2, last == 2)
      }
    },
    test("a member that fails after the shutdown is not shut down again") {
      val entered = new CountDownLatch(1)
      val answer  = new CountDownLatch(1)
      val member  = new Member(
        "member",
        _ => { entered.countDown(); answer.await(); throw new RuntimeException("did not start") }
      )
      val chain = chainOf(member)
      blocking(answer) {
        val call    = new Call(init(chain))
        val running = reached(entered)
        chain.shutdown()
        answer.countDown()
        val ended = call.ended()
        chain.shutdown()
        assertTrue(running, ended, call.failure.isDefined, member.downs.get() == 1)
      }
    },
    test("a member still waiting for a thread at the shutdown never starts, and the chain's initialize() names it") {
      val entered = new CountDownLatch(threads)
      val answer  = new CountDownLatch(1)
      val busy    = List.tabulate(threads)(i => new Member(s"busy-$i", _ => { entered.countDown(); answer.await() }))
      val queued  = new Member("queued")
      val chain   = chainOf(busy :+ queued: _*)
      blocking(answer) {
        val call    = new Call(init(chain))
        val running = reached(entered)
        chain.shutdown()
        answer.countDown()
        val ended = call.ended()
        assertTrue(running, ended, queued.inits.get() == 0, refusedNaming(call.failure, "queued"))
      }
    },
    test("an overtaken initialize() whose members all start leaves the newer one's members alone") {
      overtaken(firstFails = false)
    },
    test("an overtaken initialize() with a member that fails leaves the newer one's members alone") {
      overtaken(firstFails = true)
    },
    test("a further shutdown() does not overlap a member's first") {
      val entered  = new CountDownLatch(1)
      val answer   = new CountDownLatch(1)
      val stopping = new CountDownLatch(1)
      val stopped  = new CountDownLatch(1)
      val active   = new AtomicInteger(0)
      val most     = new AtomicInteger(0)
      val member   = new Member(
        "member",
        _ => { entered.countDown(); answer.await() },
        n => {
          val now = active.incrementAndGet()
          most.updateAndGet(m => math.max(m, now))
          if (n == 1) {
            stopping.countDown()
            stopped.await()
          }
          active.decrementAndGet(): Unit
        }
      )
      val chain = chainOf(member)
      blocking(answer, stopped) {
        val call    = new Call(init(chain))
        val running = reached(entered)
        val first   = new Call(chain.shutdown())
        val inFirst = reached(stopping)
        answer.countDown()
        val initialized = call.ended()
        val second      = new Call(chain.shutdown())
        // Until its call to the member waits for the first one's, or has gone past it.
        val waits   = s"${second.thread.getName}/multi-provider-shutdown-member"
        def waiting = Thread.getAllStackTraces.keySet.asScala
          .exists(t => t.getName == waits && t.getState == Thread.State.BLOCKED)
        while (second.thread.isAlive && member.downs.get() < 2 && !waiting) Thread.sleep(5)
        stopped.countDown()
        val ended = List(first.ended(), second.ended())
        assertTrue(
          running,
          inFirst,
          initialized,
          ended == List(true, true),
          member.downs.get() == 2,
          most.get() == 1
        )
      }
    },
    test("two overlapping initialize() calls both succeed when the first ends first") {
      overlapping(firstToEnd = 0)
    },
    test("two overlapping initialize() calls both succeed when the second ends first") {
      overlapping(firstToEnd = 1)
    },
    test("two overlapping initialize() calls that fail shut the member down once") {
      val entered = new CountDownLatch(2)
      val answer  = new CountDownLatch(1)
      val member  = new Member(
        "member",
        _ => { entered.countDown(); answer.await(); throw new RuntimeException("did not start") }
      )
      val chain = chainOf(member)
      blocking(answer) {
        val calls   = List(new Call(init(chain)), new Call(init(chain)))
        val running = reached(entered)
        answer.countDown()
        val ended = calls.map(_.ended())
        assertTrue(running, ended == List(true, true), calls.forall(_.failure.isDefined), member.downs.get() == 1)
      }
    },
    test("a shutdown() during two overlapping initialize() calls refuses the waiting member in both") {
      val entered = new CountDownLatch(2 * threads)
      val answer  = new CountDownLatch(1)
      val busy    = List.tabulate(threads)(i => new Member(s"busy-$i", _ => { entered.countDown(); answer.await() }))
      val queued  = new Member("queued")
      val chain   = chainOf(busy :+ queued: _*)
      blocking(answer) {
        val calls   = List(new Call(init(chain)), new Call(init(chain)))
        val running = reached(entered)
        chain.shutdown()
        answer.countDown()
        val ended = calls.map(_.ended())
        assertTrue(
          running,
          ended == List(true, true),
          calls.forall(c => refusedNaming(c.failure, "queued")),
          queued.inits.get() == 0,
          queued.downs.get() == 1
        )
      }
    },
    test("a chain listed twice in a chain starts, and its member is shut down once") {
      val member = new Member("member")
      val inner  = chainOf(member)
      val outer  = chainOf(inner, inner)
      blocking() {
        val failure = failureOf(init(outer))
        outer.shutdown()
        assertTrue(failure.isEmpty, member.downs.get() == 1)
      }
    },
    test("a member whose shutdown() calls the chain's returns after the chain was initialized again") {
      callsBack { member =>
        val other = new Member("other")
        (chainOf(member, other), List(other))
      }
    },
    test("the only member's shutdown() calling the chain's returns after the chain was initialized again") {
      callsBack(member => (chainOf(member), Nil))
    },
    test("a nested member's shutdown() calling the outer chain's returns after that was initialized again") {
      callsBack { member =>
        val beside = new Member("beside")
        val other  = new Member("other")
        (chainOf(chainOf(member, beside), other), List(beside, other))
      }
    },
    test("a chain with no members initializes as the SDK's MultiProvider does") {
      val (sdk, chain) = asTheSdk(Nil, init(_))
      assertTrue(chain == sdk, chain.before.isEmpty, chain.after == Some(("multiprovider", Nil)))
    },
    test("a chain initialized without a domain initializes its members as the SDK's MultiProvider does") {
      val (sdk, chain) = asTheSdk(List(None, None), init(_))
      assertTrue(
        chain == sdk,
        chain.after == Some(("multiprovider", List("m0", "m1"))),
        chain.domains == List(List(null), List(null))
      )
    },
    test("a chain initialized with a domain initializes its members as the SDK's MultiProvider does") {
      val (sdk, chain) = asTheSdk(List(None, None), _.initialize(new ImmutableContext(), "checkout"))
      assertTrue(chain == sdk, chain.domains == List(List("checkout"), List("checkout")))
    },
    test("a chain whose members fail throws the exception the SDK's MultiProvider wraps") {
      val first: Throwable = new RuntimeException("first")
      val (sdk, chain)     = asTheSdk(List(Some(first), Some(new RuntimeException("second"))), init(_))
      assertTrue(
        butForTheException(chain) == butForTheException(sdk),
        sdk.thrown.exists(_._3 eq first),
        chain.thrown.map(t => (t._1, t._2)) == Some(("java.lang.RuntimeException", "first")),
        chain.after.isEmpty,
        chain.downs == List(1, 1)
      )
    }
  ) @@ TestAspect.withLiveClock @@ TestAspect.timeout(60.seconds) @@ recording.written
}
