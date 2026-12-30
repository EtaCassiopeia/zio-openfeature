package zio.openfeature.extras

import dev.openfeature.sdk.ImmutableContext
import java.lang.ref.WeakReference
import zio._
import zio.test._

/** A read whose answer is not kept leaves nothing behind: neither its context nor its cache key stays reachable. */
object CachingRemovedEntryRetentionSpec extends ZIOSpecDefault {

  def spec = suite("CachingRemovedEntryRetentionSpec")(
    test("the contexts of reads that got a DEFAULT answer are not retained") {
      ZIO
        .attemptBlocking {
          val cache    = CachingProvider(new CachingInvalidationRaceSpec.GatedProvider)
          val contexts = (1 to 1000).map { i =>
            val ctx = new ImmutableContext(s"user-$i")
            val _   = cache.getStringEvaluation("absent", "default", ctx)
            new WeakReference(ctx)
          }
          def retained = contexts.count(_.get() != null)
          (1 to 20).foreach(_ => if (retained > 10) { java.lang.System.gc(); Thread.sleep(50) })
          // The cache is used here so that it stays reachable itself.
          (retained, cache.getMetadata)
        }
        .map { case (retained, _) => assertTrue(retained <= 10) }
    }
  ) @@ TestAspect.withLiveClock
}
