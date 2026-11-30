package ic;

/**
 * Version 2: adds one field per production slot type, each with a non-default initializer. The patch
 * generated for these fields writes them with {@code KIND_CONDITIONAL}, so a business write that
 * happens between stage A and the patch must survive.
 */
public class Host {

	public volatile int seq;
	public int added = 100;
	public long addedLong = 100L;
	public boolean addedFlag = true;
	public float addedFloat = 100.5f;
	public double addedDouble = 100.5d;
	public Object addedRef = "init";

	public String tag() {
		return "v2";
	}

	public int seq() {
		return seq;
	}
}
