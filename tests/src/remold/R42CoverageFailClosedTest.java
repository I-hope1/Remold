package remold;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;

import javax.tools.ToolProvider;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.Test;

/**
 * Risk 42 regression: a scan that could not see the readers must not report a definitive "no readers".
 *
 * <p>Before the fix, {@code scan(..., classToPath = empty)} produced {@code scanned == true} with an empty reader
 * list: {@code isConclusiveFor} holds trivially when the universe is the batch itself, so the caller's "never accept
 * an incomplete scan" guard could not fire. These assertions fail on that state and pass once the coverage has to be
 * provable before a verdict becomes definitive.</p>
 *
 * <p>Asserted at the two ends that matter: the verdict object, and the layout decision that consumes it.</p>
 */
class R42CoverageFailClosedTest {

    static final String HOST = "r42c.Victim";
    static final Set<String> BATCH = new LinkedHashSet<>(List.of(HOST));

    /** Compiles one fixture class. Local helper: the shared one lives in the default package, unreachable from here. */
    private static byte[] compileSource(String dotName, String source) throws IOException {
        Path dir = Files.createTempDirectory("r42c-src");
        Path pkg = dir.resolve(dotName.substring(0, dotName.lastIndexOf('.')).replace('.', '/'));
        Files.createDirectories(pkg);
        Path file = dir.resolve(dotName.replace('.', '/') + ".java");
        Files.writeString(file, source);
        Path out = Files.createTempDirectory("r42c-out");
        int rc = ToolProvider.getSystemJavaCompiler().run(null, null, null,
            "-d", out.toString(), "--release", "11", file.toString());
        if (rc != 0) throw new IllegalStateException("fixture does not compile: " + dotName);
        return Files.readAllBytes(out.resolve(dotName.replace('.', '/') + ".class"));
    }

    private static byte[] withMethod() throws IOException {
        return compileSource(HOST, "package r42c;\npublic class Victim { void gone() { } }\n");
    }

    private static byte[] withoutMethod() throws IOException {
        return compileSource(HOST, "package r42c;\npublic class Victim { }\n");
    }

    /** A batch class whose removal is real, with no project root to enumerate readers from. */
    private static RemoldAgent.RemovedMemberScan scanWithoutRoots(byte[] oldBytes, byte[] newBytes) {
        RemoldAgent.recordRuntimeBytecode(HOST, oldBytes);
        Map<String, RemoldAgent.RemovedMemberScan> scans =
            RemovedMemberScanner.scan(Map.of(HOST, newBytes), Map.of());
        return scans.getOrDefault(HOST, RemoldAgent.RemovedMemberScan.NOT_SCANNED);
    }

    @Test
    void emptyRootSetCannotProduceADefinitiveNoReaderVerdict() throws IOException {
        RemoldAgent.RemovedMemberScan scan = scanWithoutRoots(withMethod(), withoutMethod());
        assertFalse(scan.scanned(),
            "with no project root the reader universe holds only the batch class, so the scan must not be definitive"
                + " (before the fix this was scanned=true, which is exactly risk 42)");
        assertEquals(RemoldAgent.RemovedMemberScan.Coverage.NOT_SCANNED, scan.coverage(),
            "the third state must be reachable and must not collapse into 'no readers'");
    }

    @Test
    void layoutDecisionRefusesInsteadOfWaivingWhenCoverageIsUnprovable() throws IOException {
        RemoldAgent.RemovedMemberScan scan = scanWithoutRoots(withMethod(), withoutMethod());
        RemoldAgent.LayoutDecision d = RemoldAgent.decideLayout(HOST, withMethod(), withoutMethod(),
            "reject", RemoldAgent.Liveness.LIVE, BATCH, scan);
        assertEquals(RemoldAgent.LayoutAction.REJECT, d.action(),
            "an unprovable reader scan must refuse the hot swap, not waive it (liveness answers a different"
                + " question: whether an instance exists now, not whether stale code will read it later)");
        assertTrue(d.reason() != null && d.reason().contains("could not complete"),
            "the refusal must say the scan could not complete, got: " + d.reason());
    }

    /**
     * Control: when the coverage can be proven, a removed field with no reader is still waived (no blanket refusal).
     * Field removal is the shape that reaches {@code WAIVE_NO_READERS}; a method removal goes through a different
     * branch and is covered by the two assertions above.
     */
    @Test
    void provableCoverageStillAllowsTheNoReaderPath() throws IOException {
        Path root = Files.createTempDirectory("r42c-root");
        Path pkg = root.resolve("r42c");
        Files.createDirectories(pkg);
        byte[] oldBytes = compileSource(HOST, "package r42c;\npublic class Victim { int a; }\n");
        byte[] newBytes = compileSource(HOST, "package r42c;\npublic class Victim { }\n");
        Files.write(pkg.resolve("Victim.class"), newBytes);
        RemoldAgent.recordRuntimeBytecode(HOST, oldBytes);

        // A plain JVM has no agent, and without instrumentation the scanner cannot enumerate the loaded classes
        // that may carry readers - so coverage is unprovable by definition here. Install the minimum the scan needs
        // so this control exercises the "provably complete" path rather than the "no instrumentation" one.
        java.lang.instrument.Instrumentation previous = RemoldAgent.swapInstrumentationForTest(
            (java.lang.instrument.Instrumentation) java.lang.reflect.Proxy.newProxyInstance(
                R42CoverageFailClosedTest.class.getClassLoader(),
                new Class<?>[] { java.lang.instrument.Instrumentation.class },
                (proxy, method, args) -> {
                    if ("isModifiableClass".equals(method.getName())) return Boolean.TRUE;
                    Class<?> rt = method.getReturnType();
                    if (rt == boolean.class) return false;
                    if (rt == int.class) return 0;
                    if (rt == long.class) return 0L;
                    return null;
                }));
        try {
            Map<String, RemoldAgent.RemovedMemberScan> scans = RemovedMemberScanner.scan(Map.of(HOST, newBytes),
                Map.of(HOST, pkg.resolve("Victim.class")));
        RemoldAgent.RemovedMemberScan scan = scans.getOrDefault(HOST, RemoldAgent.RemovedMemberScan.NOT_SCANNED);
        assertTrue(scan.scanned(), "with a real root and instrumentation the scan is definitive again");
            assertEquals(RemoldAgent.RemovedMemberScan.Coverage.SCANNED_NO_READERS, scan.coverage(),
                "no reader in a provably complete universe is the only state that may claim 'no readers'");

            RemoldAgent.LayoutDecision d = RemoldAgent.decideLayout(HOST, oldBytes, newBytes,
                "reject", RemoldAgent.Liveness.LIVE, BATCH, scan);
            assertEquals(RemoldAgent.LayoutAction.WAIVE_NO_READERS, d.action(),
                "the fix must not turn a proven empty reader set into a refusal");
        } finally {
            RemoldAgent.swapInstrumentationForTest(previous);
        }
    }
}
