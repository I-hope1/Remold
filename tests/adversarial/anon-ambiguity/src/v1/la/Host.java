package la;

/**
 * Ambiguous host: three anonymous classes created inside the SAME method, all implementing the same
 * interface with the same (empty) field table and the same declared method table. They differ only in
 * the string literal their method returns, and literals are excluded from every piece of evidence the
 * aligner consumes, so the three candidates are genuinely indistinguishable to the algorithm.
 */
public class Host {

	public Task[] make() {
		return new Task[] {
			new Task() {
				@Override
				public String kind() {
					return "a1";
				}
			},
			new Task() {
				@Override
				public String kind() {
					return "a2";
				}
			},
			new Task() {
				@Override
				public String kind() {
					return "a3";
				}
			}
		};
	}
}
