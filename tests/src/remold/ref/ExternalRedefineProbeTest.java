package remold.ref;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import remold.ClassDiffUtil;
import remold.ClassDiffUtil.ClassDiff;
import remold.RemoldAgent;
import remold.annotation.RemoldReinit;

import javax.tools.ToolProvider;
import java.io.IOException;
import java.net.URISyntaxException;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Invariant 5 regression: the external redefine channel must verify that the JVM really applied the
 * new class definition before it applies a staged patch.
 *
 * <p><b>Defect</b>: {@code afterRedefineExternal} used to only check that the first non-replay task's
 * field name exists on the runtime class. A pre-existing field always exists, so a redefine rejected
 * by the JVM went unnoticed and the patch was applied to the old class. Only newly added fields were
 * detected, because they do not exist yet.</p>
 *
 * <p><b>Guarded boundary</b>: the probe now checks the members the new class adds relative to the old
 * layout. Those members can only appear if {@code redefineClasses} succeeded; any of them missing means
 * the redefinition was rejected, so the patch must be dropped and recorded in the {@code FieldLedger}.
 * A plan without structural additions ({@code @RemoldReinit}-only) keeps the legacy sample-field path:
 * it cannot prove success either way, and must not silently reject.</p>
 *
 * <p>All three tests run without redefining anything: the class is loaded from the v1 bytes, which is
 * exactly the runtime state of a redefine the JVM refused.</p>
 */
class ExternalRedefineProbeTest {

	private boolean originalInitFix;

	@BeforeEach
	void enableInitFix() {
		originalInitFix = RemoldAgent.INIT_FIX;
		RemoldAgent.INIT_FIX = true;
	}

	@AfterEach
	void restoreInitFix() {
		RemoldAgent.INIT_FIX = originalInitFix;
	}

	/**
	 * Red before the fix: v2 adds field {@code y} and annotates existing {@code x} with
	 * {@code @RemoldReinit}. No redefine happens, so the runtime class is still v1. The old sample-field
	 * check looked up {@code x}, which exists in v1, and applied the patch to the stale class.
	 */
	@Test
	void addedMemberMissingOnTheRuntimeClassAbortsTheExternalPatch() throws IOException, ClassNotFoundException {
		String dotName = "extprobe1.Victim";
		Path v1Dir = compile(dotName, "package extprobe1;\npublic class Victim { public int x = 1; }\n");
		Path v2Dir = compile(dotName, "package extprobe1;\n"
			+ "import remold.annotation.RemoldReinit;\n"
			+ "public class Victim {\n"
			+ "    @RemoldReinit public int x = 2;\n"
			+ "    public int y = 7;\n"
			+ "}\n");
		byte[] v1 = readClass(v1Dir, dotName);
		byte[] v2 = readClass(v2Dir, dotName);
		RemoldAgent.recordRuntimeBytecode(dotName, v1);
		Class<?> host = load(v1Dir, dotName);

		ClassDiff diff = ClassDiffUtil.diff(v1, v2);
		InitFix.transform(host, v2, diff);

		InitFix.PendingPatch pending = InitFix.PENDING.get(host);
		assertNotNull(pending, "precondition: the round must have staged a patch");
		assertTrue(pending.expectedMembers().contains("Fy:I"),
			"precondition: the added field y is a structural expectation, actual=" + pending.expectedMembers());
		assertTrue(pending.plan().allTasks().stream()
				.anyMatch(task -> !task.replay() && "x".equals(task.fieldName())),
			"precondition: the @RemoldReinit field x is a non-replay patch task");

		InitFix.afterRedefineExternal(host);

		assertTrue(InitFix.lastExternalRedefineProbeForTest().startsWith("missing"),
			"the runtime class is still the v1 layout, so the new member must be reported missing, actual="
				+ InitFix.lastExternalRedefineProbeForTest());
		assertFalse(InitFix.PENDING.containsKey(host), "a rejected redefinition must drop the pending patch");
		assertEquals("redefine failed; patch never applied", InitFix.ledgerSnapshot(host).get("x"),
			"invariant 5: the never-applied @RemoldReinit field must be recorded in the FieldLedger");
	}

	/**
	 * Control: a plan whose only work is {@code @RemoldReinit} on an existing field adds no structural
	 * member, so the probe cannot distinguish success from a rejected redefine. It must fall back to the
	 * legacy sample-field check, consume the patch and never report a false "missing".
	 */
	@Test
	void reinitOnlyPlanKeepsTheLegacyPathInsteadOfRejecting() throws IOException, ClassNotFoundException {
		String dotName = "extprobe2.Victim";
		Path v1Dir = compile(dotName, "package extprobe2;\npublic class Victim { public int x = 1; }\n");
		Path v2Dir = compile(dotName, "package extprobe2;\n"
			+ "import remold.annotation.RemoldReinit;\n"
			+ "public class Victim { @RemoldReinit public int x = 2; }\n");
		byte[] v1 = readClass(v1Dir, dotName);
		byte[] v2 = readClass(v2Dir, dotName);
		RemoldAgent.recordRuntimeBytecode(dotName, v1);
		Class<?> host = load(v1Dir, dotName);

		ClassDiff diff = ClassDiffUtil.diff(v1, v2);
		assertTrue(diff.reinitFields.contains("x"), "precondition: the annotation must reach the diff");
		InitFix.transform(host, v2, diff);

		InitFix.PendingPatch pending = InitFix.PENDING.get(host);
		assertNotNull(pending, "precondition: the @RemoldReinit plan must stage a patch");
		assertTrue(pending.expectedMembers().isEmpty(),
			"precondition: v2 adds no member, actual=" + pending.expectedMembers());

		InitFix.afterRedefineExternal(host);

		assertEquals("no-structural-expectation", InitFix.lastExternalRedefineProbeForTest(),
			"without added members the external channel cannot prove the redefine succeeded and must not reject");
		assertFalse(InitFix.PENDING.containsKey(host), "the staged patch must be consumed by afterRedefine");
	}

	/**
	 * Control for the old hole: an added field without {@code @RemoldReinit} is staged as a plain
	 * new-field task. A redefine the JVM rejected leaves the field absent, so the patch must still be
	 * dropped and recorded instead of being applied to the stale layout.
	 */
	@Test
	void addedFieldWithoutReinitIsStillReportedAndRecorded() throws IOException, ClassNotFoundException {
		String dotName = "extprobe3.Victim";
		Path v1Dir = compile(dotName, "package extprobe3;\npublic class Victim { public int x = 1; }\n");
		Path v2Dir = compile(dotName, "package extprobe3;\n"
			+ "public class Victim { public int x = 1; public int y = 7; }\n");
		byte[] v1 = readClass(v1Dir, dotName);
		byte[] v2 = readClass(v2Dir, dotName);
		RemoldAgent.recordRuntimeBytecode(dotName, v1);
		Class<?> host = load(v1Dir, dotName);

		ClassDiff diff = ClassDiffUtil.diff(v1, v2);
		InitFix.transform(host, v2, diff);

		InitFix.PendingPatch pending = InitFix.PENDING.get(host);
		assertNotNull(pending, "precondition: the added field y must stage a patch");
		assertTrue(pending.expectedMembers().contains("Fy:I"),
			"precondition: the added field y is a structural expectation, actual=" + pending.expectedMembers());

		InitFix.afterRedefineExternal(host);

		assertTrue(InitFix.lastExternalRedefineProbeForTest().startsWith("missing"),
			"the added field is absent on the v1 runtime class, actual=" + InitFix.lastExternalRedefineProbeForTest());
		assertFalse(InitFix.PENDING.containsKey(host), "a rejected redefinition must drop the pending patch");
		assertEquals("redefine failed; patch never applied", InitFix.ledgerSnapshot(host).get("y"),
			"the never-applied field must be recorded in the FieldLedger");
	}

	// ------------------------------------------------------------------------------------------------
	// fixtures
	// ------------------------------------------------------------------------------------------------

	/** Compiles one fixture version into its own output directory and returns that directory. */
	private static Path compile(String dotName, String source) throws IOException {
		Path sourceRoot = Files.createTempDirectory("external-redefine-src");
		Path sourceFile = sourceRoot.resolve(dotName.replace('.', '/') + ".java");
		Files.createDirectories(sourceFile.getParent());
		Files.writeString(sourceFile, source);
		Path output = Files.createTempDirectory("external-redefine-out");
		int exitCode = ToolProvider.getSystemJavaCompiler().run(null, null, null,
			"-proc:none", "-nowarn", "--release", "11",
			"-cp", apiClassLocation(),
			"-d", output.toString(), sourceFile.toString());
		if (exitCode != 0) throw new IllegalStateException("fixture does not compile: " + dotName);
		return output;
	}

	/** The compiled api classes/jar that carries {@link RemoldReinit}, used as the fixture classpath. */
	private static String apiClassLocation() throws IOException {
		var codeSource = RemoldReinit.class.getProtectionDomain().getCodeSource();
		if (codeSource == null || codeSource.getLocation() == null) {
			throw new IllegalStateException("cannot locate the compiled api classes that carry RemoldReinit");
		}
		try {
			return Path.of(codeSource.getLocation().toURI()).toString();
		} catch (URISyntaxException e) {
			throw new IOException("cannot resolve the api class location", e);
		}
	}

	private static byte[] readClass(Path outputDir, String dotName) throws IOException {
		return Files.readAllBytes(outputDir.resolve(dotName.replace('.', '/') + ".class"));
	}

	private static Class<?> load(Path versionDir, String dotName) throws ClassNotFoundException, IOException {
		URLClassLoader loader = new URLClassLoader(
			new URL[] { versionDir.toUri().toURL() }, ExternalRedefineProbeTest.class.getClassLoader());
		return loader.loadClass(dotName);
	}
}
