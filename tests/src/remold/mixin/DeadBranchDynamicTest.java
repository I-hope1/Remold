package remold.mixin;

import java.lang.reflect.Field;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Set;

import org.junit.jupiter.api.Test;

import remold.RemoldAgent;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Drives the real {@code MixinHotSwap.flushPendingTargets} until it reaches the attribution else-if chain, then asserts
 * which wording it produced.
 *
 * <p>The failure is made real in the only way a plain JUnit JVM can: a recording {@code Instrumentation} is installed
 * with the product's own {@code swapInstrumentationForTest} hook, and its {@code redefineClasses} raises
 * {@code InternalError} - the exact class of failure the branch exists to attribute. Nothing about the chain is
 * stubbed; the assertion reads the warning the product actually printed.</p>
 */
class DeadBranchDynamicTest {

    @Test
    void jvmLevelFailureIsAttributedToRestartNotToLayoutGate() throws Exception {
        List<String> warnings = Collections.synchronizedList(new ArrayList<>());
        RemoldAgent.Logger previousLogger = RemoldAgent.logger;
        java.lang.instrument.Instrumentation previousInst = null;
        Object previousPending = null;
        Class<?> target = Fixture.class;

        try {
            RemoldAgent.logger = new RecordingLogger(warnings);
            previousInst = RemoldAgent.swapInstrumentationForTest(failingInstrumentation(target));

            // A runtime baseline that differs from the new bytes but is still a *parsable* class, so the request gets
            // past the access gate and actually reaches the JVM - a garbage baseline would be refused earlier and the
            // JVM-level branch would never be the one under test.
            // Baseline in memory returns 2, the on-disk class returns 1: flush reads the disk version as "original"
            // and asks the JVM to redefine towards it, so the request is well-formed and really reaches the JVM.
            RemoldAgent.recordRuntimeBytecode(target.getName(), Fixture.bytesReturning(2));
            NEW_BYTES = Fixture.bytesReturning(1);

            Class<?> hotSwap = Class.forName("remold.mixin.MixinHotSwap");
            Field pending = hotSwap.getDeclaredField("PENDING");
            pending.setAccessible(true);
            @SuppressWarnings("unchecked")
            Set<String> queue = (Set<String>) pending.get(null);
            previousPending = List.copyOf(queue);
            queue.add(target.getName());

            Method flush = hotSwap.getDeclaredMethod("flushPendingTargets");
            flush.setAccessible(true);
            flush.invoke(null);
        } finally {
            RemoldAgent.logger = previousLogger;
            if (previousInst != null) RemoldAgent.swapInstrumentationForTest(previousInst);
            restorePending(previousPending);
            resetAgentState(target.getName());
        }

        String joined = String.join("\n", warnings);
        assertTrue(joined.contains("was re-woven") || joined.contains("could not be redefined")
                || joined.contains("redefine failed"),
            "the chain must be reached at all; captured warnings:\n" + joined);
        assertTrue(joined.contains("RESTART the client"),
            "a JVM-level redefine failure must be attributed to a restart, not to LayoutGate; captured:\n" + joined);
        assertTrue(joined.contains("NOT a LayoutGate rejection"),
            "and it must say explicitly that this is not a layout rejection; captured:\n" + joined);
    }

    /** The agent keeps session-wide state; leaving it dirty would leak into unrelated test classes. */
    private static void resetAgentState(String className) throws Exception {
        for (String field : new String[] {"LAST_REDEFINE_VM_LEVEL_FAILURE"}) {
            Field f = RemoldAgent.class.getDeclaredField(field);
            f.setAccessible(true);
            if (f.getType() == boolean.class) f.setBoolean(null, false);
        }
        for (String field : new String[] {"VM_POISONED_CLASSES"}) {
            Field f = RemoldAgent.class.getDeclaredField(field);
            f.setAccessible(true);
            @SuppressWarnings("unchecked")
            Set<String> set = (Set<String>) f.get(null);
            set.remove(className);
        }
        for (String field : new String[] {"bytecodeCache"}) {
            Field f = RemoldAgent.class.getDeclaredField(field);
            f.setAccessible(true);
            @SuppressWarnings("unchecked")
            java.util.Map<String, byte[]> cache = (java.util.Map<String, byte[]>) f.get(null);
            cache.remove(className);
        }
    }

    private static void restorePending(Object previous) throws Exception {
        if (previous == null) return;
        Field pending = Class.forName("remold.mixin.MixinHotSwap").getDeclaredField("PENDING");
        pending.setAccessible(true);
        @SuppressWarnings("unchecked")
        Set<String> queue = (Set<String>) pending.get(null);
        queue.clear();
        @SuppressWarnings("unchecked")
        List<String> saved = (List<String>) previous;
        queue.addAll(saved);
    }

    /** Minimal Instrumentation stand-in: reports the fixture as loaded/modifiable and fails the redefine at VM level. */
    private static java.lang.instrument.Instrumentation failingInstrumentation(Class<?> target) {
        InvocationHandler handler = (proxy, method, args) -> switch (method.getName()) {
            case "getAllLoadedClasses" -> new Class<?>[] {target};
            case "isModifiableClass" -> Boolean.TRUE;
            case "redefineClasses" -> throw new InternalError("simulated JVM-level redefine failure (db batch)");
            case "isRetransformClassesSupported", "isRedefineClassesSupported" -> Boolean.TRUE;
            case "toString" -> "failing-instrumentation";
            case "hashCode" -> System.identityHashCode(proxy);
            case "equals" -> proxy == args[0];
            default -> {
                Class<?> rt = method.getReturnType();
                if (rt == boolean.class) yield Boolean.FALSE;
                if (rt == int.class) yield 0;
                if (rt == long.class) yield 0L;
                yield null;
            }
        };
        return (java.lang.instrument.Instrumentation) Proxy.newProxyInstance(
            DeadBranchDynamicTest.class.getClassLoader(),
            new Class<?>[] {java.lang.instrument.Instrumentation.class}, handler);
    }

    static final class RecordingLogger implements RemoldAgent.Logger {
        private final List<String> warnings;

        RecordingLogger(List<String> warnings) {
            this.warnings = warnings;
        }

        @Override public void log(String msg) { }
        @Override public void info(String msg) { }
        @Override public void warn(String msg) { warnings.add(msg); }
        @Override public void error(String msg) { warnings.add(msg); }
        @Override public void error(String msg, Throwable t) { warnings.add(msg); }
    }

    static byte[] NEW_BYTES;

    /** A plain class whose bytecode can be read back, so {@code readOriginalBytes} is not the blocker. */
    static final class Fixture {
        int value() {
            return 1;
        }

        /** Same class with the method body constant replaced: valid bytecode, different behaviour. */
        static byte[] bytesReturning(int constant) {
            try (java.io.InputStream in = Fixture.class.getClassLoader()
                .getResourceAsStream("remold/mixin/DeadBranchDynamicTest$Fixture.class")) {
                org.objectweb.asm.ClassReader reader = new org.objectweb.asm.ClassReader(in);
                org.objectweb.asm.ClassWriter writer = new org.objectweb.asm.ClassWriter(0);
                reader.accept(new org.objectweb.asm.ClassVisitor(org.objectweb.asm.Opcodes.ASM9, writer) {
                    @Override
                    public org.objectweb.asm.MethodVisitor visitMethod(int access, String name, String desc,
                                                                      String signature, String[] exceptions) {
                        org.objectweb.asm.MethodVisitor mv = super.visitMethod(access, name, desc, signature,
                            exceptions);
                        if (!"value".equals(name)) return mv;
                        return new org.objectweb.asm.MethodVisitor(org.objectweb.asm.Opcodes.ASM9, mv) {
                            @Override
                            public void visitInsn(int opcode) {
                                if (opcode >= org.objectweb.asm.Opcodes.ICONST_0
                                    && opcode <= org.objectweb.asm.Opcodes.ICONST_5) {
                                    super.visitInsn(org.objectweb.asm.Opcodes.ICONST_0 + constant);
                                    return;
                                }
                                super.visitInsn(opcode);
                            }
                        };
                    }
                }, 0);
                return writer.toByteArray();
            } catch (java.io.IOException e) {
                throw new AssertionError("cannot read the fixture bytecode", e);
            }
        }
    }
}
