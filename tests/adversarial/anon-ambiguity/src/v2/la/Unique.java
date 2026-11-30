package la;

/** Version 2 of the control host: identical shape, only the literals change. */
public class Unique {

	public Task[] make() {
		return new Task[] {
			new Task() {
				@Override
				public String kind() {
					return "u2-a";
				}
			},
			new Task() {
				@Override
				public String kind() {
					return "u2-b";
				}

				public String extra() {
					return "e2";
				}
			}
		};
	}
}
