package remold.ref.migration;

import remold.RedefineEntryGate;
import remold.Reflect;
import remold.evict.ReflectionCacheManager;
import remold.migration.MigrationConfig;
import remold.migration.MigrationConfig.RecoveryPolicy;
import remold.migration.MigrationContext;
import remold.migration.MigrationFunction;
import remold.migration.MigrationReport;
import remold.migration.MigrationReport.Status;
import remold.migration.MigrationResult;
import remold.migration.MigrationResult.FieldKind;
import remold.migration.MigrationResult.FieldWrite;
import remold.migration.OldStateSnapshot;
import remold.ref.InitFix;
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
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;
import java.util.function.Function;

/**
 * Stage A-first execution engine for Custom Migration
 * ({@code docs/initfix/15-custom-migration-design.md} §4~§5).
 *
 * <p>Executes:
 * <ol>
 *   <li>Global {@link HotSwapCircuitBreaker} gate + pre-flight {@link CrossLoaderConflictGate}
 *       (blocking structural redefinition before Stage A when {@code targetClass} or any loaded
 *       subclass collides with a same-named class in another defining {@link ClassLoader}) +
 *       {@code SystemDictionary} integrity probe;</li>
 *   <li>Stage 0 safety gates, exact schema binding, and active Stage A recovery-plan validation;</li>
 *   <li>Stage A installation (old U new fields + per-class isolated {@code $remold$migGen$<hash>}
 *       marker + live V2 constructors writing {@code +roundGenId} right after {@code super(...)});</li>
 *   <li>Stage B linear heap enumeration via {@link LibTool#getInstances}, 3-state per-instance
 *       commit protocol ({@code 0 -> -roundGenId -> zero-guarded CAS target fields -> +roundGenId}),
 *       optimistic source re-verification, and partial-taint detection;</li>
 *   <li>Stage C strict V2 schema convergence, layout-shift detection, and optional ledger/report
 *       commit hook with truthful failure reporting.</li>
 * </ol>
 */
@SuppressWarnings("removal")
public final class CustomMigrationEngine {

	private static final Unsafe UNSAFE = Reflect.UNSAFE;
	private static final ThreadLocal<Boolean> IN_MIGRATION = ThreadLocal.withInitial(() -> Boolean.FALSE);

	/** Single-flight lock serializing enhanced redefinitions against concurrent constant-pool races (JBR-10900). */
	private static final ReentrantLock REDEFINE_SERIAL_LOCK = new ReentrantLock();

	/**
	 * Weak-keyed active Stage A recovery ledger (Invariant 2: keys are weak {@code Class<?>},
	 * values hold zero {@code Class<?>}/{@code ClassLoader} references).
	 */
	private static final Map<Class<?>, StageASession> ACTIVE_SESSIONS =
		Collections.synchronizedMap(new WeakHashMap<>());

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

		/** Optional snapshot of all currently loaded classes for pre-flight cross-loader conflict checks. */
		default Class<?>[] allLoadedClasses() {
			return null;
		}

		static RedefineOp of(Instrumentation inst) {
			Objects.requireNonNull(inst, "instrumentation");
			return new RedefineOp() {
				@Override
				public void redefine(Class<?> clazz, byte[] bytes) throws Exception {
					redefineGated(inst, clazz, bytes);
				}

				@Override
				public Class<?>[] allLoadedClasses() {
					return inst.getAllLoadedClasses();
				}
			};
		}
	}

	private static void redefineGated(Instrumentation inst, Class<?> clazz, byte[] bytes) throws Exception {
		ClassDefinition gated = RedefineEntryGate.gateOne(new ClassDefinition(clazz, bytes));
		if (gated == null) {
			throw new IllegalArgumentException(
				"ClassDefinition rejected by RedefineEntryGate for " + (clazz == null ? "<null>" : clazz.getName()));
		}
		inst.redefineClasses(gated);
	}

	@FunctionalInterface
	public interface InstanceCollector {
		Object[] collect(Class<?> targetClass);

		static InstanceCollector defaultNative() {
			return LibTool::getInstances;
		}
	}

	/**
	 * Optional commit-phase lifecycle observer used by deterministic adversarial probes (CM-X21/CM-X22)
	 * to inspect or inject faults at exact boundaries of the 3-state per-instance commit protocol.
	 */
	public interface CommitObserver {
		default void afterMarkInProgress(Object instance, int roundGenId) { }
		default void afterFieldWrite(Object instance, String fieldName) { }
		default void beforeMarkCompleted(Object instance, int roundGenId) { }
	}

	/** Optional execution controls for pre-flight gates, commit observers, and report/ledger commit hooks. */
	public static final class ExecutionOptions {
		private static final ExecutionOptions DEFAULTS = builder().build();

		private final boolean enforceCrossLoaderGate;
		private final boolean enforceDictionaryProbe;
		private final CommitObserver commitObserver;
		private final Consumer<MigrationReport> reportCommitHook;

		private ExecutionOptions(Builder b) {
			this.enforceCrossLoaderGate = b.enforceCrossLoaderGate;
			this.enforceDictionaryProbe = b.enforceDictionaryProbe;
			this.commitObserver = b.commitObserver;
			this.reportCommitHook = b.reportCommitHook;
		}

		public static ExecutionOptions defaults() { return DEFAULTS; }
		public static Builder builder() { return new Builder(); }

		public boolean enforceCrossLoaderGate() { return enforceCrossLoaderGate; }
		public boolean enforceDictionaryProbe() { return enforceDictionaryProbe; }
		public CommitObserver commitObserver() { return commitObserver; }
		public Consumer<MigrationReport> reportCommitHook() { return reportCommitHook; }

		public static final class Builder {
			private boolean enforceCrossLoaderGate = true;
			private boolean enforceDictionaryProbe = true;
			private CommitObserver commitObserver;
			private Consumer<MigrationReport> reportCommitHook;

			private Builder() { }

			public Builder enforceCrossLoaderGate(boolean enforce) {
				this.enforceCrossLoaderGate = enforce;
				return this;
			}

			public Builder enforceDictionaryProbe(boolean enforce) {
				this.enforceDictionaryProbe = enforce;
				return this;
			}

			public Builder commitObserver(CommitObserver observer) {
				this.commitObserver = observer;
				return this;
			}

			public Builder reportCommitHook(Consumer<MigrationReport> hook) {
				this.reportCommitHook = hook;
				return this;
			}

			public ExecutionOptions build() {
				return new ExecutionOptions(this);
			}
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
			null,
			ExecutionOptions.defaults()
		);
	}

	/**
	 * Full execution entry with injectable super-bytecode resolver, safety gate, redefine op,
	 * instance collector, and optional post-Stage-A hook.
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
		return execute(
			targetClass, oldBytes, newBytes, superResolver, safetyGate, redefineOp,
			collector, afterStageAHook, ExecutionOptions.defaults()
		);
	}

	/**
	 * Stage-0 prepared migration plan shared by both standalone {@link #execute} and
	 * {@code CustomMigrationCoordinator} (production {@code RemoldAgent} / {@code TwoPhaseCoordinator} integration).
	 */
	public static final class PreparedPlan {
		final String className;
		final byte[] oldBytes;
		final byte[] newBytes;
		final byte[] stageABytes;
		final int roundGenId;
		final String markerFieldName;
		final SchemaFingerprint.FieldDiff diff;
		final MigrationBinder.BindResult bind;
		final String planFingerprint;
		final StageASession priorSession;
		final Set<Integer> priorCompletedGenIds;
		StageASession activeSession;
		Map<String, Long> stageALayoutOffsets = Collections.emptyMap();

		PreparedPlan(
			String className, byte[] oldBytes, byte[] newBytes, byte[] stageABytes,
			int roundGenId, String markerFieldName, SchemaFingerprint.FieldDiff diff,
			MigrationBinder.BindResult bind, String planFingerprint,
			StageASession priorSession, Set<Integer> priorCompletedGenIds
		) {
			this.className = className;
			this.oldBytes = oldBytes;
			this.newBytes = newBytes;
			this.stageABytes = stageABytes;
			this.roundGenId = roundGenId;
			this.markerFieldName = markerFieldName;
			this.diff = diff;
			this.bind = bind;
			this.planFingerprint = planFingerprint;
			this.priorSession = priorSession;
			this.priorCompletedGenIds = priorCompletedGenIds;
		}

		public byte[] stageABytes() { return stageABytes; }
		public int roundGenId() { return roundGenId; }
		public String markerFieldName() { return markerFieldName; }
		public Set<String> claimedWriteFields() { return bind.binding().writeFields().keySet(); }
		public MigrationBinder.BindResult bindResult() { return bind; }
	}

	/** Result of Stage-0 preparation: either a ready {@link PreparedPlan} or an early rejection/no-op {@link MigrationReport}. */
	public static final class PrepareOutcome {
		private final PreparedPlan plan;
		private final MigrationReport earlyReport;

		private PrepareOutcome(PreparedPlan plan, MigrationReport earlyReport) {
			this.plan = plan;
			this.earlyReport = earlyReport;
		}

		static PrepareOutcome ready(PreparedPlan plan) { return new PrepareOutcome(plan, null); }
		static PrepareOutcome early(MigrationReport report) { return new PrepareOutcome(null, report); }

		public boolean isReady() { return plan != null; }
		public PreparedPlan plan() { return plan; }
		public MigrationReport earlyReport() { return earlyReport; }
	}

	/** Result of Stage-B execution prior to Stage C convergence. */
	public static final class StageBOutcome {
		private final boolean proceedToStageC;
		private final Status successStatus;
		private final String reason;
		private final int totalScanned;
		private final int windowSkipped;
		private final int migrated;
		private final int conflictSkipped;
		private final int failed;
		private final int retries;
		private final int partialTainted;
		private final List<String> samples;
		private final MigrationReport abortReport;

		private StageBOutcome(
			boolean proceedToStageC, Status successStatus, String reason,
			int totalScanned, int windowSkipped, int migrated, int conflictSkipped,
			int failed, int retries, int partialTainted, List<String> samples,
			MigrationReport abortReport
		) {
			this.proceedToStageC = proceedToStageC;
			this.successStatus = successStatus;
			this.reason = reason;
			this.totalScanned = totalScanned;
			this.windowSkipped = windowSkipped;
			this.migrated = migrated;
			this.conflictSkipped = conflictSkipped;
			this.failed = failed;
			this.retries = retries;
			this.partialTainted = partialTainted;
			this.samples = samples == null ? Collections.emptyList() : samples;
			this.abortReport = abortReport;
		}

		static StageBOutcome proceed(
			Status successStatus, String reason, int totalScanned, int windowSkipped,
			int migrated, int conflictSkipped, int failed, int retries, int partialTainted, List<String> samples
		) {
			return new StageBOutcome(true, successStatus, reason, totalScanned, windowSkipped,
				migrated, conflictSkipped, failed, retries, partialTainted, samples, null);
		}

		static StageBOutcome abort(MigrationReport abortReport) {
			return new StageBOutcome(false, null, null, 0, 0, 0, 0, 0, 0, 0, null, abortReport);
		}

		public boolean proceedToStageC() { return proceedToStageC; }
		public MigrationReport abortReport() { return abortReport; }
	}

	/**
	 * Executes Stage 0 only (global circuit breaker, CompactObjectHeaders guard, dictionary probe,
	 * cross-loader conflict gate, safety gate, schema binding, recovery-plan validation, in-flight
	 * {@code <clinit>} guard, and Stage A skeleton synthesis) without calling {@code redefineClasses}.
	 */
	public static PrepareOutcome preparePlan(
		Class<?> targetClass,
		byte[] oldBytes,
		byte[] newBytes,
		Function<String, byte[]> superResolver,
		SafetyGate safetyGate,
		Class<?>[] allLoadedClasses,
		ExecutionOptions executionOptions
	) {
		assertNotInCustomMigration();
		Objects.requireNonNull(targetClass, "targetClass");
		Objects.requireNonNull(oldBytes, "oldBytes");
		Objects.requireNonNull(newBytes, "newBytes");

		String className = targetClass.getName();
		SafetyGate gate = safetyGate != null ? safetyGate : SafetyGate.defaultConservative();
		ExecutionOptions options = executionOptions != null ? executionOptions : ExecutionOptions.defaults();

		// ---- Global Hot-Swap Circuit Breaker Gate (CM-X28) ----
		HotSwapCircuitBreaker.TripState tripped = HotSwapCircuitBreaker.state();
		if (tripped != null) {
			return PrepareOutcome.early(MigrationReport.builder(className, Status.REJECTED_GLOBAL_CIRCUIT_OPEN)
				.reason("Global hot-swap circuit breaker is open (cause=" + tripped.causeStatus()
					+ ": " + tripped.reason() + "); JVM restart required")
				.build());
		}

		// ---- Stage 0a: Dictionary integrity probe (trips global breaker if already poisoned) ----
		if (options.enforceDictionaryProbe()) {
			String poisoned = CrossLoaderConflictGate.detectDictionaryPoisoning(targetClass);
			if (poisoned != null) {
				HotSwapCircuitBreaker.trip(Status.FATAL_DICTIONARY_POISONED, poisoned);
				return PrepareOutcome.early(MigrationReport.builder(className, Status.FATAL_DICTIONARY_POISONED)
					.reason(poisoned + "; global hot-swap circuit breaker tripped, JVM restart required")
					.build());
			}
		}

		// ---- Stage 0b: Compact Object Headers pre-flight guard (JBR-10785) ----
		String compactHeadersRisk = CrossLoaderConflictGate.detectCompactObjectHeadersRisk();
		if (compactHeadersRisk != null) {
			return PrepareOutcome.early(MigrationReport.builder(className, Status.REJECTED_UNSUPPORTED_JVM_OPTION)
				.reason(compactHeadersRisk)
				.build());
		}

		// ---- Stage 0c: Pre-flight Cross-ClassLoader Duplicate-Name Gate (target + all loaded subclasses) ----
		if (options.enforceCrossLoaderGate()) {
			CrossLoaderConflictGate.Conflict conflict =
				CrossLoaderConflictGate.findConflict(targetClass, allLoadedClasses);
			if (conflict != null) {
				return PrepareOutcome.early(MigrationReport.builder(className, Status.REJECTED_CROSS_LOADER_CONFLICT)
					.reason(conflict.describe())
					.build());
			}
		}

		// ---- Stage 0d: Safety gates & exact schema binding (zero side effects) ----
		SchemaFingerprint.FieldDiff diff = SchemaFingerprint.diffDeclaredInstanceFields(oldBytes, newBytes);
		GateVerdict verdict = gate.check(diff);
		if (!verdict.allowed()) {
			return PrepareOutcome.early(MigrationReport.builder(className, Status.REJECTED_SAFETY_GATE)
				.reason(verdict.reason())
				.build());
		}
		if (!diff.removed().isEmpty() && !verdict.waivedNoReaders()) {
			return PrepareOutcome.early(MigrationReport.builder(className, Status.REJECTED_SAFETY_GATE)
				.reason("Removed field(s) cannot be migrated without explicit WAIVE_NO_READERS verdict")
				.build());
		}

		MigrationBinder.BindResult bind = MigrationBinder.resolve(
			targetClass.getClassLoader(), className, oldBytes, newBytes, superResolver
		);
		if (bind.kind() != MigrationBinder.OutcomeKind.MATCHED) {
			Status status = mapBindFailure(bind.kind());
			return PrepareOutcome.early(MigrationReport.builder(className, status)
				.schemas(bind.fromSchema(), bind.toSchema())
				.reason(bind.reason())
				.build());
		}

		MigrationBinder.ResolvedMigration resolved = bind.binding();
		MigrationConfig config = resolved.config();
		String planFingerprint = computePlanFingerprint(resolved);

		// ---- Stage 0e: Active Stage A recovery-plan validation (CM-X23 & CM-X24) ----
		StageASession activeSession = ACTIVE_SESSIONS.get(targetClass);
		Set<Integer> priorCompletedGenIds = Collections.emptySet();
		if (activeSession != null) {
			if (activeSession.toSchema.equals(bind.fromSchema()) && !activeSession.hadPartialCommits) {
				ACTIVE_SESSIONS.remove(targetClass);
				activeSession = null;
			} else if (!activeSession.toSchema.equals(bind.toSchema())) {
				if (activeSession.hadPartialCommits || activeSession.hadWindowInstances) {
					return PrepareOutcome.early(MigrationReport.builder(className, Status.REJECTED_RECOVERY_PLAN_DRIFT)
						.schemas(bind.fromSchema(), bind.toSchema())
						.reason("Cannot switch target schema from " + activeSession.toSchema
							+ " to " + bind.toSchema()
							+ " after prior Stage A already committed partial instances or constructed V2 window instances")
						.stages(true, false)
						.build());
				}
				ACTIVE_SESSIONS.remove(targetClass);
				activeSession = null;
			} else {
				if (activeSession.hadPartialCommits
					&& !activeSession.planFingerprint.equals(planFingerprint)
					&& config.recoveryPolicy() == RecoveryPolicy.STRICT_SAME_PLAN) {
					return PrepareOutcome.early(MigrationReport.builder(className, Status.REJECTED_RECOVERY_PLAN_DRIFT)
						.schemas(bind.fromSchema(), bind.toSchema())
						.reason("Prior Stage A already committed partial instances under a different migration plan; "
							+ "opt into RecoveryPolicy.RESUME_PARTIAL to skip already-completed instances and migrate remaining ones")
						.stages(true, false)
						.build());
				}
				priorCompletedGenIds = new HashSet<>(activeSession.completedGenIds);
			}
		}

		// Pre-Stage-A in-flight <clinit> guard: withhold before Stage A (consistent with TwoPhaseCoordinator).
		if (InitFix.isInitializationInFlight(targetClass)) {
			return PrepareOutcome.early(MigrationReport.builder(className, Status.ABORTED_INITIALIZING)
				.schemas(bind.fromSchema(), bind.toSchema())
				.reason("<clinit> is in flight on another thread before Stage A; withheld")
				.stages(false, false)
				.build());
		}

		StageAMigrationSkeleton.BuiltSkeleton builtSkeleton;
		try {
			builtSkeleton = StageAMigrationSkeleton.buildWithGen(oldBytes, newBytes);
		} catch (Throwable t) {
			return PrepareOutcome.early(MigrationReport.builder(className, Status.ABORTED_STAGE_A)
				.schemas(bind.fromSchema(), bind.toSchema())
				.reason("Failed to synthesize Stage A skeleton: " + t)
				.build());
		}

		return PrepareOutcome.ready(new PreparedPlan(
			className, oldBytes, newBytes, builtSkeleton.bytes(),
			builtSkeleton.roundGenId(), builtSkeleton.markerFieldName(),
			diff, bind, planFingerprint, activeSession, priorCompletedGenIds
		));
	}

	/** Records Stage A landing for an externally orchestrated redefine (e.g. {@code TwoPhaseCoordinator}). */
	public static void onStageALanded(Class<?> targetClass, PreparedPlan plan) {
		StageASession session = plan.priorSession != null
			? plan.priorSession
			: new StageASession(plan.bind.fromSchema(), plan.bind.toSchema(), plan.planFingerprint);
		plan.activeSession = session;
		ACTIVE_SESSIONS.put(targetClass, session);
		evictReflectionCachesQuietly(targetClass);
	}

	/** Classifies a Stage A redefine failure, tripping the global breaker on InternalError or Dictionary poisoning. */
	public static MigrationReport classifyStageAFailure(
		Class<?> targetClass, PreparedPlan plan, Throwable failure, ExecutionOptions executionOptions
	) {
		ExecutionOptions options = executionOptions != null ? executionOptions : ExecutionOptions.defaults();
		if (failure instanceof InternalError) {
			String msg = "Stage A redefine hit JVMTI_ERROR_INTERNAL / InternalError: " + failure;
			HotSwapCircuitBreaker.trip(Status.FATAL_JVM_INTERNAL, msg);
			return MigrationReport.builder(plan.className, Status.FATAL_JVM_INTERNAL)
				.schemas(plan.bind.fromSchema(), plan.bind.toSchema())
				.reason(msg + "; global hot-swap circuit breaker tripped, JVM restart required")
				.stages(false, false)
				.build();
		}
		if (options.enforceDictionaryProbe()) {
			String poisoned = CrossLoaderConflictGate.detectDictionaryPoisoning(targetClass);
			if (poisoned != null) {
				HotSwapCircuitBreaker.trip(Status.FATAL_DICTIONARY_POISONED, poisoned);
				return MigrationReport.builder(plan.className, Status.FATAL_DICTIONARY_POISONED)
					.schemas(plan.bind.fromSchema(), plan.bind.toSchema())
					.reason(poisoned + " (Stage A failure: " + failure
						+ "); global hot-swap circuit breaker tripped, JVM restart required")
					.stages(false, false)
					.build();
			}
		}
		return MigrationReport.builder(plan.className, Status.ABORTED_STAGE_A)
			.schemas(plan.bind.fromSchema(), plan.bind.toSchema())
			.reason("Stage A redefine failed: " + failure)
			.stages(false, false)
			.build();
	}

	/**
	 * Executes Stage B (secondary {@code <clinit>} guard, uninitialized guard, heap enumeration,
	 * 3-state commit, optimistic re-verify) for a plan whose Stage A has already landed.
	 */
	public static StageBOutcome executePreparedStageB(
		Class<?> targetClass,
		PreparedPlan plan,
		InstanceCollector collector,
		ExecutionOptions executionOptions
	) {
		InstanceCollector instCollector = collector != null ? collector : InstanceCollector.defaultNative();
		ExecutionOptions options = executionOptions != null ? executionOptions : ExecutionOptions.defaults();
		String className = plan.className;
		MigrationBinder.BindResult bind = plan.bind;
		MigrationBinder.ResolvedMigration resolved = bind.binding();
		MigrationConfig config = resolved.config();
		StageASession session = plan.activeSession;
		if (session == null) {
			onStageALanded(targetClass, plan);
			session = plan.activeSession;
		}

		// ---- Stage B: Secondary <clinit> in-flight check + Uninitialized guard (Invariant 1) ----
		if (InitFix.isInitializationInFlight(targetClass)) {
			return StageBOutcome.abort(MigrationReport.builder(className, Status.ABORTED_INITIALIZING)
				.schemas(bind.fromSchema(), bind.toSchema())
				.reason("<clinit> is in flight on another thread after Stage A; Stage C withheld")
				.stages(true, false)
				.build());
		}
		if (!InitFix.isInitialized(targetClass)) {
			return StageBOutcome.proceed(Status.SKIPPED_UNINITIALIZED, "Class never initialized (Invariant 1)",
				0, 0, 0, 0, 0, 0, 0, Collections.emptyList());
		}

		Map<String, ResolvedField> readAccessors;
		Map<String, ResolvedField> writeAccessors;
		long markerOffset;
		try {
			Field markerField = targetClass.getDeclaredField(plan.markerFieldName);
			markerOffset = UNSAFE.objectFieldOffset(markerField);
			readAccessors = resolveFieldOffsets(targetClass, resolved.readFields());
			writeAccessors = resolveFieldOffsets(targetClass, resolved.writeFields());
			plan.stageALayoutOffsets = snapshotDeclaredV2FieldOffsets(targetClass, plan.diff);
		} catch (Throwable t) {
			return StageBOutcome.abort(MigrationReport.builder(className, Status.ABORTED_VALIDATION)
				.schemas(bind.fromSchema(), bind.toSchema())
				.reason("Failed to resolve Stage A field offsets: " + t)
				.stages(true, false)
				.build());
		}

		Object[] allInstances = instCollector.collect(targetClass);
		int totalScanned = allInstances == null ? 0 : allInstances.length;
		if (totalScanned == 0) {
			return StageBOutcome.proceed(Status.SKIPPED_NO_INSTANCES, "",
				0, 0, 0, 0, 0, 0, 0, Collections.emptyList());
		}

		List<Object> preExisting = new ArrayList<>(totalScanned);
		List<Object> partialTainted = new ArrayList<>();
		int windowSkipped = 0;
		for (Object obj : allInstances) {
			if (obj == null) continue;
			int gen = UNSAFE.getIntVolatile(obj, markerOffset);
			if (gen == plan.roundGenId) {
				windowSkipped++;
				session.hadWindowInstances = true;
				session.completedGenIds.add(plan.roundGenId);
			} else if (gen > 0 && plan.priorCompletedGenIds.contains(gen)) {
				windowSkipped++;
			} else if (gen < 0) {
				partialTainted.add(obj);
			} else {
				preExisting.add(obj);
			}
		}

		if (!partialTainted.isEmpty() && !config.idempotent()) {
			session.hadPartialCommits = true;
			session.completedGenIds.add(plan.roundGenId);
			return StageBOutcome.abort(MigrationReport.builder(className, Status.ABORTED_PARTIAL_TAINT)
				.schemas(bind.fromSchema(), bind.toSchema())
				.reason("Detected " + partialTainted.size()
					+ " instance(s) in IN_PROGRESS/partial-write state (migGen < 0) from an interrupted prior commit; "
					+ "non-idempotent migration refused to re-execute")
				.counts(totalScanned, windowSkipped, 0, 0, partialTainted.size(), 0)
				.partialTaintedCount(partialTainted.size())
				.stages(true, false)
				.build());
		}

		int partialTaintedCount = partialTainted.size();
		preExisting.addAll(partialTainted);

		if (preExisting.isEmpty()) {
			return StageBOutcome.proceed(Status.SKIPPED_NO_INSTANCES,
				"Only Stage-A window or previously completed instances present",
				totalScanned, windowSkipped, 0, 0, 0, 0, partialTaintedCount, Collections.emptyList());
		}

		if (preExisting.size() > config.maxInstances()) {
			return StageBOutcome.abort(MigrationReport.builder(className, Status.REJECTED_BUDGET)
				.schemas(bind.fromSchema(), bind.toSchema())
				.reason("Instance count " + preExisting.size() + " exceeds maxInstances=" + config.maxInstances())
				.counts(totalScanned, windowSkipped, 0, 0, 0, 0)
				.partialTaintedCount(partialTaintedCount)
				.stages(true, false)
				.build());
		}
		if (!config.chunked() && preExisting.size() > config.precomputeLimit()) {
			return StageBOutcome.abort(MigrationReport.builder(className, Status.REJECTED_BUDGET)
				.schemas(bind.fromSchema(), bind.toSchema())
				.reason("Instance count " + preExisting.size()
					+ " exceeds strict precomputeLimit=" + config.precomputeLimit()
					+ " (enable chunked=true to opt into streaming mode)")
				.counts(totalScanned, windowSkipped, 0, 0, 0, 0)
				.partialTaintedCount(partialTaintedCount)
				.stages(true, false)
				.build());
		}
		long estimatedBytes = preExisting.size() * (64L + readAccessors.size() * 32L);
		if (!config.chunked() && estimatedBytes > config.maxSnapshotBytes()) {
			return StageBOutcome.abort(MigrationReport.builder(className, Status.REJECTED_BUDGET)
				.schemas(bind.fromSchema(), bind.toSchema())
				.reason("Estimated snapshot bytes " + estimatedBytes
					+ " exceed maxSnapshotBytes=" + config.maxSnapshotBytes())
				.counts(totalScanned, windowSkipped, 0, 0, 0, 0)
				.partialTaintedCount(partialTaintedCount)
				.stages(true, false)
				.build());
		}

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
			return StageBOutcome.abort(MigrationReport.builder(className, Status.ABORTED_LINKAGE)
				.schemas(bind.fromSchema(), bind.toSchema())
				.reason("LinkageError binding migration method: " + le)
				.counts(totalScanned, windowSkipped, 0, 0, 0, 0)
				.partialTaintedCount(partialTaintedCount)
				.stages(true, false)
				.build());
		} catch (Throwable t) {
			return StageBOutcome.abort(MigrationReport.builder(className, Status.ABORTED_VALIDATION)
				.schemas(bind.fromSchema(), bind.toSchema())
				.reason("Cannot bind migration method: " + t)
				.counts(totalScanned, windowSkipped, 0, 0, 0, 0)
				.partialTaintedCount(partialTaintedCount)
				.stages(true, false)
				.build());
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
					return StageBOutcome.abort(MigrationReport.builder(className, prepOut.status)
						.schemas(bind.fromSchema(), bind.toSchema())
						.reason("Prepare action failed: " + prepOut.error)
						.counts(totalScanned, windowSkipped, 0, 0, 1, 0)
						.partialTaintedCount(partialTaintedCount)
						.stages(true, false)
						.addFailureSample("prepare: " + prepOut.error)
						.build());
				}
				sharedState = prepOut.value;
			}

			if (!config.chunked()) {
				return executeStrictModeStageB(
					targetClass, bind, config, options, session,
					markerOffset, plan.roundGenId, plan.priorCompletedGenIds,
					readAccessors, writeAccessors, migrationFn, sharedState,
					preExisting, totalScanned, windowSkipped, partialTaintedCount, worker, deadlineNanos
				);
			} else {
				return executeChunkedModeStageB(
					targetClass, bind, config, options, session,
					markerOffset, plan.roundGenId, plan.priorCompletedGenIds,
					readAccessors, writeAccessors, migrationFn, sharedState,
					preExisting, totalScanned, windowSkipped, partialTaintedCount, worker, deadlineNanos
				);
			}
		} finally {
			worker.shutdownNow();
		}
	}

	/** Finalizes a migration AFTER Stage C redefine has succeeded (layout shift check, cache eviction, session cleanup). */
	public static MigrationReport finalizeAfterStageCLanded(
		Class<?> targetClass, PreparedPlan plan, StageBOutcome stageB, ExecutionOptions executionOptions
	) {
		ExecutionOptions options = executionOptions != null ? executionOptions : ExecutionOptions.defaults();
		ACTIVE_SESSIONS.remove(targetClass);
		evictReflectionCachesQuietly(targetClass);
		boolean layoutShifted = detectLayoutShift(targetClass, plan.stageALayoutOffsets);

		MigrationReport.Builder rb = MigrationReport.builder(plan.className, stageB.successStatus)
			.schemas(plan.bind.fromSchema(), plan.bind.toSchema())
			.reason(stageB.reason)
			.counts(stageB.totalScanned, stageB.windowSkipped, stageB.migrated,
				stageB.conflictSkipped, stageB.failed, stageB.retries)
			.partialTaintedCount(stageB.partialTainted)
			.stages(true, true)
			.layoutShiftedAtStageC(layoutShifted);
		for (String s : stageB.samples) rb.addFailureSample(s);
		MigrationReport finalReport = rb.build();

		Consumer<MigrationReport> hook = options.reportCommitHook();
		if (hook != null) {
			try {
				hook.accept(finalReport);
			} catch (Throwable t) {
				MigrationReport.Builder errRb = MigrationReport.builder(plan.className, Status.ABORTED_REPORT_COMMIT)
					.schemas(plan.bind.fromSchema(), plan.bind.toSchema())
					.reason("Heap migration converged at Stage C, but report/ledger commit hook failed: " + t)
					.counts(stageB.totalScanned, stageB.windowSkipped, stageB.migrated,
						stageB.conflictSkipped, stageB.failed, stageB.retries)
					.partialTaintedCount(stageB.partialTainted)
					.stages(true, true)
					.layoutShiftedAtStageC(layoutShifted)
					.addFailureSample("reportCommit: " + t);
				for (String s : stageB.samples) errRb.addFailureSample(s);
				return errRb.build();
			}
		}
		return finalReport;
	}

	/** Classifies a Stage C redefine failure, tripping the global breaker on InternalError or Dictionary poisoning. */
	public static MigrationReport classifyStageCFailure(
		Class<?> targetClass, PreparedPlan plan, StageBOutcome stageB, Throwable failure, ExecutionOptions executionOptions
	) {
		ExecutionOptions options = executionOptions != null ? executionOptions : ExecutionOptions.defaults();
		if (failure instanceof InternalError) {
			String msg = "Stage C redefine hit JVMTI_ERROR_INTERNAL / InternalError: " + failure;
			HotSwapCircuitBreaker.trip(Status.FATAL_JVM_INTERNAL, msg);
			MigrationReport.Builder rb = MigrationReport.builder(plan.className, Status.FATAL_JVM_INTERNAL)
				.schemas(plan.bind.fromSchema(), plan.bind.toSchema())
				.reason(msg + "; global hot-swap circuit breaker tripped, JVM restart required")
				.counts(stageB.totalScanned, stageB.windowSkipped, stageB.migrated,
					stageB.conflictSkipped, stageB.failed, stageB.retries)
				.partialTaintedCount(stageB.partialTainted)
				.stages(true, false);
			for (String s : stageB.samples) rb.addFailureSample(s);
			return rb.build();
		}
		if (options.enforceDictionaryProbe()) {
			String poisoned = CrossLoaderConflictGate.detectDictionaryPoisoning(targetClass);
			if (poisoned != null) {
				HotSwapCircuitBreaker.trip(Status.FATAL_DICTIONARY_POISONED, poisoned);
				MigrationReport.Builder rb = MigrationReport.builder(plan.className, Status.FATAL_DICTIONARY_POISONED)
					.schemas(plan.bind.fromSchema(), plan.bind.toSchema())
					.reason(poisoned + " (Stage C failure: " + failure
						+ "); global hot-swap circuit breaker tripped, JVM restart required")
					.counts(stageB.totalScanned, stageB.windowSkipped, stageB.migrated,
						stageB.conflictSkipped, stageB.failed, stageB.retries)
					.partialTaintedCount(stageB.partialTainted)
					.stages(true, false);
				for (String s : stageB.samples) rb.addFailureSample(s);
				return rb.build();
			}
		}
		MigrationReport.Builder rb = MigrationReport.builder(plan.className, Status.ABORTED_STAGE_C)
			.schemas(plan.bind.fromSchema(), plan.bind.toSchema())
			.reason("Stage C redefine failed (class remains at Stage A): " + failure)
			.counts(stageB.totalScanned, stageB.windowSkipped, stageB.migrated,
				stageB.conflictSkipped, stageB.failed, stageB.retries)
			.partialTaintedCount(stageB.partialTainted)
			.stages(true, false);
		for (String s : stageB.samples) rb.addFailureSample(s);
		return rb.build();
	}

	private static void evictReflectionCachesQuietly(Class<?> targetClass) {
		try {
			ReflectionCacheManager.evictAll(Collections.singleton(targetClass), true);
		} catch (Throwable ignored) {
			// Best-effort cache eviction; never fails a migration round.
		}
	}

	/** Full execution entry with explicit {@link ExecutionOptions}. */
	public static MigrationReport execute(
		Class<?> targetClass,
		byte[] oldBytes,
		byte[] newBytes,
		Function<String, byte[]> superResolver,
		SafetyGate safetyGate,
		RedefineOp redefineOp,
		InstanceCollector collector,
		Runnable afterStageAHook,
		ExecutionOptions executionOptions
	) {
		assertNotInCustomMigration();
		Objects.requireNonNull(targetClass, "targetClass");
		Objects.requireNonNull(oldBytes, "oldBytes");
		Objects.requireNonNull(newBytes, "newBytes");
		Objects.requireNonNull(redefineOp, "redefineOp");

		ExecutionOptions options = executionOptions != null ? executionOptions : ExecutionOptions.defaults();
		REDEFINE_SERIAL_LOCK.lock();
		try {
			PrepareOutcome prepared = preparePlan(
				targetClass, oldBytes, newBytes, superResolver, safetyGate,
				redefineOp.allLoadedClasses(), options
			);
			if (!prepared.isReady()) {
				return prepared.earlyReport();
			}
			PreparedPlan plan = prepared.plan();

			// ---- Stage A: Install old U new schema + per-class marker + V2 constructors ----
			try {
				redefineOp.redefine(targetClass, plan.stageABytes);
			} catch (Throwable t) {
				return classifyStageAFailure(targetClass, plan, t, options);
			}
			onStageALanded(targetClass, plan);

			if (afterStageAHook != null) {
				afterStageAHook.run();
			}

			// ---- Stage B ----
			StageBOutcome stageB = executePreparedStageB(targetClass, plan, collector, options);
			if (!stageB.proceedToStageC()) {
				return stageB.abortReport();
			}

			// ---- Stage C ----
			try {
				redefineOp.redefine(targetClass, newBytes);
			} catch (Throwable t) {
				return classifyStageCFailure(targetClass, plan, stageB, t, options);
			}
			return finalizeAfterStageCLanded(targetClass, plan, stageB, options);
		} finally {
			REDEFINE_SERIAL_LOCK.unlock();
		}
	}

	private static StageBOutcome executeStrictModeStageB(
		Class<?> targetClass,
		MigrationBinder.BindResult bind,
		MigrationConfig config,
		ExecutionOptions options,
		StageASession session,
		long markerOffset,
		int roundGenId,
		Set<Integer> priorCompletedGenIds,
		Map<String, ResolvedField> readAccessors,
		Map<String, ResolvedField> writeAccessors,
		MigrationFunction migrationFn,
		Object sharedState,
		List<Object> preExisting,
		int totalScanned,
		int windowSkipped,
		int partialTaintedCount,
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
				return StageBOutcome.abort(MigrationReport.builder(className, out.status)
					.schemas(bind.fromSchema(), bind.toSchema())
					.reason("Instance #" + idx + " failed before commit (0 instances written): " + out.error)
					.counts(totalScanned, windowSkipped, 0, 0, 1, 0)
					.partialTaintedCount(partialTaintedCount)
					.stages(true, false)
					.addFailureSample("instance#" + idx + ": " + out.error)
					.build());
			}
			MigrationResult res = out.value;
			String valError = validateResult(res, writeAccessors);
			if (valError != null) {
				return StageBOutcome.abort(MigrationReport.builder(className, Status.ABORTED_VALIDATION)
					.schemas(bind.fromSchema(), bind.toSchema())
					.reason("V1 validation failed on instance #" + idx + " (0 instances written): " + valError)
					.counts(totalScanned, windowSkipped, 0, 0, 1, 0)
					.partialTaintedCount(partialTaintedCount)
					.stages(true, false)
					.addFailureSample("instance#" + idx + ": " + valError)
					.build());
			}
			results.add(res);
		}

		// Phase B-5: Optimistic source re-verification + 3-state per-instance commit.
		int migrated = 0;
		int conflictSkipped = 0;
		int retries = 0;
		int extraSkipped = 0;
		List<String> samples = new ArrayList<>();

		for (int i = 0; i < n; i++) {
			Object obj = preExisting.get(i);
			SnapshotImpl snap = snapshots.get(i);
			MigrationResult res = results.get(i);

			CommitOutcome co = commitWithOptimisticReverify(
				obj, snap, res, i, n, className, bind, config, options,
				markerOffset, roundGenId, priorCompletedGenIds,
				readAccessors, writeAccessors, migrationFn, sharedState, worker, deadlineNanos
			);
			retries += co.retriesUsed;
			if (co.touchedHeap) {
				session.hadPartialCommits = true;
				session.completedGenIds.add(roundGenId);
			}
			if (co.abortStatus != null) {
				return StageBOutcome.abort(MigrationReport.builder(className, co.abortStatus)
					.schemas(bind.fromSchema(), bind.toSchema())
					.reason("Aborted during commit on instance #" + i + ": " + co.error)
					.counts(totalScanned, windowSkipped + extraSkipped, migrated, conflictSkipped, 1, retries)
					.partialTaintedCount(partialTaintedCount + (co.leftInProgress ? 1 : 0))
					.stages(true, false)
					.addFailureSample("instance#" + i + ": " + co.error)
					.build());
			}
			if (co.alreadyCompletedSkipped) {
				extraSkipped++;
			} else if (co.conflictSkipped) {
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
				.counts(totalScanned, windowSkipped + extraSkipped, migrated, conflictSkipped, 0, retries)
				.partialTaintedCount(partialTaintedCount)
				.stages(true, false);
			for (String s : samples) rb.addFailureSample(s);
			return StageBOutcome.abort(rb.build());
		}

		Status finalStatus = conflictSkipped > 0 ? Status.PARTIAL_COMMIT : Status.APPLIED;
		return StageBOutcome.proceed(finalStatus,
			conflictSkipped > 0 ? "Committed with " + conflictSkipped + " conflict-skipped instance(s)" : "",
			totalScanned, windowSkipped + extraSkipped, migrated, conflictSkipped, 0, retries,
			partialTaintedCount, samples);
	}

	private static StageBOutcome executeChunkedModeStageB(
		Class<?> targetClass,
		MigrationBinder.BindResult bind,
		MigrationConfig config,
		ExecutionOptions options,
		StageASession session,
		long markerOffset,
		int roundGenId,
		Set<Integer> priorCompletedGenIds,
		Map<String, ResolvedField> readAccessors,
		Map<String, ResolvedField> writeAccessors,
		MigrationFunction migrationFn,
		Object sharedState,
		List<Object> preExisting,
		int totalScanned,
		int windowSkipped,
		int partialTaintedCount,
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
		int extraSkipped = 0;
		int leftTainted = partialTaintedCount;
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
					return StageBOutcome.abort(MigrationReport.builder(className, out.status)
						.schemas(bind.fromSchema(), bind.toSchema())
						.reason("Chunked migration aborted on instance #" + idx + ": " + out.error)
						.counts(totalScanned, windowSkipped + extraSkipped, migrated, conflictSkipped, failed + 1, retries)
						.partialTaintedCount(leftTainted)
						.stages(true, false)
						.addFailureSample("instance#" + idx + ": " + out.error)
						.build());
				}
				if (out.status != null) {
					failed++;
					if (samples.size() < 8) samples.add("instance#" + idx + ": " + out.error);
					if (failed >= maxFailures) {
						return StageBOutcome.abort(buildFailureQuotaAbort(className, bind, totalScanned,
							windowSkipped + extraSkipped, migrated, conflictSkipped, failed, retries,
							leftTainted, maxFailures, samples));
					}
					continue;
				}
				String valError = validateResult(out.value, writeAccessors);
				if (valError != null) {
					failed++;
					if (samples.size() < 8) samples.add("instance#" + idx + ": " + valError);
					if (failed >= maxFailures) {
						return StageBOutcome.abort(buildFailureQuotaAbort(className, bind, totalScanned,
							windowSkipped + extraSkipped, migrated, conflictSkipped, failed, retries,
							leftTainted, maxFailures, samples));
					}
					continue;
				}

				CommitOutcome co = commitWithOptimisticReverify(
					obj, snap, out.value, idx, n, className, bind, config, options,
					markerOffset, roundGenId, priorCompletedGenIds,
					readAccessors, writeAccessors, migrationFn, sharedState, worker, deadlineNanos
				);
				retries += co.retriesUsed;
				if (co.touchedHeap) {
					session.hadPartialCommits = true;
					session.completedGenIds.add(roundGenId);
				}
				if (co.leftInProgress) {
					leftTainted++;
				}
				if (co.abortStatus == Status.ABORTED_LINKAGE || co.abortStatus == Status.ABORTED_TIMEOUT) {
					return StageBOutcome.abort(MigrationReport.builder(className, co.abortStatus)
						.schemas(bind.fromSchema(), bind.toSchema())
						.reason("Chunked migration commit aborted on instance #" + idx + ": " + co.error)
						.counts(totalScanned, windowSkipped + extraSkipped, migrated, conflictSkipped, failed + 1, retries)
						.partialTaintedCount(leftTainted)
						.stages(true, false)
						.addFailureSample("instance#" + idx + ": " + co.error)
						.build());
				}
				if (co.abortStatus != null) {
					failed++;
					if (samples.size() < 8) samples.add("instance#" + idx + ": " + co.error);
					if (failed >= maxFailures) {
						return StageBOutcome.abort(buildFailureQuotaAbort(className, bind, totalScanned,
							windowSkipped + extraSkipped, migrated, conflictSkipped, failed, retries,
							leftTainted, maxFailures, samples));
					}
				} else if (co.alreadyCompletedSkipped) {
					extraSkipped++;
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
		return StageBOutcome.proceed(finalStatus, reason,
			totalScanned, windowSkipped + extraSkipped, migrated, conflictSkipped, failed, retries,
			leftTainted, samples);
	}

	private static MigrationReport buildFailureQuotaAbort(
		String className, MigrationBinder.BindResult bind,
		int totalScanned, int windowSkipped, int migrated, int conflictSkipped,
		int failed, int retries, int partialTainted, int maxFailures, List<String> samples
	) {
		MigrationReport.Builder rb = MigrationReport.builder(className, Status.ABORTED_EXECUTION)
			.schemas(bind.fromSchema(), bind.toSchema())
			.reason("Chunked migration exceeded failure quota (" + failed + "/" + maxFailures + "); Stage C withheld")
			.counts(totalScanned, windowSkipped, migrated, conflictSkipped, failed, retries)
			.partialTaintedCount(partialTainted)
			.stages(true, false);
		for (String s : samples) rb.addFailureSample(s);
		return rb.build();
	}

	// ---- Optimistic source re-verification & 3-state per-instance commit ----

	private static final class CommitOutcome {
		boolean conflictSkipped;
		boolean alreadyCompletedSkipped;
		boolean touchedHeap;
		boolean leftInProgress;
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
		ExecutionOptions options,
		long markerOffset,
		int roundGenId,
		Set<Integer> priorCompletedGenIds,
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
		CommitObserver observer = options.commitObserver();

		for (int attempt = 0; attempt <= maxRetries; attempt++) {
			if (sourceFieldsStillMatch(obj, snap, readAccessors)) {
				// 3-state commit protocol:
				//   Step 1: Claim instance -> -roundGenId (IN_PROGRESS) BEFORE touching any target field.
				//   Step 2: Write ALL validated target fields via zero-guarded CAS.
				//   Step 3: Mark COMPLETED (+roundGenId) strictly AFTER all target fields are written.
				int curGen = UNSAFE.getIntVolatile(obj, markerOffset);
				if (curGen == roundGenId || (curGen > 0 && priorCompletedGenIds.contains(curGen))) {
					out.alreadyCompletedSkipped = true;
					return out;
				}
				if (!UNSAFE.compareAndSwapInt(obj, markerOffset, curGen, -roundGenId)) {
					int after = UNSAFE.getIntVolatile(obj, markerOffset);
					if (after == roundGenId || (after > 0 && priorCompletedGenIds.contains(after))) {
						out.alreadyCompletedSkipped = true;
						return out;
					}
					out.conflictSkipped = true;
					return out;
				}
				out.touchedHeap = true;
				try {
					if (observer != null) observer.afterMarkInProgress(obj, roundGenId);
					applyConditionalWrites(obj, res, writeAccessors, observer);
					if (observer != null) observer.beforeMarkCompleted(obj, roundGenId);
					// Invariant (CM-X22): +roundGenId is ONLY written after ALL target field writes succeed.
					UNSAFE.putIntVolatile(obj, markerOffset, roundGenId);
					return out;
				} catch (Throwable t) {
					// Marker remains -roundGenId (IN_PROGRESS / PARTIAL_WRITE_TAINTED) so recovery knows!
					out.leftInProgress = true;
					out.abortStatus = Status.ABORTED_EXECUTION;
					out.error = "Commit interrupted before completion marker: " + t;
					return out;
				}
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
		Object obj, MigrationResult result, Map<String, ResolvedField> writeAccessors, CommitObserver observer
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
			if (observer != null) {
				observer.afterFieldWrite(obj, w.fieldName());
			}
		}
	}

	// ---- Stage A session & layout shift helpers ----

	private static final class StageASession {
		final String fromSchema;
		final String toSchema;
		final String planFingerprint;
		final Set<Integer> completedGenIds = new HashSet<>();
		boolean hadPartialCommits;
		boolean hadWindowInstances;

		StageASession(String fromSchema, String toSchema, String planFingerprint) {
			this.fromSchema = fromSchema;
			this.toSchema = toSchema;
			this.planFingerprint = planFingerprint;
		}
	}

	private static String computePlanFingerprint(MigrationBinder.ResolvedMigration resolved) {
		if (resolved.isInline()) {
			return "inline:" + resolved.inlineMethodName() + ":" + resolved.inlinePlanFingerprint()
				+ ":" + resolved.fromSchema() + "->" + resolved.toSchema();
		}
		MigrationFunction fn = resolved.programmaticFunction();
		StringBuilder sb = new StringBuilder();
		sb.append("prog:").append(fn.getClass().getName()).append('@').append(System.identityHashCode(fn))
			.append(':').append(resolved.fromSchema()).append("->").append(resolved.toSchema());
		appendCanonicalFields(sb, "|r=", resolved.readFields());
		appendCanonicalFields(sb, "|w=", resolved.writeFields());
		Callable<Object> prep = resolved.config().prepareAction();
		if (prep != null) {
			sb.append("|p=").append(prep.getClass().getName()).append('@').append(System.identityHashCode(prep));
		}
		return sb.toString();
	}

	private static void appendCanonicalFields(
		StringBuilder sb, String prefix, Map<String, SchemaFingerprint.FieldSpec> fields
	) {
		if (fields == null || fields.isEmpty()) return;
		List<String> sigs = new ArrayList<>(fields.size());
		for (SchemaFingerprint.FieldSpec fs : fields.values()) sigs.add(fs.signature());
		Collections.sort(sigs);
		sb.append(prefix);
		for (int i = 0; i < sigs.size(); i++) {
			if (i > 0) sb.append(',');
			sb.append(sigs.get(i));
		}
	}

	private static Map<String, Long> snapshotDeclaredV2FieldOffsets(
		Class<?> targetClass, SchemaFingerprint.FieldDiff diff
	) {
		Map<String, Long> offsets = new LinkedHashMap<>();
		for (String fieldName : diff.newFields().keySet()) {
			try {
				Field f = targetClass.getDeclaredField(fieldName);
				offsets.put(fieldName, UNSAFE.objectFieldOffset(f));
			} catch (NoSuchFieldException ignored) {
				// Defensive: skip if absent
			}
		}
		return offsets;
	}

	private static boolean detectLayoutShift(Class<?> targetClass, Map<String, Long> stageAOffsets) {
		if (stageAOffsets == null || stageAOffsets.isEmpty()) return false;
		for (Map.Entry<String, Long> e : stageAOffsets.entrySet()) {
			try {
				Field f = targetClass.getDeclaredField(e.getKey());
				long postOffset = UNSAFE.objectFieldOffset(f);
				if (postOffset != e.getValue().longValue()) {
					return true;
				}
			} catch (NoSuchFieldException ignored) {
				return true;
			}
		}
		return false;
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
