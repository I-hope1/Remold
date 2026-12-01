package batchscan;

import java.io.File;
import java.io.IOException;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Collectors;

import javax.tools.DiagnosticCollector;
import javax.tools.JavaCompiler;
import javax.tools.JavaFileObject;
import javax.tools.StandardJavaFileManager;
import javax.tools.ToolProvider;

import remold.util.LibTool;

/**
 * IF-X06-BATCH: does the <em>batch</em> instance scan classify instances correctly when many host classes are
 * scanned in one call?
 *
 * <p><b>Which entry point is exercised.</b> {@link LibTool#getInstancesBatch(Class[])} with the diagnostic
 * overload that hands back native segment timings. That call is the batch entry: for K &gt; 1 it goes through
 * {@code nGetInstancesBatch} → one {@code IterateThroughHeap} with a class-bitmask tag per target, chunked at
 * {@link LibTool#BATCH_TARGET_LIMIT} (16) targets per walk. The probe proves it really used that branch instead of
 * silently degrading to the per-class path: {@link LibTool#heapWalkCount()} counts <em>real</em> heap walks in
 * native code, so K=8 or K=16 must add exactly 1 walk and K=32 exactly 2, while a per-class loop would add K. The
 * {@code unbatched-control} scenario performs exactly that per-class loop and asserts the walk count is K, which is
 * what makes "we are on the batch branch" a measurement rather than a claim.</p>
 *
 * <p><b>What decides PASS.</b> Nothing from the scan's own output reaches the expectation. The probe records every
 * object it constructs in a ledger (strong reference + host) at construction time, then checks the scan result
 * against that ledger using reference identity ({@code ==}) only - never {@code equals}/{@code hashCode}/class
 * name/toString. For every host it reports expected / actual / missing / duplicate / foreign, and the scenario is
 * green only when each expected object appears exactly once in its own host's slot and nowhere else.</p>
 *
 * <p>Static collection and concurrent collection are separate scenarios with separate verdicts: "the batch scan
 * classifies a stable heap" and "publishing instances while the batch scan runs" have different failure modes, and
 * a single green would hide which one broke.</p>
 */
public final class BatchScanProbe {

    static final Map<String, String> MODES = new LinkedHashMap<>();

    static {
        MODES.put("static-8", "8 host classes, one batch call, per-host expected/actual/diff");
        MODES.put("static-16", "16 host classes (exactly BATCH_TARGET_LIMIT), one batch call");
        MODES.put("static-32", "32 host classes = 2 chunks, one batch call, still one getInstancesBatch");
        MODES.put("zero-host", "batch includes hosts with no instances next to hosts that have some");
        MODES.put("unrelated", "unrelated classes are instantiated but never in the target set");
        MODES.put("dual-loader", "same class name defined by two loaders in one batch");
        MODES.put("concurrent-8", "instances published while the batch scan runs, 8 hosts");
        MODES.put("concurrent-32", "instances published while the batch scan runs, 32 hosts");
        MODES.put("unbatched-control", "control: per-class loop, must show K heap walks not 1");
        MODES.put("no-scan-control", "de-trigger control: build the heap, never call the scan");
    }

    static String mode;
    static long seed;
    static File work;
    static Fixture fixture;
    static int failures;
    static int checks;

    /**
     * The ledger: the only source of truth for what the scan is supposed to return. Creator threads append while
     * the scan runs, so readers take a snapshot instead of iterating the live list (the probe's own bookkeeping
     * must never be the thing that breaks).
     */
    static final List<Ledger> LEDGER = new ArrayList<>();

    static List<Ledger> snapshot() {
        synchronized (LEDGER) {
            return new ArrayList<>(LEDGER);
        }
    }

    static void record(Ledger entry) {
        synchronized (LEDGER) {
            LEDGER.add(entry);
        }
    }

    static final class Ledger {
        final Object instance;
        final int host;
        final String hostName;
        final int id;
        final boolean beforeScan;

        Ledger(Object instance, int host, String hostName, int id, boolean beforeScan) {
            this.instance = instance;
            this.host = host;
            this.hostName = hostName;
            this.id = id;
            this.beforeScan = beforeScan;
        }
    }

    private BatchScanProbe() {
    }

    public static void main(String[] args) throws Throwable {
        if (args.length == 1 && "--list-modes".equals(args[0])) {
            for (String name : MODES.keySet()) {
                System.out.println("MODE " + name);
            }
            return;
        }
        if (args.length < 2) {
            System.out.println("usage: BatchScanProbe <mode> <seed> [work-dir]");
            System.exit(2);
        }
        mode = args[0];
        seed = Long.parseLong(args[1]);
        work = new File(args.length > 2 ? args[2] : "batchscan-work");
        work.mkdirs();
        if (!MODES.containsKey(mode)) {
            System.out.println("FAILURE unknown mode '" + mode + "' (known: " + String.join(", ", MODES.keySet()) + ")");
            out("VERDICT", "INCONCLUSIVE");
            System.exit(2);
        }
        out("mode", mode);
        out("seed", seed);
        out("jvm", System.getProperty("java.vm.name") + " / " + System.getProperty("java.runtime.version"));
        try {
            if (!LibTool.tryInit()) {
                throw new Inconclusive("LibTool native library is unavailable, so no heap scan can run");
            }
            fixture = Fixture.compile(work, 32);
            out("fixture.hosts", fixture.names.size());
            out("libtool.nativeBatchEntry", LibTool.batchScanIsNative());
            out("libtool.batchTargetLimit", LibTool.BATCH_TARGET_LIMIT);
            if (!LibTool.batchScanIsNative()) {
                throw new Inconclusive("the loaded native library has no batch entry (nGetInstancesBatch); the call "
                    + "would silently degrade to the per-class path, so the batch path cannot be judged here");
            }
            switch (mode) {
                case "static-8" -> staticScan(8, false);
                case "static-16" -> staticScan(16, false);
                case "static-32" -> staticScan(32, false);
                case "zero-host" -> staticScan(8, true);
                case "unrelated" -> relatedAndUnrelated();
                case "dual-loader" -> dualLoader();
                case "concurrent-8" -> concurrentScan(8);
                case "concurrent-32" -> concurrentScan(32);
                case "unbatched-control" -> unbatchedControl();
                case "no-scan-control" -> noScanControl();
                default -> throw new Inconclusive("unhandled mode " + mode);
            }
        } catch (Inconclusive e) {
            out("failure", e.getMessage());
            out("VERDICT", "INCONCLUSIVE");
            System.exit(2);
        }
        out("checks", checks);
        out("failures", failures);
        out("VERDICT", failures == 0 ? "PASS" : "FAIL");
        System.exit(failures == 0 ? 0 : 1);
    }

    // ==================== scenarios ====================

    /** Stable heap, one batch call, per-host expected/actual/diff. */
    static void staticScan(int hosts, boolean withEmptyHosts) throws Throwable {
        Loader loader = fixture.loader();
        List<Class<?>> targets = new ArrayList<>();
        for (int h = 0; h < hosts; h++) {
            Class<?> type = loader.host(h);
            String name = type.getName();
            targets.add(type);
            // Different counts per host on purpose: equal counts would let a cross-host swap look correct.
            int count = withEmptyHosts && h % 3 == 0 ? 0 : (int) (1 + ((h * 7 + seed) % 5) + (h == 0 ? 9 : 0));
            for (int i = 0; i < count; i++) {
                LEDGER.add(new Ledger(instantiate(type, i), h, name, i, true));
            }
        }
        out("hosts", targets.size());
        out("instances.total", LEDGER.size());
        out("host.counts", countsByHost());

        scanChecked(targets, "static", false);
    }

    /** Unrelated classes exist in the heap with the same shape; they must never surface in any slot. */
    static void relatedAndUnrelated() throws Throwable {
        Loader loader = fixture.loader();
        List<Class<?>> targets = new ArrayList<>();
        for (int h = 0; h < 8; h++) {
            Class<?> type = loader.host(h);
            targets.add(type);
            for (int i = 0; i < 3; i++) {
                LEDGER.add(new Ledger(instantiate(type, i), h, type.getName(), i, true));
            }
        }
        int decoys = 0;
        // Hosts 8..11 are never passed as targets: same shape, same loader, different name.
        for (int d = 8; d < 12; d++) {
            Class<?> unrelated = loader.host(d);
            for (int i = 0; i < 3; i++) {
                instantiate(unrelated, i);
                decoys++;
            }
        }
        out("hosts", targets.size());
        out("unrelated.instances", decoys);
        Object[][] scanned = scanChecked(targets, "unrelated-input", false);
        // Nothing outside the ledger may appear anywhere, which also rules out the decoys leaking in.
        Map<Object, Ledger> index = new java.util.IdentityHashMap<>();
        for (Ledger entry : snapshot()) {
            index.put(entry.instance, entry);
        }
        int outside = 0;
        for (Object[] slot : scanned) {
            for (Object got : slot) {
                if (!index.containsKey(got)) {
                    outside++;
                }
            }
        }
        out("unrelated.leaked", outside);
        check(outside == 0, "no object outside the ledger (including the " + decoys
            + " unrelated instances) appeared in any slot (leaked=" + outside + ")");
    }

    /** Two loaders define the same class name; one batch must keep them apart. */
    static void dualLoader() throws Throwable {
        Loader first = fixture.loader();
        Loader second = fixture.loader();
        Class<?> a = first.host(0);
        Class<?> b = second.host(0);
        check(a != b && a.getName().equals(b.getName()),
            "the two targets share a class name but are different Class objects (a==b? " + (a == b) + ")");
        List<Class<?>> targets = List.of(a, b);
        out("hosts", targets.size());
        for (int i = 0; i < 4; i++) {
            LEDGER.add(new Ledger(instantiate(a, i), 0, "loader1", i, true));
        }
        for (int i = 0; i < 7; i++) {
            LEDGER.add(new Ledger(instantiate(b, 100 + i), 1, "loader2", 100 + i, true));
        }
        // Best-effort GC of the temporary per-load ledger entries is unnecessary: only these 11 objects exist.
        Object[][] scanned = scanChecked(targets, "dual-loader", false);
        out("dualLoader.hostCounts", countsByHost());
        Map<Object, Ledger> index = new java.util.IdentityHashMap<>();
        for (Ledger entry : snapshot()) {
            index.put(entry.instance, entry);
        }
        int wrongLoader = 0;
        for (int slot = 0; slot < 2; slot++) {
            for (Object got : scanned[slot]) {
                Ledger owner = index.get(got);
                if (owner == null || owner.host != slot) {
                    wrongLoader++;
                }
            }
        }
        out("dualLoader.crossLoaderPlacements", wrongLoader);
        check(wrongLoader == 0, "an instance defined by loader1 never lands in loader2's slot and vice versa"
            + " (wrongLoader=" + wrongLoader + ")");
    }

    /**
     * Instances are published while the batch scan runs. Two separate claims:
     * objects published before the scan started must all be collected (the migration promise), and every object
     * the scan returns must be one the probe published, at most once, in its own host's slot.
     */
    static void concurrentScan(int hosts) throws Throwable {
        Loader loader = fixture.loader();
        List<Class<?>> targets = new ArrayList<>();
        for (int h = 0; h < hosts; h++) {
            Class<?> type = loader.host(h);
            targets.add(type);
            for (int i = 0; i < 4; i++) {
                LEDGER.add(new Ledger(instantiate(type, i), h, type.getName(), i, true));
            }
        }
        AtomicBoolean stop = new AtomicBoolean();
        AtomicLong published = new AtomicLong();
        List<Thread> creators = new ArrayList<>();
        CountDownLatch running = new CountDownLatch(hosts);
        for (int h = 0; h < hosts; h++) {
            final int host = h;
            final Class<?> type = targets.get(h);
            Thread t = new Thread(() -> {
                running.countDown();
                int id = 1000;
                while (!stop.get()) {
                    Object made = instantiateQuietly(type, id++);
                    if (made == null) {
                        break;
                    }
                    // Publish immediately: the strong reference enters the ledger before anything else happens,
                    // so the ledger is a happened-before record, never a guess about the scan.
                    record(new Ledger(made, host, type.getName(), id - 1, false));
                    published.incrementAndGet();
                }
            }, "creator-" + h);
            t.setDaemon(true);
            creators.add(t);
            t.start();
        }
        boolean allUp = running.await(10, TimeUnit.SECONDS);
        check(allUp, "all " + hosts + " creator threads were running before the scan started");
        out("hosts", targets.size());
        out("instances.total", countBeforeScan());
        out("concurrent.instancesBeforeScan", countBeforeScan());

        long[] timings = new long[6];
        long before = LibTool.heapWalkCount();
        Object[][] scanned;
        try {
            scanned = scanBatch(targets, timings);
        } finally {
            stop.set(true);
            for (Thread t : creators) {
                t.join(5000);
            }
        }
        long walked = LibTool.heapWalkCount() - before;
        long expectedWalks = (targets.size() + LibTool.BATCH_TARGET_LIMIT - 1L) / LibTool.BATCH_TARGET_LIMIT;
        out("concurrent.publishedTotal", published.get());
        out("scan.heapsWalks", walked);
        out("scan.heapsWalks.expected", expectedWalks);
        out("scan.timing.iterateNanos", timings[1]);
        check(walked == expectedWalks, "the concurrent batch call still cost " + expectedWalks + " heap walk(s) for "
            + targets.size() + " targets (measured " + walked + ")");
        verify(targets, scanned, "concurrent", true);
    }

    /** Control: the per-class loop the batch entry replaces. Walk count must be K, not 1. */
    static void unbatchedControl() throws Throwable {
        Loader loader = fixture.loader();
        List<Class<?>> targets = new ArrayList<>();
        for (int h = 0; h < 8; h++) {
            Class<?> type = loader.host(h);
            targets.add(type);
            for (int i = 0; i < 2; i++) {
                LEDGER.add(new Ledger(instantiate(type, i), h, type.getName(), i, true));
            }
        }
        out("hosts", targets.size());
        out("instances.total", LEDGER.size());
        long before = LibTool.heapWalkCount();
        Object[][] scanned = new Object[targets.size()][];
        for (int i = 0; i < targets.size(); i++) {
            scanned[i] = LibTool.getInstances(targets.get(i));
        }
        long walked = LibTool.heapWalkCount() - before;
        out("control.unbatched.heapsWalks", walked);
        out("control.unbatched.targets", targets.size());
        check(walked == targets.size(), "the per-class loop really costs one heap walk per target (measured "
            + walked + " for " + targets.size() + " targets) - this is what the batch entry is supposed to avoid");
        verify(targets, scanned, "unbatched-control", false);
    }

    /** De-trigger control: the heap exists, the scan never runs, so nothing may be claimed about it. */
    static void noScanControl() throws Throwable {
        Loader loader = fixture.loader();
        List<Class<?>> targets = new ArrayList<>();
        for (int h = 0; h < 8; h++) {
            Class<?> type = loader.host(h);
            targets.add(type);
            for (int i = 0; i < 3; i++) {
                LEDGER.add(new Ledger(instantiate(type, i), h, type.getName(), i, true));
            }
        }
        out("hosts", targets.size());
        out("instances.total", LEDGER.size());
        out("control.noScan.instances", LEDGER.size());
        long walks = LibTool.heapWalkCount();
        out("control.noScan.heapsWalks", walks);
        check(walks == 0, "without a scan no heap walk happened at all (measured " + walks
            + "), so a green below cannot come from an earlier traversal");
        // Instances still behave: reading them back proves the heap is real, not that a scan classified it.
        int readable = 0;
        for (Ledger entry : snapshot()) {
            if (readTag(entry.instance) != null) {
                readable++;
            }
        }
        out("control.noScan.readable", readable);
        check(readable == LEDGER.size(), "every ledgered instance is readable without any scan (readable="
            + readable + "/" + LEDGER.size() + ")");
    }

    /**
     * Runs the batch entry once and checks the two things that make the call meaningful before comparing objects:
     * the heap walks really cost one traversal per chunk (not one per target), and the native segment timings show
     * the traversal happened. The instance comparison is delegated to {@link #verify}.
     */
    static Object[][] scanChecked(List<Class<?>> targets, String label, boolean partial) {
        long[] timings = new long[6];
        long before = LibTool.heapWalkCount();
        Object[][] scanned = scanBatch(targets, timings);
        long walked = LibTool.heapWalkCount() - before;
        long expected = (targets.size() + LibTool.BATCH_TARGET_LIMIT - 1L) / LibTool.BATCH_TARGET_LIMIT;
        out("scan.heapsWalks", walked);
        out("scan.heapsWalks.expected", expected);
        out("scan.timing.iterateNanos", timings[1]);
        out("scan.timing.rawCount", timings[5]);
        check(walked == expected, "the batch call really walked the heap " + expected + " time(s) for "
            + targets.size() + " targets, not once per target (measured " + walked + ")");
        check(timings[1] > 0, "native segment timings confirm the batch traversal ran (iterate=" + timings[1] + "ns)");
        verify(targets, scanned, label, partial);
        return scanned;
    }

    // ==================== the batch entry ====================

    /**
     * The one place the probe touches the product. Kept tiny and named so the mutation script has a single
     * injection point that simulates a defective scan (a dropped object, a duplicated object).
     */
    static Object[][] scanBatch(List<Class<?>> targets, long[] timings) {
        return LibTool.getInstancesBatch(targets.toArray(new Class<?>[0]), timings);
    }

    // ==================== verification ====================

    /**
     * Per-host comparison against the ledger, by reference identity only.
     *
     * @param partial when true, instances published during the scan may legitimately be absent (the traversal may
     *                already have passed their host), so only the pre-scan cohort is required to be complete; the
     *                "no phantom / no duplicate / no foreign host" rules still hold for everything returned.
     */
    static void verify(List<Class<?>> targets, Object[][] scanned, String label, boolean partial) {
        List<Ledger> ledger = snapshot();
        Map<Object, Ledger> index = new java.util.IdentityHashMap<>();
        for (Ledger entry : ledger) {
            index.put(entry.instance, entry);
        }
        check(scanned != null && scanned.length == targets.size(),
            label + ": the batch entry returned one slot per target (" + (scanned == null ? "null" : scanned.length)
                + " vs " + targets.size() + ")");
        if (scanned == null || scanned.length != targets.size()) {
            return;
        }
        int totalMissing = 0;
        int totalDuplicate = 0;
        int totalForeign = 0;
        int totalActual = 0;
        int duringScan = 0;
        for (int h = 0; h < targets.size(); h++) {
            Set<Object> identity = Collections.newSetFromMap(new java.util.IdentityHashMap<>());
            int actual = 0;
            int duplicate = 0;
            int foreign = 0;
            List<Object> list = scanned[h] == null ? List.of() : List.of(scanned[h]);
            for (Object got : list) {
                actual++;
                if (!identity.add(got)) {
                    duplicate++;
                }
                Ledger owner = index.get(got);
                if (owner == null || owner.host != h) {
                    foreign++;
                } else if (!owner.beforeScan) {
                    duringScan++;
                }
            }
            int expected = 0;
            int missing = 0;
            for (Ledger entry : ledger) {
                if (entry.host != h) {
                    continue;
                }
                if (partial && !entry.beforeScan) {
                    continue;
                }
                expected++;
                if (!containsIdentity(list, entry.instance)) {
                    missing++;
                }
            }
            out(label + ".host" + h + ".expected", expected);
            out(label + ".host" + h + ".actual", actual);
            out(label + ".host" + h + ".missing", missing);
            out(label + ".host" + h + ".duplicate", duplicate);
            out(label + ".host" + h + ".foreign", foreign);
            totalMissing += missing;
            totalDuplicate += duplicate;
            totalForeign += foreign;
            totalActual += actual;
            check(missing == 0, label + " host " + h + " (" + targets.get(h).getName() + "): every expected "
                + "instance is in its own slot (missing=" + missing + " of " + expected + ")");
            check(duplicate == 0, label + " host " + h + " (" + targets.get(h).getName()
                + "): no instance appears twice (duplicate=" + duplicate + ")");
            check(foreign == 0, label + " host " + h + " (" + targets.get(h).getName()
                + "): no instance from another host or from outside the ledger (foreign=" + foreign + ")");
        }
        // A slot must not simply echo another slot's contents: the union must be handed out exactly once.
        int shared = 0;
        for (int a = 0; a < scanned.length; a++) {
            for (int b = a + 1; b < scanned.length; b++) {
                for (Object x : scanned[a] == null ? List.of() : List.of(scanned[a])) {
                    if (containsIdentity(scanned[b] == null ? List.of() : List.of(scanned[b]), x)) {
                        shared++;
                    }
                }
            }
        }
        out(label + ".totalExpected", countBeforeScan());
        out(label + ".totalActual", totalActual);
        out(label + ".totalMissing", totalMissing);
        out(label + ".totalDuplicate", totalDuplicate);
        out(label + ".totalForeign", totalForeign);
        out(label + ".sharedBetweenSlots", shared);
        out(label + ".collectedFromDuringScanCohort", duringScan);
        check(shared == 0, label + ": no object is reported by two different host slots (shared=" + shared + ")");
    }

    static int indexOf(Object instance) {
        List<Ledger> all = snapshot();
        for (int i = 0; i < all.size(); i++) {
            if (all.get(i).instance == instance) {
                return i;
            }
        }
        return -1;
    }

    static boolean containsIdentity(List<Object> list, Object want) {
        for (Object got : list) {
            if (got == want) {
                return true;
            }
        }
        return false;
    }

    static int countBeforeScan() {
        int n = 0;
        for (Ledger entry : snapshot()) {
            if (entry.beforeScan) {
                n++;
            }
        }
        return n;
    }

    static String countsByHost() {
        Map<Integer, Integer> counts = new LinkedHashMap<>();
        for (Ledger entry : snapshot()) {
            counts.merge(entry.host, 1, Integer::sum);
        }
        return counts.toString();
    }

    // ==================== fixture generation ====================

    static Object instantiate(Class<?> type, int id) throws Exception {
        return type.getConstructor(int.class, String.class).newInstance(id, type.getName());
    }

    static Object instantiateQuietly(Class<?> type, int id) {
        try {
            return instantiate(type, id);
        } catch (Throwable t) {
            return null;
        }
    }

    /** Reads the instance's own payload through its business method, used only for diagnostics and controls. */
    static String readTag(Object instance) {
        try {
            Method tag = instance.getClass().getMethod("tag");
            tag.setAccessible(true);
            return String.valueOf(tag.invoke(instance));
        } catch (Throwable t) {
            return null;
        }
    }

    static int readId(Object instance) {
        try {
            Field f = instance.getClass().getDeclaredField("id");
            f.setAccessible(true);
            return f.getInt(instance);
        } catch (Throwable t) {
            return -1;
        }
    }

    /**
     * Compiles the host classes once, into {@code <work>/fixtures}, and hands out loaders over that directory.
     * Two loaders over the same directory are two different {@code Class} objects for the same name, which is what
     * the {@code dual-loader} scenario needs; the probe's own loader never sees these classes.
     */
    static final class Fixture {
        final File dir;
        final List<String> names;

        Fixture(File dir, List<String> names) {
            this.dir = dir;
            this.names = names;
        }

        static Fixture compile(File work, int hostCount) throws IOException {
            File src = new File(work, "fixture-src/batchscan/gen");
            File out = new File(work, "fixtures");
            src.mkdirs();
            out.mkdirs();
            List<String> names = new ArrayList<>();
            List<File> files = new ArrayList<>();
            for (int h = 0; h < hostCount; h++) {
                String simple = "H" + h;
                String name = "batchscan.gen." + simple;
                names.add(name);
                File file = new File(src, simple + ".java");
                String text = "package batchscan.gen;\n"
                    + "public class " + simple + " {\n"
                    + "  public final int id;\n"
                    + "  public final String kind;\n"
                    + "  public " + simple + "(int id, String kind) { this.id = id; this.kind = kind; }\n"
                    + "  public String tag() { return kind + \":\" + id; }\n"
                    + "}\n";
                java.nio.file.Files.writeString(file.toPath(), text);
                files.add(file);
            }
            JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
            if (compiler == null) {
                throw new Inconclusive("no system Java compiler; the host fixtures cannot be produced");
            }
            DiagnosticCollector<JavaFileObject> diagnostics = new DiagnosticCollector<>();
            try (StandardJavaFileManager manager = compiler.getStandardFileManager(diagnostics, null, null)) {
                List<String> options = List.of("-nowarn", "-proc:none", "-d", out.getAbsolutePath());
                boolean ok = Boolean.TRUE.equals(compiler.getTask(null, manager, diagnostics, options, null,
                    manager.getJavaFileObjectsFromFiles(files)).call());
                if (!ok) {
                    throw new Inconclusive("javac rejected the host fixtures: " + diagnostics.getDiagnostics()
                        .stream().limit(5).map(String::valueOf).collect(Collectors.joining(" | ")));
                }
            }
            return new Fixture(out, names);
        }

        Loader loader() throws IOException {
            return new Loader(dir, names);
        }
    }

    /** One loader over the compiled fixtures; two instances of this are two loaders of the same class names. */
    static final class Loader extends java.net.URLClassLoader {
        final List<String> names;

        Loader(File dir, List<String> names) throws IOException {
            super(new java.net.URL[] { dir.toURI().toURL() }, BatchScanProbe.class.getClassLoader());
            this.names = names;
        }

        Class<?> host(int index) {
            try {
                return Class.forName(names.get(index), true, this);
            } catch (ClassNotFoundException e) {
                throw new Inconclusive("fixture class " + names.get(index) + " missing: " + e.getMessage());
            }
        }
    }

    // ==================== misc ====================

    static void check(boolean ok, String message) {
        checks++;
        if (ok) {
            out("check." + checks, "PASS: " + message);
        } else {
            failures++;
            out("check." + checks, "FAIL: " + message);
        }
    }

    static void out(String key, Object value) {
        System.out.println("OBS " + mode + "." + key + " = " + value);
    }

    static final class Inconclusive extends RuntimeException {
        Inconclusive(String message) {
            super(message);
        }
    }
}
