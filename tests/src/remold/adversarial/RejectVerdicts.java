package remold.adversarial;

import java.util.ArrayList;
import java.util.List;

/**
 * Verdict rules shared by the T10 subprocess probe and its JUnit truth-table test.
 *
 * <p>The four verdict levels are the campaign-wide ones (see {@code docs/adversarial/00-program.md}):
 * {@code PASS} = the system did the right thing for an acceptable input, {@code REJECT} = the system
 * explicitly refused an unsupported input and the old class still works, {@code FAIL} = wrong result
 * (silent acceptance, silent corruption, half-applied state, leaked residue), {@code CRASH} = the JVM
 * died. A rejection only counts when it is <b>observed and the old class is still usable</b>, which is
 * why every rule below requires {@code oldValueKept} / {@code retryOk} on top of the rejection signal —
 * "it threw" alone is a proxy signal, not a verdict.</p>
 */
public final class RejectVerdicts {

	private RejectVerdicts() { }

	public enum Verdict {
		PASS, REJECT, FAIL, CRASH;

		/** Correct outcome = the run does not count as a failure. */
		public boolean ok() {
			return this == PASS || this == REJECT;
		}
	}

	/** Everything the probe observed for one corpus entry. Populated once, then classified. */
	public static final class Observation {
		/** The payload on disk did not match the manifest sha256, so it was never fed to the agent. */
		public boolean digestMismatch;
		/** The entry gate emitted {@code [BYTECODE-GATE]} for the target class. */
		public boolean gateRejected;
		/** Captured agent log text (warn + skip summary; never stdout from unrelated code). */
		public String logText = "";
		/** The target class is in {@code RedefineOutcome.successful}. */
		public boolean targetApplied;
		/**
		 * The agent printed {@code HotSwap successful} during the <b>refused</b> round. The retry that
		 * follows a rejection applies a valid payload and logs it legitimately, so only the first round's
		 * own log stream is inspected.
		 */
		public boolean refusedRoundClaimedSuccess;
		/** Baseline behaviour (value()==1) and pre-set field state survived the scenario. */
		public boolean oldValueKept;
		/** A valid payload was accepted and took effect right after the rejection. */
		public boolean retryOk;
		/** No bytecode-cache / pending-alignment / temp-file residue from the refused input. */
		public boolean residueFree;
		/** Batch entries: every companion class ended in its declared state. */
		public boolean companionsOk = true;
		/** Accept controls: the observed business value is the expected one. */
		public boolean newValueOk;
		/** Observed business value (for determinism comparison across repeats). */
		public String finalValue = "";
		/** Wall-clock of the redefine attempt. */
		public long elapsedMs;
		/** Exception type/message the JVM raised for the target, or empty. */
		public String jvmError = "";
		/**
		 * The class was marked VM-poisoned after a JVM-level redefine failure. Poisoning is by design
		 * ({@code VM-REDEFINE-POISON}: the session must restart), so a failed retry after a
		 * {@code jvm}-source rejection is expected and not counted against the entry.
		 */
		public boolean poisoned;
		/** The child process died / hs_err was produced (set by the runner, not the probe). */
		public boolean crashed;
	}

	/** Default per-entry wall-clock budget: resource-exhaustion entries must be refused fast. */
	public static final long DEFAULT_BUDGET_MS = 5000L;

	/**
	 * @param expect       {@code reject}, {@code accept} or {@code deterministic}
	 * @param expectSource {@code gate}, {@code jvm}, {@code ingest} or {@code any}
	 * @param expectReason needle that must appear in the captured log (or {@code -} for none)
	 */
	public static Verdict classify(String expect, String expectSource, String expectReason, Observation o) {
		return classify(expect, expectSource, expectReason, o, DEFAULT_BUDGET_MS);
	}

	public static Verdict classify(String expect, String expectSource, String expectReason, Observation o,
	                               long budgetMs) {
		if (o == null) return Verdict.FAIL;
		if (o.crashed) return Verdict.CRASH;
		List<String> broken = new ArrayList<>();
		if (!o.residueFree) broken.add("residue");
		if (!o.companionsOk) broken.add("companion-state");
		if (o.elapsedMs > budgetMs) broken.add("over-budget:" + o.elapsedMs + "ms");

		switch (expect) {
			case "reject": {
				String source = expectSource == null ? "any" : expectSource;
				switch (source) {
					case "gate":
						if (o.digestMismatch) broken.add("digest-mismatch");
						if (!o.gateRejected) broken.add("no-gate-reject");
						if (o.targetApplied) broken.add("target-applied");
						break;
					case "jvm":
						if (o.gateRejected) broken.add("gate-rejected-instead-of-jvm");
						if (o.targetApplied) broken.add("target-applied");
						if (o.jvmError.isEmpty()) broken.add("no-jvm-error");
						break;
					case "ingest":
						if (!o.digestMismatch) broken.add("digest-matched");
						if (o.targetApplied) broken.add("target-applied");
						break;
					default:
						if (!o.gateRejected && o.jvmError.isEmpty() && !o.digestMismatch) broken.add("no-rejection");
						if (o.targetApplied) broken.add("target-applied");
				}
				if (!expectReason.isEmpty() && !expectReason.equals("-") && !o.logText.contains(expectReason)) {
					broken.add("reason-missing:" + expectReason);
				}
				if (o.refusedRoundClaimedSuccess) broken.add("refused-round-claimed-success");
				if (!o.oldValueKept) broken.add("old-version-broken");
				// A JVM-level rejection poisons the class on purpose (restart required), so the
				// "swap a valid version right after the refusal" probe only applies to gate/ingest refusals.
				if (!"jvm".equals(source) && !o.retryOk) broken.add("retry-after-reject-failed");
				return broken.isEmpty() ? Verdict.REJECT : Verdict.FAIL;
			}
			case "accept":
				if (!o.targetApplied) broken.add("target-not-applied");
				if (!o.newValueOk) broken.add("new-value-mismatch:" + o.finalValue);
				return broken.isEmpty() ? Verdict.PASS : Verdict.FAIL;
			case "containment":
				// A package whose good copy and malformed copy target the same class: the malformed member
				// must be refused (gate warn) while the good copy still lands with its declared value.
				if (!o.gateRejected) broken.add("no-gate-reject");
				if (!o.targetApplied) broken.add("good-copy-not-applied");
				if (!o.newValueOk) broken.add("new-value-mismatch:" + o.finalValue);
				return broken.isEmpty() ? Verdict.REJECT : Verdict.FAIL;
			case "deterministic":
				if (!o.targetApplied) broken.add("target-not-applied");
				return broken.isEmpty() ? Verdict.PASS : Verdict.FAIL;
			default:
				broken.add("unknown-expect:" + expect);
				return Verdict.FAIL;
		}
	}

	/** Compact explanation of a non-ok verdict (token list); empty string for PASS/REJECT. */
	public static String explain(String expect, String expectSource, String expectReason, Observation o) {
		return explain(expect, expectSource, expectReason, o, DEFAULT_BUDGET_MS);
	}

	public static String explain(String expect, String expectSource, String expectReason, Observation o,
	                             long budgetMs) {
		if (o == null) return "no-observation";
		if (o.crashed) return "process-died";
		if (classify(expect, expectSource, expectReason, o, budgetMs).ok()) return "";
		List<String> tokens = new ArrayList<>();
		if (!o.residueFree) tokens.add("residue");
		if (!o.companionsOk) tokens.add("companion-state");
		if (o.elapsedMs > budgetMs) tokens.add("over-budget:" + o.elapsedMs + "ms");
		if ("accept".equals(expect) || "deterministic".equals(expect)) {
			if (!o.targetApplied) tokens.add("target-not-applied");
			if ("accept".equals(expect) && !o.newValueOk) tokens.add("new-value=" + o.finalValue);
			return String.join(",", tokens);
		}
		if ("containment".equals(expect)) {
			if (!o.gateRejected) tokens.add("no-gate-reject");
			if (!o.targetApplied) tokens.add("good-copy-not-applied");
			if (!o.newValueOk) tokens.add("new-value=" + o.finalValue);
			return String.join(",", tokens);
		}
		String source = expectSource == null ? "any" : expectSource;
		if ("gate".equals(source) && !o.gateRejected) tokens.add("no-gate-reject");
		if ("jvm".equals(source)) {
			if (o.gateRejected) tokens.add("gate-rejected-instead-of-jvm");
			if (o.jvmError.isEmpty()) tokens.add("no-jvm-error");
		}
		if ("ingest".equals(source) && !o.digestMismatch) tokens.add("digest-matched");
		if (o.targetApplied) tokens.add("target-applied");
		if (!expectReason.isEmpty() && !expectReason.equals("-") && !o.logText.contains(expectReason)) {
			tokens.add("reason-missing:" + expectReason);
		}
		if (o.refusedRoundClaimedSuccess) tokens.add("refused-round-claimed-success");
		if (!o.oldValueKept) tokens.add("old-version-broken");
		if (!"jvm".equals(source) && !o.retryOk) tokens.add("retry-failed");
		if (o.poisoned) tokens.add("vm-poisoned");
		return String.join(",", tokens);
	}
}
