package zio.openfeature

import java.util.concurrent.{CountDownLatch, TimeUnit}
import java.util.concurrent.atomic.{AtomicBoolean, AtomicInteger, AtomicReference}

import zio._
import zio.test._
import dev.openfeature.sdk.{
  EventProviderAccess,
  FeatureProvider,
  ImmutableContext,
  Metadata,
  OpenFeatureAPI,
  SdkPackageChild
}

/** A chain whose `initialize()` ends with an `Error` cleans up as one that ends with an exception does: every member is
  * shut down once and its event channel is released.
  *
  * Shared (cross-compiled) test source dir: braces only.
  */
object ChainInitializeErrorSpec extends ZIOSpecDefault {

  /** `getMetadata` needs a class that is not on the class path. */
  final private class Unlinkable(error: Error, shutdowns: AtomicInteger)
      extends SdkPackageChild("unlinkable", onShutdown = () => shutdowns.incrementAndGet(): Unit) {
    override def getMetadata: Metadata = throw error
  }

  private def cleansUp(order: (FeatureProvider, FeatureProvider) => List[FeatureProvider]): TestResult = {
    val error        = new NoClassDefFoundError("com/vendor/BuildInfo")
    val healthyDowns = new AtomicInteger(0)
    val brokenDowns  = new AtomicInteger(0)
    val healthy      = new SdkPackageChild("healthy", onShutdown = () => healthyDowns.incrementAndGet(): Unit)
    val chain        = FeatureFlags.multiProvider(order(healthy, new Unlinkable(error, brokenDowns)))
    // `Try` would let the LinkageError through.
    val failed =
      try { chain.initialize(new ImmutableContext()); false }
      catch { case e: Throwable => e eq error }
    val stillHeld = EventProviderAccess.attached(healthy)
    assertTrue(failed, !stillHeld, healthyDowns.get() == 1, brokenDowns.get() == 1)
  }

  private def chainOf(members: FeatureProvider*): FeatureProvider = FeatureFlags.multiProvider(members.toList)

  private def failureOf(body: => Unit): Option[Throwable] =
    try { body; None }
    catch { case e: Throwable => Some(e) }

  private def counting(name: String, shutdowns: AtomicInteger): SdkPackageChild =
    new SdkPackageChild(name, onShutdown = () => shutdowns.incrementAndGet(): Unit)

  // A member whose channel is already held, so that attaching reads its name to word the refusal.
  private def held(broken: AtomicBoolean, error: Error, shutdowns: AtomicInteger): SdkPackageChild = {
    val member = new SdkPackageChild("held", onShutdown = () => shutdowns.incrementAndGet(): Unit) {
      override def getMetadata: Metadata = if (broken.get()) throw error else super.getMetadata
    }
    EventProviderAccess.attach(member, (_, _) => ())
    member
  }

  // Runs `call` on a thread of its own, where creating the threads `refused` picks, by their order of creation, fails
  // as it does at the process's thread limit. That covers the chain's threads and the SDK pool's alike.
  private def atThreadLimit(refused: Int => Boolean)(call: => Unit): (Thread, AtomicReference[Option[Throwable]]) = {
    val created = new AtomicInteger(0)
    val limit   = new InheritableThreadLocal[String] {
      override def childValue(parent: String): String =
        if (refused(created.getAndIncrement())) throw new OutOfMemoryError("unable to create native thread") else null
    }
    val thrown = new AtomicReference[Option[Throwable]](None)
    val caller = new Thread(() => {
      limit.set("armed")
      thrown.set(failureOf(call))
    })
    caller.setDaemon(true)
    caller.start()
    (caller, thrown)
  }

  private def returned(caller: Thread): Boolean = {
    caller.join(10000)
    !caller.isAlive
  }

  def spec = suite("ChainInitializeErrorSpec")(
    test("every member is shut down and released when the last member's metadata cannot be linked") {
      cleansUp((healthy, broken) => List(healthy, broken))
    },
    test("every member is shut down and released when the first member's metadata cannot be linked") {
      cleansUp((healthy, broken) => List(broken, healthy))
    },
    test("a member whose attach fails has every member shut down, once") {
      val aDowns = new AtomicInteger(0)
      val bDowns = new AtomicInteger(0)
      val cDowns = new AtomicInteger(0)
      val b      = new SdkPackageChild("b", onShutdown = () => bDowns.incrementAndGet(): Unit, attachFails = true)
      val chain  = chainOf(counting("a", aDowns), b, counting("c", cDowns))
      val failed = failureOf(chain.initialize(new ImmutableContext()))
      val downs  = List(aDowns.get(), bDowns.get(), cDowns.get())
      chain.shutdown()
      assertTrue(
        failed.exists(_.getMessage == "attach failed"),
        downs == List(1, 1, 1),
        List(aDowns.get(), bDowns.get(), cDowns.get()) == List(1, 1, 1)
      )
    },
    test("a held member whose name cannot be linked has every member shut down and released") {
      val error        = new NoClassDefFoundError("com/vendor/BuildInfo")
      val healthyDowns = new AtomicInteger(0)
      val heldDowns    = new AtomicInteger(0)
      val healthy      = counting("healthy", healthyDowns)
      val chain        = chainOf(healthy, held(new AtomicBoolean(true), error, heldDowns))
      val failed       = failureOf(chain.initialize(new ImmutableContext()))
      val stillHeld    = EventProviderAccess.attached(healthy)
      assertTrue(failed.exists(_ eq error), !stillHeld, healthyDowns.get() == 1, heldDowns.get() == 1)
    },
    test("a retry that succeeds after such a failure shuts each member down once more") {
      val error        = new NoClassDefFoundError("com/vendor/BuildInfo")
      val broken       = new AtomicBoolean(true)
      val healthyDowns = new AtomicInteger(0)
      val heldDowns    = new AtomicInteger(0)
      val chain        = chainOf(counting("healthy", healthyDowns), held(broken, error, heldDowns))
      val first        = failureOf(chain.initialize(new ImmutableContext()))
      broken.set(false)
      val second = failureOf(chain.initialize(new ImmutableContext()))
      chain.shutdown()
      assertTrue(first.exists(_ eq error), second.isEmpty, healthyDowns.get() == 2, heldDowns.get() == 2)
    },
    test("a member's shutdown failure is suppressed on the start's error") {
      val error                     = new NoClassDefFoundError("com/vendor/BuildInfo")
      val cleanupFailure: Throwable = new RuntimeException("shutdown failed")
      val failing                   = new SdkPackageChild("failing", onShutdown = () => throw cleanupFailure)
      val chain                     = chainOf(failing, new Unlinkable(error, new AtomicInteger(0)))
      val failed                    = failureOf(chain.initialize(new ImmutableContext()))
      assertTrue(failed.exists(_ eq error), error.getSuppressed.toList == List(cleanupFailure))
    },
    test("an Error from a member's shutdown is suppressed on the start's error and the others are still shut down") {
      val error                   = new NoClassDefFoundError("com/vendor/BuildInfo")
      val cleanupError: Throwable = new AssertionError("shut down before it started")
      val healthyDowns            = new AtomicInteger(0)
      val broken                  = new SdkPackageChild("broken", onShutdown = () => throw cleanupError) {
        override def getMetadata: Metadata = throw error
      }
      val chain  = chainOf(broken, counting("healthy", healthyDowns))
      val failed = failureOf(chain.initialize(new ImmutableContext()))
      assertTrue(
        failed.exists(_ eq error),
        healthyDowns.get() == 1,
        error.getSuppressed.toList.map(_.getCause) == List(cleanupError)
      )
    },
    test("after setProviderAndWait fails, a new chain over the healthy member finds it already shut down") {
      val error        = new NoClassDefFoundError("com/vendor/BuildInfo")
      val healthyDowns = new AtomicInteger(0)
      val healthy      = counting("healthy", healthyDowns)
      val api          = OpenFeatureAPI.createIsolated()
      val failed       =
        failureOf(api.setProviderAndWait(chainOf(healthy, new Unlinkable(error, new AtomicInteger(0)))))
      val beforeSecond = healthyDowns.get()
      api.setProviderAndWait(chainOf(healthy))
      api.shutdown()
      assertTrue(failed.exists(_ eq error), beforeSecond == 1, healthyDowns.get() == 2)
    },
    test("a failed start whose cleanup is still running does not shut down the next initialization") {
      val attempts = new AtomicInteger(0)
      val downs    = new AtomicInteger(0)
      val entered  = new CountDownLatch(1)
      val release  = new CountDownLatch(1)
      val member   = new SdkPackageChild(
        "a",
        onInitialize = () => if (attempts.incrementAndGet() == 1) throw new RuntimeException("first start fails"),
        onShutdown = () =>
          if (downs.incrementAndGet() == 1) {
            entered.countDown()
            release.await(30, TimeUnit.SECONDS): Unit
          }
      )
      val chain = chainOf(member)
      val first = new Thread(() => failureOf(chain.initialize(new ImmutableContext())): Unit)
      try {
        first.start()
        val cleaningUp = entered.await(10, TimeUnit.SECONDS)
        val second     = failureOf(chain.initialize(new ImmutableContext()))
        release.countDown()
        val done = returned(first)
        assertTrue(cleaningUp, second.isEmpty, done, downs.get() == 1)
      } finally release.countDown()
    },
    test("initialize with every thread refused fails with that error and shuts every member down") {
      val aDowns           = new AtomicInteger(0)
      val bDowns           = new AtomicInteger(0)
      val chain            = chainOf(counting("a", aDowns), counting("b", bDowns))
      val (caller, thrown) = atThreadLimit(_ => true)(chain.initialize(new ImmutableContext()))
      val done             = returned(caller)
      assertTrue(
        done,
        thrown.get().exists(_.isInstanceOf[OutOfMemoryError]),
        aDowns.get() == 1,
        bDowns.get() == 1
      )
    },
    test("shutdown with only the second of three threads refused reaches all three") {
      val aDowns  = new AtomicInteger(0)
      val cDowns  = new AtomicInteger(0)
      val bRanOn  = new AtomicReference[List[Thread]](Nil)
      val refused =
        new SdkPackageChild("b", onShutdown = () => bRanOn.updateAndGet(Thread.currentThread() :: _): Unit)
      val chain = chainOf(counting("a", aDowns), refused, counting("c", cDowns))
      chain.initialize(new ImmutableContext())
      val (caller, thrown) = atThreadLimit(_ == 1)(chain.shutdown())
      val done             = returned(caller)
      assertTrue(
        done,
        thrown.get().isEmpty,
        List(aDowns.get(), cDowns.get()) == List(1, 1),
        bRanOn.get() == List(caller)
      )
    },
    test("a refused member that never returns does not keep back one that has a thread") {
      val release = new CountDownLatch(1)
      val bDown   = new CountDownLatch(1)
      val a       = new SdkPackageChild("a", onShutdown = () => release.await(30, TimeUnit.SECONDS): Unit)
      val b       = new SdkPackageChild("b", onShutdown = () => bDown.countDown())
      val chain   = chainOf(a, b)
      chain.initialize(new ImmutableContext())
      try {
        val (caller, thrown) = atThreadLimit(_ == 0)(chain.shutdown())
        val reached          = bDown.await(10, TimeUnit.SECONDS)
        val blocked          = caller.isAlive
        release.countDown()
        val done = returned(caller)
        assertTrue(reached, blocked, done, thrown.get().isEmpty)
      } finally release.countDown()
    },
    test("a refused member's exception is rethrown and the members after it are still shut down") {
      val boom   = new RuntimeException("a shutdown failed")
      val bDowns = new AtomicInteger(0)
      val a      = new SdkPackageChild("a", onShutdown = () => throw boom)
      val chain  = chainOf(a, counting("b", bDowns))
      chain.initialize(new ImmutableContext())
      val (caller, thrown) = atThreadLimit(_ => true)(chain.shutdown())
      val done             = returned(caller)
      assertTrue(done, thrown.get().exists(_ eq boom), bDowns.get() == 1)
    }
  ) @@ TestAspect.withLiveClock @@ TestAspect.timeout(60.seconds)
}
