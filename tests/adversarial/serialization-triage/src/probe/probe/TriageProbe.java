package probe;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InvalidClassException;
import java.io.ObjectInputStream;
import java.io.ObjectOutputStream;
import java.io.ObjectStreamClass;
import java.io.ObjectStreamField;
import java.lang.instrument.ClassDefinition;
import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import remold.BatchReportScope;
import remold.ClassDiffUtil;
import remold.RemoldAgent;
import remold.ref.InitFix;
import remold.ref.StageASkeleton;

/**
 * PH-X08 Phase 0 triage: why does {@code serialization-old-ois} end in a HAZARD?
 *
 * <p>One scenario per JVM (never two in the same JVM: a second round would be served by caches the first one
 * warmed). Each scenario runs twice over the same fixture - once through a bare
 * {@code Instrumentation.redefineClasses} call ("raw": JBR/JDK behaviour, no Remold code involved) and once
 * through Remold's real two-phase pipeline ("remold"). {@code run.sh} compares the two readings: a difference
 * is Remold-attributable, an identical reading is not.</p>
 *
 * <p>The oracle is the deserialised object itself: the fields that came out of the stream, old and added.
 * {@code ObjectStreamClass} and the field offsets are printed as AUXILIARY evidence (public API + one
 * reflective peek) because they are what the hypotheses (H2/H3) are about - they never decide a verdict on
 * their own.</p>
 *
 * <p>Exit codes: 0 the scenario ran to its end, 3 at least one stream was rejected with
 * {@code InvalidClassException}, 4 a precondition was not met (inconclusive), 2 usage error.</p>
 */
public final class TriageProbe {

    /** Single source of truth for the scenario list; {@code --list-modes} prints exactly this. */
    static final Map<String, String> MODES = new LinkedHashMap<>();

    static {
        MODES.put("x01-new-ois", "v1 data written, round, then a NEW ObjectInputStream reads it");
        MODES.put("x02-header-only", "OIS created on v1 data and only the stream header consumed, round, then readObject");
        MODES.put("x03-same-ois", "same OIS reads object #1 (descriptor resolved), round, then object #2");
        MODES.put("x04-warm-osc", "ObjectStreamClass.lookup/getFields called before the round, then a NEW OIS reads v1 data");
        MODES.put("x05-new-data", "round first, then a v2 object is serialised and read back (new-version control)");
        MODES.put("x03-no-uid", "x03 on a fixture with NO serialVersionUID (negative control: the UID must change)");
        MODES.put("x03-no-redefine", "x03 with the round removed (de-trigger control: the added field cannot appear)");
        MODES.put("x03-irrelevant", "x03 with the round applied to an unrelated class (the fixture must stay v1)");
    }

    private static Path root;
    private static String mode;
    private static String path;
    private static boolean rejected;

    private TriageProbe() {
    }

    public static void main(String[] args) throws Throwable {
        if (args.length == 1 && "--list-modes".equals(args[0])) {
            for (String name : MODES.keySet()) {
                System.out.println("MODE " + name);
            }
            return;
        }
        if (args.length < 3) {
            System.out.println("usage: TriageProbe <mode> <raw|remold> <fixture-root>");
            System.exit(2);
        }
        mode = args[0];
        path = args[1];
        root = Path.of(args[2]);
        if (!MODES.containsKey(mode)) {
            System.out.println("FAILURE unknown mode '" + mode + "' (known: " + String.join(", ", MODES.keySet()) + ")");
            System.exit(2);
        }
        if (!"raw".equals(path) && !"remold".equals(path)) {
            System.out.println("FAILURE unknown path '" + path + "' (raw|remold)");
            System.exit(2);
        }
        out("scenario", mode);
        out("path", path);
        out("jvm", System.getProperty("java.vm.name") + " / " + System.getProperty("java.runtime.version"));
        try {
            switch (mode) {
                case "x01-new-ois", "x04-warm-osc" -> newOisReadsOldData("x04-warm-osc".equals(mode));
                case "x02-header-only" -> headerOnly();
                case "x03-same-ois", "x03-no-uid", "x03-no-redefine", "x03-irrelevant" -> sameOis();
                case "x05-new-data" -> newData();
                default -> {
                    System.out.println("FAILURE unhandled mode " + mode);
                    System.exit(2);
                }
            }
        } catch (Inconclusive e) {
            out("failure", e.getMessage());
            out("verdict", "INCONCLUSIVE");
            System.exit(4);
        }
        out("exit", rejected ? "3" : "0");
        System.exit(rejected ? 3 : 0);
    }

    // ==================== scenarios ====================

    /** SO-X01 / SO-X04: old data, the round, then a brand new OIS (no descriptor was resolved before it). */
    static void newOisReadsOldData(boolean warm) throws Exception {
        Class<?> tick = Class.forName("so.Tick");
        byte[] data = writeTwo(newInstance(tick), newInstance(tick));
        out("object_input_stream.created_before_redefine", false);
        out("class_descriptor_resolved_before_redefine", false);
        preRound(tick);

        if (warm) {
            // SO-X04: warm the JDK's local descriptor + reflector caches for this class *before* the round.
            ObjectStreamClass osc = ObjectStreamClass.lookup(tick);
            out("warm.lookup_uid", String.valueOf(osc.getSerialVersionUID()));
            out("warm.lookup_fields", String.join(",", fieldNames(tick)));
            out("class_descriptor_resolved_before_redefine", true);
        }

        round(tick);
        postRound(tick);

        ObjectInputStream in = new ObjectInputStream(new ByteArrayInputStream(data));
        // The first object is skipped on purpose: the question is what the *second* one gets.
        readOne(in, tick, "first");
        readOne(in, tick, "second");
        boolean clean = "t1".equals(last("first.tag")) && "1".equals(last("first.id"));
        out("fresh_ois.control", clean ? "not-needed" : "see x03 fresh-ois control");
    }

    /** SO-X02: the OIS exists before the round but the class descriptor is only resolved on the first read. */
    static void headerOnly() throws Exception {
        Class<?> tick = Class.forName("so.Tick");
        byte[] data = writeTwo(newInstance(tick), newInstance(tick));
        // The constructor consumes the stream header (magic + version); the class descriptor is not touched.
        ObjectInputStream in = new ObjectInputStream(new ByteArrayInputStream(data));
        out("object_input_stream.created_before_redefine", true);
        out("class_descriptor_resolved_before_redefine", false);
        out("header.consumed", true);
        preRound(tick);
        round(tick);
        postRound(tick);
        readOne(in, tick, "first");
        readOne(in, tick, "second");
    }

    /**
     * SO-X03 (the key experiment) plus its three controls. The same OIS reads one object - so the per-stream
     * class descriptor and its FieldReflector are resolved and cached in the stream - then the round happens,
     * then the second object of the same class is read (it arrives as a back-reference to that descriptor).
     *
     * <p>Afterwards the same v1 bytes are read once more with a brand new OIS in the same JVM: if that one is
     * clean, the class and the JVM are fine and the corruption lives in the already-resolved stream.</p>
     */
    static void sameOis() throws Exception {
        boolean noUid = "x03-no-uid".equals(mode);
        Class<?> fixture = Class.forName(noUid ? "so.NoUid" : "so.Tick");
        byte[] data = writeTwo(newInstance(fixture), newInstance(fixture));

        ObjectInputStream in = new ObjectInputStream(new ByteArrayInputStream(data));
        out("object_input_stream.created_before_redefine", true);
        out("class_descriptor_resolved_before_redefine", true);
        readOne(in, fixture, "first");
        preRound(fixture);

        if ("x03-irrelevant".equals(mode)) {
            Class<?> decoy = Class.forName("so.Decoy");
            out("round", "raw redefineClasses on an unrelated class");
            redefine(Map.of(decoy, bytesIn("fix2d", decoy)));
            out("irrelevant.decoy_fields", String.valueOf(declaredNames(decoy)));
        } else if (!"x03-no-redefine".equals(mode)) {
            round(fixture);
        } else {
            out("round", "skipped (de-trigger control)");
        }
        postRound(fixture);

        readOne(in, fixture, "second");

        // Control: a fresh OIS over the same v1 bytes, in the same JVM, after the same round.
        ObjectInputStream fresh = new ObjectInputStream(new ByteArrayInputStream(data));
        readOne(fresh, fixture, "fresh");
        out("fresh_ois.same_jvm", "read the same v1 bytes with a brand new stream");
    }

    /** SO-X05: the round happens first, then a v2 instance is serialised and read back (new-version control). */
    static void newData() throws Exception {
        Class<?> tick = Class.forName("so.Tick");
        out("object_input_stream.created_before_redefine", false);
        out("class_descriptor_resolved_before_redefine", false);
        round(tick);
        postRound(tick);

        Object fresh = newInstance(tick);
        out("fresh.shape", String.valueOf(declaredNames(tick)));
        out("fresh.extra", String.valueOf(readField(fresh, "extra")));

        byte[] data = writeTwo(fresh);
        ObjectInputStream in = new ObjectInputStream(new ByteArrayInputStream(data));
        readOne(in, tick, "second");
    }

    // ==================== readings ====================

    static void preRound(Class<?> fixture) {
        out("serialization.serial_version_uid_before", String.valueOf(uid(fixture)));
        out("old_fields", String.join(",", fieldNames(fixture)));
        out("auxiliary.offsets_before", offsets(fixture));
        out("live.declared_fields_before", declaredNames(fixture));
    }

    static void postRound(Class<?> fixture) {
        out("serialization.serial_version_uid_after", String.valueOf(uid(fixture)));
        out("new_fields", String.join(",", fieldNames(fixture)));
        out("auxiliary.osc_fields_after", String.join(",", fieldNames(fixture)));
        out("auxiliary.offsets_after", offsets(fixture));
        out("live.declared_fields_after", declaredNames(fixture));
    }

    /**
     * Reads one object out of {@code in} and reports what came back. A rejection is a reading, not an abort: the
     * caller still wants the fresh-stream control to run in the same JVM.
     */
    static void readOne(ObjectInputStream in, Class<?> fixture, String prefix) throws Exception {
        Object object;
        try {
            object = in.readObject();
        } catch (InvalidClassException e) {
            rejected = true;
            out(prefix + ".result", "InvalidClassException");
            out(prefix + ".exception", e.getClass().getName() + ": " + e.getMessage());
            System.out.println("STREAM-REJECTED " + prefix + " " + e.getClass().getName());
            return;
        } catch (Exception e) {
            out(prefix + ".result", "exception");
            out(prefix + ".exception", e.getClass().getName() + ": " + e.getMessage());
            throw e;
        }
        Object id = readField(object, "id");
        Object tag = readField(object, "tag");
        out(prefix + ".result", "object");
        out(prefix + ".id", String.valueOf(id));
        out(prefix + ".tag", String.valueOf(tag));
        if (declaredNames(fixture).contains("extra")) {
            out(prefix + ".extra", String.valueOf(readField(object, "extra")));
        } else {
            out(prefix + ".extra", "-");
        }
    }

    static final Map<String, String> LAST = new LinkedHashMap<>();

    static String last(String key) {
        return LAST.getOrDefault(key, "");
    }

    // ==================== the two roads ====================

    /** "raw": one bare redefineClasses call. The JBR/JDK reading, with no Remold code involved. */
    static void rawRound(Class<?> fixture) throws Exception {
        out("round", "raw redefineClasses");
        redefine(Map.of(fixture, bytesIn("fix2", fixture)));
        out("round.done", true);
    }

    /**
     * "remold": the production pipeline in the same order TwoPhaseCoordinator uses - diff, InitFix.transform,
     * stage A with the live constructors, InitFix.afterRedefine (the patch), stage C.
     */
    static void remoldRound(Class<?> fixture) throws Exception {
        out("round", "remold two-phase");
        byte[] oldBytes = bytesIn("fix1", fixture);
        byte[] newBytes = bytesIn("fix2", fixture);
        RemoldAgent.bytecodeCache.put(fixture.getName(), newBytes);
        BatchReportScope.begin();
        try {
            ClassDiffUtil.ClassDiff diff = ClassDiffUtil.diff(oldBytes, newBytes);
            InitFix.transform(fixture, newBytes, diff);
            out("plan", String.valueOf(InitFix.getLastReport(fixture)));
            boolean twoPhase = InitFix.requiresTwoPhase(fixture);
            out("twoPhase", twoPhase);
            if (!twoPhase) {
                throw new Inconclusive("the fixture does not require a two-phase round, so no descriptor"
                    + " question can be asked");
            }
            redefine(Map.of(fixture, StageASkeleton.buildWithLiveConstructors(oldBytes, newBytes)));
            out("stageA.done", true);
            InitFix.afterRedefine(fixture);
            out("patch.done", true);
            redefine(Map.of(fixture, newBytes));
            out("stageC.done", true);
        } finally {
            BatchReportScope.discard();
        }
    }

    static void round(Class<?> fixture) throws Exception {
        if ("raw".equals(path)) {
            rawRound(fixture);
        } else {
            remoldRound(fixture);
        }
    }

    static void redefine(Map<Class<?>, byte[]> defs) throws Exception {
        ClassDefinition[] array = new ClassDefinition[defs.size()];
        int i = 0;
        for (Map.Entry<Class<?>, byte[]> e : defs.entrySet()) {
            array[i++] = new ClassDefinition(e.getKey(), e.getValue());
        }
        ProbeAgent.INST.redefineClasses(array);
    }

    // ==================== measurement helpers ====================

    static long uid(Class<?> fixture) {
        try {
            return ObjectStreamClass.lookup(fixture).getSerialVersionUID();
        } catch (RuntimeException | Error e) {
            out("auxiliary.osc_error", e.getClass().getName() + ": " + e.getMessage());
            return 0L;
        }
    }

    /** AUXILIARY: the public ObjectStreamClass field list of the live class. */
    static List<String> fieldNames(Class<?> fixture) {
        List<String> names = new ArrayList<>();
        try {
            for (ObjectStreamField f : ObjectStreamClass.lookup(fixture).getFields()) {
                names.add(f.getName() + ":" + f.getTypeString());
            }
        } catch (RuntimeException | Error e) {
            names.add("unavailable(" + e.getClass().getSimpleName() + ")");
        }
        return names;
    }

    /**
     * AUXILIARY only: instance field offsets, to see whether the round moved the layout under the stream. It is
     * a reflective peek at the VM's layout, so it can never be the sole oracle - the deserialised values are.
     */
    static String offsets(Class<?> fixture) {
        try {
            Object unsafe = unsafe();
            if (unsafe == null) {
                return "unavailable";
            }
            java.lang.reflect.Method offset = unsafe.getClass().getMethod("objectFieldOffset", Field.class);
            List<String> parts = new ArrayList<>();
            for (Field f : fixture.getDeclaredFields()) {
                if (java.lang.reflect.Modifier.isStatic(f.getModifiers())) {
                    continue;
                }
                parts.add(f.getName() + "@" + offset.invoke(unsafe, f));
            }
            return String.join(",", parts);
        } catch (Throwable e) {
            return "unavailable(" + e.getClass().getSimpleName() + ")";
        }
    }

    static Object unsafe() {
        try {
            Class<?> type = Class.forName("sun.misc.Unsafe");
            Field theUnsafe = type.getDeclaredField("theUnsafe");
            theUnsafe.setAccessible(true);
            return theUnsafe.get(null);
        } catch (Throwable e) {
            return null;
        }
    }

    static String declaredNames(Class<?> fixture) {
        List<String> names = new ArrayList<>();
        for (Field f : fixture.getDeclaredFields()) {
            if (java.lang.reflect.Modifier.isStatic(f.getModifiers())) {
                continue;
            }
            names.add(f.getName());
        }
        return String.join(",", names);
    }

    static Object readField(Object target, String name) throws Exception {
        Field field = target.getClass().getDeclaredField(name);
        field.setAccessible(true);
        return field.get(target);
    }

    static Object newInstance(Class<?> fixture) throws Exception {
        return fixture.getDeclaredConstructor().newInstance();
    }

    static byte[] writeTwo(Object... objects) throws Exception {
        ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        try (ObjectOutputStream out = new ObjectOutputStream(buffer)) {
            for (Object o : objects) {
                out.writeObject(o);
            }
        }
        return buffer.toByteArray();
    }

    static byte[] bytesIn(String dir, Class<?> fixture) throws Exception {
        Path p = root.resolve(dir).resolve(fixture.getName().replace('.', '/') + ".class");
        if (!Files.isRegularFile(p)) {
            throw new Inconclusive("missing fixture bytes " + p);
        }
        return Files.readAllBytes(p);
    }

    static void out(String key, Object value) {
        String rendered = String.valueOf(value);
        LAST.put(key, rendered);
        System.out.println("OBS " + mode + "." + path + "." + key + " = " + rendered);
    }

    /** A precondition that could not be met: the reading would prove nothing, so the run is inconclusive. */
    static final class Inconclusive extends RuntimeException {
        Inconclusive(String message) {
            super(message);
        }
    }
}
