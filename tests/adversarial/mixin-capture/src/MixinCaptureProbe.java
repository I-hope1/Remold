import java.lang.instrument.ClassDefinition;
import java.lang.instrument.Instrumentation;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import mxat.TestMixinService;

import org.spongepowered.asm.launch.MixinBootstrap;
import org.spongepowered.asm.mixin.MixinEnvironment;
import org.spongepowered.asm.mixin.transformer.IMixinTransformer;
import org.spongepowered.asm.service.IMixinService;
import org.spongepowered.asm.service.MixinService;

/**
 * MX-INV-3 second batch: after one round is refused, does the <b>same</b> JVM and the <b>same</b> Mixin session still
 * apply a later, genuinely different candidate?
 *
 * <p>Everything runs through the production entry points: the candidate is handed to
 * {@code MixinHotSwap.handleIfMixin} (the capture entry the agent's bytecode bridge calls), the capture list and the
 * synthetic-class gate do their own work, and the resulting redefinition is what the target's behaviour shows. No fake
 * transformer, no hand-written injection, no restart, no session rebuild.</p>
 *
 * <p>The oracle is the host class' own trace, not the capture list: the target writes {@code enter}/{@code body}/
 * {@code exit} itself and the handler only appends a marker, so a marker in the trace can only come from code Mixin
 * really injected into the loaded class. The capture list, {@code BLOCKED} and the gate counters are read as
 * <b>auxiliary</b> evidence - they are the system under test and cannot be their own proof.</p>
 */
public final class MixinCaptureProbe {

	static final Map<String, String> MODES = new LinkedHashMap<>();
	static String MODE = "inv3b";
	static int checks;
	static int failures;
	static int notes;
	/** How many times this JVM booted the Mixin session; the same-session claim is only honest if this stays 1. */
	static int BOOT_COUNT;

	/** The id {@link AgentFreshness#REQUIRED_PRODUCTS} knows this carrier by. */
	static final String CARRIER_ID = "mixin-capture";
	static final String TARGET = "mxat.app.Target";
	static final String MIXIN = "mxat.mixin.TargetMixin";
	static final String CONFIG = "mxat.mixins.json";

	/** Redefinitions the JVM was actually asked to perform, recorded through a delegating proxy. */
	static final List<String> REDEFINED = Collections.synchronizedList(new ArrayList<>());

	static {
		MODES.put("legal-baseline", "green");
		MODES.put("reject-only", "green");
		MODES.put("reject-then-legal", "green");
		MODES.put("capture-lifecycle", "green");
	}

	public static void main(String[] args) throws Throwable {
		if (args.length >= 1 && "--diag-weave".equals(args[0])) {
			diagWeave(false);
			return;
		}
		if (args.length >= 1 && "--diag-dynamic".equals(args[0])) {
			diagDynamic();
			return;
		}
		if (args.length >= 1 && "--diag-capture-weave".equals(args[0])) {
			diagWeave(true);
			return;
		}
		if (args.length >= 1 && "--gate-only".equals(args[0])) {
			// Standalone freshness gate: judge the product this JVM really loaded and nothing else. Used by
			// gate-control.sh and by run.sh's pre-flight; not a row, so it is deliberately absent from MODES.
			MODE = args.length >= 2 ? args[1] : "gate";
			System.exit(gate());
			return;
		}
		if (args.length >= 1 && "--list-modes".equals(args[0])) {
			MODES.forEach((k, v) -> System.out.println("MODE " + k + " " + v));
			return;
		}
		MODE = args[0];
		if (!MODES.containsKey(MODE)) {
			out("VERDICT", "INCONCLUSIVE");
			System.exit(2);
		}
		out("declared", MODES.get(MODE));
		if (gate() != 0) {
			// The row would judge bytes nobody can name. Never run it, never report a verdict for it.
			out("VERDICT", "INCONCLUSIVE");
			System.exit(2);
		}
		String outcome;
		try {
			outcome = runRow();
		} catch (Throwable t) {
			note("row threw: " + describe(t));
			outcome = "INCONCLUSIVE";
		}
		out("checks", checks);
		out("failures", failures);
		out("VERDICT", outcome);
		boolean agrees = outcome.equalsIgnoreCase(MODES.get(MODE));
		out("verdictMatchesDeclaration", agrees);
		System.exit("INCONCLUSIVE".equals(outcome) ? 2 : (agrees ? 0 : 1));
	}

	/**
	 * AF-X01 freshness gate: the row must judge the product <b>this JVM actually loaded</b>, identified by the product
	 * itself (its {@code META-INF/remold-build-stamp}) - never by a source directory or an expected build path.
	 *
	 * <p>The judgement is {@link AgentFreshness}, the same library the AF-X01 carrier uses; this carrier only reuses it.
	 * This carrier drives the Mixin plugin, so it must judge <b>both</b> products it loads - the agent and the
	 * plugin - and {@code REQUIRED_PRODUCTS} says so ({@code mixin-capture -> agent,plugin-mixin}). A missing plugin
	 * therefore makes this carrier INCONCLUSIVE rather than green: the rows below exercise the plugin's bytes, and
	 * bytes nobody can name are not evidence.</p>
	 *
	 * <p>Three states, and only the first one may produce a row verdict:</p>
	 * <ul>
	 *   <li>{@code FRESH} - the loaded product names itself and its stamp agrees with this workspace;</li>
	 *   <li>{@code STALE} - the stamp disagrees: the product is not the output of these sources;</li>
	 *   <li>{@code INCONCLUSIVE} - no stamp, no locatable product, or several candidate products (ambiguous).</li>
	 * </ul>
	 *
	 * @return 0 fresh, 2 otherwise. There is deliberately no 1: a judgement about the artefacts is never a row verdict.
	 */
	static int gate() {
		Path workspace = AgentFreshness.detectWorkspaceRoot();
		AgentFreshness.Located located = AgentFreshness.locateProduct();
		AgentFreshness.Resolution plugin = AgentFreshness.resolvePluginOrigin();
		out("gate.carrier", CARRIER_ID);
		out("gate.required", String.join(",", AgentFreshness.requiredProducts(CARRIER_ID)));
		out("gate.via", located.via + "/" + plugin.via);
		out("gate.product", located.product == null ? "unknown" : located.product.toString());
		out("gate.plugin.origin", plugin.origin == null ? "unknown" : plugin.origin.toString());
		AgentFreshness.StampVerdict verdict;
		try {
			verdict = AgentFreshness.checkRequiredProducts(CARRIER_ID, workspace);
		} catch (Throwable t) {
			out("gate.verdict", "INCONCLUSIVE");
			out("gate.reason", "the products could not be judged: " + describe(t));
			return 2;
		}
		out("gate.verdict", verdict.verdict);
		out("gate.reason", verdict.reason);
		if (verdict.readings != null) {
			verdict.readings.forEach((k, v) -> out("gate.reading." + k, v));
		}
		// Which entry of the plugin product this JVM really read: a fact about the container, printed next to the
		// verdict rather than folded into it.
		if (plugin.origin != null) {
			AgentFreshness.StampVerdict pluginOnly = AgentFreshness.judgePlugin(workspace);
			out("gate.plugin.artifact.class.entry.sha256",
				pluginOnly.readings.getOrDefault("artifact.class.entry.sha256", "absent"));
		}
		return verdict.verdict.isFresh() ? 0 : 2;
	}

	/** Diagnostic: does the production re-weaver inject at all in this JVM (independent of the capture entry)? */
	static void diagWeave(boolean captureFirst) throws Throwable {
		boot();
		if (captureFirst) out("diag.capture", capture("a"));
		Class<?> target = Class.forName(TARGET, true, MixinCaptureProbe.class.getClassLoader());
		byte[] source = Files.readAllBytes(resources().resolve("mxat/app/Target.class"));
		byte[] woven = MixinReWeaverBridge.reweave(TARGET, source);
		out("diag.source.len", source.length);
		out("diag.woven.len", woven == null ? "null" : woven.length);
		out("diag.woven.changed", woven != null && !java.util.Arrays.equals(source, woven));
		out("diag.woven.hasHandler", woven != null
			&& new String(woven, java.nio.charset.StandardCharsets.ISO_8859_1).contains("handler@"));
		out("diag.trace.before", observe(target));
		if (woven != null && !java.util.Arrays.equals(source, woven)) {
			RemoldAgentBridge.instrumentation();
			java.lang.instrument.Instrumentation inst = RemoldAgentBridge.instrumentation();
			inst.redefineClasses(new ClassDefinition[]{new ClassDefinition(target, woven)});
			out("diag.trace.after", observe(target));
		}
		out("diag.redefinitions", redefinitions());
	}

	/** Diagnostic: run the production redefinition entry by hand and watch the behaviour. */
	static void diagDynamic() throws Throwable {
		boot();
		Class<?> target = Class.forName(TARGET, true, MixinCaptureProbe.class.getClassLoader());
		out("diag.trace.before", observe(target));
		byte[] source = Files.readAllBytes(resources().resolve("mxat/app/Target.class"));
		out("diag.source.hasHandler", new String(source, java.nio.charset.StandardCharsets.ISO_8859_1)
			.contains("handler@"));
		RemoldAgentBridge.instrumentation();
		Object ok = RemoldAgentBridge.redefineDynamic(target, source);
		out("diag.dynamic.ok", ok);
		out("diag.trace.after", observe(target));
		out("diag.redefinitions", redefinitions());
	}

	static final class MixinReWeaverBridge {

		static byte[] reweave(String dotName, byte[] source) {
			try {
				Class<?> cls = Class.forName("remold.mixin.MixinReWeaver");
				Method m = cls.getDeclaredMethod("reweave", String.class, byte[].class);
				m.setAccessible(true);
				return (byte[]) m.invoke(null, dotName, source);
			} catch (Throwable t) {
				note("reweave failed: " + describe(t));
				return null;
			}
		}
	}

	static String runRow() throws Throwable {
		if (!boot()) return "INCONCLUSIVE";
		out("pid", ProcessHandle.current().pid());
		String sessionBefore = sessionId();
		out("session.before", sessionBefore);
		out("session.before.service", serviceId());
		out("session.before.environment", environmentId());
		if ("capture-lifecycle".equals(MODE)) return captureLifecycle();
		Class<?> target = Class.forName(TARGET, true, MixinCaptureProbe.class.getClassLoader());
		out("trace.loaded", observe(target));

		// ---- group 1: a legal mixin capture in this session (proves the capture path itself works)
		String accepted = capture("mixin");
		out("capture.mixin.accepted", accepted);
		check("true".equals(accepted), "the mixin was handed to the production capture entry");
		out("session.afterCapture.service", serviceId());
		String baseTrace = awaitBehaviour(target, "handler@RETURN", 20000L);
		out("trace.legal", baseTrace);
		check(baseTrace.contains("handler@RETURN;"),
			"the captured mixin is woven into the loaded host (" + baseTrace + ")");
		if (!baseTrace.contains("handler@RETURN;")) return failures == 0 ? "GREEN" : "RED";

		// The batch-outside reader has to be loaded BEFORE the refused round: the reader scan enumerates loaded project
		// classes, and a class that is only on disk contributes nothing to "who still reads tag()".
		Class<?> outside = Class.forName("mxat.app.OutsideReader", true,
			MixinCaptureProbe.class.getClassLoader());
		out("reader.loaded", outside.getName());
		out("reader.codeSource", String.valueOf(outside.getProtectionDomain().getCodeSource()));
		out("reader.probeRead", String.valueOf(outside.getDeclaredConstructor().newInstance()));

		// ---- group 2: a host candidate the layout gate must refuse (a named class that removes a field)
		int beforeReject = redefinitions();
		// The baseline for "the same session" is taken here, not at row start: the first getService() resolution happens
		// during the first capture (measured - the service hash changes between session.before and afterCapture, and
		// then never again), so a pre-capture reading would compare the session with its own construction.
		String sessionSession = serviceId();
		out("session.baseline.service", sessionSession);
		Object refused = redefine("reject");
		out("reject.redefineDynamic", refused);
		out("reject.redefinitionsBefore", beforeReject);
		out("reject.redefinitionsAfter", redefinitions());
		// Which layer refused, and whether the refusal ever wrote the transactional-abort marker. `BLOCKED` is written
		// only by the synthetic-inner-class gate (`blockHost`, reached from `redefineSyntheticSafely` after its
		// `live != null` precondition); a layout-gate refusal is a different layer, so `blocked` stays false and the
		// per-round `clearBlocked` short-circuit in MixinHotSwap has nothing to clear. These two readings are what
		// separates "the mutation survived because the test is weak" from "the mutation is structurally unreachable".
		out("reject.blocked.target", blocked(TARGET));
		out("reject.blocked.reading", "MixinInnerClassHotSwap.isBlocked(" + TARGET + ")");
		out("reject.gateRejected", gateRejected());
		out("reject.gateRejected.reading", "MixinInnerClassHotSwap GATE_REJECTED (synthetic gate counter)");
		check("false".equals(String.valueOf(refused)), "the layout gate refused the candidate (redefineDynamic=false)");
		check(redefinitions() == beforeReject,
			"the refused round performed zero redefinitions (" + beforeReject + " -> " + redefinitions() + ")");
		out("session.afterReject.service", serviceId());
		String afterReject = observe(target);
		out("trace.afterReject", afterReject);
		check(afterReject.equals(baseTrace),
			"the host still runs the previous behaviour, nothing was half-applied (" + afterReject + ")");
		check(afterReject.contains("v1-tag"),
			"the removed method is still there and still returns its old value (" + afterReject + ")");

		// ---- group 3: a different, legal host candidate in the SAME session must apply
		int beforeRecovery = redefinitions();
		out("session.beforeRecovery.service", serviceId());
		Object recovered = redefine("c");
		out("recovery.redefineDynamic", recovered);
		String recoveredTrace = awaitBehaviour(target, "v3", 30000L);
		out("trace.recovered", recoveredTrace);
		check("true".equals(String.valueOf(recovered)), "the same session accepted the new candidate");
		check(recoveredTrace.contains("v3"), "the host really runs the new body (" + recoveredTrace + ")");
		out("recovery.redefinitionsBefore", beforeRecovery);
		out("recovery.redefinitionsAfter", redefinitions());
		// Exactly one, not "at least one": a queue that never drains or a batch appended twice still reaches
		// redefineClasses, and the host's return value alone cannot tell those apart from a correct round.
		check(redefinitions() - beforeRecovery == 1,
			"the recovery round performed exactly one redefine (" + beforeRecovery + " -> " + redefinitions() + ")");
		out("session.after", sessionId());
		out("session.after.service", serviceId());
		out("session.after.environment", environmentId());
		// The session owner must be the same object. The environment half is reported separately: Mixin hands out one
		// environment per phase, so comparing it here would fail on a phase transition that is not a rebuild.
		check(sessionSession.equals(serviceId()),
			"the Mixin service that refused is the one that recovered ("
				+ sessionSession + " -> " + serviceId() + ")");
		check(BOOT_COUNT == 1, "the session was booted exactly once in this JVM (bootCount=" + BOOT_COUNT + ")");
		check(count(recoveredTrace, "handler@") == 1,
			"the handler still runs exactly once per call (" + count(recoveredTrace, "handler@") + ")");

		out("redefinitions.total", redefinitions());
		out("pending.after", pending() + "/" + pendingInner());
		return failures == 0 ? "GREEN" : "RED";
	}

	/**
	 * The capture list's own lifecycle, which is reachable without any refusal: the same candidate twice (the second
	 * must not be re-applied), then a different candidate (it must be captured independently, not merged with or
	 * blocked by the previous round), and never more than one redefinition of the target per round.
	 */
	static String captureLifecycle() throws Throwable {
		Class<?> target = Class.forName(TARGET, true, MixinCaptureProbe.class.getClassLoader());
		String accepted = capture("mixin");
		check("true".equals(accepted), "the mixin was handed to the production capture entry");
		String first = awaitBehaviour(target, "handler@RETURN", 20000L);
		out("trace.first", first);
		check(first.contains("handler@RETURN;"), "the first capture applied (" + first + ")");

		// same bytes again: the product must not re-apply an identical candidate
		int beforeSame = redefinitions();
		String sameAccepted = capture("mixin");
		out("same.accepted", sameAccepted);
		awaitSettledQuiet(2000L);
		int afterSame = redefinitions();
		out("same.redefinitionsBefore", beforeSame);
		out("same.redefinitionsAfter", afterSame);
		check(afterSame == beforeSame,
			"capturing the identical candidate did not redefine the target again (" + beforeSame + " -> "
				+ afterSame + ")");

		// a different candidate must be captured on its own, not folded into a stale queue entry
		Files.copy(fixtures().resolve("mixin2").resolve("mxat/mixin/TargetMixin.class"),
			resources().resolve("mxat/mixin/TargetMixin.class"),
			java.nio.file.StandardCopyOption.REPLACE_EXISTING);
		int beforeNew = redefinitions();
		byte[] data = Files.readAllBytes(fixtures().resolve("mixin2").resolve("mxat/mixin/TargetMixin.class"));
		Object newAccepted = MixinHotSwapBridge.handleIfMixin(MIXIN, data);
		out("new.accepted", newAccepted);
		String second = awaitBehaviour(target, "handler@SECOND", 20000L);
		out("trace.second", second);
		check(second.contains("handler@SECOND;"), "the different candidate applied on its own (" + second + ")");
		int afterNew = redefinitions();
		out("new.redefinitionsBefore", beforeNew);
		out("new.redefinitionsAfter", afterNew);
		check(afterNew - beforeNew == 1,
			"one new candidate produced exactly one redefinition of the target (" + (afterNew - beforeNew) + ")");
		check(count(second, "handler@") == 1, "the handler runs exactly once per call (" + count(second, "handler@") + ")");
		out("pending.after", pending() + "/" + pendingInner());
		check(pending().isEmpty() && pendingInner().isEmpty(),
			"the capture list is drained after the rounds (" + pending() + pendingInner() + ")");
		return failures == 0 ? "GREEN" : "RED";
	}

	static void awaitSettledQuiet(long timeoutMs) throws Throwable {
		long deadline = System.nanoTime() + timeoutMs * 1_000_000L;
		while (System.nanoTime() < deadline) {
			if (pending().isEmpty() && pendingInner().isEmpty()) return;
			Thread.sleep(25L);
		}
	}

	/** Hand a host candidate to the production redefinition entry (this is the round the layout gate judges). */
	static Object redefine(String candidate) throws Throwable {
		byte[] bytes = Files.readAllBytes(fixtures().resolve(candidate).resolve("mxat/app/Target.class"));
		out("redefine." + candidate + ".bytes", bytes.length);
		RemoldAgentBridge.instrumentation();
		return RemoldAgentBridge.redefineDynamic(Class.forName(TARGET, true,
			MixinCaptureProbe.class.getClassLoader()), bytes);
	}

	// ------------------------------------------------------------------ production driving

	/** Boot Mixin with the carrier's host service and install Mixin's own transformer (no session rebuild later). */
	static boolean boot() {
		try {
			MixinBootstrap.init();
			IMixinService service = MixinService.getService();
			if (!(service instanceof TestMixinService)) {
				note("the live Mixin service is not the carrier's shim: " + service.getClass().getName());
				return false;
			}
			MixinEnvironment env = MixinEnvironment.getDefaultEnvironment();
			Object active = env.getActiveTransformer();
			IMixinTransformer transformer = active instanceof IMixinTransformer ? (IMixinTransformer) active : null;
			if (transformer == null) {
				Class<?> cls = Class.forName("org.spongepowered.asm.mixin.transformer.MixinTransformer");
				java.lang.reflect.Constructor<?> ctor = cls.getDeclaredConstructor();
				ctor.setAccessible(true);
				transformer = (IMixinTransformer) ctor.newInstance();
				env.setActiveTransformer(transformer);
			}
			MixinEnvironment.getCurrentEnvironment().addConfiguration(CONFIG);
			BOOT_COUNT++;
		out("session", sessionId());
		out("session.bootCount", BOOT_COUNT);
			Instrumentation inst = RemoldAgentBridge.instrumentation();
			out("instrumentation.real", inst != null);
			// In a real host the platform plugin (fabric/forge/arc) runs this lifecycle entry, which registers the
			// production re-weaving bridge; this carrier plays that part so the production path is the code under
			// test instead of a hand-rolled stand-in.
			out("plugin.bridgeRegistered", installMixinPlugin(inst));
			return true;
		} catch (Throwable t) {
			note("boot failed: " + describe(t));
			out("boot.failure", describe(t));
			return false;
		}
	}

	/** Run the mixin plugin's own init so the production re-weaving bridge is registered, as a platform would. */
	static boolean installMixinPlugin(Instrumentation inst) {
		try {
			Class<?> cls = Class.forName("remold.mixin.MixinHotswapPlugin");
			Object plugin = cls.getDeclaredConstructor().newInstance();
			cls.getMethod("onAgentInit", Instrumentation.class).invoke(plugin, inst);
			return true;
		} catch (Throwable t) {
			note("cannot install the mixin plugin: " + describe(t));
			return false;
		}
	}

	/** Hand a candidate to the production capture entry and report whether it was accepted as a mixin. */
	static String capture(String candidate) throws Throwable {
		Path dir = fixtures().resolve(candidate).resolve("mxat/mixin");
		// Every class of the candidate goes into the service's resource root: the mixin *and* its anonymous inner
		// class. Installing only the outer class was measured to fail - Mixin then reports "inner class bytecode is
		// unavailable for mxat.mixin.TargetMixin$1", and the round never becomes a candidate at all.
		List<Path> classes = new ArrayList<>();
		try (java.util.stream.Stream<Path> stream = Files.list(dir)) {
			stream.filter(f -> f.getFileName().toString().endsWith(".class")).forEach(classes::add);
		}
		Collections.sort(classes);
		for (Path file : classes) {
			Files.copy(file, resources().resolve("mxat/mixin").resolve(file.getFileName().toString()),
				java.nio.file.StandardCopyOption.REPLACE_EXISTING);
		}
		out("capture." + candidate + ".classes", classes.size());
		byte[] data = Files.readAllBytes(dir.resolve("TargetMixin.class"));
		Object accepted = MixinHotSwapBridge.handleIfMixin(MIXIN, data);
		return String.valueOf(accepted);
	}

	static String captureAndObserve(Class<?> target, String candidate, String marker) throws Throwable {
		String accepted = capture(candidate);
		out("capture." + candidate + ".accepted", accepted);
		check("true".equals(accepted), "candidate " + candidate + " was handed to the production capture entry");
		return awaitBehaviour(target, marker, 30000L);
	}

	/**
	 * Bounded wait for the behaviour change. The flush runs on the production worker thread, so the only honest signal
	 * is the target's own trace - never a fixed sleep and never the capture list.
	 */
	static String awaitBehaviour(Class<?> target, String marker, long timeoutMs) throws Throwable {
		long deadline = System.nanoTime() + timeoutMs * 1_000_000L;
		String last = "";
		while (System.nanoTime() < deadline) {
			last = observe(target);
			if (last.contains(marker)) return last;
			Thread.sleep(25L);
		}
		return last;
	}

	/** Give the worker a moment to finish a round that is expected to do nothing, then report. */
	static void awaitSettled() throws Throwable {
		long deadline = System.nanoTime() + 3_000_000_000L;
		while (System.nanoTime() < deadline) {
			if (pending().isEmpty() && pendingInner().isEmpty() && blocked(TARGET)) return;
			Thread.sleep(25L);
		}
	}

	static String observe(Class<?> target) throws Throwable {
		target.getMethod("reset").invoke(null);
		Object instance = target.getDeclaredConstructor().newInstance();
		Object value = target.getMethod("run").invoke(instance);
		// A direct call, not reflection: the reader scan looks for Methodref entries in loaded classes, so a
		// reflective lookup would leave no trace and the removal would look harmless (measured).
		String tag;
		try {
			tag = ((mxat.app.Target) instance).tag();
		} catch (Throwable t) {
			tag = "<method removed: " + t.getClass().getSimpleName() + ">";
		}
		return String.valueOf(value) + " | " + tag + " | "
			+ String.valueOf(target.getMethod("trace").invoke(null));
	}

	// ------------------------------------------------------------------ observation of the system under test

	static String sessionId() {
		try {
			Object service = MixinService.getService();
			Object env = MixinEnvironment.getCurrentEnvironment();
			return Integer.toHexString(System.identityHashCode(service)) + "/"
				+ Integer.toHexString(System.identityHashCode(env));
		} catch (Throwable t) {
			return "unavailable:" + t;
		}
	}

	/**
	 * The session owner on its own. Mixin hands out one service per JVM but one environment per phase, so a phase
	 * transition legitimately changes the second half of {@link #sessionId()} without any session being rebuilt -
	 * which is why the two halves are reported separately instead of being collapsed into one verdict.
	 */
	static String serviceId() {
		try {
			return Integer.toHexString(System.identityHashCode(MixinService.getService()));
		} catch (Throwable t) {
			return "unavailable:" + t;
		}
	}

	/** The current environment's own identity, plus its phase: a changed hash with a changed phase is not a rebuild. */
	static String environmentId() {
		try {
			Object env = MixinEnvironment.getCurrentEnvironment();
			return Integer.toHexString(System.identityHashCode(env)) + "@"
				+ (env == null ? "none" : MixinEnvironment.getCurrentEnvironment().getPhase());
		} catch (Throwable t) {
			return "unavailable:" + t;
		}
	}

	static int redefinitions() {
		synchronized (REDEFINED) {
			return REDEFINED.size();
		}
	}

	@SuppressWarnings("unchecked")
	static Set<String> pending() {
		return (Set<String>) MixinHotSwapBridge.field("PENDING");
	}

	@SuppressWarnings("unchecked")
	static Map<String, Set<String>> pendingInner() {
		return (Map<String, Set<String>>) MixinHotSwapBridge.field("PENDING_INNER");
	}

	static boolean blocked(String dotName) {
		return MixinInnerClassBridge.isBlocked(dotName);
	}

	static long gateRejected() {
		return MixinInnerClassBridge.counter("GATE_REJECTED");
	}

	// ------------------------------------------------------------------ plumbing

	static Path resources() {
		return Paths.get(System.getProperty("mxat.resources", ".")).toAbsolutePath();
	}

	static Path fixtures() {
		return Paths.get(System.getProperty("mxat.fixtures", "b/fx")).toAbsolutePath();
	}

	static int count(String haystack, String needle) {
		int n = 0;
		for (int i = haystack.indexOf(needle); i >= 0; i = haystack.indexOf(needle, i + needle.length())) n++;
		return n;
	}

	static void check(boolean ok, String message) {
		checks++;
		if (!ok) failures++;
		out("check." + checks, (ok ? "PASS: " : "FAIL: ") + message);
	}

	static void note(String message) {
		out("note." + (++notes), message);
	}

	static String describe(Throwable t) {
		StringBuilder sb = new StringBuilder(String.valueOf(t));
		for (Throwable c = t.getCause(); c != null; c = c.getCause()) sb.append(" <- ").append(c);
		return sb.toString();
	}

	static void out(String key, Object value) {
		System.out.println("OBS " + MODE + "." + key + " = " + value);
	}

	// ------------------------------------------------------------------ reflective bridges

	/**
	 * The product classes this carrier drives are public entry points; the two state accessors it observes are not, so
	 * they are read reflectively and reported as <b>auxiliary</b> evidence only. Nothing is written through them.
	 */
	static final class MixinHotSwapBridge {

		static Object handleIfMixin(String dotName, byte[] bytes) throws Throwable {
			Class<?> cls = Class.forName("remold.mixin.MixinHotSwap");
			return cls.getMethod("handleIfMixin", String.class, byte[].class).invoke(null, dotName, bytes);
		}

		static Object field(String name) {
			try {
				Class<?> cls = Class.forName("remold.mixin.MixinHotSwap");
				java.lang.reflect.Field f = cls.getDeclaredField(name);
				f.setAccessible(true);
				Object value = f.get(null);
				if (value instanceof Set) {
					synchronized (value) {
						return new java.util.LinkedHashSet<>((Set<?>) value);
					}
				}
				if (value instanceof Map) {
					synchronized (value) {
						return new LinkedHashMap<>((Map<?, ?>) value);
					}
				}
				return value;
			} catch (Throwable t) {
				return Collections.emptyMap();
			}
		}
	}

	static final class MixinInnerClassBridge {

		static boolean isBlocked(String dotName) {
			try {
				Class<?> cls = Class.forName("remold.mixin.MixinInnerClassHotSwap");
				Method m = cls.getDeclaredMethod("isBlocked", String.class);
				m.setAccessible(true);
				return Boolean.TRUE.equals(m.invoke(null, dotName));
			} catch (Throwable t) {
				return false;
			}
		}

		static long counter(String name) {
			try {
				Class<?> cls = Class.forName("remold.mixin.MixinInnerClassHotSwap");
				java.lang.reflect.Field f = cls.getDeclaredField(name);
				f.setAccessible(true);
				Object value = f.get(null);
				return value instanceof java.util.concurrent.atomic.AtomicInteger
					? ((java.util.concurrent.atomic.AtomicInteger) value).get() : -1L;
			} catch (Throwable t) {
				return -1L;
			}
		}
	}

	/** The real instrumentation, wrapped so the carrier can count what the JVM was actually asked to redefine. */
	static final class RemoldAgentBridge {

		static Instrumentation instrumentation() {
			try {
				Class<?> cls = Class.forName("remold.RemoldAgent");
				Instrumentation real = (Instrumentation) cls.getMethod("getInstrumentation").invoke(null);
				if (real == null) return null;
				if (Proxy.isProxyClass(real.getClass())) return real;
				Instrumentation proxy = (Instrumentation) Proxy.newProxyInstance(
					MixinCaptureProbe.class.getClassLoader(), new Class<?>[] {Instrumentation.class},
					new Recorder(real));
				cls.getMethod("swapInstrumentationForTest", Instrumentation.class).invoke(null, proxy);
				return proxy;
			} catch (Throwable t) {
				note("cannot wrap the instrumentation: " + describe(t));
				return null;
			}
		}

		static Object redefineDynamic(Class<?> target, byte[] bytes) {
		try {
			Class<?> cls = Class.forName("remold.RemoldAgent");
			return cls.getMethod("redefineDynamic", Class.class, byte[].class).invoke(null, target, bytes);
		} catch (Throwable t) {
			note("redefineDynamic failed: " + describe(t));
			return "error:" + describe(t);
		}
	}

	static final class Recorder implements InvocationHandler {

			private final Instrumentation delegate;

			Recorder(Instrumentation delegate) {
				this.delegate = delegate;
			}

			@Override
			public Object invoke(Object proxy, Method method, Object[] args) throws Throwable {
				if ("redefineClasses".equals(method.getName()) && args != null && args.length == 1
					&& args[0] instanceof ClassDefinition[]) {
					for (ClassDefinition definition : (ClassDefinition[]) args[0]) {
						REDEFINED.add(definition.getDefinitionClass().getName());
					}
				}
				try {
					return method.invoke(delegate, args);
				} catch (java.lang.reflect.InvocationTargetException e) {
					throw e.getCause();
				}
			}
		}
	}
}
