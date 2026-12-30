package zio.openfeature.extras.trace

import Recording.now

/** What the copy of `DeferredProvider` calls around each access to `stateRef` and after each call it makes.
  *
  * Every method takes the operation by name, runs it once between two readings of the clock and returns what it
  * returned. On a thread that works for no run, it does only that.
  */
final private[extras] class DeferredTrace {
  import DeferredTrace.name

  private val run = Recording.active

  /** `initialize(ctx, domain)`. The domain names the logical thread: a chain calls its members on threads of its own.
    */
  def start(domain: String)(body: => Unit): Unit = {
    val entered = now()
    Work.current.filter(_.role == Role.Start).orElse(run.map(new Work(_, domain, Role.Start))) match {
      case None              => body
      case some @ Some(work) =>
        work.askedAt.foreach(work.put("InitGuard", _, entered, "was" -> false)) // the provider was called
        work.askedAt = None
        Work.on(some)(body)
    }
  }

  def claim(swap: => Boolean)(cell: => Any): Boolean   = swapped("Claim", swap, cell)
  def publish(swap: => Boolean)(cell: => Any): Boolean = swapped("Publish", swap, cell)

  private def swapped(event: String, swap: => Boolean, cell: => Any): Boolean =
    Work.current.fold(swap) { work =>
      val a   = now()
      val won = swap
      work.put(event, a, now(), "won" -> won)
      if (won) look(work, cell)
      won
    }

  /** The read of a start that did not get the claim. */
  def losingRead[S](get: => S): S =
    Work.current.fold(get) { work =>
      val a    = now()
      val cell = get
      work.put("LosingRead", a, now(), "shutdown" -> (name(cell) == "Shutdown"))
      cell
    }

  /** A call that returned. If it throws there is no record: what the class does about it follows. */
  def returns[A](event: String)(call: => A): A = {
    val result = call
    Work.current.foreach(_.instant(event))
    result
  }

  /** A `set` after a failure, and the cell read back. */
  def stores(event: String)(set: => Unit)(cell: => Any): Unit =
    Work.current.fold(set) { work =>
      val a = now()
      set
      val b = now()
      work.put(event, a, b, "cell" -> name(cell))
    }

  /** A call of the delegate's `shutdown()`, however it ends. */
  def ends(event: String)(call: => Unit): Unit =
    Work.current.fold(call) { work =>
      try call
      catch { case t: Throwable => work.instant(event, "threw" -> true); throw t }
      work.instant(event, "threw" -> false)
    }

  /** `shutdown()`, whoever calls it: each call is a logical thread of its own. */
  def shutdownCall(body: => Unit): Unit =
    run.fold(body)(r => r.as(r.fresh("s"), Role.Stop)(ends("ShutdownReturn")(body)))

  def swap[S](getAndSet: => S)(cell: => Any): S =
    Work.current.fold(getAndSet) { work =>
      val a   = now()
      val was = getAndSet
      work.put("ShutdownSwap", a, now(), "was" -> name(was))
      look(work, cell)
      was
    }

  /** One of the reads that answer a caller. Who is calling decides what it is: a reader, or one step of an evaluation,
    * which the test records when it knows how the evaluation went on.
    */
  def read[S](call: String)(get: => S): S =
    Work.current.fold(get) { work =>
      val a      = now()
      val cell   = get
      val access = Access(a, now(), name(cell) == "Active")
      (work.role, call) match {
        case (Role.Reader, _) => work.put("Read", a, access.end, "call" -> call, "ready" -> access.active)
        case (Role.Client, "getProviderHooks")            => work.hooks = Some(access)
        case (Role.Client | Role.Direct, "getEvaluation") => work.answer = Some(access)
        case _                                            => ()
      }
      cell
    }

  /** What the cell holds right after a step has written it. */
  private def look(work: Work, cell: => Any): Unit = {
    val a = now()
    val s = cell
    work.put("SawCell", a, now(), "cell" -> name(s))
  }
}

private[extras] object DeferredTrace {

  /** A state of the class by the name it has there. Its type is private to the class. */
  def name(state: Any): String = state match {
    case s: Product => s.productPrefix
    case other      => sys.error(s"not a state of DeferredProvider: $other")
  }
}
