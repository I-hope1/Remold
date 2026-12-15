package remold.ref.migration;

import remold.Reflect;
import remold.ref.InitFix;
import remold.migration.MigrationConfig;
import remold.migration.MigrationContext;
import remold.migration.MigrationFunction;
import remold.migration.MigrationReport;
import remold.migration.MigrationReport.Status;
import remold.migration.MigrationResult;
import remold.migration.MigrationResult.FieldKind;
import remold.migration.MigrationResult.FieldWrite;
import remold.migration.OldStateSnapshot;
import remold.util.LibTool;
import sun.misc.Unsafe;

import java.lang.instrument.ClassDefinition;
import java.lang.instrument.Instrumentation;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodType;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Function;

/**
 * Stage A-first execution engine for Custom Migration
 * ({@code docs/initfix/15-custom-migration-design.md} §4~§5).
 *
 * <p>Executes: Stage 0 (safety gates + exact schema binding) -> Stage A (old U new fields +
 * {@code $remold$migGen} marker + live V2 constructors) -> Stage B (linear heap enumeration via
 * {@link LibTool#getInstances} + window filtering + sandboxed compute/validate + optimistic source
 * re-verification + conditional CAS commit) -> Stage C (strict V2 schema convergence + JIT deopt).</p>
 */
@SuppressWarnings("removal")
public final class CustomMigrationEngine {

	private static final Unsafe UNSAFE = Reflect.UNSAFE;
	private static final ThreadLocal<Boolean> IN_MIGRATION = ThreadLocal.withInitial(() -> Boolean.FALSE);

	private CustomMigrationEngine() { }

	/** Returns true when called on a thread currently executing a Custom Migration function. */
	public static boolean isInCustomMigration() {
		return Boolean.TRUE.equals(IN_MIGRATION.get());
	}

	/** Guards hot-swap entry points against recursive re-entry from inside a MigrationFunction. */
	public static void assertNotInCustomMigration() {
		if (isInCustomMigration()) {
			throw new IllegalStateException("Recursive hot-swap inside Custom Migration is forbidden");
		}
	}

	@FunctionalInterface
	public interface RedefineOp {
		void redefine(Class<?> targetClass, byte[] bytes) throws Exception;

		static RedefineOp of(Instrumentation inst) {
			Objects.requireNonNull(inst, "instrumentation");
			return (clazz, bytes) -> inst.redefineClasses(new ClassDefinition(clazz, bytes));
		}
	}

	@FunctionalInterface
	public interface InstanceCollector {
		Object[] collect(Class<?> targetClass);

		static InstanceCollector defaultNative() {
			return LibTool::getInstances;
		}
	}

	public static final class GateVerdict {
		private final boolean allowed;
		private final boolean waivedNoReaders;
		private final String reason;

		private GateVerdict(boolean allowed, boolean waivedNoReaders, String reason) {
			this.allowed = allowed;
			this.waivedNoReaders = waivedNoReaders;
			this.reason = reason == null ? "" : reason;
		}

		public static GateVerdict pass() {
			return new GateVerdict(true, false, "");
		}

		public static GateVerdict waiveNoReaders(String reason) {
			return new GateVerdict(true, true, reason);
		}

		public static GateVerdict reject(String reason) {
			return new GateVerdict(false, false, reason);
		}

		public boolean allowed() { return allowed; }
		public boolean waivedNoReaders() { return waivedNoReaders; }
		public String reason() { return reason; }
	}

	@FunctionalInterface
	public interface SafetyGate {
		GateVerdict check(SchemaFingerprint.FieldDiff diff);

		/** Default conservative gate: permits added fields, rejects removed/type-changed fields. */
		static SafetyGate defaultConservative() {
			return diff -> {
				if (!diff.removed().isEmpty()) {
					return GateVerdict.reject("Removed field(s) require WAIVE_NO_READERS proof: "
						+ diff.removed().keySet());
				}
				if (!diff.typeChanged().isEmpty()) {
					return GateVerdict.reject("Field descriptor change is forbidden: "
						+ diff.typeChanged().keySet());
				}
				return GateVerdict.pass();
			};
		}
	}

	/** Executes full Stage 0 -> Stage A -> Stage B -> Stage C Custom Migration on a live class. */
	public static MigrationReport execute(
		Class<?> targetClass,
		byte[] oldBytes,
		byte[] newBytes,
		Instrumentation inst
	) {
		return execute(
			targetClass,
			oldBytes,
			newBytes,
			null,
			SafetyGate.defaultConservative(),
			RedefineOp.of(inst),
			InstanceCollector.defaultNative(),
			null
		);
	}

	/**
	 * Full execution entry with injectable super-bytecode resolver, safety gate, redefine op,
	 * instance collector, and optional post-Stage-A hook (used by deterministic concurrency/window tests).
	 */
	public static MigrationReport execute(
		Class<?> targetClass,
		byte[] oldBytes,
		byte[] newBytes,
		Function<String, byte[]> superResolver,
		SafetyGate safetyGate,
		RedefineOp redefineOp,
		InstanceCollector collector,
		Runnable afterStageAHook
	) {
		assertNotInCustomMigration();
		Objects.requireNonNull(targetClass, "targetClass");
		Objects.requireNonNull(oldBytes, "oldBytes");
		Objects.requireNonNull(newBytes, "newBytes");
		Objects.requireNonNull(redefineOp, "redefineOp");

		String className = targetClass.getName();
		SafetyGate gate = safetyGate != null ? safetyGate : SafetyGate.defaultConservative();
		InstanceCollector instCollector = collector != null ? collector : InstanceCollector.defaultNative();

		// ---- Stage 0: Safety gates & exact schema binding (zero side effects) ----
		SchemaFingerprint.FieldDiff diff = SchemaFingerprint.diffDeclaredInstanceFields(oldBytes, newBytes);
		GateVerdict verdict = gate.check(diff);
		if (!verdict.allowed()) {
			return MigrationReport.builder(className, Status.REJECTED_SAFETY_GATE)
				.reason(verdict.reason())
				.build();
		}
		if (!diff.removed().isEmpty() && !verdict.waivedNoReaders()) {
			return MigrationReport.builder(className, Status.REJECTED_SAFETY_GATE)
				.reason("Removed field(s) cannot be migrated without explicit WAIVE_NO_READERS verdict")
				.build();
		}

		MigrationBinder.BindResult bind = MigrationBinder.resolve(
			targetClass.getClassLoader(), className, oldBytes, newBytes, superResolver
		);
		if (bind.kind() != MigrationBinder.OutcomeKind.MATCHED) {
			Status status = mapBindFailure(bind.kind());
			return MigrationReport.builder(className, status)
				.schemas(bind.fromSchema(), bind.toSchema())
				.reason(bind.reason())
				.build();
		}

		MigrationBinder.ResolvedMigration resolved = bind.binding();
		MigrationConfig config = resolved.config();

		// Pre-Stage-A in-flight <clinit> guard: withhold before Stage A (consistent with TwoPhaseCoordinator).
		if (InitFix.isInitializationInFlight(targetClass)) {
			return MigrationReport.builder(className, Status.ABORTED_INITIALIZING)
				.schemas(bind.fromSchema(), bind.toSchema())
				.reason("<clinit> is in flight on another thread before Stage A; withheld")
				.stages(false, false)
				.build();
		}

		StageAMigrationSkeleton.BuiltSkeleton builtSkeleton;
		try {
			builtSkeleton = StageAMigrationSkeleton.buildWithGen(oldBytes, newBytes);
		} catch (Throwable t) {
			return MigrationReport.builder(className, Status.ABORTED_STAGE_A)
				.schemas(bind.fromSchema(), bind.toSchema())
				.reason("Failed to synthesize Stage A skeleton: " + t)
				.build();
		}
		final byte[] stageABytes = builtSkeleton.bytes();
		final int roundGenId = builtSkeleton.roundGenId();

		// ---- Stage A: Install old U new schema + $remold$migGen(roundGenId) + V2 constructors ----
		try {
			redefineOp.redefine(targetClass, stageABytes);
		} catch (Throwable t) {
			return MigrationReport.builder(className, Status.ABORTED_STAGE_A)
				.schemas(bind.fromSchema(), bind.toSchema())
				.reason("Stage A redefine failed: " + t)
				.stages(false, false)
				.build();
		}

		if (afterStageAHook != null) {
			afterStageAHook.run();
		}

		// ---- Stage B: Secondary <clinit> in-flight check + Uninitialized guard (Invariant 1) ----
		if (InitFix.isInitializationInFlight(targetClass)) {
			return MigrationReport.builder(className, Status.ABORTED_INITIALIZING)
				.schemas(bind.fromSchema(), bind.toSchema())
				.reason("<clinit> is in flight on another thread after Stage A; Stage C withheld")
				.stages(true, false)
				.build();
		}
		if (!InitFix.isInitialized(targetClass)) {
			return finishStageC(targetClass, newBytes, redefineOp, bind,
				Status.SKIPPED_UNINITIALIZED, "Class never initialized (Invariant 1)",
				0, 0, 0, 0, 0, 0, Collections.emptyList());
		}

		// Resolve field offsets on Stage A live class (old U new fields + $remold$migGen all coexist).
		Map<String, ResolvedField> readAccessors;
		Map<String, ResolvedField> writeAccessors;
		long markerOffset;
		try {
			Field markerField = targetClass.getDeclaredField(StageAMigrationSkeleton.MIGRATION_GEN_FIELD);
			markerOffset = UNSAFE.objectFieldOffset(markerField);
			readAccessors = resolveFieldOffsets(targetClass, resolved.readFields());
			writeAccessors = resolveFieldOffsets(targetClass, resolved.writeFields());
		} catch (Throwable t) {
			return MigrationReport.builder(className, Status.ABORTED_VALIDATION)
				.schemas(bind.fromSchema(), bind.toSchema())
				.reason("Failed to resolve Stage A field offsets: " + t)
				.stages(true, false)
				.build();
		}

		// Enumerate live instances via linear JVMTI heap scan (never FollowReferences).
		Object[] allInstances = instCollector.collect(targetClass);
		int totalScanned = allInstances == null ? 0 : allInstances.length;
		if (totalScanned == 0) {
			return finishStageC(targetClass, newBytes, redefineOp, bind,
				Status.SKIPPED_NO_INSTANCES, "", 0, 0, 0, 0, 0, 0, Collections.emptyList());
		}

		// Separate pre-existing instances (gen != roundGenId) from THIS round's Stage-A window instances (gen == roundGenId).
		List<Object> preExisting = new ArrayList<>(totalScanned);
		int windowSkipped = 0;
		for (Object obj : allInstances) {
			if (obj == null) continue;
			int gen = UNSAFE.getIntVolatile(obj, markerOffset);
			if (gen == roundGenId) {
				windowSkipped++;
			} else {
				preExisting.add(obj);
			}
		}
		if (preExisting.isEmpty()) {
			return finishStageC(targetClass, newBytes, redefineOp, bind,
				Status.SKIPPED_NO_INSTANCES, "Only Stage-A window instances present",
				totalScanned, windowSkipped, 0, 0, 0, 0, Collections.emptyList());
		}

		// Resource budget hard gates.
		if (preExisting.size() > config.maxInstances()) {
			return MigrationReport.builder(className, Status.REJECTED_BUDGET)
				.schemas(bind.fromSchema(), bind.toSchema())
				.reason("Instance count " + preExisting.size() + " exceeds maxInstances=" + config.maxInstances())
				.counts(totalScanned, windowSkipped, 0, 0, 0, 0)
				.stages(true, false)
				.build();
		}
		if (!config.chunked() && preExisting.size() > config.precomputeLimit()) {
			return MigrationReport.builder(className, Status.REJECTED_BUDGET)
				.schemas(bind.fromSchema(), bind.toSchema())
				.reason("Instance count " + preExisting.size()
					+ " exceeds strict precomputeLimit=" + config.precomputeLimit()
					+ " (enable chunked=true to opt into streaming mode)")
				.counts(totalScanned, windowSkipped, 0, 0, 0, 0)
				.stages(true, false)
				.build();
		}
		long estimatedBytes = preExisting.size() * (64L + readAccessors.size() * 32L);
		if (!config.chunked() && estimatedBytes > config.maxSnapshotBytes()) {
			return MigrationReport.builder(className, Status.REJECTED_BUDGET)
				.schemas(bind.fromSchema(), bind.toSchema())
				.reason("Estimated snapshot bytes " + estimatedBytes
					+ " exceed maxSnapshotBytes=" + config.maxSnapshotBytes())
				.counts(totalScanned, windowSkipped, 0, 0, 0, 0)
				.stages(true, false)
				.build();
		}

		// Link inline or programmatic migration function & optional once-per-round prepare action.
		MigrationFunction migrationFn;
		Callable<Object> prepareAction = config.prepareAction();
		try {
			if (resolved.isInline()) {
				migrationFn = bindInlineFunction(targetClass, resolved.inlineMethodName());
				if (resolved.inlinePrepareMethodName() != null) {
					prepareAction = bindInlinePrepare(targetClass, resolved.inlinePrepareMethodName());
				}
			} else {
				migrationFn = resolved.programmaticFunction();
			}
		} catch (LinkageError le) {
			return MigrationReport.builder(className, Status.ABORTED_LINKAGE)
				.schemas(bind.fromSchema(), bind.toSchema())
				.reason("LinkageError binding migration method: " + le)
				.counts(totalScanned, windowSkipped, 0, 0, 0, 0)
				.stages(true, false)
				.build();
		} catch (Throwable t) {
			return MigrationReport.builder(className, Status.ABORTED_VALIDATION)
				.schemas(bind.fromSchema(), bind.toSchema())
				.reason("Cannot bind migration method: " + t)
				.counts(totalScanned, windowSkipped, 0, 0, 0, 0)
				.stages(true, false)
				.build();
		}

		long deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(config.timeoutMs());
		ExecutorService worker = Executors.newSingleThreadExecutor(r -> {
			Thread t = new Thread(r, "remold-custom-migration");
			t.setDaemon(true);
			return t;
		});

		try {
			Object sharedState = null;
			if (prepareAction != null) {
				final Callable<Object> prep = prepareAction;
				Outcome<Object> prepOut = runSandboxed(worker, deadlineNanos, prep);
				if (prepOut.status != null) {
					return MigrationReport.builder(className, prepOut.status)
						.schemas(bind.fromSchema(), bind.toSchema())
						.reason("Prepare action failed: " + prepOut.error)
						.counts(totalScanned, windowSkipped, 0, 0, 1, 0)
						.stages(true, false)
						.addFailureSample("prepare: " + prepOut.error)
						.build();
				}
				sharedState = prepOut.value;
			}

			if (!config.chunked()) {
				return executeStrictMode(
					targetClass, newBytes, redefineOp, bind, config,
					readAccessors, writeAccessors, migrationFn, sharedState,
					preExisting, totalScanned, windowSkipped, worker, deadlineNanos
				);
			} else {
				return executeChunkedMode(
					targetClass, newBytes, redefineOp, bind, config,
					readAccessors, writeAccessors, migrationFn, sharedState,
					preExisting, totalScanned, windowSkipped, worker, deadlineNanos
				);
			}
		} finally {
			worker.shutdownNow();
		}
	}

	private static MigrationReport executeStrictMode(
		Class<?> targetClass,
		byte[] newBytes,
		RedefineOp redefineOp,
		MigrationBinder.BindResult bind,
		MigrationConfig config,
		Map<String, ResolvedField> readAccessors,
		Map<String, ResolvedField> writeAccessors,
		MigrationFunction migrationFn,
		Object sharedState,
		List<Object> preExisting,
		int totalScanned,
		int windowSkipped,
		ExecutorService worker,
		long deadlineNanos
	) {
		String className = targetClass.getName();
		int n = preExisting.size();
		List<SnapshotImpl> snapshots = new ArrayList<>(n);
		List<MigrationResult> results = new ArrayList<>(n);

		// Phase B-2 + B-3 + V1: compute & validate ALL instances before writing ANY instance (0 partial writes).
		for (int i = 0; i < n; i++) {
			Object obj = preExisting.get(i);
			SnapshotImpl snap = captureSnapshot(obj, readAccessors);
			snapshots.add(snap);

			final int idx = i;
			final MigrationContext ctx = new ContextImpl(
				className, bind.fromSchema(), bind.toSchema(), idx, n, deadlineNanos, sharedState
			);
			Outcome<MigrationResult> out = runSandboxed(worker, deadlineNanos, () -> migrationFn.migrate(snap, ctx));
			if (out.status != null) {
				return MigrationReport.builder(className, out.status)
					.schemas(bind.fromSchema(), bind.toSchema())
					.reason("Instance #" + idx + " failed before commit (0 instances written): " + out.error)
					.counts(totalScanned, windowSkipped, 0, 0, 1, 0)
					.stages(true, false)
					.addFailureSample("instance#" + idx + ": " + out.error)
					.build();
			}
			MigrationResult res = out.value;
			String valError = validateResult(res, writeAccessors);
			if (valError != null) {
				return MigrationReport.builder(className, Status.ABORTED_VALIDATION)
					.schemas(bind.fromSchema(), bind.toSchema())
					.reason("V1 validation failed on instance #" + idx + " (0 instances written): " + valError)
					.counts(totalScanned, windowSkipped, 0, 0, 1, 0)
					.stages(true, false)
					.addFailureSample("instance#" + idx + ": " + valError)
					.build();
			}
			results.add(res);
		}

		// Phase B-5: Optimistic source re-verification + conditional CAS commit.
		int migrated = 0;
		int conflictSkipped = 0;
		int retries = 0;
		List<String> samples = new ArrayList<>();

		for (int i = 0; i < n; i++) {
			Object obj = preExisting.get(i);
			SnapshotImpl snap = snapshots.get(i);
			MigrationResult res = results.get(i);

			CommitOutcome co = commitWithOptimisticReverify(
				obj, snap, res, i, n, className, bind, config,
				readAccessors, writeAccessors, migrationFn, sharedState, worker, deadlineNanos
			);
			retries += co.retriesUsed;
			if (co.abortStatus != null) {
				return MigrationReport.builder(className, co.abortStatus)
					.schemas(bind.fromSchema(), bind.toSchema())
					.reason("Aborted during retry on instance #" + i + ": " + co.error)
					.counts(totalScanned, windowSkipped, migrated, conflictSkipped, 1, retries)
					.stages(true, false)
					.addFailureSample("instance#" + i + ": " + co.error)
					.build();
			}
			if (co.conflictSkipped) {
				conflictSkipped++;
				if (samples.size() < 8) {
					samples.add("instance#" + i + ": source fields drifted after " + co.retriesUsed + " retries");
				}
			} else {
				migrated++;
			}
		}

		if (conflictSkipped > 0 && config.abortStageCOnConflict()) {
			MigrationReport.Builder rb = MigrationReport.builder(className, Status.ABORTED_CONFLICT)
				.schemas(bind.fromSchema(), bind.toSchema())
				.reason("Concurrent source mutation conflict on " + conflictSkipped + " instance(s); Stage C withheld")
				.counts(totalScanned, windowSkipped, migrated, conflictSkipped, 0, retries)
				.stages(true, false);
			for (String s : samples) rb.addFailureSample(s);
			return rb.build();
		}

		Status finalStatus = conflictSkipped > 0 ? Status.PARTIAL_COMMIT : Status.APPLIED;
		return finishStageC(targetClass, newBytes, redefineOp, bind, finalStatus,
			conflictSkipped > 0 ? "Committed with " + conflictSkipped + " conflict-skipped instance(s)" : "",
			totalScanned, windowSkipped, migrated, conflictSkipped, 0, retries, samples);
	}

	private static MigrationReport executeChunkedMode(
		Class<?> targetClass,
		byte[] newBytes,
		RedefineOp redefineOp,
		MigrationBinder.BindResult bind,
		MigrationConfig config,
		Map<String, ResolvedField> readAccessors,
		Map<String, ResolvedField> writeAccessors,
		MigrationFunction migrationFn,
		Object sharedState,
		List<Object> preExisting,
		int totalScanned,
		int windowSkipped,
		ExecutorService worker,
		long deadlineNanos
	) {
		String className = targetClass.getName();
		int n = preExisting.size();
		int chunkSize = config.chunkSize();
		int maxFailures = config.maxFailuresPerRound();

		int migrated = 0;
		int conflictSkipped = 0;
		int failed = 0;
		int retries = 0;
		List<String> samples = new ArrayList<>();

		for (int start = 0; start < n; start += chunkSize) {
			int end = Math.min(n, start + chunkSize);
			for (int i = start; i < end; i++) {
				Object obj = preExisting.get(i);
				SnapshotImpl snap = captureSnapshot(obj, readAccessors);
				final int idx = i;
				final MigrationContext ctx = new ContextImpl(
					className, bind.fromSchema(), bind.toSchema(), idx, n, deadlineNanos, sharedState
				);
				Outcome<MigrationResult> out = runSandboxed(worker, deadlineNanos, () -> migrationFn.migrate(snap, ctx));
				if (out.status == Status.ABORTED_LINKAGE || out.status == Status.ABORTED_TIMEOUT) {
					return MigrationReport.builder(className, out.status)
						.schemas(bind.fromSchema(), bind.toSchema())
						.reason("Chunked migration aborted on instance #" + idx + ": " + out.error)
						.counts(totalScanned, windowSkipped, migrated, conflictSkipped, failed + 1, retries)
						.stages(true, false)
						.addFailureSample("instance#" + idx + ": " + out.error)
						.build();
				}
				if (out.status != null) {
					failed++;
					if (samples.size() < 8) samples.add("instance#" + idx + ": " + out.error);
					if (failed >= maxFailures) {
						return buildFailureQuotaAbort(className, bind, totalScanned, windowSkipped,
							migrated, conflictSkipped, failed, retries, maxFailures, samples);
					}
					continue;
				}
				String valError = validateResult(out.value, writeAccessors);
				if (valError != null) {
					failed++;
					if (samples.size() < 8) samples.add("instance#" + idx + ": " + valError);
					if (failed >= maxFailures) {
						return buildFailureQuotaAbort(className, bind, totalScanned, windowSkipped,
							migrated, conflictSkipped, failed, retries, maxFailures, samples);
					}
					continue;
				}

				CommitOutcome co = commitWithOptimisticReverify(
					obj, snap, out.value, idx, n, className, bind, config,
					readAccessors, writeAccessors, migrationFn, sharedState, worker, deadlineNanos
				);
				retries += co.retriesUsed;
				if (co.abortStatus == Status.ABORTED_LINKAGE || co.abortStatus == Status.ABORTED_TIMEOUT) {
					return MigrationReport.builder(className, co.abortStatus)
						.schemas(bind.fromSchema(), bind.toSchema())
						.reason("Chunked migration retry aborted on instance #" + idx + ": " + co.error)
						.counts(totalScanned, windowSkipped, migrated, conflictSkipped, failed + 1, retries)
						.stages(true, false)
						.addFailureSample("instance#" + idx + ": " + co.error)
						.build();
				}
				if (co.abortStatus != null) {
					failed++;
					if (samples.size() < 8) samples.add("instance#" + idx + ": " + co.error);
					if (failed >= maxFailures) {
						return buildFailureQuotaAbort(className, bind, totalScanned, windowSkipped,
							migrated, conflictSkipped, failed, retries, maxFailures, samples);
					}
				} else if (co.conflictSkipped) {
					conflictSkipped++;
					if (samples.size() < 8) samples.add("instance#" + idx + ": concurrent source drift");
				} else {
					migrated++;
				}
			}
		}

		Status finalStatus = (failed > 0 || conflictSkipped > 0) ? Status.PARTIAL_COMMIT : Status.APPLIED;
		String reason = finalStatus == Status.PARTIAL_COMMIT
			? "Chunked partial commit (migrated=" + migrated + ", failed=" + failed
				+ ", conflictSkipped=" + conflictSkipped + ")"
			: "";
		return finishStageC(targetClass, newBytes, redefineOp, bind, finalStatus, reason,
			totalScanned, windowSkipped, migrated, conflictSkipped, failed, retries, samples);
	}

	private static MigrationReport buildFailureQuotaAbort(
		String className, MigrationBinder.BindResult bind,
		int totalScanned, int windowSkipped, int migrated, int conflictSkipped,
		int failed, int retries, int maxFailures, List<String> samples
	) {
		MigrationReport.Builder rb = MigrationReport.builder(className, Status.ABORTED_EXECUTION)
			.schemas(bind.fromSchema(), bind.toSchema())
			.reason("Chunked migration exceeded failure quota (" + failed + "/" + maxFailures + "); Stage C withheld")
			.counts(totalScanned, windowSkipped, migrated, conflictSkipped, failed, retries)
			.stages(true, false);
		for (String s : samples) rb.addFailureSample(s);
		return rb.build();
	}

	private static MigrationReport finishStageC(
		Class<?> targetClass,
		byte[] newBytes,
		RedefineOp redefineOp,
		MigrationBinder.BindResult bind,
		Status successStatus,
		String reason,
		int totalScanned,
		int windowSkipped,
		int migrated,
		int conflictSkipped,
		int failed,
		int retries,
		List<String> samples
	) {
		String className = targetClass.getName();
		try {
			redefineOp.redefine(targetClass, newBytes);
		} catch (Throwable t) {
			MigrationReport.Builder rb = MigrationReport.builder(className, Status.ABORTED_STAGE_C)
				.schemas(bind.fromSchema(), bind.toSchema())
				.reason("Stage C redefine failed (class remains at Stage A; restart required): " + t)
				.counts(totalScanned, windowSkipped, migrated, conflictSkipped, failed, retries)
				.stages(true, false);
			for (String s : samples) rb.addFailureSample(s);
			return rb.build();
		}
		MigrationReport.Builder rb = MigrationReport.builder(className, successStatus)
			.schemas(bind.fromSchema(), bind.toSchema())
			.reason(reason)
			.counts(totalScanned, windowSkipped, migrated, conflictSkipped, failed, retries)
			.stages(true, true);
		for (String s : samples) rb.addFailureSample(s);
		return rb.build();
	}

	// ---- Optimistic source re-verification & conditional CAS commit ----

	private static final class CommitOutcome {
		boolean conflictSkipped;
		int retriesUsed;
		Status abortStatus;
		String error;
	}

	private static CommitOutcome commitWithOptimisticReverify(
		Object obj,
		SnapshotImpl initialSnap,
		MigrationResult initialRes,
		int index,
		int total,
		String className,
		MigrationBinder.BindResult bind,
		MigrationConfig config,
		Map<String, ResolvedField> readAccessors,
		Map<String, ResolvedField> writeAccessors,
		MigrationFunction migrationFn,
		Object sharedState,
		ExecutorService worker,
		long deadlineNanos
	) {
		CommitOutcome out = new CommitOutcome();
		SnapshotImpl snap = initialSnap;
		MigrationResult res = initialRes;
		int maxRetries = config.maxRetries();

		for (int attempt = 0; attempt <= maxRetries; attempt++) {
			if (sourceFieldsStillMatch(obj, snap, readAccessors)) {
				applyConditionalWrites(obj, res, writeAccessors);
				return out;
			}
			if (attempt == maxRetries) {
				out.conflictSkipped = true;
				return out;
			}
			out.retriesUsed++;
			snap = captureSnapshot(obj, readAccessors);
			final SnapshotImpl retrySnap = snap;
			final MigrationContext ctx = new ContextImpl(
				className, bind.fromSchema(), bind.toSchema(), index, total, deadlineNanos, sharedState
			);
			Outcome<MigrationResult> retryOut = runSandboxed(worker, deadlineNanos,
				() -> migrationFn.migrate(retrySnap, ctx));
			if (retryOut.status != null) {
				out.abortStatus = retryOut.status;
				out.error = retryOut.error;
				return out;
			}
			String valError = validateResult(retryOut.value, writeAccessors);
			if (valError != null) {
				out.abortStatus = Status.ABORTED_VALIDATION;
				out.error = valError;
				return out;
			}
			res = retryOut.value;
		}
		out.conflictSkipped = true;
		return out;
	}

	private static boolean sourceFieldsStillMatch(
		Object obj, SnapshotImpl snap, Map<String, ResolvedField> readAccessors
	) {
		for (Map.Entry<String, ResolvedField> e : readAccessors.entrySet()) {
			String name = e.getKey();
			ResolvedField rf = e.getValue();
			if (rf.kind == FieldKind.REFERENCE) {
				Object live = UNSAFE.getObjectVolatile(obj, rf.offset);
				if (live != snap.refValues.get(name)) {
					return false;
				}
			} else {
				long liveBits = readPrimitiveRawBits(obj, rf);
				Long snapBits = snap.primBits.get(name);
				if (snapBits == null || liveBits != snapBits.longValue()) {
					return false;
				}
			}
		}
		return true;
	}

	/**
	 * Applies validated target field writes via conditional CAS (zero-value guard).
	 * Float and double always use raw-bits int/long CAS (never probing compareAndSetFloat/Double).
	 */
	private static void applyConditionalWrites(
		Object obj, MigrationResult result, Map<String, ResolvedField> writeAccessors
	) {
		for (FieldWrite w : result.writes().values()) {
			ResolvedField rf = writeAccessors.get(w.fieldName());
			long off = rf.offset;
			switch (w.kind()) {
				case INT:
				case FLOAT:
					UNSAFE.compareAndSwapInt(obj, off, 0, (int) w.rawBits());
					break;
				case LONG:
				case DOUBLE:
					UNSAFE.compareAndSwapLong(obj, off, 0L, w.rawBits());
					break;
				case REFERENCE:
					UNSAFE.compareAndSwapObject(obj, off, null, w.refValue());
					break;
				case BOOLEAN:
					if (!UNSAFE.getBooleanVolatile(obj, off)) {
						UNSAFE.putBooleanVolatile(obj, off, w.rawBits() != 0L);
					}
					break;
				case BYTE:
					if (UNSAFE.getByteVolatile(obj, off) == 0) {
						UNSAFE.putByteVolatile(obj, off, (byte) w.rawBits());
					}
					break;
				case SHORT:
					if (UNSAFE.getShortVolatile(obj, off) == 0) {
						UNSAFE.putShortVolatile(obj, off, (short) w.rawBits());
					}
					break;
				case CHAR:
					if (UNSAFE.getCharVolatile(obj, off) == 0) {
						UNSAFE.putCharVolatile(obj, off, (char) w.rawBits());
					}
					break;
			}
		}
	}

	// ---- Validation, sandboxed execution, and field reflection helpers ----

	private static String validateResult(MigrationResult result, Map<String, ResolvedField> writeAccessors) {
		if (result == null) {
			return "MigrationFunction returned null MigrationResult";
		}
		for (FieldWrite w : result.writes().values()) {
			ResolvedField target = writeAccessors.get(w.fieldName());
			if (target == null) {
				return "Target field '" + w.fieldName() + "' is not in declared writes whitelist";
			}
			if (target.kind != w.kind()) {
				return "Type mismatch for field '" + w.fieldName() + "': expected "
					+ target.kind + ", got " + w.kind();
			}
			if (target.kind == FieldKind.REFERENCE) {
				Object val = w.refValue();
				if (val != null && !target.fieldType.isInstance(val)) {
					return "Reference value of type " + val.getClass().getName()
						+ " is not assignable to field '" + w.fieldName()
						+ "' (" + target.fieldType.getName() + ")";
				}
			}
		}
		return null;
	}

	private static final class Outcome<T> {
		final T value;
		final Status status;
		final String error;

		Outcome(T value, Status status, String error) {
			this.value = value;
			this.status = status;
			this.error = error;
		}
	}

	private static <T> Outcome<T> runSandboxed(
		ExecutorService worker, long deadlineNanos, Callable<T> action
	) {
		long remaining = deadlineNanos - System.nanoTime();
		if (remaining <= 0L) {
			return new Outcome<>(null, Status.ABORTED_TIMEOUT, "Migration timeout budget exhausted");
		}
		Future<T> future = worker.submit(() -> {
			IN_MIGRATION.set(Boolean.TRUE);
			try {
				return action.call();
			} finally {
				IN_MIGRATION.set(Boolean.FALSE);
			}
		});
		try {
			T val = future.get(remaining, TimeUnit.NANOSECONDS);
			return new Outcome<>(val, null, null);
		} catch (TimeoutException te) {
			future.cancel(true);
			return new Outcome<>(null, Status.ABORTED_TIMEOUT, "MigrationFunction timed out");
		} catch (InterruptedException ie) {
			Thread.currentThread().interrupt();
			future.cancel(true);
			return new Outcome<>(null, Status.ABORTED_TIMEOUT, "Migration interrupted");
		} catch (ExecutionException ee) {
			Throwable cause = ee.getCause();
			if (cause instanceof LinkageError) {
				// Invariant 4: BootstrapMethodError whose cause is NOT LinkageError is isolated as execution error.
				if (cause instanceof BootstrapMethodError && !(cause.getCause() instanceof LinkageError)) {
					return new Outcome<>(null, Status.ABORTED_EXECUTION, cause.toString());
				}
				return new Outcome<>(null, Status.ABORTED_LINKAGE, cause.toString());
			}
			return new Outcome<>(null, Status.ABORTED_EXECUTION, cause == null ? ee.toString() : cause.toString());
		}
	}

	private static MigrationFunction bindInlineFunction(Class<?> targetClass, String methodName) throws Throwable {
		MethodType mt = MethodType.methodType(MigrationResult.class, OldStateSnapshot.class, MigrationContext.class);
		MethodHandle mh = Reflect.IMPL_LOOKUP.findStatic(targetClass, methodName, mt);
		return (oldState, ctx) -> {
			try {
				return (MigrationResult) mh.invoke(oldState, ctx);
			} catch (Exception | Error e) {
				throw e;
			} catch (Throwable t) {
				throw new RuntimeException(t);
			}
		};
	}

	private static Callable<Object> bindInlinePrepare(Class<?> targetClass, String methodName) throws Throwable {
		Method found = null;
		for (Method m : targetClass.getDeclaredMethods()) {
			if (methodName.equals(m.getName()) && m.getParameterCount() == 0) {
				found = m;
				break;
			}
		}
		if (found == null) {
			throw new NoSuchMethodError(targetClass.getName() + "." + methodName + "()");
		}
		MethodHandle mh = Reflect.IMPL_LOOKUP.unreflect(found);
		return () -> {
			try {
				return mh.invoke();
			} catch (Exception | Error e) {
				throw e;
			} catch (Throwable t) {
				throw new RuntimeException(t);
			}
		};
	}

	private static Status mapBindFailure(MigrationBinder.OutcomeKind kind) {
		switch (kind) {
			case NO_MIGRATION:         return Status.NO_MIGRATION;
			case SCHEMA_MISMATCH:      return Status.REJECTED_SCHEMA_MISMATCH;
			case CONFLICTING_BINDINGS: return Status.REJECTED_CONFLICTING_BINDINGS;
			case INVALID_BINDING:
			default:                   return Status.ABORTED_VALIDATION;
		}
	}

	private static final class ResolvedField {
		final String name;
		final FieldKind kind;
		final Class<?> fieldType;
		final long offset;

		ResolvedField(String name, FieldKind kind, Class<?> fieldType, long offset) {
			this.name = name;
			this.kind = kind;
			this.fieldType = fieldType;
			this.offset = offset;
		}
	}

	private static Map<String, ResolvedField> resolveFieldOffsets(
		Class<?> targetClass, Map<String, SchemaFingerprint.FieldSpec> specs
	) throws NoSuchFieldException {
		Map<String, ResolvedField> map = new LinkedHashMap<>();
		for (Map.Entry<String, SchemaFingerprint.FieldSpec> e : specs.entrySet()) {
			Field f = findFieldInHierarchy(targetClass, e.getKey());
			FieldKind kind = kindOf(f.getType());
			map.put(e.getKey(), new ResolvedField(e.getKey(), kind, f.getType(), UNSAFE.objectFieldOffset(f)));
		}
		return map;
	}

	private static Field findFieldInHierarchy(Class<?> clazz, String name) throws NoSuchFieldException {
		Class<?> cur = clazz;
		while (cur != null && cur != Object.class) {
			try {
				return cur.getDeclaredField(name);
			} catch (NoSuchFieldException ignored) {
				cur = cur.getSuperclass();
			}
		}
		throw new NoSuchFieldException(clazz.getName() + "." + name);
	}

	private static FieldKind kindOf(Class<?> type) {
		if (type == boolean.class) return FieldKind.BOOLEAN;
		if (type == byte.class) return FieldKind.BYTE;
		if (type == short.class) return FieldKind.SHORT;
		if (type == char.class) return FieldKind.CHAR;
		if (type == int.class) return FieldKind.INT;
		if (type == long.class) return FieldKind.LONG;
		if (type == float.class) return FieldKind.FLOAT;
		if (type == double.class) return FieldKind.DOUBLE;
		return FieldKind.REFERENCE;
	}

	private static SnapshotImpl captureSnapshot(Object obj, Map<String, ResolvedField> readAccessors) {
		Map<String, FieldKind> kinds = new LinkedHashMap<>(readAccessors.size() * 2);
		Map<String, Long> prims = new LinkedHashMap<>();
		Map<String, Object> refs = new LinkedHashMap<>();
		for (Map.Entry<String, ResolvedField> e : readAccessors.entrySet()) {
			String name = e.getKey();
			ResolvedField rf = e.getValue();
			kinds.put(name, rf.kind);
			if (rf.kind == FieldKind.REFERENCE) {
				refs.put(name, UNSAFE.getObjectVolatile(obj, rf.offset));
			} else {
				prims.put(name, readPrimitiveRawBits(obj, rf));
			}
		}
		return new SnapshotImpl(kinds, prims, refs);
	}

	private static long readPrimitiveRawBits(Object obj, ResolvedField rf) {
		switch (rf.kind) {
			case BOOLEAN: return UNSAFE.getBooleanVolatile(obj, rf.offset) ? 1L : 0L;
			case BYTE:    return UNSAFE.getByteVolatile(obj, rf.offset);
			case SHORT:   return UNSAFE.getShortVolatile(obj, rf.offset);
			case CHAR:    return UNSAFE.getCharVolatile(obj, rf.offset);
			case INT:     return UNSAFE.getIntVolatile(obj, rf.offset);
			case LONG:    return UNSAFE.getLongVolatile(obj, rf.offset);
			case FLOAT:   return Float.floatToRawIntBits(UNSAFE.getFloatVolatile(obj, rf.offset));
			case DOUBLE:  return Double.doubleToRawLongBits(UNSAFE.getDoubleVolatile(obj, rf.offset));
			default:      return 0L;
		}
	}

	private static final class SnapshotImpl implements OldStateSnapshot {
		final Map<String, FieldKind> kinds;
		final Map<String, Long> primBits;
		final Map<String, Object> refValues;

		SnapshotImpl(Map<String, FieldKind> kinds, Map<String, Long> primBits, Map<String, Object> refValues) {
			this.kinds = Collections.unmodifiableMap(kinds);
			this.primBits = Collections.unmodifiableMap(primBits);
			this.refValues = Collections.unmodifiableMap(refValues);
		}

		private long requirePrim(String name, FieldKind expected) {
			FieldKind actual = kinds.get(name);
			if (actual == null) {
				throw new IllegalArgumentException("Field '" + name + "' is not present in OldStateSnapshot");
			}
			if (actual != expected) {
				throw new IllegalArgumentException("Field '" + name + "' has kind " + actual
					+ ", not " + expected);
			}
			return primBits.get(name);
		}

		@Override public boolean hasField(String name) { return kinds.containsKey(name); }
		@Override public Set<String> fieldNames() { return kinds.keySet(); }
		@Override public boolean getBoolean(String name) { return requirePrim(name, FieldKind.BOOLEAN) != 0L; }
		@Override public byte getByte(String name) { return (byte) requirePrim(name, FieldKind.BYTE); }
		@Override public short getShort(String name) { return (short) requirePrim(name, FieldKind.SHORT); }
		@Override public char getChar(String name) { return (char) requirePrim(name, FieldKind.CHAR); }
		@Override public int getInt(String name) { return (int) requirePrim(name, FieldKind.INT); }
		@Override public long getLong(String name) { return requirePrim(name, FieldKind.LONG); }
		@Override public float getFloat(String name) { return Float.intBitsToFloat((int) requirePrim(name, FieldKind.FLOAT)); }
		@Override public double getDouble(String name) { return Double.longBitsToDouble(requirePrim(name, FieldKind.DOUBLE)); }

		@Override
		public Object getRef(String name) {
			FieldKind actual = kinds.get(name);
			if (actual == null) {
				throw new IllegalArgumentException("Field '" + name + "' is not present in OldStateSnapshot");
			}
			if (actual != FieldKind.REFERENCE) {
				throw new IllegalArgumentException("Field '" + name + "' is primitive (" + actual + "), not reference");
			}
			return refValues.get(name);
		}

		@Override
		public <T> T getRef(String name, Class<T> expectedType) {
			Object val = getRef(name);
			if (val == null) return null;
			if (!expectedType.isInstance(val)) {
				throw new ClassCastException("Field '" + name + "' holds " + val.getClass().getName()
					+ ", expected " + expectedType.getName());
			}
			return expectedType.cast(val);
		}
	}

	private static final class ContextImpl implements MigrationContext {
		private final String className;
		private final String fromSchema;
		private final String toSchema;
		private final int instanceIndex;
		private final int totalInstances;
		private final long deadlineNanos;
		private final Object sharedState;

		ContextImpl(String className, String fromSchema, String toSchema,
		            int instanceIndex, int totalInstances, long deadlineNanos, Object sharedState) {
			this.className = className;
			this.fromSchema = fromSchema;
			this.toSchema = toSchema;
			this.instanceIndex = instanceIndex;
			this.totalInstances = totalInstances;
			this.deadlineNanos = deadlineNanos;
			this.sharedState = sharedState;
		}

		@Override public String className() { return className; }
		@Override public String fromSchema() { return fromSchema; }
		@Override public String toSchema() { return toSchema; }
		@Override public int instanceIndex() { return instanceIndex; }
		@Override public int totalInstances() { return totalInstances; }
		@Override public long remainingNanos() { return Math.max(0L, deadlineNanos - System.nanoTime()); }
		@Override public Object sharedState() { return sharedState; }
	}
}
