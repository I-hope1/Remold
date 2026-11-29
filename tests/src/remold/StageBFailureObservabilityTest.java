package remold;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Stage B (real InitFix patch) failure must be <b>observable</b>, not just one error line.
 *
 * <p>Why this matters: stage A already applied the new layout and stage C still submits the new method bodies, so a
 * failed stage B leaves surviving instances running <b>new code on type-default field values</b>. That is the only
 * shape in the two-phase pipeline that can look like a successful hot swap while business data is wrong
 * ({@code docs/adversarial/02-gap-backlog.md} #1-adjacent; recon finding for T08). {@code [HOTSWAP-SKIPPED]} does not
 * apply — those classes are <b>not</b> "held back", they are half applied — hence a separate
 * {@code [HOTSWAP-PARTIAL]} summary that names the classes.</p>
 */
public class StageBFailureObservabilityTest {

	private RemoldAgent.Logger original;
	private final List<String> errors = new ArrayList<>();
	private final List<String> warnings = new ArrayList<>();

	@BeforeEach
	void install() {
		original = RemoldAgent.logger;
		RemoldAgent.logger = new RemoldAgent.Logger() {
			@Override public void log(String msg) { }
			@Override public void info(String msg) { }
			@Override public void warn(String msg) { warnings.add(msg); }
			@Override public void error(String msg) { errors.add(msg); }
			@Override public void error(String msg, Throwable t) { errors.add(msg); }
		};
	}

	@AfterEach
	void restore() {
		RemoldAgent.logger = original;
	}

	/** The handler records the class <b>and</b> says what the user is left with. */
	@Test
	void failedStageBIsRecordedAndExplained() {
		Set<String> failed = new LinkedHashSet<>();

		TwoPhaseCoordinator.handleStageBFailure(StageBHost.class, new IllegalStateException("boom"), failed);

		assertEquals(List.of(StageBHost.class.getName()), new ArrayList<>(failed),
			"the failed class must be collected for the batch summary, not only logged");
		assertEquals(1, this.errors.size(), "exactly one per-class error line: " + this.errors);
		String line = this.errors.get(0);
		assertTrue(line.contains(StageBHost.class.getName()), "the error must name the class: " + line);
		assertTrue(line.contains("IllegalStateException"), "the error must carry the failure kind: " + line);
		assertTrue(line.contains("type defaults"), "the error must say what the fields look like now: " + line);
		assertTrue(line.contains("RESTART"), "the error must say how to get correct values: " + line);
	}

	/** The batch summary must be its own line, exempt from DEBUG gating, and must not claim "did not take effect". */
	@Test
	void batchSummaryNamesHalfAppliedClassesAndTheirRealState() {
		Set<String> failed = new LinkedHashSet<>(List.of("a.HostOne", "b.HostTwo"));

		String summary = TwoPhaseCoordinator.stageBFailureSummary(failed);

		assertFalse(summary.isEmpty(), "a non-empty failure set must produce a summary");
		assertTrue(summary.startsWith("[HOTSWAP-PARTIAL]"), "the summary must use the partial (not skipped) code: " + summary);
		assertTrue(summary.contains("2 class(es)"), "the summary must count them: " + summary);
		assertTrue(summary.contains("a.HostOne") && summary.contains("b.HostTwo"),
			"every half-applied class must be named: " + summary);
		assertTrue(summary.contains("NEW method bodies ARE in effect"),
			"the summary must state the bodies did land: " + summary);
		assertTrue(summary.contains("type defaults"),
			"the summary must state the field values did not: " + summary);
		assertFalse(summary.contains("did NOT"), "this is not the [HOTSWAP-SKIPPED] ('did not take effect') shape: " + summary);
	}

	/** Negative control: a clean batch must not print a partial line at all (otherwise the line becomes noise). */
	@Test
	void cleanBatchProducesNoPartialLine() {
		assertEquals("", TwoPhaseCoordinator.stageBFailureSummary(Set.of()),
			"no stage B failure must produce no partial summary");
		assertEquals("", TwoPhaseCoordinator.stageBFailureSummary(null),
			"null must be tolerated and produce no summary");
	}

	/** A static fixture class: only its name matters (the handler never touches the class itself). */
	static final class StageBHost {
	}
}
