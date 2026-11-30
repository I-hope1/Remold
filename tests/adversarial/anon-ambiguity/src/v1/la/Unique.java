package la;

/**
 * Control host: two anonymous classes in the same method whose declared method tables differ (the
 * second one adds {@code extra()}), so the structure evidence is unique and strict alignment must
 * still pair them instead of over-rejecting.
 */
public class Unique {

	public Task[] make() {
		return new Task[] {
			new Task() {
				@Override
				public String kind() {
					return "u1-a";
				}
			},
			new Task() {
				@Override
				public String kind() {
					return "u1-b";
				}

				public String extra() {
					return "e1";
				}
			}
		};
	}
}
