package zio.openfeature.internal

import zio._
import zio.openfeature._
import zio.openfeature.FeatureFlagError.EvaluationError

/** The hook pipeline of a [[FeatureFlagsLive]]: orders the API, client and invocation hooks and runs their stages
  * around one evaluation.
  */
final private[openfeature] class HookPipeline(
  state: FeatureFlagsState,
  providerNameRef: java.util.concurrent.atomic.AtomicReference[ProviderName],
  domain: Option[String],
  version: Option[String],
  logHookDefect: (String, String, Cause[Nothing]) => UIO[Unit],
  probe: EvaluationProbe = EvaluationProbe.none
) {

  private[openfeature] def runWithHooks[A: FlagType](
    key: String,
    default: A,
    context: EvaluationContext,
    evaluate: EvaluationContext => IO[EvaluationError, FlagResolution[A]],
    extraHooks: List[FeatureHook] = Nil,
    initialHints: HookHints = HookHints.empty,
    // Told what the caller gets instead, when a defect ends the evaluation: it may already have recorded an answer.
    onReplaced: FlagResolution[Any] => UIO[Unit] = _ => ZIO.unit
  ): IO[EvaluationError, FlagResolution[A]] =
    for {
      tiers <- state.hookTiers.get
      pName <- ZIO.succeed(providerNameRef.get().render)
      flagType = FlagValueType.fromFlagType[A]
      // Order per spec §4.4.1: API -> Client -> Invocation. Provider hooks run inside the Java SDK call.
      // The hooks are picked by flag type here, once, so that an evaluation with no applicable hook skips the pipeline
      // and every stage runs the same ones.
      allHooks   = FeatureHook.supporting(tiers.api ++ tiers.client ++ extraHooks, flagType)
      metadata   = ProviderMetadata(pName)
      clientMeta = ClientMetadata(domain, version)
      hookCtx    = HookContext(
        flagKey = key,
        flagType = flagType,
        defaultValue = default,
        evaluationContext = context,
        clientMetadata = clientMeta,
        providerMetadata = metadata
      )
      result <-
        if (allHooks.isEmpty) evaluate(context)
        else runHookPipeline(hookCtx, allHooks, context, initialHints, evaluate, FlagType[A].typeName, onReplaced)
    } yield result

  // A defect in an observing stage is logged and leaves the evaluation's outcome alone (spec §4.4.3/§4.4.4); a pure
  // interruption is not a defect and still propagates.
  private def absorbDefect(key: String, stage: String)(run: UIO[Unit]): UIO[Unit] =
    run.catchAllCause { cause =>
      if (cause.isInterruptedOnly) ZIO.refailCause(cause) else logHookDefect(key, stage, cause)
    }

  private def runHookPipeline[A](
    hookCtx: HookContext,
    hooks: List[FeatureHook],
    context: EvaluationContext,
    initialHints: HookHints,
    evaluate: EvaluationContext => IO[EvaluationError, FlagResolution[A]],
    // The type the caller asked for, which a `TypeMismatch` names: `hookCtx.flagType` is the resolver's wire type.
    typeName: String,
    onReplaced: FlagResolution[Any] => UIO[Unit]
  ): IO[EvaluationError, FlagResolution[A]] = {
    val composedHook = FeatureHook.composeSelected(hooks)

    def runError(ctx: HookContext, error: FeatureFlagError, hints: HookHints): UIO[Unit] =
      absorbDefect(ctx.flagKey, "error")(composedHook.error(ctx, error, hints))

    // `finallyAfter` must run on EVERY exit — including an interruption of `before` itself — so it is attached as one
    // outer `onExit` wrapping the whole pipeline (an `onExit` nested inside the foldCauseZIO branches would be skipped
    // when `before` is interrupted before that branch's effect is even entered). Per spec §4.3.5-4.3.8 the finally
    // stage must observe the context as modified by the before hooks; that modified `(ctx, hints)` is recorded in a Ref
    // once `before` succeeds, so the outer finalizer uses it, falling back to the original context when `before` never
    // completed. The Ref's third slot holds the details to hand `finallyAfter` when the pipeline fails and the default
    // is what gets served: a `TypeMismatch`, or a defect of the evaluation or of `after` (spec §4.4.8).
    Ref.make((hookCtx, initialHints, Option.empty[FlagResolution[_]])).flatMap { finallyCtxRef =>
      (probe.at(EvaluationProbe.Point.BeforeHooks) *> composedHook.before(hookCtx, initialHints))
        .foldCauseZIO(
          // `before` is a UIO, so a non-success cause is a Die or an Interrupt. Only a Die is abnormal execution that
          // runs the `error` stage (spec §4.3.8/§4.4.7) — a pure interruption (timeout / scope-close) is a cancellation,
          // not a hook failure, so it must not be reported to `error`. The original cause is always preserved: a defect
          // of the `error` stage is only logged, and an interruption of it is combined with `beforeCause`.
          beforeCause =>
            beforeCause.dieOption match {
              case Some(defect) =>
                runError(hookCtx, FeatureFlagError.ProviderError(defect), initialHints)
                  .foldCauseZIO(
                    errCause => ZIO.refailCause(beforeCause ++ errCause),
                    _ => ZIO.refailCause(beforeCause)
                  )
              case None => ZIO.refailCause(beforeCause)
            },
          beforeResult => {
            val effectiveCtx = beforeResult.getOrElse(context)
            val hints        = initialHints
            val stageCtx     = hookCtx.copy(evaluationContext = effectiveCtx)

            // A defect of the evaluation or of `after` runs the `error` stage (spec §4.4.5) and replaces the resolution
            // with the default (§4.4.8): the same ERROR/GENERAL details the total tier serves for an absorbed defect,
            // so `finallyAfter` and the caller agree. The defect itself still propagates, as `FeatureHook` documents.
            def endWithDefect(cause: Cause[EvaluationError], defect: Throwable): IO[EvaluationError, Nothing] = {
              val abnormal =
                FlagResolution.error(hookCtx.flagKey, hookCtx.defaultValue, ErrorCode.General, defect.toString)
              finallyCtxRef.set((stageCtx, hints, Some(abnormal))) *>
                onReplaced(abnormal) *>
                runError(stageCtx, FeatureFlagError.ProviderError(defect), hints)
                  .foldCauseZIO(
                    errCause => ZIO.refailCause(cause ++ errCause),
                    _ => ZIO.refailCause(cause)
                  )
            }

            finallyCtxRef.set((stageCtx, hints, None)) *>
              evaluate(effectiveCtx)
                .catchAllCause { cause =>
                  // `tapBoth` below sees typed failures only.
                  cause.dieOption match {
                    case Some(defect) if cause.failureOption.isEmpty => endWithDefect(cause, defect)
                    case _                                           => ZIO.refailCause(cause)
                  }
                }
                .tapBoth(
                  err =>
                    (err match {
                      // A value that does not decode is the one failure that comes after the provider answered, so
                      // `finallyAfter` gets the evaluation details: the same error resolution the total tier serves.
                      // Every other failure (not ready, timeout, a throwable the SDK does not catch) means no answer,
                      // and stays `None`.
                      case mismatch: FeatureFlagError.TypeMismatch =>
                        val served = FlagResolution
                          .error(hookCtx.flagKey, hookCtx.defaultValue, ErrorCode.TypeMismatch, mismatch.message)
                        finallyCtxRef.set((stageCtx, hints, Some(served)))
                      case _ => ZIO.unit
                    }) *> probe.at(EvaluationProbe.Point.ErrorHooks) *> runError(stageCtx, err, hints),
                  // A returned resolution can still be *abnormal* execution — it carries an error code (FLAG_NOT_FOUND,
                  // TYPE_MISMATCH, ...) that the Java SDK surfaces as a default value plus a code rather than a throw.
                  // Per spec §4.3.6/§4.4.6 that is the `error` stage's domain, NOT `after`: run `error` for an
                  // error-code resolution and `after` only for a clean one.
                  res =>
                    res.errorCode match {
                      case Some(code) =>
                        probe.at(EvaluationProbe.Point.ErrorHooks) *> runError(
                          stageCtx,
                          Evaluator
                            .errorFromResolution(res.flagKey, code, res.errorMessage, expected = typeName),
                          hints
                        )
                      case None =>
                        // Mirrors the `before` branch: `after` is a UIO, so only a Die is abnormal execution.
                        (probe.at(EvaluationProbe.Point.AfterHooks) *> composedHook.after(stageCtx, res, hints))
                          .catchAllCause { afterCause =>
                            afterCause.dieOption match {
                              case Some(defect) => endWithDefect(afterCause, defect)
                              case None         => ZIO.refailCause(afterCause)
                            }
                          }
                    }
                )
          }
        )
        .onExit { exit =>
          finallyCtxRef.get.flatMap { case (ctx, hints, abnormal) =>
            val details: Option[FlagResolution[_]] = exit.foldExit(_ => abnormal, res => Some(res))
            probe.at(EvaluationProbe.Point.FinallyAfter) *>
              absorbDefect(ctx.flagKey, "finallyAfter")(composedHook.finallyAfter(ctx, details, hints))
          }
        }
    }
  }
}
