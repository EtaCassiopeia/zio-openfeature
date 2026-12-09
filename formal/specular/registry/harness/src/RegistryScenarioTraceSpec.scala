package zio.openfeature

import java.util.concurrent.{CountDownLatch, TimeUnit}
import java.util.concurrent.atomic.AtomicBoolean

import zio._
import zio.test._
import zio.openfeature.SharedApiFixtures._
import zio.openfeature.internal.ManagedProvider
import dev.openfeature.sdk.{
  EvaluationContext => OFEvaluationContext,
  FeatureProvider,
  Metadata,
  OpenFeatureAPI,
  ProviderEvaluation,
  Value
}
import dev.openfeature.sdk.exceptions.GeneralError

/** Phase 2.5 harness scenarios for the registry model's supplement (modeling-brief.md Sec. 2, spec/instrumentation-
  * spec.md). Each test records one run (ZOF_TRACE=1) with RegistryRecording.recorded, under registry/ in the trace
  * directory, of instances built through FeatureFlagRegistry or FeatureFlagsFactories as the supplied specs build them.
  * It asserts only that the run reached its scenario's trigger path; what the code does there is for the trace check and
  * the model to judge, and each test prints what it observed. Every interleaving is forced by a provider gate, a parked
  * SDK thread or the TestClock (the async build's init watchdog); the only real waits are bounded polls for a step the
  * SDK runs on its own executor.
  */
object RegistryScenarioTraceSpec extends ZIOSpecDefault {

  // Long: nothing here waits for it to pass. The TestClock fires the async build's watchdog (S1d); the registry's own
  // wait for readiness polls the live clock, bounded by it.
  private val InitTimeout = 20.seconds
  private val HoldBound   = 30.seconds

  final private case class Reg(registry: FeatureFlagRegistry, api: OpenFeatureAPI)

  /** A registry as FeatureFlagRegistrySpec builds one, recorded per domain, and its private API. */
  private def registry(default: FeatureProvider): ZIO[Scope, Throwable, Reg] =
    for {
      probe    <- RegistryRecording.registryProbe
      registry <- FeatureFlagRegistry
        .fromProvider(default, FeatureFlagsConfig.default.withInitTimeout(InitTimeout), probe)
        .build
        .map(_.get[FeatureFlagRegistry])
      api <- registry.asInstanceOf[FeatureFlagRegistryLive].replayView.map(_._1)
    } yield Reg(registry, api)

  private def named(name: String, failure: Option[String] = None, open: Boolean = false): Counting =
    new Counting(failure, open) {
      override def getMetadata: Metadata = new Metadata { override def getName: String = name }
    }

  // Its first initialize() fails, as a provider whose backend is briefly unreachable does; later ones succeed at once.
  private def flaky(name: String): Counting =
    new Counting(open = true) {
      override def getMetadata: Metadata                      = new Metadata { override def getName: String = name }
      override def initialize(ctx: OFEvaluationContext): Unit =
        if (inits.incrementAndGet() == 1) throw new GeneralError(s"$name: initialize failed")
    }

  // initialize() runs until the test lets it return; a shutdown() meanwhile does not end it, as for a provider whose
  // initialize() blocks on its backend.
  final private class Hanging(name: String) extends Counting(open = true) {
    val returns                                             = new CountDownLatch(1)
    val returned                                            = new AtomicBoolean(false)
    override def getMetadata: Metadata                      = new Metadata { override def getName: String = name }
    override def initialize(ctx: OFEvaluationContext): Unit = {
      inits.incrementAndGet()
      returns.await(HoldBound.toMillis, TimeUnit.MILLISECONDS): Unit
      returned.set(true)
    }
  }

  /** `delegate`, except that once armed, the first `getMetadata()` the SDK makes while it writes a state
    * (`FeatureProviderStateManager.setState`, which reads the provider's name after the write in SDK 1.23.0) parks until
    * released. Armed before a swap to it: the SDK's thread has written READY, so the swap settles and returns, and has
    * neither run `afterInit` nor the shutdown of the provider the registration replaced (`shutDownOld`).
    */
  final private class StallOnReadyWrite(delegate: Counting) extends FeatureProvider {
    private val armed    = new AtomicBoolean(false)
    private val released = new CountDownLatch(1)
    val parked           = new CountDownLatch(1)

    def arm(): Unit     = armed.set(true)
    def release(): Unit = released.countDown()

    private def inStateWrite: Boolean =
      Thread.currentThread.getStackTrace.exists(f =>
        f.getClassName == "dev.openfeature.sdk.FeatureProviderStateManager" && f.getMethodName == "setState"
      )

    override def getMetadata: Metadata = {
      if (armed.get && inStateWrite && armed.compareAndSet(true, false)) {
        parked.countDown()
        released.await(HoldBound.toMillis, TimeUnit.MILLISECONDS): Unit
      }
      delegate.getMetadata
    }

    override def initialize(ctx: OFEvaluationContext): Unit = delegate.initialize(ctx)
    override def shutdown(): Unit                           = delegate.shutdown()

    override def getBooleanEvaluation(
      key: String,
      defaultValue: java.lang.Boolean,
      ctx: OFEvaluationContext
    ): ProviderEvaluation[java.lang.Boolean] = delegate.getBooleanEvaluation(key, defaultValue, ctx)
    override def getStringEvaluation(
      key: String,
      defaultValue: String,
      ctx: OFEvaluationContext
    ): ProviderEvaluation[String] = delegate.getStringEvaluation(key, defaultValue, ctx)
    override def getIntegerEvaluation(
      key: String,
      defaultValue: java.lang.Integer,
      ctx: OFEvaluationContext
    ): ProviderEvaluation[java.lang.Integer] = delegate.getIntegerEvaluation(key, defaultValue, ctx)
    override def getDoubleEvaluation(
      key: String,
      defaultValue: java.lang.Double,
      ctx: OFEvaluationContext
    ): ProviderEvaluation[java.lang.Double] = delegate.getDoubleEvaluation(key, defaultValue, ctx)
    override def getObjectEvaluation(
      key: String,
      defaultValue: Value,
      ctx: OFEvaluationContext
    ): ProviderEvaluation[Value] = delegate.getObjectEvaluation(key, defaultValue, ctx)
  }

  /** Polls `cond` on the live clock until it holds, for at most 10 seconds. */
  private def eventually(cond: => Boolean): UIO[Boolean] = {
    def loop(left: Int): UIO[Boolean] =
      ZIO.succeed(cond).flatMap(ok => if (ok || left == 0) ZIO.succeed(ok) else ZIO.sleep(10.millis) *> loop(left - 1))
    Live.live(loop(1000))
  }

  /** `read` once `ok` holds or 10 seconds pass, read again 300 ms later, so a second, unwanted change shows. */
  private def settled(read: => Int)(ok: Int => Boolean): UIO[Int] =
    eventually(ok(read)) *> Live.live(ZIO.sleep(300.millis)) *> ZIO.succeed(read)

  private def parked(latch: CountDownLatch): UIO[Boolean] =
    ZIO.succeedBlocking(latch.await(10, TimeUnit.SECONDS))

  // Whether `domain`'s slot of `api` (the default slot for None) holds the library's wrapper of `provider`.
  private def serves(api: OpenFeatureAPI, domain: Option[String], provider: FeatureProvider): Boolean =
    ManagedProvider.existing(provider).exists(w => domain.fold(api.getProvider())(d => api.getProvider(d)) eq w)

  private def outcome(result: Either[Any, Any]): String =
    result.fold(e => s"failed: $e", _ => "ok")

  /** Waits (bounded) until a fiber sleeps on the TestClock: the async build's init watchdog, forked after its binding. */
  private def watchdogArmed: UIO[Boolean] = {
    def loop(left: Int): UIO[Boolean] =
      TestClock.sleeps.flatMap { s =>
        if (s.nonEmpty || left == 0) ZIO.succeed(s.nonEmpty) else Live.live(ZIO.sleep(10.millis)) *> loop(left - 1)
      }
    loop(1000)
  }

  // S1 (D-1, modeling-brief.md S1): a registry build of p on d1 fails and is evicted, d1 is retried with q, whose
  // initialize() the test holds, and p is bound again meanwhile, by a build (a, a'), a swap (b) or a rollback (c); then
  // q returns. S1d: the retry times out instead and releases p first (modeling-brief-guards.md, BuildTimeout).
  def spec = suite("RegistryScenarioTraceSpec")(
    test("S1a: a build of another domain binds the provider a registry retry replaced, while the retry initializes") {
      val p = flaky("p")
      val q = named("q")
      RegistryRecording.recorded("scenario-s1a-build") {
        ZIO.scoped {
          for {
            r       <- registry(named("default", open = true))
            _       <- r.registry.setProvider("d1", p)
            first   <- r.registry.getClient("d1").either
            _       <- r.registry.setProvider("d1", q)
            retry   <- r.registry.getClient("d1").either.fork
            began   <- eventually(q.inits.get() == 1)
            _       <- r.registry.setProvider("d2", p)
            rebind  <- r.registry.getClient("d2").either
            during  <- ZIO.succeed(q.gate.getCount == 1L)
            before  <- ZIO.succeed(p.shutdowns.get())
            _       <- ZIO.succeed(q.gate.countDown())
            retried <- retry.join
            shut    <- settled(p.shutdowns.get())(_ >= 1)
            status  <- ZIO.foreach(rebind.toOption)(_.providerStatus)
            serving = serves(r.api, Some("d2"), p)
            _ <- ZIO.debug(
              s"[scenario-s1a-build] first=${outcome(first)} rebind(d2)=${outcome(rebind)} retry(d1)=${outcome(retried)}" +
                s" p.inits=${p.inits.get()} p.shutdowns before=$before after=$shut d2.status=$status d2.servesP=$serving"
            )
          } yield assertTrue(first.isLeft, began, during)
        }
      }
    },
    test("S1a': the default client binds the default provider a registry retry replaced in another domain") {
      val p = flaky("p")
      val q = named("q")
      RegistryRecording.recorded("scenario-s1a-default") {
        ZIO.scoped {
          for {
            r <- registry(p)
            // d1 falls back to the default provider, whose first initialize() fails.
            first   <- r.registry.getClient("d1").either
            _       <- r.registry.setProvider("d1", q)
            retry   <- r.registry.getClient("d1").either.fork
            began   <- eventually(q.inits.get() == 1)
            rebind  <- r.registry.defaultClient.either
            during  <- ZIO.succeed(q.gate.getCount == 1L)
            before  <- ZIO.succeed(p.shutdowns.get())
            _       <- ZIO.succeed(q.gate.countDown())
            retried <- retry.join
            shut    <- settled(p.shutdowns.get())(_ >= 1)
            status  <- ZIO.foreach(rebind.toOption)(_.providerStatus)
            serving = serves(r.api, None, p)
            _ <- ZIO.debug(
              s"[scenario-s1a-default] first=${outcome(first)} defaultClient=${outcome(rebind)} retry(d1)=${outcome(retried)}" +
                s" p.inits=${p.inits.get()} p.shutdowns before=$before after=$shut default.status=$status default.servesP=$serving"
            )
          } yield assertTrue(first.isLeft, began, during)
        }
      }
    },
    test("S1b: a sibling's swap binds the provider a registry retry replaced, while the retry initializes") {
      val p     = flaky("p")
      val q     = named("q")
      val other = named("other", open = true)
      RegistryRecording.recorded("scenario-s1b-swap") {
        ZIO.scoped {
          for {
            r       <- registry(named("default", open = true))
            _       <- r.registry.setProvider("d2", other)
            sibling <- r.registry.getClient("d2")
            _       <- r.registry.setProvider("d1", p)
            first   <- r.registry.getClient("d1").either
            _       <- r.registry.setProvider("d1", q)
            retry   <- r.registry.getClient("d1").either.fork
            began   <- eventually(q.inits.get() == 1)
            // d2's client exists: the registry swaps it to p.
            swap    <- r.registry.setProvider("d2", p).either
            during  <- ZIO.succeed(q.gate.getCount == 1L)
            before  <- ZIO.succeed(p.shutdowns.get())
            _       <- ZIO.succeed(q.gate.countDown())
            retried <- retry.join
            shut    <- settled(p.shutdowns.get())(_ >= 1)
            status  <- sibling.providerStatus
            serving = serves(r.api, Some("d2"), p)
            _ <- ZIO.debug(
              s"[scenario-s1b-swap] first=${outcome(first)} swap(d2->p)=${outcome(swap)} retry(d1)=${outcome(retried)}" +
                s" p.inits=${p.inits.get()} p.shutdowns before=$before after=$shut d2.status=$status d2.servesP=$serving"
            )
          } yield assertTrue(first.isLeft, began, during)
        }
      }
    },
    test("S1c: a failed swap's rollback binds the provider a registry retry replaced, while the retry initializes") {
      val p = flaky("p")
      val q = named("q")
      val f = named("f", failure = Some("f: initialize failed"))
      RegistryRecording.recorded("scenario-s1c-rollback") {
        ZIO.scoped {
          for {
            r <- registry(named("default", open = true))
            _ <- r.registry.setProvider("d1", p)
            _ <- r.registry.setProvider("d2", p)
            // p's first initialize() fails: d1 is evicted and p stays in its slot. d2 shares that failed registration.
            failed1 <- r.registry.getClient("d1").either
            failed2 <- r.registry.getClient("d2").either
            // The retry of d1 with p initializes it again in d1's slot: d1 serves p, which d2's slot holds too.
            open1 <- r.registry.getClient("d1").either
            // d1's client swaps off p, to f, which the test holds.
            swap   <- r.registry.setProvider("d1", f).either.fork
            fBegan <- eventually(f.inits.get() == 1)
            // d2's retry with q replaces p, which no slot holds now.
            _      <- r.registry.setProvider("d2", q)
            retry  <- r.registry.getClient("d2").either.fork
            qBegan <- eventually(q.inits.get() == 1)
            // f fails: the swap rolls back to p.
            _       <- ZIO.succeed(f.gate.countDown())
            swapped <- swap.join
            during  <- ZIO.succeed(q.gate.getCount == 1L)
            before  <- ZIO.succeed(p.shutdowns.get())
            _       <- ZIO.succeed(q.gate.countDown())
            retried <- retry.join
            shut    <- settled(p.shutdowns.get())(_ >= 1)
            status  <- ZIO.foreach(open1.toOption)(_.providerStatus)
            serving = serves(r.api, Some("d1"), p)
            _ <- ZIO.debug(
              s"[scenario-s1c-rollback] d1=${outcome(failed1)} d2=${outcome(failed2)} d1 again=${outcome(open1)}" +
                s" swap(d1->f)=${outcome(swapped)} retry(d2)=${outcome(retried)} p.inits=${p.inits.get()}" +
                s" p.shutdowns before=$before after=$shut d1.status=$status d1.servesP=$serving"
            )
          } yield assertTrue(failed1.isLeft, failed2.isLeft, open1.isRight, fBegan, qBegan, swapped.isLeft, during)
        }
      }
    },
    test("S1d: a retry with another provider times out, its release shuts the replaced one down, a build binds it again") {
      val p = flaky("p")
      val q = new Hanging("q")
      RegistryRecording.recorded("scenario-s1d-release") {
        ZIO.scoped {
          for {
            r     <- registry(named("default", open = true))
            _     <- r.registry.setProvider("d1", p)
            first <- r.registry.getClient("d1").either
            _     <- r.registry.setProvider("d1", q)
            retry <- r.registry.getClient("d1").either.fork
            began <- eventually(q.inits.get() == 1)
            armed <- watchdogArmed
            // The async build's init watchdog sleeps on the TestClock: it marks the retry's client failed and shuts q
            // down, with q's initialize() still running; the registry then releases p, the provider q replaced.
            _        <- TestClock.adjust(InitTimeout)
            timedOut <- retry.join
            released <- settled(p.shutdowns.get())(_ >= 1)
            _        <- r.registry.setProvider("d2", p)
            rebind   <- r.registry.getClient("d2").either
            during   <- ZIO.succeed(q.returns.getCount == 1L)
            _        <- ZIO.succeed(q.returns.countDown())
            shut     <- settled(p.shutdowns.get())(_ > released)
            status   <- ZIO.foreach(rebind.toOption)(_.providerStatus)
            serving = serves(r.api, Some("d2"), p)
            _ <- ZIO.debug(
              s"[scenario-s1d-release] first=${outcome(first)} retry(d1)=${outcome(timedOut)} rebind(d2)=${outcome(rebind)}" +
                s" p.inits=${p.inits.get()} q.shutdowns=${q.shutdowns.get()} p.shutdowns released=$released after=$shut" +
                s" d2.status=$status d2.servesP=$serving"
            )
          } yield assertTrue(first.isLeft, began, armed, timedOut.isLeft, during)
        }
      }
    },
    test("S2 (registry): a registry build binds the provider a client's ended swap moved off, before the SDK shuts it") {
      val x = named("x", open = true)
      val y = new StallOnReadyWrite(named("y", open = true))
      RegistryRecording.recorded("scenario-s2-registry") {
        ZIO.scoped {
          for {
            r       <- registry(named("default", open = true))
            _       <- r.registry.setProvider("d1", x)
            _       <- r.registry.getClient("d1")
            _       <- ZIO.succeed(y.arm())
            swap    <- r.registry.setProvider("d1", y).either.fork
            stalled <- parked(y.parked)
            // The swap returned with the SDK's thread parked before shutDownOld of x's registration.
            swapped <- Live.live(swap.join.timeout(10.seconds))
            before  <- ZIO.succeed(x.shutdowns.get())
            _       <- r.registry.setProvider("d2", x)
            rebind  <- r.registry.getClient("d2").either
            _       <- ZIO.succeed(y.release())
            shut    <- settled(x.shutdowns.get())(_ >= 1)
            status  <- ZIO.foreach(rebind.toOption)(_.providerStatus)
            serving = serves(r.api, Some("d2"), x)
            _ <- ZIO.debug(
              s"[scenario-s2-registry] swap(d1->y)=${swapped.fold("still running")(outcome)} rebind(d2)=${outcome(rebind)}" +
                s" x.inits=${x.inits.get()} x.shutdowns before=$before after=$shut d2.status=$status d2.servesX=$serving"
            )
          } yield assertTrue(stalled, swapped.exists(_.isRight), before == 0)
        }
      }
    },
    test("S2 (shared API): a sibling's swap binds the provider an ended swap moved off, before the SDK shuts it") {
      val api = OpenFeatureAPI.createIsolated()
      val x   = named("x", open = true)
      val z   = named("z", open = true)
      val y   = new StallOnReadyWrite(named("y", open = true))
      RegistryRecording.recorded("scenario-s2-shared") {
        ZIO.scoped {
          for {
            a       <- syncBuild(api, x, Some("a"), InitTimeout, owns = true)
            b       <- syncBuild(api, z, Some("b"), InitTimeout)
            _       <- ZIO.succeed(y.arm())
            swap    <- a.setProvider(y).either.fork
            stalled <- parked(y.parked)
            swapped <- Live.live(swap.join.timeout(10.seconds))
            before  <- ZIO.succeed(x.shutdowns.get())
            rebind  <- b.setProvider(x).either
            _       <- ZIO.succeed(y.release())
            shut    <- settled(x.shutdowns.get())(_ >= 1)
            status  <- b.providerStatus
            serving = serves(api, Some("b"), x)
            _ <- ZIO.debug(
              s"[scenario-s2-shared] swap(a->y)=${swapped.fold("still running")(outcome)} swap(b->x)=${outcome(rebind)}" +
                s" x.inits=${x.inits.get()} x.shutdowns before=$before after=$shut b.status=$status b.servesX=$serving"
            )
          } yield assertTrue(stalled, swapped.exists(_.isRight), before == 0)
        }
      }
    },
    test("S3: an owner shut down explicitly tears the reused API down again at its scope's close (later non-owner)") {
      staleOwner("scenario-s3-stale-owner", laterOwns = false)
    },
    test("S3: the same when the instance built after the explicit shutdown owns the API") {
      staleOwner("scenario-s3-stale-owner-owns", laterOwns = true)
    },
    test("S5: a sibling's build does not share the call of a swap's provider that replaced another, while it runs") {
      val api = OpenFeatureAPI.createIsolated()
      val x   = named("x", open = true)
      val y   = named("y")
      RegistryRecording.recorded("scenario-s5-share-refused") {
        ZIO.scoped {
          for {
            a       <- syncBuild(api, x, Some("a"), InitTimeout, owns = true)
            swap    <- a.setProvider(y).either.fork
            began   <- eventually(y.inits.get() == 1)
            shared  <- ZIO.scoped(syncBuild(api, y, Some("b"), InitTimeout).flatMap(_.providerStatus)).either
            during  <- ZIO.succeed(y.gate.getCount == 1L)
            _       <- ZIO.succeed(y.gate.countDown())
            swapped <- swap.join
            _ <- ZIO.debug(
              s"[scenario-s5-share-refused] build(b on y)=${outcome(shared)} swap(a->y)=${outcome(swapped)}" +
                s" y.inits=${y.inits.get()}"
            )
          } yield assertTrue(began, during)
        }
      }
    },
    // Spec validation, Round 1 (spec/changelog.md): runs for the actions no earlier run covers. The test records what
    // it reads at a call's return (RegistryRecording.environment), as no point of the code names it: a refused build's
    // or swap's provider (the call's ShutdownQueued), the eviction of a refused build's promise (the registry's map,
    // replayView) and a lookup that found the domain's memoized client (the same client returned).
    test("R1: a build and a swap onto the provider a swap in flight moves off are refused and change nothing") {
      val x     = named("x", open = true)
      val y     = named("y")
      val other = named("other", open = true)
      RegistryRecording.recorded("scenario-r1-refused") {
        ZIO.scoped {
          for {
            r       <- registry(named("default", open = true))
            _       <- r.registry.setProvider("d1", x)
            c1      <- r.registry.getClient("d1")
            again   <- r.registry.getClient("d1")
            memo    = again eq c1
            _       <- ZIO.when(memo)(RegistryRecording.environment("Lookup", Some("d1")))
            _       <- r.registry.setProvider("d3", other)
            _       <- r.registry.getClient("d3")
            swap    <- r.registry.setProvider("d1", y).either.fork
            began   <- eventually(y.inits.get() == 1)
            _       <- r.registry.setProvider("d2", x)
            build   <- r.registry.getClient("d2").either
            _       <- ZIO.when(build.isLeft)(RegistryRecording.environment("BuildRefused", Some("d2"), Some(x)))
            held    <- r.registry.asInstanceOf[FeatureFlagRegistryLive].replayView.map(_._2)
            evicted = build.isLeft && !held.contains(Some("d2"))
            _       <- ZIO.when(evicted)(RegistryRecording.environment("Evicted", Some("d2")))
            swapTo  <- r.registry.setProvider("d3", x).either
            _       <- ZIO.when(swapTo.isLeft)(RegistryRecording.environment("SwapRefused", Some("d3"), Some(x)))
            during  <- ZIO.succeed(y.gate.getCount == 1L)
            _       <- ZIO.succeed(y.gate.countDown())
            swapped <- swap.join
            _       <- settled(x.shutdowns.get())(_ >= 1)
            _ <- ZIO.debug(
              s"[scenario-r1-refused] build(d2 on x)=${outcome(build)} swap(d3->x)=${outcome(swapTo)}" +
                s" swap(d1->y)=${outcome(swapped)} x.inits=${x.inits.get()} x.shutdowns=${x.shutdowns.get()}"
            )
          } yield assertTrue(memo, began, during, build.isLeft, evicted, swapTo.isLeft)
        }
      }
    },
    test("R1: a registry build still initializing at the init timeout fails, and its call settles later") {
      val q = new Hanging("q")
      RegistryRecording.recorded("scenario-r1-build-timeout") {
        ZIO.scoped {
          for {
            r        <- registry(named("default", open = true))
            _        <- r.registry.setProvider("d1", q)
            build    <- r.registry.getClient("d1").either.fork
            began    <- eventually(q.inits.get() == 1)
            armed    <- watchdogArmed
            _        <- TestClock.adjust(InitTimeout)
            timedOut <- build.join
            shut     <- settled(q.shutdowns.get())(_ >= 1)
            _        <- ZIO.succeed(q.returns.countDown())
            returned <- eventually(q.returned.get())
            _        <- Live.live(ZIO.sleep(300.millis))
            _ <- ZIO.debug(
              s"[scenario-r1-build-timeout] build(d1)=${outcome(timedOut)} q.inits=${q.inits.get()} q.shutdowns=$shut"
            )
          } yield assertTrue(began, armed, timedOut.isLeft, returned)
        }
      }
    },
    test("R1: an API its owner shut down is reused by a new owner whose scope closes first") {
      val api   = OpenFeatureAPI.createIsolated()
      val owned = named("owned", open = true)
      val later = named("later", open = true)
      RegistryRecording.recorded("scenario-r1-reuse") {
        ZIO.scoped {
          for {
            a      <- syncBuild(api, owned, None, InitTimeout, owns = true)
            _      <- a.shutdown
            status <- ZIO.scoped(syncBuild(api, later, Some("b"), InitTimeout, owns = true).flatMap(_.providerStatus))
            shut   <- settled(later.shutdowns.get())(_ >= 1)
            _ <- ZIO.debug(
              s"[scenario-r1-reuse] b.status=$status later.shutdowns=$shut owned.shutdowns=${owned.shutdowns.get()}"
            )
          } yield assertTrue(status == ProviderStatus.Ready)
        }
      }
    },
    // Round 1, model checking (spec/changelog.md): the code-level runs of two counterexamples of MC.cfg.
    test("R1: an instance swaps back to the provider its own ended swap moved off, before the SDK shuts it (MC run 1)") {
      val api = OpenFeatureAPI.createIsolated()
      val x   = named("x", open = true)
      val y   = new StallOnReadyWrite(named("y", open = true))
      RegistryRecording.recorded("scenario-r1-swap-back") {
        ZIO.scoped {
          for {
            a       <- syncBuild(api, x, Some("a"), InitTimeout, owns = true)
            _       <- ZIO.succeed(y.arm())
            swap    <- a.setProvider(y).either.fork
            stalled <- parked(y.parked)
            // The swap returned with the SDK's thread parked before shutDownOld of x's registration.
            swapped <- Live.live(swap.join.timeout(10.seconds))
            before  <- ZIO.succeed(x.shutdowns.get())
            back    <- a.setProvider(x).either
            _       <- ZIO.succeed(y.release())
            shut    <- settled(x.shutdowns.get())(_ >= 1)
            status  <- a.providerStatus
            serving = serves(api, Some("a"), x)
            _ <- ZIO.debug(
              s"[scenario-r1-swap-back] swap(a->y)=${swapped.fold("still running")(outcome)} swap(a->x)=${outcome(back)}" +
                s" x.inits=${x.inits.get()} x.shutdowns before=$before after=$shut a.status=$status a.servesX=$serving"
            )
          } yield assertTrue(stalled, swapped.exists(_.isRight), before == 0)
        }
      }
    },
    test("R1: an owner shut down explicitly shuts down a provider the user bound on the reused API (MC run 4)") {
      val api   = OpenFeatureAPI.createIsolated()
      val owned = named("owned", open = true)
      val users = named("users", open = true)
      RegistryRecording.recorded("scenario-r1-stale-user-provider") {
        for {
          before <- ZIO.scoped {
            for {
              a <- syncBuild(api, owned, None, InitTimeout, owns = true)
              _ <- a.shutdown
              _ <- ZIO
                .attemptBlocking(api.setProviderAndWait("u", users))
                .ensuring(RegistryRecording.environment("UserBind", Some("u"), Some(users)))
              n <- ZIO.succeed(users.shutdowns.get())
            } yield n
          }
          after <- settled(users.shutdowns.get())(_ >= 1)
          state <- ZIO.succeed(api.getClient("u").getProviderState)
          _ <- ZIO.debug(
            s"[scenario-r1-stale-user-provider] users.shutdowns before A's scope closed=$before after=$after" +
              s" u.state=$state"
          )
        } yield assertTrue(before == 0)
      }
    }
  ) @@ TestAspect.sequential @@ TestAspect.timeout(2.minutes)

  /** S3 (D-3): owner A on an API shuts down explicitly; B is built on the same API while A's scope is still open, and
    * outlives it.
    */
  private def staleOwner(run: String, laterOwns: Boolean) = {
    val api   = OpenFeatureAPI.createIsolated()
    val owned = named("owned", open = true)
    val later = named("later", open = true)
    RegistryRecording.recorded(run) {
      for {
        outer <- Scope.make
        built <- ZIO.scoped {
          for {
            a      <- syncBuild(api, owned, None, InitTimeout, owns = true)
            _      <- a.shutdown
            b      <- outer.extend[Any](syncBuild(api, later, Some("b"), InitTimeout, owns = laterOwns))
            status <- b.providerStatus
          } yield (b, status)
        }
        after   <- built._1.providerStatus
        shut    <- settled(later.shutdowns.get())(_ >= 1)
        serving = serves(api, Some("b"), later)
        _ <- outer.close(Exit.unit)
        _ <- ZIO.debug(
          s"[$run] b.status before A's scope closed=${built._2} after=$after later.shutdowns=$shut b.slotHoldsLater=$serving"
        )
      } yield assertTrue(built._2 == ProviderStatus.Ready)
    }
  }
}
