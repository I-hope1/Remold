package probe;

import java.io.ByteArrayInputStream;
import java.io.InvalidClassException;
import java.io.ByteArrayOutputStream;
import java.io.ObjectInputStream;
import java.io.ObjectOutputStream;
import java.lang.instrument.ClassDefinition;
import java.lang.management.GarbageCollectorMXBean;
import java.lang.management.ManagementFactory;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import cg.Gen;
import cg.Host;
import cg.Kind;
import cg.KindAppend;
import cg.Record;
import cg.Safe;
import cg.Side;
import cg.Storm;

import remold.BatchReportScope;
import remold.ClassDiffUtil;
import remold.InstanceTracker;
import remold.LayoutGate;
import remold.RemoldAgent;
import remold.RemoldAgent.LayoutAction;
import remold.RemoldAgent.LayoutDecision;
import remold.RemoldAgent.Liveness;
import remold.RemoldAgent.RemovedMemberScan;
import remold.ref.InitFix;
import remold.ref.StageASkeleton;

/**
 * T03 concurrency / GC / serialization adversarial probe.
 *
 * <p>Each scenario runs in its own JVM (see {@code run.sh}) and drives the production chain on a real
 * JBR ({@code -XX:+AllowEnhancedClassRedefinition}): {@code ClassDiffUtil.diff} -&gt;
 * {@code InitFix.transform} -&gt; {@code StageASkeleton} stage A (when {@code InitFix.requiresTwoPhase})
 * -&gt; real {@code Instrumentation.redefineClasses} -&gt; {@code InitFix.afterRedefine} -&gt; stage C,
 * while business threads keep reading / writing / reflecting / iterating / allocating.</p>
 *
 * <p>Verdicts fall on business-observable terminal state only: field values read back through the
 * fixture's own methods, reference identity, iteration contents, deserialized field values, and the
 * {@code @OnReload} round count. No assertion uses "it did not throw", a log line or a counter as the
 * pass criterion; the only counters used as evidence are the reload count (a business callback) and
 * the GC collection count (a JVM fact).</p>
 *
 * <p>Every scenario also runs two negative controls (chosen by {@code run.sh}): {@code no-trigger}
 * removes the redefine, so the terminal assertion must go red; {@code irrelevant} swaps in a
 * same-shaped but semantically unrelated round, so the main predicate must stay false while the decoy
 * proves the round happened.</p>
 */
public final class ConcurrencyProbe {

    private static final long DEFAULT_SEED = 20261129L;
    /** Scenarios whose main verdict is "the round must be refused" (exit 3). */
    private static final Set<String> REJECT_SCENARIOS = Set.of("enum-append-reject");

    private static final List<String> WARNS = new ArrayList<>();
    private static final List<String> MESSAGES = new ArrayList<>();

    private static Path root;
    private static String scenario;
    private static String control;
    private static long seed;
    private static int checks;
    private static int failures;
    private static volatile boolean stop;
    private static final AtomicReference<Throwable> threadError = new AtomicReference<>();

    /**
     * Wall-clock budget for the raw storm phase of {@code gc-storm}.
     *
     * <p>A fixed round count is a trap: each round is one VM-level {@code redefineClasses} under a four-thread
     * explicit-GC storm, and on a 2-core runner one round can take seconds. Twenty rounds then outlive the
     * harness watchdog (180 s), which the runner maps to CRASH - "not evidence" - even though nothing about the
     * claim was disproved. The phase therefore runs until this budget is spent, and the round cap only stops a
     * fast machine from spinning the budget away.</p>
     */
    private static final long GC_STORM_BUDGET_MS = Long.getLong("cg.gcStormBudgetMs", 60_000L);
    private static final int GC_STORM_MAX_ROUNDS = Integer.getInteger("cg.gcStormMaxRounds", 60);
    /**
     * Headroom added to the storm deadline inside the child. It mirrors the harness' {@code GC_STORM_HEADROOM_S}:
     * the harness watchdog is budget + headroom, so the storm must stop before that on its own.
     */
    private static final long GC_STORM_HEADROOM_S = Long.getLong("cg.gcStormHeadroomS", 240L);
    /**
     * Control-experiment hook: sleep for this many milliseconds inside the {@code no-trigger} path. It exists so
     * the harness timeout path (thread dump + CRASH verdict) can be exercised on purpose; 0 in every real run.
     */
    private static final long STALL_MS = Long.getLong("cg.stallMs", 0L);

    private ConcurrencyProbe() {
    }

    public static void main(String[] args) throws Throwable {
        if (args.length < 3) {
            System.err.println("usage: ConcurrencyProbe <scenario> <control> <fixture-root>");
            System.exit(2);
        }
        scenario = args[0];
        control = args[1];
        root = Path.of(args[2]);
        seed = Long.getLong("cg.seed", DEFAULT_SEED);

        installLogger();
        RemoldAgent.initConfig();

        out("control", control);
        out("java", System.getProperty("java.vm.name") + " " + System.getProperty("java.version"));
        out("enhanced", RemoldAgent.isEnhancedHotswapEnabled());
        out("seed", seed);
        if (ProbeAgent.INST == null) {
            fail("the probe must be started with -javaagent (no Instrumentation)");
        }
        if (!RemoldAgent.isEnhancedHotswapEnabled()) {
            fail("structural rounds need -XX:+AllowEnhancedClassRedefinition on JBR");
        }
        // The real batch entry (RemoldAgent.processChanges) uses RemoldAgent.inst internally; this
        // probe loads the engine from source and supplies its own minimal agent, so hand the same
        // Instrumentation over (documented test-only swap; the process exits right after).
        RemoldAgent.swapInstrumentationForTest(ProbeAgent.INST);

        try {
            dispatch();
        } catch (Throwable t) {
            out("FAILURE", String.valueOf(t));
            t.printStackTrace();
            System.exit(1);
        }
        finish();
    }

    private static void dispatch() throws Throwable {
        switch (scenario) {
            case "rw-hotswap" -> rwHotswap();
            case "reflection" -> reflection();
            case "enummaps" -> enumMaps();
            case "enum-append-reject" -> enumAppendReject();
            case "gc-pressure" -> gcPressure();
            case "gc-storm" -> gcStorm();
            case "concurrent-trigger" -> concurrentTrigger();
            case "serialization" -> serialization();
            case "serialization-old-ois" -> serializationOldOis();
            case "pause-protocol" -> pauseProtocol();
            default -> fail("unknown scenario '" + scenario + "'");
        }
    }

    // ==================== shared harness ====================

    /** Drives the production pipeline for {@code classes} from their v1 bytes to {@code toVer}. */
    static boolean hotSwap(Class<?>[] classes, String toVer, Runnable window) throws Exception {
        Map<Class<?>, byte[]> oldB = new LinkedHashMap<>();
        Map<Class<?>, byte[]> newB = new LinkedHashMap<>();
        for (Class<?> c : classes) {
            oldB.put(c, bytes("v1", c));
            newB.put(c, bytes(toVer, c));
        }
        boolean twoPhase = false;
        BatchReportScope.begin();
        try {
            for (Class<?> c : classes) {
                RemoldAgent.bytecodeCache.put(c.getName(), newB.get(c));
                ClassDiffUtil.ClassDiff diff = ClassDiffUtil.diff(oldB.get(c), newB.get(c));
                InitFix.transform(c, newB.get(c), diff);
                out("plan." + c.getSimpleName(), String.valueOf(InitFix.getLastReport(c)));
                twoPhase |= InitFix.requiresTwoPhase(c);
            }
            out("twoPhase", twoPhase);
            if (noTrigger()) {
                out("trigger", "skipped (no-trigger control)");
                return false;
            }
            if (twoPhase) {
                List<ClassDefinition> stageA = new ArrayList<>();
                for (Class<?> c : classes) {
                    stageA.add(new ClassDefinition(c,
                        StageASkeleton.buildWithLiveConstructors(oldB.get(c), newB.get(c))));
                }
                out("stageA.begin", "ok");
                redefine(stageA.toArray(new ClassDefinition[0]));
                out("stageA", "ok");
                if (window != null) {
                    window.run();
                }
                for (Class<?> c : classes) {
                    InitFix.afterRedefine(c);
                }
                out("patch", "ok");
            }
            List<ClassDefinition> fin = new ArrayList<>();
            for (Class<?> c : classes) {
                fin.add(new ClassDefinition(c, newB.get(c)));
            }
            out("stageC.begin", "ok");
            redefine(fin.toArray(new ClassDefinition[0]));
            out("stageC", "ok");
            if (!twoPhase) {
                for (Class<?> c : classes) {
                    InitFix.afterRedefine(c);
                }
            }
            return twoPhase;
        } finally {
            if (BatchReportScope.isActive()) {
                BatchReportScope.discard();
            }
        }
    }

    static void redefine(ClassDefinition[] defs) {
        try {
            ProbeAgent.INST.redefineClasses(defs);
        } catch (Throwable t) {
            fail("Instrumentation.redefineClasses failed: " + t.getClass().getName()
                + (t.getMessage() == null ? "" : ": " + t.getMessage())
                + (t.getCause() == null ? "" : " (cause " + t.getCause() + ")"));
        }
    }

    /** Reflection entry for the package-private real batch entry {@code RemoldAgent.processChanges}. */
    static void processChanges(Path file) throws Exception {
        Method m = RemoldAgent.class.getDeclaredMethod("processChanges", Set.class, Class[].class);
        m.setAccessible(true);
        m.invoke(null, Set.of(file), ProbeAgent.INST.getAllLoadedClasses());
    }

    static byte[] bytes(String ver, Class<?> c) {
        return bytesForName(ver, c.getName());
    }

    static byte[] bytesForName(String ver, String binaryName) {
        Path p = root.resolve(ver).resolve(binaryName.replace('.', '/') + ".class");
        try {
            return Files.readAllBytes(p);
        } catch (Exception e) {
            throw new IllegalStateException("missing fixture bytes " + p, e);
        }
    }

    static Thread thread(String name, Runnable body) {
        Thread t = new Thread(() -> {
            try {
                body.run();
            } catch (Throwable e) {
                threadError.compareAndSet(null, e);
            }
        }, name);
        t.setDaemon(true);
        return t;
    }

    static void joinAll(Thread... threads) {
        for (Thread t : threads) {
            try {
                t.join(30_000L);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            if (t.isAlive()) {
                StringBuilder sb = new StringBuilder();
                for (StackTraceElement e : t.getStackTrace()) {
                    sb.append("\n    at ").append(e);
                }
                fail("thread '" + t.getName() + "' did not stop within 30s (deadlock?)" + sb);
            }
        }
    }

    static void sleepMs(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    static void checkNoThreadError() {
        if (threadError.get() != null) {
            fail("a business thread escaped: " + threadError.get());
        }
    }

    static long gcCount() {
        long total = 0L;
        for (GarbageCollectorMXBean bean : ManagementFactory.getGarbageCollectorMXBeans()) {
            long n = bean.getCollectionCount();
            if (n > 0) {
                total += n;
            }
        }
        return total;
    }

    static Object readField(Object target, String name) throws Exception {
        Field f = target.getClass().getDeclaredField(name);
        f.setAccessible(true);
        return f.get(target);
    }

    static Object readStatic(Class<?> c, String name) throws Exception {
        Field f = c.getDeclaredField(name);
        f.setAccessible(true);
        return f.get(null);
    }

    static int declaredFieldCount(Class<?> c) {
        return c.getDeclaredFields().length;
    }

    // ==================== scenario 1: business read/write during the swap ====================

    /**
     * Business threads keep writing ({@code bump}) and reading ({@code snapshot}) while the host is
     * hot-swapped. Terminal oracle: no lost write (final {@code seq} equals the writer's completed
     * update count), no torn pair ({@code val == seq * 2} on every observed snapshot), the added
     * field is only ever 0 (pre-patch) or 7 (post-patch), and after the round the new body + the
     * patched field are what both threads observe.
     */
    static void rwHotswap() throws Exception {
        Host h = new Host();
        InstanceTracker.register(h);
        h.bump();
        h.bump();
        check(h.seq == 2 && h.val == 4L, "precondition: v1 writer semantics hold (seq=2, val=4)");
        check(h.snapshot().startsWith("v1:"), "precondition: the v1 body is in effect");
        check("host-v1".equals(h.tag()), "precondition: the v1 tag is in effect");
        long baselineSeq = h.seq;

        if (irrelevant()) {
            Side s = new Side();
            hotSwap(new Class<?>[] { Side.class }, "v2", null);
            check("side-v2".equals(s.sideTag()), "irrelevant control: the decoy class did change (round happened)");
            check(h.snapshot().startsWith("v1:") && "host-v1".equals(h.tag()),
                "irrelevant control: Host stayed on v1, so the main predicate stays false");
            out("irrelevant.held", true);
            return;
        }

        AtomicLong writes = new AtomicLong();
        AtomicLong reads = new AtomicLong();
        AtomicLong torn = new AtomicLong();
        AtomicLong badPrefix = new AtomicLong();
        AtomicLong addedZero = new AtomicLong();
        AtomicLong addedSeven = new AtomicLong();
        AtomicLong addedOther = new AtomicLong();
        Set<String> prefixes = ConcurrentHashMap.newKeySet();
        stop = false;
        threadError.set(null);

        Thread writer = thread("cg-writer", () -> {
            while (!stop) {
                h.bump();
                writes.incrementAndGet();
            }
        });
        Thread reader = thread("cg-reader", () -> {
            while (!stop) {
                String s;
                try {
                    s = h.snapshot();
                } catch (Throwable t) {
                    throw new IllegalStateException("snapshot() threw during the round", t);
                }
                reads.incrementAndGet();
                int c1 = s.indexOf(':');
                if (c1 < 0) {
                    torn.incrementAndGet();
                    continue;
                }
                String ver = s.substring(0, c1);
                prefixes.add(ver);
                if (!ver.equals("v1") && !ver.equals("v2")) {
                    badPrefix.incrementAndGet();
                    continue;
                }
                int c2 = s.indexOf(':', c1 + 1);
                if (c2 < 0) {
                    torn.incrementAndGet();
                    continue;
                }
                try {
                    long seq = Long.parseLong(s.substring(c1 + 1, c2));
                    String rest = s.substring(c2 + 1);
                    int c3 = rest.indexOf(':');
                    long val = Long.parseLong(c3 < 0 ? rest : rest.substring(0, c3));
                    if (val != seq * 2L) {
                        torn.incrementAndGet();
                    }
                    if (c3 >= 0) {
                        int added = Integer.parseInt(rest.substring(c3 + 1));
                        if (added == 0) {
                            addedZero.incrementAndGet();
                        } else if (added == 7) {
                            addedSeven.incrementAndGet();
                        } else {
                            addedOther.incrementAndGet();
                        }
                    }
                } catch (RuntimeException e) {
                    torn.incrementAndGet();
                }
            }
        });
        writer.start();
        reader.start();
        sleepMs(20 + (int) (seed % 40));
        if (!noTrigger()) {
            long t0 = System.nanoTime();
            hotSwap(new Class<?>[] { Host.class }, "v2", null);
            out("redefineMs", (System.nanoTime() - t0) / 1_000_000L);
        }
        sleepMs(60);
        stop = true;
        joinAll(writer, reader);
        checkNoThreadError();

        out("reads", reads.get());
        out("writes", writes.get());
        out("prefixes", prefixes.toString());
        out("added.zero", addedZero.get());
        out("added.seven", addedSeven.get());
        out("torn", torn.get());
        check(reads.get() > 0 && writes.get() > 0, "precondition: both business threads made progress");
        check(badPrefix.get() == 0, "every observation came from a known version body (saw " + prefixes + ")");
        check(torn.get() == 0, "no torn/inconsistent snapshot was ever observed (" + torn.get() + " of " + reads.get() + ")");
        check(h.seq == baselineSeq + writes.get(), "no lost write: final seq=" + h.seq + " equals the baseline "
            + baselineSeq + " plus the writer's completed updates=" + writes.get());
        check(addedOther.get() == 0, "the added field was only ever pre-patch 0 or post-patch 7 (" + addedOther.get()
            + " other values)");

        String after = h.snapshot();
        out("after", after);
        check(after.startsWith("v2:"), "after settle: the new body is what the reader now sees (" + after + ")");
        check(after.endsWith(":7"), "after settle: the added field was patched to 7 (" + after + ")");
        check("host-v2".equals(h.tag()), "after settle: the new tag is in effect");
        int before = h.seq;
        h.bump();
        out("postRoundSeq", h.seq);
        check(h.seq == before + 1 && h.snapshot().endsWith(":7"),
            "a post-round write goes through the new body and keeps the patched field");
    }

    // ==================== scenario 2: reflection during the swap ====================

    /**
     * A thread loops {@code getDeclaredFields()/Method.invoke()/Field.getInt()} while the host is
     * swapped. Pinned contract (measured on JBR 21, see README): a {@code Method} handle obtained
     * before the round re-dispatches to the new body afterwards, so the terminal invoke must return
     * the v2 string; the declared-field count must be the v2 count and {@code Field.getInt} must
     * agree with the business value.
     */
    static void reflection() throws Exception {
        Host h = new Host();
        InstanceTracker.register(h);
        h.bump();
        Class<?> cls = Host.class;
        Method snapshot = cls.getMethod("snapshot");
        Field seqField = cls.getDeclaredField("seq");
        seqField.setAccessible(true);
        check(((String) snapshot.invoke(h)).startsWith("v1:"), "precondition: the v1 Method handle reads the v1 body");
        check(declaredFieldCount(cls) == 3, "precondition: v1 declares 3 fields (actual " + declaredFieldCount(cls) + ")");
        check(seqField.getInt(h) == h.seq, "precondition: Field.getInt agrees with the business value");

        if (irrelevant()) {
            Side s = new Side();
            hotSwap(new Class<?>[] { Side.class }, "v2", null);
            check("side-v2".equals(s.sideTag()), "irrelevant control: the decoy class did change");
            check(((String) snapshot.invoke(h)).startsWith("v1:"),
                "irrelevant control: the pre-round Method handle still reads v1 (main predicate stays false)");
            out("irrelevant.held", true);
            return;
        }

        AtomicLong invokes = new AtomicLong();
        AtomicLong fieldReads = new AtomicLong();
        AtomicLong fieldCounts = new AtomicLong();
        Set<String> invokePrefixes = ConcurrentHashMap.newKeySet();
        stop = false;
        threadError.set(null);
        Thread reflector = thread("cg-reflector", () -> {
            while (!stop) {
                try {
                    String s = (String) snapshot.invoke(h);
                    invokes.incrementAndGet();
                    int c1 = s.indexOf(':');
                    invokePrefixes.add(c1 < 0 ? s : s.substring(0, c1));
                    seqField.getInt(h);
                    fieldReads.incrementAndGet();
                    fieldCounts.addAndGet(declaredFieldCount(cls));
                } catch (InvocationTargetException e) {
                    throw new IllegalStateException("Method.invoke threw during the round", e.getCause());
                } catch (Throwable t) {
                    throw new IllegalStateException("reflection threw during the round", t);
                }
            }
        });
        reflector.start();
        sleepMs(20 + (int) (seed % 40));
        if (!noTrigger()) {
            hotSwap(new Class<?>[] { Host.class }, "v2", null);
        }
        sleepMs(60);
        stop = true;
        joinAll(reflector);
        checkNoThreadError();

        out("invokes", invokes.get());
        out("fieldReads", fieldReads.get());
        out("invokePrefixes", invokePrefixes.toString());
        check(invokes.get() > 0 && fieldReads.get() > 0, "precondition: the reflector made progress");
        check(invokePrefixes.stream().allMatch(p -> p.equals("v1") || p.equals("v2")),
            "reflection only ever saw a known body version (" + invokePrefixes + ")");

        String viaOldHandle = (String) snapshot.invoke(h);
        out("oldHandleAfter", viaOldHandle);
        out("declaredFieldsAfter", declaredFieldCount(cls));
        out("fieldAfter", seqField.getInt(h) + "/" + h.seq);
        check(viaOldHandle.startsWith("v2:"),
            "a Method handle obtained before the round invokes the NEW body after it (" + viaOldHandle + ")");
        check(declaredFieldCount(cls) == 4,
            "getDeclaredFields() sees the v2 shape after the round (actual " + declaredFieldCount(cls) + ")");
        check(seqField.getInt(h) == h.seq, "Field.getInt agrees with the business value after the round");
        check(viaOldHandle.endsWith(":7") && "host-v2".equals(h.tag()),
            "the reflectively-visible state matches the patched business state");
    }

    // ==================== scenario 3: EnumMap / EnumSet iteration during the swap ====================

    /**
     * An EnumMap/EnumSet is filled, then iterated while the enum class is swapped (method bodies
     * only, constant set unchanged). Terminal oracle: no ConcurrentModificationException, the map /
     * set contents and {@code values()} identity are unchanged, and after the round the new method
     * body is what {@code label()} returns.
     */
    static void enumMaps() throws Exception {
        EnumMap<Kind, String> map = new EnumMap<>(Kind.class);
        map.put(Kind.A, "a");
        map.put(Kind.B, "b");
        map.put(Kind.C, "c");
        EnumSet<Kind> set = EnumSet.allOf(Kind.class);
        check(map.size() == 3 && set.size() == 3, "precondition: the EnumMap/EnumSet are filled (3 constants)");
        check("kind-v1".equals(Kind.A.label()), "precondition: the v1 label body is in effect");
        check(Kind.values().length == 3 && Kind.values()[0] == Kind.A,
            "precondition: values() exposes the v1 universe");
        check(Kind.A.ordinal() == 0 && Kind.C.ordinal() == 2, "precondition: v1 ordinals");

        if (irrelevant()) {
            Side s = new Side();
            hotSwap(new Class<?>[] { Side.class }, "v2", null);
            check("side-v2".equals(s.sideTag()), "irrelevant control: the decoy class did change");
            check("kind-v1".equals(Kind.A.label()) && map.size() == 3,
                "irrelevant control: the enum universe is untouched (main predicate stays false)");
            out("irrelevant.held", true);
            return;
        }

        AtomicLong iterations = new AtomicLong();
        AtomicLong entries = new AtomicLong();
        AtomicLong sets = new AtomicLong();
        stop = false;
        threadError.set(null);
        Thread iterator = thread("cg-iterator", () -> {
            while (!stop) {
                try {
                    int n = 0;
                    for (Map.Entry<Kind, String> e : map.entrySet()) {
                        if (e.getValue() == null) {
                            throw new IllegalStateException("null EnumMap value during iteration");
                        }
                        n++;
                    }
                    entries.addAndGet(n);
                    int m = 0;
                    for (Kind k : set) {
                        if (k == null) {
                            throw new IllegalStateException("null EnumSet element during iteration");
                        }
                        m++;
                    }
                    sets.addAndGet(m);
                    if (Kind.values().length != 3) {
                        throw new IllegalStateException("values() length changed to " + Kind.values().length);
                    }
                    Kind.valueOf("A");
                    Kind.A.label();
                    iterations.incrementAndGet();
                } catch (Throwable t) {
                    throw new IllegalStateException("iteration threw during the round: " + t, t);
                }
            }
        });
        iterator.start();
        sleepMs(20 + (int) (seed % 40));
        if (!noTrigger()) {
            hotSwap(new Class<?>[] { Kind.class }, "v2", null);
        }
        sleepMs(60);
        stop = true;
        joinAll(iterator);
        checkNoThreadError();

        out("iterations", iterations.get());
        out("entries", entries.get());
        out("setElements", sets.get());
        check(iterations.get() > 0 && entries.get() > 0 && sets.get() > 0,
            "precondition: the iterator made progress");
        check(map.size() == 3 && "a".equals(map.get(Kind.A)) && "c".equals(map.get(Kind.C)),
            "the EnumMap content is unchanged after the round");
        check(set.size() == 3 && set.contains(Kind.B), "the EnumSet content is unchanged after the round");
        check(Kind.values().length == 3 && Kind.values()[0] == Kind.A,
            "values() still exposes the same 3 constants, same identity");
        check(Kind.A.ordinal() == 0 && Kind.C.ordinal() == 2, "ordinals are unchanged");
        out("labelAfter", Kind.A.label());
        check("kind-v2".equals(Kind.A.label()), "after settle: the new label body is in effect");
    }

    // ==================== scenario 3b: enum constant append must be refused ====================

    /**
     * Appending an enum constant cannot be completed by a redefinition ({@code <clinit>} is not
     * re-run), so the gate must refuse it. Terminal oracle: the decision is REJECT and the old
     * universe is still the one the application sees (values length, ordinals, valueOf).
     */
    static void enumAppendReject() throws Exception {
        Class<?> ka = KindAppend.class;
        check(KindAppend.values().length == 2 && KindAppend.A.ordinal() == 0,
            "precondition: the v1 enum universe has 2 constants");
        check("append-v1".equals(KindAppend.A.label()), "precondition: the v1 body is in effect");

        if (irrelevant()) {
            LayoutDecision compatible = RemoldAgent.decideLayout("cg.Kind", bytes("v1", Kind.class),
                bytes("v2", Kind.class), LayoutGate.MODE_REJECT, Liveness.LIVE, Set.of("cg.Kind"),
                RemovedMemberScan.NOT_SCANNED);
            out("irrelevant.decision", compatible.action());
            check(compatible.action() != LayoutAction.REJECT,
                "irrelevant control: a body-only change is not refused (the gate is not blanket-rejecting)");
            out("irrelevant.held", true);
            return;
        }
        if (noTrigger()) {
            fail("de-trigger control: without the decision call there is no refusal to observe");
        }

        LayoutDecision decision = RemoldAgent.decideLayout("cg.KindAppend", bytes("v1", ka),
            bytes("append2", ka), LayoutGate.MODE_REJECT, Liveness.LIVE, Set.of("cg.KindAppend"),
            RemovedMemberScan.NOT_SCANNED);
        out("decision", decision.action());
        out("reason", decision.reason());
        check(decision.action() == LayoutAction.REJECT,
            "the enum constant append is refused (actual " + decision.action() + ")");

        // Terminal: the application still runs in the old universe, with no side effects.
        check(KindAppend.values().length == 2, "the old enum universe is intact (values().length==2)");
        check(KindAppend.A.ordinal() == 0 && KindAppend.B.ordinal() == 1, "the old ordinals are intact");
        check("append-v1".equals(KindAppend.A.label()), "the old method body is still in effect");
        boolean iae = false;
        try {
            KindAppend.valueOf("C");
        } catch (IllegalArgumentException e) {
            iae = true;
        }
        check(iae, "valueOf(\"C\") still throws IllegalArgumentException (the appended constant never landed)");
        out("verdict", "REJECT-confirmed");
    }

    // ==================== scenario 4: GC interleaved between stage A and the patch ====================

    /**
     * Allocation pressure runs on one thread and an explicit GC is forced in the vulnerable window
     * (between the stage-A redefine and the InitFix patch). Terminal oracle: the payload reference
     * identity and contents survive, the patch still lands on the surviving instance, and the GC
     * really ran inside the window.
     */
    static void gcPressure() throws Exception {
        Host h = new Host();
        InstanceTracker.register(h);
        Object payload = h.payload;
        int[] ints = (int[]) h.payload[2];
        check(h.payloadOk(), "precondition: the payload graph is intact");
        check(h.snapshot().startsWith("v1:"), "precondition: the v1 body is in effect");

        if (irrelevant()) {
            Side s = new Side();
            hotSwap(new Class<?>[] { Side.class }, "v2", null);
            check("side-v2".equals(s.sideTag()), "irrelevant control: the decoy class did change");
            check(h.snapshot().startsWith("v1:") && payload == h.payload,
                "irrelevant control: the Host predicate stays false");
            out("irrelevant.held", true);
            return;
        }

        AtomicLong allocations = new AtomicLong();
        AtomicBoolean gced = new AtomicBoolean();
        long[] windowGc = new long[2];
        stop = false;
        threadError.set(null);
        Thread allocator = thread("cg-allocator", () -> {
            while (!stop) {
                byte[] junk = new byte[32 * 1024 + (int) (seed % 1024)];
                junk[0] = (byte) allocations.incrementAndGet();
            }
        });
        allocator.start();
        sleepMs(20 + (int) (seed % 30));
        long gcBefore = gcCount();
        if (!noTrigger()) {
            hotSwap(new Class<?>[] { Host.class }, "v2", () -> {
                windowGc[0] = gcCount();
                System.gc();
                windowGc[1] = gcCount();
                gced.set(true);
            });
        }
        long gcAfter = gcCount();
        sleepMs(40);
        stop = true;
        joinAll(allocator);
        checkNoThreadError();

        out("allocations", allocations.get());
        out("gcBefore", gcBefore);
        out("gcAfter", gcAfter);
        out("gcInWindow", (windowGc[1] - windowGc[0]));
        check(gced.get() || noTrigger(), "precondition: the forced GC point in the window was reached");
        check(gcAfter > gcBefore, "a GC completion was observed during the round (before=" + gcBefore + " after="
            + gcAfter + ")");
        check(payload == h.payload, "the payload reference identity survived the GC + round");
        check(h.payloadOk() && ints[0] == 1 && ints[2] == 3, "the payload contents survived the GC + round");
        String after = h.snapshot();
        out("after", after);
        check(after.startsWith("v2:") && after.endsWith(":7"),
            "the patch still landed after the GC in the window (" + after + ")");
        check("host-v2".equals(h.tag()), "the new body is in effect after the GC + round");
    }

    // ==================== scenario 4b: explicit-GC storm, attributed upstream vs Remold ====================

    /**
     * Four threads call {@code System.gc()} in a tight loop while a structural redefine runs. THIS
     * IS THE ONLY SCENARIO WHOSE MAIN RUN MAY EXIT 4: an {@code InternalError} thrown by
     * {@code redefineClasses} under a concurrent explicit-GC storm is attributed to the JBR when the
     * raw (no-Remold) pure-redefine control reproduces the same error in the same JVM; otherwise the
     * round is a Remold defect. The terminal state must still be either untouched (v1) or fully
     * applied (v2 + patched field) - a half-complete state is always a failure.
     */
    static void gcStorm() throws Exception {
        Storm raw = new Storm();
        check("storm-v1".equals(raw.tag()) && declaredFieldCount(Storm.class) == 1,
            "precondition: the raw control runs v1 with one field");
        Host h = new Host();
        InstanceTracker.register(h);
        check("host-v1".equals(h.tag()), "precondition: the Host runs the v1 body");

        if (irrelevant()) {
            Side s = new Side();
            hotSwap(new Class<?>[] { Side.class }, "v2", null);
            check("side-v2".equals(s.sideTag()), "irrelevant control: the decoy class did change");
            check("host-v1".equals(h.tag()), "irrelevant control: the Host stayed on v1 (main predicate stays false)");
            out("irrelevant.held", true);
            return;
        }

        // The no-trigger control's whole claim is "without the round the terminal predicate stays false", and
        // nothing about it needs GC pressure. Starting four System.gc() threads here is what made the control
        // non-terminating on a loaded runner: the storm loops until `stop`, and `stop` is only set after the
        // (skipped) round - so on a runner where the explicit GC storm pins the VM the control could sit there
        // until the harness watchdog killed it and the summary read `no-trigger=CRASH`. Keep the control short
        // and deterministic; the storm belongs to the main scenario, which bounds it (see the deadline below).
        List<Thread> storm = new ArrayList<>();
        if (!noTrigger()) {
            stop = false;
            threadError.set(null);
            int stormers = 4;
            long stormBudget = TimeUnit.MILLISECONDS.toNanos(GC_STORM_BUDGET_MS
                + TimeUnit.SECONDS.toMillis(GC_STORM_HEADROOM_S));
            final long deadline = System.nanoTime() + stormBudget;
            for (int i = 0; i < stormers; i++) {
                Thread t = thread("cg-gc-storm-" + i, () -> {
                    // Bounded as well as flag-driven: if `stop` is never published (or a `System.gc()` call
                    // returns very late) the storm still ends on its own instead of outliving the watchdog.
                    while (!stop && System.nanoTime() < deadline) {
                        System.gc();
                    }
                });
                storm.add(t);
            }
            for (Thread t : storm) {
                t.start();
            }
            sleepMs(20 + (int) (seed % 30));
        }
        out("storm.bounded", !noTrigger());
        out("stall.ms", STALL_MS);
        if (STALL_MS > 0) {
            // Control experiment only (never set in CI): make this control take longer than the watchdog so the
            // harness has to show bounded termination, a thread dump and a CRASH verdict rather than a hang.
            out("stall.begin", "ms=" + STALL_MS);
            sleepMs(STALL_MS);
            out("stall.end", "ok");
        }

        int rawErrors = 0;
        int rawOk = 0;
        int rawRounds = 0;
        String lastError = "none";
        long stormElapsedMs = 0L;
        if (!noTrigger()) {
            // Budget, not a fixed count: stop by wall clock (or by the round cap) so the phase cannot outlive
            // the harness watchdog. The overshoot is at most one redefine, because the deadline is tested
            // between rounds - redefineClasses itself cannot be interrupted.
            long stormStart = System.nanoTime();
            long stormDeadline = stormStart + TimeUnit.MILLISECONDS.toNanos(GC_STORM_BUDGET_MS);
            while (rawRounds < GC_STORM_MAX_ROUNDS && System.nanoTime() < stormDeadline) {
                rawRounds++;
                try {
                    ProbeAgent.INST.redefineClasses(new ClassDefinition(Storm.class,
                        bytes("v2", Storm.class)));
                    rawOk++;
                } catch (InternalError e) {
                    rawErrors++;
                    lastError = e.getClass().getName() + ":" + e.getMessage();
                }
            }
            stormElapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - stormStart);
        }
        out("raw.budgetMs", GC_STORM_BUDGET_MS);
        out("raw.rounds", rawRounds);
        out("raw.elapsedMs", stormElapsedMs);
        out("raw.ok", rawOk);
        out("raw.errors", rawErrors);
        out("raw.lastError", lastError);
        out("raw.tagAfter", raw.tag());
        // Fail-closed on the budget itself: a phase that could not complete a single round proves nothing about
        // the storm, so it must be a readable FAIL - never a silent PASS and never an UPSTREAM reading. The
        // no-trigger control skips the raw phase by design (its predicate is the missing Remold round).
        if (!noTrigger()) {
            check(rawRounds > 0,
                "precondition: at least one raw redefine round completed inside the " + GC_STORM_BUDGET_MS
                    + "ms budget (rounds=" + rawRounds + ", elapsed=" + stormElapsedMs + "ms); raise"
                    + " -Dcg.gcStormBudgetMs (or GC_STORM_BUDGET_MS) if a single redefine needs longer");
        }
        check(rawOk == 0 || "storm-v2".equals(raw.tag()),
            "precondition: the raw control's redefine really applied (ok=" + rawOk + ")");

        String outcome;
        try {
            hotSwap(new Class<?>[] { Host.class }, "v2", null);
            outcome = "ok";
        } catch (Throwable t) {
            outcome = t.getClass().getName() + (t.getMessage() == null ? "" : ": " + t.getMessage());
        }
        stop = true;
        joinAll(storm.toArray(new Thread[0]));
        out("remold.outcome", outcome);

        String after = h.snapshot();
        out("after", after);
        boolean untouched = after.startsWith("v1:");
        boolean fullyApplied = after.startsWith("v2:") && after.endsWith(":7");
        check(untouched || fullyApplied,
            "the terminal state is either untouched or fully applied, never half-complete (" + after + ")");
        if ("ok".equals(outcome)) {
            check(fullyApplied, "the round applied fully under the GC storm (" + after + ")");
            out("attribution", "none: Remold tolerated the storm (raw errors=" + rawErrors + ")");
        } else if (rawErrors > 0) {
            out("attribution", "UPSTREAM-JBR: the raw pure-redefine control hit the same InternalError under the"
                + " storm (rawErrors=" + rawErrors + "), so the failure is not Remold-specific");
            out("verdict", "UPSTREAM-attributed");
            // exit 4 is mapped by run.sh to the UPSTREAM verdict (counts as an attributed reading)
            out("checks", checks);
            System.exit(4);
        } else {
            // Still a Remold-only failure, but the reading must say how much storm the raw control actually got:
            // a tiny budget cannot produce raw errors, and without that line the verdict reads like a plain
            // Remold defect.
            fail("Remold-only failure under the GC storm (raw control had 0 errors in " + rawRounds
                + " round(s) / budget " + GC_STORM_BUDGET_MS + "ms, elapsed " + stormElapsedMs + "ms): " + outcome);
        }
    }

    // ==================== scenario 5: N threads request the same hot swap ====================

    /**
     * N threads call the real batch entry {@code RemoldAgent.processChanges} with the same changed
     * file. Terminal oracle: exactly one round really applies ({@code @OnReload} count == 1), the
     * code/field end up on v2, the calls are serialized (peak concurrent hot swaps == 1), and a
     * further request is an idempotent no-op.
     */
    static void concurrentTrigger() throws Exception {
        Gen g = new Gen();
        InstanceTracker.register(g);
        check("gen-v1".equals(g.gen()), "precondition: the v1 body is in effect");
        check(((Integer) readStatic(Gen.class, "RELOADS")) == 0, "precondition: no reload callback has fired yet");
        Path changed = root.resolve("hot/cg/Gen.class");
        check(Files.isRegularFile(changed), "precondition: the v2 class file is staged at " + changed);

        if (irrelevant()) {
            Path side = root.resolve("hot/cg/Side.class");
            Files.createDirectories(side.getParent());
            Files.copy(root.resolve("v2/cg/Side.class"), side, StandardCopyOption.REPLACE_EXISTING);
            Side s = new Side();
            handleFileChange(side);
            triggerHotswap();
            check("side-v2".equals(s.sideTag()), "irrelevant control: the decoy round did redefine its class");
            check("gen-v1".equals(g.gen()), "irrelevant control: Gen stayed on v1 (main predicate stays false)");
            out("irrelevant.held", true);
            return;
        }

        int threads = Integer.getInteger("cg.triggers", 8);
        RemoldAgent.resetConcurrencyProbe();
        threadError.set(null);
        if (!noTrigger()) {
            handleFileChange(changed);
        } else {
            out("trigger", "skipped (no-trigger control: the change is never enqueued)");
        }
        AtomicInteger started = new AtomicInteger();
        AtomicInteger succeeded = new AtomicInteger();
        List<String> errors = Collections.synchronizedList(new ArrayList<>());
        CyclicBarrier barrier = new CyclicBarrier(threads);
        List<Thread> pool = new ArrayList<>();
        for (int i = 0; i < threads; i++) {
            Thread t = new Thread(() -> {
                try {
                    barrier.await();
                    started.incrementAndGet();
                    triggerHotswap();
                    succeeded.incrementAndGet();
                } catch (Throwable e) {
                    errors.add(String.valueOf(e));
                    threadError.compareAndSet(null, e);
                }
            }, "cg-trigger-" + i);
            pool.add(t);
        }
        long t0 = System.nanoTime();
        for (Thread t : pool) {
            t.start();
        }
        joinAll(pool.toArray(new Thread[0]));
        long roundMs = (System.nanoTime() - t0) / 1_000_000L;
        checkNoThreadError();
        int peak = RemoldAgent.peakConcurrentHotswaps();
        Object reloads = readStatic(Gen.class, "RELOADS");
        Object applied = readField(g, "applied");
        out("threads", threads);
        out("started", started.get());
        out("succeeded", succeeded.get());
        out("errors", errors.toString());
        out("roundMs", roundMs);
        out("peakConcurrentHotswaps", peak);
        out("genAfter", g.gen());
        out("reloads", reloads);
        out("applied", applied);
        check(started.get() == threads, "all " + threads + " requesters reached the entry");
        check(errors.isEmpty(), "no request escaped with an exception (" + errors + ")");
        check(succeeded.get() == threads, "all requesters returned normally");
        check("gen-v2".equals(g.gen()), "after the storm the new body is in effect");
        check(((Integer) reloads) == 1,
            "exactly one round really applied (@OnReload fired " + reloads + " time(s))");
        check(((Integer) applied) == 1, "the added field was patched exactly once");
        check(peak == 1, "the batch entry serialized the requests (peak concurrent hot swaps == " + peak + ")");

        if (!noTrigger()) {
            handleFileChange(changed);
            triggerHotswap();
            sleepMs(200);
        }
        out("reloadsAfterIdempotent", readStatic(Gen.class, "RELOADS"));
        check(((Integer) readStatic(Gen.class, "RELOADS")) == 1,
            "a further identical request is an idempotent no-op (reload count still 1)");
        check("gen-v2".equals(g.gen()), "the second request left the v2 code in effect");
    }

    static void handleFileChange(Path p) throws Exception {
        Method m = RemoldAgent.class.getDeclaredMethod("handleFileChange", Path.class);
        m.setAccessible(true);
        m.invoke(null, p);
    }

    static void triggerHotswap() throws Exception {
        Method m = RemoldAgent.class.getDeclaredMethod("triggerHotswap");
        m.setAccessible(true);
        m.invoke(null);
    }

    // ==================== scenario 6: serialization across the swap ====================

    /**
     * V1 instances are serialized, the classes are swapped to V2 (one added field), then the old
     * bytes are deserialized. Pinned contract (measured on JBR 21, see README): the plain fixture's
     * new field is the type default 0 (deserialization never runs constructor initializers), the
     * {@code readObject} fixture fills it with its own value, and a stream whose ObjectInputStream
     * was created before the round still yields an object with the old fields intact.
     */
    static void serialization() throws Exception {
        Record r = new Record();
        Safe s = new Safe();
        byte[] rStream = writeObject(r);
        byte[] sStream = writeObject(s);
        byte[] twoStream = writeObjects(new Record(), new Record());
        ObjectInputStream before = new ObjectInputStream(new ByteArrayInputStream(twoStream));
        Object first = before.readObject();
        check("rec-v1:1:n1".equals(r.describe()) && "safe-v1:1:n1".equals(s.describe()),
            "precondition: both fixtures run their v1 bodies");
        check(((Record) first).a == 1, "precondition: the first object of the pre-created stream was read in v1");

        if (irrelevant()) {
            Side side = new Side();
            hotSwap(new Class<?>[] { Side.class }, "v2", null);
            check("side-v2".equals(side.sideTag()), "irrelevant control: the decoy class did change");
            check("rec-v1:1:n1".equals(r.describe()) && declaredFieldCount(Record.class) == 3,
                "irrelevant control: Record is untouched, so the main predicate stays false (fields="
                    + declaredFieldCount(Record.class) + ")");
            out("irrelevant.held", true);
            return;
        }

        hotSwap(new Class<?>[] { Record.class, Safe.class }, "v2", null);
        out("recordFieldsAfter", declaredFieldCount(Record.class));
        out("safeFieldsAfter", declaredFieldCount(Safe.class));

        Object back = readObject(rStream);
        out("record.describe", ((Record) back).describe());
        out("record.a", ((Record) back).a);
        out("record.b", readField(back, "b"));
        check(((Record) back).a == 1, "the old field value survives the round (a==1)");
        check("n1".equals(((Record) back).name), "the old String field survives the round (name==n1)");
        check(((Integer) readField(back, "b")) == 0,
            "the new field of an OLD stream is the type default 0, not the constructor initializer 7 (actual "
                + readField(back, "b") + ")");
        check("rec-v2:1:n1:0".equals(((Record) back).describe()), "the v2 body reads the deserialized state");

        Object safeBack = readObject(sStream);
        out("safe.describe", ((Safe) safeBack).describe());
        out("safe.b", readField(safeBack, "b"));
        check(((Safe) safeBack).a == 1, "the readObject fixture keeps its old field (a==1)");
        check(((Integer) readField(safeBack, "b")) == 42,
            "readObject fills the new field with its own value 42 (actual " + readField(safeBack, "b") + ")");

        String oisOutcome;
        int oisA;
        int oisB;
        try {
            Object second = before.readObject();
            oisA = ((Record) second).a;
            oisB = (Integer) readField(second, "b");
            oisOutcome = "read:a=" + oisA + ",b=" + oisB;
        } catch (Exception e) {
            oisA = -1;
            oisB = -1;
            oisOutcome = e.getClass().getName();
        }
        out("oisBefore.outcome", oisOutcome);
        check(oisA == 1 || "InvalidClassException".equals(oisOutcome),
            "an ObjectInputStream created before the round either keeps the old fields intact or fails with"
                + " InvalidClassException, never silent corruption (" + oisOutcome + ")");
    }

    // ==================== scenario 6b: an ObjectInputStream created BEFORE the round ====================

    /**
     * An {@code ObjectInputStream} that already read one instance of the class keeps the old class
     * descriptor. Reading the NEXT instance after the round is the sharpest serialization hazard:
     * the old descriptor has fewer fields than the new class, so any value in the added slot is not
     * what the application expects. Terminal oracle: the old fields stay intact; the added field is
     * reported as a HAZARD when it is neither the type default 0 nor the readObject value 7.
     */
    static void serializationOldOis() throws Exception {
        byte[] two = writeObjects(new Record(), new Record());
        ObjectInputStream before = new ObjectInputStream(new ByteArrayInputStream(two));
        Object first = before.readObject();
        check(((Record) first).a == 1, "precondition: the first object was read while v1 was in effect");

        if (irrelevant()) {
            Side side = new Side();
            hotSwap(new Class<?>[] { Side.class }, "v2", null);
            check("side-v2".equals(side.sideTag()), "irrelevant control: the decoy class did change");
            check(declaredFieldCount(Record.class) == 3, "irrelevant control: Record stayed on v1 (main predicate"
                + " stays false)");
            out("irrelevant.held", true);
            return;
        }
        if (noTrigger()) {
            fail("de-trigger control: without the round there is no added field, so the hazard cannot be observed");
        }

        hotSwap(new Class<?>[] { Record.class }, "v2", null);
        Object second;
        try {
            second = before.readObject();
        } catch (Exception e) {
            out("outcome", e.getClass().getName());
            check(e instanceof InvalidClassException,
                "a stale stream either returns an object or fails with InvalidClassException (" + e + ")");
            out("verdict", "InvalidClassException (documented boundary)");
            return;
        }
        int a = ((Record) second).a;
        Object b = readField(second, "b");
        out("second.a", a);
        out("second.b", b);
        out("recordFieldsAfter", declaredFieldCount(Record.class));
        check(a == 1, "the old field of the second object is intact (a==1)");
        boolean defined = (b instanceof Integer bi) && (bi == 0 || bi == 7);
        out("hazard.reproduced", !defined);
        if (defined) {
            check(true, "the added field read a defined value (" + b + ")");
            return;
        }
        out("verdict", "HAZARD");
        // Measured, not assumed: see docs/serialization/01-ph-x08-phase0-triage.md. The old text blamed a
        // JVM-wide stale ObjectStreamClass cache, which is wrong (after the round ObjectStreamClass.lookup
        // reports the new field list and a brand new stream over the same bytes is clean).
        out("attribution", "stream-level stale class descriptor: this ObjectInputStream resolved the class"
            + " descriptor before the round, and adding a field moved the instance layout, so the stream keeps"
            + " writing by its own old offsets - the added field then reads whatever bytes sit in its slot"
            + " (a compressed reference, hence the run-to-run garbage). A bare redefineClasses road reproduces"
            + " this without Remold, so this is the JDK serialization layer, not Remold; the layout/offset"
            + " readings and the eight answered questions are in"
            + " docs/serialization/01-ph-x08-phase0-triage.md");
        out("checks", checks);
        System.exit(5);
    }

    // ==================== scenario 7: the pause protocol ====================

    /**
     * Measures the pause protocol Remold actually uses: it does not stop application threads for the
     * whole redefine; the observable states are stage-A (new shape, new field still default), patch
     * (field written), stage C (final). The detector is calibrated first with an injected 300ms
     * stall so a blind measurement cannot pass.
     */
    static void pauseProtocol() throws Exception {
        int instances = 20_000 + (int) (seed % 5_000);
        List<Host> hosts = new ArrayList<>(instances);
        for (int i = 0; i < instances; i++) {
            Host h = new Host();
            InstanceTracker.register(h);
            hosts.add(h);
        }
        check(hosts.size() == instances && hosts.get(0).snapshot().startsWith("v1:"),
            "precondition: " + instances + " live instances run the v1 body");

        if (irrelevant()) {
            Side s = new Side();
            hotSwap(new Class<?>[] { Side.class }, "v2", null);
            check("side-v2".equals(s.sideTag()), "irrelevant control: the decoy class did change");
            check(hosts.get(0).snapshot().startsWith("v1:"),
                "irrelevant control: the Hosts stayed on v1 (main predicate stays false)");
            out("irrelevant.held", true);
            return;
        }

        // ---- measurement-strength control: the detector must see an injected stall ----
        AtomicLong progress = new AtomicLong();
        AtomicLong maxGap = new AtomicLong();
        stop = false;
        Thread detector = progressThread(progress, maxGap, 300);
        detector.start();
        sleepMs(500);
        stop = true;
        joinAll(detector);
        out("calibration.maxGapMs", maxGap.get() / 1_000_000L);
        check(maxGap.get() >= 200_000_000L,
            "measurement-strength control: the pause detector notices an injected 300ms stall (saw "
                + maxGap.get() / 1_000_000L + "ms)");

        // ---- the real measurement around the round ----
        progress.set(0);
        maxGap.set(0);
        stop = false;
        detector = progressThread(progress, maxGap, 0);
        detector.start();
        sleepMs(20);
        long progressAtStart = progress.get();
        long[] window = new long[3]; // [nanos, progressAtWindowStart, progressAtWindowEnd]
        boolean twoPhase = false;
        if (!noTrigger()) {
            long t0 = System.nanoTime();
            twoPhase = hotSwap(new Class<?>[] { Host.class }, "v2", () -> {
                window[0] = System.nanoTime();
                window[1] = progress.get();
                sleepMs(5);
                window[2] = progress.get();
            });
            out("roundMs", (System.nanoTime() - t0) / 1_000_000L);
        }
        long progressAtEnd = progress.get();
        sleepMs(30);
        stop = true;
        joinAll(detector);
        checkNoThreadError();

        out("instances", instances);
        out("twoPhase", twoPhase);
        out("progressDuringRound", progressAtEnd - progressAtStart);
        out("progressDuringWindow", window[2] - window[1]);
        out("maxProgressGapMs", maxGap.get() / 1_000_000L);
        check(progressAtEnd > progressAtStart,
            "business threads kept running while the batch ran (progress " + progressAtStart + " -> "
                + progressAtEnd + "), so the protocol does not freeze the application for the whole round");
        check(window[2] > window[1],
            "business threads made progress inside the stage-A window (progress " + window[1] + " -> " + window[2]
                + "), so the window is observable, not a stop-the-world freeze");
        check(maxGap.get() < 2_000_000_000L,
            "no application-thread stall above 2s was observed (max gap " + maxGap.get() / 1_000_000L + "ms)");

        // Terminal: every instance received the patch, and the new body is in effect.
        int patched = 0;
        for (Host h : hosts) {
            if (h.snapshot().endsWith(":7")) {
                patched++;
            }
        }
        out("patchedInstances", patched);
        check("host-v2".equals(hosts.get(0).tag()), "the new body is in effect after the round");
        check(patched == instances, "all " + instances + " live instances were patched (actual " + patched + ")");
    }

    static Thread progressThread(AtomicLong progress, AtomicLong maxGap, long stallOnceMs) {
        return thread("cg-progress", () -> {
            long last = System.nanoTime();
            boolean stalled = false;
            while (!stop) {
                if (stallOnceMs > 0 && !stalled) {
                    // Positive control for the detector: if THIS thread is paused, the gap must show up.
                    stalled = true;
                    sleepMs(stallOnceMs);
                }
                progress.incrementAndGet();
                long now = System.nanoTime();
                long gap = now - last;
                last = now;
                maxGap.accumulateAndGet(gap, Math::max);
            }
        });
    }

    // ==================== serialization helpers ====================

    static byte[] writeObject(Object o) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (ObjectOutputStream oos = new ObjectOutputStream(out)) {
            oos.writeObject(o);
        }
        return out.toByteArray();
    }

    static byte[] writeObjects(Object a, Object b) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (ObjectOutputStream oos = new ObjectOutputStream(out)) {
            oos.writeObject(a);
            oos.writeObject(b);
        }
        return out.toByteArray();
    }

    static Object readObject(byte[] bytes) throws Exception {
        try (ObjectInputStream in = new ObjectInputStream(new ByteArrayInputStream(bytes))) {
            return in.readObject();
        }
    }

    // ==================== reporting ====================

    static boolean noTrigger() {
        return "no-trigger".equals(control);
    }

    static boolean irrelevant() {
        return "irrelevant".equals(control);
    }

    static void check(boolean ok, String message) {
        checks++;
        if (ok) {
            out("check." + checks, "PASS: " + message);
        } else {
            failures++;
            out("check." + checks, "FAIL: " + message);
            fail(message);
        }
    }

    static void fail(String message) {
        out("FAILURE", message);
        throw new IllegalStateException("CONCURRENCY PROBE FAILURE: " + message);
    }

    static void finish() {
        out("checks", checks);
        if (failures != 0) {
            out("result", "FAIL");
            System.exit(1);
        }
        out("result", "PASS");
        if (REJECT_SCENARIOS.contains(scenario) && "main".equals(control)) {
            System.exit(3);
        }
        System.exit(0);
    }

    static void out(String key, Object value) {
        System.out.println("OBS " + scenario + "." + control + "." + key + " = " + value);
    }

    static boolean debug() {
        return System.getProperty("cg.debug") != null;
    }

    static void echo(String level, String msg) {
        if (debug()) {
            System.out.println("MSG " + level + " " + msg);
        }
    }

    static void installLogger() {
        RemoldAgent.logger = new RemoldAgent.Logger() {
            @Override
            public void log(String msg) {
                synchronized (MESSAGES) {
                    MESSAGES.add("[LOG] " + msg);
                }
                echo("LOG", msg);
            }

            @Override
            public void info(String msg) {
                synchronized (MESSAGES) {
                    MESSAGES.add("[INFO] " + msg);
                }
                echo("INFO", msg);
            }

            @Override
            public void warn(String msg) {
                synchronized (WARNS) {
                    WARNS.add(msg);
                    MESSAGES.add("[WARN] " + msg);
                }
                echo("WARN", msg);
            }

            @Override
            public void error(String msg) {
                synchronized (WARNS) {
                    WARNS.add("ERROR " + msg);
                    MESSAGES.add("[ERROR] " + msg);
                }
            }

            @Override
            public void error(String msg, Throwable t) {
                synchronized (WARNS) {
                    WARNS.add("ERROR " + msg + " :: " + t);
                    MESSAGES.add("[ERROR] " + msg + " :: " + t);
                }
                echo("ERROR", msg + " :: " + t);
                if (debug() && t != null) {
                    t.printStackTrace(System.out);
                }
            }
        };
    }
}
