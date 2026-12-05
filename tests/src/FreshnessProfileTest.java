import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.LinkedHashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The profile-aware judgement, exercised with synthetic stamps only.
 *
 * <p>Every case states both directions: the shape that must pass and the one that must not. A test that only asserts
 * failures proves that something is red, not that the gate tells the two apart - and telling them apart is the whole
 * point of the axes below.</p>
 */
public final class FreshnessProfileTest {

	private static final String ANCHOR = "remold/mixin/MixinHotSwap.class";
	private static final byte[] PRODUCT_BYTES = new byte[] { 1, 2, 3, 4 };
	private static final String FINGERPRINT = "fingerprint-of-this-workspace";

	// ------------------------------------------------------------------ product identity

	@Test
	void missingProductIdIsInconclusiveWhileTheSameStampWithAnIdIsFresh() {
		String withoutId = stamp("", FINGERPRINT, null, null);
		AgentFreshness.StampVerdict missing = judge(withoutId, null, null);
		assertEquals(AgentFreshness.Verdict.INCONCLUSIVE, missing.verdict,
			"a stamp with no product.id names no product, so it cannot be compared: expected INCONCLUSIVE, got "
				+ missing.verdict + " (" + missing.reason + ")");
		assertEquals("product-id-missing", missing.reason,
			"the reason for an absent product.id must say so rather than borrowing another axis: got " + missing.reason);

		AgentFreshness.StampVerdict present = judge(stamp("stamp.product.id=plugin-mixin\n", FINGERPRINT, null, null),
			null, null);
		assertEquals(AgentFreshness.Verdict.FRESH, present.verdict,
			"the same stamp carrying the right product.id must pass, otherwise the case above proves nothing about "
				+ "the id axis: expected FRESH, got " + present.verdict + " (" + present.reason + ")");
	}

	@Test
	void wrongProductIdIsStaleOnTheProductAxisWhileTheRightOneIsFresh() {
		AgentFreshness.StampVerdict wrong = judge(stamp("stamp.product.id=agent\n", FINGERPRINT, null, null),
			null, null);
		assertEquals(AgentFreshness.Verdict.STALE, wrong.verdict,
			"a stamp that names another product is a definite finding, not an absence: expected STALE, got "
				+ wrong.verdict + " (" + wrong.reason + ")");
		assertEquals("product", wrong.reason,
			"the wrong-product case must be attributed to the product axis: got " + wrong.reason);

		AgentFreshness.StampVerdict right = judge(stamp("stamp.product.id=plugin-mixin\n", FINGERPRINT, null, null),
			null, null);
		assertEquals(AgentFreshness.Verdict.FRESH, right.verdict,
			"the matching id must pass in the same case, otherwise a red here cannot be attributed to the id: got "
				+ right.verdict + " (" + right.reason + ")");
	}

	// ------------------------------------------------------------------ sources manifest

	@Test
	void absentManifestDoesNotParticipateButAMismatchingOneBreaksTheSourcesAxis() {
		String noManifest = stamp("stamp.product.id=plugin-mixin\n", FINGERPRINT, null, null);
		AgentFreshness.StampVerdict absent = judge(noManifest, null, null);
		assertEquals(AgentFreshness.Verdict.FRESH, absent.verdict,
			"a stamp written before the manifest existed must stay judgeable by the fingerprint: expected FRESH, got "
				+ absent.verdict + " (" + absent.reason + ")");

		String declared = stamp("stamp.product.id=plugin-mixin\nstamp.sources.manifest=manifest-a\n", FINGERPRINT,
			null, null);
		AgentFreshness.StampVerdict same = judge(declared, "manifest-a", null);
		assertEquals(AgentFreshness.Verdict.FRESH, same.verdict,
			"a manifest that matches the workspace must not become a failure: expected FRESH, got " + same.verdict
				+ " (" + same.reason + ")");

		AgentFreshness.StampVerdict different = judge(declared, "manifest-b", null);
		assertEquals(AgentFreshness.Verdict.STALE, different.verdict,
			"a manifest that disagrees with the workspace means the two sides hash different file sets: expected "
				+ "STALE, got " + different.verdict + " (" + different.reason + ")");
		assertEquals("sources", different.reason,
			"a manifest mismatch belongs to the sources axis: got " + different.reason);
	}

	// ------------------------------------------------------------------ product entries

	@Test
	void mismatchingProductEntriesIsStaleOnTheProductAxisWhileMatchingOnesPass() {
		String declared = stamp("stamp.product.id=plugin-mixin\nstamp.product.entries.sha256=entries-a\n", FINGERPRINT,
			null, null);
		AgentFreshness.StampVerdict same = judge(declared, null, "entries-a");
		assertEquals(AgentFreshness.Verdict.FRESH, same.verdict,
			"an entries digest that matches the recomputed one must pass: expected FRESH, got " + same.verdict
				+ " (" + same.reason + ")");

		AgentFreshness.StampVerdict different = judge(declared, null, "entries-b");
		assertEquals(AgentFreshness.Verdict.STALE, different.verdict,
			"a digest that disagrees with the recomputed one means the product is not the one that was stamped: "
				+ "expected STALE, got " + different.verdict + " (" + different.reason + ")");
		assertEquals("product", different.reason,
			"an entries mismatch belongs to the product axis: got " + different.reason);

		// Absence is compatible, but it must not hand out a pass on its own: with the per-class reading broken the
		// product axis still fails even though no entries digest was declared.
		AgentFreshness.StampVerdict absentButClassWrong = judge(
			stamp("stamp.product.id=plugin-mixin\n", FINGERPRINT, null, null), null, null, new byte[] { 9, 9 });
		assertEquals(AgentFreshness.Verdict.STALE, absentButClassWrong.verdict,
			"without an entries digest the per-class comparison still decides the product axis, so a replaced class "
				+ "must be STALE rather than silently passing: got " + absentButClassWrong.verdict + " ("
				+ absentButClassWrong.reason + ")");
	}

	// ------------------------------------------------------------------ merging products

	@Test
	void aFreshAgentDoesNotExcuseAnUnidentifiablePlugin() {
		assertEquals(AgentFreshness.Verdict.INCONCLUSIVE,
			AgentFreshness.mergeVerdicts(AgentFreshness.Verdict.FRESH, AgentFreshness.Verdict.INCONCLUSIVE),
			"a healthy agent plus an unidentifiable plugin must not merge to a pass, otherwise a product that never "
				+ "loaded reads as fresh");
		assertEquals(AgentFreshness.Verdict.FRESH,
			AgentFreshness.mergeVerdicts(AgentFreshness.Verdict.FRESH, AgentFreshness.Verdict.FRESH),
			"two fresh products must still merge to FRESH, otherwise the rule above would be indistinguishable from "
				+ "refusing everything");
	}

	@Test
	void staleOutranksInconclusiveAndFreshnessNeedsEveryProduct() {
		assertEquals(AgentFreshness.Verdict.STALE,
			AgentFreshness.mergeVerdicts(AgentFreshness.Verdict.FRESH, AgentFreshness.Verdict.STALE),
			"a stale product is a definite finding and must outrank a healthy one");
		assertEquals(AgentFreshness.Verdict.STALE,
			AgentFreshness.mergeVerdicts(AgentFreshness.Verdict.INCONCLUSIVE, AgentFreshness.Verdict.STALE),
			"stale must also outrank inconclusive: reporting an absence would hide a definite mismatch");
		assertEquals(AgentFreshness.Verdict.INCONCLUSIVE,
			AgentFreshness.mergeVerdicts(AgentFreshness.Verdict.FRESH, (AgentFreshness.Verdict) null),
			"a product that produced no verdict at all is an absence, not a pass");
	}

	// ------------------------------------------------------------------ origin resolution

	@Test
	void containerResolutionHandlesFileAndJarLocationsAndRefusesTheRest() throws Exception {
		java.nio.file.Path jar = java.nio.file.Path.of("/tmp/example/plugin.jar");
		assertEquals(jar, AgentFreshness.resolveContainer(jar.toUri()),
			"a file: location must resolve to its own path, whether it names a jar or a directory");
		assertEquals(jar, AgentFreshness.resolveContainer(
			java.net.URI.create("jar:file:/tmp/example/plugin.jar!/remold/mixin/MixinHotSwap.class")),
			"a jar: location must yield the container, not the entry: handing the whole URI to Path.of throws "
				+ "FileSystemNotFoundException");
		assertEquals(null, AgentFreshness.resolveContainer(java.net.URI.create("http://example/plugin.jar")),
			"an unknown scheme must resolve to nothing rather than to a guess");
		assertEquals(null, AgentFreshness.resolveContainer((java.net.URI) null),
			"an absent location must resolve to nothing");
		// A directory is a valid container too, and it is the caller - not this function - that decides which it is.
		java.nio.file.Path dir = java.nio.file.Path.of("/tmp/example/classes");
		assertEquals(dir, AgentFreshness.resolveContainer(dir.toUri()),
			"a file: location naming a directory must come back unchanged so the caller can treat it as a product");
	}

	// ------------------------------------------------------------------ carrier registry

	@Test
	void anUnknownCarrierFailsWithTheKnownListInsteadOfGuessing() {
		IllegalArgumentException failure = assertThrows(IllegalArgumentException.class,
			() -> AgentFreshness.requiredProducts("no-such-carrier"),
			"an unlisted carrier must fail: defaulting to 'agent only' would drop the plugin, defaulting to 'both' "
				+ "would make carriers red on machines without one");
		assertTrue(failure.getMessage().contains("mixin-capture"),
			"the error must list the known carriers so the caller can fix the id; got: " + failure.getMessage());
		assertTrue(failure.getMessage().contains("agent-freshness"),
			"the error must list every known carrier, not a sample; got: " + failure.getMessage());
		assertEquals(2, AgentFreshness.requiredProducts("mixin-capture").length,
			"mixin-capture exercises the plugin, so it needs both products");
		assertEquals(1, AgentFreshness.requiredProducts("agent-freshness").length,
			"agent-freshness never loads the plugin, so it must need the agent alone");
	}

	@Test
	void aCarrierThatNeedsOnlyTheAgentNeverConsultsThePluginLocator(@org.junit.jupiter.api.io.TempDir
	                                                               java.nio.file.Path workspace)
		throws Exception {
		java.nio.file.Path agentProduct = syntheticProduct(workspace, "agent", AGENT_CLASSES, false, false);
		boolean[] pluginAsked = { false };
		AgentFreshness.StampVerdict verdict = AgentFreshness.checkRequiredProducts("agent-freshness", workspace,
			() -> new AgentFreshness.Located(agentProduct, "test"),
			() -> {
				pluginAsked[0] = true;
				throw new IllegalStateException("the plugin locator must not be consulted for this carrier");
			});
		assertFalse(pluginAsked[0],
			"an agent-only carrier asked the plugin locator: that would make it red on machines without a plugin");
		assertEquals(AgentFreshness.Verdict.FRESH, verdict.verdict,
			"with a matching agent product the carrier must pass on its own: got " + verdict.verdict + " ("
				+ verdict.reason + ")");
	}

	@Test
	void aDualProductCarrierMergesBothProductsAndNeverLetsAFreshAgentExcuseThePlugin(
		@org.junit.jupiter.api.io.TempDir java.nio.file.Path workspace) throws Exception {
		java.nio.file.Path agentProduct = syntheticProduct(workspace, "agent", AGENT_CLASSES, false, false);

		// The plugin could not be located at all: the agent is fresh, the merged answer still must not be.
		AgentFreshness.StampVerdict missingPlugin = AgentFreshness.checkRequiredProducts("mixin-capture", workspace,
			() -> new AgentFreshness.Located(agentProduct, "test"), () -> new AgentFreshness.Located(null, "none"));
		assertEquals(AgentFreshness.Verdict.INCONCLUSIVE, missingPlugin.verdict,
			"a fresh agent plus an unlocatable plugin must stay INCONCLUSIVE: got " + missingPlugin.verdict + " ("
				+ missingPlugin.reason + ")");
		assertTrue(missingPlugin.readings.containsKey("plugin-mixin.product"),
			"both products must appear in the readings, otherwise the plugin was skipped: "
				+ new java.util.TreeSet<>(missingPlugin.readings.keySet()));

		// The plugin is present but stale: a definite finding outranks the healthy agent.
		java.nio.file.Path stalePlugin = syntheticProduct(workspace, "plugin-mixin",
			new String[] { "remold/mixin/MixinHotSwap.class" }, false, true);
		AgentFreshness.StampVerdict staleAnswer = AgentFreshness.checkRequiredProducts("mixin-capture", workspace,
			() -> new AgentFreshness.Located(agentProduct, "test"),
			() -> new AgentFreshness.Located(stalePlugin, "test"));
		assertEquals(AgentFreshness.Verdict.STALE, staleAnswer.verdict,
			"a stale plugin must make the carrier stale even though the agent is fresh: got " + staleAnswer.verdict
				+ " (" + staleAnswer.reason + ")");
	}

	// ------------------------------------------------------------------ helpers

	/** Synthetic stamp text; {@code extra} lines go after the schema line. */
	private static String stamp(String extra, String fingerprint, String unusedManifest, String unusedEntries) {
		return "stamp.schema=1\n"
			+ "stamp.form=jar\n"
			+ extra
			+ "stamp.classes.count=1\n"
			+ "stamp.class." + ANCHOR + ".pre=" + sha256(PRODUCT_BYTES) + "\n"
			+ "stamp.class." + ANCHOR + ".post=" + sha256(PRODUCT_BYTES) + "\n"
			+ "stamp.sources.fingerprint=" + fingerprint + "\n";
	}

	private static AgentFreshness.StampVerdict judge(String stampText, String manifest, String entries) {
		return judge(stampText, manifest, entries, PRODUCT_BYTES);
	}

	private static AgentFreshness.StampVerdict judge(String stampText, String manifest, String entries,
	                                                 byte[] productBytes) {
		Map<String, byte[]> productClasses = new LinkedHashMap<>();
		productClasses.put(ANCHOR, productBytes);
		Map<String, byte[]> buildOutput = new LinkedHashMap<>();
		buildOutput.put(ANCHOR, PRODUCT_BYTES);
		return AgentFreshness.judgeStamp(AgentFreshness.PLUGIN_MIXIN_PROFILE, stampText, true, productClasses,
			buildOutput, FINGERPRINT, manifest, entries);
	}

	private static final String[] AGENT_CLASSES = { "remold/RemoldAgent.class", "remold/ref/InitFix.class" };

	/**
	 * A directory-form product plus the matching build output, so the judge can reach FRESH without any real artefact.
	 *
	 * @param distortProduct write different bytes into the product than the stamp declares (a replaced product)
	 */
	private static java.nio.file.Path syntheticProduct(java.nio.file.Path workspace, String productId,
	                                                  String[] classes, boolean unusedFlag, boolean distortProduct)
		throws java.io.IOException {
		java.nio.file.Path product = java.nio.file.Files.createDirectories(workspace.resolve("product-" + productId
			+ "-" + classes.length));
		StringBuilder stamp = new StringBuilder();
		stamp.append("stamp.schema=1\n");
		stamp.append("stamp.form=dir\n");
		stamp.append("stamp.product.id=").append(productId).append('\n');
		stamp.append("stamp.classes.count=").append(classes.length).append('\n');
		for (String resource : classes) {
			byte[] declared = ("declared-bytes-of-" + resource).getBytes(StandardCharsets.UTF_8);
			byte[] written = distortProduct ? ("replaced-bytes-of-" + resource).getBytes(StandardCharsets.UTF_8) : declared;
			stamp.append("stamp.class.").append(resource).append(".pre=").append(sha256(declared)).append('\n');
			java.nio.file.Path file = product.resolve(resource);
			java.nio.file.Files.createDirectories(file.getParent());
			java.nio.file.Files.write(file, written);
			java.nio.file.Path built = workspace.resolve("core/build/classes/java/main").resolve(resource);
			java.nio.file.Files.createDirectories(built.getParent());
			java.nio.file.Files.write(built, declared);
		}
		java.nio.file.Files.createDirectories(workspace.resolve("api/src"));
		java.nio.file.Files.createDirectories(workspace.resolve("core/src"));
		java.nio.file.Files.createDirectories(workspace.resolve("plugin-mixin/src"));
		stamp.append("stamp.sources.fingerprint=").append(AgentFreshness.sourceFingerprint(workspace)).append('\n');
		java.nio.file.Path stampFile = product.resolve(AgentFreshness.STAMP_ENTRY);
		java.nio.file.Files.createDirectories(stampFile.getParent());
		java.nio.file.Files.write(stampFile, stamp.toString().getBytes(StandardCharsets.UTF_8));
		return product;
	}

	private static String sha256(byte[] bytes) {
		try {
			StringBuilder hex = new StringBuilder();
			for (byte b : MessageDigest.getInstance("SHA-256").digest(bytes)) {
				hex.append(String.format("%02x", b));
			}
			return hex.toString();
		} catch (Exception e) {
			throw new IllegalStateException(e);
		}
	}

	static {
		// Keeps the anchor honest if the profile ever renames its class list.
		if (!ANCHOR.equals(AgentFreshness.PLUGIN_MIXIN_PROFILE.stampClasses[0])) {
			throw new IllegalStateException("the profile's anchor class changed: " + AgentFreshness.PLUGIN_MIXIN_PROFILE
				.stampClasses[0] + ", expected " + ANCHOR);
		}
		if (!"plugin-mixin".equals(AgentFreshness.PLUGIN_MIXIN_PROFILE.productId)) {
			throw new IllegalStateException("PLUGIN_MIXIN_PROFILE product id is not plugin-mixin");
		}
	}
}
