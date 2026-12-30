package remold;

import org.junit.jupiter.api.Test;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
import remold.ref.InitFix;

import java.lang.instrument.ClassDefinition;
import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Regression tests ensuring {@link RedefineEntryGate} discards pending {@link InitFix} patches
 * (without leaking them to subsequent rounds) when a malformed {@link ClassDefinition} is rejected
 * before reaching {@code Instrumentation.redefineClasses}.
 */
class BytecodeGatePendingDiscardTest {

	@Test
	void gateOneDiscardsPendingInitFixPatchWhenDefinitionIsRejected() {
		String internal = "probe/GatePendingSingle";
		byte[] v1 = sampleBytes(internal, false);
		byte[] v2 = sampleBytes(internal, true);
		Class<?> clazz = define(internal, v1);

		ClassDiffUtil.ClassDiff diff = ClassDiffUtil.diff(v1, v2);
		InitFix.transform(clazz, v2, diff);
		assertTrue(InitFix.requiresTwoPhase(clazz),
			"precondition: adding an initialized instance field must register a pending two-phase InitFix patch");

		byte[] truncated = Arrays.copyOf(v2, 16);
		RemoldAgent.RoundSkips skips = new RemoldAgent.RoundSkips();
		ClassDefinition admitted = RedefineEntryGate.gateOne(new ClassDefinition(clazz, truncated), skips);

		assertNull(admitted, "precondition: truncated bytecode must be rejected by RedefineEntryGate");
		assertFalse(InitFix.requiresTwoPhase(clazz),
			"pending InitFix patch must be discarded when RedefineEntryGate rejects the class");
	}

	@Test
	void gateBatchDiscardsOnlyRejectedClassPendingPatch() {
		String badInternal = "probe/GatePendingBatchBad";
		String goodInternal = "probe/GatePendingBatchGood";
		byte[] badV1 = sampleBytes(badInternal, false);
		byte[] badV2 = sampleBytes(badInternal, true);
		byte[] goodV1 = sampleBytes(goodInternal, false);
		byte[] goodV2 = sampleBytes(goodInternal, true);

		Class<?> badClass = define(badInternal, badV1);
		Class<?> goodClass = define(goodInternal, goodV1);

		try {
			InitFix.transform(badClass, badV2, ClassDiffUtil.diff(badV1, badV2));
			InitFix.transform(goodClass, goodV2, ClassDiffUtil.diff(goodV1, goodV2));
			assertTrue(InitFix.requiresTwoPhase(badClass));
			assertTrue(InitFix.requiresTwoPhase(goodClass));

			ClassDefinition badDef = new ClassDefinition(badClass, Arrays.copyOf(badV2, 16));
			ClassDefinition goodDef = new ClassDefinition(goodClass, goodV2);

			RemoldAgent.RoundSkips skips = new RemoldAgent.RoundSkips();
			List<ClassDefinition> admitted = RedefineEntryGate.gate(List.of(goodDef, badDef), skips);

			assertEquals(1, admitted.size());
			assertEquals(goodClass, admitted.get(0).getDefinitionClass());
			assertFalse(InitFix.requiresTwoPhase(badClass),
				"rejected class pending InitFix patch must be discarded");
			assertTrue(InitFix.requiresTwoPhase(goodClass),
				"admitted sibling class pending InitFix patch must remain intact");
		} finally {
			InitFix.discardPending(badClass);
			InitFix.discardPending(goodClass);
		}
	}

	private static byte[] sampleBytes(String internalName, boolean withAddedField) {
		ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_FRAMES | ClassWriter.COMPUTE_MAXS);
		cw.visit(Opcodes.V17, Opcodes.ACC_PUBLIC | Opcodes.ACC_SUPER, internalName, null, "java/lang/Object", null);
		cw.visitField(Opcodes.ACC_PUBLIC, "existing", "I", null, null).visitEnd();
		if (withAddedField) {
			cw.visitField(Opcodes.ACC_PUBLIC, "added", "I", null, null).visitEnd();
		}

		MethodVisitor ctor = cw.visitMethod(Opcodes.ACC_PUBLIC, "<init>", "()V", null, null);
		ctor.visitCode();
		ctor.visitVarInsn(Opcodes.ALOAD, 0);
		ctor.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false);
		ctor.visitVarInsn(Opcodes.ALOAD, 0);
		ctor.visitInsn(Opcodes.ICONST_1);
		ctor.visitFieldInsn(Opcodes.PUTFIELD, internalName, "existing", "I");
		if (withAddedField) {
			ctor.visitVarInsn(Opcodes.ALOAD, 0);
			ctor.visitIntInsn(Opcodes.BIPUSH, 42);
			ctor.visitFieldInsn(Opcodes.PUTFIELD, internalName, "added", "I");
		}
		ctor.visitInsn(Opcodes.RETURN);
		ctor.visitMaxs(0, 0);
		ctor.visitEnd();

		cw.visitEnd();
		return cw.toByteArray();
	}

	private static Class<?> define(String internalName, byte[] bytes) {
		String dotName = internalName.replace('/', '.');
		return new ClassLoader(BytecodeGatePendingDiscardTest.class.getClassLoader()) {
			Class<?> load() {
				return defineClass(dotName, bytes, 0, bytes.length);
			}
		}.load();
	}
}
