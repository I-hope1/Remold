package probe;

/**
 * CallSite target fixture, V1. V2 changes only {@code val}'s body, so a {@code MethodHandle}
 * resolved before the redefine is the "old call path" whose behaviour must be observed.
 */
public final class Body {
	private Body() {
	}

	public static String val() {
		return "v1";
	}

	public static int num() {
		return 1;
	}
}
