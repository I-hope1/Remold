package ic;

/**
 * Version 1: no {@code added*} fields at all. The v2 hot swap adds six fields with initializers, so
 * the real InitFix patch has to write every one of them through the conditional CAS path.
 */
public class Host {

	public volatile int seq;

	public String tag() {
		return "v1";
	}

	public int seq() {
		return seq;
	}
}
