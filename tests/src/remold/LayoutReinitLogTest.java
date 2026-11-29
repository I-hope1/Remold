package remold;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Wording contract for the {@code [LAYOUT-REINIT]} message that announces an allowed instance field type change.
 *
 * <p>Why this exists: 8263b13 allowed type changes by default and shipped the text “existing instances will be reset
 * from the new constructor initializer”. The measured behaviour is different — the enhanced VM keeps a value whose
 * runtime class is still assignable to the new declared type, and the InitFix patch only writes while the slot holds
 * the type default (bare-redefine matrix: {@code FieldTypeMatrixProbe}; production pipeline:
 * {@code TypeChangedFieldResetProbe}; contract row in {@code docs/status.md}). A message that promises an
 * unconditional reset hides a state-preserving migration, so the wording is pinned here and the three call sites are
 * forced through one helper.</p>
 */
public class LayoutReinitLogTest {

	/** Phrases that must never come back: each one promises semantics the implementation does not have. */
	private static final List<String> FORBIDDEN = List.of(
		"will be reset from the new constructor initializer",
		"old values are not migrated",
		"authorized by @RemoldReinit");

	private static final List<String> CALL_SITES = List.of(
		"AnnotationTransformer.java",
		"BatchLayoutCoordinator.java",
		"DynamicRedefineExecutor.java");

	@Test
	void allowanceNamesAssignableValuesAsKeptAndTheRestAsReset() {
		String msg = LayoutReinitLog.allowance("a.b.C", "field type changed: [slot]");

		assertEquals("[LAYOUT-REINIT] a.b.C: field type change allowed (field type changed: [slot]);"
		             + " surviving instances keep values that are still assignable to the new type;"
		             + " null or non-assignable values start from the new constructor initializer", msg);
		assertTrue(msg.contains("assignable"), "the message must name the assignability rule: " + msg);
		assertTrue(msg.contains("constructor initializer"),
			"the message must say where a dropped value comes from: " + msg);
		for (String bad : FORBIDDEN) {
			assertFalse(msg.contains(bad), "message must not promise/claim '" + bad + "': " + msg);
		}
	}

	@Test
	void dynamicCallerKeepsItsPrefix() {
		String msg = LayoutReinitLog.allowance("Dynamic class a/B", "reason");

		assertTrue(msg.startsWith("[LAYOUT-REINIT] Dynamic class a/B: field type change allowed (reason)"),
			"the dynamic path must keep its own target spelling: " + msg);
	}

	@Test
	void everyCallSiteUsesTheSharedHelperAndNoStalePhraseSurvivesInCore() throws IOException {
		Path core = coreSourceDir();

		for (String file : CALL_SITES) {
			String src = Files.readString(core.resolve(file));
			assertTrue(src.contains("LayoutReinitLog.allowance("),
				file + " must build the allowance message through LayoutReinitLog.allowance(...)");
		}

		List<String> offenders;
		try (Stream<Path> files = Files.walk(core)) {
			offenders = files
				.filter(p -> p.toString().endsWith(".java"))
				.filter(p -> {
					try {
						String src = Files.readString(p);
						return FORBIDDEN.stream().anyMatch(src::contains);
					} catch (IOException e) {
						throw new IllegalStateException("cannot read " + p, e);
					}
				})
				.map(p -> core.relativize(p).toString())
				.collect(Collectors.toList());
		}
		assertTrue(offenders.isEmpty(),
			"core sources still promise semantics the implementation does not have: " + offenders);
	}

	/**
	 * Tests run with {@code workingDir = tests/}; accept either that or a repo-root working directory instead of
	 * silently skipping the source scan.
	 */
	private static Path coreSourceDir() {
		Path[] candidates = {Path.of("..", "core", "src", "remold"), Path.of("core", "src", "remold")};
		for (Path candidate : candidates) {
			if (Files.isDirectory(candidate)) return candidate;
		}
		throw new IllegalStateException("cannot locate core/src/remold from " + Path.of("").toAbsolutePath());
	}
}
