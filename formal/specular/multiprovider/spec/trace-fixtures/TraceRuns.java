package dev.openfeature.sdk;

import dev.openfeature.sdk.exceptions.FlagNotFoundError;
import dev.openfeature.sdk.internal.AutoCloseableReentrantReadWriteLock;
import dev.openfeature.sdk.internal.TriConsumer;
import dev.openfeature.sdk.multiprovider.MultiProvider;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.*;
import zio.openfeature.MultiProviderStrategy;
import zio.openfeature.internal.LongAwareMultiProvider;

/**
 * Drives the real multi-provider chain and records its runs in the format Trace.tla reads (see instrumentation-spec.md).
 * Written to check the model while it was built: a starting point for the test harness, not the harness.
 *
 * It sits in the SDK's package because members have to override EventProvider's package-private attach and detach.
 * CP holds the compiled core module, the OpenFeature SDK 1.23.0, slf4j-api and the Scala 3 library:
 *
 *   javac -cp $CP -d out TraceRuns.java
 *   java -cp $CP:out dev.openfeature.sdk.TraceRuns &lt;folder&gt; all            every scenario
 *   java -cp $CP:out dev.openfeature.sdk.TraceRuns &lt;folder&gt; d5-reemits     the named ones
 *   java -cp $CP:out dev.openfeature.sdk.TraceRuns &lt;folder&gt; random 0 300   free-running ones, by seed
 *
 * d3-pool1 shows D-3 only with -XX:ActiveProcessorCount=1.
 */
public class TraceRuns {
    interface Script { void go(int n) throws Exception; }

    static void await(CountDownLatch l) {
        boolean ok = false; long end = System.nanoTime() + 10_000_000_000L; boolean intr = false;
        while (!ok && System.nanoTime() < end)
            try { ok = l.await(1, TimeUnit.SECONDS); } catch (InterruptedException e) { intr = true; }
        if (intr) Thread.currentThread().interrupt();
        if (!ok) throw new IllegalStateException("latch timed out");
    }
    static java.lang.reflect.Field field(Class<?> c, String name) {
        try { var f = c.getDeclaredField(name); f.setAccessible(true); return f; } catch (ReflectiveOperationException e) { throw new IllegalStateException(e); }
    }
    static Object read(java.lang.reflect.Field f, Object o) {
        try { return f.get(o); } catch (ReflectiveOperationException e) { throw new IllegalStateException(e); }
    }
    static final java.lang.reflect.Field LOCK = field(LongAwareMultiProvider.class, "lock"), RUNNING = field(LongAwareMultiProvider.class, "running"),
        SHUT_DOWN = field(LongAwareMultiProvider.class, "shutDown"), CHILD_STATES = field(LongAwareMultiProvider.class, "childStates"),
        ATTACHED_TO = field(LongAwareMultiProvider.class, "attachedTo"), ATTACHMENT = field(EventProvider.class, "attachment");
    static String caller() { return Thread.currentThread().getName().split("/")[0]; }

    /** One run and its recorder.  Whatever a record says is read under this object's lock. */
    static final class Run {
        final List<String> lines = new ArrayList<>();
        final List<Life> lives = new ArrayList<>();
        LongAwareMultiProvider chain;
        boolean begun, undoing;
        int seq, delivered;
        Consumer<String> beforeDeliver = s -> {};

        synchronized void record(String point, Object arg, Object... f) {
            StringBuilder b = new StringBuilder("{\"seq\":" + seq++ + ",\"point\":\"" + point + "\",\"arg\":\"" + arg + "\"");
            for (int i = 0; i < f.length; i += 2) b.append(",\"" + f[i] + "\":\"" + f[i + 1] + "\"");
            if (begun) {
                snapshot(b);
                for (Life m : lives) {
                    b.append(",\"up" + m.id + "\":\"" + m.up + "\"");
                    if (m.member != null) b.append(",\"holder" + m.id + "\":\"" + m.member.holder() + "\"");
                }
            }
            lines.add(b + "}");
            notifyAll();
        }
        /** The chain's state at one moment.  Its lock stops every change of the statuses.  The flags attachedTo change outside
          * it, but each loop writes them in ascending order, so read from the last to the first they fit the order in which
          * each thread wrote. */
        void snapshot(StringBuilder b) {
            synchronized (read(LOCK, chain)) {
                b.append(",\"state\":\"" + chain.getState() + "\",\"running\":\"" + read(RUNNING, chain) + "\",\"shutDown\":\"" + read(SHUT_DOWN, chain) + "\"");
                var states = (ProviderState[]) read(CHILD_STATES, chain);
                var attached = (java.util.concurrent.atomic.AtomicBoolean[]) read(ATTACHED_TO, chain);
                for (int i = states.length; i >= 1; i--)
                    b.append(",\"attached" + i + "\":\"" + attached[i - 1].get() + "\",\"child" + i + "\":\"" + states[i - 1] + "\"");
            }
        }
        Member events(int id) { Member m = new Member(new Life(this, id)); emitters.add(m); return m; }
        Plain silent(int id) { return new Plain(new Life(this, id)); }

        void begin(MultiProviderStrategy.Strategy s, FeatureProvider... list) throws Exception {
            for (int i = 0; i < list.length; i++) {
                Life m = life(list[i]);
                if (!lives.contains(m)) lives.add(m);
                record("Member", i + 1, "member", m.id, "kind", m.member == null ? "silent" : "events",
                    "holder", m.member == null ? "free" : m.member.holder(), "attach", m.attachThrows ? "throws" : "returns");
            }
            chain = new LongAwareMultiProvider(List.of(list), s);
            ((EventProvider) chain).attach((p, e, d) -> deliver(e, d), new AutoCloseableReentrantReadWriteLock());
            begun = true;
            record("Begin", "", "pool", Math.min(Runtime.getRuntime().availableProcessors(), list.length),
                "strategy", s.toString().equals("FirstMatch") ? "firstMatch" : "firstSuccessful", "internals", "read");
        }
        void begin(FeatureProvider... list) throws Exception { begin(MultiProviderStrategy.firstMatch(), list); }

        void deliver(ProviderEvent e, ProviderEventDetails d) {
            beforeDeliver.accept(d.getMessage());
            String[] who = d.getMessage().split("#");
            String event = switch (e) { case PROVIDER_READY -> "READY"; case PROVIDER_STALE -> "STALE"; case PROVIDER_ERROR -> "ERROR"; default -> "CONFIG"; };
            synchronized (this) {
                delivered++;
                record("Deliver", who[0], "n", who[1], "event", event, "fatal", d.getErrorCode() == ErrorCode.PROVIDER_FATAL);
            }
        }
        synchronized void awaitDelivered(int n) throws Exception {
            long end = System.currentTimeMillis() + 10_000;
            while (delivered < n) { if (System.currentTimeMillis() > end) throw new IllegalStateException("only " + delivered + " delivered"); wait(100); }
        }
        void observe() { record("Observe", ""); }
        /** Everything has returned; the emitters have nothing left to do.  A scratch program may look by reflection. */
        void quiet() throws Exception {
            var f = EventProvider.class.getDeclaredField("emitterExecutor"); f.setAccessible(true);
            List<EventProvider> all = new ArrayList<>(emitters); all.add(chain);
            long end = System.currentTimeMillis() + 10_000;
            for (EventProvider p : all) {
                var x = (ThreadPoolExecutor) f.get(p);
                while (x.getActiveCount() > 0 || x.getTaskCount() != x.getCompletedTaskCount()) {
                    if (System.currentTimeMillis() > end) throw new IllegalStateException("not quiet");
                    Thread.sleep(1);
                }
            }
            record("Quiet", "");
        }
        final List<EventProvider> emitters = new ArrayList<>();

        Thread initAsync() { return initAsync(true); }
        /** `recordCall` false: the test has recorded the call already, to put something between it and the reset at :82. */
        Thread initAsync(boolean recordCall) {
            Thread t = new Thread(() -> {
                if (recordCall) record("InitCall", "");
                boolean ok = false;
                try { chain.initialize(new ImmutableContext()); ok = true; } catch (Throwable e) { }
                synchronized (this) { undoing = false; record(ok ? "InitReturn" : "InitThrow", ""); }
            }, "own");
            t.start();
            return t;
        }
        void init() throws Exception { initAsync().join(); }
        Thread shutAsync(String who) {
            Thread t = new Thread(() -> {
                record("ShutCall", who);
                String error = "";
                try { chain.shutdown(); } catch (Throwable e) { error = e.getMessage(); }
                record("ShutReturn", who, "error", error, "interrupted", Thread.currentThread().isInterrupted());
            }, who);
            t.start();
            return t;
        }
        void shut(String who) throws Exception { shutAsync(who).join(); }
        synchronized void interruptInit(Thread t) { record("InitInterrupt", ""); t.interrupt(); }
        synchronized void interruptShut(Thread t) { record("ShutInterrupt", t.getName()); t.interrupt(); }

        // --- evaluations: what an SDK client does around the chain's getter
        final Map<String, Integer> asks = new ConcurrentHashMap<>();
        final Map<String, List<String>> script = new ConcurrentHashMap<>();   // evaluation -> answers by position
        final Map<String, Runnable> inside = new ConcurrentHashMap<>();       // "e1@2" -> run inside that getter

        @SuppressWarnings({"unchecked", "rawtypes"})
        void evaluate(String e, boolean direct, String... answers) {
            script.put(e, List.of(answers)); asks.put(e, 0);
            List<Hook> hooks = (List<Hook>) (List) chain.getProviderHooks();
            Hook capture = hooks.get(hooks.size() - 1);
            HookContext<Object> hc = HookContext.from(e, FlagValueType.LONG, () -> e, () -> "p", new ImmutableContext(), (Object) 0L);
            record(direct ? "EvalDirect" : "EvalCapture", e, "thread", Thread.currentThread().getName());
            if (!direct) capture.before(hc, Map.of());
            String result, at;
            try {
                ProviderEvaluation<Long> r = chain.getLongEvaluation(e, 0L, new ImmutableContext());
                if (r.getErrorCode() == null) { result = "value"; at = "" + r.getValue(); }
                else if (r.getErrorCode() == ErrorCode.PARSE_ERROR) { result = "error"; at = r.getErrorMessage(); }
                else if (r.getErrorCode() == ErrorCode.FLAG_NOT_FOUND) { result = "notFound"; at = "0"; }
                else { result = "general"; at = "0"; }
            } catch (RuntimeException x) { result = "thrown"; at = x.getMessage(); }
            if (!direct) capture.finallyAfter(hc, null, Map.of());
            record(direct ? "EvalReturn" : "EvalFinally", e, "result", result, "at", at);
        }
        final ThreadLocal<String> seenMeta = new ThreadLocal<>();
        final Hook<Object> memberHook = new Hook<>() {
            public Optional<EvaluationContext> before(HookContext<Object> c, Map<String, Object> h) {
                String d = c.getClientMetadata().getDomain();
                seenMeta.set(d.equals(MultiProvider.getNAME()) ? "fallback" : d);
                return Optional.empty();
            }
        };
        ProviderEvaluation<Long> answer(Life m, String e) {
            int k = asks.merge(e, 1, Integer::sum);
            record("EvalAsk", e, "member", m.id, "meta", seenMeta.get());
            Runnable in = inside.get(e + "@" + k);
            if (in != null) in.run();
            String a = script.get(e).get(k - 1);
            record("EvalAnswer", e, "answer", a);
            switch (a) {
                case "value": return ProviderEvaluation.<Long>builder().value((long) k).build();
                case "notFound": return ProviderEvaluation.<Long>builder().value(0L).errorCode(ErrorCode.FLAG_NOT_FOUND).build();
                case "notFoundThrown": throw new FlagNotFoundError("absent");
                case "error": return ProviderEvaluation.<Long>builder().value(0L).errorCode(ErrorCode.PARSE_ERROR).errorMessage("" + k).build();
                default: throw new RuntimeException("" + k);
            }
        }
    }

    /** A member's lifecycle, recorded. */
    static final class Life {
        final Run run; final int id; boolean up; Member member; boolean attachThrows; int inits, shuts;
        Script onInit = n -> {}, onShut = n -> {};
        Life(Run run, int id) { this.run = run; this.id = id; }
        void initialize() throws Exception {
            int n; synchronized (run) { n = ++inits; run.record("MemberInitEnter", id); }
            try { onInit.go(n); } catch (Throwable t) { run.record("MemberInitThrow", id); throw t; }
            synchronized (run) { up = true; run.record("MemberInitReturn", id); }
        }
        void shutdown() {
            int n; synchronized (run) { n = ++shuts; run.record("MemberShutEnter", id, "caller", caller()); }
            try { onShut.go(n); }
            catch (Throwable t) {
                synchronized (run) { up = false; run.record("MemberShutThrow", id, "caller", caller()); }
                throw new RuntimeException("" + id);
            }
            synchronized (run) { up = false; run.record("MemberShutReturn", id, "caller", caller()); }
        }
    }
    static Life life(FeatureProvider p) { return p instanceof Member m ? m.life : ((Plain) p).life; }

    static final class Member extends EventProvider {
        final Life life; int sent;
        Object chainCallback;
        Runnable afterAttach = () -> {}, beforeDetach = () -> {};
        Member(Life life) { this.life = life; life.member = this; }
        /** Whose callback the SDK's channel holds (EventProvider.java:48). */
        String holder() {
            Object a = ((java.util.concurrent.atomic.AtomicReference<?>) read(ATTACHMENT, this)).get();
            return a == null ? "free" : read(field(a.getClass(), "onEmit"), a) == chainCallback ? "chain" : "other";
        }
        Run run() { return life.run; }
        @Override public Metadata getMetadata() { return () -> "m" + life.id; }
        @Override public void initialize(EvaluationContext c) throws Exception { life.initialize(); }
        @Override public void shutdown() { life.shutdown(); }   // not super: that would close this member's emitter
        @Override void attach(TriConsumer<EventProvider, ProviderEvent, ProviderEventDetails> f, AutoCloseableReentrantReadWriteLock l) {
            synchronized (run()) {
                if (life.attachThrows) { run().undoing = true; run().record("InitAttachThrow", life.id); throw new RuntimeException("attach"); }
                try { super.attach(f, l); } catch (IllegalStateException e) { run().record("InitAttachHeld", life.id); throw e; }
                chainCallback = f;
                run().record("InitAttach", life.id);
            }
            afterAttach.run();
        }
        @Override void detach() {
            beforeDetach.run();
            synchronized (run()) {
                super.detach();
                if (caller().equals("own") && run().undoing) run().record("InitUndoDetach", life.id);
                else run().record("ShutDetach", life.id, "caller", caller());
            }
        }
        void heldByOther() { super.attach((p, e, d) -> {}, new AutoCloseableReentrantReadWriteLock()); }
        void releasedByOther() { synchronized (run()) { super.detach(); run().record("OtherRelease", life.id); } }
        /** Runs on this member's emitter before the chain's callback for the same event. */
        void beforeCallback(Consumer<String> f) { setEventProviderListener((e, d) -> f.accept(d.getMessage())); }

        Runnable send(String kind) {
            synchronized (run()) {
                int n = ++sent;
                run().record("MemberEmit", life.id, "kind", kind, "n", n);
                ProviderEvent e = switch (kind) { case "READY" -> ProviderEvent.PROVIDER_READY; case "STALE" -> ProviderEvent.PROVIDER_STALE;
                    case "CONFIG" -> ProviderEvent.PROVIDER_CONFIGURATION_CHANGED; default -> ProviderEvent.PROVIDER_ERROR; };
                var d = ProviderEventDetails.builder().message(life.id + "#" + n);
                if (kind.equals("FATAL")) d.errorCode(ErrorCode.PROVIDER_FATAL);
                Awaitable a = emit(e, d.build());
                return () -> { a.await(); run().record("EmitHandled", life.id, "n", n); };
            }
        }
        void sendAndWait(String kind) { send(kind).run(); }
        @SuppressWarnings({"unchecked", "rawtypes"})
        @Override public List<Hook> getProviderHooks() { return (List) List.of(run().memberHook); }
        @Override public ProviderEvaluation<Long> getLongEvaluation(String k, Long d, EvaluationContext c) { return run().answer(life, k); }
        @Override public ProviderEvaluation<Boolean> getBooleanEvaluation(String k, Boolean d, EvaluationContext c) { return null; }
        @Override public ProviderEvaluation<String> getStringEvaluation(String k, String d, EvaluationContext c) { return null; }
        @Override public ProviderEvaluation<Integer> getIntegerEvaluation(String k, Integer d, EvaluationContext c) { return null; }
        @Override public ProviderEvaluation<Double> getDoubleEvaluation(String k, Double d, EvaluationContext c) { return null; }
        @Override public ProviderEvaluation<Value> getObjectEvaluation(String k, Value d, EvaluationContext c) { return null; }
    }

    /** A member that is not an EventProvider. */
    static final class Plain implements FeatureProvider {
        final Life life;
        Plain(Life life) { this.life = life; }
        @Override public Metadata getMetadata() { return () -> "m" + life.id; }
        @Override public void initialize(EvaluationContext c) throws Exception { life.initialize(); }
        @Override public void shutdown() { life.shutdown(); }
        @SuppressWarnings({"unchecked", "rawtypes"})
        @Override public List<Hook> getProviderHooks() { return (List) List.of(life.run.memberHook); }
        @Override public ProviderEvaluation<Long> getLongEvaluation(String k, Long d, EvaluationContext c) { return life.run.answer(life, k); }
        @Override public ProviderEvaluation<Boolean> getBooleanEvaluation(String k, Boolean d, EvaluationContext c) { return null; }
        @Override public ProviderEvaluation<String> getStringEvaluation(String k, String d, EvaluationContext c) { return null; }
        @Override public ProviderEvaluation<Integer> getIntegerEvaluation(String k, Integer d, EvaluationContext c) { return null; }
        @Override public ProviderEvaluation<Double> getDoubleEvaluation(String k, Double d, EvaluationContext c) { return null; }
        @Override public ProviderEvaluation<Value> getObjectEvaluation(String k, Value d, EvaluationContext c) { return null; }
    }

    interface Scenario { void run(Run r) throws Exception; }
    static final Map<String, Scenario> ALL = new LinkedHashMap<>();
    static Script fail() { return n -> { throw new RuntimeException("script"); }; }

    static {
        ALL.put("cycle", r -> {
            Member a = r.events(1), b = r.events(2); r.begin(a, b);
            r.init();
            a.sendAndWait("ERROR"); b.sendAndWait("FATAL"); a.sendAndWait("CONFIG"); b.sendAndWait("READY"); a.sendAndWait("STALE");
            r.awaitDelivered(5); r.observe();
            r.shut("owner"); r.init(); b.sendAndWait("STALE"); r.awaitDelivered(6); r.shut("owner"); r.quiet();
        });
        ALL.put("d1-members-start", r -> {
            Member a = r.events(1), b = r.events(2); r.begin(a, b);
            var in = new CountDownLatch(2); var go = new CountDownLatch(1);
            a.life.onInit = n -> { in.countDown(); await(go); }; b.life.onInit = n -> in.countDown();
            Thread t = r.initAsync(); await(in); r.shut("owner"); go.countDown(); t.join();
            r.observe(); a.sendAndWait("ERROR"); r.quiet();
        });
        ALL.put("d2-one-fails", r -> {
            Member a = r.events(1), b = r.events(2); r.begin(a, b);
            var in = new CountDownLatch(2); var go = new CountDownLatch(1);
            a.life.onInit = n -> { in.countDown(); await(go); }; b.life.onInit = n -> { in.countDown(); await(go); throw new RuntimeException("b"); };
            Thread t = r.initAsync(); await(in); r.shut("owner"); go.countDown(); t.join(); r.observe(); r.shut("owner"); r.quiet();
        });
        ALL.put("d3-pool1", r -> {
            Member a = r.events(1), b = r.events(2); r.begin(a, b);
            var in = new CountDownLatch(1); var go = new CountDownLatch(1);
            a.life.onInit = n -> { in.countDown(); await(go); };
            Thread t = r.initAsync(); await(in); r.shut("owner"); go.countDown(); t.join(); r.quiet();
        });
        ALL.put("d4-before-reset", r -> {
            Member a = r.events(1), b = r.events(2); r.begin(a, b);
            r.init(); r.shut("owner");
            // The owner has decided to initialize again; its shutdown() still finds the old flag.
            r.record("InitCall", ""); r.shut("owner");
            r.initAsync(false).join(); r.quiet();
        });
        ALL.put("d4-first-use", r -> {
            Member a = r.events(1), b = r.events(2); r.begin(a, b);
            b.life.onInit = fail();
            r.record("InitCall", ""); r.shut("owner");
            r.initAsync(false).join(); r.quiet();
        });
        ALL.put("d5-attaching", r -> {
            Member a = r.events(1), b = r.events(2); r.begin(a, b);
            var in = new CountDownLatch(1); var go = new CountDownLatch(1);
            a.afterAttach = () -> { in.countDown(); await(go); }; b.life.onInit = fail();
            Thread t = r.initAsync(); await(in); r.shut("owner"); go.countDown(); t.join(); r.quiet();
        });
        ALL.put("d5-reemits", r -> {
            Member a = r.events(1), b = r.events(2); r.begin(a, b);
            var in = new CountDownLatch(1); var go = new CountDownLatch(1);
            a.afterAttach = () -> { in.countDown(); await(go); };
            Thread t = r.initAsync(); await(in); r.shut("owner"); go.countDown(); t.join();
            a.sendAndWait("ERROR"); r.awaitDelivered(1); r.quiet();
        });
        ALL.put("d6-second-call", r -> {
            Member a = r.events(1), b = r.events(2); r.begin(a, b);
            var in = new CountDownLatch(1); var go = new CountDownLatch(1);
            b.life.onInit = fail(); a.life.onShut = n -> { in.countDown(); await(go); };
            Thread t = r.initAsync(); await(in); r.shut("owner"); r.observe(); go.countDown(); t.join(); r.quiet();
        });
        ALL.put("d7-swapped", r -> {
            Member a = r.events(1), b = r.events(2); r.begin(a, b); r.init();
            var second = new CountDownLatch(1);
            r.beforeDeliver = m -> { if (m.equals("1#1")) await(second); };
            a.sendAndWait("ERROR"); a.sendAndWait("READY"); r.awaitDelivered(1); second.countDown(); r.awaitDelivered(2); r.quiet();
        });
        ALL.put("d8-during-init", r -> {
            Member a = r.events(1), b = r.events(2); r.begin(a, b);
            var up = new CountDownLatch(1); var go = new CountDownLatch(1);
            b.life.onInit = n -> { up.countDown(); await(go); };
            Thread t = r.initAsync(); await(up);
            synchronized (r) { while (!a.life.up) r.wait(100); }
            a.sendAndWait("FATAL"); go.countDown(); t.join(); r.quiet();
        });
        ALL.put("d9-cross-cycle", r -> {
            Member a = r.events(1), b = r.events(2); r.begin(a, b); r.init();
            var again = new CountDownLatch(1);
            a.beforeCallback(m -> await(again));
            Runnable handled = a.send("ERROR"); r.init(); again.countDown(); handled.run(); r.awaitDelivered(1); r.quiet();
        });
        ALL.put("d9-after-shutdown", r -> {
            Member a = r.events(1), b = r.events(2); r.begin(a, b); r.init();
            var again = new CountDownLatch(1);
            a.beforeCallback(m -> await(again));
            Runnable handled = a.send("ERROR"); r.shut("owner"); r.init(); again.countDown(); handled.run(); r.awaitDelivered(1); r.quiet();
        });
        ALL.put("d10-next-cycle", r -> {
            Member a = r.events(1), b = r.events(2); r.begin(a, b); r.init();
            var again = new CountDownLatch(1);
            r.beforeDeliver = m -> await(again);
            a.sendAndWait("ERROR"); r.init(); again.countDown(); r.awaitDelivered(1); r.quiet();
        });
        ALL.put("d10-late-delivery", r -> {
            Member a = r.events(1), b = r.events(2); r.begin(a, b); r.init();
            var down = new CountDownLatch(1);
            r.beforeDeliver = m -> await(down);
            a.sendAndWait("STALE"); r.shut("owner"); down.countDown(); r.awaitDelivered(1); r.quiet();
        });
        ALL.put("d19-new-cycle", r -> {
            Member a = r.events(1), b = r.events(2); r.begin(a, b); r.init();
            var in = new CountDownLatch(1); var go = new CountDownLatch(1);
            a.beforeDetach = () -> { if (caller().equals("owner")) { in.countDown(); await(go); } };
            Thread old = r.shutAsync("owner"); await(in); r.init(); r.observe(); go.countDown(); old.join(); r.observe();
            a.sendAndWait("ERROR"); b.sendAndWait("ERROR"); r.quiet();
        });
        ALL.put("twice-held-silent", r -> {
            Member a = r.events(1), c = r.events(3); Plain d = r.silent(4); c.heldByOther(); r.begin(a, a, c, d);
            r.init(); a.sendAndWait("ERROR"); c.send("FATAL").run(); c.releasedByOther(); r.awaitDelivered(1); r.observe();
            r.init(); r.observe(); c.sendAndWait("STALE"); a.sendAndWait("READY"); r.awaitDelivered(2);
            a.life.onShut = fail(); r.shut("owner"); r.quiet();
        });
        ALL.put("attach-throws", r -> {
            Member a = r.events(1), c = r.events(3); Plain b = r.silent(2); c.life.attachThrows = true; r.begin(a, b, c);
            r.init(); r.observe(); r.shut("owner"); r.init(); r.quiet();
        });
        ALL.put("init-interrupted", r -> {
            Member a = r.events(1), b = r.events(2); r.begin(a, b);
            var in = new CountDownLatch(2); var go = new CountDownLatch(1);
            a.life.onInit = n -> { in.countDown(); await(go); }; b.life.onInit = n -> in.countDown();
            Thread t = r.initAsync(); await(in);
            synchronized (r) { while (!b.life.up) r.wait(100); }
            r.interruptInit(t); t.join(); go.countDown();
            synchronized (r) { while (!a.life.up) r.wait(100); }
            r.quiet();
        });
        ALL.put("shutdown-interrupted", r -> {
            Member a = r.events(1), b = r.events(2), c = r.events(3); r.begin(a, b, c, a); r.init();
            var in = new CountDownLatch(1);
            a.life.onShut = n -> { if (n == 1) { in.countDown(); Thread.sleep(10_000); } };
            b.life.onShut = fail();
            Thread t = r.shutAsync("owner"); await(in); r.interruptShut(t); t.join(); r.observe();
            r.init(); r.shut("owner"); r.quiet();
        });
        ALL.put("evaluations", r -> {
            Member a = r.events(1), b = r.events(2); r.begin(a, b); r.init();
            r.inside.put("e1@1", () -> r.evaluate("e2", false, "notFoundThrown", "error"));
            var t1 = new Thread(() -> { r.evaluate("e1", false, "notFound", "value"); r.evaluate("e3", true, "thrown"); }, "t1");
            var t2 = new Thread(() -> r.evaluate("e4", false, "notFound", "notFoundThrown"), "t2");
            t1.start(); t2.start(); t1.join(); t2.join(); r.quiet();
        });
        ALL.put("evaluations-first-successful", r -> {
            Member a = r.events(1); Plain b = r.silent(2); r.begin(MultiProviderStrategy.firstSuccessful(), a, b); r.init();
            var t1 = new Thread(() -> { r.evaluate("e1", false, "thrown", "value"); r.evaluate("e2", true, "error", "notFound"); }, "t1");
            var t2 = new Thread(() -> r.evaluate("e3", false, "value"), "t2");
            t1.start(); t2.start(); t1.join(); t2.join(); r.quiet();
        });
    }

    /** Nothing held: every thread runs as it likes. */
    static void random(Run r, long seed) throws Exception {
        Random x = new Random(seed);
        int n = 1 + x.nextInt(3);
        List<Member> ms = new ArrayList<>(); List<FeatureProvider> list = new ArrayList<>();
        for (int i = 1; i <= n; i++) {
            if (i > 1 && x.nextInt(6) == 0) { list.add(list.get(0)); continue; }
            if (x.nextInt(6) == 0) { list.add(r.silent(i)); continue; }
            Member m = r.events(i); ms.add(m); list.add(m);
        }
        for (FeatureProvider p : list) {
            Life m = life(p); int fi = x.nextInt(8), fs = x.nextInt(8); int d1 = x.nextInt(300), d2 = x.nextInt(300);
            m.onInit = k -> { spin(d1); if (fi == 0 || fi == 1 && k == 1) throw new RuntimeException("i"); };
            m.onShut = k -> { spin(d2); if (fs == 0) throw new RuntimeException("s"); };
        }
        r.begin(list.toArray(new FeatureProvider[0]));
        int[] w = new int[12]; for (int i = 0; i < w.length; i++) w[i] = x.nextInt(500);
        boolean second = x.nextBoolean(), wait = x.nextBoolean();
        Thread s1 = new Thread(() -> { spin(w[0]); try { r.shut("owner"); spin(w[1]); if (wait) r.shut("owner"); } catch (Exception e) { } }, "t-owner");
        Thread s2 = new Thread(() -> { spin(w[2] * 2); try { if (x.nextInt(3) == 0) r.shut("owner2"); } catch (Exception e) { } }, "t-owner2");
        Thread i1 = new Thread(() -> { spin(w[3]); try { r.init(); spin(w[4]); if (second) r.init(); } catch (Exception e) { } }, "t-init");
        List<Thread> all = new ArrayList<>(List.of(s1, s2, i1));
        List<Runnable> handled = Collections.synchronizedList(new ArrayList<>());
        for (Member m : ms) {
            int c = x.nextInt(3); String[] k = new String[c]; for (int i = 0; i < c; i++) k[i] = List.of("READY", "STALE", "ERROR", "FATAL", "CONFIG").get(x.nextInt(5));
            int g = x.nextInt(400); boolean aw = x.nextBoolean();
            all.add(new Thread(() -> {
                long end = System.nanoTime() + 2_000_000_000L;
                while (System.nanoTime() < end) { synchronized (r) { if (m.life.inits > 0) break; } Thread.onSpinWait(); }
                synchronized (r) { if (m.life.inits == 0) return; }
                for (String kind : k) { spin(g); Runnable h = m.send(kind); if (aw) h.run(); else handled.add(h); }
            }));
        }
        for (Thread t : all) t.start(); for (Thread t : all) t.join();
        for (Runnable h : handled) h.run();
        r.quiet();
    }
    static void spin(int micros) { long end = System.nanoTime() + micros * 1000L; while (System.nanoTime() < end) Thread.onSpinWait(); }

    public static void main(String[] a) throws Exception {
        Path dir = Path.of(a[0]); Files.createDirectories(dir);
        List<String> names = a[1].equals("all") ? new ArrayList<>(ALL.keySet()) : List.of(a).subList(1, a.length);
        if (a[1].equals("random")) {
            long from = Long.parseLong(a[2]), to = Long.parseLong(a[3]);
            for (long s = from; s < to; s++) { Run r = new Run(); random(r, s); Files.write(dir.resolve("random-" + s + ".ndjson"), r.lines); }
            System.out.println((to - from) + " random runs");
        } else for (String n : names) {
            Run r = new Run();
            try { ALL.get(n).run(r); System.out.println(n + ": " + r.lines.size() + " records"); }
            catch (Throwable t) { System.out.println(n + ": FAILED " + t); t.printStackTrace(System.out); }
            Files.write(dir.resolve(n + ".ndjson"), r.lines);
        }
        System.exit(0);
    }
}
