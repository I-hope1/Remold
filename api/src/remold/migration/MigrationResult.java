package remold.migration;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

/**
 * Immutable declarative write plan produced by a {@link MigrationFunction}.
 *
 * <p>Each field write records an explicit {@link FieldKind} so pre-commit validation can verify
 * exact JVM descriptor compatibility (no implicit narrowing or unboxing of {@code null}).</p>
 */
public final class MigrationResult {

	public enum FieldKind {
		BOOLEAN("Z"),
		BYTE("B"),
		SHORT("S"),
		CHAR("C"),
		INT("I"),
		LONG("J"),
		FLOAT("F"),
		DOUBLE("D"),
		REFERENCE("L");

		private final String descriptorPrefix;

		FieldKind(String descriptorPrefix) {
			this.descriptorPrefix = descriptorPrefix;
		}

		public String descriptorPrefix() {
			return descriptorPrefix;
		}

		public boolean isPrimitive() {
			return this != REFERENCE;
		}
	}

	public static final class FieldWrite {
		private final String fieldName;
		private final FieldKind kind;
		private final long rawBits;
		private final Object refValue;

		private FieldWrite(String fieldName, FieldKind kind, long rawBits, Object refValue) {
			this.fieldName = fieldName;
			this.kind = kind;
			this.rawBits = rawBits;
			this.refValue = refValue;
		}

		public String fieldName() {
			return fieldName;
		}

		public FieldKind kind() {
			return kind;
		}

		/** Raw bit representation for primitive writes (including Float/Double raw bits). */
		public long rawBits() {
			return rawBits;
		}

		public Object refValue() {
			return refValue;
		}

		@Override
		public boolean equals(Object o) {
			if (this == o) return true;
			if (!(o instanceof FieldWrite)) return false;
			FieldWrite that = (FieldWrite) o;
			return rawBits == that.rawBits
				&& Objects.equals(fieldName, that.fieldName)
				&& kind == that.kind
				&& Objects.equals(refValue, that.refValue);
		}

		@Override
		public int hashCode() {
			return Objects.hash(fieldName, kind, rawBits, refValue);
		}

		@Override
		public String toString() {
			return fieldName + ":" + kind + "=" + (kind == FieldKind.REFERENCE ? refValue : rawBits);
		}
	}

	private static final MigrationResult EMPTY = new MigrationResult(Collections.<String, FieldWrite>emptyMap());

	private final Map<String, FieldWrite> writes;

	private MigrationResult(Map<String, FieldWrite> writes) {
		this.writes = writes;
	}

	public static MigrationResult empty() {
		return EMPTY;
	}

	public static Builder builder() {
		return new Builder();
	}

	public Map<String, FieldWrite> writes() {
		return writes;
	}

	public boolean isEmpty() {
		return writes.isEmpty();
	}

	public static final class Builder {
		private final Map<String, FieldWrite> map = new LinkedHashMap<String, FieldWrite>();

		private Builder() { }

		private static String requireName(String fieldName) {
			if (fieldName == null || fieldName.isEmpty()) {
				throw new IllegalArgumentException("Field name must be non-empty");
			}
			return fieldName;
		}

		public Builder setBoolean(String fieldName, boolean value) {
			String name = requireName(fieldName);
			map.put(name, new FieldWrite(name, FieldKind.BOOLEAN, value ? 1L : 0L, null));
			return this;
		}

		public Builder setByte(String fieldName, byte value) {
			String name = requireName(fieldName);
			map.put(name, new FieldWrite(name, FieldKind.BYTE, value, null));
			return this;
		}

		public Builder setShort(String fieldName, short value) {
			String name = requireName(fieldName);
			map.put(name, new FieldWrite(name, FieldKind.SHORT, value, null));
			return this;
		}

		public Builder setChar(String fieldName, char value) {
			String name = requireName(fieldName);
			map.put(name, new FieldWrite(name, FieldKind.CHAR, value, null));
			return this;
		}

		public Builder setInt(String fieldName, int value) {
			String name = requireName(fieldName);
			map.put(name, new FieldWrite(name, FieldKind.INT, value, null));
			return this;
		}

		public Builder setLong(String fieldName, long value) {
			String name = requireName(fieldName);
			map.put(name, new FieldWrite(name, FieldKind.LONG, value, null));
			return this;
		}

		public Builder setFloat(String fieldName, float value) {
			String name = requireName(fieldName);
			map.put(name, new FieldWrite(name, FieldKind.FLOAT, Float.floatToRawIntBits(value), null));
			return this;
		}

		public Builder setDouble(String fieldName, double value) {
			String name = requireName(fieldName);
			map.put(name, new FieldWrite(name, FieldKind.DOUBLE, Double.doubleToRawLongBits(value), null));
			return this;
		}

		public Builder setRef(String fieldName, Object value) {
			String name = requireName(fieldName);
			map.put(name, new FieldWrite(name, FieldKind.REFERENCE, 0L, value));
			return this;
		}

		public MigrationResult build() {
			if (map.isEmpty()) {
				return EMPTY;
			}
			return new MigrationResult(Collections.unmodifiableMap(new LinkedHashMap<String, FieldWrite>(map)));
		}
	}

	@Override
	public boolean equals(Object o) {
		if (this == o) return true;
		if (!(o instanceof MigrationResult)) return false;
		MigrationResult that = (MigrationResult) o;
		return Objects.equals(writes, that.writes);
	}

	@Override
	public int hashCode() {
		return writes.hashCode();
	}
}
