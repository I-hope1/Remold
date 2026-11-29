package probe;

/**
 * Reflection / MethodHandle / VarHandle layout fixture, V1.
 *
 * <p>V2 ({@code src/v2}) keeps {@code a} and {@code b}, appends {@code long c} and
 * {@code Object d}, changes the {@code run()} body and adds the {@code extra()} method.
 * Appending a primitive to an all-reference field set forces primitive clustering, so both
 * existing reference slots move (docs/offset/01-offset-and-reflection-cache.md §1.1).</p>
 */
public class Refl {
	private int a = 1;
	private Object b = "b1";

	public int a() {
		return a;
	}

	public Object b() {
		return b;
	}

	public void setA(int v) {
		a = v;
	}

	public void setB(Object v) {
		b = v;
	}

	public String run() {
		return "v1";
	}

	public String tag() {
		return "refl";
	}
}
