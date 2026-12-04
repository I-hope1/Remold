import java.nio.file.Path;

/**
 * Freshness gate for the pending-lifecycle carrier: judge the product this JVM really loaded, by the stamp that
 * product carries.
 *
 * <p>This class is a copy of the helper the sibling carrier uses: it stays in the default package, next to {@code AgentFreshness} (which is the single
 * implementation of the judgement and is also in the default package). The carrier's probe lives in {@code package
 * remold} because it drives the package-private scanner, and Java forbids a named package from referring to the
 * default package — hence this two-line helper and the one reflective call in the probe. Nothing about the judgement
 * is reimplemented here: {@link AgentFreshness#locateProduct()} decides which product is meant (CodeSource first,
 * a unique {@code -javaagent} candidate second), {@link AgentFreshness#inspect(Path, Path)} decides whether that
 * product is this workspace's output.</p>
 *
 * <p>Three states, and only the first may produce a row verdict:</p>
 * <ul>
 *   <li>{@code FRESH} — the loaded product names itself and its stamp agrees with this workspace;</li>
 *   <li>{@code STALE} — the stamp disagrees: the product is not the output of these sources;</li>
 *   <li>{@code INCONCLUSIVE} — no stamp, no locatable product, or several candidate products.</li>
 * </ul>
 *
 * <p>There is no "1" exit code on purpose: a judgement about the artefact is never a row verdict.</p>
 */
public final class StampGate {

	private StampGate() { }

	/**
	 * @return 0 when the loaded product is this workspace's output, 2 otherwise.
	 */
	public static int run(String label) {
		AgentFreshness.Located located = AgentFreshness.locateProduct();
		print(label, "via", located.via);
		print(label, "product", located.product == null ? "unknown" : located.product.toString());
		if (located.product == null) {
			print(label, "verdict", "INCONCLUSIVE");
			print(label, "reason", "no single loaded product could be located (via=" + located.via + ")");
			return 2;
		}
		AgentFreshness.StampVerdict verdict;
		try {
			verdict = AgentFreshness.inspect(located.product, AgentFreshness.detectWorkspaceRoot());
		} catch (Throwable t) {
			print(label, "verdict", "INCONCLUSIVE");
			print(label, "reason", "the stamp could not be read: " + t);
			return 2;
		}
		print(label, "verdict", verdict.verdict);
		print(label, "reason", verdict.reason);
		if (verdict.readings != null) verdict.readings.forEach((key, value) -> print(label, "reading." + key, value));
		return verdict.verdict.isFresh() ? 0 : 2;
	}

	public static void main(String[] args) {
		System.exit(run(args.length > 0 ? args[0] : "preflight"));
	}

	private static void print(String label, String key, Object value) {
		System.out.println("OBS " + label + ".gate." + key + " = " + value);
	}
}
