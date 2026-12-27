package zio.openfeature

import java.util.concurrent.{CountDownLatch, TimeUnit}
import java.util.concurrent.atomic.{AtomicInteger, AtomicReference}

import zio._
import zio.test._
import zio.openfeature.internal.{FeatureFlagsFactories, LifecycleProbe, ProviderEvaluations, ProviderStatusMachine}
import dev.openfeature.sdk.{
  ErrorCode => OFErrorCode,
  EvaluationContext => OFEvaluationContext,
  EventProvider,
  FeatureProvider,
  Metadata,
  OpenFeatureAPI,
  ProviderEventDetails,
  ProviderState,
  Value
}

// `fromAcquireAsync` switches its wrapper from the fallback to the composed stack without an SDK registration. A state
// the fallback reported before the switch belongs to the fallback: the healthy stack that replaces it must not inherit
// it, neither in the instance's status nor in the SDK's slot.
object AcquireSwitchFallbackStateSpec extends ZIOSpecDefault {

  /** Answers every string flag with its own name, so an evaluation says who served it. Emits only when told to. */
  final private class Named(name: String) extends EventProvider {
    // While set, the next read of the name waits: the SDK reads it to stamp an event, on the lane's behalf, so the
    // events after that one stay queued.
    val stampGate = new AtomicReference[Option[(CountDownLatch, CountDownLatch)]](None)
    @scala.annotation.nowarn("msg=deprecated")
    override def getMetadata: Metadata = {
      stampGate.getAndSet(None).foreach { case (entered, open) =>
        entered.countDown()
        val _ = open.await(10, TimeUnit.SECONDS)
      }
      new Metadata { def getName: String = name }
    }
    @scala.annotation.nowarn("msg=deprecated")
    override def getState: ProviderState                                                       = ProviderState.READY
    override def initialize(ctx: OFEvaluationContext): Unit                                    = ()
    override def getBooleanEvaluation(k: String, d: java.lang.Boolean, c: OFEvaluationContext) =
      ProviderEvaluations.of[java.lang.Boolean](d, "DEFAULT")
    override def getStringEvaluation(k: String, d: String, c: OFEvaluationContext) =
      ProviderEvaluations.of(name, "STATIC")
    override def getIntegerEvaluation(k: String, d: java.lang.Integer, c: OFEvaluationContext) =
      ProviderEvaluations.of(d, "DEFAULT")
    override def getDoubleEvaluation(k: String, d: java.lang.Double, c: OFEvaluationContext) =
      ProviderEvaluations.of(d, "DEFAULT")
    override def getObjectEvaluation(k: String, d: Value, c: OFEvaluationContext) =
      ProviderEvaluations.of(d, "DEFAULT")
  }

  /** A `fromAcquireAsync` instance on a domain of its own, serving `fallback` until `releaseAcquire` lets `acquire`
    * return the real provider.
    */
  final private case class Run(
    domain: String,
    fallback: Named,
    releaseAcquire: Promise[Nothing, Unit],
    env: ZEnvironment[FeatureFlags with FeatureFlagsAdmin with AcquireStatus]
  ) {
    def ff: FeatureFlags         = env.get[FeatureFlags]
    def slot: UIO[ProviderState] = ZIO.succeed(OpenFeatureAPI.getInstance().getClient(domain).getProviderState)
    def served: UIO[Either[FeatureFlagError, String]] = ff.string("who", "default").either
  }

  private val bound = 10.seconds

  private def start(label: String, probe: LifecycleProbe = LifecycleProbe.none): ZIO[Scope, Throwable, Run] = {
    val domain   = s"acquire-switch-$label-${java.util.UUID.randomUUID()}"
    val first    = new Named("fallback")
    val runs     = new AtomicInteger(0)
    val fallback = ZIO.succeed(if (runs.getAndIncrement() == 0) first else new Named("fallback"): FeatureProvider)
    for {
      releaseAcquire <- Promise.make[Nothing, Unit]
      env            <- FeatureFlagsFactories
        .fromAcquireAsync(
          releaseAcquire.await.as(new Named("real"): FeatureProvider),
          fallback,
          FeatureFlagsConfig.default.withDomain(domain),
          AcquireConfig.default,
          probe
        )
        .build
    } yield Run(domain, first, releaseAcquire, env)
  }

  private def awaitStatus(ff: FeatureFlags, status: ProviderStatus, within: Duration): UIO[Option[ProviderStatus]] =
    ff.asInstanceOf[FeatureFlagsLive].statusChanges.filter(_ == status).runHead.timeout(within).map(_.flatten)

  private def awaitLive(run: Run): Task[AcquireState] =
    run.env
      .get[AcquireStatus]
      .changes
      .filter(_ != AcquireState.Constructing)
      .runHead
      .someOrFail(new RuntimeException("acquire state stream ended"))
      .timeoutFail(new RuntimeException("no acquire outcome"))(bound)

  private def details(message: String, code: Option[OFErrorCode] = None): ProviderEventDetails = {
    val b = ProviderEventDetails.builder()
    b.message(message)
    code.foreach(c => b.errorCode(c))
    b.build()
  }

  /** Reports `report` from the fallback, waits for the status to show `before`, then lets the real provider in and
    * waits for the switch. Returns what serves, and the status and slot once the status has had `bound` to read Ready.
    */
  private def switchAfter(label: String, before: ProviderStatus)(report: Named => Unit) =
    ZIO.scoped {
      for {
        run      <- start(label)
        _        <- ZIO.succeed(report(run.fallback))
        reported <- awaitStatus(run.ff, before, bound)
        _        <- run.releaseAcquire.succeed(())
        outcome  <- awaitLive(run)
        served   <- run.served
        ready    <- awaitStatus(run.ff, ProviderStatus.Ready, 5.seconds)
        status   <- run.ff.providerStatus
        slot     <- run.slot
      } yield (reported, outcome, served, ready, status, slot)
    }

  def spec = suite("AcquireSwitchFallbackStateSpec")(
    test("a healthy stack switched in after the fallback reported STALE reads Ready, in the status and the slot") {
      switchAfter("stale", ProviderStatus.Stale)(_.emitProviderStale(details("fallback: serving bundled defaults")))
        .map { case (reported, outcome, served, ready, status, slot) =>
          assertTrue(
            reported.contains(ProviderStatus.Stale),
            outcome == AcquireState.Live,
            served == Right("real"),
            ready.contains(ProviderStatus.Ready),
            status == ProviderStatus.Ready,
            slot == ProviderState.READY
          )
        }
    },
    test("a healthy stack switched in after the fallback reported ERROR reads Ready, in the status and the slot") {
      switchAfter("error", ProviderStatus.Error)(_.emitProviderError(details("fallback: backend unreachable")))
        .map { case (reported, outcome, served, ready, status, slot) =>
          assertTrue(
            reported.contains(ProviderStatus.Error),
            outcome == AcquireState.Live,
            served == Right("real"),
            ready.contains(ProviderStatus.Ready),
            status == ProviderStatus.Ready,
            slot == ProviderState.READY
          )
        }
    },
    test("a healthy stack switched in after the fallback reported a fatal ERROR evaluates and reads Ready") {
      switchAfter("fatal", ProviderStatus.Fatal)(
        _.emitProviderError(details("fallback: config corrupt", Some(OFErrorCode.PROVIDER_FATAL)))
      ).map { case (reported, outcome, served, ready, status, slot) =>
        assertTrue(
          reported.contains(ProviderStatus.Fatal),
          outcome == AcquireState.Live,
          served == Right("real"),
          ready.contains(ProviderStatus.Ready),
          status == ProviderStatus.Ready,
          slot == ProviderState.READY
        )
      }
    },
    test("a switch after a quiet fallback publishes no extra Ready, and one after a STALE fallback publishes one") {
      def readiesAfterSwitch(label: String, reported: ProviderStatus)(report: Named => Unit) =
        ZIO.scoped {
          for {
            run     <- start(label)
            readies <- Ref.make(0)
            _       <- run.env
              .get[FeatureFlagsAdmin]
              .on(
                ProviderEventType.Ready,
                {
                  case _: ProviderEvent.Ready => readies.update(_ + 1)
                  case _                      => ZIO.unit
                }
              )
            // The fallback's own READY from its initialize() has been handled once the slot reads READY.
            _       <- run.slot.repeatUntil(_ == ProviderState.READY).timeout(bound)
            _       <- ZIO.succeed(report(run.fallback))
            _       <- awaitStatus(run.ff, reported, bound).when(reported != ProviderStatus.Ready)
            _       <- ZIO.sleep(300.millis)
            before  <- readies.get
            _       <- run.releaseAcquire.succeed(())
            outcome <- awaitLive(run)
            // Live follows the switch's status write, which follows the SDK's write of the announced READY; its handler
            // then runs on the SDK's pool.
            _      <- readies.get.repeatUntil(_ > before).timeout(2.seconds).when(reported != ProviderStatus.Ready)
            _      <- ZIO.sleep(500.millis)
            after  <- readies.get
            status <- run.ff.providerStatus
          } yield (outcome, after - before, status)
        }
      for {
        quiet <- readiesAfterSwitch("quiet", ProviderStatus.Ready)(_ => ())
        stale <- readiesAfterSwitch("stale-once", ProviderStatus.Stale)(
          _.emitProviderStale(details("fallback: stale")): Unit
        )
      } yield assertTrue(
        quiet == ((AcquireState.Live, 0, ProviderStatus.Ready)),
        stale == ((AcquireState.Live, 1, ProviderStatus.Ready))
      )
    },
    test("a healthy stack switched in after the fallback reported a fatal ERROR and then READY reads Ready") {
      switchAfter("fatal-then-ready", ProviderStatus.Fatal) { fallback =>
        fallback.emitProviderError(details("fallback: config corrupt", Some(OFErrorCode.PROVIDER_FATAL))).await()
        fallback.emitProviderReady(details("fallback: recovered")): Unit
      }.map { case (reported, outcome, served, ready, status, slot) =>
        assertTrue(
          reported.contains(ProviderStatus.Fatal),
          outcome == AcquireState.Live,
          served == Right("real"),
          status == ProviderStatus.Ready,
          slot == ProviderState.READY
        )
      }
    },
    test("a fatal ERROR the fallback reported before the switch, handled after it, does not make the stack Fatal") {
      val stamping = new CountDownLatch(1)
      val stamp    = new CountDownLatch(1)
      ZIO
        .scoped {
          for {
            stackReady <- Promise.make[Nothing, Unit]
            taken      <- Promise.make[Nothing, Unit]
            handled    <- Promise.make[Nothing, Unit]
            started    <- Promise.make[Nothing, Unit]
            // The fatal event's handler runs last: held as the SDK delivers it until the switch has set the status.
            probe = new LifecycleProbe {
              def at(point: LifecycleProbe.Point): UIO[Unit] = point match {
                case LifecycleProbe.Point.AcquireStackInit(true) => stackReady.succeed(()).unit
                case LifecycleProbe.Point.ApplySignal(_: ProviderStatusMachine.Signal.SwapSucceeded) =>
                  taken.succeed(()).unit
                // The SDK stamped the fallback's own READY before it delivered it, so the gate below cannot stall that one.
                case LifecycleProbe.Point.DeliverEvent("PROVIDER_READY", _) => started.succeed(()).unit
                case LifecycleProbe.Point.DeliverEvent("PROVIDER_ERROR", _) =>
                  handled.succeed(()) *> taken.await.timeout(bound).unit
                case _ => ZIO.unit
              }
            }
            run <- start("fatal-late", probe)
            _   <- started.await.timeout(bound)
            // A configuration change stalls on its stamp, so the fatal ERROR after it is still queued at the switch.
            _     <- ZIO.succeed(run.fallback.stampGate.set(Some((stamping, stamp))))
            _     <- ZIO.succeed(run.fallback.emitProviderConfigurationChanged(details("fallback: changed")))
            held  <- ZIO.attemptBlocking(stamping.await(5, TimeUnit.SECONDS))
            fatal <- ZIO.succeed(
              run.fallback.emitProviderError(details("fallback: config corrupt", Some(OFErrorCode.PROVIDER_FATAL)))
            )
            _       <- ZIO.attemptBlocking(fatal.await())
            _       <- run.releaseAcquire.succeed(())
            _       <- stackReady.await.timeout(bound)
            _       <- ZIO.sleep(500.millis) // the switch is waiting for the queued events, or has flipped past them
            _       <- ZIO.succeed(stamp.countDown())
            outcome <- awaitLive(run)
            late    <- handled.await.timeout(bound)
            _       <- ZIO.sleep(300.millis) // the released handler's step
            served  <- run.served
            status  <- run.ff.providerStatus
            slot    <- run.slot
          } yield assertTrue(
            held,
            late.isDefined,
            outcome == AcquireState.Live,
            served == Right("real"),
            status == ProviderStatus.Ready,
            slot == ProviderState.READY
          )
        }
        .ensuring(ZIO.succeed(stamp.countDown()))
    }
  ) @@ TestAspect.withLiveClock @@ TestAspect.timeout(2.minutes)
}
