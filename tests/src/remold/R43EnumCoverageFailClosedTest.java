package remold;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.lang.instrument.Instrumentation;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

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
 * reader set into a refusal). This class deliberately touches nothing but the pre-existing product API, so it
 * compiles - and fails on its assertions - against the unfixed product.</p>
 */
class R43EnumCoverageFailClosedTest {

    /**
     * The batch's scenario: a class root whose sibling subtree cannot be enumerated. The scan can only see the batch
     * class itself, exactly as if the project had no other class - the two are indistinguishable unless the walk
     * reports that it did not finish.
     */
    @Test
    void unenumerableSubtreeCannotSupportANoReaderVerdict() throws IOException {
        byte[] oldBytes = R43Fixtures.victimWithField();
        byte[] newBytes = R43Fixtures.victimWithoutField();
        Path root = Files.createTempDirectory("r43e-root");
        Path pkg = root.resolve("r43e");
        Files.createDirectories(pkg);
        Files.write(pkg.resolve("Victim.class"), newBytes);
        Path locked = root.resolve("locked");
        Files.createDirectories(locked.resolve("r43e"));
        Files.write(locked.resolve("r43e/Locked.class"), R43Fixtures.foreignClass());
        R43Fixtures.makeUnenumerable(locked);
        RemoldAgent.recordRuntimeBytecode(R43Fixtures.HOST, oldBytes);
        Instrumentation previous = RemoldAgent.swapInstrumentationForTest(R43Fixtures.stubInstrumentation());
        try {
            Map<String, RemoldAgent.RemovedMemberScan> scans = RemovedMemberScanner.scan(Map.of(R43Fixtures.HOST, newBytes),
                Map.of(R43Fixtures.HOST, pkg.resolve("Victim.class")));
            RemoldAgent.RemovedMemberScan scan =
                scans.getOrDefault(R43Fixtures.HOST, RemoldAgent.RemovedMemberScan.NOT_SCANNED);
            assertFalse(scan.scanned(),
                "a walk that could not enumerate the whole root must not produce a definitive reader scan"
                    + " (before the fix this was scanned=true with no readers, which is risk 43)");
            assertEquals(RemoldAgent.RemovedMemberScan.Coverage.NOT_SCANNED, scan.coverage(),
                "the third state must be reachable: 'did not look everywhere' is not 'nobody reads it'");

            RemoldAgent.LayoutDecision d = RemoldAgent.decideLayout(R43Fixtures.HOST, oldBytes, newBytes,
                "reject", RemoldAgent.Liveness.LIVE, R43Fixtures.BATCH, scan);
            assertEquals(RemoldAgent.LayoutAction.REJECT, d.action(),
                "an unprovable reader scan must refuse the hot swap instead of waiving the removal");
            assertTrue(d.reason() != null && d.reason().contains("could not complete"),
                "the refusal must say the scan could not complete, got: " + d.reason());
        } finally {
            R43Fixtures.makeEnumerable(locked);
            RemoldAgent.swapInstrumentationForTest(previous);
            R43Fixtures.deleteTree(root);
        }
    }

    /**
     * Reverse control: the same field removal, the same empty reader set, but a root that was walked to the end.
     * The fix must not refuse this - it is the only shape that may claim "no readers".
     */
    @Test
    void completedWalkWithNoReaderStillWaives() throws IOException {
        byte[] oldBytes = R43Fixtures.victimWithField();
        byte[] newBytes = R43Fixtures.victimWithoutField();
        Path root = Files.createTempDirectory("r43e-root");
        Path pkg = root.resolve("r43e");
        Files.createDirectories(pkg);
        Files.write(pkg.resolve("Victim.class"), newBytes);
        Path other = root.resolve("other");
        Files.createDirectories(other.resolve("r43e"));
        Files.write(other.resolve("r43e/Locked.class"), R43Fixtures.foreignClass());
        RemoldAgent.recordRuntimeBytecode(R43Fixtures.HOST, oldBytes);
        Instrumentation previous = RemoldAgent.swapInstrumentationForTest(R43Fixtures.stubInstrumentation());
        try {
            Map<String, RemoldAgent.RemovedMemberScan> scans = RemovedMemberScanner.scan(Map.of(R43Fixtures.HOST, newBytes),
                Map.of(R43Fixtures.HOST, pkg.resolve("Victim.class")));
            RemoldAgent.RemovedMemberScan scan =
                scans.getOrDefault(R43Fixtures.HOST, RemoldAgent.RemovedMemberScan.NOT_SCANNED);
            assertTrue(scan.scanned(), "a complete walk over a readable root is a definitive scan");
            assertEquals(RemoldAgent.RemovedMemberScan.Coverage.SCANNED_NO_READERS, scan.coverage(),
                "no reader in a provably complete universe is the only state that may claim 'no readers'");
            RemoldAgent.LayoutDecision d = RemoldAgent.decideLayout(R43Fixtures.HOST, oldBytes, newBytes,
                "reject", RemoldAgent.Liveness.LIVE, R43Fixtures.BATCH, scan);
            assertEquals(RemoldAgent.LayoutAction.WAIVE_NO_READERS, d.action(),
                "the fix must not turn a proven empty reader set into a refusal");
        } finally {
            RemoldAgent.swapInstrumentationForTest(previous);
            R43Fixtures.deleteTree(root);
        }
    }
}
