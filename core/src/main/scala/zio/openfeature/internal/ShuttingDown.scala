package zio.openfeature.internal

/** What is being shut down on this thread, innermost first: a multi-provider chain or a wrapper's lifecycle. A
  * `shutdown()` that finds itself here was called from inside its own, so it must return instead of waiting for it.
  */
private[openfeature] object ShuttingDown {

  private val running: ThreadLocal[List[AnyRef]] = ThreadLocal.withInitial[List[AnyRef]](() => Nil)

  def current: List[AnyRef] = running.get()

  def contains(provider: AnyRef): Boolean = current.exists(_ eq provider)

  def within[A](provider: AnyRef)(body: => A): A = inheriting(provider :: current)(body)

  /** Runs `body` with `outer`, the list of the thread that started this one. */
  def inheriting[A](outer: List[AnyRef])(body: => A): A = {
    val before = current
    running.set(outer)
    try body
    finally if (before.isEmpty) running.remove() else running.set(before)
  }
}
