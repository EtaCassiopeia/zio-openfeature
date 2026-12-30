package dev.openfeature.sdk

import java.util.concurrent.atomic.{AtomicBoolean, AtomicReference}
import zio.openfeature.extras.trace.{Recording, Role, Work}
import Recording.now

/** The SDK's own state manager of a provider, with a record around what the SDK's init task asks of it.
  *
  * It is in the SDK's package because the class it extends is private to that. The steps are the SDK's: both methods
  * call the original and record how that went.
  */
final class RecordingManager(run: Recording, provider: FeatureProvider) extends FeatureProviderStateManager(provider) {
  import RecordingManager._

  private val checked = new ThreadLocal[Checked]

  /** The domain whose init task finds this manager past NOT_READY: the task then ends without another call, and nothing
    * but this name says whose check it was. Such a domain is bound while no other start is running.
    */
  @volatile var late: Option[String] = None

  override def getState: ProviderState = {
    val a     = now()
    val state = super.getState
    val b     = now()
    if (Thread.currentThread.getName.startsWith("openfeature-provider-thread")) {
      if (state == ProviderState.NOT_READY) checked.set(Checked(a, b, state))
      else late.foreach(run.put(_, "InitCheck", a, b, "state" -> state.toString))
    }
    state
  }

  override def initialize(context: EvaluationContext, domain: String): Unit = run.as(domain, Role.Start) {
    val work   = Work.current.getOrElse(sys.error("no logical thread"))
    val check  = checked.get
    work.put("InitCheck", check.start, check.end, "state" -> check.state.toString)
    val called = now()
    work.askedAt = Some(called)
    try {
      super.initialize(context, domain)
      val returned = now()
      if (work.askedAt.isDefined) work.put("InitGuard", called, returned, "was" -> true) // the provider was not called
      else work.put("StoreReady", work.last, returned, "state"                  -> super.getState.toString)
    } catch {
      case e: Exception =>
        val thrown  = now()
        val from    = work.last
        work.put("StoreFailed", from, thrown, "state"  -> super.getState.toString)
        work.put("ClearInited", from, thrown, "inited" -> SdkInternals.isInitialized(this))
        throw e
    }
  }
}

object RecordingManager {
  final private case class Checked(start: Long, end: Long, state: ProviderState)
}

/** What the SDK keeps package-private or private. */
object SdkInternals {
  def field[A](on: Any, in: Class[_], name: String): A = {
    val f = in.getDeclaredField(name)
    f.setAccessible(true)
    f.get(on).asInstanceOf[A]
  }

  def isInitialized(m: FeatureProviderStateManager): Boolean =
    field[AtomicBoolean](m, classOf[FeatureProviderStateManager], "isInitialized").get

  /** Binds `domain` to the provider of `m` with `m` as its state manager: `setProvider` looks for a manager that has
    * the provider before it creates one (`ProviderRepository.java:171`). The name it is found under is gone when this
    * returns, because the SDK would otherwise take the manager for registered for ever.
    */
  def setProvider(api: OpenFeatureAPI, domain: String, m: FeatureProviderStateManager): (Long, Long) = {
    val name     = s"manager-for-$domain"
    val managers = field[java.util.Map[String, FeatureProviderStateManager]](
      field[ProviderRepository](api, classOf[OpenFeatureAPI], "providerRepository"),
      classOf[ProviderRepository],
      "stateManagers"
    )
    managers.put(name, m)
    val a = now()
    api.setProvider(domain, m.getProvider)
    val b = now()
    managers.remove(name)
    (a, b)
  }

  /** The state manager that the SDK has for the domain, and the state it reports. */
  def managerOf(api: OpenFeatureAPI, domain: String): AnyRef = api.getFeatureProviderStateManager(domain)
  def stateOf(manager: AnyRef): ProviderState                = manager match {
    case m: FeatureProviderStateManager => m.getState
    case other                          => sys.error(s"not a state manager: $other")
  }

  def cell(of: AnyRef, in: Class[_], name: String): AnyRef = field[AtomicReference[AnyRef]](of, in, name).get
}
