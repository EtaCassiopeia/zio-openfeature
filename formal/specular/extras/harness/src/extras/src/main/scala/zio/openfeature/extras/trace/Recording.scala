package zio.openfeature.extras.trace

import java.nio.file.{Files, Path}
import java.util.concurrent.{ConcurrentLinkedQueue, CountDownLatch, TimeUnit}
import scala.jdk.CollectionConverters._

/** One line of a trace: a step of the code, or a look at one of its cells, and the interval it lies in.
  *
  * A field may be a function: it is called when the run is written, so that describing a config costs the run nothing.
  */
final case class Record(tid: String, event: String, start: Long, end: Long, fields: Seq[(String, Any)], emitted: Long) {
  def apply(field: String): Any =
    fields.collectFirst { case (`field`, v) => Json.value(v) }.getOrElse(sys.error(s"$event has no $field"))
}

/** The records of one run of one scenario.
  *
  * Each JVM thread writes to a list of its own that no other thread writes to: there is no lock and no shared counter
  * between the accesses that are recorded. `harness/merge.py` puts the lists together.
  */
final class Recording {
  import Recording._

  private val lists = new ConcurrentLinkedQueue[OwnList]()
  private val own   = ThreadLocal.withInitial[OwnList] { () =>
    val l = new OwnList(Thread.currentThread.getName); lists.add(l); l
  }
  private val problems = new ConcurrentLinkedQueue[String]()

  @volatile private var gates: Map[(String, String), Gate] = Map.empty

  def add(r: Record): Unit = own.get.add(r)

  /** Gives the calling thread its list before it has anything to record, so that its first record costs no more than
    * others.
    */
  def enter(): Unit = { own.get; () }

  /** A record of something that is no logical thread's own step: a look, a change of a file. */
  def put(tid: String, event: String, start: Long, end: Long, fields: (String, Any)*): Unit =
    add(Record(tid, event, start, end, fields, now()))

  /** Runs `body` as the logical thread `tid`. */
  def as[A](tid: String, role: Role)(body: => A): A = Work.on(Some(new Work(this, tid, role)))(body)

  /** A name for a call that has none, unlike any other of the run. It takes no shared counter: the JVM thread is part
    * of it.
    */
  def fresh(prefix: String): String = own.get.fresh(prefix)

  def records: List[Record]         = lists.asScala.toList.flatMap(_.inOrder).sortBy(r => (r.start, r.emitted))
  def of(tid: String): List[Record] = records.filter(_.tid == tid)
  def has(tid: String, event: String): Boolean = records.exists(r => r.tid == tid && r.event == event)
  def last(tid: String): Long                  = of(tid).map(_.end).max

  /** Something went wrong on a thread of the code under test, where an exception would become part of the run. */
  def problem(what: String): Unit = { problems.add(what); () }
  def problemsSoFar: List[String] = problems.asScala.toList

  /** Holds the logical thread `tid` when it gets to `point`, until the gate is opened: as if it were preempted there. A
    * point is an event's name, right after its record, or one that the code calls `reached` with.
    */
  def hold(tid: String, point: String): Gate = {
    val gate = new Gate(s"$tid at $point")
    gates = gates + ((tid, point) -> gate)
    gate
  }
  def reached(tid: String, point: String): Unit = {
    val held = gates
    if (held.nonEmpty) held.get((tid, point)).foreach(_.pass(this))
  }

  /** Lets go of what the scenario has left hanging, once the run is written. */
  def whenWritten(release: => Unit): Unit          = releases = (() => release) :: releases
  @volatile private var releases: List[() => Unit] = Nil
  private[trace] def releaseAll(): Unit            = releases.foreach(_())

  /** The share of the pairs of records of different logical threads whose intervals overlap. */
  def overlap: Double = {
    val pairs = records
      .combinations(2)
      .collect { case List(a, b) if a.tid != b.tid => a.start <= b.end && b.start <= a.end }
      .toList
    if (pairs.isEmpty) 0 else pairs.count(identity).toDouble / pairs.size
  }

  /** One file for each JVM thread, with the readings of the clock as they are. Replaces what the folder has. */
  def write(folder: Path, config: Seq[(String, Any)]): Unit = {
    Files.createDirectories(folder)
    Option(folder.toFile.listFiles).toList.flatten.foreach(f => Files.delete(f.toPath))
    Files.writeString(folder.resolve("config.json"), Json.of(config) + "\n")
    lists.asScala.zipWithIndex.foreach { case (l, n) =>
      val lines = l.inOrder.zipWithIndex.map { case (r, i) =>
        Json.of(
          Seq(
            "tid"       -> r.tid,
            "event"     -> r.event,
            "start"     -> r.start,
            "end"       -> r.end,
            "emitted"   -> r.emitted,
            "index"     -> i,
            "jvmThread" -> l.jvmThread,
            "fields"    -> r.fields
          )
        )
      }
      Files.writeString(folder.resolve(s"thread-$n.ndjson"), lines.map(_ + "\n").mkString)
    }
  }
}

object Recording {
  def now(): Long = System.nanoTime()

  @volatile private var current: Option[Recording] = None

  /** The run that is under way. An instance under test takes it when it is built and keeps it, so a call that one run
    * leaves hanging does not write into the next one.
    */
  def active: Option[Recording] = current
  def begin(): Recording        = { val r = new Recording; current = Some(r); r }
  def end(): Unit               = current = None

  final private class OwnList(val jvmThread: String) {
    @volatile private var latestFirst: List[Record] = Nil
    private var names: Map[String, Int]             = Map.empty
    def add(r: Record): Unit                        = latestFirst = r :: latestFirst
    def inOrder: List[Record]                       = latestFirst.reverse
    def fresh(prefix: String): String               = {
      val n = names.getOrElse(prefix, 0) + 1
      names = names.updated(prefix, n)
      s"$prefix@${Thread.currentThread.threadId}.$n"
    }
  }
}

/** What a logical thread is, which decides the event that an access to a cell is recorded as. */
sealed trait Role
object Role {
  case object Start  extends Role // initialize() of the instance for one domain
  case object Stop   extends Role // shutdown() of the instance
  case object Client extends Role // an evaluation through the SDK's client
  case object Direct extends Role // an evaluation that calls the getter of the instance
  case object Reader extends Role // someone who reads the provider itself
  case object Load   extends Role // a reload(), or another ConfigFactory.load()
  case object Flag   extends Role // an evaluation of a HOCON flag
  case object Call   extends Role // attach() or detach() of a channel
}

/** One sequential piece of work of a run, whatever JVM threads it moves to: the `tid` of its records.
  *
  * @param channel
  *   for a call of `attach()` or `detach()`, the name of the channel it is made on
  */
final class Work(val run: Recording, val tid: String, val role: Role, val channel: String = "") {
  import Recording.now

  /** The end of its last record, or the time its call began. */
  @volatile var last: Long = now()
  val began: Long          = last

  /** When the SDK's manager was asked to start the provider, until the provider is called. */
  var askedAt: Option[Long] = None

  /** What an evaluation met on its way. */
  var hooks: Option[Access]        = None
  var answer: Option[Access]       = None
  var getter: Option[(Long, Long)] = None
  var hookRan: Boolean             = false

  /** The last read of `configRef`. */
  var config: (Long, Long) = (0L, 0L)

  /** Whether a call on a channel has got as far as the delegate. */
  var reachedDelegate: Boolean = false

  def put(event: String, start: Long, end: Long, fields: (String, Any)*): Unit = {
    run.put(tid, event, start, end, fields: _*)
    last = end
    run.reached(tid, event)
  }
  def instant(event: String, fields: (String, Any)*): Unit = { val t = now(); put(event, t, t, fields: _*) }

  /** A step between the last record and now. */
  def since(event: String, fields: (String, Any)*): Unit = put(event, last, now(), fields: _*)
}

object Work {
  private val here = new ThreadLocal[Option[Work]] { override def initialValue(): Option[Work] = None }

  /** What the calling thread is at work on, if it belongs to a run. */
  def current: Option[Work] = here.get

  def on[A](work: Option[Work])(body: => A): A = {
    val before = here.get
    here.set(work)
    try body
    finally here.set(before)
  }
}

/** One read of a cell, and whether it held a delegate. */
final case class Access(start: Long, end: Long, active: Boolean)

/** Where a thread is held. */
final class Gate(what: String) {
  private val arrived = new CountDownLatch(1)
  private val open    = new CountDownLatch(1)

  def pass(run: Recording): Unit = {
    arrived.countDown(); if (!open.await(20, TimeUnit.SECONDS)) run.problem(s"nobody let go: $what")
  }
  def awaitHeld(): Unit = if (!arrived.await(20, TimeUnit.SECONDS)) sys.error(s"never got there: $what")
  def letGo(): Unit     = open.countDown()
}

object Json {

  /** The value itself, for a field that was to be described later. */
  def value(v: Any): Any = v match {
    case later: Function0[_] => later()
    case now                 => now
  }

  def of(v: Any): String = value(v) match {
    case b: Boolean     => b.toString
    case i: Int         => i.toString
    case l: Long        => l.toString
    case s: String      => "\"" + s.flatMap(c => if (c == '"' || c == '\\') s"\\$c" else c.toString) + "\""
    case fields: Seq[_] =>
      fields
        .map { case (k, x) => s"${of(k)}:${of(x)}"; case other => sys.error(s"not a field: $other") }
        .mkString("{", ",", "}")
    case names: Set[_] => names.map(of).mkString("[", ",", "]")
    case other         => sys.error(s"no JSON for $other")
  }
}
