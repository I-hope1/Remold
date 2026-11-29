package probe;

import java.lang.instrument.ClassDefinition;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;

import og.Boxed;
import og.Cursor;
import og.Flag;
import og.FlagHost;
import og.Holder;
import og.Leaf;
import og.Meter;
import og.Node;
import og.SBase;
import og.SLeaf;
import og.Slot;
import og.Slot2;
import og.Tagged;

import remold.BatchReportScope;
import remold.ClassDiffUtil;
import remold.HotswapBatchReport;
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
 * T02 object-graph and existing-instance oracle for Remold's JVM hotswap.
 *
 * <p>Every scenario drives the production chain on a real JBR (enhanced redefinition):
 * {@code ClassDiffUtil.diff} -&gt; {@code InitFix.transform} -&gt; {@code StageASkeleton} stage A
 * (when {@code InitFix.requiresTwoPhase}) -&gt; real {@code Instrumentation.redefineClasses}
 * -&gt; {@code InitFix.afterRedefine} -&gt; stage C -&gt; {@code redefineClasses}. Layout decisions for
 * removal / enum rounds go through the public pure entry {@code RemoldAgent.decideLayout}.</p>
 *
 * <p>All verdicts fall on business-observable terminal state: field values read back from the live
 * instances, reference identity ({@code ==}) inside the object graph, business behaviour strings,
 * and runtime consistency (declared field set / declared field type / live enum constants). No
 * assertion is satisfied by "did not throw".</p>
 *
 * <p>Control modes ({@code args[1]}):</p>
 * <ul>
 *   <li>{@code main} - full round; exit 0 = PASS, exit 3 = the expected REJECT was confirmed.</li>
 *   <li>{@code no-trigger} - same assertions with the trigger removed (no {@code redefineClasses},
 *       no patch, no decision call). The assertions must go red: {@code run.sh} requires a non-zero
 *       exit. This is the de-trigger negative control.</li>
 *   <li>{@code irrelevant} - same-shaped round whose semantic input is unrelated (method-body-only
 *       bytes, or an extractable type change where the main round's change is unextractable). The
 *       main predicate must stay false while proof that the redefine happened is still asserted.</li>
 *   <li>{@code raw} - counterfactual / upstream baseline: the round the gate refuses is forced
 *       through instrumentation, or a pure {@code Instrumentation.redefineClasses} round without
 *       any Remold participation. Used to show why a rejection exists and to separate upstream JBR
 *       behaviour from Remold behaviour.</li>
 * </ul>
 */
public final class Probe {

    private static final long DEFAULT_SEED = 20261129L;
    private static final Set<String> REJECT_SCENARIOS =
        Set.of("typechange-unextractable", "delete-reject", "enum-reject-recover");
    /** Scenarios whose PASS is "the documented by-design contract still holds" (see README §2). */
    private static final Set<String> BY_DESIGN_SCENARIOS = Set.of("typechange-reset-matrix");

    private static final List<String> WARNS = new ArrayList<>();
    private static final List<String> MESSAGES = new ArrayList<>();

    private static Path root;
    private static String scenario;
    private static String control;
    private static long seed;
    private static int checks;
    private static int failures;

    private Probe() {
    }

    public static void main(String[] args) throws Throwable {
        if (args.length < 3) {
            System.err.println("usage: Probe <scenario> <control> <fixture-root>");
            System.exit(2);
        }
        scenario = args[0];
        control = args[1];
        root = Path.of(args[2]);
        seed = Long.getLong("og.seed", DEFAULT_SEED);

        installLogger();
        RemoldAgent.initConfig();

        out("control", control);
        out("java", System.getProperty("java.vm.name") + " " + System.getProperty("java.version"));
        out("enhanced", RemoldAgent.isEnhancedHotswapEnabled());
        out("initFix", RemoldAgent.INIT_FIX);
        out("seed", seed);
        if (ProbeAgent.INST == null) {
            fail("the probe must be started with -javaagent (no Instrumentation)");
        }
        if (!RemoldAgent.isEnhancedHotswapEnabled()) {
            fail("structural rounds need -XX:+AllowEnhancedClassRedefinition on JBR");
        }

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
            case "typechange-prim" -> typechangePrim();
            case "typechange-ref" -> typechangeRef();
            case "typechange-reset-matrix" -> typechangeResetMatrix();
            case "typechange-unextractable" -> typechangeUnextractable();
            case "addfield" -> addField();
            case "delete-reject" -> deleteReject();
            case "delete-waive" -> deleteWaive();
            case "delete-noreuse" -> deleteNoReuse();
            case "graph-multiround" -> graphMultiRound();
            case "mixed-generation" -> mixedGeneration();
            case "shadow-attribution" -> shadowAttribution();
            case "enum-reject-recover" -> enumRejectRecover();
            default -> fail("unknown scenario '" + scenario + "'");
        }
    }

    // ==================== scenario: instance field type change (int -> long) ====================

    /**
     * B1 terminal oracle: on surviving instances a changed descriptor is reset to the new
     * constructor initializer, the old value is not migrated, instances keep their own values for
     * untouched fields, and no instance is replaced.
     */
    static void typechangePrim() throws Exception {
        Meter m1 = new Meter("m1");
        Meter m2 = new Meter("m2");
        Meter m3 = new Meter("m3");
        for (Meter m : List.of(m1, m2, m3)) {
            InstanceTracker.register(m);
        }
        setField(m1, "gen", 11);
        setField(m2, "gen", 22);
        setField(m3, "gen", 33);
        setField(m1, "keep", 99);

        out("baseline.gen", reads(List.of(m1, m2, m3), "gen"));
        check(isInt(m1, "gen", 11) && isInt(m2, "gen", 22) && isInt(m3, "gen", 33),
            "precondition: three surviving instances carry distinct runtime int values");
        check(isInt(m1, "keep", 99) && isInt(m2, "keep", 5),
            "precondition: an untouched instance field was changed at runtime on one instance only");
        check(!(read(m1, "gen") instanceof Long),
            "tripwire: gen is still the old type, so the round is what has to change it");

        if (irrelevant()) {
            redefineOnly("v1x", Meter.class);
            out("control.describe", m1.describe());
            check("meter-v1x/m1/11".equals(m1.describe()),
                "the irrelevant redefine did happen (business string changed)");
            check(isInt(m1, "gen", 11) && isInt(m2, "gen", 22) && isInt(m3, "gen", 33),
                "a method-body-only change must not reset the field (irrelevant input)");
            check(isInt(m1, "keep", 99), "a method-body-only change must not touch other fields");
            return;
        }

        hotswapRound("v1", "v2", () -> {
            Number window = asNumber(read(m1, "gen"));
            out("window.gen", window);
            check(window != null && window.longValue() != 11L,
                "before the patch the redefined slot must not carry the old int value (observed " + window + ")");
        }, Meter.class);

        out("after.gen", reads(List.of(m1, m2, m3), "gen"));
        check(isLong(m1, "gen", 2L) && isLong(m2, "gen", 2L) && isLong(m3, "gen", 2L),
            "every surviving instance is reset to the new constructor initializer 2L"
                + " (actual " + reads(List.of(m1, m2, m3), "gen") + ")");
        check(isInt(m1, "keep", 99) && isInt(m2, "keep", 5) && isInt(m3, "keep", 5),
            "the untouched field keeps each instance's own value (no cross-instance contamination)");
        check("meter-v2/m1/2".equals(m1.describe()) && "meter-v2/m2/2".equals(m2.describe()),
            "business behaviour reflects the new version and the new value (actual " + m1.describe() + ")");
        check(Reader.meterGen(m1) instanceof Long && ((Long) Reader.meterGen(m1)) == 2L,
            "an out-of-batch caller sees the reset value through the unchanged accessor signature");
        check(Reader.meterKeep(m1) == 99, "the out-of-batch caller sees the untouched runtime value");
        check(read(m1, "gen") instanceof Long && Meter.class.getDeclaredField("gen").getType() == long.class,
            "runtime consistency: the live field descriptor is long");
        check(Meter.class.getDeclaredField("keep").getType() == int.class,
            "the untouched field keeps its own descriptor");
        checkIdentityLedger(Meter.class, List.of(m1, m2, m3));
    }

    // ==================== scenario: reference type change (Integer -> String) ====================

    /**
     * Type-confusion oracle: the old reference type must not survive in the slot. A confused
     * implementation would either keep an {@code Integer} (ClassCastException on the typed read) or
     * leave null; the design value is the new initializer.
     */
    static void typechangeRef() throws Exception {
        Tagged t1 = new Tagged();
        Tagged t2 = new Tagged();
        for (Tagged t : List.of(t1, t2)) {
            InstanceTracker.register(t);
        }
        setField(t1, "label", 7);
        setField(t2, "label", 8);
        setField(t2, "keep", 77);

        out("baseline.label", List.of(read(t1, "label"), read(t2, "label")));
        check(Integer.valueOf(7).equals(read(t1, "label")) && Integer.valueOf(8).equals(read(t2, "label")),
            "precondition: two surviving instances hold distinct old Integer values");
        check(Tagged.class.getDeclaredField("label").getType() == Integer.class,
            "precondition: the live field descriptor is still Integer");

        if (irrelevant()) {
            redefineOnly("v1x", Tagged.class);
            check("tagged-v1x/7".equals(t1.describe()), "the irrelevant redefine did happen");
            check(Integer.valueOf(7).equals(read(t1, "label"))
                    && Tagged.class.getDeclaredField("label").getType() == Integer.class,
                "a method-body-only change must not alter the field descriptor or its value");
            return;
        }

        hotswapRound("v1", "v2", () -> out("window.label", read(t1, "label")), Tagged.class);

        Object v1 = read(t1, "label");
        Object v2 = read(t2, "label");
        out("after.label", List.of(v1, v2));
        check("v2".equals(v1) && "v2".equals(v2),
            "both surviving instances hold the new initializer \"v2\" (actual " + v1 + "/" + v2 + ")");
        check(!(v1 instanceof Integer), "the old reference type does not survive in the retyped slot");
        check(Tagged.class.getDeclaredField("label").getType() == String.class,
            "runtime consistency: the live field descriptor is String");
        check("tagged-v2/v2".equals(t1.describe()),
            "the typed business read does not throw and sees the new value (actual " + t1.describe() + ")");
        check(Reader.taggedLabel(t1) instanceof String, "an out-of-batch caller reads a String back");
        check(isInt(t2, "keep", 77), "the untouched field on the same instance keeps its runtime value");
        checkIdentityLedger(Tagged.class, List.of(t1, t2));
    }

    // ==================== scenario: unextractable type change is rejected (B1 fail-closed) ====================

    /**
     * B1's last clause: when the new initializer cannot be extracted the production decision must
     * REJECT (not silently reset to the type default). The {@code raw} control forces the round
     * through instrumentation to show the loss the gate prevents.
     */
    static void typechangeUnextractable() throws Exception {
        Boxed b1 = new Boxed(21);
        InstanceTracker.register(b1);
        out("baseline.val", read(b1, "val"));
        check(Integer.valueOf(21).equals(read(b1, "val")), "precondition: the surviving instance carries 21");

        LayoutDecision annotated = null;
        LayoutDecision plain = null;
        LayoutDecision revert = null;
        LayoutDecision extractable = null;
        if (!noTrigger()) {
            annotated = decide("og.Boxed", "v1", "boxed2ann", RemovedMemberScan.NOT_SCANNED);
            plain = decide("og.Boxed", "v1", "boxed2plain", RemovedMemberScan.NOT_SCANNED);
            revert = decide("og.Boxed", "v1", "v1", RemovedMemberScan.NOT_SCANNED);
            extractable = decide("og.Meter", "v1", "v2", RemovedMemberScan.NOT_SCANNED);
        }

        if (raw()) {
            redefineOnly("boxed2plain", Boxed.class);
            Object val = read(b1, "val");
            out("val", val);
            check(val instanceof Long && ((Long) val) == 0L,
                "without the gate an unextractable type change leaves the type default 0 on the"
                    + " surviving instance and silently drops the old 21 (actual " + val + ")");
            return;
        }

        if (irrelevant()) {
            out("control.extractable", extractable);
            check(extractable != null && extractable.action() == LayoutAction.WAIVE_REINIT,
                "the same-shaped type change with an extractable initializer is allowed"
                    + " (irrelevant-input control, actual "
                    + (extractable == null ? "no decision" : extractable.action()) + ")");
            return;
        }

        out("decision.annotated", annotated);
        out("decision.plain", plain);
        check(annotated != null && annotated.action() == LayoutAction.REJECT,
            "an unextractable type change on a surviving instance must be rejected (actual "
                + (annotated == null ? "no decision" : annotated.action()) + ")");
        check(plain != null && plain.action() == LayoutAction.REJECT,
            "the same unextractable change without @RemoldReinit is rejected too (actual "
                + (plain == null ? "no decision" : plain.action()) + ")");
        String verdict = annotated == null ? null : RemoldAgent.skipVerdictForLayout(annotated, RemovedMemberScan.NOT_SCANNED);
        out("verdict", verdict);
        check(verdict != null && verdict.contains("initializer unextractable"),
            "the rejection verdict tells the operator the initializer is unextractable (actual "
                + verdict + ")");
        check(annotated != null && annotated.reason() != null
                && annotated.reason().contains("cannot extract initializer"),
            "the rejection reason states why the initializer cannot be extracted");
        check(verdict != null && verdict.contains("restore") || (verdict != null && verdict.contains("restart")),
            "the rejection tells the operator the next step");
        check(annotated != null && annotated.reason() != null && annotated.reason().contains("field type changed"),
            "the rejection reason names the field-kind of change");

        // No side effects: the gate issued no redefine, so the old version keeps working.
        check(Boxed.class.getDeclaredField("val").getType() == int.class,
            "the rejected round leaves the old field descriptor in place");
        check(Integer.valueOf(21).equals(b1.valValue()),
            "the surviving instance keeps reading its old value after the rejection (actual " + b1.valValue() + ")");
        check(revert != null && revert.action() == LayoutAction.PASS,
            "reverting the change makes the same gate accept the bytes again (retry is safe)");
    }

    // ==================== scenario: type-change reset matrix (the documented reset claim) ====================

    /**
     * Pins the documented semantics of a surviving-instance descriptor change
     * ({@code docs/status.md}, row "类型改变字段的补值"; {@code CHANGELOG} rollback of #73): the enhanced VM keeps a
     * value whose runtime class is still <b>assignable</b> to the new descriptor, a value that is not assignable is
     * dropped (the slot becomes the type default) and the InitFix patch then writes the new constructor initializer,
     * and primitives are zeroed first. The runtime log must not claim anything the heap contradicts.
     *
     * <p>Three grids, each an existing instance in the <b>same</b> round:</p>
     * <ol>
     *   <li>{@code Object -> String}, the survivor holds a String (assignable to the new descriptor);</li>
     *   <li>{@code Object -> String}, the survivor holds an Integer (not assignable);</li>
     *   <li>{@code String -> Object}, the survivor holds a String (assignable to the new descriptor).</li>
     * </ol>
     *
     * <p>The {@code raw} control repeats the same round with no Remold participation, which separates the
     * upstream relayout migration from what InitFix does.</p>
     */
    static void typechangeResetMatrix() throws Exception {
        Slot assignable = new Slot();
        Slot untouched = new Slot();
        Slot incompatible = new Slot();
        Slot2 reverse = new Slot2();
        for (Object o : List.of(assignable, untouched, incompatible, reverse)) {
            InstanceTracker.register(o);
        }
        setField(assignable, "slot", "runtime-assignable");
        setField(incompatible, "slot", Integer.valueOf(41));
        setField(reverse, "slot", "runtime-reverse");
        out("baseline.assignable", typeOf(assignable.peek()));
        out("baseline.untouched", typeOf(untouched.peek()));
        out("baseline.incompatible", typeOf(incompatible.peek()));
        out("baseline.reverse", typeOf(reverse.peek()));
        check("runtime-assignable".equals(assignable.peek()) && Integer.valueOf(41).equals(incompatible.peek())
                && "runtime-reverse".equals(reverse.peek()) && "v1-default".equals(untouched.peek()),
            "precondition: the four surviving instances hold their own pre-round values");
        check(Slot.class.getDeclaredField("slot").getType() == Object.class
                && Slot2.class.getDeclaredField("slot").getType() == String.class,
            "precondition: both live descriptors are still the v1 descriptors");

        // Regression baseline for the retired announcement: the claim is gone from the product sources. Read from
        // the engine tree this probe was compiled against, so a wording rollback turns this scenario red.
        List<String> retired = sourceLinesContaining(root.resolve("../../../.."), RETIRED_CLAIM);
        out("baseline.retiredWording", retired);
        check(retired.isEmpty(),
            "precondition: the retired \"all surviving instances are reset\" claim is absent from core/src and"
                + " api/src (found " + retired + ")");

        if (irrelevant()) {
            redefineOnly("v1x", Slot.class, Slot2.class);
            check("slot-v1x/runtime-assignable".equals(assignable.describe()),
                "the irrelevant redefine did happen (business string changed)");
            check("runtime-assignable".equals(assignable.peek()) && Integer.valueOf(41).equals(incompatible.peek())
                    && "runtime-reverse".equals(reverse.peek()),
                "a method-body-only change keeps every surviving value");
            check(Slot.class.getDeclaredField("slot").getType() == Object.class,
                "a method-body-only change keeps the descriptor");
            return;
        }

        if (raw()) {
            redefineOnly("v2", Slot.class, Slot2.class);
            out("assignable", typeOf(assignable.peek()));
            out("untouched", typeOf(untouched.peek()));
            out("incompatible", typeOf(incompatible.peek()));
            out("reverse", typeOf(reverse.peek()));
            check(Slot.class.getDeclaredField("slot").getType() == String.class,
                "the upstream baseline round really retyped the field");
            return;
        }

        synchronized (WARNS) {
            MESSAGES.clear();
        }
        hotswapRound("v1", "v2", () -> {
            out("window.assignable", typeOf(assignable.peek()));
            out("window.incompatible", typeOf(incompatible.peek()));
            out("window.reverse", typeOf(reverse.peek()));
        }, Slot.class, Slot2.class);

        Object a = assignable.peek();
        Object u = untouched.peek();
        Object b = incompatible.peek();
        Object c = reverse.peek();
        out("after.assignable", typeOf(a));
        out("after.untouched", typeOf(u));
        out("after.incompatible", typeOf(b));
        out("after.reverse", typeOf(c));

        Slot fresh = new Slot();
        Slot2 fresh2 = new Slot2();
        out("fresh", typeOf(fresh.peek()) + " / " + typeOf(fresh2.peek()));

        // Log evidence first: it must be on the record even when a following assertion fails.
        List<String> claimsReset = messagesContaining(RETIRED_CLAIM);
        List<String> claimsSkip = messagesContaining("conditional write");
        List<String> typeChangedLog = messagesContaining("[TYPE-CHANGED-FIELD]");
        out("log.typeChanged", typeChangedLog);
        out("log.claimsReset", claimsReset);
        out("log.claimsSkip", claimsSkip);
        out("contractState", "assignableKept=" + "runtime-assignable".equals(a)
            + " v1InitializerKept=" + "v1-default".equals(u)
            + " nonAssignableReset=" + "v2-fresh".equals(b)
            + " reverseKept=" + "runtime-reverse".equals(c));

        // The documented contract (docs/status.md, row "类型改变字段的补值"; CHANGELOG rollback of #73):
        // DCEVM keeps a value whose runtime class is still assignable to the new descriptor, nulls one that is
        // not, and the InitFix patch only writes while the slot still holds the type default.
        check("runtime-assignable".equals(a),
            "contract: grid 1 (Object->String, assignable String survivor) keeps the survivor's own value"
                + " (actual " + typeOf(a) + ")");
        check("v1-default".equals(u),
            "contract: grid 1b (Object->String, survivor still holds the v1 initializer) keeps it"
                + " (actual " + typeOf(u) + ")");
        check("v2-fresh".equals(b),
            "contract: grid 2 (Object->String, non-assignable Integer survivor) starts from the new"
                + " constructor initializer (actual " + typeOf(b) + ")");
        check("runtime-reverse".equals(c),
            "contract: grid 3 (String->Object, assignable String survivor) keeps the survivor's own value"
                + " (actual " + typeOf(c) + ")");
        check(a instanceof String && b instanceof String && c instanceof String,
            "every grid ends with the new declared type, never a wrong-typed object under the new name");
        check("v2-fresh".equals(fresh.peek()) && "v2-fresh".equals(fresh2.peek()),
            "instances built after the round get the constructor initializer through the new descriptor");
        check(Slot.class.getDeclaredField("slot").getType() == String.class
                && Slot2.class.getDeclaredField("slot").getType() == Object.class,
            "runtime consistency: both live descriptors are the v2 descriptors");

        // Log vs reality (invariant A2): the announcement must describe the assignability rule, and every kept
        // value must be covered by the conditional-skip report - no silent, unexplained retention.
        check(claimsReset.isEmpty(),
            "the retired \"reset every surviving instance\" wording is not emitted (found " + claimsReset + ")");
        check(claimsSkip.stream().anyMatch(m -> m.contains("og.Slot")),
            "the conditional-skip report covers og.Slot, where two survivors kept their value (found "
                + claimsSkip + ")");
        check(claimsSkip.stream().anyMatch(m -> m.contains("og.Slot2")),
            "the conditional-skip report covers og.Slot2, where one survivor kept its value (found "
                + claimsSkip + ")");
        check(typeChangedLog.stream().anyMatch(m -> m.contains("state=accepted")),
            "the type-change interface log reports state=accepted for the allowed path");
    }

    /** Retired announcement (8263b13): measured false for assignable survivors, replaced by LayoutReinitLog. */
    static final String RETIRED_CLAIM = "will be reset from the new constructor initializer";

    /** All source lines of the compiled engine that still contain {@code needle} (regression baseline). */
    static List<String> sourceLinesContaining(Path repoRoot, String needle) {
        List<String> hits = new ArrayList<>();
        for (String sub : List.of("core/src", "api/src")) {
            Path dir = repoRoot.resolve(sub);
            if (!Files.isDirectory(dir)) {
                continue;
            }
            try (var walk = Files.walk(dir)) {
                for (Path p : walk.filter(x -> x.toString().endsWith(".java")).toList()) {
                    List<String> lines = Files.readAllLines(p);
                    for (int i = 0; i < lines.size(); i++) {
                        if (lines.get(i).contains(needle)) {
                            hits.add(sub + "/" + dir.relativize(p) + ":" + (i + 1));
                        }
                    }
                }
            } catch (Exception e) {
                hits.add("scan-error:" + e);
            }
        }
        return hits;
    }

    static String typeOf(Object value) {
        return value == null ? "null" : value.getClass().getName() + ":" + value;
    }

    static List<String> messagesContaining(String needle) {
        synchronized (WARNS) {
            List<String> hits = new ArrayList<>();
            for (String m : MESSAGES) {
                if (m.contains(needle)) {
                    hits.add(m);
                }
            }
            return hits;
        }
    }

    // ==================== scenario: new field on surviving instances ====================

    static void addField() throws Exception {
        Meter m1 = new Meter("m1");
        Meter m2 = new Meter("m2");
        Meter m3 = new Meter("m3");
        for (Meter m : List.of(m1, m2, m3)) {
            InstanceTracker.register(m);
        }
        setField(m1, "gen", 11);
        setField(m2, "gen", 22);
        setField(m3, "gen", 33);
        setField(m1, "keep", 99);

        check(!hasField(Meter.class, "added"), "precondition: the round's new field does not exist yet");
        out("baseline.describe", m1.describe());

        if (irrelevant()) {
            redefineOnly("v1x", Meter.class);
            check("meter-v1x/m1/11".equals(m1.describe()), "the irrelevant redefine did happen");
            check(!hasField(Meter.class, "added"), "an unrelated change must not add the field");
            check(isInt(m1, "gen", 11), "an unrelated change must not reset existing values");
            return;
        }

        hotswapRound("v1", "add2", () -> {
            check(hasField(Meter.class, "added"), "the redefined class declares the new field");
            Number window = asNumber(read(m1, "added"));
            out("window.added", window);
            check(window != null && window.longValue() == 0L,
                "the new slot is the type default before InitFix patches it (observed " + window + ")");
        }, Meter.class);

        List<Object> added = List.of(read(m1, "added"), read(m2, "added"), read(m3, "added"));
        out("after.added", added);
        check(asNumber(added.get(0)) != null && asNumber(added.get(0)).longValue() == 7L
                && asNumber(added.get(1)).longValue() == 7L
                && asNumber(added.get(2)).longValue() == 7L,
            "every surviving instance holds the new field's constructor initializer 7 (actual " + added + ")");
        check(isInt(m1, "gen", 11) && isInt(m2, "gen", 22) && isInt(m3, "gen", 33),
            "the add-field round does not disturb existing field values");
        check(isInt(m1, "keep", 99), "the runtime-modified unrelated field is preserved");
        check("meter-add2/m1/11".equals(m1.describe()), "business behaviour reflects the new version only");

        Meter fresh = new Meter("m4");
        out("fresh.added", read(fresh, "added"));
        check(asNumber(read(fresh, "added")) != null && asNumber(read(fresh, "added")).longValue() == 7L,
            "an instance built after the round gets the same initializer through its constructor");
        checkIdentityLedger(Meter.class, List.of(m1, m2, m3));
    }

    // ==================== scenario: field removal with an out-of-batch reader -> REJECT ====================

    /**
     * REJECT oracle: the removal rule keys on out-of-batch readers, so the round must be refused and
     * the running system must be untouched and still usable. The {@code raw} control forces the same
     * redefine to show the failure mode the gate prevents ({@link NoSuchFieldError}, loud).
     */
    static void deleteReject() throws Exception {
        Cursor c = new Cursor();
        InstanceTracker.register(c);
        setField(c, "hp", 77);
        setField(c, "legacy", 42);

        RemovedMemberScan readers = new RemovedMemberScan(true, List.of("probe.ReaderLegacy"), List.of(), false);
        out("baseline.legacy", read(c, "legacy"));
        check(Integer.valueOf(42).equals(read(c, "legacy")) && hasField(Cursor.class, "legacy"),
            "precondition: the field to remove exists with a live value");
        check(ReaderLegacy.legacyOf(c) == 42,
            "precondition: an out-of-batch caller reads the field today");
        check("cursor-v1/c/77".equals(c.describe()), "precondition: the old business behaviour is live");

        if (raw()) {
            redefineOnly("v2", Cursor.class);
            try {
                int value = ReaderLegacy.legacyOf(c);
                check(false, "unexpected: the out-of-batch read returned " + value + " after removal");
            } catch (NoSuchFieldError expected) {
                out("error", expected);
                check(true, "without the gate the out-of-batch field read raises NoSuchFieldError (loud)");
            }
            return;
        }

        if (irrelevant()) {
            LayoutDecision control = noTrigger() ? null : decide("og.Cursor", "v1", "v1x", readers);
            out("control.decision", control);
            check(control != null && control.action() != LayoutAction.REJECT,
                "the same-shaped round without a removed field is not rejected (actual "
                    + (control == null ? "no decision" : control.action()) + ")");
            redefineOnly("v1x", Cursor.class);
            check(hasField(Cursor.class, "legacy") && Integer.valueOf(42).equals(read(c, "legacy")),
                "the field survives an irrelevant redefine");
            check("cursor-v1x/c/77".equals(c.describe()), "the irrelevant redefine did happen");
            return;
        }

        LayoutDecision decision = noTrigger() ? null
            : decide("og.Cursor", "v1", "v2", readers);

        out("decision", decision);
        check(decision != null && decision.action() == LayoutAction.REJECT,
            "a removal whose out-of-batch reader would break must be rejected (actual "
                + (decision == null ? "no decision" : decision.action()) + ")");
        String verdict = decision == null ? null : RemoldAgent.skipVerdictForLayout(decision, readers);
        out("verdict", verdict);
        check(verdict != null && verdict.contains("field removed: legacy"),
            "the rejection names the removed field");
        check(verdict != null && verdict.contains("probe.ReaderLegacy"),
            "the rejection names the out-of-batch reader");
        check(verdict != null && verdict.contains("restore the removed field(s)"),
            "the rejection tells the operator the next step");

        // REJECT must mean "nothing happened": no redefine, no lost value, old version fully usable.
        check(hasField(Cursor.class, "legacy") && Integer.valueOf(42).equals(read(c, "legacy")),
            "the rejected round leaves the field and its value untouched");
        check(ReaderLegacy.legacyOf(c) == 42, "the out-of-batch reader still works after the rejection");
        check(Reader.cursorHp(c) == 77 && "cursor-v1/c/77".equals(Reader.cursorDescribe(c)),
            "the old version keeps its business behaviour after the rejection");

        LayoutDecision retry = noTrigger() ? null : decide("og.Cursor", "v1", "v1", readers);
        out("decision.retry", retry);
        check(retry != null && retry.action() == LayoutAction.PASS,
            "reverting the change makes the same gate accept the bytes (safe retry)");
        redefineOnly("v1", Cursor.class);
        check(ReaderLegacy.legacyOf(c) == 42 && Integer.valueOf(77).equals(read(c, "hp")),
            "a redefine of the reverted bytes keeps both fields readable");
    }

    // ==================== scenario: field removal with no readers -> WAIVE + real redefine ====================

    static void deleteWaive() throws Exception {
        deleteWithNoReaders("v2", false);
    }

    /** Same rule, one round later: the removed slot must not be reused by a field added in the same round. */
    static void deleteNoReuse() throws Exception {
        deleteWithNoReaders("cursorq2", true);
    }

    private static void deleteWithNoReaders(String target, boolean addsQ) throws Exception {
        Cursor c = new Cursor();
        InstanceTracker.register(c);
        setField(c, "hp", 77);
        setField(c, "legacy", 42);
        RemovedMemberScan noReaders = new RemovedMemberScan(true, List.of(), List.of(), false);
        out("baseline", List.of(read(c, "hp"), read(c, "legacy")));
        check(Integer.valueOf(77).equals(read(c, "hp")) && Integer.valueOf(42).equals(read(c, "legacy")),
            "precondition: the surviving instance carries 77/42");

        if (irrelevant()) {
            LayoutDecision d = noTrigger() ? null : decide("og.Cursor", "v1", "v1x", noReaders);
            check(d == null || d.action() != LayoutAction.REJECT,
                "an unrelated method-body change is not rejected");
            redefineOnly("v1x", Cursor.class);
            check(hasField(Cursor.class, "legacy") && Integer.valueOf(42).equals(read(c, "legacy")),
                "an unrelated change must not remove the field");
            check("cursor-v1x/c/77".equals(c.describe()), "the irrelevant redefine did happen");
            return;
        }

        LayoutDecision decision = noTrigger() ? null : decide("og.Cursor", "v1", target, noReaders);
        out("decision", decision);
        check(decision != null && decision.action() == LayoutAction.WAIVE_NO_READERS,
            "a removal with no out-of-batch reader is waived (actual "
                + (decision == null ? "no decision" : decision.action()) + ")");
        String verdict = decision == null ? null : RemoldAgent.skipVerdictForLayout(decision, noReaders);
        out("verdict", verdict);
        check(verdict != null && verdict.contains("field removed: legacy"), "the waiver names the removed field");

        if (!noTrigger()) {
            redefineOnly(target, Cursor.class);
        }

        check(!hasField(Cursor.class, "legacy"),
            "runtime consistency: the removed field is gone from the live class");
        check(Integer.valueOf(77).equals(read(c, "hp")),
            "the surviving field keeps its value on the surviving instance (actual " + read(c, "hp") + ")");
        check(noDeclaredFieldHolds(c, 42),
            "no residual: the deleted 42 is not readable through any surviving field");
        String expectedDescribe = (addsQ ? "cursor-q2/c/77" : "cursor-v2/c/77");
        check(expectedDescribe.equals(c.describe()),
            "business behaviour reflects the new version (actual " + c.describe() + ")");
        check(Reader.cursorHp(c) == 77, "the out-of-batch caller of the surviving API still works");
        Cursor fresh = new Cursor();
        check(Integer.valueOf(5).equals(read(fresh, "hp")), "a new instance is constructed normally");
        if (addsQ) {
            Object q = read(c, "q");
            out("after.q", q);
            check(q instanceof Integer && ((Integer) q) == 0,
                "the deleted slot is not reused: the field added in the same round reads 0 on the"
                    + " surviving instance, not the deleted 42 (actual " + q + ")");
            check(Integer.valueOf(0).equals(read(fresh, "q")), "a new instance also sees the uninitialized q");
        }
        check(fresh != c, "the round did not replace the surviving instance");
    }

    // ==================== scenario: object graph across multiple rounds ====================

    /**
     * Object-graph oracle: shared reference, cycle, array elements, nested collection, polymorphic
     * reference and cross-object-graph reference; V1 -&gt; V2 -&gt; V3 with the V1 objects kept alive
     * and traversed after every round.
     */
    static void graphMultiRound() throws Exception {
        Random rnd = new Random(seed);
        int count = 4 + rnd.nextInt(3);
        int leafEvery = 2 + rnd.nextInt(2);
        int sharedIdx = rnd.nextInt(count);

        Node[] nodes = new Node[count];
        boolean[] isLeaf = new boolean[count];
        for (int i = 0; i < count; i++) {
            isLeaf[i] = i > 0 && i % leafEvery == 0;
            nodes[i] = isLeaf[i] ? new Leaf("n" + i) : new Node("n" + i);
            InstanceTracker.register(nodes[i]);
        }
        Node shared = nodes[sharedIdx];
        for (int i = 0; i < count; i++) {
            nodes[i].next = nodes[(i + 1) % count];
            nodes[i].peer = shared;
            nodes[i].children = new Node[] {nodes[(i + 1) % count], shared, nodes[(i + 2) % count]};
            List<String> tags = new ArrayList<>();
            int tagCount = rnd.nextInt(3);
            for (int j = 0; j < tagCount; j++) {
                tags.add("t" + i + "-" + j);
            }
            nodes[i].tags = tags;
            nodes[i].link = nodes[(i + 1) % count];
            setField(nodes[i], "keep", 50 + i);
        }
        shared.peer = shared;
        Holder holder = new Holder();
        holder.root = nodes[0];
        Map<String, Node> index = new LinkedHashMap<>();
        for (Node n : nodes) {
            index.put(n.name(), n);
        }
        holder.index = index;
        InstanceTracker.register(holder);

        out("graph.count", count);
        out("graph.leafEvery", leafEvery);
        out("graph.shared", sharedIdx);
        // Frozen references: identity of every edge target, the array, the collection and the map.
        Object[] savedNodes = nodes.clone();
        Object[] savedNext = new Object[count];
        Object[] savedPeer = new Object[count];
        Object[] savedLink = new Object[count];
        Node[][] savedChildren = new Node[count][];
        @SuppressWarnings("unchecked")
        List<String>[] savedTags = new List[count];
        for (int i = 0; i < count; i++) {
            savedNext[i] = nodes[i].next;
            savedPeer[i] = nodes[i].peer;
            savedLink[i] = nodes[i].link;
            savedChildren[i] = nodes[i].children;
            savedTags[i] = nodes[i].tags;
        }
        Map<String, Node> savedIndex = holder.index;
        String identityBefore = identitySignature(nodes, holder, savedNodes);
        out("identity.v1", identityBefore);
        check(identityBefore.equals(identitySignature(nodes, holder, savedNodes)),
            "the identity signature is a pure function of the frozen graph (repeatable in-process)");
        check(nodes[0].genValue() instanceof Integer, "precondition: the graph nodes are still on the v1 value type");

        if (irrelevant()) {
            redefineOnly("v1x", Node.class, Leaf.class, Holder.class);
            check("node-v1x/n0/1".equals(nodes[0].describe()), "the irrelevant redefine did happen");
            check(identityBefore.equals(identitySignature(nodes, holder, savedNodes)),
                "an unrelated change keeps the graph identity relations intact");
            check(isInt(nodes[0], "gen", 1), "an unrelated change does not reset the graph values");
            return;
        }

        hotswapRound("v1", "v2", null, Node.class, Leaf.class, Holder.class);
        out("identity.v2", identitySignature(nodes, holder, savedNodes));
        out("after.v2.gen", reads(List.of(nodes), "gen"));
        check("node-v2/n0/2".equals(nodes[0].describe()),
            "round 2 behaviour reflects the new version (actual " + nodes[0].describe() + ")");
        for (int i = 0; i < count; i++) {
            check(nodes[i] == savedNodes[i], "round 2 keeps instance identity of node " + i);
            check(nodes[i].next() == savedNext[i], "round 2 keeps the cycle edge of node " + i);
            check(nodes[i].peer() == savedPeer[i], "round 2 keeps the shared-reference edge of node " + i);
            check(nodes[i].link() == savedLink[i], "round 2 keeps the polymorphic edge of node " + i);
            check(nodes[i].children() == savedChildren[i], "round 2 keeps the array identity of node " + i);
            check(nodes[i].tags() == savedTags[i], "round 2 keeps the collection identity of node " + i);
            check(asLong(nodes[i], "added") == 7L, "round 2 initializes the new field on node " + i);
            check(isInt(nodes[i], "keep", 50 + i), "round 2 keeps the untouched field of node " + i);
        }
        check(holder.index == savedIndex, "round 2 keeps the index map identity");
        check(holder.root == nodes[0], "round 2 keeps the cross-object-graph root reference");
        check(asLong(holder, "epoch") == 2L, "round 2 initializes the new field on the graph root holder");
        check(shared.peer == shared, "round 2 keeps the self-reference of the shared node");
        check(nodes[count - 1].next() == nodes[0], "round 2 keeps the cycle closed");
        int leafAt = leafIndexOf(isLeaf);
        check(("leaf-v2/n" + leafAt + "/2").equals(nodes[leafAt].describe()),
            "round 2 keeps polymorphic dispatch on the leaf node (actual "
                + nodes[leafAt].describe() + ")");
        check(index.get("n0") == nodes[0] && index.get("n1") == nodes[1],
            "round 2 keeps the map contents pointing at the same instances");
        for (int i = 0; i < count; i++) {
            check(nodes[i].tags().equals(savedTags[i]),
                "round 2 keeps the collection contents of node " + i);
        }

        hotswapRound("v2", "v3", null, Node.class, Leaf.class, Holder.class);
        out("identity.v3", identitySignature(nodes, holder, savedNodes));
        out("after.v3.gen", reads(List.of(nodes), "gen"));
        check("node-v3/n0/v3".equals(nodes[0].describe()),
            "round 3 behaviour reflects the third version (actual " + nodes[0].describe() + ")");
        for (int i = 0; i < count; i++) {
            check(nodes[i] == savedNodes[i], "round 3 keeps instance identity of node " + i);
            check(nodes[i].next() == savedNext[i], "round 3 keeps the cycle edge of node " + i);
            check(nodes[i].peer() == savedPeer[i], "round 3 keeps the shared-reference edge of node " + i);
            check(nodes[i].children() == savedChildren[i], "round 3 keeps the array identity of node " + i);
            check(nodes[i].tags() == savedTags[i], "round 3 keeps the collection identity of node " + i);
            check(isLongString(nodes[i], "gen", "v3"),
                "round 3 resets the retyped field to the third version's initializer on node " + i);
            check(asLong(nodes[i], "added") == 7L, "round 3 keeps the second version's new field on node " + i);
            check(asInt(nodes[i], "bonus") == 9, "round 3 initializes the third version's new field on node " + i);
        }
        check(identityBefore.equals(identitySignature(nodes, holder, savedNodes)),
            "the graph identity signature is unchanged after three rounds (no edge was rebuilt)");
        check(holder.index == savedIndex && holder.root == nodes[0],
            "round 3 keeps the cross-object-graph references");
        check(nodes[count - 1].next() == nodes[0] && shared.peer == shared,
            "round 3 keeps the cycle and the self-reference closed");
        check(Reader.nodeGen(nodes[0]) instanceof String && "v3".equals(Reader.nodeGen(nodes[0])),
            "an out-of-batch caller sees the third generation value");
        check(Reader.nodeDescribe(nodes[0]).startsWith("node-v3/"),
            "an out-of-batch caller sees the third generation behaviour");
        check(Reader.nodeNext(nodes[0]) == savedNext[0],
            "an out-of-batch caller traverses the same edge instance");
        checkIdentityLedger(Node.class, List.of(nodes));
    }

    private static int leafIndexOf(boolean[] isLeaf) {
        for (int i = 0; i < isLeaf.length; i++) {
            if (isLeaf[i]) {
                return i;
            }
        }
        return 0;
    }

    // ==================== scenario: mixed generations in one JVM ====================

    static void mixedGeneration() throws Exception {
        Meter old = new Meter("old");
        InstanceTracker.register(old);
        setField(old, "gen", 11);
        setField(old, "keep", 99);
        check(isInt(old, "gen", 11) && !hasField(Meter.class, "added"),
            "precondition: one surviving V1 instance with a runtime value, no new field yet");

        if (irrelevant()) {
            redefineOnly("v1x", Meter.class);
            check("meter-v1x/old/11".equals(old.describe()), "the irrelevant redefine did happen");
            check(isInt(old, "gen", 11) && !hasField(Meter.class, "added"),
                "an unrelated change leaves generation semantics untouched");
            return;
        }

        hotswapRound("v1", "add2", null, Meter.class);
        Meter fresh = new Meter("fresh");
        out("old", List.of(read(old, "gen"), read(old, "added"), read(old, "keep")));
        out("fresh", List.of(read(fresh, "gen"), read(fresh, "added"), read(fresh, "keep")));
        check(isInt(old, "gen", 11), "the V1-created instance keeps its own generation value");
        check(asLong(old, "added") == 7L, "the V1-created instance is initialized for the new field");
        check(isInt(fresh, "gen", 1), "a V2-created instance gets the V2 constructor default");
        check(asLong(fresh, "added") == 7L, "a V2-created instance gets the same new-field value");
        check(isInt(old, "keep", 99) && isInt(fresh, "keep", 5),
            "the untouched field does not leak across generations");
        check("meter-add2/old/11".equals(old.describe()) && "meter-add2/fresh/1".equals(fresh.describe()),
            "the two generations keep their own values in the same behaviour string");
        check(old != fresh, "the two generations are distinct instances");
        List<Meter> tracked = InstanceTracker.getInstances(Meter.class);
        out("tracked", tracked.size());
        check(countIdentical(tracked, old) == 1,
            "the V1-created instance appears exactly once in the live-instance ledger (no duplicate migration)");
        check(countIdentical(tracked, fresh) == 0,
            "the V2-created instance was never re-migrated by the patch");
    }

    // ==================== scenario: shadowing field attribution (upstream vs Remold) ====================

    /**
     * Inheritance shadowing: {@code SLeaf.x} shadows {@code SBase.x}. The parent slot rewrite seen on
     * pre-existing instances is an upstream JBR relayout effect ({@code docs/runtime/05}); this
     * scenario records the reading in both modes so {@code run.sh} can prove equality
     * (attribution) instead of blaming Remold. Remold's own contribution - initializing the newly
     * added field - is asserted separately.
     */
    static void shadowAttribution() throws Exception {
        SLeaf leaf = new SLeaf();
        InstanceTracker.register(leaf);
        out("baseline.parentRead", ((SBase) leaf).x);
        out("baseline.leafRead", leaf.x);
        check(((SBase) leaf).x == 10 && leaf.x == 300 && leaf.leafVal() == 300,
            "precondition: the shadowing pair reads 10/300 before the round");

        if (irrelevant()) {
            redefineOnly("v1x", SLeaf.class);
            check("sleaf-v1x".equals(leaf.leafTag()), "the irrelevant redefine did happen");
            check(!hasField(SLeaf.class, "extra"), "an unrelated change must not add the field");
            check(((SBase) leaf).x == 10, "an unrelated change keeps the parent slot at 10");
            return;
        }

        if (raw()) {
            redefineOnly("v2", SLeaf.class);
            out("parentRead", ((SBase) leaf).x);
            out("parentMethod", leaf.baseVal());
            out("leafRead", leaf.x);
            out("lx", asInt(leaf, "lx"));
            out("extra", hasField(SLeaf.class, "extra") ? read(leaf, "extra") : "absent");
            check(asInt(leaf, "lx") == 30, "the upstream baseline round keeps the non-shadowing field");
            check(hasField(SLeaf.class, "extra"), "the upstream baseline round still relayouts the class");
            return;
        }

        hotswapRound("v1", "v2", null, SLeaf.class);
        out("parentRead", ((SBase) leaf).x);
        out("parentMethod", leaf.baseVal());
        out("leafRead", leaf.x);
        out("lx", asInt(leaf, "lx"));
        out("extra", read(leaf, "extra"));
        check(asLong(leaf, "extra") == 7L,
            "Remold initializes the newly added field on the surviving instance (actual "
                + read(leaf, "extra") + ")");
        check(asInt(leaf, "lx") == 30, "the non-shadowing field keeps its value");
        check(leaf.leafVal() == 300, "the shadowing field on the descendant keeps its value");
        SLeaf fresh = new SLeaf();
        out("fresh.parentRead", ((SBase) fresh).x);
        out("fresh.extra", read(fresh, "extra"));
        check(((SBase) fresh).x == 10,
            "an instance created after the round reads the ancestor slot normally");
        check(asLong(fresh, "extra") == 7L, "a fresh instance gets the new field initializer");
    }

    // ==================== scenario: rejected enum round -> old universe -> recovery ====================

    /**
     * An enum constant-set change is REJECT-by-design. This scenario asserts the terminal state the
     * decision protects: the rejected round leaves the old universe fully usable, and the next
     * ordinary round still applies.
     */
    static void enumRejectRecover() throws Exception {
        FlagHost host = new FlagHost();
        InstanceTracker.register(host);
        out("baseline.values", List.of(Flag.values()));
        check(Flag.values().length == 2 && host.flag == Flag.RED,
            "precondition: two live constants and a consumer holding RED");

        if (irrelevant()) {
            LayoutDecision d = noTrigger() ? null : decide("og.Flag", "v1", "flagx", RemovedMemberScan.NOT_SCANNED);
            out("control.decision", d);
            check(d != null && d.action() != LayoutAction.REJECT,
                "the same-shaped round that only adds a method is not rejected (actual "
                    + (d == null ? "no decision" : d.action()) + ")");
            if (!noTrigger()) {
                redefineOnly("flagx", Flag.class);
            }
            check(Flag.values().length == 2, "the constant set is unchanged by the irrelevant round");
            check(codeOf(Flag.RED) != null, "the added method proves the irrelevant redefine happened");
            return;
        }

        LayoutDecision decision = noTrigger() ? null : decide("og.Flag", "v1", "v2", RemovedMemberScan.NOT_SCANNED);
        out("decision", decision);
        check(decision != null && decision.action() == LayoutAction.REJECT,
            "an enum constant-set change must be rejected (actual "
                + (decision == null ? "no decision" : decision.action()) + ")");
        String verdict = decision == null ? null : RemoldAgent.skipVerdictForLayout(decision, RemovedMemberScan.NOT_SCANNED);
        out("verdict", verdict);
        check(verdict != null && verdict.contains("enum constant set changed"),
            "the rejection names the enum constant-set change");

        check(Flag.values().length == 2,
            "the rejected round leaves the old universe in place (values().length == 2)");
        check(host.flag == Flag.RED && "flaghost-v1/RED".equals(host.describe()),
            "a live consumer keeps reading the old constant");
        check(Reader.flagDescribe(host).equals("flaghost-v1/RED"),
            "an out-of-batch caller keeps reading the old constant");
        boolean unknown = false;
        try {
            Flag.valueOf("BLUE");
        } catch (IllegalArgumentException expected) {
            unknown = true;
        }
        check(unknown, "the added constant does not exist after the rejected round");
        check(Flag.RED.ordinal() == 0 && Flag.GREEN.ordinal() == 1, "the ordinals are unchanged");

        // Recovery: the very next ordinary round must still apply on the same JVM.
        hotswapRound("v1", "flaghost2", null, FlagHost.class);
        out("recovery.epoch", read(host, "epoch"));
        check(asLong(host, "epoch") == 3L, "the next ordinary round is applied after the rejection");
        check("flaghost-v2/RED".equals(host.describe()),
            "the recovered round keeps the old enum universe in the behaviour string");
        check(Flag.values().length == 2, "the recovered round does not resurrect the rejected change");
    }

    private static Object codeOf(Object constant) {
        try {
            Method m = Flag.class.getMethod("code");
            return m.invoke(constant);
        } catch (NoSuchMethodException e) {
            return null;
        } catch (IllegalAccessException | InvocationTargetException e) {
            return "error:" + e;
        }
    }

    // ==================== production-path helpers ====================

    /**
     * Drives one full production round for the given classes: transform, stage A (only when the
     * planner asks for the read-through guard), patch, stage C.
     */
    static void hotswapRound(String fromVer, String toVer, Runnable stageAWindow, Class<?>... classes) {
        Map<Class<?>, byte[]> oldBytes = new LinkedHashMap<>();
        Map<Class<?>, byte[]> newBytes = new LinkedHashMap<>();
        for (Class<?> c : classes) {
            oldBytes.put(c, bytes(fromVer, c));
            newBytes.put(c, bytes(toVer, c));
        }
        boolean twoPhase = false;
        BatchReportScope.begin();
        try {
            for (Class<?> c : classes) {
                RemoldAgent.bytecodeCache.put(c.getName(), newBytes.get(c));
                ClassDiffUtil.ClassDiff diff = ClassDiffUtil.diff(oldBytes.get(c), newBytes.get(c));
                InitFix.transform(c, newBytes.get(c), diff);
                out("plan." + c.getSimpleName(), InitFix.getLastReport(c));
                twoPhase |= InitFix.requiresTwoPhase(c);
            }
            out("twoPhase", twoPhase);
            if (noTrigger()) {
                out("trigger", "skipped (no-trigger control)");
                return;
            }
            if (twoPhase) {
                List<ClassDefinition> stageA = new ArrayList<>();
                for (Class<?> c : classes) {
                    stageA.add(new ClassDefinition(c,
                        StageASkeleton.buildWithLiveConstructors(oldBytes.get(c), newBytes.get(c))));
                }
                redefine(stageA.toArray(new ClassDefinition[0]));
                out("stageA", "ok");
                if (stageAWindow != null) {
                    stageAWindow.run();
                }
                for (Class<?> c : classes) {
                    InitFix.afterRedefine(c);
                }
                out("patch", "ok");
            }
            List<ClassDefinition> fin = new ArrayList<>();
            for (Class<?> c : classes) {
                fin.add(new ClassDefinition(c, newBytes.get(c)));
            }
            redefine(fin.toArray(new ClassDefinition[0]));
            out("stageC", "ok");
            if (!twoPhase) {
                for (Class<?> c : classes) {
                    InitFix.afterRedefine(c);
                }
            }
        } finally {
            if (BatchReportScope.isActive()) {
                out("stats", stats());
                if (BatchReportScope.isActive()) {
                    BatchReportScope.discard();
                }
            }
        }
    }

    /** Pure redefinition without any Remold participation (upstream baseline / counterfactual). */
    static void redefineOnly(String ver, Class<?>... classes) {
        List<ClassDefinition> defs = new ArrayList<>();
        for (Class<?> c : classes) {
            defs.add(new ClassDefinition(c, bytes(ver, c)));
        }
        redefine(defs.toArray(new ClassDefinition[0]));
        out("redefineOnly", ver);
    }

    static void redefine(ClassDefinition[] defs) {
        try {
            ProbeAgent.INST.redefineClasses(defs);
        } catch (Throwable t) {
            fail("Instrumentation.redefineClasses failed: " + t);
        }
    }

    static LayoutDecision decide(String className, String fromVer, String toVer, RemovedMemberScan scan) {
        Class<?> c;
        try {
            c = Class.forName(className);
        } catch (ClassNotFoundException e) {
            throw new IllegalStateException(e);
        }
        return RemoldAgent.decideLayout(className, bytes(fromVer, c), bytes(toVer, c),
            LayoutGate.MODE_REJECT, Liveness.LIVE, Set.of(className), scan, null);
    }

    static byte[] bytes(String ver, Class<?> c) {
        Path p = root.resolve(ver).resolve(c.getName().replace('.', '/') + ".class");
        try {
            return Files.readAllBytes(p);
        } catch (Exception e) {
            throw new IllegalStateException("missing fixture bytes " + p, e);
        }
    }

    static String stats() {
        try {
            Method m = BatchReportScope.class.getDeclaredMethod("finish", List.class);
            m.setAccessible(true);
            HotswapBatchReport report = (HotswapBatchReport) m.invoke(null, List.of());
            if (report == null) {
                return "no report";
            }
            HotswapBatchReport.InitFixStats s = report.getInitFixStats();
            return "patchedClasses=" + s.getPatchedClasses() + " liveInstances=" + s.getLiveInstances()
                + " patchedFields=" + s.getPatchedFields() + " incomplete=" + s.getIncompleteFields()
                + " fields=" + s.getFieldNames();
        } catch (ReflectiveOperationException e) {
            return "stats unavailable: " + e;
        }
    }

    // ==================== reflection / assertion helpers ====================

    static Object read(Object target, String field) {
        Field f = fieldOf(target.getClass(), field);
        if (f == null) {
            return "<absent>";
        }
        try {
            f.setAccessible(true);
            return f.get(target);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("cannot read " + field, e);
        }
    }

    static void setField(Object target, String field, Object value) {
        Field f = fieldOf(target.getClass(), field);
        if (f == null) {
            throw new IllegalStateException("no field " + field + " on " + target.getClass().getName());
        }
        try {
            f.setAccessible(true);
            f.set(target, value);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("cannot write " + field, e);
        }
    }

    static Field fieldOf(Class<?> c, String name) {
        for (Class<?> k = c; k != null && k != Object.class; k = k.getSuperclass()) {
            try {
                return k.getDeclaredField(name);
            } catch (NoSuchFieldException ignored) {
                // keep walking: fixtures inherit most fields from their ancestor
            }
        }
        return null;
    }

    static boolean hasField(Class<?> c, String name) {
        return fieldOf(c, name) != null;
    }

    static Number asNumber(Object v) {
        return v instanceof Number n ? n : null;
    }

    static long asLong(Object target, String field) {
        Number n = asNumber(read(target, field));
        return n == null ? Long.MIN_VALUE : n.longValue();
    }

    static int asInt(Object target, String field) {
        Number n = asNumber(read(target, field));
        return n == null ? Integer.MIN_VALUE : n.intValue();
    }

    static boolean isInt(Object target, String field, int expected) {
        Object v = read(target, field);
        return v instanceof Integer i && i == expected;
    }

    static boolean isLong(Object target, String field, long expected) {
        Object v = read(target, field);
        return v instanceof Long l && l == expected;
    }

    static boolean isLongString(Object target, String field, String expected) {
        Object v = read(target, field);
        return v instanceof String s && s.equals(expected);
    }

    static boolean noDeclaredFieldHolds(Object target, int value) {
        for (Field f : target.getClass().getDeclaredFields()) {
            if (f.getType() != int.class) {
                continue;
            }
            try {
                f.setAccessible(true);
                if (f.getInt(target) == value) {
                    return false;
                }
            } catch (ReflectiveOperationException e) {
                return false;
            }
        }
        return true;
    }

    static List<Object> reads(List<?> targets, String field) {
        List<Object> values = new ArrayList<>();
        for (Object o : targets) {
            values.add(read(o, field));
        }
        return values;
    }

    static int countIdentical(List<?> list, Object target) {
        int n = 0;
        for (Object o : list) {
            if (o == target) {
                n++;
            }
        }
        return n;
    }

    /** The live-instance ledger must hold the same objects once each: no replacement, no duplication. */
    static void checkIdentityLedger(Class<?> type, List<? extends Object> instances) {
        List<Object> tracked = new ArrayList<>(InstanceTracker.getInstances(type));
        out("tracked." + type.getSimpleName(), tracked.size());
        for (Object o : instances) {
            check(countIdentical(tracked, o) == 1,
                "the live-instance ledger holds " + type.getSimpleName() + " instance once"
                    + " (no replacement or duplicated migration)");
        }
    }

    /**
     * Deterministic identity signature of the graph: node order is the frozen creation order, so the
     * string depends only on which node each edge points at, never on identity hash codes. Equal
     * signatures across rounds mean every edge still points at the same instance.
     */
    static String identitySignature(Node[] nodes, Holder holder, Object[] frozen) {
        StringBuilder sb = new StringBuilder();
        sb.append("root=").append(indexOf(nodes, holder.root));
        sb.append("|").append("index=").append(holder.index.size());
        for (int i = 0; i < nodes.length; i++) {
            Node n = nodes[i];
            sb.append(';').append(i).append(':')
                .append("next=").append(indexOf(nodes, n.next()))
                .append(",peer=").append(indexOf(nodes, n.peer()))
                .append(",link=").append(indexOf(nodes, n.link()))
                .append(",kids=").append(elementIndexes(nodes, n.children()))
                .append(",tags=").append(n.tags().size());
        }
        return sb.toString();
    }

    static String indexOf(Node[] nodes, Object target) {
        for (int i = 0; i < nodes.length; i++) {
            if (nodes[i] == target) {
                return "n" + i;
            }
        }
        return "?";
    }

    static String elementIndexes(Node[] nodes, Node[] array) {
        StringBuilder sb = new StringBuilder("[");
        for (int i = 0; i < array.length; i++) {
            if (i > 0) {
                sb.append(',');
            }
            sb.append(indexOf(nodes, array[i]));
        }
        return sb.append(']').toString();
    }

    // ==================== reporting ====================

    static boolean noTrigger() {
        return "no-trigger".equals(control);
    }

    static boolean irrelevant() {
        return "irrelevant".equals(control);
    }

    static boolean raw() {
        return "raw".equals(control);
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
        throw new IllegalStateException("OBJECT-GRAPH PROBE FAILURE: " + message);
    }

    static void finish() {
        if (failures != 0) {
            out("FAILURE", failures + " assertion(s) failed");
            System.exit(1);
        }
        out("checks", checks);
        out("done", "ok");
        if ("main".equals(control) && REJECT_SCENARIOS.contains(scenario)) {
            out("verdict", "REJECT-confirmed");
            System.exit(3);
        }
        if ("main".equals(control) && BY_DESIGN_SCENARIOS.contains(scenario)) {
            out("verdict", "BY-DESIGN-confirmed");
            System.exit(4);
        }
        System.exit(0);
    }

    static void out(String key, Object value) {
        System.out.println("OBS " + scenario + "." + control + "." + key + " = " + value);
    }

    static void installLogger() {
        RemoldAgent.logger = new RemoldAgent.Logger() {
            @Override
            public void log(String msg) {
                synchronized (WARNS) {
                    MESSAGES.add("[LOG] " + msg);
                }
            }

            @Override
            public void info(String msg) {
                synchronized (WARNS) {
                    MESSAGES.add("[INFO] " + msg);
                }
            }

            @Override
            public void warn(String msg) {
                synchronized (WARNS) {
                    WARNS.add(msg);
                    MESSAGES.add("[WARN] " + msg);
                }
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
            }
        };
    }
}
