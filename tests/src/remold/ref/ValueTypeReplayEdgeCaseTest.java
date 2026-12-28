package remold.ref;

import org.junit.jupiter.api.Test;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.ConstantDynamic;
import org.objectweb.asm.Handle;
import org.objectweb.asm.Label;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import remold.ClassDiffUtil;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Regression tests for {@link ValueTypeReplay} edge cases:
 * conditional local-variable provenance, Kotlin nullable boxed component hashCode,
 * and ConstantDynamic stack width / fingerprinting.
 */
class ValueTypeReplayEdgeCaseTest {

	private static final String VEC = "test/Vec";
	private static final String VEC_DESC = "Ltest/Vec;";
	private static final String KT_BOX = "test/KtBox";
	private static final String KT_BOX_DESC = "Ltest/KtBox;";

	private static byte[] recordVecBytes() {
		ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_FRAMES);
		cw.visit(Opcodes.V17, Opcodes.ACC_PUBLIC | Opcodes.ACC_FINAL | Opcodes.ACC_RECORD,
			VEC, null, "java/lang/Record", null);
		cw.visitRecordComponent("x", "I", null).visitEnd();
		cw.visitField(Opcodes.ACC_PRIVATE | Opcodes.ACC_FINAL, "x", "I", null, null).visitEnd();

		MethodVisitor ctor = cw.visitMethod(Opcodes.ACC_PUBLIC, "<init>", "(I)V", null, null);
		ctor.visitCode();
		ctor.visitVarInsn(Opcodes.ALOAD, 0);
		ctor.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/Record", "<init>", "()V", false);
		ctor.visitVarInsn(Opcodes.ALOAD, 0);
		ctor.visitVarInsn(Opcodes.ILOAD, 1);
		ctor.visitFieldInsn(Opcodes.PUTFIELD, VEC, "x", "I");
		ctor.visitInsn(Opcodes.RETURN);
		ctor.visitMaxs(0, 0);
		ctor.visitEnd();

		Handle bsm = new Handle(Opcodes.H_INVOKESTATIC, "java/lang/runtime/ObjectMethods", "bootstrap",
			"(Ljava/lang/invoke/MethodHandles$Lookup;Ljava/lang/String;Ljava/lang/invoke/TypeDescriptor;Ljava/lang/Class;Ljava/lang/String;[Ljava/lang/invoke/MethodHandle;)Ljava/lang/Object;",
			false);
		Handle xGetter = new Handle(Opcodes.H_GETFIELD, VEC, "x", "I", false);

		MethodVisitor eq = cw.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_FINAL, "equals", "(Ljava/lang/Object;)Z", null, null);
		eq.visitCode();
		eq.visitVarInsn(Opcodes.ALOAD, 0);
		eq.visitVarInsn(Opcodes.ALOAD, 1);
		eq.visitInvokeDynamicInsn("equals", "(Ltest/Vec;Ljava/lang/Object;)Z", bsm, Type.getObjectType(VEC), "x", xGetter);
		eq.visitInsn(Opcodes.IRETURN);
		eq.visitMaxs(0, 0);
		eq.visitEnd();

		MethodVisitor hc = cw.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_FINAL, "hashCode", "()I", null, null);
		hc.visitCode();
		hc.visitVarInsn(Opcodes.ALOAD, 0);
		hc.visitInvokeDynamicInsn("hashCode", "(Ltest/Vec;)I", bsm, Type.getObjectType(VEC), "x", xGetter);
		hc.visitInsn(Opcodes.IRETURN);
		hc.visitMaxs(0, 0);
		hc.visitEnd();

		cw.visitEnd();
		return cw.toByteArray();
	}

	private static byte[] hostWithConditionalLocalStore(int xValue) {
		ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_FRAMES);
		cw.visit(Opcodes.V17, Opcodes.ACC_PUBLIC, "test/CondHost", null, "java/lang/Object", null);
		cw.visitField(Opcodes.ACC_PRIVATE, "v", VEC_DESC, null, null).visitEnd();

		MethodVisitor ctor = cw.visitMethod(Opcodes.ACC_PUBLIC, "<init>", "(ZLtest/Vec;)V", null, null);
		ctor.visitCode();
		ctor.visitVarInsn(Opcodes.ALOAD, 0);
		ctor.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false);
		// Vec tmp = fallback; if (cond) { tmp = new Vec(xValue); } this.v = tmp;
		ctor.visitVarInsn(Opcodes.ALOAD, 2);
		ctor.visitVarInsn(Opcodes.ASTORE, 3);
		Label afterIf = new Label();
		ctor.visitVarInsn(Opcodes.ILOAD, 1);
		ctor.visitJumpInsn(Opcodes.IFEQ, afterIf);
		ctor.visitTypeInsn(Opcodes.NEW, VEC);
		ctor.visitInsn(Opcodes.DUP);
		ctor.visitIntInsn(Opcodes.BIPUSH, xValue);
		ctor.visitMethodInsn(Opcodes.INVOKESPECIAL, VEC, "<init>", "(I)V", false);
		ctor.visitVarInsn(Opcodes.ASTORE, 3);
		ctor.visitLabel(afterIf);
		ctor.visitVarInsn(Opcodes.ALOAD, 0);
		ctor.visitVarInsn(Opcodes.ALOAD, 3);
		ctor.visitFieldInsn(Opcodes.PUTFIELD, "test/CondHost", "v", VEC_DESC);
		ctor.visitInsn(Opcodes.RETURN);
		ctor.visitMaxs(0, 0);
		ctor.visitEnd();

		cw.visitEnd();
		return cw.toByteArray();
	}

	private static byte[] hostWithUnconditionalLocalStore(int xValue) {
		ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_FRAMES);
		cw.visit(Opcodes.V17, Opcodes.ACC_PUBLIC, "test/UncondHost", null, "java/lang/Object", null);
		cw.visitField(Opcodes.ACC_PRIVATE, "v", VEC_DESC, null, null).visitEnd();

		MethodVisitor ctor = cw.visitMethod(Opcodes.ACC_PUBLIC, "<init>", "()V", null, null);
		ctor.visitCode();
		ctor.visitVarInsn(Opcodes.ALOAD, 0);
		ctor.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false);
		ctor.visitTypeInsn(Opcodes.NEW, VEC);
		ctor.visitInsn(Opcodes.DUP);
		ctor.visitIntInsn(Opcodes.BIPUSH, xValue);
		ctor.visitMethodInsn(Opcodes.INVOKESPECIAL, VEC, "<init>", "(I)V", false);
		ctor.visitVarInsn(Opcodes.ASTORE, 1);
		ctor.visitVarInsn(Opcodes.ALOAD, 0);
		ctor.visitVarInsn(Opcodes.ALOAD, 1);
		ctor.visitFieldInsn(Opcodes.PUTFIELD, "test/UncondHost", "v", VEC_DESC);
		ctor.visitInsn(Opcodes.RETURN);
		ctor.visitMaxs(0, 0);
		ctor.visitEnd();

		cw.visitEnd();
		return cw.toByteArray();
	}

	private static byte[] kotlinBoxedIntDataClassBytes() {
		ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_FRAMES);
		cw.visit(Opcodes.V17, Opcodes.ACC_PUBLIC | Opcodes.ACC_FINAL, KT_BOX, null, "java/lang/Object", null);
		cw.visitAnnotation("Lkotlin/Metadata;", true).visitEnd();
		cw.visitField(Opcodes.ACC_PRIVATE | Opcodes.ACC_FINAL, "x", "Ljava/lang/Integer;", null, null).visitEnd();

		MethodVisitor ctor = cw.visitMethod(Opcodes.ACC_PUBLIC, "<init>", "(Ljava/lang/Integer;)V", null, null);
		ctor.visitCode();
		ctor.visitVarInsn(Opcodes.ALOAD, 0);
		ctor.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false);
		ctor.visitVarInsn(Opcodes.ALOAD, 0);
		ctor.visitVarInsn(Opcodes.ALOAD, 1);
		ctor.visitFieldInsn(Opcodes.PUTFIELD, KT_BOX, "x", "Ljava/lang/Integer;");
		ctor.visitInsn(Opcodes.RETURN);
		ctor.visitMaxs(0, 0);
		ctor.visitEnd();

		MethodVisitor c1 = cw.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_FINAL, "component1", "()Ljava/lang/Integer;", null, null);
		c1.visitCode();
		c1.visitVarInsn(Opcodes.ALOAD, 0);
		c1.visitFieldInsn(Opcodes.GETFIELD, KT_BOX, "x", "Ljava/lang/Integer;");
		c1.visitInsn(Opcodes.ARETURN);
		c1.visitMaxs(0, 0);
		c1.visitEnd();

		MethodVisitor copy = cw.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_FINAL, "copy", "(Ljava/lang/Integer;)Ltest/KtBox;", null, null);
		copy.visitCode();
		copy.visitTypeInsn(Opcodes.NEW, KT_BOX);
		copy.visitInsn(Opcodes.DUP);
		copy.visitVarInsn(Opcodes.ALOAD, 1);
		copy.visitMethodInsn(Opcodes.INVOKESPECIAL, KT_BOX, "<init>", "(Ljava/lang/Integer;)V", false);
		copy.visitInsn(Opcodes.ARETURN);
		copy.visitMaxs(0, 0);
		copy.visitEnd();

		MethodVisitor eq = cw.visitMethod(Opcodes.ACC_PUBLIC, "equals", "(Ljava/lang/Object;)Z", null, null);
		eq.visitCode();
		Label notSame = new Label();
		Label isInst = new Label();
		Label eqOk = new Label();
		eq.visitVarInsn(Opcodes.ALOAD, 0);
		eq.visitVarInsn(Opcodes.ALOAD, 1);
		eq.visitJumpInsn(Opcodes.IF_ACMPNE, notSame);
		eq.visitInsn(Opcodes.ICONST_1);
		eq.visitInsn(Opcodes.IRETURN);
		eq.visitLabel(notSame);
		eq.visitVarInsn(Opcodes.ALOAD, 1);
		eq.visitTypeInsn(Opcodes.INSTANCEOF, KT_BOX);
		eq.visitJumpInsn(Opcodes.IFNE, isInst);
		eq.visitInsn(Opcodes.ICONST_0);
		eq.visitInsn(Opcodes.IRETURN);
		eq.visitLabel(isInst);
		eq.visitVarInsn(Opcodes.ALOAD, 1);
		eq.visitTypeInsn(Opcodes.CHECKCAST, KT_BOX);
		eq.visitVarInsn(Opcodes.ASTORE, 2);
		eq.visitVarInsn(Opcodes.ALOAD, 0);
		eq.visitFieldInsn(Opcodes.GETFIELD, KT_BOX, "x", "Ljava/lang/Integer;");
		eq.visitVarInsn(Opcodes.ALOAD, 2);
		eq.visitFieldInsn(Opcodes.GETFIELD, KT_BOX, "x", "Ljava/lang/Integer;");
		eq.visitMethodInsn(Opcodes.INVOKESTATIC, "kotlin/jvm/internal/Intrinsics", "areEqual", "(Ljava/lang/Object;Ljava/lang/Object;)Z", false);
		eq.visitJumpInsn(Opcodes.IFNE, eqOk);
		eq.visitInsn(Opcodes.ICONST_0);
		eq.visitInsn(Opcodes.IRETURN);
		eq.visitLabel(eqOk);
		eq.visitInsn(Opcodes.ICONST_1);
		eq.visitInsn(Opcodes.IRETURN);
		eq.visitMaxs(0, 0);
		eq.visitEnd();

		MethodVisitor hc = cw.visitMethod(Opcodes.ACC_PUBLIC, "hashCode", "()I", null, null);
		hc.visitCode();
		Label nonNull = new Label();
		Label done = new Label();
		hc.visitVarInsn(Opcodes.ALOAD, 0);
		hc.visitFieldInsn(Opcodes.GETFIELD, KT_BOX, "x", "Ljava/lang/Integer;");
		hc.visitJumpInsn(Opcodes.IFNONNULL, nonNull);
		hc.visitInsn(Opcodes.ICONST_0);
		hc.visitJumpInsn(Opcodes.GOTO, done);
		hc.visitLabel(nonNull);
		hc.visitVarInsn(Opcodes.ALOAD, 0);
		hc.visitFieldInsn(Opcodes.GETFIELD, KT_BOX, "x", "Ljava/lang/Integer;");
		hc.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/lang/Integer", "hashCode", "()I", false);
		hc.visitLabel(done);
		hc.visitInsn(Opcodes.IRETURN);
		hc.visitMaxs(0, 0);
		hc.visitEnd();

		cw.visitEnd();
		return cw.toByteArray();
	}

	private static byte[] hostWithKtBox(int xValue) {
		ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_FRAMES);
		cw.visit(Opcodes.V17, Opcodes.ACC_PUBLIC, "test/KtHost", null, "java/lang/Object", null);
		cw.visitField(Opcodes.ACC_PRIVATE, "box", KT_BOX_DESC, null, null).visitEnd();

		MethodVisitor ctor = cw.visitMethod(Opcodes.ACC_PUBLIC, "<init>", "()V", null, null);
		ctor.visitCode();
		ctor.visitVarInsn(Opcodes.ALOAD, 0);
		ctor.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false);
		ctor.visitVarInsn(Opcodes.ALOAD, 0);
		ctor.visitTypeInsn(Opcodes.NEW, KT_BOX);
		ctor.visitInsn(Opcodes.DUP);
		ctor.visitIntInsn(Opcodes.BIPUSH, xValue);
		ctor.visitMethodInsn(Opcodes.INVOKESTATIC, "java/lang/Integer", "valueOf", "(I)Ljava/lang/Integer;", false);
		ctor.visitMethodInsn(Opcodes.INVOKESPECIAL, KT_BOX, "<init>", "(Ljava/lang/Integer;)V", false);
		ctor.visitFieldInsn(Opcodes.PUTFIELD, "test/KtHost", "box", KT_BOX_DESC);
		ctor.visitInsn(Opcodes.RETURN);
		ctor.visitMaxs(0, 0);
		ctor.visitEnd();

		cw.visitEnd();
		return cw.toByteArray();
	}

	private static byte[] hostWithCondyLongArg(long bsmArg) {
		ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_FRAMES);
		cw.visit(Opcodes.V17, Opcodes.ACC_PUBLIC, "test/CondyHost", null, "java/lang/Object", null);
		cw.visitField(Opcodes.ACC_PRIVATE, "v", VEC_DESC, null, null).visitEnd();

		MethodVisitor ctor = cw.visitMethod(Opcodes.ACC_PUBLIC, "<init>", "()V", null, null);
		ctor.visitCode();
		ctor.visitVarInsn(Opcodes.ALOAD, 0);
		ctor.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false);
		ctor.visitVarInsn(Opcodes.ALOAD, 0);
		ctor.visitTypeInsn(Opcodes.NEW, VEC);
		ctor.visitInsn(Opcodes.DUP);
		Handle bsm = new Handle(Opcodes.H_INVOKESTATIC, "test/Bsm", "makeLong",
			"(Ljava/lang/invoke/MethodHandles$Lookup;Ljava/lang/String;Ljava/lang/Class;J)J", false);
		ctor.visitLdcInsn(new ConstantDynamic("_", "J", bsm, bsmArg));
		ctor.visitInsn(Opcodes.L2I);
		ctor.visitMethodInsn(Opcodes.INVOKESPECIAL, VEC, "<init>", "(I)V", false);
		ctor.visitFieldInsn(Opcodes.PUTFIELD, "test/CondyHost", "v", VEC_DESC);
		ctor.visitInsn(Opcodes.RETURN);
		ctor.visitMaxs(0, 0);
		ctor.visitEnd();

		cw.visitEnd();
		return cw.toByteArray();
	}

	@Test
	void conditionalLocalStoreIsNotAcceptedAsUnconditional() {
		Map<String, byte[]> bytes = Map.of(VEC, recordVecBytes());
		ClassDiffUtil.ClassDiff diff = ClassDiffUtil.diff(
			hostWithConditionalLocalStore(1),
			hostWithConditionalLocalStore(2));
		ValueTypeReplay.Plan plan = ValueTypeReplay.plan(diff, bytes::get, name -> false, true);
		assertFalse(plan.fields().containsKey("v"),
			"conditional local-variable store must not be accepted as an unconditional constant initializer");
	}

	@Test
	void unconditionalLocalStoreRemainsAccepted() {
		Map<String, byte[]> bytes = Map.of(VEC, recordVecBytes());
		ClassDiffUtil.ClassDiff diff = ClassDiffUtil.diff(
			hostWithUnconditionalLocalStore(1),
			hostWithUnconditionalLocalStore(2));
		ValueTypeReplay.Plan plan = ValueTypeReplay.plan(diff, bytes::get, name -> false, true);
		assertTrue(plan.fields().containsKey("v"),
			"straight-line local-variable store must still be accepted");
	}

	@Test
	void kotlinBoxedComponentInvokeVirtualHashCodeIsAccepted() {
		Map<String, byte[]> bytes = Map.of(KT_BOX, kotlinBoxedIntDataClassBytes());
		ClassDiffUtil.ClassDiff diff = ClassDiffUtil.diff(
			hostWithKtBox(1),
			hostWithKtBox(2));
		ValueTypeReplay.Plan plan = ValueTypeReplay.plan(diff, bytes::get, name -> false, true);
		assertTrue(plan.fields().containsKey("box"),
			"Kotlin data class with boxed primitive component calling Integer.hashCode() should be accepted, rejected="
			+ plan.rejected() + " details=" + plan.details());
	}

	@Test
	void constantDynamicSizeTwoAndDistinctBsmArgsAreNotCollapsed() {
		Map<String, byte[]> bytes = Map.of(VEC, recordVecBytes());
		ClassDiffUtil.ClassDiff diff = ClassDiffUtil.diff(
			hostWithCondyLongArg(1L),
			hostWithCondyLongArg(2L));
		ValueTypeReplay.Plan plan = ValueTypeReplay.plan(diff, bytes::get, name -> false, true);
		// ConstantDynamic is not a compile-time constant, so it must be detected as changed and rejected
		// rather than silently treated as identical ("not triggered").
		assertFalse(plan.fields().containsKey("v"));
		assertNotEquals(null, plan.rejected().get("v"),
			"distinct ConstantDynamic bootstrap arguments must produce distinct fingerprints and trigger rejection");
	}
}
