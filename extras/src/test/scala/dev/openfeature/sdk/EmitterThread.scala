package dev.openfeature.sdk

/** Runs code on a provider's own emitter thread, just before each event reaches whoever is attached to it. */
object EmitterThread {
  def beforeEachEvent(provider: EventProvider)(run: => Unit): Unit =
    provider.setEventProviderListener((_, _) => run)
}
