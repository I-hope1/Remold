package remold.mixin;

import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.JumpInsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The JVM-level-failure attribution branch in {@code MixinHotSwap.flushPendingTargets} must be the <b>only</b> branch
 * for that predicate, and it must still be there.
 *
 * <p>Why a structural assertion rather than a behavioural one: the branch is reached only after a real
 * {@code InternalError}/{@code VerifyError} from {@code redefineClasses}. Reproducing that inside the JUnit JVM is not
 * something this suite can do (it runs without the agent's {@code Instrumentation}), so the defect - a duplicated
 * predicate whose first copy swallowed the second one's body - is asserted where it actually lives: in the compiled
 * method. A behavioural test would have to fake the very failure the branch exists to report.</p>
 *
 * <p>The predicate is short-circuit evaluated: with two identical copies in one {@code else if} chain, the first one
 * true jumps past the whole chain, and false leaves both false. Either way the second copy's body has no incoming
 * edge, so its {@code RESTART the client} warning could never be printed - which is exactly what the probe recorded
 * before the fix (the {@code isEnhancedHotswapEnabled} wording appeared instead).</p>
 */
class DeadBranchReachabilityTest {

    private static final String TARGET_METHOD = "flushPendingTargets";

    @Test
    void jvmLevelFailureBranchIsEvaluatedExactlyOnce() throws Exception {
        MethodNode method = targetMethod();
        List<AbstractInsnNode> predicateCalls = new ArrayList<>();
        boolean restartWarningPresent = false;
        for (AbstractInsnNode insn = method.instructions.getFirst(); insn != null; insn = insn.getNext()) {
            if (insn instanceof MethodInsnNode call) {
                if ("lastRedefineFailedAtVmLevel".equals(call.name)
                    || "isVmRedefinitionPoisoned".equals(call.name)) {
                    predicateCalls.add(insn);
                }
            }
        }
        assertEquals(2, predicateCalls.size(),
            "the predicate is written once (level + poisoned); a duplicated copy means a dead else-if came back");

        // Dump the window so a failure shows the actual instruction sequence instead of a claim about it.
        for (AbstractInsnNode insn = predicateCalls.get(0); insn != null; insn = insn.getNext()) {
            if (insn.getOpcode() == Opcodes.INVOKESTATIC
                && insn instanceof MethodInsnNode m && "warn".equals(m.name)) {
                restartWarningPresent = true;
                break;
            }
            if (insn instanceof MethodInsnNode m && "isEnhancedHotswapEnabled".equals(m.name)) {
                break;
            }
        }
        assertTrue(restartWarningPresent,
            "the JVM-level-failure warning must be reachable before the enhanced-hotswap wording: " + describe(method));
    }

    /** The duplicate must not come back through a copy of the empty branch. */
    @Test
    void noEmptyBranchPrecedesTheAttributionWarning() throws Exception {
        MethodNode method = targetMethod();
        AbstractInsnNode previousPredicate = null;
        int predicateIndex = 0;
        for (AbstractInsnNode insn = method.instructions.getFirst(); insn != null; insn = insn.getNext()) {
            if (!(insn instanceof MethodInsnNode call)) continue;
            if (!"lastRedefineFailedAtVmLevel".equals(call.name)) continue;
            predicateIndex++;
            if (previousPredicate != null) {
                // Two predicate evaluations in a row with no body between them is the dead-branch signature: the
                // first one can only jump past the chain, so whatever follows can never run.
                assertEquals(false, true,
                    "two consecutive identical predicate evaluations found (evaluation #" + predicateIndex + "): "
                        + describe(method));
            }
            previousPredicate = insn;
        }
    }

    private static MethodNode targetMethod() {
        try (InputStream in = DeadBranchReachabilityTest.class.getClassLoader()
            .getResourceAsStream("remold/mixin/MixinHotSwap.class")) {
            assertNotNull(in, "MixinHotSwap.class must be on the test classpath");
            ClassNode node = new ClassNode();
            new ClassReader(in).accept(node, 0);
            for (MethodNode method : node.methods) {
                if (TARGET_METHOD.equals(method.name)) return method;
            }
            throw new AssertionError("no " + TARGET_METHOD + " in MixinHotSwap");
        } catch (java.io.IOException e) {
            throw new AssertionError("cannot read MixinHotSwap.class", e);
        }
    }

    /** Instruction window around the predicates, so a failure prints evidence rather than a verdict. */
    private static String describe(MethodNode method) {
        StringBuilder sb = new StringBuilder("\n-- ").append(TARGET_METHOD).append(" --\n");
        int shown = 0;
        boolean inWindow = false;
        for (AbstractInsnNode insn = method.instructions.getFirst(); insn != null; insn = insn.getNext()) {
            if (insn instanceof MethodInsnNode call && ("lastRedefineFailedAtVmLevel".equals(call.name)
                || "isVmRedefinitionPoisoned".equals(call.name) || "isEnhancedHotswapEnabled".equals(call.name)
                || "warn".equals(call.name))) {
                inWindow = true;
            }
            if (insn instanceof JumpInsnNode) inWindow = true;
            if (inWindow && shown < 40) {
                sb.append(insn.getOpcode()).append(' ').append(insn.getClass().getSimpleName());
                if (insn instanceof MethodInsnNode m) sb.append(' ').append(m.owner).append('.').append(m.name);
                if (insn instanceof JumpInsnNode j) {
                    sb.append(" -> label@").append(method.instructions.indexOf(j.label));
                }
                sb.append('\n');
                shown++;
            }
        }
        return sb.toString();
    }
}
