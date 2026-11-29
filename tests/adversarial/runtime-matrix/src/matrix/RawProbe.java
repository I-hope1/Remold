package matrix;

import java.lang.instrument.ClassDefinition;
import java.lang.instrument.Instrumentation;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * T12 runtime matrix: one scenario per JVM, raw {@code Instrumentation.redefineClasses}, identical
 * sequence and identical business assertions on every runtime.
 *
 * <p>Why one JVM per scenario: a JVM-level redefine failure (or a structural rejection) is irreversible
 * inside the session, so two attempts on the same class cannot be independent. The shell runner starts
 * this probe once per (runtime, scenario) pair and aggregates the {@code ROW} lines into the matrix.</p>
 *
 * <p>Verdict semantics (kept identical across runtimes; a runtime difference is a <b>reading</b>, never a
 * changed assertion):</p>
 * <ul>
 *   <li>{@code applied} — {@code redefineClasses} returned; the documented post-redefine business facts
 *       must hold, otherwise the verdict becomes {@code corrupt} (silent data damage);</li>
 *   <li>{@code rejected} — the JVM refused with a {@code LinkageError}/{@code UnsupportedOperationException}
 *       style throwable; the <b>old</b> version must still serve the old business facts; the error type is
 *       recorded as a reading;</li>
 *   <li>{@code crash} — the JVM died (detected by the runner: no ROW line / hs_err / non-zero exit).</li>
 * </ul>
 *
 * <p>The probe prints a single {@code ROW runtime=<id> scenario=<name> verdict=... error=... facts=...}
 * line. It never turns "the runtime behaves differently" into a failure; only "the runtime claimed
 * success and the business state is wrong" is a failure.</p>
 */
public final class RawProbe {

	private static final String HOST = "probe.matrix.Host";
	private static final String USES = "probe.matrix.Uses";
	private static final String COLOR = "probe.matrix.Color";
	private static final String API = "probe.matrix.Api";
	private static final String IMPL = "probe.matrix.Impl";

	private final String runtime;
	private final String scenario;
	private final String suffix;
	private final Path fixtureDir;
	private final Map<String, String> facts = new LinkedHashMap<>();
	private String verdict;
	private String error = "-";
	private String note = "-";

	private RawProbe(String runtime, String scenario, String suffix, Path fixtureDir) {
		this.runtime = runtime;
		this.scenario = scenario;
		this.suffix = suffix;
		this.fixtureDir = fixtureDir;
	}

	public static void main(String[] args) {
		String runtime = argument(args, "--runtime", "unknown");
		String scenario = argument(args, "--scenario", "body");
		String suffix = argument(args, "--suffix", "");
		Path fixtures = Paths.get(argument(args, "--fixtures", "build/fixtures"));
		RawProbe probe = new RawProbe(runtime, scenario, suffix, fixtures);
		int exit = probe.run();
		System.exit(exit);
	}

	private static String argument(String[] args, String key, String fallback) {
		for (int i = 0; i + 1 < args.length; i++) {
			if (args[i].equals(key)) return args[i + 1];
		}
		return fallback;
	}

	// ------------------------------------------------------------------ scenario table

	private int run() {
		Instrumentation inst = RawAgent.instrumentation();
		if (inst == null) {
			emit("error-instrumentation-unavailable");
			return 3;
		}
		try {
			switch (scenario) {
				case "body": body(inst); break;
				case "add-field": addField(inst); break;
				case "field-type": fieldType(inst); break;
				case "del-method": deleteMethod(inst); break;
				case "del-field": deleteField(inst); break;
				case "static-field": staticField(inst); break;
				case "static-final": staticFinal(inst); break;
				case "enum-const": enumConstant(inst); break;
				case "superclass": superclass(inst); break;
				case "iface-method": interfaceMethod(inst); break;
				case "signature": signature(inst); break;
				case "lambda": lambda(inst); break;
				case "noop": noop(inst); break;
				case "major-future": majorFuture(inst); break;
				case "major-old": majorOld(inst); break;
				default:
					emit("unknown-scenario");
					return 3;
			}
		} catch (Throwable t) {
			verdict = "corrupt";
			error = t.getClass().getName();
			note = "probe harness error: " + t.getMessage();
		}
		emit(note);
		return "corrupt".equals(verdict) ? 3 : 0;
	}

	/** Body-only change: the one redefinition the JVMTI spec promises everywhere. */
	private void body(Instrumentation inst) throws Exception {
		Class<?> host = load(HOST);
		Object instance = host.getDeclaredConstructor().newInstance();
		redefine(inst, host, "v2body");
		if (applied()) {
			fact("value", call(host, instance, "value"));
			fact("label", call(host, instance, "label"));
			expectApplied("value", 2).expectApplied("label", "pos");
		} else {
			fact("value", call(host, instance, "value"));
			expectRejected("value", 1);
		}
	}

	private void addField(Instrumentation inst) throws Exception {
		Class<?> host = load(HOST);
		Object instance = host.getDeclaredConstructor().newInstance();
		redefine(inst, host, "v3addfield");
		if (applied()) {
			// No Remold InitFix on this path: the added slot on an existing instance is the type default.
			fact("added", callIfPresent(host, instance, "added"));
			fact("counter", call(host, instance, "counter"));
			expectApplied("added", 0).expectApplied("counter", 7);
			note = "jvm-level new field on old instance = type default (no initializer replay)";
		} else {
			fact("addedMethod", hasMethod(host, "added") ? "present" : "absent");
			fact("counter", call(host, instance, "counter"));
			expectRejected("addedMethod", "absent").expectRejected("counter", 7);
		}
	}

	private void fieldType(Instrumentation inst) throws Exception {
		Class<?> host = load(HOST);
		Object instance = host.getDeclaredConstructor().newInstance();
		redefine(inst, host, "v4fieldtype");
		if (applied()) {
			// Descriptor change is "delete + add" at the layout level: the surviving slot may be the old
			// int value migrated or the new long default, and both are legitimate readings.
			fact("counter", call(host, instance, "counter"));
			expectAppliedEither("counter", 7L, 0L);
			note = "descriptor change applied; counter=" + facts.get("counter") + " (0 = new slot default, 7 = migrated)";
		} else {
			fact("counter", call(host, instance, "counter"));
			expectRejected("counter", 7);
		}
	}

	private void deleteMethod(Instrumentation inst) throws Exception {
		Class<?> host = load(HOST);
		Object instance = host.getDeclaredConstructor().newInstance();
		Method counter = handleOf(host, "counter");
		redefine(inst, host, "v5delmethod");
		if (applied()) {
			fact("counterCall", invokeStatusOf(counter, instance));
			fact("value", call(host, instance, "value"));
			expectAppliedCallFailure("counterCall").expectApplied("value", 1);
			note = "deleted member; the pre-existing call site now reports " + facts.get("counterCall");
		} else {
			fact("counter", call(host, instance, "counter"));
			expectRejected("counter", 7);
		}
	}

	private void deleteField(Instrumentation inst) throws Exception {
		Class<?> host = load(HOST);
		Object instance = host.getDeclaredConstructor().newInstance();
		redefine(inst, host, "v6delfield");
		if (applied()) {
			fact("tagCall", callIfPresent(host, instance, "tag"));
			fact("value", call(host, instance, "value"));
			expectAppliedCallFailure("tagCall").expectApplied("value", 1);
			note = "deleted member; the call site now reports " + facts.get("tagCall");
		} else {
			fact("tag", call(host, instance, "tag"));
			expectRejected("tag", "v1");
		}
	}

	private void staticField(Instrumentation inst) throws Exception {
		Class<?> host = load(HOST);
		Object instance = host.getDeclaredConstructor().newInstance();
		redefine(inst, host, "v7staticfield");
		if (applied()) {
			// <clinit> is not re-run by a redefinition, so the added static keeps the type default.
			fact("addedHits", callIfPresent(host, instance, "addedHits"));
			expectApplied("addedHits", 0);
			note = "added static field on old class = type default (<clinit> not re-run)";
		} else {
			fact("addedHitsMethod", hasMethod(host, "addedHits") ? "present" : "absent");
			expectRejected("addedHitsMethod", "absent");
		}
	}

	private void staticFinal(Instrumentation inst) throws Exception {
		Class<?> host = load(HOST);
		Object instance = host.getDeclaredConstructor().newInstance();
		Class<?> uses = load(USES);
		Object usesInstance = uses.getDeclaredConstructor().newInstance();
		fact("usesBefore", call(uses, usesInstance, "limit"));
		redefine(inst, host, "v8staticfinal");
		if (applied()) {
			fact("limit", call(host, instance, "limit"));
			// The constant was inlined into Uses at compile time: the pre-existing caller keeps 10 even
			// though the redefined class now computes 20. Recorded, not judged.
			fact("usesAfter", call(uses, usesInstance, "limit"));
			expectApplied("limit", 20).expectApplied("usesBefore", 10).expectAppliedEither("usesAfter", 10L, 20L);
			note = "constant change applied; already-inlined caller usesAfter=" + facts.get("usesAfter");
		} else {
			fact("limit", call(host, instance, "limit"));
			expectRejected("limit", 10);
		}
	}

	private void enumConstant(Instrumentation inst) throws Exception {
		Class<?> color = loadFixture(COLOR);
		Object[] before = (Object[]) color.getMethod("values").invoke(null);
		fact("valuesBefore", before.length);
		redefine(inst, color, "enumv2");
		if (applied()) {
			Object[] after = (Object[]) color.getMethod("values").invoke(null);
			fact("valuesAfter", after.length);
			fact("valueOfGreen", valueOfStatus(color, "GREEN"));
			// <clinit> does not re-run: $VALUES keeps the old two constants even when the new constant exists.
			expectApplied("valuesBefore", 2).expectApplied("valuesAfter", 2);
		} else {
			Object[] after = (Object[]) color.getMethod("values").invoke(null);
			fact("valuesAfter", after.length);
			expectRejected("valuesAfter", 2);
		}
	}

	private void superclass(Instrumentation inst) throws Exception {
		Class<?> host = load(HOST);
		Object instance = host.getDeclaredConstructor().newInstance();
		fact("baseBefore", call(host, instance, "base"));
		redefine(inst, host, "v9super");
		if (applied()) {
			fact("baseAfter", call(host, instance, "base"));
			fact("value", call(host, instance, "value"));
			expectApplied("value", 1).expectAppliedEither("baseAfter", 1L, 2L);
			note = "superclass change applied; baseAfter=" + facts.get("baseAfter") + " (2 = new parent observed)";
		} else {
			fact("baseAfter", call(host, instance, "base"));
			expectRejected("baseAfter", 1);
		}
	}

	private void interfaceMethod(Instrumentation inst) throws Exception {
		Class<?> api = loadFixture(API);
		Class<?> implClass = loadFixture(IMPL);
		Object impl = implClass.getDeclaredConstructor().newInstance();
		redefine(inst, api, "apiv2");
		Method extra = null;
		try {
			extra = api.getMethod("extra");
		} catch (Throwable ignored) {
			// method still absent
		}
		if (extra == null) {
			fact("extra", "absent");
			expectApplied("extra", "absent");
		} else {
			fact("extra", invokeStatus(extra, impl));
			expectApplied("extra", "AbstractMethodError");
		}
		fact("value", call(implClass, impl, "value"));
		if (applied()) expectApplied("value", 1); else expectRejected("value", 1);
	}

	private void signature(Instrumentation inst) throws Exception {
		Class<?> host = load(HOST);
		Object instance = host.getDeclaredConstructor().newInstance();
		redefine(inst, host, "v10signature");
		if (applied()) {
			fact("itemCount", callIfPresent(host, instance, "itemCount"));
			// The added field's initializer never ran on this instance, so the accessor may NPE; 0 is
			// only possible if the JVM re-ran the initializer. Both are readings, a wrong value is not.
			expectAppliedEither("itemCount", 0L, "NullPointerException");
			note = "added generic field on an old instance; accessor reports " + facts.get("itemCount");
		} else {
			fact("itemCountMethod", hasMethod(host, "itemCount") ? "present" : "absent");
			expectRejected("itemCountMethod", "absent");
		}
	}

	private void lambda(Instrumentation inst) throws Exception {
		Class<?> host = load(HOST);
		Object instance = host.getDeclaredConstructor().newInstance();
		redefine(inst, host, "v11lambda");
		if (applied()) {
			Method task = host.getMethod("task");
			Runnable runnable = (Runnable) task.invoke(instance);
			int hitsBefore = staticInt(host, "hits");
			runnable.run();
			int hitsAfter = staticInt(host, "hits");
			fact("hitsDelta", hitsAfter - hitsBefore);
			// 2 = the redefined lambda body ran; 1 = the old call site kept the old body.
			expectAppliedEither("hitsDelta", 1L, 2L);
			note = "lambda body change delivered delta=" + facts.get("hitsDelta") + " (2 = new body, 1 = old body)";
		} else {
			fact("value", call(host, instance, "value"));
			expectRejected("value", 1);
		}
	}

	private void noop(Instrumentation inst) throws Exception {
		Class<?> host = load(HOST);
		Object instance = host.getDeclaredConstructor().newInstance();
		byte[] bytes = Files.readAllBytes(fixtureDir.resolve("v1/probe/matrix/Host.class"));
		try {
			inst.redefineClasses(new ClassDefinition(host, bytes));
			verdict = "applied";
		} catch (Throwable t) {
			verdict = "rejected";
			error = t.getClass().getSimpleName();
		}
		fact("value", call(host, instance, "value"));
		fact("counter", call(host, instance, "counter"));
		expectApplied("value", 1).expectApplied("counter", 7);
		expectRejected("value", 1).expectRejected("counter", 7);
	}

	/** Future class-file major version: must be refused (no JVM may load bytes newer than itself). */
	private void majorFuture(Instrumentation inst) throws Exception {
		majorScenario(inst, 70);
	}

	/** Legacy major version 45: accepted by every JVM in the matrix (lower bound of the modern range). */
	private void majorOld(Instrumentation inst) throws Exception {
		majorScenario(inst, 45);
	}

	private void majorScenario(Instrumentation inst, int major) throws Exception {
		Class<?> host = load(HOST);
		Object instance = host.getDeclaredConstructor().newInstance();
		byte[] bytes = Files.readAllBytes(fixtureDir.resolve("v1/probe/matrix/Host.class"));
		bytes[6] = (byte) (major >>> 8);
		bytes[7] = (byte) major;
		try {
			inst.redefineClasses(new ClassDefinition(host, bytes));
			verdict = "applied";
		} catch (Throwable t) {
			verdict = "rejected";
			error = t.getClass().getSimpleName();
		}
		fact("major", major);
		fact("value", call(host, instance, "value"));
		fact("counter", call(host, instance, "counter"));
		expectApplied("value", 1).expectApplied("counter", 7);
		expectRejected("value", 1).expectRejected("counter", 7);
	}

	// ------------------------------------------------------------------ assertion helpers

	private boolean applied() {
		return "applied".equals(verdict);
	}

	private void redefine(Instrumentation inst, Class<?> target, String variant) throws Exception {
		byte[] bytes = Files.readAllBytes(fixtureDir.resolve(variant + "/probe/matrix/" + simpleName(target) + ".class"));
		try {
			inst.redefineClasses(new ClassDefinition(target, bytes));
			verdict = "applied";
		} catch (Throwable t) {
			verdict = "rejected";
			error = t.getClass().getSimpleName();
		}
	}

	/**
	 * Applies one assertion for the current verdict branch. A fact that should not hold makes the verdict
	 * {@code corrupt}: the runtime claimed one thing and the business state says another.
	 */
	private RawProbe expectApplied(String key, Object expected) {
		return checkVerdict("applied", key, expected);
	}

	private RawProbe expectRejected(String key, Object expected) {
		return checkVerdict("rejected", key, expected);
	}

	/**
	 * The call must not produce a value any more. Which failure it produces (NoSuchMethodError, a stale
	 * handle NPE, ...) is exactly the kind of per-runtime difference this matrix records.
	 */
	private RawProbe expectAppliedCallFailure(String key) {
		if (!"applied".equals(verdict)) return this;
		String actual = facts.get(key);
		if (actual == null || actual.matches("-?[0-9]+(\\.[0-9]+)?")) {
			corrupt("applied", key, actual, "a call failure (NoSuchMethodError / AbstractMethodError / NPE / absent)");
		}
		return this;
	}

	private RawProbe expectAppliedEither(String key, Object first, Object second) {
		if (!"applied".equals(verdict)) return this;
		String actual = facts.get(key);
		if (String.valueOf(first).equals(actual) || String.valueOf(second).equals(actual)) return this;
		corrupt("applied", key, actual, first + "|" + second);
		return this;
	}

	private RawProbe checkVerdict(String branch, String key, Object expected) {
		if (!branch.equals(verdict)) return this;
		String actual = facts.get(key);
		if (String.valueOf(expected).equals(actual)) return this;
		corrupt(branch, key, actual, String.valueOf(expected));
		return this;
	}

	private void corrupt(String branch, String key, String actual, String expected) {
		verdict = "corrupt";
		note = branch + " but " + key + "=" + actual + " (expected " + expected + ")";
	}

	private void fact(String key, Object value) {
		facts.put(key, String.valueOf(value));
	}

	// ------------------------------------------------------------------ business accessors

	private static Class<?> load(String name) throws Exception {
		return Class.forName(name, true, ClassLoader.getSystemClassLoader());
	}

	/** Loads a fixture that the runner puts on the classpath only for its own scenario. */
	private Class<?> loadFixture(String name) throws Exception {
		return load(name);
	}

	/** Calls only when the member still exists; a deleted member is a business fact, not a harness error. */
	private static String callIfPresent(Class<?> type, Object instance, String method) {
		Method handle;
		try {
			handle = type.getMethod(method);
		} catch (NoSuchMethodException e) {
			return "absent";
		}
		return invokeStatus(handle, instance);
	}

	/** Resolves a member once (before any redefine) so a later deletion is observable through that handle. */
	private static Method handleOf(Class<?> type, String method) {
		try {
			return type.getMethod(method);
		} catch (NoSuchMethodException e) {
			return null;
		}
	}

	private static String invokeStatusOf(Method handle, Object instance) {
		return handle == null ? "absent" : invokeStatus(handle, instance);
	}

	private static Object call(Class<?> type, Object instance, String method) {
		try {
			return type.getMethod(method).invoke(instance);
		} catch (Throwable t) {
			return statusOf(t);
		}
	}

	private static String invokeStatus(Method method, Object instance) {
		try {
			return String.valueOf(method.invoke(instance));
		} catch (Throwable t) {
			return statusOf(t);
		}
	}

	/** Business-observable failure of a call: NoSuchMethodError / AbstractMethodError / other type name. */
	private static String statusOf(Throwable t) {
		Throwable cause = t;
		while (cause.getCause() != null && cause.getCause() != cause) cause = cause.getCause();
		String simple = cause.getClass().getSimpleName();
		if (cause instanceof NoSuchMethodError) return "NoSuchMethodError";
		if (cause instanceof AbstractMethodError) return "AbstractMethodError";
		if (cause instanceof IllegalAccessError) return "IllegalAccessError";
		if (cause instanceof LinkageError) return "LinkageError:" + simple;
		return simple;
	}

	private static boolean hasMethod(Class<?> type, String name) {
		try {
			type.getMethod(name);
			return true;
		} catch (NoSuchMethodException e) {
			return false;
		}
	}

	private static int staticInt(Class<?> type, String field) throws Exception {
		return type.getField(field).getInt(null);
	}

	private static String valueOfStatus(Class<?> enumType, String name) {
		try {
			Object found = enumType.getMethod("valueOf", String.class).invoke(null, name);
			return String.valueOf(found);
		} catch (Throwable t) {
			return statusOf(t);
		}
	}

	private static String simpleName(Class<?> type) {
		String name = type.getName();
		return name.substring(name.lastIndexOf('.') + 1);
	}

	// ------------------------------------------------------------------ output

	private void emit(String noteText) {
		StringBuilder line = new StringBuilder();
		line.append("ROW runtime=").append(runtime)
			.append(" scenario=").append(scenario).append(suffix)
			.append(" verdict=").append(verdict == null ? "unknown" : verdict)
			.append(" error=").append(error)
			.append(" facts=").append(joinFacts())
			.append(" note=").append(noteText);
		System.out.println(line);
	}

	private String joinFacts() {
		List<String> parts = new ArrayList<>();
		for (Map.Entry<String, String> entry : facts.entrySet()) {
			parts.add(entry.getKey() + ":" + entry.getValue());
		}
		return parts.isEmpty() ? "-" : String.join(",", parts);
	}
}
