package zio.openfeature

import java.util.concurrent.{ConcurrentLinkedQueue, CountDownLatch, CyclicBarrier, TimeUnit}
import java.util.concurrent.atomic.{AtomicBoolean, AtomicInteger, AtomicReference}

import scala.jdk.CollectionConverters._

import zio._
import zio.test._
import zio.openfeature.internal.{LongAwareMultiProvider, ProviderEvaluations}
import dev.openfeature.sdk.{
  EvaluationContext => OFEvaluationContext,
  FeatureProvider,
  ImmutableContext,
  Metadata,
  ProviderEvent => OFProviderEvent,
  ProviderEventDetails,
  ProviderState,
  SdkPackageChild,
  Value
}

/** The paths of a chain's `initialize()`, `shutdown()` and events that no other chain spec takes, or takes only where
  * the run cannot be checked against `formal/multiprovider`: several cycles of events, a start that fails, a member
  * that returns only once it is shut down, an `initialize()` under a running `shutdown()`, and calls racing.
  *
  * Shared (cross-compiled) test source dir: braces only.
  */
object MultiProviderBranchesSpec extends ZIOSpecDefault {

  private val recording = new ChainRecording("branches")

  /** Counts its calls and knows whether it is up. `onInit` and `onDown` are given the number of the call, from 1. */
  final private class Member(name: String, onInit: Int => Unit = _ => (), onDown: Int => Unit = _ => ())
      extends SdkPackageChild(name)
      with ChainRecording.Observed {
    private val inits = new AtomicInteger(0)
    private val downs = new AtomicInteger(0)
    private val up    = new AtomicBoolean(false)
    val nameless      = new AtomicBoolean(false)

    @scala.annotation.nowarn("msg=deprecated")
    override def getMetadata: Metadata =
      if (nameless.get()) throw new RuntimeException("no name") else super.getMetadata

    override def initialize(ctx: OFEvaluationContext): Unit = {
      onInit(inits.incrementAndGet())
      up.set(true)
    }

    override def shutdown(): Unit = {
      val call = downs.incrementAndGet()
      try onDown(call)
      finally up.set(false)
    }

    def isUp: Boolean      = up.get()
    def shutdownCalls: Int = downs.get()
  }

  /** A member that is no `EventProvider`: it sends no events. */
  final private class Silent extends FeatureProvider {
    @scala.annotation.nowarn("msg=deprecated")
    override def getMetadata: Metadata = new Metadata { def getName: String = "silent" }
    override def getBooleanEvaluation(k: String, d: java.lang.Boolean, c: OFEvaluationContext) =
      ProviderEvaluations.of[java.lang.Boolean](d, "DEFAULT")
    override def getStringEvaluation(k: String, d: String, c: OFEvaluationContext) =
      ProviderEvaluations.of[String](d, "DEFAULT")
    override def getIntegerEvaluation(k: String, d: java.lang.Integer, c: OFEvaluationContext) =
      ProviderEvaluations.of[java.lang.Integer](d, "DEFAULT")
    override def getDoubleEvaluation(k: String, d: java.lang.Double, c: OFEvaluationContext) =
      ProviderEvaluations.of[java.lang.Double](d, "DEFAULT")
    override def getObjectEvaluation(k: String, d: Value, c: OFEvaluationContext) =
      ProviderEvaluations.of[Value](d, "DEFAULT")
  }

  /** A call on a thread of its own. */
  final private class Call(body: => Unit) {
    private val result = new AtomicReference[Option[Throwable]](None)
    private val thread = new Thread(() => result.set(failureOf(body)))
    thread.setDaemon(true)
    thread.start()

    /** Whether it returned, normally or not. */
    def ended(): Boolean           = { thread.join(10000); !thread.isAlive }
    def failure: Option[Throwable] = result.get()
  }

  private def failureOf(body: => Unit): Option[Throwable] =
    try { body; None }
    catch { case e: Throwable => Some(e) }

  private def init(chain: FeatureProvider): Unit = chain.initialize(new ImmutableContext())

  private def reached(latch: CountDownLatch): Boolean = latch.await(10, TimeUnit.SECONDS)

  private def hold(latch: CountDownLatch): Unit = latch.await(10, TimeUnit.SECONDS): Unit

  private def send(member: SdkPackageChild, event: OFProviderEvent): Unit =
    member.emit(event, ProviderEventDetails.builder().build()).await()

  private def ownerOf(chain: LongAwareMultiProvider): ConcurrentLinkedQueue[OFProviderEvent] = {
    val seen = new ConcurrentLinkedQueue[OFProviderEvent]()
    recording.attach(chain, (event, _) => { seen.add(event); () })
    seen
  }

  private def received(seen: ConcurrentLinkedQueue[OFProviderEvent], count: Int): Boolean = {
    val deadline = java.lang.System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
    while (seen.size < count && java.lang.System.nanoTime() < deadline) Thread.sleep(2)
    seen.size >= count
  }

  @scala.annotation.nowarn("msg=deprecated")
  private def stateOf(chain: FeatureProvider): ProviderState = chain.getState

  // `body` blocks on latches; whatever happens, `latches` are opened after it.
  private def blocking(latches: CountDownLatch*)(body: => TestResult): Task[TestResult] =
    ZIO.attemptBlocking {
      try body
      finally latches.foreach(l => (1L to l.getCount).foreach(_ => l.countDown()))
    }

  // One chain: initialized, then an initialize(), a shutdown() and another initialize() released together, then shut
  // down. Whether the member is left up, and the state.
  private def race(): (Boolean, ProviderState) = {
    val member  = new Member("member")
    val chain   = recording.chain(member)
    val barrier = new CyclicBarrier(3)
    init(chain)
    def released(body: => Unit): Call = new Call({ barrier.await(10, TimeUnit.SECONDS); body })
    val calls                         = List(released(init(chain)), released(chain.shutdown()), released(init(chain)))
    calls.foreach(_.ended())
    chain.shutdown()
    (member.isUp, stateOf(chain))
  }

  def spec = suite("MultiProviderBranchesSpec")(
    test("status and configuration events over two cycles reach the owner once each time the status changes") {
      val first  = new Member("first")
      val second = new Member("second")
      val silent = new Silent
      val chain  = recording.chain(first, second, silent)
      val seen   = ownerOf(chain)
      blocking() {
        init(chain)
        // Each is awaited: a status overtaken before it is on its way is not delivered.
        send(first, OFProviderEvent.PROVIDER_ERROR)
        val error = received(seen, 1)
        send(second, OFProviderEvent.PROVIDER_STALE)
        send(first, OFProviderEvent.PROVIDER_CONFIGURATION_CHANGED)
        val changed = received(seen, 2)
        send(first, OFProviderEvent.PROVIDER_READY)
        val stale = received(seen, 3)
        chain.shutdown()
        init(chain)
        send(second, OFProviderEvent.PROVIDER_STALE)
        val after = received(seen, 4)
        chain.shutdown()
        assertTrue(
          error,
          changed,
          stale,
          after,
          seen.asScala.toList == List(
            OFProviderEvent.PROVIDER_ERROR,
            OFProviderEvent.PROVIDER_CONFIGURATION_CHANGED,
            OFProviderEvent.PROVIDER_STALE,
            OFProviderEvent.PROVIDER_STALE
          )
        )
      }
    },
    test("a shutdown() while one member initializes and another fails reaches the one that comes up late") {
      val entered = new CountDownLatch(2)
      val answer  = new CountDownLatch(1)
      val slow    = new Member("slow", _ => { entered.countDown(); hold(answer) })
      val broken  = new Member(
        "broken",
        _ => {
          entered.countDown()
          hold(answer)
          throw new RuntimeException("did not start")
        }
      )
      val chain = recording.chain(slow, broken)
      blocking(answer) {
        val call    = new Call(init(chain))
        val running = reached(entered)
        chain.shutdown()
        answer.countDown()
        val ended = call.ended()
        chain.shutdown()
        assertTrue(running, ended, call.failure.isDefined, !slow.isUp, slow.shutdownCalls == 2)
      }
    },
    test("a member that returns only once it is shut down ends with the chain not READY") {
      val entered = new CountDownLatch(1)
      val stopped = new CountDownLatch(1)
      val member  = new Member("member", _ => { entered.countDown(); hold(stopped) }, _ => stopped.countDown())
      val chain   = recording.chain(member)
      blocking(stopped) {
        val call    = new Call(init(chain))
        val running = reached(entered)
        chain.shutdown()
        val ended = call.ended()
        chain.shutdown()
        assertTrue(running, ended, call.failure.isDefined, stateOf(chain) == ProviderState.NOT_READY, !member.isUp)
      }
    },
    test("a member without a name fails the start before any member is called, and each is shut down") {
      val first  = new Member("first")
      val second = new Member("second")
      val chain  = recording.chain(first, second)
      second.nameless.set(true)
      blocking() {
        val failure = failureOf(init(chain))
        assertTrue(
          failure.map(_.getMessage) == Some("no name"),
          first.shutdownCalls == 1,
          second.shutdownCalls == 1,
          stateOf(chain) == ProviderState.NOT_READY
        )
      }
    },
    test("an initialize() under a running shutdown() comes up, and a further shutdown() reaches its member") {
      val stopping = new CountDownLatch(1)
      val release  = new CountDownLatch(1)
      val member   = new Member("member", onDown = n => if (n == 1) { stopping.countDown(); hold(release) })
      val chain    = recording.chain(member)
      blocking(release) {
        init(chain)
        val old     = new Call(chain.shutdown())
        val running = reached(stopping)
        init(chain)
        val ready = stateOf(chain)
        release.countDown()
        val ended  = old.ended()
        val before = member.shutdownCalls
        chain.shutdown()
        assertTrue(
          running,
          ready == ProviderState.READY,
          ended,
          old.failure.isEmpty,
          before == 1,
          member.shutdownCalls == 2,
          !member.isUp
        )
      }
    },
    test("initialize(), shutdown() and initialize() released together leave nothing up after a last shutdown()") {
      ZIO.attemptBlocking {
        val wrong = List.fill(10)(race()).filterNot(_ == ((false, ProviderState.NOT_READY)))
        assertTrue(wrong == Nil)
      }
    }
  ) @@ TestAspect.withLiveClock @@ TestAspect.timeout(60.seconds) @@ recording.written
}
