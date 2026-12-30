package zio.openfeature.extras

import dev.openfeature.sdk.{EvaluationContext => OFEvaluationContext, FeatureProvider, ProviderEvaluation, Reason}
import java.util.concurrent.{CountDownLatch, TimeUnit}
import scala.concurrent.{BlockContext, CanAwait}
import zio._
import zio.openfeature.FeatureFlagError
import zio.openfeature.internal.ProviderEvaluations

/** Callers on threads of their own, a delegate that holds chosen calls, and the ways to build a `CachingProvider`. */
private[extras] object CachingSpecSupport {

  type BooleanEval = ProviderEvaluation[java.lang.Boolean]

  def trueWith(reason: Reason): BooleanEval = ProviderEvaluations.of(java.lang.Boolean.TRUE, reason.toString)

  def await(condition: => Boolean): Boolean = {
    val deadline = java.lang.System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
    while (!condition && java.lang.System.nanoTime() < deadline) Thread.sleep(5)
    condition
  }

  /** One call on a daemon thread of its own, with what it gave and whether the thread was still interrupted after. */
  final class Caller[A](interruptedFirst: Boolean, body: () => A) {
    @volatile private var outcome: Option[Either[Throwable, A]] = None
    @volatile private var flag: Boolean                         = false

    val thread: Thread = new Thread(() => {
      if (interruptedFirst) Thread.currentThread().interrupt()
      val got =
        try Right(body())
        catch { case t: Throwable => Left(t) }
      flag = Thread.currentThread().isInterrupted
      outcome = Some(got)
    })
    thread.setDaemon(true)
    thread.start()

    def parked: Boolean =
      thread.getState == Thread.State.WAITING || thread.getState == Thread.State.TIMED_WAITING

    /** `None` when the call has not ended after five seconds. */
    def result: Option[Either[Throwable, A]] = {
      thread.join(5000)
      outcome
    }

    def value: Option[A]         = result.flatMap(_.toOption)
    def flagKept: Boolean        = result.isDefined && flag
    def error: Option[Throwable] = result.flatMap(_.left.toOption)
  }

  def call[A](body: => A): Caller[A]            = new Caller(false, () => body)
  def callInterrupted[A](body: => A): Caller[A] = new Caller(true, () => body)

  /** Holds a caller that shared a call between its wake-up and what it does with the answer. */
  final class HoldAfterWait extends BlockContext {
    private val woken = new CountDownLatch(1)
    private val free  = new CountDownLatch(1)

    override def blockOn[T](thunk: => T)(implicit permission: CanAwait): T = {
      val got = thunk
      woken.countDown()
      val _ = free.await(10, TimeUnit.SECONDS)
      got
    }

    def awaitWoken(): Boolean = woken.await(5, TimeUnit.SECONDS)
    def release(): Unit       = free.countDown()

    def around[A](body: => A): A = BlockContext.withBlockContext(this)(body)
  }

  /** The first `held` calls wait to be released. Call `n`, counted from 1, answers `answer(n)`. */
  final class HeldDelegate(held: Int, answer: Int => BooleanEval) extends CachingInvalidationRaceSpec.GatedProvider {
    val entries  = Vector.fill(held)(new CountDownLatch(1))
    val releases = Vector.fill(held)(new CountDownLatch(1))

    def awaitCall(number: Int): Boolean = entries(number - 1).await(5, TimeUnit.SECONDS)
    def release(number: Int): Unit      = releases(number - 1).countDown()
    def releaseAll(): Unit              = releases.foreach(_.countDown())

    override def getBooleanEvaluation(
      key: String,
      default: java.lang.Boolean,
      context: OFEvaluationContext
    ): BooleanEval = {
      val number = calls.incrementAndGet()
      if (number <= held) {
        entries(number - 1).countDown()
        val _ = releases(number - 1).await(10, TimeUnit.SECONDS)
      }
      answer(number)
    }
  }

  type Construction = FeatureProvider => ZIO[Scope, Throwable, CachingProvider]

  private def thrown(e: FeatureFlagError.InvalidConfiguration): Throwable = new IllegalStateException(e.toString)

  /** Every way to build the wrapper: what a caller gets must not depend on it. */
  val constructions: List[(String, Construction)] = {
    val applied: Construction         = d => ZIO.attempt(CachingProvider(d))
    val made: Construction            = d => CachingProvider.make(d).mapError(thrown)
    val uninterruptible: Construction = d => CachingProvider.make(d).uninterruptible.mapError(thrown)
    val scoped: Construction          = d => CachingProvider.scoped(d).mapError(thrown)
    List("apply" -> applied, "make" -> made, "make(...).uninterruptible" -> uninterruptible, "scoped" -> scoped)
  }
}
