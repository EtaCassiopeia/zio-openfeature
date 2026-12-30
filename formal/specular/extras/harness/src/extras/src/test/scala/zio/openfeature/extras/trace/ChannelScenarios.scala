package zio.openfeature.extras

package trace {

  import dev.openfeature.sdk.{ProviderEventDetails, RecordingEmitter, SdkInternals}
  import java.util.concurrent.{ConcurrentHashMap, CountDownLatch}
  import java.util.concurrent.atomic.AtomicBoolean
  import zio.test._
  import Recording.now

  /** Two `DelegateEventChannel`s, `x` and `y`, over one delegate that emits. The class itself is not instrumented: its
    * calls are recorded by who makes them and by the delegate.
    */
  final class ChannelWorld(val recording: Recording) extends Driver {
    val emitter = new RecordingEmitter

    /** Which channel's callback got the event of that id. */
    private val got = new ConcurrentHashMap[String, String]()

    private val channels = List("x", "y").map(name => name -> channel(name)).toMap

    private def channel(name: String) = new DelegateEventChannel(
      emitter,
      (_, details) => {
        val t = now()
        got.put(details.getMessage, name)
        recording.put(details.getMessage, "CallbackStart", t, t, "ch" -> name)
      }
    )

    private def call(name: String)(body: Work => Unit): Unit = {
      val work = new Work(recording, recording.fresh("call"), Role.Call, name)
      Work.on(Some(work))(body(work))
    }

    def attach(name: String): Unit = call(name) { work =>
      val took =
        try { channels(name).attach(); true }
        catch { case _: IllegalStateException => false }
      if (!work.reachedDelegate) work.put("AttachTake", work.began, now(), "ch" -> name, "result" -> "noop")
      else if (took)
        work.since("AttachMark", "ch" -> name, "flag" -> true) // what set(true) leaves; the look below reads it
      val a    = now()
      val flag = attached(name)
      work.put("SawFlag", a, now(), "ch" -> name, "flag" -> flag)
    }

    def detach(name: String): Unit = call(name) { work =>
      channels(name).detach()
      if (!work.reachedDelegate) work.put("DetachClear", work.began, now(), "ch" -> name, "was" -> false)
      work.since("DetachReturn", "ch" -> name)
    }

    private def attached(name: String): Boolean =
      SdkInternals.field[AtomicBoolean](channels(name), classOf[DelegateEventChannel], "attached").get

    /** An event of the delegate's. The result waits until it is delivered or dropped, and then records whose it was. */
    def emit(id: String): () => Unit = {
      val details   = ProviderEventDetails.builder().message(id).build()
      val a         = now()
      val delivered = emitter.emitProviderConfigurationChanged(details)
      val b         = now()
      () => {
        delivered.await()
        recording.put(id, "EmitRead", a, b, "to" -> got.getOrDefault(id, "none"))
      }
    }

    def look(): Unit = {
      probe("SawAttachment")(emitter.holder)(h => Seq("holder" -> h))
      channels.keys.toList.sorted.foreach(name => probe("SawFlag")(attached(name))(f => Seq("ch" -> name, "flag" -> f)))
    }

    def owner: String = emitter.holder

    val config: Seq[(String, Any)] = Seq("component" -> "channel")

    recording.whenWritten(emitter.shutdown()) // the threads that deliver its events
  }

  object ChannelScenarios {

    val all: Spec[Any, Throwable] = suite("DelegateEventChannel")(
      suite("free running")(((1 to 6).map(race) ++ (1 to 2).map(contended)): _*),
      oneWins,
      attachedAgain,
      eventOutlivesDetach
    )

    private def results(run: Recording)   = run.records.filter(_.event == "AttachTake").map(_("result"))
    private def receivers(run: Recording) = run.records.filter(_.event == "EmitRead").map(_("to"))

    /** Both channels attach and detach while the delegate emits. `x` has a thread for each, so its own calls overlap.
      */
    private def race(n: Int) = Scenario(s"channel-race-$n") { run =>
      val w = new ChannelWorld(run)
      import w._
      together(
        () => { attach("x"); attach("x") },
        () => detach("x"),
        () => { attach("y"); detach("y") },
        () => { val sent = List("m1", "m2", "m3").map(emit); sent.foreach(_()) }
      )
      look()
      emit("m4")()
      config
    }

    /** All at once and nothing before or after it: both channels attach while the delegate emits, and in the second run
      * one of them detaches too.
      */
    private def contended(n: Int) = Scenario.busiest(s"channel-contended-$n", rounds = 6000) { run =>
      val w = new ChannelWorld(run)
      import w._
      val always =
        List(() => attach("x"), () => attach("y"), () => emit("m1")(), () => emit("m2")(), () => emit("m3")())
      together((if (n == 1) always else always :+ (() => detach("x"))): _*)
      need("one attach() was refused")(results(run).contains("refused"))
      config
    }

    /** Two channels attach at once: one wins. The loser's `detach()` does not touch the winner's attachment, and when
      * the winner lets go the loser can have it.
      */
    private def oneWins = Scenario("channel-one-wins") { run =>
      val w = new ChannelWorld(run)
      import w._
      together(() => attach("x"), () => attach("y"))
      val winner = owner
      val loser  = if (winner == "x") "y" else "x"
      need("one attach() took the delegate and the other was refused")(results(run).toSet == Set("took", "refused"))
      emit("m1")()
      together(() => detach(loser), () => { emit("m2")(); attach(winner) })
      emit("m3")()
      look()
      detach(winner)
      attach(loser)
      emit("m4")()
      look()
      need("three events went to the winner and one to the loser")(
        receivers(run) == List(winner, winner, winner, loser)
      )
      config
    }

    /** One channel attaches, detaches and attaches again. What the delegate emits in between is dropped. */
    private def attachedAgain = Scenario("channel-attached-again") { run =>
      val w = new ChannelWorld(run)
      import w._
      emit("m1")()
      attach("x")
      attach("x")
      emit("m2")()
      detach("x")
      emit("m3")()
      detach("x")
      attach("x")
      emit("m4")()
      look()
      need("two events were delivered and two dropped")(receivers(run) == List("none", "x", "none", "x"))
      need("the second attach() did nothing")(results(run) == List("took", "noop", "took"))
      config
    }

    /** D-12: the delegate has emitted, and `detach()` returns before the emitter's thread gets to the callback. */
    private def eventOutlivesDetach = Scenario("channel-event-outlives-detach") { run =>
      val w = new ChannelWorld(run)
      import w._
      val entered, go = new CountDownLatch(1)
      attach("x")
      emitter.holdEvents(entered, go)
      val delivered = emit("m1")
      await("the event is on the emitter's thread")(entered)
      detach("x")
      go.countDown()
      delivered()
      look()
      need("onEvent began after detach() had returned")(
        run.of("m1").last.start > run.records.filter(_.event == "DetachReturn").last.end
      )
      config
    }
  }
}
