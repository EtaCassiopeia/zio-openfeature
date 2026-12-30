package zio.openfeature.optimizely.trace;

import com.optimizely.ab.ClientState;
import com.optimizely.ab.OptimizelyHttpClient;
import com.optimizely.ab.config.HttpProjectConfigManager;
import com.optimizely.ab.config.PollingProjectConfigManager;
import com.optimizely.ab.config.ProjectConfig;
import com.optimizely.ab.optimizelyconfig.OptimizelyConfig;
import dev.openfeature.sdk.EventProvider;
import dev.openfeature.sdk.TracedListener;
import java.io.Closeable;
import java.io.IOException;
import java.lang.invoke.VarHandle;
import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import java.util.function.IntSupplier;
import java.util.function.Supplier;
import org.apache.http.Header;
import org.apache.http.client.methods.CloseableHttpResponse;
import org.apache.http.client.methods.HttpUriRequest;

/**
 * Records the steps of one provider in the form that {@code spec/Trace.tla} replays
 * ({@code spec/instrumentation-spec.md} is the contract).
 *
 * <p>A step runs between two readings of the clock. What it wrote is read again right after it, on the same thread, and
 * a third reading closes that look. Every logical thread (one call of {@code initialize()} or {@code shutdown()}, one
 * evaluation, the poller, ...) appends to a {@link Log} of its own, so recording puts no lock between the threads whose
 * interleavings matter. Latches, handler ids and readings get their names only when the trace is written.
 *
 * <p>A provider that is constructed outside {@link #constructing} gets a recorder that is off: its steps just run.
 */
public final class Recorder {

    /** A request on the datafile client. */
    @FunctionalInterface
    public interface Fetch {
        CloseableHttpResponse run() throws IOException;
    }

    /** An operation that may throw {@code E}. */
    @FunctionalInterface
    public interface Action<E extends Exception> {
        void run() throws E;
    }

    /** The answer of the service carries this header when the SDK accepts its datafile. */
    public static final String REVISION_HEADER = "X-Trace-Revision";

    private static final Recorder OFF = new Recorder();
    private static volatile Recorder installed = OFF;

    /** The log of the logical thread that runs on this thread now. */
    static final ThreadLocal<Log> BOUND = new ThreadLocal<>();

    private final boolean on;
    private final boolean watch;
    private final int queueCapacity;

    private final Queue<Log> logs = new ConcurrentLinkedQueue<>();
    private final Queue<String> problems = new ConcurrentLinkedQueue<>();
    private final Queue<Registration> announced = new ConcurrentLinkedQueue<>();
    private final Queue<Mark> marks = new ConcurrentLinkedQueue<>();
    private final AtomicInteger inits = new AtomicInteger();
    private final AtomicInteger downs = new AtomicInteger();
    private final AtomicInteger evaluations = new AtomicInteger();
    private final AtomicInteger tracks = new AtomicInteger();
    private final AtomicInteger emitters = new AtomicInteger();
    private volatile Hold[] holds = new Hold[0];
    private volatile long stopped = Long.MAX_VALUE;

    // How to read each field, and which call a latch or a handler belongs to.
    private final Map<String, Supplier<?>> fields = new ConcurrentHashMap<>();
    private final Map<String, BooleanSupplier> parts = new ConcurrentHashMap<>();
    private final Map<CountDownLatch, String> latches = new ConcurrentHashMap<>();
    private final Map<Integer, String> handlerOf = new ConcurrentHashMap<>();
    private volatile Supplier<?> sdkState;
    private volatile ScheduledExecutorService watchdog;
    private volatile Log watchdogLog;
    private volatile Log testLog;
    private volatile Thread pollerThread;
    private volatile Thread watchdogThread;
    private volatile HttpProjectConfigManager manager;
    private volatile Runnable drain = () -> {};
    private final CountDownLatch managerKnown = new CountDownLatch(1);

    private Recorder() {
        this.on = false;
        this.watch = false;
        this.queueCapacity = 0;
    }

    /**
     * @param watch whether the provider has a staleness watchdog
     * @param queueCapacity capacity of the event queue that a factory-built provider gets
     */
    public Recorder(boolean watch, int queueCapacity) {
        this.on = true;
        this.watch = watch;
        this.queueCapacity = queueCapacity;
    }

    // ---------------------------------------------------------------- which recorder

    /** The recorder of the provider that is being constructed now, or one that is off. */
    public static Recorder current() {
        return installed;
    }

    /** Runs {@code construct}; a provider made by it records here. One construction at a time in the whole JVM. */
    public <T> T constructing(Callable<T> construct) throws Exception {
        synchronized (Recorder.class) {
            installed = this;
            try {
                return construct.call();
            } finally {
                installed = OFF;
            }
        }
    }

    public boolean on() {
        return on;
    }

    // ---------------------------------------------------------------- logs

    /** The steps of one logical thread. Only the thread it is bound to appends to it. */
    static final class Log {
        final Recorder recorder;
        final String tid;
        final Queue<Step> steps = new ConcurrentLinkedQueue<>();
        /** When the latest step and its look were over. */
        long last;
        /** A step whose end is seen in another place than its start, while it is under way. */
        String open;
        long openedAt;
        /** The poller: inside {@code NotificationCenter.send}. */
        boolean sending;
        /** The poller: {@code Last-Modified} of the datafiles the SDK rejected. */
        final Set<String> rejected = new HashSet<>();
        /** The call whose handler runs, on the poller. */
        String handler;
        /** When the test saw this thread wait inside the SDK's {@code getConfig} (PPCM:160), else 0. */
        volatile long insideAt;
        /** What the SDK logged on this thread during the call it is in. */
        boolean timedOut;
        boolean interrupted;
        /** The copy of the state that belongs to this registration. */
        Supplier<?> sdkState;
        /** A registration in the background, which the SDK ends on this thread. */
        Registration background;

        Log(Recorder recorder, String tid) {
            this.recorder = recorder;
            this.tid = tid;
            recorder.logs.add(this);
        }

        boolean is(char kind) {
            return tid.charAt(0) == kind && tid.length() > 1 && Character.isDigit(tid.charAt(1));
        }
    }

    private static final class Step {
        final String tid;
        final String event;
        final long start;
        final long end;
        final long read;
        final Map<String, Object> args;
        final Map<String, Object> state;

        Step(String tid, String event, long start, long end, long read, Map<String, Object> args, Map<String, Object> state) {
            this.tid = tid;
            this.event = event;
            this.start = start;
            this.end = end;
            this.read = read;
            this.args = args;
            this.state = state;
        }

        long over() {
            return state.isEmpty() ? end : read;
        }
    }

    private static final class Mark {
        final String property;
        final long at;

        Mark(String property, long at) {
            this.property = property;
            this.at = at;
        }
    }

    // The fences keep the step inside its interval: the processor may otherwise run a neighbouring load or finish a
    // store on the wrong side of the clock reading.
    private static long begin() {
        long now = System.nanoTime();
        VarHandle.fullFence();
        return now;
    }

    private static long finish() {
        VarHandle.fullFence();
        return System.nanoTime();
    }

    /** The log of this thread if it records for this provider, else null. */
    private Log log() {
        if (!on) return null;
        Log log = BOUND.get();
        return log != null && log.recorder == this ? log : null;
    }

    private static void bind(Log log) {
        if (log == null) BOUND.remove();
        else BOUND.set(log);
    }

    private <T> T within(Log log, Supplier<T> body) {
        Log before = BOUND.get();
        BOUND.set(log);
        try {
            return body.get();
        } finally {
            bind(before);
        }
    }

    private void add(Log log, String event, long start, long end, Map<String, Object> args, String... look) {
        Map<String, Object> state = Map.of();
        long read = end;
        if (look.length > 0) {
            state = new LinkedHashMap<>();
            for (String field : look) state.put(field, see(log, field));
            read = finish();
        }
        log.steps.add(new Step(log.tid, event, start, end, read, args, state));
        log.last = read;
    }

    private static Map<String, Object> args() {
        return Map.of();
    }

    private static Map<String, Object> args(String name, Object value) {
        Map<String, Object> args = new LinkedHashMap<>();
        args.put(name, value);
        return args;
    }

    private static Map<String, Object> args(String name1, Object value1, String name2, Object value2) {
        Map<String, Object> args = args(name1, value1);
        args.put(name2, value2);
        return args;
    }

    /** Something the harness did not expect. The scenario fails with it. */
    public void problem(String what) {
        problems.add(what);
    }

    public List<String> problems() {
        return new ArrayList<>(problems);
    }

    // ---------------------------------------------------------------- looks

    /** Registers how to read a field of the provider. */
    public void show(String field, Supplier<?> value) {
        if (on) fields.put(field, value);
    }

    /** Registers a part of the client and how to tell that it is closed. */
    void part(String name, BooleanSupplier closed) {
        parts.put(name, closed);
    }

    /** Whether the watchdog's executor was shut. */
    public ScheduledExecutorService watchdog(ScheduledExecutorService executor) {
        if (on) watchdog = executor;
        return executor;
    }

    private Object see(Log log, String field) {
        switch (field) {
            case "watchdogShut":
                return watchdog != null && watchdog.isShutdown();
            case "sdkState":
                return (log.sdkState != null ? log.sdkState : sdkState).get();
            // Latches and parts never go back, so what one of them showed still holds when the look is over.
            case "latchOpen":
                return latchesWith(true);
            case "latchClosed":
                return latchesWith(false);
            case "closed":
                List<String> closed = new ArrayList<>();
                for (Map.Entry<String, BooleanSupplier> part : parts.entrySet())
                    if (part.getValue().getAsBoolean()) closed.add(part.getKey());
                return closed;
            default:
                Supplier<?> value = fields.get(field);
                if (value != null) return value.get();
                problem("nothing shows " + field);
                return "unknown";
        }
    }

    private List<CountDownLatch> latchesWith(boolean open) {
        List<CountDownLatch> found = new ArrayList<>();
        for (CountDownLatch latch : latches.keySet()) if ((latch.getCount() == 0) == open) found.add(latch);
        return found;
    }

    /** The latch that the constructor made. */
    public void firstLatch(CountDownLatch latch) {
        if (on) latches.put(latch, "latch0");
    }

    /** A latch that the running call of {@code initialize()} has made. */
    public CountDownLatch latch(CountDownLatch latch) {
        Log log = log();
        if (log != null) latches.put(latch, log.tid);
        return latch;
    }

    // ---------------------------------------------------------------- holds

    /** Holds thread {@code tid} (null: any) right before its next {@code event}, until the hold is released. */
    public Hold hold(String tid, String event) {
        Hold hold = new Hold(this, tid, event);
        synchronized (this) {
            Hold[] more = java.util.Arrays.copyOf(holds, holds.length + 1);
            more[holds.length] = hold;
            holds = more;
        }
        return hold;
    }

    /** Lets every held thread go on, and holds none any more. */
    public void releaseHolds() {
        for (Hold hold : holds) hold.release();
    }

    private void gate(Log log, String event) {
        for (Hold hold : holds) if (hold.matches(log.tid, event)) hold.block();
    }

    // ---------------------------------------------------------------- steps

    /** One step. {@code arg} is what the operation returned; {@code look} are the fields to read after it. */
    public <T> T step(String event, String arg, Supplier<T> op, String... look) {
        Log log = log();
        if (log == null) return op.get();
        gate(log, event);
        long start = begin();
        T result = op.get();
        long end = finish();
        add(log, event, start, end, args(arg, result), look);
        return result;
    }

    /** A step that returns nothing worth recording. */
    public void run(String event, Runnable op, String... look) {
        Log log = log();
        if (log == null) {
            op.run();
            return;
        }
        gate(log, event);
        long start = begin();
        op.run();
        long end = finish();
        add(log, event, start, end, args(), look);
    }

    /** A step that is recorded only if its answer is true. */
    public boolean runIf(String event, BooleanSupplier op) {
        Log log = log();
        if (log == null) return op.getAsBoolean();
        gate(log, event);
        long start = begin();
        boolean result = op.getAsBoolean();
        long end = finish();
        if (result) add(log, event, start, end, args());
        return result;
    }

    /** A step that may throw, which argument {@code threw} tells. */
    public <T> T attempt(String event, Supplier<T> op, String... look) {
        Log log = log();
        if (log == null) return op.get();
        gate(log, event);
        long start = begin();
        boolean threw = true;
        try {
            T result = op.get();
            threw = false;
            return result;
        } finally {
            add(log, event, start, finish(), args("threw", threw), look);
        }
    }

    /** Counts a latch down. */
    public void countDown(String event, CountDownLatch latch) {
        Log log = log();
        if (log == null) {
            latch.countDown();
            return;
        }
        gate(log, event);
        long start = begin();
        latch.countDown();
        long end = finish();
        Map<String, Object> args =
            event.equals("HandlerOpenLatch") ? args("handler", log.handler, "latch", latch) : args("latch", latch);
        add(log, event, start, end, args, "latchOpen");
    }

    // ---------------------------------------------------------------- initialize()

    /** The call that runs on this thread, or null. */
    public String call() {
        Log log = log();
        return log == null ? null : log.tid;
    }

    /** One registration that leads to a call of {@code initialize()}. */
    public final class Registration {
        public final String tid;
        private final Log log;
        private final boolean inBackground;
        private final long start = begin();
        private final CountDownLatch entered = new CountDownLatch(1);
        private final CountDownLatch over = new CountDownLatch(1);
        private volatile Throwable thrown;
        private volatile Thread thread;
        private boolean left;

        private Registration(boolean inBackground) {
            this.tid = "i" + inits.incrementAndGet();
            this.log = new Log(Recorder.this, tid);
            this.inBackground = inBackground;
        }

        /** The thread that runs {@code initialize()}. */
        public Thread thread() {
            return thread;
        }

        /** What left {@code initialize()}, or null. */
        public Throwable thrown() {
            return thrown;
        }

        public boolean awaitEntry(long millis) throws InterruptedException {
            return entered.await(millis, TimeUnit.MILLISECONDS);
        }

        /** Waits until the call sits in the wait of P:176. */
        public void awaitWaiting(long millis) throws InterruptedException {
            awaitParked(Recorder.class.getName(), "await", millis);
        }

        /**
         * Waits until the call sits in the SDK's own wait for a datafile (PPCM:160), below {@code isValid}. It has read
         * by then that the manager runs (PPCM:158), so {@code InitializeCallIsValid} is over at that moment, and only
         * the answer is still to come.
         */
        public void awaitInsideIsValid(long millis) throws InterruptedException {
            awaitParked(PollingProjectConfigManager.class.getName(), "getConfig", millis);
            log.insideAt = finish();
        }

        private void awaitParked(String className, String method, long millis) throws InterruptedException {
            long limit = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(millis);
            while (System.nanoTime() < limit) {
                if (thread != null && thread.getState() == Thread.State.TIMED_WAITING)
                    for (StackTraceElement frame : thread.getStackTrace())
                        if (frame.getClassName().equals(className) && frame.getMethodName().equals(method)) return;
                Thread.sleep(1);
            }
            throw new IllegalStateException(tid + " does not wait in " + className + "." + method);
        }

        public boolean awaitOver(long millis) throws InterruptedException {
            return over.await(millis, TimeUnit.MILLISECONDS);
        }

        /** The registration has returned or thrown. Called on the thread that made it. */
        public void ended() {
            if (!left) {
                problem(tid + ": the registration ended without a call of initialize()");
                return;
            }
            if (thrown == null) add(log, "SdkInitializeReturned", log.last, finish(), args(), "sdkState");
            else add(log, "SdkInitializeThrew", log.last, finish(), args("outcome", outcome(thrown)), "sdkState");
            over.countDown();
        }
    }

    /**
     * Announces a registration, right before it is made.
     *
     * @param inBackground the SDK initializes the provider on a thread of its own
     */
    public Registration register(boolean inBackground) {
        Registration registration = new Registration(inBackground);
        announced.add(registration);
        return registration;
    }

    private static String outcome(Throwable t) {
        String message = String.valueOf(t.getMessage());
        if (t instanceof InterruptedException) return "threwInterrupted";
        if (t instanceof java.util.concurrent.RejectedExecutionException) return "threwRejected";
        if (t instanceof IllegalStateException)
            return message.startsWith("OptimizelyFeatureProvider was shut down") ? "threwShutDown" : "threwClosedClient";
        if (t.getClass() == RuntimeException.class && message.startsWith("Optimizely ")) return "threwFailed";
        return "unknown: " + t;
    }

    /** P:106. The listener of the registration is wrapped here, because a retry keeps the SDK's state manager. */
    public void initializing(EventProvider provider, Runnable body) {
        Registration call = on ? announced.poll() : null;
        if (call == null) {
            if (on) problem("initialize() without an announced registration");
            body.run();
            return;
        }
        Log before = BOUND.get();
        BOUND.set(call.log);
        call.thread = Thread.currentThread();
        call.log.sdkState = TracedListener.put(provider, call.tid, this);
        sdkState = call.log.sdkState;
        add(call.log, "SdkInitialize", call.start, finish(), args(), "sdkState");
        call.entered.countDown();
        try {
            body.run();
        } catch (Throwable t) {
            call.thrown = t;
            throw t;
        } finally {
            call.left = true;
            // In the background the SDK's own thread ends the registration; its log line tells when.
            if (call.inBackground) call.log.background = call;
            else bind(before);
        }
    }

    /** P:136. The SDK looks for a duplicate under its lock and enters the handler after it, in one call. */
    public int addHandler(IntSupplier register) {
        Log log = log();
        if (log == null) return register.getAsInt();
        gate(log, "InitializeAddHandlerLock");
        long start = begin();
        int id = register.getAsInt();
        long end = finish();
        handlerOf.put(id, log.tid);
        add(log, "InitializeAddHandlerLock", start, end, args());
        add(log, "InitializeAddHandlerPut", start, end, args(), "handlers");
        return id;
    }

    /** {@code isValid} at P:174 or P:188: the call, what the SDK did while it waited, and the answer. */
    public boolean isValid(BooleanSupplier op) {
        Log log = log();
        if (log == null) return op.getAsBoolean();
        gate(log, "InitializeCallIsValid");
        log.timedOut = false;
        log.interrupted = false;
        log.insideAt = 0;
        long start = begin();
        boolean valid;
        try {
            valid = op.getAsBoolean();
        } catch (Throwable t) {
            add(log, "InitializeCallIsValid", start, finish(), args("threw", true));
            throw t;
        }
        long end = finish();
        long inside = log.insideAt;
        add(log, "InitializeCallIsValid", start, inside == 0 ? end : inside, args("threw", false));
        if (inside != 0) start = inside;
        if (log.timedOut) add(log, "SdkBlockingTimeout", start, end, args());
        if (log.interrupted) add(log, "InterruptInitialize", start, end, args("valid", valid));
        else add(log, "InitializeIsValidAnswer", start, end, args("valid", valid), "configLatch");
        return valid;
    }

    /** P:176. */
    public boolean await(CountDownLatch latch, long millis) throws InterruptedException {
        Log log = log();
        if (log == null) return latch.await(millis, TimeUnit.MILLISECONDS);
        gate(log, "InitializeAwait");
        long start = begin();
        boolean released;
        try {
            released = latch.await(millis, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            add(log, "InterruptInitialize", start, finish(), args());
            throw e;
        }
        add(log, released ? "InitializeAwaitReleased" : "InitializeAwaitTimeout", start, finish(), args());
        return released;
    }

    /** P:191, first half. The SDK can wait for its latch in here too. */
    public String readRevision(Supplier<String> op) {
        Log log = log();
        if (log == null) return op.get();
        gate(log, "InitializeReadRevision");
        log.timedOut = false;
        long start = begin();
        String revision = op.get();
        long end = finish();
        if (log.timedOut) {
            add(log, "SdkBlockingTimeout", start, end, args());
            add(log, "InitializeReadRevision", start, end, args("revision", revision), "configLatch");
        } else add(log, "InitializeReadRevision", start, end, args("revision", revision));
        return revision;
    }

    // ---------------------------------------------------------------- shutdown()

    /** P:251. */
    public void shuttingDown(Runnable body) {
        if (!on) {
            body.run();
            return;
        }
        within(new Log(this, "d" + downs.incrementAndGet()), () -> {
            body.run();
            return null;
        });
    }

    /** A step that closes a part of the client. It counts only inside {@code shutdown()}. */
    <E extends Exception> void close(String event, Action<E> op) throws E {
        Log log = log();
        if (log == null || !log.is('d')) {
            op.run();
            return;
        }
        gate(log, event);
        long start = begin();
        try {
            op.run();
        } finally {
            add(log, event, start, finish(), args(), "closed");
        }
    }

    /** One of the resources that a factory-built provider closes after its client (F:297). */
    public Closeable owned(String event, Closeable resource) {
        return on ? () -> close(event, resource::close) : resource;
    }

    /** The datafile client closes. HPCM:159 has stopped the poller by now, so the step begins where the last one ended. */
    public void closeConfigManager(Action<IOException> op) throws IOException {
        Log log = log();
        if (log == null || !log.is('d')) {
            op.run();
            return;
        }
        long start = log.last;
        try {
            op.run();
        } finally {
            add(log, "CloseConfigManager", start, finish(), args(), "closed");
        }
    }

    void clearListeners(Runnable op) {
        Log log = log();
        if (log == null || !log.is('d')) op.run();
        else run("CloseClearListeners", op, "handlers");
    }

    // ---------------------------------------------------------------- the datafile manager and its poller

    /** The manager, right after it was built. Its poller runs already, and waits for this before its first request. */
    public void manager(HttpProjectConfigManager built) {
        if (!on) return;
        manager = built;
        show("projectConfig", built::getCachedConfig);
        show("optimizelyConfig", built::getOptimizelyConfig);
        CountDownLatch sdkLatch = (CountDownLatch) read(PollingProjectConfigManager.class, "countDownLatch", built);
        show("configLatch", () -> sdkLatch.getCount() == 0);
        part("configManager", () -> ClientState.isClosed(built.httpClient));
        managerKnown.countDown();
    }

    /** One request on the datafile client. Only those of the poller's own polls are recorded. */
    public CloseableHttpResponse fetch(OptimizelyHttpClient client, HttpUriRequest request, Fetch op) throws IOException {
        if (!on) return op.run();
        if (BOUND.get() == null) {
            BOUND.set(new Log(this, "poller"));
            pollerThread = Thread.currentThread();
            awaitManager();
        }
        Log log = log();
        if (log == null || !log.tid.equals("poller") || log.sending) return op.run();
        gate(log, "Execute");
        long start = begin();
        if (ClientState.isClosed(client)) return op.run();
        Header since = request.getFirstHeader("If-Modified-Since");
        boolean rejectedStored = since != null && log.rejected.contains(since.getValue());
        CloseableHttpResponse response;
        try {
            response = op.run();
        } catch (Throwable t) {
            add(log, "ExecuteFailed", start, finish(), args("rejectedStored", rejectedStored));
            throw t;
        }
        long end = finish();
        int status = response.getStatusLine().getStatusCode();
        if (status >= 400) {
            add(log, "ExecuteFailed", start, end, args("rejectedStored", rejectedStored));
            return response;
        }
        String[] look = watch ? new String[] {"overdue"} : new String[0];
        Header revision = response.getFirstHeader(REVISION_HEADER);
        Header modified = response.getFirstHeader("Last-Modified");
        if (status == 304) add(log, "ExecuteNotModified", start, end, args("rejectedStored", rejectedStored), look);
        else if (revision != null)
            add(log, "ExecuteUsable", start, end,
                args("revision", revision.getValue(), "rejectedStored", rejectedStored), look);
        else {
            boolean stored = status >= 200 && status < 300 && modified != null;
            if (stored) log.rejected.add(modified.getValue());
            add(log, "ExecuteUnusable", start, end, args("stored", stored, "rejectedStored", rejectedStored), look);
        }
        return response;
    }

    private void awaitManager() {
        boolean known = false;
        try {
            known = managerKnown.await(20, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        if (!known) problem("the poller started without a manager");
    }

    /** The manager tells the shared notification center about a datafile (PPCM:145). */
    void sending(Runnable op) {
        Log log = log();
        if (log == null || !log.tid.equals("poller")) {
            op.run();
            return;
        }
        long end = finish();
        if (log.open == null) {
            problem("a notification about a datafile without the SDK's log line");
            log.openedAt = log.last;
        }
        if (!"SetConfigOptimizely".equals(log.open)) add(log, "SetConfigProject", log.openedAt, end, args());
        add(log, "SetConfigOptimizely", log.openedAt, end, args(), "projectConfig", "optimizelyConfig", "configLatch");
        log.sending = true;
        gate(log, "SendBegin");
        log.open = "SendBegin";
        log.openedAt = begin();
        try {
            op.run();
        } finally {
            add(log, log.open, log.openedAt, finish(), args("next", null));
            log.open = null;
            log.sending = false;
        }
    }

    /** P:136-146, the handler that {@code call} registered. */
    public void handling(String call, Runnable body) {
        Log log = log();
        if (log == null || !log.sending) {
            body.run();
            return;
        }
        add(log, log.open, log.openedAt, finish(), args("next", call));
        log.handler = call;
        try {
            body.run();
        } finally {
            log.handler = null;
            log.open = "SendNext";
            log.openedAt = begin();
        }
    }

    // ---------------------------------------------------------------- the watchdog, evaluations, track()

    /** P:303. One executor thread runs all ticks. */
    public void ticking(Runnable body) {
        if (on && BOUND.get() == null) {
            if (watchdogLog == null) watchdogLog = new Log(this, "watchdog");
            BOUND.set(watchdogLog);
            watchdogThread = Thread.currentThread();
        }
        body.run();
    }

    /** P:473. */
    public <T> T evaluating(Supplier<T> body) {
        return on ? within(new Log(this, "e" + evaluations.incrementAndGet()), body) : body.get();
    }

    /** P:456. */
    public void tracking(Runnable body) {
        if (!on) {
            body.run();
            return;
        }
        within(new Log(this, "t" + tracks.incrementAndGet()), () -> {
            body.run();
            return null;
        });
    }

    /** P:485-486: a decision. The step ends where the SDK hands its impression to the event processor. */
    public <T> T deciding(Supplier<T> op, java.util.function.Predicate<T> answered) {
        Log log = log();
        if (log == null) return op.get();
        gate(log, "DecideDecide");
        log.open = "DecideDecide";
        log.openedAt = begin();
        T result = op.get();
        if (log.open != null)
            add(log, "DecideDecide", log.openedAt, finish(), args("outcome", answered.test(result) ? "value" : "general"));
        log.open = null;
        return result;
    }

    /** P:468-470: a conversion. The step ends where the SDK hands it to the event processor. */
    public void converting(Runnable op) {
        Log log = log();
        if (log == null) {
            op.run();
            return;
        }
        gate(log, "TrackEvent");
        log.open = "TrackEvent";
        log.openedAt = begin();
        boolean threw = true;
        try {
            op.run();
            threw = false;
        } finally {
            if (log.open != null) add(log, "TrackEvent", log.openedAt, finish(), args("threw", threw));
            log.open = null;
        }
    }

    /** The SDK hands an event to the event processor (OZ:349, :424). */
    void processing(Runnable op) {
        Log log = log();
        if (log == null || log.open == null) {
            op.run();
            return;
        }
        boolean decision = log.open.equals("DecideDecide");
        add(log, log.open, log.openedAt, finish(), decision ? args("outcome", "value") : args("threw", false));
        log.open = null;
        run(decision ? "DecideImpression" : "TrackOffer", op, "eventQueue");
    }

    // ---------------------------------------------------------------- the event queue and its consumer

    int queueCapacity() {
        return queueCapacity;
    }

    /** How to empty the event queue, for a {@code shutdown()} that is stuck in front of it. */
    void drain(Runnable drain) {
        this.drain = drain;
    }

    /** Lets a stuck {@code shutdown()} go on. Only after the trace was written. */
    public void emptyEventQueue() {
        drain.run();
    }

    /** BEP:104. A {@code put} that never ends leaves no record. */
    void puttingStop(Action<InterruptedException> put) throws InterruptedException {
        Log log = log();
        if (log == null || !log.is('d')) {
            put.run();
            return;
        }
        gate(log, "CloseEventProcessorPutStop");
        long start = begin();
        put.run();
        add(log, "CloseEventProcessorPutStop", start, finish(), args(), "eventQueue");
    }

    /** Runs {@code take} on the consumer's thread and records the item it got. */
    Object consuming(Callable<Object> take, java.util.function.Predicate<Object> isStop) throws InterruptedException {
        if (BOUND.get() == null) BOUND.set(new Log(this, "consumer"));
        Log log = BOUND.get();
        gate(log, "ConsumeItem");
        long start = begin();
        Object item;
        try {
            item = take.call();
        } catch (InterruptedException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
        if (item == null) return null;
        if (isStop.test(item)) {
            // The consumer ends now; the step is over when its task is.
            log.open = "ConsumeItem";
            log.openedAt = start;
        } else add(log, "ConsumeItem", start, finish(), args("item", "event"), "eventQueue", "consumer");
        return item;
    }

    /** The consumer's task is done. */
    void consumerDone() {
        Log log = log();
        if (log == null || !log.tid.equals("consumer")) return;
        if (log.open != null)
            add(log, "ConsumeItem", log.openedAt, finish(), args("item", "stop"), "eventQueue", "consumer");
        else add(log, "ConsumerInterrupted", log.last, finish(), args(), "consumer");
        log.open = null;
    }

    /** BEP:106: {@code shutdown()} waits for the consumer. Where the event handler closes, the wait is over. */
    <T> T awaitingConsumer(Callable<T> get) throws Exception {
        Log log = log();
        if (log == null || !log.is('d')) return get.call();
        gate(log, "CloseEventProcessorStopped");
        log.open = "CloseEventProcessorStopped";
        log.openedAt = begin();
        try {
            return get.call();
        } catch (java.util.concurrent.TimeoutException e) {
            log.open = "CloseEventProcessorTimeout";
            throw e;
        } catch (InterruptedException e) {
            problem(log.tid + " was interrupted, which the model leaves out");
            throw e;
        }
    }

    /** BEP:113-114: the event processor is closed, its event handler is next. */
    <E extends Exception> void closeEventHandler(Action<E> op) throws E {
        Log log = log();
        if (log == null || !log.is('d')) {
            op.run();
            return;
        }
        String event = log.open;
        log.open = null;
        if (event == null) problem(log.tid + ": the event handler closes before the event processor");
        else if (event.equals("CloseEventProcessorStopped"))
            add(log, event, log.openedAt, finish(), args(), "consumer", "closed");
        else add(log, event, log.openedAt, finish(), args(), "closed");
        close("CloseEventHandler", op);
    }

    // ---------------------------------------------------------------- the emitter pool

    /** A pool thread hands an event to the state manager of registration {@code reg} (EP:114). */
    public void deliver(String type, String reg, Supplier<?> state, Runnable op) {
        if (BOUND.get() == null) BOUND.set(new Log(this, "emitter-" + emitters.incrementAndGet()));
        Log log = BOUND.get();
        log.sdkState = state;
        gate(log, "Deliver");
        long start = begin();
        op.run();
        long end = finish();
        add(log, "Deliver", start, end, args("type", type, "reg", reg), "sdkState");
    }

    // ---------------------------------------------------------------- what the SDKs log

    /** Called by the harness's SLF4J provider on the thread that logs. */
    public static void logged(String message) {
        Log log = BOUND.get();
        if (log != null) log.recorder.logged(log, message);
    }

    private void logged(Log log, String message) {
        if (message.startsWith("Timeout exceeded waiting for ProjectConfig")) log.timedOut = true; // PPCM:162
        else if (message.startsWith("Interrupted waiting for valid ProjectConfig")) log.interrupted = true; // PPCM:167
        else if (message.contains(" transitioned from state ")) {
            // SM:31-44 has stored the state of a registration in the background.
            Registration call = log.background;
            if (call == null) return;
            log.background = null;
            BOUND.remove();
            call.ended();
        } else if (log.tid.equals("poller") && !log.sending) {
            if (message.startsWith("New datafile set with revision")) { // PPCM:130, :132
                log.open = "SetConfigProject";
                log.openedAt = begin();
            } else if (message.startsWith("Duplicate experiment keys") && "SetConfigProject".equals(log.open)) {
                // Inside PPCM:136. The datafile of such a run lets the poller be held between :135 and :137.
                add(log, "SetConfigProject", log.openedAt, finish(), args());
                gate(log, "SetConfigOptimizely");
                log.open = "SetConfigOptimizely";
                log.openedAt = begin();
            } else if (message.startsWith("Error fetching datafile") && bodyWasCut(log)) // HPCM:140
                add(log, "PollAborted", log.last, finish(), args());
        }
    }

    /** The poll had a new datafile, and the SDK did not get to parse it. */
    private boolean bodyWasCut(Log log) {
        Step latest = null;
        for (Step step : log.steps) latest = step;
        if (latest == null || !latest.event.equals("ExecuteUsable")) return false;
        ProjectConfig served = manager.getCachedConfig();
        return served == null || !served.getRevision().equals(latest.args.get("revision"));
    }

    // ---------------------------------------------------------------- the test

    private Log testLog() {
        if (testLog == null) testLog = new Log(this, "test");
        return testLog;
    }

    /** The test looks at some fields. Only the scenario's own thread may call this. */
    public void observe(String... look) {
        long now = finish();
        add(testLog(), "Observe", now, now, args(), look);
    }

    /** The owner of a caller-managed client closes it. */
    public void ownerCloses(Runnable close) {
        Log log = testLog();
        long start = begin();
        close.run();
        add(log, "OwnerClosesClient", start, finish(), args(), "handlers", "closed");
    }

    /**
     * Whether the poller and the watchdog are between two tasks. Everything they did is recorded then. A trace must not
     * end before: another thread may have seen what a step did, and the step itself would be missing.
     */
    public boolean atRest() {
        return !inside(pollerThread, "com.optimizely.ab.config.")
            && !inside(watchdogThread, "zio.openfeature.optimizely.OptimizelyFeatureProvider");
    }

    private static boolean inside(Thread thread, String code) {
        if (thread == null) return false;
        for (StackTraceElement frame : thread.getStackTrace()) if (frame.getClassName().startsWith(code)) return true;
        return false;
    }

    /**
     * Says that the run breaks {@code property}, and that a copy of the trace which ends now shows it. The scenario
     * calls this while every thread is held or at rest.
     */
    public void mark(String property) {
        marks.add(new Mark(property, finish()));
    }

    /** Later steps are left out of the trace. Called when nothing runs any more, or when a thread is stuck by design. */
    public void stop() {
        stopped = finish();
    }

    /** How often {@code event} was recorded, on thread {@code tid} (null: on any). */
    public int count(String tid, String event) {
        int found = 0;
        for (Log log : logs)
            if (tid == null || log.tid.equals(tid)) for (Step step : log.steps) if (step.event.equals(event)) found++;
        return found;
    }

    /** The events of thread {@code tid} so far. */
    public List<String> events(String tid) {
        List<String> events = new ArrayList<>();
        for (Log log : logs) if (log.tid.equals(tid)) for (Step step : log.steps) events.add(step.event);
        return events;
    }

    /** The last value of {@code arg} that thread {@code tid} recorded with {@code event}, as the trace shows it. */
    public String arg(String tid, String event, String arg) {
        String value = null;
        for (Log log : logs)
            if (tid == null || log.tid.equals(tid))
                for (Step step : log.steps)
                    if (step.event.equals(event)) value = String.valueOf(named(arg, step.args.get(arg)));
        return value;
    }

    // ---------------------------------------------------------------- writing

    /** The trace as lines of JSON, without the configuration line. Readings become ranks; the raw ones are kept. */
    public List<String> lines() {
        List<Step> steps = new ArrayList<>();
        for (Log log : logs) for (Step step : log.steps) if (step.over() <= stopped) steps.add(step);
        // A stable sort: the steps of one thread stay in their order, because none ends before the one before it.
        steps.sort(java.util.Comparator.comparingLong(step -> step.end));
        java.util.TreeSet<Long> readings = new java.util.TreeSet<>();
        for (Step step : steps) {
            readings.add(step.start);
            readings.add(step.end);
            readings.add(step.over());
        }
        Map<Long, Integer> rank = new java.util.HashMap<>();
        for (Long reading : readings) rank.put(reading, rank.size() + 1);
        List<String> lines = new ArrayList<>();
        for (Step step : steps) lines.add(json(step, rank));
        for (Mark mark : marks) {
            Map<String, Object> line = new LinkedHashMap<>();
            line.put("tag", "shows");
            line.put("property", mark.property);
            line.put("until", readings.headSet(mark.at, true).size());
            lines.add(json(line));
        }
        return lines;
    }

    private String json(Step step, Map<Long, Integer> rank) {
        Map<String, Object> line = new LinkedHashMap<>();
        line.put("tag", "trace");
        line.put("event", step.event);
        line.put("tid", step.tid);
        line.put("start", rank.get(step.start));
        line.put("end", rank.get(step.end));
        if (!step.args.isEmpty()) line.put("args", named(step.args));
        if (!step.state.isEmpty()) {
            line.put("state", named(step.state));
            line.put("read", rank.get(step.read));
        }
        line.put("startNanos", Long.toString(step.start));
        line.put("endNanos", Long.toString(step.end));
        if (!step.state.isEmpty()) line.put("readNanos", Long.toString(step.read));
        return json(line);
    }

    private Map<String, Object> named(Map<String, Object> values) {
        Map<String, Object> named = new LinkedHashMap<>();
        values.forEach((field, value) -> named.put(field, named(field, value)));
        return named;
    }

    /** The value as the specification calls it. */
    private Object named(String field, Object value) {
        switch (field) {
            case "had":
                return value != null; // the executor that getAndSet(null) returned
            case "took":
            case "notificationHandle":
                return (Integer) value <= 0 ? "none" : handlerOf.getOrDefault(value, "unknown");
            default:
        }
        if (value == null) return "none";
        if (value instanceof Boolean || value instanceof Integer && !field.equals("handlers")) return value;
        if (value instanceof CountDownLatch) return latches.getOrDefault(value, "unknown");
        if (value instanceof ProjectConfig) return ((ProjectConfig) value).getRevision();
        if (value instanceof OptimizelyConfig) return ((OptimizelyConfig) value).getRevision();
        if (value instanceof List) {
            List<Object> named = new ArrayList<>();
            for (Object item : (List<?>) value)
                named.add(field.equals("handlers") ? handlerOf.getOrDefault(item, "unknown") : named("", item));
            return named;
        }
        return value.toString();
    }

    /** JSON for the strings, numbers, booleans, lists and maps that a trace has. */
    public static String json(Object value) {
        StringBuilder out = new StringBuilder();
        if (value instanceof Map) {
            String separator = "{";
            for (Map.Entry<?, ?> entry : ((Map<?, ?>) value).entrySet()) {
                out.append(separator).append(json(entry.getKey())).append(':').append(json(entry.getValue()));
                separator = ",";
            }
            return out.append(separator.equals("{") ? "{}" : "}").toString();
        }
        if (value instanceof List) {
            String separator = "[";
            for (Object item : (List<?>) value) {
                out.append(separator).append(json(item));
                separator = ",";
            }
            return out.append(separator.equals("[") ? "[]" : "]").toString();
        }
        if (value instanceof Boolean || value instanceof Number) return value.toString();
        out.append('"');
        for (char c : value.toString().toCharArray()) {
            if (c == '"' || c == '\\') out.append('\\').append(c);
            else if (c < ' ') out.append(String.format("\\u%04x", (int) c));
            else out.append(c);
        }
        return out.append('"').toString();
    }

    /** Reads a private field of the SDK. */
    static Object read(Class<?> declaring, String name, Object target) {
        try {
            Field field = declaring.getDeclaredField(name);
            field.setAccessible(true);
            return field.get(target);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(declaring.getName() + "." + name, e);
        }
    }
}
