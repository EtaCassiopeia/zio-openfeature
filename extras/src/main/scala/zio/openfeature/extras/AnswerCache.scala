package zio.openfeature.extras

import dev.openfeature.sdk.ProviderEvaluation
import zio._
import zio.openfeature.internal.ProviderCalls
import java.util.concurrent.CompletableFuture

/** What identifies an evaluation: the flag key, the evaluation type and a fingerprint of the evaluation context. A
  * string fingerprint instead of a hash, to avoid collisions that could serve one user's answer to another. A key holds
  * neither the context nor the call to the provider, so that keeping one does not keep them.
  */
final private[extras] case class CacheKey(flagKey: String, flagType: String, contextFingerprint: String)

/** The answers `CachingProvider` keeps, with one provider call per key shared by the callers that arrive during it.
  *
  * At most `maxEntries` entries, pending or kept, the least recently read dropped first. A kept answer is served for
  * `ttl`, measured with `clock`'s `nanoTime`. A failure and an answer that must not be kept leave no entry behind, and
  * an entry that was dropped is never put back. The lock is never held during a provider call or a wait.
  */
final private[extras] class AnswerCache(maxEntries: Int, ttl: Duration, clock: Clock) {
  import AnswerCache._

  final private class Entry {
    val answer                 = new CompletableFuture[Answer]
    @volatile var keptAt: Long = 0L // set before `answer` is completed, read only after
  }

  // The age of an entry is a difference of two readings, so only the ttl itself has to fit a Long of nanoseconds.
  private val ttlNanos = ttl.min(Duration.Infinity).toNanos
  private val entries  = new java.util.LinkedHashMap[CacheKey, Entry](16, 0.75f, true)
  private var hits     = 0L
  private var misses   = 0L

  /** The answer for `key`: the kept one, the one a running call gives, or else the result of `call`, made on this
    * thread. A `VirtualMachineError` that `call` throws is thrown on.
    */
  def get(key: CacheKey)(call: => ProviderEvaluation[Any]): Found = {
    val now   = nanos()
    val mine  = new Entry
    val entry = entries.synchronized {
      val held = entries.get(key)
      if (held != null && !expired(held, now)) {
        hits += 1
        held
      } else {
        misses += 1
        val _ = entries.put(key, mine)
        if (entries.size > maxEntries) {
          val eldest = entries.entrySet.iterator
          val _      = eldest.next()
          eldest.remove()
        }
        mine
      }
    }
    if (entry eq mine) Called(run(key, mine, call)) else await(entry)
  }

  def clear(): Unit = entries.synchronized(entries.clear())

  /** For the specs: whether an entry, pending or kept, is held for `key`, and the counts. */
  def stats(key: CacheKey): Stats =
    entries.synchronized(Stats(entries.containsKey(key), entries.size, hits, misses))

  private def run(key: CacheKey, entry: Entry, call: => ProviderEvaluation[Any]): Answer = {
    // A bad answer is dropped before the callers waiting for it are answered, so it is never read from the cache. Only
    // this call's own entry is dropped: the key may hold a later caller's by now.
    def finish(answer: Answer): Unit = {
      if (isKept(answer)) entry.keptAt = nanos()
      else {
        val _ = entries.synchronized(entries.remove(key, entry))
      }
      val _ = entry.answer.complete(answer)
    }
    try {
      val answer = attempt(call)
      finish(answer)
      answer
    } catch {
      // Whatever got past `attempt`, or the clock threw: the callers waiting must still be answered.
      case t: Throwable =>
        finish(Left(t))
        throw t
    }
  }

  // An answer that is already there is returned whatever the thread's interrupt flag says: nothing has to wait.
  private def await(entry: Entry): Found =
    try Shared(if (entry.answer.isDone) entry.answer.get() else scala.concurrent.blocking(entry.answer.get()))
    catch {
      case _: InterruptedException =>
        Thread.currentThread().interrupt()
        Interrupted
    }

  private def expired(entry: Entry, now: Long): Boolean = entry.answer.isDone && now - entry.keptAt > ttlNanos

  private def nanos(): Long = Unsafe.unsafe(implicit u => clock.unsafe.nanoTime())
}

private[extras] object AnswerCache {

  /** What a provider call gave: its evaluation, or what it threw. */
  type Answer = Either[Throwable, ProviderEvaluation[Any]]

  /** How [[AnswerCache.get]] came by its answer. */
  sealed trait Found

  /** This caller made the call. */
  final case class Called(answer: Answer) extends Found

  /** Another caller's call, running or kept. */
  final case class Shared(answer: Answer) extends Found

  /** This caller's thread was interrupted while it waited for another caller's call. */
  case object Interrupted extends Found

  final case class Stats(held: Boolean, size: Int, hits: Long, misses: Long)

  private val DefaultReason: String = dev.openfeature.sdk.Reason.DEFAULT.toString

  /** Thrown, or answered with an error code: never kept, and never handed to a caller that did not produce it. */
  def isFailure(answer: Answer): Boolean = answer match {
    case Right(r) => r == null || r.getErrorCode != null
    case Left(_)  => true
  }

  /** Neither a failure nor a `DEFAULT` answer, which echoes a default value the key does not capture. */
  def isKept(answer: Answer): Boolean = answer match {
    case Right(r) => !isFailure(answer) && r.getReason != DefaultReason
    case Left(_)  => false
  }

  /** Makes `call` on this thread, past the cache. A `VirtualMachineError` other than a `StackOverflowError` is not
    * caught.
    */
  def attempt(call: => ProviderEvaluation[Any]): Answer =
    try Right(ProviderCalls.guard(call))
    catch {
      case e: VirtualMachineError => throw e
      case t: Throwable           => Left(t)
    }
}
