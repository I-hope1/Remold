package remold.adversarial;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import remold.RemoldAgent;
import remold.util.ClassFileScan;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Regression pin for C1 on the file scan/parse layer: a changed file that cannot be read or parsed must be
 * <b>reported</b> (one English warn line + one skip-ledger entry naming the file and the reason), never
 * dropped by a bare {@code catch (Throwable ignored)}.
 *
 * <p>Why this is the right seam: the batch loop feeds every changed file through
 * {@link ClassFileScan#read(Path, ClassFileScan.Ledger)} and
 * {@link ClassFileScan#className(Path, byte[], ClassFileScan.Ledger)} before any gate can see it, so the
 * helper's contract is exactly the "scan layer" contract. A truncated class file used to throw
 * {@code ArrayIndexOutOfBoundsException} out of the ASM parser into the loop's silent catch — the class
 * simply never appeared in the round, indistinguishable from "this file was not part of the save".</p>
 *
 * <p>Two controls, as required: (a) the <b>de-trigger</b> side is a valid class file — it must produce no
 * ledger entry and no warn, so an "always report" implementation cannot pass; (b) the <b>unrelated input</b>
 * side runs the malformed payload and then an unrelated valid class in the same ledger, proving the report is
 * bound to the bad input rather than to "some call happened".</p>
 */
class MalformedScanReportTest {

	private final List<String> warns = new ArrayList<>();
	private RemoldAgent.Logger previousLogger;

	@BeforeEach
	void captureWarns() {
		previousLogger = RemoldAgent.logger;
		RemoldAgent.logger = new RemoldAgent.Logger() {
			@Override
			public void log(String msg) {
			}

			@Override
			public void info(String msg) {
			}

			@Override
			public void warn(String msg) {
				warns.add(msg);
			}

			@Override
			public void error(String msg) {
			}

			@Override
			public void error(String msg, Throwable t) {
			}
		};
	}

	@AfterEach
	void restoreLogger() {
		RemoldAgent.logger = previousLogger;
	}

	/** Collects the round skip ledger exactly as the batch loop's lambda does. */
	private static final class RecordingLedger implements ClassFileScan.Ledger {
		private final List<String> subjects = new ArrayList<>();
		private final List<String> verdicts = new ArrayList<>();

		@Override
		public void add(String subject, String verdict) {
			subjects.add(subject);
			verdicts.add(verdict);
		}

		int size() {
			return verdicts.size();
		}

		String subject(int i) {
			return subjects.get(i);
		}

		String verdict(int i) {
			return verdicts.get(i);
		}

		List<String> verdicts() {
			return verdicts;
		}
	}

	// ---------------------------------------------------------------- fixtures

	/** The bytes of this very test class: a real, loadable class file. */
	private static byte[] validClassBytes() throws IOException {
		try (InputStream in = MalformedScanReportTest.class
		 .getResourceAsStream("MalformedScanReportTest.class")) {
			assertNotNull(in, "the test class file must be on the classpath");
			ByteArrayOutputStream out = new ByteArrayOutputStream();
			in.transferTo(out);
			return out.toByteArray();
		}
	}

	/** Truncated right after the magic: the ASM parser throws before it can read a name. */
	private static byte[] truncatedClassBytes() throws IOException {
		return Arrays.copyOf(validClassBytes(), 6);
	}

	// ---------------------------------------------------------------- controls

	@Test
	void validClassFileIsParsedWithoutAnyRejection() throws IOException {
		Path file = Files.createTempFile("scan-valid", ".class");
		Files.write(file, validClassBytes());
		RecordingLedger ledger = new RecordingLedger();

		byte[] bytes = ClassFileScan.read(file, ledger);
		assertNotNull(bytes, "a readable class file must be handed on");
		assertEquals("remold.adversarial.MalformedScanReportTest", ClassFileScan.className(file, bytes, ledger));

		assertEquals(0, ledger.size(), "a valid class file must not enter the skip ledger");
		assertEquals(List.of(), warns, "a valid class file must not emit a scan warn");
	}

	@Test
	void unrelatedValidInputCannotCarryTheRejectionWithIt() throws IOException {
		Path bad = Files.createTempFile("scan-bad", ".class");
		Files.write(bad, truncatedClassBytes());
		Path good = Files.createTempFile("scan-good", ".class");
		Files.write(good, validClassBytes());
		RecordingLedger ledger = new RecordingLedger();

		ClassFileScan.className(bad, Files.readAllBytes(bad), ledger);
		assertEquals(1, ledger.size(), "the malformed payload must be reported");
		assertTrue(warns.size() >= 1, "the malformed payload must emit a warn");

		assertNotNull(ClassFileScan.className(good, Files.readAllBytes(good), ledger));
		assertEquals(1, ledger.size(), "the unrelated valid class must not add a second rejection");
		assertEquals(1, warns.size(), "the unrelated valid class must not add a second warn");
	}

	// ---------------------------------------------------------------- the regression pin

	@Test
	void truncatedClassFileIsRejectedAsMalformedAndReported() throws IOException {
		Path file = Files.createTempFile("scan-truncated", ".class");
		Files.write(file, truncatedClassBytes());
		RecordingLedger ledger = new RecordingLedger();

		// Pre-fix this call threw ArrayIndexOutOfBoundsException into the loop's `catch (Throwable ignored)`.
		String name = ClassFileScan.className(file, Files.readAllBytes(file), ledger);

		assertNull(name, "an unparsable class file must not be handed to later stages");
		assertEquals(1, ledger.size(), "the rejection must be recorded in the round ledger");
		assertEquals(String.valueOf(file), ledger.subject(0), "the ledger must name the changed file");
		String verdict = ledger.verdict(0);
		assertTrue(verdict.startsWith(ClassFileScan.MALFORMED + ":"),
		 "the ledger verdict must start with the rejection code, actual: " + verdict);
		assertTrue(verdict.contains(ClassFileScan.ACTION),
		 "the ledger verdict must carry the corrective action, actual: " + verdict);
		assertTrue(verdict.contains("ArrayIndexOutOfBoundsException"),
		 "the ledger verdict must carry the root cause, actual: " + verdict);

		assertEquals(1, warns.size(), "exactly one warn line per rejected file, actual: " + warns);
		String warn = warns.get(0);
		assertTrue(warn.startsWith("[SCAN] " + ClassFileScan.MALFORMED + " " + file),
		 "the warn must name the code and the file, actual: " + warn);
		assertTrue(warn.contains(ClassFileScan.ACTION), "the warn must say what to do, actual: " + warn);
	}

	@Test
	void nonClassBytesAreRejectedAsNoClassName() throws IOException {
		Path file = Files.createTempFile("scan-garbage", ".class");
		Files.write(file, "definitely not a class file".getBytes(StandardCharsets.UTF_8));
		RecordingLedger ledger = new RecordingLedger();

		String name = ClassFileScan.className(file, Files.readAllBytes(file), ledger);

		assertNull(name, "garbage bytes must not produce a class name");
		assertEquals(1, ledger.size(), "garbage bytes must enter the ledger");
		assertTrue(ledger.verdict(0).startsWith(ClassFileScan.NO_CLASS_NAME + ":"),
		 "garbage (no magic) must be reported as NO-CLASS-NAME, actual: " + ledger.verdict(0));
		assertTrue(warns.get(0).startsWith("[SCAN] " + ClassFileScan.NO_CLASS_NAME + " " + file),
		 "garbage (no magic) must emit one NO-CLASS-NAME warn, actual: " + warns.get(0));
	}

	@Test
	void missingFileIsReportedAsUnreadable(@TempDir Path tmp) {
		Path missing = tmp.resolve("vanished.class");
		RecordingLedger ledger = new RecordingLedger();

		assertNull(ClassFileScan.read(missing, ledger), "an unreadable file must not be handed on");
		assertEquals(1, ledger.size(), "the read failure must enter the ledger");
		assertTrue(ledger.verdict(0).startsWith(ClassFileScan.UNREADABLE + ":"),
		 "a read failure must be reported as UNREADABLE-CLASS, actual: " + ledger.verdict(0));
		assertTrue(warns.get(0).startsWith("[SCAN] " + ClassFileScan.UNREADABLE + " " + missing),
		 "a read failure must emit one UNREADABLE-CLASS warn, actual: " + warns.get(0));
	}

	@Test
	void directoryIsReportedAsUnreadableInsteadOfThrowing(@TempDir Path tmp) throws IOException {
		Path dir = Files.createDirectory(tmp.resolve("a-directory.class"));
		RecordingLedger ledger = new RecordingLedger();

		assertNull(ClassFileScan.read(dir, ledger), "a directory is not a class file");
		assertEquals(1, ledger.size(), "a directory must enter the ledger");
		assertTrue(ledger.verdict(0).startsWith(ClassFileScan.UNREADABLE + ":"),
		 "a directory must be reported as UNREADABLE-CLASS, actual: " + ledger.verdict(0));
	}

	@Test
	void warnOnlyScanSiteReportsWithoutALedger(@TempDir Path tmp) {
		// Jar / init-sync scans have no round ledger; they must still be visible in the log.
		String subject = tmp.resolve("mod.jar") + "!/broken/Entry.class";
		ClassFileScan.warnOnly(subject, ClassFileScan.UNREADABLE, "java.util.zip.ZipException: bad entry");

		assertEquals(1, warns.size(), "the warn-only site must emit exactly one line");
		assertTrue(warns.get(0).startsWith("[SCAN] " + ClassFileScan.UNREADABLE + " " + subject),
		 "the warn-only line must name the code and the entry, actual: " + warns.get(0));

		RecordingLedger ledger = new RecordingLedger();
		ClassFileScan.warnOnly(subject, ClassFileScan.UNREADABLE, "java.util.zip.ZipException: bad entry");
		assertEquals(0, ledger.size(), "warn-only must not invent a ledger entry");
	}

	/**
	 * The whole scan-layer contract in one call: survivors reach the hand-off, every rejected file is named in
	 * the ledger with its own code, and nothing throws. This is the wiring the batch loop uses.
	 */
	@Test
	void scanHandsOnOnlySurvivorsAndReportsEveryRejection(@TempDir Path tmp) throws IOException {
		Path good = Files.createFile(tmp.resolve("Good.class"));
		Files.write(good, validClassBytes());
		Path truncated = Files.createFile(tmp.resolve("Truncated.class"));
		Files.write(truncated, truncatedClassBytes());
		Path garbage = Files.createFile(tmp.resolve("Garbage.class"));
		Files.write(garbage, "definitely not a class file".getBytes(StandardCharsets.UTF_8));
		Path missing = tmp.resolve("Missing.class");

		List<String> handedOn = new ArrayList<>();
		RecordingLedger ledger = new RecordingLedger();
		ClassFileScan.scan(List.of(good, truncated, garbage, missing), ledger,
		 (file, bytes, name) -> handedOn.add(name));

		assertEquals(List.of("remold.adversarial.MalformedScanReportTest"), handedOn,
		 "only the loadable class may reach later stages, actual: " + handedOn);
		assertEquals(3, ledger.size(), "each rejected file must enter the ledger, actual: " + ledger.verdicts());
		assertEquals(3, warns.size(), "each rejected file must emit exactly one warn, actual: " + warns);

		java.util.Map<String, String> codeByFile = new java.util.HashMap<>();
		for (int i = 0; i < ledger.size(); i++) {
			codeByFile.put(ledger.subject(i), ledger.verdict(i));
		}
		assertTrue(codeByFile.get(truncated.toString()).startsWith(ClassFileScan.MALFORMED + ":"),
		 "the truncated file must be MALFORMED-CLASS, actual: " + codeByFile.get(truncated.toString()));
		assertTrue(codeByFile.get(garbage.toString()).startsWith(ClassFileScan.NO_CLASS_NAME + ":"),
		 "the garbage file must be NO-CLASS-NAME, actual: " + codeByFile.get(garbage.toString()));
		assertTrue(codeByFile.get(missing.toString()).startsWith(ClassFileScan.UNREADABLE + ":"),
		 "the missing file must be UNREADABLE-CLASS, actual: " + codeByFile.get(missing.toString()));
	}

	/** A hand-off that throws is a rejection too: it must be reported, not abort the whole round. */
	@Test
	void failingSinkIsReportedInsteadOfAbortingTheScan(@TempDir Path tmp) throws IOException {
		Path good = Files.createFile(tmp.resolve("Good.class"));
		Files.write(good, validClassBytes());
		RecordingLedger ledger = new RecordingLedger();

		ClassFileScan.scan(List.of(good), ledger, (file, bytes, name) -> {
			throw new IllegalStateException("downstream stage exploded");
		});

		assertEquals(1, ledger.size(), "a failing hand-off must enter the ledger");
		assertTrue(ledger.verdict(0).contains("downstream stage exploded"),
		 "the ledger must carry the hand-off failure, actual: " + ledger.verdict(0));
		assertEquals(1, warns.size(), "a failing hand-off must emit exactly one warn");
	}

	@Test
	void describeKeepsTheRootCauseAndStaysSingleLine() {
		IOException outer = new IOException("outer", new IllegalStateException("inner cause"));
		String described = ClassFileScan.describe(outer);
		assertTrue(described.contains("IllegalStateException") && described.contains("inner cause"),
		 "describe must report the root cause, actual: " + described);
		assertFalse(described.contains("\n"), "describe must stay a single line, actual: " + described);
		assertFalse(described.isEmpty(), "describe must not be empty, actual: " + described);
	}
}
