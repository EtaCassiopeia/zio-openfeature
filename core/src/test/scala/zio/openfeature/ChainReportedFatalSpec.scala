package zio.openfeature

import java.util.concurrent.{CountDownLatch, TimeUnit}
import java.util.concurrent.atomic.{AtomicInteger, AtomicReference}

import zio._
import zio.test._
import dev.openfeature.sdk.{
  ErrorCode => OFErrorCode,
  FeatureProvider,
  ImmutableContext,
  ProviderEvent => OFProviderEvent,
  ProviderEventDetails,
  SdkPackageChild
}
import dev.openfeature.sdk.exceptions.FatalError

/** A `FATAL` a started member reported counts when another member's `initialize()` then fails.
  *
  * Shared (cross-compiled) test source dir: braces only.
  */
object ChainReportedFatalSpec extends ZIOSpecDefault {

  /** A chain of a member that is up at once and one whose first `initialize()` waits to be released. `upFails` and
    * `slowFails` are given the number of the call, from 1, and run as the last step of it.
    */
  final private class Starting(upFails: Int => Unit = _ => (), slowFails: Int => Unit = _ => ()) {
    val upInits   = new AtomicInteger(0)
    val slowInits = new AtomicInteger(0)

    private val started   = new CountDownLatch(1)
    private val entered   = new CountDownLatch(1)
    private val answer    = new CountDownLatch(1)
    private val startedOn = new AtomicReference[Thread](null)

    private val up = new SdkPackageChild(
      "up",
      onInitialize = () => {
        val n = upInits.incrementAndGet()
        startedOn.set(Thread.currentThread())
        started.countDown()
        upFails(n)
      }
    )

    private val slow = new SdkPackageChild(
      "slow",
      onInitialize = () => {
        val n = slowInits.incrementAndGet()
        entered.countDown()
        answer.await(10, TimeUnit.SECONDS)
        slowFails(n)
      }
    )

    val provider: FeatureProvider = FeatureFlags.multiProvider(List[FeatureProvider](up, slow))

    def release(): Unit = answer.countDown()

    /** `up` reports once its `initialize()` has returned, while the other one still starts; then that one returns. */
    def reportWhileStarting(reports: (OFProviderEvent, ProviderEventDetails)*): Task[Unit] =
      ZIO.attemptBlocking {
        require(started.await(10, TimeUnit.SECONDS), "up did not start")
        require(entered.await(10, TimeUnit.SECONDS), "slow did not start")
        // A pool thread whose task has ended waits on the pool's queue.
        def idle     = startedOn.get().getStackTrace.exists(_.getClassName.contains("LinkedBlockingQueue"))
        val deadline = java.lang.System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (!idle && java.lang.System.nanoTime() < deadline) Thread.sleep(1)
        reports.foreach { case (event, details) => up.emit(event, details).await() }
        answer.countDown()
      }
  }

  private def details(message: String, code: Option[OFErrorCode] = None): ProviderEventDetails = {
    val b = ProviderEventDetails.builder()
    b.message(message)
    code.foreach(c => b.errorCode(c))
    b.build()
  }

  private val refused =
    (OFProviderEvent.PROVIDER_ERROR, details("credentials refused", Some(OFErrorCode.PROVIDER_FATAL)))

  private val back = (OFProviderEvent.PROVIDER_READY, details("back"))

  private val failingSlow: Int => Unit = _ => throw new RuntimeException("slow did not start")

  private def failureOf(body: => Unit): Option[Throwable] =
    try { body; None }
    catch { case e: Throwable => Some(e) }

  private def causeOf(result: Either[FeatureFlagError, FeatureFlags]): Option[Throwable] =
    result.left.toOption.collect { case FeatureFlagError.ProviderInitializationFailed(cause) => cause }

  // What the second and third `getClient` of a registry over `chain` failed with, the first having seen `reports`.
  private def threeGets(chain: Starting, reports: (OFProviderEvent, ProviderEventDetails)*) =
    ZIO.scoped {
      for {
        env <- FeatureFlagRegistry.fromProvider(chain.provider).build
        _   <- ZIO.addFinalizer(ZIO.succeed(chain.release()))
        registry = env.get[FeatureFlagRegistry]
        first  <- registry.getClient("d").either.fork
        _      <- chain.reportWhileStarting(reports: _*)
        one    <- first.join
        second <- registry.getClient("d").either
        third  <- registry.getClient("d").either
      } yield (one.isLeft, causeOf(second), causeOf(third))
    }

  def spec = suite("ChainReportedFatalSpec")(
    test("the chain throws the reported message, with the other member's failure suppressed") {
      val plain: Throwable = new RuntimeException("slow did not start")
      val chain            = new Starting(slowFails = _ => throw plain)
      for {
        call    <- ZIO.attemptBlocking(failureOf(chain.provider.initialize(new ImmutableContext()))).fork
        _       <- chain.reportWhileStarting(refused)
        failure <- call.join
      } yield assertTrue(
        failure.exists(_.isInstanceOf[FatalError]),
        failure.map(_.getMessage) == Some("credentials refused"),
        failure.map(_.getSuppressed.toList) == Some(List(plain))
      )
    },
    test("a registry initializes such a chain once") {
      val chain = new Starting(slowFails = failingSlow)
      threeGets(chain, refused).map { case (firstFailed, _, _) =>
        assertTrue(firstFailed, chain.upInits.get() == 1, chain.slowInits.get() == 1)
      }
    },
    test("a member that reported READY again before the other one fails leaves the chain to be retried") {
      val chain = new Starting(slowFails = failingSlow)
      threeGets(chain, refused, back).map { case (firstFailed, _, _) =>
        assertTrue(firstFailed, chain.upInits.get() == 3, chain.slowInits.get() == 3)
      }
    },
    test("a chain retried because it came up in ERROR is final once a member refuses fatally") {
      val chain = new Starting(upFails = n => if (n > 1) throw new FatalError("bad credentials"))
      threeGets(chain, (OFProviderEvent.PROVIDER_ERROR, details("backend refused"))).map {
        case (firstFailed, second, third) =>
          assertTrue(
            firstFailed,
            second.map(_.getMessage) == Some("bad credentials"),
            third.map(_.getMessage) == Some("Provider is in a fatal state and is not initialized again"),
            chain.upInits.get() == 2
          )
      }
    }
  ) @@ TestAspect.withLiveClock @@ TestAspect.timeout(60.seconds)
}
