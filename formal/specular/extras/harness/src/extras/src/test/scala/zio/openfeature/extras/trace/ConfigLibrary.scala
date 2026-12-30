package zio.openfeature.extras.trace

import com.typesafe.config._
import java.nio.file.{Files, StandardCopyOption}
import java.util.Properties
import Recording.now

/** Typesafe Config as the scenarios see it: its steps are recorded where the library calls out or touches a map,
  * without a change to the library.
  *
  *   - it copies the system properties through their `entrySet()`
  *   - it parses the application's file with the strategy that the property `config.strategy` names
  *   - it keeps what it has loaded in a `HashMap`, which it uses only while it holds the lock of its cache
  */
object ConfigLibrary {
  private val Override = "feature-flags.override"

  private lazy val folder = Files.createTempDirectory("hocon-scenarios")
  private lazy val file   = folder.resolve("application.conf")

  private var original: Option[Properties] = None

  /** Puts the recording parts in place. The scenarios that use them run one after the other. */
  def install(): Unit = {
    val before = System.getProperties
    original = Some(before)
    System.setProperties(new RecordingProperties(before))
    replaceFile(0, Content.Value)
    System.setProperty("config.file", file.toString)
    System.setProperty("config.strategy", classOf[RecordingStrategy].getName)
    ConfigFactory.invalidateCaches()
    recordMap()
  }

  def remove(): Unit = {
    original.foreach(System.setProperties)
    original = None
    ConfigFactory.invalidateCaches()
    Files.deleteIfExists(file)
    Files.deleteIfExists(folder): Unit
  }

  /** The first version of the file, no override, and nothing in the cache. */
  def reset(): Unit = {
    System.clearProperty(Override)
    replaceFile(0, Content.Value)
    ConfigFactory.invalidateCaches()
  }

  /** The library replaces the map's content, never the map, so the recording one stays. */
  private def recordMap(): Unit = {
    val holder = Class.forName("com.typesafe.config.impl.ConfigImpl$LoaderCacheHolder").getDeclaredField("cache")
    holder.setAccessible(true)
    val cache = holder.get(null)
    val map   = cache.getClass.getDeclaredField("cache")
    map.setAccessible(true)
    cache.synchronized(map.set(cache, new RecordingMap))
  }

  /** The file is written beside its place and moved there in one step. Returns when the move was. */
  def replaceFile(version: Int, content: Content): (Long, Long) = {
    val next = folder.resolve("next.conf")
    Files.writeString(next, content.text(version))
    val a = now()
    Files.move(next, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
    (a, now())
  }

  def setOverride(version: Int): (Long, Long) = {
    val a = now()
    System.setProperty(Override, version.toString)
    (a, now())
  }

  /** The system properties, with a record of the library's copy of them. It holds their monitor while it copies. */
  final private class RecordingProperties(before: Properties) extends Properties {
    putAll(before)
    override def entrySet(): java.util.Set[java.util.Map.Entry[Object, Object]] = {
      val a       = now()
      val entries = super.entrySet()
      for (work <- Work.current if Thread.holdsLock(this)) {
        val version = Option(getProperty(Override)).fold(0)(_.toInt)
        work.put("CopyProps", a, now(), "pv" -> version)
      }
      entries
    }
  }

  /** The map in the library's cache. A load asks for `load` first, then for the parts of `reference.conf`, and puts
    * `load` in the end. Its fields need no lock: the library has one around every access.
    */
  final private class RecordingMap extends java.util.HashMap[String, Config] {
    private var cleared             = false // since the load asked for `load`
    private var firstGet            = 0L
    private var lastGet, beforeLast = 0L
    private var previous            = 0L

    override def get(key: Object): Config = {
      val found = super.get(key)
      Work.current.foreach { work =>
        val t = now()
        if (key == "load") {
          work.put(
            "EnterCache",
            work.last,
            t,
            "found" -> (() => Option(found).fold(HoconTrace.NoConfig)(HoconTrace.describeRoot))
          )
          cleared = false
          firstGet = 0L
        } else {
          if (firstGet == 0L) {
            firstGet = t
            work.run.reached(work.tid, HoconTrace.OverridesRead)
          }
          beforeLast = previous
          lastGet = t
        }
        previous = now()
      }
      found
    }

    override def put(key: String, config: Config): Config = Work.current match {
      case Some(work) if key == "load" =>
        def loaded  = HoconTrace.describeRoot(config)
        work.put("ReadOverrides", work.last, firstGet, "pv"  -> (() => HoconTrace.overrideIn(config)))
        work.put("LastCheck", beforeLast, lastGet, "adopted" -> cleared)
        val a       = now()
        val before  = super.put(key, config)
        work.put("PutAndLeave", a, now(), "put"              -> (() => loaded))
        before
      case _ =>
        val before = super.put(key, config)
        previous = now()
        before
    }

    override def clear(): Unit = {
      cleared = true
      super.clear()
    }
  }
}

/** The library's own strategy for the application's file, with a record of what it parsed. The library creates one for
  * each load, by the name in `config.strategy`.
  */
final class RecordingStrategy extends ConfigLoadingStrategy {
  override def parseApplicationConfig(options: ConfigParseOptions): Config = {
    val a = now()
    try {
      val config = new DefaultConfigLoadingStrategy().parseApplicationConfig(options)
      val b      = now()
      def parsed = HoconTrace.describeRoot(config).toMap
      Work.current.foreach(_.put("ReadFile", a, b, "v" -> (() => parsed("fv")), "c" -> (() => parsed("fc"))))
      config
    } catch {
      case e: ConfigException.Parse =>
        val b = now()
        Work.current.foreach(_.put("ReadFile", a, b, "v" -> (() => Content.brokenVersion(e)), "c" -> "broken"))
        throw e
    }
  }
}

/** What a version of the file holds, by the names of the model. */
sealed abstract class Content(val name: String, inBlock: Int => String) {
  def text(version: Int): String = s"feature-flags { version = $version${inBlock(version)} }"
}
object Content {
  case object Value        extends Content("value", v => s", group { flag = $v }")
  case object Retyped      extends Content("retyped", _ => ", group { flag = text }")
  case object Null         extends Content("null", _ => ", group { flag = null }")
  case object Absent       extends Content("absent", _ => "")
  case object ScalarParent extends Content("scalarParent", _ => ", group = 5")
  case object BadBlock     extends Content("badBlock", _ => "") {
    override def text(version: Int): String = s"feature-flags = $version"
  }

  /** The key without a value is what the parser stumbles over, and it quotes the key in its message. */
  case object Broken extends Content("broken", v => s", group { broken-$v }")

  /** The version of a file that did not parse, from the library's own message: the file may have changed since. */
  def brokenVersion(e: ConfigException.Parse): Int =
    "broken-(\\d+)".r
      .findFirstMatchIn(e.getMessage)
      .fold(sys.error(s"the message does not say what was parsed: ${e.getMessage}"))(_.group(1).toInt)
}
