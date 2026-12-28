package zio.openfeature.testkit

import zio._
import zio.openfeature.FeatureFlags
import zio.openfeature.testsupport.Quiescence
import zio.test._
import dev.openfeature.sdk.{EvaluationContext => OFEvaluationContext, FeatureProvider, ImmutableContext}

/** A chain of one forwards the `FeatureProvider` surface to its member, checked by calling each method, so a method the
  * SDK adds as an interface default is caught once it has an `Op`. `Initialize` is checked apart: a chain calls its
  * members with the two-argument overload, whichever of its own was called.
  */
object ChainDelegationSpec extends ZIOSpecDefault {

  // Answered by the chain itself.
  private val handled: Set[Op] = Set(Op.GetMetadata, Op.GetProviderHooks, Op.GetState)

  private def chainOf(member: FeatureProvider): FeatureProvider =
    FeatureFlags.multiProvider(List(member))

  private val context: OFEvaluationContext = new ImmutableContext("chain-targeting-key")

  /** The arguments the member's `initialize` received when `call` initialized a chain around it. */
  private def initialized(call: FeatureProvider => Unit): Task[Chunk[Chunk[Any]]] =
    ZIO.scoped {
      for {
        member <- FaultyProvider.scoped()
        chain  <- ZIO.acquireRelease(ZIO.attempt(chainOf(member)))(c => ZIO.attemptBlocking(c.shutdown()).orDie)
        _      <- ZIO.attemptBlocking(call(chain))
        calls  <- member.calls(Op.Initialize)
      } yield calls.map(_.arguments)
    }

  def spec = suite("chain delegation")(
    suite("every op but Initialize")(
      Op.values
        .filterNot(_ == Op.Initialize)
        .map { op =>
          test(s"a chain forwards or answers $op") {
            WrapperLaws
              .violations("chain", chainOf(_), op, handled.contains(op))
              .map(found => assert(found)(Assertion.isEmpty))
          }
        }
    ),
    test("initialize(ctx, domain) reaches the member with the context and the domain") {
      initialized(_.initialize(context, "d")).map(calls => assertTrue(calls == Chunk(Chunk[Any](context, "d"))))
    },
    test("initialize(ctx) reaches the member with the context and no domain") {
      initialized(_.initialize(context)).map(calls => assertTrue(calls == Chunk(Chunk[Any](context, null))))
    }
  ) @@ TestAspect.withLiveClock @@ TestAspect.timeout(60.seconds) @@ Quiescence.aspect
}
