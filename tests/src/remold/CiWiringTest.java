package remold;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * Guards workflow wiring for adversarial runs, releases, evidence uploads and test counts.
 *
 * <p>Why a plain textual test: these are workflow files, and the regressions to lock down are
 * textual facts. (1) The artifact upload must read the directory the producer writes: the producer
 * writes {@code $EVIDENCE} while the upload used {@code runner.temp}, so the artifact was empty and
 * {@code if-no-files-found: warn} hid it. (2) The fast gate comment claims the JUnit suite runs the
 * test-count guard, but the command graph of {@code :tests:initFixOracle :tests:test} does not
 * contain {@code :tests:verifyTestCount} (only {@code :tests:check} does). No YAML library is needed
 * for either fact, and the test fails hard when the workflow files cannot be located.</p>
 */
class CiWiringTest {

	private static final String EVIDENCE_EXPR = "${{ env.EVIDENCE }}";

	@Test
	void adversarialNativeBuildTargetsTheValidatedCommit() {
		String workflow = read(repoRoot().resolve(".github/workflows/adversarial-full.yml"));
		for (String name : List.of("build-native", "adversarial-full")) {
			String job = jobBlock(workflow, name);
			String checkout = stepAt(job, "actions/checkout@");
			assertEquals("${{ github.event.inputs.sha || github.event.pull_request.head.sha || github.sha }}",
					fieldValue(checkout, "ref"), name);
		}
	}

	@Test
	void adversarialNativeBuildFiltersLabelEvents() {
		String workflow = read(repoRoot().resolve(".github/workflows/adversarial-full.yml"));
		String job = jobBlock(workflow, "build-native");
		String header = job.substring(0, job.indexOf("    steps:"));
		assertTrue(header.contains("    if: >-\n"
				+ "      github.event_name == 'schedule'\n"
				+ "      || github.event_name == 'workflow_dispatch'\n"
				+ "      || (github.event_name == 'pull_request' && github.event.label.name == 'ci:adversarial')"));
	}

	@Test
	void releaseStepsPassTagsThroughTheEnvironment() {
		String workflow = read(repoRoot().resolve(".github/workflows/release.yml"));
		String prepare = stepAt(workflow, "Prepare Release Assets");
		String publish = stepAt(workflow, "Create or Update GitHub Release");
		assertEquals("${{ inputs.tag_name || github.ref_name }}", fieldValue(prepare, "TAG"));
		assertEquals("${{ steps.prepare.outputs.tag }}", fieldValue(publish, "TAG"));
		for (String step : List.of(prepare, publish)) {
			String script = runScript(step);
			assertFalse(script.contains("${{"), "Keep Actions expressions out of the release shell script");
			assertTrue(script.contains("\"$TAG\""));
		}
	}

	@Test
	void agentJarReproUploadsTheDirectoryItsProducerWrites() {
		String ciYml = read(repoRoot().resolve(".github/workflows/ci.yml"));
		String job = jobBlock(ciYml, "agent-jar-repro");

		String evidence = shallowestFieldValue(job, "EVIDENCE");
		assertNotNull(evidence,
				"the `agent-jar-repro` job must declare a job-level `EVIDENCE: <path>` env entry");
		assertFalse(evidence.isEmpty(),
				"the `agent-jar-repro` job's env EVIDENCE must be a non-empty path");
		assertTrue(evidence.contains("/"),
				"the `agent-jar-repro` job's env EVIDENCE must be a path, got: " + evidence);

		String upload = stepAt(job, "Upload reproducibility evidence");
		List<String> paths = pathValues(upload);
		assertFalse(paths.isEmpty(), "the evidence upload step must declare a `path:`");
		for (String value : paths) {
			String normalized = value.startsWith("- ") ? value.substring(2).trim() : value;
			assertTrue(normalized.startsWith(EVIDENCE_EXPR),
					"the evidence upload must read the directory the producer writes (" + EVIDENCE_EXPR
							+ "), but its path is: " + value
							+ " -- runner.temp and env.EVIDENCE are different directories, so a mismatch"
							+ " uploads an empty artifact");
		}
		assertEquals("error", fieldValue(upload, "if-no-files-found"),
				"an evidence upload must fail when it found no file (`if-no-files-found: error`);"
						+ " `warn` silently hides an empty artifact");
	}

	@Test
	void quickCoreRegressionRunsTheTestCountGuard() {
		String ciYml = read(repoRoot().resolve(".github/workflows/ci.yml"));
		String step = stepAt(ciYml, "Quick core regression");
		String script = runScript(step);

		assertTrue(script.contains(":tests:verifyTestCount"),
				"the quick core regression must run `:tests:verifyTestCount` in the same command as"
						+ " `:tests:test`: `--dry-run` shows the task is absent from"
						+ " `:tests:initFixOracle :tests:test` and present in `:tests:check`, so without it"
						+ " the step's comment claims a count guard that never runs. run block:\n" + script);
	}

	@Test
	void releaseWorkflowKeepsStrictEvidenceUpload() {
		String releaseYml = read(repoRoot().resolve(".github/workflows/release.yml"));
		List<String> lines = splitLines(releaseYml);

		int evidenceUploads = 0;
		for (int i = 0; i < lines.size(); i++) {
			if (!lines.get(i).trim().startsWith("path:")) {
				continue;
			}
			boolean uploadsEvidence = false;
			for (String value : pathValuesAt(lines, i)) {
				String normalized = value.startsWith("- ") ? value.substring(2).trim() : value;
				if (normalized.startsWith(EVIDENCE_EXPR)) {
					uploadsEvidence = true;
				}
			}
			if (!uploadsEvidence) {
				continue;
			}
			String step = enclosingStep(lines, i);
			assertTrue(step.contains("if-no-files-found: error"),
					"every release.yml upload of " + EVIDENCE_EXPR + " must use"
							+ " `if-no-files-found: error`, step:\n" + step);
			evidenceUploads++;
		}
		assertTrue(evidenceUploads > 0,
				"release.yml must upload the evidence directory via " + EVIDENCE_EXPR
						+ " with `if-no-files-found: error`; found no such upload");
	}

	// ---------------------------------------------------------------------------------------------
	// Repo root / file access
	// ---------------------------------------------------------------------------------------------

	private static Path repoRoot() {
		String userDir = System.getProperty("user.dir");
		if (userDir == null || userDir.isEmpty()) {
			fail("System property `user.dir` is not set; cannot locate the repository root");
		}
		Path dir = Paths.get(userDir).toAbsolutePath().normalize();
		for (int depth = 0; depth <= 6 && dir != null; depth++) {
			if (Files.isRegularFile(dir.resolve(".github").resolve("workflows").resolve("ci.yml"))) {
				return dir;
			}
			dir = dir.getParent();
		}
		fail("cannot locate the repository root: no .github/workflows/ci.yml in " + userDir
				+ " or any of its 6 ancestors");
		return null; // unreachable
	}

	private static String read(Path file) {
		try {
			return new String(Files.readAllBytes(file), StandardCharsets.UTF_8);
		} catch (IOException e) {
			throw new UncheckedIOException("cannot read " + file, e);
		}
	}

	// ---------------------------------------------------------------------------------------------
	// Minimal textual YAML helpers (no YAML library dependency)

	/**
	 * Splits on {@code '\n'} preserving trailing empty lines.
	 *
	 * <p>Not {@code List.of(text.split(...))}: the repository's compatibility annotation processor rewrites
	 * that varargs spread into a single-element list of the array, which fails at runtime with
	 * {@code ClassCastException}. An explicit loop keeps the parse independent of that rewriting.</p>
	 */
	private static List<String> splitLines(String text) {
		List<String> lines = new ArrayList<>();
		for (String line : text.split("\n", -1)) lines.add(line);
		return lines;
	}

	// ---------------------------------------------------------------------------------------------

	/** Returns the top-level job block of {@code jobId}; job ids sit at two spaces of indentation. */
	private static String jobBlock(String yaml, String jobId) {
		List<String> lines = splitLines(yaml);
		int start = -1;
		for (int i = 0; i < lines.size(); i++) {
			String line = lines.get(i);
			if (indentOf(line) == 2 && line.trim().equals(jobId + ":")) {
				start = i;
				break;
			}
		}
		if (start < 0) {
			fail("job `" + jobId + "` not found in ci.yml (expected a `" + jobId + ":` line at 2-space indentation)");
		}
		int end = lines.size();
		for (int i = start + 1; i < lines.size(); i++) {
			String line = lines.get(i);
			if (indentOf(line) == 2 && isJobHeader(line.trim())) {
				end = i;
				break;
			}
		}
		return String.join("\n", lines.subList(start, end));
	}

	private static boolean isJobHeader(String trimmed) {
		return trimmed.endsWith(":") && trimmed.matches("[A-Za-z][A-Za-z0-9_-]*:");
	}

	/** Returns the text of the step whose entry line starts with {@code - name: <nameMarker>...}. */
	private static String stepAt(String text, String nameMarker) {
		List<String> lines = splitLines(text);
		for (int i = 0; i < lines.size(); i++) {
			String trimmed = lines.get(i).trim();
			if (trimmed.startsWith("- ") && trimmed.contains(nameMarker)) {
				return stepFrom(lines, i);
			}
		}
		fail("step `" + nameMarker + "` not found (expected a `- name: ..." + nameMarker + "...` entry)");
		return null; // unreachable
	}

	/** Step text from its first line up to the next sibling step entry (same or lower indentation). */
	private static String stepFrom(List<String> lines, int start) {
		int indent = indentOf(lines.get(start));
		int end = lines.size();
		for (int i = start + 1; i < lines.size(); i++) {
			String trimmed = lines.get(i).trim();
			if (trimmed.startsWith("- ") && indentOf(lines.get(i)) <= indent) {
				end = i;
				break;
			}
		}
		return String.join("\n", lines.subList(start, end));
	}

	/** Returns the workflow step enclosing {@code index} (walks back to the closest sibling entry line). */
	private static String enclosingStep(List<String> lines, int index) {
		int start = -1;
		for (int i = index; i >= 0; i--) {
			String trimmed = lines.get(i).trim();
			if (trimmed.startsWith("- ") && trimmed.matches("-\\s+[A-Za-z][A-Za-z0-9_-]*:.*")) {
				start = i;
				break;
			}
		}
		if (start < 0) {
			fail("cannot locate the workflow step that owns line " + (index + 1));
		}
		return stepFrom(lines, start);
	}

	/**
	 * Returns the value of {@code key: value} inside {@code text} whose entry has the shallowest
	 * indentation (so a job-level env entry wins over a step-level one of the same key).
	 */
	private static String shallowestFieldValue(String text, String key) {
		String best = null;
		int bestIndent = Integer.MAX_VALUE;
		for (String line : text.split("\n", -1)) {
			String trimmed = line.trim();
			if (!trimmed.startsWith(key + ":")) {
				continue;
			}
			int indent = indentOf(line);
			if (indent < bestIndent) {
				bestIndent = indent;
				best = trimmed.substring(key.length() + 1).trim();
			}
		}
		return best;
	}

	/** Returns the inline value of the first {@code key: value} entry in {@code text}. */
	private static String fieldValue(String text, String key) {
		for (String line : text.split("\n", -1)) {
			String trimmed = line.trim();
			if (trimmed.startsWith(key + ":")) {
				return trimmed.substring(key.length() + 1).trim();
			}
		}
		return null;
	}

	/** All values of the {@code path:} entry (inline value, or the block entries below it). */
	private static List<String> pathValues(String text) {
		List<String> lines = splitLines(text);
		List<String> values = new ArrayList<>();
		for (int i = 0; i < lines.size(); i++) {
			if (lines.get(i).trim().startsWith("path:")) {
				values.addAll(pathValuesAt(lines, i));
			}
		}
		return values;
	}

	private static List<String> pathValuesAt(List<String> lines, int index) {
		String trimmed = lines.get(index).trim();
		List<String> values = new ArrayList<>();
		String inline = trimmed.substring("path:".length()).trim();
		// "|" / ">" introduce a block scalar; every entry below belongs to the same path value.
		if (!inline.isEmpty() && !inline.equals("|") && !inline.equals(">")) {
			values.add(inline);
			return values;
		}
		int indent = indentOf(lines.get(index));
		for (int i = index + 1; i < lines.size(); i++) {
			String line = lines.get(i);
			if (line.trim().isEmpty()) {
				continue;
			}
			if (indentOf(line) <= indent) {
				break;
			}
			values.add(line.trim());
		}
		return values;
	}

	/** Returns the script of the {@code run:} entry of a step (inline value or block scalar body). */
	private static String runScript(String step) {
		List<String> lines = splitLines(step);
		for (int i = 0; i < lines.size(); i++) {
			String trimmed = lines.get(i).trim();
			if (!trimmed.startsWith("run:")) {
				continue;
			}
			String inline = trimmed.substring("run:".length()).trim();
			if (!inline.isEmpty() && !inline.equals("|") && !inline.equals(">")) {
				return inline;
			}
			int indent = indentOf(lines.get(i));
			List<String> body = new ArrayList<>();
			for (int j = i + 1; j < lines.size(); j++) {
				String line = lines.get(j);
				if (line.trim().isEmpty()) {
					continue;
				}
				if (indentOf(line) <= indent) {
					break;
				}
				body.add(line.trim());
			}
			return String.join("\n", body);
		}
		fail("the step has no `run:` entry:\n" + step);
		return null; // unreachable
	}

	private static int indentOf(String line) {
		int indent = 0;
		while (indent < line.length() && line.charAt(indent) == ' ') {
			indent++;
		}
		return indent;
	}
}
