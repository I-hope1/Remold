package remold;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.lang.instrument.IllegalClassFormatException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import javax.tools.ToolProvider;

import org.junit.jupiter.api.Test;

/**
 * Regression: the external redefine channel (IDE JDWP / external agent) must apply the same removal,
 * annotation-default and unexpressible-initializer gates as the batch path.
 *
 * <p>Before the fix this channel only checked field layout plus liveness: a removed method was accepted
 * because {@code changedFields} is empty for method-only edits, a removed field was accepted when no
 * instance happened to be alive (liveness answers a different question than out-of-batch readers), an
 * annotation member default change was never consulted, and a new field whose initializer the safety gate
 * cannot extract was applied anyway. Each test drives the real {@link AnnotationTransformer} entry point
 * and asserts the redefine is rejected; the control tests assert narrowness (the gates do not block
 * unrelated body-only edits or plain constant initializers).</p>
 */
class ExternalChannelGateTest {

    private static byte[] compileSource(String dotName, String source) throws IOException {
        Path dir = Files.createTempDirectory("ecg-src");
        Path file = dir.resolve(dotName.replace('.', '/') + ".java");
        Files.createDirectories(file.getParent());
        Files.writeString(file, source);
        Path out = Files.createTempDirectory("ecg-out");
        int rc = ToolProvider.getSystemJavaCompiler().run(null, null, null,
            "-d", out.toString(), "--release", "11", file.toString());
        if (rc != 0) throw new IllegalStateException("fixture does not compile: " + dotName);
        return Files.readAllBytes(out.resolve(dotName.replace('.', '/') + ".class"));
    }

    private static Class<?> loadFromDirectory(String dotName, byte[] bytes) throws Exception {
        Path root = Files.createTempDirectory("ecg-root");
        Path classFile = root.resolve(dotName.replace('.', '/') + ".class");
        Files.createDirectories(classFile.getParent());
        Files.write(classFile, bytes);
        java.net.URLClassLoader loader = new java.net.URLClassLoader(
            new java.net.URL[] { root.toUri().toURL() },
            ExternalChannelGateTest.class.getClassLoader());
        return Class.forName(dotName, true, loader);
    }

    private static byte[] drive(Class<?> clazz, String dotName, byte[] newBytes) throws IllegalClassFormatException {
        return new AnnotationTransformer().transform(clazz.getClassLoader(), dotName.replace('.', '/'),
            clazz, clazz.getProtectionDomain(), newBytes);
    }

    /**
     * Drives an accepted redefine in baseline-capture mode: the gates under test run exactly as in the
     * external channel, but the 20 ms deferred post-redefine callback is not scheduled. Our fixtures must
     * not leak scheduled callbacks into other test classes that assert on their own dispatcher.
     */
    private static byte[] driveCaptured(Class<?> clazz, String dotName, byte[] newBytes)
        throws IllegalClassFormatException {
        RemoldAgent.enterBaselineCapture();
        try {
            return drive(clazz, dotName, newBytes);
        } finally {
            RemoldAgent.exitInternalRedefine();
        }
    }

    private static String expectReject(Class<?> clazz, String dotName, byte[] newBytes) {
        IllegalClassFormatException failure = assertThrows(IllegalClassFormatException.class,
            () -> drive(clazz, dotName, newBytes),
            "the external channel must refuse this redefine instead of applying it");
        return String.valueOf(failure.getMessage());
    }

    @Test
    void removedMethodIsRefusedByTheExternalChannel() throws Exception {
        String dot = "ecg.MethodVictim";
        byte[] v1 = compileSource(dot, "package ecg;\npublic class MethodVictim { int m() { return 1; } }\n");
        byte[] v2 = compileSource(dot, "package ecg;\npublic class MethodVictim { }\n");
        Class<?> clazz = loadFromDirectory(dot, v1);
        RemoldAgent.recordRuntimeBytecode(dot, v1);

        String message = expectReject(clazz, dot, v2);
        assertTrue(message.contains("method(s) removed"),
            "the refusal must name the removed-method reason, got: " + message);
    }

    @Test
    void removedFieldWithoutLiveInstancesIsRefusedByTheExternalChannel() throws Exception {
        String dot = "ecg.FieldVictim";
        byte[] v1 = compileSource(dot,
            "package ecg;\npublic class FieldVictim { int x = 7; int m() { return x; } }\n");
        byte[] v2 = compileSource(dot, "package ecg;\npublic class FieldVictim { int m() { return 1; } }\n");
        Class<?> clazz = loadFromDirectory(dot, v1);
        RemoldAgent.recordRuntimeBytecode(dot, v1);

        // Precondition of the bug shape: no live instance, so the old liveness-only gate let it through.
        assertFalse(RemoldAgent.hasLiveInstances(clazz),
            "this test needs JVMTI liveness to report zero instances for the fixture");

        String message = expectReject(clazz, dot, v2);
        assertTrue(message.contains("could not complete"),
            "field removal must be refused because the reader scan cannot prove 'no out-of-batch readers',"
                + " got: " + message);
    }

    @Test
    void annotationDefaultChangeIsRefusedByTheExternalChannel() throws Exception {
        String dot = "ecg.Flag";
        byte[] v1 = compileSource(dot, "package ecg;\npublic @interface Flag { int v() default 1; }\n");
        byte[] v2 = compileSource(dot, "package ecg;\npublic @interface Flag { int v() default 2; }\n");
        Class<?> clazz = loadFromDirectory(dot, v1);
        RemoldAgent.recordRuntimeBytecode(dot, v1);

        String message = expectReject(clazz, dot, v2);
        assertTrue(message.contains("Annotation default change"),
            "an annotation member default change must be refused (already-loaded readers keep the old"
                + " default), got: " + message);

        // Control: identical bytes carry no change and stay allowed (the gate keys off a real change).
        assertDoesNotThrow(() -> driveCaptured(clazz, dot, v1),
            "resubmitting the same bytes must not be treated as a default change");
    }

    @Test
    void unexpressibleNewFieldInitializerIsRefusedByTheExternalChannel() throws Exception {
        String dot = "ecg.InitVictim";
        byte[] v1 = compileSource(dot, "package ecg;\npublic class InitVictim { }\n");
        byte[] v2 = compileSource(dot,
            "package ecg;\npublic class InitVictim {"
                + " public int y = (System.nanoTime() > 0) ? 2 : 3; }\n");
        Class<?> clazz = loadFromDirectory(dot, v1);
        RemoldAgent.recordRuntimeBytecode(dot, v1);

        String message = expectReject(clazz, dot, v2);
        assertTrue(message.contains("Unexpressible new field initializer"),
            "a new field whose initializer the safety gate cannot extract must refuse the redefine"
                + " (existing instances would silently keep the zero value), got: " + message);

        // Control: a plain compile-time initializer is extractable and stays allowed.
        byte[] plain = compileSource(dot,
            "package ecg;\npublic class InitVictim { public int y = 2; }\n");
        assertDoesNotThrow(() -> driveCaptured(clazz, dot, plain),
            "an ordinary constant initializer must not be caught by the unexpressible-initializer gate");
    }

    @Test
    void layoutGateOffDisablesOnlyTheLayoutGateOnTheExternalChannel() throws Exception {
        String dot = "ecg.OffVictim";
        byte[] v1 = compileSource(dot, "package ecg;\npublic class OffVictim { int m() { return 1; } }\n");
        byte[] v2 = compileSource(dot, "package ecg;\npublic class OffVictim { }\n");
        Class<?> clazz = loadFromDirectory(dot, v1);
        RemoldAgent.recordRuntimeBytecode(dot, v1);

        String previousGate = RemoldAgent.LAYOUT_GATE;
        try {
            RemoldAgent.LAYOUT_GATE = LayoutGate.MODE_OFF;
            assertDoesNotThrow(() -> driveCaptured(clazz, dot, v2),
                "LAYOUT_GATE=off must disable the layout gate on the external channel, same as the dynamic"
                    + " entry; otherwise the new refusal is unconditional rather than mode-driven");

            // The annotation-default gate is independent of the layout mode and must keep firing.
            String annotationDot = "ecg.OffFlag";
            byte[] a1 = compileSource(annotationDot,
                "package ecg;\npublic @interface OffFlag { int v() default 1; }\n");
            byte[] a2 = compileSource(annotationDot,
                "package ecg;\npublic @interface OffFlag { int v() default 2; }\n");
            Class<?> annotationClass = loadFromDirectory(annotationDot, a1);
            RemoldAgent.recordRuntimeBytecode(annotationDot, a1);
            assertThrows(IllegalClassFormatException.class, () -> drive(annotationClass, annotationDot, a2),
                "LAYOUT_GATE=off must not disable the annotation-default gate");
        } finally {
            RemoldAgent.LAYOUT_GATE = previousGate;
        }
    }

    @Test
    void methodBodyChangeStaysAllowedOnTheExternalChannel() throws Exception {
        String dot = "ecg.BodyVictim";
        byte[] v1 = compileSource(dot, "package ecg;\npublic class BodyVictim { int m() { return 1; } }\n");
        byte[] v2 = compileSource(dot, "package ecg;\npublic class BodyVictim { int m() { return 2; } }\n");
        Class<?> clazz = loadFromDirectory(dot, v1);
        RemoldAgent.recordRuntimeBytecode(dot, v1);

        assertDoesNotThrow(() -> driveCaptured(clazz, dot, v2),
            "the new gates must stay narrow: a same-signature body change has nothing to refuse");
    }

    @Test
    void unchangedClassStructureStaysCompatible() throws Exception {
        String dot = "ecg.StableVictim";
        byte[] v1 = compileSource(dot, "package ecg;\npublic class StableVictim { int a = 1; }\n");
        Class<?> clazz = loadFromDirectory(dot, v1);
        RemoldAgent.recordRuntimeBytecode(dot, v1);

        List<String> changed = ClassDiffUtil.diff(v1, v1).changedFields;
        assertTrue(changed.isEmpty(), "precondition: identical bytes have no structural change");
        byte[] result = assertDoesNotThrow(() -> driveCaptured(clazz, dot, v1),
            "an unchanged resubmission must be accepted");
        assertNull(result,
            "an unchanged resubmission must be reported as 'no transform' (null), not as rewritten bytes");
    }
}
