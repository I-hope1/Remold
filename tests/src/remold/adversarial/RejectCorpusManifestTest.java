package remold.adversarial;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * Structural checks on the committed T10 malformed-input corpus.
 *
 * <p>This test is the pure-JVM half of the batch: it never redefines anything and never starts a
 * subprocess. It answers three questions the subprocess probe cannot answer cheaply:</p>
 *
 * <ol>
 *   <li><b>Is the corpus self-consistent?</b> — manifest.json / manifest.tsv twin tables agree, ids and
 *       payload paths are unique, every file exists and its sha256 still matches the recorded digest,
 *       and the ingest case really is the only entry whose bytes no longer match.</li>
 *   <li><b>Does the corpus still exercise all six malformed categories?</b> — A structure, B bytecode,
 *       C metadata, D resource, E semantic, F package, plus the CTRL negative controls and the G
 *       enhanced-JBR group.</li>
 *   <li><b>Do the declared gate expectations still hold?</b> — every payload is fed to the real entry
 *       gate ({@code RemoldAgent.definitionProblem}) and compared with the declared
 *       {@code expect}/{@code expectSource}/{@code expectReason}. A gate that silently stopped rejecting
 *       (or started rejecting a control) turns this red without needing a JVM crash to prove it.</li>
 * </ol>
 *
 * <p>The subprocess {@code tests/adversarial/reject/run.sh} owns the part that needs real
 * {@code redefineClasses}: business end state, residue and the JBR crash regression. Both halves read
 * the same committed corpus, so they cannot drift apart silently.</p>
 */
class RejectCorpusManifestTest {

	private static final String[] MALFORMED_CATEGORIES = {
		"A-structure", "B-bytecode", "C-metadata", "D-resource", "E-semantic", "F-package",
	};
	private static final int EXPECTED_FIXTURE_MAJOR = 55; // --release 11: NestHost/NestMembers + StackMapTable

	private static Path corpus;
	private static List<Entry> entries;
	private static Map<String, Entry> byId;
	private static int fixtureMajor;

	/** One corpus record, parsed from the manifest's fixed shape. */
	private static final class Entry {
		String id;
		String category;
		String expect;
		String expectSource;
		String expectReason;
		String target;
		String payload;
		String members;
		String mutation;
		String sha256;
		int expectValue = -1;

		boolean malformedInput() {
			for (String category : MALFORMED_CATEGORIES) {
				if (category.equals(this.category)) return true;
			}
			return false;
		}
	}

	@BeforeAll
	static void load() throws IOException {
		corpus = locateCorpus();
		fixtureMajor = readFixtureMajor(corpus.resolve("manifest.json"));
		entries = parseEntries(corpus.resolve("manifest.json"));
		byId = new LinkedHashMap<>();
		for (Entry entry : entries) {
			if (byId.put(entry.id, entry) != null) fail("duplicate corpus id: " + entry.id);
		}
	}

	private static Path locateCorpus() {
		List<Path> candidates = List.of(
			Paths.get("adversarial/reject/corpus"),
			Paths.get("tests/adversarial/reject/corpus"),
			Paths.get("../tests/adversarial/reject/corpus"));
		for (Path candidate : candidates) {
			if (Files.isRegularFile(candidate.resolve("manifest.json"))) return candidate.toAbsolutePath().normalize();
		}
		fail("cannot locate the T10 reject corpus (looked for adversarial/reject/corpus/manifest.json)");
		return null;
	}

	// ------------------------------------------------------------------ manifest shape

	@Test
	void manifestIsTheExpectedSchemaAndFixtureMajor() throws IOException {
		String json = Files.readString(corpus.resolve("manifest.json"), StandardCharsets.UTF_8);
		assertTrue(json.contains("\"schema\": \"remold-reject-corpus/1\""), "manifest schema must not change silently");
		assertTrue(json.contains("\"seed\": 20261129"), "the corpus seed must be fixed for reproducibility");
		assertEquals(EXPECTED_FIXTURE_MAJOR, fixtureMajor,
			"fixtures are compiled with --release 11 so the corpus can patch nest/stackmap attributes");
	}

	@Test
	void manifestTwinTableMatchesTheJson() throws IOException {
		List<String> lines = Files.readAllLines(corpus.resolve("manifest.tsv"), StandardCharsets.UTF_8);
		assertFalse(lines.isEmpty(), "manifest.tsv must exist next to manifest.json");
		Set<String> tsvIds = new LinkedHashSet<>();
		for (int i = 1; i < lines.size(); i++) {
			if (lines.get(i).isBlank()) continue;
			String[] columns = lines.get(i).split("\t", -1);
			assertEquals(11, columns.length, "every TSV row keeps the same column count: " + lines.get(i));
			tsvIds.add(columns[0]);
			Entry entry = byId.get(columns[0]);
			assertNotNull(entry, "TSV id missing from the JSON manifest: " + columns[0]);
			assertEquals(entry.category, columns[1], "category drifted for " + columns[0]);
			assertEquals(entry.expect, columns[2], "expect drifted for " + columns[0]);
			assertEquals(entry.expectSource, columns[3], "expectSource drifted for " + columns[0]);
		}
		assertEquals(byId.keySet(), tsvIds, "manifest.tsv and manifest.json must list the same entries");
	}

	@Test
	void everyPayloadFileExistsAndMatchesItsDigest() throws IOException {
		int checked = 0;
		int tampered = 0;
		for (Entry entry : entries) {
			if (entry.sha256 == null || entry.sha256.equals("-")) continue;
			Path payload = corpus.resolve(entry.payload);
			assertTrue(Files.isRegularFile(payload), "missing payload file for " + entry.id + ": " + entry.payload);
			String actual = RejectBytes.sha256Hex(Files.readAllBytes(payload));
			checked++;
			if ("F05-package-digest-mismatch".equals(entry.id)) {
				// The point of the ingest case: the bytes on disk must differ from the recorded digest.
				assertFalse(actual.equals(entry.sha256),
					"the tampered ingest payload must not match the recorded digest");
				tampered++;
			} else {
				assertEquals(entry.sha256, actual, "payload bytes drifted without a manifest update: " + entry.id);
			}
		}
		assertTrue(checked >= 38, "expected the full corpus to be present, checked only " + checked);
		assertEquals(1, tampered, "there must be exactly one ingest (digest-mismatch) payload");
	}

	@Test
	void everyMalformedCategoryIsCoveredAndRejectsWithANamedReason() {
		Map<String, Integer> perCategory = new LinkedHashMap<>();
		for (Entry entry : entries) {
			if (!entry.malformedInput()) continue;
			perCategory.merge(entry.category, 1, Integer::sum);
			// Ingest refusals carry no agent log line (the payload never reaches the agent), so only the
			// gate/JVM sources must name a mechanism.
			boolean mustNameReason = "reject".equals(entry.expect) && !"-".equals(entry.payload)
				&& !"ingest".equals(entry.expectSource);
			if (mustNameReason) {
				assertFalse("-".equals(entry.expectReason),
					"a rejecting entry must name the mechanism that refuses it: " + entry.id);
				assertTrue(Set.of("gate", "jvm", "ingest", "any").contains(entry.expectSource),
					"unexpected expectSource for " + entry.id + ": " + entry.expectSource);
			}
		}
		for (String category : MALFORMED_CATEGORIES) {
			Integer count = perCategory.get(category);
			assertNotNull(count, "corpus category disappeared: " + category);
			assertTrue(count >= 3, "category " + category + " lost coverage: only " + count + " entries");
		}
	}

	@Test
	void negativeControlsArePresentAndExpectAcceptance() {
		Entry valid = byId.get("CTRL-valid-v2");
		assertNotNull(valid, "the 'valid payload must be accepted' control is mandatory (always-reject harness)");
		assertEquals("accept", valid.expect);
		assertEquals(2, valid.expectValue, "the accepted payload must change the business value to 2");

		Entry identical = byId.get("CTRL-noop-identical");
		assertNotNull(identical, "re-submitting identical bytes must be accepted and keep the value");
		assertEquals(1, identical.expectValue);

		Entry unrelated = byId.get("CTRL-unrelated-sourcefile");
		assertNotNull(unrelated, "a semantically unrelated mutation must not be rejected");
		assertEquals("accept", unrelated.expect);

		Entry mismatch = byId.get("CTRL-name-mismatch");
		assertNotNull(mismatch, "a structurally valid class with the wrong binary name must be refused");
		assertEquals("reject", mismatch.expect);
		assertEquals("gate", mismatch.expectSource);
	}

	@Test
	void jbrCrashGroupIsPresent() throws IOException {
		Entry truncated = byId.get("G01-truncated-one-byte");
		assertNotNull(truncated, "group G needs the one-byte {0x00} payload from docs/status.md risk 13");
		assertEquals("G-jbr-crash", truncated.category);
		byte[] payload = read(truncated.payload);
		assertEquals(1, payload.length, "the G payload is exactly one byte");
		assertEquals(0, payload[0] & 0xFF, "and that byte is {0x00}, the input from docs/status.md risk 13");
	}

	// ------------------------------------------------------------------ declared expectations vs the real gate

	/**
	 * Feeds every payload to the real entry gate and checks the declared verdict.
	 *
	 * <p>This is the corpus↔product coupling that survives without a subprocess: if the gate becomes
	 * weaker (payload admitted) or stricter (control refused), the corpus expectations stop matching and
	 * this test fails. The probe still owns the end-state half (old class usable / no residue).</p>
	 */
	@Test
	void gateVerdictsMatchTheDeclaredExpectations() throws Exception {
		Method definitionProblem = Class.forName("remold.RemoldAgent")
			.getDeclaredMethod("definitionProblem", Class.class, byte[].class);
		definitionProblem.setAccessible(true);
		Class<?> victim = Class.forName("probe.victim.Victim", false, ClassLoader.getSystemClassLoader());

		int gateChecked = 0;
		for (Entry entry : entries) {
			if (!entry.malformedInput() && !"CTRL-control".equals(entry.category) && !"G-jbr-crash".equals(entry.category)) {
				continue; // package-level entries have no single payload of their own
			}
			if (!"victim".equals(entry.target)) {
				// Companion payloads target probe.victim.Peer; Gradle only has the Victim name mirror on its
				// classpath, and the gate's name check would fire for an unrelated reason.
				continue;
			}
			if ("ingest".equals(entry.expectSource)) continue; // bytes are deliberately not the declared payload
			if (entry.payload.equals("-")) continue;
			byte[] bytes = read(entry.payload);
			String problem = (String) definitionProblem.invoke(null, victim, bytes);
			switch (entry.expect) {
				case "reject" -> {
					if ("gate".equals(entry.expectSource)) {
						assertNotNull(problem, "the gate must refuse " + entry.id + " (" + entry.mutation + ")");
						assertTrue(problem.contains(entry.expectReason),
							entry.id + " is refused for a different reason than declared;"
								+ " expected '" + entry.expectReason + "' in: " + problem);
						gateChecked++;
					} else {
						assertNull(problem, entry.id + " declares a JVM-level refusal, so the gate must admit it"
							+ " (otherwise the corpus is testing the gate twice): " + problem);
					}
				}
				case "accept" -> assertNull(problem,
					"the gate must admit the control " + entry.id + " (an always-reject gate is not a fix): " + problem);
				default -> { /* containment/deterministic entries are batch-level; run.sh covers them */ }
			}
		}
		assertTrue(gateChecked >= 20, "too few gate-refusal expectations were exercised: " + gateChecked);
	}

	// ------------------------------------------------------------------ parsing helpers

	private static byte[] read(String payloadFile) throws IOException {
		return Files.readAllBytes(corpus.resolve(payloadFile));
	}

	private static int readFixtureMajor(Path manifest) throws IOException {
		String json = Files.readString(manifest, StandardCharsets.UTF_8);
		int at = json.indexOf("\"fixtureMajor\":");
		assertTrue(at > 0, "manifest must declare fixtureMajor");
		int end = json.indexOf(',', at);
		return Integer.parseInt(json.substring(at + 15, end).trim());
	}

	/** Parses the generator's fixed manifest shape (one flat object per entry). */
	private static List<Entry> parseEntries(Path manifest) throws IOException {
		String json = Files.readString(manifest, StandardCharsets.UTF_8);
		int arrayAt = json.indexOf("\"entries\": [");
		assertTrue(arrayAt > 0, "manifest must contain an entries array");
		String body = json.substring(arrayAt);
		List<Entry> parsed = new ArrayList<>();
		int cursor = 0;
		while (true) {
			int open = body.indexOf('{', cursor);
			if (open < 0) break;
			int close = body.indexOf('}', open);
			assertTrue(close > open, "unterminated entry object in manifest");
			String block = body.substring(open, close);
			Entry entry = new Entry();
			entry.id = stringField(block, "id");
			entry.category = stringField(block, "category");
			entry.expect = stringField(block, "expect");
			entry.expectSource = stringField(block, "expectSource");
			entry.expectReason = stringField(block, "expectReason");
			entry.target = stringField(block, "target");
			entry.payload = stringField(block, "payload");
			entry.members = stringField(block, "members");
			entry.mutation = stringField(block, "mutation");
			entry.sha256 = stringField(block, "sha256");
			String value = stringField(block, "expectValue");
			if (value != null) entry.expectValue = Integer.parseInt(value);
			assertNotNull(entry.id, "entry without an id: " + block);
			parsed.add(entry);
			cursor = close + 1;
		}
		return parsed;
	}

	private static String stringField(String block, String key) {
		String needle = "\"" + key + "\":";
		int at = block.indexOf(needle);
		if (at < 0) return null;
		int cursor = at + needle.length();
		while (cursor < block.length() && Character.isWhitespace(block.charAt(cursor))) cursor++;
		if (cursor >= block.length()) return null;
		char first = block.charAt(cursor);
		if (first == '"') {
			int start = cursor + 1;
			int end = start;
			while (end < block.length()) {
				char c = block.charAt(end);
				if (c == '\\') { end += 2; continue; }
				if (c == '"') break;
				end++;
			}
			return block.substring(start, end);
		}
		int end = cursor;
		while (end < block.length() && (Character.isDigit(block.charAt(end)) || block.charAt(end) == '-')) end++;
		return block.substring(cursor, end);
	}
}
