package zio.openfeature

import java.util.concurrent.{ConcurrentLinkedQueue, CountDownLatch, TimeUnit}
import java.util.concurrent.atomic.{AtomicBoolean, AtomicInteger}

import zio._
import zio.test._
import zio.test.TestAspect.withLiveClock
import zio.openfeature.internal.{LongAwareMultiProvider, ProviderEvaluations}
import dev.openfeature.sdk.{
  ErrorCode => OFErrorCode,
  EventProvider,
  EventProviderAccess,
  EvaluationContext => OFEvaluationContext,
  FeatureProvider,
  FlagEvaluationDetails,
  FlagEvaluationOptions,
  FlagValueType,
  Hook,
  HookContext => OFHookContext,
  ImmutableContext,
  Metadata,
  OpenFeatureAPI,
  ProviderEvaluation,
  ProviderEvent => OFProviderEvent,
  ProviderEventDetails,
  TrackingEventDetails => OFTrackingEventDetails,
  Value
}
import dev.openfeature.sdk.{ProviderEvent, SdkPackageChild}

import scala.jdk.CollectionConverters._

/** The SDK's `MultiProvider` has no `getLongEvaluation`, so a long read went through each child's double getter.
  * `FeatureFlags.multiProvider` and `defaultAcquireCompose` build a [[LongAwareMultiProvider]], whose long reads run
  * the strategy over each child's own long getter, through the child's provider hooks.
  *
  * Shared test source dir → compiles on 2.13 and 3: braces only, no `given`/`using`, no `enum`.
  */
object LongAwareMultiProviderSpec extends ZIOSpecDefault {

  private val recording = new ChainRecording("long-aware")

  sealed private trait LongAnswer
  final private case class Holds(value: Long)       extends LongAnswer
  final private case class Fails(code: OFErrorCode) extends LongAnswer

  /** A child whose long getter answers from `longs` (a missing key is `FLAG_NOT_FOUND`), tagging each answer with its
    * own name as the variant. Its double getter answers `TYPE_MISMATCH`, as this library's providers do for integer
    * values, so a long read that went through it would show.
    */
  private class LongChild(name: String, longs: Map[String, LongAnswer], hooks: List[Hook[_]] = Nil)
      extends FeatureProvider {
    @scala.annotation.nowarn("msg=deprecated")
    override def getMetadata: Metadata                     = new Metadata { def getName: String = name }
    override def getProviderHooks: java.util.List[Hook[_]] = hooks.asJava
    override def getLongEvaluation(
      k: String,
      d: java.lang.Long,
      c: OFEvaluationContext
    ): ProviderEvaluation[java.lang.Long] =
      longs.get(k) match {
        case Some(Holds(v)) => ProviderEvaluations.of[java.lang.Long](java.lang.Long.valueOf(v), name, "STATIC")
        case Some(Fails(e)) => ProviderEvaluations.error[java.lang.Long](d, e, s"$name: $e")
        case None           => ProviderEvaluations.error[java.lang.Long](d, OFErrorCode.FLAG_NOT_FOUND, s"$name: no $k")
      }
    override def getBooleanEvaluation(k: String, d: java.lang.Boolean, c: OFEvaluationContext) =
      ProviderEvaluations.of[java.lang.Boolean](d, "DEFAULT")
    override def getStringEvaluation(k: String, d: String, c: OFEvaluationContext) =
      ProviderEvaluations.of[String](d, "DEFAULT")
    override def getIntegerEvaluation(k: String, d: java.lang.Integer, c: OFEvaluationContext) =
      ProviderEvaluations.of[java.lang.Integer](java.lang.Integer.valueOf(3), name, "STATIC")
    override def getDoubleEvaluation(k: String, d: java.lang.Double, c: OFEvaluationContext) =
      ProviderEvaluations.error[java.lang.Double](d, OFErrorCode.TYPE_MISMATCH, s"$name: integer value")
    override def getObjectEvaluation(k: String, d: Value, c: OFEvaluationContext) =
      ProviderEvaluations.of[Value](d, "DEFAULT")
  }

  /** A [[LongChild]] recording every `track` it receives as `(event, targeting key, details value)`, and throwing
    * `fails` (when set) after recording.
    */
  private class TrackChild(name: String, fails: Option[Throwable] = None) extends LongChild(name, Map.empty) {
    val seen  = new ConcurrentLinkedQueue[(String, String, Option[Double])]()
    val plans = new ConcurrentLinkedQueue[String]()
    override def track(eventName: String, ctx: OFEvaluationContext, details: OFTrackingEventDetails): Unit = {
      val value = Option(details).flatMap(d => if (d.getValue.isPresent) Some(d.getValue.get.doubleValue) else None)
      seen.add((eventName, String.valueOf(ctx.getTargetingKey), value))
      Option(ctx.getValue("plan")).foreach(v => plans.add(v.asString))
      fails.foreach(t => throw t)
    }
    def events: List[(String, String, Option[Double])] = seen.asScala.toList
  }

  /** A provider hook recording `(flag type, client domain, hints)` for every evaluation it sees. */
  private def recordingHook(seen: ConcurrentLinkedQueue[(FlagValueType, String, Map[String, AnyRef])]): Hook[Object] =
    new Hook[Object] {
      override def before(
        ctx: OFHookContext[Object],
        hints: java.util.Map[String, Object]
      ): java.util.Optional[OFEvaluationContext] = {
        seen.add((ctx.getType, String.valueOf(ctx.getClientMetadata.getDomain), hints.asScala.toMap))
        java.util.Optional.empty[OFEvaluationContext]()
      }
    }

  /** Records the children it is handed and evaluates only the first one. */
  private class RecordingStrategy(seen: ConcurrentLinkedQueue[List[String]])
      extends MultiProviderStrategy.CustomStrategy {
    override def evaluate[T](
      providers: List[FeatureProvider],
      key: String,
      defaultValue: T,
      ctx: OFEvaluationContext,
      call: FeatureProvider => ProviderEvaluation[T]
    ): ProviderEvaluation[T] = {
      seen.add(providers.map(_.getMetadata.getName))
      call(providers.head)
    }
  }

  private def ffOver(provider: FeatureProvider): ZIO[Scope, Throwable, FeatureFlags] =
    FeatureFlags
      .fromProvider(
        provider,
        FeatureFlagsConfig.default,
        statusRef = None,
        apiOverride = Some(OpenFeatureAPI.createIsolated())
      )
      .build
      .map(_.get[FeatureFlags])

  private def sdkWith(provider: FeatureProvider): ZIO[Scope, Throwable, OpenFeatureAPI] =
    ZIO.acquireRelease(ZIO.attemptBlocking {
      val api = OpenFeatureAPI.createIsolated()
      api.setProviderAndWait(provider)
      api
    })(api => ZIO.attemptBlocking(api.shutdown()).orDie)

  private val ctx0: OFEvaluationContext = new ImmutableContext()

  // Waits for `latch`, as a shutdown stuck in a call that ignores interrupts does.
  private def awaitIgnoringInterrupts(latch: CountDownLatch): Unit = {
    var done = false
    while (!done)
      try { latch.await(); done = true }
      catch { case _: InterruptedException => () }
  }

  private def sinkChain(children: SdkPackageChild*): LongAwareMultiProvider = recording.chain(children: _*)

  // Not recorded: an attach that throws, and a channel something else holds, are not the model's.
  private def unrecordedChain(children: SdkPackageChild*): LongAwareMultiProvider =
    new LongAwareMultiProvider(children.toList.map(c => c: FeatureProvider).asJava, MultiProviderStrategy.FirstMatch)

  /** Records the events the chain itself emits. */
  private def sinkOn(chain: LongAwareMultiProvider): ConcurrentLinkedQueue[ProviderEvent] = {
    val seen = new ConcurrentLinkedQueue[ProviderEvent]()
    recording.attach(chain, (event, _) => { seen.add(event); () })
    seen
  }

  private def canAttach(child: FeatureProvider): Boolean =
    scala.util.Try(EventProviderAccess.attach(child, (_, _) => ())).isSuccess

  // A negative check has no event to wait for, so it settles for a bounded time.
  private val settle = ZIO.sleep(100.millis)

  private val big = 5000000000L

  /** A child that sends events on demand. */
  final private class Emitting extends EventProvider {
    @scala.annotation.nowarn("msg=deprecated")
    override def getMetadata: Metadata = new Metadata { override def getName: String = "emitting" }
    override def getBooleanEvaluation(k: String, d: java.lang.Boolean, c: OFEvaluationContext) =
      ProviderEvaluations.of(d, "DEFAULT")
    override def getStringEvaluation(k: String, d: String, c: OFEvaluationContext) =
      ProviderEvaluations.of(d, "DEFAULT")
    override def getIntegerEvaluation(k: String, d: java.lang.Integer, c: OFEvaluationContext) =
      ProviderEvaluations.of(d, "DEFAULT")
    override def getDoubleEvaluation(k: String, d: java.lang.Double, c: OFEvaluationContext) =
      ProviderEvaluations.of(d, "DEFAULT")
    override def getObjectEvaluation(k: String, d: Value, c: OFEvaluationContext) = ProviderEvaluations.of(d, "DEFAULT")

    def send(event: OFProviderEvent): UIO[Unit] =
      ZIO.attemptBlocking { emit(event, ProviderEventDetails.builder().build()).await(); () }.orDie
  }

  /** An initialized chain over one child, with what the chain emits recorded; `body` drives the child. */
  private def chainEvents(
    body: (Emitting, ConcurrentLinkedQueue[OFProviderEvent]) => UIO[Unit]
  ): UIO[List[OFProviderEvent]] = {
    val child = new Emitting
    val chain = recording.chain(child)
    val seen  = new ConcurrentLinkedQueue[OFProviderEvent]()
    ZIO.acquireReleaseWith(
      ZIO.attemptBlocking {
        recording.attach(chain, (event, _) => { seen.add(event); () })
        chain.initialize(new ImmutableContext())
      }.orDie
    )(_ => ZIO.attemptBlocking(chain.shutdown()).ignore)(_ => body(child, seen).as(seen.asScala.toList))
  }

  // The chain re-emits on its own executor: wait, bounded, until `event` has been seen.
  private def seenWithin(seen: ConcurrentLinkedQueue[OFProviderEvent], event: OFProviderEvent): UIO[Unit] =
    ZIO.succeed(seen.contains(event)).repeatUntil(identity).timeout(5.seconds).unit

  def spec = suite("LongAwareMultiProviderSpec")(
    suite("through FeatureFlags.multiProvider")(
      test("firstMatch serves the first child's exact long") {
        val a = new LongChild("a", Map("n" -> Holds(big)))
        val b = new LongChild("b", Map("n" -> Holds(1L)))
        ZIO.scoped {
          for {
            ff  <- ffOver(FeatureFlags.multiProvider(List(a, b)))
            res <- ff.longDetails("n", 0L)
          } yield assertTrue(
            res.value == 5000000000L,
            res.variant.contains("a"),
            res.errorCode.isEmpty
          )
        }
      },
      test("firstMatch falls through a FLAG_NOT_FOUND child") {
        val a = new LongChild("a", Map.empty)
        val b = new LongChild("b", Map("n" -> Holds(42L)))
        ZIO.scoped {
          for {
            ff  <- ffOver(FeatureFlags.multiProvider(List(a, b)))
            res <- ff.longDetails("n", 0L)
          } yield assertTrue(res.value == 42L, res.variant.contains("b"))
        }
      },
      test("firstSuccessful falls through a TYPE_MISMATCH child") {
        val a = new LongChild("a", Map("n" -> Fails(OFErrorCode.TYPE_MISMATCH)))
        val b = new LongChild("b", Map("n" -> Holds(42L)))
        ZIO.scoped {
          for {
            ff  <- ffOver(FeatureFlags.multiProvider(List(a, b), MultiProviderStrategy.firstSuccessful))
            res <- ff.longDetails("n", 0L)
          } yield assertTrue(res.value == 42L, res.variant.contains("b"))
        }
      },
      test("firstMatch stops at a TYPE_MISMATCH child, as for the other types") {
        val a = new LongChild("a", Map("n" -> Fails(OFErrorCode.TYPE_MISMATCH)))
        val b = new LongChild("b", Map("n" -> Holds(42L)))
        ZIO.scoped {
          for {
            ff  <- ffOver(FeatureFlags.multiProvider(List(a, b)))
            res <- ff.longDetails("n", 0L).either
          } yield assertTrue(res.left.exists(_.isInstanceOf[FeatureFlagError.TypeMismatch]))
        }
      },
      test("Long.MinValue and Long.MaxValue round-trip exactly") {
        val a = new LongChild("a", Map("min" -> Holds(Long.MinValue), "max" -> Holds(Long.MaxValue)))
        ZIO.scoped {
          for {
            ff  <- ffOver(FeatureFlags.multiProvider(List(a)))
            min <- ff.long("min", 0L)
            max <- ff.long("max", 0L)
          } yield assertTrue(min == -9223372036854775808L, max == 9223372036854775807L)
        }
      },
      test("a custom strategy is handed every child and a function calling the child's long getter") {
        val seen = new ConcurrentLinkedQueue[List[String]]()
        val a    = new LongChild("a", Map("n" -> Holds(7L)))
        val b    = new LongChild("b", Map("n" -> Holds(1L)))
        ZIO.scoped {
          for {
            ff <- ffOver(
              FeatureFlags.multiProvider(List(a, b), MultiProviderStrategy.Custom(new RecordingStrategy(seen)))
            )
            res <- ff.longDetails("n", 0L)
          } yield assertTrue(
            res.value == 7L,
            res.variant.contains("a"),
            seen.asScala.toList == List(List("a", "b"))
          )
        }
      }
    ),
    suite("child provider hooks")(
      test("see LONG, the caller's domain and the invocation hints, as an integer read does") {
        val seen  = new ConcurrentLinkedQueue[(FlagValueType, String, Map[String, AnyRef])]()
        val child = new LongChild("a", Map("n" -> Holds(big)), List(recordingHook(seen)))
        val opts  = FlagEvaluationOptions.builder().hookHints(Map[String, Object]("k" -> "v").asJava).build()
        val ctx   = new ImmutableContext()
        ZIO.scoped {
          for {
            api <- sdkWith(FeatureFlags.multiProvider(List(child)))
            client = api.getClient("checkout")
            long <- ZIO.attemptBlocking(client.getLongDetails("n", java.lang.Long.valueOf(0L), ctx, opts))
            int  <- ZIO.attemptBlocking(client.getIntegerDetails("n", Integer.valueOf(0), ctx, opts))
          } yield assertTrue(
            long.getValue.longValue == 5000000000L,
            int.getValue.intValue == 3,
            seen.asScala.toList == List(
              (FlagValueType.LONG, "checkout", Map[String, AnyRef]("k" -> "v")),
              (FlagValueType.INTEGER, "checkout", Map[String, AnyRef]("k" -> "v"))
            )
          )
        }
      },
      test("each evaluation sees its own client, and nothing is left behind after it") {
        val seen     = new ConcurrentLinkedQueue[(FlagValueType, String, Map[String, AnyRef])]()
        val child    = new LongChild("a", Map("n" -> Holds(1L)), List(recordingHook(seen)))
        val provider = FeatureFlags.multiProvider(List(child))
        ZIO.scoped {
          for {
            api <- sdkWith(provider)
            _   <- ZIO.attemptBlocking(api.getClient("checkout").getLongValue("n", java.lang.Long.valueOf(0L)))
            _   <- ZIO.attemptBlocking(api.getClient("billing").getLongValue("n", java.lang.Long.valueOf(0L)))
            // A direct call, with no client, must not see the last client's metadata: the SDK's own fallback domain.
            _ <- ZIO.attemptBlocking(
              provider.getLongEvaluation("n", java.lang.Long.valueOf(0L), new ImmutableContext())
            )
          } yield assertTrue(
            seen.asScala.toList.map(_._2) == List("checkout", "billing", "multiprovider"),
            seen.asScala.toList
              .map(_._3) == List(Map.empty[String, AnyRef], Map.empty[String, AnyRef], Map.empty[String, AnyRef])
          )
        }
      },
      test("the SDK's own MultiProvider hook still runs for the other types") {
        val provider = FeatureFlags.multiProvider(List(new LongChild("a", Map.empty)))
        val hooks    = provider.getProviderHooks.size
        assertTrue(provider.isInstanceOf[LongAwareMultiProvider], hooks == 2)
      }
    ),
    suite("track")(
      test("reaches every child with the caller's context and details") {
        val a = new TrackChild("a")
        val b = new TrackChild("b")
        ZIO.scoped {
          for {
            ff <- ffOver(FeatureFlags.multiProvider(List(a, b)))
            _  <- ff.track(
              "signup",
              EvaluationContext("user-1").withAttribute("plan", AttributeValue.string("pro")),
              TrackingEventDetails(9.5)
            )
          } yield assertTrue(
            a.events == List(("signup", "user-1", Some(9.5))),
            b.events == List(("signup", "user-1", Some(9.5))),
            a.plans.asScala.toList == List("pro"),
            b.plans.asScala.toList == List("pro")
          )
        }
      },
      test("reaches every child when tracked without details") {
        val a = new TrackChild("a")
        val b = new TrackChild("b")
        ZIO.scoped {
          for {
            ff <- ffOver(FeatureFlags.multiProvider(List(a, b)))
            _  <- ff.track("signup", EvaluationContext("user-2"))
          } yield assertTrue(
            a.events == List(("signup", "user-2", None)),
            b.events == List(("signup", "user-2", None))
          )
        }
      },
      test("a throwing child does not starve the others, and the call fails with its error") {
        val boom = new RuntimeException("a: tracking backend down")
        val a    = new TrackChild("a", Some(boom))
        val b    = new TrackChild("b")
        ZIO.scoped {
          for {
            ff  <- ffOver(FeatureFlags.multiProvider(List(a, b)))
            err <- ff.track("signup", EvaluationContext("user-3")).flip
          } yield assertTrue(
            a.events == List(("signup", "user-3", None)),
            b.events == List(("signup", "user-3", None)),
            err match {
              case FeatureFlagError.ProviderError(cause) => cause eq boom
              case _                                     => false
            }
          )
        }
      },
      test("several failures surface the first, with the rest suppressed on it") {
        val first  = new RuntimeException("a failed")
        val second = new IllegalStateException("c failed")
        val a      = new TrackChild("a", Some(first))
        val b      = new TrackChild("b")
        val c      = new TrackChild("c", Some(second))
        val chain  = new LongAwareMultiProvider(List[FeatureProvider](a, b, c).asJava, MultiProviderStrategy.FirstMatch)
        val thrown = scala.util.Try(chain.track("signup", new ImmutableContext("user-4"), null)).failed.toOption
        assertTrue(
          thrown.exists(_ eq first),
          first.getSuppressed.toList == List(second),
          b.events == List(("signup", "user-4", None))
        )
      },
      test("the same exception thrown by two children is surfaced once, without suppressing itself") {
        val shared = new RuntimeException("shared backend down")
        val a      = new TrackChild("a", Some(shared))
        val b      = new TrackChild("b", Some(shared))
        val chain  = new LongAwareMultiProvider(List[FeatureProvider](a, b).asJava, MultiProviderStrategy.FirstMatch)
        val thrown = scala.util.Try(chain.track("signup", new ImmutableContext("user-5"), null)).failed.toOption
        assertTrue(
          thrown.exists(_ eq shared),
          shared.getSuppressed.isEmpty,
          b.events == List(("signup", "user-5", None))
        )
      },
      test("one exception thrown by two later children is suppressed once") {
        val first  = new RuntimeException("a failed")
        val shared = new IllegalStateException("b and c failed")
        val chain  = new LongAwareMultiProvider(
          List[FeatureProvider](
            new TrackChild("a", Some(first)),
            new TrackChild("b", Some(shared)),
            new TrackChild("c", Some(shared))
          ).asJava,
          MultiProviderStrategy.FirstMatch
        )
        val thrown = scala.util.Try(chain.track("signup", new ImmutableContext("user-7"), null)).failed.toOption
        assertTrue(thrown.exists(_ eq first), first.getSuppressed.toList == List(shared))
      },
      test("children rethrowing cached exceptions do not grow the suppressed list across events") {
        val cachedA = new RuntimeException("a down")
        val cachedB = new IllegalStateException("b down")
        val chain   = new LongAwareMultiProvider(
          List[FeatureProvider](new TrackChild("a", Some(cachedA)), new TrackChild("b", Some(cachedB))).asJava,
          MultiProviderStrategy.FirstMatch
        )
        val ctx = new ImmutableContext("user-8")
        scala.util.Try(chain.track("one", ctx, null))
        scala.util.Try(chain.track("two", ctx, null))
        scala.util.Try(chain.track("three", ctx, null))
        assertTrue(cachedA.getSuppressed.toList == List(cachedB))
      },
      test("the default fromAcquireAsync compose forwards track to the real provider, then the fallback") {
        val real     = new TrackChild("real")
        val fallback = new TrackChild("fb")
        FeatureFlags.defaultAcquireCompose(real, fallback).track("signup", new ImmutableContext("user-9"), null)
        assertTrue(
          real.events == List(("signup", "user-9", None)),
          fallback.events == List(("signup", "user-9", None))
        )
      },
      test("a LinkageError in the first child ends the call at once, so the second never gets the event") {
        val error = new NoClassDefFoundError("com/vendor/Exporter")
        val a     = new TrackChild("a", Some(error))
        val b     = new TrackChild("b")
        val chain = new LongAwareMultiProvider(List[FeatureProvider](a, b).asJava, MultiProviderStrategy.FirstMatch)
        // `Try` would let the LinkageError through.
        val thrown =
          try { chain.track("signup", new ImmutableContext("user-10"), null); false }
          catch { case e: Throwable => e eq error }
        assertTrue(thrown, b.events == Nil)
      },
      test("children are offered the event in chain order") {
        val order            = new ConcurrentLinkedQueue[String]()
        def child(n: String) = new TrackChild(n) {
          override def track(e: String, c: OFEvaluationContext, d: OFTrackingEventDetails): Unit = { order.add(n); () }
        }
        val chain = new LongAwareMultiProvider(
          List[FeatureProvider](child("x"), child("y"), child("z")).asJava,
          MultiProviderStrategy.FirstMatch
        )
        chain.track("signup", new ImmutableContext("user-6"), null)
        assertTrue(order.asScala.toList == List("x", "y", "z"))
      }
    ),
    suite("the chain's event wiring")(
      test("chain shutdown releases every child it attached") {
        val a, b  = new SdkPackageChild("x")
        val chain = sinkChain(a, b)
        chain.initialize(ctx0)
        chain.shutdown()
        assertTrue(canAttach(a), canAttach(b))
      },
      test("a failed chain initialize releases the children it attached") {
        val a     = new SdkPackageChild("a")
        val b     = new SdkPackageChild("b", onInitialize = () => throw new RuntimeException("init failed"))
        val chain = sinkChain(a, b)
        val tried = scala.util.Try(chain.initialize(ctx0))
        assertTrue(tried.isFailure, canAttach(a), canAttach(b))
      },
      test("an attach that throws mid-loop releases the children attached before it") {
        val a     = new SdkPackageChild("a")
        val b     = new SdkPackageChild("b", attachFails = true)
        val chain = unrecordedChain(a, b)
        val tried = scala.util.Try(chain.initialize(ctx0))
        assertTrue(tried.isFailure, canAttach(a))
      },
      test("a child's status event during a re-initialize is not re-emitted") {
        val emitDuringInit         = new AtomicBoolean(false)
        var child: SdkPackageChild = null
        child = new SdkPackageChild("a", onInitialize = () => if (emitDuringInit.get()) child.emitStale())
        val chain = sinkChain(child)
        val seen  = sinkOn(chain)
        chain.initialize(ctx0)
        emitDuringInit.set(true)
        chain.initialize(ctx0)
        settle.as(assertTrue(!seen.contains(ProviderEvent.PROVIDER_STALE)))
      },
      test("the chain never detaches a channel it doesn't own") {
        val owned   = new SdkPackageChild("owned")
        val other   = new SdkPackageChild("other")
        val outside = sinkOn(unrecordedChain(other))
        val seen    = new ConcurrentLinkedQueue[ProviderEvent]()
        EventProviderAccess.attach(owned, (event, _) => { seen.add(event); () })
        val chain = unrecordedChain(owned, other)
        chain.initialize(ctx0)
        chain.shutdown()
        owned.emitStale()
        val again = scala.util.Try(EventProviderAccess.attach(owned, (_, _) => ()))
        assertTrue(
          seen.contains(ProviderEvent.PROVIDER_STALE),
          again.failed.toOption.exists(_.isInstanceOf[IllegalStateException]),
          outside.isEmpty
        )
      },
      test("an event delivered after shutdown is not re-emitted") {
        var child: SdkPackageChild = null
        // Not waited for: the chain releases the channel under the lock that the delivery takes.
        child = new SdkPackageChild(
          "a",
          onDetach = () => { child.emitProviderStale(ProviderEventDetails.builder().build()); () }
        )
        val chain = sinkChain(child)
        val seen  = sinkOn(chain)
        chain.initialize(ctx0)
        chain.shutdown()
        settle.as(assertTrue(!seen.contains(ProviderEvent.PROVIDER_STALE)))
      },
      test("a chain initialized again after shutdown forwards its children's events") {
        val child = new SdkPackageChild("a")
        val chain = sinkChain(child)
        val seen  = sinkOn(chain)
        chain.initialize(ctx0)
        chain.shutdown()
        chain.initialize(ctx0)
        child.emitStale()
        seenWithin(seen, ProviderEvent.PROVIDER_STALE).as(assertTrue(seen.contains(ProviderEvent.PROVIDER_STALE)))
      },
      test("a member that fails its first initialize leaves a chain that forwards events once initialized again") {
        val failed = new AtomicBoolean(false)
        val steady = new SdkPackageChild("steady")
        val flaky  = new SdkPackageChild(
          "flaky",
          onInitialize = () => if (failed.compareAndSet(false, true)) throw new RuntimeException("init failed")
        )
        val chain  = sinkChain(steady, flaky)
        val seen   = sinkOn(chain)
        val first  = scala.util.Try(chain.initialize(ctx0))
        val second = scala.util.Try(chain.initialize(ctx0))
        steady.emitStale()
        seenWithin(seen, ProviderEvent.PROVIDER_STALE).as(
          assertTrue(first.isFailure, second.isSuccess, seen.contains(ProviderEvent.PROVIDER_STALE))
        )
      },
      test("shutdown reaches every child when one throws, and rethrows the first failure") {
        val reached = new ConcurrentLinkedQueue[String]()
        val boom    = new RuntimeException("a shutdown failed")
        val later   = new RuntimeException("c shutdown failed")
        val a       = new SdkPackageChild("a", onShutdown = () => { reached.add("a"); throw boom })
        val b       = new SdkPackageChild("b", onShutdown = () => { reached.add("b"); () })
        val c       = new SdkPackageChild("c", onShutdown = () => { reached.add("c"); throw later })
        val chain   = sinkChain(a, b, c)
        chain.initialize(ctx0)
        val tried = scala.util.Try(chain.shutdown())
        assertTrue(
          reached.asScala.toSet == Set("a", "b", "c"),
          tried.failed.toOption.contains(boom),
          boom.getSuppressed.toList == List(later)
        )
      },
      test("shutdown reaches every child when one never returns, and returns once that one does") {
        val release = new CountDownLatch(1)
        val entered = new CountDownLatch(2)
        val a       = new SdkPackageChild("a", onShutdown = () => awaitIgnoringInterrupts(release))
        val b       = new SdkPackageChild("b", onShutdown = () => entered.countDown())
        val c       = new SdkPackageChild("c", onShutdown = () => entered.countDown())
        val chain   = sinkChain(a, b, c)
        chain.initialize(ctx0)
        val caller = new Thread(() => chain.shutdown())
        caller.start()
        val others = entered.await(10, TimeUnit.SECONDS)
        caller.join(300)
        val blocked = caller.isAlive
        release.countDown()
        caller.join(10000)
        assertTrue(others, blocked, !caller.isAlive)
      },
      test("a failed initialize shuts every member down though one never returns") {
        val release = new CountDownLatch(1)
        val bDown   = new CountDownLatch(1)
        val a       = new SdkPackageChild(
          "a",
          onInitialize = () => throw new RuntimeException("a init fails"),
          onShutdown = () => awaitIgnoringInterrupts(release)
        )
        val b      = new SdkPackageChild("b", onShutdown = () => bDown.countDown())
        val chain  = sinkChain(a, b)
        val caller = new Thread(() => scala.util.Try(chain.initialize(ctx0)): Unit)
        caller.start()
        val reached = bDown.await(10, TimeUnit.SECONDS)
        release.countDown()
        caller.join(10000)
        assertTrue(reached, !caller.isAlive)
      },
      test("an interrupted caller waits for a member that ignores the interrupt, then returns with its flag set") {
        val release  = new CountDownLatch(1)
        val aEntered = new CountDownLatch(1)
        val a        = new SdkPackageChild(
          "a",
          onShutdown = () => { aEntered.countDown(); awaitIgnoringInterrupts(release) }
        )
        val b     = new SdkPackageChild("b")
        val chain = sinkChain(a, b)
        val flag  = new AtomicBoolean(false)
        chain.initialize(ctx0)
        val caller = new Thread(() => { chain.shutdown(); flag.set(Thread.currentThread().isInterrupted) })
        caller.start()
        aEntered.await(10, TimeUnit.SECONDS)
        caller.interrupt()
        caller.join(500)
        val waited = caller.isAlive
        release.countDown()
        caller.join(10000)
        assertTrue(waited, !caller.isAlive, flag.get())
      },
      test("an interrupt of the caller reaches members still shutting down, and the caller returns with its flag set") {
        val aEntered   = new CountDownLatch(1)
        val aSaw       = new AtomicBoolean(false)
        val bSaw       = new AtomicBoolean(false)
        val callerFlag = new AtomicBoolean(false)
        val a          = new SdkPackageChild(
          "a",
          onShutdown = () =>
            try { aEntered.countDown(); Thread.sleep(30000) }
            catch { case _: InterruptedException => aSaw.set(true) }
        )
        val bDone = new CountDownLatch(1)
        val b     = new SdkPackageChild(
          "b",
          onShutdown = () => { bSaw.set(Thread.currentThread().isInterrupted); bDone.countDown() }
        )
        val chain = sinkChain(a, b)
        chain.initialize(ctx0)
        val caller = new Thread(() => { chain.shutdown(); callerFlag.set(Thread.currentThread().isInterrupted) })
        caller.start()
        aEntered.await(10, TimeUnit.SECONDS)
        bDone.await(10, TimeUnit.SECONDS)
        caller.interrupt()
        caller.join(10000)
        val returned = !caller.isAlive
        val start    = java.lang.System.nanoTime()
        while (!aSaw.get() && java.lang.System.nanoTime() - start < 10000000000L) Thread.sleep(5)
        assertTrue(returned, callerFlag.get(), aSaw.get(), !bSaw.get())
      },
      test("a member listed twice is shut down twice, never concurrently") {
        val calls    = new AtomicInteger(0)
        val inFlight = new AtomicInteger(0)
        val overlap  = new AtomicBoolean(false)
        val twice    = new SdkPackageChild(
          "twice",
          onShutdown = () => {
            calls.incrementAndGet()
            if (inFlight.incrementAndGet() > 1) overlap.set(true)
            Thread.sleep(50)
            inFlight.decrementAndGet(): Unit
          }
        )
        val other = new SdkPackageChild("other")
        val chain = sinkChain(twice, other, twice)
        chain.initialize(ctx0)
        chain.shutdown()
        assertTrue(calls.get() == 2, !overlap.get())
      }
    ),
    suite("fromAcquireAsync with the default compose")(
      test("serves the fallback's long before the switch and the real provider's exact long after") {
        val real     = new LongChild("real", Map("n" -> Holds(big)))
        val fallback = new LongChild("fb", Map("n" -> Holds(1L)))
        ZIO.scoped {
          for {
            gate <- Promise.make[Nothing, Unit]
            env  <- FeatureFlags.fromAcquireAsync(gate.await.as(real: FeatureProvider), ZIO.succeed(fallback)).build
            ff = env.get[FeatureFlags]
            before <- ff.long("n", 0L)
            _      <- gate.succeed(())
            state  <- env
              .get[AcquireStatus]
              .changes
              .filter(_ != AcquireState.Constructing)
              .runHead
              .timeoutFail(new RuntimeException("no acquire outcome"))(10.seconds)
            after <- ff.longDetails("n", 0L)
          } yield assertTrue(
            before == 1L,
            state.contains(AcquireState.Live),
            after.value == 5000000000L,
            after.variant.contains("real")
          )
        }
      }
    ),
    suite("a child's events")(
      test("a child's ERROR is re-emitted by the chain") {
        chainEvents { (child, seen) =>
          child.send(OFProviderEvent.PROVIDER_ERROR) *> seenWithin(seen, OFProviderEvent.PROVIDER_ERROR)
        }.map(seen => assertTrue(seen == List(OFProviderEvent.PROVIDER_ERROR)))
      },
      test("a child's READY after its ERROR is re-emitted by the chain") {
        chainEvents { (child, seen) =>
          child.send(OFProviderEvent.PROVIDER_ERROR) *> seenWithin(seen, OFProviderEvent.PROVIDER_ERROR) *>
            child.send(OFProviderEvent.PROVIDER_READY) *> seenWithin(seen, OFProviderEvent.PROVIDER_READY)
        }.map(seen => assertTrue(seen == List(OFProviderEvent.PROVIDER_ERROR, OFProviderEvent.PROVIDER_READY)))
      },
      test("a child's CONFIGURATION_CHANGED is re-emitted by the chain") {
        chainEvents { (child, seen) =>
          child.send(OFProviderEvent.PROVIDER_CONFIGURATION_CHANGED) *>
            seenWithin(seen, OFProviderEvent.PROVIDER_CONFIGURATION_CHANGED)
        }.map(seen => assertTrue(seen == List(OFProviderEvent.PROVIDER_CONFIGURATION_CHANGED)))
      }
    )
  ) @@ withLiveClock @@ recording.written
}
