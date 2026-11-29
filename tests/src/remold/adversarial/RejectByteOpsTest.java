package remold.adversarial;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * Structural facts about the committed corpus payloads and the byte helpers that produce them.
 *
 * <p>The value of a corpus in git is that a reviewer can see <i>what</i> each attack is: these
 * assertions pin that down mechanically (the bad-magic payload really starts with {@code DEADBEEF},
 * the truncated one really is six bytes, the structural walker really refuses the ones declared as
 * "structural" and really parses the valid controls). If a regeneration ever produced a payload that no
 * longer carries its declared defect, the payload would silently stop testing anything — this test turns
 * that into a build failure.</p>
 *
 * <p>Everything here is pure JVM and deterministic: no redefine, no subprocess, no clock.</p>
 */
class RejectByteOpsTest {

	private static Path corpus;

	@BeforeAll
	static void locate() {
		List<Path> candidates = List.of(
			Paths.get("adversarial/reject/corpus"),
			Paths.get("tests/adversarial/reject/corpus"),
			Paths.get("../tests/adversarial/reject/corpus"));
		for (Path candidate : candidates) {
			if (Files.isRegularFile(candidate.resolve("manifest.json"))) {
				corpus = candidate.toAbsolutePath().normalize();
				return;
			}
		}
		fail("cannot locate adversarial/reject/corpus");
	}

	@Test
	void sha256IsStableAndSensitive() {
		byte[] bytes = { 0x01, 0x02, 0x03 };
		assertEquals("039058c6f2c0cb492c533b0a4d14ef77cc0f78abccced5287d84a1a2011cfb81", RejectBytes.sha256Hex(bytes));
		byte[] changed = bytes.clone();
		changed[2] = 0x04;
		assertTrue(!RejectBytes.sha256Hex(bytes).equals(RejectBytes.sha256Hex(changed)),
			"a one-byte change must change the digest");
	}

	@Test
	void patchersAreBigEndianAndBoundsChecked() {
		byte[] bytes = new byte[8];
		RejectBytes.patchU2(bytes, 0, 0xCAFE);
		RejectBytes.patchU4(bytes, 4, 0x7FFF0000);
		assertArrayEquals(new byte[] { (byte) 0xCA, (byte) 0xFE, 0, 0, 0x7F, (byte) 0xFF, 0, 0 }, bytes);
		assertEquals(0xCAFE, RejectBytes.u2(bytes, 0));
		assertThrows(IllegalArgumentException.class, () -> RejectBytes.patchU2(bytes, 7, 1));
		assertThrows(IllegalArgumentException.class, () -> RejectBytes.truncate(bytes, 9));
	}

	@Test
	void badMagicPayloadCarriesTheDefect() throws IOException {
		byte[] bytes = Files.readAllBytes(corpus.resolve("payloads/A01-bad-magic.class"));
		assertEquals(0xDEADBEEF, RejectBytes.u4(bytes, 0), "the bad-magic payload must not look like a class file");
		RejectClassFile.Malformed malformed = assertThrows(RejectClassFile.Malformed.class,
			() -> RejectClassFile.scan(bytes));
		assertTrue(malformed.getMessage().contains("bad magic"), malformed.getMessage());
	}

	@Test
	void truncatedPayloadsAreShorterThanTheHeader() throws IOException {
		byte[] shortHeader = Files.readAllBytes(corpus.resolve("payloads/A02-short-header.class"));
		assertEquals(6, shortHeader.length);
		assertThrows(RejectClassFile.Malformed.class, () -> RejectClassFile.scan(shortHeader));

		byte[] poolCut = Files.readAllBytes(corpus.resolve("payloads/A04-pool-truncated.class"));
		RejectClassFile.Malformed malformed = assertThrows(RejectClassFile.Malformed.class,
			() -> RejectClassFile.scan(poolCut));
		assertTrue(malformed.getMessage().contains("truncated"), malformed.getMessage());
	}

	@Test
	void declaredLengthLiesAreDetectedByTheStructuralWalk() throws IOException {
		for (String id : List.of("A08-attribute-length-overflow", "B07-code-attribute-length-overflow",
			"C03-annotation-attribute-length-overflow", "D01-huge-code-attribute")) {
			byte[] bytes = Files.readAllBytes(corpus.resolve("payloads/" + id + ".class"));
			assertThrows(RejectClassFile.Malformed.class, () -> RejectClassFile.scan(bytes),
				id + " declares an attribute length that cannot fit the file");
		}
	}

	@Test
	void structurallyValidControlsStillParse() throws IOException {
		RejectClassFile valid = RejectClassFile.scan(Files.readAllBytes(corpus.resolve("payloads/CTRL-valid-v2.class")));
		assertEquals("probe/victim/Victim", valid.thisName);
		assertEquals(55, valid.major, "fixtures are compiled with --release 11 (major 55)");
		RejectClassFile.Member value = valid.method("value", "()I");
		assertNotNull(value, "the control payload must still carry value()I");
		assertNotNull(value.code(), "value()I must have a Code attribute");
		assertEquals(2, value.code().codeLength, "a body-only change keeps the two-byte iconst/ireturn shape");
		assertEquals("counter", valid.fields.get(0).name, "member order is stable for the fixture");
	}

	@Test
	void nameMismatchControlCarriesAnotherClassName() throws IOException {
		RejectClassFile peer = RejectClassFile.scan(Files.readAllBytes(corpus.resolve("payloads/CTRL-name-mismatch.class")));
		assertEquals("probe/victim/Peer", peer.thisName,
			"the name-mismatch control must be a structurally valid class with a different binary name");
	}

	@Test
	void jbrGroupPayloadIsExactlyOneZeroByte() throws IOException {
		byte[] bytes = Files.readAllBytes(corpus.resolve("payloads/G01-truncated-one-byte.class"));
		assertArrayEquals(new byte[] { 0x00 }, bytes, "docs/status.md risk 13 input");
	}

	@Test
	void signatureStringGapPayloadKeepsThePoolLength() throws IOException {
		// The REPORT-GAP payload must be a *valid* class file whose only defect is the mangled signature
		// string; otherwise the JUnit gate check would be measuring a structural failure instead.
		RejectClassFile scan = RejectClassFile.scan(Files.readAllBytes(corpus.resolve("payloads/C07-bad-signature-string.class")));
		assertEquals("probe/victim/Victim", scan.thisName);
		assertNotNull(scan.method("value", "()I"));
	}

	@Test
	void methodAndAttributeOffsetsAreUsableForPatching() throws IOException {
		byte[] v1 = Files.readAllBytes(corpus.resolve("payloads/CTRL-noop-identical.class"));
		RejectClassFile scan = RejectClassFile.scan(v1);
		// Patching a located offset must produce a different-but-parseable defect, not corrupt the walk
		// arbitrarily: this is the invariant the generator relies on for every entry.
		byte[] patched = v1.clone();
		RejectBytes.patchU1(patched, scan.method("value", "()I").code().codeOffset, 0xCB);
		assertEquals(0xCB, RejectBytes.u1(patched, scan.method("value", "()I").code().codeOffset));
		assertNotNull(RejectClassFile.scan(patched).method("value", "()I"),
			"the structural walk must still parse a payload with an illegal opcode"
				+ " (that is why the gate's ASM pass, not the walker, has to catch it)");
	}
}
