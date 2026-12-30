package zio.openfeature.optimizely.trace

import com.optimizely.ab.{Optimizely, OptimizelyHttpClient, RecordingHttpClient, RedirectingHttpClient}
import com.optimizely.ab.config.HttpProjectConfigManager
import com.optimizely.ab.event.{AsyncEventHandler, EventHandler, LogEvent}
import dev.openfeature.sdk.{
  EventProviderAccess,
  ImmutableContext,
  NoOpProvider,
  OpenFeatureAPI,
  ProviderEvaluation,
  ProviderState,
  ProviderStateAccess
}
import zio.{Exit, Runtime, Scope, Unsafe, ZIO}
import zio.openfeature.optimizely._

import java.net.URI
import java.net.http.{HttpClient, HttpRequest, HttpResponse}
import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Path, Paths}
import java.time.Duration
import java.util.concurrent.{CompletableFuture, ConcurrentLinkedQueue, CyclicBarrier, TimeUnit}
import scala.jdk.CollectionConverters._

/** One recorded run: a real provider over a WireMock service, registered with an OpenFeature API of its own.
  *
  * Every registration, `shutdown()`, evaluation and `track()` is on a thread of its own, as in an application. The
  * scenario starts them, holds some of them before a step, and finally writes the trace.
  */
final class Run private (
  val name: String,
  note: String,
  config: Run.Config,
  val recorder: Recorder,
  val service: Service,
  val provider: OptimizelyFeatureProvider,
  closeScope: () => Unit,
  client: Option[Optimizely]
) {
  import Run._

  private val api           = OpenFeatureAPI.createIsolated()
  private val calls         = new ConcurrentLinkedQueue[Call[_]]
  private val brokenForGood = new ConcurrentLinkedQueue[String]

  // ---- calls

  /** A registration that leads to `initialize()`. */
  final class Registering private[Run] (inBackground: Boolean, bind: () => Unit) {
    private val announced = new CompletableFuture[Recorder#Registration]
    private val call      = fork("registration") {
      val registration = recorder.register(inBackground)
      announced.complete(registration)
      // In the background the SDK reports the failure to its event handlers instead.
      try bind()
      catch { case _: Throwable if !inBackground => () }
      finally if (!inBackground) registration.ended()
    }
    private val registration = announced.get(Patience, TimeUnit.MILLISECONDS)
    require(registration.awaitEntry(Patience), s"$name: initialize() was not called")

    val tid: String = registration.tid

    /** Waits until the call waits at P:176. */
    def waiting(): this.type = { registration.awaitWaiting(Patience); this }

    /** Waits until the call waits inside `isValid`, for the SDK. */
    def insideIsValid(): this.type = { registration.awaitInsideIsValid(Patience); this }

    def interrupt(): Unit = registration.thread().interrupt()

    /** Waits for the end of the registration. The answer is what left `initialize()`. */
    def ended(): Option[Throwable] = {
      call.result(): Unit
      require(registration.awaitOver(Patience), s"$name: $tid is not over")
      Option(registration.thrown())
    }
  }

  /** `setProviderAndWait`, which holds the API's lock while the provider initializes: no event is delivered then. */
  def register(): Registering = new Registering(false, () => api.setProviderAndWait(Domain, provider))

  /** `setProvider`, which initializes the provider on a thread of the SDK. */
  def registerInBackground(): Registering = new Registering(true, () => api.setProvider(Domain, provider))

  /** The library's retry after a failed start, on the state manager that is there. */
  def retry(): Registering =
    new Registering(false, () => ProviderStateAccess.retryFailedInit(api, Domain, provider))

  /** Another provider takes the slot. The SDK then shuts this one down on a thread of its own. */
  def replace(): Unit = {
    api.setProviderAndWait(Domain, new NoOpProvider)
    until("the SDK detaches the provider")(!EventProviderAccess.attached(provider))
  }

  /** The finalizer of the scope that `OptimizelyProvider.scoped` put the provider in, with its bound of 10 seconds. */
  def release(): Call[Unit] = fork("scope finalizer")(closeScope())

  /** `shutdown()` by whoever holds the provider. */
  def shutdown(): Call[Unit] = fork("shutdown")(provider.shutdown())

  def evaluate(): Call[ProviderEvaluation[String]] = fork("evaluation")(evaluation())

  def track(): Call[Unit] = fork("track")(conversion())

  /** Starts these at the same moment, each on a thread of its own. */
  def together(bodies: (() => Any)*): List[Call[Any]] = {
    val start = new CyclicBarrier(bodies.size)
    bodies.toList.map(body => fork("call") { start.await(); body() })
  }

  // For `together`: on the thread that calls.
  def evaluation(): ProviderEvaluation[String] = provider.getStringEvaluation("lifecycle_flag", "default", User)
  def conversion(): Unit                       = provider.track("purchase", User, null)
  def finalizer(): Unit                        = closeScope()

  /** The owner of a caller-managed client closes it. */
  def ownerCloses(): Unit = recorder.ownerCloses(() => client.foreach(_.close()))

  private def fork[A](what: String)(body: => A): Call[A] = {
    val call = new Call[A](s"$name $what", body)
    calls.add(call): Unit
    call
  }

  // ---- orders

  /** Holds thread `tid` right before its next `event`. */
  def hold(tid: String, event: String): Held = new Held(recorder.hold(tid, event))

  /** Holds whichever thread comes first. */
  def holdAny(event: String): Held = hold(null, event)

  /** Waits until `tid` has recorded `event` (`times` times in all). */
  def awaitStep(tid: String, event: String, times: Int = 1): Unit =
    until(s"$times $event of $tid")(recorder.count(tid, event) >= times)

  /** Like [[awaitAny]], for a race that starts right after it. */
  def spinUntil(event: String): Unit = {
    val limit = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(Patience)
    while (recorder.count(null, event) == 0 && System.nanoTime() < limit) Thread.onSpinWait()
  }

  /** Waits until some thread has recorded `event`. */
  def awaitAny(event: String, times: Int = 1): Unit = awaitStep(null, event, times)

  def awaitShutdown(tid: String): Unit = awaitStep(tid, "ShutdownStoreState")

  /** Waits for `times` more answers of the service. The poller has handled the ones before the last by then. */
  def awaitPolls(times: Int = 1): Unit = {
    val before = polls
    until(s"$times more polls")(polls >= before + times)
  }

  private def polls: Int = Polls.map(recorder.count("poller", _)).sum

  def until(what: String)(condition: => Boolean): Unit = {
    val limit = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(Patience)
    while (!condition) {
      if (System.nanoTime() > limit) throw new IllegalStateException(s"$name: waited in vain until $what")
      Thread.sleep(1)
    }
  }

  // ---- what the run shows

  /** The complete trace shows that the run breaks these. */
  def breaks(properties: String*): Unit = brokenForGood.addAll(properties.asJava): Unit

  /** A copy of the trace that ends now shows it. Every call is held, waiting or over at this moment. */
  def breaksNow(property: String): Unit = {
    awaitRest()
    recorder.mark(property)
  }

  /** The same, once the poller is through with what the service gave last. */
  def breaksAtRest(property: String): Unit = {
    awaitPolls()
    breaksNow(property)
  }

  def observe(fields: String*): Unit = recorder.observe(fields: _*)

  /** The state that the SDK keeps for the provider, which is what an application sees. */
  def sdkState: ProviderState = api.getClient(Domain).getProviderState

  def events(tid: String): List[String] = recorder.events(tid).asScala.toList

  def arg(tid: String, event: String, arg: String): String = recorder.arg(tid, event, arg)

  /** Waits until the poller and the watchdog are between two tasks and every event was delivered. */
  private def awaitRest(): Unit = {
    until("the poller and the watchdog rest")(recorder.atRest())
    until("every event is delivered") {
      Emits.map(recorder.count(null, _)).sum == recorder.count(null, "Deliver")
    }
  }

  // ---- the end

  /** Waits until nothing is under way any more, and writes the trace. */
  def finish(): Unit = {
    calls.asScala.foreach(_.result())
    awaitRest()
    recorder.stop()
    brokenForGood.forEach(recorder.mark(_))
    write()
  }

  private def write(): Unit = {
    val header: java.util.Map[String, Any] = new java.util.LinkedHashMap
    header.put("tag", "config")
    header.put("owning", config.owning)
    header.put("watch", config.watch)
    header.put("overlapInits", config.overlapInits)
    header.put("queueCap", config.queueCapacity)
    header.put("note", note)
    header.put("scenario", name)
    header.put("java", sys.props("java.version"))
    if (config.watch) header.put("staleAfterNanos", config.staleAfter.toNanos.toString)
    val lines = Recorder.json(header) +: recorder.lines().asScala.toList
    Files.createDirectories(Directory)
    Files.write(Directory.resolve(s"$name.ndjson"), lines.mkString("", "\n", "\n").getBytes(UTF_8)): Unit
  }

  /** Whatever became of the scenario, nothing of it goes on. */
  private def takeDown(): Unit = {
    recorder.stop()
    recorder.releaseHolds()
    // Lets a `shutdown()` go on that is stuck in front of a full queue.
    recorder.emptyEventQueue()
    try closeScope()
    finally {
      client.foreach(_.close())
      service.stop()
    }
  }
}

object Run {
  private val Domain   = "flags"
  private val User     = new ImmutableContext("user-1")
  private val Emits    = List("HandlerEmit", "TickEmitStale", "TickEmitReady")
  private val Polls    = List("ExecuteUsable", "ExecuteNotModified", "ExecuteUnusable", "ExecuteFailed")
  private val Patience = 20000L

  /** Where run.sh collects the traces. */
  private def Directory: Path = Paths.get(sys.env("ZOF_TRACE_DIR"))

  /** A call on a thread of its own. */
  final class Call[A] private[Run] (name: String, body: => A) {
    private val answer = new CompletableFuture[Either[Throwable, A]]
    private val thread = new Thread(
      () =>
        answer.complete(
          try Right(body)
          catch { case t: Throwable => Left(t) }
        ): Unit,
      name
    )
    thread.setDaemon(true)
    thread.start()

    def result(): Either[Throwable, A] = answer.get(Patience, TimeUnit.MILLISECONDS)
  }

  /** A thread that is held before a step. */
  final class Held private[Run] (hold: Hold) {

    /** Waits until the thread is there. */
    def reached(): this.type = { hold.awaitReached(Patience); this }
    def release(): Unit      = hold.release()
  }

  /** @param polling
    *   the poll interval; a factory-built provider without one has no watchdog and polls once in five minutes
    * @param staleAfter
    *   only with a watchdog
    * @param overlapInits
    *   an `initialize()` starts before an earlier `initialize()` or `shutdown()` is over
    * @param synchronousDispatch
    *   the consumer waits for the event endpoint's answer
    */
  final case class Config(
    owning: Boolean,
    polling: Option[Duration] = Some(Duration.ofMillis(100)),
    staleAfter: Duration = Duration.ofSeconds(60),
    initWait: Duration = Duration.ofSeconds(15),
    blockingTimeout: Duration = Duration.ofSeconds(10),
    overlapInits: Boolean = false,
    queueCapacity: Int = 1000,
    batchSize: Int = 10,
    closeTimeout: Duration = Duration.ofSeconds(3),
    synchronousDispatch: Boolean = false,
    requestTimeout: Duration = Duration.ofSeconds(10)
  ) {
    def watch: Boolean = owning && polling.isDefined
  }

  val FactoryBuilt: Config  = Config(owning = true)
  val CallerManaged: Config = Config(owning = false)

  /** Runs `scenario` on a provider that was just constructed. `service` says what the first requests get. */
  def apply[A](name: String, note: String, config: Config)(service: Service => Unit)(scenario: Run => A): A = {
    val remote   = new Service(s"trace-$name")
    val recorder = new Recorder(config.watch, config.queueCapacity)
    service(remote)
    val run =
      if (config.owning) factoryBuilt(name, note, config, recorder, remote)
      else callerManaged(name, note, config, recorder, remote)
    try {
      val answer   = scenario(run)
      val problems = recorder.problems().asScala
      require(problems.isEmpty, problems.mkString(s"$name: ", "; ", ""))
      answer
    } finally run.takeDown()
  }

  private def factoryBuilt(name: String, note: String, config: Config, recorder: Recorder, service: Service): Run = {
    val events = OptimizelyEvents.Batched.default
      .withBatchSize(config.batchSize)
      .withCloseTimeout(config.closeTimeout)
    val base = OptimizelyProviderConfig(service.sdkKey)
      .withDatafileUrl(service.url)
      .withInitWait(config.initWait)
      .withBlockingTimeout(config.blockingTimeout)
      .withEvents(events)
    val settings          = config.polling.fold(base)(base.withPollingInterval(_).withStaleAfter(config.staleAfter))
    val (scope, provider) = recorder.constructing { () =>
      unsafeRun(for {
        scope    <- Scope.make
        provider <- scope.extend[Any](
          OptimizelyProvider.scoped(
            settings,
            Some(datafileClient(config, recorder)),
            Some(eventHandler(config, recorder, service))
          )
        )
      } yield (scope, provider))
    }
    new Run(name, note, config, recorder, service, provider, () => unsafeRun(scope.close(Exit.unit)), None)
  }

  /** The client is wired as `OptimizelyProvider.buildClient` does it, with one notification center for both parts. */
  private def callerManaged(name: String, note: String, config: Config, recorder: Recorder, service: Service): Run = {
    val center  = SdkParts.notificationCenter(recorder)
    val builder = HttpProjectConfigManager
      .builder()
      .withSdkKey(service.sdkKey)
      .withUrl(service.url)
      .withNotificationCenter(center)
      .withBlockingTimeout(config.blockingTimeout.toMillis, TimeUnit.MILLISECONDS)
      .withOptimizelyHttpClient(datafileClient(config, recorder))
    config.polling.foreach(d => builder.withPollingInterval(d.toMillis, TimeUnit.MILLISECONDS))
    val manager = builder.build(true)
    recorder.manager(manager)
    val client = Optimizely.builder().withConfigManager(manager).withNotificationCenter(center).build()
    // What `fromOptimizelyClient` does, with an `initWait` that a test can wait out.
    val provider =
      recorder.constructing(() => new OptimizelyFeatureProvider(client, config.initWait, closeOnShutdown = false))
    new Run(name, note, config, recorder, service, provider, () => (), Some(client))
  }

  private def datafileClient(config: Config, recorder: Recorder): OptimizelyHttpClient = {
    val client = TestHttpClient.failFast(timeoutMillis = config.requestTimeout.toMillis.toInt)
    // With a watchdog the provider wraps the client itself, and that wrapper records.
    if (config.watch) client else RecordingHttpClient.wrapping(client, recorder)
  }

  /** The SDK's own event handler. Its client sends everything to the run's service. */
  private def eventHandler(config: Config, recorder: Recorder, service: Service): EventHandler = {
    val client = RedirectingHttpClient.toLocalhost(service.port)
    val async  = AsyncEventHandler
      .builder()
      .withCloseTimeout(config.closeTimeout.toMillis, TimeUnit.MILLISECONDS)
      .withOptimizelyHttpClient(client)
      .build()
    val handler = if (config.synchronousDispatch) new SynchronousDispatch(async, service.eventsUrl) else async
    SdkParts.eventHandler(recorder, handler, client)
  }

  /** Posts a batch on the calling thread and waits for the answer, as a handler without a queue of its own does. */
  final private class SynchronousDispatch(async: AsyncEventHandler, url: String)
      extends EventHandler
      with AutoCloseable {
    private val http = HttpClient.newHttpClient()

    override def dispatchEvent(event: LogEvent): Unit = {
      val request = HttpRequest.newBuilder(URI.create(url)).POST(HttpRequest.BodyPublishers.ofString(event.getBody))
      try http.send(request.build(), HttpResponse.BodyHandlers.discarding()): Unit
      catch { case _: InterruptedException => Thread.currentThread().interrupt() }
    }

    override def close(): Unit = async.close()
  }

  private def unsafeRun[A](effect: ZIO[Any, Any, A]): A =
    Unsafe.unsafe { implicit unsafe =>
      Runtime.default.unsafe.run(effect).getOrThrowFiberFailure()
    }
}
