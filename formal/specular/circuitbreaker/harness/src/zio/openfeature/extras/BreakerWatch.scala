package zio.openfeature.extras

import com.sun.jdi.event._
import com.sun.jdi.request.{EventRequest, EventRequestManager}
import com.sun.jdi.{
  Bootstrap,
  BooleanValue,
  ClassType,
  InvocationException,
  Location,
  Method,
  ObjectReference,
  ThreadReference,
  VMDisconnectedException,
  VirtualMachine,
  Value => Mirror
}

import java.io.ByteArrayOutputStream
import java.util.concurrent.{ConcurrentLinkedQueue, Executors, TimeUnit}
import scala.jdk.CollectionConverters._

/** Runs a scenario in a JVM of its own under a debugger, for the steps no test can see: the breaker's reads and
  * compareAndSets, and the taking of `emissionLock`. The classes there are the unmodified ones.
  *
  * A stop holds only the thread that made it. The debugger then calls the recorder (`BreakerTrace`) on that thread, so
  * a step is recorded, and can be held, by the thread that takes it, with the value the code itself got.
  */
object BreakerWatch {

  final case class Outcome(exit: Int, output: String, problems: List[String])

  private val Recorder = "zio.openfeature.extras.BreakerTrace"
  private val Provider = "zio.openfeature.extras.CircuitBreakerProvider"

  def run(main: String, args: Seq[String], seconds: Long): Outcome = {
    val connector = Bootstrap.virtualMachineManager().defaultConnector()
    val settings  = connector.defaultArguments()
    settings.get("options").setValue("-cp \"" + java.lang.System.getProperty("java.class.path") + "\"")
    settings.get("main").setValue((main +: args.map(a => "\"" + a + "\"")).mkString(" "))
    val vm      = connector.launch(settings)
    val process = vm.process()
    val output  = new ByteArrayOutputStream
    val readers = Seq(process.getInputStream, process.getErrorStream).map { from =>
      start("output")(from.transferTo(output): Unit)
    }
    val timer = start("time limit") {
      if (!process.waitFor(seconds, TimeUnit.SECONDS)) process.destroyForcibly(): Unit
    }
    val watch = new Watch(vm)
    watch.follow()
    timer.join()
    readers.foreach(_.join())
    Outcome(process.waitFor(), output.toString("UTF-8"), watch.problems.asScala.toList)
  }

  private def start(name: String)(body: => Unit): Thread = {
    val t = new Thread(() => body, s"breaker-watch $name")
    t.setDaemon(true)
    t.start()
    t
  }

  final private class Watch(vm: VirtualMachine) {
    val problems = new ConcurrentLinkedQueue[String]

    private val requests: EventRequestManager = vm.eventRequestManager()
    // A stopped thread can be held for long, so each stop is handled on a thread of its own.
    private val handlers = Executors.newCachedThreadPool { (r: Runnable) =>
      val t = new Thread(r, "breaker-watch stop")
      t.setDaemon(true)
      t
    }

    def follow(): Unit = {
      val prepared = requests.createClassPrepareRequest()
      prepared.addClassFilter(Recorder)
      prepared.enable()
      var running = true
      while (running) {
        val events = vm.eventQueue().remove()
        val stops  = events.asScala.toList.collect { case e: LocatableEvent => e }
        events.asScala.foreach {
          case _: VMDeathEvent | _: VMDisconnectEvent => running = false
          case p: ClassPrepareEvent                   =>
            stopAt(method(p.referenceType().asInstanceOf[ClassType], "watch").location(), None)(e => arm(e.thread()))
          case _ => ()
        }
        // The events of one set are of one thread, which goes on once all of them are handled.
        if (stops.nonEmpty) handlers.execute { () =>
          stops.foreach(e => reporting(e.request().getProperty("act").asInstanceOf[LocatableEvent => Unit](e)))
          reporting(events.resume())
        }
        else if (running) reporting(events.resume())
      }
      handlers.shutdownNow(): Unit
    }

    private def reporting(body: => Unit): Unit =
      try body
      catch {
        case _: VMDisconnectedException => () // the scenario has ended with this thread stopped
        case e: InvocationException => problems.add(s"the recorder threw ${e.exception().referenceType().name()}"): Unit
        case e: Throwable           => problems.add(e.toString): Unit
      }

    /** `BreakerTrace.watch(state, gate, lane)` has been called: stop at what the wrapper does from now on. */
    private def arm(t: ThreadReference): Unit = {
      val frame      = t.frame(0)
      val recorder   = frame.thisObject()
      val references = frame.getArgumentValues.asScala.map(_.asInstanceOf[ObjectReference])
      val provider   = vm.classesByName(Provider).get(0).asInstanceOf[ClassType]

      def tell(what: String, args: Mirror*)(t: ThreadReference): Unit =
        recorder.invokeMethod(
          t,
          method(recorder.referenceType().asInstanceOf[ClassType], what),
          args.asJava,
          ObjectReference.INVOKE_SINGLE_THREADED
        ): Unit

      /** Stops a thread before and after the method `name` of `on`. `after` gets the arguments and the result. */
      def around(on: ObjectReference, m: Method)(before: (ThreadReference, Seq[Mirror]) => Unit)(
        after: (ThreadReference, Seq[Mirror], Mirror) => Unit
      ): Unit =
        stopAt(m.location(), Some(on)) { e =>
          val args = e.thread().frame(0).getArgumentValues.asScala.toSeq
          // `current(permit)` reads the state for the operations that a permit guards.
          val from = e.thread().frame(1)
          val all  = args ++ (if (from.location().method().name() == "current") from.getArgumentValues.asScala else Nil)
          before(e.thread(), all)
          val exit = requests.createMethodExitRequest()
          exit.addThreadFilter(e.thread())
          exit.addClassFilter(m.declaringType())
          exit.addInstanceFilter(on)
          act(exit) {
            case x: MethodExitEvent if x.method() == m =>
              requests.deleteEventRequest(exit)
              after(x.thread(), all, x.returnValue())
            case _ => ()
          }
        }

      val state = references(0)
      around(state, method(state, "get"))((t, _) => tell("beforeRead")(t)) { (t, args, read) =>
        tell("read", read, args.headOption.orNull)(t)
      }
      around(state, method(state, "compareAndSet"))((t, _) => tell("beforeSwap")(t)) { (t, args, won) =>
        tell("swapped", args(1), won.asInstanceOf[BooleanValue])(t)
      }
      val gate = references(1)
      around(gate, method(gate, "get"))((t, _) => tell("beforeGate")(t))((t, _, last) => tell("gateRead", last)(t))
      around(gate, method(gate, "compareAndSet"))((t, _) => tell("beforeGateCas")(t)) { (t, args, won) =>
        tell("gateSwapped", args(1), won.asInstanceOf[BooleanValue])(t)
      }
      val lane = references(2)
      val hand = lane.referenceType().methodsByName("enqueue").asScala.find(_.argumentTypeNames().size == 4).get
      around(lane, hand)((t, args) => tell("beforeEnqueue", args.head)(t))((t, _, _) => tell("enqueued")(t))

      stopAt(method(provider, "protect").location(), None)(e => tell("atProtect")(e.thread()))
      stopAt(insideLock(method(provider, "onDelegateEvent")), None) { e =>
        tell("locked", e.thread().frame(0).getArgumentValues.get(0))(e.thread())
      }
      // The bodies `initialize` hands to `doInitialize`: the call of the delegate's.
      provider.methods().asScala.filter(m => m.name().contains("initialize") && m.name().contains("anonfun")).foreach {
        m =>
          stopAt(m.location(), None)(e => tell("beforeInitialize")(e.thread()))
      }
    }

    private def stopAt(where: Location, on: Option[ObjectReference])(stop: LocatableEvent => Unit): Unit = {
      val r = requests.createBreakpointRequest(where)
      on.foreach(r.addInstanceFilter)
      act(r)(stop)
    }

    private def act(r: EventRequest)(stop: LocatableEvent => Unit): Unit = {
      r.setSuspendPolicy(EventRequest.SUSPEND_EVENT_THREAD)
      r.putProperty("act", stop)
      r.enable()
    }

    private def method(of: ClassType, name: String): Method       = of.methodsByName(name).get(0)
    private def method(of: ObjectReference, name: String): Method = of.referenceType().methodsByName(name).get(0)

    /** The first instruction after the method's `monitorenter`. The recorder checks that the lock is held there. */
    private def insideLock(m: Method): Location = {
      val monitorenter = 0xc2.toByte
      m.locationOfCodeIndex(m.bytecodes().indexOf(monitorenter).toLong + 1)
    }
  }
}
