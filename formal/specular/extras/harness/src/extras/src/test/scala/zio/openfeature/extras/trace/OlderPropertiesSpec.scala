package zio.openfeature.extras.trace

import java.io.{OutputStream, PrintStream}
import zio.{Scope, ZIO}
import zio.test._

/** D-5, in a JVM of its own that runs with `-Dconfig.trace=loads`: Typesafe Config reads that setting once, and the
  * line it then prints is the only place where a thread can be held between its copy of the system properties and the
  * publication.
  */
object OlderPropertiesSpec extends ZIOSpecDefault {
  def spec: Spec[TestEnvironment with Scope, Any] =
    suite("traces with config.trace=loads")(olderPublishedLast) @@
      TestAspect.aroundWith(ZIO.attempt { val before = quiet(); ConfigLibrary.install(); before })(before =>
        ZIO.succeed { ConfigLibrary.remove(); System.setErr(before) }
      ) @@ TestAspect.sequential

  /** r1 has copied the properties when the override changes. r2 copies and publishes the new one, and then r1 publishes
    * its older copy and loads. r2 finds what r1 has loaded.
    */
  private def olderPublishedLast = Scenario("hocon-older-properties-last") { run =>
    val w = new HoconWorld(run)
    import w._
    val copied    = run.hold("r1", HoconTrace.PropsCopied)
    val published = run.hold("r2", HoconTrace.BeforeLoad)
    val r1        = thread(reload("r1"))
    copied.awaitHeld()
    changeOverride(1)
    val r2 = thread(reload("r2"))
    published.awaitHeld()
    copied.letGo()
    ended(r1)
    published.letGo()
    ended(r2)
    evaluate("e1")
    look()
    need("r2 succeeded, and the old override is still published")(
      run.of("r2").last("ok") == true && run.of("probe").exists(r => r.event == "SawPublished" && r("pv") == 0)
    )
    config
  }

  /** Replaces the stream that the library prints to. Its lines contain every system property, so none of them goes
    * anywhere: the stream is replaced before anything here makes the library load, and until after the last load.
    */
  private def quiet(): PrintStream = {
    val before = System.err
    System.setErr(new PrintStream(OutputStream.nullOutputStream()) {
      override def println(line: String): Unit =
        if (line.startsWith("Loading config from properties"))
          Work.current.foreach(w => w.run.reached(w.tid, HoconTrace.PropsCopied))
    })
    before
  }
}
