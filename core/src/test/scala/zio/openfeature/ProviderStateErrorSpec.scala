package zio.openfeature

import zio.openfeature.internal.{ManagedProvider, ProviderEvaluations}

import dev.openfeature.sdk.{
  EvaluationContext => OFEvaluationContext,
  EventProvider,
  ImmutableContext,
  Metadata,
  OpenFeatureAPI,
  ProviderState,
  Value
}
import zio._
import zio.test._

// ZIO exits the JVM on a VirtualMachineError reaching a fiber, so a StackOverflowError that got through would end the
// test run rather than fail a test.
object ProviderStateErrorSpec extends ZIOSpecDefault {

  /** Initializes and evaluates, and throws `error` from `getState()`. */
  final private class BrokenState(error: Error) extends EventProvider {
    @scala.annotation.nowarn("msg=deprecated")
    override def getMetadata: Metadata = new Metadata { override def getName: String = "broken-state" }
    @scala.annotation.nowarn("msg=deprecated")
    override def getState: ProviderState                                                       = throw error
    override def getBooleanEvaluation(k: String, d: java.lang.Boolean, c: OFEvaluationContext) =
      ProviderEvaluations.of[java.lang.Boolean](d, "STATIC")
    override def getStringEvaluation(k: String, d: String, c: OFEvaluationContext) = ProviderEvaluations.of(d, "STATIC")
    override def getIntegerEvaluation(k: String, d: java.lang.Integer, c: OFEvaluationContext) =
      ProviderEvaluations.of(d, "STATIC")
    override def getDoubleEvaluation(k: String, d: java.lang.Double, c: OFEvaluationContext) =
      ProviderEvaluations.of(d, "STATIC")
    override def getObjectEvaluation(k: String, d: Value, c: OFEvaluationContext) = ProviderEvaluations.of(d, "STATIC")
  }

  /** Reads `READY`: the delegate a switch starts from. */
  private def healthy: EventProvider = new EventProvider {
    @scala.annotation.nowarn("msg=deprecated")
    override def getMetadata: Metadata = new Metadata { override def getName: String = "healthy" }
    override def getBooleanEvaluation(k: String, d: java.lang.Boolean, c: OFEvaluationContext) =
      ProviderEvaluations.of[java.lang.Boolean](d, "STATIC")
    override def getStringEvaluation(k: String, d: String, c: OFEvaluationContext) = ProviderEvaluations.of(d, "STATIC")
    override def getIntegerEvaluation(k: String, d: java.lang.Integer, c: OFEvaluationContext) =
      ProviderEvaluations.of(d, "STATIC")
    override def getDoubleEvaluation(k: String, d: java.lang.Double, c: OFEvaluationContext) =
      ProviderEvaluations.of(d, "STATIC")
    override def getObjectEvaluation(k: String, d: Value, c: OFEvaluationContext) = ProviderEvaluations.of(d, "STATIC")
  }

  private def build(provider: EventProvider) =
    FeatureFlags.build(
      provider,
      domain = Some(s"broken-state-${java.util.UUID.randomUUID()}"),
      version = None,
      initialHooks = Nil,
      statusRef = None,
      addShutdownFinalizer = true,
      apiOverride = Some(OpenFeatureAPI.createIsolated()),
      initTimeout = 2.seconds
    )

  private def stateError(name: String)(error: () => Error) =
    suite(name)(
      test("a synchronous build fails with that error, not as a defect") {
        val thrown = error()
        ZIO.scoped(build(new BrokenState(thrown)).exit).map { exit =>
          assertTrue(
            exit.causeOption.exists(!_.isDie),
            exit.causeOption.flatMap(_.failureOption).exists(_ eq thrown)
          )
        }
      },
      test("a switch to a provider whose getState() throws it still switches") {
        val first  = healthy
        val next   = new BrokenState(error())
        val switch = ManagedProvider.switchable(first)
        for {
          _        <- ZIO.attemptBlocking(switch.initialize(new ImmutableContext()))
          switched <- ZIO.attempt(switch.switchTo(next))
          _        <- ZIO.attemptBlocking(switch.shutdown())
        } yield assertTrue(switched.replaced eq first, switch.delegate eq next, switched.announced.isEmpty)
      }
    )

  def spec = suite("ProviderStateErrorSpec")(
    stateError("NoClassDefFoundError")(() => new NoClassDefFoundError("missing")),
    stateError("StackOverflowError")(() => new StackOverflowError)
  ) @@ TestAspect.withLiveClock @@ TestAspect.timeout(1.minute)
}
