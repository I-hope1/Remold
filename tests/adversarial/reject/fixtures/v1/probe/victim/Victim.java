package probe.victim;

import java.util.ArrayList;
import java.util.List;

/**
 * T10 victim class, v1 (the version that is <b>loaded</b> by the probe JVM and must stay usable after
 * every rejected payload).
 *
 * <p>Shape is deliberately rich so the corpus can mutate real metadata instead of synthetic stubs:
 * generics ({@code Signature}), a runtime annotation, an inner class ({@code NestHost}/{@code NestMembers}),
 * a string concat ({@code invokedynamic} + {@code BootstrapMethods}), branches and a try/catch
 * ({@code StackMapTable} + exception table), and two members of each collision-prone shape
 * (two {@code int} fields, two {@code int(int)} methods) for the duplicate-member entries.</p>
 *
 * <p>The v2/v3 sources must keep the <b>same member set and descriptors</b>; only method bodies and
 * string/int constants change, so "v1 loaded, v2 as {@code ClassDefinition}" is a legal body-only
 * redefinition on a stock JVM.</p>
 */
@Marker(name = "v1", values = {1, 2, 3})
public class Victim {

	public int counter = 7;
	public int marks = 9;
	public List<String> items;
	private long stamp = 11L;

	public int value() {
		return 1;
	}

	public int add(int a, int b) {
		return a + b;
	}

	public int guarded(int x) {
		return (x + 1) * 2 - (x > 0 ? 1 : 0);
	}

	public int scaled(int x) {
		return x * 100;
	}

	public String label(int x) {
		try {
			if (x > 0) return "pos";
			return "neg";
		} catch (RuntimeException e) {
			return "err";
		}
	}

	public String concat(String s) {
		return "v1:" + s;
	}

	public List<String> items() {
		List<String> out = new ArrayList<>();
		out.add("v1");
		return out;
	}

	public class Inner {
		public int innerValue() {
			return 1;
		}
	}
}
