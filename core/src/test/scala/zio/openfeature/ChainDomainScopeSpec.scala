package zio.openfeature

import java.util.concurrent.atomic.{AtomicBoolean, AtomicInteger, AtomicReference}

import zio._
import zio.test._
import zio.openfeature.SharedApiFixtures._
import zio.openfeature.internal.ProviderEvaluations
import dev.openfeature.sdk.{EvaluationContext => OFEvaluationContext, FeatureProvider, OpenFeatureAPI}

/** A domain-scoped provider is refused in a second domain whether it is bound on its own or as a member of a chain.
  *
  * Shared (cross-compiled) test source dir: braces only.
  */
object ChainDomainScopeSpec extends ZIOSpecDefault {

  /** Answers every string flag with the domain it was initialized for. */
  final private class PerDomain extends Gated(open = true) {
    private val domain = new AtomicReference("none")
    val inits          = new AtomicInteger(0)

    override def isDomainScoped(): Boolean                             = true
    override def initialize(ctx: OFEvaluationContext, d: String): Unit = {
      inits.incrementAndGet()
      domain.set(d)
    }

    override def getStringEvaluation(k: String, d: String, c: OFEvaluationContext) =
      ProviderEvaluations.of(domain.get(), "STATIC")
  }

  private def chainOf(member: FeatureProvider): FeatureProvider =
    FeatureFlags.multiProvider(List[FeatureProvider](member))

  /** `provider` serves "checkout"; what "search" then reads from it, or why it was refused. */
  private def inSecondDomain(provider: FeatureProvider): ZIO[Any, Throwable, Either[Throwable, String]] = {
    val api = OpenFeatureAPI.createIsolated()
    ZIO.scoped {
      for {
        _      <- syncBuild(api, provider, Some("checkout"), 5.seconds, owns = true)
        search <- ZIO
          .scoped(syncBuild(api, provider, Some("search"), 5.seconds).flatMap(_.string("theme", "default")))
          .either
      } yield search
    }
  }

  private def refused(outcome: Either[Throwable, String]): Boolean =
    outcome.left.exists(e =>
      Iterator.iterate(e)(_.getCause).takeWhile(_ != null).exists(_.isInstanceOf[IllegalArgumentException])
    )

  private def refusedBinding[A](outcome: Either[Throwable, A]): Boolean =
    refused(outcome.map(_ => "bound"))

  def spec = suite("ChainDomainScopeSpec")(
    test("control: a domain-scoped provider on its own is refused in a second domain") {
      inSecondDomain(new PerDomain).map(search => assertTrue(refused(search)))
    },
    test("a chain with a domain-scoped member is refused in a second domain") {
      inSecondDomain(FeatureFlags.multiProvider(List[FeatureProvider](new PerDomain)))
        .map(search => assertTrue(search != Right("checkout"), refused(search)))
    },
    test("one domain-scoped member is enough, wherever it is in the chain") {
      inSecondDomain(FeatureFlags.multiProvider(List[FeatureProvider](new Gated(open = true), new PerDomain)))
        .map(search => assertTrue(refused(search)))
    },
    test("a refused second build leaves the first domain serving its own values") {
      val api    = OpenFeatureAPI.createIsolated()
      val member = new PerDomain
      val chain  = chainOf(member)
      ZIO.scoped {
        for {
          first  <- syncBuild(api, chain, Some("checkout"), 5.seconds, owns = true)
          second <- ZIO.scoped(syncBuild(api, chain, Some("search"), 5.seconds)).either
          value  <- first.string("theme", "default")
          status <- first.providerStatus
          shut   <- shutdownsAfterSettling(member)
        } yield assertTrue(
          refusedBinding(second),
          value == "checkout",
          status == ProviderStatus.Ready,
          member.inits.get() == 1,
          shut == 0
        )
      }
    },
    test("such a chain bound to a domain is refused in the default slot") {
      val api   = OpenFeatureAPI.createIsolated()
      val chain = chainOf(new PerDomain)
      ZIO.scoped {
        for {
          _      <- syncBuild(api, chain, Some("checkout"), 5.seconds, owns = true)
          second <- ZIO.scoped(syncBuild(api, chain, None, 5.seconds)).either
        } yield assertTrue(refusedBinding(second))
      }
    },
    test("such a chain is refused by an async build in a second domain") {
      val api   = OpenFeatureAPI.createIsolated()
      val chain = chainOf(new PerDomain)
      ZIO.scoped {
        for {
          _      <- syncBuild(api, chain, Some("checkout"), 5.seconds, owns = true)
          second <- ZIO.scoped(asyncBuild(api, chain, "search", 5.seconds)).either
        } yield assertTrue(refusedBinding(second))
      }
    },
    test("setProvider of such a chain on a second domain is refused and keeps the previous provider") {
      val api      = OpenFeatureAPI.createIsolated()
      val member   = new PerDomain
      val chain    = chainOf(member)
      val previous = new PerDomain
      ZIO.scoped {
        for {
          _      <- syncBuild(api, chain, Some("checkout"), 5.seconds, owns = true)
          search <- syncBuild(api, previous, Some("search"), 5.seconds)
          swap   <- search.setProvider(chain).either
          value  <- search.string("theme", "default")
          status <- search.providerStatus
        } yield assertTrue(
          refusedBinding(swap),
          value == "search",
          status == ProviderStatus.Ready,
          member.inits.get() == 1
        )
      }
    },
    test("a registry with such a chain as its default needs a chain of its own for a second domain") {
      val chain = chainOf(new PerDomain)
      val own   = chainOf(new PerDomain)
      ZIO.scoped {
        for {
          registry <- FeatureFlagRegistry.fromProvider(chain).build.map(_.get[FeatureFlagRegistry])
          checkout <- registry.getClient("checkout")
          refusal  <- registry.getClient("search").either
          _        <- registry.setProvider("search", own)
          search   <- registry.getClient("search")
          first    <- checkout.string("theme", "default")
          second   <- search.string("theme", "default")
        } yield assertTrue(
          refusal.left.exists(_.isInstanceOf[FeatureFlagError.ProviderInitializationFailed]),
          first == "checkout",
          second == "search"
        )
      }
    },
    test("a chain nested in a chain is refused in a second domain") {
      inSecondDomain(chainOf(chainOf(new PerDomain))).map(search => assertTrue(refused(search)))
    },
    test("a failed swap in the chain's only domain rolls back to it") {
      val api     = OpenFeatureAPI.createIsolated()
      val chain   = chainOf(new PerDomain)
      val failing = new Counting(Some("swap boom"), open = true)
      ZIO.scoped {
        for {
          checkout <- syncBuild(api, chain, Some("checkout"), 5.seconds, owns = true)
          swap     <- checkout.setProvider(failing).either
          value    <- checkout.string("theme", "default")
          status   <- checkout.providerStatus
        } yield assertTrue(swap.isLeft, value == "checkout", status == ProviderStatus.Ready)
      }
    },
    test("a chain with no domain-scoped member is shared by two domains with one initialize") {
      val api    = OpenFeatureAPI.createIsolated()
      val member = new Counting(open = true)
      val chain  = chainOf(member)
      ZIO.scoped {
        for {
          _      <- syncBuild(api, chain, Some("checkout"), 5.seconds, owns = true)
          search <- syncBuild(api, chain, Some("search"), 5.seconds)
          status <- search.providerStatus
        } yield assertTrue(status == ProviderStatus.Ready, member.inits.get() == 1)
      }
    },
    test("a member that starts to answer true once the chain is bound has a further domain refused") {
      val api    = OpenFeatureAPI.createIsolated()
      val scoped = new AtomicBoolean(false)
      val member = new Gated(open = true) {
        override def isDomainScoped(): Boolean = scoped.get()
      }
      val chain = chainOf(member)
      ZIO.scoped {
        for {
          _     <- syncBuild(api, chain, Some("checkout"), 5.seconds, owns = true)
          _     <- syncBuild(api, chain, Some("search"), 5.seconds)
          _     <- ZIO.succeed(scoped.set(true))
          third <- ZIO.scoped(syncBuild(api, chain, Some("billing"), 5.seconds)).either
        } yield assertTrue(refusedBinding(third))
      }
    },
    test("setProvider of a chain whose member's isDomainScoped throws dies and keeps the previous provider") {
      val api    = OpenFeatureAPI.createIsolated()
      val boom   = new IllegalStateException("cannot say")
      val member = new Gated(open = true) {
        override def isDomainScoped(): Boolean = throw boom
      }
      ZIO.scoped {
        for {
          checkout <- syncBuild(api, new PerDomain, Some("checkout"), 5.seconds, owns = true)
          swap     <- checkout.setProvider(chainOf(member)).exit
          value    <- checkout.string("theme", "default")
          status   <- checkout.providerStatus
        } yield assertTrue(
          swap.causeOption.exists(_.defects.exists(_ eq boom)),
          value == "checkout",
          status == ProviderStatus.Ready
        )
      }
    },
    test("a member whose isDomainScoped throws fails the build with that exception") {
      val api    = OpenFeatureAPI.createIsolated()
      val boom   = new IllegalStateException("cannot say")
      val member = new Gated(open = true) {
        override def isDomainScoped(): Boolean = throw boom
      }
      ZIO.scoped(syncBuild(api, chainOf(member), Some("checkout"), 5.seconds, owns = true)).exit.map { exit =>
        val thrown = exit.causeOption.map(_.squash)
        assertTrue(
          thrown.exists(e => Iterator.iterate(e)(_.getCause).takeWhile(_ != null).exists(_ eq boom))
        )
      }
    }
  ) @@ TestAspect.withLiveClock @@ TestAspect.timeout(60.seconds)
}
