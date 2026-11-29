package probe.matrix;

import java.util.ArrayList;
import java.util.List;

/** T12 runtime-matrix fixture: V6: deletes the tag field together with its accessor. Compiled with --release 11 so every runtime can load it. */
public class Host extends Base {

	public int counter = 7;
	public static final int LIMIT = 10;
	public static int hits = 0;

	public int value() {
		return 1;
	}

	public int counter() {
		return counter;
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
