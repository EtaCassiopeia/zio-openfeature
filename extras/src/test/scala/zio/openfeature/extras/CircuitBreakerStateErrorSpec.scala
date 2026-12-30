package zio.openfeature.extras

import dev.openfeature.sdk.{ImmutableContext, ProviderState}
import zio._
import zio.test._

/** An `Error` from the provider's `getState()` counts like an exception from it: the circuit opens, and no read throws
  * the error at the application.
  */
object CircuitBreakerStateErrorSpec extends ZIOSpecDefault {

  final private class Delegate(error: () => Error) extends CachingInvalidationRaceSpec.GatedProvider {
    @scala.annotation.nowarn("msg=deprecated")
    override def getState: ProviderState = throw error()
  }

  private val ctx = new ImmutableContext("user-1")

  private def errorOf(call: => Any): Option[Error] =
    try { val _ = call; None }
    catch {
      case e: Error     => Some(e)
      case _: Exception => None
    }

  private def absorbed(name: String)(error: () => Error) =
    suite(name)(
      test("a read") {
        ZIO
          .attemptBlocking {
            val breaker = CircuitBreakerProvider(new Delegate(error))
            val thrown  = errorOf(breaker.getBooleanEvaluation("flag", false, ctx))
            (thrown, breaker.breaker.isClosed)
          }
          .map { case (thrown, closed) => assertTrue(thrown.isEmpty, !closed) }
      },
      test("the breaker's own getState") {
        ZIO
          .attemptBlocking {
            var state  = Option.empty[ProviderState]
            val thrown = errorOf { state = Some(CircuitBreakerProvider(new Delegate(error)).getState) }
            (thrown, state)
          }
          .map { case (thrown, state) => assertTrue(thrown.isEmpty, state.contains(ProviderState.ERROR)) }
      }
    )

  def spec = suite("CircuitBreakerStateErrorSpec")(
    absorbed("NoClassDefFoundError")(() => new NoClassDefFoundError("missing")),
    absorbed("StackOverflowError")(() => new StackOverflowError)
  )
}
