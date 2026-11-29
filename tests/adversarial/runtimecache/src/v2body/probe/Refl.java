package probe;

/**
 * Unrelated-input control: identical member schema to V1, only the {@code run()} body changes.
 *
 * <p>Used to prove that the V2 field-set / offset assertions are bound to the field change and not
 * to "some redefine happened": with body-only bytes the declared field set must stay V1's.</p>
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
		return "v2body";
	}

	public String tag() {
		return "refl";
	}
}
