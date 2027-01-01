package remold;

import org.junit.jupiter.api.Test;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldInsnNode;
import org.objectweb.asm.tree.FieldNode;
import org.objectweb.asm.tree.IincInsnNode;
import org.objectweb.asm.tree.InsnNode;
import org.objectweb.asm.tree.IntInsnNode;
import org.objectweb.asm.tree.JumpInsnNode;
import org.objectweb.asm.tree.LabelNode;
import org.objectweb.asm.tree.LineNumberNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.VarInsnNode;

import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Regression tests for {@link LambdaCaptureBridge} edge cases:
 * <ul>
 *   <li>Run R {@code stepCaptureBridge} lookup when {@code effKeyFor(oi) != rawKey}</li>
 *   <li>DAG constant folding in {@code foldSlot} (reusing the same local variable twice)</li>
 *   <li>{@code IINC} mutation invalidating constant folding in {@code storeOf}</li>
 *   <li>Control-flow merge labels blocking false constant synthesis (e.g. {@code cond ? 1 : 2})</li>
 *   <li>Multi-{@code PUTFIELD} constructor writes blocking {@code paramViaField}</li>
 *   <li>{@code ACONST_NULL} folding in {@code foldValues} / {@code evalOne} and {@code RUNTIME_CALL} reference arg matching</li>
 * </ul>
 */
class LambdaCaptureBridgeEdgeCaseTest {

	@Test
	void runRStepCaptureBridgeUsesEffectiveKeyWithoutLosingOldInfo() {
		// In Run R, old lambda raw name is lambda$run$1, but its effective name in E_prev was lambda$run$0.
		// Previously stepCaptureBridge keyed claim by effKeyFor(oi) and then called findOldByKey(ctx, e.getKey()),
		// which matched raw (oi.name + oi.desc) and returned null, silently dropping the capture bridge.
		LambdaAligner.SyntheticInfo oldInfo = staticLambda(
			"lambda$run$1", "(Ljava/lang/String;I)V", "M:run(Ljava/lang/String;I)V",
			List.of("Ljava/lang/String;", "I"), List.of("tag", "count"), List.of(0, 1), 2);
		LambdaAligner.SyntheticInfo newInfo = staticLambda(
			"lambda$run$0", "(Ljava/lang/String;)V", "M:run(Ljava/lang/String;)V",
			List.of("Ljava/lang/String;"), List.of("tag"), List.of(0), 1);

		LambdaAligner.MatchContext ctx = new LambdaAligner.MatchContext();
		ctx.currentClass = "com/example/RunRBridgeTarget";
		ctx.runR = true;
		ctx.rawKeyToEffKey = Map.of(
			"lambda$run$1:(Ljava/lang/String;I)V", "lambda$run$0:(Ljava/lang/String;I)V"
		);
		ctx.oldGroups.put(1L, new ArrayList<>(List.of(oldInfo)));
		ctx.newGroups.put(2L, new ArrayList<>(List.of(newInfo)));

		ClassNode oldCn = new ClassNode();
		oldCn.name = ctx.currentClass;
		ClassNode newCn = new ClassNode();
		newCn.name = ctx.currentClass;

		LambdaCaptureBridge.stepCaptureBridge(oldCn, newCn, ctx, Collections.emptySet());

		String expectedBridgeKey = "lambda$run$0(Ljava/lang/String;I)V";
		LambdaCaptureBridge.BridgeSpec spec = ctx.bridges.get(expectedBridgeKey);
		assertNotNull(spec, "Run R capture bridge must be registered under effective key when raw != eff");
		assertEquals("lambda$run$0", spec.targetName);
		assertEquals("(Ljava/lang/String;)V", spec.targetDesc);
		assertEquals(1, spec.sources.length);
		assertEquals(LambdaCaptureBridge.ParamSource.OLD, spec.sources[0].kind);
		assertEquals(0, spec.sources[0].oldIndex);
	}

	@Test
	void foldSlotSupportsDagReuseOfSameLocalVariable() {
		// int a = 10; int b = a + a;  -> b should fold to 20 even though slot `a` is loaded twice.
		MethodNode host = new MethodNode(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "run", "(Ljava/lang/String;)V", null, null);
		host.instructions.add(new IntInsnNode(Opcodes.BIPUSH, 10));
		host.instructions.add(new VarInsnNode(Opcodes.ISTORE, 1));
		host.instructions.add(new VarInsnNode(Opcodes.ILOAD, 1));
		host.instructions.add(new VarInsnNode(Opcodes.ILOAD, 1));
		host.instructions.add(new InsnNode(Opcodes.IADD));
		host.instructions.add(new VarInsnNode(Opcodes.ISTORE, 2));
		host.instructions.add(new InsnNode(Opcodes.RETURN));

		LambdaCaptureBridge.ParamSource[] plan = planAddedIntCapture(host, 2, 1, false);
		assertNotNull(plan, "DAG expression reusing a constant local twice must fold cleanly");
		assertEquals(2, plan.length);
		assertEquals(LambdaCaptureBridge.ParamSource.CONST, plan[1].kind);
		assertEquals(20, plan[1].constant);
	}

	@Test
	void storeOfRejectsIincMutatedLocalVariable() {
		// int pad = 10; pad++; int scaled = pad * 2; -> pad is mutated via IINC, must NOT fold to 20.
		MethodNode host = new MethodNode(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "run", "(Ljava/lang/String;)V", null, null);
		host.instructions.add(new IntInsnNode(Opcodes.BIPUSH, 10));
		host.instructions.add(new VarInsnNode(Opcodes.ISTORE, 1));
		host.instructions.add(new IincInsnNode(1, 1));
		host.instructions.add(new VarInsnNode(Opcodes.ILOAD, 1));
		host.instructions.add(new InsnNode(Opcodes.ICONST_2));
		host.instructions.add(new InsnNode(Opcodes.IMUL));
		host.instructions.add(new VarInsnNode(Opcodes.ISTORE, 2));
		host.instructions.add(new InsnNode(Opcodes.RETURN));

		LambdaCaptureBridge.ParamSource[] plan = planAddedIntCapture(host, 2, 1, false);
		assertNull(plan, "local variable mutated by IINC must not be folded as a constant");
	}

	@Test
	void synthesizeRejectsTernaryBranchMergedConstant() {
		// int x = cond ? 1 : 2;
		// ILOAD 1; IFEQ L_else; ICONST_1; GOTO L_merge; L_else: ICONST_2; L_merge: ISTORE 2
		MethodNode host = new MethodNode(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "run", "(Ljava/lang/String;Z)V", null, null);
		LabelNode lElse = new LabelNode();
		LabelNode lMerge = new LabelNode();
		host.instructions.add(new VarInsnNode(Opcodes.ILOAD, 1));
		host.instructions.add(new JumpInsnNode(Opcodes.IFEQ, lElse));
		host.instructions.add(new InsnNode(Opcodes.ICONST_1));
		host.instructions.add(new JumpInsnNode(Opcodes.GOTO, lMerge));
		host.instructions.add(lElse);
		host.instructions.add(new InsnNode(Opcodes.ICONST_2));
		host.instructions.add(lMerge);
		host.instructions.add(new VarInsnNode(Opcodes.ISTORE, 2));
		host.instructions.add(new InsnNode(Opcodes.RETURN));

		LambdaCaptureBridge.ParamSource[] plan = planAddedIntCapture(host, 2, 2, false);
		assertNull(plan, "branch-merged ternary constant must not be synthesized as unconditional constant 2");
	}

	@Test
	void synthesizeAllowsStraightLineConstantWithNonTargetDebugLabels() {
		// Straight-line `int x = 7;` with debug LabelNode + LineNumberNode between push and store must still fold.
		MethodNode host = new MethodNode(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "run", "(Ljava/lang/String;)V", null, null);
		LabelNode debugLabel = new LabelNode();
		host.instructions.add(new IntInsnNode(Opcodes.BIPUSH, 7));
		host.instructions.add(debugLabel);
		host.instructions.add(new LineNumberNode(42, debugLabel));
		host.instructions.add(new VarInsnNode(Opcodes.ISTORE, 1));
		host.instructions.add(new InsnNode(Opcodes.RETURN));

		LambdaCaptureBridge.ParamSource[] plan = planAddedIntCapture(host, 1, 1, false);
		assertNotNull(plan, "non-jump-target debug labels must not block straight-line constant synthesis");
		assertEquals(LambdaCaptureBridge.ParamSource.CONST, plan[1].kind);
		assertEquals(7, plan[1].constant);
	}

	@Test
	void paramViaFieldRejectsFinalFieldWithMultiplePutfieldSitesInConstructor() {
		// Constructor: if (flag) this.x = a; else this.x = 999;
		// Even though `x` is final and `this.x = a` appears once, the second PUTFIELD means `this.x`
		// is not guaranteed to equal parameter `a` on all paths.
		String owner = "com/example/CtorMultiWrite";
		ClassNode cn = new ClassNode();
		cn.name = owner;
		cn.fields.add(new FieldNode(Opcodes.ACC_PRIVATE | Opcodes.ACC_FINAL, "x", "I", null, null));

		MethodNode ctor = new MethodNode(Opcodes.ACC_PUBLIC, "<init>", "(Ljava/lang/String;IZ)V", null, null);
		LabelNode lElse = new LabelNode();
		LabelNode lDone = new LabelNode();
		// slot 0 = this, slot 1 = tag (String), slot 2 = a (int), slot 3 = flag (boolean)
		ctor.instructions.add(new VarInsnNode(Opcodes.ILOAD, 3));
		ctor.instructions.add(new JumpInsnNode(Opcodes.IFEQ, lElse));
		ctor.instructions.add(new VarInsnNode(Opcodes.ALOAD, 0));
		ctor.instructions.add(new VarInsnNode(Opcodes.ILOAD, 2));
		ctor.instructions.add(new FieldInsnNode(Opcodes.PUTFIELD, owner, "x", "I"));
		ctor.instructions.add(new JumpInsnNode(Opcodes.GOTO, lDone));
		ctor.instructions.add(lElse);
		ctor.instructions.add(new VarInsnNode(Opcodes.ALOAD, 0));
		ctor.instructions.add(new IntInsnNode(Opcodes.SIPUSH, 999));
		ctor.instructions.add(new FieldInsnNode(Opcodes.PUTFIELD, owner, "x", "I"));
		ctor.instructions.add(lDone);
		ctor.instructions.add(new InsnNode(Opcodes.RETURN));

		LambdaAligner.SyntheticInfo oldInfo = instanceLambda(
			"lambda$new$0", "(Ljava/lang/String;)V", "M:<init>(Ljava/lang/String;IZ)V",
			List.of("L" + owner + ";", "Ljava/lang/String;"),
			List.of("this", "tag"), List.of(0, 1), 4);
		LambdaAligner.SyntheticInfo newInfo = instanceLambda(
			"lambda$new$0", "(Ljava/lang/String;I)V", "M:<init>(Ljava/lang/String;IZ)V",
			List.of("L" + owner + ";", "Ljava/lang/String;", "I"),
			List.of("this", "tag", "a"), List.of(0, 1, 2), 4);
		newInfo.hostMethod = ctor;

		assertNull(LambdaCaptureBridge.planBridge(oldInfo, newInfo, cn),
			"final field written at multiple PUTFIELD sites in <init> must not be treated as unconditionally equal to param");
	}

	@Test
	void foldSlotRejectsFutureParameterStore() throws IOException {
		MethodNode host = compiledHost("futureParameterStore");
		assertNull(planAddedIntCapture(host, 2, 2, false),
			"the later assignment to input must not replace its earlier argument value");
	}

	@Test
	void foldSlotRejectsConditionalParameterStore() throws IOException {
		MethodNode host = compiledHost("conditionalParameterStore");
		assertNull(planAddedIntCapture(host, 3, 3, false),
			"the sole explicit store need not execute on paths reaching the load");
	}

	@Test
	void foldSlotAcceptsDominatingStraightLineParameterStore() throws IOException {
		MethodNode host = compiledHost("dominatingParameterStore");
		LambdaCaptureBridge.ParamSource[] plan = planAddedIntCapture(host, 2, 2, false);
		assertNotNull(plan, "a proven constant assignment before both loads remains foldable");
		assertEquals(LambdaCaptureBridge.ParamSource.CONST, plan[1].kind);
		assertEquals(10, plan[1].constant);
	}

	@Test
	void synthesizeRuntimeCallWithNullReferenceArgDoesNotThrowAndMatchesStringParam() {
		// Previously ArrayDeque.push(null) threw NullPointerException in evalOne when folding ACONST_NULL,
		// and ParamSource.typeOf(null) returned Ljava/lang/Object; which rejected non-Object reference params.
		String owner = "com/example/NullArgConst";
		String name = "lenOrZero";
		String desc = "(Ljava/lang/String;)I";
		RuntimeConstants.register(owner, name, desc);
		try {
			MethodNode host = new MethodNode(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "run", "(Ljava/lang/String;)V", null, null);
			host.instructions.add(new InsnNode(Opcodes.ACONST_NULL));
			host.instructions.add(new MethodInsnNode(Opcodes.INVOKESTATIC, owner, name, desc, false));
			host.instructions.add(new VarInsnNode(Opcodes.ISTORE, 1));
			host.instructions.add(new InsnNode(Opcodes.RETURN));

			LambdaCaptureBridge.ParamSource[] plan = planAddedIntCapture(host, 1, 1, false);
			assertNotNull(plan, "runtime constant call with null String arg must fold without NPE");
			assertEquals(LambdaCaptureBridge.ParamSource.RUNTIME_CALL, plan[1].kind);
			assertEquals(1, plan[1].args.length);
			assertNull(plan[1].args[0]);
		} finally {
			RuntimeConstants.unregister(owner, name, desc);
		}
	}

	@Test
	void synthesizeRuntimeCallWithNullAndFoldedIntArgsPreservesOrder() {
		String owner = "com/example/NullArgConst";
		String name = "combine";
		String desc = "(Ljava/lang/String;I)I";
		RuntimeConstants.register(owner, name, desc);
		try {
			MethodNode host = new MethodNode(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "run", "(Ljava/lang/String;)V", null, null);
			host.instructions.add(new InsnNode(Opcodes.ACONST_NULL));
			host.instructions.add(new IntInsnNode(Opcodes.BIPUSH, 3));
			host.instructions.add(new InsnNode(Opcodes.ICONST_4));
			host.instructions.add(new InsnNode(Opcodes.IADD));
			host.instructions.add(new MethodInsnNode(Opcodes.INVOKESTATIC, owner, name, desc, false));
			host.instructions.add(new VarInsnNode(Opcodes.ISTORE, 1));
			host.instructions.add(new InsnNode(Opcodes.RETURN));

			LambdaCaptureBridge.ParamSource[] plan = planAddedIntCapture(host, 1, 1, false);
			assertNotNull(plan, "mixed null + folded int args must fold cleanly");
			assertEquals(LambdaCaptureBridge.ParamSource.RUNTIME_CALL, plan[1].kind);
			assertEquals(2, plan[1].args.length);
			assertNull(plan[1].args[0]);
			assertEquals(7, plan[1].args[1]);
		} finally {
			RuntimeConstants.unregister(owner, name, desc);
		}
	}

	@Test
	void synthesizeRuntimeCallWithNullArgRejectsPrimitiveParamWithoutNpe() {
		String owner = "com/example/NullArgConst";
		String name = "onlyInt";
		String desc = "(I)I";
		RuntimeConstants.register(owner, name, desc);
		try {
			MethodNode host = new MethodNode(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "run", "(Ljava/lang/String;)V", null, null);
			host.instructions.add(new InsnNode(Opcodes.ACONST_NULL));
			host.instructions.add(new MethodInsnNode(Opcodes.INVOKESTATIC, owner, name, desc, false));
			host.instructions.add(new VarInsnNode(Opcodes.ISTORE, 1));
			host.instructions.add(new InsnNode(Opcodes.RETURN));

			LambdaCaptureBridge.ParamSource[] plan = planAddedIntCapture(host, 1, 1, false);
			assertNull(plan, "null constant must be rejected for primitive int parameter without throwing NPE");
		} finally {
			RuntimeConstants.unregister(owner, name, desc);
		}
	}

	// These fixtures are compiled by the test toolchain, not hand-assembled.
	private static Runnable futureParameterStore(String tag, int input) {
		int added = input + input;
		input = 5;
		return () -> System.out.println(tag + added);
	}

	private static Runnable conditionalParameterStore(String tag, int input, boolean change) {
		if (change) input = 5;
		int added = input + input;
		return () -> System.out.println(tag + added);
	}

	private static Runnable dominatingParameterStore(String tag, int input) {
		input = 5;
		int added = input + input;
		return () -> System.out.println(tag + added);
	}

	private static MethodNode compiledHost(String name) throws IOException {
		try (InputStream in = LambdaCaptureBridgeEdgeCaseTest.class
			.getResourceAsStream("LambdaCaptureBridgeEdgeCaseTest.class")) {
			assertNotNull(in);
			ClassNode cn = new ClassNode();
			new ClassReader(in).accept(cn, 0);
			return cn.methods.stream().filter(m -> m.name.equals(name)).findFirst().orElseThrow();
		}
	}

	// ------------------------------------------------------------------ fixtures

	private static LambdaCaptureBridge.ParamSource[] planAddedIntCapture(MethodNode host, int addedSlot,
	                                                                     int hostParamEndSlot, boolean instance) {
		ClassNode cn = new ClassNode();
		cn.name = "com/example/Host";
		String hostKey = "M:" + host.name + host.desc;

		LambdaAligner.SyntheticInfo oldInfo = staticLambda(
			"lambda$run$0", "(Ljava/lang/String;)V", hostKey,
			List.of("Ljava/lang/String;"), List.of("tag"), List.of(0), hostParamEndSlot);
		LambdaAligner.SyntheticInfo newInfo = staticLambda(
			"lambda$run$0", "(Ljava/lang/String;I)V", hostKey,
			List.of("Ljava/lang/String;", "I"), List.of("tag", "added"), List.of(0, addedSlot), hostParamEndSlot);
		newInfo.hostMethod = host;
		return LambdaCaptureBridge.planBridge(oldInfo, newInfo, cn);
	}

	private static LambdaAligner.SyntheticInfo staticLambda(String name, String desc, String hostKey,
	                                                        List<String> captured, List<String> names,
	                                                        List<Integer> slots, int hostParamEndSlot) {
		LambdaAligner.SyntheticInfo info = new LambdaAligner.SyntheticInfo(
			name, desc, Opcodes.ACC_PRIVATE | Opcodes.ACC_STATIC | Opcodes.ACC_SYNTHETIC,
			desc.hashCode(), name, true);
		info.hostKey = hostKey;
		info.fiType = "java/lang/Runnable";
		info.samSig = "()V";
		info.instSig = "()V";
		info.captured = new ArrayList<>(captured);
		info.captureNames = new ArrayList<>(names);
		info.captureSlots = new ArrayList<>(slots);
		info.hostParamEndSlot = hostParamEndSlot;
		return info;
	}

	private static LambdaAligner.SyntheticInfo instanceLambda(String name, String desc, String hostKey,
	                                                          List<String> captured, List<String> names,
	                                                          List<Integer> slots, int hostParamEndSlot) {
		LambdaAligner.SyntheticInfo info = new LambdaAligner.SyntheticInfo(
			name, desc, Opcodes.ACC_PRIVATE | Opcodes.ACC_SYNTHETIC,
			desc.hashCode(), name, true);
		info.hostKey = hostKey;
		info.fiType = "java/lang/Runnable";
		info.samSig = "()V";
		info.instSig = "()V";
		info.captured = new ArrayList<>(captured);
		info.captureNames = new ArrayList<>(names);
		info.captureSlots = new ArrayList<>(slots);
		info.hostParamEndSlot = hostParamEndSlot;
		return info;
	}
}
