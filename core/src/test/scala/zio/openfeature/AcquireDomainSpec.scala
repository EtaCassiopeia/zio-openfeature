package zio.openfeature

import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicReference

import zio._
import zio.test._
import zio.openfeature.SharedApiFixtures._
import zio.openfeature.internal.ProviderEvaluations
import dev.openfeature.sdk.{EvaluationContext => OFEvaluationContext, FeatureProvider, Metadata, Value}

import scala.jdk.CollectionConverters._

/** The providers `fromAcquireAsync` initializes itself get the layer's domain, as the first fallback and any other
  * provider do.
  *
  * Shared (cross-compiled) test source dir: braces only.
  */
object AcquireDomainSpec extends ZIOSpecDefault {

  /** Records the `initialize` calls it receives. Answers every string flag with its own name. */
  abstract private class Recording(name: String) extends FeatureProvider {
    private val received = new AtomicReference(List.empty[String])

    def calls: List[String] = received.get()

    protected def record(call: String): Unit = {
      received.updateAndGet(_ :+ call)
      ()
    }

    override def getMetadata: Metadata = new Metadata { override def getName: String = name }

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

  private class BothOverloads(name: String, domainScoped: Boolean = false) extends Recording(name) {
    override def isDomainScoped(): Boolean                                  = domainScoped
    override def initialize(ctx: OFEvaluationContext): Unit                 = record("initialize(ctx)")
    override def initialize(ctx: OFEvaluationContext, domain: String): Unit = record(s"initialize(ctx, $domain)")
  }

  private class TwoArgumentOnly(failure: Option[Throwable] = None) extends Recording("real") {
    override def initialize(ctx: OFEvaluationContext, domain: String): Unit = {
      record(s"initialize(ctx, $domain)")
      failure.foreach(e => throw e)
    }
  }

  private class OneArgumentOnly extends Recording("real") {
    override def initialize(ctx: OFEvaluationContext): Unit = record("initialize(ctx)")
  }

  private val checkout = FeatureFlagsConfig.default.withIsolatedApi.withDomain("checkout")
  private val noDomain = FeatureFlagsConfig.default.withIsolatedApi

  private val chain = AcquireConfig.default
  private val bare  = AcquireConfig.default.withCompose((real, _) => real)

  private val bound = 10.seconds

  /** A built layer, once its construction has ended, with the fallbacks it made, oldest first. */
  private def settled(
    acquired: FeatureProvider,
    config: FeatureFlagsConfig,
    acquireConfig: AcquireConfig
  ) = {
    val fallbacks = new ConcurrentLinkedQueue[BothOverloads]()
    val fallback  = ZIO.succeed {
      val made = new BothOverloads("fallback")
      fallbacks.add(made)
      made: FeatureProvider
    }
    for {
      env   <- FeatureFlags.fromAcquireAsync(ZIO.succeed(acquired), fallback, config, acquireConfig).build
      state <- env
        .get[AcquireStatus]
        .changes
        .filter(_ != AcquireState.Constructing)
        .runHead
        .timeout(bound)
        .map(_.flatten)
        .someOrFail(new RuntimeException("no acquire outcome"))
    } yield (env, state, fallbacks.asScala.toList)
  }

  private def callsAndState(acquired: Recording, config: FeatureFlagsConfig, acquireConfig: AcquireConfig) =
    ZIO.scoped(settled(acquired, config, acquireConfig).map { case (_, state, _) => (acquired.calls, state) })

  private val liveForCheckout = (List("initialize(ctx, checkout)"), AcquireState.Live: AcquireState)

  def spec = suite("AcquireDomainSpec")(
    test("a provider that overrides only the two-argument initialize gets the domain from the default compose") {
      callsAndState(new TwoArgumentOnly, checkout, chain).map(seen => assertTrue(seen == liveForCheckout))
    },
    test("a provider that overrides only the two-argument initialize gets the domain when composed bare") {
      callsAndState(new TwoArgumentOnly, checkout, bare).map(seen => assertTrue(seen == liveForCheckout))
    },
    test("without a domain a bare provider gets only the two-argument call, with null") {
      callsAndState(new BothOverloads("real"), noDomain, bare).map { seen =>
        assertTrue(seen == ((List("initialize(ctx, null)"), AcquireState.Live)))
      }
    },
    test("without a domain the default compose gives only the two-argument call, with null") {
      callsAndState(new BothOverloads("real"), noDomain, chain).map { seen =>
        assertTrue(seen == ((List("initialize(ctx, null)"), AcquireState.Live)))
      }
    },
    test("the first and the fresh fallback are both initialized for the domain") {
      ZIO.scoped(settled(new BothOverloads("real"), checkout, chain).map { case (_, state, fallbacks) =>
        assertTrue(
          state == AcquireState.Live,
          fallbacks.map(_.calls) == List(List("initialize(ctx, checkout)"), List("initialize(ctx, checkout)"))
        )
      })
    },
    test("a two-argument initialize that throws fails the switch, and the fallback keeps answering") {
      val acquired = new TwoArgumentOnly(Some(new RuntimeException("init boom")))
      ZIO.scoped(settled(acquired, checkout, bare).flatMap { case (env, state, _) =>
        env.get[FeatureFlags].string("who", "default").either.map { answer =>
          val swapFailed = state match {
            case AcquireState.Failed(ProviderSwapFailed(_: FeatureFlagError.ProviderInitializationFailed)) => true
            case _                                                                                         => false
          }
          assertTrue(swapFailed, answer == Right("fallback"), acquired.calls == List("initialize(ctx, checkout)"))
        }
      })
    },
    test("a provider that overrides only the one-argument initialize is initialized once by the default compose") {
      callsAndState(new OneArgumentOnly, checkout, chain).map { seen =>
        assertTrue(seen == ((List("initialize(ctx)"), AcquireState.Live)))
      }
    },
    test("a provider that overrides only the one-argument initialize is initialized once when composed bare") {
      callsAndState(new OneArgumentOnly, checkout, bare).map { seen =>
        assertTrue(seen == ((List("initialize(ctx)"), AcquireState.Live)))
      }
    },
    test("a failed setProvider rolls back to the acquired provider, initialized for the domain again") {
      val acquired = new BothOverloads("real", domainScoped = true)
      ZIO.scoped(settled(acquired, checkout, bare).flatMap { case (env, _, _) =>
        for {
          swap   <- env.get[FeatureFlagsAdmin].setProvider(new Gated(Some("swap boom"), open = true)).either
          answer <- env.get[FeatureFlags].string("who", "default").either
          status <- env.get[FeatureFlags].providerStatus
        } yield assertTrue(
          swap.isLeft,
          answer == Right("real"),
          status == ProviderStatus.Ready,
          acquired.calls == List("initialize(ctx, checkout)", "initialize(ctx, checkout)")
        )
      })
    }
  ) @@ TestAspect.withLiveClock @@ TestAspect.timeout(60.seconds)
}
