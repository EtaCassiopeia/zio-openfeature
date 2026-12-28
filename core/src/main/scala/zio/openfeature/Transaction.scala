package zio.openfeature

import java.time.Instant
import scala.collection.immutable.ListMap
import zio._
import zio.openfeature.internal.{Codecs, Evaluator}

final case class FlagEvaluation[+A](
  key: String,
  value: A,
  resolution: FlagResolution[A],
  wasOverridden: Boolean,
  timestamp: Instant
) {
  def wasEvaluated: Boolean = !wasOverridden
}

object FlagEvaluation {
  def evaluated[A](key: String, resolution: FlagResolution[A]): UIO[FlagEvaluation[A]] =
    Clock.instant.map { now =>
      FlagEvaluation(key, resolution.value, resolution, wasOverridden = false, now)
    }

  def overridden[A](key: String, value: A): UIO[FlagEvaluation[A]] =
    Clock.instant.map { now =>
      FlagEvaluation(
        key = key,
        value = value,
        resolution = FlagResolution.cached(key, value),
        wasOverridden = true,
        timestamp = now
      )
    }
}

final case class TransactionResult[+A](
  result: A,
  evaluatedFlags: Map[String, FlagEvaluation[_]],
  overriddenFlags: Set[String]
) {
  def allFlagKeys: Set[String] = evaluatedFlags.keySet

  def providerEvaluatedKeys: Set[String] = evaluatedFlags.keySet -- overriddenFlags

  def flagCount: Int = evaluatedFlags.size

  def overrideCount: Int = overriddenFlags.size

  def getEvaluation(key: String): Option[FlagEvaluation[_]] = evaluatedFlags.get(key)

  def wasEvaluated(key: String): Boolean = evaluatedFlags.contains(key)

  def wasOverridden(key: String): Boolean = overriddenFlags.contains(key)

  def map[B](f: A => B): TransactionResult[B] =
    copy(result = f(result))

  def toValueMap: Map[String, Any] =
    evaluatedFlags.view.mapValues(_.value).toMap
}

object TransactionResult {
  def empty[A](result: A): TransactionResult[A] =
    TransactionResult(result, Map.empty, Set.empty)
}

final private[openfeature] case class TransactionState(
  overrides: Map[String, Any],
  evaluated: Ref[TransactionState.Recorded],
  context: EvaluationContext,
  cacheEvaluations: Boolean
) {

  /** Stores the evaluation together with `encode(evaluation.value)` — the value the provider would carry — so that a
    * re-read can run it back through `decode` exactly as it would a provider answer. Computed here, not by the caller,
    * so the cache cannot be handed a domain value by mistake.
    *
    * A key holds one entry per resolver group, and the first one recorded for a group wins: a servable entry is never
    * replaced, and an error-coded answer is not added next to one. Returns the servable entries held before this call,
    * so that a read which lost the race can be served the one already there. Once closed it stores nothing and returns
    * `Nil`, so the caller serves its own answer.
    */
  def record[A](evaluation: FlagEvaluation[A])(implicit flagType: FlagType[A]): UIO[List[TransactionState.Cached]] = {
    // Encoded outside the `modify` closure: it may re-run its function on a lost CAS, and `encode` is user code.
    val wire  = Codecs.encode(flagType, evaluation.value).fold[Any](TransactionState.Unencodable(_), identity)
    val entry = TransactionState.Cached(evaluation, wire)
    val group = Evaluator.resolverGroup(flagType.wire)
    evaluated.modify { recorded =>
      if (!recorded.open) (Nil, recorded)
      else {
        // Nothing is held against an override, which is always the latest read.
        val held =
          if (evaluation.wasOverridden) ListMap.empty[WireType, TransactionState.Cached]
          else servableEntries(recorded.entries, evaluation.key)
        val keep = held.contains(group) || (held.nonEmpty && evaluation.resolution.errorCode.isDefined)
        val next =
          if (keep) recorded
          else recorded.copy(entries = recorded.entries + (evaluation.key -> (held + (group -> entry))))
        (held.values.toList, next)
      }
    }
  }

  /** Ends the transaction: from here on nothing is recorded or served from the cache, and the entries no longer change.
    */
  def close: UIO[Unit] = evaluated.update(_.copy(open = false))

  def isOpen: UIO[Boolean] = evaluated.get.map(_.open)

  def getOverride(key: String): Option[Any] =
    overrides.get(key)

  /** The usable cache hits for a key, in recording order. An error-CODED evaluation is RECORDED (so `TransactionResult`
    * still shows the key was asked for and how it failed) but never SERVED: a cache hit is reported as a clean `CACHED`
    * value with no error code, so serving one would turn a `FlagNotFound` on the first read into a successful default
    * on the second. The next read goes back to the provider, exactly as a read outside a transaction would. The
    * predicate is `errorCode`, exactly the condition the typed tier fails on — a `reason = Error` resolution WITHOUT a
    * code is served as a success there and stays cacheable here.
    */
  def getCachedEvaluation(key: String): UIO[List[TransactionState.Cached]] =
    evaluated.get.map { recorded =>
      if (recorded.open) servableEntries(recorded.entries, key).values.toList else Nil
    }

  private def servableEntries(
    entries: Map[String, ListMap[WireType, TransactionState.Cached]],
    key: String
  ): ListMap[WireType, TransactionState.Cached] = {
    val held = entries.getOrElse(key, ListMap.empty[WireType, TransactionState.Cached])
    held.filter { case (_, c) => cacheEvaluations && c.evaluation.resolution.errorCode.isEmpty }
  }

  /** One evaluation per key: the first recorded one without an error code, or the latest where there is none. */
  def getEvaluations: UIO[Map[String, FlagEvaluation[_]]] =
    evaluated.get.map(recorded => onePerKey(recorded.entries))

  /** [[getEvaluations]] while the transaction is open, `None` once it has ended, from one read. */
  def openEvaluations: UIO[Option[Map[String, FlagEvaluation[_]]]] =
    evaluated.get.map(recorded => if (recorded.open) Some(onePerKey(recorded.entries)) else None)

  private def onePerKey(
    entries: Map[String, ListMap[WireType, TransactionState.Cached]]
  ): Map[String, FlagEvaluation[_]] =
    entries.map { case (k, held) => k -> held.values.head.evaluation }

  def toResult[A](result: A): UIO[TransactionResult[A]] =
    getEvaluations.map { evals =>
      TransactionResult(
        result = result,
        evaluatedFlags = evals,
        overriddenFlags = evals.filter(_._2.wasOverridden).keySet
      )
    }
}

private[openfeature] object TransactionState {

  /** A recorded evaluation plus the WIRE form of its value. The evaluation carries the domain value (what callers see
    * in `TransactionResult`); the wire form is what a same-key re-read decodes, because `FlagType.decode` is wire →
    * domain and feeding it the domain value only works for the built-ins, where the two coincide.
    */
  final case class Cached(evaluation: FlagEvaluation[_], wire: Any)

  /** What the transaction has recorded, and whether its block is still running. One value, so that a record and the
    * close are ordered: a read is either in the entries the result is built from or not recorded at all.
    */
  final case class Recorded(entries: Map[String, ListMap[WireType, Cached]], open: Boolean)

  /** Stands in for the wire form of a value whose `encode` threw: the evaluation is recorded, and never served from the
    * cache.
    */
  final case class Unencodable(reason: String)

  def make(
    overrides: Map[String, Any],
    context: EvaluationContext,
    cacheEvaluations: Boolean = true
  ): UIO[TransactionState] =
    Ref.make(Recorded(Map.empty, open = true)).map { evaluated =>
      TransactionState(overrides, evaluated, context, cacheEvaluations)
    }
}
