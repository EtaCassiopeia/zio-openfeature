package zio.openfeature.extras.trace

import com.typesafe.config.{Config, ConfigException, ConfigObject, ConfigValueType}
import Recording.now

/** What the copy of `HoconProvider` calls around each access to `configRef` and `state`, and around its load.
  *
  * As in `DeferredTrace`, an operation is taken by name and runs once; on a thread that works for no run nothing else
  * happens.
  */
private[extras] object HoconTrace {

  /** `configRef.get()`. What the read is a part of, `present` or `typedRead`, records it. */
  def configRead(get: => Config): Config =
    evaluating.fold(get) { work =>
      val a = now()
      val c = get
      work.config = (a, now())
      c
    }

  /** The first read of an evaluation, and what `hasPath` said about the config it found. */
  def present(hasPath: => Boolean): Boolean = {
    val found = hasPath
    evaluating.foreach(w => w.put("EvalPresent", w.config._1, w.config._2, "present" -> found))
    found
  }

  /** The second read of an evaluation, and what the typed read of that config gave. */
  def typedRead[A](read: => A): A =
    evaluating.fold(read) { work =>
      def record(code: String, v: Int): Unit =
        work.put("EvalRead", work.config._1, work.config._2, "code" -> code, "v" -> v)
      try {
        val value = read
        value match {
          case n: Number => record("VALUE", n.intValue)
          case other     => work.run.problem(s"the harness reads the flag as a number, not as $other")
        }
        value
      } catch {
        case e: ConfigException.WrongType => record("TYPE_MISMATCH", 0); throw e
        case e: ConfigException.Missing   => record("GENERAL", 0); throw e // its subclass Null too
      }
    }

  private def evaluating: Option[Work] = Work.current.filter(_.role == Role.Flag)

  /** The two halves of the source that `reload()` reads: right after `invalidateCaches()`, and `ConfigFactory.load()`.
    */
  def published(): Unit = Work.current.foreach { work =>
    work.since("PublishProps")
    val a        = now()
    val snapshot = publishedProperties
    work.put("SawPublished", a, now(), "pv" -> (() => overrideIn(snapshot.toConfig)))
    work.run.reached(work.tid, BeforeLoad)
  }

  def loaded(load: => Config): Config =
    Work.current.fold(load) { work =>
      val root =
        try load
        catch { case t: Throwable => work.instant("SawLoaded", "cfg" -> NoConfig); throw t }
      work.instant("SawLoaded", "cfg" -> (() => describeRoot(root)))
      root
    }

  /** A store of `configRef` or of `state`, with what `set` is given. */
  def installs(cfg: Config)(set: Config => Unit): Unit = stores("Install", "cfg" -> (() => describe(cfg)))(set(cfg))
  def storesState[S](event: String, state: S)(set: S => Unit): Unit =
    stores(event, "state" -> state.toString)(set(state))

  private def stores(event: String, field: (String, Any))(set: => Unit): Unit =
    Work.current.fold(set) { work =>
      val a = now()
      set
      work.put(event, a, now(), field)
    }

  /** What the two cells hold after a `reload()` has stored its result. Another one may have stored since. */
  def looks(cfg: => Option[Config], state: => Any): Unit = Work.current.foreach { work =>
    val a = now()
    cfg.foreach(c => work.put("SawConfig", a, now(), "cfg" -> (() => describe(c))))
    val b = now()
    val s = state
    work.put("SawState", b, now(), "state" -> s.toString)
  }

  /** Points where a thread can be held besides the events, see `Recording.hold`. */
  val BeforeLoad    = "after invalidateCaches(), before ConfigFactory.load()"
  val OverridesRead = "inside the load, after the overrides were read"
  val PropsCopied   = "inside invalidateCaches(), after the properties were copied"

  // ---- what a config says about itself: the file's version, its content and the version of the override

  val NoConfig: Seq[(String, Any)] = Seq("fv" -> 0, "fc" -> "none", "pv" -> 0)

  /** The provider's block. */
  def describe(block: Config): Seq[(String, Any)] =
    Seq("fv" -> block.getInt("version"), "fc" -> content(block), "pv" -> overrideOf(block))

  /** What `ConfigFactory.load()` returns. */
  def describeRoot(root: Config): Seq[(String, Any)] =
    root.getValue("feature-flags").valueType match {
      case ConfigValueType.OBJECT => describe(root.getConfig("feature-flags"))
      case _                      => Seq("fv" -> root.getInt("feature-flags"), "fc" -> "badBlock", "pv" -> 0)
    }

  /** The override in a config or in the system properties: 0 when it is not set. */
  def overrideIn(root: Config): Int =
    if (root.hasPath("feature-flags.override")) root.getInt("feature-flags.override") else 0
  private def overrideOf(block: Config): Int = if (block.hasPath("override")) block.getInt("override") else 0

  private def content(block: Config): String =
    if (!block.root.containsKey("group")) "absent"
    else
      block.root.get("group").valueType match {
        case ConfigValueType.OBJECT =>
          val group = block.getObject("group")
          if (!group.containsKey("flag")) "absent"
          else
            group.get("flag").valueType match {
              case ConfigValueType.NUMBER => "value"
              case ConfigValueType.NULL   => "null"
              case _                      => "retyped"
            }
        case _ => "scalarParent"
      }

  /** Typesafe Config's published copy of the system properties. */
  def publishedProperties: ConfigObject = {
    val field =
      Class.forName("com.typesafe.config.impl.ConfigImpl$SystemPropertiesHolder").getDeclaredField("systemProperties")
    field.setAccessible(true)
    field.get(null).asInstanceOf[ConfigObject]
  }
}
