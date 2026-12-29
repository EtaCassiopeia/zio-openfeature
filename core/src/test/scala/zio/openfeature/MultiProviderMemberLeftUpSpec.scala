package zio.openfeature

import java.util.concurrent.{CountDownLatch, TimeUnit}
import java.util.concurrent.atomic.AtomicBoolean

import scala.jdk.CollectionConverters._

import zio._
import zio.test._
import zio.openfeature.internal.LongAwareMultiProvider
import dev.openfeature.sdk.multiprovider.MultiProvider
import dev.openfeature.sdk.{FeatureProvider, ImmutableContext, SdkPackageChild}

/** A member of a chain that was shut down does not stay up: not one whose `initialize()` had yet to start, and not one
  * that was still initializing when the chain shut itself down, once the chain's owner shuts it down too.
  *
  * Shared (cross-compiled) test source dir: braces only.
  */
object MultiProviderMemberLeftUpSpec extends ZIOSpecDefault {

  private def chainOf(members: List[FeatureProvider]): LongAwareMultiProvider =
    new LongAwareMultiProvider(members.asJava, MultiProviderStrategy.FirstMatch)

  private def await(latch: CountDownLatch): UIO[Boolean] =
    ZIO.attemptBlocking(latch.await(10, TimeUnit.SECONDS)).orDie

  // As a client does whose first request does not react to an interrupt.
  private def awaitIgnoringInterrupts(latch: CountDownLatch): Unit = {
    var done = false
    while (!done)
      try { latch.await(); done = true }
      catch { case _: InterruptedException => () }
  }

  // At once on a member that is down; bounded, as a chain may shut a late member down on another thread.
  private def goesDown(up: AtomicBoolean): UIO[Boolean] =
    ZIO.succeed(up.get()).repeatUntil(!_).timeout(2.seconds).map(_.isDefined)

  private def nested(chain: LongAwareMultiProvider): LongAwareMultiProvider = chainOf(List(chain))

  private def queuedMember: Task[TestResult] = {
    // The SDK initializes at most this many members at once: with one more, the last one waits for a thread.
    val threads = MultiProvider.INIT_THREADS_COUNT
    val started = new CountDownLatch(threads)
    val answer  = new CountDownLatch(1)
    val up      = new AtomicBoolean(false)
    val busy    = List.tabulate(threads)(i =>
      new SdkPackageChild(s"busy-$i", onInitialize = () => { started.countDown(); answer.await() })
    )
    val queued =
      new SdkPackageChild("queued", onInitialize = () => up.set(true), onShutdown = () => up.set(false))
    val chain = chainOf(busy :+ queued)
    ZIO.scoped {
      for {
        _       <- ZIO.addFinalizer(ZIO.succeed(answer.countDown()))
        init    <- ZIO.attemptBlocking(chain.initialize(new ImmutableContext())).either.fork
        reached <- await(started)
        _       <- ZIO.attemptBlocking(chain.shutdown())
        _       <- ZIO.succeed(answer.countDown())
        _       <- init.join
        _       <- ZIO.attemptBlocking(chain.shutdown())
        down    <- goesDown(up)
      } yield assertTrue(reached, down)
    }
  }

  // The queued member is refused, which fails its chain's initialize(), while the busy ones come up.
  private def nestedWithQueued: Task[TestResult] = {
    val threads = MultiProvider.INIT_THREADS_COUNT
    val started = new CountDownLatch(threads)
    val answer  = new CountDownLatch(1)
    val ups     = List.fill(threads)(new AtomicBoolean(false))
    val busy    = ups.zipWithIndex.map { case (up, i) =>
      new SdkPackageChild(
        s"busy-$i",
        onInitialize = () => { started.countDown(); answer.await(); up.set(true) },
        onShutdown = () => up.set(false)
      )
    }
    val chain = nested(chainOf(busy :+ new SdkPackageChild("queued")))
    ZIO.scoped {
      for {
        _       <- ZIO.addFinalizer(ZIO.succeed(answer.countDown()))
        init    <- ZIO.attemptBlocking(chain.initialize(new ImmutableContext())).either.fork
        reached <- await(started)
        _       <- ZIO.attemptBlocking(chain.shutdown())
        _       <- ZIO.succeed(answer.countDown())
        failed  <- init.join
        cameUp = ups.map(_.get())
        _ <- ZIO.attemptBlocking(chain.shutdown())
      } yield assertTrue(reached, failed.isLeft, cameUp.forall(identity), ups.forall(up => !up.get()))
    }
  }

  private def interruptedInitialize(around: LongAwareMultiProvider => LongAwareMultiProvider): Task[TestResult] = {
    val entered = new CountDownLatch(1)
    val answer  = new CountDownLatch(1)
    val cameUp  = new CountDownLatch(1)
    val up      = new AtomicBoolean(false)
    val member  = new SdkPackageChild(
      "member",
      onInitialize = () => {
        entered.countDown()
        awaitIgnoringInterrupts(answer)
        up.set(true)
        cameUp.countDown()
      },
      onShutdown = () => up.set(false)
    )
    val chain  = around(chainOf(List(member)))
    val caller = new Thread(() =>
      try chain.initialize(new ImmutableContext())
      catch { case _: Throwable => () }
    )
    ZIO.scoped {
      for {
        _        <- ZIO.addFinalizer(ZIO.succeed(answer.countDown()))
        _        <- ZIO.succeed(caller.start())
        reached  <- await(entered)
        _        <- ZIO.succeed(caller.interrupt())
        _        <- ZIO.attemptBlocking(caller.join(10000))
        _        <- ZIO.succeed(answer.countDown())
        finished <- await(cameUp)
        // The chain learns that the member is up a moment after the member does, so its owner may have to ask again.
        down <- (ZIO.attemptBlocking(chain.shutdown()) *> ZIO.succeed(up.get())).repeatUntil(!_).timeout(2.seconds)
      } yield assertTrue(reached, finished, down.isDefined)
    }
  }

  def spec = suite("MultiProviderMemberLeftUpSpec")(
    test("a member still queued for initialize() when the chain is shut down does not stay up") {
      queuedMember
    },
    test("no member of a nested chain with one still queued for initialize() stays up") {
      nestedWithQueued
    },
    test("a member that comes up after an interrupted initialize() is reached by the owner's shutdown()") {
      interruptedInitialize(identity)
    },
    test("a nested chain's member that comes up after an interrupted initialize() is reached by the outer shutdown()") {
      interruptedInitialize(nested)
    }
  ) @@ TestAspect.withLiveClock @@ TestAspect.timeout(60.seconds)
}
