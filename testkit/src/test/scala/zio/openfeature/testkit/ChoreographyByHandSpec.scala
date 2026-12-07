package zio.openfeature.testkit

import zio.test._
import zio.openfeature.testkit.Choreography._

/** A choreography written by hand rather than from a model behaviour: the worked example in `docs/development.md`,
  * "Probe choreographies", which includes it.
  */
object ChoreographyByHandSpec extends ZIOSpecDefault {

  def spec = suite("ChoreographyByHandSpec")(
    // --8<-- [start:by-hand]
    test("a STALE from the replaced provider while the swap waits to bind leaves the swap to end Ready") {
      val script = Script(
        name = "stale-from-the-replaced-provider",
        invariant = None,
        expect = Some(Expect("Ready", "p1")),
        holds = List(Hold("SwapBind"), Hold("SdkBind"), Hold("SwapDone"), Hold("DeliverEvent", provider = Some("p0"))),
        steps = List(
          Step.Drive(Input.SetProvider("p1")),
          Step.Await("SwapBind", None),
          Step.Drive(Input.Emit("p0", "STALE")),
          Step.Release("DeliverEvent", Some("p0")),
          Step.Settle,
          Step.Release("SwapBind", None),
          Step.Await("SdkBind", None),
          Step.Drive(Input.InitReturns("p1")),
          Step.Release("SdkBind", None),
          Step.Release("SwapDone", None),
          Step.Settle
        )
      )
      ChoreographyReplaySpec.replay(script).map(found => assertTrue(found.isEmpty))
    }
    // --8<-- [end:by-hand]
  ) @@ TestAspect.withLiveClock
}
