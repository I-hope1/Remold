package remold;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.Test;

/**
 * Risk 43, second half: the walk must report <em>which</em> failure kept the reader universe incomplete.
 *
 * <p>Three failure sources are not equally recoverable - a subtree that cannot be enumerated is usually persistent,
 * a single unreadable file may come back next round, and a walk that throws mid-way leaves a truncated enumeration
 * that looks exactly like an empty one. Disposition is the same (fail-closed), but folding them into one text would
 * be the same defect one layer up: "did not look" and "looked and found nothing" must stay distinguishable.</p>
 *
 * <p>This class needs the walk bookkeeping itself, so it does not compile against the unfixed product; the red
 * baseline is covered by {@link R43EnumCoverageFailClosedTest}, which uses only the pre-existing API.</p>
 */
class R43EnumCoverageWalkTest {

    @Test
    void subtreeThatCannotBeEnumeratedIsNamed() throws IOException {
        Path root = Files.createTempDirectory("r43e-walk");
        Path pkg = root.resolve("r43e");
        Files.createDirectories(pkg);
        Files.write(pkg.resolve("Victim.class"), R43Fixtures.victimWithoutField());
        Path locked = root.resolve("locked");
        Files.createDirectories(locked);
        Files.write(locked.resolve("Reader.class"), R43Fixtures.foreignClass());
        R43Fixtures.makeUnenumerable(locked);
        try {
            RemovedMemberScanner.ClassFileWalk walk = new RemovedMemberScanner.ClassFileWalk();
            RemovedMemberScanner.collectClassFiles(root, new LinkedHashMap<>(), walk);
            assertFalse(walk.complete(), "an unreadable subtree means the walk did not see everything");
            assertTrue(walk.summary().contains("kind=subtree-unreadable"), walk.summary());
            assertTrue(walk.summary().contains(locked.toString()),
                "the readout must name the subtree, otherwise nobody knows what to fix: " + walk.summary());
        } finally {
            R43Fixtures.makeEnumerable(locked);
            R43Fixtures.deleteTree(root);
        }
    }

    @Test
    void singleUnreadableFileIsNamedByRelativePath() throws IOException {
        Path root = Files.createTempDirectory("r43e-file");
        Path pkg = root.resolve("r43e");
        Files.createDirectories(pkg);
        Files.write(pkg.resolve("Victim.class"), R43Fixtures.victimWithoutField());
        Path unreadableFile = pkg.resolve("ReaderA.class");
        Files.write(unreadableFile, R43Fixtures.foreignClass());
        Files.setPosixFilePermissions(unreadableFile, PosixFilePermissions.fromString("---------"));
        try {
            RemovedMemberScanner.ClassFileWalk walk = new RemovedMemberScanner.ClassFileWalk();
            RemovedMemberScanner.collectClassFiles(root, new LinkedHashMap<>(), walk);
            assertFalse(walk.complete(), "a class file that was not read means the universe is incomplete");
            assertTrue(walk.summary().contains("kind=file-unreadable"), walk.summary());
            assertTrue(walk.summary().contains("ReaderA.class"),
                "the single-file failure must name the file so the next round knows what to retry: "
                    + walk.summary());
        } finally {
            Files.setPosixFilePermissions(unreadableFile, PosixFilePermissions.fromString("rw-------"));
            R43Fixtures.deleteTree(root);
        }
    }

    @Test
    void abortedWalkIsNotInferredFromAnEmptyResultSet() throws IOException {
        Path root = Files.createTempDirectory("r43e-abort");
        Path pkg = root.resolve("r43e");
        Files.createDirectories(pkg);
        Files.write(pkg.resolve("Victim.class"), R43Fixtures.victimWithoutField());
        Map<String, byte[]> exploding = new LinkedHashMap<>() {
            @Override
            public boolean containsKey(Object key) {
                throw new IllegalStateException("injected failure inside the walk");
            }
        };
        RemovedMemberScanner.ClassFileWalk aborted = new RemovedMemberScanner.ClassFileWalk();
        try {
            RemovedMemberScanner.collectClassFiles(root, exploding, aborted);
            assertTrue(aborted.aborted(), "an exception escaping the visitor must be recorded as an aborted walk");
            assertFalse(aborted.complete(), "an aborted walk never proves coverage");
            assertTrue(aborted.summary().contains("kind=walk-aborted"), aborted.summary());
            assertTrue(exploding.isEmpty(),
                "the aborted walk left an empty universe - the very set that 'no readers' would have claimed");
        } finally {
            R43Fixtures.deleteTree(root);
        }
    }

    @Test
    void completedWalkOverAReadableRootIsComplete() throws IOException {
        Path root = Files.createTempDirectory("r43e-clean");
        Path pkg = root.resolve("r43e");
        Files.createDirectories(pkg);
        Files.write(pkg.resolve("Victim.class"), R43Fixtures.victimWithoutField());
        try {
            RemovedMemberScanner.ClassFileWalk clean = new RemovedMemberScanner.ClassFileWalk();
            Map<String, byte[]> into = new LinkedHashMap<>();
            RemovedMemberScanner.collectClassFiles(root, into, clean);
            assertTrue(clean.complete(), "a readable root must stay complete: " + clean.summary());
            assertTrue(clean.summary().isEmpty(), "a complete walk reports no failures");
            assertTrue(into.containsKey("r43e/Victim"), "the control must have enumerated the class file");
        } finally {
            R43Fixtures.deleteTree(root);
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
            RemovedMemberScanner.coverageReason(false, Set.of(root), Set.of(R43Fixtures.HOST), Set.of(), broken);
        String missing =
            RemovedMemberScanner.coverageReason(false, Set.of(root), Set.of(), Set.of(R43Fixtures.HOST), broken);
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
