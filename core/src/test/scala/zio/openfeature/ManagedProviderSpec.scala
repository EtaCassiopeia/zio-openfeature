package zio.openfeature

import zio.openfeature.internal.{LifecycleProbe, ManagedProvider, ProviderEvaluations}

import dev.openfeature.sdk.{
  EvaluationContext => OFEvaluationContext,
  EventProvider,
  EventProviderAccess,
  ImmutableContext,
  Metadata,
  OpenFeatureAPI,
  ProviderEvent,
  ProviderEventDetails,
  ProviderState,
  Value
}
import zio._
import zio.test._

import java.util.concurrent.{ConcurrentHashMap, CopyOnWriteArrayList, CountDownLatch, TimeUnit}
import java.util.concurrent.atomic.{AtomicInteger, AtomicReference}

// The registered wrapper observes its provider: initialize() per domain and cycle, shutdown() once per cycle, and the
// provider's events in the order it received them.
object ManagedProviderSpec extends ZIOSpecDefault {

  private val ctx = new ImmutableContext()

  /** A provider whose `initialize()` blocks on `gate` and then throws `failWith` if set; counts its shutdowns. */
  private class Delegate extends EventProvider {
    val gate      = new AtomicReference[CountDownLatch](new CountDownLatch(0))
    val failWith  = new AtomicReference[Option[Throwable]](None)
    val shutdowns = new AtomicInteger(0)
    val initsSeen = new AtomicInteger(0)

    @scala.annotation.nowarn("msg=deprecated")
    override def getMetadata: Metadata                    = new Metadata { override def getName: String = "delegate" }
    override def initialize(c: OFEvaluationContext): Unit = {
      initsSeen.incrementAndGet()
      val _ = gate.get().await(10, TimeUnit.SECONDS)
      failWith.get().foreach(e => throw e)
    }
    override def shutdown(): Unit = { shutdowns.incrementAndGet(); () }
    override def getBooleanEvaluation(k: String, d: java.lang.Boolean, c: OFEvaluationContext) =
      ProviderEvaluations.of[java.lang.Boolean](d, "STATIC")
    override def getStringEvaluation(k: String, d: String, c: OFEvaluationContext) = ProviderEvaluations.of(d, "STATIC")
    override def getIntegerEvaluation(k: String, d: java.lang.Integer, c: OFEvaluationContext) =
      ProviderEvaluations.of(d, "STATIC")
    override def getDoubleEvaluation(k: String, d: java.lang.Double, c: OFEvaluationContext) =
      ProviderEvaluations.of(d, "STATIC")
    override def getObjectEvaluation(k: String, d: Value, c: OFEvaluationContext) = ProviderEvaluations.of(d, "STATIC")

    def emitAndWait(event: ProviderEvent): Unit = { emit(event, ProviderEventDetails.builder().build()).await(); () }
  }

  private def initOn(wrapper: ManagedProvider, domain: Option[String]): UIO[Fiber[Throwable, Unit]] =
    ZIO.attemptBlocking(domain.fold(wrapper.initialize(ctx))(d => wrapper.initialize(ctx, d))).fork

  private def eventually(cond: => Boolean): UIO[Boolean] =
    Live.live(ZIO.succeed(cond).repeatUntil(identity).timeout(5.seconds)).map(_.contains(true))

  def spec = suite("ManagedProviderSpec")(
    test("initialize() is counted per domain while it runs, and its outcome completes when it returns") {
      val delegate = new Delegate
      delegate.gate.set(new CountDownLatch(1))
      val wrapper = ManagedProvider(delegate)
      for {
        outcome <- wrapper.initOutcome.fork // awaited before the call starts
        running <- initOn(wrapper, Some("a"))
        entered <- eventually(wrapper.initsInFlight(Some("a")) == 1)
        other = wrapper.initsInFlight(None)
        _    <- ZIO.succeed(delegate.gate.get().countDown())
        _    <- running.join
        done <- outcome.join.timeout(5.seconds).exit
        after = wrapper.initsInFlight(Some("a"))
      } yield assertTrue(entered, other == 0, done == Exit.succeed(Some(())), after == 0)
    } @@ TestAspect.withLiveClock,
    test("the outcome fails with the exception initialize() threw") {
      val delegate = new Delegate
      val boom     = new RuntimeException("boom")
      delegate.failWith.set(Some(boom))
      val wrapper = ManagedProvider(delegate)
      for {
        thrown  <- initOn(wrapper, None).flatMap(_.join).either
        outcome <- wrapper.initOutcome.either
      } yield assertTrue(
        thrown.left.toOption.exists(_ eq boom),
        outcome.left.toOption.exists(_ eq boom),
        wrapper.initsInFlight(None) == 0
      )
    },
    test("a later initialize() in the same cycle gets a fresh outcome") {
      val delegate = new Delegate
      delegate.failWith.set(Some(new RuntimeException("first")))
      val wrapper = ManagedProvider(delegate)
      for {
        _      <- initOn(wrapper, None).flatMap(_.join).either
        _      <- ZIO.succeed(delegate.failWith.set(None))
        _      <- initOn(wrapper, None).flatMap(_.join)
        second <- wrapper.initOutcome.either
      } yield assertTrue(second == Right(()))
    },
    test("shutdown() reaches the provider once per cycle, and again after a new initialize()") {
      val delegate = new Delegate
      val wrapper  = ManagedProvider(delegate)
      for {
        _ <- initOn(wrapper, None).flatMap(_.join)
        _ <- ZIO.attemptBlocking { wrapper.shutdown(); wrapper.shutdown() }
        once = (delegate.shutdowns.get(), wrapper.shutDownInCycle)
        _ <- initOn(wrapper, None).flatMap(_.join)
        fresh = wrapper.shutDownInCycle
        _ <- ZIO.attemptBlocking(wrapper.shutdown())
      } yield assertTrue(once == ((1, true)), !fresh, delegate.shutdowns.get() == 2)
    },
    test("shutDownRunning is true only while a shutdown() of the cycle runs") {
      val entered  = new CountDownLatch(1)
      val release  = new CountDownLatch(1)
      val delegate = new Delegate {
        override def shutdown(): Unit = { entered.countDown(); release.await(10, TimeUnit.SECONDS); super.shutdown() }
      }
      val wrapper = ManagedProvider(delegate)
      for {
        _       <- initOn(wrapper, None).flatMap(_.join)
        before  <- ZIO.succeed(wrapper.shutDownRunning)
        closing <- ZIO.attemptBlocking(wrapper.shutdown()).fork
        _       <- ZIO.attemptBlocking(entered.await(10, TimeUnit.SECONDS))
        during  <- ZIO.succeed(wrapper.shutDownRunning)
        _       <- ZIO.succeed(release.countDown())
        _       <- closing.join
        after   <- ZIO.succeed(wrapper.shutDownRunning)
        _       <- initOn(wrapper, None).flatMap(_.join)
        fresh   <- ZIO.succeed(wrapper.shutDownRunning)
      } yield assertTrue(!before, during, !after, !fresh)
    },
    test("shutDownRunning stays true while a shutdown() runs, even after an initialize() enters") {
      val entered  = new CountDownLatch(1)
      val release  = new CountDownLatch(1)
      val delegate = new Delegate {
        override def shutdown(): Unit = { entered.countDown(); release.await(10, TimeUnit.SECONDS); super.shutdown() }
      }
      val wrapper = ManagedProvider(delegate)
      for {
        _       <- initOn(wrapper, None).flatMap(_.join)
        closing <- ZIO.attemptBlocking(wrapper.shutdown()).fork
        _       <- ZIO.attemptBlocking(entered.await(10, TimeUnit.SECONDS))
        _       <- initOn(wrapper, None).flatMap(_.join)
        reinit  <- ZIO.succeed(wrapper.shutDownRunning)
        _       <- ZIO.succeed(release.countDown())
        _       <- closing.join
        after   <- ZIO.succeed(wrapper.shutDownRunning)
      } yield assertTrue(reinit, !after)
    },
    test("interrupting a wait for a running shutdown() leaves it reading as running until the call returns") {
      val entered  = new CountDownLatch(1)
      val release  = new CountDownLatch(1)
      val delegate = new Delegate {
        override def shutdown(): Unit = { entered.countDown(); release.await(10, TimeUnit.SECONDS); super.shutdown() }
      }
      val wrapper = ManagedProvider(delegate)
      for {
        _          <- initOn(wrapper, None).flatMap(_.join)
        closing    <- ZIO.attemptBlocking(wrapper.shutdown()).fork
        _          <- ZIO.attemptBlocking(entered.await(10, TimeUnit.SECONDS))
        waiting    <- wrapper.awaitShutDownReturned(10.seconds).fork
        _          <- waiting.interrupt
        afterWait  <- ZIO.succeed(wrapper.shutDownRunning)
        _          <- ZIO.succeed(release.countDown())
        _          <- closing.join
        afterClose <- ZIO.succeed(wrapper.shutDownRunning)
      } yield assertTrue(afterWait, !afterClose)
    },
    test("a shutdown() that throws is recorded as returned without success, after the call, and the throw propagates") {
      val points = new CopyOnWriteArrayList[LifecycleProbe.Point]()
      val probe  = new LifecycleProbe {
        def at(point: LifecycleProbe.Point): UIO[Unit] = ZIO.succeed(points.add(point)).unit
      }
      val delegate = new Delegate {
        override def shutdown(): Unit = { shutdowns.incrementAndGet(); throw new RuntimeException("shutdown fails") }
      }
      val wrapper = ManagedProvider(delegate, probe)
      for {
        _      <- initOn(wrapper, None).flatMap(_.join)
        thrown <- ZIO.attemptBlocking(wrapper.shutdown()).either
        again  <- ZIO.attemptBlocking(wrapper.shutdown()).either
        recorded = points.toArray.toList.collect {
          case LifecycleProbe.Point.ProviderShutDown(_, _, _) => "called"
          case LifecycleProbe.Point.ShutdownReturned(_, ok)   => s"returned $ok"
        }
      } yield assertTrue(
        thrown.left.exists(_.getMessage == "shutdown fails"),
        again.isRight,
        delegate.shutdowns.get() == 1,
        wrapper.shutDownInCycle,
        recorded == List("called", "returned false")
      )
    },
    test("the provider's events are forwarded again in the cycle after a shutdown") {
      val delegate = new Delegate
      val wrapper  = ManagedProvider(delegate)
      val seen     = new CopyOnWriteArrayList[ProviderEvent]()
      EventProviderAccess.attach(wrapper, (e, _) => { seen.add(e); () })
      for {
        _      <- initOn(wrapper, None).flatMap(_.join)
        _      <- ZIO.attemptBlocking(delegate.emitAndWait(ProviderEvent.PROVIDER_CONFIGURATION_CHANGED))
        first  <- eventually(seen.size == 1)
        _      <- ZIO.attemptBlocking(wrapper.shutdown())
        _      <- initOn(wrapper, None).flatMap(_.join)
        _      <- ZIO.attemptBlocking(delegate.emitAndWait(ProviderEvent.PROVIDER_STALE))
        second <- eventually(seen.size == 2)
        _      <- ZIO.attemptBlocking(wrapper.shutdown())
      } yield assertTrue(first, second)
    } @@ TestAspect.withLiveClock,
    test("a shutdown that overlaps the next initialize() leaves the new cycle's events flowing") {
      val release  = new CountDownLatch(1)
      val entered  = new CountDownLatch(1)
      val delegate = new Delegate {
        override def shutdown(): Unit = {
          entered.countDown(); val _ = release.await(10, TimeUnit.SECONDS); super.shutdown()
        }
      }
      val wrapper = ManagedProvider(delegate)
      val seen    = new CopyOnWriteArrayList[ProviderEvent]()
      EventProviderAccess.attach(wrapper, (e, _) => { seen.add(e); () })
      for {
        _        <- initOn(wrapper, None).flatMap(_.join)
        stopping <- ZIO.attemptBlocking(wrapper.shutdown()).fork
        _        <- ZIO.attemptBlocking(entered.await(5, TimeUnit.SECONDS))
        _        <- initOn(wrapper, None).flatMap(_.join)
        _        <- ZIO.succeed(release.countDown())
        _        <- stopping.join
        _        <- ZIO.attemptBlocking(delegate.emitAndWait(ProviderEvent.PROVIDER_STALE))
        arrived  <- eventually(seen.contains(ProviderEvent.PROVIDER_STALE))
        cycle = wrapper.shutDownInCycle
        _ <- ZIO.attemptBlocking(wrapper.shutdown())
      } yield assertTrue(arrived, !cycle)
    } @@ TestAspect.withLiveClock,
    test("events the provider emits while a shutdown overlaps the next initialize() reach the new cycle") {
      val release  = new CountDownLatch(1)
      val entered  = new CountDownLatch(1)
      val delegate = new Delegate {
        override def shutdown(): Unit = {
          entered.countDown(); val _ = release.await(10, TimeUnit.SECONDS); super.shutdown()
        }
      }
      val wrapper = ManagedProvider(delegate)
      val seen    = new CopyOnWriteArrayList[ProviderEvent]()
      EventProviderAccess.attach(wrapper, (e, _) => { seen.add(e); () })
      for {
        _        <- initOn(wrapper, None).flatMap(_.join)
        stopping <- ZIO.attemptBlocking(wrapper.shutdown()).fork
        _        <- ZIO.attemptBlocking(entered.await(5, TimeUnit.SECONDS))
        _        <- initOn(wrapper, None).flatMap(_.join)
        // The last cycle's shutdown() still runs, so it has not detached anything.
        _       <- ZIO.attemptBlocking(delegate.emitAndWait(ProviderEvent.PROVIDER_STALE))
        arrived <- eventually(seen.contains(ProviderEvent.PROVIDER_STALE))
        _       <- ZIO.succeed(release.countDown())
        _       <- stopping.join
        _       <- ZIO.attemptBlocking(wrapper.shutdown())
      } yield assertTrue(arrived)
    } @@ TestAspect.withLiveClock,
    test("an ERROR the provider's emitter delivers after the next cycle started is dropped, with its message") {
      val reached = new CountDownLatch(1)
      val release = new CountDownLatch(1)
      val held    = {
        val b = ProviderEventDetails.builder()
        b.message("from the last cycle")
        new ProviderEventDetails(b) {
          override def getMessage: String = {
            reached.countDown(); val _ = release.await(10, TimeUnit.SECONDS); super.getMessage
          }
        }
      }
      val delegate = new Delegate
      val wrapper  = ManagedProvider(delegate)
      val seen     = new CopyOnWriteArrayList[ProviderEvent]()
      EventProviderAccess.attach(wrapper, (e, _) => { seen.add(e); () })
      for {
        _       <- initOn(wrapper, None).flatMap(_.join)
        emitted <- ZIO.succeed(delegate.emit(ProviderEvent.PROVIDER_ERROR, held))
        _       <- ZIO.attemptBlocking(reached.await(5, TimeUnit.SECONDS))
        _       <- ZIO.attemptBlocking(wrapper.shutdown())
        _       <- initOn(wrapper, None).flatMap(_.join)
        _       <- ZIO.succeed(release.countDown())
        _       <- ZIO.attemptBlocking(emitted.await())
        // A marker through the new cycle's lane: anything enqueued before it has been delivered by then.
        _      <- ZIO.attemptBlocking(delegate.emitAndWait(ProviderEvent.PROVIDER_CONFIGURATION_CHANGED))
        marker <- eventually(seen.contains(ProviderEvent.PROVIDER_CONFIGURATION_CHANGED))
        message = wrapper.lastErrorMessage
        _ <- ZIO.attemptBlocking(wrapper.shutdown())
      } yield assertTrue(marker, !seen.contains(ProviderEvent.PROVIDER_ERROR), message.isEmpty)
    } @@ TestAspect.withLiveClock,
    test("a provider's ERROR then STALE, a hundred times over, leaves the slot STALE every time") {
      ZIO
        .attemptBlocking {
          val delegate = new Delegate
          val wrapper  = ManagedProvider(delegate)
          val api      = OpenFeatureAPI.createIsolated()
          val domain   = s"managed-${java.util.UUID.randomUUID()}"
          val counts   = new ConcurrentHashMap[ProviderEvent, AtomicInteger]()
          try {
            api.setProviderAndWait(domain, wrapper)
            List(ProviderEvent.PROVIDER_ERROR, ProviderEvent.PROVIDER_STALE).foreach { e =>
              counts.put(e, new AtomicInteger(0))
              api.getClient(domain).on(e, _ => { counts.get(e).incrementAndGet(); () })
            }
            (1 to 100).iterator
              .map { r =>
                delegate.emitAndWait(ProviderEvent.PROVIDER_ERROR)
                delegate.emitAndWait(ProviderEvent.PROVIDER_STALE)
                val deadline = java.lang.System.nanoTime() + 5.seconds.toNanos
                while (
                  (counts
                    .get(ProviderEvent.PROVIDER_ERROR)
                    .get() < r || counts.get(ProviderEvent.PROVIDER_STALE).get() < r)
                  && java.lang.System.nanoTime() < deadline
                ) Thread.sleep(1)
                val state = api.getClient(domain).getProviderState
                if (state != ProviderState.STALE) Some(s"round $r ended $state") else None
              }
              .collectFirst { case Some(m) => m }
          } finally api.shutdown()
        }
        .map(failure => assertTrue(failure.isEmpty))
    },
    test("wrapping an EventProvider already attached elsewhere fails at construction") {
      val delegate = new Delegate
      EventProviderAccess.attach(delegate, (_, _) => ())
      ZIO
        .attempt(ManagedProvider(delegate))
        .either
        .map(r => assertTrue(r.left.toOption.exists(_.isInstanceOf[IllegalStateException])))
    },
    test("it overrides every FeatureProvider method, so none falls back to a default instead of the provider's") {
      def sig(m: java.lang.reflect.Method) = (m.getName, m.getParameterTypes.toList)
      val surface                          = classOf[dev.openfeature.sdk.FeatureProvider].getMethods.toList
        .filter(m => !java.lang.reflect.Modifier.isStatic(m.getModifiers) && m.getDeclaringClass != classOf[Object])
        .map(sig)
        .distinct
      val declared = classOf[ManagedProvider].getDeclaredMethods.map(sig).toSet
      val missing  = surface.filterNot(declared.contains).map(_._1)
      assertTrue(missing.isEmpty) ?? s"ManagedProvider does not override: ${missing.mkString(", ")}"
    },
    test("a switchable wrapper is not cached, and only a switchable wrapper switches") {
      val first  = new Delegate
      val cached = ManagedProvider(new Delegate)
      val switch = ManagedProvider.switchable(first)
      ZIO.attempt(cached.switchTo(new Delegate)).either.map { r =>
        assertTrue(
          ManagedProvider.existing(first).isEmpty,
          switch.switchable,
          !cached.switchable,
          r.left.toOption.exists(_.isInstanceOf[IllegalStateException])
        )
      }
    },
    test("switchTo routes everything to the next provider and returns the one it replaced") {
      val first = new Delegate
      val next  = new Delegate {
        @scala.annotation.nowarn("msg=deprecated")
        override def getMetadata: Metadata = new Metadata { override def getName: String = "next" }
      }
      val switch = ManagedProvider.switchable(first)
      for {
        _        <- initOn(switch, None).flatMap(_.join)
        replaced <- ZIO.attempt(switch.switchTo(next).replaced)
      } yield assertTrue(
        replaced eq first,
        switch.delegate eq next,
        ManagedProvider.unwrap(switch) eq next,
        switch.getMetadata.getName == "next",
        first.initsSeen.get() == 1,
        next.initsSeen.get() == 0
      )
    },
    test("after a switch the next provider's events are forwarded and the replaced one is detached") {
      val first  = new Delegate
      val next   = new Delegate
      val switch = ManagedProvider.switchable(first)
      val seen   = new CopyOnWriteArrayList[ProviderEvent]()
      EventProviderAccess.attach(switch, (e, _) => { seen.add(e); () })
      for {
        _       <- initOn(switch, None).flatMap(_.join)
        _       <- ZIO.attempt(switch.switchTo(next))
        _       <- ZIO.attemptBlocking(first.emitAndWait(ProviderEvent.PROVIDER_ERROR))
        _       <- ZIO.attemptBlocking(next.emitAndWait(ProviderEvent.PROVIDER_STALE))
        arrived <- eventually(seen.size == 1)
        _       <- Live.live(ZIO.sleep(100.millis))
        // The replaced provider is free to be attached again, as the SDK requires of a provider registered elsewhere.
        reusable <- ZIO.attempt(EventProviderAccess.attach(first, (_, _) => ())).either
        _        <- ZIO.attemptBlocking(switch.shutdown())
      } yield assertTrue(arrived, seen.toArray.toList == List(ProviderEvent.PROVIDER_STALE), reusable.isRight)
    } @@ TestAspect.withLiveClock,
    test("a switch after the replaced provider reported STALE announces the next one's READY, after that STALE") {
      val first  = new Delegate
      val next   = new Delegate
      val switch = ManagedProvider.switchable(first)
      val seen   = new CopyOnWriteArrayList[ProviderEvent]()
      EventProviderAccess.attach(switch, (e, _) => { seen.add(e); () })
      for {
        _        <- initOn(switch, None).flatMap(_.join)
        _        <- ZIO.attemptBlocking(first.emitAndWait(ProviderEvent.PROVIDER_STALE))
        switched <- ZIO.attempt(switch.switchTo(next))
        applied  <- ZIO.fromCompletableFuture(switched.delivered.thenApply[AnyRef](_ => null)).timeout(5.seconds)
        _        <- ZIO.attemptBlocking(switch.shutdown())
      } yield assertTrue(
        switched.announced.contains(ProviderState.READY),
        applied.isDefined,
        seen.toArray.toList == List(ProviderEvent.PROVIDER_STALE, ProviderEvent.PROVIDER_READY)
      )
    } @@ TestAspect.withLiveClock,
    test("a switch announces nothing when the slot already reads READY and the next provider is READY") {
      val switch = ManagedProvider.switchable(new Delegate)
      for {
        _        <- initOn(switch, None).flatMap(_.join)
        switched <- ZIO.attempt(switch.switchTo(new Delegate))
        _        <- ZIO.attemptBlocking(switch.shutdown())
      } yield assertTrue(switched.announced.isEmpty, switched.delivered.isDone)
    } @@ TestAspect.withLiveClock,
    test("a switch that announces nothing still waits for the slot to apply what the replaced provider reported") {
      val first    = new Delegate
      val switch   = ManagedProvider.switchable(first)
      val seen     = new CopyOnWriteArrayList[ProviderEvent]()
      val applying = new CountDownLatch(1)
      val apply    = new CountDownLatch(1)
      // The slot's own listener, held inside the READY: the slot still reads the STALE before it.
      EventProviderAccess.attach(
        switch,
        (e, _) => {
          if (e == ProviderEvent.PROVIDER_READY) { applying.countDown(); val _ = apply.await(10, TimeUnit.SECONDS) }
          seen.add(e); ()
        }
      )
      (for {
        _        <- initOn(switch, None).flatMap(_.join)
        _        <- ZIO.attemptBlocking(first.emitAndWait(ProviderEvent.PROVIDER_STALE))
        _        <- ZIO.attempt(first.emit(ProviderEvent.PROVIDER_READY, ProviderEventDetails.builder().build()))
        held     <- ZIO.attemptBlocking(applying.await(5, TimeUnit.SECONDS))
        switched <- ZIO.attempt(switch.switchTo(new Delegate))
        early = switched.delivered.isDone
        _       <- ZIO.succeed(apply.countDown())
        applied <- ZIO.fromCompletableFuture(switched.delivered.thenApply[AnyRef](_ => null)).timeout(5.seconds)
        atEnd = seen.toArray.toList
        _ <- ZIO.attemptBlocking(switch.shutdown())
      } yield assertTrue(
        held,
        switched.announced.isEmpty,
        !early,
        applied.isDefined,
        atEnd == List(ProviderEvent.PROVIDER_STALE, ProviderEvent.PROVIDER_READY)
      )).ensuring(ZIO.succeed(apply.countDown()))
    } @@ TestAspect.withLiveClock,
    test("a switch to a provider that reads STALE announces STALE, not READY") {
      val next = new Delegate {
        @scala.annotation.nowarn("msg=deprecated")
        override def getState: ProviderState = ProviderState.STALE
      }
      val switch = ManagedProvider.switchable(new Delegate)
      val seen   = new CopyOnWriteArrayList[ProviderEvent]()
      EventProviderAccess.attach(switch, (e, _) => { seen.add(e); () })
      for {
        _        <- initOn(switch, None).flatMap(_.join)
        switched <- ZIO.attempt(switch.switchTo(next))
        _        <- ZIO.fromCompletableFuture(switched.delivered.thenApply[AnyRef](_ => null)).timeout(5.seconds)
        _        <- ZIO.attemptBlocking(switch.shutdown())
      } yield assertTrue(
        switched.announced.contains(ProviderState.STALE),
        seen.toArray.toList == List(ProviderEvent.PROVIDER_STALE)
      )
    } @@ TestAspect.withLiveClock,
    test("switchTo refuses a provider already attached elsewhere and keeps its delegate") {
      val first  = new Delegate
      val taken  = new Delegate
      val switch = ManagedProvider.switchable(first)
      EventProviderAccess.attach(taken, (_, _) => ())
      ZIO.attempt(switch.switchTo(taken)).either.map { r =>
        assertTrue(r.left.toOption.exists(_.isInstanceOf[IllegalStateException]), switch.delegate eq first)
      }
    },
    test("shutdown reaches the provider switched to, and a shut-down wrapper refuses to switch") {
      val first  = new Delegate
      val next   = new Delegate
      val later  = new Delegate
      val switch = ManagedProvider.switchable(first)
      for {
        _     <- initOn(switch, None).flatMap(_.join)
        _     <- ZIO.attempt(switch.switchTo(next))
        _     <- ZIO.attemptBlocking(switch.shutdown())
        after <- ZIO.attempt(switch.switchTo(later)).either
      } yield assertTrue(
        first.shutdowns.get() == 0,
        next.shutdowns.get() == 1,
        after.left.toOption.exists(_.isInstanceOf[IllegalStateException]),
        switch.delegate eq next
      )
    },
    test("apply returns a wrapper unchanged, and unwrap returns the provider behind it") {
      val delegate = new Delegate
      val wrapper  = ManagedProvider(delegate)
      assertTrue(
        ManagedProvider(wrapper) eq wrapper,
        ManagedProvider.unwrap(wrapper) eq delegate,
        ManagedProvider.unwrap(delegate) eq delegate,
        wrapper.getMetadata.getName == "delegate"
      )
    },
    test("an initialize() fenced before a shutdown does not reach the provider") {
      val delegate = new Delegate
      val wrapper  = ManagedProvider(delegate)
      for {
        _ <- initOn(wrapper, None).flatMap(_.join)
        seen = wrapper.shutdownsReceived
        _ <- ZIO.attemptBlocking(wrapper.shutdown())
        before = (delegate.initsSeen.get(), wrapper.initsStarted)
        fenced <- ZIO.attemptBlocking(wrapper.unlessShutDownSince(seen)(wrapper.initialize(ctx))).either
        after    = (delegate.initsSeen.get(), wrapper.initsStarted, wrapper.initsInFlightAnywhere)
        stillOff = wrapper.shutDownInCycle
        _ <- initOn(wrapper, None).flatMap(_.join)
      } yield assertTrue(
        fenced.left.exists(_.isInstanceOf[ManagedProvider.ShutDownBeforeInitialize]),
        before == ((1, 1L)),
        after == ((1, 1L, 0)),
        stillOff,
        delegate.initsSeen.get() == 2,
        !wrapper.shutDownInCycle
      )
    },
    test("a fence ends with its call: a later initialize() on the same thread reaches the provider") {
      val delegate = new Delegate
      val wrapper  = ManagedProvider(delegate)
      for {
        _ <- initOn(wrapper, None).flatMap(_.join)
        seen = wrapper.shutdownsReceived
        _        <- ZIO.attemptBlocking(wrapper.shutdown())
        outcomes <- ZIO.attemptBlocking {
          val fenced = scala.util.Try(wrapper.unlessShutDownSince(seen)(wrapper.initialize(ctx)))
          (fenced, scala.util.Try(wrapper.initialize(ctx)))
        }
      } yield assertTrue(
        outcomes._1.failed.toOption.exists(_.isInstanceOf[ManagedProvider.ShutDownBeforeInitialize]),
        outcomes._2.isSuccess,
        delegate.initsSeen.get() == 2
      )
    },
    test("a shutdown() inside resettingRegistration neither reaches the provider nor counts as a shutdown") {
      val delegate = new Delegate
      val wrapper  = ManagedProvider(delegate)
      for {
        _ <- initOn(wrapper, None).flatMap(_.join)
        seen = wrapper.shutdownsReceived
        _ <- ZIO.attemptBlocking(wrapper.resettingRegistration(wrapper.shutdown()))
        quiet = (delegate.shutdowns.get(), wrapper.shutdownsReceived - seen, wrapper.shutDownInCycle)
        _ <- ZIO.attemptBlocking(wrapper.shutdown())
      } yield assertTrue(quiet == ((0, 0L, false)), delegate.shutdowns.get() == 1)
    },
    test("a shutdown the wrapper absorbs still fences a retry decided before it") {
      val delegate = new Delegate
      val wrapper  = ManagedProvider(delegate)
      for {
        _ <- initOn(wrapper, None).flatMap(_.join)
        _ <- ZIO.attemptBlocking(wrapper.shutdown())
        seen = wrapper.shutdownsReceived
        _      <- ZIO.attemptBlocking(wrapper.shutdown())
        fenced <- ZIO.attemptBlocking(wrapper.unlessShutDownSince(seen)(wrapper.initialize(ctx))).either
      } yield assertTrue(
        delegate.shutdowns.get() == 1,
        fenced.left.exists(_.isInstanceOf[ManagedProvider.ShutDownBeforeInitialize]),
        delegate.initsSeen.get() == 1
      )
    },
    test("a library shutdown fences a retry decided before it") {
      val delegate = new Delegate
      val wrapper  = ManagedProvider(delegate)
      for {
        _ <- initOn(wrapper, None).flatMap(_.join)
        seen = wrapper.shutdownsReceived
        _      <- ZIO.attemptBlocking(wrapper.shutDownByLibrary())
        fenced <- ZIO.attemptBlocking(wrapper.unlessShutDownSince(seen)(wrapper.initialize(ctx))).either
      } yield assertTrue(
        delegate.shutdowns.get() == 1,
        fenced.left.exists(_.isInstanceOf[ManagedProvider.ShutDownBeforeInitialize]),
        delegate.initsSeen.get() == 1
      )
    },
    test("a retry decided after the last shutdown initializes the provider afresh") {
      val delegate = new Delegate
      val wrapper  = ManagedProvider(delegate)
      for {
        _ <- initOn(wrapper, None).flatMap(_.join)
        _ <- ZIO.attemptBlocking(wrapper.shutdown())
        seen = wrapper.shutdownsReceived
        retried <- ZIO.attemptBlocking(wrapper.unlessShutDownSince(seen)(wrapper.initialize(ctx))).either
        fresh = wrapper.shutDownInCycle
        _ <- ZIO.attemptBlocking(wrapper.shutdown())
      } yield assertTrue(
        retried == Right(()),
        delegate.initsSeen.get() == 2,
        !fresh,
        delegate.shutdowns.get() == 2
      )
    }
  ) @@ TestAspect.sequential @@ TestAspect.timeout(2.minutes)
}
