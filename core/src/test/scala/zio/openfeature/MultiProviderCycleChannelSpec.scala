package zio.openfeature

import java.util.concurrent.{CountDownLatch, LinkedBlockingQueue, TimeUnit}
import java.util.concurrent.atomic.{AtomicBoolean, AtomicReference}

import scala.jdk.CollectionConverters._

import zio._
import zio.test._
import zio.openfeature.internal.LongAwareMultiProvider
import dev.openfeature.sdk.{
  EventProviderAccess,
  FeatureProvider,
  ImmutableContext,
  ProviderEvent => OFProviderEvent,
  ProviderState,
  RecordingChild
}

/** Each initialization of a chain takes its members' event channels anew, so that the callback a member reports through
  * tells which initialization the report belongs to.
  *
  * Shared (cross-compiled) test source dir: braces only.
  */
object MultiProviderCycleChannelSpec extends ZIOSpecDefault {

  private val recording = new ChainRecording("cycle-channel")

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

  private def chainOf(member: FeatureProvider): LongAwareMultiProvider =
    recording.chain(member)

  // Not recorded: an event delivered through a callback the chain has released, and a channel the test takes, are not
  // the model's.
  private def unrecorded(member: FeatureProvider): LongAwareMultiProvider =
    new LongAwareMultiProvider(List(member).asJava, MultiProviderStrategy.FirstMatch)

  private def init(chain: FeatureProvider): Unit = chain.initialize(new ImmutableContext())

  private def reached(latch: CountDownLatch): Boolean = latch.await(10, TimeUnit.SECONDS)

  @scala.annotation.nowarn("msg=deprecated")
  private def stateOf(chain: FeatureProvider): ProviderState = chain.getState

  // `body` blocks on latches; whatever happens, `latches` are opened after it.
  private def blocking(latches: CountDownLatch*)(body: => TestResult): Task[TestResult] =
    ZIO.attemptBlocking {
      try body
      finally latches.foreach(l => (1L to l.getCount).foreach(_ => l.countDown()))
    }

  // The messages of the configuration changes the chain itself emits. Attach before the chain is initialized.
  private def changesOf(chain: LongAwareMultiProvider): LinkedBlockingQueue[String] = {
    val seen = new LinkedBlockingQueue[String]()
    recording.attach(
      chain,
      (event, details) =>
        if (event == OFProviderEvent.PROVIDER_CONFIGURATION_CHANGED) {
          seen.add(details.getMessage): Unit
        }
    )
    seen
  }

  private def next(seen: LinkedBlockingQueue[String]): Option[String] = Option(seen.poll(10, TimeUnit.SECONDS))

  private def change(member: RecordingChild, attachment: Int, message: String): Unit =
    member.deliver(attachment, OFProviderEvent.PROVIDER_CONFIGURATION_CHANGED, message)

  def spec = suite("MultiProviderCycleChannelSpec")(
    test("after a second initialize() a member's STALE counts, and an earlier READY does not undo it") {
      val member = new RecordingChild("member")
      val chain  = unrecorded(member)
      blocking() {
        init(chain)
        init(chain)
        val attachments = member.attachments
        member.emitStale()
        val stale = stateOf(chain)
        member.deliver(1, OFProviderEvent.PROVIDER_READY, "from the first initialization")
        assertTrue(attachments == 2, stale == ProviderState.STALE, stateOf(chain) == ProviderState.STALE)
      }
    },
    test("a configuration change outlives a second initialize() but not a shutdown()") {
      val member = new RecordingChild("member")
      val chain  = unrecorded(member)
      val seen   = changesOf(chain)
      blocking() {
        init(chain)
        init(chain)
        change(member, 1, "before the second initialize")
        val kept = next(seen)
        chain.shutdown()
        init(chain)
        // Reported before the shutdown, one initialization earlier or two.
        change(member, 1, "two initializations before")
        change(member, 2, "before the shutdown")
        change(member, 3, "after the shutdown")
        val first = next(seen)
        // A second change that is forwarded: by now the dropped one would have arrived.
        change(member, 3, "later")
        val second = next(seen)
        assertTrue(
          kept == Some("before the second initialize"),
          first == Some("after the shutdown"),
          second == Some("later")
        )
      }
    },
    test("an initialize() that joins a running one keeps the attachment, and the member's events count") {
      val entered = new CountDownLatch(1)
      val answer  = new CountDownLatch(1)
      val armed   = new AtomicBoolean(true)
      val member  = new RecordingChild(
        "member",
        onInitialize = () =>
          if (armed.compareAndSet(true, false)) {
            entered.countDown()
            answer.await(10, TimeUnit.SECONDS): Unit
          }
      )
      val chain = chainOf(member)
      blocking(answer) {
        val first   = new Call(init(chain))
        val running = reached(entered)
        init(chain)
        answer.countDown()
        val ended       = first.ended()
        val attachments = member.attachments
        val detaches    = member.detaches
        member.emitStale()
        assertTrue(
          running,
          ended,
          first.failure.isEmpty,
          attachments == 1,
          detaches == 0,
          stateOf(chain) == ProviderState.STALE
        )
      }
    },
    test("whatever takes a member's channel right after the chain releases it keeps it, also after shutdown()") {
      val armed  = new AtomicBoolean(false)
      val taken  = new LinkedBlockingQueue[String]()
      val holder = new AtomicReference[RecordingChild]()
      // Nothing here may wait for the chain: detach() runs while the chain holds its lock.
      val member = new RecordingChild(
        "member",
        afterDetach = () =>
          if (armed.compareAndSet(true, false))
            EventProviderAccess.attach(
              holder.get(),
              (_, details) => taken.add(details.getMessage): Unit
            )
      )
      holder.set(member)
      val chain = unrecorded(member)
      blocking() {
        init(chain)
        armed.set(true)
        init(chain)
        member.emitStale()
        val first = next(taken)
        val state = stateOf(chain)
        chain.shutdown()
        val held = EventProviderAccess.attached(member)
        member.emitStale()
        val second = next(taken)
        assertTrue(
          first == Some("stale"),
          state == ProviderState.READY,
          held,
          second == Some("stale"),
          member.detaches == 1
        )
      }
    },
    test("a channel taken by an overtaken initialize() is taken again for the newer initialization") {
      val parked = new CountDownLatch(1)
      val resume = new CountDownLatch(1)
      val member = new RecordingChild(
        "member",
        onAttached = n =>
          if (n == 1) {
            parked.countDown()
            resume.await(10, TimeUnit.SECONDS): Unit
          }
      )
      val chain = chainOf(member)
      blocking(resume) {
        val first = new Call(init(chain))
        val held  = reached(parked)
        chain.shutdown()
        init(chain)
        resume.countDown()
        val ended = first.ended()
        member.emitStale()
        assertTrue(held, ended, first.failure.isDefined, stateOf(chain) == ProviderState.STALE)
      }
    },
    test("a channel taken again is moved on when the chain is initialized once more without a shutdown()") {
      val parked                                                  = new CountDownLatch(1)
      val resume                                                  = new CountDownLatch(1)
      val parkedAgain                                             = new CountDownLatch(1)
      val resumeAgain                                             = new CountDownLatch(1)
      def hold(here: CountDownLatch, until: CountDownLatch): Unit = {
        here.countDown()
        until.await(10, TimeUnit.SECONDS): Unit
      }
      val member = new RecordingChild(
        "member",
        onAttached = n =>
          if (n == 1) hold(parked, resume)
          else if (n == 2) hold(parkedAgain, resumeAgain)
      )
      val chain = chainOf(member)
      blocking(resume, resumeAgain) {
        val first = new Call(init(chain))
        val held  = reached(parked)
        chain.shutdown()
        init(chain)
        resume.countDown()
        val heldAgain = reached(parkedAgain)
        init(chain)
        resumeAgain.countDown()
        val ended = first.ended()
        member.emitStale()
        val state = stateOf(chain)
        chain.shutdown()
        assertTrue(
          held,
          heldAgain,
          ended,
          first.failure.isDefined,
          state == ProviderState.STALE,
          !EventProviderAccess.attached(member)
        )
      }
    }
  ) @@ TestAspect.withLiveClock @@ TestAspect.timeout(60.seconds) @@ recording.written
}
