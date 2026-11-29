package probe;

import java.util.ArrayList;
import java.util.List;

/**
 * Member-level Signature sensitivity control: class-level signature unchanged, the {@code items}
 * field's generic signature changes, which the member-level comparison must detect.
 */
public class Sig extends ArrayList<String> {
	private static final long serialVersionUID = 1L;

	public List<Integer> items;
}
