package remold;

import org.objectweb.asm.AnnotationVisitor;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import remold.annotation.RemoldMigration;
import remold.annotation.RemoldMigrationPrepare;
import remold.migration.MigrationReport;
import remold.migration.MigrationReport.FailureSeverity;
import remold.migration.MigrationReport.Status;
import remold.migration.RemoldMigrations;
import remold.ref.InitFix;
import remold.ref.migration.CustomMigrationEngine;
import remold.ref.migration.CustomMigrationEngine.ExecutionOptions;
import remold.ref.migration.CustomMigrationEngine.GateVerdict;
import remold.ref.migration.CustomMigrationEngine.InstanceCollector;
import remold.ref.migration.CustomMigrationEngine.PrepareOutcome;
import remold.ref.migration.CustomMigrationEngine.PreparedPlan;
import remold.ref.migration.CustomMigrationEngine.SafetyGate;
import remold.ref.migration.CustomMigrationEngine.StageBOutcome;
import remold.ref.migration.HotSwapCircuitBreaker;
import remold.util.Names;

import java.util.Collections;
import java.util.Map;
import java.util.WeakHashMap;
import java.util.function.Function;

import static remold.RemoldAgent.error;
import static remold.RemoldAgent.info;
import static remold.RemoldAgent.warn;

/**
 * Production orchestration bridge connecting {@link CustomMigrationEngine} with
 * {@link DynamicRedefineExecutor}, {@link BatchHotswapExecutor}, {@link TwoPhaseCoordinator},
 * and {@link InitFix}.
 *
 * <p>All internal state maps are weak-keyed by {@code Class<?>} (Invariant 2) and store only
 * decoupled {@link MigrationReport} or short-lived per-round plans cleared at Stage C / abort
 * (Invariant 3).</p>
 */
public final class CustomMigrationCoordinator {

	private static final String MIGRATION_ANN_DESC = Type.getDescriptor(RemoldMigration.class);
	private static final String PREPARE_ANN_DESC = Type.getDescriptor(RemoldMigrationPrepare.class);

	private static final Map<Class<?>, PreparedPlan> PENDING_PLANS =
		Collections.synchronizedMap(new WeakHashMap<>());
	private static final Map<Class<?>, StageBOutcome> STAGE_B_OUTCOMES =
		Collections.synchronizedMap(new WeakHashMap<>());
	private static final Map<Class<?>, MigrationReport> LAST_REPORTS =
		Collections.synchronizedMap(new WeakHashMap<>());

	private CustomMigrationCoordinator() { }

	public enum PrepareKind {
		/** No Custom Migration binding applies; continue normal Remold / InitFix flow with zero overhead. */
		NO_MIGRATION,
		/** Custom Migration plan prepared and staged; InitFix claims registered; force two-phase Stage A/B/C. */
		READY,
		/** Rejected pre-flight (circuit breaker open, cross-loader conflict, compact headers, invalid binding, etc.). */
		REJECTED
	}

	public static final class PrepareVerdict {
		private final PrepareKind kind;
		private final MigrationReport report;

		private PrepareVerdict(PrepareKind kind, MigrationReport report) {
			this.kind = kind;
			this.report = report;
		}

		static PrepareVerdict noMigration() { return new PrepareVerdict(PrepareKind.NO_MIGRATION, null); }
		static PrepareVerdict ready() { return new PrepareVerdict(PrepareKind.READY, null); }
		static PrepareVerdict rejected(MigrationReport report) { return new PrepareVerdict(PrepareKind.REJECTED, report); }

		public PrepareKind kind() { return kind; }
		public MigrationReport report() { return report; }
	}

	/** Returns the last decoupled {@link MigrationReport} observed for {@code targetClass}, or {@code null}. */
	public static MigrationReport lastReport(Class<?> targetClass) {
		return targetClass == null ? null : LAST_REPORTS.get(targetClass);
	}

	/** Returns true when the global hot-swap circuit breaker has been tripped (JVM restart required). */
	public static boolean isCircuitBreakerOpen() {
		return HotSwapCircuitBreaker.isTripped();
	}

	/** Returns true when {@code targetClass} has a staged Custom Migration plan awaiting Stage A/B/C. */
	static boolean hasPending(Class<?> targetClass) {
		return targetClass != null && PENDING_PLANS.containsKey(targetClass);
	}

	/** Returns the synthesized Stage A bytes (with isolated per-class generation marker) for a staged plan. */
	static byte[] stageABytes(Class<?> targetClass) {
		PreparedPlan plan = targetClass == null ? null : PENDING_PLANS.get(targetClass);
		return plan == null ? null : plan.stageABytes();
	}

	/**
	 * Stage-0 preparation invoked after Remold's {@code LayoutGate} / {@code RemovedMemberReaders}
	 * and before {@link InitFix#transform}.
	 */
	static PrepareVerdict prepare(
		Class<?> targetClass,
		byte[] oldBytes,
		byte[] newBytes,
		Function<String, byte[]> superResolver,
		boolean removedFieldsWaived,
		Class<?>[] allLoadedClasses
	) {
		if (targetClass == null || oldBytes == null || newBytes == null) {
			return PrepareVerdict.noMigration();
		}

		// Global circuit breaker applies to EVERY hot-swap in the JVM, even classes without custom migrations (CM-X28).
		HotSwapCircuitBreaker.TripState tripped = HotSwapCircuitBreaker.state();
		if (tripped != null) {
			MigrationReport rep = MigrationReport.builder(targetClass.getName(), Status.REJECTED_GLOBAL_CIRCUIT_OPEN)
				.reason("Global hot-swap circuit breaker is open (cause=" + tripped.causeStatus()
					+ ": " + tripped.reason() + "); JVM restart required")
				.build();
			LAST_REPORTS.put(targetClass, rep);
			error("[CUSTOM-MIGRATION] Rejecting " + targetClass.getName() + ": " + rep.reason());
			return PrepareVerdict.rejected(rep);
		}

		// Fast path: if no programmatic registration AND no @RemoldMigration / @RemoldMigrationPrepare annotation in newBytes, zero overhead!
		if (!hasPotentialBinding(targetClass, newBytes)) {
			discardPending(targetClass);
			return PrepareVerdict.noMigration();
		}

		// Bridge Remold's upstream LayoutGate / RemovedMemberReaders verdict into CustomMigrationEngine's SafetyGate.
		SafetyGate gate = diff -> {
			if (!diff.typeChanged().isEmpty()) {
				return GateVerdict.reject("Field descriptor change is forbidden: " + diff.typeChanged().keySet());
			}
			if (!diff.removed().isEmpty()) {
				return removedFieldsWaived
					? GateVerdict.waiveNoReaders("Waived by Remold LayoutGate/RemovedMemberReaders")
					: GateVerdict.reject("Removed field(s) require WAIVE_NO_READERS proof: " + diff.removed().keySet());
			}
			return GateVerdict.pass();
		};

		PrepareOutcome outcome = CustomMigrationEngine.preparePlan(
			targetClass, oldBytes, newBytes, superResolver, gate,
			allLoadedClasses, ExecutionOptions.defaults()
		);
		if (!outcome.isReady()) {
			MigrationReport rep = outcome.earlyReport();
			discardPending(targetClass);
			if (rep.status() == Status.NO_MIGRATION) {
				return PrepareVerdict.noMigration();
			}
			LAST_REPORTS.put(targetClass, rep);
			if (rep.failureSeverity() == FailureSeverity.FATAL_GLOBAL_TRIP) {
				error("[CUSTOM-MIGRATION] FATAL on " + targetClass.getName() + " (" + rep.status()
					+ "): " + rep.reason());
			} else {
				warn("[CUSTOM-MIGRATION] Rejected " + targetClass.getName() + " (" + rep.status()
					+ "): " + rep.reason());
			}
			return PrepareVerdict.rejected(rep);
		}

		PreparedPlan plan = outcome.plan();
		PENDING_PLANS.put(targetClass, plan);
		STAGE_B_OUTCOMES.remove(targetClass);
		InitFix.claimCustomMigrationFields(targetClass, plan.claimedWriteFields());
		return PrepareVerdict.ready();
	}

	/** Notifies the coordinator that Stage A redefine succeeded for {@code targetClass}. */
	static void onStageALanded(Class<?> targetClass) {
		PreparedPlan plan = targetClass == null ? null : PENDING_PLANS.get(targetClass);
		if (plan != null) {
			CustomMigrationEngine.onStageALanded(targetClass, plan);
		}
	}

	/** Handles a Stage A redefine failure for {@code targetClass}, tripping the global breaker if fatal. */
	static void onStageAFailed(Class<?> targetClass, Throwable failure) {
		if (targetClass == null) return;
		PreparedPlan plan = PENDING_PLANS.remove(targetClass);
		STAGE_B_OUTCOMES.remove(targetClass);
		InitFix.clearCustomMigrationClaims(targetClass);
		if (plan == null) return;
		MigrationReport rep = CustomMigrationEngine.classifyStageAFailure(
			targetClass, plan, failure, ExecutionOptions.defaults()
		);
		LAST_REPORTS.put(targetClass, rep);
		if (rep.requiresJvmRestart()) {
			error("[CUSTOM-MIGRATION] FATAL Stage A failure for " + targetClass.getName()
				+ " (" + rep.status() + "): " + rep.reason());
		} else {
			warn("[CUSTOM-MIGRATION] Stage A failed for " + targetClass.getName()
				+ " (" + rep.status() + "): " + rep.reason());
		}
	}

	/**
	 * Executes Stage B for a staged Custom Migration plan.
	 *
	 * @return {@code true} if no custom migration is pending OR Stage B succeeded and Stage C may proceed;
	 *         {@code false} if Custom Migration Stage B aborted and Stage C MUST be withheld for this class.
	 */
	static boolean executeStageB(Class<?> targetClass) {
		if (targetClass == null) return true;
		PreparedPlan plan = PENDING_PLANS.get(targetClass);
		if (plan == null) return true;

		StageBOutcome outcome = CustomMigrationEngine.executePreparedStageB(
			targetClass, plan, InstanceCollector.defaultNative(), ExecutionOptions.defaults()
		);
		if (!outcome.proceedToStageC()) {
			PENDING_PLANS.remove(targetClass);
			STAGE_B_OUTCOMES.remove(targetClass);
			InitFix.clearCustomMigrationClaims(targetClass);
			MigrationReport abortRep = outcome.abortReport();
			LAST_REPORTS.put(targetClass, abortRep);
			warn("[CUSTOM-MIGRATION] Stage B aborted for " + targetClass.getName()
				+ " (" + abortRep.status() + "); withholding Stage C: " + abortRep.reason());
			return false;
		}
		STAGE_B_OUTCOMES.put(targetClass, outcome);
		return true;
	}

	/** Finalizes a staged Custom Migration after Stage C redefine succeeded. */
	static void onStageCLanded(Class<?> targetClass) {
		if (targetClass == null) return;
		PreparedPlan plan = PENDING_PLANS.remove(targetClass);
		StageBOutcome stageB = STAGE_B_OUTCOMES.remove(targetClass);
		InitFix.clearCustomMigrationClaims(targetClass);
		if (plan == null || stageB == null) return;

		MigrationReport rep = CustomMigrationEngine.finalizeAfterStageCLanded(
			targetClass, plan, stageB, ExecutionOptions.defaults()
		);
		LAST_REPORTS.put(targetClass, rep);
		info("[CUSTOM-MIGRATION] Applied for " + targetClass.getName() + ": " + rep);
		if (rep.layoutShiftedAtStageC()) {
			warn("[CUSTOM-MIGRATION] Stage C compacted/shifted field offsets for " + targetClass.getName()
				+ "; reflection caches were evicted, but externally cached java.lang.reflect.Field handles "
				+ "acquired before Stage C are unsafe to reuse.");
		}
	}

	/** Handles a Stage C redefine failure for a staged Custom Migration, tripping the global breaker if fatal. */
	static void onStageCFailed(Class<?> targetClass, Throwable failure) {
		if (targetClass == null) return;
		PreparedPlan plan = PENDING_PLANS.remove(targetClass);
		StageBOutcome stageB = STAGE_B_OUTCOMES.remove(targetClass);
		InitFix.clearCustomMigrationClaims(targetClass);
		if (plan == null || stageB == null) return;

		MigrationReport rep = CustomMigrationEngine.classifyStageCFailure(
			targetClass, plan, stageB, failure, ExecutionOptions.defaults()
		);
		LAST_REPORTS.put(targetClass, rep);
		if (rep.requiresJvmRestart()) {
			error("[CUSTOM-MIGRATION] FATAL Stage C failure for " + targetClass.getName()
				+ " (" + rep.status() + "): " + rep.reason());
		} else {
			warn("[CUSTOM-MIGRATION] Stage C failed for " + targetClass.getName()
				+ " (" + rep.status() + "): " + rep.reason());
		}
	}

	/** Discards any staged Custom Migration plan & InitFix claims (e.g. class dropped by an upstream gate). */
	static void discardPending(Class<?> targetClass) {
		if (targetClass == null) return;
		PENDING_PLANS.remove(targetClass);
		STAGE_B_OUTCOMES.remove(targetClass);
		InitFix.clearCustomMigrationClaims(targetClass);
	}

	/** Builds a superclass bytecode resolver backed by batch bytes + RemoldAgent runtime/source caches. */
	static Function<String, byte[]> superResolver(Map<String, byte[]> batchNewBytes) {
		return internalName -> {
			if (internalName == null) return null;
			String dot = Names.external(internalName);
			if (batchNewBytes != null) {
				byte[] inBatch = batchNewBytes.get(dot);
				if (inBatch != null) return inBatch;
			}
			byte[] runtime = RemoldAgent.getRuntimeBytecode(dot);
			if (runtime != null) return runtime;
			byte[] source = RemoldAgent.getSourceBytecode(dot);
			if (source != null) return source;
			Class<?> loaded = RemoldAgent.loadedClassesMap.get(dot);
			return loaded != null ? RemoldAgent.fetchOriginalBytecode(loaded) : null;
		};
	}

	private static boolean hasPotentialBinding(Class<?> targetClass, byte[] newBytes) {
		if (!RemoldMigrations.lookup(targetClass.getClassLoader(), targetClass.getName()).isEmpty()) {
			return true;
		}
		final boolean[] found = { false };
		try {
			new ClassReader(newBytes).accept(new ClassVisitor(Opcodes.ASM9) {
				@Override
				public MethodVisitor visitMethod(
					int access, String name, String descriptor, String signature, String[] exceptions
				) {
					if (found[0]) return null;
					// Do not skip non-static methods: MigrationBinder must still inspect malformed
					// instance @RemoldMigration / @RemoldMigrationPrepare methods and reject fail-closed.
					return new MethodVisitor(Opcodes.ASM9) {
						@Override
						public AnnotationVisitor visitAnnotation(String desc, boolean visible) {
							if (MIGRATION_ANN_DESC.equals(desc) || PREPARE_ANN_DESC.equals(desc)) {
								found[0] = true;
							}
							return null;
						}
					};
				}
			}, ClassReader.SKIP_CODE | ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
		} catch (Throwable ignored) {
			return false;
		}
		return found[0];
	}
}
