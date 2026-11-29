package probe;

/**
 * Enum fixture, appended constant (BLUE). Production Remold rejects this shape
 * (ENUM_CONSTANT_SET_CHANGED, docs/runtime/04); this version exists only to measure the raw
 * {@code redefineClasses} runtime-cache behaviour the rejection protects against.
 */
public enum Color {
	RED(1), GREEN(2), BLUE(3);

	private final int code;

	Color(int code) {
		this.code = code;
	}

	public int code() {
		return code;
	}

	public int body() {
		return 2;
	}
}
