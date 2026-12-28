package remold.ref;

import org.junit.jupiter.api.Test;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import remold.InstanceTracker;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.ref.Reference;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Regression tests for {@link InitFixRuntimeDriver} edge cases:
 * <ol>
 *   <li>A failed receiver-less {@code @RemoldInit} producer evaluation must propagate its failure
 *       to dependent instance fields instead of letting them execute against an uninitialized field.</li>
 *   <li>Fused batch groups and their fallback path must skip {@code null} task slots cleanly
 *       rather than throwing {@link NullPointerException}.</li>
 * </ol>
 */
class InitFixRuntimeDriverEdgeCaseTest {

	public static final class ProducerDepHost {
		public int prod;
		public int dep;
	}

	private static byte[] buildFailingProducerPatchBytes() {
		String hostInternal = Type.getInternalName(ProducerDepHost.class);
		String patchInternal = hostInternal + "$$HotswapPatch";
		String hostDesc = "L" + hostInternal + ";";

		ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_MAXS | ClassWriter.COMPUTE_FRAMES);
		cw.visit(Opcodes.V11, Opcodes.ACC_PUBLIC | Opcodes.ACC_FINAL | Opcodes.ACC_SYNTHETIC,
			patchInternal, null, "java/lang/Object", null);

		// eval$prod(): throws IllegalStateException to simulate a failed receiver-less @RemoldInit producer
		MethodVisitor evalMv = cw.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "eval$prod", "()V", null, null);
		evalMv.visitCode();
		evalMv.visitTypeInsn(Opcodes.NEW, "java/lang/IllegalStateException");
		evalMv.visitInsn(Opcodes.DUP);
		evalMv.visitLdcInsn("producer boom");
		evalMv.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/IllegalStateException", "<init>", "(Ljava/lang/String;)V", false);
		evalMv.visitInsn(Opcodes.ATHROW);
		evalMv.visitMaxs(0, 0);
		evalMv.visitEnd();

		// init$prod(host): should never run because eval$prod failed
		MethodVisitor prodMv = cw.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "init$prod", "(" + hostDesc + ")V", null, null);
		prodMv.visitCode();
		prodMv.visitVarInsn(Opcodes.ALOAD, 0);
		prodMv.visitIntInsn(Opcodes.BIPUSH, 77);
		prodMv.visitFieldInsn(Opcodes.PUTFIELD, hostInternal, "prod", "I");
		prodMv.visitInsn(Opcodes.RETURN);
		prodMv.visitMaxs(0, 0);
		prodMv.visitEnd();

		// init$dep(host): depends on prod; must be skipped when eval$prod fails
		MethodVisitor depMv = cw.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "init$dep", "(" + hostDesc + ")V", null, null);
		depMv.visitCode();
		depMv.visitVarInsn(Opcodes.ALOAD, 0);
		depMv.visitIntInsn(Opcodes.BIPUSH, 99);
		depMv.visitFieldInsn(Opcodes.PUTFIELD, hostInternal, "dep", "I");
		depMv.visitInsn(Opcodes.RETURN);
		depMv.visitMaxs(0, 0);
		depMv.visitEnd();

		cw.visitEnd();
		return cw.toByteArray();
	}

	@Test
	void failedProducerEvalPropagatesDependencySkipToDependentInstanceFields() throws Throwable {
		ProducerDepHost inst = new ProducerDepHost();
		InstanceTracker.register(inst);

		InitFix.FieldPatchTask prodTask = new InitFix.FieldPatchTask("init$prod", "prod", false, Set.of());
		InitFix.FieldPatchTask depTask = new InitFix.FieldPatchTask("init$dep", "dep", false, Set.of("prod"));
		InitFix.PatchPlan plan = new InitFix.PatchPlan(
			List.of(prodTask, depTask),
			List.of(),
			Map.of(),
			Map.of(),
			List.of(),
			List.of(),
			Set.of("prod"),
			Map.of("prod", "eval$prod"));
		InitFix.PendingPatch patch = new InitFix.PendingPatch(
			plan, buildFailingProducerPatchBytes(), System.nanoTime(), false, Map.of());

		InitFixRuntimeDriver.applyPatch(ProducerDepHost.class, patch);

		assertEquals(0, inst.prod, "producer field must stay untouched when producer eval fails");
		assertEquals(0, inst.dep, "dependent instance field must be skipped when its producer eval failed");
		Map<String, String> ledger = InitFix.ledgerSnapshot(ProducerDepHost.class);
		assertFalse(ledger.containsKey("prod"), "@RemoldInit producer failure must not enter FieldLedger");
		assertTrue(ledger.containsKey("dep"), "skipped dependent field must be recorded in FieldLedger");
		assertTrue(ledger.get("dep").contains("dependency failed"),
			"ledger reason should attribute skip to failed dependency, got: " + ledger.get("dep"));

		Reference.reachabilityFence(inst);
	}

	// Helpers for fused-batch null-slot tests
	private static final List<boolean[]> RECORDED_ACTIVE = new ArrayList<>();
	private static final AtomicInteger FUSED_CALLS = new AtomicInteger();
	private static final AtomicInteger SINGLE_CALLS = new AtomicInteger();

	private static int recordingFusedBatch(
	 Object[] targets, int from, int to, boolean[] active, Throwable[] errOut, int[] errSlotOut) {
		FUSED_CALLS.incrementAndGet();
		RECORDED_ACTIVE.add(active.clone());
		return -1;
	}

	private static int throwingFusedBatch(
	 Object[] targets, int from, int to, boolean[] active, Throwable[] errOut, int[] errSlotOut) {
		FUSED_CALLS.incrementAndGet();
		throw new IllegalStateException("fused boom");
	}

	private static void countingSingleTask(Object target) {
		SINGLE_CALLS.incrementAndGet();
	}

	private static MethodHandle fusedHandle(String name) throws ReflectiveOperationException {
		return MethodHandles.lookup().findStatic(
			InitFixRuntimeDriverEdgeCaseTest.class,
			name,
			MethodType.methodType(int.class, Object[].class, int.class, int.class, boolean[].class, Throwable[].class, int[].class));
	}

	private static MethodHandle singleHandle() throws ReflectiveOperationException {
		return MethodHandles.lookup().findStatic(
			InitFixRuntimeDriverEdgeCaseTest.class,
			"countingSingleTask",
			MethodType.methodType(void.class, Object.class));
	}

	@Test
	void runFusedBatchGroupSkipsNullTaskSlotsWithoutNpe() throws Throwable {
		RECORDED_ACTIVE.clear();
		FUSED_CALLS.set(0);
		SINGLE_CALLS.set(0);

		InitFix.BoundInstanceTask validTask = new InitFix.BoundInstanceTask(
			"okField", Set.of(), singleHandle(), null, false);
		InitFix.BoundInstanceTask[] tasks = new InitFix.BoundInstanceTask[]{ null, validTask };
		InitFix.BoundFusedBatchGroup[] groups = new InitFix.BoundFusedBatchGroup[]{
			new InitFix.BoundFusedBatchGroup(fusedHandle("recordingFusedBatch"), new int[]{ 0, 1 })
		};

		Set<String> failed = new LinkedHashSet<>();
		Set<String> skipped = new LinkedHashSet<>();
		Map<String, String> reasons = new LinkedHashMap<>();

		InitFixRuntimeDriver.runIndependentInstanceTasks(
			ProducerDepHost.class, new Object[]{ new ProducerDepHost() }, tasks, groups,
			failed, skipped, reasons);

		assertEquals(1, FUSED_CALLS.get(), "fused batch should run once for the non-null slot");
		assertEquals(1, RECORDED_ACTIVE.size());
		assertArrayEquals(new boolean[]{ false, true }, RECORDED_ACTIVE.get(0),
			"null task slot must remain inactive while non-null slot stays active");
		assertTrue(failed.isEmpty());
		assertTrue(skipped.isEmpty());
	}

	@Test
	void runFusedBatchGroupSkipsInvokeWhenAllTaskSlotsAreNull() throws Throwable {
		RECORDED_ACTIVE.clear();
		FUSED_CALLS.set(0);

		InitFix.BoundInstanceTask[] tasks = new InitFix.BoundInstanceTask[]{ null, null };
		InitFix.BoundFusedBatchGroup[] groups = new InitFix.BoundFusedBatchGroup[]{
			new InitFix.BoundFusedBatchGroup(fusedHandle("recordingFusedBatch"), new int[]{ 0, 1 })
		};

		Set<String> failed = new LinkedHashSet<>();
		Set<String> skipped = new LinkedHashSet<>();
		Map<String, String> reasons = new LinkedHashMap<>();

		InitFixRuntimeDriver.runIndependentInstanceTasks(
			ProducerDepHost.class, new Object[]{ new ProducerDepHost() }, tasks, groups,
			failed, skipped, reasons);

		assertEquals(0, FUSED_CALLS.get(), "fused batch must not be invoked when all task slots are null");
		assertTrue(failed.isEmpty());
		assertTrue(skipped.isEmpty());
	}

	@Test
	void fallbackFusedGroupFromHandlesNullTaskSlotsCleanly() throws Throwable {
		FUSED_CALLS.set(0);
		SINGLE_CALLS.set(0);

		InitFix.BoundInstanceTask validTask = new InitFix.BoundInstanceTask(
			"okField", Set.of(), singleHandle(), null, false);
		InitFix.BoundInstanceTask[] tasks = new InitFix.BoundInstanceTask[]{ null, validTask };
		InitFix.BoundFusedBatchGroup[] groups = new InitFix.BoundFusedBatchGroup[]{
			new InitFix.BoundFusedBatchGroup(fusedHandle("throwingFusedBatch"), new int[]{ 0, 1 })
		};

		Set<String> failed = new LinkedHashSet<>();
		Set<String> skipped = new LinkedHashSet<>();
		Map<String, String> reasons = new LinkedHashMap<>();

		Object[] targets = new Object[]{ new ProducerDepHost(), new ProducerDepHost() };
		InitFixRuntimeDriver.runIndependentInstanceTasks(
			ProducerDepHost.class, targets, tasks, groups, failed, skipped, reasons);

		assertEquals(1, FUSED_CALLS.get());
		assertEquals(2, SINGLE_CALLS.get(), "fallback path must execute the non-null task for every target");
		assertTrue(failed.isEmpty());
		assertTrue(skipped.isEmpty());
	}
}
