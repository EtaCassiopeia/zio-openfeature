package dev.openfeature.sdk

import dev.openfeature.sdk.internal.{AutoCloseableReentrantReadWriteLock, TriConsumer}

/** An `SdkPackageChild` that runs `onAttached` once its channel is taken, before `attach` returns to the caller. */
class HeldAttachChild(name: String, onAttached: () => Unit) extends SdkPackageChild(name) {

  override private[sdk] def attach(
    onEmit: TriConsumer[EventProvider, ProviderEvent, ProviderEventDetails],
    lock: AutoCloseableReentrantReadWriteLock
  ): Unit = {
    super.attach(onEmit, lock)
    onAttached()
  }
}
