package la;

/**
 * Version 2 keeps the same three-candidate shape but the developer swapped the first two bodies: what
 * used to be "a1" now returns "b2" and vice versa. No evidence the aligner consumes can tell which new
 * candidate corresponds to which old one, so any pairing would be a guess - and an ordinal pairing
 * would silently hand an old instance the other candidate's implementation.
 */
public class Host {

	public Task[] make() {
		return new Task[] {
			new Task() {
				@Override
				public String kind() {
					return "b2";
				}
			},
			new Task() {
				@Override
				public String kind() {
					return "b1";
				}
			},
			new Task() {
				@Override
				public String kind() {
					return "b3";
				}
			}
		};
	}
}
