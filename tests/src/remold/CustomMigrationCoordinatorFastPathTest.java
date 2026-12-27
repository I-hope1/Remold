package remold;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.objectweb.asm.AnnotationVisitor;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import remold.annotation.RemoldMigration;
import remold.annotation.RemoldMigrationPrepare;
import remold.migration.MigrationReport;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Regression tests for {@link CustomMigrationCoordinator#prepare}'s annotation fast path:
 * malformed non-static {@link RemoldMigration} or {@link RemoldMigrationPrepare} methods must NOT
 * silently fall through as {@code NO_MIGRATION}; they must reach {@code MigrationBinder} and be
 * rejected fail-closed.
 */
class CustomMigrationCoordinatorFastPathTest {

	private static final String INTERNAL = "probe/cm/FastPathTarget";
	private static final String DOT = "probe.cm.FastPathTarget";

	private final RemoldAgent.Logger originalLogger = RemoldAgent.logger;
	private final List<String> warns = new ArrayList<>();

	@BeforeEach
	void installLogger() {
		RemoldAgent.logger = new RemoldAgent.Logger() {
			@Override public void log(String msg) { }
			@Override public void info(String msg) { }
			@Override public void warn(String msg) { warns.add(msg); }
			@Override public void error(String msg) { }
			@Override public void error(String msg, Throwable t) { }
		};
	}

	@AfterEach
	void restoreLogger() {
		RemoldAgent.logger = originalLogger;
	}

	@Test
	void nonStaticRemoldMigrationIsRejectedFailClosed() {
		byte[] oldBytes = buildBaseClass();
		Class<?> target = new FixtureLoader().define(DOT, oldBytes);
		byte[] newBytes = buildClassWithInstanceMethod(
			"migrate",
			"(Lremold/migration/MigrationContext;)V",
			Type.getDescriptor(RemoldMigration.class)
		);

		CustomMigrationCoordinator.PrepareVerdict verdict = CustomMigrationCoordinator.prepare(
			target, oldBytes, newBytes, ignored -> null, false, new Class<?>[] { target }
		);

		assertEquals(CustomMigrationCoordinator.PrepareKind.REJECTED, verdict.kind(),
			"non-static @RemoldMigration must be rejected fail-closed instead of bypassing as NO_MIGRATION");
		assertNotNull(verdict.report());
		assertNotEquals(MigrationReport.Status.NO_MIGRATION, verdict.report().status());
		assertNotNull(verdict.report().reason());
		assertTrue(verdict.report().reason().contains("must be static"),
			"rejection reason should explain static requirement, got: " + verdict.report().reason());
	}

	@Test
	void nonStaticRemoldMigrationPrepareIsRejectedFailClosed() {
		byte[] oldBytes = buildBaseClass();
		Class<?> target = new FixtureLoader().define(DOT, oldBytes);
		byte[] newBytes = buildClassWithInstanceMethod(
			"prepareState",
			"()Ljava/lang/Object;",
			Type.getDescriptor(RemoldMigrationPrepare.class)
		);

		CustomMigrationCoordinator.PrepareVerdict verdict = CustomMigrationCoordinator.prepare(
			target, oldBytes, newBytes, ignored -> null, false, new Class<?>[] { target }
		);

		assertEquals(CustomMigrationCoordinator.PrepareKind.REJECTED, verdict.kind(),
			"non-static @RemoldMigrationPrepare must be rejected fail-closed instead of bypassing as NO_MIGRATION");
		assertNotNull(verdict.report());
		assertNotEquals(MigrationReport.Status.NO_MIGRATION, verdict.report().status());
		assertNotNull(verdict.report().reason());
		assertTrue(verdict.report().reason().contains("must be static"),
			"rejection reason should explain static requirement, got: " + verdict.report().reason());
	}

	@Test
	void unannotatedClassTakesNoMigrationFastPath() {
		byte[] oldBytes = buildBaseClass();
		Class<?> target = new FixtureLoader().define(DOT, oldBytes);

		CustomMigrationCoordinator.PrepareVerdict verdict = CustomMigrationCoordinator.prepare(
			target, oldBytes, oldBytes, ignored -> null, false, new Class<?>[] { target }
		);

		assertEquals(CustomMigrationCoordinator.PrepareKind.NO_MIGRATION, verdict.kind());
		assertNull(verdict.report());
	}

	private static byte[] buildBaseClass() {
		ClassWriter cw = new ClassWriter(0);
		cw.visit(Opcodes.V17, Opcodes.ACC_PUBLIC, INTERNAL, null, "java/lang/Object", null);
		MethodVisitor init = cw.visitMethod(Opcodes.ACC_PUBLIC, "<init>", "()V", null, null);
		init.visitCode();
		init.visitVarInsn(Opcodes.ALOAD, 0);
		init.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false);
		init.visitInsn(Opcodes.RETURN);
		init.visitMaxs(1, 1);
		init.visitEnd();
		cw.visitEnd();
		return cw.toByteArray();
	}

	private static byte[] buildClassWithInstanceMethod(String methodName, String methodDesc, String annDesc) {
		ClassWriter cw = new ClassWriter(0);
		cw.visit(Opcodes.V17, Opcodes.ACC_PUBLIC, INTERNAL, null, "java/lang/Object", null);
		MethodVisitor init = cw.visitMethod(Opcodes.ACC_PUBLIC, "<init>", "()V", null, null);
		init.visitCode();
		init.visitVarInsn(Opcodes.ALOAD, 0);
		init.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false);
		init.visitInsn(Opcodes.RETURN);
		init.visitMaxs(1, 1);
		init.visitEnd();

		// Intentionally non-static (no ACC_STATIC) to exercise fail-closed validation.
		MethodVisitor mv = cw.visitMethod(Opcodes.ACC_PUBLIC, methodName, methodDesc, null, null);
		AnnotationVisitor av = mv.visitAnnotation(annDesc, true);
		if (av != null) {
			av.visitEnd();
		}
		mv.visitCode();
		if (methodDesc.endsWith(")V")) {
			mv.visitInsn(Opcodes.RETURN);
			mv.visitMaxs(0, 2);
		} else {
			mv.visitInsn(Opcodes.ACONST_NULL);
			mv.visitInsn(Opcodes.ARETURN);
			mv.visitMaxs(1, 1);
		}
		mv.visitEnd();
		cw.visitEnd();
		return cw.toByteArray();
	}

	private static final class FixtureLoader extends ClassLoader {
		FixtureLoader() {
			super(CustomMigrationCoordinatorFastPathTest.class.getClassLoader());
		}

		Class<?> define(String dotName, byte[] bytes) {
			return defineClass(dotName, bytes, 0, bytes.length);
		}
	}
}
