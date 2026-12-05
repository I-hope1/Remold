package remold;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.lang.instrument.Instrumentation;
import java.lang.reflect.Proxy;
import java.nio.file.AccessDeniedException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import javax.tools.ToolProvider;

import org.junit.jupiter.api.Test;

/**
 * Risk 43 regression: a reader scan that could not enumerate the whole class root must not conclude "no readers".
 *
 * <p>{@code collectClassFiles} walks each project root. Before the fix a walk that threw (a subtree the process may
 * not enumerate, a file it may not read) was swallowed with a warning, so the reader universe silently lost that
 * subtree while the coverage check still called the scan complete. A field removal with no reader in the truncated
 * universe then reached {@code WAIVE_NO_READERS} - "no readers" because nobody looked, which is the risk-42 shape one
 * layer lower (risk 42 was an empty root set, this is a root that could not be read to the end).</p>
 *
 * <p>The assertion is the business end state: {@code NOT_SCANNED} and a refusal from the layout decision, plus the
 * reverse control that a <b>completed</b> walk with no reader still waives (the fix must not turn a proven empty
 * reader set into a refusal).</p>
 */
class R43EnumCoverageFailClosedTest {

    static final String HOST = "r43e.Victim";
    static final Set<String> BATCH = new LinkedHashSet<>(List.of(HOST));

    /** Compiles one fixture class; local helper because the shared one lives in the default package. */
    private static byte[] compileSource(String dotName, String source) throws IOException {
        Path dir = Files.createTempDirectory("r43e-src");
        Path pkg = dir.resolve(dotName.substring(0, dotName.lastIndexOf('.')).replace('.', '/'));
        Files.createDirectories(pkg);
        Path file = dir.resolve(dotName.replace('.', '/') + ".java");
        Files.writeString(file, source);
        Path out = Files.createTempDirectory("r43e-out");
        int rc = ToolProvider.getSystemJavaCompiler().run(null, null, null,
            "-d", out.toString(), "--release", "11", file.toString());
        if (rc != 0) throw new IllegalStateException("fixture does not compile: " + dotName);
        return Files.readAllBytes(out.resolve(dotName.replace('.', '/') + ".class"));
    }

    private static byte[] victimWithField() throws IOException {
        return compileSource(HOST, "package r43e;\npublic class Victim { int removed; }\n");
    }

    private static byte[] victimWithoutField() throws IOException {
        return compileSource(HOST, "package r43e;\npublic class Victim { }\n");
    }

    private static byte[] foreignClass() throws IOException {
        return compileSource("r43e.Locked", "package r43e;\npublic class Locked { }\n");
    }

    /**
     * The minimum {@code Instrumentation} the scan asks for: without it the scanner cannot enumerate the loaded
     * classes that may carry readers, and coverage would be unprovable for a reason unrelated to this batch.
     */
    static Instrumentation stubInstrumentation() {
        return (Instrumentation) Proxy.newProxyInstance(R43EnumCoverageFailClosedTest.class.getClassLoader(),
            new Class<?>[] {Instrumentation.class}, (proxy, method, args) -> {
                if ("isModifiableClass".equals(method.getName())) return Boolean.TRUE;
                Class<?> rt = method.getReturnType();
                if (rt == boolean.class) return false;
                if (rt == int.class) return 0;
                if (rt == long.class) return 0L;
                return null;
            });
    }

    /** Takes read+execute off a directory: the process may not enumerate it, its parent stays fine. */
    private static void makeUnenumerable(Path dir) throws IOException {
        Files.setPosixFilePermissions(dir, PosixFilePermissions.fromString("---------"));
        try (DirectoryStream<Path> s = Files.newDirectoryStream(dir)) {
            throw new IllegalStateException("this test needs POSIX permission bits to be enforced (run as a"
                + " non-root user): " + dir + " is still enumerable");
        } catch (AccessDeniedException expected) {
            // The scenario is set up: the directory exists and cannot be listed.
        }
    }

    private static void makeEnumerable(Path dir) {
        try {
            Files.setPosixFilePermissions(dir, PosixFilePermissions.fromString("rwx------"));
        } catch (IOException ignored) {
            // Best effort: the caller deletes the tree anyway, and a failed restore shows up as a failing delete.
        }
    }

    private static void deleteTree(Path root) {
        try (var walk = Files.walk(root)) {
            for (Path p : walk.sorted(java.util.Comparator.reverseOrder()).toList()) {
                Files.deleteIfExists(p);
            }
        } catch (IOException ignored) {
            // A leftover temp directory is not an assertion.
        }
    }

    /**
     * The batch's scenario: a class root whose sibling subtree cannot be enumerated. The scan can only see the batch
     * class itself, exactly as if the project had no other class - the two are indistinguishable unless the walk
     * reports that it did not finish.
     */
    @Test
    void unenumerableSubtreeCannotSupportANoReaderVerdict() throws IOException {
        byte[] oldBytes = victimWithField();
        byte[] newBytes = victimWithoutField();
        Path root = Files.createTempDirectory("r43e-root");
        Path pkg = root.resolve("r43e");
        Files.createDirectories(pkg);
        Files.write(pkg.resolve("Victim.class"), newBytes);
        Path locked = root.resolve("locked");
        Files.createDirectories(locked.resolve("r43e"));
        Files.write(locked.resolve("r43e/Locked.class"), foreignClass());
        makeUnenumerable(locked);
        RemoldAgent.recordRuntimeBytecode(HOST, oldBytes);
        Instrumentation previous = RemoldAgent.swapInstrumentationForTest(stubInstrumentation());
        try {
            Map<String, RemoldAgent.RemovedMemberScan> scans =
                RemovedMemberScanner.scan(Map.of(HOST, newBytes), Map.of(HOST, pkg.resolve("Victim.class")));
            RemoldAgent.RemovedMemberScan scan = scans.getOrDefault(HOST, RemoldAgent.RemovedMemberScan.NOT_SCANNED);
            assertFalse(scan.scanned(),
                "a walk that could not enumerate the whole root must not produce a definitive reader scan"
                    + " (before the fix this was scanned=true with no readers, which is risk 43)");
            assertEquals(RemoldAgent.RemovedMemberScan.Coverage.NOT_SCANNED, scan.coverage(),
                "the third state must be reachable: 'did not look everywhere' is not 'nobody reads it'");

            RemoldAgent.LayoutDecision d = RemoldAgent.decideLayout(HOST, oldBytes, newBytes,
                "reject", RemoldAgent.Liveness.LIVE, BATCH, scan);
            assertEquals(RemoldAgent.LayoutAction.REJECT, d.action(),
                "an unprovable reader scan must refuse the hot swap instead of waiving the removal");
            assertTrue(d.reason() != null && d.reason().contains("could not complete"),
                "the refusal must say the scan could not complete, got: " + d.reason());
        } finally {
            makeEnumerable(locked);
            RemoldAgent.swapInstrumentationForTest(previous);
            deleteTree(root);
        }
    }

    /**
     * Reverse control: the same field removal, the same empty reader set, but a root that was walked to the end.
     * The fix must not refuse this - it is the only shape that may claim "no readers".
     */
    @Test
    void completedWalkWithNoReaderStillWaives() throws IOException {
        byte[] oldBytes = victimWithField();
        byte[] newBytes = victimWithoutField();
        Path root = Files.createTempDirectory("r43e-root");
        Path pkg = root.resolve("r43e");
        Files.createDirectories(pkg);
        Files.write(pkg.resolve("Victim.class"), newBytes);
        Path other = root.resolve("other");
        Files.createDirectories(other.resolve("r43e"));
        Files.write(other.resolve("r43e/Locked.class"), foreignClass());
        RemoldAgent.recordRuntimeBytecode(HOST, oldBytes);
        Instrumentation previous = RemoldAgent.swapInstrumentationForTest(stubInstrumentation());
        try {
            Map<String, RemoldAgent.RemovedMemberScan> scans =
                RemovedMemberScanner.scan(Map.of(HOST, newBytes), Map.of(HOST, pkg.resolve("Victim.class")));
            RemoldAgent.RemovedMemberScan scan = scans.getOrDefault(HOST, RemoldAgent.RemovedMemberScan.NOT_SCANNED);
            assertTrue(scan.scanned(), "a complete walk over a readable root is a definitive scan");
            assertEquals(RemoldAgent.RemovedMemberScan.Coverage.SCANNED_NO_READERS, scan.coverage(),
                "no reader in a provably complete universe is the only state that may claim 'no readers'");
            RemoldAgent.LayoutDecision d = RemoldAgent.decideLayout(HOST, oldBytes, newBytes,
                "reject", RemoldAgent.Liveness.LIVE, BATCH, scan);
            assertEquals(RemoldAgent.LayoutAction.WAIVE_NO_READERS, d.action(),
                "the fix must not turn a proven empty reader set into a refusal");
        } finally {
            RemoldAgent.swapInstrumentationForTest(previous);
            deleteTree(root);
        }
    }

    /**
     * The readouts this batch is about: three failure sources that must not be folded into one text. The walk
     * bookkeeping is asserted directly because the reason ends up in a log line, and a log line is not something an
     * assertion can hold - the summary string is the carrier of the distinction.
     */
    @Test
    void threeFailureSourcesStayDistinguishable() throws IOException {
        // (1) a subtree that cannot be enumerated
        Path root = Files.createTempDirectory("r43e-walk");
        Path pkg = root.resolve("r43e");
        Files.createDirectories(pkg);
        Files.write(pkg.resolve("Victim.class"), victimWithoutField());
        Path locked = root.resolve("locked");
        Files.createDirectories(locked);
        Files.write(locked.resolve("Reader.class"), foreignClass());
        makeUnenumerable(locked);
        try {
            RemovedMemberScanner.ClassFileWalk walk = new RemovedMemberScanner.ClassFileWalk();
            RemovedMemberScanner.collectClassFiles(root, new LinkedHashMap<>(), walk);
            assertFalse(walk.complete(), "an unreadable subtree means the walk did not see everything");
            assertTrue(walk.summary().contains("kind=subtree-unreadable"), walk.summary());
            assertTrue(walk.summary().contains(locked.toString()),
                "the readout must name the subtree, otherwise nobody knows what to fix: " + walk.summary());
        } finally {
            makeEnumerable(locked);
            deleteTree(root);
        }

        // (2) a single class file that cannot be read: recoverable next round, so the file name matters
        Path root2 = Files.createTempDirectory("r43e-file");
        Path pkg2 = root2.resolve("r43e");
        Files.createDirectories(pkg2);
        Files.write(pkg2.resolve("Victim.class"), victimWithoutField());
        Path unreadableFile = pkg2.resolve("ReaderA.class");
        Files.write(unreadableFile, foreignClass());
        Files.setPosixFilePermissions(unreadableFile, PosixFilePermissions.fromString("---------"));
        try {
            RemovedMemberScanner.ClassFileWalk walk = new RemovedMemberScanner.ClassFileWalk();
            RemovedMemberScanner.collectClassFiles(root2, new LinkedHashMap<>(), walk);
            assertFalse(walk.complete(), "a class file that was not read means the universe is incomplete");
            assertTrue(walk.summary().contains("kind=file-unreadable"), walk.summary());
            assertTrue(walk.summary().contains("ReaderA.class"),
                "the single-file failure must name the file so the next round knows what to retry: "
                    + walk.summary());
        } finally {
            Files.setPosixFilePermissions(unreadableFile, PosixFilePermissions.fromString("rw-------"));
            deleteTree(root2);
        }

        // (3) a walk aborted mid-way: the enumerated part is truncated and nothing in the result set shows it.
        Path root3 = Files.createTempDirectory("r43e-abort");
        Path pkg3 = root3.resolve("r43e");
        Files.createDirectories(pkg3);
        Files.write(pkg3.resolve("Victim.class"), victimWithoutField());
        Map<String, byte[]> exploding = new LinkedHashMap<>() {
            @Override
            public boolean containsKey(Object key) {
                throw new IllegalStateException("injected failure inside the walk");
            }
        };
        RemovedMemberScanner.ClassFileWalk aborted = new RemovedMemberScanner.ClassFileWalk();
        RemovedMemberScanner.collectClassFiles(root3, exploding, aborted);
        try {
            assertTrue(aborted.aborted(), "an exception escaping the visitor must be recorded as an aborted walk");
            assertFalse(aborted.complete(), "an aborted walk never proves coverage");
            assertTrue(aborted.summary().contains("kind=walk-aborted"), aborted.summary());
            assertTrue(exploding.isEmpty(),
                "the aborted walk left an empty universe - the very set that 'no readers' would have claimed");
        } finally {
            deleteTree(root3);
        }

        // (4) control: the same root, walked to the end, is complete
        Path root4 = Files.createTempDirectory("r43e-clean");
        Path pkg4 = root4.resolve("r43e");
        Files.createDirectories(pkg4);
        Files.write(pkg4.resolve("Victim.class"), victimWithoutField());
        try {
            RemovedMemberScanner.ClassFileWalk clean = new RemovedMemberScanner.ClassFileWalk();
            Map<String, byte[]> into = new LinkedHashMap<>();
            RemovedMemberScanner.collectClassFiles(root4, into, clean);
            assertTrue(clean.complete(), "a readable root must stay complete: " + clean.summary());
            assertTrue(clean.summary().isEmpty(), "a complete walk reports no failures");
            assertTrue(into.containsKey("r43e/Victim"), "the control must have enumerated the class file");
        } finally {
            deleteTree(root4);
        }
    }

    /**
     * The four unprovable-coverage reasons are independent and must stay apart: the new one (an unfinished walk) may
     * not mask the older ones, and the older ones may not be folded into it. {@code null} means provable.
     */
    @Test
    void coverageReasonsStayApartFromEachOther() {
        Path root = Path.of("root");
        RemovedMemberScanner.ClassFileWalk clean = new RemovedMemberScanner.ClassFileWalk();
        RemovedMemberScanner.ClassFileWalk broken = new RemovedMemberScanner.ClassFileWalk();
        broken.subtreeUnreadable(root.resolve("locked"), "java.nio.file.AccessDeniedException");
        String walk = RemovedMemberScanner.coverageReason(false, Set.of(root), Set.of(), Set.of(), broken);
        String noRoots = RemovedMemberScanner.coverageReason(false, Set.of(), Set.of(), Set.of(), broken);
        String unmapped =
            RemovedMemberScanner.coverageReason(false, Set.of(root), Set.of(HOST), Set.of(), broken);
        String missing =
            RemovedMemberScanner.coverageReason(false, Set.of(root), Set.of(), Set.of(HOST), broken);
        String noInstrumentation =
            RemovedMemberScanner.coverageReason(true, Set.of(root), Set.of(), Set.of(), broken);

        assertNull(RemovedMemberScanner.coverageReason(false, Set.of(root), Set.of(), Set.of(), clean),
            "a complete walk over a known root with no other gap is provable coverage");
        assertTrue(walk.contains("did not complete"), walk);
        assertTrue(noRoots.contains("no project class root"),
            "an empty root set keeps its own reason instead of being masked by the unfinished walk: " + noRoots);
        assertTrue(unmapped.contains("no file on disk"), unmapped);
        assertTrue(missing.contains("missing from the reader universe"), missing);
        assertTrue(noInstrumentation.contains("instrumentation is not installed"), noInstrumentation);
        assertEquals(5, Set.of(walk, noRoots, unmapped, missing, noInstrumentation).size(),
            "each unprovable-coverage reason must be its own text");
    }
}
