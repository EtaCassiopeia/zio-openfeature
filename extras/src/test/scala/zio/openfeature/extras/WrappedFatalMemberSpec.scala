package zio.openfeature.extras

import dev.openfeature.sdk.{EvaluationContext => OFEvaluationContext, FeatureProvider, Metadata, Value}
import dev.openfeature.sdk.exceptions.FatalError
import zio._
import zio.openfeature._
import zio.openfeature.internal.ProviderEvaluations
import zio.test._

import java.util.concurrent.atomic.AtomicInteger

/** A wrapper keeps a member's fatal failure as final as it is for the wrapped provider on its own, whether the wrapper
  * is a member of a chain or is around it.
  */
object WrappedFatalMemberSpec extends ZIOSpecDefault {

  /** Counts its `initialize()` calls; `onInit` is given the number of the call, from 1. */
  final private class Member(name: String, onInit: Int => Unit) extends FeatureProvider {
    val inits = new AtomicInteger(0)

    @scala.annotation.nowarn("msg=deprecated")
    override def getMetadata: Metadata                      = new Metadata { override def getName: String = name }
    override def initialize(ctx: OFEvaluationContext): Unit = onInit(inits.incrementAndGet())

    override def getBooleanEvaluation(k: String, d: java.lang.Boolean, c: OFEvaluationContext) =
      ProviderEvaluations.of(d, "STATIC")
    override def getStringEvaluation(k: String, d: String, c: OFEvaluationContext) = ProviderEvaluations.of(d, "STATIC")
    override def getIntegerEvaluation(k: String, d: java.lang.Integer, c: OFEvaluationContext) =
      ProviderEvaluations.of(d, "STATIC")
    override def getDoubleEvaluation(k: String, d: java.lang.Double, c: OFEvaluationContext) =
      ProviderEvaluations.of(d, "STATIC")
    override def getObjectEvaluation(k: String, d: Value, c: OFEvaluationContext) = ProviderEvaluations.of(d, "STATIC")
  }

  private val Refused = "java.lang.IllegalStateException: Provider entered an error state during initialization"
  private val Final   =
    "dev.openfeature.sdk.exceptions.FatalError: Provider is in a fatal state and is not initialized again"
  private val SingleUse =
    "dev.openfeature.sdk.exceptions.FatalError: CachingProvider was shut down; create a new instance"

  private def described(result: Either[FeatureFlagError, FeatureFlags]): String = result match {
    case Left(FeatureFlagError.ProviderInitializationFailed(cause)) => s"${cause.getClass.getName}: ${cause.getMessage}"
    case other                                                      => other.toString
  }

  private def gets(provider: FeatureProvider, count: Int): Task[List[String]] =
    ZIO.scoped {
      for {
        env <- FeatureFlagRegistry.fromProvider(provider).build
        registry = env.get[FeatureFlagRegistry]
        outcomes <- ZIO.foreach(List.range(0, count))(_ => registry.getClient("d").either)
      } yield outcomes.map(described)
    }

  private def chainOf(members: FeatureProvider*): FeatureProvider = FeatureFlags.multiProvider(members.toList)

  private def sameInEveryPlace(wrap: FeatureProvider => FeatureProvider): Task[TestResult] = {
    def run(arrange: Member => FeatureProvider): Task[(Int, List[String])] = {
      val member = new Member("member", _ => throw new FatalError("bad credentials"))
      gets(arrange(member), 3).map(outcomes => (member.inits.get(), outcomes))
    }
    val expected = (1, List(Refused, Final, Final))
    for {
      alone  <- run(m => wrap(m))
      member <- run(m => chainOf(wrap(m)))
      around <- run(m => wrap(chainOf(m)))
    } yield assertTrue(alone == expected, member == expected, around == expected)
  }

  def spec = suite("WrappedFatalMemberSpec")(
    test("CachingProvider: alone, as a member and around the chain") {
      sameInEveryPlace(p => CachingProvider(p))
    },
    test("CircuitBreakerProvider: alone, as a member and around the chain") {
      sameInEveryPlace(p => CircuitBreakerProvider(p))
    },
    test("DeferredProvider: alone, as a member and around the chain") {
      sameInEveryPlace(p => DeferredProvider("deferred")(() => p))
    },
    test("a CachingProvider beside a member that fails once makes the retried chain final") {
      val cached = new Member("cached", _ => ())
      val flaky  = new Member("flaky", n => if (n == 1) throw new RuntimeException("not yet"))
      gets(chainOf(CachingProvider(cached), flaky), 4).map { outcomes =>
        assertTrue(outcomes == List(Refused, SingleUse, Final, Final), flaky.inits.get() == 2, cached.inits.get() == 1)
      }
    }
  ) @@ TestAspect.withLiveClock @@ TestAspect.timeout(60.seconds)
}
