package dev.openfeature.sdk

import dev.openfeature.sdk.exceptions.FlagNotFoundError
import dev.openfeature.sdk.multiprovider.MultiProvider

import scala.collection.mutable

/** Evaluates long flags on the chain and records each step on the thread that evaluates.
  *
  * An evaluation has one name, which is its flag key, the domain of its client and the hint `caller`: whatever a member
  * or a hook gets to see says whose evaluation it belongs to. Every record tells whose client metadata the chain keeps
  * for the thread at that moment.
  */
final private[sdk] class ChainEvaluations(trace: ChainTrace, chain: EventProvider, fields: ChainFields):
  import ChainEvaluations.*

  // The evaluations in progress on the current thread, innermost first: a member may start one from its getter.
  private val current = ThreadLocal.withInitial[List[Evaluation]](() => Nil)

  private lazy val api =
    val isolated = OpenFeatureAPI.createIsolated()
    isolated.setProviderAndWait(Registered)
    isolated

  private def record(point: String, evaluation: String, more: (String, Any)*): Unit =
    trace.record(point, evaluation, more :+ "captured" -> fields.captured*)

  /** Evaluates the flag `name` through an SDK client, as the library's users do. */
  def throughClient(name: String): Unit =
    val options = FlagEvaluationOptions.builder().hookHints(java.util.Map.of(Caller, name)).build()
    evaluating(new Evaluation(name, isDirect = false), "EvalFinally") {
      api.getClient(name).getLongDetails(name, 0L, new ImmutableContext(), options)
    }

  /** Calls the chain's getter with no client around it, so none of its hooks run. */
  def direct(name: String): Unit =
    evaluating(new Evaluation(name, isDirect = true), "EvalReturn") {
      try answer(name, 0L, new ImmutableContext())
      catch case _: RuntimeException => () // the result says so
    }

  private def evaluating(evaluation: Evaluation, end: String)(call: => Any): Unit =
    current.set(evaluation :: current.get())
    try call: Unit
    finally current.set(current.get().tail)
    val at = evaluation.answers.indexWhere(_ eq evaluation.result) + 1 // the member whose own answer it is, or none
    record(end, evaluation.name, "result" -> shown(evaluation.result), "at" -> at)

  /** The chain's answer to the innermost evaluation. */
  private def answer(key: String, default: java.lang.Long, ctx: EvaluationContext): ProviderEvaluation[java.lang.Long] =
    outcomeOf(chain.getLongEvaluation(key, default, ctx))(current.get().head.result = _)

  /** A strategy begins with the first member's name (`FirstMatchStrategy.java:44`), right after the chain has read what
    * was captured for the thread (:280-282).
    */
  def strategyRuns(): Unit = current.get().headOption.filterNot(_.isRead).foreach { evaluation =>
    evaluation.isRead = true
    if evaluation.isDirect then record("EvalDirect", evaluation.name, "thread" -> Thread.currentThread().getName)
    else record("EvalRead", evaluation.name)
  }

  /** Runs a member's getter for the evaluation `name`. */
  def asked(member: Int, name: String)(
    getter: => ProviderEvaluation[java.lang.Long]
  ): ProviderEvaluation[java.lang.Long] =
    record("EvalAsk", name, "member" -> member, "meta" -> seen.get())
    outcomeOf(getter) { outcome =>
      current.get().head.answers += outcome
      record("EvalAnswer", name, "answer" -> shownAnswer(outcome))
    }

  /** What a member's own hook sees of the caller: the client's metadata and the hints. */
  private val seen = new ThreadLocal[String]

  val memberHooks: java.util.List[Hook[?]] = java.util.List.of(new Hook[Object]:
    override def before(ctx: HookContext[Object], hints: java.util.Map[String, Object]) =
      val domain = ctx.getClientMetadata.getDomain
      seen.set(
        if domain == MultiProvider.getNAME && hints.isEmpty then "fallback"
        else if hints.get(Caller) == domain then domain
        else s"$domain, hints of ${hints.get(Caller)}"
      )
      java.util.Optional.empty())

  /** Is registered with the SDK in the chain's place, and passes everything on. The SDK would attach to the chain where
    * the recorder is attached, and initialize it on its own.
    */
  private object Registered extends FeatureProvider:
    @scala.annotation.nowarn("msg=deprecated")
    override def getMetadata: Metadata                     = () => "chain"
    override def getProviderHooks: java.util.List[Hook[?]] = chain.getProviderHooks

    override def getLongEvaluation(key: String, default: java.lang.Long, ctx: EvaluationContext) =
      record("EvalCapture", key, "thread" -> Thread.currentThread().getName) // the chain's hook ran just before
      answer(key, default, ctx)

    override def getBooleanEvaluation(key: String, default: java.lang.Boolean, ctx: EvaluationContext) =
      chain.getBooleanEvaluation(key, default, ctx)
    override def getStringEvaluation(key: String, default: String, ctx: EvaluationContext) =
      chain.getStringEvaluation(key, default, ctx)
    override def getIntegerEvaluation(key: String, default: java.lang.Integer, ctx: EvaluationContext) =
      chain.getIntegerEvaluation(key, default, ctx)
    override def getDoubleEvaluation(key: String, default: java.lang.Double, ctx: EvaluationContext) =
      chain.getDoubleEvaluation(key, default, ctx)
    override def getObjectEvaluation(key: String, default: Value, ctx: EvaluationContext) =
      chain.getObjectEvaluation(key, default, ctx)
  end Registered
end ChainEvaluations

private object ChainEvaluations:
  /** The hint that names the evaluation. */
  private val Caller = "caller"

  /** What a getter returned or threw. */
  private type Outcome = ProviderEvaluation[java.lang.Long] | RuntimeException

  final private class Evaluation(val name: String, val isDirect: Boolean):
    var isRead          = false
    val answers         = mutable.ArrayBuffer.empty[Outcome] // by position
    var result: Outcome = new IllegalStateException("the chain was not asked")

  /** Runs `getter` and shows its outcome to `use` before it returns or throws. */
  private def outcomeOf(getter: => ProviderEvaluation[java.lang.Long])(
    use: Outcome => Unit
  ): ProviderEvaluation[java.lang.Long] =
    val outcome: Outcome =
      try getter
      catch case e: RuntimeException => e
    use(outcome)
    outcome match
      case e: RuntimeException                   => throw e
      case r: ProviderEvaluation[java.lang.Long] => r

  private def shown(outcome: Outcome): String = outcome match
    case _: RuntimeException                   => "thrown"
    case r: ProviderEvaluation[java.lang.Long] =>
      r.getErrorCode match
        case null                     => "value"
        case ErrorCode.FLAG_NOT_FOUND => "notFound"
        case ErrorCode.GENERAL        => "general"
        case _                        => "error"

  private def shownAnswer(outcome: Outcome): String = outcome match
    case _: FlagNotFoundError => "notFoundThrown"
    case other                => shown(other)
end ChainEvaluations
