package remold;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.lang.instrument.Instrumentation;
import java.lang.reflect.Proxy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import javax.tools.ToolProvider;

import org.junit.jupiter.api.Test;

/**
 * Regression: a reader scan that could not complete must still carry the "a method was removed in this
 * batch" fact into the layout decision.
 *
 * <p>Both the batch scanner and the dynamic single-class entry used to hand back a flagless
 * {@code NOT_SCANNED} when they could not enumerate out-of-batch readers. The layout engine only gates a
 * removed method when {@code removedMethods} is set, so a method deletion was silently accepted in exactly
 * the state where the reader question is unanswered. The assertions below are the final decision the caller
 * consumes, not an intermediate log line.</p>
 */
class RemovedMemberFactPreservationTest {

    static final String HOST = "rmfp.Victim";
    static final String READER = "rmfp.Reader";
    static final Set<String> BATCH = new LinkedHashSet<>(List.of(HOST));

    private static byte[] compileSource(String dotName, String source) throws IOException {
        Path dir = Files.createTempDirectory("rmfp-src");
        Path file = dir.resolve(dotName.replace('.', '/') + ".java");
        Files.createDirectories(file.getParent());
        Files.writeString(file, source);
        Path out = Files.createTempDirectory("rmfp-out");
        int rc = ToolProvider.getSystemJavaCompiler().run(null, null, null,
            "-d", out.toString(), "--release", "11", file.toString());
        if (rc != 0) throw new IllegalStateException("fixture does not compile: " + dotName);
        return Files.readAllBytes(out.resolve(dotName.replace('.', '/') + ".class"));
    }

    /**
     * The warm-up {@code retransformClasses} fails, which is the documented way a loaded project class
     * stays uncached and the scan has to abort. Everything else about this instrumentation is a no-op.
     */
    private static Instrumentation failingWarmUp() {
        return (Instrumentation) Proxy.newProxyInstance(
            RemovedMemberFactPreservationTest.class.getClassLoader(),
            new Class<?>[] { Instrumentation.class },
            (proxy, method, args) -> {
                if ("isModifiableClass".equals(method.getName())) return Boolean.TRUE;
                if ("retransformClasses".equals(method.getName())) {
                    throw new RuntimeException("test: simulated bulk retransform failure");
                }
                if ("removeTransformer".equals(method.getName())) return Boolean.TRUE;
                Class<?> rt = method.getReturnType();
                if (rt == boolean.class) return false;
                if (rt == int.class) return 0;
                if (rt == long.class) return 0L;
                return null;
            });
    }

    /** Instrumentation that only answers the two questions the scan asks on the happy path. */
    private static Instrumentation minimalInstrumentation() {
        return (Instrumentation) Proxy.newProxyInstance(
            RemovedMemberFactPreservationTest.class.getClassLoader(),
            new Class<?>[] { Instrumentation.class },
            (proxy, method, args) -> {
                if ("isModifiableClass".equals(method.getName())) return Boolean.TRUE;
                if ("removeTransformer".equals(method.getName())) return Boolean.TRUE;
                Class<?> rt = method.getReturnType();
                if (rt == boolean.class) return false;
                if (rt == int.class) return 0;
                if (rt == long.class) return 0L;
                return null;
            });
    }

    private static Map<String, RemoldAgent.RemovedMemberScan> scanWith(
        Instrumentation instrumentation, byte[] oldBytes, byte[] newBytes, Path classFile) {
        Instrumentation previous = RemoldAgent.swapInstrumentationForTest(instrumentation);
        try {
            RemoldAgent.recordRuntimeBytecode(HOST, oldBytes);
            return RemovedMemberScanner.scan(Map.of(HOST, newBytes), Map.of(HOST, classFile));
        } finally {
            RemoldAgent.swapInstrumentationForTest(previous);
        }
    }

    @Test
    void abortedWarmUpKeepsTheRemovedMethodFactAndRefuses() throws Exception {
        Path root = Files.createTempDirectory("rmfp-root");
        byte[] oldBytes = compileSource(HOST, "package rmfp;\npublic class Victim { void gone() { } }\n");
        byte[] newBytes = compileSource(HOST, "package rmfp;\npublic class Victim { }\n");
        Path classFile = root.resolve("rmfp/Victim.class");
        Files.createDirectories(classFile.getParent());
        Files.write(classFile, newBytes);
        // A loaded project class without cached bytecode: the only reason the bulk warm-up has to run.
        Path readerFile = root.resolve("rmfp/Reader.class");
        Files.write(readerFile, compileSource(READER, "package rmfp;\npublic class Reader { int r; }\n"));
        try (java.net.URLClassLoader loader = new java.net.URLClassLoader(
            new java.net.URL[] { root.toUri().toURL() },
            RemovedMemberFactPreservationTest.class.getClassLoader())) {
            Class<?> reader = Class.forName(READER, false, loader);
            RemoldAgent.loadedClassesMap.put(READER, reader);

            Map<String, RemoldAgent.RemovedMemberScan> scans =
                scanWith(failingWarmUp(), oldBytes, newBytes, classFile);
            RemoldAgent.RemovedMemberScan scan =
                scans.getOrDefault(HOST, RemoldAgent.RemovedMemberScan.NOT_SCANNED);

            assertTrue(scan.removedMethods(),
                "the diff deleted a method; an aborted reader scan must still report that fact"
                    + " (before the fix the scanner returned an empty map, so this was false)");
            assertFalse(scan.scanned(), "the scan did not complete, so it must not claim a definitive verdict");
            assertEquals(RemoldAgent.RemovedMemberScan.Coverage.NOT_SCANNED, scan.coverage(),
                "coverage collapses into NOT_SCANNED when the scan could not enumerate out-of-batch readers");

            RemoldAgent.LayoutDecision decision = RemoldAgent.decideLayout(HOST, List.of(), "reject",
                RemoldAgent.Liveness.LIVE, BATCH, scan);
            assertEquals(RemoldAgent.LayoutAction.REJECT, decision.action(),
                "a removed method has no liveness fallback: an incomplete reader scan must refuse the round,"
                    + " got " + decision.action() + " reason=" + decision.reason());
        } finally {
            RemoldAgent.loadedClassesMap.remove(READER);
        }
    }

    @Test
    void provableCoverageStillAllowsARemovedMethodWithNoReaders() throws Exception {
        Path root = Files.createTempDirectory("rmfp-root2");
        byte[] oldBytes = compileSource(HOST, "package rmfp;\npublic class Victim { void gone() { } }\n");
        byte[] newBytes = compileSource(HOST, "package rmfp;\npublic class Victim { }\n");
        Path classFile = root.resolve("rmfp/Victim.class");
        Files.createDirectories(classFile.getParent());
        Files.write(classFile, newBytes);

        Map<String, RemoldAgent.RemovedMemberScan> scans =
            scanWith(minimalInstrumentation(), oldBytes, newBytes, classFile);
        RemoldAgent.RemovedMemberScan scan =
            scans.getOrDefault(HOST, RemoldAgent.RemovedMemberScan.NOT_SCANNED);
        assertTrue(scan.scanned(), "with a root, a mapping and instrumentation the reader scan is definitive");
        assertTrue(scan.removedMethods(), "the removal fact must not be lost once the scan completes");

        RemoldAgent.LayoutDecision decision = RemoldAgent.decideLayout(HOST, List.of(), "reject",
            RemoldAgent.Liveness.LIVE, BATCH, scan);
        assertEquals(RemoldAgent.LayoutAction.PASS, decision.action(),
            "the guard is about incomplete coverage, not a blanket refusal of method removals: a completed"
                + " scan that found no reader must keep the deletion allowed");
    }

    @Test
    void methodBodyOnlyChangeIsNotBlockedByTheRemovalGuard() throws Exception {
        Path root = Files.createTempDirectory("rmfp-root3");
        byte[] oldBytes = compileSource(HOST, "package rmfp;\npublic class Victim { int m() { return 1; } }\n");
        byte[] newBytes = compileSource(HOST, "package rmfp;\npublic class Victim { int m() { return 2; } }\n");
        Path classFile = root.resolve("rmfp/Victim.class");
        Files.createDirectories(classFile.getParent());
        Files.write(classFile, newBytes);

        Map<String, RemoldAgent.RemovedMemberScan> scans =
            scanWith(failingWarmUp(), oldBytes, newBytes, classFile);
        RemoldAgent.RemovedMemberScan scan =
            scans.getOrDefault(HOST, RemoldAgent.RemovedMemberScan.NOT_SCANNED);
        RemoldAgent.LayoutDecision decision = RemoldAgent.decideLayout(HOST, List.of(), "reject",
            RemoldAgent.Liveness.LIVE, BATCH, scan);
        assertEquals(RemoldAgent.LayoutAction.PASS, decision.action(),
            "an unrelated same-signature body change must stay allowed; the guard keys off removed members only");
    }

    /** Loads a class whose protection domain has no code source at all. */
    static final class NullCodeSourceLoader extends ClassLoader {
        NullCodeSourceLoader() { super(RemovedMemberFactPreservationTest.class.getClassLoader()); }

        Class<?> define(String name, byte[] bytes) {
            return defineClass(name, bytes, 0, bytes.length, (java.security.ProtectionDomain) null);
        }
    }

    @Test
    void dynamicEntryWithoutCodeSourceKeepsTheRemovedMethodFactAndRefuses() throws Exception {
        byte[] oldBytes = compileSource(HOST, "package rmfp;\npublic class Victim { void gone() { } }\n");
        byte[] newBytes = compileSource(HOST, "package rmfp;\npublic class Victim { }\n");
        Class<?> fresh = new NullCodeSourceLoader().define(HOST, oldBytes);
        RemoldAgent.recordRuntimeBytecode(HOST, oldBytes);

        ClassDiffUtil.ClassDiff diff = ClassDiffUtil.diff(oldBytes, newBytes);
        assertEquals(List.of("gone()V"), diff.removedMethods, "precondition: the diff really removed the method");

        RemoldAgent.LayoutDecision decision =
            DynamicRedefineExecutor.decideDynamicLayout(fresh, HOST, diff, newBytes);
        assertEquals(RemoldAgent.LayoutAction.REJECT, decision.action(),
            "the dynamic entry cannot derive a project root for a class without a code source; it must still"
                + " carry the removal fact instead of reporting a flagless NOT_SCANNED, got "
                + decision.action() + " reason=" + decision.reason());
    }

    @Test
    void dynamicEntryWithoutCodeSourceStillAllowsAMethodBodyChange() throws Exception {
        byte[] oldBytes = compileSource(HOST, "package rmfp;\npublic class Victim { int m() { return 1; } }\n");
        byte[] newBytes = compileSource(HOST, "package rmfp;\npublic class Victim { int m() { return 2; } }\n");
        Class<?> fresh = new NullCodeSourceLoader().define(HOST, oldBytes);
        RemoldAgent.recordRuntimeBytecode(HOST, oldBytes);

        ClassDiffUtil.ClassDiff diff = ClassDiffUtil.diff(oldBytes, newBytes);
        RemoldAgent.LayoutDecision decision =
            DynamicRedefineExecutor.decideDynamicLayout(fresh, HOST, diff, newBytes);
        assertEquals(RemoldAgent.LayoutAction.PASS, decision.action(),
            "the dynamic fix must only add facts for real removals; a body change has none and stays allowed");
    }
}
