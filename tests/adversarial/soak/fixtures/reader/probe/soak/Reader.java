package probe.soak;

/**
 * Business reader fixture: real bytecode references to {@code Host}'s members.
 *
 * <p>The soak's business threads must reach the host through an ordinary call site, not only through
 * {@code java.lang.reflect}. Two reasons:</p>
 * <ul>
 *   <li>the "delete a member that still has readers" round can only be refused if the reader scan sees
 *       a loaded class whose bytecode references the member — reflection leaves no such reference, so
 *       the same payload would be accepted as {@code WAIVE_NO_READERS};</li>
 *   <li>it keeps the business end-state assertions on the real dispatch path (invokevirtual / getfield)
 *       instead of on reflective accessors.</li>
 * </ul>
 *
 * <p>This class is loaded once at V1 and never redefined.</p>
 */
public final class Reader {

	private Reader() {
	}

	public static int stampOf(Host host) {
		return host.stamp();
	}

	public static int valueOf(Host host) {
		return host.value();
	}

	public static int counterOf(Host host) {
		return host.counter();
	}

	public static int counterFieldOf(Host host) {
		return host.counter;
	}

	public static String labelOf(Host host) {
		return host.label();
	}
}
