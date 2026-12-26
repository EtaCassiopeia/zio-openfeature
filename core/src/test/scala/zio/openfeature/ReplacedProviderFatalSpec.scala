package zio.openfeature

import java.util.concurrent.{CountDownLatch, TimeUnit}

import zio._
import zio.test._
import zio.openfeature.internal.{FeatureFlagsFactories, LifecycleProbe, ProviderEvaluations, ProviderStatusMachine}
import dev.openfeature.sdk.{
  ErrorCode => OFErrorCode,
  EvaluationContext => OFEvaluationContext,
  EventDetails,
  FeatureProvider,
  Metadata,
  OpenFeatureAPI,
  ProviderEvent => OFProviderEvent,
  ProviderState,
  Value
}
import dev.openfeature.sdk.exceptions.GeneralError

/** A fatal error of a provider that is no longer installed does not make the installed provider Fatal. The SDK runs a
  * handler on its own executor some time after it picked it, so a FATAL that passed the bridge's identity guard can
  * reach the status step only after a swap, or a failed swap's rollback, has changed the installed provider; the tests
  * hold one there, as a starved handler thread would.
  */
object ReplacedProviderFatalSpec extends ZIOSpecDefault {

  private class Named(name: String, failInit: Boolean = false) extends FeatureProvider {
    @scala.annotation.nowarn("msg=deprecated")
    override def getMetadata: Metadata                      = new Metadata { def getName: String = name }
    override def getState: ProviderState                    = ProviderState.READY
    override def initialize(ctx: OFEvaluationContext): Unit = if (failInit) throw new GeneralError(s"$name: no")
    override def shutdown(): Unit                           = ()
    override def getBooleanEvaluation(key: String, default: java.lang.Boolean, ctx: OFEvaluationContext) =
      ProviderEvaluations.of[java.lang.Boolean](java.lang.Boolean.TRUE, "STATIC")
    override def getStringEvaluation(key: String, default: String, ctx: OFEvaluationContext) =
      ProviderEvaluations.of(default, "DEFAULT")
    override def getIntegerEvaluation(key: String, default: java.lang.Integer, ctx: OFEvaluationContext) =
      ProviderEvaluations.of(default, "DEFAULT")
    override def getDoubleEvaluation(key: String, default: java.lang.Double, ctx: OFEvaluationContext) =
      ProviderEvaluations.of(default, "DEFAULT")
    override def getObjectEvaluation(key: String, default: Value, ctx: OFEvaluationContext) =
      ProviderEvaluations.of(default, "DEFAULT")
  }

  /** A PROVIDER_FATAL error as the SDK stamps it for `name`. */
  private def fatal(name: String): EventDetails =
    EventDetails
      .builder()
      .providerName(name)
      .errorCode(OFErrorCode.PROVIDER_FATAL)
      .message(s"$name: irrecoverable")
      .build()
      .asInstanceOf[EventDetails]

  private val HeldFatal = LifecycleProbe.Point.ApplySignal(ProviderStatusMachine.Signal.EventError(true))

  /** Holds `point` once armed; with `bound` (reached, release), also holds the swap once it has bound the new provider.
    */
  final private class Holds(
    point: LifecycleProbe.Point,
    reached: Promise[Nothing, Unit],
    release: Promise[Nothing, Unit],
    bound: Option[(Promise[Nothing, Unit], Promise[Nothing, Unit])]
  ) extends LifecycleProbe {
    val armed                                  = new java.util.concurrent.atomic.AtomicBoolean(false)
    def at(p: LifecycleProbe.Point): UIO[Unit] =
      ZIO.suspendSucceed {
        if (p == point && armed.compareAndSet(true, false)) reached.succeed(()) *> release.await
        else if (p == LifecycleProbe.Point.SdkBind)
          ZIO.foreachDiscard(bound) { case (at, go) => at.succeed(()) *> go.await }
        else ZIO.unit
      }
  }

  /** An instance serving `first`, whose own READY has been handled. */
  private def onFirst(probe: LifecycleProbe): ZIO[Scope, Throwable, FeatureFlagsLive] = {
    val ready = new CountDownLatch(1)
    FeatureFlagsFactories
      .build(
        new Named("first"),
        domain = Some(s"replaced-fatal-${java.util.UUID.randomUUID()}"),
        version = None,
        initialHooks = Nil,
        statusRef = None,
        addShutdownFinalizer = true,
        apiOverride = Some(OpenFeatureAPI.createIsolated()),
        onReady = Some(ready),
        probe = probe
      )
      .tap(_ => ZIO.attemptBlocking(ready.await(10, TimeUnit.SECONDS)))
  }

  def spec = suite("ReplacedProviderFatalSpec")(
    test(
      "a FATAL of the replaced provider that passed the identity guard before a swap does not make the new one Fatal"
    ) {
      ZIO.scoped {
        for {
          reached <- Promise.make[Nothing, Unit]
          release <- Promise.make[Nothing, Unit]
          holds = new Holds(HeldFatal, reached, release, None)
          ff      <- onFirst(holds)
          _       <- ZIO.succeed(holds.armed.set(true))
          late    <- ff.onSdkEvent(OFProviderEvent.PROVIDER_ERROR, fatal("first")).fork
          _       <- reached.await
          swapped <- ff.setProvider(new Named("second")).either
          before  <- ff.providerStatus
          _       <- release.succeed(())
          _       <- late.join
          status  <- ff.providerStatus
          flag    <- ff.boolean("flag", false).either
        } yield assertTrue(
          swapped.isRight,
          before == ProviderStatus.Ready,
          status == ProviderStatus.Ready,
          flag == Right(true)
        )
      }
    },
    test(
      "a FATAL of the failed provider that passed the identity guard before the rollback does not make the restored one Fatal"
    ) {
      ZIO.scoped {
        for {
          reached <- Promise.make[Nothing, Unit]
          release <- Promise.make[Nothing, Unit]
          bound   <- Promise.make[Nothing, Unit]
          proceed <- Promise.make[Nothing, Unit]
          holds = new Holds(HeldFatal, reached, release, Some((bound, proceed)))
          ff   <- onFirst(holds)
          _    <- ZIO.succeed(holds.armed.set(true))
          swap <- ff.setProvider(new Named("bad", failInit = true)).either.fork
          // "bad" is installed and bound; its FATAL passes the identity guard before the swap rolls back.
          _      <- bound.await
          late   <- ff.onSdkEvent(OFProviderEvent.PROVIDER_ERROR, fatal("bad")).fork
          _      <- reached.await
          _      <- proceed.succeed(())
          failed <- swap.join
          before <- ff.providerStatus
          name   <- ff.providerMetadata.map(_.name)
          _      <- release.succeed(())
          _      <- late.join
          status <- ff.providerStatus
          flag   <- ff.boolean("flag", false).either
        } yield assertTrue(
          failed.isLeft,
          name == "first",
          before == ProviderStatus.Ready,
          status == ProviderStatus.Ready,
          flag == Right(true)
        )
      }
    },
    test("a FATAL of the installed provider, held at the same point with no swap, still makes it Fatal") {
      ZIO.scoped {
        for {
          reached <- Promise.make[Nothing, Unit]
          release <- Promise.make[Nothing, Unit]
          holds = new Holds(HeldFatal, reached, release, None)
          ff     <- onFirst(holds)
          _      <- ZIO.succeed(holds.armed.set(true))
          late   <- ff.onSdkEvent(OFProviderEvent.PROVIDER_ERROR, fatal("first")).fork
          _      <- reached.await
          _      <- release.succeed(())
          _      <- late.join
          status <- ff.providerStatus
          flag   <- ff.boolean("flag", false).either
        } yield assertTrue(status == ProviderStatus.Fatal, flag.isLeft)
      }
    },
    test("a FATAL with no provider name, held across a swap, still applies: such an event cannot be told apart") {
      ZIO.scoped {
        for {
          reached <- Promise.make[Nothing, Unit]
          release <- Promise.make[Nothing, Unit]
          holds = new Holds(HeldFatal, reached, release, None)
          ff <- onFirst(holds)
          _  <- ZIO.succeed(holds.armed.set(true))
          unnamed = EventDetails
            .builder()
            .errorCode(OFErrorCode.PROVIDER_FATAL)
            .message("irrecoverable")
            .build()
            .asInstanceOf[EventDetails]
          late    <- ff.onSdkEvent(OFProviderEvent.PROVIDER_ERROR, unnamed).fork
          _       <- reached.await
          swapped <- ff.setProvider(new Named("second")).either
          _       <- release.succeed(())
          _       <- late.join
          status  <- ff.providerStatus
        } yield assertTrue(swapped.isRight, status == ProviderStatus.Fatal)
      }
    },
    test("a non-fatal ERROR of the replaced provider, held across a swap, leaves the new provider Ready") {
      val heldError = LifecycleProbe.Point.ApplySignal(ProviderStatusMachine.Signal.EventError(false))
      val error = EventDetails.builder().providerName("first").message("first: lost").build().asInstanceOf[EventDetails]
      ZIO.scoped {
        for {
          reached <- Promise.make[Nothing, Unit]
          release <- Promise.make[Nothing, Unit]
          holds = new Holds(heldError, reached, release, None)
          ff      <- onFirst(holds)
          _       <- ZIO.succeed(holds.armed.set(true))
          late    <- ff.onSdkEvent(OFProviderEvent.PROVIDER_ERROR, error).fork
          _       <- reached.await
          swapped <- ff.setProvider(new Named("second")).either
          _       <- release.succeed(())
          _       <- late.join
          status  <- ff.providerStatus
        } yield assertTrue(swapped.isRight, status == ProviderStatus.Ready)
      }
    },
    test("a replaced provider's FATAL through the non-SDK seam after a swap leaves the new provider Ready") {
      ZIO.scoped {
        for {
          ff      <- onFirst(LifecycleProbe.none)
          swapped <- ff.setProvider(new Named("second")).either
          _       <- ff.onErrorEvent(fatal("first"))
          status  <- ff.providerStatus
        } yield assertTrue(swapped.isRight, status == ProviderStatus.Ready)
      }
    }
  ) @@ TestAspect.withLiveClock @@ TestAspect.timeout(60.seconds)
}
