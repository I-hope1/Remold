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
import remold.migration.MigrationReport;
import remold.ref.migration.HotSwapCircuitBreaker;

import java.lang.instrument.ClassDefinition;
import java.lang.instrument.Instrumentation;
import java.lang.reflect.Proxy;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Regression tests for {@link TwoPhaseCoordinator} Custom Migration failure classification:
 * <ul>
 *   <li>Stage A redefine failures must invoke {@link CustomMigrationCoordinator#onStageAFailed}
 *       with the real {@link Throwable} so {@link InternalError} trips {@link HotSwapCircuitBreaker}
 *       and records {@link MigrationReport.Status#FATAL_JVM_INTERNAL}, while non-fatal failures
 *       record {@link MigrationReport.Status#ABORTED_STAGE_A}.</li>
 *   <li>Stage C redefine failures must propagate the real {@link Throwable} from
 *       {@link TwoPhaseCoordinator#applyRedefinitions} to
 *       {@link CustomMigrationCoordinator#onStageCFailed} instead of replacing it with a synthetic
 *       {@link IllegalStateException}, so {@link InternalError} trips {@link HotSwapCircuitBreaker}
 *       and non-fatal failures preserve their real cause in {@link MigrationReport#reason()}.</li>
 * </ul>
 */
class TwoPhaseCustomMigrationFailureTest {

	private static final String INTERNAL = "probe/twophase/CmFailTarget";
	private static final String DOT = "probe.twophase.CmFailTarget";

	private final Instrumentation originalInstrumentation = RemoldAgent.getInstrumentation();
	private final RemoldAgent.Logger originalLogger = RemoldAgent.logger;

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
		RemoldAgent.swapInstrumentationForTest(this.originalInstrumentation);
		RemoldAgent.logger = this.originalLogger;
		HotSwapCircuitBreaker.resetForTesting();
		clearAgentState();
	}

	private static void clearAgentState() {
		RemoldAgent.loadedClassesMap.remove(DOT);
		RemoldAgent.bytecodeCache.remove(DOT);
		RemoldAgent.VM_POISONED_CLASSES.remove(DOT);
	}

	@Test
	void stageAInternalErrorTripsCircuitBreakerAndRecordsFatalReport() {
		byte[] v1 = buildV1Class();
		byte[] v2 = buildV2ClassWithMigration();
		Class<?> target = new FixtureLoader().define(DOT, v1);
		RemoldAgent.loadedClassesMap.put(DOT, target);

		CustomMigrationCoordinator.PrepareVerdict verdict = CustomMigrationCoordinator.prepare(
			target, v1, v2, ignored -> null, false, new Class<?>[] { target }
		);
		assertEquals(CustomMigrationCoordinator.PrepareKind.READY, verdict.kind(),
			() -> "Expected READY, got: " + verdict.report());

		RemoldAgent.swapInstrumentationForTest(throwingInstrumentation(
			new InternalError("simulated JVMTI_ERROR_INTERNAL at Stage A")
		));

		RemoldAgent.RedefineOutcome outcome = TwoPhaseCoordinator.applyTwoPhase(
			List.of(new ClassDefinition(target, v2)),
			Map.of(DOT, v1),
			List.of(),
			new RemoldAgent.RoundSkips(),
			Set.of()
		);

		assertTrue(outcome.successful().isEmpty());
		assertFalse(CustomMigrationCoordinator.hasPending(target));
		assertTrue(CustomMigrationCoordinator.isCircuitBreakerOpen(),
			"Stage A InternalError must trip HotSwapCircuitBreaker");
		MigrationReport report = CustomMigrationCoordinator.lastReport(target);
		assertNotNull(report, "Stage A failure must record a MigrationReport");
		assertEquals(MigrationReport.Status.FATAL_JVM_INTERNAL, report.status());
		assertTrue(report.requiresJvmRestart());
		assertTrue(report.reason().contains("simulated JVMTI_ERROR_INTERNAL at Stage A"),
			"Report reason should preserve Stage A InternalError, got: " + report.reason());
	}

	@Test
	void stageANonFatalFailureRecordsAbortedStageAReportWithoutTrippingBreaker() {
		byte[] v1 = buildV1Class();
		byte[] v2 = buildV2ClassWithMigration();
		Class<?> target = new FixtureLoader().define(DOT, v1);
		RemoldAgent.loadedClassesMap.put(DOT, target);

		CustomMigrationCoordinator.PrepareVerdict verdict = CustomMigrationCoordinator.prepare(
			target, v1, v2, ignored -> null, false, new Class<?>[] { target }
		);
		assertEquals(CustomMigrationCoordinator.PrepareKind.READY, verdict.kind(),
			() -> "Expected READY, got: " + verdict.report());

		RemoldAgent.swapInstrumentationForTest(throwingInstrumentation(
			new UnsupportedOperationException("simulated Stage A unsupported")
		));

		RemoldAgent.RedefineOutcome outcome = TwoPhaseCoordinator.applyTwoPhase(
			List.of(new ClassDefinition(target, v2)),
			Map.of(DOT, v1),
			List.of(),
			new RemoldAgent.RoundSkips(),
			Set.of()
		);

		assertTrue(outcome.successful().isEmpty());
		assertFalse(CustomMigrationCoordinator.hasPending(target));
		assertFalse(CustomMigrationCoordinator.isCircuitBreakerOpen(),
			"Non-fatal Stage A failure must not trip HotSwapCircuitBreaker");
		MigrationReport report = CustomMigrationCoordinator.lastReport(target);
		assertNotNull(report, "Non-fatal Stage A failure must record a MigrationReport");
		assertEquals(MigrationReport.Status.ABORTED_STAGE_A, report.status());
		assertTrue(report.reason().contains("simulated Stage A unsupported"),
			"Report reason should preserve Stage A cause, got: " + report.reason());
	}

	@Test
	void stageCInternalErrorPreservesThrowableAndTripsCircuitBreaker() {
		byte[] v1 = buildV1Class();
		byte[] v2 = buildV2ClassWithMigration();
		Class<?> target = new FixtureLoader().define(DOT, v1);
		RemoldAgent.loadedClassesMap.put(DOT, target);

		CustomMigrationCoordinator.PrepareVerdict verdict = CustomMigrationCoordinator.prepare(
			target, v1, v2, ignored -> null, false, new Class<?>[] { target }
		);
		assertEquals(CustomMigrationCoordinator.PrepareKind.READY, verdict.kind(),
			() -> "Expected READY, got: " + verdict.report());

		// Stage A succeeds via mock Instrumentation; Stage B skips uninitialized class and proceeds;
		// Stage C throws InternalError via the STAGE_C_OPERATION seam.
		RemoldAgent.swapInstrumentationForTest(succeedingInstrumentation());
		TwoPhaseCoordinator.STAGE_C_OPERATION = defs -> {
			throw new InternalError("simulated JVMTI_ERROR_INTERNAL at Stage C");
		};

		RemoldAgent.RedefineOutcome outcome = TwoPhaseCoordinator.applyTwoPhase(
			List.of(new ClassDefinition(target, v2)),
			Map.of(DOT, v1),
			List.of(),
			new RemoldAgent.RoundSkips(),
			Set.of()
		);

		assertTrue(outcome.successful().isEmpty());
		assertFalse(CustomMigrationCoordinator.hasPending(target));
		assertTrue(CustomMigrationCoordinator.isCircuitBreakerOpen(),
			"Stage C InternalError must preserve Throwable and trip HotSwapCircuitBreaker");
		MigrationReport report = CustomMigrationCoordinator.lastReport(target);
		assertNotNull(report, "Stage C failure must record a MigrationReport");
		assertEquals(MigrationReport.Status.FATAL_JVM_INTERNAL, report.status());
		assertTrue(report.requiresJvmRestart());
		assertTrue(report.reason().contains("simulated JVMTI_ERROR_INTERNAL at Stage C"),
			"Report reason should preserve Stage C InternalError, got: " + report.reason());
	}

	@Test
	void stageCNonFatalFailurePreservesCauseInMigrationReport() {
		byte[] v1 = buildV1Class();
		byte[] v2 = buildV2ClassWithMigration();
		Class<?> target = new FixtureLoader().define(DOT, v1);
		RemoldAgent.loadedClassesMap.put(DOT, target);

		CustomMigrationCoordinator.PrepareVerdict verdict = CustomMigrationCoordinator.prepare(
			target, v1, v2, ignored -> null, false, new Class<?>[] { target }
		);
		assertEquals(CustomMigrationCoordinator.PrepareKind.READY, verdict.kind(),
			() -> "Expected READY, got: " + verdict.report());

		RemoldAgent.swapInstrumentationForTest(succeedingInstrumentation());
		TwoPhaseCoordinator.STAGE_C_OPERATION = defs -> {
			throw new UnsupportedOperationException("simulated Stage C unsupported");
		};

		RemoldAgent.RedefineOutcome outcome = TwoPhaseCoordinator.applyTwoPhase(
			List.of(new ClassDefinition(target, v2)),
			Map.of(DOT, v1),
			List.of(),
			new RemoldAgent.RoundSkips(),
			Set.of()
		);

		assertTrue(outcome.successful().isEmpty());
		assertFalse(CustomMigrationCoordinator.hasPending(target));
		assertFalse(CustomMigrationCoordinator.isCircuitBreakerOpen(),
			"Non-fatal Stage C failure must not trip HotSwapCircuitBreaker");
		MigrationReport report = CustomMigrationCoordinator.lastReport(target);
		assertNotNull(report, "Stage C failure must record a MigrationReport");
		assertEquals(MigrationReport.Status.ABORTED_STAGE_C, report.status());
		assertTrue(report.reason().contains("simulated Stage C unsupported"),
			"Report reason should preserve real Stage C cause, got: " + report.reason());
	}

	private static byte[] buildV1Class() {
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
		cw.visitEnd();
		return cw.toByteArray();
	}

	private static byte[] buildV2ClassWithMigration() {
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

	private static Instrumentation throwingInstrumentation(Throwable failure) {
		return (Instrumentation) Proxy.newProxyInstance(
			Instrumentation.class.getClassLoader(),
			new Class<?>[] { Instrumentation.class },
			(proxy, method, args) -> {
				if ("redefineClasses".equals(method.getName())) {
					throw failure;
				}
				return defaultValue(method.getReturnType());
			}
		);
	}

	private static Instrumentation succeedingInstrumentation() {
		return (Instrumentation) Proxy.newProxyInstance(
			Instrumentation.class.getClassLoader(),
			new Class<?>[] { Instrumentation.class },
			(proxy, method, args) -> defaultValue(method.getReturnType())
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
			super(TwoPhaseCustomMigrationFailureTest.class.getClassLoader());
		}

		Class<?> define(String dotName, byte[] bytes) {
			return defineClass(dotName, bytes, 0, bytes.length);
		}
	}
}
