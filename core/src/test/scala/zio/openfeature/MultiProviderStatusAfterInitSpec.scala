package zio.openfeature

import java.util.concurrent.{CountDownLatch, LinkedBlockingQueue, TimeUnit}
import java.util.concurrent.atomic.{AtomicBoolean, AtomicInteger, AtomicReference}

import scala.jdk.CollectionConverters._

import zio._
import zio.test._
import zio.openfeature.SharedApiFixtures._
import zio.openfeature.internal.{
  FeatureFlagsFactories,
  LifecycleProbe,
  LongAwareMultiProvider,
  ManagedProvider,
  ProviderRegistration
}
import dev.openfeature.sdk.{
  ErrorCode => OFErrorCode,
  EventProviderAccess,
  FeatureProvider,
  ImmutableContext,
  OpenFeatureAPI,
  ProviderEvent => OFProviderEvent,
  ProviderEventDetails,
  ProviderState,
  SdkPackageChild
}
import dev.openfeature.sdk.exceptions.{FatalError, GeneralError}

/** A chain that comes up in another status than `READY`, because a member reported it while another one still started,
  * is reported in that status by everything that serves it.
  *
  * Shared (cross-compiled) test source dir: braces only.
  */
object MultiProviderStatusAfterInitSpec extends ZIOSpecDefault {

  private val Domain = "status-after-init"

  /** The latches of one initialization of a [[Starting]] chain. */
  final private class Round {
    val started   = new CountDownLatch(1)
    val entered   = new CountDownLatch(1)
    val answer    = new CountDownLatch(1)
    val startedOn = new AtomicReference[Thread](null)
  }

  /** A chain of a member that is up at once and one whose `initialize()` waits to be released. */
  final private class Starting {
    private val round = new AtomicReference[Round](new Round)
    val inits         = new AtomicInteger(0)
    val downs         = new AtomicInteger(0)

    val up = new SdkPackageChild(
      "up",
      onInitialize = () => {
        val r = round.get()
        inits.incrementAndGet()
        r.startedOn.set(Thread.currentThread())
        r.started.countDown()
      },
      onShutdown = () => { downs.incrementAndGet(); () }
    )

    private val slow = new SdkPackageChild(
      "slow",
      onInitialize = () => {
        val r = round.get()
        r.entered.countDown()
        r.answer.await(10, TimeUnit.SECONDS): Unit
      }
    )

    val provider: FeatureProvider = FeatureFlags.multiProvider(List[FeatureProvider](up, slow))

    def nextRound(): Unit = round.set(new Round)

    def release(): Unit = round.get().answer.countDown()

    /** `up` reports once its `initialize()` has returned, while the other one still starts; then that one returns. */
    def reportWhileStarting(event: OFProviderEvent, details: ProviderEventDetails): Task[Unit] =
      ZIO.attemptBlocking {
        val r = round.get()
        require(r.started.await(10, TimeUnit.SECONDS), "up did not start")
        require(r.entered.await(10, TimeUnit.SECONDS), "slow did not start")
        // Its thread waits for work: `up`'s own call has returned.
        val deadline = java.lang.System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (r.startedOn.get().getState != Thread.State.WAITING && java.lang.System.nanoTime() < deadline)
          Thread.sleep(1)
        up.emit(event, details).await()
        r.answer.countDown()
      }
  }

  private def details(message: String, code: Option[OFErrorCode] = None): ProviderEventDetails = {
    val b = ProviderEventDetails.builder()
    b.message(message)
    code.foreach(c => b.errorCode(c))
    b.build()
  }

  private def fatal(message: String): ProviderEventDetails = details(message, Some(OFErrorCode.PROVIDER_FATAL))

  private def emit(member: SdkPackageChild, event: OFProviderEvent, about: ProviderEventDetails): Task[Unit] =
    ZIO.attemptBlocking(member.emit(event, about).await())

  private def slot(api: OpenFeatureAPI): UIO[ProviderState] =
    ZIO.succeed(api.getClient(Domain).getProviderState)

  private def awaitStatus(ff: FeatureFlags, status: ProviderStatus): UIO[Option[ProviderStatus]] =
    ff.providerStatus.repeatUntil(_ == status).timeout(5.seconds)

  private def withChain(
    body: (OpenFeatureAPI, Starting) => ZIO[Scope, Throwable, TestResult]
  ): Task[TestResult] =
    ZIO.scoped {
      val api   = OpenFeatureAPI.createIsolated()
      val chain = new Starting
      ZIO.addFinalizer(ZIO.attemptBlocking(api.shutdown()).ignore) *>
        ZIO.addFinalizer(ZIO.succeed(chain.release())) *>
        body(api, chain)
    }

  // A synchronous build of a chain whose member reported `event` during the start: what it failed with.
  private def failedBuild(event: OFProviderEvent, about: ProviderEventDetails)(
    check: (Option[Throwable], Int) => TestResult
  ): Task[TestResult] =
    withChain { (api, chain) =>
      for {
        build  <- syncBuild(api, chain.provider, Some(Domain), 10.seconds).either.fork
        _      <- chain.reportWhileStarting(event, about)
        result <- build.join
      } yield check(result.left.toOption, chain.downs.get())
    }

  // An asynchronous build whose lifecycle steps go to `probe`.
  private def probedAsync(
    api: OpenFeatureAPI,
    provider: FeatureProvider,
    probe: LifecycleProbe
  ): ZIO[Scope, Throwable, FeatureFlagsLive] =
    FeatureFlagsFactories.buildAsync(
      provider,
      domain = Some(Domain),
      version = None,
      initialHooks = Nil,
      statusRef = None,
      addShutdownFinalizer = false,
      apiOverride = Some(api),
      onReady = None,
      initTimeout = 1.hour,
      probe = probe
    )

  // The wrapper's `initialize()` whose call has returned normally, before the wrapper has read the status.
  private def callReturned: UIO[Hold] =
    Hold {
      case LifecycleProbe.Point.InitOutcome(_, ok) => ok
      case _                                       => false
    }

  // Whether the wrapper of `chain` has received the provider's report carrying `message`.
  private def received(chain: FeatureProvider, message: String): UIO[Boolean] =
    ZIO
      .succeed(ManagedProvider.existing(chain).flatMap(_.lastErrorMessage))
      .repeatUntil(_.contains(message))
      .timeout(5.seconds)
      .map(_.isDefined)

  // A sync build of a one-member chain whose member sends `about` once the chain's `initialize()` has returned.
  private def reportedAfterReturn(about: ProviderEventDetails)(
    check: (Boolean, Option[Throwable]) => TestResult
  ): Task[TestResult] = {
    val api    = OpenFeatureAPI.createIsolated()
    val member = new SdkPackageChild("member")
    val chain  = FeatureFlags.multiProvider(List[FeatureProvider](member))
    ZIO.scoped {
      for {
        _        <- ZIO.addFinalizer(ZIO.attemptBlocking(api.shutdown()).ignore)
        returned <- callReturned
        _        <- ZIO.addFinalizer(returned.go)
        build    <- probedBuild(api, chain, Domain, new Holds(List(returned))).either.fork
        _        <- returned.reached.await
        _        <- emit(member, OFProviderEvent.PROVIDER_ERROR, about)
        got      <- received(chain, about.getMessage)
        _        <- returned.go
        result   <- build.join
      } yield check(got, result.left.toOption)
    }
  }

  private val Refused = "Provider entered an error state during initialization"

  private def refusal(result: Either[FeatureFlagError, FeatureFlags]): Option[String] =
    result.left.toOption.collect { case FeatureFlagError.ProviderInitializationFailed(cause) => cause.getMessage }

  // A registry serving a chain whose member came up in ERROR, after the first `getClient` for `Domain` has failed.
  private def afterRefusedClient(
    body: (FeatureFlagRegistry, OpenFeatureAPI, Starting, Option[String]) => ZIO[Scope, Throwable, TestResult]
  ): Task[TestResult] =
    ZIO.scoped {
      val chain = new Starting
      val api   = new AtomicReference[OpenFeatureAPI](null)
      val first = new AtomicBoolean(true)
      // Until the first client has failed, the SDK's READY is delivered once the slot reads ERROR, so that client is
      // never seen Ready.
      val probe = new LifecycleProbe {
        def at(point: LifecycleProbe.Point): UIO[Unit] = point match {
          case LifecycleProbe.Point.DeliverEvent("PROVIDER_READY", _) if first.get() =>
            slot(api.get()).repeatUntil(_ == ProviderState.ERROR).timeout(5.seconds).withClock(Clock.ClockLive).unit
          case _ => ZIO.unit
        }
      }
      val probes: Option[String] => LifecycleProbe = _ => probe
      for {
        env <- FeatureFlagRegistry
          .fromProvider(chain.provider, FeatureFlagsConfig.default.withInitTimeout(10.seconds), probes)
          .build
        _ <- ZIO.addFinalizer(ZIO.succeed(chain.release()))
        registry = env.get[FeatureFlagRegistry]
        own    <- registry.asInstanceOf[FeatureFlagRegistryLive].replayView.map(_._1)
        _      <- ZIO.succeed(api.set(own))
        build  <- registry.getClient(Domain).either.fork
        _      <- chain.reportWhileStarting(OFProviderEvent.PROVIDER_ERROR, details("backend refused"))
        result <- build.join
        _      <- ZIO.succeed(first.set(false))
        out    <- body(registry, own, chain, refusal(result))
      } yield out
    }

  /** A call on a thread of its own. */
  final private class Call(body: => Unit) {
    private val result = new AtomicReference[Option[Throwable]](None)
    val thread         = new Thread(() =>
      result.set(
        try { body; None }
        catch { case e: Throwable => Some(e) }
      )
    )
    thread.setDaemon(true)
    thread.start()

    /** Whether it returned, normally or not. */
    def ended(): Boolean           = { thread.join(10000); !thread.isAlive }
    def failure: Option[Throwable] = result.get()
  }

  private def chainOf(members: FeatureProvider*): LongAwareMultiProvider =
    new LongAwareMultiProvider(members.toList.asJava, MultiProviderStrategy.FirstMatch)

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

  private def eventually(condition: => Boolean): Boolean = {
    val deadline = java.lang.System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
    while (!condition && java.lang.System.nanoTime() < deadline) Thread.sleep(2)
    condition
  }

  // A pool thread whose task has ended waits on the pool's queue, not on the latch its task waited on.
  private def idle(thread: Thread): Boolean =
    thread.getState == Thread.State.WAITING &&
      thread.getStackTrace.exists(_.getClassName.contains("LinkedBlockingQueue"))

  def spec = suite("MultiProviderStatusAfterInitSpec")(
    test("a sync build of a chain whose member reported STALE during the start becomes Stale") {
      withChain { (api, chain) =>
        for {
          build  <- syncBuild(api, chain.provider, Some(Domain), 10.seconds).fork
          _      <- chain.reportWhileStarting(OFProviderEvent.PROVIDER_STALE, details("stale cache"))
          ff     <- build.join
          status <- awaitStatus(ff, ProviderStatus.Stale)
          state  <- slot(api)
        } yield assertTrue(status == Some(ProviderStatus.Stale), state == ProviderState.STALE)
      }
    },
    test("a sync build fails with the member's message when the member reported ERROR during the start") {
      failedBuild(OFProviderEvent.PROVIDER_ERROR, details("backend refused")) { (failure, downs) =>
        assertTrue(
          failure.map(_.getMessage) == Some("backend refused"),
          failure.exists(_.isInstanceOf[GeneralError]),
          !failure.exists(_.isInstanceOf[FatalError]),
          downs == 1
        )
      }
    },
    test("a sync build fails with a FatalError when the member reported FATAL during the start") {
      failedBuild(OFProviderEvent.PROVIDER_ERROR, fatal("credentials refused")) { (failure, downs) =>
        assertTrue(
          failure.map(_.getMessage) == Some("credentials refused"),
          failure.exists(_.isInstanceOf[FatalError]),
          downs == 1
        )
      }
    },
    test("an async build reaches Error, runs the error handler once, and is Ready again with the member") {
      withChain { (api, chain) =>
        for {
          ff       <- asyncBuild(api, chain.provider, Domain, 10.seconds)
          errors   <- Ref.make(List.empty[String])
          _        <- ff.onProviderError((error, _) => errors.update(_ :+ error.getMessage))
          _        <- chain.reportWhileStarting(OFProviderEvent.PROVIDER_ERROR, details("backend refused"))
          failed   <- awaitStatus(ff, ProviderStatus.Error)
          _        <- errors.get.repeatUntil(_.nonEmpty).timeout(5.seconds)
          _        <- emit(chain.up, OFProviderEvent.PROVIDER_READY, details("back"))
          again    <- awaitStatus(ff, ProviderStatus.Ready)
          messages <- errors.get
        } yield assertTrue(
          failed == Some(ProviderStatus.Error),
          again == Some(ProviderStatus.Ready),
          messages == List("backend refused")
        )
      }
    },
    test("an async build reaches Fatal when the member reported FATAL during the start") {
      withChain { (api, chain) =>
        for {
          ff     <- asyncBuild(api, chain.provider, Domain, 10.seconds)
          _      <- chain.reportWhileStarting(OFProviderEvent.PROVIDER_ERROR, fatal("credentials refused"))
          status <- awaitStatus(ff, ProviderStatus.Fatal)
          state  <- slot(api)
        } yield assertTrue(status == Some(ProviderStatus.Fatal), state == ProviderState.FATAL)
      }
    },
    test("the init timeout passing does not stop a chain that initialized in ERROR") {
      withChain { (api, chain) =>
        // The SDK's READY is delivered once the slot reads ERROR, so the instance has never been Ready.
        val first     = new AtomicBoolean(true)
        val lateReady = new LifecycleProbe {
          def at(point: LifecycleProbe.Point): UIO[Unit] = point match {
            case LifecycleProbe.Point.DeliverEvent("PROVIDER_READY", _) if first.compareAndSet(true, false) =>
              slot(api).repeatUntil(_ == ProviderState.ERROR).timeout(5.seconds).withClock(Clock.ClockLive).unit
            case _ => ZIO.unit
          }
        }
        for {
          ff <- FeatureFlagsFactories.buildAsync(
            chain.provider,
            domain = Some(Domain),
            version = None,
            initialHooks = Nil,
            statusRef = None,
            addShutdownFinalizer = false,
            apiOverride = Some(api),
            onReady = None,
            initTimeout = 1.hour,
            probe = lateReady
          )
          _       <- chain.reportWhileStarting(OFProviderEvent.PROVIDER_ERROR, details("backend refused"))
          failed  <- awaitStatus(ff, ProviderStatus.Error)
          wrapper <- ZIO.getOrFail(ManagedProvider.existing(chain.provider))
          // What the build's watchdog runs once the init timeout has passed.
          _     <- ff.escalateInitTimeout(wrapper, 1.hour)
          after <- ff.providerStatus
          downs <- ZIO.succeed(chain.downs.get())
          _     <- emit(chain.up, OFProviderEvent.PROVIDER_READY, details("back"))
          again <- awaitStatus(ff, ProviderStatus.Ready)
        } yield assertTrue(
          failed == Some(ProviderStatus.Error),
          after == ProviderStatus.Error,
          downs == 0,
          again == Some(ProviderStatus.Ready)
        )
      }
    },
    test("setProvider to a chain that comes up in ERROR succeeds with status Error") {
      withChain { (api, chain) =>
        for {
          ff     <- syncBuild(api, new Counting(open = true), Some(Domain), 10.seconds)
          swap   <- ff.setProvider(chain.provider).either.fork
          _      <- chain.reportWhileStarting(OFProviderEvent.PROVIDER_ERROR, details("backend refused"))
          result <- swap.join
          status <- ff.providerStatus
          state  <- slot(api)
        } yield assertTrue(result.isRight, status == ProviderStatus.Error, state == ProviderState.ERROR)
      }
    },
    test("an outer chain takes a nested chain's status, and its recovery") {
      val inner = new Starting
      val outer = chainOf(inner.provider)
      ZIO.scoped {
        for {
          _     <- ZIO.addFinalizer(ZIO.succeed(inner.release()) *> ZIO.attemptBlocking(outer.shutdown()).ignore)
          start <- ZIO.attemptBlocking(init(outer)).fork
          _     <- inner.reportWhileStarting(OFProviderEvent.PROVIDER_ERROR, details("backend refused"))
          _     <- start.join
          came  <- ZIO.succeed(stateOf(outer))
          _     <- emit(inner.up, OFProviderEvent.PROVIDER_READY, details("back"))
          again <- ZIO.succeed(stateOf(outer)).repeatUntil(_ == ProviderState.READY).timeout(5.seconds)
        } yield assertTrue(came == ProviderState.ERROR, again == Some(ProviderState.READY))
      }
    },
    test("an ERROR reported before the SDK has written READY is still the status afterwards") {
      val api    = OpenFeatureAPI.createIsolated()
      val member = new SdkPackageChild("member")
      val chain  = FeatureFlags.multiProvider(List[FeatureProvider](member))
      ZIO.scoped {
        for {
          _        <- ZIO.addFinalizer(ZIO.attemptBlocking(api.shutdown()).ignore)
          returned <- Hold(_ == LifecycleProbe.Point.InitReturned)
          _        <- ZIO.addFinalizer(returned.go)
          build    <- probedBuild(api, chain, Domain, new Holds(List(returned))).either.fork
          _        <- returned.reached.await
          _        <- emit(member, OFProviderEvent.PROVIDER_ERROR, details("before the write"))
          got      <- received(chain, "before the write")
          // Nothing signals that a report is held back: one that was not would reach the slot well within this.
          early  <- slot(api).repeatUntil(_ == ProviderState.ERROR).timeout(500.millis)
          _      <- returned.go
          result <- build.join
        } yield assertTrue(
          got,
          early.isEmpty,
          result.left.toOption.map(_.getMessage) == Some("before the write")
        )
      }
    },
    test("the second return of a member in a shared cycle keeps the ERROR it reported since the first") {
      val entered = new CountDownLatch(4)
      val answers = List(new CountDownLatch(1), new CountDownLatch(1))
      val slowly  = new CountDownLatch(1)
      val count   = new AtomicInteger(0)
      val threads = new LinkedBlockingQueue[Thread]()
      val twice   = new SdkPackageChild(
        "twice",
        onInitialize = () => {
          val n = count.getAndIncrement()
          threads.put(Thread.currentThread())
          entered.countDown()
          answers(n).await()
        }
      )
      val slow  = new SdkPackageChild("slow", onInitialize = () => { entered.countDown(); slowly.await() })
      val chain = chainOf(twice, slow)
      blocking(answers(0), answers(1), slowly) {
        val calls   = List(new Call(init(chain)), new Call(init(chain)))
        val running = reached(entered)
        // The threads of the two calls to the member, in no particular order.
        val first  = threads.take()
        val second = threads.take()
        answers(0).countDown()
        // Whichever of them returned is idle.
        val oneBack = eventually(List(first, second).exists(idle))
        twice.emit(OFProviderEvent.PROVIDER_ERROR, details("backend refused")).await()
        answers(1).countDown()
        val bothBack = eventually(idle(first) && idle(second))
        slowly.countDown()
        val ended    = calls.map(_.ended())
        val failures = calls.flatMap(_.failure)
        val state    = stateOf(chain)
        chain.shutdown()
        assertTrue(
          running,
          oneBack,
          bothBack,
          ended == List(true, true),
          failures.isEmpty,
          state == ProviderState.ERROR
        )
      }
    },
    test("an initialize() that joined and returns last changes neither the state nor what the owner was told") {
      val entered = new CountDownLatch(2)
      val answers = List(new CountDownLatch(1), new CountDownLatch(1))
      val count   = new AtomicInteger(0)
      val member  = new SdkPackageChild(
        "member",
        onInitialize = () => {
          val n = count.getAndIncrement()
          entered.countDown()
          answers(n).await()
        }
      )
      val chain  = chainOf(member)
      val told   = new LinkedBlockingQueue[OFProviderEvent]()
      def next() = Option(told.poll(5, TimeUnit.SECONDS))
      EventProviderAccess.attach(chain, (event, _) => told.put(event))
      blocking(answers(0), answers(1)) {
        val calls   = List(new Call(init(chain)), new Call(init(chain)))
        val running = reached(entered)
        answers(0).countDown()
        val oneEnded = eventually(calls.exists(!_.thread.isAlive))
        member.emit(OFProviderEvent.PROVIDER_ERROR, details("backend refused")).await()
        val error = next()
        answers(1).countDown()
        val ended    = calls.map(_.ended())
        val failures = calls.flatMap(_.failure)
        val state    = stateOf(chain)
        member.emit(OFProviderEvent.PROVIDER_READY, details("back")).await()
        val ready = next()
        chain.shutdown()
        assertTrue(
          running,
          oneEnded,
          ended == List(true, true),
          failures.isEmpty,
          error == Some(OFProviderEvent.PROVIDER_ERROR),
          state == ProviderState.ERROR,
          ready == Some(OFProviderEvent.PROVIDER_READY)
        )
      }
    },
    test("a new initialization starts every member afresh") {
      val broken = new SdkPackageChild("broken")
      val other  = new SdkPackageChild("other")
      val chain  = chainOf(broken, other)
      blocking() {
        init(chain)
        broken.emit(OFProviderEvent.PROVIDER_ERROR, details("backend refused")).await()
        val before = stateOf(chain)
        init(chain)
        val afresh = stateOf(chain)
        // The status of the new cycle follows its members, with nothing of the old one left.
        other.emitStale()
        val stale = stateOf(chain)
        chain.shutdown()
        assertTrue(before == ProviderState.ERROR, afresh == ProviderState.READY, stale == ProviderState.STALE)
      }
    },
    test("a registry's retry of a chain ends with the slot in the status the chain came up with") {
      withChain { (api, chain) =>
        for {
          build <- syncBuild(api, chain.provider, Some(Domain), 10.seconds).either.fork
          _     <- chain.reportWhileStarting(OFProviderEvent.PROVIDER_ERROR, details("backend refused"))
          first <- build.join
          _     <- ZIO.succeed(chain.nextRound())
          // What the registry runs before it builds the domain's client again.
          retry <- ProviderRegistration
            .retryFailedInitialization(api, Some(Domain), chain.provider, 10.seconds, () => false)
            .retry(Schedule.spaced(50.millis) && Schedule.recurs(100))
            .either
            .fork
          _      <- chain.reportWhileStarting(OFProviderEvent.PROVIDER_ERROR, details("still refused"))
          result <- retry.join
          state  <- slot(api)
        } yield assertTrue(first.isLeft, result.isRight, state == ProviderState.ERROR)
      }
    },
    test("a provider switched in over a chain that was Ready can recover from STALE") {
      // The fallback is a chain, so what the wrapper reports after the switch follows the fallback's initialize().
      val fallback = FeatureFlags.multiProvider(List[FeatureProvider](new SdkPackageChild("fallback")))
      val real     = new SdkPackageChild("real") {
        @scala.annotation.nowarn("msg=deprecated")
        override def getState: ProviderState = ProviderState.STALE
      }
      ZIO.scoped {
        for {
          release <- Promise.make[Nothing, Unit]
          env     <- FeatureFlagsFactories
            .fromAcquireAsync(
              release.await.as(real: FeatureProvider),
              ZIO.succeed(fallback),
              FeatureFlagsConfig.default.withDomain(Domain).withIsolatedApi,
              // On its own: a chain would go by the provider's events, not its state.
              AcquireConfig.default.withCompose((acquired, _) => acquired),
              LifecycleProbe.none
            )
            .build
          ff = env.get[FeatureFlags]
          _     <- awaitStatus(ff, ProviderStatus.Ready)
          _     <- release.succeed(())
          stale <- awaitStatus(ff, ProviderStatus.Stale)
          _     <- emit(real, OFProviderEvent.PROVIDER_READY, details("back"))
          again <- awaitStatus(ff, ProviderStatus.Ready)
        } yield assertTrue(stale == Some(ProviderStatus.Stale), again == Some(ProviderStatus.Ready))
      }
    },
    test("a registry initializes a chain that came up in ERROR again for the next getClient, with no shutdown()") {
      afterRefusedClient { (registry, _, chain, refused) =>
        for {
          _      <- ZIO.succeed { chain.nextRound(); chain.release() }
          second <- registry.getClient(Domain).either
          status <- ZIO.foreach(second.toOption)(_.providerStatus)
          inits  <- ZIO.succeed(chain.inits.get())
          downs  <- ZIO.succeed(chain.downs.get())
        } yield assertTrue(
          refused == Some(Refused),
          status == Some(ProviderStatus.Ready),
          inits == 2,
          downs == 0
        )
      }
    },
    test("a registry's next getClient fails again while the chain's member still reports ERROR") {
      afterRefusedClient { (registry, _, chain, refused) =>
        for {
          _      <- ZIO.succeed(chain.nextRound())
          build  <- registry.getClient(Domain).either.fork
          _      <- chain.reportWhileStarting(OFProviderEvent.PROVIDER_ERROR, details("still refused"))
          second <- build.join
          inits  <- ZIO.succeed(chain.inits.get())
          downs  <- ZIO.succeed(chain.downs.get())
        } yield assertTrue(
          refused == Some(Refused),
          refusal(second) == Some(Refused),
          inits == 2,
          downs == 0
        )
      }
    },
    test("a registry does not initialize a chain again once it has recovered from the ERROR it came up in") {
      afterRefusedClient { (registry, api, chain, refused) =>
        for {
          _         <- emit(chain.up, OFProviderEvent.PROVIDER_READY, details("back"))
          recovered <- slot(api).repeatUntil(_ == ProviderState.READY).timeout(5.seconds)
          // Released, so that a second initialize() would fail this test by its count rather than hang it.
          _      <- ZIO.succeed { chain.nextRound(); chain.release() }
          second <- registry.getClient(Domain).either
          status <- ZIO.foreach(second.toOption)(_.providerStatus)
          inits  <- ZIO.succeed(chain.inits.get())
          downs  <- ZIO.succeed(chain.downs.get())
        } yield assertTrue(
          refused == Some(Refused),
          recovered == Some(ProviderState.READY),
          status == Some(ProviderStatus.Ready),
          inits == 1,
          downs == 0
        )
      }
    },
    test("an ERROR reported between the chain's return and the wrapper's reading fails a sync build") {
      reportedAfterReturn(details("backend refused")) { (got, failure) =>
        assertTrue(
          got,
          failure.map(_.getMessage) == Some("backend refused"),
          failure.exists(_.isInstanceOf[GeneralError])
        )
      }
    },
    test("a FATAL reported between the chain's return and the wrapper's reading fails a sync build as fatal") {
      reportedAfterReturn(fatal("credentials refused")) { (got, failure) =>
        assertTrue(
          got,
          failure.map(_.getMessage) == Some("credentials refused"),
          failure.exists(_.isInstanceOf[FatalError])
        )
      }
    },
    test("an ERROR reported between the chain's return and the wrapper's reading reaches the error handler once") {
      val api    = OpenFeatureAPI.createIsolated()
      val member = new SdkPackageChild("member")
      val chain  = FeatureFlags.multiProvider(List[FeatureProvider](member))
      ZIO.scoped {
        for {
          _        <- ZIO.addFinalizer(ZIO.attemptBlocking(api.shutdown()).ignore)
          returned <- callReturned
          _        <- ZIO.addFinalizer(returned.go)
          ff       <- probedAsync(api, chain, new Holds(List(returned)))
          errors   <- Ref.make(List.empty[String])
          _        <- ff.onProviderError((error, _) => errors.update(_ :+ error.getMessage))
          _        <- returned.reached.await
          _        <- emit(member, OFProviderEvent.PROVIDER_ERROR, details("backend refused"))
          got      <- received(chain, "backend refused")
          _        <- returned.go
          failed   <- awaitStatus(ff, ProviderStatus.Error)
          _        <- errors.get.repeatUntil(_.nonEmpty).timeout(5.seconds)
          // A later event follows any second delivery of the ERROR.
          _        <- emit(member, OFProviderEvent.PROVIDER_READY, details("back"))
          again    <- awaitStatus(ff, ProviderStatus.Ready)
          messages <- errors.get
        } yield assertTrue(
          got,
          failed == Some(ProviderStatus.Error),
          again == Some(ProviderStatus.Ready),
          messages == List("backend refused")
        )
      }
    },
    test("what a chain reported before a rollback's initialize() does not pass for the SDK's write") {
      withChain { (api, chain) =>
        val armed = new AtomicBoolean(false)
        for {
          entering <- Hold(_ == LifecycleProbe.Point.InitEntering, armed)
          _        <- ZIO.addFinalizer(entering.go)
          holds = new Holds(List(entering))
          // The first initialize() to enter once a rollback has begun is the rollback's.
          probe = new LifecycleProbe {
            def at(point: LifecycleProbe.Point): UIO[Unit] =
              ZIO.succeed(if (point == LifecycleProbe.Point.SwapRollback) armed.set(true)) *> holds.at(point)
          }
          _       <- ZIO.succeed(chain.release())
          ff      <- probedBuild(api, chain.provider, Domain, probe)
          _       <- ZIO.succeed(chain.nextRound())
          swap    <- ff.setProvider(new Counting(failure = Some("cannot start"), open = true)).either.fork
          entered <- entering.reached.await.timeout(5.seconds)
          // From the chain as it was: the last message shows that the READY before it has arrived too.
          _      <- emit(chain.up, OFProviderEvent.PROVIDER_ERROR, details("first"))
          _      <- emit(chain.up, OFProviderEvent.PROVIDER_READY, details("back"))
          _      <- emit(chain.up, OFProviderEvent.PROVIDER_ERROR, details("second"))
          got    <- received(chain.provider, "second")
          _      <- entering.go
          _      <- chain.reportWhileStarting(OFProviderEvent.PROVIDER_ERROR, details("during the rollback"))
          result <- swap.join
          state  <- slot(api)
          status <- ff.providerStatus
        } yield assertTrue(
          entered.isDefined,
          got,
          result.isLeft,
          state == ProviderState.ERROR,
          status == ProviderStatus.Error
        )
      }
    },
    test("a shutdown() while a status waits for the SDK's write returns promptly and delivers nothing") {
      val api    = OpenFeatureAPI.createIsolated()
      val member = new SdkPackageChild("member")
      val chain  = FeatureFlags.multiProvider(List[FeatureProvider](member))
      ZIO.scoped {
        for {
          _        <- ZIO.addFinalizer(ZIO.attemptBlocking(api.shutdown()).ignore)
          returned <- Hold(_ == LifecycleProbe.Point.InitReturned)
          _        <- ZIO.addFinalizer(returned.go)
          build    <- probedBuild(api, chain, Domain, new Holds(List(returned))).either.fork
          _        <- returned.reached.await
          _        <- emit(member, OFProviderEvent.PROVIDER_ERROR, details("never delivered"))
          got      <- received(chain, "never delivered")
          wrapper  <- ZIO.getOrFail(ManagedProvider.existing(chain))
          took     <- ZIO.attemptBlocking(wrapper.shutDownByLibrary()).timed.map(_._1)
          // Its thread gone, the lane has nothing left that could deliver.
          running <- ZIO.succeed(wrapper.laneRunning)
          _       <- returned.go
          _       <- build.join
          state   <- slot(api)
        } yield assertTrue(got, took.toMillis < 2000L, !running, state != ProviderState.ERROR)
      }
    },
    test("an initialize() that throws after a member reported STALE during it fails and does not settle Stale") {
      val entered = new CountDownLatch(1)
      val answer  = new CountDownLatch(1)
      val count   = new AtomicInteger(0)
      // The build's call waits and then throws; a second owner's call, which shares the cycle, returns at once.
      val member = new SdkPackageChild(
        "member",
        onInitialize = () =>
          if (count.incrementAndGet() == 1) {
            entered.countDown()
            answer.await(10, TimeUnit.SECONDS): Unit
            throw new RuntimeException("start failed")
          }
      )
      val chain = FeatureFlags.multiProvider(List[FeatureProvider](member))
      val api   = OpenFeatureAPI.createIsolated()
      ZIO.scoped {
        for {
          _       <- ZIO.addFinalizer(ZIO.attemptBlocking(api.shutdown()).ignore)
          _       <- ZIO.addFinalizer(ZIO.succeed(answer.countDown()))
          build   <- syncBuild(api, chain, Some(Domain), 10.seconds).either.fork
          started <- ZIO.attemptBlocking(reached(entered))
          _       <- ZIO.attemptBlocking(init(chain))
          // The chain runs now, so it passes both on; the message of the second shows that the STALE has arrived.
          _      <- ZIO.attemptBlocking(member.emitStale())
          _      <- emit(member, OFProviderEvent.PROVIDER_ERROR, details("after the stale"))
          got    <- received(chain, "after the stale")
          _      <- ZIO.succeed(answer.countDown())
          result <- build.join
          // The build fails when the call throws, a moment before the SDK writes the slot.
          state <- slot(api).repeatUntil(_ == ProviderState.ERROR).timeout(5.seconds)
          causes = result.left.toOption.toList.flatMap(e => Iterator.iterate(e)(_.getCause).takeWhile(_ != null))
        } yield assertTrue(
          started,
          got,
          causes.exists(c => Option(c.getMessage).exists(_.contains("start failed"))),
          state == Some(ProviderState.ERROR)
        )
      }
    }
  ) @@ TestAspect.withLiveClock @@ TestAspect.timeout(60.seconds)
}
