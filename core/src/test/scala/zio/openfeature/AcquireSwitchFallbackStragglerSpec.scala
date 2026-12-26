package zio.openfeature

import java.util.concurrent.{CountDownLatch, TimeUnit}
import java.util.concurrent.atomic.AtomicBoolean

import zio._
import zio.test._
import zio.openfeature.internal.ProviderEvaluations
import dev.openfeature.sdk.{
  EvaluationContext => OFEvaluationContext,
  EventProvider,
  FeatureProvider,
  Metadata,
  ProviderEventDetails,
  ProviderState,
  Value
}
import dev.openfeature.sdk.multiprovider.MultiProvider

// `fromAcquireAsync` forwards the fallback's events only while the fallback is the wrapper's delegate. An event the
// fallback emitted before the switch belongs to the fallback even when it reaches the slot after the switch: it must
// not be reported under the stack's name, nor override the stack's own later state.
object AcquireSwitchFallbackStragglerSpec extends ZIOSpecDefault {

  private val FallbackError = "fallback error emitted before the switch"
  private val StackName     = MultiProvider.getNAME
  private val bound         = 20.seconds

  /** Answers `answer` for every boolean flag; emits only when told to. `shutdownEntered` marks the switch shutting it
    * down, which the switch does right after it flips.
    */
  final private class CueProvider(name: String, answer: Boolean) extends EventProvider {
    val shutdownEntered = new CountDownLatch(1)

    @scala.annotation.nowarn("msg=deprecated")
    override def getMetadata: Metadata = new Metadata { def getName: String = name }
    @scala.annotation.nowarn("msg=deprecated")
    override def getState: ProviderState                    = ProviderState.READY
    override def initialize(ctx: OFEvaluationContext): Unit = ()
    override def shutdown(): Unit                           = {
      shutdownEntered.countDown()
      super.shutdown()
    }
    override def getBooleanEvaluation(k: String, d: java.lang.Boolean, c: OFEvaluationContext) =
      ProviderEvaluations.of[java.lang.Boolean](java.lang.Boolean.valueOf(answer), "STATIC")
    override def getStringEvaluation(k: String, d: String, c: OFEvaluationContext) =
      ProviderEvaluations.of(d, "DEFAULT")
    override def getIntegerEvaluation(k: String, d: java.lang.Integer, c: OFEvaluationContext) =
      ProviderEvaluations.of(d, "DEFAULT")
    override def getDoubleEvaluation(k: String, d: java.lang.Double, c: OFEvaluationContext) =
      ProviderEvaluations.of(d, "DEFAULT")
    override def getObjectEvaluation(k: String, d: Value, c: OFEvaluationContext) =
      ProviderEvaluations.of(d, "DEFAULT")
  }

  /** An ordinary error's details whose first message read parks the reading thread until `release`. The wrapper reads
    * the message of a forwarded PROVIDER_ERROR before it checks that the sender is still its delegate and enqueues the
    * event, so the hold spans the switch. Later reads return at once.
    */
  final private class HeldDetails(b: ProviderEventDetails.ProviderEventDetailsBuilder[_, _])
      extends ProviderEventDetails(b) {
    val reached       = new CountDownLatch(1)
    val release       = new CountDownLatch(1)
    private val armed = new AtomicBoolean(true)

    override def getMessage: String = {
      if (armed.compareAndSet(true, false)) {
        reached.countDown()
        release.await(60, TimeUnit.SECONDS)
      }
      super.getMessage
    }
  }

  private def heldError(): HeldDetails = {
    val b = ProviderEventDetails.builder()
    b.message(FallbackError)
    new HeldDetails(b)
  }

  private def details(message: String): ProviderEventDetails = {
    val b = ProviderEventDetails.builder()
    b.message(message)
    b.build()
  }

  private def latch(l: CountDownLatch, what: String): Task[Unit] =
    ZIO.attemptBlocking(l.await(bound.toMillis, TimeUnit.MILLISECONDS)).flatMap { ok =>
      ZIO.unless(ok)(ZIO.fail(new RuntimeException(s"timed out waiting for $what"))).unit
    }

  def spec = suite("AcquireSwitchFallbackStragglerSpec")(
    test("a fallback ERROR that reaches the slot after the switch is neither reported as the stack's nor sticks") {
      ZIO.scoped {
        for {
          gate      <- Promise.make[Nothing, Unit]
          fallbacks <- Ref.make(Vector.empty[CueProvider])
          real = new CueProvider("real", answer = true)
          env <- FeatureFlags
            .fromAcquireAsync(
              gate.await.as(real: FeatureProvider),
              ZIO.succeed(new CueProvider("fallback", answer = false)).tap(p => fallbacks.update(_ :+ p)),
              FeatureFlagsConfig.default.withIsolatedApi,
              AcquireConfig.default
            )
            .build
          ff    = env.get[FeatureFlags]
          admin = env.get[FeatureFlagsAdmin]
          fallback <- fallbacks.get.map(_.head)
          errors   <- Ref.make(Vector.empty[(String, Option[String])])
          stale    <- Promise.make[Nothing, Unit]
          ready    <- Promise.make[Nothing, Unit]
          changed  <- Promise.make[Nothing, Unit]
          _        <- admin.on(
            ProviderEventType.Error,
            {
              case ProviderEvent.Error(_, m, _, message, _) => errors.update(_ :+ (m.name -> message))
              case _                                        => ZIO.unit
            }
          )
          _ <- admin.on(
            ProviderEventType.Stale,
            {
              case ProviderEvent.Stale(_, m, _) => stale.succeed(()).when(m.name == StackName).unit
              case _                            => ZIO.unit
            }
          )
          _ <- admin.on(
            ProviderEventType.Ready,
            {
              case ProviderEvent.Ready(m, _) =>
                stale.isDone.flatMap(seen => ready.succeed(()).when(seen && m.name == StackName)).unit
              case _ => ZIO.unit
            }
          )
          _ <- admin.on(
            ProviderEventType.ConfigurationChanged,
            {
              case ProviderEvent.ConfigurationChanged(_, m, _) => changed.succeed(()).when(m.name == StackName).unit
              case _                                           => ZIO.unit
            }
          )
          // The fallback's ERROR is held in the wrapper's callback, before its delegate check.
          error = heldError()
          emitted <- ZIO.succeed(fallback.emitProviderError(error))
          _       <- latch(error.reached, "the fallback's ERROR to reach the wrapper")
          // The switch flips to the stack, then shuts the fallback down.
          _ <- gate.succeed(())
          _ <- latch(fallback.shutdownEntered, "the switch to shut the fallback down")
          // The stack's own events after the switch: its real provider goes STALE, then recovers.
          _ <- ZIO.succeed(real.emitProviderStale(details("real provider stale")))
          _ <- stale.await.timeoutFail(new RuntimeException("the stack's STALE never arrived"))(bound)
          _ <- ZIO.succeed(real.emitProviderReady(details("real provider recovered")))
          _ <- ready.await.timeoutFail(new RuntimeException("the stack's READY never arrived"))(bound)
          // Let the fallback's held ERROR go, and wait until its forwarding has ended.
          _ <- ZIO.succeed(error.release.countDown())
          _ <- ZIO.attemptBlocking(emitted.await())
          // A marker through the same ordered lane: once the stack's CONFIGURATION_CHANGED is delivered, anything the
          // fallback's forwarding enqueued before it has been delivered too.
          _ <- ZIO.succeed(real.emitProviderConfigurationChanged(details("marker")))
          _ <- changed.await.timeoutFail(new RuntimeException("the marker never arrived"))(bound)
          // The switch turns Live once the fallback's shutdown() returns, which waits for the forwarding held above.
          live <- env
            .get[AcquireStatus]
            .get
            .repeatUntil(_ == AcquireState.Live)
            .timeout(bound)
            .map(_.getOrElse(AcquireState.Constructing))
          served <- ff.boolean("flag", false)
          status <- ff.providerStatus
          seen   <- errors.get
        } yield assertTrue(
          live == AcquireState.Live,
          served,
          !seen.contains(StackName -> Some(FallbackError)),
          status == ProviderStatus.Ready
        )
      }
    }
  ) @@ TestAspect.withLiveClock @@ TestAspect.timeout(2.minutes)
}
