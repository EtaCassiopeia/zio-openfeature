package zio.openfeature

import java.util.concurrent.{CountDownLatch, ExecutionException, TimeUnit}
import java.util.concurrent.atomic.AtomicInteger

import scala.jdk.CollectionConverters._

import zio._
import zio.test._
import zio.openfeature.internal.LongAwareMultiProvider
import dev.openfeature.sdk.{FeatureProvider, ImmutableContext, ProviderState, SdkPackageChild}
import dev.openfeature.sdk.exceptions.FatalError

/** A chain that fails to start fails with a member's own exception, a fatal one before any other, so a `PROVIDER_FATAL`
  * failure of a member is as final as that of a provider on its own.
  *
  * Shared (cross-compiled) test source dir: braces only.
  */
object ChainFatalOutcomeSpec extends ZIOSpecDefault {

  /** Counts its `initialize()` calls; `onInit` is given the number of the call, from 1. */
  final private class Member(name: String, onInit: Int => Unit) {
    val inits                     = new AtomicInteger(0)
    val provider: FeatureProvider =
      new SdkPackageChild(name, onInitialize = () => onInit(inits.incrementAndGet()))
  }

  private def throwing(name: String, failure: Throwable): Member = new Member(name, _ => throw failure)

  private def chainOf(members: FeatureProvider*): LongAwareMultiProvider =
    new LongAwareMultiProvider(members.toList.asJava, MultiProviderStrategy.FirstMatch)

  private def init(chain: FeatureProvider): Unit = chain.initialize(new ImmutableContext())

  private def failureOf(body: => Unit): Option[Throwable] =
    try { body; None }
    catch { case e: Throwable => Some(e) }

  private def causeOf(result: Either[FeatureFlagError, FeatureFlags]): Option[Throwable] =
    result.left.toOption.collect { case FeatureFlagError.ProviderInitializationFailed(cause) => cause }

  // What each of three `getClient` calls of a registry over `provider` failed with.
  private def threeGets(provider: FeatureProvider): Task[List[Option[Throwable]]] =
    ZIO.scoped {
      for {
        env <- FeatureFlagRegistry.fromProvider(provider).build
        registry = env.get[FeatureFlagRegistry]
        outcomes <- ZIO.foreach(List(1, 2, 3))(_ => registry.getClient("d").either)
      } yield outcomes.map(causeOf)
    }

  private def syncFailure(provider: FeatureProvider): Task[Option[Throwable]] =
    ZIO.scoped(
      FeatureFlags.fromProvider(provider, FeatureFlagsConfig.default.withIsolatedApi).build.either.map(_.left.toOption)
    )

  private val asyncConfig =
    FeatureFlagsConfig.default.withIsolatedApi.withAsyncInit.withInitTimeout(1.hour)

  private def awaitStatus(ff: FeatureFlags, status: ProviderStatus): UIO[Option[ProviderStatus]] =
    ff.providerStatus.repeatUntil(_ == status).timeout(10.seconds)

  def spec = suite("ChainFatalOutcomeSpec")(
    test("a fatal member after a plain failure makes the chain final") {
      val plain  = new RuntimeException("did not start")
      val fatal  = new FatalError("bad credentials")
      val first  = throwing("first", plain)
      val second = throwing("second", fatal)
      threeGets(chainOf(first.provider, second.provider)).map { _ =>
        assertTrue(first.inits.get() == 1, second.inits.get() == 1)
      }
    },
    test("a sync build fails with a FatalError around the fatal member's exception, the other failure suppressed") {
      val plain: Throwable = new RuntimeException("did not start")
      val fatal            = new FatalError("bad credentials")
      val chain            = chainOf(throwing("first", plain).provider, throwing("second", fatal).provider)
      syncFailure(chain).map { failure =>
        assertTrue(
          failure.exists(_.isInstanceOf[FatalError]),
          failure.map(_.getMessage) == Some("bad credentials"),
          failure.exists(_.getCause eq fatal),
          fatal.getSuppressed.toList == List(plain)
        )
      }
    },
    test("of two plain failures the first is thrown as it is, the second suppressed once however often it is retried") {
      val one: Throwable = new RuntimeException("first")
      val two: Throwable = new RuntimeException("second")
      val first          = throwing("first", one)
      val second         = throwing("second", two)
      threeGets(chainOf(first.provider, second.provider)).map { causes =>
        assertTrue(
          causes.drop(1).forall(_.exists(_ eq one)),
          one.getSuppressed.toList == List(two),
          first.inits.get() == 3,
          second.inits.get() == 3
        )
      }
    },
    test("a fatal in a chain in a chain is thrown as the same instance") {
      val fatal = new FatalError("bad credentials")
      val chain = chainOf(chainOf(throwing("member", fatal).provider))
      ZIO.attemptBlocking(failureOf(init(chain))).map(failure => assertTrue(failure.exists(_ eq fatal)))
    },
    test("a member's own ExecutionException around a FatalError is retried, alone and in a chain") {
      def member = throwing("member", new ExecutionException(new FatalError("inside")))
      val alone  = member
      val nested = member
      for {
        _ <- threeGets(alone.provider)
        _ <- threeGets(chainOf(nested.provider))
      } yield assertTrue(alone.inits.get() == 3, nested.inits.get() == 3)
    },
    test("an async build is Error well before initTimeout when a member throws an Error") {
      val member = throwing("member", new NoClassDefFoundError("com/vendor/BuildInfo"))
      ZIO.scoped {
        for {
          env    <- FeatureFlags.fromProvider(chainOf(member.provider), asyncConfig).build
          status <- awaitStatus(env.get[FeatureFlags], ProviderStatus.Error)
        } yield assertTrue(status == Some(ProviderStatus.Error))
      }
    },
    test("an async build is Fatal well before initTimeout, and the error handler runs once with the member's message") {
      val release = new CountDownLatch(1)
      val member  = new Member(
        "member",
        _ => {
          release.await(10, TimeUnit.SECONDS)
          throw new FatalError("bad credentials")
        }
      )
      ZIO.scoped {
        for {
          env <- FeatureFlags.fromProvider(chainOf(member.provider), asyncConfig).build
          _   <- ZIO.addFinalizer(ZIO.succeed(release.countDown()))
          ff = env.get[FeatureFlags]
          errors   <- Ref.make(List.empty[String])
          _        <- env.get[FeatureFlagsAdmin].onProviderError((e, _) => errors.update(_ :+ e.getMessage))
          _        <- ZIO.succeed(release.countDown())
          status   <- awaitStatus(ff, ProviderStatus.Fatal)
          _        <- errors.get.repeatUntil(_.nonEmpty).timeout(10.seconds)
          messages <- errors.get
        } yield assertTrue(status == Some(ProviderStatus.Fatal), messages == List("bad credentials"))
      }
    },
    test("after a fatal start and a shutdown() the chain initializes again") {
      val member = new Member("member", n => if (n == 1) throw new FatalError("bad credentials"))
      val chain  = chainOf(member.provider)
      ZIO.attemptBlocking {
        val first = failureOf(init(chain))
        chain.shutdown()
        val second = failureOf(init(chain))
        chain.shutdown()
        assertTrue(first.map(_.getMessage) == Some("bad credentials"), second.isEmpty, member.inits.get() == 2)
      }
    },
    test("after a fatal start the chain initializes again on a second API") {
      val member = new Member("member", n => if (n == 1) throw new FatalError("bad credentials"))
      val chain  = chainOf(member.provider)
      for {
        first  <- syncFailure(chain)
        second <- syncFailure(chain)
      } yield assertTrue(first.map(_.getMessage) == Some("bad credentials"), second.isEmpty, member.inits.get() == 2)
    },
    test("a fatal member beside one that does not return counts once that one has returned") {
      val release = new CountDownLatch(1)
      val fatal   = throwing("fatal", new FatalError("bad credentials"))
      val slow    = new Member("slow", _ => release.await(30, TimeUnit.SECONDS): Unit)
      val config  = FeatureFlagsConfig.default.withInitTimeout(1.second)
      ZIO.scoped {
        for {
          env <- FeatureFlagRegistry.fromProvider(chainOf(fatal.provider, slow.provider), config).build
          _   <- ZIO.addFinalizer(ZIO.succeed(release.countDown()))
          registry = env.get[FeatureFlagRegistry]
          first <- registry.getClient("d").either
          // Refused while the call runs, unless the first build ended before its watchdog had shut the chain down: it
          // then waits for the same call and times out as well.
          second <- registry.getClient("d").either
          api    <- registry.asInstanceOf[FeatureFlagRegistryLive].replayView.map(_._1)
          _      <- ZIO.succeed(release.countDown())
          state  <- ZIO
            .succeed(api.getClient("d").getProviderState)
            .repeatUntil(_ == ProviderState.FATAL)
            .timeout(10.seconds)
          third <- registry.getClient("d").either
        } yield assertTrue(
          first.isLeft,
          second.isLeft,
          state == Some(ProviderState.FATAL),
          causeOf(third).exists(_.isInstanceOf[FatalError]),
          fatal.inits.get() == 1,
          slow.inits.get() == 1
        )
      }
    },
    test("fromAcquireAsync reports the member's exception itself") {
      val fatal = new FatalError("bad credentials")
      val chain = chainOf(throwing("member", fatal).provider)
      ZIO.scoped {
        for {
          reported <- Promise.make[Nothing, Throwable]
          _        <- FeatureFlags
            .fromAcquireAsync(
              ZIO.succeed(chain),
              ZIO.succeed(new SdkPackageChild("fallback")),
              FeatureFlagsConfig.default.withIsolatedApi,
              AcquireConfig.default.withOnConstructionError(e => reported.succeed(e).unit)
            )
            .build
          error <- reported.await
        } yield assertTrue(error match {
          case ProviderSwapFailed(FeatureFlagError.ProviderInitializationFailed(cause)) => cause eq fatal
          case _                                                                        => false
        })
      }
    },
    test("one instance thrown by two members has nothing suppressed") {
      val shared = new RuntimeException("shared")
      val chain  = chainOf(throwing("first", shared).provider, throwing("second", shared).provider)
      ZIO.attemptBlocking(failureOf(init(chain))).map { failure =>
        assertTrue(failure.exists(_ eq shared), shared.getSuppressed.isEmpty)
      }
    },
    test("a member's own InterruptedException is thrown as it is") {
      val own   = new InterruptedException("member's own")
      val chain = chainOf(throwing("member", own).provider)
      ZIO.attemptBlocking(failureOf(init(chain))).map(failure => assertTrue(failure.exists(_ eq own)))
    }
  ) @@ TestAspect.withLiveClock @@ TestAspect.timeout(60.seconds)
}
