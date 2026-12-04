package remold;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.lang.instrument.Instrumentation;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import javax.tools.ToolProvider;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Risk 42, batch R3: the gaps R1 left open, closed with assertions on behaviour rather than on prose.
 *
 * <p>Every assertion here is paired. A gate that refuses everything is not a fix, and a gate that never refuses
 * proves nothing, so the same fixture is driven through both coverage shapes and the two outcomes are asserted in
 * the same test:</p>
 * <ol>
 *   <li>a reader that really exists, with the root that contains it: refuse <b>because of that reader</b>;</li>
 *   <li>the same bytes with no root: refuse <b>because coverage is unprovable</b> (risk 42's actual shape — this
 *       once returned {@code WAIVE_NO_READERS});</li>
 *   <li>a provably complete universe with no reader at all: still {@code WAIVE_NO_READERS}.</li>
 * </ol>
 *
 * <p>The remaining cases pin the individual provability conditions (no disk landing point for a class that lost a
 * member, same-size-but-different-set, a scan that throws) so that a mutation that removes any one of them lands on
 * a failing line instead of passing quietly.</p>
 */
class R42CoverageGapTest {

    static final String HOST = "r42g.Victim";
    static final String READER = "r42g.Bystander";
    static final Set<String> BATCH = new LinkedHashSet<>(List.of(HOST));

    // ------------------------------------------------------------------ fixtures

    private static byte[] compile(String dotName, String source) throws IOException {
        Path dir = Files.createTempDirectory("r42g-src");
        Path pkg = dir.resolve(dotName.substring(0, dotName.lastIndexOf('.')).replace('.', '/'));
        Files.createDirectories(pkg);
        Path file = dir.resolve(dotName.replace('.', '/') + ".java");
        Files.writeString(file, source);
        Path out = Files.createTempDirectory("r42g-out");
        int rc = ToolProvider.getSystemJavaCompiler().run(null, null, null,
            "-d", out.toString(), "--release", "11", "-classpath", out.toString(), file.toString());
        if (rc != 0) throw new IllegalStateException("fixture does not compile: " + dotName);
        return Files.readAllBytes(out.resolve(dotName.replace('.', '/') + ".class"));
    }

    /** v1 keeps the field the reader reads. */
    private static byte[] hostWithField() throws IOException {
        return compile(HOST, "package r42g;\npublic class Victim { public int gone = 7; }\n");
    }

    /** v2 deletes it: the reader's Fieldref now dangles. */
    private static byte[] hostWithoutField() throws IOException {
        return compile(HOST, "package r42g;\npublic class Victim { }\n");
    }

    /** A real out-of-batch reader, compiled against v1 so its constant pool holds the removed Fieldref. */
    private static byte[] readerBytes(byte[] hostV1) throws IOException {
        Path dir = Files.createTempDirectory("r42g-reader-src");
        Path pkg = dir.resolve("r42g");
        Files.createDirectories(pkg);
        Files.writeString(pkg.resolve("Bystander.java"),
            "package r42g;\npublic class Bystander { public static int read(Victim v) { return v.gone; } }\n");
        Path hostDir = Files.createTempDirectory("r42g-reader-cp");
        Path hostPkg = hostDir.resolve("r42g");
        Files.createDirectories(hostPkg);
        Files.write(hostPkg.resolve("Victim.class"), hostV1);
        Path out = Files.createTempDirectory("r42g-reader-out");
        int rc = ToolProvider.getSystemJavaCompiler().run(null, null, null,
            "-d", out.toString(), "--release", "11", "-classpath", hostDir.toString(),
            pkg.resolve("Bystander.java").toString());
        if (rc != 0) throw new IllegalStateException("reader fixture does not compile");
        return Files.readAllBytes(out.resolve("r42g/Bystander.class"));
    }

    /**
     * Project root that holds the batch class (and, in the positive case, the reader next to it).
     * The layout mirrors a build output directory: {@code <root>/r42g/Victim.class}.
     */
    private static Path buildRoot(byte[] hostBytes, byte[] readerBytes) throws IOException {
        Path root = Files.createTempDirectory("r42g-root");
        Path pkg = root.resolve("r42g");
        Files.createDirectories(pkg);
        Files.write(pkg.resolve("Victim.class"), hostBytes);
        if (readerBytes != null) Files.write(pkg.resolve("Bystander.class"), readerBytes);
        return root;
    }

    /** Minimal instrumentation: without it the scanner treats coverage as unprovable by design. */
    private static final class Instrumented implements AutoCloseable {
        private final Instrumentation previous;

        Instrumented() {
            this.previous = RemoldAgent.swapInstrumentationForTest((Instrumentation) Proxy.newProxyInstance(
                R42CoverageGapTest.class.getClassLoader(), new Class<?>[] {Instrumentation.class},
                (proxy, method, args) -> {
                    if ("isModifiableClass".equals(method.getName())) return Boolean.TRUE;
                    Class<?> rt = method.getReturnType();
                    if (rt == boolean.class) return false;
                    if (rt == int.class) return 0;
                    if (rt == long.class) return 0L;
                    return null;
                }));
        }

        /** Non-blank so the assertions cannot pass because instrumentation was silently absent. */
        void assertReallyInstalled() {
            assertTrue(RemoldAgent.getInstrumentation() != null,
                "precondition: the scanner must see instrumentation, otherwise every case is unprovable"
                    + " and the positive assertions below would pass for the wrong reason");
        }

        @Override public void close() {
            RemoldAgent.swapInstrumentationForTest(this.previous);
        }
    }

    private static RemoldAgent.RemovedMemberScan scan(byte[] oldBytes, byte[] newBytes, Map<String, Path> classToPath) {
        RemoldAgent.recordRuntimeBytecode(HOST, oldBytes);
        Map<String, RemoldAgent.RemovedMemberScan> scans =
            RemovedMemberScanner.scan(Map.of(HOST, newBytes), classToPath);
        return scans.getOrDefault(HOST, RemoldAgent.RemovedMemberScan.NOT_SCANNED);
    }

    // ------------------------------------------------------------------ the paired gate assertion

    /**
     * The pair that pins risk 42 to behaviour: same fixture, same bytes, only the root set differs.
     *
     * <p>The positive half must refuse <b>because a reader was found</b>; the negative half must refuse
     * <b>because the coverage cannot be proven</b>. Before the fix the negative half waived the removal — that is
     * the silent under-report this whole campaign is about.</p>
     */
    @Test
    void readerRootFoundVersusNoRootStillRefusesBothWays() throws IOException {
        byte[] v1 = hostWithField();
        byte[] v2 = hostWithoutField();
        byte[] reader = readerBytes(v1);

        try (Instrumented ignored = new Instrumented()) {
            ignored.assertReallyInstalled();

            // (a) the root that contains the reader: refuse because the reader is really there.
            Path rootWithReader = buildRoot(v2, reader);
            RemoldAgent.RemovedMemberScan withReader = scan(v1, v2, Map.of(HOST, rootWithReader.resolve("r42g/Victim.class")));
            assertEquals(RemoldAgent.RemovedMemberScan.Coverage.SCANNED_WITH_READERS, withReader.coverage(),
                "a reader on disk under the batch class's own root must be found, not waved through");
            assertTrue(withReader.readers().contains(READER),
                "the verdict must name the reader it found, got: " + withReader.readers());
            RemoldAgent.LayoutDecision withReaderDecision = RemoldAgent.decideLayout(
                HOST, v1, v2, "reject", RemoldAgent.Liveness.NONE, BATCH, withReader);
            assertEquals(RemoldAgent.LayoutAction.REJECT, withReaderDecision.action(),
                "a found reader must reject the removal even with no live instance (the risk is later reads)");

            // (b) the same bytes, no root at all: the reader is invisible, and that must not read as "no readers".
            RemoldAgent.RemovedMemberScan noRoot = scan(v1, v2, Map.of());
            assertEquals(RemoldAgent.RemovedMemberScan.Coverage.NOT_SCANNED, noRoot.coverage(),
                "with no project root the reader universe is the batch alone, so the scan cannot be definitive"
                    + " (before risk 42 was fixed this was SCANNED_NO_READERS and the removal was waived)");
            RemoldAgent.LayoutDecision noRootDecision = RemoldAgent.decideLayout(
                HOST, v1, v2, "reject", RemoldAgent.Liveness.NONE, BATCH, noRoot);
            assertEquals(RemoldAgent.LayoutAction.REJECT, noRootDecision.action(),
                "an unprovable scan must refuse instead of waiving; refusing here is the whole point of the fix");
            assertTrue(noRootDecision.reason() != null && noRootDecision.reason().contains("could not complete"),
                "the refusal must say the scan could not complete, got: " + noRootDecision.reason());
        }
    }

    /**
     * The counterpart nobody should skip: provable coverage with no reader must still waive. Without this line a
     * "refuse everything" regression looks exactly like a fix.
     */
    @Test
    void provableCoverageWithNoReaderStillWaives() throws IOException {
        byte[] v1 = hostWithField();
        byte[] v2 = hostWithoutField();

        try (Instrumented ignored = new Instrumented()) {
            ignored.assertReallyInstalled();
            Path root = buildRoot(v2, null);
            RemoldAgent.RemovedMemberScan scan = scan(v1, v2, Map.of(HOST, root.resolve("r42g/Victim.class")));

            assertEquals(RemoldAgent.RemovedMemberScan.Coverage.SCANNED_NO_READERS, scan.coverage(),
                "a provably complete universe with no hit is the only state allowed to claim 'no readers'");
            RemoldAgent.LayoutDecision decision = RemoldAgent.decideLayout(
                HOST, v1, v2, "reject", RemoldAgent.Liveness.LIVE, BATCH, scan);
            assertEquals(RemoldAgent.LayoutAction.WAIVE_NO_READERS, decision.action(),
                "the fix must not turn a proven empty reader set into a refusal");
        }
    }

    // ------------------------------------------------------------------ the individual provability conditions

    /**
     * A batch class that lost a member but has no file on disk: the roots its readers live in are unknown, so the
     * scan is unprovable even though other roots were derived.
     */
    @Test
    void classWithoutDiskLandingPointMakesCoverageUnprovable() throws IOException {
        byte[] v1 = hostWithField();
        byte[] v2 = hostWithoutField();

        try (Instrumented ignored = new Instrumented()) {
            ignored.assertReallyInstalled();
            // A root exists, but it belongs to a different class: the batch class itself has no landing point.
            Path otherRoot = buildRoot(v2, null);
            Map<String, Path> classToPath = Map.of("r42g.SomewhereElse", otherRoot.resolve("r42g/Victim.class"));
            RemoldAgent.RemovedMemberScan scan = scan(v1, v2, classToPath);

            assertEquals(RemoldAgent.RemovedMemberScan.Coverage.NOT_SCANNED, scan.coverage(),
                "a class with removed members and no file on disk leaves its readers' roots unknown, so the"
                    + " scan must stay unprovable even though a root was derived for another class");
            assertEquals(RemoldAgent.LayoutAction.REJECT, RemoldAgent.decideLayout(
                HOST, v1, v2, "reject", RemoldAgent.Liveness.LIVE, BATCH, scan).action(),
                "unprovable coverage must refuse");
        }
    }

    /**
     * A landing point exists, but it is too shallow for the class's own package depth, so no root can be derived.
     *
     * <p>This is the only shape where the "no roots" guard fires <b>alone</b>: every other empty-root input also has
     * its removed classes unmapped, so the sibling condition catches it first and the two guards look interchangeable.
     * A mutation that deletes the root-set guard survives against those inputs — here it cannot.</p>
     */
    @Test
    void landingPointTooShallowForThePackageDepthLeavesNoRoot() throws Exception {
        byte[] v1 = hostWithField();
        byte[] v2 = hostWithoutField();
        String deepName = "r42g.deep.more.Victim";

        try (Instrumented ignored = new Instrumented()) {
            ignored.assertReallyInstalled();
            // A single-segment relative path has no parent at all, so a four-segment class name cannot be resolved
            // back to a root even though the mapping itself is present.
            Path shallow = Path.of("Victim.class");
            assertEquals(Set.of(), projectClassRoots(Map.of(deepName, shallow)),
                "precondition: this landing point cannot produce a root");

            RemoldAgent.recordRuntimeBytecode(deepName, v1);
            RemoldAgent.RemovedMemberScan scan = RemovedMemberScanner
                .scan(Map.of(deepName, v2), Map.of(deepName, shallow))
                .getOrDefault(deepName, RemoldAgent.RemovedMemberScan.NOT_SCANNED);

            assertEquals(RemoldAgent.RemovedMemberScan.Coverage.NOT_SCANNED, scan.coverage(),
                "a landing point that yields no root still leaves the reader universe empty, so the scan must stay"
                    + " unprovable even though the class itself is mapped");
            assertEquals(RemoldAgent.LayoutAction.REJECT, RemoldAgent.decideLayout(
                deepName, v1, v2, "reject", RemoldAgent.Liveness.NONE, Set.of(deepName), scan).action(),
                "unprovable coverage must refuse");
        }
    }

    /**
     * Same <b>number</b> of mappings, different <b>set</b>. A size comparison cannot tell these apart, which is why
     * the provability conditions are set differences and why this case must stay red if anyone reintroduces one.
     */
    @Test
    void sameSizeButDifferentMappingSetIsNotCompleteness() throws IOException {
        byte[] v1 = hostWithField();
        byte[] v2 = hostWithoutField();

        try (Instrumented ignored = new Instrumented()) {
            ignored.assertReallyInstalled();
            Path root = buildRoot(v2, null);
            // Size 2 == the batch size, but the batch class is not one of the two entries.
            Map<String, Path> classToPath = Map.of(
                "r42g.Other1", root.resolve("r42g/Victim.class"),
                "r42g.Other2", root.resolve("r42g/Victim.class"));
            assertEquals(2, classToPath.size(), "precondition: the mapping has the same size as the batch set");
            RemoldAgent.RemovedMemberScan scan = scan(v1, v2, classToPath);

            assertEquals(RemoldAgent.RemovedMemberScan.Coverage.NOT_SCANNED, scan.coverage(),
                "equal counts are not equal sets: the batch class still has no landing point, so coverage is"
                    + " unprovable and a size-based shortcut would wrongly call this complete");
        }
    }

    /** A reader universe that cannot be parsed is a failed scan, and a failed scan is never "no readers". */
    @Test
    void failedScanIsNotFoldedIntoNoReaders() throws IOException {
        byte[] v1 = hostWithField();
        byte[] v2 = hostWithoutField();

        try (Instrumented ignored = new Instrumented()) {
            ignored.assertReallyInstalled();
            Path root = buildRoot(v2, null);
            // A file that ends in .class but is not a class file: the reader engine throws while parsing it.
            Files.write(root.resolve("r42g/Broken.class"), new byte[] {(byte) 0xCA, (byte) 0xFE, (byte) 0xBA, (byte) 0xBE});
            RemoldAgent.RemovedMemberScan scan = scan(v1, v2, Map.of(HOST, root.resolve("r42g/Victim.class")));

            assertEquals(RemoldAgent.RemovedMemberScan.Coverage.NOT_SCANNED, scan.coverage(),
                "the engine threw on a reader it could not parse, so nothing may be claimed about readers");
            RemoldAgent.LayoutDecision decision = RemoldAgent.decideLayout(
                HOST, v1, v2, "reject", RemoldAgent.Liveness.NONE, BATCH, scan);
            assertEquals(RemoldAgent.LayoutAction.REJECT, decision.action(), "a failed scan must refuse");
            assertTrue(decision.reason() != null && decision.reason().contains("could not complete"),
                "the refusal must name the incomplete scan, got: " + decision.reason());
        }
    }

    // ------------------------------------------------------------------ root-set derivation (R1's third gap)

    /**
     * {@code projectClassRoots} is the only place the reader universe's roots come from, and R1 measured that no test
     * calls {@code scan} with a non-empty {@code classToPath} — so this derivation had no assertion at all.
     */
    @Test
    void rootSetIsDerivedByStrippingThePackageDepth(@TempDir Path tmp) throws Exception {
        Path classFile = tmp.resolve("build/classes/java/main/r42g/deep/Victim.class");
        Files.createDirectories(classFile.getParent());
        Files.write(classFile, new byte[] {0});

        Set<Path> roots = projectClassRoots(Map.of("r42g.deep.Victim", classFile));
        assertEquals(Set.of(tmp.resolve("build/classes/java/main").toAbsolutePath().normalize()), roots,
            "the root must be the class file's path minus one segment per package component");

        assertEquals(Set.of(), projectClassRoots(Map.of()), "an empty mapping has no roots");
        Map<String, Path> nullOnly = new java.util.HashMap<>();
        nullOnly.put("r42g.NoFile", null);
        assertEquals(Set.of(), projectClassRoots(nullOnly),
            "a null landing point contributes no root at all");
        Map<String, Path> mixed = new java.util.HashMap<>();
        mixed.put("r42g.deep.Victim", classFile);
        mixed.put("r42g.NoFile", null);
        assertEquals(1, projectClassRoots(mixed).size(),
            "a null landing point must not add a root next to a real one");

        // Two classes in the same output directory collapse to one root; two output directories give two.
        Path other = tmp.resolve("build/classes/java/main/r42g/Other.class");
        Files.write(other, new byte[] {0});
        assertEquals(1, projectClassRoots(Map.of("r42g.deep.Victim", classFile, "r42g.Other", other)).size(),
            "classes sharing an output directory must share one root");
        Path second = tmp.resolve("other-module/r42g/Other.class");
        Files.createDirectories(second.getParent());
        Files.write(second, new byte[] {0});
        assertEquals(2, projectClassRoots(Map.of("r42g.deep.Victim", classFile, "r42g.Other", second)).size(),
            "two output directories give two roots");
    }

    /**
     * The mechanism behind "no roots ⇒ the universe holds only the batch": with an empty root set nothing is a
     * project class, so no loaded class can ever enter the reader universe.
     */
    @Test
    void emptyRootSetMakesEveryLoadedClassNonProject() throws Exception {
        assertFalse(isProjectClass(R42CoverageGapTest.class, Set.of()),
            "with no roots, no loaded class may be treated as a project class — that is what shrinks the universe"
                + " to the batch and made risk 42's dangling=0 possible");
        assertTrue(isProjectClass(R42CoverageGapTest.class, Set.of(testClassRoot())),
            "control: with its own output root it is a project class, so the assertion above is not vacuous");
    }

    private static Path testClassRoot() throws Exception {
        return Path.of(R42CoverageGapTest.class.getProtectionDomain().getCodeSource().getLocation().toURI())
            .toAbsolutePath().normalize();
    }

    // ------------------------------------------------------------------ reflection onto the private helpers

    @SuppressWarnings("unchecked")
    private static Set<Path> projectClassRoots(Map<String, Path> classToPath) throws Exception {
        Method m = RemovedMemberScanner.class.getDeclaredMethod("projectClassRoots", Map.class);
        m.setAccessible(true);
        return new LinkedHashSet<>((Set<Path>) m.invoke(null, classToPath));
    }

    private static boolean isProjectClass(Class<?> type, Set<Path> roots) throws Exception {
        Method m = RemovedMemberScanner.class.getDeclaredMethod("isProjectClass", Class.class, Set.class);
        m.setAccessible(true);
        return (Boolean) m.invoke(null, type, roots);
    }
}
