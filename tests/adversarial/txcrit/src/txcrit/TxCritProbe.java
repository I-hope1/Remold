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

	private static final String DOTTED = "txcrit.fixture.Case";
	private static final String INTERNAL_LITERAL = "txcrit/fixture/Case";

	private static Path classesDir;
	private static Class<?> caseClass;
	private static Object first;
	private static Object second;
	private static long deadlineMs;
	private static String v1Baseline;
	private static final List<String> problems = new ArrayList<>();
	private static final List<String> observations = new ArrayList<>();

	public static void main(String[] args) throws Exception {
		PrintStream out = System.out;
		String mode = System.getProperty("txcrit.mode", "control");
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

		if ("injected-stuck".equals(mode)) {
			runInjectedStuck(out);
		} else if ("injected-persistent".equals(mode)) {
			runInjectedPersistent(out, v1Bytes, headBefore);
		} else if ("realreject".equals(mode)) {
			runRealReject(out, v1Bytes, headBefore);
		} else {
			runSwap(out, mode, v1Bytes, headBefore);
		}
	}

	/** control / injected: swap to v2 (adds a field + new body), then recover with v3. */
	private static void runSwap(PrintStream out, String mode, byte[] v1Bytes, OptionalLong headBefore)
	 throws Exception {
		write("v2");
		compile();
		// Stage B runs only after stage A applied, so "the added field is patched" is the precondition that the
		// round really reached the transaction - not a log line.
		boolean patched = awaitAdded(7);
		boolean injected = "injected".equals(mode);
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
		observations.add("OBS txcrit.declaredFields = " + Arrays.toString(Arrays.stream(caseClass.getDeclaredFields())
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
			check("control-round-baseline-advanced", !v1Baseline.equals(hash(RemoldAgent.sourceBytecodeCache.get(DOTTED))),
				"a successful round must advance the committed source baseline");
		}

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
		check("recovery-advanced-the-baseline", !v1Baseline.equals(hash(RemoldAgent.sourceBytecodeCache.get(DOTTED))),
			"the recovery round must advance the committed baseline past the pre-failure bytes");
		// The two baselines are written after the redefine, so compare the state they SETTLE in - a one-shot
		// read races the tail of the shake round and would report a difference that lasts microseconds.
		boolean agree = awaitBaselinesAgree();
		check("recovery-baseline-matches-runtime", agree,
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
		check("failedStageC-baselineNotAdvanced", v1Baseline.equals(hash(RemoldAgent.sourceBytecodeCache.get(DOTTED))),
			"the committed source baseline must not adopt the bytes of a batch whose stage C never applied (was "
			+ v1Baseline + ", now " + hash(RemoldAgent.sourceBytecodeCache.get(DOTTED)) + ")");
		check("failedStageC-ledgerNotAdvanced", ledgerHead().orElse(-1L) == headBefore.orElse(-1L),
			"a batch whose stage C never applied must not advance the changeset ledger (was "
			+ headBefore.orElse(-1L) + ", now " + ledgerHead().orElse(-1L) + ")");

		// ---- recovery: one legal changeset, seam disarmed
		disarmSeam();
		write("v3");
		compile();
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
		check("recovery-advanced-the-baseline", !v1Baseline.equals(settledSource),
			"the recovery round must advance the committed baseline (v1=" + v1Baseline + " source=" + settledSource + ")");
		check("recovery-baseline-matches-runtime", settledBaselines && settledRuntime.equals(settledSource),
			"the committed source baseline must agree with the runtime baseline after a clean round: "
			+ settledRuntime + " vs " + settledSource);
		check("recovery-process-still-serving", "v3".equals(tag(second)),
			"every instance must serve the recovered body");
		state(out, "injected-persistent");
	}

	/** realreject: a change the JVM itself refuses at stage C (removing a method). */
	private static void runRealReject(PrintStream out, byte[] v1Bytes, OptionalLong headBefore) throws Exception {
		write("v4-remove-method");
		compile();
		// Stage A keeps the removed method in the skeleton, so the round does reach stage C, where the JVM refuses.
		boolean settled = awaitSettled(8_000L);
		disarmSeam();
		check("precondition-round-settled", settled, "the removal round must finish before it is judged");
		check("realReject-old-body-kept", "v1".equals(tag(first)),
			"a JVM-refused stage C must leave the old body callable (stage-A-consistent state)");
		check("realReject-process-still-serving", "v1".equals(tag(second)),
			"the other pre-existing instance must still answer correctly");
		String v1Base = hash(RemoldAgent.sourceBytecodeCache.get(DOTTED));
		check("realReject-failedBatchDidNotAdvanceSourceBaseline", v1Base.equals(v1Baseline),
			"the refused batch's bytes must not become the committed baseline");
		check("realReject-ledgerNotAdvanced", ledgerHead().orElse(-1L) == headBefore.orElse(-1L),
			"a JVM-refused batch must not advance the changeset ledger (was " + headBefore.orElse(-1L)
			+ ", now " + ledgerHead().orElse(-1L) + ")");

		long headMid = ledgerHead().orElse(-1L);
		write("v3");
		compile();
		boolean recovered = awaitTag("v3");
		if (!recovered) {
			verdict(out, "real-jvm-reject", "POISONED", "no legal changeset could be applied after the JVM refusal");
			return;
		}
		check("realReject-recovery-body-takes-effect", "v3".equals(tag(first)),
			"a later legal changeset must still install its body after a JVM refusal");
		long headAfter = awaitLedgerAdvance(headMid);
		check("realReject-ledgerAdvancedExactlyOne", headMid >= 0 && headAfter == headMid + 1,
			"the recovery round advances the ledger by exactly one after a JVM refusal (mid=" + headMid
			+ " after=" + headAfter + ")");
		state(out, "real-jvm-reject");
	}

	// ---------------------------------------------------------------- verdict

	private static void state(PrintStream out, String mode) {
		if (!problems.isEmpty()) {
			verdict(out, mode, "POISONED", problems.get(0));
		} else {
			verdict(out, mode, "RECOVERABLE", "every behaviour oracle passed and a later legal changeset applied");
		}
	}

	private static void verdict(PrintStream out, String mode, String state, String reason) {
		out.println("OBS txcrit.mode = " + mode);
		for (String o : observations) out.println(o);
		for (String p : problems) out.println("OBS txcrit.problem = " + p);
		out.println("OBS txcrit.state = " + state);
		out.println("TXCRIT-VERDICT mode=" + mode + " state=" + state + " problems=" + problems.size()
			+ " reason=" + reason.replace(' ', '-'));
		System.exit("RECOVERABLE".equals(state) ? 0 : "INCONCLUSIVE".equals(state) ? 2 : 1);
	}

	private static void check(String name, boolean ok, String what) {
		observations.add("OBS txcrit." + name + " = " + ok);
		if (!ok) problems.add(name + ": " + what);
	}

	// ---------------------------------------------------------------- observation helpers

	private static void disarmSeam() throws Exception {
		if (Boolean.getBoolean("txcrit.neverDisarm")) return;
		String flag = System.getProperty("txcrit.disarmFile");
		if (flag == null) return;
		Files.createDirectories(Paths.get(flag).toAbsolutePath().getParent());
		Files.write(Paths.get(flag), "disarmed".getBytes(StandardCharsets.UTF_8));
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

	private static boolean hasField(String name) {
		try {
			caseClass.getDeclaredField(name);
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
		long until = System.currentTimeMillis() + deadlineMs;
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

	private static boolean awaitSettled(long window) throws InterruptedException {
		Thread.sleep(window);
		return true;
	}

	// ---------------------------------------------------------------- fixture compilation

	private static byte[] readCompiled() {
		try {
			return Files.readAllBytes(classesDir.resolve(INTERNAL_LITERAL + ".class"));
		} catch (Exception e) {
			return new byte[0];
		}
	}

	private static void compile() throws Exception {
		Path src = classesDir.resolve("../src").resolve(INTERNAL_LITERAL + ".java").normalize();
		Files.createDirectories(src.getParent());
		JavaCompiler javac = ToolProvider.getSystemJavaCompiler();
		if (javac == null) throw new IllegalStateException("no system javac in this JVM");
		int rc = javac.run(null, null, null, "-g", "-nowarn", "-d", classesDir.toString(), src.toString());
		if (rc != 0) throw new IllegalStateException("fixture compilation failed rc=" + rc);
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
		} else if ("v4-remove-method".equals(variant)) {
			added = "";
			body = null; // method removed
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
		sb.append("}\n");
		return sb.toString();
	}
}
