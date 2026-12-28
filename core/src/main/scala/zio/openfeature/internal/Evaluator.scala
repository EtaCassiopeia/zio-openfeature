package zio.openfeature.internal

import zio._
import zio.openfeature._
import zio.openfeature.FeatureFlagError.EvaluationError
import dev.openfeature.sdk.{Client => OFClient, FlagEvaluationDetails, Value}

import scala.jdk.CollectionConverters._

/** The evaluation path of a [[FeatureFlagsLive]]: context merging, the readiness gate, transactions, the provider call
  * with its timeout and abandoned-call cap, and decoding the result.
  */
final private[openfeature] class Evaluator(
  client: OFClient,
  state: FeatureFlagsState,
  contextSource: ContextSource,
  evaluationTimeout: Option[Duration],
  maxAbandonedCalls: Int,
  fallbackLogLimiter: FallbackLogLimiter,
  hookPipeline: HookPipeline,
  swapGeneration: java.util.concurrent.atomic.AtomicLong,
  swapInProgress: java.util.concurrent.atomic.AtomicBoolean,
  probe: EvaluationProbe = EvaluationProbe.none
) {
  import EvaluationProbe.Point
  import Evaluator.{convertImmutableMetadata, errorFromResolution}

  // Provider calls abandoned by the evaluation timeout that have not returned yet. Each one parks a blocking-pool
  // thread, and that pool is unbounded, so `withTimeout` refuses new timed calls once this reaches `maxAbandonedCalls`.
  // AtomicInteger (not Ref): it is read on every timed evaluation, and decremented from the abandoned call's finalizer.
  private val abandonedCalls = new java.util.concurrent.atomic.AtomicInteger(0)

  /** Abandoned provider calls still running — for tests. */
  private[openfeature] def abandonedCallCount: Int = abandonedCalls.get()

  // Cache the Scala->Java context conversion by object identity. In the common case every per-call context layer
  // (transaction/client/fiber-local/invocation) is empty, so the merged context IS the (unchanged) global context
  // object — converting it once and reusing it avoids a fresh MutableContext plus one Value per attribute on every
  // call. Keyed on identity: a different context (after `setGlobalContext`, or a non-empty invocation layer) misses and
  // is re-converted, so no explicit invalidation is needed. Reuse is safe because the OpenFeature contract treats the
  // context passed to a provider as read-only.
  private val javaContextCache =
    new java.util.concurrent.atomic.AtomicReference[(EvaluationContext, dev.openfeature.sdk.EvaluationContext)](null)

  private[openfeature] def toJavaContext(context: EvaluationContext): dev.openfeature.sdk.EvaluationContext = {
    val cached = javaContextCache.get()
    if (cached != null && (cached._1 eq context)) cached._2
    else {
      val converted = ContextConverter.toOpenFeature(context)
      javaContextCache.set((context, converted))
      converted
    }
  }

  // Context merges per OpenFeature spec: API (global) -> Transaction -> Client -> FiberLocal -> Invocation,
  // with the pull-based ContextSource slotted between Client and FiberLocal: ambient request identity
  // overrides static client/global context, but an explicit `withContext` or a per-call context still wins over it.
  //
  // This is also the reason a ContextSource cannot be a `before` hook. A hook's contribution is merged on TOP of the
  // finished context below, so it could only ever take the highest-precedence slot — and `HookContext` exposes one
  // flattened context with no provenance, so a hook cannot rebuild this ordering either.
  //
  // Both evaluation and `track` route through here, so the source applies to both.
  private[openfeature] def effectiveContext(invocation: EvaluationContext): UIO[EvaluationContext] =
    for {
      levels      <- state.contextLevels.get
      ambient     <- contextSource.current
      fiberLocal  <- state.fiberContextRef.get
      transaction <- state.openTransaction
      txContext = transaction.map(_.context).getOrElse(EvaluationContext.empty)
    } yield levels.global
      .merge(txContext)
      .merge(levels.client)
      .merge(ambient)
      .merge(fiberLocal)
      .merge(invocation)

  private def checkProviderStatus: IO[EvaluationError, Unit] =
    providerStatus.flatMap {
      case ProviderStatus.Fatal        => ZIO.fail(FeatureFlagError.ProviderFatal)
      case ProviderStatus.NotReady     => ZIO.fail(FeatureFlagError.ProviderNotReady(ProviderStatus.NotReady))
      case ProviderStatus.ShuttingDown =>
        ZIO.fail(FeatureFlagError.ProviderNotReady(ProviderStatus.ShuttingDown))
      // Error/Ready/Stale proceed: fast-failing only NOT_READY and FATAL is this library's deliberate policy — spec
      // v0.9.0 removed the requirements that used to mandate this and renumbered the equivalent scenarios to
      // @spec-2.2.7 (+ @spec-1.4.10) as *permitted*, not required, behaviour. A provider in ERROR is typically a
      // transient, recoverable state and commonly still serves cached values — let the evaluation reach it (the
      // provider serves or errors on its own) rather than turning one PROVIDER_ERROR into a total outage.
      // Not while a swap runs, whatever its status: the slot may still bind a provider the swap is about to reject (a
      // rollback runs with status Error before it binds the previous provider again), and an answer that comes back
      // after the gate drops would pass the re-check in `gated`.
      case _ =>
        if (swapInProgress.get()) ZIO.fail(FeatureFlagError.ProviderNotReady(ProviderStatus.NotReady)) else Exit.unit
    }

  /** The readiness check, then `call`, which reaches the provider. The check fails an evaluation that starts while a
    * swap runs. The SDK resolves the slot's provider per call, so a swap's new provider may answer `call` before it has
    * settled: when a swap started since the check, or is still running, the outcome is not trusted and the evaluation
    * fails as one made during the swap does, with `ProviderNotReady(NotReady)`. A defect or an interruption is kept as
    * it is.
    */
  private def gated[B](call: IO[EvaluationError, B]): IO[EvaluationError, B] =
    ZIO.suspendSucceed {
      val generation = swapGeneration.get()
      probe.at(Point.StatusGate) *> checkProviderStatus *> call.exit.flatMap { exit =>
        probe.at(Point.GateRechecked) *> ZIO.suspendSucceed {
          val answered = exit match {
            case Exit.Success(_)     => true
            case Exit.Failure(cause) => cause.failureOption.isDefined
          }
          if (answered && (swapGeneration.get() != generation || swapInProgress.get()))
            ZIO.fail(FeatureFlagError.ProviderNotReady(ProviderStatus.NotReady))
          else exit
        }
      }
    }

  // What takes this read back out of its transaction when an `after` hook replaces its answer.
  private type Undo = Ref[FlagResolution[Any] => UIO[Unit]]

  // Context is already merged by evaluateWithDetails before entering the hook pipeline
  private def evaluateFlag[A: FlagType](
    key: String,
    default: A,
    context: EvaluationContext,
    timeout: Option[Duration],
    undo: Undo
  ): IO[EvaluationError, FlagResolution[A]] =
    // The provider-readiness gate (`gated`) applies only where the value must actually come from the
    // provider. A transaction override or a cached evaluation resolves purely locally and MUST still succeed while the
    // provider is NotReady / Fatal / shutting down — that fallback role is the whole point of overrides (spec:
    // deterministic tests without a live provider, and forcing known-safe values while a provider is down). So the gate
    // is pushed down onto the provider-hitting paths (`evaluateFromClient` here, `evaluateAndCache` in
    // `evaluateWithTransaction`) rather than run up front.
    probe.at(Point.TransactionLookup) *> state.openTransaction.flatMap {
      case Some(ts) => evaluateWithTransaction(key, default, context, ts, timeout, undo)
      case None     => gated(evaluateFromClient(key, default, context, timeout))
    }

  private def evaluateWithTransaction[A: FlagType](
    key: String,
    default: A,
    context: EvaluationContext,
    txState: TransactionState,
    timeout: Option[Duration],
    undo: Undo
  ): IO[EvaluationError, FlagResolution[A]] = {
    val flagType = FlagType[A]
    // First check for explicit overrides
    txState.getOverride(key) match {
      case Some(overrideValue) =>
        decodeOverride(flagType, overrideValue) match {
          case Right(decoded) =>
            val resolution = FlagResolution.cached(key, decoded)
            FlagEvaluation.overridden(key, decoded).flatMap { eval =>
              txState.record(eval) *> undo.set(txState.withdraw(key, List(eval.resolution), _)).as(resolution)
            }
          case Left(reason) =>
            val actual = if (overrideValue == null) "null" else overrideValue.getClass.getSimpleName
            ZIO.fail(FeatureFlagError.OverrideTypeMismatch(key, flagType.typeName, s"$actual ($reason)"))
        }

      case None =>
        // Check for cached evaluation from previous call in this transaction. A usable cache hit resolves locally; only
        // the paths that must reach the provider (`evaluateAndCache`) run behind the readiness gate.
        txState.getCachedEvaluation(key).flatMap {
          case Nil    => evaluateAndCache(key, default, context, txState, timeout, undo)
          case cached =>
            fromCache[A](key, cached) match {
              case Right((entry, resolution)) =>
                txState.claim(key, entry).flatMap {
                  case true  => undo.set(txState.withdraw(key, List(entry.evaluation.resolution), _)).as(resolution)
                  case false => evaluateWithTransaction(key, default, context, txState, timeout, undo)
                }
              case Left(reason) =>
                ZIO.logDebug(
                  s"Transaction cache for '$key' does not decode as ${flagType.typeName} ($reason); evaluating from the provider"
                ) *> evaluateAndCache(key, default, context, txState, timeout, undo)
            }
        }
    }
  }

  /** The first cached entry that can be served to a read as `A`, with that read's resolution.
    *
    * The cache holds the WIRE value, so this is the same decode the provider path runs — a custom type's domain value
    * would not decode (decode is wire → domain), and that is what used to make the cache miss on every read for such
    * types. A `Left` means a genuine cross-type read of the same key (cached as Boolean, re-read as String): not an
    * error, just not servable from the cache. A hit is the recorded resolution re-labelled `Cached`, so it keeps the
    * provider's variant and flag metadata. The decoders accept a numeric or boolean string (an override may be one), so
    * the wire value is first checked against the resolver this read would call: a string the provider served is never a
    * boolean or a number to it.
    */
  private def fromCache[A: FlagType](
    key: String,
    cached: List[TransactionState.Cached]
  ): Either[String, (TransactionState.Cached, FlagResolution[A])] = {
    val flagType = FlagType[A]
    cached.foldLeft[Either[String, (TransactionState.Cached, FlagResolution[A])]](Left("nothing cached")) {
      (found, entry) =>
        found.orElse {
          // Typed, so a condition folded to a constant still leaves an `Either[String, A]` (mutation testing folds it).
          val servable: Either[String, A] =
            entry.wire match {
              // Matched first: an `Object` read takes any wire value, so the marker would reach the user's `decode`.
              case TransactionState.Unencodable(reason)              => Left(reason)
              case wire if Evaluator.servableAs(wire, flagType.wire) => Codecs.decode(flagType, wire)
              case wire                                              =>
                Left(s"cached as ${wire.getClass.getSimpleName}, not from the ${flagType.wire.name} resolver")
            }
          servable.map { decoded =>
            val prior      = entry.evaluation.resolution
            val resolution = FlagResolution(
              value = decoded,
              variant = prior.variant,
              reason = ResolutionReason.Cached,
              metadata = prior.metadata,
              flagKey = key
            )
            (entry, resolution)
          }
        }
    }
  }

  /** An override may be given as the WIRE value (`"dual_write"`) or the DOMAIN value (`Phase.DualWrite`). Wire is tried
    * first — for every built-in the two coincide, so that is the whole story there. Otherwise the value is treated as a
    * domain value and round-tripped through `encode`; `decode` stays the sole arbiter, so whatever is accepted is a
    * real `A` that `decode` produced. A value of the wrong type typically throws inside `encode` (the erased cast is
    * caught here) or encodes to something `decode` rejects; a total `encode` that maps a foreign value to a decodable
    * wire form would accept it. Both reasons are reported — the wire one first, since it names the type the caller most
    * likely meant, then why the value did not pass as a domain value either.
    */
  private def decodeOverride[A](flagType: FlagType[A], raw: Any): Either[String, A] =
    Codecs.decode(flagType, raw).left.flatMap { wireReason =>
      Codecs
        .encode(flagType, raw.asInstanceOf[A])
        .flatMap(Codecs.decode(flagType, _))
        .left
        .map { domainReason =>
          if (domainReason == wireReason) wireReason else s"$wireReason; not a domain value either: $domainReason"
        }
    }

  private def evaluateAndCache[A: FlagType](
    key: String,
    default: A,
    context: EvaluationContext,
    txState: TransactionState,
    timeout: Option[Duration],
    undo: Undo
  ): IO[EvaluationError, FlagResolution[A]] =
    for {
      resolution <- gated(evaluateFromClient(key, default, context, timeout))
      eval       <- zio.openfeature.FlagEvaluation.evaluated(key, resolution)
      served     <- recordAndServe(key, eval, txState, undo)
    } yield served

  /** Records the provider's answer. Another read of this key may have been recorded while the provider was being
    * called: then that value is served, so every read of the transaction agrees. When it is withdrawn before this read
    * can claim it, this read records again.
    */
  private def recordAndServe[A: FlagType](
    key: String,
    eval: zio.openfeature.FlagEvaluation[A],
    txState: TransactionState,
    undo: Undo
  ): UIO[FlagResolution[A]] = {
    val own = eval.resolution
    txState.record(eval).flatMap { held =>
      // A second round finds this read's own entry among those held.
      fromCache[A](key, held.filterNot(_.evaluation.resolution eq own)) match {
        case Left(_)                => undo.set(txState.withdraw(key, List(own), _)).as(own)
        case Right((entry, served)) =>
          txState.claim(key, entry).flatMap {
            case true  => undo.set(txState.withdraw(key, List(own, entry.evaluation.resolution), _)).as(served)
            case false => recordAndServe(key, eval, txState, undo)
          }
      }
    }
  }

  private def evaluateFromClient[A: FlagType](
    key: String,
    default: A,
    context: EvaluationContext,
    timeout: Option[Duration]
  ): IO[EvaluationError, FlagResolution[A]] = {
    val flagType  = FlagType[A]
    val ofContext = toJavaContext(context)

    // The only place a provider call can be abandoned, so the abandoned-call cap lives here and nowhere else:
    // the untimed path cannot abandon a call and never touches the counter.
    // The point fires on an outcome, not on the caller's interruption, so a test parked there can still interrupt it.
    def withTimeout[B](effect: Task[B]): Task[B] =
      timed(effect).exit.flatMap(exit => probe.at(Point.CallReturned) *> exit)

    def timed[B](effect: Task[B]): Task[B] =
      timeout match {
        case Some(d) =>
          ZIO.suspendSucceed {
            val abandoned = abandonedCalls.get()
            // Check, then start: under a race a few calls may slip past the cap, which is fine — it bounds the thread
            // leak, it is not an exact quota.
            if (abandoned >= maxAbandonedCalls) rejectAbandoned(abandoned)
            else {
              // Inside the finalizer-guarded region, the forked fiber's first step starts the call before it calls the
              // provider. A caller that gives up first makes it skip: the provider is never called and nothing is
              // counted. A fiber interrupted before its first instruction runs neither that step nor its finalizer,
              // which is why only a started call may be counted.
              val call    = new TimedCall(abandonedCalls)
              val abandon = ZIO.succeed(call.abandon())
              Timeouts
                .failAfter(
                  ZIO
                    .suspendSucceed(
                      probe.at(Point.CallStarting) *> ZIO.suspendSucceed(
                        // An interruption can still land between the start and the uninterruptible region, and then the
                        // provider is not called; the finalizer runs either way, so the count stays right. Inside the
                        // region it cannot skip the call, which the blocking call itself would not notice anyway.
                        if (call.start()) (probe.at(Point.CallForked) *> effect).uninterruptible
                        else ZIO.interrupt
                      )
                    )
                    // Before `.disconnect`, so the finalizer runs on the disconnected fiber when the provider finally
                    // returns, however long after the caller moved on.
                    .ensuring(ZIO.succeed(call.end()))
                    .disconnect,
                  d,
                  new java.util.concurrent.TimeoutException(s"Evaluation of '$key' timed out after $d")
                )
                .tapError {
                  case _: java.util.concurrent.TimeoutException => abandon
                  case _                                        => ZIO.unit
                }
                // An interrupted caller walks away from the disconnected call just as a timeout does.
                .onInterrupt(abandon)
            }
          }
        case None => probe.at(Point.CallForked) *> effect
      }

    def rejectAbandoned[B](abandoned: Int): Task[B] = {
      val error = new java.util.concurrent.RejectedExecutionException(
        s"Evaluation of '$key' rejected: $abandoned abandoned provider calls are still running " +
          s"(cap $maxAbandonedCalls); the provider appears hung"
      )
      fallbackLogLimiter.logRejection(error.getMessage) *> ZIO.fail(error)
    }

    val evaluation: IO[EvaluationError, FlagResolution[A]] =
      ClientEvaluator.evaluateStandard[A](flagType, client, key, default, ofContext) match {
        // The instance declares a scalar wire type its `encode` does not produce — a contract violation, surfaced as
        // a typed error rather than an opaque ClassCastException from inside the SDK bridge.
        case Some(Left(message)) =>
          ZIO.fail(FeatureFlagError.TypeMismatch(key, flagType.typeName, message))

        case Some(Right(erased)) =>
          withTimeout(erased.task)
            .mapError(e => FeatureFlagError.classify(e, key))
            .flatMap { details =>
              erased.extract(details) match {
                case Right(value) =>
                  toFlagResolution(key, details).map(r => r.copy(value = value))
                case Left(message) =>
                  // The provider answered, but its value is not a valid `A` — e.g. an unknown enum variant on a
                  // string-backed type. A typed failure, not a silent fall back to the default: the total tier
                  // (`*OrDefault`) still absorbs it upstream for callers who opted into that.
                  ZIO.fail(FeatureFlagError.TypeMismatch(key, flagType.typeName, message))
              }
            }

        case None =>
          // An object or custom type: resolve through the object surface and decode. The caller's default is ENCODED and sent
          // down — it used to be an empty `Value()`, which meant a provider could never serve the caller's default
          // for a custom type the way it does for the scalar ones.
          // Guarded together with the conversion, which calls `toString` on a value it does not know.
          Codecs.guarded("encode")(anyToValue(flagType.encode(default))) match {
            case Left(message) =>
              ZIO.fail(FeatureFlagError.TypeMismatch(key, flagType.typeName, message))

            case Right(sentDefault) =>
              withTimeout(
                ProviderCalls.blocking {
                  client.getObjectDetails(key, sentDefault, ofContext)
                }
              ).mapError(e => FeatureFlagError.classify(e, key))
                .flatMap(details => Evaluator.objectValue(key, flagType.typeName, details).map(v => (details, v)))
                .flatMap { case (details, wireValue) =>
                  val providerError = Option(details.getErrorCode).map(ErrorCodeConverter.fromJava)
                  val decoded       = valueToAny(wireValue).map(Codecs.decode(flagType, _))

                  decoded match {
                    case Some(Right(value)) =>
                      // Served from the caller's default (an error, or the very Value that was sent back unchanged):
                      // the default as passed, not its round trip through the bridge, which drops a `None` field's null.
                      val served = if (providerError.isDefined || (wireValue eq sentDefault)) default else value
                      toFlagMetadata(details.getFlagMetadata).map { metadata =>
                        FlagResolution(
                          value = served,
                          variant = Option(details.getVariant),
                          reason = Evaluator.toResolutionReason(details.getReason),
                          metadata = metadata,
                          flagKey = key,
                          errorCode = providerError,
                          errorMessage = Option(details.getErrorMessage)
                        )
                      }

                    // The provider itself reported a problem — FLAG_NOT_FOUND, PARSE_ERROR, ... Serve the caller's
                    // default and surface the provider's own code, which is exactly what the scalar path does.
                    // Relabelling this a `TypeMismatch` (the previous behaviour) hid the real cause and made every
                    // miss on a custom type look like a codec bug.
                    case _ if providerError.isDefined =>
                      toFlagMetadata(details.getFlagMetadata).map { metadata =>
                        FlagResolution(
                          value = default,
                          variant = Option(details.getVariant),
                          reason = ResolutionReason.Error,
                          metadata = metadata,
                          flagKey = key,
                          errorCode = providerError,
                          errorMessage = Option(details.getErrorMessage)
                        )
                      }

                    // The provider answered successfully but the payload is not a valid `A` — a genuine codec failure,
                    // which must stay loud rather than being absorbed into the default.
                    case Some(Left(message)) =>
                      ZIO.fail(FeatureFlagError.TypeMismatch(key, flagType.typeName, message))

                    // Nothing extractable, and the provider reported no error. Let the instance say what an absent
                    // value means before failing: `FlagType[Option[A]]` decodes null to `None`, and an `Option` over an
                    // object-backed type (`Option[Rollout]`) routes down this very path, so failing outright here would
                    // make a legitimately empty optional flag unresolvable.
                    case None =>
                      Codecs.decode(flagType, null) match {
                        case Right(empty) =>
                          toFlagMetadata(details.getFlagMetadata).map { metadata =>
                            FlagResolution(
                              value = empty,
                              variant = Option(details.getVariant),
                              reason = Evaluator.toResolutionReason(details.getReason),
                              metadata = metadata,
                              flagKey = key,
                              errorCode = providerError,
                              errorMessage = Option(details.getErrorMessage)
                            )
                          }
                        case Left(message) =>
                          ZIO.fail(FeatureFlagError.TypeMismatch(key, flagType.typeName, message))
                      }
                  }
                }
          }
      }

    // Check resolution error codes for provider-level failures (handles TOCTOU race
    // where checkProviderStatus passes but the Java SDK's internal state is stale)
    evaluation.flatMap { resolution =>
      probe.at(Point.Decoded) *> (resolution.errorCode match {
        case Some(ErrorCode.ProviderNotReady) =>
          ZIO.fail(FeatureFlagError.ProviderNotReady(ProviderStatus.NotReady))
        case Some(ErrorCode.ProviderFatal) =>
          ZIO.fail(FeatureFlagError.ProviderFatal)
        case _ =>
          ZIO.succeed(resolution)
      })
    }
  }

  private def toFlagResolution[A](key: String, details: FlagEvaluationDetails[A]): UIO[FlagResolution[A]] =
    toFlagMetadata(details.getFlagMetadata).map { metadata =>
      FlagResolution(
        value = details.getValue,
        variant = Option(details.getVariant),
        reason = Evaluator.toResolutionReason(details.getReason),
        metadata = metadata,
        flagKey = key,
        errorCode = Option(details.getErrorCode).map(ErrorCodeConverter.fromJava),
        errorMessage = Option(details.getErrorMessage)
      )
    }

  private def toFlagMetadata(metadata: dev.openfeature.sdk.ImmutableMetadata): UIO[FlagMetadata] =
    if (metadata == null || metadata.isEmpty) ZIO.succeed(FlagMetadata.empty)
    else
      ZIO
        .attempt(convertImmutableMetadata(metadata))
        .catchAll(e => ZIO.logWarning(s"Failed to parse flag metadata: ${e.getMessage}").as(FlagMetadata.empty))

  // The Scala <-> SDK `Value` conversions live in `internal.ValueBridge` so that `testkit.FlagTypeLaws` can check a
  // `FlagType` against the bridge this code actually crosses, rather than against a copy that could drift from it.
  // Kept as local aliases so call sites read unchanged.
  private def anyToValue(value: Any): dev.openfeature.sdk.Value         = ValueBridge.anyToValue(value)
  private def valueToAny(value: dev.openfeature.sdk.Value): Option[Any] = ValueBridge.valueToAny(value)

  private[openfeature] def evaluateWithDetails[A: FlagType](
    key: String,
    default: A,
    ctx: EvaluationContext,
    options: EvaluationOptions
  ): IO[EvaluationError, FlagResolution[A]] =
    evaluateResolution(key, default, ctx, options).flatMap { resolution =>
      // The typed tier fails on a provider-reported error CODE, not only on a thrown one. Most providers report
      // FLAG_NOT_FOUND / TYPE_MISMATCH / ... as a code on the resolution and never throw, so without this the tier a
      // caller reaches for precisely because a default would be wrong handed the default back with no signal — a
      // fail-closed gate written with `value` was silently fail-open. Promoted HERE, after the hook pipeline, so hooks
      // keep observing exactly what they did (the `error` stage via the pipeline's own errorCode branch, and a
      // `finallyAfter` with the details — which is also what the Java SDK hands `finally` on error), and so a
      // transaction still records the evaluation for audit.
      resolution.errorCode match {
        case Some(code) =>
          ZIO.fail(errorFromResolution(key, code, resolution.errorMessage, expected = FlagType[A].typeName))
        case None => ZIO.succeed(resolution)
      }
    }

  /** The evaluation before an error code is promoted to a failure: a provider's error-coded answer comes back as a
    * resolution, with the variant, flag metadata and message the provider gave. The total tier serves from this.
    */
  private[openfeature] def evaluateResolution[A: FlagType](
    key: String,
    default: A,
    ctx: EvaluationContext,
    options: EvaluationOptions
  ): IO[EvaluationError, FlagResolution[A]] = {
    // Resolve the per-call selection against the instance's global timeout. `After` and `Disabled` override the global;
    // `Default` defers to it. The result is `Option[Duration]` (None => skip the timeout scaffolding entirely).
    val timeout = options.timeout match {
      case EvaluationTimeout.After(d) => Some(d)
      case EvaluationTimeout.Disabled => None
      case EvaluationTimeout.Default  => evaluationTimeout
    }
    effectiveContext(ctx)
      .tap(_ => probe.at(Point.ContextMerged))
      .flatMap { effectCtx =>
        Ref.make[FlagResolution[Any] => UIO[Unit]](_ => ZIO.unit).flatMap { undo =>
          hookPipeline.runWithHooks(
            key,
            default,
            effectCtx,
            c => evaluateFlag(key, default, c, timeout, undo),
            options.hooks,
            options.hookHints,
            // The transaction the read used is the one captured then: a hook can change the one this fiber is in.
            served => undo.get.flatMap(_(served))
          )
        }
      }
  }

  private def providerStatus: UIO[ProviderStatus] = state.statusRef.get
}

private[openfeature] object Evaluator {

  /** The value of an object-getter answer, read through `FlagEvaluationDetails[_]`: the erased getter inserts no cast,
    * so a provider that returns something other than a `Value` fails with a typed `TypeMismatch` rather than a
    * `ClassCastException` defect, as the scalar paths do. `null`, a valueless answer, passes through.
    */
  def objectValue(key: String, expected: String, details: FlagEvaluationDetails[_]): IO[EvaluationError, Value] =
    (details.getValue: Any) match {
      case v: Value => ZIO.succeed(v)
      case null     => ZIO.succeed(null)
      case other    =>
        ZIO.fail(
          FeatureFlagError.TypeMismatch(
            key,
            expected,
            s"provider returned ${other.getClass.getSimpleName}, not a Value"
          )
        )
    }

  /** The resolvers whose cached values answer each other's reads: the numeric ones count as one (see `servableAs`), so
    * a transaction holds one value for all of them.
    */
  def resolverGroup(wire: WireType): WireType = wire match {
    case WireType.Int | WireType.Long | WireType.Float | WireType.Double => WireType.Double
    case other                                                           => other
  }

  /** Whether a wire value cached by one read could have come from the resolver `target` selects: the same scalar box,
    * or any number for a numeric read (the decoder then judges the range). `Object` reads, and a cached `null`, are
    * left to the decoder.
    */
  def servableAs(wire: Any, target: WireType): Boolean = (wire, target) match {
    case (null, _)                                                                              => true
    case (_, WireType.Object)                                                                   => true
    case (_: java.lang.Boolean, WireType.Boolean)                                               => true
    case (_: java.lang.String, WireType.String)                                                 => true
    case (_: java.lang.Number, WireType.Int | WireType.Long | WireType.Float | WireType.Double) => true
    case _                                                                                      => false
  }

  private[openfeature] def toResolutionReason(reason: String): ResolutionReason =
    Option(reason) match {
      // `Unknown` is reserved for a genuinely absent reason. A non-null but unrecognized reason is a provider-specific
      // one and must be passed through verbatim (spec 1.4.7), not collapsed — otherwise Optimizely/flagd custom reasons
      // are lost to hooks, analytics, and debugging.
      case None    => ResolutionReason.Unknown
      case Some(r) =>
        r.toUpperCase(java.util.Locale.ROOT) match {
          case "STATIC"          => ResolutionReason.Static
          case "DEFAULT"         => ResolutionReason.Default
          case "TARGETING_MATCH" => ResolutionReason.TargetingMatch
          case "SPLIT"           => ResolutionReason.Split
          case "CACHED"          => ResolutionReason.Cached
          case "DISABLED"        => ResolutionReason.Disabled
          case "STALE"           => ResolutionReason.Stale
          case "ERROR"           => ResolutionReason.Error
          case _                 => ResolutionReason.Other(r)
        }
    }

  /** Reconstruct a typed error from a resolution that carries an error code — a provider-reported failure
    * (FLAG_NOT_FOUND, TYPE_MISMATCH, ...) returned as a default value rather than thrown. Used both to hand the `error`
    * hook stage something typed and to fail the typed tier itself. `expected` names the flag's type for `TypeMismatch`;
    * the provider's message becomes `actual`, since the provider is the one that knows what it found.
    * `ProviderNotReady`/`ProviderFatal` codes are normally caught upstream in `evaluateFromClient`; the arms are kept
    * so the mapping is total.
    */
  private[openfeature] def errorFromResolution(
    key: String,
    code: ErrorCode,
    message: Option[String],
    expected: String
  ): EvaluationError =
    code match {
      case ErrorCode.FlagNotFound => FeatureFlagError.FlagNotFound(key)
      case ErrorCode.TypeMismatch => FeatureFlagError.TypeMismatch(key, expected, message.getOrElse("unknown"))
      case ErrorCode.ParseError   =>
        FeatureFlagError.ParseError(key, new ProviderReportedError(message.getOrElse("parse error")))
      case ErrorCode.TargetingKeyMissing => FeatureFlagError.TargetingKeyMissing(key)
      case ErrorCode.InvalidContext      => FeatureFlagError.InvalidContext(message.getOrElse("invalid context"))
      case ErrorCode.ProviderNotReady    => FeatureFlagError.ProviderNotReady(ProviderStatus.NotReady)
      case ErrorCode.ProviderFatal       => FeatureFlagError.ProviderFatal
      // The spec has no auth error code, so a provider that reports 401/403 as an evaluation result (the OFREP
      // contrib) can only say so in the message.
      case ErrorCode.General =>
        message match {
          case Some(m) if FeatureFlagError.looksLikeAuthFailure(m, key) =>
            FeatureFlagError.Unauthorized(m, Some(new ProviderReportedError(m)))
          case _ =>
            FeatureFlagError.ProviderError(new ProviderReportedError(message.getOrElse("general error")))
        }
    }

  private[openfeature] def convertImmutableMetadata(javaMeta: dev.openfeature.sdk.ImmutableMetadata): FlagMetadata = {
    val javaMap = javaMeta.asUnmodifiableMap()
    if (javaMap == null || javaMap.isEmpty) FlagMetadata.empty
    else {
      val entries = javaMap.asScala.collect {
        case (k, v: java.lang.Boolean) => k -> MetadataValue.BooleanValue(v.booleanValue())
        case (k, v: java.lang.Integer) => k -> MetadataValue.IntValue(v.intValue())
        case (k, v: java.lang.Long)    => k -> MetadataValue.LongValue(v.longValue())
        case (k, v: java.lang.Float)   => k -> MetadataValue.FloatValue(v.floatValue())
        case (k, v: java.lang.Double)  => k -> MetadataValue.DoubleValue(v.doubleValue())
        case (k, v: String)            => k -> MetadataValue.StringValue(v)
        case (k, v) if v != null       => k -> MetadataValue.StringValue(v.toString)
      }.toMap
      FlagMetadata(entries)
    }
  }
}
