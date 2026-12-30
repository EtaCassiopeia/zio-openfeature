package dev.openfeature.sdk

import java.util.concurrent.{ConcurrentHashMap, CountDownLatch, ThreadPoolExecutor, TimeUnit}
import java.util.concurrent.atomic.AtomicBoolean

/** Test-only access to the SDK's provider executor, by reflection: the fields are private, so no shim can reach them.
  * The registry replay uses it to let the SDK's queued work run before a close (`OpenFeatureAPI.shutdown()` racing a
  * swap's queued `shutDownOld`, an SDK behaviour pinned by `SdkLateShutdownCanarySpec`).
  */
object SdkExecutorAccess {

  /** How many tasks the API's provider executor has taken and not finished: queued, or running. Read through the
    * repository current at the call, as `OpenFeatureAPI.shutdown()` replaces it.
    */
  def pending(api: OpenFeatureAPI): Long = {
    val executor = taskExecutor(api)
    executor.getTaskCount - executor.getCompletedTaskCount
  }

  /** Holds back one shutdown the SDK queues for a replaced provider: the first after [[arm]], until [[resume]]. The SDK
    * submits such a shutdown from one of the executor's own threads (`shutDownOld`) and an `initialize()` from the
    * caller's, which is how the two are told apart. Only when the task's thread starts changes.
    *
    * Make it before anything is bound on `api`: workers then never wait for a second task, so every task starts a
    * thread of its own. A worker already waiting could still take one after the keep-alive changed.
    */
  final class ShutdownHold(api: OpenFeatureAPI) {
    private val armed     = new AtomicBoolean(false)
    private val submitted = new CountDownLatch(1)
    private val go        = new CountDownLatch(1)
    private val workers   = ConcurrentHashMap.newKeySet[Thread]()

    locally {
      val executor = taskExecutor(api)
      val original = executor.getThreadFactory
      executor.setKeepAliveTime(0, TimeUnit.MILLISECONDS)
      executor.setThreadFactory { (task: Runnable) =>
        val held   = workers.contains(Thread.currentThread()) && armed.compareAndSet(true, false)
        val thread = original.newThread { () =>
          if (held) go.await(30, TimeUnit.SECONDS): Unit
          task.run()
        }
        workers.add(thread)
        if (held) submitted.countDown()
        thread
      }
    }

    def arm(): Unit      = armed.set(true)
    def reached: Boolean = submitted.getCount == 0
    def resume(): Unit   = go.countDown()
  }

  private def taskExecutor(api: OpenFeatureAPI): ThreadPoolExecutor = {
    val repository = field(classOf[OpenFeatureAPI], "providerRepository").get(api)
    field(classOf[ProviderRepository], "taskExecutor").get(repository).asInstanceOf[ThreadPoolExecutor]
  }

  private def field(owner: Class[_], name: String): java.lang.reflect.Field = {
    val f = owner.getDeclaredField(name)
    f.setAccessible(true)
    f
  }
}
