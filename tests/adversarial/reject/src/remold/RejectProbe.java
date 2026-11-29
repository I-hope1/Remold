package remold;

import remold.adversarial.RejectBytes;
import remold.adversarial.RejectVerdicts;
import remold.adversarial.RejectVerdicts.Observation;

import java.io.IOException;
import java.lang.instrument.ClassDefinition;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/**
 * T10 subprocess probe: feeds exactly <b>one</b> corpus entry to the real Remold redefine path and
 * reports the verdict as one machine-readable line.
 *
 * <p>The class lives in package {@code remold} on purpose: the probe is started with
 * {@code -Xbootclasspath/a:<probe classes>} so it is defined by the <b>bootstrap</b> loader — the same
 * loader {@code AgentBootstrap} uses for the agent JAR. Only then does the runtime package match and
 * the probe can call the production entry {@code RemoldAgent.applyRedefinitions(...)} directly
 * (package-private; the same call every real hotswap round goes through) instead of re-implementing a
 * "gate then redefine" pipeline of its own.</p>
 *
 * <p>One JVM per entry: a payload that slips past the entry gate can crash enhanced redefinition on
 * JBR ({@code EXCEPTION_ACCESS_VIOLATION}), so a shared JVM would collapse one defect into "no data".</p>
 *
 * <p>Verdicts are computed from three independent end-state signals — the real
 * {@code RedefineOutcome}, the victim class's business behaviour ({@code value()} / field state) and a
 * residue scan of the agent's own tables — never from "the call returned" alone.</p>
 */
public final class RejectProbe {

	private static final String VICTIM = "probe.victim.Victim";
	private static final String PEER = "probe.victim.Peer";
	private static final int VICTIM_FIELD_COUNTER = 99;

	/** One entry row from {@code manifest.tsv}. */
	private static final class CorpusEntry {
		String id;
		String category;
		String expect;
		String expectSource;
		String expectReason;
		String target;
		String payload;
		String verify;
		String members;
		int expectValue;
		String mutation;
		String sha256;
	}

	/** One {@code target:payloadId:apply|skip} member of a package-level (batch) entry. */
	private static final class MemberSpec {
		String target;
		String payloadId;
		boolean apply;
		String payloadFile;
		int expectValue;
		String sha256;

		String className() {
			return "peer".equals(target) ? PEER : VICTIM;
		}
	}

	/** Captures the agent's own warn/log stream so a rejection is observed, not inferred. */
	private static final class Recorder implements RemoldAgent.Logger {
		private final StringBuilder text = new StringBuilder();
		private final List<String> warns = new ArrayList<>();

		@Override public void log(String msg) { text.append(msg).append('\n'); }
		@Override public void info(String msg) { text.append(msg).append('\n'); }
		@Override public void warn(String msg) { warns.add(msg); text.append(msg).append('\n'); }
		@Override public void error(String msg) { text.append(msg).append('\n'); }
		@Override public void error(String msg, Throwable t) {
			text.append(msg).append('\n');
			if (t != null) text.append(t.getClass().getName()).append(": ").append(t.getMessage()).append('\n');
		}

		String text() { return text.toString(); }
	}

	public static void main(String[] args) throws Exception {
		Map<String, String> opts = parse(args);
		String corpusDir = opts.get("--corpus");
		String entryId = opts.get("--entry");
		String mode = opts.getOrDefault("--mode", "prod");
		long budgetMs = Long.parseLong(opts.getOrDefault("--budget", "5000"));
		if (corpusDir == null || entryId == null) {
			System.err.println("usage: RejectProbe --corpus <dir> --entry <id> [--mode prod|bypass] [--budget ms]");
			System.exit(2);
		}
		Path corpus = Paths.get(corpusDir);
		Map<String, CorpusEntry> entries = loadManifest(corpus.resolve("manifest.tsv"));
		CorpusEntry entry = entries.get(entryId);
		if (entry == null) {
			System.err.println("unknown corpus entry: " + entryId);
			System.exit(2);
		}
		int exit = "bypass".equals(mode) ? runBypass(corpus, entry) : runProduction(corpus, entries, entry, budgetMs);
		System.exit(exit);
	}

	// ------------------------------------------------------------------ bypass control (G group)

	/**
	 * Negative control: the same malformed bytes pushed straight into
	 * {@code Instrumentation.redefineClasses} — exactly what the entry gate exists to prevent. On an
	 * enhanced JBR this is expected to terminate the VM; the parent records that as
	 * {@code EXPECTED-CRASH-CONTROL}. "Survived" means the gate's protection cannot be attributed to
	 * the gate (the payload may simply be harmless), so the runner warns about it.
	 */
	private static int runBypass(Path corpus, CorpusEntry entry) throws Exception {
		Class<?> target = loadTarget(entry.target);
		byte[] payload = Files.readAllBytes(corpus.resolve(entry.payload));
		java.lang.instrument.Instrumentation instrumentation = RemoldAgent.getInstrumentation();
		if (instrumentation == null) {
			System.out.println("BYPASS no-instrumentation");
			return 4;
		}
		System.out.println("BYPASS before=" + readValue(target));
		try {
			instrumentation.redefineClasses(new ClassDefinition(target, payload));
			System.out.println("BYPASS survived-no-exception");
		} catch (Throwable t) {
			System.out.println("BYPASS threw " + t.getClass().getName() + ": " + oneLine(t.getMessage()));
		}
		System.out.println("BYPASS after=" + readValue(target));
		return 0;
	}

	// ------------------------------------------------------------------ production path

	private static int runProduction(Path corpus, Map<String, CorpusEntry> entries, CorpusEntry entry, long budgetMs)
		throws Exception {
		Recorder recorder = new Recorder();
		RemoldAgent.Logger previous = RemoldAgent.logger;
		Observation observation = new Observation();
		StringBuilder detail = new StringBuilder();
		List<MemberSpec> specs = memberSpecs(entry, entries);

		// ---- precondition: the victim really is at its v1 state before anything is fed.
		Set<String> targetNames = new LinkedHashSet<>();
		for (MemberSpec spec : specs) targetNames.add(spec.className());
		Map<String, Object> instances = new LinkedHashMap<>();
		Map<String, Integer> baseline = new LinkedHashMap<>();
		Map<String, String> memberShape = new LinkedHashMap<>();
		for (String name : targetNames) {
			Class<?> target = Class.forName(name, true, ClassLoader.getSystemClassLoader());
			Object instance = target.getDeclaredConstructor().newInstance();
			instances.put(name, instance);
			baseline.put(name, readValue(target, instance));
			memberShape.put(name, shape(target));
			if (baseline.get(name) != 1) {
				System.out.println("RESULT id=" + entry.id + " verdict=FAIL detail=precondition-baseline:"
					+ name + "=" + baseline.get(name));
				return 3;
			}
			if (name.equals(VICTIM)) {
				target.getField("counter").setInt(instance, VICTIM_FIELD_COUNTER);
			}
		}

		// ---- package manifest integrity: a payload that does not match its recorded digest is never
		// handed to the agent (the F05 "package digest mismatch" case).
		List<MemberSpec> fed = new ArrayList<>();
		String digestProblem = "";
		for (MemberSpec spec : specs) {
			byte[] bytes = Files.readAllBytes(corpus.resolve(spec.payloadFile));
			if (!RejectBytes.sha256Hex(bytes).equals(spec.sha256)) {
				digestProblem = spec.payloadId;
				continue;
			}
			fed.add(spec);
		}
		observation.digestMismatch = !digestProblem.isEmpty();

		List<ClassDefinition> definitions = new ArrayList<>();
		for (MemberSpec spec : fed) {
			Class<?> target = Class.forName(spec.className(), true, ClassLoader.getSystemClassLoader());
			byte[] bytes = Files.readAllBytes(corpus.resolve(spec.payloadFile));
			definitions.add(new ClassDefinition(target, bytes));
		}

		RemoldAgent.RoundSkips skips = new RemoldAgent.RoundSkips();
		long started = System.nanoTime();
		RemoldAgent.RedefineOutcome outcome;
		RemoldAgent.logger = recorder;
		try {
			outcome = RemoldAgent.applyRedefinitions(definitions,
				new ArrayList<RemoldAgent.AlignmentTransaction>(), skips);
		} catch (Throwable t) {
			System.out.println("RESULT id=" + entry.id + " verdict=FAIL detail=threw:"
				+ t.getClass().getName() + ":" + oneLine(t.getMessage()));
			return 3;
		} finally {
			RemoldAgent.logger = previous;
		}
		observation.elapsedMs = (System.nanoTime() - started) / 1_000_000L;
		// Snapshot BEFORE the retry: "the refused round must not claim a successful hotswap" is about the
		// refused round itself. The follow-up retry applies a valid payload and logs the line legitimately.
		String firstRound = recorder.text();
		// A package may legitimately land its *good* members in the same round, so the "no success line"
		// rule only applies when nothing was supposed to be applied.
		boolean hasAppliedMember = false;
		for (MemberSpec spec : specs) hasAppliedMember |= spec.apply;
		observation.refusedRoundClaimedSuccess = !hasAppliedMember && firstRound.contains("HotSwap successful");
		String log = firstRound;
		observation.logText = log;
		Set<String> successful = outcome == null ? Set.of() : new TreeSet<>(outcome.successful());
		observation.gateRejected = log.contains("[BYTECODE-GATE]");
		observation.jvmError = jvmErrorToken(log);
		observation.poisoned = log.contains("VM-POISONED") || log.contains("VM-REDEFINE-POISON");
		detail.append("successful=").append(successful);

		// ---- business end state: the old version must still answer and the member shape must not move.
		boolean oldValueKept = true;
		for (String name : targetNames) {
			Class<?> target = Class.forName(name, false, ClassLoader.getSystemClassLoader());
			if (!successful.contains(name)) {
				int value = readValue(target, instances.get(name));
				if (value != baseline.get(name)) {
					oldValueKept = false;
					detail.append(" old-broken:").append(name).append('=').append(value);
				}
			}
			if (!shape(target).equals(memberShape.get(name))) {
				oldValueKept = false;
				detail.append(" member-set-changed:").append(name);
			}
		}
		if (instances.containsKey(VICTIM)) {
			Class<?> victim = Class.forName(VICTIM, false, ClassLoader.getSystemClassLoader());
			if (victim.getField("counter").getInt(instances.get(VICTIM)) != VICTIM_FIELD_COUNTER) {
				oldValueKept = false;
				detail.append(" field-state-lost");
			}
		}
		observation.oldValueKept = oldValueKept;

		// ---- the refused member must not have landed; applied members must have landed with their value.
		boolean expectsAccept = "accept".equals(entry.expect) || "deterministic".equals(entry.expect)
			|| "containment".equals(entry.expect);
		for (MemberSpec spec : specs) {
			if (!spec.apply && successful.contains(spec.className())) {
				observation.targetApplied = true;
				detail.append(" refused-member-applied:").append(spec.className());
			}
		}
		if (expectsAccept) {
			String primary = primaryName(entry, specs);
			if (!instances.containsKey(primary)) primary = specs.get(0).className();
			observation.targetApplied = successful.contains(primary);
			if (!observation.targetApplied) detail.append(" primary-not-applied:").append(primary);
		}
		observation.companionsOk = companionsOk(specs, successful, instances, baseline, detail);

		// ---- no residue from the refused input.
		observation.residueFree = residueFree(specs, successful, corpus, detail) && tmpDirEmpty(detail);

		// ---- retry after rejection: a valid payload must still go in (no half state / poisoning).
		boolean jvmSource = "jvm".equals(entry.expectSource);
		observation.retryOk = expectsAccept || jvmSource || retryWithValidPayload(corpus, entries, instances, detail);
		observation.finalValue = primaryValue(entry, specs, instances);
		if ("accept".equals(entry.expect) || "containment".equals(entry.expect)) {
			observation.newValueOk = entry.expectValue >= 0
				&& String.valueOf(entry.expectValue).equals(observation.finalValue);
		} else if ("deterministic".equals(entry.expect)) {
			observation.newValueOk = true;
		}
		// Documented-gap entries assert the limitation instead of hiding it: the class still works, but the
		// malformed metadata makes the corresponding reflection call fail. Recorded as `gap=` evidence.
		if (entry.mutation != null && entry.mutation.startsWith("REPORT-GAP") && observation.targetApplied) {
			detail.append(" gap=").append(metadataBreak());
		}

		RejectVerdicts.Verdict verdict = RejectVerdicts.classify(entry.expect, entry.expectSource, entry.expectReason,
			observation, budgetMs);
		String explain = RejectVerdicts.explain(entry.expect, entry.expectSource, entry.expectReason, observation, budgetMs);
		System.out.println("RESULT id=" + entry.id
			+ " verdict=" + verdict
			+ " category=" + entry.category
			+ " expect=" + entry.expect + "/" + entry.expectSource
			+ " gate=" + observation.gateRejected
			+ " jvm=" + (observation.jvmError.isEmpty() ? "-" : observation.jvmError)
			+ " final=" + observation.finalValue
			+ " elapsedMs=" + observation.elapsedMs
			+ " digest=" + (observation.digestMismatch ? "mismatch" : "ok")
			+ " hotsuccess=" + (observation.refusedRoundClaimedSuccess ? "1" : "0")
			+ " detail=" + (explain.isEmpty() ? detail : explain));
		for (String warn : recorder.warns) {
			if (warn.contains("[BYTECODE-GATE]") || warn.contains("[HOTSWAP-SKIPPED]") || warn.contains("[HOTSWAP-SUMMARY]")) {
				System.out.println("WARN " + oneLine(warn));
			}
		}
		return verdict.ok() ? 0 : 3;
	}

	// ------------------------------------------------------------------ helpers

	private static List<MemberSpec> memberSpecs(CorpusEntry entry, Map<String, CorpusEntry> entries) {
		List<MemberSpec> specs = new ArrayList<>();
		if ("tampered".equals(entry.verify)) {
			// Ingest case: the bytes on disk are the tampered copy of a declared payload, so the member is
			// described by the member spec but resolved to the tampered file (and its recorded digest).
			MemberSpec spec = new MemberSpec();
			String raw = entry.members == null || entry.members.isEmpty() || "-".equals(entry.members)
				? "victim:" : entry.members;
			String[] parts = raw.split(",")[0].split(":");
			spec.target = parts[0];
			spec.payloadId = parts.length > 1 ? parts[1] : entry.id;
			spec.apply = false;
			spec.payloadFile = entry.payload;
			spec.expectValue = entry.expectValue;
			spec.sha256 = entry.sha256;
			specs.add(spec);
			return specs;
		}
		boolean batch = entry.members != null && !entry.members.isEmpty() && !"-".equals(entry.members);
		if (batch) {
			for (String raw : entry.members.split(",")) {
				String[] parts = raw.split(":");
				MemberSpec spec = new MemberSpec();
				spec.target = parts[0];
				spec.payloadId = parts[1];
				spec.apply = parts.length < 3 || "apply".equals(parts[2]);
				CorpusEntry payload = entries.get(spec.payloadId);
				if (payload == null) {
					throw new IllegalStateException("batch member references unknown payload: " + spec.payloadId);
				}
				spec.payloadFile = payload.payload;
				spec.expectValue = payload.expectValue;
				spec.sha256 = payload.sha256;
				specs.add(spec);
			}
		} else {
			MemberSpec spec = new MemberSpec();
			spec.target = entry.target;
			spec.payloadId = entry.id;
			spec.apply = !"reject".equals(entry.expect);
			spec.payloadFile = entry.payload;
			spec.expectValue = entry.expectValue;
			spec.sha256 = entry.sha256;
			specs.add(spec);
		}
		return specs;
	}

	private static Class<?> loadTarget(String target) throws ClassNotFoundException {
		return Class.forName("peer".equals(target) ? PEER : VICTIM, true, ClassLoader.getSystemClassLoader());
	}

	private static int readValue(Class<?> target) throws Exception {
		return readValue(target, target.getDeclaredConstructor().newInstance());
	}

	private static int readValue(Class<?> target, Object instance) throws Exception {
		return (Integer) target.getMethod("value").invoke(instance);
	}

	private static String shape(Class<?> target) {
		return target.getDeclaredFields().length + "/" + target.getDeclaredMethods().length;
	}

	private static String jvmErrorToken(String log) {
		for (String token : new String[] { "VerifyError", "ClassFormatError", "UnsupportedOperationException",
			"LinkageError", "ClassCircularityError", "NoClassDefFoundError", "IllegalAccessError",
			"BootstrapMethodError" }) {
			if (log.contains(token)) return token;
		}
		return "";
	}

	private static boolean companionsOk(List<MemberSpec> specs, Set<String> successful,
	                                    Map<String, Object> instances, Map<String, Integer> baseline,
	                                    StringBuilder detail) throws Exception {
		Map<String, Set<Integer>> appliedValues = new LinkedHashMap<>();
		Set<String> mustSkip = new LinkedHashSet<>();
		for (MemberSpec spec : specs) {
			if (spec.apply) {
				if (spec.expectValue >= 0) {
					appliedValues.computeIfAbsent(spec.className(), k -> new TreeSet<>()).add(spec.expectValue);
				}
			} else if (!hasAppliedMemberFor(specs, spec.className())) {
				// A class that also has an applied copy in the same package must end at that copy's value,
				// so "the refused copy left the class untouched" is not an assertion this batch can make.
				mustSkip.add(spec.className());
			}
		}
		boolean ok = true;
		for (Map.Entry<String, Set<Integer>> expectation : appliedValues.entrySet()) {
			Class<?> target = Class.forName(expectation.getKey(), false, ClassLoader.getSystemClassLoader());
			int value = readValue(target, instances.get(expectation.getKey()));
			if (!expectation.getValue().contains(value)) {
				ok = false;
				detail.append(" companion-value:").append(expectation.getKey()).append('=').append(value)
					.append(" want ").append(expectation.getValue());
			}
		}
		for (String name : mustSkip) {
			Class<?> target = Class.forName(name, false, ClassLoader.getSystemClassLoader());
			int value = readValue(target, instances.get(name));
			if (value != baseline.get(name)) {
				ok = false;
				detail.append(" skip-member-changed:").append(name).append('=').append(value);
			}
		}
		return ok;
	}

	private static boolean hasAppliedMemberFor(List<MemberSpec> specs, String className) {
		for (MemberSpec spec : specs) {
			if (spec.apply && spec.className().equals(className)) return true;
		}
		return false;
	}

	private static boolean residueFree(List<MemberSpec> specs, Set<String> successful, Path corpus, StringBuilder detail)
		throws IOException {
		boolean ok = true;
		for (MemberSpec spec : specs) {
			// Only a *refused* payload must leave no trace; a landed one is supposed to reach the baseline.
			if (spec.apply || successful.contains(spec.className())) continue;
			byte[] bytes = Files.readAllBytes(corpus.resolve(spec.payloadFile));
			String digest = RejectBytes.sha256Hex(bytes);
			String name = spec.className();
			byte[] cached = RemoldAgent.bytecodeCache.get(name);
			if (cached != null && digest.equals(RejectBytes.sha256Hex(cached))) {
				ok = false;
				detail.append(" cache-adopted-payload:").append(name);
			}
			for (String key : AnnotationTransformer.pendingAlignedClasses.keySet()) {
				if (key.contains(name)) {
					ok = false;
					detail.append(" pending-aligned:").append(name);
					break;
				}
			}
		}
		return ok;
	}

	private static boolean tmpDirEmpty(StringBuilder detail) throws IOException {
		String tmp = System.getProperty("java.io.tmpdir");
		if (tmp == null) return true;
		Path dir = Paths.get(tmp);
		if (!Files.isDirectory(dir)) return true;
		try (var stream = Files.list(dir)) {
			List<Path> left = new ArrayList<>();
			stream.forEach(left::add);
			if (!left.isEmpty()) {
				detail.append(" tmp-residue:").append(left.size());
				return false;
			}
		}
		return true;
	}

	private static boolean retryWithValidPayload(Path corpus, Map<String, CorpusEntry> entries,
	                                             Map<String, Object> instances, StringBuilder detail) throws Exception {
		boolean victimTouched = instances.containsKey(VICTIM);
		CorpusEntry chosen = entries.get(victimTouched ? "CTRL-valid-v2" : "PAY-peer-v2");
		Class<?> target = Class.forName(victimTouched ? VICTIM : PEER, true, ClassLoader.getSystemClassLoader());
		byte[] bytes = Files.readAllBytes(corpus.resolve(chosen.payload));
		RemoldAgent.RoundSkips skips = new RemoldAgent.RoundSkips();
		RemoldAgent.RedefineOutcome outcome = RemoldAgent.applyRedefinitions(
			List.of(new ClassDefinition(target, bytes)), new ArrayList<RemoldAgent.AlignmentTransaction>(), skips);
		boolean applied = outcome != null && outcome.successful().contains(target.getName());
		int value = readValue(target, instances.get(target.getName()));
		if (!applied || value != chosen.expectValue) {
			detail.append(" retry=").append(applied).append('/').append(value);
			return false;
		}
		detail.append(" retry=ok");
		return true;
	}

	/** Business value of the entry's primary target (the class under attack / the applied class). */
	private static String primaryValue(CorpusEntry entry, List<MemberSpec> specs, Map<String, Object> instances)
		throws Exception {
		String name = primaryName(entry, specs);
		Class<?> target = Class.forName(name, false, ClassLoader.getSystemClassLoader());
		return String.valueOf(readValue(target, instances.get(name)));
	}

	private static String primaryName(CorpusEntry entry, List<MemberSpec> specs) {
		String name = "peer".equals(entry.target) ? PEER : VICTIM;
		return name;
	}

	/** First reflection failure caused by tolerated malformed metadata, e.g. GenericSignatureFormatError. */
	private static String metadataBreak() {
		StringBuilder sb = new StringBuilder();
		try {
			Class<?> victim = Class.forName(VICTIM, false, ClassLoader.getSystemClassLoader());
			try {
				victim.getField("items").getGenericType();
				sb.append("signature-ok");
			} catch (Throwable t) {
				sb.append(t.getClass().getSimpleName());
			}
			sb.append('/');
			try {
				victim.getAnnotations();
				sb.append("annotations-ok");
			} catch (Throwable t) {
				sb.append(t.getClass().getSimpleName());
			}
		} catch (Throwable t) {
			sb.append("probe-failed:").append(t.getClass().getSimpleName());
		}
		return sb.toString();
	}

	private static String oneLine(String message) {
		if (message == null) return "-";
		return message.replace('\n', ' ').replace('\r', ' ').replace('\t', ' ');
	}

	private static Map<String, String> parse(String[] args) {
		Map<String, String> opts = new LinkedHashMap<>();
		for (int i = 0; i < args.length; i++) {
			if (args[i].startsWith("--")) {
				String key = args[i];
				String value = i + 1 < args.length && !args[i + 1].startsWith("--") ? args[++i] : "";
				opts.put(key, value);
			}
		}
		return opts;
	}

	/** Reads {@code manifest.tsv}; {@code manifest.json} is the reviewable twin validated by JUnit. */
	private static Map<String, CorpusEntry> loadManifest(Path tsv) throws IOException {
		List<String> lines = Files.readAllLines(tsv, StandardCharsets.UTF_8);
		Map<String, CorpusEntry> entries = new LinkedHashMap<>();
		if (lines.isEmpty()) return entries;
		Map<String, String> digests = loadDigests(tsv);
		for (int i = 1; i < lines.size(); i++) {
			String line = lines.get(i);
			if (line.isBlank()) continue;
			String[] c = line.split("\t", -1);
			CorpusEntry entry = new CorpusEntry();
			entry.id = c[0];
			entry.category = c[1];
			entry.expect = c[2];
			entry.expectSource = c[3];
			entry.expectReason = c[4];
			entry.target = c[5];
			entry.payload = c[6];
			entry.verify = c[7];
			entry.members = c[8];
			entry.expectValue = Integer.parseInt(c[9]);
			entry.mutation = c[10];
			entry.sha256 = digests.getOrDefault(entry.id, "-");
			entries.put(entry.id, entry);
		}
		return entries;
	}

	private static Map<String, String> loadDigests(Path tsv) throws IOException {
		Path json = tsv.resolveSibling("manifest.json");
		Map<String, String> digests = new LinkedHashMap<>();
		if (!Files.isRegularFile(json)) return digests;
		String text = Files.readString(json, StandardCharsets.UTF_8);
		int at = 0;
		while (true) {
			int idAt = text.indexOf("\"id\": \"", at);
			if (idAt < 0) break;
			int idStart = idAt + 7;
			int idEnd = text.indexOf('"', idStart);
			String id = text.substring(idStart, idEnd);
			int shaAt = text.indexOf("\"sha256\": \"", idEnd);
			if (shaAt < 0) break;
			int shaStart = shaAt + 11;
			int shaEnd = text.indexOf('"', shaStart);
			digests.put(id, text.substring(shaStart, shaEnd));
			at = shaEnd;
		}
		return digests;
	}
}
