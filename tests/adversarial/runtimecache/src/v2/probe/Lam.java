package probe;

import java.util.function.Supplier;

/** Lambda call-site fixture, V2: same lambda shape, body constants changed to v2. */
public final class Lam {
	private Lam() {
	}

	public static Supplier<String> make() {
		return () -> "v2-const";
	}

	public static String direct() {
		return "v2-direct";
	}
}
