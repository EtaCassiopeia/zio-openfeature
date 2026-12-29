package zio.openfeature.ofrep

import com.github.tomakehurst.wiremock.WireMockServer
import com.github.tomakehurst.wiremock.client.WireMock._
import dev.openfeature.sdk.ImmutableContext
import zio._
import zio.openfeature.testsupport.LoopbackWireMock
import zio.test._
import zio.test.TestAspect.{sequential, timeout, withLiveClock}

/** A timeout longer than `Duration.Infinity` means the same as `Duration.Infinity`. */
object OfrepLongDurationSpec extends ZIOSpecDefault {

  private val durations: List[Duration] =
    List(Duration.Infinity, Duration.Infinity.plusNanos(1), Long.MaxValue.millis, Long.MaxValue.seconds)

  private val server: ZIO[Scope, Throwable, WireMockServer] =
    ZIO.acquireRelease(ZIO.attemptBlocking {
      val s = LoopbackWireMock.server()
      s.start()
      s.stubFor(
        post(urlEqualTo("/ofrep/v1/evaluate/flags/flag"))
          .willReturn(okJson("""{"key":"flag","value":true,"reason":"STATIC","variant":"v1"}"""))
      )
      s
    })(s => ZIO.attemptBlocking(s.stop()).ignore)

  // One evaluation per duration, each with a time limit of its own: an unlimited request may never answer.
  private def evaluations(configure: (OFREPProviderConfig, Duration) => OFREPProviderConfig) =
    ZIO.scoped {
      server.flatMap { s =>
        ZIO.foreach(durations) { d =>
          ZIO.scoped {
            OFREPProvider
              .scoped(configure(OFREPProviderConfig(LoopbackWireMock.baseUrl(s)), d))
              .flatMap(p =>
                ZIO
                  .attemptBlockingInterrupt(
                    p.getBooleanEvaluation("flag", java.lang.Boolean.FALSE, new ImmutableContext("user-1"))
                      .getValue
                      .booleanValue()
                  )
                  .disconnect
                  .timeout(10.seconds)
              )
          }.exit
        }
      }
    }

  private val served = List.fill(4)(Exit.succeed(Some(true)))

  def spec = suite("OFREP long durations (WireMock)")(
    test("requestTimeout: the flag is served") {
      evaluations(_.withRequestTimeout(_)).map(r => assertTrue(r == served))
    },
    test("connectTimeout: the flag is served") {
      evaluations(_.withConnectTimeout(_)).map(r => assertTrue(r == served))
    }
  ) @@ sequential @@ withLiveClock @@ timeout(2.minutes)
}
