package zio.openfeature.extras

import dev.openfeature.sdk.{
  Awaitable,
  EvaluationContext => OFEvaluationContext,
  EventProvider,
  EventProviderBridge,
  FeatureProvider,
  ImmutableContext,
  ProviderEvaluation,
  ProviderEvent,
  ProviderEventDetails,
  ProviderState,
  Reason,
  WatchedInMemoryProvider
}
import dev.openfeature.sdk.exceptions.FatalError
import dev.openfeature.sdk.providers.memory.{Flag, InMemoryProvider}
import java.nio.file.{Files, Path}
import java.util.concurrent.{
  AbstractExecutorService,
  ConcurrentHashMap,
  ConcurrentLinkedQueue,
  CountDownLatch,
  ExecutorService,
  ThreadPoolExecutor,
  TimeUnit
}
import java.util.concurrent.atomic.{AtomicBoolean, AtomicInteger, AtomicReference}
import scala.collection.mutable
import scala.jdk.CollectionConverters._
import zio._
import zio.openfeature.internal.OrderedEmitter

/** Records one run of a real [[CachingProvider]] for `Trace.tla`, from the test side: no main code changes.
  *
  * The wrapper, its lane, zio-cache and the delegate (the SDK's `InMemoryProvider`) are the real ones. The recorder
  * stands where they meet, and passes everything on:
  *   - it is the map zio-cache keeps its entries in ([[map]]);
  *   - it supervises the wrapper's fibers ([[fibers]]);
  *   - it runs the lane's tasks on the lane's own executor ([[WatchedExecutor]]);
  *   - it is a subclass of the delegate ([[delegate]]);
  *   - it is the wrapper's only event handler.
  *
  * A record is a step, or a look at the state, of one logical thread (an evaluation, a callback, a `shutdown()` ...)
  * somewhere between two readings of `System.nanoTime()`. Its other fields are read from the objects that pass by.
  * `INSTRUMENTATION.md` lists them.
  */
final class CachingTraceRecorder(ttl: Duration = 5.minutes, maxEntries: Int = 100) {
  import CachingTraceRecorder._

  private val actors                    = new ConcurrentLinkedQueue[Actor]()
  private val current                   = new ThreadLocal[Actor] // whose work this JVM thread is doing
  private def join[A <: Actor](a: A): A = { actors.add(a); a }

  private def as[A](actor: Actor)(body: => A): A = {
    val outer = current.get()
    current.set(actor)
    try body
    finally current.set(outer)
  }

  // ---- Holding a step ----

  private val gates = new ConcurrentHashMap[(String, String), Gate]()

  /** Called at each step without a gate: a contended run sleeps here now and then. */
  @volatile var pause: String => Unit = _ => ()

  /** Stops logical thread `who` right before its `step`, until [[Gate.open]]. */
  def gate(who: String, step: String): Gate = {
    val g = new Gate(s"$who at $step")
    gates.put((who, step), g)
    g
  }

  private def hold(who: String, step: String): Unit = gates.get((who, step)) match {
    case null => pause(step)
    case g    => g.pass()
  }

  // ---- Answers ----

  private val evaluations = new ConcurrentHashMap[Ref, Evaluation]() // by the cache key each built
  private val answers     = new ConcurrentHashMap[Ref, Answer]()     // by the object the delegate returned or threw

  private def answer(exit: Any): Answer = exit match {
    case Exit.Success(r: AnyRef)   => answers.get(new Ref(r))
    case Exit.Failure(c: Cause[?]) => answers.get(new Ref(c.failureOption.get.asInstanceOf[AnyRef]))
    case other                     => sys.error(s"not a lookup's outcome: $other")
  }

  /** What zio-cache's map holds for a key: whose lookup is in flight, or whose answer it is. */
  private def entry(value: AnyRef): Map[String, String] = value match {
    case p: Product if p.productPrefix == "Pending" =>
      Map("st" -> "pending", "of" -> evaluations.get(new Ref(keyOf.invoke(p.productElement(0)))).id)
    case p: Product => Map("st" -> "complete", "of" -> answer(p.productElement(1)).by)
    case null       => Nothing
    case other      => sys.error(s"not an entry: $other")
  }

  // ---- zio-cache's map ----

  private object map extends ConcurrentHashMap[AnyRef, AnyRef] {
    private def evaluation(key: Any): Option[Evaluation] = Option(evaluations.get(new Ref(key.asInstanceOf[AnyRef])))

    private def tracked(key: Any): Boolean = key match {
      case k: CacheKey => k.flagKey == FlagKey
      case _           => false
    }

    /** `key`'s entry, without a record. */
    def peek(key: AnyRef): AnyRef = super.get(key)

    /** cache.get read `value` for `e`. */
    private def read(e: Evaluation, value: AnyRef, start: Long, end: Long): Unit = {
      val found = entry(value)
      e.add("CGet", start, end, "saw" -> found("st"), "of" -> found("of"))
      if (found("st") == "pending") e.waiting = Some(end)
    }

    override def get(key: Any): AnyRef = (key, current.get()) match {
      case (k: CacheKey, e: Evaluation) if tracked(k) =>
        if (evaluations.putIfAbsent(new Ref(k), e) == null)
          e.add("CStart", e.last, now(), "gen" -> k.generation, "upto" -> k.generation)
        hold(e.id, "CGet")
        val t     = now()
        val value = super.get(key)
        if (value != null) read(e, value, t, now()) // else cache.get goes on to putIfAbsent
        value
      case _ => super.get(key)
    }

    override def putIfAbsent(key: AnyRef, value: AnyRef): AnyRef = evaluation(key).fold(super.putIfAbsent(key, value)) {
      e =>
        val t        = now()
        val previous = super.putIfAbsent(key, value)
        read(e, previous, t, now())
        previous
    }

    /** The entry just read had expired. */
    override def remove(key: Any, value: Any): Boolean = evaluation(key).fold(super.remove(key, value)) { e =>
      e.amend("saw" -> "old")
      hold(e.id, "CExpired")
      val t       = now()
      val removed = super.remove(key, value)
      e.add("CExpired", t, now(), "removed" -> removed)
      removed
    }

    /** A lookup writes its outcome back. */
    override def put(key: AnyRef, value: AnyRef): AnyRef = evaluation(key).fold(super.put(key, value)) { e =>
      hold(e.id, "CWrite")
      val t        = now()
      val previous = super.put(key, value)
      val end      = now()
      val written  = answer(value.asInstanceOf[Product].productElement(1)).fields
      e.add("CWrite", t, end, (written :+ ("was" -> entry(previous))) *)
      previous
    }

    /** `cache.invalidate`, at the end of an evaluation's lookup fiber or before its retry, or an eviction. */
    override def remove(key: Any): AnyRef =
      if (!tracked(key)) super.remove(key)
      else if (evicting) {
        val t        = now()
        val previous = super.remove(key)
        if (previous != null)
          evictor.add("Evict", t, now(), "gen" -> key.asInstanceOf[CacheKey].generation, "was" -> entry(previous))
        previous
      } else {
        val e    = evaluations.get(new Ref(key.asInstanceOf[AnyRef]))
        val step = if (e.ended) "CRetry" else "CTail"
        hold(e.id, step)
        val t        = now()
        val previous = super.remove(key)
        if (e.ended) e.add("CRetry", t, now(), "was" -> entry(previous))
        else e.removal = Some(Removal(t, now(), entry(previous))) // recorded once the fiber's outcome is known
        previous
      }

    /** The second half of `invalidateAll`; the bump came just before it. */
    override def clear(): Unit = current.get() match {
      case a: Invalidating =>
        closedUnseen(a)
        val bumped = Seq("from" -> a.epoch, "upto" -> wrapper.currentGeneration)
        a.add(s"${a.kind}Bump", a.last, now(), (a.number ++ bumped) *)
        hold(a.id, s"${a.kind}Clear")
        val t = now()
        super.clear()
        a.add(s"${a.kind}Clear", t, now(), a.number *)
        lookAtEntries(a)
      case _ => super.clear()
    }
  }

  private val evictor = join(new Actor("cache")) // one eviction at a time: zio-cache's `updating` flag guards the loop

  /** What the map holds for the flag under each epoch so far, one look at a time. */
  private def lookAtEntries(a: Actor): Unit =
    evaluations.keys().asScala.nextOption().foreach { ref => // every evaluation has the same context
      val fingerprint = ref.of.asInstanceOf[CacheKey].contextFingerprint
      (0L to wrapper.currentGeneration).foreach { gen =>
        val key   = new CacheKey(FlagKey, FlagType, fingerprint, gen, () => sys.error("never evaluated"))
        val t     = now()
        val value = map.peek(key)
        a.add("Entry", t, now(), "gen" -> gen, "is" -> entry(value))
      }
    }

  // ---- The wrapper's fibers ----

  private object fibers extends Supervisor[Unit] {
    private val lookups = new ConcurrentHashMap[Fiber.Runtime[?, ?], Evaluation]()

    override def value(implicit trace: Trace): UIO[Unit] = ZIO.unit

    /** On the thread that called `runtime.unsafe.run`. */
    override def onStart[R, E, A](
      env: ZEnvironment[R],
      effect: ZIO[R, E, A],
      parent: Option[Fiber.Runtime[Any, Any]],
      fiber: Fiber.Runtime[E, A]
    )(implicit unsafe: Unsafe): Unit = current.get() match {
      case e: Evaluation if !e.ended => lookups.put(fiber, e); ()
      case _                         => ()
    }

    /** The lookup a joiner waits for has ended, or the wait was interrupted. */
    override def onResume[E, A](fiber: Fiber.Runtime[E, A])(implicit unsafe: Unsafe): Unit =
      Option(lookups.get(fiber)).filter(e => e.waiting.nonEmpty && e.resumed.isEmpty).foreach(_.resumed = Some(now()))

    override def onEnd[R, E, A](exit: Exit[E, A], fiber: Fiber.Runtime[E, A])(implicit unsafe: Unsafe): Unit =
      Option(lookups.remove(fiber)).foreach(ended(_, exit))
  }

  private def ended(e: Evaluation, exit: Exit[Any, Any]): Unit = {
    val t = now()
    exit match {
      case Exit.Failure(c) if c.isInterrupted =>
        e.removal.foreach(r => e.add("CInterrupted", r.start, r.end, "was" -> r.was))
      case _ =>
        val got = answer(exit)
        e.waiting.foreach { since =>
          e.add("CAwait", since, (e.resumed ++ e.removal.map(_.start) ++ Some(t)).min, got.fields *)
        }
        val r = e.removal.getOrElse(Removal(e.last, t, Nothing))
        e.add("CTail", r.start, r.end, (got.fields ++ Seq("drops" -> e.removal.nonEmpty, "was" -> r.was)) *)
    }
    e.ended = true
  }

  // ---- The delegate ----

  private val emissions = new ConcurrentHashMap[Ref, Integer]() // by the details object, which travels with the event
  private val emitted   = new AtomicInteger(0)
  private val emitter   = join(new Actor("delegate"))

  /** What the flag's targeting rule does for an evaluation: `ok` picks a variant; `soft` finds none, so the provider
    * answers the default variant with the `DEFAULT` reason; `fail` picks a value of another type than the caller asks
    * for, so the provider throws a `TypeMismatchError`.
    */
  @volatile var rule: String => String = _ => "ok"

  /** Version `v` of the flag. Each of its values names the version. */
  private def flag(v: Int): Flag[?] =
    Flag
      .builder[AnyRef]()
      .variant("ok", s"ok@$v")
      .variant("soft", s"soft@$v")
      .variant("fail", Integer.valueOf(v))
      .defaultVariant("soft")
      .contextEvaluator { (read, _) => // `read` is the flag the provider found in its configuration
        current.get() match {
          case e: Evaluation =>
            e.evaluated = Some((versionOf(read.getVariants.get("ok")), now()))
            hold(e.id, "answer")
            read.getVariants.get(Some(rule(e.id)).filter(_ != "soft").orNull)
          case _ => read.getVariants.get("ok")
        }
      }
      .build()

  private val otherFlags = (1 to 9)
    .map(i => s"other-$i" -> Flag.builder[AnyRef]().variant("on", "other").defaultVariant("on").build())
    .toMap[String, Flag[?]]

  private object delegate extends WatchedInMemoryProvider(otherFlags.updated(FlagKey, flag(0)).asJava) {
    @volatile var changing                 = Option.empty[Long]
    @volatile var newest: Awaitable        = Awaitable.FINISHED
    private val pool                       = field(classOf[EventProvider], "emitterExecutor")
    private val channel                    = field(classOf[EventProvider], "attachment")
    private val store                      = field(classOf[InMemoryProvider], "flags")
    def attached: Boolean                  = channel.get(this).asInstanceOf[AtomicReference[?]].get() != null
    def stopped(p: EventProvider): Boolean = pool.get(p).asInstanceOf[ExecutorService].isTerminated

    /** The version of the flag in its configuration. */
    def configured: Int =
      versionOf(store.get(this).asInstanceOf[java.util.Map[String, Flag[?]]].get(FlagKey).getVariants.get("ok"))

    override def getStringEvaluation(
      key: String,
      default: String,
      ctx: OFEvaluationContext
    ): ProviderEvaluation[String] = current.get() match {
      case e: Evaluation if key == FlagKey =>
        if (default != e.id) sys.error(s"${e.id} ran the evaluation of $default")
        val step = if (e.ended) "CRetryEval" else "CEval"
        hold(e.id, step)
        val t                                           = now()
        def answered(res: String, result: AnyRef): Unit = {
          val (v, at) = e.evaluated.get
          val a       = Answer(res, v, e.id)
          answers.put(new Ref(result), a)
          e.add(step, t, at, a.fields *)
        }
        try {
          val r = super.getStringEvaluation(key, default, ctx)
          answered(if (r.getErrorCode != null || r.getReason == Reason.DEFAULT.toString) "soft" else "ok", r)
          r
        } catch { case x: Exception => answered("fail", x); throw x }
      case _ => super.getStringEvaluation(key, default, ctx)
    }

    /** Every event of the provider passes here. `updateFlag` stores the new flag first. */
    override def emit(event: ProviderEvent, details: ProviderEventDetails): Awaitable = {
      changing.foreach(t => emitter.add("Change", t, now(), "pv" -> configured))
      changing = None
      hold(emitter.id, "DelegateEmit")
      val n = emitted.get() + 1
      emissions.put(new Ref(details), n)
      val t = now()
      newest = super.emit(event, details)
      if (newest eq Awaitable.FINISHED) emitter.add("EmitDropped", t, now())
      else {
        emitted.set(n)
        val says = if (event == ProviderEvent.PROVIDER_CONFIGURATION_CHANGED) configured else 0
        emitter.add("DelegateEmit", t, now(), "n" -> n, "kind" -> kindOf(event), "says" -> says)
      }
      newest
    }

    override protected def receiving(
      event: ProviderEvent,
      details: ProviderEventDetails,
      callback: () => Unit
    ): Unit = {
      val a = join(new Callback(emissions.get(new Ref(details))))
      hold(a.id, "EvReceive")
      lane.watch()
      a.epoch = wrapper.currentGeneration
      a.at("EvReceive", "n" -> a.n, "kind" -> kindOf(event))
      as(a)(callback())
      if (!a.accepted) a.add("EvEnqueue", a.last, now(), "n" -> a.n, "accepted" -> false)
      lookAtLane(a)
    }

    override protected def attaching(attach: () => Unit): Unit = current.get() match {
      case i: Initializing =>
        hold(i.id, "InitAttach")
        val t = now()
        attach()
        i.add("InitAttach", t, now(), "refused" -> false, "took" -> true)
        i.attached = true
        lookAtChannel(i)
      case _ => attach()
    }

    override protected def detaching(detach: () => Unit): Unit = current.get() match {
      case s: Stopping =>
        hold(s.id, "StopEnter")
        val t = now()
        detach()
        entered(s, t, released = true)
        lookAtChannel(s)
      case _ => detach()
    }

    override def initialize(ctx: OFEvaluationContext): Unit = current.get() match {
      case i: Initializing =>
        if (!i.attached) i.add("InitAttach", i.last, now(), "refused" -> false, "took" -> false)
        hold(i.id, "InitDelegateEnter")
        val t = now()
        i.add("InitDelegateEnter", t, now(), "ready" -> ready, "down" -> stopped(this))
        super.initialize(ctx)
        hold(i.id, "InitDelegateReturn")
        i.add("InitDelegateReturn", i.last, now(), "ready" -> ready)
      case _ => super.initialize(ctx)
    }
    private def ready = getState == ProviderState.READY

    override def shutdown(): Unit = current.get() match {
      case s: Stopping =>
        hold(s.id, "StopDelegateEnter")
        val t = now()
        s.add("StopDelegateEnter", t, now(), "down" -> stopped(this))
        hold(s.id, "StopDelegateReturn")
        super.shutdown()
        s.add("StopDelegateReturn", s.last, now(), "down" -> stopped(this))
      case _ => super.shutdown()
    }
  }

  private def lookAtChannel(a: Actor): Unit = {
    val t = now()
    a.add("Channel", t, now(), "attached" -> delegate.attached)
  }

  // ---- The lane ----

  private object lane {
    private val emitter  = field(classOf[CachingProvider], "lane").get(wrapper).asInstanceOf[OrderedEmitter]
    private val state    = field(classOf[OrderedEmitter], "state")
    private val executor = method(classOf[OrderedEmitter], "executor")

    private def read(): Product = emitter.synchronized(state.get(emitter)).asInstanceOf[Product]

    def open: Boolean = read().productPrefix != "Closed"

    /** The emissions its executor holds, not yet started, oldest first. */
    def queue: Seq[Int] = read().productIterator.toSeq match {
      case Seq(w: WatchedExecutor)       => w.queue
      case Seq(Some(w: WatchedExecutor)) => w.queue
      case _                             => Nil
    }

    /** Called before each callback runs: starts the lane as that callback's `enqueue` would, and watches its executor.
      */
    def watch(): Unit = emitter.synchronized {
      executor.invoke(emitter)
      state.get(emitter) match {
        case running: Product if running.productPrefix == "Running" =>
          running.productElement(0) match {
            case _: WatchedExecutor   => ()
            case own: ExecutorService =>
              state.set(emitter, running.getClass.getConstructors.head.newInstance(new WatchedExecutor(own)))
            case other => sys.error(s"not an executor: $other")
          }
        case _ => () // closed
      }
    }
  }

  private class Emission(val n: Int, task: Runnable) extends Runnable {
    override def run(): Unit = task.run()
  }

  private class WatchedExecutor(own: ExecutorService) extends AbstractExecutorService {
    private val tasks = field(Class.forName("java.util.concurrent.Executors$DelegatedExecutorService"), "e")
      .get(own)
      .asInstanceOf[ThreadPoolExecutor]
      .getQueue

    def queue: Seq[Int] = tasks.toArray.toSeq.collect { case e: Emission => e.n }

    override def execute(task: Runnable): Unit = current.get() match {
      case a: Callback =>
        hold(a.id, "EvEnqueue")
        own.execute(new Emission(a.n, task)) // rejected once shut down: `enqueue` drops the event
        a.add("EvEnqueue", a.last, now(), "n" -> a.n, "accepted" -> true)
        a.accepted = true
      case _ => own.execute(task)
    }

    override def shutdown(): Unit = current.get() match {
      case s: Stopping =>
        entered(s, s.last, released = false)
        hold(s.id, "StopLaneClose")
        own.shutdown()
        s.add("StopLaneClose", s.last, now(), "open" -> lane.open)
        s.closed = true
      case _ => own.shutdown()
    }

    override def awaitTermination(timeout: Long, unit: TimeUnit): Boolean = current.get() match {
      case s: Stopping =>
        hold(s.id, "StopDrain")
        val t    = now()
        val done = own.awaitTermination(timeout, unit)
        if (!done) sys.error("the lane did not drain in time: shorten the run's holds")
        s.add("StopDrain", t, now(), "queue" -> queue)
        s.epoch = wrapper.currentGeneration
        done
      case _ => own.awaitTermination(timeout, unit)
    }

    override def shutdownNow(): java.util.List[Runnable] = own.shutdownNow()
    override def isShutdown: Boolean                     = own.isShutdown
    override def isTerminated: Boolean                   = own.isTerminated
  }

  /** The first `shutdown()` has set its flag. Nothing shows that of itself on a wrapper that holds no channel. */
  private def entered(s: Stopping, start: Long, released: Boolean): Unit = if (!s.entered) {
    s.add("StopEnter", start, now(), "first" -> true, "released" -> released, "ran" -> shutdownRan.get())
    s.entered = true
  }

  /** A lane that never ran has no executor to close or to wait for: its closed state is all there is to see. */
  private def closedUnseen(a: Invalidating): Unit = a match {
    case s: Stopping if !s.closed =>
      entered(s, s.last, released = false)
      s.add("StopLaneClose", s.last, now(), "open" -> lane.open)
      s.add("StopDrain", s.last, now(), "queue"    -> lane.queue)
    case _ => ()
  }

  private def lookAtLane(a: Actor): Unit = {
    val t = now()
    a.add("Queue", t, now(), "queue" -> lane.queue)
  }

  // ---- The wrapper ----

  private val runtime = Unsafe.unsafe(implicit u => Runtime.unsafe.fromLayer(Runtime.addSupervisor(fibers)))
  private def run[A](effect: Task[A]): A =
    Unsafe.unsafe(implicit u => runtime.unsafe.run(effect).getOrThrowFiberFailure())

  val wrapper: CachingProvider = {
    val w     = run(CachingProvider.make(delegate, CachingConfig.default.withTtl(ttl).withMaxEntries(maxEntries)))
    val cache = field(classOf[CachingProvider], "cache").get(w)
    val state = field(cache.getClass, "cacheState").get(cache)
    field(state.getClass, "map").set(state, map)
    w
  }
  private val shutdownRan = field(classOf[CachingProvider], "shutdownRan").get(wrapper).asInstanceOf[AtomicBoolean]
  private val delivered   = join(new Actor("lane"))

  /** Called on the handler's thread once an event has been recorded; the lane waits for it. */
  @volatile var onEvent: Int => Unit = _ => ()

  EventProviderBridge.attach(
    wrapper,
    (event, details) => {
      val n = emissions.get(new Ref(details)).intValue
      delivered.at("LaneSend", "n" -> n, "kind" -> kindOf(event))
      onEvent(n)
    }
  )

  // ---- What a run does ----

  private val ctx    = new ImmutableContext("user-1")
  private val looker = join(new Actor("probe"))

  /** Where the application's evaluations enter the wrapper; another wrapper may stand before it. An evaluation is named
    * by the default value it passes.
    */
  object entrance extends CachingInvalidationRaceSpec.GatedProvider {
    override def getStringEvaluation(
      key: String,
      default: String,
      ctx: OFEvaluationContext
    ): ProviderEvaluation[String] = {
      val e                                             = join(new Evaluation(default))
      def end(res: String, pv: Int, ran: Boolean): Unit = {
        e.at("EvalEnd", "res" -> res, "pv" -> pv, "ran" -> ran)
        e.outcome = Some(Outcome(res, pv, ran))
      }
      as(e) {
        try {
          val r = wrapper.getStringEvaluation(key, default, ctx)
          end(r.getValue.takeWhile(_ != '@'), versionOf(r.getValue), r.getReason != "CACHED")
          r
        } catch {
          case x: InterruptedException => end("interrupted", 0, ran = false); throw x
          case x: Exception            => val a = answers.get(new Ref(x)); end(a.res, a.pv, a.by == e.id); throw x
        }
      }
    }
  }

  /** Evaluates the flag as `id`, on this thread. */
  def ask(id: String, through: FeatureProvider = entrance): Outcome = {
    try { through.getStringEvaluation(FlagKey, id, ctx); () }
    catch { case _: Exception => () } // the outcome says so
    outcome(id)
  }

  def outcome(id: String): Outcome =
    eventually(s"$id's outcome")(evaluationNamed(id).flatMap(_.outcome))

  private def evaluationNamed(id: String): Option[Evaluation] =
    actors.asScala.collectFirst { case e: Evaluation if e.id == id => e }

  /** Waits until evaluation `id` waits for another's lookup. */
  def joined(id: String): Unit = eventually(s"$id joining")(evaluationNamed(id).flatMap(_.waiting).map(_ => ()))

  /** Whether evaluation `id` comes to wait for another's lookup before it ends. */
  def joins(id: String): Boolean = eventually(s"$id getting on") {
    evaluationNamed(id).filter(e => e.waiting.nonEmpty || e.ended).map(_.waiting.nonEmpty)
  }

  /** Waits until evaluation `id`'s lookup fiber has ended, which may be after its caller has returned. */
  def settled(id: String): Unit = eventually(s"$id's fiber ending")(evaluationNamed(id).filter(_.ended).map(_ => ()))

  /** Evaluates `n` other flags, unrecorded. */
  def others(n: Int): Unit =
    (1 to n).foreach(i => wrapper.getStringEvaluation(s"other-$i", "default", ctx))

  /** The delegate's configuration changes, and it announces that itself. */
  def change(): Awaitable = {
    val next = flag(delegate.configured + 1)
    delegate.changing = Some(now())
    delegate.updateFlag(FlagKey, next)
    delegate.newest
  }

  /** The delegate reports `ready`, `error` or `stale`. */
  def emit(kind: String): Awaitable = {
    val details = ProviderEventDetails.builder().message(kind).build()
    kind match {
      case "ready" => delegate.emitProviderReady(details)
      case "error" => delegate.emitProviderError(details)
      case "stale" => delegate.emitProviderStale(details)
      case other   => sys.error(s"no such event: $other")
    }
  }

  def invalidate(id: String): Unit = {
    val d = join(new Direct(id))
    hold(id, "DirectBump")
    d.epoch = wrapper.currentGeneration
    as(d)(run(wrapper.invalidateAll))
  }

  /** `initialize()`; whether it was accepted. */
  def init(id: String): Boolean = {
    val i = join(new Initializing(id))
    i.at("InitStart")
    val refused = as(i) {
      try { wrapper.initialize(ctx); false }
      catch { case _: FatalError => true }
    }
    if (refused) i.add("InitAttach", i.last, now(), "refused" -> true, "took" -> false)
    i.at("InitEnd", "refused" -> refused)
    !refused
  }

  def stop(id: String): Unit = {
    val s = join(new Stopping(id))
    s.epoch = wrapper.currentGeneration
    s.at("StopStart")
    as(s)(wrapper.shutdown())
    if (s.entered) s.add("StopSuper", s.last, now(), "down" -> delegate.stopped(wrapper))
    else s.add("StopEnter", s.last, now(), "first"          -> false, "released" -> false, "ran" -> shutdownRan.get())
    s.at("StopEnd")
  }

  /** The epoch, and whether the flag is held under it. Only while nothing else changes either. */
  def probe(): Boolean = {
    val gen  = wrapper.currentGeneration
    val t    = now()
    val held = wrapper.probe(FlagKey, FlagType, ctx, gen)._1
    looker.add("Probe", t, now(), "gen" -> gen, "held" -> held)
    held
  }

  /** Looks at everything the model has a variable for. */
  def look(): Unit = {
    probe()
    lookAtEntries(looker)
    lookAtChannel(looker)
    lookAtLane(looker)
  }

  /** `body` on a thread of its own. A failure of it is thrown by [[Work.join]]. */
  def start(name: String)(body: => Unit): Work = new Work(name, () => body)

  /** One JSON object a line: the run's settings, then the records. Times are ranked, for TLC's integers; `ns` keeps
    * them, from the first one.
    */
  def write(file: Path, scenario: String): Unit = {
    val records = actors.asScala.toSeq.flatMap(a => a.all.map(a.id -> _))
    val times   = records.flatMap { case (_, r) => Seq(r.start, r.end) }.distinct.sorted
    val rank    = times.zipWithIndex.toMap
    val lines   = records.sortBy(_._2.end).map {
      case (id, r) => // stable: keeps each thread's own order
        json(
          Seq(
            "tag"   -> "trace",
            "event" -> r.event,
            "tid"   -> id,
            "start" -> (rank(r.start) + 1),
            "end"   -> (rank(r.end) + 1)
          ) ++
            r.fields :+ ("ns" -> s"${r.start - times.head}-${r.end - times.head}")
        )
    }
    val settings = Seq("tag" -> "config", "scenario" -> scenario, "expires" -> (ttl < 1.minute), "full" -> true)
    Files.write(file, (json(settings) +: lines).asJava)
    ()
  }
}

object CachingTraceRecorder {
  val FlagKey: String  = "flag"
  val FlagType: String = "string"

  /** What an evaluation returned to its caller; `ran`: the result is its own, not one from the cache. */
  final case class Outcome(res: String, pv: Int, ran: Boolean)

  /** One answer of the delegate, to the evaluation `by`. */
  final private case class Answer(res: String, pv: Int, by: String) {
    def fields: Seq[(String, Any)] = Seq("res" -> res, "pv" -> pv, "by" -> by)
  }

  final private case class Record(event: String, start: Long, end: Long, fields: Seq[(String, Any)])

  final private case class Removal(start: Long, end: Long, was: Map[String, String])

  private val Nothing = Map("st" -> "absent", "of" -> "none")

  /** An object as a key: equal only to itself. */
  final private class Ref(val of: AnyRef) {
    override def equals(other: Any): Boolean = other match {
      case r: Ref => r.of eq of
      case _      => false
    }
    override def hashCode: Int = java.lang.System.identityHashCode(of)
  }

  /** A logical thread and its records. Only the thread's own work adds to them, one step after another. */
  private class Actor(val id: String) {
    private val born    = now()
    private val records = mutable.ArrayBuffer.empty[Record]

    def add(event: String, start: Long, end: Long, fields: (String, Any)*): Unit = synchronized {
      if (start > end || end < last) sys.error(s"$id: $event out of order")
      records += Record(event, start, end, fields)
      ()
    }
    def at(event: String, fields: (String, Any)*): Unit = { val t = now(); add(event, t, t, fields *) }

    /** Corrects a field of the newest record. */
    def amend(field: (String, Any)): Unit = synchronized {
      val r = records.last
      records(records.size - 1) = r.copy(fields = r.fields.map(f => if (f._1 == field._1) field else f))
    }

    /** When the newest record ended: nothing this thread did since is on record. */
    def last: Long       = synchronized(records.lastOption.fold(born)(_.end))
    def all: Seq[Record] = synchronized(records.toSeq)
  }

  final private class Evaluation(id: String) extends Actor(id) {
    @volatile var evaluated = Option.empty[(Int, Long)] // the version the delegate read for it, and when
    @volatile var waiting   = Option.empty[Long]        // since when it waits for another's lookup
    @volatile var resumed   = Option.empty[Long]        // when that wait ended
    @volatile var removal   = Option.empty[Removal]     // the entry its lookup fiber removed at its end
    @volatile var ended     = false                     // that fiber has ended
    @volatile var outcome   = Option.empty[Outcome]
  }

  /** Runs `invalidateAll`. `epoch`: the wrapper's when its newest record ended. */
  sealed private class Invalidating(id: String, val kind: String, val number: Seq[(String, Any)]) extends Actor(id) {
    @volatile var epoch = 0L
  }
  final private class Direct(id: String)   extends Invalidating(id, "Direct", Nil)
  final private class Callback(val n: Int) extends Invalidating(s"em$n", "Ev", Seq("n" -> n)) {
    @volatile var accepted = false
  }
  final private class Stopping(id: String) extends Invalidating(id, "Stop", Nil) {
    @volatile var entered = false
    @volatile var closed  = false
  }
  final private class Initializing(id: String) extends Actor(id) {
    @volatile var attached = false
  }

  /** Where a run stops a logical thread. */
  final class Gate(where: String) {
    private val arrived = new CountDownLatch(1)
    private val opened  = new CountDownLatch(1)

    private[CachingTraceRecorder] def pass(): Unit = { arrived.countDown(); await(opened, s"$where was never let go") }

    def reached(): Unit = await(arrived, s"never reached: $where")
    def open(): Unit    = opened.countDown()
  }

  /** A thread of the run. */
  final class Work(name: String, body: () => Unit) {
    @volatile private var failure = Option.empty[Throwable]
    private val done              = new CountDownLatch(1)
    private val thread            = new Thread(
      () =>
        try body()
        catch { case t: Throwable => failure = Some(t) }
        finally done.countDown(),
      name
    )
    thread.setDaemon(true)
    thread.start()

    def interrupt(): Unit = thread.interrupt()
    def join(): Unit      = { await(done, s"$name did not end"); failure.foreach(throw _) }
  }

  private val WaitSeconds = 10L

  def await(latch: CountDownLatch, otherwise: String): Unit =
    if (!latch.await(WaitSeconds, TimeUnit.SECONDS)) sys.error(otherwise)

  private def eventually[A](what: String)(read: => Option[A]): A = {
    val until = now() + TimeUnit.SECONDS.toNanos(WaitSeconds)
    @scala.annotation.tailrec
    def loop(): A = read match {
      case Some(a)               => a
      case None if now() < until => Thread.sleep(1); loop()
      case None                  => sys.error(s"never seen: $what")
    }
    loop()
  }

  private def now(): Long = java.lang.System.nanoTime()

  private def versionOf(value: Any): Int = value.toString.reverse.takeWhile(_.isDigit).reverse.toInt

  private def kindOf(event: ProviderEvent): String = event match {
    case ProviderEvent.PROVIDER_CONFIGURATION_CHANGED => "config"
    case ProviderEvent.PROVIDER_READY                 => "ready"
    case ProviderEvent.PROVIDER_ERROR                 => "error"
    case ProviderEvent.PROVIDER_STALE                 => "stale"
  }

  private def field(owner: Class[?], name: String): java.lang.reflect.Field = {
    val f = owner.getDeclaredField(name)
    f.setAccessible(true)
    f
  }
  private def method(owner: Class[?], name: String): java.lang.reflect.Method = {
    val m = owner.getDeclaredMethod(name)
    m.setAccessible(true)
    m
  }

  private val keyOf = method(Class.forName("zio.cache.MapKey"), "value")

  /** zio-cache removes an entry by its key both to invalidate it and to evict it; only the caller tells which. */
  private def evicting: Boolean =
    StackWalker.getInstance().walk[Boolean](_.limit(6).anyMatch(_.getMethodName == "trackAccess"))

  private def json(value: Any): String = value match {
    case fields: Seq[?] if fields.headOption.exists(_.isInstanceOf[(?, ?)]) =>
      fields.collect { case (k, v) => s""""$k":${json(v)}""" }.mkString("{", ",", "}")
    case m: Map[?, ?] => json(m.toSeq)
    case s: Seq[?]    => s.map(json).mkString("[", ",", "]")
    case s: String    => s""""$s""""
    case other        => other.toString
  }
}
