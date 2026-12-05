import java.nio.file.Path;

/**
 * The single freshness gate every carrier calls: {@code java CarrierStampGate <label> <carrierId>}.
 *
 * <p>It exists so that a carrier does not grow a second copy of the judgement. What each carrier must judge comes
 * from {@link AgentFreshness#REQUIRED_PRODUCTS} - {@code mixin-capture} needs the agent <b>and</b> the plugin,
 * {@code agent-freshness} / {@code pending-lifecycle} / {@code r42-reader-coverage} need the agent only - and this
 * class only reports what {@link AgentFreshness#checkRequiredProducts(String, Path)} decided. It is deliberately in
 * the default package: {@code AgentFreshness} is too, and a named package cannot refer to the default package.</p>
 *
 * <p>Output is {@code OBS <label>.gate.<key> = <value>} so the shell keeps parsing what it always parsed
 * ({@code verdict}, {@code reason}, {@code via}, {@code product}), with the per-product readings under
 * {@code reading.<product>.<key>}. The plugin's origin and the digest of the entry actually read are printed
 * separately: they are facts about the container, not part of the verdict.</p>
 *
 * <p>Exit codes: {@code 0} when the merged verdict is FRESH, {@code 2} otherwise (STALE and INCONCLUSIVE are both
 * "do not proceed", and neither is a row verdict), {@code 64} for a usage error, {@code 70} when the judgement
 * itself threw.</p>
 */
public final class CarrierStampGate {

	private CarrierStampGate() { }

	public static void main(String[] args) {
		String label = args.length > 0 ? args[0] : "preflight";
		if (args.length < 2) {
			System.err.println("usage: CarrierStampGate <label> <carrierId>");
			System.exit(64);
		}
		System.exit(run(label, args[1]));
	}

	/** @return 0 when the carrier's required products are all FRESH, 2 otherwise. */
	public static int run(String label, String carrierId) {
		Path workspace = AgentFreshness.detectWorkspaceRoot();
		String[] required;
		try {
			required = AgentFreshness.requiredProducts(carrierId);
		} catch (IllegalArgumentException unknown) {
			print(label, "verdict", "INCONCLUSIVE");
			print(label, "reason", unknown.getMessage());
			return 2;
		}
		AgentFreshness.Located agent = AgentFreshness.locateProduct();
		AgentFreshness.Resolution plugin = AgentFreshness.resolvePluginOrigin();
		print(label, "carrier", carrierId);
		print(label, "required", String.join(",", required));
		print(label, "workspace", workspace);
		print(label, "agent.via", agent.via);
		print(label, "agent.product", agent.product == null ? "unknown" : agent.product.toString());
		print(label, "plugin.origin", plugin.origin == null ? "unknown" : plugin.origin.toString());
		print(label, "plugin.origin.via", plugin.via);
		print(label, "via", required.length > 1 ? agent.via + "/" + plugin.via : agent.via);
		print(label, "product", agent.product == null ? "unknown" : agent.product.toString());
		if (plugin.origin != null) {
			AgentFreshness.StampVerdict pluginOnly = AgentFreshness.judgePlugin(workspace);
			print(label, "plugin.artifact.class.entry.sha256",
				pluginOnly.readings.getOrDefault("artifact.class.entry.sha256", "absent"));
		}
		AgentFreshness.StampVerdict verdict;
		try {
			verdict = AgentFreshness.checkRequiredProducts(carrierId, workspace);
		} catch (Throwable t) {
			print(label, "verdict", "INCONCLUSIVE");
			print(label, "reason", "the judgement threw: " + t);
			return 70;
		}
		print(label, "verdict", verdict.verdict);
		print(label, "reason", verdict.reason);
		if (verdict.readings != null) {
			verdict.readings.forEach((key, value) -> print(label, "reading." + key, value));
		}
		return verdict.verdict.isFresh() ? 0 : 2;
	}

	private static void print(String label, String key, Object value) {
		System.out.println("OBS " + label + ".gate." + key + " = " + value);
	}
}
