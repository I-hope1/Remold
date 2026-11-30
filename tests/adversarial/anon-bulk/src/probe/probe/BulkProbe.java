package probe;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.URI;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.function.Predicate;
import java.util.stream.Collectors;

import javax.tools.DiagnosticCollector;
import javax.tools.FileObject;
import javax.tools.ForwardingJavaFileManager;
import javax.tools.JavaCompiler;
import javax.tools.JavaFileManager;
import javax.tools.JavaFileObject;
import javax.tools.SimpleJavaFileObject;
import javax.tools.StandardJavaFileManager;
import javax.tools.StandardLocation;
import javax.tools.ToolProvider;

import org.objectweb.asm.commons.ClassRemapper;
import org.objectweb.asm.commons.SimpleRemapper;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;

import java.lang.instrument.ClassDefinition;

import remold.AnonClassAligner;
import remold.RemoldAgent;

/**
 * LA-X02: 100 similar anonymous classes, massively reordered, real enhanced redefinition, and a business
 * oracle on every old live instance.
 *
 * <p>What is asserted, and what is not: the terminal oracle is {@code Probe.tag()} called on an instance that
 * was created before the round - a business method returning that instance's own identity. Physical class names
 * ({@code Host$17}), the aligner's counters and its log lines are recorded as diagnostics only; they never
 * decide PASS/FAIL.</p>
 *
 * <p>The sources are generated and compiled by the real javac in this JVM ({@code ToolProvider}), never by
 * hand-written class files, so the anonymous classes are numbered the way javac numbers them and a
 * declaration-order permutation really shifts {@code Host$N}.</p>
 *
 * <p>Invariant under test (one rule, no softer variant): an old instance of logical id {@code k} may come back
 * as its v2 body (if its class was redefined) or as its v1 body (if the aligner refused to pair it), but it must
 * never execute another id's body. A wrong pairing is exactly the silent mis-mapping this batch exists to rule
 * out, so any instance reporting a foreign id is a hard failure.</p>
 *
 * <p>Exit codes: 0 the scenario ran and the oracle held, 1 the oracle broke (a published finding), 3 a
 * precondition was not met (inconclusive), 2 usage error.</p>
 */
public final class BulkProbe {

    /** Single source of truth for the scenario list; {@code --list-modes} prints exactly this. */
    static final Map<String, String> MODES = new LinkedHashMap<>();

    static {
        MODES.put("bulk-reorder-t1", "100 anon classes, declaration order permuted, bodies untouched");
        MODES.put("bulk-reorder-modified", "100 anon classes, order permuted and ~30% of the bodies changed");
        MODES.put("bulk-delete", "extended: the round drops 15 anon classes that have live instances");
        MODES.put("bulk-prepend", "extended: the round inserts 10 new anon classes at the front");
        MODES.put("bulk-multi-round", "extended: three consecutive rounds, each permuted");
        MODES.put("bulk-edit-distinct", "100 anon classes with distinct topology, order permuted, ~30% bodies edited");
        MODES.put("bulk-no-redefine", "de-trigger control: align, but never call redefineClasses");
        MODES.put("bulk-irrelevant", "unrelated-input control: only an unrelated class is redefined");
    }

    static final String HOST = "bulk.Host";
    static final String HOST_SLASH = "bulk/Host";
    static final int ANONS = 100;

    static Path root;
    static String mode;
    static long seed;
    static int failures;
    static int checks;

    private BulkProbe() {
    }

    public static void main(String[] args) throws Throwable {
        if (args.length == 1 && "--list-modes".equals(args[0])) {
            for (String name : MODES.keySet()) {
                System.out.println("MODE " + name);
            }
            return;
        }
        if (args.length < 3) {
            System.out.println("usage: BulkProbe <mode> <seed> <fixture-root>");
            System.exit(2);
        }
        mode = args[0];
        seed = Long.parseLong(args[1]);
        root = Path.of(args[2]);
        if (!MODES.containsKey(mode)) {
            System.out.println("FAILURE unknown mode '" + mode + "' (known: " + String.join(", ", MODES.keySet()) + ")");
            System.exit(2);
        }
        out("scenario", mode);
        out("seed", seed);
        out("jvm", System.getProperty("java.vm.name") + " / " + System.getProperty("java.runtime.version"));
        try {
            switch (mode) {
                case "bulk-reorder-t1" -> singleRound(false, 0, 0);
                case "bulk-reorder-modified" -> singleRound(true, 0, 0);
                case "bulk-delete" -> singleRound(false, 15, 0);
                case "bulk-prepend" -> singleRound(false, 0, 10);
                case "bulk-multi-round" -> multiRound();
                case "bulk-edit-distinct" -> singleRound(true, 0, 0);
                case "bulk-no-redefine" -> singleRound(false, 0, 0);
                case "bulk-irrelevant" -> singleRound(false, 0, 0);
                default -> {
                    System.out.println("FAILURE unhandled mode " + mode);
                    System.exit(2);
                }
            }
        } catch (Inconclusive e) {
            out("failure", e.getMessage());
            out("verdict", "INCONCLUSIVE");
            System.exit(3);
        }
        out("checks", checks);
        out("failures", failures);
        out("verdict", failures == 0 ? "ORACLE-HELD" : "ORACLE-BROKEN");
        System.exit(failures == 0 ? 0 : 1);
    }

    // ==================== scenarios ====================

    /**
     * One round: v1 live, then v2 (permuted, optionally with changed bodies, dropped ids and inserted ids).
     * {@code modified} switches on the body edits, {@code drop} removes that many ids, {@code insert} adds that
     * many brand new ones at the front of the declaration order.
     */
    static void singleRound(boolean modified, int drop, int insert) throws Throwable {
        boolean distinct = "bulk-edit-distinct".equals(mode);
        Version v1 = Version.initial(ANONS, seed).withDistinctTopology(distinct);
        Version v2 = v1.next(seed + 1, modified, drop, insert);

        Loaded loaded = load(v1);
        List<Object> instances = instantiate(loaded, v1);
        out("v1.instances", instances.size());
        assertV1Baseline(instances, v1);
        out("v1.physicalNames", v1.physicalSlashes().size());

        Map<String, byte[]> oldAnon = anonBytes(loaded.bytes);
        Map<String, byte[]> newAnon = v2.anonBytes();
        out("v2.declarationOrder", v2.order.stream().map(String::valueOf).collect(Collectors.joining(",")));
        out("v2.editedIds", v2.modified.isEmpty() ? "-" : v2.modified.stream().sorted()
            .map(String::valueOf).collect(Collectors.joining(",")));

        AnonClassAligner.Result result = align(loaded, v2, oldAnon, newAnon);
        reportDiagnostics(result, v1, v2);

        if ("bulk-no-redefine".equals(mode)) {
            out("round", "skipped (de-trigger control)");
            assertOldOnly(instances);
            return;
        }
        if ("bulk-irrelevant".equals(mode)) {
            redefineUnrelated(loaded);
            assertOldOnly(instances);
            return;
        }

        for (int id : v1.ids()) {
            if (v2.contains(id)) {
                expectCounterpart(ownSlot(id), v2.tag(id));
            }
        }
        Set<String> redefined = applyRedefinition(loaded, result);
        out("redefinedClasses", redefined.size());
        assertGroupIntegrity(result, v1, v2, redefined);
        assertOracle(instances, "round1");
        if ("bulk-edit-distinct".equals(mode)) {
            // This is the only family where an edited body is still matchable, so "some object now runs text that
            // differs from the body it was born with" is what proves the round reached the live objects at all.
            // In the flat families an edited body is refused (orphaned) and the unedited ones keep identical
            // text, so the same counter would be 0 even when everything works - asserting it there would be a
            // false alarm, not a stronger test.
            int carrying = Integer.parseInt(readCounter("round1", "carryingNewBody"));
            check(carrying > 0, "round1: at least one live instance runs its counterpart's changed body"
                + " (carryingNewBody=" + carrying + ")");
        }
    }

    /** Three consecutive rounds; each one permutes again, and objects from every generation stay live. */
    static void multiRound() throws Throwable {
        Version v1 = Version.initial(ANONS, seed);
        Loaded loaded = load(v1);
        List<Object> instances = instantiate(loaded, v1);
        out("v1.instances", instances.size());
        assertV1Baseline(instances, v1);

        List<Object> live = new ArrayList<>(instances);
        Version previous = v1;
        for (int round = 2; round <= 4; round++) {
            Version next = previous.next(seed + round, round % 2 == 0, 0, 0);
            Map<String, byte[]> oldAnon = anonBytes(loaded.bytes);
            AnonClassAligner.Result result = align(loaded, next, oldAnon, next.anonBytes());
            for (int id : previous.ids()) {
                if (next.contains(id) && ownSlot(id) != null) {
                    expectCounterpart(ownSlot(id), next.tag(id));
                }
            }
            Set<String> redefined = applyRedefinition(loaded, result);
            // Objects created now run the bodies that are live now; they age through the later rounds too.
            List<Object> fresh = instantiate(loaded, next);
            live.addAll(fresh);
            out("round" + round + ".redefinedClasses", redefined.size());
            out("round" + round + ".freshInstances", fresh.size());
            out("round" + round + ".liveInstances", live.size());
            assertOracle(live, "round" + round);
            promoteBaselines(redefined);
            assertGroupIntegrity(result, previous, next, redefined);
            previous = next;
        }
    }

    // ==================== the oracle ====================

    /**
     * The oracle's expectation table, derived from the generated source only - never from the aligner's result.
     *
     * <p>{@code SLOT_IDENTITY} is the logical id a physical slot was born with and it never changes. For that slot
     * the only two acceptable readings are the body it already had (the aligner left it alone, which is the
     * fail-closed outcome) or the body of that same logical id in the new version (the aligner paired it with its
     * own counterpart). Anything else - including the body of a different logical id that happens to look the
     * same - is a silent mis-mapping.</p>
     */
    static final Map<String, Integer> SLOT_IDENTITY = new LinkedHashMap<>();
    static final Map<String, String> SLOT_BASELINE = new LinkedHashMap<>();
    static final Map<String, String> SLOT_COUNTERPART = new LinkedHashMap<>();
    static final Map<String, String> SLOT_ORIGINAL = new LinkedHashMap<>();

    static final Map<Integer, String> SLOT_OF = new LinkedHashMap<>();

    static void seedSlots(Version v1) {
        SLOT_IDENTITY.clear();
        SLOT_BASELINE.clear();
        SLOT_OF.clear();
        for (int id : v1.ids()) {
            SLOT_IDENTITY.put(v1.physicalSlash(id), id);
            SLOT_BASELINE.put(v1.physicalSlash(id), v1.tag(id));
            SLOT_ORIGINAL.put(v1.physicalSlash(id), v1.tag(id));
            SLOT_OF.put(id, v1.physicalSlash(id));
        }
    }

    /** The live slot a logical id was born in. It never changes, even after several rounds. */
    static String ownSlot(int id) {
        return SLOT_OF.get(id);
    }

    /** After the oracle has read the objects, the body a correctly redefined slot now carries becomes its baseline. */
    static void promoteBaselines(Set<String> redefined) {
        for (String slot : redefined) {
            String counterpart = SLOT_COUNTERPART.get(slot);
            if (counterpart != null) {
                SLOT_BASELINE.put(slot, counterpart);
            }
        }
        SLOT_COUNTERPART.clear();
    }

    /** What the slot must read if the round paired it with its own counterpart (nothing when its id is gone). */
    static void expectCounterpart(String slot, String tag) {
        SLOT_COUNTERPART.put(slot, tag);
    }

    static String slot(Object instance) {
        return instance.getClass().getName().replace('.', '/');
    }

    static void assertV1Baseline(List<Object> instances, Version v1) {
        seedSlots(v1);
        int bad = 0;
        for (Object instance : instances) {
            String p = slot(instance);
            String got = call(instance);
            String want = SLOT_BASELINE.getOrDefault(p, "<unknown slot>");
            if (!want.equals(got)) {
                bad++;
                if (bad <= 5) {
                    out("baseline.mismatch", p + " -> " + got + " (expected " + want + ")");
                }
            }
        }
        check(bad == 0, "precondition: all " + instances.size() + " instances run their v1 body before the round"
            + " (mismatches=" + bad + ")");
    }

    static void assertOldOnly(List<Object> instances) {
        int bad = 0;
        for (Object instance : instances) {
            String p = slot(instance);
            String got = call(instance);
            String want = SLOT_BASELINE.getOrDefault(p, "<unknown slot>");
            if (!want.equals(got)) {
                bad++;
                if (bad <= 5) {
                    out("control.mismatch", p + " -> " + got + " (expected " + want + ")");
                }
            }
        }
        check(bad == 0, "control: without a relevant round every instance still runs its own body (mismatches="
            + bad + ")");
    }

    /**
     * Terminal oracle: identity first (an instance must never report another logical id), then body (either its
     * baseline or its own counterpart's new body - nothing else). Reads only what the objects return.
     */
    static final Map<String, Integer> LAST_NEW_BODY = new LinkedHashMap<>();

    static String readCounter(String label, String key) {
        Integer value = LAST_NEW_BODY.get(label + "." + key);
        return String.valueOf(value == null ? 0 : value);
    }

    static void assertOracle(List<Object> instances, String label) {
        int foreign = 0;
        int wrongBody = 0;
        int carryingNewBody = 0;
        int carryingBaseline = 0;
        int carryingChangedText = 0;
        for (Object instance : instances) {
            String p = slot(instance);
            String got = call(instance);
            Integer identity = SLOT_IDENTITY.get(p);
            if (identity == null) {
                foreign++;
                out(label + ".unknownSlot", p + " -> " + got);
                continue;
            }
            int reported = reportedId(got);
            if (reported != identity) {
                foreign++;
                if (foreign <= 5) {
                    out(label + ".foreignMapping", p + " reports " + got + " but this slot's class is logical "
                        + identity);
                }
                continue;
            }
            String baseline = SLOT_BASELINE.get(p);
            String counterpart = SLOT_COUNTERPART.get(p);
            boolean isCounterpart = counterpart != null && got.equals(counterpart);
            boolean isBaseline = got.equals(baseline);
            if (!got.equals(SLOT_ORIGINAL.get(p))) {
                carryingChangedText++;
            }
            if (isCounterpart) {
                carryingNewBody++;
            } else if (isBaseline) {
                carryingBaseline++;
            } else {
                wrongBody++;
                if (wrongBody <= 5) {
                    out(label + ".wrongBody", p + " -> " + got + " (acceptable: " + baseline + " or "
                        + counterpart + ")");
                }
            }
        }
        LAST_NEW_BODY.put(label + ".carryingNewBody", carryingChangedText);
        out(label + ".verified", instances.size());
        out(label + ".carryingNewBody", carryingChangedText);
        out(label + ".carryingUnchangedBody", instances.size() - carryingChangedText);
        out(label + ".carryingCounterpartBody", carryingNewBody);
        out(label + ".carryingBaselineBody", carryingBaseline);
        check(foreign == 0, label + ": no instance executed another anonymous class's body (foreign="
            + foreign + " of " + instances.size() + ")");
        check(wrongBody == 0, label + ": every instance runs either its own body or its own counterpart's new body"
            + " (wrongBody=" + wrongBody + " of " + instances.size() + ")");
    }

    // ==================== group integrity ====================

    /**
     * Host group completeness. The aligner works on the *live* classes, so every comparison here is against the
     * live slot set (a slot keeps its name across rounds; only its bytes change). Reading a version's declaration
     * positions instead would invent cross-pairings on the second round - measured, that is how this check first
     * failed against a correct alignment.
     */
    static void assertGroupIntegrity(AnonClassAligner.Result result, Version previous, Version next,
                                     Set<String> redefined) {
        List<String> targets = new ArrayList<>(result.renameMap.values());
        Set<String> uniqueTargets = new LinkedHashSet<>(targets);
        check(targets.size() == uniqueTargets.size(), "no live class is claimed by two new classes (pairs="
            + targets.size() + ", distinct=" + uniqueTargets.size() + ")");

        int hijack = 0;
        int crossPaired = 0;
        for (int id : next.ids()) {
            String target = result.renameMap.get(next.physicalSlash(id));
            if (target == null) {
                continue;
            }
            boolean targetIsLive = SLOT_IDENTITY.containsKey(target);
            boolean existedBefore = previous.contains(id);
            if (!existedBefore && targetIsLive) {
                hijack++;
                if (hijack <= 5) {
                    out("integrity.hijack", "new logical " + id + " -> live slot " + target);
                }
            }
            if (existedBefore && targetIsLive && !target.equals(ownSlot(id))) {
                crossPaired++;
                if (crossPaired <= 5) {
                    out("integrity.crossPair", "logical " + id + " -> " + target + " (its own slot is "
                        + ownSlot(id) + ")");
                }
            }
        }
        check(hijack == 0, "a brand-new anonymous class never receives a live class's slot (hijack="
            + hijack + ")");
        check(crossPaired == 0, "no logical id is ever paired onto a different live class's slot (crossPaired="
            + crossPaired + ")");

        int unexplained = 0;
        for (String live : SLOT_IDENTITY.keySet()) {
            boolean paired = uniqueTargets.contains(live);
            boolean orphan = result.orphanOldClasses.contains(live);
            if (paired == orphan) {
                unexplained++;
                if (unexplained <= 5) {
                    out("integrity.unaccounted", live + " paired=" + paired + " orphan=" + orphan);
                }
            }
        }
        check(unexplained == 0, "every live anonymous class is either paired or explicitly orphaned, never both"
            + " and never neither (unaccounted=" + unexplained + ")");

        int droppedButRedefined = 0;
        for (int id : previous.ids()) {
            if (!next.contains(id) && redefined.contains(ownSlot(id))) {
                droppedButRedefined++;
            }
        }
        check(droppedButRedefined == 0, "an anonymous class dropped by the new source is never redefined"
            + " (violations=" + droppedButRedefined + ")");
    }

    static void reportDiagnostics(AnonClassAligner.Result result, Version v1, Version v2) {
        AnonClassAligner.AlignmentStats stats = result.stats;
        out("diag.tier1Matches", stats.tier1Matches);
        out("diag.tier2Matches", stats.tier2Matches);
        out("diag.tier3Matches", stats.tier3Matches);
        out("diag.tier4Matches", stats.tier4Matches);
        out("diag.topologyMatches", stats.topologyMatches);
        out("diag.ambiguousMatches", stats.ambiguousMatches);
        out("diag.ambiguousPairs", stats.ambiguousPairs);
        out("diag.layoutGateRejected", stats.layoutGateRejected);
        out("diag.orphanOldClasses", result.orphanOldClasses.size());
        out("diag.unmatchedNewClasses", result.unmatchedNewClasses.size());
        out("diag.renameMapSize", result.renameMap.size());
        out("diag.anonCount.v1", v1.ids().size());
        out("diag.anonCount.v2", v2.ids().size());
    }

    // ==================== redefinition ====================

    /**
     * Redefines exactly the classes the aligner paired, using the bytes it already renamed onto those names.
     * A paired-but-not-loaded class is a diagnostic, not a failure: this probe only reports instances it holds.
     */
    static Set<String> applyRedefinition(Loaded loaded, AnonClassAligner.Result result) {
        Set<String> redefined = new LinkedHashSet<>();
        List<ClassDefinition> defs = new ArrayList<>();
        for (Map.Entry<String, String> pair : result.renameMap.entrySet()) {
            String target = pair.getValue();
            Class<?> live = loaded.bySlash.get(target);
            byte[] bytes = result.alignedAnonClasses.get(target);
            if (live == null || bytes == null) {
                out("redefine.skipped", pair.getKey() + " -> " + target + " (live=" + (live != null)
                    + ", bytes=" + (bytes != null) + ")");
                continue;
            }
            defs.add(new ClassDefinition(live, bytes));
            redefined.add(target);
        }
        if (!defs.isEmpty()) {
            try {
                ProbeAgent.INST.redefineClasses(defs.toArray(new ClassDefinition[0]));
            } catch (Throwable t) {
                throw new Inconclusive("redefineClasses failed for " + defs.size() + " classes: "
                    + t.getClass().getName() + ": " + t.getMessage());
            }
        }
        // The live bytes of the redefined names are now the new ones; keep the map accurate for later rounds.
        for (String target : redefined) {
            loaded.bytes.put(target, result.alignedAnonClasses.get(target));
        }
        return redefined;
    }

    /** Unrelated-input control: redefine a class that has nothing to do with the host or its anonymous classes. */
    static void redefineUnrelated(Loaded loaded) throws Exception {
        java.net.URL url = root.resolve("decoy").toUri().toURL();
        try (URLClassLoader decoyLoader = new URLClassLoader(new URL[] { url },
            BulkProbe.class.getClassLoader())) {
            Class<?> decoy = Class.forName("decoy.Decoy", true, decoyLoader);
            byte[] v2 = Files.readAllBytes(root.resolve("decoy2/decoy/Decoy.class"));
            ProbeAgent.INST.redefineClasses(new ClassDefinition[] { new ClassDefinition(decoy, v2) });
            Object made = decoy.getDeclaredConstructor().newInstance();
            Object value = decoy.getMethod("stamp").invoke(made);
            out("control.decoyStamp", value);
            check("decoy-v2".equals(String.valueOf(value)), "control: the unrelated class really was redefined"
                + " (stamp=" + value + ")");
        }
    }

    // ==================== alignment ====================

    static AnonClassAligner.Result align(Loaded loaded, Version next, Map<String, byte[]> oldAnon,
                                         Map<String, byte[]> newAnon) throws IOException {
        byte[] newHost = next.hostBytes();
        Predicate<String> live = dotted -> loaded.bySlash.containsKey(dotted.replace('.', '/'));
        try {
            AnonClassAligner.Result result = AnonClassAligner.align(HOST, newHost, oldAnon, newAnon,
                name -> loaded.bytes.get(name.replace('.', '/')),
                name -> newAnon.get(name.replace('.', '/')),
                live,
                Collections.emptySet());
            out("align.ok", true);
            return result;
        } catch (AnonClassAligner.AlignmentRejectedException e) {
            out("align.ok", false);
            out("align.rejected", e.reason);
            throw new Inconclusive("the aligner refused the whole host group (" + e.reason
                + "); a refusal is fail-closed and is covered by the LA-X03 batch, not here");
        }
    }

    // ==================== loading and generation ====================

    /** Compiles v1 into a directory, loads it through a fresh loader, and keeps the byte maps. */
    static Loaded load(Version version) throws Exception {
        Path dir = root.resolve("classes-v1");
        deleteTree(dir);
        Map<String, byte[]> bytes = compile(version.source());
        for (Map.Entry<String, byte[]> e : bytes.entrySet()) {
            Path file = dir.resolve(e.getKey().replace('.', '/') + ".class");
            Files.createDirectories(file.getParent());
            Files.write(file, e.getValue());
        }
        URLClassLoader loader = new URLClassLoader(new URL[] { dir.toUri().toURL() },
            BulkProbe.class.getClassLoader());
        Loaded loaded = new Loaded(loader);
        for (Map.Entry<String, byte[]> e : bytes.entrySet()) {
            loaded.bytes.put(e.getKey().replace('.', '/'), e.getValue());
        }
        for (String dot : version.anonNames()) {
            loaded.bySlash.put(dot.replace('.', '/'), Class.forName(dot, true, loader));
        }
        out("v1.anonClassesLoaded", loaded.bySlash.size());
        return loaded;
    }

    static List<Object> instantiate(Loaded loaded, Version version) throws Exception {
        Class<?> host = Class.forName(HOST, true, loaded.loader);
        Object[] made = (Object[]) host.getMethod("makeAll").invoke(null);
        List<Object> instances = new ArrayList<>(Arrays.asList(made));
        out("instantiated", instances.size());
        return instances;
    }

    static String call(Object instance) {
        try {
            java.lang.reflect.Method tag = instance.getClass().getMethod("tag");
            // The anonymous class itself is package-private in a foreign loader, so the public method is not
            // reachable without this even though it is declared public.
            tag.setAccessible(true);
            return String.valueOf(tag.invoke(instance));
        } catch (Exception e) {
            return "error:" + e.getClass().getName() + ":" + e.getMessage();
        }
    }

    static int reportedId(String tag) {
        int at = tag.indexOf("id=");
        if (at < 0) {
            return -1;
        }
        int end = tag.indexOf(';', at);
        try {
            return Integer.parseInt(tag.substring(at + 3, end < 0 ? tag.length() : end));
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    static Map<String, byte[]> compile(Map<String, String> sources) {
        JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
        if (compiler == null) {
            throw new Inconclusive("no system Java compiler in this runtime (needs a JDK, not a JRE)");
        }
        Map<String, byte[]> out = new LinkedHashMap<>();
        DiagnosticCollector<JavaFileObject> diagnostics = new DiagnosticCollector<>();
        StandardJavaFileManager standard = compiler.getStandardFileManager(diagnostics, null,
            StandardCharsets.UTF_8);
        JavaFileManager memory = new ForwardingJavaFileManager<StandardJavaFileManager>(standard) {
            @Override
            public JavaFileObject getJavaFileForOutput(Location location, String className,
                                                       JavaFileObject.Kind kind, FileObject sibling) {
                URI uri = URI.create("mem:///" + className.replace('.', '/') + kind.extension);
                return new SimpleJavaFileObject(uri, kind) {
                    @Override
                    public OutputStream openOutputStream() {
                        return new ByteArrayOutputStream() {
                            @Override
                            public void close() throws IOException {
                                super.close();
                                out.put(className, toByteArray());
                            }
                        };
                    }
                };
            }
        };
        List<JavaFileObject> units = new ArrayList<>();
        for (Map.Entry<String, String> e : sources.entrySet()) {
            URI uri = URI.create("string:///" + e.getKey().replace('.', '/') + ".java");
            units.add(new SimpleJavaFileObject(uri, JavaFileObject.Kind.SOURCE) {
                @Override
                public CharSequence getCharContent(boolean ignoreEncodingErrors) {
                    return e.getValue();
                }
            });
        }
        boolean ok = Boolean.TRUE.equals(compiler.getTask(null, memory, diagnostics, Arrays.asList(
            "-nowarn", "-proc:none"), null, units).call());
        try {
            standard.close();
        } catch (IOException ignored) {
            // the in-memory manager is the only one that matters here
        }
        if (!ok || out.isEmpty()) {
            StringBuilder text = new StringBuilder();
            diagnostics.getDiagnostics().stream().limit(8).forEach(d -> text.append("\n    ").append(d));
            throw new Inconclusive("javac rejected the generated sources" + text);
        }
        out("javac.classes", out.size());
        return out;
    }

    static Map<String, byte[]> anonBytes(Map<String, byte[]> all) {
        Map<String, byte[]> anon = new LinkedHashMap<>();
        for (Map.Entry<String, byte[]> e : all.entrySet()) {
            if (AnonClassAligner.isAnonymousClassName(HOST, e.getKey())) {
                anon.put(e.getKey(), e.getValue());
            }
        }
        return anon;
    }

    /** One generated version of the host: which logical ids exist, in which declaration order. */
    static final class Version {
        final int version;
        final List<Integer> order;
        final Set<Integer> modified;
        final Map<Integer, Integer> mods;
        boolean distinctTopology;

        Version(int version, List<Integer> order, Set<Integer> modified, Map<Integer, Integer> mods) {
            this.version = version;
            this.order = order;
            this.modified = modified;
            this.mods = mods;
        }

        Version withDistinctTopology(boolean distinct) {
            this.distinctTopology = distinct;
            return this;
        }

        static Version initial(int count, long seed) {
            List<Integer> ids = new ArrayList<>();
            for (int i = 0; i < count; i++) {
                ids.add(i);
            }
            return new Version(1, ids, Collections.emptySet(), new LinkedHashMap<>());
        }

        Version next(long seed, boolean changeBodies, int drop, int insert) {
            Random random = new Random(seed);
            List<Integer> kept = new ArrayList<>();
            Set<Integer> dropped = new LinkedHashSet<>();
            List<Integer> pool = new ArrayList<>(order);
            Collections.shuffle(pool, random);
            for (int i = 0; i < drop && i < pool.size(); i++) {
                dropped.add(pool.get(i));
            }
            for (int id : order) {
                if (!dropped.contains(id)) {
                    kept.add(id);
                }
            }
            List<Integer> fresh = new ArrayList<>();
            for (int i = 0; i < insert; i++) {
                fresh.add(1000 + version * 100 + i);
            }
            List<Integer> next = new ArrayList<>(fresh);
            next.addAll(kept);
            if (distinctTopology) {
                // Structure is a function of the logical id, so a class may not move between host methods:
                // shuffling inside each bucket is exactly the "declaration order changed, identities did not"
                // shape this scenario is about.
                Random shuffle = new Random(seed * 31 + 7);
                List<Integer> arranged = new ArrayList<>();
                List<Integer> buckets = new ArrayList<>();
                for (int id : next) {
                    int bucket = id / 25;
                    if (!buckets.contains(bucket)) {
                        buckets.add(bucket);
                    }
                }
                Collections.sort(buckets);
                for (int bucket : buckets) {
                    List<Integer> inside = new ArrayList<>();
                    for (int id : next) {
                        if (id / 25 == bucket) {
                            inside.add(id);
                        }
                    }
                    Collections.shuffle(inside, shuffle);
                    arranged.addAll(inside);
                }
                next = arranged;
            } else {
                Collections.shuffle(next, new Random(seed * 31 + 7));
            }
            Set<Integer> modified = new LinkedHashSet<>();
            Map<Integer, Integer> nextMods = new LinkedHashMap<>(this.mods);
            if (changeBodies) {
                for (int id : next) {
                    if (random.nextInt(100) < 30) {
                        modified.add(id);
                        nextMods.put(id, nextMods.getOrDefault(id, 0) + 1);
                    }
                }
            }
            Version made = new Version(version + 1, next, modified, nextMods);
            made.distinctTopology = distinctTopology;
            return made;
        }

        boolean contains(int id) {
            return order.contains(id);
        }

        List<Integer> ids() {
            return order;
        }

        /**
         * The identity an instance of {@code id} reports. It must not contain the version: a body that differs
         * in every version could never be matched by identity (tier 1 compares the body), and this probe needs
         * both an unchanged body (so a correct pairing is provable) and a changed one (so a reorder alone
         * cannot hide behind a hash match).
         */
        String tag(int id) {
            int edits = mods.getOrDefault(id, 0);
            return edits == 0 ? "id=" + id : "id=" + id + ";m=" + edits;
        }

        int position(int id) {
            return order.indexOf(id) + 1;
        }

        String physicalDotted(int id) {
            return HOST + "$" + position(id);
        }

        String physicalSlash(int id) {
            return HOST_SLASH + "$" + position(id);
        }

        Set<String> physicalSlashes() {
            Set<String> all = new LinkedHashSet<>();
            for (int id : order) {
                all.add(physicalSlash(id));
            }
            return all;
        }

        List<String> anonNames() {
            List<String> names = new ArrayList<>();
            for (int id : order) {
                names.add(physicalDotted(id));
            }
            return names;
        }

        Map<String, byte[]> anonBytes() {
            Map<String, byte[]> map = new LinkedHashMap<>();
            for (int id : order) {
                map.put(physicalSlash(id), bytesOf(physicalSlash(id)));
            }
            return map;
        }

        Map<String, byte[]> hostBytesMap() {
            Map<String, byte[]> map = new LinkedHashMap<>();
            map.put(HOST, bytesOf(HOST_SLASH));
            return map;
        }

        byte[] hostBytes() {
            return bytesOf(HOST_SLASH);
        }

        private byte[] bytesOf(String slash) {
            Map<String, byte[]> compiled = compiled();
            byte[] bytes = compiled.get(slash.replace('/', '.'));
            if (bytes == null) {
                throw new Inconclusive("missing compiled class " + slash);
            }
            return bytes;
        }

        private Map<String, byte[]> compiledCache;

        private Map<String, byte[]> compiled() {
            if (compiledCache == null) {
                compiledCache = compile(source());
            }
            return compiledCache;
        }

        /**
         * Real javac output for this version.
         *
         * <p>Two shapes: the flat one puts every anonymous class in one host method with an identical structure
         * (maximum ambiguity - the point being that a reorder must never be resolved by guessing), the distinct
         * one gives each class a topology signature of its own (a different number of nested anonymous children
         * and lambdas per host method), which is the only way an *edited* body can still be matched to its
         * counterpart. Host methods are split into groups of 25 so the signature only has to be unique inside
         * its own method, which is the scope the tier rules use.</p>
         */
        Map<String, String> source() {
            if (distinctTopology) {
                return distinctSource();
            }
            StringBuilder body = new StringBuilder();
            for (int i = 0; i < order.size(); i++) {
                int id = order.get(i);
                body.append("    out[").append(i).append("] = new Probe() { public String tag() { return \"")
                    .append(tag(id)).append("\"; } };\n");
            }
            String text = "package bulk;\n"
                + "public class Host {\n"
                + "  public interface Probe { String tag(); }\n"
                + "  public static Object[] makeAll() {\n"
                + "    Object[] out = new Object[" + order.size() + "];\n"
                + body
                + "    return out;\n"
                + "  }\n"
                + "}\n";
            return Map.of(HOST, text);
        }

        private Map<String, String> distinctSource() {
            int groups = (order.size() + 24) / 25;
            StringBuilder text = new StringBuilder();
            text.append("package bulk;\n")
                .append("public class Host {\n")
                .append("  public interface Probe { String tag(); }\n")
                .append("  public static Object[] makeAll() {\n")
                .append("    Object[] out = new Object[").append(order.size()).append("];\n");
            for (int g = 0; g < groups; g++) {
                text.append("    make").append(g).append("(out);\n");
            }
            text.append("    return out;\n  }\n");
            for (int g = 0; g < groups; g++) {
                text.append("  static void make").append(g).append("(Object[] out) {\n");
                for (int i = 0; i < order.size(); i++) {
                    int id = order.get(i);
                    if (id / 25 != g) {
                        continue;
                    }
                    // Lambdas only: they give each class a distinct topology signature (indy sites) without
                    // creating extra classes, which matters because the aligner refuses a host with more than
                    // MAX_ANON_PER_HOST=128 anonymous classes (measured: 300 was refused).
                    // The signature is a function of the LOGICAL ID, never of the declaration position: the
                    // round is allowed to reorder the declarations, not to change which class is which. A
                    // position-derived signature would tell the aligner "structure says slot 3" while the
                    // business identity says "class 40", and then a correct-by-structure pairing would look
                    // like a mis-mapping.
                    int children = 0;
                    int lambdas = id % 25;
                    StringBuilder kids = new StringBuilder();
                    for (int c = 0; c < children; c++) {
                        kids.append("      Object kid").append(c)
                            .append(" = new Runnable() { public void run() { } };\n");
                    }
                    for (int l = 0; l < lambdas; l++) {
                        kids.append("      java.util.function.Supplier<String> s").append(l)
                            .append(" = () -> \"s").append(l).append("\";\n");
                    }
                    text.append("    out[").append(i).append("] = new Probe() {\n").append(kids)
                        .append("      public String tag() { return \"").append(tag(id)).append("\"; }\n")
                        .append("    };\n");
                }
                text.append("  }\n");
            }
            text.append("}\n");
            return Map.of(HOST, text.toString());
        }
    }

    static final class Loaded {
        final URLClassLoader loader;
        final Map<String, byte[]> bytes = new LinkedHashMap<>();
        final Map<String, Class<?>> bySlash = new LinkedHashMap<>();

        Loaded(URLClassLoader loader) {
            this.loader = loader;
        }
    }

    // ==================== misc ====================

    static void recordLayout(String label, Version version, Loaded loaded) {
        out(label + ".anonCount", version.ids().size());
        out(label + ".physicalNames", version.physicalSlashes().stream().sorted()
            .collect(Collectors.joining(",")));
    }

    static void deleteTree(Path dir) throws IOException {
        if (!Files.exists(dir)) {
            return;
        }
        try (var walk = Files.walk(dir)) {
            List<Path> paths = walk.sorted((a, b) -> b.getNameCount() - a.getNameCount())
                .collect(Collectors.toList());
            for (Path p : paths) {
                Files.deleteIfExists(p);
            }
        }
    }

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
