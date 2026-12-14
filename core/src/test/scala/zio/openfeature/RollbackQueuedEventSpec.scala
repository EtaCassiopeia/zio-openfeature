package zio.openfeature

import java.util.concurrent.{CountDownLatch, TimeUnit}
import java.util.concurrent.atomic.AtomicBoolean

import dev.openfeature.sdk.{
  ErrorCode,
  EvaluationContext => OFEvaluationContext,
  EventProvider,
  Metadata,
  OpenFeatureAPI,
  ProviderEvaluation,
  ProviderEvent => OFProviderEvent,
  ProviderEventDetails,
  ProviderState,
  Value
}
import zio._
import zio.test._
import zio.openfeature.internal.ProviderEvaluations

/** An event the previous provider reported before a failed swap rolled back to it is superseded by the rollback's
  * re-initialization: once that re-initialization has succeeded, the restored provider is Ready, however late its lane
  * hands the earlier event to the SDK.
  */
object RollbackQueuedEventSpec extends ZIOSpecDefault {

  abstract class Base(name: String) extends EventProvider {
    protected val meta: Metadata       = new Metadata { override def getName: String = name }
    override def getMetadata: Metadata = meta

    override def getBooleanEvaluation(k: String, d: java.lang.Boolean, c: OFEvaluationContext) =
      ProviderEvaluations.of[java.lang.Boolean](d, "DEFAULT")
    override def getStringEvaluation(k: String, d: String, c: OFEvaluationContext): ProviderEvaluation[String] =
      ProviderEvaluations.of[String](d, "DEFAULT")
    override def getIntegerEvaluation(k: String, d: java.lang.Integer, c: OFEvaluationContext) =
      ProviderEvaluations.of[java.lang.Integer](d, "DEFAULT")
    override def getDoubleEvaluation(k: String, d: java.lang.Double, c: OFEvaluationContext) =
      ProviderEvaluations.of[java.lang.Double](d, "DEFAULT")
    override def getObjectEvaluation(k: String, d: Value, c: OFEvaluationContext): ProviderEvaluation[Value] =
      ProviderEvaluations.of[Value](d, "DEFAULT")
  }

  /** The previous provider. Every `initialize()` succeeds at once, so the rollback's re-initialization succeeds.
    *
    * Once armed, the `getMetadata()` the SDK calls to word its "already attached" refusal parks until released. That
    * call runs inside the rollback's rebinding, under the API's write lock, between its refused bind and the bind that
    * restores the slot.
    */
  final class Previous(name: String) extends Base(name) {
    val armed   = new AtomicBoolean(false)
    val reached = new CountDownLatch(1)
    val release = new CountDownLatch(1)

    override def getMetadata: Metadata = {
      if (armed.get() && inRefusedAttach && armed.compareAndSet(true, false)) {
        reached.countDown()
        release.await(10, TimeUnit.SECONDS)
      }
      meta
    }

    private def inRefusedAttach: Boolean = {
      val frames = Thread.currentThread().getStackTrace
      frames.exists(f => f.getClassName == "dev.openfeature.sdk.EventProvider" && f.getMethodName == "attach") &&
      frames.exists(_.getClassName.startsWith("dev.openfeature.sdk.ProviderStateAccess"))
    }

    override def initialize(ctx: OFEvaluationContext): Unit = ()
    override def shutdown(): Unit                           = ()

    def report(event: OFProviderEvent, details: ProviderEventDetails): Unit = emit(event, details).await()
  }

  /** The provider the swap installs: its `initialize()` waits for `proceed`, then throws. */
  final class FailsToStart(name: String) extends Base(name) {
    val entered                                             = new CountDownLatch(1)
    val proceed                                             = new CountDownLatch(1)
    override def initialize(ctx: OFEvaluationContext): Unit = {
      entered.countDown()
      proceed.await(10, TimeUnit.SECONDS)
      throw new RuntimeException(s"$name: cannot start")
    }
    override def shutdown(): Unit = proceed.countDown()
  }

  /** An error's details whose first `getErrorCode()` parks until `release`: the SDK reads the code when it writes the
    * error to the slot's state, so the write waits.
    */
  final class HeldErrorDetails(message: String) extends ProviderEventDetails(ProviderEventDetails.builder()) {
    setMessage(message)
    val reached                          = new CountDownLatch(1)
    val release                          = new CountDownLatch(1)
    private val armed                    = new AtomicBoolean(true)
    override def getErrorCode: ErrorCode = {
      if (armed.compareAndSet(true, false)) {
        reached.countDown()
        release.await(10, TimeUnit.SECONDS)
      }
      super.getErrorCode
    }
  }

  private val Domain = "rollback"
  private val Marker = "after-the-queued-error"
  private val Before = "reported-before-the-re-initialization"

  private def await(l: CountDownLatch): UIO[Boolean] = ZIO.attemptBlocking(l.await(10, TimeUnit.SECONDS)).orDie

  private def slot(api: OpenFeatureAPI): UIO[ProviderState] = ZIO.succeed(api.getClient(Domain).getProviderState)

  def spec = suite("RollbackQueuedEventSpec")(
    test("an error queued on the restored provider's lane before its re-initialization leaves it Ready") {
      val api   = OpenFeatureAPI.createIsolated()
      val a     = new Previous("a")
      val b     = new FailsToStart("b")
      val error = new HeldErrorDetails("a: backend lost")
      ZIO.scoped {
        for {
          _      <- ZIO.addFinalizer(ZIO.succeed { a.release.countDown(); error.release.countDown() })
          ff     <- SharedApiFixtures.syncBuild(api, a, Some(Domain), 10.seconds, owns = true)
          marker <- Promise.make[Nothing, Unit]
          before <- Promise.make[Nothing, Unit]
          _      <- ZIO.acquireRelease(
            ff.onConfigurationChanged((flags, _) =>
              marker.succeed(()).when(flags.contains(Marker)) *> before.succeed(()).when(flags.contains(Before)).unit
            )
          )(identity)
          swap <- ff.setProvider(b).either.fork
          _    <- await(b.entered)
          // b fails; the rollback stops inside its rebinding of a, holding the API's write lock.
          _         <- ZIO.succeed(a.armed.set(true))
          _         <- ZIO.succeed(b.proceed.countDown())
          rebinding <- await(a.reached)
          // a reports a configuration change, then an error. Both reach a's lane before its re-initialization.
          _ <- ZIO.attemptBlocking {
            a.report(
              OFProviderEvent.PROVIDER_CONFIGURATION_CHANGED,
              ProviderEventDetails.builder().flagsChanged(java.util.List.of(Before)).build()
            )
            a.report(OFProviderEvent.PROVIDER_ERROR, error)
          }.orDie
          _ <- ZIO.succeed(a.release.countDown())
          // Were the lane to hand the error to the SDK after the rebinding, its write would wait while the re-init runs.
          reinitialized <- slot(api).repeatUntil(_ == ProviderState.READY).timeout(10.seconds).map(_.isDefined)
          _             <- ZIO.succeed(error.release.countDown())
          result        <- swap.join
          // A later event from a follows the error on its lane: once it is handled, the error has been applied.
          _ <- ZIO
            .attemptBlocking(
              a.report(
                OFProviderEvent.PROVIDER_CONFIGURATION_CHANGED,
                ProviderEventDetails.builder().flagsChanged(java.util.List.of(Marker)).build()
              )
            )
            .orDie
          _         <- marker.await.timeout(10.seconds)
          changed   <- before.isDone
          status    <- ff.providerStatus
          finalSlot <- slot(api)
          // An error a reports now, under the restored registration, still reaches it.
          _ <- ZIO
            .attemptBlocking(
              a.report(OFProviderEvent.PROVIDER_ERROR, ProviderEventDetails.builder().message("now").build())
            )
            .orDie
          later <- slot(api).repeatUntil(_ == ProviderState.ERROR).timeout(10.seconds).map(_.isDefined)
        } yield assertTrue(
          // The configuration change reported with the error is still true after the re-initialization: delivered.
          changed,
          later,
          rebinding,
          reinitialized,
          // The error, reported under the registration the rebinding replaced, never reached the SDK's state.
          error.reached.getCount == 1L,
          result.isLeft,
          finalSlot == ProviderState.READY,
          status == ProviderStatus.Ready
        )
      }
    }
  ) @@ TestAspect.withLiveClock @@ TestAspect.timeout(60.seconds)
}
