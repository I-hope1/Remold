package probe.matrix;

import java.util.ArrayList;
import java.util.List;

/** T12 runtime-matrix fixture: V7: adds a static field with an initializer. Compiled with --release 11 so every runtime can load it. */
public class Host extends Base {

	public int counter = 7;
	public String tag = "v1";
	public static final int LIMIT = 10;
	public static int hits = 0;
	public static int addedHits = 5;

	public int addedHits() {
		return addedHits;
	}

	public int value() {
		return 1;
	}

	public int counter() {
		return counter;
	}

	public String tag() {
		return tag;
	}

	public int limit() {
		return LIMIT;
	}

	public String label() {
		if (counter > 0) return "pos";
		return "neg";
	}

	public Runnable task() {
		return () -> {
			hits++;
		};
	}
}
