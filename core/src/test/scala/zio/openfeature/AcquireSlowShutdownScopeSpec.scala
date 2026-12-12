package zio.openfeature

import java.util.concurrent.{ConcurrentLinkedQueue, CountDownLatch, TimeUnit}
import java.util.concurrent.atomic.AtomicBoolean

import zio._
import zio.test._
import zio.openfeature.internal.ProviderEvaluations
import dev.openfeature.sdk.{EvaluationContext => OFEvaluationContext, EventProvider, FeatureProvider, Metadata, Value}

import scala.jdk.CollectionConverters._

// On an instance that owns its API, `acquire`'s scope closes after the serving provider's `shutdown()` returns, also
// when that `shutdown()` runs longer than the OpenFeature SDK's own wait for it but within the library's bound.
object AcquireSlowShutdownScopeSpec extends ZIOSpecDefault {

  private type Trail = ConcurrentLinkedQueue[String]

  /** The provider's client: the resource `acquire` registers in its scope. A request on a closed client fails. */
  private class Client(trail: Trail) {
    private val closed = new AtomicBoolean(false)
    def close(): Unit  = { closed.set(true); trail.add("resource.closed") }
    def post(): Unit   = if (closed.get()) throw new IllegalStateException("client is closed")
  }

  /** `shutdown()` waits `drain` for an in-flight batch, through any interrupt, then posts its last batch on `client`.
    */
  private class Flushing(client: Client, trail: Trail, shutdownReturned: CountDownLatch, drain: Duration = drain)
      extends EventProvider {
    @scala.annotation.nowarn("msg=deprecated")
    override def getMetadata: Metadata                      = new Metadata { def getName: String = "real" }
    override def initialize(ctx: OFEvaluationContext): Unit = ()
    override def shutdown(): Unit                           = {
      val deadline    = java.lang.System.nanoTime() + drain.toNanos
      var interrupted = false
      while (java.lang.System.nanoTime() < deadline)
        try Thread.sleep(math.max(1L, (deadline - java.lang.System.nanoTime()) / 1000000L))
        catch { case _: InterruptedException => interrupted = true }
      try { client.post(); trail.add("real.flushed") }
      catch { case e: IllegalStateException => trail.add(s"real.flush failed: ${e.getMessage}") }
      shutdownReturned.countDown()
      if (interrupted) Thread.currentThread().interrupt()
      super.shutdown()
    }
    override def getBooleanEvaluation(k: String, d: java.lang.Boolean, c: OFEvaluationContext) =
      ProviderEvaluations.of(d, "DEFAULT")
    override def getStringEvaluation(k: String, d: String, c: OFEvaluationContext) =
      ProviderEvaluations.of("real", "STATIC")
    override def getIntegerEvaluation(k: String, d: java.lang.Integer, c: OFEvaluationContext) =
      ProviderEvaluations.of(d, "DEFAULT")
    override def getDoubleEvaluation(k: String, d: java.lang.Double, c: OFEvaluationContext) =
      ProviderEvaluations.of(d, "DEFAULT")
    override def getObjectEvaluation(k: String, d: Value, c: OFEvaluationContext) =
      ProviderEvaluations.of(d, "DEFAULT")
  }

  private class Named(name: String) extends EventProvider {
    @scala.annotation.nowarn("msg=deprecated")
    override def getMetadata: Metadata                      = new Metadata { def getName: String = name }
    override def initialize(ctx: OFEvaluationContext): Unit = ()
    override def getBooleanEvaluation(k: String, d: java.lang.Boolean, c: OFEvaluationContext) =
      ProviderEvaluations.of(d, "DEFAULT")
    override def getStringEvaluation(k: String, d: String, c: OFEvaluationContext) =
      ProviderEvaluations.of(name, "STATIC")
    override def getIntegerEvaluation(k: String, d: java.lang.Integer, c: OFEvaluationContext) =
      ProviderEvaluations.of(d, "DEFAULT")
    override def getDoubleEvaluation(k: String, d: java.lang.Double, c: OFEvaluationContext) =
      ProviderEvaluations.of(d, "DEFAULT")
    override def getObjectEvaluation(k: String, d: Value, c: OFEvaluationContext) =
      ProviderEvaluations.of(d, "DEFAULT")
  }

  // Longer than the SDK's 3 s wait in `api.shutdown()`, well within the library's 15 s provider shutdown bound.
  private val drain = 5.seconds
  private val bound = 20.seconds

  private val isolated = FeatureFlagsConfig.default.withIsolatedApi

  private type Env = ZEnvironment[FeatureFlags with FeatureFlagsAdmin with AcquireStatus]

  private def awaitOutcome(env: Env): Task[AcquireState] =
    env
      .get[AcquireStatus]
      .changes
      .filter(_ != AcquireState.Constructing)
      .runHead
      .someOrFail(new RuntimeException("acquire state stream ended"))
      .timeoutFail(new RuntimeException("no acquire outcome"))(bound)

  /** Builds an owning layer, waits for `Live`, runs `beforeRelease`, releases the layer, then waits for the provider's
    * `shutdown()` to return and reads the trail.
    */
  private def releaseLive(beforeRelease: Env => Task[Unit]): Task[Released] = {
    val trail                                = new Trail
    val returned                             = new CountDownLatch(1)
    val acquire: RIO[Scope, FeatureProvider] =
      ZIO
        .acquireRelease(ZIO.succeed(new Client(trail)))(c => ZIO.succeed(c.close()))
        .map(new Flushing(_, trail, returned))
    for {
      scope  <- Scope.make
      env    <- scope.extend[Any](FeatureFlags.fromAcquireAsync(acquire, ZIO.succeed(new Named("fb")), isolated).build)
      state  <- awaitOutcome(env)
      served <- env.get[FeatureFlags].string("any-flag", "default")
      _      <- beforeRelease(env)
      _      <- scope.close(Exit.unit)
      _      <- ZIO.attemptBlocking(returned.await(bound.toMillis, TimeUnit.MILLISECONDS))
      events <- ZIO.succeed(trail.asScala.toList)
    } yield Released(state, served, events)
  }

  final private case class Released(state: AcquireState, served: String, events: List[String])

  /** A client in the `Scope` `make` is given, and the `Flushing` provider on it. */
  private def flushing(trail: Trail, returned: CountDownLatch, drain: Duration): RIO[Scope, FeatureProvider] =
    ZIO
      .acquireRelease(ZIO.succeed(new Client(trail)))(c => ZIO.succeed(c.close()))
      .map(new Flushing(_, trail, returned, drain))

  /** Builds `layer`, runs `ready`, releases it, and returns how long the release took and the trail at that point. */
  private def timedRelease(trail: Trail)(layer: ULayer[FeatureFlags with FeatureFlagsAdmin with AcquireStatus])(
    ready: Env => Task[Unit]
  ): Task[(Duration, List[String])] =
    for {
      scope <- Scope.make
      env   <- scope.extend[Any](layer.build)
      _     <- ready(env)
      start <- Clock.nanoTime
      _     <- scope.close(Exit.unit)
      end   <- Clock.nanoTime
    } yield (Duration.fromNanos(end - start), trail.asScala.toList)

  private val inOrder = List("real.flushed", "resource.closed")

  def spec = suite("AcquireSlowShutdownScopeSpec")(
    test("a layer release closes acquire's scope after a provider shutdown longer than the SDK's wait") {
      releaseLive(_ => ZIO.unit).map(r =>
        assertTrue(r.state == AcquireState.Live, r.served == "real", r.events == inOrder)
      )
    },
    test("FeatureFlagsAdmin.shutdown, then the release, closes acquire's scope after a slow provider shutdown") {
      releaseLive(_.get[FeatureFlagsAdmin].shutdown).map(r =>
        assertTrue(r.state == AcquireState.Live, r.events == inOrder)
      )
    },
    test("a user setProvider, then the release, closes acquire's scope after the replaced provider's slow shutdown") {
      releaseLive(_.get[FeatureFlagsAdmin].setProvider(new Named("user")).orDie)
        .map(r => assertTrue(r.state == AcquireState.Live, r.events == inOrder))
    },
    test("a release before the switch closes the first fallback's scope after its slow shutdown") {
      val trail    = new Trail
      val returned = new CountDownLatch(1)
      val layer    = FeatureFlags.fromAcquireAsync(ZIO.never, flushing(trail, returned, drain).orDie, isolated)
      timedRelease(trail)(layer)(_ => ZIO.unit).map { case (_, events) => assertTrue(events == inOrder) }
    },
    test("a shutdown within the SDK's wait adds no wait of its own") {
      val trail    = new Trail
      val returned = new CountDownLatch(1)
      val layer    =
        FeatureFlags.fromAcquireAsync(flushing(trail, returned, 1.second), ZIO.succeed(new Named("fb")), isolated)
      timedRelease(trail)(layer)(env => awaitOutcome(env).unit).map { case (took, events) =>
        assertTrue(events == inOrder, took < 4.seconds)
      }
    },
    test("an instance that does not own its API releases without waiting on the provider it leaves bound") {
      val trail    = new Trail
      val returned = new CountDownLatch(1)
      val shared   = FeatureFlagsConfig.default.withDomain(s"slow-shutdown-${java.util.UUID.randomUUID()}")
      val layer = FeatureFlags.fromAcquireAsync(flushing(trail, returned, drain), ZIO.succeed(new Named("fb")), shared)
      timedRelease(trail)(layer)(env => awaitOutcome(env).unit).map { case (took, events) =>
        assertTrue(events == List("resource.closed"), took < 2.seconds)
      }
    },
    test("a shutdown that never returns holds the release no longer than the library's bound") {
      val trail    = new Trail
      val returned = new CountDownLatch(1)
      val layer    =
        FeatureFlags.fromAcquireAsync(flushing(trail, returned, 60.seconds), ZIO.succeed(new Named("fb")), isolated)
      timedRelease(trail)(layer)(env => awaitOutcome(env).unit).map { case (took, events) =>
        assertTrue(events == List("resource.closed"), took < 25.seconds, took > 10.seconds)
      }
    }
  ) @@ TestAspect.sequential @@ TestAspect.withLiveClock @@ TestAspect.timeout(240.seconds)
}
