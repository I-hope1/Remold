package probe.soak;

import java.util.ArrayList;
import java.util.List;

/**
 * Soak fixture V1: the class that is redefined on every round of the T11 long run.
 *
 * <p>Shape is chosen for <b>long-run observability</b>, not for realism:</p>
 * <ul>
 *   <li>{@code value()} is the generation marker: V2..V5 return 2..5, so a round that silently failed
 *       to take effect is visible in the business value (V oracle) instead of a counter.</li>
 *   <li>{@code counter} / {@code counter()} are read by the probe's business loop, so the
 *       "delete a member that still has readers" payload really has a reader to block on.</li>
 *   <li>{@code label()} keeps a branch + try/catch ({@code StackMapTable} + exception table), so each
 *       redefinition carries a non-trivial method body.</li>
 *   <li>V2/V3/V5 add one instance field each ({@code added}/{@code added2}/{@code added3}); those are the
 *       "add a field" rounds where InitFix has to write the new initializer on <b>existing</b>
 *       instances.</li>
 * </ul>
 *
 * <p>Every version keeps the same class name and only adds members, so the chain V1→V2→V3→V4→V5 is a
 * legal enhanced redefinition chain and old instances keep living across it.</p>
 */
public class Host {

	public int counter = 7;
	public String tag = "v5";
	public List<String> items = new ArrayList<>();

	public Host() {
		items.add("v5");
	}

	public int value() {
		return 5;
	}

	public int added = 21;

	public int added() {
		return added;
	}

	public int added2 = 22;

	public int added2() {
		return added2;
	}

	public long added3 = 33L;

	public long added3() {
		return added3;
	}

	public int stamp() {
		return 1000;
	}

	public int counter() {
		return counter;
	}

	public String tag() {
		return tag;
	}

	public String label() {
		try {
			if (counter > 0) return "pos";
			return "neg";
		} catch (RuntimeException e) {
			return "err";
		}
	}
}
