package zio.openfeature.optimizely.trace;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Keeps one thread right before one step, to force an order. It works once.
 *
 * <p>The thread waits before the step's first clock reading, so the interval of the step does not grow. An interrupt
 * (from {@code shutdownNow}, say) does not end the wait and is still pending afterwards, as if it had arrived while the
 * thread ran.
 */
public final class Hold {

    private static final long LIMIT_SECONDS = 40;

    private final Recorder recorder;
    private final String tid;
    private final String event;
    private final AtomicBoolean used = new AtomicBoolean();
    private final CountDownLatch reached = new CountDownLatch(1);
    private final CountDownLatch released = new CountDownLatch(1);

    Hold(Recorder recorder, String tid, String event) {
        this.recorder = recorder;
        this.tid = tid;
        this.event = event;
    }

    boolean matches(String tid, String event) {
        return this.event.equals(event) && (this.tid == null || this.tid.equals(tid)) && !used.get();
    }

    void block() {
        if (!used.compareAndSet(false, true)) return;
        reached.countDown();
        boolean interrupted = false;
        boolean over = false;
        long limit = System.nanoTime() + TimeUnit.SECONDS.toNanos(LIMIT_SECONDS);
        while (!over) {
            try {
                over = true;
                if (!released.await(limit - System.nanoTime(), TimeUnit.NANOSECONDS))
                    recorder.problem(this + " was not released within " + LIMIT_SECONDS + " s");
            } catch (InterruptedException e) {
                interrupted = true;
                over = false;
            }
        }
        if (interrupted) Thread.currentThread().interrupt();
    }

    /** Waits until the thread is held. */
    public void awaitReached(long millis) throws InterruptedException {
        if (!reached.await(millis, TimeUnit.MILLISECONDS)) {
            released.countDown();
            throw new IllegalStateException(this + " was not reached within " + millis + " ms");
        }
    }

    public void release() {
        // A hold that no thread has reached must not stop a later one.
        used.set(true);
        released.countDown();
    }

    @Override
    public String toString() {
        return "the hold of " + (tid == null ? "any thread" : tid) + " before " + event;
    }
}
