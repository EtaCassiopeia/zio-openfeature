package zio.openfeature.internal

import java.util.concurrent.CopyOnWriteArrayList

import scala.jdk.CollectionConverters._

import dev.openfeature.sdk.{
  EvaluationContext => OFEvaluationContext,
  EventProvider,
  EventProviderAccess,
  ImmutableContext,
  Metadata,
  ProviderEvent,
  ProviderEventDetails,
  Value
}
import zio._
import zio.test._

// The wrapper holds its provider's events from a binding's start until the initialize() that binding handed the SDK
// has entered, or until the binding ends without handing it one; a held event is then released, in order. Events held
// for a call a shutdown cancelled are dropped: that registration never serves.
object EventHoldSpec extends ZIOSpecDefault {

  private class Delegate extends EventProvider {
    @scala.annotation.nowarn("msg=deprecated")
    override def getMetadata: Metadata                    = new Metadata { override def getName: String = "held" }
    override def initialize(c: OFEvaluationContext): Unit = ()
    override def shutdown(): Unit                         = ()
    override def getBooleanEvaluation(k: String, d: java.lang.Boolean, c: OFEvaluationContext) =
      ProviderEvaluations.of[java.lang.Boolean](d, "STATIC")
    override def getStringEvaluation(k: String, d: String, c: OFEvaluationContext) = ProviderEvaluations.of(d, "STATIC")
    override def getIntegerEvaluation(k: String, d: java.lang.Integer, c: OFEvaluationContext) =
      ProviderEvaluations.of(d, "STATIC")
    override def getDoubleEvaluation(k: String, d: java.lang.Double, c: OFEvaluationContext) =
      ProviderEvaluations.of(d, "STATIC")
    override def getObjectEvaluation(k: String, d: Value, c: OFEvaluationContext) = ProviderEvaluations.of(d, "STATIC")

    /** Emits a configuration change naming `flag`, and waits as [[report]] does. */
    def reportChange(flag: String): Task[Unit] =
      ZIO.attemptBlocking {
        val details = ProviderEventDetails.builder().flagsChanged(java.util.List.of(flag)).build()
        emit(ProviderEvent.PROVIDER_CONFIGURATION_CHANGED, details).await()
      }.unit

    /** Emits `event` and waits until the wrapper has received it: it is on the wrapper's lane then. */
    def report(event: ProviderEvent): Task[Unit] =
      ZIO.attemptBlocking(emit(event, ProviderEventDetails.builder().build()).await()).unit
  }

  /** A wrapper with what reaches its slot, as the SDK's state manager would see it. */
  private def wrapped(): (Delegate, ManagedProvider, CopyOnWriteArrayList[ProviderEvent]) = {
    val delegate = new Delegate
    val wrapper  = ManagedProvider(delegate)
    val seen     = new CopyOnWriteArrayList[ProviderEvent]()
    EventProviderAccess.attach(wrapper, (e, _) => { seen.add(e); () })
    (delegate, wrapper, seen)
  }

  /** What a binding that hands the SDK an `initialize()` does, under the API's lock: hold, record the call, end. */
  private def bindHandingOver(wrapper: ManagedProvider): ManagedProvider.Attempt = {
    val attempt = wrapper.arm().attempt
    wrapper.holdEventsForBind()
    wrapper.submitted(attempt, replacing = false)
    wrapper.releaseEvents()
    attempt
  }

  private def seenNow(seen: CopyOnWriteArrayList[ProviderEvent]): List[ProviderEvent] = seen.asScala.toList

  private def eventually(cond: => Boolean): UIO[Boolean] =
    Live.live(ZIO.succeed(cond).repeatUntil(identity).timeout(5.seconds)).map(_.contains(true))

  // Long enough for the lane to have delivered an event it was not holding.
  private val settle = Live.live(ZIO.sleep(300.millis))

  def spec = suite("EventHoldSpec")(
    test("events reported while a binding's initialize() is queued reach the slot, in order, once it enters") {
      val delegate = new Delegate
      val wrapper  = ManagedProvider(delegate)
      val flags    = new CopyOnWriteArrayList[String]()
      EventProviderAccess.attach(wrapper, (_, d) => { flags.addAll(d.getFlagsChanged); () })
      val _ = bindHandingOver(wrapper)
      for {
        _      <- delegate.reportChange("first")
        _      <- delegate.reportChange("second")
        _      <- settle
        before <- ZIO.succeed(flags.asScala.toList)
        _      <- ZIO.attemptBlocking(wrapper.initialize(new ImmutableContext()))
        both   <- eventually(flags.size == 2)
        _      <- ZIO.attemptBlocking(wrapper.shutdown())
      } yield assertTrue(before.isEmpty, both, flags.asScala.toList == List("first", "second"))
    },
    test("a shutdown that cancels the queued initialize() drops the held events and stops the lane at once") {
      val (delegate, wrapper, seen) = wrapped()
      val attempt                   = bindHandingOver(wrapper)
      for {
        _       <- delegate.report(ProviderEvent.PROVIDER_READY)
        _       <- settle
        before  <- ZIO.succeed(seenNow(seen))
        took    <- Live.live(ZIO.attemptBlocking(wrapper.shutdown()).timed.map(_._1))
        stopped <- eventually(!wrapper.laneRunning)
        queued  <- ZIO.succeed(wrapper.initQueued)
        // The SDK's init task runs the cancelled call, which fails without reaching the provider.
        call  <- ZIO.attemptBlocking(wrapper.initialize(new ImmutableContext())).exit
        after <- ZIO.succeed(wrapper.initQueued)
      } yield assertTrue(
        before.isEmpty,
        attempt.cancelled,
        // The lane's close gives up after three seconds on an emission it cannot run.
        took < 2.seconds,
        stopped,
        seenNow(seen).isEmpty,
        queued,
        call.isFailure,
        !after
      )
    },
    test("a binding that hands the SDK no initialize() holds nothing once it ends") {
      val (delegate, wrapper, seen) = wrapped()
      for {
        _       <- ZIO.succeed(wrapper.holdEventsForBind())
        _       <- delegate.report(ProviderEvent.PROVIDER_STALE)
        _       <- settle
        during  <- ZIO.succeed(seenNow(seen))
        _       <- ZIO.succeed(wrapper.releaseEvents())
        arrived <- eventually(seen.size == 1)
        _       <- ZIO.attemptBlocking(wrapper.shutdown())
      } yield assertTrue(during.isEmpty, arrived, seenNow(seen) == List(ProviderEvent.PROVIDER_STALE))
    },
    test("events stay held until every binding under way has ended") {
      val (delegate, wrapper, seen) = wrapped()
      for {
        _         <- ZIO.succeed { wrapper.holdEventsForBind(); wrapper.holdEventsForBind() }
        _         <- delegate.report(ProviderEvent.PROVIDER_READY)
        _         <- ZIO.succeed(wrapper.releaseEvents())
        _         <- settle
        afterOne  <- ZIO.succeed(seenNow(seen))
        _         <- ZIO.succeed(wrapper.releaseEvents())
        afterBoth <- eventually(seen.size == 1)
        _         <- ZIO.attemptBlocking(wrapper.shutdown())
      } yield assertTrue(afterOne.isEmpty, afterBoth)
    },
    test("a binding that reuses a state manager an earlier binding was handed holds nothing once it ends") {
      val (delegate, wrapper, seen) = wrapped()
      // The SDK's manager of a slot that holds the wrapper: its initialize() has run, so it runs none for a later slot.
      val manager = new AnyRef
      val first   = wrapper.arm().attempt
      for {
        _ <- ZIO.succeed {
          wrapper.holdEventsForBind(); wrapper.submitted(first, false, manager); wrapper.releaseEvents()
        }
        _      <- ZIO.attemptBlocking(wrapper.initialize(new ImmutableContext()))
        second <- ZIO.succeed(wrapper.arm().attempt)
        _      <- ZIO.succeed {
          wrapper.holdEventsForBind(); wrapper.submitted(second, false, manager); wrapper.releaseEvents()
        }
        _       <- delegate.report(ProviderEvent.PROVIDER_CONFIGURATION_CHANGED)
        arrived <- eventually(seen.size == 1)
        _       <- ZIO.attemptBlocking(wrapper.shutdown())
      } yield assertTrue(first.holdsEvents, second ne first, !second.holdsEvents, arrived)
    },
    test("an event a shutting-down cycle emitted, still on its lane when the next initialize() enters, is dropped") {
      val shutdownEntered = new java.util.concurrent.CountDownLatch(1)
      val shutdownRelease = new java.util.concurrent.CountDownLatch(1)
      val delegate        = new Delegate {
        override def shutdown(): Unit = {
          shutdownEntered.countDown()
          val _ = shutdownRelease.await(10, java.util.concurrent.TimeUnit.SECONDS)
        }
      }
      val wrapper = ManagedProvider(delegate)
      val seen    = new CopyOnWriteArrayList[ProviderEvent]()
      EventProviderAccess.attach(wrapper, (e, _) => { seen.add(e); () })
      for {
        _        <- ZIO.attemptBlocking(wrapper.initialize(new ImmutableContext()))
        stopping <- ZIO.attemptBlocking(wrapper.shutdown()).fork
        _        <- ZIO.attemptBlocking(shutdownEntered.await(5, java.util.concurrent.TimeUnit.SECONDS))
        // A binding of the next registration starts; the provider reports an ERROR from its shutdown meanwhile.
        _ <- ZIO.succeed(wrapper.holdEventsForBind())
        _ <- delegate.report(ProviderEvent.PROVIDER_ERROR)
        _ <- ZIO.attemptBlocking(wrapper.initialize(new ImmutableContext()))
        // The binding ends once the next cycle has started: the old lane's held ERROR is released then.
        _ <- ZIO.succeed(wrapper.releaseEvents())
        // A marker through the new cycle's lane, then a settle for the old lane's thread.
        _      <- delegate.report(ProviderEvent.PROVIDER_CONFIGURATION_CHANGED)
        marker <- eventually(seen.contains(ProviderEvent.PROVIDER_CONFIGURATION_CHANGED))
        _      <- settle
        _      <- ZIO.succeed(shutdownRelease.countDown())
        _      <- stopping.join
        _      <- ZIO.attemptBlocking(wrapper.shutdown())
      } yield assertTrue(marker, !seen.contains(ProviderEvent.PROVIDER_ERROR))
    },
    test("a state event reported before a later initialize() entered is dropped; a configuration change is not") {
      val (delegate, wrapper, seen) = wrapped()
      val (first, second)           = (new AnyRef, new AnyRef)
      for {
        _       <- ZIO.succeed { wrapper.registered(first); wrapper.holdEventsForBind() }
        _       <- delegate.report(ProviderEvent.PROVIDER_ERROR)
        _       <- delegate.report(ProviderEvent.PROVIDER_CONFIGURATION_CHANGED)
        _       <- ZIO.attemptBlocking(wrapper.initialize(new ImmutableContext()))
        _       <- ZIO.succeed { wrapper.registered(second); wrapper.releaseEvents() }
        _       <- delegate.report(ProviderEvent.PROVIDER_STALE)
        arrived <- eventually(seen.contains(ProviderEvent.PROVIDER_STALE))
        _       <- ZIO.attemptBlocking(wrapper.shutdown())
      } yield assertTrue(
        arrived,
        seenNow(seen) == List(ProviderEvent.PROVIDER_CONFIGURATION_CHANGED, ProviderEvent.PROVIDER_STALE)
      )
    },
    test("a binding that reuses the registration's state manager drops nothing") {
      val (delegate, wrapper, seen) = wrapped()
      val manager                   = new AnyRef
      for {
        _       <- ZIO.succeed { wrapper.registered(manager); wrapper.holdEventsForBind() }
        _       <- delegate.report(ProviderEvent.PROVIDER_ERROR)
        _       <- ZIO.succeed { wrapper.registered(manager); wrapper.releaseEvents() }
        arrived <- eventually(seen.contains(ProviderEvent.PROVIDER_ERROR))
        _       <- ZIO.attemptBlocking(wrapper.shutdown())
      } yield assertTrue(arrived)
    },
    test("events are not held once the initialize() a binding handed over has entered before the binding ends") {
      val (delegate, wrapper, seen) = wrapped()
      val attempt                   = wrapper.arm().attempt
      for {
        _       <- ZIO.succeed(wrapper.holdEventsForBind())
        _       <- ZIO.attemptBlocking(wrapper.initialize(new ImmutableContext()))
        _       <- delegate.report(ProviderEvent.PROVIDER_READY)
        _       <- ZIO.succeed { wrapper.submitted(attempt, replacing = false); wrapper.releaseEvents() }
        arrived <- eventually(seen.size == 1)
        _       <- ZIO.attemptBlocking(wrapper.shutdown())
      } yield assertTrue(attempt.entered, arrived)
    }
  ) @@ TestAspect.withLiveClock @@ TestAspect.sequential @@ TestAspect.timeout(60.seconds)
}
