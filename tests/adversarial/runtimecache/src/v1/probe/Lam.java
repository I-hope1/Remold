package probe;

import java.util.function.Supplier;

/**
 * Lambda call-site fixture, V1.
 *
 * <p>The lambda body compiles to a synthetic method ({@code lambda$make$0}) inside this class, so a
 * redefine of the enclosing class replaces that method's bytecode. Whether an already-created lambda
 * instance and a newly created one both observe the new body is exactly the call-site question under
 * test (docs/lambda/01-capture-bridge.md).</p>
 */
public final class Lam {
	private Lam() {
	}

	public static Supplier<String> make() {
		return () -> "v1-const";
	}

	public static String direct() {
		return "v1-direct";
	}
}
