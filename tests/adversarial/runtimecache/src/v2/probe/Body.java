package probe;

/** CallSite target fixture, V2: {@code val()} returns "v2", {@code num()} unchanged. */
public final class Body {
	private Body() {
	}

	public static String val() {
		return "v2";
	}

	public static int num() {
		return 1;
	}
}
