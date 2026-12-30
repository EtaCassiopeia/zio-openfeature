package zio.openfeature.extras

import dev.openfeature.sdk.{
  EvaluationContext => OFEvaluationContext,
  EventProvider,
  EventProviderAccess,
  FeatureProvider => OFFeatureProvider,
  ImmutableContext,
  Metadata,
  ProviderEvent => OFProviderEvent,
  ProviderEventDetails,
  ProviderState,
  Value
}
import zio._
import zio.openfeature._
import zio.openfeature.internal.{ProviderEvaluations, StatusAfterInit}
import zio.test._

import java.util.concurrent.{CountDownLatch, TimeUnit}
import java.util.concurrent.atomic.{AtomicInteger, AtomicReference}

/** A CachingProvider or CircuitBreakerProvider around a chain passes on the status the chain came up with, and hears of
  * a configuration change while the chain is initialized again.
  */
object WrappedChainStatusSpec extends ZIOSpecDefault {

  /** Counts its boolean evaluations; its `shutdown()` leaves its emitter alive. */
  final private class Member(name: String, onInitialize: () => Unit = () => ()) extends EventProvider {
    val reads = new AtomicInteger(0)

    @scala.annotation.nowarn("msg=deprecated")
    override def getMetadata: Metadata                      = new Metadata { override def getName: String = name }
    override def initialize(ctx: OFEvaluationContext): Unit = onInitialize()
    override def shutdown(): Unit                           = ()

    override def getBooleanEvaluation(k: String, d: java.lang.Boolean, c: OFEvaluationContext) = {
      reads.incrementAndGet()
      ProviderEvaluations.of[java.lang.Boolean](java.lang.Boolean.TRUE, "STATIC")
    }
    override def getStringEvaluation(k: String, d: String, c: OFEvaluationContext) = ProviderEvaluations.of(d, "STATIC")
    override def getIntegerEvaluation(k: String, d: java.lang.Integer, c: OFEvaluationContext) =
      ProviderEvaluations.of(d, "STATIC")
    override def getDoubleEvaluation(k: String, d: java.lang.Double, c: OFEvaluationContext) =
      ProviderEvaluations.of(d, "STATIC")
    override def getObjectEvaluation(k: String, d: Value, c: OFEvaluationContext) = ProviderEvaluations.of(d, "STATIC")

    def send(event: OFProviderEvent): Unit =
      emit(event, ProviderEventDetails.builder().build()).await()
  }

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

    val up = new Member(
      "up",
      () => {
        val r = round.get()
        r.startedOn.set(Thread.currentThread())
        r.started.countDown()
      }
    )

    private val slow = new Member(
      "slow",
      () => {
        val r = round.get()
        r.entered.countDown()
        r.answer.await(10, TimeUnit.SECONDS): Unit
      }
    )

    val provider: OFFeatureProvider = FeatureFlags.multiProvider(List[OFFeatureProvider](up, slow))

    def nextRound(): Unit = round.set(new Round)

    def release(): Unit = round.get().answer.countDown()

    def awaitSlowEntered(): Boolean = round.get().entered.await(10, TimeUnit.SECONDS)

    /** `up` reports once its `initialize()` has returned, while the other one still starts; then that one returns. */
    def reportWhileStarting(event: OFProviderEvent): Task[Unit] =
      ZIO.attemptBlocking {
        val r = round.get()
        require(r.started.await(10, TimeUnit.SECONDS), "up did not start")
        require(awaitSlowEntered(), "slow did not start")
        // Its thread waits for work: `up`'s own call has returned.
        val deadline = java.lang.System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (r.startedOn.get().getState != Thread.State.WAITING && java.lang.System.nanoTime() < deadline)
          Thread.sleep(1)
        up.send(event)
        r.answer.countDown()
      }
  }

  private val config = FeatureFlagsConfig.default.withIsolatedApi.withAsyncInit

  private def breaker(p: OFFeatureProvider): CircuitBreakerProvider = CircuitBreakerProvider(p)
  private def cache(p: OFFeatureProvider): CachingProvider          = CachingProvider(p)

  private def awaitStatus(ff: FeatureFlags, status: ProviderStatus): UIO[Option[ProviderStatus]] =
    ff.providerStatus.repeatUntil(_ == status).timeout(5.seconds)

  private def errorAndBack(wrap: OFFeatureProvider => OFFeatureProvider): Task[TestResult] =
    ZIO.scoped {
      val chain = new Starting
      for {
        env <- FeatureFlags.fromProvider(wrap(chain.provider), config).build
        _   <- ZIO.addFinalizer(ZIO.succeed(chain.release()))
        ff = env.get[FeatureFlags]
        _      <- chain.reportWhileStarting(OFProviderEvent.PROVIDER_ERROR)
        failed <- awaitStatus(ff, ProviderStatus.Error)
        _      <- ZIO.attemptBlocking(chain.up.send(OFProviderEvent.PROVIDER_READY))
        again  <- awaitStatus(ff, ProviderStatus.Ready)
      } yield assertTrue(failed == Some(ProviderStatus.Error), again == Some(ProviderStatus.Ready))
    }

  // Every status read from the build until long after the chain has come up in ERROR.
  private def statusesOfAChainThatComesUpInError: Task[Set[ProviderStatus]] =
    ZIO.scoped {
      val chain = new Starting
      for {
        env <- FeatureFlags.fromProvider(breaker(chain.provider), config).build
        _   <- ZIO.addFinalizer(ZIO.succeed(chain.release()))
        ff = env.get[FeatureFlags]
        seen <- Ref.make(Set.empty[ProviderStatus])
        watch = ff.providerStatus.flatMap(status => seen.update(_ + status))
        watcher <- watch.forever.fork
        _       <- chain.reportWhileStarting(OFProviderEvent.PROVIDER_ERROR)
        _       <- awaitStatus(ff, ProviderStatus.Error)
        _       <- watch.repeatN(500)
        _       <- watcher.interrupt
        all     <- seen.get
      } yield all
    }

  private def read(provider: OFFeatureProvider): Unit =
    provider.getBooleanEvaluation("f", java.lang.Boolean.FALSE, new ImmutableContext()): Unit

  def spec = suite("WrappedChainStatusSpec")(
    test("under a CachingProvider the status is Error, and Ready again with the member") {
      errorAndBack(cache)
    },
    test("under a CircuitBreakerProvider the status is Error, and Ready again with the member") {
      errorAndBack(breaker)
    },
    test("a breaker around a chain that comes up in ERROR is never read as Stale, 200 rounds") {
      ZIO
        .foreach((1 to 200).toList)(_ => statusesOfAChainThatComesUpInError)
        .map(rounds =>
          assertTrue(
            rounds.count(_.contains(ProviderStatus.Stale)) == 0,
            rounds.count(_.contains(ProviderStatus.Error)) == 200
          )
        )
    },
    test("under both wrappers the status is Error, and Ready again with the member") {
      errorAndBack(p => breaker(cache(p)))
    },
    test("a CircuitBreakerProvider opens on a chain that came up in Error, and announces that status once") {
      val chain   = new Starting
      val wrapper = breaker(chain.provider)
      val sent    = new AtomicReference(List.empty[OFProviderEvent])
      ZIO.scoped {
        for {
          _ <- ZIO.addFinalizer(ZIO.succeed(chain.release()) *> ZIO.attemptBlocking(wrapper.shutdown()).ignore)
          _ <- ZIO.attempt(EventProviderAccess.attach(wrapper, (event, _) => sent.updateAndGet(event :: _): Unit))
          initialize <- ZIO.attemptBlocking(wrapper.initialize(new ImmutableContext())).fork
          _          <- chain.reportWhileStarting(OFProviderEvent.PROVIDER_ERROR)
          _          <- initialize.join
          opened = wrapper.breaker.currentState
          // The wrapper sends its events in order, so anything the poll announced arrives before this one.
          _     <- ZIO.attemptBlocking(chain.up.send(OFProviderEvent.PROVIDER_CONFIGURATION_CHANGED))
          after <- ZIO
            .succeed(sent.get())
            .repeatUntil(_.contains(OFProviderEvent.PROVIDER_CONFIGURATION_CHANGED))
            .timeout(5.seconds)
          polled = opened match {
            case CircuitState.Open(_, OpenReason.Polled, _) => true
            case _                                          => false
          }
        } yield assertTrue(
          polled,
          // Newest first: the chain's status, and not the poll's STALE.
          after == Some(List(OFProviderEvent.PROVIDER_CONFIGURATION_CHANGED, OFProviderEvent.PROVIDER_ERROR))
        )
      }
    },
    test("a configuration change reported while the chain is initialized again clears the cache above it") {
      val chain   = new Starting
      val wrapper = cache(chain.provider)
      ZIO.scoped {
        for {
          _      <- ZIO.addFinalizer(ZIO.succeed(chain.release()) *> ZIO.attemptBlocking(wrapper.shutdown()).ignore)
          before <- ZIO.attemptBlocking {
            chain.release()
            wrapper.initialize(new ImmutableContext())
            read(wrapper)
            read(wrapper)
            chain.up.reads.get()
          }
          _       <- ZIO.succeed(chain.nextRound())
          again   <- ZIO.attemptBlocking(wrapper.initialize(new ImmutableContext())).fork
          entered <- ZIO.attemptBlocking(chain.awaitSlowEntered())
          _       <- ZIO.attemptBlocking(chain.up.send(OFProviderEvent.PROVIDER_CONFIGURATION_CHANGED))
          // While the other member still starts: the change does not wait for the chain.
          after <- ZIO
            .attemptBlocking { read(wrapper); chain.up.reads.get() }
            .repeatUntil(_ > before)
            .timeout(5.seconds)
          _ <- ZIO.succeed(chain.release())
          _ <- again.join
        } yield assertTrue(before == 1, entered, after == Some(2))
      }
    },
    test("around a provider that is not a chain a cache makes no statement about its status, a breaker states READY") {
      ZIO.attemptBlocking {
        val cached  = cache(new Member("plain"))
        val guarded = breaker(new Member("plain"))
        val chained = cache(FeatureFlags.multiProvider(List[OFFeatureProvider](new Member("member"))))
        val all     = List[OFFeatureProvider](cached, guarded, chained)
        try {
          all.foreach(_.initialize(new ImmutableContext()))
          // Read here: the providers are shut down before an assertion's arguments are evaluated.
          val ofCached  = StatusAfterInit.of(cached)
          val ofGuarded = StatusAfterInit.of(guarded).map(_.state)
          val ofChained = StatusAfterInit.of(chained).map(_.state)
          assertTrue(
            ofCached.isEmpty,
            ofGuarded == Some(ProviderState.READY),
            ofChained == Some(ProviderState.READY)
          )
        } finally all.foreach(_.shutdown())
      }
    }
  ) @@ TestAspect.withLiveClock @@ TestAspect.timeout(60.seconds)
}
