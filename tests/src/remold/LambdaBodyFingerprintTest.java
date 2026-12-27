package remold;

import org.junit.jupiter.api.Test;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

/**
 * {@link LambdaBodyFingerprint} 回归测试：覆盖 {@code TypeInsnNode} 匿名类屏蔽与 {@code NEWARRAY} 类型操作数。
 */
class LambdaBodyFingerprintTest {

	private static final String OWNER = "example/FpOwner";

	private static byte[] buildClassWithMethod(String name, String desc, java.util.function.Consumer<MethodVisitor> body) {
		ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_MAXS);
		cw.visit(Opcodes.V17, Opcodes.ACC_PUBLIC | Opcodes.ACC_SUPER, OWNER, null, "java/lang/Object", null);
		MethodVisitor mv = cw.visitMethod(Opcodes.ACC_PRIVATE | Opcodes.ACC_STATIC | Opcodes.ACC_SYNTHETIC,
			name, desc, null, null);
		mv.visitCode();
		body.accept(mv);
		mv.visitMaxs(0, 0);
		mv.visitEnd();
		cw.visitEnd();
		return cw.toByteArray();
	}

	@Test
	void typeInsnMasksUnstableAnonymousClassNames() {
		String method = "lambda$work$0";
		String desc = "()Ljava/lang/Object;";

		byte[] withAnon1 = buildClassWithMethod(method, desc, mv -> {
			mv.visitTypeInsn(Opcodes.NEW, OWNER + "$1");
			mv.visitInsn(Opcodes.DUP);
			mv.visitMethodInsn(Opcodes.INVOKESPECIAL, OWNER + "$1", "<init>", "()V", false);
			mv.visitTypeInsn(Opcodes.CHECKCAST, OWNER + "$1");
			mv.visitInsn(Opcodes.ARETURN);
		});
		byte[] withAnon2 = buildClassWithMethod(method, desc, mv -> {
			mv.visitTypeInsn(Opcodes.NEW, OWNER + "$2");
			mv.visitInsn(Opcodes.DUP);
			mv.visitMethodInsn(Opcodes.INVOKESPECIAL, OWNER + "$2", "<init>", "()V", false);
			mv.visitTypeInsn(Opcodes.CHECKCAST, OWNER + "$2");
			mv.visitInsn(Opcodes.ARETURN);
		});

		long fp1 = LambdaBodyFingerprint.bodyFingerprintForTest(withAnon1, method, desc);
		long fp2 = LambdaBodyFingerprint.bodyFingerprintForTest(withAnon2, method, desc);
		assertNotEquals(0L, fp1);
		assertEquals(fp1, fp2,
			"NEW/CHECKCAST referencing shifted anonymous class Owner$1 vs Owner$2 must produce the same body fingerprint");

		byte[] array1 = buildClassWithMethod(method, desc, mv -> {
			mv.visitInsn(Opcodes.ICONST_1);
			mv.visitTypeInsn(Opcodes.ANEWARRAY, OWNER + "$1");
			mv.visitInsn(Opcodes.ARETURN);
		});
		byte[] array2 = buildClassWithMethod(method, desc, mv -> {
			mv.visitInsn(Opcodes.ICONST_1);
			mv.visitTypeInsn(Opcodes.ANEWARRAY, OWNER + "$2");
			mv.visitInsn(Opcodes.ARETURN);
		});
		assertEquals(
			LambdaBodyFingerprint.bodyFingerprintForTest(array1, method, desc),
			LambdaBodyFingerprint.bodyFingerprintForTest(array2, method, desc),
			"ANEWARRAY on shifted anonymous class must produce the same body fingerprint");

		byte[] namedA = buildClassWithMethod(method, desc, mv -> {
			mv.visitTypeInsn(Opcodes.NEW, OWNER + "$HelperA");
			mv.visitInsn(Opcodes.DUP);
			mv.visitMethodInsn(Opcodes.INVOKESPECIAL, OWNER + "$HelperA", "<init>", "()V", false);
			mv.visitInsn(Opcodes.ARETURN);
		});
		byte[] namedB = buildClassWithMethod(method, desc, mv -> {
			mv.visitTypeInsn(Opcodes.NEW, OWNER + "$HelperB");
			mv.visitInsn(Opcodes.DUP);
			mv.visitMethodInsn(Opcodes.INVOKESPECIAL, OWNER + "$HelperB", "<init>", "()V", false);
			mv.visitInsn(Opcodes.ARETURN);
		});
		assertNotEquals(
			LambdaBodyFingerprint.bodyFingerprintForTest(namedA, method, desc),
			LambdaBodyFingerprint.bodyFingerprintForTest(namedB, method, desc),
			"distinct stable named inner classes must keep distinct body fingerprints");
	}

	@Test
	void newArrayDistinguishesPrimitiveElementTypes() {
		String method = "lambda$arr$0";
		String desc = "(I)Ljava/lang/Object;";

		byte[] intArr = buildClassWithMethod(method, desc, mv -> {
			mv.visitVarInsn(Opcodes.ILOAD, 0);
			mv.visitIntInsn(Opcodes.NEWARRAY, Opcodes.T_INT);
			mv.visitInsn(Opcodes.ARETURN);
		});
		byte[] longArr = buildClassWithMethod(method, desc, mv -> {
			mv.visitVarInsn(Opcodes.ILOAD, 0);
			mv.visitIntInsn(Opcodes.NEWARRAY, Opcodes.T_LONG);
			mv.visitInsn(Opcodes.ARETURN);
		});

		long fpInt = LambdaBodyFingerprint.bodyFingerprintForTest(intArr, method, desc);
		long fpLong = LambdaBodyFingerprint.bodyFingerprintForTest(longArr, method, desc);
		assertNotEquals(0L, fpInt);
		assertNotEquals(fpInt, fpLong,
			"NEWARRAY T_INT and NEWARRAY T_LONG must not collide to the same body fingerprint");
	}
}
