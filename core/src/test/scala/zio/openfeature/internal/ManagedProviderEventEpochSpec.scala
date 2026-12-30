package zio.openfeature.internal

import java.util.concurrent.{CopyOnWriteArrayList, CountDownLatch, TimeUnit}
import java.util.concurrent.atomic.AtomicInteger

import scala.jdk.CollectionConverters._

import dev.openfeature.sdk.{
  EventProviderAccess,
  ImmutableContext,
  OpenFeatureAPI,
  ProviderEvent,
  ProviderEventDetails,
  ProviderState,
  ProviderStateAccess,
  RecordingChild,
  SdkPackageChild
}
import zio._
import zio.openfeature.RollbackOldEventSpec.HeldMessage
import zio.test._

// A status belongs to the last initialize() that entered the wrapper before the provider reported it: a later one
// supersedes it, however late the provider's emitter delivers it. A configuration change is delivered regardless.
object ManagedProviderEventEpochSpec extends ZIOSpecDefault {

  /** A wrapper with what reaches its slot, as the SDK's state manager would see it. */
  private def wrapped(delegate: SdkPackageChild): (ManagedProvider, CopyOnWriteArrayList[ProviderEvent]) = {
    val wrapper = ManagedProvider(delegate)
    val seen    = new CopyOnWriteArrayList[ProviderEvent]()
    EventProviderAccess.attach(wrapper, (e, _) => { seen.add(e); () })
    (wrapper, seen)
  }

  private def initialize(wrapper: ManagedProvider): Task[Unit] =
    ZIO.attemptBlocking(wrapper.initialize(new ImmutableContext()))

  private def report(delegate: SdkPackageChild, event: ProviderEvent): Task[Unit] =
    ZIO.attemptBlocking(delegate.emit(event, ProviderEventDetails.builder().build()).await()).unit

  private def await(latch: CountDownLatch): Task[Boolean] = ZIO.attemptBlocking(latch.await(10, TimeUnit.SECONDS))

  private def eventually(cond: => Boolean): UIO[Boolean] =
    ZIO.succeed(cond).repeatUntil(identity).timeout(5.seconds).map(_.contains(true))

  // A configuration change follows what is on the lane already: once it is seen, that has been emitted or dropped.
  private def marker(delegate: SdkPackageChild, seen: CopyOnWriteArrayList[ProviderEvent]): Task[Boolean] =
    report(delegate, ProviderEvent.PROVIDER_CONFIGURATION_CHANGED) *>
      eventually(seen.contains(ProviderEvent.PROVIDER_CONFIGURATION_CHANGED))

  private def seenNow(seen: CopyOnWriteArrayList[ProviderEvent]): List[ProviderEvent] = seen.asScala.toList

  def spec = suite("ManagedProviderEventEpochSpec")(
    test("a status delivered after a second initialize() is dropped and leaves no error message") {
      val delegate        = new SdkPackageChild("late")
      val (wrapper, seen) = wrapped(delegate)
      val error           = new HeldMessage
      for {
        _         <- initialize(wrapper)
        sent      <- ZIO.attemptBlocking(delegate.emit(ProviderEvent.PROVIDER_ERROR, error).await()).fork
        reached   <- await(error.reached)
        _         <- initialize(wrapper)
        _         <- ZIO.succeed(error.release.countDown())
        _         <- sent.join
        processed <- marker(delegate, seen)
        _         <- ZIO.attemptBlocking(wrapper.shutdown())
      } yield assertTrue(
        reached,
        processed,
        seenNow(seen) == List(ProviderEvent.PROVIDER_CONFIGURATION_CHANGED),
        wrapper.lastErrorMessage == None
      )
    },
    test("a status reported during initialize(), before the binding has recorded its call, is delivered") {
      val inits                  = new AtomicInteger(0)
      var child: SdkPackageChild = null
      child = new SdkPackageChild(
        "early",
        onInitialize = () =>
          if (inits.incrementAndGet() == 1)
            child.emit(ProviderEvent.PROVIDER_ERROR, ProviderEventDetails.builder().build()).await()
      )
      val (wrapper, seen)  = wrapped(child)
      val (previous, next) = (new AnyRef, new AnyRef)
      for {
        attempt <- ZIO.succeed {
          wrapper.registered(previous)
          val armed = wrapper.arm().attempt
          wrapper.holdEventsForBind()
          armed
        }
        _ <- initialize(wrapper)
        _ <- ZIO.succeed {
          wrapper.registered(next, attempt)
          wrapper.submitted(attempt, replacing = false, next)
          wrapper.releaseEvents()
        }
        arrived <- eventually(seen.contains(ProviderEvent.PROVIDER_ERROR))
        _       <- ZIO.attemptBlocking(wrapper.shutdown())
      } yield assertTrue(arrived)
    },
    test("an ERROR reported while the initialize() is queued is dropped; a configuration change is delivered") {
      val delegate        = new SdkPackageChild("queued")
      val (wrapper, seen) = wrapped(delegate)
      val manager         = new AnyRef
      for {
        _ <- ZIO.succeed {
          val attempt = wrapper.arm().attempt
          wrapper.holdEventsForBind()
          wrapper.registered(manager, attempt)
          wrapper.submitted(attempt, replacing = false, manager)
          wrapper.releaseEvents()
        }
        _       <- report(delegate, ProviderEvent.PROVIDER_ERROR)
        _       <- report(delegate, ProviderEvent.PROVIDER_CONFIGURATION_CHANGED)
        _       <- initialize(wrapper)
        arrived <- eventually(seen.contains(ProviderEvent.PROVIDER_CONFIGURATION_CHANGED))
        _       <- ZIO.attemptBlocking(wrapper.shutdown())
      } yield assertTrue(arrived, seenNow(seen) == List(ProviderEvent.PROVIDER_CONFIGURATION_CHANGED))
    },
    test("an ERROR held across a retry of a failed initialize() leaves the slot READY") {
      val inits    = new AtomicInteger(0)
      val delegate = new SdkPackageChild(
        "retried",
        onInitialize = () => if (inits.incrementAndGet() == 1) throw new RuntimeException("cannot start")
      )
      val wrapper = ManagedProvider(delegate)
      val api     = OpenFeatureAPI.createIsolated()
      val domain  = "retried"
      val error   = new HeldMessage
      val changed = new CountDownLatch(1)
      (for {
        first   <- ZIO.attemptBlocking(api.setProviderAndWait(domain, wrapper)).either
        client  <- ZIO.succeed(api.getClient(domain))
        _       <- ZIO.succeed(client.onProviderConfigurationChanged(_ => changed.countDown()))
        sent    <- ZIO.attemptBlocking(delegate.emit(ProviderEvent.PROVIDER_ERROR, error).await()).fork
        reached <- await(error.reached)
        _       <- ZIO.attemptBlocking(ProviderStateAccess.retryFailedInit(api, domain, wrapper))
        retried <- ZIO.succeed(client.getProviderState)
        _       <- ZIO.succeed(error.release.countDown())
        _       <- sent.join
        _       <- report(delegate, ProviderEvent.PROVIDER_CONFIGURATION_CHANGED)
        handled <- await(changed)
        state   <- ZIO.succeed(client.getProviderState)
      } yield assertTrue(
        first.isLeft,
        reached,
        retried == ProviderState.READY,
        handled,
        state == ProviderState.READY
      )).ensuring(ZIO.succeed(error.release.countDown()) *> ZIO.attemptBlocking(api.shutdown()).ignore)
    },
    test("a late STALE does not complete the running initialize()'s stale") {
      val entered  = new CountDownLatch(1)
      val release  = new CountDownLatch(1)
      val delegate = new RecordingChild(
        "stale",
        onInitialize = () => { entered.countDown(); release.await(10, TimeUnit.SECONDS); () }
      )
      val (wrapper, seen) = wrapped(delegate)
      (for {
        attempt <- ZIO.succeed(wrapper.arm().attempt)
        running <- initialize(wrapper).fork
        inside  <- await(entered)
        // Through the callback attached before this initialize() entered.
        _         <- ZIO.attemptBlocking(delegate.deliver(1, ProviderEvent.PROVIDER_STALE, "late"))
        processed <- marker(delegate, seen)
        stale     <- ZIO.succeed(attempt.stale.isDone)
        _         <- ZIO.succeed(release.countDown())
        _         <- running.join
        _         <- ZIO.attemptBlocking(wrapper.shutdown())
      } yield assertTrue(
        inside,
        processed,
        !stale,
        seenNow(seen) == List(ProviderEvent.PROVIDER_CONFIGURATION_CHANGED)
      )).ensuring(ZIO.succeed(release.countDown()))
    },
    test("an initialize() that finds the event channel taken fails and ends its attempt") {
      val delegate = new SdkPackageChild("taken")
      val wrapper  = ManagedProvider(delegate)
      for {
        _       <- initialize(wrapper)
        _       <- ZIO.attemptBlocking(wrapper.shutdown())
        _       <- ZIO.succeed(EventProviderAccess.attach(delegate, (_, _) => ()))
        attempt <- ZIO.succeed(wrapper.arm().attempt)
        result  <- initialize(wrapper).either
        running <- ZIO.succeed(wrapper.initsInFlightAnywhere)
        _       <- ZIO.attemptBlocking(wrapper.shutdown())
      } yield assertTrue(
        result.left.exists(_.isInstanceOf[IllegalStateException]),
        attempt.outcome.isCompletedExceptionally,
        running == 0
      )
    }
  ) @@ TestAspect.withLiveClock @@ TestAspect.sequential @@ TestAspect.timeout(60.seconds)
}
