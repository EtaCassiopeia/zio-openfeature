package zio.openfeature.extras.trace

import dev.openfeature.sdk._
import dev.openfeature.sdk.exceptions.FatalError
import java.util.concurrent.CountDownLatch
import zio.openfeature.extras.{DeferredProvider, IntegerWideningLongProvider}
import Recording.now

/** One `DeferredProvider` over a `TestDelegate`, an API of its own, and the calls that a scenario makes.
  *
  * `construct()` waits until the scenario opens `built`.
  */
abstract class DeferredWorld(val recording: Recording, starts: Starts, stops: Stops, constructFails: Boolean)
    extends Driver {
  import DeferredWorld._

  val api      = OpenFeatureAPI.createIsolated()
  val delegate = new TestDelegate(recording, starts, stops)

  val constructing, built = new CountDownLatch(1)

  val provider: DeferredProvider = DeferredProvider(Name) { () =>
    constructing.countDown()
    delegate.block(built)
    if (constructFails) throw new IllegalStateException("construct() failed")
    delegate
  }

  /** The state managers that the SDK had for the domains right after they were bound. It forgets them in its shutdown.
    */
  @volatile protected var held: Map[String, AnyRef] = Map.empty

  protected def managerOf(d: String): AnyRef = held.getOrElse(d, SdkInternals.managerOf(api, d))

  /** The domains that have the same manager as another one, by the identity of the object. */
  private def sharing: Set[String] =
    held.collect { case (d, m) if held.exists { case (other, same) => other != d && (same eq m) } => d }.toSet

  protected def bound(d: String, start: Long, end: Long): Unit = {
    held = held.updated(d, SdkInternals.managerOf(api, d))
    recording.put(d, "Bind", start, end, "manager" -> (() => if (sharing(d)) "shared" else d))
  }

  /** The run's settings, as the SDK showed them. */
  protected def settings(silent: Set[String]): Seq[(String, Any)] = {
    val same = sharing
    if (same.nonEmpty && same != held.keySet) sys.error("some of the domains share a manager and some do not")
    Seq("component" -> "deferred", "sharedManager" -> same.nonEmpty) ++ (if (silent.isEmpty) Nil
                                                                         else Seq("silent" -> silent))
  }

  /** The domain's READY handler. It is there before the domain is bound, and ignores the provider the domain had
    * before: the event has no name then. A chain of core's has its name only once it starts.
    */
  protected def recordReady(d: String, providerName: => String): Unit =
    api
      .getClient(d)
      .onProviderReady { e =>
        if (Option(e.getProviderName).exists(_ == providerName)) {
          val a      = now()
          val state  = SdkInternals.stateOf(managerOf(d))
          val serves = provider.getState == ProviderState.READY
          val b      = now()
          recording.put(
            recording.fresh("h"),
            "ReadyHandlers",
            a,
            b,
            "domain" -> d,
            "state"  -> state.toString,
            "serves" -> serves
          )
        }
      }: Unit

  def handlersRan(times: Int): Unit =
    until(s"$times runs of READY handlers")(recording.records.count(_.event == "ReadyHandlers") >= times)

  /** An evaluation through the SDK's client. Its records are written when it is over: whether the client refused it is
    * known only then.
    */
  def evaluate(id: String, d: String): Unit = recording.as(id, Role.Client) {
    val client   = api.getClient(d)
    val called   = now()
    val details  = client.getBooleanDetails("flag", false)
    val returned = now()
    val work     = Work.current.getOrElse(sys.error("no logical thread"))
    val hooks    = work.hooks.getOrElse(sys.error(s"$id did not ask the instance for its hooks"))
    val answer   = answerOf(details.getValue, details.getErrorCode)
    if (hooks.active != work.hookRan)
      recording.problem(s"$id read hooks=${hooks.active}, and the delegate's hook ran=${work.hookRan}")
    work.put("EvalState", called, hooks.start, "domain"   -> d, "refused" -> work.answer.isEmpty)
    work.put("EvalHooks", hooks.start, hooks.end, "hooks" -> (if (hooks.active) "delegate" else "empty"))
    work.answer match {
      case None       => work.put("EvalAnswer", hooks.end, returned, "answer" -> answer)
      case Some(read) => answered(work, "EvalAnswer", read, answer)
    }
  }

  /** An evaluation that calls the instance's getter, as a chain or a wrapper does. */
  def evaluateDirectly(id: String): Unit = recording.as(id, Role.Direct) {
    val result = provider.getBooleanEvaluation("flag", false, context)
    val work   = Work.current.getOrElse(sys.error("no logical thread"))
    val read   = work.answer.getOrElse(sys.error(s"$id did not read the cell"))
    answered(work, "EvalDirect", read, answerOf(result.getValue, result.getErrorCode))
  }

  /** The read that decides the answer, and the delegate's getter if it leads there. */
  private def answered(work: Work, event: String, read: Access, answer: String): Unit =
    if (!read.active) work.put(event, read.start, read.end, "answer" -> answer)
    else {
      val (a, b) = work.getter.getOrElse(sys.error(s"${work.tid} read a delegate and did not call it"))
      work.put(event, read.start, read.end, "answer" -> "delegate")
      work.put("EvalDelegate", a, b, "answer"        -> answer)
    }

  /** Two reads of the provider itself, one right after the other. `n` picks the calls. */
  def readTwice(id: String, n: Int): Unit = recording.as(id, Role.Reader) {
    reads(n % reads.size)()
    reads((n + 1) % reads.size)()
  }
  private val reads: Vector[() => Any] = Vector(
    () => provider.getState,
    () => provider.getBooleanEvaluation("flag", false, context),
    () => provider.getProviderHooks,
    () => provider.isDomainScoped(),
    () => provider.track("event", context, new MutableTrackingEventDetails(1))
  )

  /** `api.shutdown()`: it submits the provider's `shutdown()`, waits 3 s for its tasks and then interrupts them. */
  def shutDownApi(): Unit = {
    delegate.apiShutdownAt = Some(now())
    api.shutdown()
  }

  /** What the domains' managers, the delegate and the cell show now. */
  def look(): Unit = {
    held.toList.sortBy(_._1).foreach { case (d, m) =>
      probe("SawManager")(SdkInternals.stateOf(m))(s => Seq("domain" -> d, "state" -> s.toString))
    }
    probe("SawDelegate")(delegate.shutdownCalls)(n => Seq("calls" -> n))
    probe("SawCell")(SdkInternals.cell(provider, classOf[DeferredProvider], "stateRef"))(s =>
      Seq("cell" -> DeferredTrace.name(s))
    )
  }

  // Whatever a scenario has left hanging ends when its run is written.
  recording.whenWritten { built.countDown(); delegate.release.countDown() }
}

object DeferredWorld {
  val Name    = "deferred"
  val context = new ImmutableContext()

  /** The answer that the caller got, in the model's words. */
  private def answerOf(value: java.lang.Boolean, code: ErrorCode): String = (value.booleanValue, Option(code)) match {
    case (true, None)                                => "delegate"
    case (false, Some(ErrorCode.PROVIDER_NOT_READY)) => "notReady"
    case (false, Some(ErrorCode.PROVIDER_FATAL))     => "fatal"
    case other                                       => sys.error(s"an answer that the model does not have: $other")
  }
}

/** The instance under the SDK alone, with a recording state manager.
  *
  * @param ownManagers
  *   false: the domains bind the instance itself and share its manager. True: each binds a wrapper of its own over it,
  *   one of the library's that keeps no state, and has the wrapper's manager.
  */
final class SdkWorld(
  recording: Recording,
  starts: Starts = Starts.Returns,
  stops: Stops = Stops.Returns,
  constructFails: Boolean = false,
  ownManagers: Boolean = false
) extends DeferredWorld(recording, starts, stops, constructFails) {
  private lazy val shared = new RecordingManager(recording, provider)

  def bind(d: String): Unit = {
    val manager =
      if (ownManagers) new RecordingManager(recording, new IntegerWideningLongProvider(provider)) else shared
    recordReady(d, DeferredWorld.Name)
    val (a, b) = SdkInternals.setProvider(api, d, manager)
    bound(d, a, b)
    if (!(held(d) eq manager)) sys.error("the SDK did not take the recording manager")
  }

  /** Binds a domain whose init task finds that the shared manager has left NOT_READY, and then has nothing to do. */
  def bindLate(d: String): Unit = {
    shared.late = Some(d)
    bind(d)
    until(s"the init task of $d has looked at the state")(recording.has(d, "InitCheck"))
    shared.late = None
  }

  /** The init task of the domain has stored how its start ended. */
  def started(d: String): Unit =
    until(s"the start of $d is over")(recording.has(d, "StoreReady") || recording.has(d, "ClearInited"))

  /** `initialize()` called by the scenario itself, without the SDK around it. */
  def initialize(d: String): Unit = recording.as(d, Role.Start) {
    val work = Work.current.getOrElse(sys.error("no logical thread"))
    work.instant("SawCall")
    val outcome =
      try { provider.initialize(DeferredWorld.context, d); "ok" }
      catch { case _: FatalError => "fatal"; case _: Throwable => "error" }
    work.instant("SawOutcome", "outcome" -> outcome)
  }

  def config: Seq[(String, Any)]       = settings(Set.empty)
  def directConfig: Seq[(String, Any)] = settings(Set("Bind", "InitCheck", "InitGuard"))
}
