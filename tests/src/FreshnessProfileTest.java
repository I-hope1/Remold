import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.LinkedHashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;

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
		AgentFreshness.StampVerdict wrong = judge(stamp("stamp.product.id=remold-agent\n", FINGERPRINT, null, null),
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
