package remold;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.objectweb.asm.AnnotationVisitor;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import remold.RemoldAgent.RedefineOutcome;
import remold.RemoldAgent.RoundSkips;
import remold.annotation.RemoldMigration;
import remold.migration.MigrationReport;
import remold.ref.migration.HotSwapCircuitBreaker;

import java.lang.instrument.ClassDefinition;
import java.lang.instrument.Instrumentation;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Regression tests ensuring {@link BatchHotswapExecutor} always routes batches containing a staged
 * Custom Migration plan through two-phase Stage A/B/C execution (matching
 * {@link DynamicRedefineExecutor}), even when {@code RemoldAgent.TWO_PHASE} is {@code false}.
 */
class BatchTwoPhaseCustomMigrationTest {

	private static final String INTERNAL = "probe/batchcm/TwoPhaseForceTarget";
	private static final String DOT = "probe.batchcm.TwoPhaseForceTarget";

	private final Instrumentation originalInstrumentation = RemoldAgent.getInstrumentation();
	private final RemoldAgent.Logger originalLogger = RemoldAgent.logger;
	private final boolean originalTwoPhase = RemoldAgent.TWO_PHASE;

	@BeforeEach
	void setup() {
		HotSwapCircuitBreaker.resetForTesting();
		TwoPhaseCoordinator.STAGE_C_OPERATION = null;
		RemoldAgent.logger = new RemoldAgent.Logger() {
			@Override public void log(String msg) { }
			@Override public void info(String msg) { }
			@Override public void warn(String msg) { }
			@Override public void error(String msg) { }
			@Override public void error(String msg, Throwable t) { }
		};
		clearAgentState();
	}

	@AfterEach
	void teardown() {
		TwoPhaseCoordinator.STAGE_C_OPERATION = null;
		RemoldAgent.TWO_PHASE = this.originalTwoPhase;
		RemoldAgent.swapInstrumentationForTest(this.originalInstrumentation);
		RemoldAgent.logger = this.originalLogger;
		HotSwapCircuitBreaker.resetForTesting();
		clearAgentState();
	}

	private static void clearAgentState() {
		RemoldAgent.loadedClassesMap.remove(DOT);
		RemoldAgent.bytecodeCache.remove(DOT);
		RemoldAgent.sourceBytecodeCache.remove(DOT);
		RemoldAgent.VM_POISONED_CLASSES.remove(DOT);
	}

	@Test
	void shouldUseTwoPhaseForcesTwoPhaseForCustomMigrationWhenFlagIsOff() {
		byte[] v1 = buildV1Class();
		byte[] v2 = buildV2ClassWithAddedFieldAndAnnotation();
		Class<?> target = new FixtureLoader().define(DOT, v1);

		assertFalse(BatchHotswapExecutor.shouldUseTwoPhase(List.of(new ClassDefinition(target, v2)), false),
			"Without a pending Custom Migration or InitFix requirement, two-phase should remain off");

		CustomMigrationCoordinator.PrepareVerdict verdict = CustomMigrationCoordinator.prepare(
			target, v1, v2, ignored -> null, false, new Class<?>[] { target }
		);
		assertEquals(CustomMigrationCoordinator.PrepareKind.READY, verdict.kind(),
			() -> "Expected READY, got: " + verdict.report());
		try {
			assertTrue(BatchHotswapExecutor.shouldUseTwoPhase(List.of(new ClassDefinition(target, v2)), false),
				"Staged Custom Migration must force two-phase even when twoPhaseEnabled=false");
		} finally {
			CustomMigrationCoordinator.discardPending(target);
		}
	}

	@Test
	void executeBatchRedefinitionsRunsTwoPhaseForCustomMigrationEvenWhenTwoPhaseFlagIsOff() {
		byte[] v1 = buildV1Class();
		byte[] v2 = buildV2ClassWithAddedFieldAndAnnotation();
		Class<?> target = new FixtureLoader().define(DOT, v1);

		CustomMigrationCoordinator.PrepareVerdict verdict = CustomMigrationCoordinator.prepare(
			target, v1, v2, ignored -> null, false, new Class<?>[] { target }
		);
		assertEquals(CustomMigrationCoordinator.PrepareKind.READY, verdict.kind(),
			() -> "Expected READY, got: " + verdict.report());

		List<ClassDefinition[]> redefineCalls = new ArrayList<>();
		RemoldAgent.swapInstrumentationForTest(recordingInstrumentation(redefineCalls));
		RemoldAgent.TWO_PHASE = false;

		try {
			RedefineOutcome outcome = BatchHotswapExecutor.executeBatchRedefinitions(
				List.of(new ClassDefinition(target, v2)),
				Map.of(DOT, v1),
				Set.of(DOT),
				Collections.emptyList(),
				new RoundSkips(),
				Collections.emptySet(),
				false
			);

			assertTrue(outcome.successful().contains(DOT), "Batch redefinition should succeed for target");
			assertEquals(2, redefineCalls.size(),
				"Custom Migration batch must execute Stage A and Stage C redefinitions even when TWO_PHASE=false");
			assertFalse(CustomMigrationCoordinator.hasPending(target),
				"Staged Custom Migration plan must be finalized and cleared (no leak)");
			MigrationReport report = CustomMigrationCoordinator.lastReport(target);
			assertNotNull(report, "Stage C finalization must record a MigrationReport");
			assertEquals(MigrationReport.Status.SKIPPED_UNINITIALIZED, report.status());
		} finally {
			CustomMigrationCoordinator.discardPending(target);
		}
	}

	@Test
	void executeBatchRedefinitionsStaysSinglePhaseWithoutCustomMigrationWhenTwoPhaseFlagIsOff() {
		byte[] v1 = buildV1Class();
		byte[] v2 = buildV1ClassWithMethod(2);
		Class<?> target = new FixtureLoader().define(DOT, v1);

		List<ClassDefinition[]> redefineCalls = new ArrayList<>();
		RemoldAgent.swapInstrumentationForTest(recordingInstrumentation(redefineCalls));
		RemoldAgent.TWO_PHASE = false;

		RedefineOutcome outcome = BatchHotswapExecutor.executeBatchRedefinitions(
			List.of(new ClassDefinition(target, v2)),
			Map.of(DOT, v1),
			Set.of(DOT),
			Collections.emptyList(),
			new RoundSkips(),
			Collections.emptySet(),
			false
		);

		assertTrue(outcome.successful().contains(DOT), "Single-phase batch redefinition should succeed");
		assertEquals(1, redefineCalls.size(),
			"Without a pending Custom Migration and with TWO_PHASE=false, batch should stay on single-phase fast path");
	}

	private static byte[] buildV1Class() {
		return buildV1ClassWithMethod(1);
	}

	private static byte[] buildV1ClassWithMethod(int constant) {
		ClassWriter cw = new ClassWriter(0);
		cw.visit(Opcodes.V17, Opcodes.ACC_PUBLIC, INTERNAL, null, "java/lang/Object", null);
		cw.visitField(Opcodes.ACC_PUBLIC, "oldVal", "I", null, null).visitEnd();
		MethodVisitor init = cw.visitMethod(Opcodes.ACC_PUBLIC, "<init>", "()V", null, null);
		init.visitCode();
		init.visitVarInsn(Opcodes.ALOAD, 0);
		init.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false);
		init.visitInsn(Opcodes.RETURN);
		init.visitMaxs(1, 1);
		init.visitEnd();

		MethodVisitor mv = cw.visitMethod(Opcodes.ACC_PUBLIC, "version", "()I", null, null);
		mv.visitCode();
		mv.visitIntInsn(Opcodes.BIPUSH, constant);
		mv.visitInsn(Opcodes.IRETURN);
		mv.visitMaxs(1, 1);
		mv.visitEnd();

		cw.visitEnd();
		return cw.toByteArray();
	}

	private static byte[] buildV2ClassWithAddedFieldAndAnnotation() {
		ClassWriter cw = new ClassWriter(0);
		cw.visit(Opcodes.V17, Opcodes.ACC_PUBLIC, INTERNAL, null, "java/lang/Object", null);
		cw.visitField(Opcodes.ACC_PUBLIC, "oldVal", "I", null, null).visitEnd();
		cw.visitField(Opcodes.ACC_PUBLIC, "newVal", "I", null, null).visitEnd();
		MethodVisitor init = cw.visitMethod(Opcodes.ACC_PUBLIC, "<init>", "()V", null, null);
		init.visitCode();
		init.visitVarInsn(Opcodes.ALOAD, 0);
		init.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false);
		init.visitInsn(Opcodes.RETURN);
		init.visitMaxs(1, 1);
		init.visitEnd();

		MethodVisitor mig = cw.visitMethod(
			Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC,
			"migrate",
			"(Lremold/migration/OldStateSnapshot;Lremold/migration/MigrationContext;)Lremold/migration/MigrationResult;",
			null,
			null
		);
		AnnotationVisitor av = mig.visitAnnotation(Type.getDescriptor(RemoldMigration.class), true);
		AnnotationVisitor reads = av.visitArray("reads");
		reads.visit(null, "oldVal:I");
		reads.visitEnd();
		AnnotationVisitor writes = av.visitArray("writes");
		writes.visit(null, "newVal:I");
		writes.visitEnd();
		av.visitEnd();
		mig.visitCode();
		mig.visitInsn(Opcodes.ACONST_NULL);
		mig.visitInsn(Opcodes.ARETURN);
		mig.visitMaxs(1, 2);
		mig.visitEnd();
		cw.visitEnd();
		return cw.toByteArray();
	}

	private static Instrumentation recordingInstrumentation(List<ClassDefinition[]> redefineCalls) {
		return (Instrumentation) Proxy.newProxyInstance(
			Instrumentation.class.getClassLoader(),
			new Class<?>[] { Instrumentation.class },
			(proxy, method, args) -> {
				if ("redefineClasses".equals(method.getName()) && args != null && args.length == 1) {
					redefineCalls.add((ClassDefinition[]) args[0]);
					return null;
				}
				if ("isModifiableClass".equals(method.getName()) || "isRedefineClassesSupported".equals(method.getName())) {
					return true;
				}
				return defaultValue(method.getReturnType());
			}
		);
	}

	private static Object defaultValue(Class<?> returnType) {
		if (returnType == boolean.class) return false;
		if (returnType == int.class) return 0;
		if (returnType == long.class) return 0L;
		if (returnType == Class[].class) return new Class<?>[0];
		return null;
	}

	private static final class FixtureLoader extends ClassLoader {
		FixtureLoader() {
			super(BatchTwoPhaseCustomMigrationTest.class.getClassLoader());
		}

		Class<?> define(String dotName, byte[] bytes) {
			return defineClass(dotName, bytes, 0, bytes.length);
		}
	}
}
