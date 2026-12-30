package zio.openfeature.extras.trace

import com.typesafe.config.ConfigFactory
import dev.openfeature.sdk.{Client, FlagEvaluationDetails, OpenFeatureAPI, SdkInternals}
import zio.{Runtime, Task, Unsafe, ZIO}
import zio.openfeature.extras.HoconProvider
import zio.test._
import Recording.now

/** A `HoconProvider` on a file of its own, registered with an API of its own, and the calls that a scenario makes.
  *
  * @param getter
  *   how the flag is read: one of the three getters for numbers, the same for the whole run
  */
final class HoconWorld(val recording: Recording, getter: HoconWorld.Getter = HoconWorld.AsInt) extends Driver {
  ConfigLibrary.reset()
  val provider: HoconProvider = HoconProvider("feature-flags")

  private val api = OpenFeatureAPI.createIsolated()
  api.setProviderAndWait("hocon", provider)
  recording.whenWritten(api.shutdown())

  private var version = 0

  def changeFile(content: Content): Unit = {
    version += 1
    val (a, b) = ConfigLibrary.replaceFile(version, content)
    recording.put("writer", "ChangeFile", a, b, "v" -> version, "c" -> content.name)
  }

  def changeOverride(pv: Int): Unit = {
    val (a, b) = ConfigLibrary.setOverride(pv)
    recording.put("setter", "ChangeProperty", a, b, "pv" -> pv)
  }

  private def reloading(id: String): Task[Unit] = recording.as(id, Role.Load)(provider.reload())

  def reload(id: String): Unit = {
    val effect = reloading(id)
    val exit   = Unsafe.unsafe(implicit u => Runtime.default.unsafe.run(effect))
    val t      = now()
    recording.put(id, "ReturnFromReload", t, t, "ok" -> exit.isSuccess)
  }

  /** A `reload()` whose fiber is interrupted while `held` keeps it inside the load. */
  def interruptedReload(id: String, held: Gate): Unit = Unsafe.unsafe { implicit u =>
    val runtime = Runtime.default.unsafe
    val fiber   = runtime.fork(reloading(id))
    held.awaitHeld()
    runtime.run(fiber.interruptFork).getOrThrowFiberFailure()
    held.letGo()
    val exit = runtime.run(fiber.await).getOrThrowFiberFailure()
    if (exit.isInterrupted) recording.put(id, "AbandonReload", recording.last(id), now())
    else sys.error(s"$id was not interrupted: $exit")
  }

  /** `ConfigFactory.load()` as other code of the application calls it. */
  def otherLoad(id: String): Unit = recording.as(id, Role.Load) {
    HoconTrace.loaded(ConfigFactory.load()): Unit
  }

  /** The flag as the application gets it from the SDK, which turns what the getter throws into an error code. */
  def evaluate(id: String): Unit = recording.as(id, Role.Flag) {
    val details = getter.read(api.getClient("hocon"))
    val work    = Work.current.getOrElse(sys.error("no logical thread"))
    Option(details.getErrorCode) match {
      case None        => work.instant("SawAnswer", "code" -> "VALUE", "v" -> details.getValue.intValue)
      case Some(error) => work.instant("SawAnswer", "code" -> error.toString, "v" -> 0)
    }
  }

  def look(): Unit = {
    probe("SawState")(provider.getState)(s => Seq("state" -> s.toString))
    probe("SawConfig")(SdkInternals.cell(provider, classOf[HoconProvider], "configRef")) {
      case c: com.typesafe.config.Config => Seq("cfg" -> (() => HoconTrace.describe(c)))
      case other                         => sys.error(s"not a config: $other")
    }
    probe("SawPublished")(HoconTrace.publishedProperties)(p => Seq("pv" -> (() => HoconTrace.overrideIn(p.toConfig))))
  }

  val config: Seq[(String, Any)] = Seq("component" -> "hocon")

  def answers(id: String): (Any, Any) = { val r = recording.of(id).last; (r("code"), r("v")) }
}

object HoconWorld {
  final class Getter(val read: Client => FlagEvaluationDetails[_ <: Number])
  val AsInt    = new Getter(_.getIntegerDetails("group.flag", -1))
  val AsLong   = new Getter(_.getLongDetails("group.flag", -1L))
  val AsDouble = new Getter(_.getDoubleDetails("group.flag", -1.0))
}

object HoconScenarios {
  import Content._
  import HoconWorld._

  val all: Spec[Any, Throwable] = suite("HoconProvider")(
    suite("free running")(
      mixes.zipWithIndex.map { case ((contents, property), i) => reloads(i + 1, contents, property) } ++ (1 to 2).map(
        contended
      ): _*
    ),
    suite("an evaluation between two configs (Scenario 1)")(
      betweenReads("hocon-key-removed-between-reads", Absent, AsInt, "GENERAL"),
      betweenReads("hocon-key-null-between-reads", Null, AsLong, "GENERAL"),
      betweenReads("hocon-parent-scalar-between-reads", ScalarParent, AsDouble, "TYPE_MISMATCH"),
      betweenReads("hocon-key-retyped-between-reads", Retyped, AsInt, "TYPE_MISMATCH")
    ),
    suite("reloads that overlap (Scenario 2)")(
      olderInstalledLast,
      joinsRunningLoad,
      errorAfterSuccess,
      failureStoredLast
    ),
    badBlock,
    abandoned
  ) @@ TestAspect.beforeAll(ZIO.attempt(ConfigLibrary.install())) @@ TestAspect.afterAll(
    ZIO.succeed(ConfigLibrary.remove())
  )

  /** The changes of the file while two reloads run, and whether the override changes too. A block that is no object
    * would be hidden by the override.
    */
  private def mixes: Seq[(List[Content], Boolean)] = Seq(
    List(Value, Absent)         -> true,
    List(Null, Value)           -> false,
    List(ScalarParent, Retyped) -> true,
    List(Broken, Value)         -> false,
    List(Value, Broken)         -> true,
    List(BadBlock, Value)       -> false,
    List(Absent, Value)         -> true,
    List(Value, Value)          -> false
  )

  /** Two reloads, another load, evaluations and changes of the sources, all at once. */
  private def reloads(n: Int, contents: List[Content], property: Boolean) = Scenario(s"hocon-reloads-$n") { run =>
    val w = new HoconWorld(run, List(AsInt, AsLong, AsDouble)(n % 3))
    import w._
    val always = List(
      () => contents.foreach(changeFile),
      () => reload("r1"),
      () => reload("r2"),
      () => (1 to 4).foreach(i => evaluate(s"e$i")),
      () => otherLoad("o1")
    )
    together((if (property) always :+ (() => changeOverride(1)) else always): _*)
    look()
    evaluate("e5")
    config
  }

  /** Loads that meet at the library's lock when a `reload()` has just made the cache outdated: one of them loads, and
    * the others wait and find what it has put there. In the second run the file changes at the same time.
    */
  private def contended(n: Int) = Scenario.busiest(s"hocon-contended-$n", rounds = 400) { run =>
    val w = new HoconWorld(run)
    import w._
    val published = run.hold("r1", HoconTrace.BeforeLoad)
    val r1        = thread(reload("r1"))
    published.awaitHeld()
    val loads = (1 to 6).toList.map(i => () => otherLoad(s"o$i"))
    together(((() => published.letGo()) :: (if (n == 1) loads else (() => changeFile(Value)) :: loads.drop(1))): _*)
    ended(r1)
    need("one of them loaded for all")(run.records.count(_.event == "PutAndLeave") == 1)
    config
  }

  /** D-1, D-2: the evaluation has found its key when a `reload()` installs a config that has none, or no number there.
    */
  private def betweenReads(name: String, next: Content, getter: Getter, expected: String) = Scenario(name) { run =>
    val w = new HoconWorld(run, getter)
    import w._
    val present    = run.hold("e1", "EvalPresent")
    val evaluation = thread(evaluate("e1"))
    present.awaitHeld()
    changeFile(next)
    reload("r1")
    present.letGo()
    ended(evaluation)
    evaluate("e2")
    look()
    need(s"the evaluation answered $expected")(answers("e1") == ((expected, 0)))
    config
  }

  /** D-3: r1 has read version 1 when the file changes again. r2 reads and installs version 2, and then r1 installs. */
  private def olderInstalledLast = Scenario("hocon-older-installed-last") { run =>
    val w = new HoconWorld(run)
    import w._
    changeFile(Value)
    val loaded = run.hold("r1", "SawLoaded")
    val r1     = thread(reload("r1"))
    loaded.awaitHeld()
    changeFile(Value)
    reload("r2")
    evaluate("e1")
    loaded.letGo()
    ended(r1)
    evaluate("e2")
    look()
    need("version 2 was served, and then version 1")(answers("e1") == (("VALUE", 2)) && answers("e2") == (("VALUE", 1)))
    config
  }

  /** D-4: r1 is inside the library's cache with the old file and the old override. Both change, r2 starts, publishes
    * its copy of the properties and waits for the cache. r1 adopts that copy, so r2 finds r1's config and takes it for
    * its own.
    */
  private def joinsRunningLoad = Scenario("hocon-joins-running-load") { run =>
    val w = new HoconWorld(run)
    import w._
    val inside = run.hold("r1", HoconTrace.OverridesRead)
    val r1     = thread(reload("r1"))
    inside.awaitHeld()
    changeOverride(1)
    changeFile(Value)
    val r2 = thread(reload("r2"))
    until("r2 waits for the cache")(r2.getState == Thread.State.BLOCKED && run.has("r2", "SawPublished"))
    inside.letGo()
    ended(r1)
    ended(r2)
    evaluate("e1")
    otherLoad("o1")
    look()
    need("r2 succeeded, and the old file is still served")(
      run.of("r2").last("ok") == true && answers("e1") == (("VALUE", 0))
    )
    config
  }

  /** D-6: r1 has stored READY when r2 fails and stores ERROR. r1 returns last. */
  private def errorAfterSuccess = Scenario("hocon-error-after-success") { run =>
    val w = new HoconWorld(run)
    import w._
    changeFile(Value)
    val stored = run.hold("r1", "StoreStateReady")
    val r1     = thread(reload("r1"))
    stored.awaitHeld()
    changeFile(Broken)
    reload("r2")
    stored.letGo()
    ended(r1)
    evaluate("e1")
    look()
    need("the reload that returned last succeeded, and the state is ERROR")(
      run.of("r1").last("ok") == true && run.of("probe").exists(r => r.event == "SawState" && r("state") == "ERROR")
    )
    config
  }

  /** The other way round: r1 has failed to read a broken file when r2 reads the repaired one. r1 stores ERROR last, and
    * leaves the config of r2 alone.
    */
  private def failureStoredLast = Scenario("hocon-failure-stored-last") { run =>
    val w = new HoconWorld(run)
    import w._
    changeFile(Broken)
    val failed = run.hold("r1", "SawLoaded")
    val r1     = thread(reload("r1"))
    failed.awaitHeld()
    changeFile(Value)
    reload("r2")
    failed.letGo()
    ended(r1)
    evaluate("e1")
    look()
    need("version 2 is served in state ERROR")(
      answers("e1") == (("VALUE", 2)) && run.of("probe").exists(r => r.event == "SawState" && r("state") == "ERROR")
    )
    config
  }

  /** The provider's block is no object any more. The load itself succeeds and is cached, so another load gets the same,
    * and only `reload()` fails. The next one repairs the state.
    */
  private def badBlock = Scenario("hocon-bad-block") { run =>
    val w = new HoconWorld(run)
    import w._
    changeFile(BadBlock)
    reload("r1")
    evaluate("e1")
    otherLoad("o1")
    look()
    changeFile(Value)
    reload("r2")
    evaluate("e2")
    look()
    need("the first config was served until the block was repaired")(
      run.of("r1").last("ok") == false && answers("e1") == (("VALUE", 0)) && answers("e2") == (("VALUE", 2))
    )
    config
  }

  /** The fiber of a `reload()` is interrupted during the load: nothing is stored. */
  private def abandoned = Scenario("hocon-abandoned") { run =>
    val w = new HoconWorld(run)
    import w._
    changeFile(Value)
    interruptedReload("r1", run.hold("r1", "ReadFile"))
    evaluate("e1")
    otherLoad("o1")
    look()
    need("the old config is still served")(answers("e1") == (("VALUE", 0)))
    config
  }
}
