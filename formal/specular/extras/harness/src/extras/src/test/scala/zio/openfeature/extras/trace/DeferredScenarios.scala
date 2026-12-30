package zio.openfeature.extras.trace

import dev.openfeature.sdk.{BooleanHook, EvaluationContext, HookContext, NoOpProvider}
import java.util.Optional
import java.util.concurrent.CountDownLatch
import zio.test._

/** `DeferredProvider` under the SDK, and called directly. */
object DeferredScenarios {

  val all: Spec[Any, Throwable] = suite("DeferredProvider")(
    suite("free running")(((1 to 4).map(handOver) ++ (1 to 6).map(claims) ++ (1 to 3).map(contended)): _*),
    suite("a second start (Scenario 3)")(
      secondRegistration("start-returns", Starts.Returns),
      secondRegistration("start-fails", Starts.Throws),
      lateRegistration,
      lateDomain("deferred-late-domain", Starts.Returns, Stops.Returns, left = "READY"),
      lateDomain("deferred-late-domain-start-failed", Starts.Throws, Stops.Throws, left = "ERROR"),
      directCalls
    ),
    suite("shutdown() at every step of a start (Scenario 4)")(
      shutdownFirst,
      shutdownDuringConstruct("deferred-shutdown-during-construct", Starts.Returns, constructFails = false),
      shutdownDuringConstruct("deferred-shutdown-during-construct-start-fails", Starts.Throws, constructFails = false),
      shutdownDuringConstruct(
        "deferred-shutdown-during-construct-construct-fails",
        Starts.Returns,
        constructFails = true
      ),
      shutdownDuringStart("deferred-shutdown-during-start", Starts.UntilReleased),
      shutdownDuringStart("deferred-shutdown-during-start-start-fails", Starts.Throws),
      shutdownBeforePublish,
      shutdownAfterPublish,
      evaluationInDelegate,
      replaced
    ),
    suite("calls that block (Scenario 4)")(
      startWaitsForShutdown,
      teardownBlocks,
      interruptedConstruct,
      interruptedStart,
      interruptedTeardown,
      interruptedShutdown
    )
  )

  private def count(run: Recording, event: String): Int               = run.records.count(_.event == event)
  private def shows(run: Recording, event: String, f: String, v: Any) =
    run.records.exists(r => r.event == event && r(f) == v)

  /** Two domains of one API. Readers and evaluations run through the hand-over, and again through the shutdown. */
  private def handOver(n: Int) = Scenario(s"deferred-hand-over-$n") { run =>
    val w = new SdkWorld(run, stops = if (n % 2 == 0) Stops.Throws else Stops.Returns)
    import w._
    bind("a")
    await("construct() has begun")(constructing)
    bind("b") // the guard of the shared manager stops its start, and the handlers of both domains run
    handlersRan(2)
    together(
      () => built.countDown(),
      () => { readTwice("r1", n); readTwice("r2", n + 2) },
      () => { readTwice("r3", n + 1); readTwice("r4", n + 3) },
      () => evaluate("e1", "a"),
      () => { evaluateDirectly("e2"); evaluate("e3", "b") }
    )
    started("a")
    handlersRan(4)
    evaluate("e4", "b")
    together(
      () =>
        if (n <= 2) shutDownApi()
        else
          try provider.shutdown()
          catch { case _: IllegalStateException => () },
      () => { evaluateDirectly("e5"); evaluateDirectly("e6") },
      () => { readTwice("r5", n); readTwice("r6", n + 2) }
    )
    evaluateDirectly("e7")
    look()
    need("the shutdown found an active delegate")(shows(run, "ShutdownSwap", "was", "Active"))
    config
  }

  /** Three calls of `initialize()` at once compete for the claim. In every other run a `shutdown()` competes with them.
    */
  private def claims(n: Int) = Scenario(s"deferred-claims-$n") { run =>
    val w = new SdkWorld(run)
    import w._
    built.countDown()
    val starts = List(() => initialize("a"), () => initialize("b"), () => initialize("c"))
    val others = List(
      () => { readTwice("r1", n); readTwice("r2", n + 1) },
      () => { evaluateDirectly("e1"); evaluateDirectly("e2") }
    )
    if (n % 2 == 0) together((starts ++ others :+ (() => provider.shutdown())): _*)
    else {
      together((starts ++ others): _*)
      provider.shutdown()
    }
    evaluateDirectly("e3")
    look()
    need("a compareAndSet failed")(shows(run, "Claim", "won", false))
    directConfig
  }

  /** All at once and nothing before or after it: starts, a `shutdown()`, readers and evaluations. In the second run the
    * `shutdown()` finds a construction, in the third it comes first.
    */
  private def contended(n: Int) = Scenario.busiest(s"deferred-contended-$n", rounds = 6000) { run =>
    val w = new SdkWorld(run)
    import w._
    built.countDown()
    val always = List(
      () => initialize("a"),
      () => initialize("b"),
      () => readTwice("r1", n),
      () => readTwice("r2", n + 1),
      () => evaluateDirectly("e1"),
      () => evaluateDirectly("e2")
    )
    together((if (n == 1) always else always :+ (() => provider.shutdown())): _*)
    n match {
      case 1 => need("a compareAndSet failed")(shows(run, "Claim", "won", false))
      case 2 => need("the construction was overtaken")(shows(run, "ShutdownSwap", "was", "Constructing"))
      case _ => need("the shutdown came first")(shows(run, "ShutdownSwap", "was", "NotStarted"))
    }
    directConfig
  }

  /** D-7: the second registration comes while the first is still in `construct()`, and has a state manager of its own.
    *
    * MC-8: a hook of the API holds an evaluation of the second one between its two reads, that of the provider's hooks
    * and that of the getter, until the first start has ended.
    */
  private def secondRegistration(name: String, starts: Starts) = Scenario(s"deferred-second-registration-$name") {
    run =>
      val w = new SdkWorld(run, starts = starts, ownManagers = true)
      import w._
      bind("a")
      await("construct() has begun")(constructing)
      bind("b")
      started("b")
      handlersRan(1)
      evaluate("e1", "b")
      val inHook, go = new CountDownLatch(1)
      api.addHooks(new BooleanHook {
        override def before(
          c: HookContext[java.lang.Boolean],
          h: java.util.Map[String, Object]
        ): Optional[EvaluationContext] = {
          inHook.countDown()
          w.await("the first start has ended")(go)
          Optional.empty()
        }
      })
      val evaluation = thread(evaluate("e2", "b"))
      await("the evaluation is between its two reads")(inHook)
      built.countDown()
      started("a")
      go.countDown()
      ended(evaluation)
      if (starts == Starts.Returns) handlersRan(2)
      look()
      need("b was READY and its handlers ran while the instance did not serve")(
        run.records.exists(r =>
          r.event == "ReadyHandlers" && r("domain") == "b" && r("state") == "READY" && r("serves") == false
        )
      )
      config
  }

  /** The second registration comes when the instance serves: its `initialize()` does nothing, as it should. */
  private def lateRegistration = Scenario("deferred-late-registration") { run =>
    val w = new SdkWorld(run, ownManagers = true)
    import w._
    built.countDown()
    bind("a")
    started("a")
    handlersRan(1)
    bind("b")
    started("b")
    handlersRan(2)
    evaluate("e1", "b")
    readTwice("r1", 0)
    shutDownApi()
    evaluateDirectly("e2")
    look()
    need("the second start read an active cell")(shows(run, "LosingRead", "shutdown", false))
    config
  }

  /** The same with the manager of the first: the SDK does not even call the provider, whether the first start succeeded
    * or not. In the second case the delegate's `shutdown()` fails too, and the SDK is told of the start's failure only.
    */
  private def lateDomain(name: String, starts: Starts, stops: Stops, left: String) = Scenario(name) { run =>
    val w = new SdkWorld(run, starts = starts, stops = stops)
    import w._
    built.countDown()
    bind("a")
    started("a")
    if (starts == Starts.Returns) handlersRan(1)
    bindLate("b")
    evaluate("e1", "b")
    provider.shutdown()
    provider.shutdown() // finds Shutdown and does nothing
    look()
    need(s"the init task of b found $left")(shows(run, "InitCheck", "state", left))
    config
  }

  /** `initialize()` without the SDK: while the first start runs, and after a `shutdown()`. */
  private def directCalls = Scenario("deferred-direct-calls") { run =>
    val w = new SdkWorld(run, starts = Starts.UntilReleased)
    import w._
    built.countDown()
    val first = thread(initialize("a"))
    await("the delegate is starting")(delegate.started)
    ended(thread(initialize("b")))
    ended(thread(provider.shutdown()))
    ended(thread(initialize("c")))
    delegate.release.countDown()
    ended(first)
    look()
    need("the start that lost returned normally, and the others failed")(
      List("a", "b", "c").map(d => run.of(d).last("outcome")) == List("fatal", "ok", "fatal")
    )
    directConfig
  }

  /** `shutdown()` before anything is registered, and then a start. */
  private def shutdownFirst = Scenario("deferred-shutdown-first") { run =>
    val w = new SdkWorld(run)
    import w._
    provider.shutdown()
    bind("a")
    started("a")
    evaluate("e1", "a")
    look()
    need("the start failed for good")(shows(run, "StoreFailed", "state", "FATAL"))
    config
  }

  /** D-9, and D-10 when the start then fails: `shutdown()` begins and returns while `construct()` runs. */
  private def shutdownDuringConstruct(name: String, starts: Starts, constructFails: Boolean) = Scenario(name) { run =>
    val w = new SdkWorld(run, starts = starts, constructFails = constructFails)
    import w._
    bind("a")
    await("construct() has begun")(constructing)
    provider.shutdown()
    built.countDown()
    started("a")
    evaluate("e1", "a")
    look()
    need("the shutdown found a construction")(shows(run, "ShutdownSwap", "was", "Constructing"))
    config
  }

  /** `shutdown()` while the delegate's `initialize()` runs. When that then fails: D-10 alone. */
  private def shutdownDuringStart(name: String, starts: Starts) = Scenario(name) { run =>
    val w = new SdkWorld(run, starts = starts)
    import w._
    built.countDown()
    val inStart = run.hold("a", "StartDelegate")
    bind("a")
    inStart.awaitHeld()
    provider.shutdown()
    inStart.letGo()
    delegate.release.countDown()
    started("a")
    look()
    need("the delegate was told to stop once")(delegate.shutdownCalls == 1)
    config
  }

  /** `shutdown()` between the end of the delegate's `initialize()` and the `compareAndSet` that would publish it. */
  private def shutdownBeforePublish = Scenario("deferred-shutdown-before-publish") { run =>
    val w = new SdkWorld(run)
    import w._
    built.countDown()
    val up = run.hold("a", "DelegateUp")
    bind("a")
    up.awaitHeld()
    provider.shutdown()
    up.letGo()
    started("a")
    evaluate("e1", "a")
    look()
    need("the compareAndSet failed")(shows(run, "Publish", "won", false))
    config
  }

  /** `shutdown()` between that `compareAndSet` and what the SDK stores: the domain reports READY afterwards. */
  private def shutdownAfterPublish = Scenario("deferred-shutdown-after-publish") { run =>
    val w = new SdkWorld(run)
    import w._
    built.countDown()
    val published = run.hold("a", "Publish")
    bind("a")
    published.awaitHeld()
    provider.shutdown()
    published.letGo()
    started("a")
    handlersRan(1)
    evaluate("e1", "a")
    look()
    need("the delegate was told to stop once")(delegate.shutdownCalls == 1)
    config
  }

  /** An evaluation has read the delegate and is inside its getter while `shutdown()` tears it down. */
  private def evaluationInDelegate = Scenario("deferred-evaluation-in-delegate") { run =>
    val w = new SdkWorld(run)
    import w._
    built.countDown()
    bind("a")
    started("a")
    handlersRan(1)
    val inGetter =
      List("e1" -> run.hold("e1", TestDelegate.InGetter), "e2" -> run.hold("e2", TestDelegate.InGetter)).map(_._2)
    val evaluation = List(thread(evaluate("e1", "a")), thread(evaluateDirectly("e2")))
    inGetter.foreach(_.awaitHeld())
    provider.shutdown()
    evaluateDirectly("e3") // begins after shutdown() has returned
    inGetter.foreach(_.letGo())
    evaluation.foreach(ended)
    look()
    need("two evaluations got the delegate's answer, the later one did not")(
      count(run, "EvalDelegate") == 2 && run.of("e3").last("answer") == "notReady"
    )
    config
  }

  /** The domain gets another provider, and the SDK shuts this one down. */
  private def replaced = Scenario("deferred-replaced") { run =>
    val w = new SdkWorld(run, stops = Stops.Throws)
    import w._
    built.countDown()
    bind("a")
    started("a")
    handlersRan(1)
    api.setProvider("a", new NoOpProvider)
    until("the SDK has shut the replaced provider down")(count(run, "ShutdownReturn") == 1)
    evaluateDirectly("e1")
    readTwice("r1", 0)
    look()
    need("the delegate's shutdown() failed")(shows(run, "ShutdownDelegateEnd", "threw", true))
    config
  }

  /** D-8: the delegate's `initialize()` ends only when the delegate is shut down, and `shutdown()` does not do that. */
  private def startWaitsForShutdown = Scenario("deferred-start-waits-for-shutdown") { run =>
    val w = new SdkWorld(run, starts = Starts.UntilShutdown)
    import w._
    run.whenWritten(delegate.shutdown()) // so that its thread ends
    built.countDown()
    bind("a")
    await("the delegate is starting")(delegate.started)
    provider.shutdown()
    evaluate("e1", "a")
    look()
    need("shutdown() has returned and nobody has told the delegate")(
      count(run, "ShutdownReturn") == 1 && delegate.shutdownCalls == 0 && !run.has("a", "DelegateUp")
    )
    config
  }

  /** D-11: the start has failed, and the delegate's `shutdown()` blocks before `initialize()` can say so. */
  private def teardownBlocks = Scenario("deferred-teardown-blocks") { run =>
    val w = new SdkWorld(run, starts = Starts.Throws, stops = Stops.Blocks)
    import w._
    built.countDown()
    bind("a")
    await("the delegate is stopping")(delegate.stopping)
    evaluate("e1", "a")
    look()
    need("the SDK still waits for the start")(shows(run, "SawManager", "state", "NOT_READY"))
    config
  }

  /** D-10 by the SDK's interrupt, 3 s after `api.shutdown()`: `construct()` blocks. */
  private def interruptedConstruct = Scenario("deferred-interrupted-construct") { run =>
    val w = new SdkWorld(run)
    import w._
    bind("a")
    await("construct() has begun")(constructing)
    interrupted(run, w)
  }

  /** The same, and the delegate's `initialize()` blocks: D-8 as `api.shutdown()` ends it. */
  private def interruptedStart = Scenario("deferred-interrupted-start") { run =>
    val w = new SdkWorld(run, starts = Starts.UntilShutdown)
    import w._
    built.countDown()
    bind("a")
    await("the delegate is starting")(delegate.started)
    interrupted(run, w)
  }

  /** The same, and the delegate's `shutdown()` blocks after a start that failed: D-11 as `api.shutdown()` ends it. */
  private def interruptedTeardown = Scenario("deferred-interrupted-teardown") { run =>
    val w = new SdkWorld(run, starts = Starts.Throws, stops = Stops.Blocks)
    import w._
    built.countDown()
    bind("a")
    await("the delegate is stopping")(delegate.stopping)
    interrupted(run, w)
  }

  private def interrupted(run: Recording, w: SdkWorld): Seq[(String, Any)] = {
    import w._
    shutDownApi()
    started("a")
    look()
    need("the interrupt ended the start")(
      shows(run, "Interrupt", "thread", "a") && shows(run, "StoreFailed", "state", "ERROR")
    )
    config
  }

  /** The delegate is active, and its `shutdown()` blocks until the SDK interrupts it. */
  private def interruptedShutdown = Scenario("deferred-interrupted-shutdown") { run =>
    val w = new SdkWorld(run, stops = Stops.Blocks)
    import w._
    built.countDown()
    bind("a")
    started("a")
    handlersRan(1)
    shutDownApi()
    until("shutdown() has ended")(count(run, "ShutdownReturn") == 1)
    look()
    need("the interrupt ended the delegate's shutdown()")(
      count(run, "Interrupt") == 1 && shows(run, "ShutdownReturn", "threw", true)
    )
    config
  }
}
