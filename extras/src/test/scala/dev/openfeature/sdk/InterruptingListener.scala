package dev.openfeature.sdk

/** Sets the interrupt flag of a provider's emitter thread for each event, before what is attached to the provider gets
  * it: the SDK calls this package-private listener first.
  */
object InterruptingListener {
  def install(provider: EventProvider): Unit =
    provider.setEventProviderListener(new EventProviderListener {
      override def onEmit(event: ProviderEvent, details: ProviderEventDetails): Unit =
        Thread.currentThread().interrupt()
    })
}
