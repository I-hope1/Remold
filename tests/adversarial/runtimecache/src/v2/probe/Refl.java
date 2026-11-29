package probe;

/**
 * Reflection / MethodHandle / VarHandle layout fixture, V2.
 *
 * <p>Adds {@code long c} plus {@code Object d}, changes {@code run()} body to {@code "v2"} and
 * adds {@code extra()}. The added primitive sorts before the reference fields, so {@code a}'s and
 * {@code b}'s physical slots move (layout drift, docs/offset/01-offset-and-reflection-cache.md §1.1).</p>
 */
public class Refl {
	private int a = 1;
	private Object b = "b1";
	private long c = 11L;
	private Object d = "d1";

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
		return "v2";
	}

	public String tag() {
		return "refl";
	}

	public String extra() {
		return "extra";
	}
}
