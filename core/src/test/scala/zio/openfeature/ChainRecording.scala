package zio.openfeature

import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicBoolean

import scala.jdk.CollectionConverters._

import zio._
import zio.test.TestAspect
import zio.openfeature.internal.{LifecycleProbe, LongAwareMultiProvider, StatusAfterInit}
import zio.openfeature.testkit.TraceProbe
import dev.openfeature.sdk.{
  EventProviderAccess,
  FeatureProvider,
  ProviderEvent => OFProviderEvent,
  ProviderEventDetails
}

/** Records the runs of the multi-provider chains a spec builds, for `formal/multiprovider/validate.py`, when
  * `ZOF_TRACE=1`, under `multiprovider/` in the trace directory. With tracing off [[chain]] builds a plain chain and
  * [[attach]] attaches as `EventProviderAccess` does.
  *
  * A spec holds one, builds its chains with `chain`, attaches an owner with `attach` and adds `written` to its aspects,
  * which writes every chain's run once the spec is over. The recorder is the chain's owner: it takes the chain's
  * channel when the test attaches, else when the chain first initializes, and a chain that something else owns by then
  * (an API, a wrapper, an outer chain) is written as not modelled.
  *
  * Shared (cross-compiled) test source dir: braces only.
  */
final private[openfeature] class ChainRecording(name: String) {
  import ChainRecording._

  private val runs = new ConcurrentLinkedQueue[Run]()

  def chain(members: FeatureProvider*): LongAwareMultiProvider =
    if (!TraceProbe.enabled) new LongAwareMultiProvider(members.toList.asJava, MultiProviderStrategy.FirstMatch)
    else {
      val run = new Run(members.toList)
      runs.add(run)
      run.chain
    }

  def attach(chain: FeatureProvider, onEvent: (OFProviderEvent, ProviderEventDetails) => Unit): Unit =
    runs.asScala.find(_.chain eq chain) match {
      case Some(run) => run.attach(onEvent)
      case None      => EventProviderAccess.attach(chain, onEvent)
    }

  def written: TestAspect[Nothing, Any, Nothing, Any] = TestAspect.afterAll(
    ZIO.attemptBlocking(settle()).ignore *> ZIO.foreachDiscard(runs.asScala.toList)(_.write(name))
  )

  // An emission may still be on its way when the last test ends. Waits, bounded, until nothing more is recorded.
  private def settle(): Unit = {
    def recorded = runs.asScala.toList.map(_.size)
    var last     = List.empty[Int]
    var rounds   = 0
    while (recorded != last && rounds < 25) {
      last = recorded
      rounds += 1
      Thread.sleep(200)
    }
  }
}

private[openfeature] object ChainRecording {

  /** A member that says what it saw, for the run's last line: whether it is up and how often its `shutdown()` was
    * called.
    */
  trait Observed {
    def isUp: Boolean
    def shutdownCalls: Int
  }

  final private class Run(members: List[FeatureProvider]) {
    private val trace                                                              = TraceProbe.recording
    private val taken                                                              = new AtomicBoolean(false)
    @volatile private var foreign                                                  = false
    @volatile private var told                                                     = ""
    @volatile private var forward: (OFProviderEvent, ProviderEventDetails) => Unit = (_, _) => ()

    private val probe: LifecycleProbe = new LifecycleProbe {
      def at(point: LifecycleProbe.Point): UIO[Unit] =
        ZIO.succeed(point match {
          case _: LifecycleProbe.Point.ChainBegin => own()
          case _                                  => ()
        }) *> trace.at(point)
    }

    val chain: LongAwareMultiProvider =
      new LongAwareMultiProvider(members.asJava, MultiProviderStrategy.FirstMatch, probe)

    trace.note(
      "Begin",
      "members" -> members.size.toString,
      "twice"   -> members.indices.exists(i => members.drop(i + 1).exists(_ eq members(i))).toString,
      "nested"  -> members.exists(_.isInstanceOf[LongAwareMultiProvider]).toString,
      "stated"  -> members.exists(StatusAfterInit.isStatedBy).toString
    )

    def size: Int = trace.size

    def attach(onEvent: (OFProviderEvent, ProviderEventDetails) => Unit): Unit = {
      forward = onEvent
      own()
    }

    private def own(): Unit =
      if (taken.compareAndSet(false, true))
        try EventProviderAccess.attach(chain, (event, details) => deliver(event, details))
        catch { case _: IllegalStateException => foreign = true }

    // Recorded once the owner's callback has returned: the chain's lane waits for it until then.
    private def deliver(event: OFProviderEvent, details: ProviderEventDetails): Unit =
      try forward(event, details)
      finally {
        val kind = event match {
          case OFProviderEvent.PROVIDER_CONFIGURATION_CHANGED => "CONFIG"
          case OFProviderEvent.PROVIDER_READY                 => "READY"
          case OFProviderEvent.PROVIDER_STALE                 => "STALE"
          case _                                              => "ERROR"
        }
        if (kind != "CONFIG") told = kind
        trace.note("Deliver", "kind" -> kind)
      }

    @scala.annotation.nowarn("msg=deprecated")
    def write(name: String): UIO[Unit] = ZIO.suspendSucceed {
      trace.note(
        "End",
        "status" -> chain.getState.toString,
        "owner"  -> told,
        "up"     -> members
          .map {
            case member: Observed => member.isUp.toString
            case _                => ""
          }
          .mkString(","),
        "shutdowns" -> members
          .map {
            case member: Observed => member.shutdownCalls.toString
            case _                => ""
          }
          .mkString(","),
        "unmodelled" -> (if (foreign) "the chain's owner is not the recorder" else "")
      )
      val id = java.util.UUID.randomUUID().toString.take(8)
      trace.write(s"$name-$id", TraceProbe.directory.resolve("multiprovider"))
    }
  }
}
