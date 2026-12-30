package zio.openfeature.optimizely.trace;

import com.optimizely.ab.ClientState;
import com.optimizely.ab.OptimizelyHttpClient;
import com.optimizely.ab.event.BatchEventProcessor;
import com.optimizely.ab.event.EventHandler;
import com.optimizely.ab.event.EventProcessor;
import com.optimizely.ab.event.LogEvent;
import com.optimizely.ab.event.internal.UserEvent;
import com.optimizely.ab.notification.NotificationCenter;
import com.optimizely.ab.notification.NotificationManager;
import com.optimizely.ab.notification.UpdateConfigNotification;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.FutureTask;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RunnableFuture;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * The parts of the Optimizely client that the SDK lets a caller supply, with a recorder in them. The SDK's own code runs
 * in between. With a recorder that is off, each method gives what the provider would use without the harness.
 */
public final class SdkParts {

    private static final Object STOP = Recorder.read(BatchEventProcessor.class, "SHUTDOWN_SIGNAL", null);

    private SdkParts() {}

    /** The notification center that the datafile manager and the client share. */
    public static NotificationCenter notificationCenter(Recorder recorder) {
        return recorder.on() ? new Center(recorder) : new NotificationCenter();
    }

    /** The executor whose only task is the event processor's consumer. */
    public static ExecutorService eventExecutor(Recorder recorder, ThreadFactory threads) {
        return recorder.on() ? new ConsumerExecutor(recorder, threads) : Executors.newSingleThreadExecutor(threads);
    }

    /** The event processor. The recorder gives it its queue. */
    public static EventProcessor eventProcessor(Recorder recorder, BatchEventProcessor.Builder builder) {
        return recorder.on() ? new Processor(recorder, builder) : builder.build();
    }

    /** The HTTP client that the provider makes for CMAB and closes last. */
    public static OptimizelyHttpClient cmabClient(Recorder recorder, OptimizelyHttpClient client) {
        if (recorder.on()) recorder.part("cmabClient", () -> ClientState.isClosed(client));
        return client;
    }

    /**
     * An event handler that closes like the one it wraps.
     *
     * @param client the HTTP client that {@code handler} closes last
     */
    public static EventHandler eventHandler(Recorder recorder, EventHandler handler, OptimizelyHttpClient client) {
        recorder.part("eventHandler", () -> ClientState.isClosed(client));
        return new Handler(recorder, handler);
    }

    private static final class Center extends NotificationCenter {
        private final Recorder recorder;

        Center(Recorder recorder) {
            this.recorder = recorder;
            NotificationManager<UpdateConfigNotification> manager = getNotificationManager(UpdateConfigNotification.class);
            Map<?, ?> handlers = (Map<?, ?>) Recorder.read(NotificationManager.class, "handlers", manager);
            recorder.show("handlers", () -> {
                synchronized (handlers) {
                    return new ArrayList<Object>(handlers.keySet());
                }
            });
        }

        @Override
        public void send(Object notification) {
            if (notification instanceof UpdateConfigNotification) recorder.sending(() -> super.send(notification));
            else super.send(notification);
        }

        @Override
        public void clearAllNotificationListeners() {
            recorder.clearListeners(super::clearAllNotificationListeners);
        }
    }

    private static final class Processor implements EventProcessor, AutoCloseable {
        private final Recorder recorder;
        private final BatchEventProcessor processor;

        Processor(Recorder recorder, BatchEventProcessor.Builder builder) {
            this.recorder = recorder;
            ConsumerQueue queue = new ConsumerQueue(recorder);
            recorder.show("eventQueue", queue::content);
            recorder.drain(queue::clear);
            this.processor = builder.withEventQueue(queue).build();
            // Not volatile in the SDK. It goes back to false on the thread that closes, which is also the one that looks.
            recorder.part(
                "eventProcessor", () -> !(Boolean) Recorder.read(BatchEventProcessor.class, "isStarted", processor));
        }

        @Override
        public void process(UserEvent event) {
            recorder.processing(() -> processor.process(event));
        }

        @Override
        public void close() throws Exception {
            processor.close();
        }
    }

    private static final class ConsumerQueue extends ArrayBlockingQueue<Object> {
        private static final long serialVersionUID = 1L;
        private final transient Recorder recorder;

        ConsumerQueue(Recorder recorder) {
            super(recorder.queueCapacity());
            this.recorder = recorder;
        }

        private static boolean isStop(Object item) {
            return item == STOP;
        }

        List<String> content() {
            List<String> content = new ArrayList<>();
            for (Object item : toArray()) content.add(isStop(item) ? "stop" : "event");
            return content;
        }

        @Override
        public void put(Object item) throws InterruptedException {
            recorder.puttingStop(() -> super.put(item));
        }

        @Override
        public Object poll(long timeout, TimeUnit unit) throws InterruptedException {
            return recorder.consuming(() -> super.poll(timeout, unit), ConsumerQueue::isStop);
        }

        @Override
        public Object take() throws InterruptedException {
            return recorder.consuming(super::take, ConsumerQueue::isStop);
        }
    }

    /** As {@code Executors.newSingleThreadExecutor}, with a task that tells when it is done and who waits for it. */
    private static final class ConsumerExecutor extends ThreadPoolExecutor {
        private final Recorder recorder;

        ConsumerExecutor(Recorder recorder, ThreadFactory threads) {
            super(1, 1, 0L, TimeUnit.MILLISECONDS, new LinkedBlockingQueue<>(), threads);
            this.recorder = recorder;
            recorder.part("eventExecutor", this::isShutdown);
        }

        @Override
        protected <T> RunnableFuture<T> newTaskFor(Runnable consumer, T value) {
            ConsumerTask<T> task = new ConsumerTask<>(recorder, consumer, value);
            recorder.show("consumer", () -> task.isDone() ? "ended" : "running");
            return task;
        }
    }

    private static final class ConsumerTask<T> extends FutureTask<T> {
        private final Recorder recorder;

        ConsumerTask(Recorder recorder, Runnable consumer, T value) {
            super(consumer, value);
            this.recorder = recorder;
        }

        @Override
        public T get(long timeout, TimeUnit unit) throws InterruptedException, ExecutionException, TimeoutException {
            try {
                return recorder.awaitingConsumer(() -> super.get(timeout, unit));
            } catch (InterruptedException | ExecutionException | TimeoutException | RuntimeException e) {
                throw e;
            } catch (Exception e) {
                throw new IllegalStateException(e); // get throws no other
            }
        }

        @Override
        protected void done() {
            recorder.consumerDone();
        }
    }

    private static final class Handler implements EventHandler, AutoCloseable {
        private final Recorder recorder;
        private final EventHandler handler;

        Handler(Recorder recorder, EventHandler handler) {
            this.recorder = recorder;
            this.handler = handler;
        }

        @Override
        public void dispatchEvent(LogEvent event) throws Exception {
            handler.dispatchEvent(event);
        }

        @Override
        public void close() throws Exception {
            recorder.closeEventHandler(((AutoCloseable) handler)::close);
        }
    }
}
