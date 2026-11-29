package probe;

/** Enum fixture, V2: same constant set, {@code body()} returns 2 (method-body-only change). */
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
		return 2;
	}
}
