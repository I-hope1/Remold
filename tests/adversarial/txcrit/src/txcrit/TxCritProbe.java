package txcrit;

import java.io.PrintStream;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.OptionalLong;
import javax.tools.JavaCompiler;
import javax.tools.ToolProvider;
import remold.RemoldAgent;
import remold.vcs.AlignmentMetaStore;
import remold.vcs.ChangesetLog;

/**
 * TX-CRIT probe: what is left after <b>stage C</b> (the full-body redefine) really fails?
 *
 * <p>Flow per round: V1 is loaded and instantiated; a new source is written and compiled into the watched
 * directory; the agent performs stage A (new shape, old bodies), stage B (patch live instances) and stage C
 * (install new bodies). The probe then reads <b>behaviour</b>: what {@code tag()} returns, what the live
 * objects' added field holds, what the committed source-byte baseline says, and whether the changeset ledger
 * advanced. Nothing is judged from {@code PatchReport} text, exception types or process liveness.</p>
 *
 * <p>Three modes, one fault source each:</p>
 * <ul>
 *   <li>{@code control} - no injection; proves the real path still hot-swaps (and that the test seam is off).</li>
 *   <li>{@code injected} - the stage C redefine call is failed through the test seam
 *       ({@code -Dremold.test.stageCInjectedFailure}); proves <i>transaction-state handling only</i>.</li>
 *   <li>{@code realreject} - a change the JVM itself refuses at stage C (method removal: stage A installs a
 *       skeleton that keeps the old method, stage C's bytes no longer declare it).</li>
 * </ul>
 *
 * <p>Verdict states: RECOVERABLE / POISONED / VM_FATAL / INCONCLUSIVE. INCONCLUSIVE never counts as green.</p>
 */
public final class TxCritProbe {

	// Scenario names live here and only here; run.sh asserts that its own list equals this one (see --list-modes),
	// so a typo can no longer turn a scenario into a different experiment.
	static final String MODE_CONTROL = "control";
	static final String MODE_INJECTED = "injected";
	static final String MODE_INJECTED_PERSISTENT = "injected-persistent";
	static final String MODE_INJECTED_STUCK = "injected-stuck";
	static final String MODE_GROUP = "group";
	static final String MODE_GROUP_INJECT = "group-inject";
	static final String MODE_GROUP_STUCK = "group-stuck";
	static final String MODE_REAL_JVM_REJECT = "real-jvm-reject";
	static final List<String> MODES = List.of(MODE_CONTROL, MODE_INJECTED, MODE_INJECTED_PERSISTENT,
		MODE_INJECTED_STUCK, MODE_GROUP, MODE_GROUP_INJECT, MODE_GROUP_STUCK, MODE_REAL_JVM_REJECT);

	private static final String DOTTED = "txcrit.fixture.Case";
	private static final String INTERNAL_LITERAL = "txcrit/fixture/Case";

	private static Path classesDir;
	private static Class<?> caseClass;
	private static Object first;
	private static Object second;
	private static long deadlineMs;
	private static String v1Baseline;
	private static final List<String> problems = new ArrayList<>();
	private static final List<String> hazards = new ArrayList<>();
	private static final List<String> criteria = new ArrayList<>();
	private static final List<String> observations = new ArrayList<>();
	/** Historical axis: the state observed right after the failure, before any recovery attempt. */
	private static String stateAtFailure = "none";

	/**
	 * Freezes the historical axis: whatever the criteria say about the moment of failure, before any recovery is
	 * attempted. POISONED here is a statement about that moment only; the verdict's {@code state} is the final one.
	 */
	private static void snapshotStateAtFailure() {
		snapshotStateAtFailure(true);
	}

	private static void snapshotStateAtFailure(boolean clearHazards) {
		stateAtFailure = (!problems.isEmpty() || !hazards.isEmpty()) ? "POISONED" : "RECOVERABLE";
		observations.add("OBS txcrit.stateAtFailure = " + stateAtFailure);
		// Hazards describe the moment of failure. They are recorded (and they already decided the historical axis),
		// but they must not leak into the final axis: after a legal changeset lands, a split group is history, not a
		// claim that the runtime is still unusable. Hard-criterion violations, in contrast, stay fatal.
		if (clearHazards) hazards.clear();
	}

	public static void main(String[] args) throws Exception {
		PrintStream out = System.out;
		if (Boolean.getBoolean("txcrit.listModes")) {
			for (String m : MODES) out.println("TXCRIT-MODE " + m);
			System.exit(0);
		}
		String mode = System.getProperty("txcrit.mode", MODE_CONTROL);
		String work = System.getProperty("txcrit.work");
		if (work == null) {
			out.println("OBS txcrit.error = no -Dtxcrit.work (classes dir watched by the agent)");
			out.println("TXCRIT-VERDICT mode=" + mode + " state=INCONCLUSIVE reason=no-work-dir");
			System.exit(2);
		}
		classesDir = Paths.get(work).toAbsolutePath().normalize();
		deadlineMs = Long.getLong("txcrit.deadlineMs", 30_000L);
		Files.createDirectories(classesDir);

		write("v1");
		compile();
		caseClass = Class.forName(DOTTED, true, TxCritProbe.class.getClassLoader());
		first = newInstance();
		second = newInstance();
		check("precondition-v1-loaded", "v1".equals(tag(first)) && "v1".equals(tag(second)),
			"both baseline instances must report v1 before any swap");
		// The agent shakes file events for ~200ms; without a settle window the v1 compile and the v2 compile can
		// land in ONE batch, which is a different experiment (V1 never being the runtime baseline).
		Thread.sleep(1_500L);
		v1Baseline = hash(RemoldAgent.sourceBytecodeCache.get(DOTTED));

		byte[] v1Bytes = readCompiled();
		OptionalLong headBefore = ledgerHead();

		switch (mode) {
			case MODE_CONTROL, MODE_INJECTED -> runSwap(out, mode, v1Bytes, headBefore);
			case MODE_INJECTED_PERSISTENT -> runInjectedPersistent(out, v1Bytes, headBefore);
			case MODE_INJECTED_STUCK -> runInjectedStuck(out);
			case MODE_GROUP, MODE_GROUP_INJECT, MODE_GROUP_STUCK -> runGroup(out, mode);
			case MODE_REAL_JVM_REJECT -> runRealReject(out, v1Bytes, headBefore);
			// An unrecognised mode must never fall through to a working scenario: that is exactly how
			// 'real-jvm-reject' silently became a plain hot swap before (run.sh said real-jvm-reject while this
			// dispatch compared against "realreject"), producing a false RECOVERABLE.
			default -> verdict(out, mode, "INCONCLUSIVE", "unknown-mode:" + mode);
		}
	}

	/** control / injected: swap to v2 (adds a field + new body), then recover with v3. */
	private static void runSwap(PrintStream out, String mode, byte[] v1Bytes, OptionalLong headBefore)
	 throws Exception {
		if (MODE_INJECTED.equals(mode)) armSeam(false);
		write("v2");
		compile();
		// Stage B runs only after stage A applied, so "the added field is patched" is the precondition that the
		// round really reached the transaction - not a log line.
		boolean patched = awaitAdded(7);
		boolean injected = MODE_INJECTED.equals(mode);
		if (!patched) {
			verdict(out, mode, "INCONCLUSIVE", "round did not reach stage B within " + deadlineMs + "ms");
			return;
		}
		StringBuilder probe = new StringBuilder();
		for (int i = 0; i < 6; i++) {
			probe.append(tag(first)).append('/').append(intField(first, "added")).append(' ');
			Thread.sleep(250L);
		}
		observations.add("OBS txcrit.tagAfterRound1 = " + probe.toString().trim());
		observations.add("OBS txcrit.declaredFields = " + Arrays.toString(Arrays.stream(liveCaseClass().getDeclaredFields())
			.map(Field::getName).toArray()));
		byte[] runtime = RemoldAgent.bytecodeCache.get(DOTTED);
		observations.add("OBS txcrit.runtimeBaselineHash = " + hash(runtime));
		observations.add("OBS txcrit.diskBytesHash = " + hash(readCompiled()));
		check("stageA-shape-applied", hasField("added"), "stage A must have installed the new shape");
		check("stageB-first-instance-patched", intField(first, "added") == 7, "stage B must patch existing instances");
		check("stageB-second-instance-patched", intField(second, "added") == 7, "every pre-existing instance is staged");
		if (injected) {
			// What the failed stage C leaves behind: the class was re-baselined to stage A (new shape, old
			// bodies) and the transaction reported "stayed at stage A - RESTART is required". Remold then
			// requeues that class and the requeue is a SINGLE-phase redefine (the pending patch was dropped by
			// afterRedefineFailed, so requiresTwoPhase() is false) which lands in the very same shake window.
			// The oracle therefore judges the state that the runtime actually settles in, and records that the
			// transaction's own "RESTART is required" line is stale for this path.
			observations.add("OBS txcrit.stageCSummaryClaimedRestart = " + (intField(first, "added") == 7));
			boolean converged = awaitTag("v2");
			observations.add("OBS txcrit.convergedToNewBodyAfterRetry = " + converged);
			check("retry-converges-to-new-body", converged,
				"the requeued single-phase retry must converge the class to the new body");
			check("retry-keeps-patched-field", intField(first, "added") == 7,
				"the field patched by stage B must keep its initialiser across the retry");
			check("ledgerDidNotDoubleAdvance", ledgerHead().orElse(-1L) - headBefore.orElse(0L) <= 1,
				"failed round + its retry must not advance the changeset ledger more than once");
		} else {
			check("stageC-applied-new-body", "v2".equals(tag(first)), "the control round must install the new body");
			info("control-round-baseline-advanced", !v1Baseline.equals(hash(RemoldAgent.sourceBytecodeCache.get(DOTTED))),
				"a successful round must advance the committed source baseline");
		}

		snapshotStateAtFailure();
		// ---- recovery: one legal changeset afterwards. The seam is disarmed first, so this round is a
		// genuine hot swap: it proves the runtime can still be moved forward after a failed stage C.
		disarmSeam();
		long headMid = ledgerHead().orElse(-1L);
		write("v3");
		compile();
		boolean recovered = awaitTag("v3");
		if (!recovered) {
			verdict(out, mode, "POISONED",
				"a legal changeset after the failed/injected round did not take effect (no safe continue)");
			return;
		}
		check("recovery-body-takes-effect", "v3".equals(tag(first)), "the recovery round must install its own body");
		check("recovery-keeps-existing-field-value", intField(first, "added") == 7,
			"an existing field's initializer must stay untouched by a later round (InitFix patches ADDED fields only)");
		info("recovery-advanced-the-baseline", !v1Baseline.equals(hash(RemoldAgent.sourceBytecodeCache.get(DOTTED))),
			"the recovery round must advance the committed baseline past the pre-failure bytes");
		// The two baselines are written after the redefine, so compare the state they SETTLE in - a one-shot
		// read races the tail of the shake round and would report a difference that lasts microseconds.
		boolean agree = awaitBaselinesAgree();
		info("recovery-baseline-matches-runtime", agree,
			"the committed source baseline must agree with the runtime baseline after a clean round: "
			+ hash(RemoldAgent.bytecodeCache.get(DOTTED)) + " vs " + hash(RemoldAgent.sourceBytecodeCache.get(DOTTED)));
		long headAfter = awaitLedgerAdvance(headMid);
		observations.add("OBS txcrit.ledger = beforeRecovery=" + headMid + " afterRecovery=" + headAfter);
		check("ledgerAdvancedExactlyOne", headMid >= 0 && headAfter == headMid + 1,
			"a legal round advances the changeset ledger by exactly one (mid=" + headMid + " after=" + headAfter + ")");
		state(out, mode);
	}



	/**
	 * Negative control: the redefine call is injected to fail and the seam is <b>never</b> disarmed, so the
	 * requeued retry keeps failing too. Nothing can move the class forward - that is exactly what "no safe
	 * continue" looks like, and the Oracle must say POISONED. If this control ever reports RECOVERABLE the
	 * verdict machinery has become decorative, so {@code run.sh} requires POISONED here.
	 */
	private static void runInjectedStuck(PrintStream out) throws Exception {
		armSeam(true);
		write("v2");
		compile();
		if (!awaitAdded(7)) {
			verdict(out, "injected-stuck", "INCONCLUSIVE", "the round never reached stage B");
			return;
		}
		Thread.sleep(2_000L);
		check("stuck-old-body-still-runs", "v1".equals(tag(first)),
			"a class whose redefine keeps failing must keep the old body (stage-A-consistent state)");
		// No disarm: the recovery round cannot land, which is the point of this control.
		write("v3");
		compile();
		boolean recovered = awaitTag("v3");
		check("stuck-recoveryImpossible", !recovered,
			"with the redefine still failing no changeset can take effect; if this is false the injection is gone");
		observations.add("OBS txcrit.stuckRecovered = " + recovered);
		// No safe continue is the finding this control exists for, and it is still true at the end: keep the hazard
		// on both axes (this is the only scenario where the historical and final states coincide).
		// ok === recovered: a landed changeset would mean the injection is gone. Not landing is the hazard, because
		// the runtime then has no safe way to move the class forward.
		hazard("stuck-recoveryPossible", recovered,
			"while every redefine fails no legal changeset can land, so the only safe action is a restart");
		snapshotStateAtFailure(false);
		verdict(out, "injected-stuck", recovered ? "RECOVERABLE" : "POISONED",
			recovered ? "the forced-failure control unexpectedly recovered" : "no legal changeset can take effect");
	}

	/**
	 * Persistent stage C failure: every redefine of the failing batch is injected at the call boundary, so the
	 * class stays in the stage-A-consistent state instead of converging through the retry. This is the state the
	 * product's own summary calls "stayed at stage A - RESTART is required", and the oracle asks what that state
	 * really is: which bodies run, which patched values survive, whether the committed baseline and the changeset
	 * ledger moved, and whether a legal changeset afterwards still applies.
	 */
	private static void runInjectedPersistent(PrintStream out, byte[] v1Bytes, OptionalLong headBefore)
	 throws Exception {
		armSeam(true);
		write("v2");
		compile();
		boolean patched = awaitAdded(7);
		if (!patched) {
			verdict(out, "injected-persistent", "INCONCLUSIVE", "round did not reach stage B within " + deadlineMs + "ms");
			return;
		}
		Thread.sleep(2_500L); // let Remold finish its own retry/requeue attempts before judging the settled state
		check("stageA-shape-applied", hasField("added"), "stage A must have installed the new shape");
		check("stageB-field-patched", intField(first, "added") == 7, "stage B must have patched the existing instances");
		check("failedStageC-old-body-still-runs", "v1".equals(tag(first)),
			"while stage C keeps failing, the class must keep the OLD body (stage-A-consistent, not V1: the shape and");
		check("failedStageC-other-instance-consistent", "v1".equals(tag(second)),
			"every pre-existing instance must answer with the same (old) body");
		info("failedStageC-baselineNotAdvanced", v1Baseline.equals(hash(RemoldAgent.sourceBytecodeCache.get(DOTTED))),
			"the committed source baseline must not adopt the bytes of a batch whose stage C never applied (was "
			+ v1Baseline + ", now " + hash(RemoldAgent.sourceBytecodeCache.get(DOTTED)) + ")");
		check("failedStageC-ledgerNotAdvanced", ledgerHead().orElse(-1L) == headBefore.orElse(-1L),
			"a batch whose stage C never applied must not advance the changeset ledger (was "
			+ headBefore.orElse(-1L) + ", now " + ledgerHead().orElse(-1L) + ")");

		snapshotStateAtFailure();
		// ---- recovery: one legal changeset, seam disarmed
		disarmSeam();
		write("v3");
		compile();
		observations.add("OBS txcrit.stepAfterCompileV3 = disk=" + hash(readCompiled())
			+ " tag=" + tag(first) + " added=" + intField(first, "added")
			+ " source=" + hash(RemoldAgent.sourceBytecodeCache.get(DOTTED)));
		if (!awaitTag("v3")) {
			verdict(out, "injected-persistent", "POISONED",
				"no legal changeset took effect after the persistent stage C failure");
			return;
		}
		check("recovery-body-takes-effect", "v3".equals(tag(first)), "a later legal changeset must install its body");
		check("recovery-keeps-existing-field-value", intField(first, "added") == 7,
			"an existing field's initializer must stay untouched by a later round");
		// One snapshot, taken after the baselines settled: the writes happen right after the redefine, so a
		// one-shot read races the tail of the shake round and reports a difference that lasts microseconds.
		boolean settledBaselines = awaitBaselinesAgree();
		String settledRuntime = hash(RemoldAgent.bytecodeCache.get(DOTTED));
		String settledSource = hash(RemoldAgent.sourceBytecodeCache.get(DOTTED));
		observations.add("OBS txcrit.hashes = v1=" + v1Baseline + " runtime=" + settledRuntime
			+ " source=" + settledSource + " disk=" + hash(readCompiled()));
		info("recovery-advanced-the-baseline", !v1Baseline.equals(settledSource),
			"the recovery round must advance the committed baseline (v1=" + v1Baseline + " source=" + settledSource + ")");
		info("recovery-baseline-matches-runtime", settledBaselines && settledRuntime.equals(settledSource),
			"the committed source baseline must agree with the runtime baseline after a clean round: "
			+ settledRuntime + " vs " + settledSource);
		check("recovery-process-still-serving", "v3".equals(tag(second)),
			"every instance must serve the recovered body");
		state(out, "injected-persistent");
	}


	// ================================================================ group scenario
	//
	// The scenarios above use one plain class, so stage C's host/anonymous-group branch never runs: the
	// "rolled back group" set stays empty and any mutation that erases it is invisible. This fixture builds a
	// real group - a host with two anonymous classes plus a third one inserted in front, so javac renumbers the
	// survivors ($1,$2 -> $2,$3) and the aligner has to match them back by shape. Stage C then reports per class,
	// and a failed group is the only way to see whether Remold still counts those classes as applied.

	private static final String GROUP_DOTTED = "txcrit.fixture.GroupHost";
	private static final String GROUP_INTERNAL = "txcrit/fixture/GroupHost";
	private static Class<?> groupHostClass;
	private static Object groupInstance;
	private static String groupBaseline;
	private static long groupHead;

	private static void runGroup(PrintStream out, String mode) throws Exception {
		boolean stuck = MODE_GROUP_STUCK.equals(mode);
		boolean inject = MODE_GROUP_INJECT.equals(mode) || stuck;
		writeGroup("g1");
		compileGroup();
		groupHostClass = Class.forName(GROUP_DOTTED, true, TxCritProbe.class.getClassLoader());
		groupInstance = groupHostClass.getDeclaredConstructor().newInstance();
		check("group-precondition-v1", "v1".equals(groupStage()) && "first-v1:1".equals(groupRun("first"))
			&& "second-v1:s".equals(groupRun("second")),
			"both baseline anonymous classes must answer with their v1 bodies before the swap");
		Thread.sleep(1_500L);
		groupBaseline = hash(RemoldAgent.sourceBytecodeCache.get(GROUP_DOTTED));
		groupHead = awaitLedgerPresent();
		if (groupHead < 0) {
			verdict(out, mode, "INCONCLUSIVE", "the changeset ledger never produced a baseline head");
			return;
		}

		if (inject) armSeam(true);
		writeGroup("g2");
		compileGroup();
		// Stage B ran => the round built the transaction and got past stage A; the group is now aligned.
		boolean patched = groupAwaitAdded(7);
		if (!patched) {
			observations.add("OBS txcrit.groupDiag = added=" + groupAdded() + " stage=" + groupStage()
				+ " fields=" + java.util.Arrays.toString(java.util.Arrays.stream(groupHostClass.getDeclaredFields())
					.map(java.lang.reflect.Field::getName).toArray())
				+ " instanceClass=" + groupInstance.getClass().getName()
				+ " sameClass=" + (groupInstance.getClass() == groupHostClass)
				+ " runtime=" + hash(RemoldAgent.bytecodeCache.get(GROUP_DOTTED))
				+ " disk=" + hash(readGroupCompiled()));
			verdict(out, mode, "INCONCLUSIVE", "the group round did not reach stage B within " + deadlineMs + "ms");
			return;
		}
		Thread.sleep(2_500L); // let the retry/requeue attempts of this round finish before judging
		observations.add("OBS txcrit.groupStage = " + groupStage());
		observations.add("OBS txcrit.groupFirst = " + groupRun("first") + " groupSecond = " + groupRun("second"));
		check("group-stageA-shape-applied", hasGroupField("zero"),
			"stage A must have installed the renumbered group shape (the new anonymous class)");
		check("group-stageB-field-patched", groupAdded() == 7, "stage B must patch the added field on the group host");
		if (inject) {
			String oldStage = groupStage();
			String oldFirst = groupRun("first");
			String oldSecond = groupRun("second");
			observations.add("OBS txcrit.groupAfterFailure = stage=" + oldStage + " first=" + oldFirst
				+ " second=" + oldSecond);

			hazard("group-failed-old-bodies-still-run", "v1".equals(oldStage) && "first-v1:1".equals(oldFirst)
				&& "second-v1:s".equals(oldSecond),
				"every member of the failed group must keep answering with its old body (stage=" + oldStage
				+ " first=" + oldFirst + " second=" + oldSecond + ")");
			snapshotStateAtFailure();
			// In the stuck variant nothing can be applied at all, so any advance can only come from counting the
			// failed group as applied; with recovery the requeue may legitimately commit a later round, so there
			// the reading stays informational.
			boolean ledgerStill = ledgerHead().orElse(-1L) == groupHead;
			// The host is the member whose stage C failed. Whether the round committed a changeset at all depends
			// on what the anonymous half did, but the host must never appear in it: that is precisely "a failed
			// class counted as applied".
			observations.add("OBS txcrit.groupCommittedNames = " + committedNames());
			info("group-failed-hostNotCountedAsApplied", !committedNames().contains(GROUP_DOTTED),
				"informational: the committed changeset still names the host (stage A applied its shape), so this"
				+ " reading does not discriminate a rolled-back group counted as applied");
			// Not discriminative at group level (measured): the committed changeset names the host anyway because
			// stage A already applied its shape, and the anonymous half applies through the injector path. Kept as
			// an informational reading instead of pretending it proves something it does not.
			info("group-failed-ledgerNotAdvanced", ledgerStill,
				"ledger head after the failed group round (informational)");
			info("group-stuck", stuck, "the failure never clears in this scenario");
			info("group-failed-baselineNotAdvanced", groupBaseline.equals(hash(RemoldAgent.sourceBytecodeCache.get(GROUP_DOTTED))),
				"the group's committed source baseline must not adopt bytes whose stage C never applied (was "
				+ groupBaseline + ", now " + hash(RemoldAgent.sourceBytecodeCache.get(GROUP_DOTTED)) + ")");
		} else {
			check("group-control-new-bodies-run", "v2".equals(groupStage()) && "first-v2:1".equals(groupRun("first"))
				&& "second-v2:s".equals(groupRun("second")),
				"without injection the renumbered group must serve its new bodies (the group path really ran)");
			check("group-control-ledgerAdvanced", ledgerHead().orElse(-1L) == groupHead + 1,
				"a fully applied group advances the changeset ledger by exactly one (was " + groupHead
				+ ", now " + ledgerHead().orElse(-1L) + ")");
			snapshotStateAtFailure();
			state(out, mode);
			return;
		}

		if (stuck) {
			// Real check, not a tautology: while the injection keeps failing EVERY redefine, a legal changeset must
			// not be able to move the group - and the same changeset must land once the seam is disarmed (the
			// second half is what proves the first half was not vacuously true).
			String armedStage = groupStage();
			String armedFirst = groupRun("first");
			String armedSecond = groupRun("second");
			long armedHead = ledgerHead().orElse(-1L);
			writeGroup("g3");
			compileGroup();
			long until = System.currentTimeMillis() + deadlineMs;
			boolean moved = false;
			while (System.currentTimeMillis() < until) {
				if (!armedStage.equals(groupStage()) || !armedFirst.equals(groupRun("first"))
					|| !armedSecond.equals(groupRun("second")) || ledgerHead().orElse(-1L) != armedHead) {
					moved = true;
					break;
				}
				Thread.sleep(100);
			}
			observations.add("OBS txcrit.stuckArmedStage = " + groupStage() + " first=" + groupRun("first")
				+ " second=" + groupRun("second") + " ledger=" + ledgerHead().orElse(-1L));
			check("group-stuck-recoveryBlockedWhileArmed", !moved,
				"while every redefine is injected to fail, no legal changeset may move the group");
			disarmSeam();
			// The blocked round left the class unqueued; touch the source so a fresh shake round picks it up.
			writeGroup("g3");
			compileGroup();
			if (!groupAwaitStage("v3")) {
				verdict(out, mode, "POISONED", "after disarming, the queued legal changeset still did not land");
				return;
			}
			check("group-stuck-recoversAfterDisarm", "first-v3:1".equals(groupRun("first"))
				&& "second-v3:s".equals(groupRun("second")),
				"once the injection stops, the very same changeset must land - otherwise the blocked window above"
				+ " proved nothing");
			state(out, mode);
			return;
		}

		// ---- recovery for the injected case: disarm, then one legal changeset on the same group.
		disarmSeam();
		writeGroup("g3");
		compileGroup();
		if (!groupAwaitStage("v3")) {
			verdict(out, mode, "POISONED", "no legal changeset took effect on the group after the stage C failure");
			return;
		}
		long after = awaitLedgerAdvance(groupHead);
		check("group-recovery-new-bodies-run", "first-v3:1".equals(groupRun("first")) && "second-v3:s".equals(groupRun("second")),
			"the recovery round must install its bodies on every member of the group");
		check("group-recovery-ledgerAdvancedExactlyOne", after == groupHead + 1,
			"a legal round after a failed group advances the ledger by exactly one (was " + groupHead + ", now " + after + ")");
		state(out, mode);
	}

	/**
	 * The live class of the group instance. A structural redefinition (stage A adds fields) makes JBR publish a
	 * NEW {@code Class} object, so holding the one from {@code Class.forName} would read the pre-swap metadata -
	 * {@code getDeclaredFields} would show the old shape while the instance already runs the new bodies.
	 */
	private static Class<?> liveGroupClass() {
		return groupInstance.getClass();
	}

	private static String groupStage() {
		try {
			return String.valueOf(liveGroupClass().getMethod("stage").invoke(groupInstance));
		} catch (Throwable t) {
			return "<ERR " + t.getClass().getSimpleName() + ">";
		}
	}

	private static String groupRun(String field) {
		try {
			Class<?> live = liveGroupClass();
			Runnable r = (Runnable) live.getField(field).get(groupInstance);
			r.run();
			return String.valueOf(live.getField("last").get(null));
		} catch (Throwable t) {
			return "<ERR " + t.getClass().getSimpleName() + ">";
		}
	}

	private static int groupAdded() {
		try {
			return liveGroupClass().getField("added").getInt(null);
		} catch (Throwable t) {
			return Integer.MIN_VALUE;
		}
	}

	private static boolean hasGroupField(String name) {
		try {
			liveGroupClass().getDeclaredField(name);
			return true;
		} catch (NoSuchFieldException e) {
			return false;
		}
	}

	private static boolean groupAwaitAdded(int expected) throws InterruptedException {
		long until = System.currentTimeMillis() + deadlineMs;
		while (System.currentTimeMillis() < until) {
			if (groupAdded() == expected) return true;
			Thread.sleep(100);
		}
		return false;
	}

	private static boolean groupAwaitStage(String expected) throws InterruptedException {
		long until = System.currentTimeMillis() + deadlineMs;
		while (System.currentTimeMillis() < until) {
			if (expected.equals(groupStage())) return true;
			Thread.sleep(100);
		}
		return false;
	}

	/** Absolute path of the agent jar the fixtures compile against. */
	private static String agentJar() {
		try {
			return new java.io.File(RemoldAgent.class.getProtectionDomain().getCodeSource().getLocation().toURI())
				.getAbsolutePath();
		} catch (Exception e) {
			return System.getProperty("java.class.path", "");
		}
	}

	private static byte[] readGroupCompiled() {
		try {
			return Files.readAllBytes(classesDir.resolve(GROUP_INTERNAL + ".class"));
		} catch (Exception e) {
			return new byte[0];
		}
	}

	private static void compileGroup() throws Exception {
		compileSource(GROUP_INTERNAL);
	}

	private static void writeGroup(String variant) throws Exception {
		Path src = classesDir.resolve("../src").resolve(GROUP_INTERNAL + ".java").normalize();
		Files.createDirectories(src.getParent());
		Files.write(src, groupSource(variant).getBytes(StandardCharsets.UTF_8));
	}

	/**
	 * v1: two distinct anonymous classes (one captures an int, one a String) so the aligner can tell them apart.
	 * v2: a third anonymous class is inserted in FRONT, so javac renumbers the survivors ($1,$2 -> $2,$3) and the
	 * group can only be applied if the aligner matches them back by shape - this is the path that produces an
	 * {@code AlignmentTransaction} and therefore a rollback set on failure. v2 also adds a static field so stage B
	 * has real work. v3 keeps the shape and changes only the bodies.
	 */
	private static String groupSource(String variant) {
		boolean zero = !"g1".equals(variant);
		String suffix = "g1".equals(variant) ? "v1" : "g2".equals(variant) ? "v2" : "v3";
		StringBuilder sb = new StringBuilder();
		sb.append("package txcrit.fixture;\n");
		sb.append("public class GroupHost {\n");
		sb.append("    public static String last;\n");
		if (!"g1".equals(variant)) sb.append("    @remold.annotation.RemoldReinit public static int added = 7;\n");
		sb.append("    private int n = 1;\n");
		sb.append("    private String s = \"s\";\n");
		if (zero) {
			sb.append("    public final Runnable zero = new Runnable() { public void run() { last = \"zero-")
				.append(suffix).append("\"; } };\n");
		}
		sb.append("    public final Runnable first = new Runnable() { public void run() { last = \"first-")
			.append(suffix).append(":\" + n; } };\n");
		sb.append("    public final Runnable second = new Runnable() { public void run() { last = \"second-")
			.append(suffix).append(":\" + s; } };\n");
		sb.append("    public String stage() { return \"").append(suffix).append("\"; }\n");
		sb.append("}\n");
		return sb.toString();
	}

	/**
	 * real-jvm-reject: a change the JVM itself refuses at stage C.
	 *
	 * <p>Two facts have to be proven separately, and neither may be inferred from a log line:</p>
	 * <ol>
	 *   <li><b>stage A really applied</b> - the round's new field exists on the live class and stage B patched it;</li>
	 *   <li><b>stage C really reached the JVM and was really refused</b> - a recorder wrapped around the live
	 *       {@code Instrumentation} counts the {@code redefineClasses} calls and keeps the throwable, and the
	 *       throwable has to be a verifier-level refusal of the kind this fixture provokes.</li>
	 * </ol>
	 *
	 * <p>The refusal is a body-level one on purpose: Remold's own gates refuse hierarchy changes before any JVM
	 * call ({@code HIERARCHY-CHANGED}), and JBR's enhanced redefinition accepts method addition/removal, so a
	 * "delete a method" fixture never produced a JVM refusal at all - it produced a normal hot swap, which is
	 * exactly the false positive this scenario used to report. The fixture therefore adds a field (stage A) and
	 * hands stage C a body whose return is ill-typed ({@code ireturn} patched to {@code areturn}): legal opcode,
	 * legal class file, refused by the JVM verifier.</p>
	 *
	 * <p>A JVM-level refusal is treated by the product as a poisoned class for the rest of the session, so the
	 * recovery half of the invariant is proven <b>on a different class</b>: the question is whether the runtime can
	 * still hot-swap safely afterwards, not whether the refused class can be retried (it deliberately cannot).</p>
	 */
	private static void runRealReject(PrintStream out, byte[] v1Bytes, OptionalLong headBefore) throws Exception {
		if (!seamAvailable()) {
			verdict(out, MODE_REAL_JVM_REJECT, "INCONCLUSIVE",
				"testseam-missing: the recorder lives in remold-agent-testseam.jar");
			return;
		}
		installRecorder();
		writeOther("o1");
		compileSource("txcrit/fixture/Other");
		if (!"o1".equals(otherTag())) {
			verdict(out, MODE_REAL_JVM_REJECT, "INCONCLUSIVE", "the recovery witness class did not load as o1");
			return;
		}
		// Publishing the patched bytes races the agent's file shake: a round can pick an earlier, still-valid
		// version up, install it, and then nothing refuses. Re-publish and POLL for the refusal under a bounded
		// loop instead of trusting one attempt - the criterion stays "the JVM really refused", never "a round ran".
		boolean refused = false;
		for (int attempt = 1; attempt <= 4 && !refused; attempt++) {
			publishRejectFixture();
			long until = System.currentTimeMillis() + 12_000L;
			while (System.currentTimeMillis() < until && !refused) {
				Thread.sleep(200L);
				List<String> seen = realRedefineFailures();
				refused = lastVmLevelFailure() || vmPoisoned(INTERNAL_LITERAL.replace('/', '.'))
					|| seen.stream().anyMatch(TxCritProbe::isJvmStructuralRefusal);
			}
			observations.add("OBS txcrit.attempt = " + attempt + " refused = " + refused
				+ " realCalls = " + realRedefineCalls() + " failures = " + realRedefineFailures().size()
				+ " added = " + intField(first, "added"));
		}
		// Stage A applied  <=>  the added field exists and stage B patched it to the new initialiser.
		if (!awaitAdded(42)) {
			verdict(out, MODE_REAL_JVM_REJECT, "INCONCLUSIVE",
				"stage A/B never took effect for the rejecting round (added!=42) within " + deadlineMs + "ms");
			return;
		}
		check("stageA-shape-applied", hasField("extra"),
			"stage A must have installed the new shape (the added field) before stage C is attempted");
		check("stageB-field-patched", intField(first, "added") == 42,
			"stage B must have patched the existing instances of the rejecting round");
		int calls = realRedefineCalls();
		List<String> failures = realRedefineFailures();
		boolean poisoned = vmPoisoned(INTERNAL_LITERAL.replace('/', '.'));
		observations.add("OBS txcrit.vmPoisoned = " + poisoned + " lastVmLevelFailure = " + lastVmLevelFailure());
		String failure = failures.isEmpty() ? lastRedefineFailure() : String.join(" | ", failures);
		observations.add("OBS txcrit.realRedefineCalls = " + calls);
		observations.add("OBS txcrit.realRedefineFailure = " + failure);
		observations.add("OBS txcrit.realRedefineFailureCount = " + failures.size());
		check("stageC-reachedRealJvm", calls >= 1,
			"stage C must have called Instrumentation.redefineClasses for real; counted " + calls);
		// Two independent readings, either of which a plain hot swap cannot produce: the recorder's captured
		// throwable, or the product's own session blacklist, which only markVmLevelFailure() populates after
		// catching InternalError/VerifyError from the real call.
		check("stageC-jvmRejected",
			failures.stream().anyMatch(TxCritProbe::isJvmStructuralRefusal) || poisoned,
			"the JVM must have refused the stage C bytes, got: " + failure + " (poisoned=" + poisoned + ")");
		check("realReject-old-body-kept", "v1".equals(tag(first)),
			"after a JVM refusal the old body must still be callable");
		check("realReject-process-still-serving", "v1".equals(tag(second)),
			"the other pre-existing instance must still answer");
		check("realReject-ledgerNotAdvanced", ledgerHead().orElse(-1L) == headBefore.orElse(-1L),
			"a JVM-refused batch must not advance the changeset ledger (was " + headBefore.orElse(-1L)
			+ ", now " + ledgerHead().orElse(-1L) + ")");

		snapshotStateAtFailure();
		// ---- recovery on a class this refusal did not touch: the runtime must still hot-swap safely.
		// Put the refused class back to its runtime baseline on disk first: while its file still carries the refused
		// bytes every later batch contains it, and the batch-atomic commit gate would then never record anything -
		// the recovery proof has to be a round that contains only the witness class.
		write("v1");
		compile();
		Thread.sleep(1_500L);
		writeOther("o1");
		compileSource("txcrit/fixture/Other");
		long headMid = awaitLedgerQuiet();
		writeOther("o2");
		compileSource("txcrit/fixture/Other");
		if (!awaitOtherTag("o2")) {
			verdict(out, MODE_REAL_JVM_REJECT, "POISONED",
				"a legal changeset on another class did not take effect after the JVM refusal");
			return;
		}
		check("realReject-recovery-body-takes-effect", "o2".equals(otherTag()),
			"a later legal changeset on another class must still install its body");
		long headAfter = awaitLedgerAdvance(headMid);
		observations.add("OBS txcrit.realRejectLedger = mid=" + headMid + " after=" + headAfter);
		check("realReject-ledgerAdvancedExactlyOne", headMid >= 0 && headAfter == headMid + 1,
			"the recovery round advances the ledger by exactly one after a JVM refusal (mid=" + headMid
			+ " after=" + headAfter + ")");
		// Product behaviour worth recording: the refused class is poisoned for this session, so its own retry is
		// refused by design. Not a hazard - it is the documented circuit breaker.
		info("realReject-refusedClassStaysPoisoned", "v1".equals(tag(first)),
			"the refused class keeps its old body and is not retried this session");
		state(out, MODE_REAL_JVM_REJECT);
	}

	/**
	 * A JVM-level refusal: the verifier rejects the redefined bytes. HotSpot/JBR report
	 * {@code java.lang.VerifyError} (older VMs may wrap it as {@code InternalError}), and the message names the
	 * type/stack problem. {@code UnmodifiableClassException} / {@code UnsupportedOperationException} are accepted
	 * too, because those are the shapes a non-enhanced VM produces for a structural change. Anything else -
	 * including {@code null}, i.e. no refusal at all - fails the criterion.
	 */
	private static boolean isJvmStructuralRefusal(String failure) {
		if (failure == null) return false;
		String f = failure.toLowerCase(Locale.ROOT);
		// VM-level refusals: the JVM refused to install the bytes (verify/format/internal). These are the shapes
		// that also trip the product's session-level circuit breaker.
		boolean vmLevel = f.startsWith("java.lang.internalerror") || f.startsWith("java.lang.verifyerror")
			|| f.contains("java.lang.classformaterror") || f.contains("java.lang.classformatcircularityerror");
		boolean refusedShapes = f.startsWith("java.lang.unsupportedoperationexception")
			|| f.startsWith("java.lang.instrument.unmodifiableclassexception");
		boolean structural = f.contains("verify") || f.contains("format") || f.contains("bad")
			|| f.contains("type") || f.contains("stack") || f.contains("code") || f.contains("class file")
			|| f.contains("redefinition failed") || f.contains("delete");
		return vmLevel || (refusedShapes && structural);
	}

	// ---------------------------------------------------------------- verdict

	private static void state(PrintStream out, String mode) {
		if (!problems.isEmpty()) {
			verdict(out, mode, "POISONED", problems.get(0));
		} else if (!hazards.isEmpty()) {
			verdict(out, mode, "POISONED", hazards.get(0));
		} else {
			verdict(out, mode, "RECOVERABLE", "every behaviour oracle passed and a later legal changeset applied");
		}
	}

	private static void verdict(PrintStream out, String mode, String state, String reason) {
		writeCriteria(mode);
		out.println("OBS txcrit.mode = " + mode);
		for (String o : observations) out.println(o);
		for (String p : problems) out.println("OBS txcrit.problem = " + p);
		out.println("OBS txcrit.state = " + state);
		out.println("TXCRIT-VERDICT mode=" + mode + " state=" + state + " stateAtFailure=" + stateAtFailure
			+ " finalState=" + state + " problems=" + problems.size()
			+ " reason=" + reason.replace(' ', '-'));
		System.exit("RECOVERABLE".equals(state) ? 0 : "INCONCLUSIVE".equals(state) ? 2 : 1);
	}

	/**
	 * A hard criterion: it must hold, whatever the verdict. A violation is a violation of a stated invariant and
	 * makes {@code run.sh} fail even when the scenario's expected state is POISONED.
	 */
	/** Dumps the per-criterion truth table so run.sh can require the hard ones independently of the state. */
	private static void writeCriteria(String mode) {
		String dir = System.getProperty("txcrit.criteriaDir");
		if (dir == null) return;
		try {
			Path p = Paths.get(dir).resolve(mode + ".tsv");
			Files.createDirectories(p.getParent());
			Files.write(p, criteria, StandardCharsets.UTF_8);
		} catch (Exception e) {
			observations.add("OBS txcrit.criteriaDumpFailed = " + e.getClass().getSimpleName());
		}
	}

	/**
	 * Informational reading. The committed source baseline is allowed to lag the runtime baseline for a moment
	 * while a round settles, and it is an internal table rather than a business observable, so it is recorded but
	 * never decides the verdict - the behavioural oracles do.
	 */
	private static void info(String name, boolean ok, String what) {
		observations.add("OBS txcrit." + name + " = " + ok);
		criteria.add(name + "\t" + ok + "\tinfo");
	}

	private static void check(String name, boolean ok, String what) {
		observations.add("OBS txcrit." + name + " = " + ok);
		criteria.add(name + "\t" + ok + "\thard");
		if (!ok) problems.add(name + ": " + what);
	}

	/**
	 * A hazard: recorded and it forces POISONED, but it is the very thing the scenario expects to observe (for
	 * example "stage C failed on a host/anonymous group, so the group is left half applied"). Marking it a hazard
	 * keeps the reading honest instead of turning the finding into a pass.
	 */
	private static void hazard(String name, boolean ok, String what) {
		observations.add("OBS txcrit." + name + " = " + ok);
		criteria.add(name + "\t" + ok + "\thazard");
		if (!ok) hazards.add(name + ": " + what);
	}

	// ---------------------------------------------------------------- observation helpers

	/** Arms the injected stage C failure from now on (the seam throws while this marker exists). */
	// ---------------------------------------------------------------- test-only seam (remold.StageCSeam)

	/**
	 * The arming code lives in the {@code testseam} source set ({@code remold.StageCSeam}), which only exists in
	 * {@code remold-agent-testseam.jar}. The shipped agent has no arming code at all, so this probe refuses to
	 * run an injected scenario against the release jar instead of silently measuring nothing.
	 */
	private static Class<?> seamClass() {
		try {
			return Class.forName("remold.StageCSeam");
		} catch (Throwable t) {
			return null;
		}
	}

	private static Object seamCall(String method, Object... args) {
		Class<?> seam = seamClass();
		if (seam == null) throw new IllegalStateException("testseam-missing: run against remold-agent-testseam.jar");
		try {
			for (Method m : seam.getMethods()) {
				if (!m.getName().equals(method) || m.getParameterCount() != args.length) continue;
				return m.invoke(null, args);
			}
			throw new NoSuchMethodException(method);
		} catch (RuntimeException | Error e) {
			throw e;
		} catch (Throwable t) {
			throw new IllegalStateException("testseam call failed: " + method + ": " + t, t);
		}
	}

	/** True when the child JVM runs an agent jar that contains the test-only seam. */
	private static boolean seamAvailable() {
		return seamClass() != null;
	}

	/**
	 * Arms the injected stage C failure.
	 *
	 * @param persistent when true, every redefine fails until {@link #disarmSeam()} deletes the marker file (used
	 *                   by the persistent/stuck scenarios); when false exactly the calls of one round fail
	 *                   ({@code calls=2}: bulk plus the single per-class retry of this one-class fixture).
	 */
	private static void armSeam(boolean persistent) throws Exception {
		System.setProperty("remold.test.stageCInjectedFailure", "txcrit.InjectedStageCFailure");
		String flag = System.getProperty("txcrit.armFile");
		if (persistent) {
			if (flag == null) throw new IllegalStateException("txcrit.armFile is required for a persistent arming");
			Files.createDirectories(Paths.get(flag).toAbsolutePath().normalize().getParent());
			Files.write(Paths.get(flag), "armed".getBytes(StandardCharsets.UTF_8));
			System.setProperty("remold.test.stageCInjectionArmFile", flag);
			System.setProperty("remold.test.stageCInjectedCalls", "0");
		} else {
			System.clearProperty("remold.test.stageCInjectionArmFile");
			System.setProperty("remold.test.stageCInjectedCalls", "2");
		}
		observations.add("OBS txcrit.seamArmed = " + seamCall("arm"));
	}

	/** Disarms the seam: the next stage C call goes to the real JVM redefine. */
	private static void disarmSeam() throws Exception {
		if (Boolean.getBoolean("txcrit.neverDisarm")) return;
		String flag = System.getProperty("txcrit.armFile");
		if (flag != null) Files.deleteIfExists(Paths.get(flag));
		if (seamAvailable()) seamCall("disarm");
	}

	/** Installs the test-only redefine recorder so a scenario can prove a REAL JVM redefine happened. */
	private static void installRecorder() {
		seamCall("installRedefineRecorder");
		seamCall("resetRecorder");
	}

	private static int realRedefineCalls() {
		return seamAvailable() ? ((Number) seamCall("realRedefineCalls")).intValue() : -1;
	}

	private static boolean vmPoisoned(String dotClassName) {
		return seamAvailable() && Boolean.TRUE.equals(seamCall("vmPoisoned", dotClassName));
	}

	private static boolean lastVmLevelFailure() {
		return seamAvailable() && Boolean.TRUE.equals(seamCall("lastVmLevelFailure"));
	}

	private static String lastRedefineFailure() {
		return seamAvailable() ? (String) seamCall("lastRedefineFailure") : null;
	}

	/** Every refusal the JVM produced, joined for evidence. */
	@SuppressWarnings("unchecked")
	private static List<String> realRedefineFailures() {
		return seamAvailable() ? (List<String>) seamCall("realRedefineFailures") : List.of();
	}

	private static String hash(byte[] b) {
		if (b == null) return "none";
		try {
			java.security.MessageDigest md = java.security.MessageDigest.getInstance("SHA-256");
			byte[] d = md.digest(b);
			StringBuilder sb = new StringBuilder();
			for (int i = 0; i < 6; i++) sb.append(String.format("%02x", d[i]));
			return sb.toString();
		} catch (Exception e) {
			return "<err>";
		}
	}

	private static byte[] Remindcache() {
		byte[] b = RemoldAgent.sourceBytecodeCache.get(DOTTED);
		return b == null ? new byte[0] : b;
	}

	private static OptionalLong ledgerHead() {
		try {
			long scope = AlignmentMetaStore.INSTANCE.loaderScopeId(TxCritProbe.class.getClassLoader());
			Optional<?> head = ChangesetLog.INSTANCE.head(scope);
			if (head.isEmpty()) return OptionalLong.empty();
			Object cs = head.get();
			Method seq = cs.getClass().getMethod("seq");
			return OptionalLong.of(((Number) seq.invoke(cs)).longValue());
		} catch (Throwable t) {
			return OptionalLong.empty();
		}
	}

	/** Live class of the tracked instance; a structural redefinition publishes a new Class object. */
	private static Class<?> liveCaseClass() {
		return first == null ? caseClass : first.getClass();
	}

	private static boolean hasField(String name) {
		try {
			liveCaseClass().getDeclaredField(name);
			return true;
		} catch (NoSuchFieldException e) {
			return false;
		}
	}

	private static int intField(Object target, String name) {
		try {
			Field f = target.getClass().getDeclaredField(name);
			f.setAccessible(true);
			return java.lang.reflect.Modifier.isStatic(f.getModifiers())
				? f.getInt(null) : f.getInt(target);
		} catch (Throwable t) {
			return Integer.MIN_VALUE;
		}
	}

	private static String tag(Object target) {
		try {
			return String.valueOf(target.getClass().getMethod("tag").invoke(target));
		} catch (Throwable t) {
			return "<ERR " + t.getClass().getSimpleName() + ">";
		}
	}

	private static Object newInstance() throws Exception {
		return caseClass.getDeclaredConstructor().newInstance();
	}

	private static boolean awaitAdded(int expected) throws InterruptedException {
		return awaitAdded(expected, deadlineMs);
	}

	private static boolean awaitAdded(int expected, long windowMs) throws InterruptedException {
		long until = System.currentTimeMillis() + windowMs;
		while (System.currentTimeMillis() < until) {
			if (intField(first, "added") == expected) return true;
			Thread.sleep(100);
		}
		return false;
	}

	private static boolean awaitTag(String expected) throws InterruptedException {
		long until = System.currentTimeMillis() + deadlineMs;
		while (System.currentTimeMillis() < until) {
			if (expected.equals(tag(first))) return true;
			Thread.sleep(100);
		}
		return false;
	}

	/**
	 * Names recorded in the committed changeset at the head of this loader's chain.
	 *
	 * <p>The changeset is the product's own version record: it lists exactly the classes the round committed as
	 * applied. Reading it answers "was the failed group counted as applied?" at the product level instead of by
	 * inspecting the transaction object.</p>
	 */
	private static java.util.Set<String> committedNames() {
		try {
			long scope = AlignmentMetaStore.INSTANCE.loaderScopeId(TxCritProbe.class.getClassLoader());
			Optional<remold.vcs.Changeset> head = ChangesetLog.INSTANCE.head(scope);
			if (head.isEmpty()) return java.util.Set.of();
			// Record accessors are public API; no reflection needed here.
			return new java.util.LinkedHashSet<>(head.get().entries().keySet());
		} catch (Throwable t) {
			return java.util.Set.of();
		}
	}

	/** Waits until the ledger head stops moving (bounded), then returns it. */
	private static long awaitLedgerQuiet() throws InterruptedException {
		long last = ledgerHead().orElse(-1L);
		long until = System.currentTimeMillis() + Math.min(deadlineMs, 10_000L);
		int stableRounds = 0;
		while (System.currentTimeMillis() < until) {
			Thread.sleep(200L);
			long now = ledgerHead().orElse(-1L);
			if (now == last) {
				if (++stableRounds >= 3) return now;
			} else {
				stableRounds = 0;
				last = now;
			}
		}
		return last;
	}

	/** Waits for the changeset ledger to have any head at all; returns -1 when it never appears. */
	private static long awaitLedgerPresent() throws InterruptedException {
		long until = System.currentTimeMillis() + deadlineMs;
		while (System.currentTimeMillis() < until) {
			long now = ledgerHead().orElse(-1L);
			if (now >= 0) return now;
			Thread.sleep(100);
		}
		return -1L;
	}

	/** Waits until the changeset head moves past {@code from}; the commit happens after the redefine returns. */
	private static long awaitLedgerAdvance(long from) throws InterruptedException {
		long until = System.currentTimeMillis() + deadlineMs;
		while (System.currentTimeMillis() < until) {
			long now = ledgerHead().orElse(-1L);
			if (now != from) return now;
			Thread.sleep(100);
		}
		return ledgerHead().orElse(-1L);
	}

	private static boolean awaitBaselinesAgree() throws InterruptedException {
		long until = System.currentTimeMillis() + deadlineMs;
		while (System.currentTimeMillis() < until) {
			String runtime = hash(RemoldAgent.bytecodeCache.get(DOTTED));
			String source = hash(RemoldAgent.sourceBytecodeCache.get(DOTTED));
			if (runtime.equals(source) && !"none".equals(runtime)) return true;
			Thread.sleep(100);
		}
		return false;
	}

	// ---------------------------------------------------------------- fixture compilation

	private static byte[] readCompiled() {
		try {
			return Files.readAllBytes(classesDir.resolve(INTERNAL_LITERAL + ".class"));
		} catch (Exception e) {
			return new byte[0];
		}
	}

	private static void compileSourceInto(String internal, Path outDir) throws Exception {
		Path src = classesDir.resolve("../src").resolve(internal + ".java").normalize();
		Files.createDirectories(src.getParent());
		Files.createDirectories(outDir);
		JavaCompiler javac = ToolProvider.getSystemJavaCompiler();
		if (javac == null) throw new IllegalStateException("no system javac in this JVM");
		int rc = javac.run(null, null, null, "-g", "-nowarn", "-cp",
			outDir + java.io.File.pathSeparator + classesDir + java.io.File.pathSeparator + agentJar(),
			"-d", outDir.toString(), src.toString());
		if (rc != 0) throw new IllegalStateException("fixture compilation failed rc=" + rc);
	}

	private static void compileSource(String internal) throws Exception {
		Path src = classesDir.resolve("../src").resolve(internal + ".java").normalize();
		Files.createDirectories(src.getParent());
		JavaCompiler javac = ToolProvider.getSystemJavaCompiler();
		if (javac == null) throw new IllegalStateException("no system javac in this JVM");
		// The fixture annotates a field with @RemoldReinit, so javac needs the agent jar (where the annotation
		// lives) as well as the output dir.
		int rc = javac.run(null, null, null, "-g", "-nowarn", "-cp",
			classesDir + java.io.File.pathSeparator + agentJar(), "-d", classesDir.toString(), src.toString());
		if (rc != 0) throw new IllegalStateException("fixture compilation failed rc=" + rc);
	}

	private static void compile() throws Exception {
		compileSource(INTERNAL_LITERAL);
	}

	/**
	 * Strips the {@code Code} attribute from the {@code value()} method of the freshly compiled {@code Case}.
	 *
	 * <p>This is the smallest delta that makes the JVM itself refuse an otherwise well-formed class: a concrete,
	 * non-native method without a {@code Code} attribute is a class-file error, so {@code redefineClasses} throws
	 * instead of installing the bytes. It stays inside method attributes on purpose - any change to the class
	 * <i>schema</i> would be refused earlier by Remold's own gates ({@code HIERARCHY-CHANGED} and friends), and a body
	 * whose return type is merely ill-typed is accepted by JBR's enhanced redefinition (measured: {@code ireturn}
	 * patched to {@code areturn} installs without complaint), so neither of those can produce a real JVM refusal at
	 * stage C.</p>
	 *
	 * @return a description of what was changed, for the evidence log
	 */
	/**
	 * Compiles {@code Case} into a staging directory, strips the {@code value()} Code attribute there, and only then
	 * publishes the class into the watched directory in a single write.
	 *
	 * <p>Compiling straight into the watched directory races the agent's file shake: the round can pick the
	 * <em>unpatched</em> bytes up, install them successfully (real redefine calls, no refusal) and the strip then
	 * lands with no round left - which is exactly how this scenario produced a "no JVM refusal" reading.</p>
	 */
	private static void publishRejectFixture() throws Exception {
		Path staging = classesDir.resolve("../stage").normalize();
		Files.createDirectories(staging);
		write("v8-verify");
		compileSourceInto(INTERNAL_LITERAL, staging);
		byte[] broken = stripCodeAttributeFrom(staging.resolve(INTERNAL_LITERAL + ".class"));
		Files.write(classesDir.resolve(INTERNAL_LITERAL + ".class"), broken);
	}

	private static byte[] stripCodeAttributeFrom(Path cls) throws Exception {
		byte[] original = Files.readAllBytes(cls);
		var reader = new remold.internal.asm.ClassReader(original);
		var writer = new remold.internal.asm.ClassWriter(0);
		var stripper = new remold.internal.asm.ClassVisitor(remold.internal.asm.Opcodes.ASM9, writer) {
			@Override
			public remold.internal.asm.MethodVisitor visitMethod(int access, String name, String descriptor,
			                                                     String signature, String[] exceptions) {
				var delegate = super.visitMethod(access, name, descriptor, signature, exceptions);
				if (!"value".equals(name)) return delegate;
				return null; // declaration kept, Code attribute dropped
			}
		};
		reader.accept(stripper, 0);
		byte[] patched = writer.toByteArray();
		if (Arrays.equals(original, patched)) {
			throw new IllegalStateException("stripping the Code attribute changed nothing - the fixture moved");
		}
		observations.add("OBS txcrit.fixturePatch = stripped Code attribute of value() ("
			+ original.length + " -> " + patched.length + " bytes)");
		return patched;
	}

	private static void writeOther(String body) throws Exception {
		Path src = classesDir.resolve("../src").resolve("txcrit/fixture/Other.java").normalize();
		Files.createDirectories(src.getParent());
		Files.write(src, ("package txcrit.fixture;\npublic class Other {\n"
			+ "    public String tag2() { return \"" + body + "\"; }\n}\n").getBytes(StandardCharsets.UTF_8));
		compileSource("txcrit/fixture/Other");
	}

	private static String otherTag() {
		try {
			Class<?> other = Class.forName("txcrit.fixture.Other");
			Object instance = other.getDeclaredConstructor().newInstance();
			return String.valueOf(other.getMethod("tag2").invoke(instance));
		} catch (Throwable t) {
			return "<ERR " + t.getClass().getSimpleName() + ">";
		}
	}

	private static boolean awaitOtherTag(String expected) throws InterruptedException {
		long until = System.currentTimeMillis() + deadlineMs;
		while (System.currentTimeMillis() < until) {
			if (expected.equals(otherTag())) return true;
			Thread.sleep(100);
		}
		return false;
	}

	private static void write(String variant) throws Exception {
		Path src = classesDir.resolve("../src").resolve(INTERNAL_LITERAL + ".java").normalize();
		Files.createDirectories(src.getParent());
		Files.write(src, source(variant).getBytes(StandardCharsets.UTF_8));
	}

	private static String source(String variant) {
		String added = "@remold.annotation.RemoldReinit static int added = 7;";
		String body = "return \"v1\";";
		if ("v2".equals(variant)) {
			body = "return \"v2\";";
		} else if ("v3".equals(variant)) {
			// Deliberately keeps added = 7: changing an EXISTING field's initializer is not replayed by default,
			// so recovery must be proven by the body plus the committed baseline, not by that value.
			body = "return \"v3\";";
		} else if ("v8-verify".equals(variant)) {
			// Stage A has a provable effect (the new field) and stage C carries a body the JVM verifier must refuse:
			// the compiled {@code value()} bytes are patched from ireturn to areturn, which is a legal opcode but an
			// ill-typed return, so the JVM rejects the redefinition instead of installing the class.
			added = "@remold.annotation.RemoldReinit static int added = 42;\n"
				+ "    @remold.annotation.RemoldReinit static int extra = 7;";
			body = null;
		}
		StringBuilder sb = new StringBuilder();
		sb.append("package txcrit.fixture;\n");
		sb.append("public class Case {\n");
		sb.append("    int seed = 1;\n");
		if (!added.isEmpty()) sb.append("    ").append(added).append('\n');
		if (body != null) {
			sb.append("    @remold.annotation.OnReload\n");
			sb.append("    public String tag() { ").append(body).append(" }\n");
		}
		sb.append("    public int value() { return 7; }\n");
		sb.append("}\n");
		return sb.toString();
	}
}
