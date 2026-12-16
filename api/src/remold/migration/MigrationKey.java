package remold.migration;

import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.Objects;
import java.util.Set;

/**
 * Exact schema-transition identity binding a {@link MigrationFunction} to a specific
 * {@code (fromSchema, toSchema)} pair plus its declared {@code reads}/{@code writes} field sets.
 */
public final class MigrationKey {

	private final String fromSchema;
	private final String toSchema;
	private final Set<String> reads;
	private final Set<String> writes;

	private MigrationKey(String fromSchema, String toSchema, Set<String> reads, Set<String> writes) {
		this.fromSchema = fromSchema;
		this.toSchema = toSchema;
		this.reads = reads;
		this.writes = writes;
	}

	public static MigrationKey of(String fromSchema, String toSchema) {
		return of(fromSchema, toSchema, Collections.<String>emptySet(), Collections.<String>emptySet());
	}

	public static MigrationKey of(String fromSchema, String toSchema, Set<String> reads, Set<String> writes) {
		if (fromSchema == null || fromSchema.isEmpty()) {
			throw new IllegalArgumentException("fromSchema must be non-empty");
		}
		if (toSchema == null || toSchema.isEmpty()) {
			throw new IllegalArgumentException("toSchema must be non-empty");
		}
		Set<String> r = reads == null || reads.isEmpty()
			? Collections.<String>emptySet()
			: Collections.unmodifiableSet(new LinkedHashSet<String>(reads));
		Set<String> w = writes == null || writes.isEmpty()
			? Collections.<String>emptySet()
			: Collections.unmodifiableSet(new LinkedHashSet<String>(writes));
		return new MigrationKey(fromSchema, toSchema, r, w);
	}

	public String fromSchema() {
		return fromSchema;
	}

	public String toSchema() {
		return toSchema;
	}

	/** Optional declared old fields formatted as {@code "name:desc"}. Empty means all old instance fields. */
	public Set<String> reads() {
		return reads;
	}

	/** Optional declared new target fields formatted as {@code "name:desc"}. Empty means newly added fields. */
	public Set<String> writes() {
		return writes;
	}

	@Override
	public boolean equals(Object o) {
		if (this == o) return true;
		if (!(o instanceof MigrationKey)) return false;
		MigrationKey that = (MigrationKey) o;
		return fromSchema.equals(that.fromSchema) && toSchema.equals(that.toSchema);
	}

	@Override
	public int hashCode() {
		return Objects.hash(fromSchema, toSchema);
	}

	@Override
	public String toString() {
		return "MigrationKey[" + fromSchema + " -> " + toSchema + "]";
	}
}
