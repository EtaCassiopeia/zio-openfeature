package zio.openfeature.optimizely.trace

import com.github.tomakehurst.wiremock.client.{ResponseDefinitionBuilder, WireMock}
import com.github.tomakehurst.wiremock.client.WireMock.{aResponse, equalTo, get, post, urlEqualTo}
import com.github.tomakehurst.wiremock.http.Fault
import zio.openfeature.testsupport.LoopbackWireMock

import java.time.format.DateTimeFormatter
import java.time.{ZoneOffset, ZonedDateTime}
import java.util.concurrent.atomic.AtomicInteger

/** The remote service of one run: WireMock on the loopback address, which serves datafiles and takes events.
  *
  * Every datafile answer has a `Last-Modified` of its own. A usable one also carries its revision in a header, because
  * the recorder has to name the answer before the SDK reads the body.
  */
final class Service(val sdkKey: String) {
  private val server  = LoopbackWireMock.server()
  private val path    = s"/datafiles/$sdkKey.json"
  private val answers = new AtomicInteger

  server.start()
  acceptsEvents()

  def url: String  = LoopbackWireMock.baseUrl(server) + path
  def port: Int    = server.port()
  def stop(): Unit = server.stop()

  /** The datafile with this revision, and 304 to a poller that has it. */
  def serves(revision: String, datafile: String = Service.Datafile, delayMillis: Int = 0): Unit = {
    val modified = nextModified()
    always(usable(revision, datafile, modified).withFixedDelay(delayMillis))
    notModified(modified)
  }

  /** The datafile with this revision again and again, never a 304. */
  def servesUnconditionally(revision: String): Unit =
    always(usable(revision, Service.Datafile, nextModified()))

  /** The head of the answer at once, and the body in small pieces over `millis`. */
  def dribbles(revision: String, millis: Int): Unit =
    always(usable(revision, Service.Datafile, nextModified()).withChunkedDribbleDelay(50, millis))

  /** An error status. */
  def fails(status: Int = 500): Unit = always(aResponse().withStatus(status))

  /** The connection breaks before any answer. */
  def resets(): Unit = always(aResponse().withFault(Fault.CONNECTION_RESET_BY_PEER))

  /** A 200 whose body is no datafile, as a captive portal or a broken proxy gives it, and 304 to a poller that has it.
    */
  def servesPage(): Unit = {
    val modified = nextModified()
    always(aResponse().withStatus(200).withHeader("Last-Modified", modified).withBody("<html>Sign in</html>"))
    notModified(modified)
  }

  /** A 200 with half a datafile and without a `Last-Modified`. */
  def servesHalf(): Unit = {
    val datafile = Service.withRevision(Service.Datafile, "half")
    always(aResponse().withStatus(200).withBody(datafile.take(datafile.length / 2)))
  }

  /** No answer within the client's patience. */
  def hangs(): Unit = always(aResponse().withStatus(500).withFixedDelay(Service.Forever))

  def acceptsEvents(): Unit = events(aResponse().withStatus(204))

  /** The event endpoint takes the request and does not answer it. */
  def hangsOnEvents(): Unit = events(aResponse().withStatus(204).withFixedDelay(Service.Forever))

  def eventsUrl: String = LoopbackWireMock.baseUrl(server) + Service.EventsPath

  private def events(answer: ResponseDefinitionBuilder): Unit = {
    server.stubFor(post(urlEqualTo(Service.EventsPath)).willReturn(answer))
    ()
  }

  private def usable(revision: String, datafile: String, modified: String): ResponseDefinitionBuilder =
    aResponse()
      .withStatus(200)
      .withHeader("Last-Modified", modified)
      .withHeader(Recorder.REVISION_HEADER, revision)
      .withBody(Service.withRevision(datafile, revision))

  // A later stub wins over an earlier one.
  private def always(answer: ResponseDefinitionBuilder): Unit = {
    server.stubFor(get(urlEqualTo(path)).willReturn(answer))
    ()
  }

  private def notModified(modified: String): Unit = {
    server.stubFor(
      get(urlEqualTo(path))
        .withHeader("If-Modified-Since", equalTo(modified))
        .willReturn(WireMock.status(304))
    )
    ()
  }

  private def nextModified(): String =
    DateTimeFormatter.RFC_1123_DATE_TIME.format(
      ZonedDateTime.of(2026, 1, 1, 0, 0, 0, 0, ZoneOffset.UTC).plusMinutes(answers.incrementAndGet().toLong)
    )
}

object Service {
  private val EventsPath = "/v1/events"
  private val Forever    = 30000

  /** One flag, the event `purchase`, and an impression for every decision. */
  val Datafile: String =
    scala.io.Source.fromInputStream(getClass.getResourceAsStream("/datafiles/track.json")).mkString

  /** The same with two experiments of one key, which the SDK logs while it computes its `OptimizelyConfig`. */
  val DatafileWithTwins: String = {
    def experiment(id: Int) =
      s"""{"id":"$id","key":"twin","status":"Paused","layerId":"$id","audienceIds":[],"forcedVariations":{},
         |"trafficAllocation":[],"variations":[]}""".stripMargin
    replaceOnce(Datafile, "\"experiments\": [],\n  \"featureFlags\"") {
      s""""experiments": [${experiment(601)},${experiment(602)}],\n  "featureFlags""""
    }
  }

  private def withRevision(datafile: String, revision: String): String =
    replaceOnce(datafile, "\"revision\": \"1\"")(s""""revision": "$revision"""")

  private def replaceOnce(text: String, old: String)(by: String): String = {
    require(text.split(java.util.regex.Pattern.quote(old), -1).length == 2, s"not exactly one $old")
    text.replace(old, by)
  }
}
