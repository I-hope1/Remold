package probe;

import java.util.ArrayList;
import java.util.List;

/**
 * Class-level generic Signature fixture, V1.
 *
 * <p>V2 changes only the class-level {@code Signature} ({@code ArrayList<Integer>}) so that the
 * member-level drift comparison ({@code ReflectionCacheManager.collectMemberMetadataDrift}, which
 * only walks {@code ClassNode.fields}/{@code methods}) has nothing to report; V2sig keeps the
 * class-level signature and changes a member-level one, which is the sensitivity control.</p>
 */
public class Sig extends ArrayList<String> {
	private static final long serialVersionUID = 1L;

	public List<String> items;
}
