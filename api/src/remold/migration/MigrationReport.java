package remold.migration;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Objects;

/**
 * Decoupled migration outcome report (Invariant 3: holds only strings, numbers, and enums;
 * never retains {@code Class}, {@code ClassLoader}, or target instance references).
 */
public final class MigrationReport {

	/**
	 * Operational severity classification determining whether hot-swap may continue,
	 * whether recovery is allowed, or whether a JVM restart is required.
	 */
	public enum FailureSeverity {
		NONE,
		SAFE_REJECT,
		RECOVERABLE,
		FATAL_GLOBAL_TRIP
	}

	public enum Status {
		APPLIED(FailureSeverity.NONE),
		SKIPPED_UNINITIALIZED(FailureSeverity.NONE),
		SKIPPED_NO_INSTANCES(FailureSeverity.NONE),
		NO_MIGRATION(FailureSeverity.NONE),
		PARTIAL_COMMIT(FailureSeverity.RECOVERABLE),
		REJECTED_SAFETY_GATE(FailureSeverity.SAFE_REJECT),
		REJECTED_UNSUPPORTED_JVM_OPTION(FailureSeverity.SAFE_REJECT),
		REJECTED_CROSS_LOADER_CONFLICT(FailureSeverity.SAFE_REJECT),
		REJECTED_RECOVERY_PLAN_DRIFT(FailureSeverity.SAFE_REJECT),
		REJECTED_SCHEMA_MISMATCH(FailureSeverity.SAFE_REJECT),
		REJECTED_CONFLICTING_BINDINGS(FailureSeverity.SAFE_REJECT),
		REJECTED_BUDGET(FailureSeverity.SAFE_REJECT),
		REJECTED_GLOBAL_CIRCUIT_OPEN(FailureSeverity.FATAL_GLOBAL_TRIP),
		ABORTED_STAGE_A(FailureSeverity.RECOVERABLE),
		ABORTED_INITIALIZING(FailureSeverity.RECOVERABLE),
		ABORTED_VALIDATION(FailureSeverity.RECOVERABLE),
		ABORTED_EXECUTION(FailureSeverity.RECOVERABLE),
		ABORTED_PARTIAL_TAINT(FailureSeverity.RECOVERABLE),
		ABORTED_TIMEOUT(FailureSeverity.RECOVERABLE),
		ABORTED_CONFLICT(FailureSeverity.RECOVERABLE),
		ABORTED_LINKAGE(FailureSeverity.RECOVERABLE),
		ABORTED_STAGE_C(FailureSeverity.RECOVERABLE),
		ABORTED_REPORT_COMMIT(FailureSeverity.RECOVERABLE),
		FATAL_JVM_INTERNAL(FailureSeverity.FATAL_GLOBAL_TRIP),
		FATAL_DICTIONARY_POISONED(FailureSeverity.FATAL_GLOBAL_TRIP);

		private final FailureSeverity defaultSeverity;

		Status(FailureSeverity defaultSeverity) {
			this.defaultSeverity = defaultSeverity;
		}

		public FailureSeverity defaultSeverity() {
			return defaultSeverity;
		}
	}

	private final String className;
	private final String fromSchema;
	private final String toSchema;
	private final Status status;
	private final FailureSeverity failureSeverity;
	private final String reason;
	private final int totalScanned;
	private final int windowSkipped;
	private final int migratedCount;
	private final int conflictSkippedCount;
	private final int failedCount;
	private final int retryCount;
	private final int partialTaintedCount;
	private final boolean stageAApplied;
	private final boolean stageCApplied;
	private final boolean layoutShiftedAtStageC;
	private final List<String> failureSamples;

	private MigrationReport(Builder b) {
		this.className = b.className;
		this.fromSchema = b.fromSchema;
		this.toSchema = b.toSchema;
		this.status = b.status;
		this.failureSeverity = b.failureSeverity != null ? b.failureSeverity : b.status.defaultSeverity();
		this.reason = b.reason;
		this.totalScanned = b.totalScanned;
		this.windowSkipped = b.windowSkipped;
		this.migratedCount = b.migratedCount;
		this.conflictSkippedCount = b.conflictSkippedCount;
		this.failedCount = b.failedCount;
		this.retryCount = b.retryCount;
		this.partialTaintedCount = b.partialTaintedCount;
		this.stageAApplied = b.stageAApplied;
		this.stageCApplied = b.stageCApplied;
		this.layoutShiftedAtStageC = b.layoutShiftedAtStageC;
		this.failureSamples = b.failureSamples.isEmpty()
			? Collections.<String>emptyList()
			: Collections.unmodifiableList(new ArrayList<String>(b.failureSamples));
	}

	public static Builder builder(String className, Status status) {
		return new Builder(className, status);
	}

	public String className() { return className; }
	public String fromSchema() { return fromSchema; }
	public String toSchema() { return toSchema; }
	public Status status() { return status; }
	public FailureSeverity failureSeverity() { return failureSeverity; }
	public boolean requiresJvmRestart() { return failureSeverity == FailureSeverity.FATAL_GLOBAL_TRIP; }
	public String reason() { return reason; }
	public int totalScanned() { return totalScanned; }
	public int windowSkipped() { return windowSkipped; }
	public int migratedCount() { return migratedCount; }
	public int conflictSkippedCount() { return conflictSkippedCount; }
	public int failedCount() { return failedCount; }
	public int retryCount() { return retryCount; }
	public int partialTaintedCount() { return partialTaintedCount; }
	public boolean stageAApplied() { return stageAApplied; }
	public boolean stageCApplied() { return stageCApplied; }
	public boolean layoutShiftedAtStageC() { return layoutShiftedAtStageC; }
	public List<String> failureSamples() { return failureSamples; }

	@Override
	public String toString() {
		return "MigrationReport{class=" + className
			+ ", status=" + status
			+ ", severity=" + failureSeverity
			+ ", scanned=" + totalScanned
			+ ", windowSkipped=" + windowSkipped
			+ ", migrated=" + migratedCount
			+ ", conflictSkipped=" + conflictSkippedCount
			+ ", failed=" + failedCount
			+ ", retries=" + retryCount
			+ (partialTaintedCount > 0 ? ", partialTainted=" + partialTaintedCount : "")
			+ ", stageA=" + stageAApplied
			+ ", stageC=" + stageCApplied
			+ (layoutShiftedAtStageC ? ", layoutShiftedAtStageC=true" : "")
			+ (reason != null && !reason.isEmpty() ? ", reason=" + reason : "")
			+ "}";
	}

	public static final class Builder {
		private final String className;
		private final Status status;
		private FailureSeverity failureSeverity;
		private String fromSchema = "";
		private String toSchema = "";
		private String reason = "";
		private int totalScanned;
		private int windowSkipped;
		private int migratedCount;
		private int conflictSkippedCount;
		private int failedCount;
		private int retryCount;
		private int partialTaintedCount;
		private boolean stageAApplied;
		private boolean stageCApplied;
		private boolean layoutShiftedAtStageC;
		private final List<String> failureSamples = new ArrayList<String>();

		private Builder(String className, Status status) {
			this.className = className == null ? "" : className;
			this.status = Objects.requireNonNull(status, "status must not be null");
		}

		public Builder severity(FailureSeverity severity) {
			this.failureSeverity = severity;
			return this;
		}

		public Builder schemas(String fromSchema, String toSchema) {
			this.fromSchema = fromSchema == null ? "" : fromSchema;
			this.toSchema = toSchema == null ? "" : toSchema;
			return this;
		}

		public Builder reason(String reason) {
			this.reason = reason == null ? "" : reason;
			return this;
		}

		public Builder counts(int totalScanned, int windowSkipped, int migratedCount,
		                      int conflictSkippedCount, int failedCount, int retryCount) {
			this.totalScanned = totalScanned;
			this.windowSkipped = windowSkipped;
			this.migratedCount = migratedCount;
			this.conflictSkippedCount = conflictSkippedCount;
			this.failedCount = failedCount;
			this.retryCount = retryCount;
			return this;
		}

		public Builder partialTaintedCount(int partialTaintedCount) {
			this.partialTaintedCount = partialTaintedCount;
			return this;
		}

		public Builder stages(boolean stageAApplied, boolean stageCApplied) {
			this.stageAApplied = stageAApplied;
			this.stageCApplied = stageCApplied;
			return this;
		}

		public Builder layoutShiftedAtStageC(boolean layoutShiftedAtStageC) {
			this.layoutShiftedAtStageC = layoutShiftedAtStageC;
			return this;
		}

		public Builder addFailureSample(String sample) {
			if (sample != null && failureSamples.size() < 8) {
				failureSamples.add(sample);
			}
			return this;
		}

		public MigrationReport build() {
			return new MigrationReport(this);
		}
	}
}
