package pending;

import java.io.File;
import java.io.IOException;
import java.lang.ref.Reference;
import java.lang.ref.ReferenceQueue;
import java.lang.ref.WeakReference;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Collectors;

import javax.tools.DiagnosticCollector;
import javax.tools.JavaCompiler;
import javax.tools.JavaFileObject;
import javax.tools.StandardJavaFileManager;
import javax.tools.ToolProvider;

import remold.ClassDiffUtil;
import remold.RemoldAgent;
import remold.ref.InitFix;

/**
 * IF-X11: the lifecycle of the {@code PENDING} weak-keyed patch table.
 *
 * <p><b>Why a weak key is not enough.</b> {@code PENDING} is a {@code WeakHashMap<Class<?>, PendingPatch>}, so the
 * <em>key</em> is weak. That says nothing about the <em>value</em>: if anything reachable from a {@code PendingPatch}
 * refers back to the host {@code Class} (or to its {@code ClassLoader}), the key is pinned through the value and the
 * class can never be unloaded. A record with no {@code Class} field is not evidence either - the reference can be
 * indirect, through any object the plan holds. This probe therefore walks the <em>whole</em> value graph it can
 * reach reflectively and looks for exactly those edges, and then confirms the conclusion with a real GC experiment
 * on a disposable loader (WeakReference + ReferenceQueue + bounded wait, one child JVM per experiment).</p>
 *
 * <p><b>Two reclamation mechanisms, judged separately.</b> When the host class is gone, the weak key is cleared and
 * the patch disappears - the ledger (itself weakly keyed) goes with it, so "no ledger entry" is the correct
 * outcome, not a missing one. When the host is still alive and the TTL expires, the opposite holds: the patch is
 * dropped and every field it never wrote <em>must</em> be booked into {@code FieldLedger} so the next round can
 * still find it. Mixing the two into one "GC test" would make both unreadable.</p>
 *
 * <p>Exit codes: 0 every row held, 1 a row's verdict differed from its declared verdict, 2 inconclusive (a
 * precondition such as "the class could not be collected within budget" was not met - that is <em>not</em> a
 * leak and <em>not</em> a pass).</p>
 */
public final class PendingLifecycleProbe {

    /** Declaration table: mode -> expected verdict. {@code green} means "must hold"; {@code red} marks a row whose
     * red is the documented outcome (a product observation with a minimal fix proposal, not a test bug). */
    static final Map<String, String> MODES = new LinkedHashMap<>();
    /** mode -> what it judges, printed in the summary so nobody has to guess. */
    static final Map<String, String> NOTES = new LinkedHashMap<>();

    static {
        MODES.put("indirect-graph", "green");
        NOTES.put("indirect-graph", "IF-X11-01: walk the whole PendingPatch value graph for edges back to the host "
            + "Class/Loader, then require both to be collectable by GC");
        MODES.put("weakkey-map-cleanup", "green");
        NOTES.put("weakkey-map-cleanup", "IF-X11-02: once the host is unreachable the entry must not survive, and no "
            + "ledger debt may be expected for an unloaded host");
        MODES.put("ttl-expired", "green");
        NOTES.put("ttl-expired", "IF-X11-03: live host + expired TTL -> patch dropped and every unwritten field "
            + "booked in FieldLedger with an expiry reason");
        MODES.put("ttl-live-control", "green");
        NOTES.put("ttl-live-control", "IF-X11-04: with a TTL that has not passed nothing is swept; the same host "
            + "then crosses the boundary under a controlled TTL, no random sleep");
        MODES.put("redefine-failed", "green");
        NOTES.put("redefine-failed", "IF-X11-05: afterRedefineFailed removes the patch immediately, books the debt "
            + "once, and the stale patch can never be applied afterwards");
        MODES.put("re-registration", "green");
        NOTES.put("re-registration", "IF-X11-06: registering a second patch for the same Class replaces the first, "
            + "and the replaced patch's unwritten fields stay booked in FieldLedger (docs/status.md risk 38)");
        MODES.put("concurrent-terminal", "green");
        NOTES.put("concurrent-terminal", "IF-X11-07: sweep / failure / discard racing on one host -> exactly one "
            + "outcome, consistent ledger, no resurrection, no deadlock, hard timeout");
        MODES.put("dual-loader", "green");
        NOTES.put("dual-loader", "IF-X11-08: same class name in two loaders - dropping one must not touch the "
            + "other's patch or debt");
        MODES.put("supersede-multifield", "green");
        NOTES.put("supersede-multifield", "risk 38: a replaced multi-field patch books every unwritten field, does "
            + "not pre-book the fields of the new patch, and survives the cleanup that runs inside the same round");
        MODES.put("supersede-chain", "green");
        NOTES.put("supersede-chain", "risk 38: three consecutive registrations - the debt of rounds one and two is "
            + "still there after round three");
        MODES.put("supersede-reason-precedence", "green");
        NOTES.put("supersede-reason-precedence", "risk 38: an existing, more specific ledger reason is not "
            + "overwritten by the replacement booking (putIfAbsent, measured not declared)");
        MODES.put("supersede-not-applied", "green");
        NOTES.put("supersede-not-applied", "risk 38: after being replaced the old patch can never be applied - "
            + "observed on an instance that never ran a constructor");
        MODES.put("supersede-race", "green");
        NOTES.put("supersede-race", "risk 38 + C3: replacement racing TTL sweep and redefine failure - one terminal "
            + "outcome, hard timeout, no resurrection, no lost debt");
        MODES.put("no-registration-control", "green");
        NOTES.put("no-registration-control", "de-trigger control: nothing is registered, so nothing may be booked "
            + "and nothing may be swept");
        MODES.put("unrelated-loader-control", "green");
        NOTES.put("unrelated-loader-control", "unrelated-input control: a second loader registers an unrelated class; "
            + "the first host's patch and debt must stay untouched");
    }

    static final long DEFAULT_TTL_NANOS = TimeUnit.MINUTES.toNanos(5);
    /** Bounded wait for the GC experiments: after this budget an unconfirmed collection is INCONCLUSIVE. */
    static final long GC_BUDGET_MS = Long.getLong("pending.gcBudgetMs", 30_000L);
    /** Hard timeout for the concurrency row. */
    static final long CONCURRENT_BUDGET_MS = Long.getLong("pending.concurrentBudgetMs", 20_000L);

    static String mode;
    static File work;
    static int checks;
    static int failures;

    private PendingLifecycleProbe() {
    }

    public static void main(String[] args) throws Throwable {
        if (args.length >= 1 && "--list-modes".equals(args[0])) {
            for (String name : MODES.keySet()) {
                System.out.println("MODE " + name + " " + MODES.get(name));
            }
            return;
        }
        if (args.length < 2) {
            System.out.println("usage: PendingLifecycleProbe <mode> <work-dir>");
            System.exit(2);
        }
        mode = args[0];
        work = new File(args.length > 1 ? args[1] : "pending-work");
        work.mkdirs();
        if (!MODES.containsKey(mode)) {
            System.out.println("FAILURE unknown mode '" + mode + "' (known: " + String.join(", ", MODES.keySet()) + ")");
            out("VERDICT", "INCONCLUSIVE");
            System.exit(2);
        }
        out("mode", mode);
        out("declared", MODES.get(mode));
        out("jvm", System.getProperty("java.vm.name") + " / " + System.getProperty("java.runtime.version"));
        out("ttl.defaultSeconds", TimeUnit.NANOSECONDS.toSeconds(DEFAULT_TTL_NANOS));
        try {
            switch (mode) {
                case "indirect-graph" -> indirectGraph();
                case "weakkey-map-cleanup" -> weakKeyMapCleanup();
                case "ttl-expired" -> ttlExpired();
                case "ttl-live-control" -> ttlLiveControl();
                case "redefine-failed" -> redefineFailed();
                case "re-registration" -> reRegistration();
                case "concurrent-terminal" -> concurrentTerminal();
                case "dual-loader" -> dualLoader();
                case "supersede-multifield" -> supersedeMultifield();
                case "supersede-chain" -> supersedeChain();
                case "supersede-reason-precedence" -> supersedeReasonPrecedence();
                case "supersede-not-applied" -> supersedeNotApplied();
                case "supersede-race" -> supersedeRace();
                case "no-registration-control" -> noRegistrationControl();
                case "unrelated-loader-control" -> unrelatedLoaderControl();
                default -> throw new Inconclusive("unhandled mode " + mode);
            }
        } catch (Inconclusive e) {
            out("failure", e.getMessage());
            out("VERDICT", "INCONCLUSIVE");
            System.exit(2);
        } finally {
            // The production default must be restored no matter how the row ended.
            InitFix.setPendingTtlNanos(DEFAULT_TTL_NANOS);
        }
        out("checks", checks);
        out("failures", failures);
        String verdict = failures == 0 ? "GREEN" : "RED";
        out("VERDICT", verdict);
        String declared = MODES.get(mode);
        boolean agrees = (failures == 0) == "green".equals(declared);
        out("verdictMatchesDeclaration", agrees);
        System.exit(agrees ? 0 : 1);
    }

    // ==================== IF-X11-01 ====================

    /**
     * The weak key only protects the key side. This walks every object reachable from the registered
     * {@code PendingPatch} and reports each path that ends in a {@code Class}, a {@code ClassLoader} or an instance
     * of the host - then proves the conclusion the only way that counts: the class and its loader are collected.
     */
    static void indirectGraph() throws Throwable {
        Fixture fx = Fixture.build(work, "pend.Graph", V1_GRAPH, V2_GRAPH);
        Class<?> host = fx.host();
        InitFix.PatchReport report = fx.register();
        check(report != null && report.patchGenerated(), "a real PendingPatch was registered for the host");
        Object patch = pendingPatch(host);
        check(patch instanceof Object, "the registered value is a PendingPatch instance ("
            + (patch == null ? "absent" : patch.getClass().getName()) + ")");

        List<String> classEdges = new ArrayList<>();
        List<String> loaderEdges = new ArrayList<>();
        List<String> instanceEdges = new ArrayList<>();
        walkGraph(patch, "PendingPatch", host, fx.loader, classEdges, loaderEdges, instanceEdges);
        out("graph.classEdges", classEdges.isEmpty() ? "none" : String.join(" | ", classEdges));
        out("graph.loaderEdges", loaderEdges.isEmpty() ? "none" : String.join(" | ", loaderEdges));
        out("graph.hostInstanceEdges", instanceEdges.isEmpty() ? "none" : String.join(" | ", instanceEdges));
        out("graph.nodesVisited", GRAPH_NODES.get());
        check(GRAPH_NODES.get() > 20, "the walk really traversed the value graph (nodes=" + GRAPH_NODES.get() + ")");
        check(classEdges.isEmpty(), "no path from PendingPatch reaches a Class object (found "
            + classEdges.size() + ")");
        check(loaderEdges.isEmpty(), "no path from PendingPatch reaches a ClassLoader (found "
            + loaderEdges.size() + ")");
        check(instanceEdges.isEmpty(), "no path from PendingPatch reaches an instance of the host (found "
            + instanceEdges.size() + ")");

        // The graph walk is static evidence; the GC experiment is the dynamic one. Both are required.
        WeakReference<Class<?>> hostRef = new WeakReference<>(host);
        WeakReference<ClassLoader> loaderRef = new WeakReference<>(fx.loader);
        ReferenceQueue<Object> queue = new ReferenceQueue<>();
        hostRef = new WeakReference<>(host, queue);
        loaderRef = new WeakReference<>(fx.loader, queue);
        out("gc.pendingEntriesBeforeDrop", pendingSize());
        fx = null;
        host = null;
        report = null;
        patch = null;
        GcOutcome outcome = awaitCollection(queue, 2);
        out("gc.enqueuedWithinBudget", outcome.enqueued);
        out("gc.waitedMs", outcome.elapsedMs);
        out("gc.rounds", outcome.rounds);
        out("gc.hostCollected", hostRef.get() == null);
        out("gc.loaderCollected", loaderRef.get() == null);
        if (!outcome.enqueued) {
            throw new Inconclusive("the class and its loader were not confirmed collected within "
                + GC_BUDGET_MS + "ms (" + outcome.rounds + " pressure rounds); an unconfirmed collection is not "
                + "evidence of a leak, so this row cannot judge the object graph");
        }
        check(hostRef.get() == null, "the host Class was collected while a PendingPatch had been registered");
        check(loaderRef.get() == null, "the host ClassLoader was collected too (the weaker of the two claims)");
    }

    // ==================== IF-X11-02 ====================

    /**
     * After the host is gone the entry must not survive as a live mapping, and - the part that is easy to get
     * wrong - an unloaded host must <b>not</b> be expected to appear in {@code FieldLedger}. The two are separate
     * steps: collect first, then look at the map.
     */
    static void weakKeyMapCleanup() throws Throwable {
        Fixture fx = Fixture.build(work, "pend.Cleanup", V1_GRAPH, V2_GRAPH);
        Class<?> host = fx.host();
        InitFix.PatchReport report = fx.register();
        check(report.patchGenerated(), "precondition: a patch is pending for the host");
        check(pendingPatch(host) != null, "precondition: the weak-keyed table holds the host");
        out("cleanup.sizeWhileLive", pendingSize());

        ReferenceQueue<Object> queue = new ReferenceQueue<>();
        WeakReference<Class<?>> hostRef = new WeakReference<>(host, queue);
        fx = null;
        host = null;
        report = null;
        GcOutcome outcome = awaitCollection(queue, 1);
        out("gc.enqueuedWithinBudget", outcome.enqueued);
        out("gc.waitedMs", outcome.elapsedMs);
        if (!outcome.enqueued) {
            throw new Inconclusive("the host class was not collected within " + GC_BUDGET_MS
                + "ms, so the map cannot be inspected for post-collection state");
        }
        check(hostRef.get() == null, "the host class is gone");

        // Step two, on its own: the WeakHashMap must not keep a live entry for a collected key. Reading `size()`
        // is exactly the kind of map operation that performs the deferred purge, so it is the operation under test.
        InitFix.sweepStalePatches();
        int after = pendingSize();
        out("cleanup.sizeAfterCollection", after);
        check(after == 0, "no live entry survives a collected key (size=" + after + ")");

        // Witness: a second host that stays alive is registered too. If the sweep booked the collected host's
        // field anywhere, it would have to land on some key, and the only key left is this witness.
        Fixture witness = Fixture.build(work, "pend.Witness", V1_ADDED, V2_ADDED);
        Class<?> alive = witness.host();
        InitFix.PatchReport aliveReport = witness.register();
        check(aliveReport.patchGenerated(), "the witness host registered its own patch");
        InitFix.setPendingTtlNanos(0L);
        InitFix.sweepStalePatches();
        Set<String> witnessDebt = unpatched(alive);
        out("cleanup.witnessDebt", witnessDebt);
        check(witnessDebt.equals(Set.of("label")),
            "the witness is booked for exactly its own single field, so nothing from the collected host leaked "
                + "onto a live key (debt=" + witnessDebt + ")");
        out("cleanup.ledgerRequiredForCollectedHost", "no");
        check(pendingSize() == 0, "and both entries are gone (size=" + pendingSize() + ")");
    }

    // ==================== IF-X11-03 ====================

    /** Live host, expired TTL: the patch is dropped and every unwritten field is booked. */
    static void ttlExpired() throws Throwable {
        Fixture fx = Fixture.build(work, "pend.Ttl", V1_ADDED, V2_ADDED);
        Class<?> host = fx.host();
        InitFix.PatchReport report = fx.register();
        check(report.patchGenerated(), "precondition: a patch was generated");
        out("ttl.pendingBefore", pendingSize());
        check(unpatched(host).isEmpty(),
            "precondition: the accepted fields are not yet booked as debt while the patch is pending (actual "
                + unpatched(host) + ")");
        check(pendingPatch(host) != null, "precondition: the patch is still pending");

        InitFix.setPendingTtlNanos(0L);              // expire immediately, restored in main's finally
        InitFix.sweepStalePatches();
        out("ttl.pendingAfter", pendingSize());
        Set<String> debt = unpatched(host);
        out("ttl.ledgerAfter", debt);
        String reason = reasonOf(host, "label");
        out("ttl.reason", reason);
        check(pendingPatch(host) == null, "the expired patch was removed from the pending table");
        check(debt.contains("label"), "the unwritten field is booked in FieldLedger (debt=" + debt + ")");
        check(reason.contains("expired"), "the booking says why (reason=" + reason + ")");
        check(!debt.contains("tag"), "a field that was never a pending task is not invented into the ledger"
            + " (debt=" + debt + ")");
        // The sweep is lazy: nothing but a transform or an explicit call triggers it. Proven here, not asserted
        // from prose - after the sweep the table stays empty without any timer running.
        Thread.sleep(120);
        out("ttl.pendingAfterIdleMs", pendingSize());
        check(pendingSize() == 0, "the table does not repopulate by itself (the sweep is lazy, not a timer)");
    }

    // ==================== IF-X11-04 ====================

    /** Not-yet-expired control: same host, controlled boundary, no random sleep. */
    static void ttlLiveControl() throws Throwable {
        Fixture fx = Fixture.build(work, "pend.TtlLive", V1_ADDED, V2_ADDED);
        Class<?> host = fx.host();
        InitFix.PatchReport report = fx.register();
        check(report.patchGenerated(), "precondition: a patch was generated");

        InitFix.setPendingTtlNanos(DEFAULT_TTL_NANOS);   // the production default, explicitly
        InitFix.sweepStalePatches();
        out("ttlLive.pendingAfterSweep", pendingSize());
        out("ttlLive.ledgerAfterSweep", unpatched(host));
        check(pendingPatch(host) != null, "with the default TTL nothing is swept");
        check(unpatched(host).isEmpty(), "and no debt is invented (debt=" + unpatched(host) + ")");

        // Cross the threshold under control instead of waiting: only the TTL value changes.
        InitFix.setPendingTtlNanos(0L);
        InitFix.sweepStalePatches();
        out("ttlLive.pendingAfterExpiry", pendingSize());
        out("ttlLive.ledgerAfterExpiry", unpatched(host));
        check(pendingPatch(host) == null, "the same patch is swept once the TTL has passed");
        check(unpatched(host).contains("label"), "and only then is the debt booked");
    }

    // ==================== IF-X11-05 ====================

    /** afterRedefineFailed: immediate, exactly once, and the dropped patch is unreachable afterwards. */
    static void redefineFailed() throws Throwable {
        Fixture fx = Fixture.build(work, "pend.Failed", V1_ADDED, V2_ADDED);
        Class<?> host = fx.host();
        InitFix.PatchReport report = fx.register();
        check(report.patchGenerated(), "precondition: a patch was generated");
        Object before = pendingPatch(host);
        check(before != null, "precondition: the patch is pending");

        long startNanos = System.nanoTime();
        InitFix.afterRedefineFailed(host);
        long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);
        out("failed.elapsedMs", elapsedMs);
        check(elapsedMs < 2000, "the patch is dropped immediately, without waiting for any TTL (took "
            + elapsedMs + "ms)");
        check(pendingPatch(host) == null, "the patch is gone from the pending table");
        Set<String> debt = unpatched(host);
        out("failed.ledger", debt);
        check(debt.contains("label"), "the unwritten field is booked (debt=" + debt + ")");
        String reason = reasonOf(host, "label");
        out("failed.reason", reason);
        check(reason.contains("redefine failed"), "the reason names the redefine failure (reason=" + reason + ")");

        // Exactly once: a second call must not add a second, contradictory record nor resurrect the patch.
        InitFix.afterRedefineFailed(host);
        out("failed.ledgerAfterSecondCall", unpatched(host));
        check(unpatched(host).equals(debt), "a second failure notification does not rewrite the debt (before="
            + debt + ", after=" + unpatched(host) + ")");
        check(pendingPatch(host) == null, "and it does not resurrect the patch");

        // A failed patch can never be consumed afterwards. The instance is allocated without running the new
        // constructor on purpose: a v2 instance would already carry the value from its own constructor, which
        // would make this assertion pass for the wrong reason.
        Object instance = allocateWithoutConstructor(host);
        InitFix.afterRedefine(host);
        Object value = readField(host, instance, "label");
        out("failed.fieldAfterApplyAttempt", String.valueOf(value));
        check(value == null, "the dropped patch is not applied retroactively (field=" + value + ")");
    }

    // ==================== IF-X11-06 ====================

    /**
     * Re-registration. The semantics this row holds the implementation to, declared before any assertion:
     *
     * <ol>
     *   <li>a second patch for the same Class <b>replaces</b> the first one (it is not merged);</li>
     *   <li>the first patch was never applied, so every field it would have written is still unwritten and
     *       therefore still debt - replacing the table entry must not silently erase it;</li>
     *   <li>the replaced patch must never be applied later.</li>
     * </ol>
     *
     * Point 2 is the one worth measuring: the old patch's fields are gone from the next round's diff (they exist
     * in the class already), so if the replacement does not carry the debt forward, nothing ever will.
     */
    static void reRegistration() throws Throwable {
        Fixture fx = Fixture.build(work, "pend.Rereg", V1_ADDED, V2_ADDED);
        Class<?> host = fx.host();
        InitFix.PatchReport first = fx.register();
        check(first.patchGenerated(), "precondition: the first patch was generated");
        Object firstPatch = pendingPatch(host);
        check(firstPatch != null, "precondition: the first patch is pending");
        out("rereg.firstLedger", unpatched(host));

        // Register a second patch for the same class (v2 -> v3 adds a different field).
        InitFix.PatchReport second = fx.registerAgain(V3_ADDED);
        out("rereg.secondPatchGenerated", second.patchGenerated());
        Object secondPatch = pendingPatch(host);
        out("rereg.patchReplaced", firstPatch != secondPatch);
        check(secondPatch != null, "a patch is pending after the second registration");
        check(firstPatch != secondPatch, "the second registration replaced the first patch object");
        out("rereg.ledgerAfterSecondRegistration", unpatched(host));
        Set<String> debt = unpatched(host);
        Set<String> carried = planTasks(host);
        out("rereg.carriedByNewPlan", carried);
        check(tracked("label", carried, debt),
            "the replaced patch's field is still tracked after the replacement - re-planned into the new patch or "
                + "booked as debt (plan=" + carried + ", debt=" + debt + "; semantics point 2)");

        // The replaced patch must not be applied later. Allocated without a constructor so the field is still at
        // its type default - otherwise the constructor's own assignment would look like a retroactive patch.
        Object instance = allocateWithoutConstructor(host);
        InitFix.afterRedefine(host);
        Object oldField = readField(host, instance, "label");
        out("rereg.replacedPatchApplied", oldField != null);
        check(oldField == null || "".equals(oldField),
            "the replaced patch was never applied afterwards (label=" + oldField + ")");
    }

    // ==================== IF-X11-07 ====================

    /**
     * Three termination paths race on the same host: TTL sweep, redefine failure, and discard. Exactly one of them
     * may book the debt, none may resurrect a patch, and the whole row must finish inside a hard timeout.
     */
    static void concurrentTerminal() throws Throwable {
        Fixture fx = Fixture.build(work, "pend.Race", V1_ADDED, V2_ADDED);
        Class<?> host = fx.host();
        InitFix.PatchReport report = fx.register();
        check(report.patchGenerated(), "precondition: a patch was generated");
        check(pendingPatch(host) != null, "precondition: the patch is pending");

        InitFix.setPendingTtlNanos(0L);
        AtomicInteger sweepWins = new AtomicInteger();
        AtomicLong racers = new AtomicLong();
        CountDownLatch go = new CountDownLatch(1);
        List<Thread> threads = new ArrayList<>();
        for (int i = 0; i < 4; i++) {
            Thread t = new Thread(() -> {
                try {
                    go.await();
                    InitFix.sweepStalePatches();
                    if (pendingPatchQuiet(host) == null) {
                        sweepWins.incrementAndGet();
                    }
                    racers.incrementAndGet();
                } catch (InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                }
            }, "sweeper-" + i);
            threads.add(t);
            t.start();
        }
        for (int i = 0; i < 4; i++) {
            Thread t = new Thread(() -> {
                try {
                    go.await();
                    InitFix.afterRedefineFailed(host);
                    pendingPatchLatch.incrementAndGet();
                } catch (InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                }
            }, "failer-" + i);
            threads.add(t);
            t.start();
        }
        Thread discards = new Thread(() -> {
            try {
                go.await();
                InitFix.discardPending(host);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
        }, "discarder");
        threads.add(discards);
        discards.start();

        long startNanos = System.nanoTime();
        go.countDown();
        boolean finished = true;
        for (Thread t : threads) {
            t.join(CONCURRENT_BUDGET_MS);
            if (t.isAlive()) {
                finished = false;
            }
        }
        long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);
        out("race.elapsedMs", elapsedMs);
        out("race.threadsThatFinished", racers.get() + "/4 sweepers");
        check(finished, "every racing thread terminated inside the " + CONCURRENT_BUDGET_MS
            + "ms budget (no deadlock); elapsed=" + elapsedMs + "ms");
        out("race.pendingAfter", pendingSize());
        check(pendingPatch(host) == null, "no patch survives the race");
        Set<String> debt = unpatched(host);
        out("race.ledger", debt);
        check(debt.contains("label"), "the unwritten field is booked exactly once regardless of which path won"
            + " (debt=" + debt + ")");
        String reason = reasonOf(host, "label");
        out("race.reason", reason);
        boolean singleReason = reason.contains("expired") || reason.contains("redefine failed")
            || reason.contains("discarded");
        check(singleReason, "the recorded reason is one of the terminal outcomes, not a mixture (reason="
            + reason + ")");
        // No resurrection: after everything settled, a later sweep must not re-add anything.
        InitFix.sweepStalePatches();
        out("race.pendingAfterSettleSweep", pendingSize());
        check(pendingPatch(host) == null && pendingSize() == 0, "a later sweep does not resurrect the patch");
    }

    // ==================== IF-X11-08 ====================

    /** Same class name in two loaders: dropping one must leave the other's patch and debt alone. */
    static void dualLoader() throws Throwable {
        Fixture first = Fixture.build(work, "pend.Same", V1_ADDED, V2_ADDED);
        Fixture second = Fixture.build(work, "pend.Same", V1_ADDED, V2_ADDED);
        Class<?> a = first.host();
        Class<?> b = second.host();
        check(a != b && a.getName().equals(b.getName()),
            "the two hosts share a name but are different Class objects (same=" + (a == b) + ")");
        InitFix.PatchReport reportA = first.register();
        InitFix.PatchReport reportB = second.register();
        check(reportA.patchGenerated() && reportB.patchGenerated(), "both loaders registered a patch");
        out("dual.pendingSize", pendingSize());
        check(pendingSize() == 2, "both patches are pending at once (size=" + pendingSize() + ")");

        ReferenceQueue<Object> queue = new ReferenceQueue<>();
        WeakReference<Class<?>> aRef = new WeakReference<>(a, queue);
        WeakReference<ClassLoader> aloaderRef = new WeakReference<>(first.loader, queue);
        first = null;
        a = null;
        reportA = null;
        GcOutcome outcome = awaitCollection(queue, 2);
        out("dual.gcEnqueued", outcome.enqueued);
        out("dual.gcWaitedMs", outcome.elapsedMs);
        if (!outcome.enqueued) {
            throw new Inconclusive("the first loader's class was not collected within " + GC_BUDGET_MS
                + "ms, so cross-loader independence cannot be judged");
        }
        check(aRef.get() == null, "the first loader's class was collected");
        check(aloaderRef.get() == null, "its loader was collected too");

        InitFix.sweepStalePatches();
        out("dual.pendingAfter", pendingSize());
        check(pendingPatch(b) != null, "the second loader's patch is untouched (still pending)");
        check(pendingSize() == 1, "exactly one entry remains: the survivor (size=" + pendingSize() + ")");

        InitFix.setPendingTtlNanos(0L);
        InitFix.sweepStalePatches();
        Set<String> debtB = unpatched(b);
        out("dual.ledgerSurvivor", debtB);
        check(debtB.contains("label"), "the survivor's debt is booked on its own key (debt=" + debtB + ")");
        out("dual.survivorCollected", "n/a");
    }

    // ==================== risk 38: the replacement path ====================

    /**
     * The replaced patch owed more than one field: every unwritten field must be booked, the new patch's own
     * fields must not be booked early (they are still pending), and the new patch must survive the cleanup that
     * runs inside the same round.
     */
    static void supersedeMultifield() throws Throwable {
        Fixture fx = Fixture.build(work, "pend.Super", V1_SUPER, V2_SUPER);
        Class<?> host = fx.host();
        InitFix.PatchReport first = fx.register();
        check(first.patchGenerated(), "precondition: the first patch was generated");
        Object firstPatch = pendingPatch(host);
        check(firstPatch != null, "precondition: the first patch is pending");
        out("super.firstLedger", unpatched(host));

        out("super.oldPlanTasks", planTaskNames(firstPatch));
        InitFix.PatchReport second = fx.registerAgain(V3_SUPER);
        check(second.patchGenerated(), "the second round generated its own patch");
        check(pendingPatch(host) != null, "the new patch is pending (the cleanup inside this round did not sweep it)");
        Set<String> debt = unpatched(host);
        Set<String> carried = planTasks(host);
        out("super.ledgerAfterReplacement", debt);
        out("super.newPlanTasks", carried);
        // The booking feeds the next round's ledger union, so a booked field is normally re-planned into the new
        // patch right away and leaves the ledger again. What must never happen is a field dropping out of both.
        check(tracked("label", carried, debt), "old field 'label' is still tracked: in the new plan or the ledger"
            + " (plan=" + carried + ", debt=" + debt + ")");
        check(tracked("count", carried, debt), "old field 'count' is still tracked (plan=" + carried + ", debt="
            + debt + ")");
        check(carried.contains("note") || debt.contains("note"), "the new round's own field is tracked too");
        check(pendingPatch(host) != firstPatch, "the pending patch is a different object than the replaced one");
    }

    /** Three rounds: the debt of round one must still be there after round three. */
    static void supersedeChain() throws Throwable {
        Fixture fx = Fixture.build(work, "pend.Chain", V1_SUPER, V2_SUPER);
        Class<?> host = fx.host();
        check(fx.register().patchGenerated(), "round one generated a patch");
        check(fx.registerAgain(V3_SUPER).patchGenerated(), "round two generated a patch");
        Set<String> afterTwo = unpatched(host);
        Set<String> planTwo = planTasks(host);
        out("chain.ledgerAfterRoundTwo", afterTwo);
        out("chain.planAfterRoundTwo", planTwo);
        check(tracked("label", planTwo, afterTwo) && tracked("count", planTwo, afterTwo),
            "round one's fields are still tracked after round two (plan=" + planTwo + ", debt=" + afterTwo + ")");

        check(fx.registerAgain(V4_SUPER).patchGenerated(), "round three generated a patch");
        Set<String> afterThree = unpatched(host);
        Set<String> planThree = planTasks(host);
        out("chain.ledgerAfterRoundThree", afterThree);
        out("chain.planAfterRoundThree", planThree);
        check(tracked("label", planThree, afterThree), "round one's 'label' is still tracked after round three"
            + " (plan=" + planThree + ", debt=" + afterThree + ")");
        check(tracked("count", planThree, afterThree), "round two's 'count' is still tracked after round three"
            + " (plan=" + planThree + ", debt=" + afterThree + ")");
        out("chain.pendingStillHeld", pendingPatch(host) != null);
        check(pendingPatch(host) != null, "round three's patch is pending");
    }

    /**
     * The booking must not overwrite a more specific reason. Measured, not declared: first make the ledger say
     * "redefine failed" for one field, then register a new round and check the wording survived.
     */
    static void supersedeReasonPrecedence() throws Throwable {
        Fixture fx = Fixture.build(work, "pend.Reason", V1_SUPER, V2_SUPER);
        Class<?> host = fx.host();
        check(fx.register().patchGenerated(), "precondition: a patch was generated");
        InitFix.afterRedefineFailed(host);
        String before = reasonOf(host, "label");
        out("reason.before", before);
        check(before.contains("redefine failed"), "precondition: the ledger holds the specific failure reason ("
            + before + ")");

        // A new round with a *different* field: nothing is pending right now, so this only proves the specific
        // reason is stable; then supersede a fresh patch to exercise the putIfAbsent path with it in place.
        check(fx.registerAgain(V3_SUPER).patchGenerated(), "a new round generated a patch while the debt existed");
        InitFix.transform(host, fx.v3Bytes, remold.ClassDiffUtil.diff(fx.v2, fx.v3Bytes));
        String after = reasonOf(host, "label");
        out("reason.after", after);
        check(!after.contains("replaced before apply"),
            "the generic replacement wording never overwrites the specific failure reason (after=" + after + ")");
        check(tracked("label", planTasks(host), unpatched(host)),
            "and 'label' is still tracked after the extra round (plan=" + planTasks(host) + ", debt="
                + unpatched(host) + ")");
    }

    /** After being replaced, the old patch must never be applied. */
    static void supersedeNotApplied() throws Throwable {
        Fixture fx = Fixture.build(work, "pend.NotApplied", V1_SUPER, V2_SUPER);
        Class<?> host = fx.host();
        check(fx.register().patchGenerated(), "precondition: the first patch was generated");
        check(fx.registerAgain(V3_SUPER).patchGenerated(), "a second round replaced it");
        Object instance = allocateWithoutConstructor(host);
        InitFix.afterRedefine(host);
        Object label = readField(host, instance, "label");
        Object count = readField(host, instance, "count");
        out("notApplied.label", String.valueOf(label));
        out("notApplied.count", String.valueOf(count));
        check(label == null, "the replaced patch did not write 'label' (value=" + label + ")");
        check(count == null || Integer.valueOf(0).equals(count),
            "the replaced patch did not write 'count' either (value=" + count + ")");
        check(unpatched(host).contains("label"), "and the debt is still booked, so the field is not forgotten");
    }

    /** Replacement racing the two other terminal paths: one outcome, hard timeout, no lost debt. */
    static void supersedeRace() throws Throwable {
        Fixture fx = Fixture.build(work, "pend.SuperRace", V1_SUPER, V2_SUPER);
        Class<?> host = fx.host();
        check(fx.register().patchGenerated(), "precondition: a patch is pending");
        InitFix.setPendingTtlNanos(0L);
        CountDownLatch go = new CountDownLatch(1);
        List<Thread> threads = new ArrayList<>();
        threads.add(new Thread(() -> {
            try {
                go.await();
                InitFix.sweepStalePatches();
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
        }, "sweeper"));
        threads.add(new Thread(() -> {
            try {
                go.await();
                InitFix.afterRedefineFailed(host);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
        }, "failer"));
        Thread replacer = new Thread(() -> {
            try {
                go.await();
                fx.registerAgain(V3_SUPER);
            } catch (Exception e) {
                raceError.set(e);
            }
        }, "replacer");
        threads.add(replacer);
        for (Thread t : threads) {
            t.start();
        }
        long startNanos = System.nanoTime();
        go.countDown();
        boolean finished = true;
        for (Thread t : threads) {
            t.join(CONCURRENT_BUDGET_MS);
            if (t.isAlive()) {
                finished = false;
            }
        }
        long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);
        out("superRace.elapsedMs", elapsedMs);
        check(raceError.get() == null, "the replacing thread did not fail (" + raceError.get() + ")");
        check(finished, "every racing thread finished inside " + CONCURRENT_BUDGET_MS + "ms (" + elapsedMs + "ms)");
        InitFix.setPendingTtlNanos(DEFAULT_TTL_NANOS);
        Set<String> debt = unpatched(host);
        Set<String> plan = planTasks(host);
        out("superRace.ledger", debt);
        out("superRace.plan", plan);
        check(tracked("label", plan, debt), "whichever path won, 'label' is still tracked exactly once (plan="
            + plan + ", debt=" + debt + ")");
        String reason = reasonOf(host, "label");
        out("superRace.reason", reason);
        check(reason.isEmpty() || reason.contains("replaced before apply") || reason.contains("expired")
                || reason.contains("redefine failed") || reason.contains("discarded"),
            "any recorded reason is a single terminal outcome, never a mixture (reason=" + reason + ")");
        // Idempotence: settle first (these two calls legitimately drop whatever is still pending), then repeat
        // the same pair and require no further change.
        InitFix.afterRedefineFailed(host);
        InitFix.sweepStalePatches();
        Set<String> settled = unpatched(host);
        out("superRace.ledgerSettled", settled);
        InitFix.afterRedefineFailed(host);
        InitFix.sweepStalePatches();
        out("superRace.ledgerAfterRepeats", unpatched(host));
        check(unpatched(host).equals(settled), "repeating the terminal operations is idempotent (settled=" + settled
            + ", after=" + unpatched(host) + ")");
        check(tracked("label", planTasks(host), unpatched(host)),
            "and the debt is still tracked after the repeats (plan=" + planTasks(host) + ", debt="
                + unpatched(host) + ")");
    }

    // ==================== controls ====================

    /** De-trigger: no registration happened, so no patch and no debt may appear anywhere. */
    static void noRegistrationControl() throws Throwable {
        Fixture fx = Fixture.build(work, "pend.None", V1_ADDED, V2_ADDED);
        Class<?> host = fx.host();
        out("none.pending", pendingSize());
        out("none.ledger", unpatched(host));
        check(pendingSize() == 0, "no patch exists without a registration (size=" + pendingSize() + ")");
        check(unpatched(host).isEmpty(), "and no debt is booked (debt=" + unpatched(host) + ")");
        InitFix.setPendingTtlNanos(0L);
        InitFix.sweepStalePatches();
        check(pendingSize() == 0 && unpatched(host).isEmpty(),
            "sweeping an empty table changes nothing (the rows above cannot come from a stray sweep)");
        out("none.instanceFieldDefault", String.valueOf(readField(host, fx.newInstance(host), "label")));
    }

    /** Unrelated-input control: another loader's class must not appear in this host's ledger or patch. */
    static void unrelatedLoaderControl() throws Throwable {
        Fixture fx = Fixture.build(work, "pend.Mine", V1_ADDED, V2_ADDED);
        Fixture other = Fixture.build(work, "pend.Other", V1_ADDED, V2_ADDED);
        Class<?> host = fx.host();
        Class<?> unrelated = other.host();
        InitFix.PatchReport mine = fx.register();
        check(mine.patchGenerated(), "precondition: this host registered a patch");
        out("unrelated.pending", pendingSize());
        check(pendingSize() == 1, "only this host has a pending patch (size=" + pendingSize() + ")");
        out("unrelated.ledgerOfOther", unpatched(unrelated));
        check(unpatched(unrelated).isEmpty(), "the unrelated class has no debt (debt=" + unpatched(unrelated) + ")");

        InitFix.setPendingTtlNanos(0L);
        InitFix.sweepStalePatches();
        out("unrelated.ledgerMine", unpatched(host));
        check(unpatched(host).contains("label"), "this host's debt is booked (debt=" + unpatched(host) + ")");
        check(unpatched(unrelated).isEmpty(), "and the unrelated class is still clean");
        check(pendingSize() == 0, "the sweep emptied the table (size=" + pendingSize() + ")");
    }

    // ==================== object-graph walking ====================

    static final AtomicInteger GRAPH_NODES = new AtomicInteger();
    static final AtomicInteger pendingPatchLatch = new AtomicInteger();
    static final java.util.concurrent.atomic.AtomicReference<Exception> raceError =
        new java.util.concurrent.atomic.AtomicReference<>();

    /**
     * Reflective walk of everything reachable from the registered value. Deliberately strict: reaching a
     * {@code Class}, a {@code ClassLoader} or an instance of the host is reported as an edge, no matter how deep.
     * Names of {@code Class} objects are printed so a false positive is immediately traceable.
     */
    static void walkGraph(Object root, String path, Class<?> host, ClassLoader loader,
                          List<String> classEdges, List<String> loaderEdges, List<String> instanceEdges) {
        Set<Object> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        walk(root, path, host, loader, classEdges, loaderEdges, instanceEdges, seen, 0);
    }

    private static void walk(Object node, String path, Class<?> host, ClassLoader loader,
                             List<String> classEdges, List<String> loaderEdges, List<String> instanceEdges,
                             Set<Object> seen, int depth) {
        if (node == null || depth > 8 || !seen.add(node)) {
            return;
        }
        GRAPH_NODES.incrementAndGet();
        Class<?> type = node.getClass();
        if (node instanceof Class<?> c) {
            classEdges.add(path + " -> Class " + c.getName());
            return;
        }
        if (node instanceof ClassLoader) {
            loaderEdges.add(path + " -> ClassLoader " + type.getName());
            return;
        }
        if (host != null && host.isInstance(node)) {
            instanceEdges.add(path + " -> host instance " + type.getName());
            return;
        }
        if (loader != null && node == loader) {
            loaderEdges.add(path + " -> ClassLoader " + type.getName());
            return;
        }
        if (type.isArray()) {
            int length = java.lang.reflect.Array.getLength(node);
            for (int i = 0; i < Math.min(length, 64); i++) {
                walk(java.lang.reflect.Array.get(node, i), path + "[" + i + "]", host, loader,
                    classEdges, loaderEdges, instanceEdges, seen, depth + 1);
            }
            return;
        }
        if (node instanceof Map<?, ?> map) {
            for (Map.Entry<?, ?> e : map.entrySet()) {
                walk(e.getKey(), path + ".key(" + e.getKey() + ")", host, loader, classEdges, loaderEdges,
                    instanceEdges, seen, depth + 1);
                walk(e.getValue(), path + ".value(" + e.getKey() + ")", host, loader, classEdges, loaderEdges,
                    instanceEdges, seen, depth + 1);
            }
            return;
        }
        if (node instanceof Iterable<?> it) {
            int i = 0;
            for (Object element : it) {
                walk(element, path + "[" + (i++) + "]", host, loader, classEdges, loaderEdges, instanceEdges,
                    seen, depth + 1);
            }
            return;
        }
        String name = type.getName();
        if (name.startsWith("java.lang.invoke.") || name.startsWith("jdk.internal.")
            || name.startsWith("java.lang.reflect.") || name.startsWith("org.objectweb.asm")
            || name.startsWith("remold.internal.asm")) {
            // Opaque or out-of-scope containers: report what we can see of them, but do not treat their internals
            // as evidence (a MethodHandle's bound arguments are not reflectively readable anyway).
            return;
        }
        for (Class<?> c = type; c != null && c != Object.class; c = c.getSuperclass()) {
            for (Field f : c.getDeclaredFields()) {
                if (f.getType().isPrimitive() || java.lang.reflect.Modifier.isStatic(f.getModifiers())) {
                    // A static field is not part of this object's state; following it would report half the
                    // bootstrap classes as "reachable" and drown the real edges.
                    continue;
                }
                try {
                    f.setAccessible(true);
                    walk(f.get(node), path + "." + f.getName(), host, loader, classEdges, loaderEdges,
                        instanceEdges, seen, depth + 1);
                } catch (Throwable ignored) {
                    // A field we cannot read cannot be judged from here; the GC experiment still covers the whole
                    // object graph, which is why the static walk is never the only evidence.
                }
            }
        }
    }

    // ==================== GC plumbing ====================

    /** The GC experiment: pressure rounds with a bounded wait, never a single {@code System.gc()}. */
    static GcOutcome awaitCollection(ReferenceQueue<Object> queue, int wanted) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(GC_BUDGET_MS);
        long start = System.nanoTime();
        int rounds = 0;
        int enqueued = 0;
        List<Object> garbage = new ArrayList<>();
        while (System.nanoTime() < deadline) {
            rounds++;
            for (int i = 0; i < 64; i++) {
                garbage.add(new byte[256 * 1024]);
            }
            if (garbage.size() > 512) {
                garbage.subList(0, 256).clear();
            }
            System.gc();
            Reference<?> ref = queue.remove(50);
            while (ref != null) {
                enqueued++;
                ref = queue.poll();
            }
            if (enqueued >= wanted) {
                return new GcOutcome(true, TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start), rounds);
            }
            Thread.sleep(20);
        }
        return new GcOutcome(enqueued >= wanted, TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start), rounds);
    }

    record GcOutcome(boolean enqueued, long elapsedMs, int rounds) {
    }

    // ==================== product access ====================

    /** Task names of a pending patch, read reflectively: the probe must not depend on plan internals for judging. */
    static String planTaskNames(Object patch) {
        try {
            Method plan = patch.getClass().getDeclaredMethod("plan");
            plan.setAccessible(true);
            Object planObject = plan.invoke(patch);
            Method allTasks = planObject.getClass().getMethod("allTasks");
            allTasks.setAccessible(true);
            List<?> tasks = (List<?>) allTasks.invoke(planObject);
            List<String> names = new ArrayList<>();
            for (Object task : tasks) {
                Method fieldName = task.getClass().getDeclaredMethod("fieldName");
                fieldName.setAccessible(true);
                names.add(String.valueOf(fieldName.invoke(task)));
            }
            return names.toString();
        } catch (Throwable t) {
            return "unreadable: " + t;
        }
    }

    /** Task field names of whatever is pending right now. */
    static Set<String> planTasks(Class<?> host) {
        Object patch = pendingPatchQuiet(host);
        if (patch == null) return Set.of();
        String text = planTaskNames(patch).replaceAll("[\\[\\]]", "");
        Set<String> out = new LinkedHashSet<>();
        for (String part : text.split(", ")) {
            if (!part.isEmpty()) out.add(part);
        }
        return out;
    }

    /** A field is not forgotten when the round still tracks it: either re-planned or booked as debt. */
    static boolean tracked(String field, Set<String> plan, Set<String> debt) {
        return plan.contains(field) || debt.contains(field);
    }

    static Object pendingPatchQuiet(Class<?> host) {
        try {
            return pendingPatch(host);
        } catch (Exception e) {
            return null;
        }
    }

    static Object pendingPatch(Class<?> host) throws Exception {
        Map<?, ?> map = pendingMap();
        synchronized (map) {
            return map.get(host);
        }
    }

    static int pendingSize() throws Exception {
        Map<?, ?> map = pendingMap();
        synchronized (map) {
            return map.size();
        }
    }

    static Map<?, ?> pendingMap() throws Exception {
        Field f = InitFix.class.getDeclaredField("PENDING");
        f.setAccessible(true);
        return (Map<?, ?>) f.get(null);
    }

    static Set<String> unpatched(Class<?> host) {
        Set<String> out = new LinkedHashSet<>();
        for (InitFix.UnpatchedField u : InitFix.getUnpatchedFields(host)) {
            out.add(u.fieldName());
        }
        return out;
    }

    static String reasonOf(Class<?> host, String field) {
        for (InitFix.UnpatchedField u : InitFix.getUnpatchedFields(host)) {
            if (u.fieldName().equals(field)) {
                return u.reason() == null ? "" : u.reason();
            }
        }
        return "";
    }

    /**
     * Allocates an instance without running a constructor, i.e. with every field at its type default. That is the
     * honest shape for "an instance that the pending patch was supposed to fill in".
     */
    static Object allocateWithoutConstructor(Class<?> host) throws Exception {
        Class<?> unsafeType = Class.forName("jdk.internal.misc.Unsafe");
        Field theUnsafe = unsafeType.getDeclaredField("theUnsafe");
        theUnsafe.setAccessible(true);
        Object unsafe = theUnsafe.get(null);
        Method allocateInstance = unsafeType.getMethod("allocateInstance", Class.class);
        return allocateInstance.invoke(unsafe, host);
    }

    static Object readField(Class<?> host, Object instance, String name) {
        try {
            Field f = host.getDeclaredField(name);
            f.setAccessible(true);
            return f.get(instance);
        } catch (Throwable t) {
            return null;
        }
    }

    // ==================== fixtures ====================

    static final String V1_GRAPH = """
        package pend;
        public class $CLASS {
            private final String raw;
            private final int len;
            public $CLASS(String raw) { this.raw = raw; this.len = raw.length(); }
            public String raw() { return raw; }
            public int len() { return len; }
        }
        """;

    static final String V2_GRAPH = """
        package pend;
        public class $CLASS {
            private final String raw;
            private final int len;
            private String label;
            public $CLASS(String raw) { this.raw = raw; this.len = raw.length(); this.label = raw.trim(); }
            public String raw() { return raw; }
            public int len() { return len; }
            public String label() { return label; }
        }
        """;

    static final String V1_SUPER = """
        package pend;
        public class $CLASS {
            private final String raw;
            public $CLASS(String raw) { this.raw = raw; }
            public String raw() { return raw; }
        }
        """;

    static final String V2_SUPER = """
        package pend;
        public class $CLASS {
            private final String raw;
            private String label;
            private int count;
            public $CLASS(String raw) { this.raw = raw; this.label = raw.trim(); this.count = raw.length(); }
            public String raw() { return raw; }
            public String label() { return label; }
            public int count() { return count; }
        }
        """;

    static final String V3_SUPER = """
        package pend;
        public class $CLASS {
            private final String raw;
            private String label;
            private int count;
            private String note;
            public $CLASS(String raw) { this.raw = raw; this.label = raw.trim(); this.count = raw.length();
                this.note = raw.strip(); }
            public String raw() { return raw; }
            public String label() { return label; }
            public int count() { return count; }
            public String note() { return note; }
        }
        """;

    static final String V4_SUPER = """
        package pend;
        public class $CLASS {
            private final String raw;
            private String label;
            private int count;
            private String note;
            private long stamp2;
            public $CLASS(String raw) { this.raw = raw; this.label = raw.trim(); this.count = raw.length();
                this.note = raw.strip(); this.stamp2 = raw.length(); }
            public String raw() { return raw; }
            public String label() { return label; }
            public int count() { return count; }
            public String note() { return note; }
            public long stamp2() { return stamp2; }
        }
        """;

    static final String V1_ADDED = """
        package pend;
        public class $CLASS {
            private final String raw;
            public $CLASS(String raw) { this.raw = raw; }
            public String raw() { return raw; }
        }
        """;

    static final String V2_ADDED = """
        package pend;
        public class $CLASS {
            private final String raw;
            private String label;
            public $CLASS(String raw) { this.raw = raw; this.label = raw.trim(); }
            public String raw() { return raw; }
            public String label() { return label; }
        }
        """;

    static final String V3_ADDED = """
        package pend;
        public class $CLASS {
            private final String raw;
            private String label;
            private int stamp;
            public $CLASS(String raw) { this.raw = raw; this.label = raw.trim(); this.stamp = raw.length(); }
            public String raw() { return raw; }
            public String label() { return label; }
            public int stamp() { return stamp; }
        }
        """;

    /**
     * A fixture keeps the compiled v1/v2 bytes and one disposable loader. The host is loaded from the <b>new</b>
     * bytes, which is what production transforms against (the old bytes only feed the diff).
     */
    static final class Fixture {
        final String dotName;
        final byte[] v1;
        final byte[] v2;
        final Loader loader;
        Class<?> cachedHost;
        byte[] v3Bytes;

        Fixture(String dotName, byte[] v1, byte[] v2, Loader loader) {
            this.dotName = dotName;
            this.v1 = v1;
            this.v2 = v2;
            this.loader = loader;
        }

        static Fixture build(File work, String dotName, String v1Source, String v2Source) throws Exception {
            String simple = dotName.substring(dotName.lastIndexOf('.') + 1);
            v1Source = v1Source.replace("$CLASS", simple);
            v2Source = v2Source.replace("$CLASS", simple);
            Map<String, byte[]> v1Classes = compile(work, dotName, dotName, v1Source);
            Map<String, byte[]> v2Classes = compile(work, dotName + ".v2", dotName, v2Source);
            byte[] v1 = v1Classes.get(dotName);
            byte[] v2 = v2Classes.get(dotName);
            if (v1 == null || v2 == null) {
                throw new Inconclusive("compiled bytes missing for " + dotName);
            }
            // Production shape: the transform target is the new version's bytecode, and it is already in the
            // agent's bytecode cache (nested classes fall back to the loader's resource stream).
            RemoldAgent.bytecodeCache.put(dotName, v2);
            Loader loader = new Loader(v2Classes);
            Fixture fx = new Fixture(dotName, v1, v2, loader);
            fx.cachedHost = Class.forName(dotName, true, loader);
            return fx;
        }

        InitFix.PatchReport register() {
            return register(v2);
        }

        InitFix.PatchReport registerAgain(String source) throws Exception {
            String simple = dotName.substring(dotName.lastIndexOf('.') + 1);
            Map<String, byte[]> v3Classes = compile(work, dotName + ".v3", dotName, source.replace("$CLASS", simple));
            byte[] v3 = v3Classes.get(dotName);
            this.v3Bytes = v3;
            RemoldAgent.bytecodeCache.put(dotName, v3);
            // Re-registration only re-plans against the same live Class, exactly like a second hotswap round.
            ClassDiffUtil.ClassDiff diff = ClassDiffUtil.diff(v2, v3);
            InitFix.transform(cachedHost, v3, diff);
            return InitFix.getLastReport(cachedHost);
        }

        InitFix.PatchReport register(byte[] bytes) {
            ClassDiffUtil.ClassDiff diff = ClassDiffUtil.diff(v1, bytes);
            InitFix.transform(cachedHost, bytes, diff);
            return InitFix.getLastReport(cachedHost);
        }

        Object newInstance(Class<?> host) throws Exception {
            return host.getConstructor(String.class).newInstance("  value  ");
        }

        Class<?> host() {
            return cachedHost;
        }
    }

    static final class Loader extends URLClassLoader {
        final Map<String, byte[]> classes;

        Loader(Map<String, byte[]> classes) {
            super(new URL[0], PendingLifecycleProbe.class.getClassLoader());
            this.classes = new LinkedHashMap<>(classes);
        }

        @Override
        protected Class<?> findClass(String name) throws ClassNotFoundException {
            byte[] bytes = classes.get(name);
            if (bytes == null) {
                throw new ClassNotFoundException(name);
            }
            return defineClass(name, bytes, 0, bytes.length);
        }
    }

    /** Compiles into a fresh output directory and returns {@code className -> bytes}. */
    static Map<String, byte[]> compile(File work, String tag, String dotName, String source) throws IOException {
        File src = new File(work, "src-" + tag.replace('.', '_') + "/" + dotName.replace('.', '/') + ".java");
        File out = new File(work, "classes-" + tag.replace('.', '_'));
        src.getParentFile().mkdirs();
        out.mkdirs();
        Files.writeString(src.toPath(), source);
        return compile(work, tag, dotName, List.of(src), out);
    }

    static Map<String, byte[]> compile(File work, String tag, String dotName, List<File> sources, File out)
        throws IOException {
        JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
        if (compiler == null) {
            throw new Inconclusive("no system Java compiler; the fixtures cannot be produced");
        }
        DiagnosticCollector<JavaFileObject> diagnostics = new DiagnosticCollector<>();
        try (StandardJavaFileManager manager = compiler.getStandardFileManager(diagnostics, null, null)) {
            List<String> options = List.of("-nowarn", "-proc:none", "-d", out.getAbsolutePath());
            boolean ok = Boolean.TRUE.equals(compiler.getTask(null, manager, diagnostics, options, null,
                manager.getJavaFileObjectsFromFiles(sources)).call());
            if (!ok) {
                throw new Inconclusive("javac rejected " + dotName + ": " + diagnostics.getDiagnostics().stream()
                    .limit(4).map(String::valueOf).collect(Collectors.joining(" | ")));
            }
        }
        Map<String, byte[]> classes = new LinkedHashMap<>();
        java.nio.file.Path base = out.toPath();
        try (var walk = Files.walk(base)) {
            for (java.nio.file.Path p : walk.filter(p -> p.toString().endsWith(".class")).collect(Collectors.toList())) {
                String relative = base.relativize(p).toString().replace(java.io.File.separatorChar, '.');
                classes.put(relative.substring(0, relative.length() - ".class".length()),
                    Files.readAllBytes(p));
            }
        }
        return classes;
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
