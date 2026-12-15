package remold.migration;

import java.util.concurrent.Callable;

/**
 * Execution budget and policy configuration for a Custom Migration binding.
 */
public final class MigrationConfig {

	public static final int DEFAULT_PRECOMPUTE_LIMIT = 4096;
	public static final int DEFAULT_MAX_INSTANCES = 65536;
	public static final long DEFAULT_MAX_SNAPSHOT_BYTES = 32L * 1024L * 1024L;
	public static final long DEFAULT_TIMEOUT_MS = 5000L;
	public static final int DEFAULT_MAX_RETRIES = 2;
	public static final int DEFAULT_CHUNK_SIZE = 1024;
	public static final int DEFAULT_MAX_FAILURES_PER_ROUND = 8;

	private static final MigrationConfig DEFAULTS = builder().build();

	private final boolean chunked;
	private final int chunkSize;
	private final int precomputeLimit;
	private final int maxInstances;
	private final long maxSnapshotBytes;
	private final long timeoutMs;
	private final int maxRetries;
	private final int maxFailuresPerRound;
	private final boolean abortStageCOnConflict;
	private final Callable<Object> prepareAction;

	private MigrationConfig(Builder b) {
		this.chunked = b.chunked;
		this.chunkSize = b.chunkSize;
		this.precomputeLimit = b.precomputeLimit;
		this.maxInstances = b.maxInstances;
		this.maxSnapshotBytes = b.maxSnapshotBytes;
		this.timeoutMs = b.timeoutMs;
		this.maxRetries = b.maxRetries;
		this.maxFailuresPerRound = b.maxFailuresPerRound;
		this.abortStageCOnConflict = b.abortStageCOnConflict;
		this.prepareAction = b.prepareAction;
	}

	public static MigrationConfig defaults() {
		return DEFAULTS;
	}

	public static Builder builder() {
		return new Builder();
	}

	public boolean chunked() {
		return chunked;
	}

	public int chunkSize() {
		return chunkSize;
	}

	public int precomputeLimit() {
		return precomputeLimit;
	}

	public int maxInstances() {
		return maxInstances;
	}

	public long maxSnapshotBytes() {
		return maxSnapshotBytes;
	}

	public long timeoutMs() {
		return timeoutMs;
	}

	public int maxRetries() {
		return maxRetries;
	}

	public int maxFailuresPerRound() {
		return maxFailuresPerRound;
	}

	public boolean abortStageCOnConflict() {
		return abortStageCOnConflict;
	}

	public Callable<Object> prepareAction() {
		return prepareAction;
	}

	public static final class Builder {
		private boolean chunked = false;
		private int chunkSize = DEFAULT_CHUNK_SIZE;
		private int precomputeLimit = DEFAULT_PRECOMPUTE_LIMIT;
		private int maxInstances = DEFAULT_MAX_INSTANCES;
		private long maxSnapshotBytes = DEFAULT_MAX_SNAPSHOT_BYTES;
		private long timeoutMs = DEFAULT_TIMEOUT_MS;
		private int maxRetries = DEFAULT_MAX_RETRIES;
		private int maxFailuresPerRound = DEFAULT_MAX_FAILURES_PER_ROUND;
		private boolean abortStageCOnConflict = true;
		private Callable<Object> prepareAction = null;

		private Builder() { }

		public Builder chunked(boolean chunked) {
			this.chunked = chunked;
			return this;
		}

		public Builder chunkSize(int chunkSize) {
			if (chunkSize <= 0) throw new IllegalArgumentException("chunkSize must be > 0");
			this.chunkSize = chunkSize;
			return this;
		}

		public Builder precomputeLimit(int precomputeLimit) {
			if (precomputeLimit <= 0) throw new IllegalArgumentException("precomputeLimit must be > 0");
			this.precomputeLimit = precomputeLimit;
			return this;
		}

		public Builder maxInstances(int maxInstances) {
			if (maxInstances <= 0) throw new IllegalArgumentException("maxInstances must be > 0");
			this.maxInstances = maxInstances;
			return this;
		}

		public Builder maxSnapshotBytes(long maxSnapshotBytes) {
			if (maxSnapshotBytes <= 0L) throw new IllegalArgumentException("maxSnapshotBytes must be > 0");
			this.maxSnapshotBytes = maxSnapshotBytes;
			return this;
		}

		public Builder timeoutMs(long timeoutMs) {
			if (timeoutMs <= 0L) throw new IllegalArgumentException("timeoutMs must be > 0");
			this.timeoutMs = timeoutMs;
			return this;
		}

		public Builder maxRetries(int maxRetries) {
			if (maxRetries < 0) throw new IllegalArgumentException("maxRetries must be >= 0");
			this.maxRetries = maxRetries;
			return this;
		}

		public Builder maxFailuresPerRound(int maxFailuresPerRound) {
			if (maxFailuresPerRound <= 0) throw new IllegalArgumentException("maxFailuresPerRound must be > 0");
			this.maxFailuresPerRound = maxFailuresPerRound;
			return this;
		}

		public Builder abortStageCOnConflict(boolean abortStageCOnConflict) {
			this.abortStageCOnConflict = abortStageCOnConflict;
			return this;
		}

		public Builder prepareAction(Callable<Object> prepareAction) {
			this.prepareAction = prepareAction;
			return this;
		}

		public MigrationConfig build() {
			return new MigrationConfig(this);
		}
	}
}
