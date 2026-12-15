package remold.migration;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Decoupled migration outcome report (Invariant 3: holds only strings, numbers, and enums;
 * never retains {@code Class}, {@code ClassLoader}, or target instance references).
 */
public final class MigrationReport {

	public enum Status {
		APPLIED,
		SKIPPED_UNINITIALIZED,
		SKIPPED_NO_INSTANCES,
		NO_MIGRATION,
		PARTIAL_COMMIT,
		REJECTED_SAFETY_GATE,
		REJECTED_SCHEMA_MISMATCH,
		REJECTED_CONFLICTING_BINDINGS,
		REJECTED_BUDGET,
		ABORTED_STAGE_A,
		ABORTED_INITIALIZING,
		ABORTED_VALIDATION,
		ABORTED_EXECUTION,
		ABORTED_TIMEOUT,
		ABORTED_CONFLICT,
		ABORTED_LINKAGE,
		ABORTED_STAGE_C
	}

	private final String className;
	private final String fromSchema;
	private final String toSchema;
	private final Status status;
	private final String reason;
	private final int totalScanned;
	private final int windowSkipped;
	private final int migratedCount;
	private final int conflictSkippedCount;
	private final int failedCount;
	private final int retryCount;
	private final boolean stageAApplied;
	private final boolean stageCApplied;
	private final List<String> failureSamples;

	private MigrationReport(Builder b) {
		this.className = b.className;
		this.fromSchema = b.fromSchema;
		this.toSchema = b.toSchema;
		this.status = b.status;
		this.reason = b.reason;
		this.totalScanned = b.totalScanned;
		this.windowSkipped = b.windowSkipped;
		this.migratedCount = b.migratedCount;
		this.conflictSkippedCount = b.conflictSkippedCount;
		this.failedCount = b.failedCount;
		this.retryCount = b.retryCount;
		this.stageAApplied = b.stageAApplied;
		this.stageCApplied = b.stageCApplied;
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
	public String reason() { return reason; }
	public int totalScanned() { return totalScanned; }
	public int windowSkipped() { return windowSkipped; }
	public int migratedCount() { return migratedCount; }
	public int conflictSkippedCount() { return conflictSkippedCount; }
	public int failedCount() { return failedCount; }
	public int retryCount() { return retryCount; }
	public boolean stageAApplied() { return stageAApplied; }
	public boolean stageCApplied() { return stageCApplied; }
	public List<String> failureSamples() { return failureSamples; }

	@Override
	public String toString() {
		return "MigrationReport{class=" + className
			+ ", status=" + status
			+ ", scanned=" + totalScanned
			+ ", windowSkipped=" + windowSkipped
			+ ", migrated=" + migratedCount
			+ ", conflictSkipped=" + conflictSkippedCount
			+ ", failed=" + failedCount
			+ ", retries=" + retryCount
			+ ", stageA=" + stageAApplied
			+ ", stageC=" + stageCApplied
			+ (reason != null && !reason.isEmpty() ? ", reason=" + reason : "")
			+ "}";
	}

	public static final class Builder {
		private final String className;
		private final Status status;
		private String fromSchema = "";
		private String toSchema = "";
		private String reason = "";
		private int totalScanned;
		private int windowSkipped;
		private int migratedCount;
		private int conflictSkippedCount;
		private int failedCount;
		private int retryCount;
		private boolean stageAApplied;
		private boolean stageCApplied;
		private final List<String> failureSamples = new ArrayList<String>();

		private Builder(String className, Status status) {
			this.className = className == null ? "" : className;
			this.status = status;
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

		public Builder stages(boolean stageAApplied, boolean stageCApplied) {
			this.stageAApplied = stageAApplied;
			this.stageCApplied = stageCApplied;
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
