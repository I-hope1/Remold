package remold;

/**
 * Single source of truth for the {@code [LAYOUT-REINIT]} message emitted when an instance field type change is
 * allowed without {@code @RemoldReinit}.
 *
 * <p>Contract: the message must describe what actually happens to <b>surviving</b> instances. Measured on JBR 21
 * and 25.0.2 (bare-redefine matrix in {@code FieldTypeMatrixProbe}, production pipeline in
 * {@code TypeChangedFieldResetProbe}): the enhanced VM keeps a value whose runtime class is still assignable to the
 * new declared type, and nulls one that is not; the InitFix patch then only writes while the slot still holds the
 * type default. So the honest wording is “assignable values are kept, null / non-assignable values start from the new
 * constructor initializer” — never “all surviving instances are reset”, which would promise a discard that does not
 * happen ({@code docs/status.md}, row “类型改变字段的补值”).</p>
 */
final class LayoutReinitLog {

	private LayoutReinitLog() {}

	/**
	 * @param target how the caller wants the class spelled (dotted name, internal name, or a prefixed variant such as
	 *               {@code "Dynamic class a/B"})
	 * @param detail layout-gate detail, or {@code "?"} when the caller has no layout result at hand
	 */
	static String allowance(String target, String detail) {
		return "[LAYOUT-REINIT] " + target + ": field type change allowed (" + detail + ");"
		     + " surviving instances keep values that are still assignable to the new type;"
		     + " null or non-assignable values start from the new constructor initializer";
	}
}
