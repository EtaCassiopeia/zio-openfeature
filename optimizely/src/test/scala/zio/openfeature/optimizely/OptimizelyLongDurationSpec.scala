package zio.openfeature.optimizely

import com.github.tomakehurst.wiremock.WireMockServer
import com.github.tomakehurst.wiremock.client.WireMock._
import com.optimizely.ab.event.{EventHandler, LogEvent}
import dev.openfeature.sdk.{ImmutableContext, Value}
import zio._
import zio.openfeature.testsupport.LoopbackWireMock
import zio.test._

import java.util.concurrent.CopyOnWriteArrayList
import scala.jdk.CollectionConverters._

/** A duration longer than `Duration.Infinity` means the same as `Duration.Infinity`. */
object OptimizelyLongDurationSpec extends ZIOSpecDefault {

  private val DatafilePath = "/datafiles/long-duration-key.json"

  private val durations: List[Duration] =
    List(Duration.Infinity, Duration.Infinity.plusNanos(1), Long.MaxValue.millis, Long.MaxValue.seconds)

  private def readResource(path: String): String =
    scala.io.Source.fromInputStream(getClass.getResourceAsStream(path)).mkString

  private def user(id: String) = new ImmutableContext(id, Map("plan" -> new Value("pro")).asJava)

  final private class Recording extends EventHandler {
    val events                                    = new CopyOnWriteArrayList[LogEvent]()
    override def dispatchEvent(e: LogEvent): Unit = { events.add(e); () }
    def bodies: List[String]                      = events.asScala.toList.map(_.getBody)
  }

  // The datafile is delayed, so `initialize()` has to wait for it.
  private val server: ZIO[Scope, Throwable, WireMockServer] =
    ZIO.acquireRelease(ZIO.attemptBlocking {
      val s = LoopbackWireMock.server()
      s.start()
      s.stubFor(
        get(urlEqualTo(DatafilePath))
          .willReturn(okJson(readResource("/datafiles/track.json")).withFixedDelay(200))
      )
      s
    })(s => ZIO.attemptBlocking(s.stop()).ignore)

  /** For each duration: the flag's value, the number of event batches sent, and whether that one batch holds both
    * decisions.
    */
  private def run(configure: (OptimizelyProviderConfig, Duration) => OptimizelyProviderConfig) =
    ZIO.scoped {
      server.flatMap { s =>
        ZIO.foreach(durations) { d =>
          val recorder = new Recording
          val base     = OptimizelyProviderConfig("long-duration-key")
            .withDatafileUrl(s"${LoopbackWireMock.baseUrl(s)}$DatafilePath")
            .withInitWait(OptimizelyTestSupport.InitWait)
          ZIO
            .scoped {
              OptimizelyProvider
                .scoped(configure(base, d), Some(TestHttpClient.failFast(timeoutMillis = 5000)), Some(recorder))
                .flatMap(p =>
                  ZIO.attemptBlocking {
                    p.initialize(new ImmutableContext())
                    val value = p
                      .getBooleanEvaluation("lifecycle_flag", java.lang.Boolean.FALSE, user("user-1"))
                      .getValue
                      .booleanValue
                    p.getBooleanEvaluation("lifecycle_flag", java.lang.Boolean.FALSE, user("user-2")): Unit
                    value
                  }
                )
            }
            .map { value =>
              val bodies = recorder.bodies
              val body   = bodies.mkString
              val both   = body.contains("\"visitor_id\":\"user-1\"") && body.contains("\"visitor_id\":\"user-2\"")
              (value, bodies.size, both)
            }
            .exit
        }
      }
    }

  private val served = List.fill(4)(Exit.succeed((true, 1, true)))

  def spec = suite("OptimizelyLongDurationSpec")(
    test("initWait: loads, serves and batches") {
      run(_.withInitWait(_)).map(r => assertTrue(r == served))
    },
    test("pollingInterval: loads, serves and batches") {
      run(_.withPollingInterval(_)).map(r => assertTrue(r == served))
    },
    test("blockingTimeout: loads, serves and batches") {
      run(_.withBlockingTimeout(_)).map(r => assertTrue(r == served))
    },
    test("staleAfter: loads, serves and batches") {
      run((c, d) => c.withPollingInterval(1.hour).withStaleAfter(d)).map(r => assertTrue(r == served))
    },
    test("events.flushInterval: loads, serves and batches") {
      run((c, d) => c.withEvents(OptimizelyEvents.Batched.default.withFlushInterval(d)))
        .map(r => assertTrue(r == served))
    },
    test("the derived staleAfter is at most Duration.Infinity") {
      val derived = (durations :+ Duration.Infinity.dividedBy(2)).map { poll =>
        OptimizelyProvider
          .stalenessConfig(OptimizelyProviderConfig("long-duration-key").withPollingInterval(poll))
          .map(_.staleAfter)
      }
      assertTrue(derived == List.fill(5)(Some(Duration.Infinity)))
    }
  ) @@ TestAspect.sequential @@ TestAspect.withLiveClock @@ TestAspect.timeout(2.minutes)
}
