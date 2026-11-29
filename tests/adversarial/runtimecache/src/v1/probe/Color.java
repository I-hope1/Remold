package probe;

/**
 * Enum fixture, V1: two constants. V2 changes only the {@code body()} method, so the constant set
 * is unchanged (enum constant-set changes are rejected by the layout gate, see
 * docs/runtime/04-enum-constant-append-infeasibility.md). V2app appends a third constant and is
 * only used to measure what a raw {@code redefineClasses} does to the runtime enum caches.
 */
public enum Color {
	RED(1), GREEN(2);

	private final int code;

	Color(int code) {
		this.code = code;
	}

	public int code() {
		return code;
	}

	public int body() {
		return 1;
	}
}
