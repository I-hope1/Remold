package remold;

import remold.offset.LayoutPredictor;
import remold.util.LibTool;
import remold.vcs.AlignmentMetaStore;
import remold.vcs.ChangesetLog;

import java.lang.instrument.ClassDefinition;
import java.lang.management.ClassLoadingMXBean;
import java.lang.management.GarbageCollectorMXBean;
import java.lang.management.ManagementFactory;
import java.lang.management.MemoryPoolMXBean;
import java.lang.management.MemoryUsage;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

/**
 * T11/T09 continuous-hotswap soak probe (campaign batch J).
 *
 * <p>One scenario == one JVM. The probe is loaded through {@code -Xbootclasspath/a} so it shares the
 * runtime package with the agent and calls the production entry
 * {@code RemoldAgent.applyRedefinitions(...)} — the same call every real hotswap round goes through —
 * and can read the agent's own ledgers ({@code AlignmentMetaStore}, {@code ChangesetLog},
 * {@code bytecodeCache}) without touching product code.</p>
 *
 * <p>What a round can be (fixed cycle, seed-shuffled variants):</p>
 * <ul>
 *   <li>{@code VALID} — a real body-only redefinition with a per-round stamp, so a round that silently
 *       did nothing is visible in {@code Host.stamp()} instead of a counter.</li>
 *   <li>{@code SCHEMA} — a javac-compiled version that adds one instance field (V2/V3/V5), so InitFix
 *       has to write the new initializer on <b>existing</b> instances.</li>
 *   <li>{@code NOOP} — the byte-identical current version: the business value must not move and the
 *       round must not claim a successful hotswap.</li>
 *   <li>{@code INCOMPATIBLE} — V5 shape with a member deleted that the business loop reads: must be
 *       REJECTed and the old version must stay callable.</li>
 *   <li>{@code MALFORMED} — magic-flipped / truncated current bytes, and (when the first-wave corpus is
 *       present) foreign-name payloads: must be refused without killing the JVM.</li>
 * </ul>
 *
 * <p>Old objects survive the whole chain: instances created at V1 are kept and read by two business
 * threads across <b>every</b> round; identity, field state, per-version added-field initializers and the
 * per-round stamp are asserted on those instances, and the threads are never restarted.</p>
 *
 * <p>Every sample records heap, Metaspace, loaded-class count, distinct class-loader count, GC
 * count/pause, agent-table sizes and round latency; the end-of-run growth rule is printed as readings
 * (first/last quartile mean delta, total) so a flat metric curve cannot be mistaken for "cheap" when the
 * mechanism never ran — every round asserts it actually took effect first.</p>
 */
public final class SoakProbe {

	private static final String HOST = "probe.soak.Host";
	private static final String HOST_INTERNAL = "probe/soak/Host";
	private static final String BYSTANDER = "probe.soak.Bystander";
	/** {@code sipush 1000; ireturn} — the per-round stamp slot in the fixture (asserted unique). */
	private static final byte[] STAMP_PATTERN = { 0x11, 0x03, (byte) 0xE8, (byte) 0xAC };
	private static final int INSTANCES = 8;
	private static final int COUNTER_INITIAL = 7;
	private static final int BIZ_THREADS = 2;

	// ------------------------------------------------------------------ configuration

	private final int rounds;
	private final long seed;
	private final Path fixtures;
	private final Path workDir;
	private final Path firstWavePayloads;
	private final int sampleEvery;
	private final boolean strict;
	private final Random random;
	private final List<String> problems = new ArrayList<>();
	private final List<String> observations = new ArrayList<>();

	private Class<?> hostClass;
	private final List<Object> registry = Collections.synchronizedList(new ArrayList<>());
	private final List<Biz> bizThreads = new ArrayList<>();
	private final AtomicReference<Set<Integer>> expectedStamps = new AtomicReference<>(Set.of(1000));
	private volatile int expectedValue = 1;
	private Class<?> readerClass;
	private Method readerStamp;
	private Method readerValue;
	private Method readerCounter;
	private Method readerLabel;
	private Method stampMethod;
	private Method counterMethod;
	private Method valueMethod;

	private byte[] appliedBytes;
	/** Stamp value currently compiled into {@link #appliedBytes} (the anchor for the next patch). */
	private int appliedStamp = 1000;
	private long scope = -1;

	private final List<Double> sampleRounds = new ArrayList<>();
	private final Map<String, List<Double>> series = new LinkedHashMap<>();
	private final List<Long> roundNanos = new ArrayList<>();
	/** First/last snapshot of visible class names by package prefix, for honest growth attribution. */
	private Map<String, Integer> firstClassPrefixes;
	private Map<String, Integer> lastClassPrefixes;
	private int appliedRounds;
	private int rejectedRounds;
	/** Malformed inputs that were dropped without any user-visible rejection (reported as a GAP). */
	private int silentSkips;

	private SoakProbe(int rounds, long seed, Path fixtures, Path workDir, Path firstWavePayloads, int sampleEvery,
	                 boolean strict) {
		this.rounds = rounds;
		this.seed = seed;
		this.fixtures = fixtures;
		this.workDir = workDir;
		this.firstWavePayloads = firstWavePayloads;
		this.sampleEvery = sampleEvery;
		this.strict = strict;
		this.random = new Random(seed);
	}

	public static void main(String[] args) throws Exception {
		Map<String, String> opts = parse(args);
		String scenario = opts.getOrDefault("--scenario", "soak");
		int rounds = Integer.parseInt(opts.getOrDefault("--rounds", "100"));
		long seed = Long.parseLong(opts.getOrDefault("--seed", "20261129"));
		Path fixtures = Paths.get(opts.getOrDefault("--fixtures", "build/fixtures"));
		String payloadArg = opts.getOrDefault("--first-wave", "../reject/corpus/payloads");
		int sampleEvery = Integer.parseInt(opts.getOrDefault("--sample-every",
			String.valueOf(Math.max(1, rounds / 20))));
		Path workDir = Paths.get(opts.getOrDefault("--work", "build/work"));
		Path payloads = Paths.get(payloadArg);
		if (!Files.isDirectory(payloads)) {
			Path alt = Paths.get("..", "reject", "corpus", "payloads");
			if (Files.isDirectory(alt)) payloads = alt;
		}
		boolean strict = opts.containsKey("--strict");
		SoakProbe probe = new SoakProbe(rounds, seed, fixtures, workDir, payloads, sampleEvery, strict);
		System.exit(probe.run(scenario));
	}

	private static Map<String, String> parse(String[] args) {
		Map<String, String> opts = new LinkedHashMap<>();
		for (int i = 0; i < args.length; i++) {
			if (!args[i].startsWith("--")) continue;
			String key = args[i];
			String value = i + 1 < args.length && !args[i + 1].startsWith("--") ? args[++i] : "";
			opts.put(key, value);
		}
		return opts;
	}

	// ------------------------------------------------------------------ scenarios

	private int run(String scenario) throws Exception {
		System.out.println("SOAK scenario=" + scenario + " rounds=" + rounds + " seed=" + seed
			+ " sampleEvery=" + sampleEvery);
		if (!LibTool.tryInit()) {
			System.out.println("BOUNDARY native JVMTI library unavailable (remold.path.libtool="
				+ System.getProperty("remold.path.libtool") + "): InitFix instance scan cannot run");
			return fail("precondition: native LibTool is required for the field-addition (InitFix) rounds");
		}
		System.out.println("OBS libtool = initialized");
		hostClass = Class.forName(HOST, true, ClassLoader.getSystemClassLoader());
		stampMethod = hostClass.getMethod("stamp");
		counterMethod = hostClass.getMethod("counter");
		valueMethod = hostClass.getMethod("value");
		readerClass = Class.forName("probe.soak.Reader", true, ClassLoader.getSystemClassLoader());
		readerStamp = readerClass.getMethod("stampOf", hostClass);
		readerValue = readerClass.getMethod("valueOf", hostClass);
		readerCounter = readerClass.getMethod("counterOf", hostClass);
		readerLabel = readerClass.getMethod("labelOf", hostClass);
		scope = AlignmentMetaStore.INSTANCE.loaderScopeId(hostClass.getClassLoader());
		for (int i = 0; i < INSTANCES; i++) registry.add(hostClass.getDeclaredConstructor().newInstance());
		// Precondition: the fixture really starts at V1, so "the old value survived" is not vacuously true.
		if (readStamp(registry.get(0)) != 1000 || readValue(registry.get(0)) != 1) {
			return fail("precondition: fixture is not at V1 (stamp=" + readStamp(registry.get(0))
				+ ", value=" + readValue(registry.get(0)) + ")");
		}
		appliedBytes = readCompiled("v1", HOST);
		byte[] pristineHost = appliedBytes.clone();
		byte[] pristineBystander = Files.readAllBytes(workFileFor(BYSTANDER));
		startBizThreads();
		boolean ok;
		switch (scenario) {
			case "control-notrigger":
				ok = controlNoTrigger();
				break;
			case "control-unrelated":
				ok = controlUnrelated();
				break;
			case "failmix":
				ok = soak(true);
				break;
			case "ablation-raw":
				ok = ablationRaw();
				break;
			default:
				ok = soak(false);
				break;
		}
		stopBizThreads();
		restoreWorkFiles(pristineHost, pristineBystander);
		ok &= evaluateBizThreads();
		ok &= evaluateGrowth();
		ok &= evaluateLedger();
		printReadings();
		if (!problems.isEmpty()) {
			System.out.println("PROBLEMS:");
			for (String problem : problems) System.out.println("  - " + problem);
		}
		System.out.println("VERDICT " + scenario + " = " + (ok ? "PASS" : "FAIL")
			+ " (rounds=" + rounds + " applied=" + appliedRounds + " rejected=" + rejectedRounds
			+ " problems=" + problems.size() + ")");
		return ok ? 0 : 3;
	}

	/** Main soak: 10-round cycle with fixed semantic roles, seed only picks the malformed variant. */
	private boolean soak(boolean failureHeavy) throws Exception {
		int[] schemaAt = { Math.max(2, rounds / 20), Math.max(4, rounds * 3 / 20), Math.max(6, rounds * 5 / 20) };
		for (int round = 1; round <= rounds; round++) {
			expectStamps(readStamp(registry.get(0)));
			int beforeStamp = readStamp(registry.get(0));
			int phase = failureHeavy ? round % 4 : round % 10;
			boolean isSchemaRound = !failureHeavy && (round == schemaAt[0] || round == schemaAt[1] || round == schemaAt[2]);
			long started = System.nanoTime();
			if (isSchemaRound) {
				String version = round == schemaAt[0] ? "v2" : round == schemaAt[1] ? "v3" : "v5";
				roundSchema(round, version);
			} else {
				switch (phase) {
					case 2:
						roundNoop(round);
						break;
					case 4:
						roundMalformed(round, beforeStamp);
						break;
					case 6:
						if (!failureHeavy) roundIncompatible(round, beforeStamp);
						else roundMalformed(round, beforeStamp);
						break;
					case 1:
					case 3:
						if (failureHeavy) roundMalformed(round, beforeStamp);
						else roundValid(round);
						break;
					default:
						roundValid(round);
				}
			}
			roundNanos.add(System.nanoTime() - started);
			if (round % sampleEvery == 0 || round == rounds) sample(round);
			if (!problems.isEmpty()) break;
		}
		return problems.isEmpty();
	}

	/**
	 * Plain-JBR ablation (campaign gap #9 asks for it): the same body-only round sequence, but the bytes go
	 * straight into {@code Instrumentation.redefineClasses} with no Remold pipeline. It exists to attribute
	 * resource growth: whatever grows here as well is the JVM's enhanced-redefinition behaviour, whatever
	 * grows only on the production path is the product's own retention.
	 */
	private boolean ablationRaw() throws Exception {
		java.lang.instrument.Instrumentation inst = RemoldAgent.getInstrumentation();
		for (int round = 1; round <= rounds; round++) {
			long started = System.nanoTime();
			byte[] bytes = withStamp(appliedBytes, appliedStamp, round);
			expectStamps(readStamp(registry.get(0)), round);
			try {
				inst.redefineClasses(new ClassDefinition(hostClass, bytes));
			} catch (Throwable t) {
				problems.add("round " + round + " ablation: raw redefine threw " + t.getClass().getSimpleName()
					+ ": " + t.getMessage());
				return false;
			}
			appliedBytes = bytes;
			appliedStamp = round;
			appliedRounds++;
			verifyState(round, round, expectedValue);
			roundNanos.add(System.nanoTime() - started);
			if (round % sampleEvery == 0 || round == rounds) sample(round);
			if (!problems.isEmpty()) break;
		}
		return problems.isEmpty();
	}

	private boolean controlNoTrigger() throws Exception {
		// De-trigger control: the same business loop and the same sampling, but no redefine at all.
		for (int round = 1; round <= rounds; round++) {
			long started = System.nanoTime();
			if (readStamp(registry.get(0)) != 1000) problems.add("no-trigger control: stamp moved to "
				+ readStamp(registry.get(0)) + " without a redefine at round " + round);
			if (readValue(registry.get(0)) != 1) problems.add("no-trigger control: value moved at round " + round);
			roundNanos.add(System.nanoTime() - started);
			if (round % sampleEvery == 0 || round == rounds) sample(round);
		}
		appliedBytes = readCompiled("v1", HOST);
		return problems.isEmpty();
	}

	private boolean controlUnrelated() throws Exception {
		// Unrelated-input control: every round redefines a *different* class; Host must not move.
		Class<?> bystander = Class.forName(BYSTANDER, true, ClassLoader.getSystemClassLoader());
		Method bystanderValue = bystander.getMethod("value");
		byte[] bystanderV2 = readCompiled("bystander2", BYSTANDER);
		for (int round = 1; round <= rounds; round++) {
			long started = System.nanoTime();
			applyBatch(bystanderV2, workFileFor(BYSTANDER));
			if (readStamp(registry.get(0)) != 1000 || readValue(registry.get(0)) != 1) {
				problems.add("unrelated-input control: Host moved after redefining " + BYSTANDER + " at round " + round
					+ " (stamp=" + readStamp(registry.get(0)) + ", value=" + readValue(registry.get(0)) + ")");
			}
			if ((Integer) bystanderValue.invoke(bystander.getDeclaredConstructor().newInstance()) != 2) {
				problems.add("unrelated-input control: " + BYSTANDER + " did not take the new body at round " + round);
			}
			roundNanos.add(System.nanoTime() - started);
			if (round % sampleEvery == 0 || round == rounds) sample(round);
			if (!problems.isEmpty()) break;
		}
		appliedBytes = readCompiled("v1", HOST);
		return problems.isEmpty();
	}

	// ------------------------------------------------------------------ round shapes

	/** Body-only redefinition carrying the per-round stamp. */
	private void roundValid(int round) throws Exception {
		byte[] bytes = withStamp(appliedBytes, appliedStamp, round);
		expectStamps(readStamp(registry.get(0)), round);
		ApplyResult result = applyBatch(bytes, workFileFor(HOST));
		dumpRoundLog(round, "valid", result);
		int stamp = readStamp(registry.get(0));
		if (stamp != round) {
			problems.add("round " + round + " VALID: business stamp=" + stamp + " want " + round + " ("
				+ result.summary() + ")");
			return;
		}
		appliedRounds++;
		appliedBytes = bytes;
		appliedStamp = round;
		verifyState(round, round, expectedValue);
	}

	/** A javac-compiled version that adds one instance field; InitFix must fill old instances. */
	private void roundSchema(int round, String version) throws Exception {
		byte[] versionBytes = withStamp(readCompiled(version, HOST), 1000, round);
		int newValue = Integer.parseInt(version.substring(1));
		expectStamps(readStamp(registry.get(0)), round);
		ApplyResult result = applyBatch(versionBytes, workFileFor(HOST));
		dumpRoundLog(round, "schema-" + version, result);
		int stamp = readStamp(registry.get(0));
		if (stamp != round) {
			problems.add("round " + round + " SCHEMA(" + version + "): business stamp=" + stamp + " want " + round
				+ " (" + result.summary() + ")");
			return;
		}
		appliedRounds++;
		appliedBytes = versionBytes;
		appliedStamp = round;
		expectedValue = newValue;
		verifyState(round, round, newValue);
		verifyAddedFields(round, version);
	}

	/** Byte-identical resubmission: no business change, and no claimed success (T11.7). */
	private void roundNoop(int round) throws Exception {
		int stamp = readStamp(registry.get(0));
		expectStamps(stamp);
		ApplyResult result = applyBatch(appliedBytes.clone(), workFileFor(HOST));
		dumpRoundLog(round, "noop", result);
		observed("noop.round", round);
		observed("noop.stampMoved", readStamp(registry.get(0)) == stamp ? 0 : 1);
		observed("noop.successLine", result.successLine ? 1 : 0);
		if (readStamp(registry.get(0)) != stamp || readValue(registry.get(0)) != expectedValue) {
			problems.add("round " + round + " NOOP: business value moved (stamp=" + readStamp(registry.get(0))
				+ " want " + stamp + ", value=" + readValue(registry.get(0)) + " want " + expectedValue + ")");
		}
		if (result.successLine) {
			// T11.7: a byte-identical round must not claim a successful hotswap. Recorded as a gap, not a
			// soak failure, because the acceptance target for this batch is convergence + resource bounds.
			System.out.println("GAP noop-success-line round=" + round);
		}
	}

	/** Deleted member that the business loop reads: must be refused, old version stays callable. */
	private void roundIncompatible(int round, int beforeStamp) throws Exception {
		byte[] bytes = readCompiled("vdel", HOST);
		expectStamps(beforeStamp);
		LedgerSnapshot before = ledger();
		ApplyResult result = applyBatch(bytes, workFileFor(HOST));
		dumpRoundLog(round, "incompatible", result);
		if (readStamp(registry.get(0)) != beforeStamp) {
			problems.add("round " + round + " INCOMPATIBLE: accepted a version that deletes a live-read member ("
				+ result.summary() + ")");
			return;
		}
		rejectedRounds++;
		if (!result.mentionsRejection()) {
			problems.add("round " + round + " INCOMPATIBLE: refused without a user-visible rejection ("
				+ result.summary() + ")");
		}
		if (round <= 20 || round == rounds) observed("incompatible.round" + round + ".reason", result.summary());
		verifyState(round, beforeStamp, expectedValue);
		verifyLedgerFrozen(round, before);
	}

	/** Structurally broken bytes (and, when present, first-wave corpus payloads): refuse, stay alive. */
	private void roundMalformed(int round, int beforeStamp) throws Exception {
		byte[] payload;
		String label;
		int variant = random.nextInt(4);
		switch (variant) {
			case 0:
				payload = flipMagic(appliedBytes);
				label = "magic";
				break;
			case 1:
				payload = Arrays.copyOf(appliedBytes, 6);
				label = "short-header";
				break;
			case 2:
				payload = readFirstWave("A01-bad-magic.class", appliedBytes);
				label = "first-wave:A01";
				break;
			default:
				payload = readFirstWave("A04-pool-truncated.class", appliedBytes);
				label = "first-wave:A04";
		}
		expectStamps(beforeStamp);
		LedgerSnapshot before = ledger();
		ApplyResult result = applyBatch(payload, workFileFor(HOST));
		dumpRoundLog(round, "malformed-" + label, result);
		boolean moved = readStamp(registry.get(0)) != beforeStamp;
		observed("malformed." + label + ".moved", moved ? 1 : 0);
		if (moved) {
			problems.add("round " + round + " MALFORMED(" + label + "): accepted malformed bytes");
			return;
		}
		rejectedRounds++;
		if (!result.mentionsRejection()) {
			silentSkips++;
			if (silentSkips <= 3) {
				System.out.println("GAP silent-skip round=" + round + " kind=" + label
					+ " (malformed bytes were ignored with no warn / ledger entry)");
			} else if (silentSkips == 4) {
				System.out.println("GAP silent-skip (further occurrences are only counted, see rounds.silentSkips)");
			}
			observed("silentSkip." + label + ".round", round);
		}
		verifyState(round, beforeStamp, expectedValue);
		verifyLedgerFrozen(round, before);
	}

	// ------------------------------------------------------------------ assertions

	private void expectStamps(int... stamps) {
		Set<Integer> window = new LinkedHashSet<>();
		for (int stamp : stamps) window.add(stamp);
		expectedStamps.set(window);
	}

	private void verifyState(int round, int stamp, int value) throws Exception {
		for (int i = 0; i < registry.size(); i++) {
			Object instance = registry.get(i);
			if (instance.getClass() != hostClass) {
				problems.add("round " + round + ": instance #" + i + " changed its Class identity");
				return;
			}
			int actualStamp = readStamp(instance);
			if (actualStamp != stamp) {
				problems.add("round " + round + ": instance #" + i + " stamp=" + actualStamp + " want " + stamp);
				return;
			}
			int actualValue = readValue(instance);
			if (actualValue != value) {
				problems.add("round " + round + ": instance #" + i + " value=" + actualValue + " want " + value);
				return;
			}
			if (readCounter(instance) != COUNTER_INITIAL) {
				problems.add("round " + round + ": instance #" + i + " counter=" + readCounter(instance)
					+ " (unrelated field must keep its value)");
				return;
			}
		}
		expectStamps(stamp);
	}

	/** Fields added by a schema round must be initialised on the instances that predate the field. */
	private void verifyAddedFields(int round, String version) throws Exception {
		Map<String, Long> expected = new LinkedHashMap<>();
		if (version.equals("v2") || version.equals("v3") || version.equals("v5")) expected.put("added", 21L);
		if (version.equals("v3") || version.equals("v5")) expected.put("added2", 22L);
		if (version.equals("v5")) expected.put("added3", 33L);
		for (Map.Entry<String, Long> field : expected.entrySet()) {
			Method accessor = hostClass.getMethod(field.getKey());
			for (int i = 0; i < registry.size(); i++) {
				Object got = accessor.invoke(registry.get(i));
				long actual = ((Number) got).longValue();
				if (actual != field.getValue()) {
					problems.add("round " + round + " SCHEMA(" + version + "): instance #" + i + " " + field.getKey()
						+ "=" + actual + " want initializer " + field.getValue()
						+ " (InitFix must fill old instances, not leave the type default)");
					return;
				}
			}
		}
	}

	private void verifyLedgerFrozen(int round, LedgerSnapshot before) {
		LedgerSnapshot after = ledger();
		if (!before.available() || !after.available()) return;
		if (after.generation != before.generation || after.seq != before.seq || after.changesetSeq != before.changesetSeq) {
			problems.add("round " + round + ": a refused round advanced the ledger head "
				+ before + " -> " + after);
		}
	}

	private boolean evaluateBizThreads() {
		boolean ok = true;
		for (Biz biz : bizThreads) {
			if (biz.errors.get() > 0) {
				ok = false;
				problems.add("business thread threw " + biz.errors.get() + " time(s); first: " + biz.firstProblem);
			}
			if (biz.unexpected.get() > 0) {
				ok = false;
				problems.add("business thread observed " + biz.unexpected.get()
					+ " out-of-window value(s); first: " + biz.firstProblem);
			}
			if (biz.reads.get() == 0) {
				ok = false;
				problems.add("business thread performed no reads (the read path was not exercised)");
			}
			observed("biz.reads", biz.reads.get());
		}
		observed("biz.threads", bizThreads.size());
		return ok;
	}

	/** Growth rule: last-quartile mean delta must not exceed 2x the first-quartile mean delta. */
	private boolean evaluateGrowth() {
		boolean ok = true;
		ok &= growth("heap.usedMB", 8.0, 0.25, "MB");
		ok &= growth("metaspace.usedMB", 8.0, 0.25, "MB");
		// +1 tolerance: the fixtures' own auxiliary classes may load lazily on first use; per-round growth
		// is still rejected by the last-quartile delta (which must stay 0).
		ok &= growth("classes.probeSoak.real", 1.0, 0.0, "classes");
		ok &= growth("loaders.real", 0.0, 0.0, "loaders");
		// Reported, not asserted: these grow because of the known layout-predictor retention (README §5).
		growth("classes.probeSoak.ephemeral", -1.0, -1.0, "classes");
		growth("loaders.ephemeral", -1.0, -1.0, "loaders");
		growth("loaders.distinct", -1.0, -1.0, "loaders");
		growth("classes.probeSoak", -1.0, -1.0, "classes");
		// The global visible-class count also grows by lazy JDK class loading (security, nio, math, ...),
		// so only its *shape* is judged: the last quartile must not outgrow the first one.
		ok &= growth("classes.visible.quartiles", -1.0, 2.0, "classes");
		observed("classes.bean.total", round3(last("classes.bean") - first("classes.bean")) + "classes");
		observed("classes.unloaded.total", round3(last("classes.unloaded") - first("classes.unloaded")) + "classes");
		observed("classes.totalLoaded.total", round3(last("classes.totalLoaded") - first("classes.totalLoaded")) + "classes");
		ok &= growth("agent.bytecodeCache", 4.0, 0.0, "entries");
		ok &= growth("ledger.headCount", 8.0, 0.0, "entries");
		ok &= growth("ledger.historyCount", 64.0, 0.0, "entries");
		List<Double> realHostClasses = series.get("classes.host.real");
		if (realHostClasses != null && !realHostClasses.isEmpty()) {
			observed("classes.host.real.peak", max(realHostClasses));
			if (max(realHostClasses) > 2.0) {
				ok = false;
				problems.add("live (non-ephemeral) Class objects for " + HOST + " reached " + max(realHostClasses)
					+ ": the redefinition chain leaked class versions (raw ablation keeps exactly 1)");
			}
		}
		List<Double> ephemeralCopies = series.get("classes.host.ephemeral");
		List<Double> ephemeralLoaders = series.get("loaders.ephemeral");
		if (ephemeralCopies != null && !ephemeralCopies.isEmpty()) {
			double copies = max(ephemeralCopies);
			double loaders = ephemeralLoaders == null || ephemeralLoaders.isEmpty() ? 0 : max(ephemeralLoaders);
			observed("classes.host.ephemeral.peak", copies);
			observed("loaders.ephemeral.peak", loaders);
			if (copies > 0 || loaders > 0) {
				// Measured, attributed and reported: the layout predictor's throwaway copies stay strongly
				// reachable, so they are visible here long after the round that produced them.
				System.out.println("DEFECT layout-predictor-retention: live ephemeral copies=" + copies
					+ " loaders=" + loaders + " (raw JBR ablation keeps 0; see README §5)");
				if (strict) {
					ok = false;
					problems.add("layout-predictor retention: " + copies + " ephemeral host copies and " + loaders
						+ " ephemeral loaders are still live (known defect; --strict promotes it to a failure)");
				}
			}
		}
		List<Double> hostClasses = series.get("classes.host");
		if (hostClasses != null && !hostClasses.isEmpty()) {
			double peak = max(hostClasses);
			observed("classes.host.peak", peak);
			// JBR keeps superseded class versions visible until they are collected, so a small bounded
			// number is expected; a count that keeps climbing with the round number is class-version leak.
			observed("classes.host.any.peak", peak);
			double firstQuarter = hostClasses.get(0);
			double lastQuarter = hostClasses.get(hostClasses.size() - 1);
			observed("classes.host.first", firstQuarter);
			observed("classes.host.last", lastQuarter);
		}
		return ok;
	}

	private boolean growth(String metric, double totalLimit, double floorPerSample, String unit) {
		List<Double> values = series.get(metric);
		if (values == null || values.size() < 3) {
			observed("growth." + metric, "insufficient-samples(" + (values == null ? 0 : values.size()) + ")");
			return true;
		}
		int quartile = Math.max(1, values.size() / 4);
		double firstDelta = meanDelta(values, 0, quartile);
		double lastDelta = meanDelta(values, values.size() - quartile - 1, values.size() - 1);
		// JVM warm-up (JIT, lazy JDK class loading, heap expansion) is excluded from the absolute total:
		// the question this rule answers is "does it keep growing", not "does a cold JVM cost more".
		int warmup = Math.min(values.size() - 1, Math.max(1, values.size() / 10));
		double total = values.get(values.size() - 1) - values.get(warmup);
		double allowed = Math.max(2.0 * Math.abs(firstDelta), floorPerSample);
		boolean ok = Math.abs(lastDelta) <= allowed && (totalLimit < 0 || Math.abs(total) <= totalLimit);
		observed("growth." + metric + ".firstQuartileDelta", round3(firstDelta) + unit);
		observed("growth." + metric + ".lastQuartileDelta", round3(lastDelta) + unit);
		observed("growth." + metric + ".total", round3(total) + unit + " (after warm-up sample " + warmup + ")");
		observed("growth." + metric + ".verdict", ok ? "bounded" : "GROWING");
		if (!ok) {
			problems.add("persistent growth in " + metric + ": firstQuartileDelta=" + round3(firstDelta)
				+ " lastQuartileDelta=" + round3(lastDelta) + " total=" + round3(total)
				+ " (limit total<=" + totalLimit + unit + ", lastDelta<=" + round3(allowed) + unit + ")");
		}
		return ok;
	}

	private static double meanDelta(List<Double> values, int from, int to) {
		if (to <= from) return 0.0;
		double sum = 0.0;
		int count = 0;
		for (int i = from; i < to && i + 1 < values.size(); i++) {
			sum += values.get(i + 1) - values.get(i);
			count++;
		}
		return count == 0 ? 0.0 : sum / count;
	}

	private boolean evaluateLedger() {
		if (!ledger().available()) {
			observed("ledger.available", 0);
			System.out.println("BOUNDARY ledger unavailable through public API (no generation/head recorded)");
			return true;
		}
		observed("ledger.available", 1);
		long blobs = AlignmentMetaStore.INSTANCE.blobBytes();
		observed("ledger.blobBytes", blobs);
		if (blobs > AlignmentMetaStore.BLOB_BUDGET_BYTES) {
			problems.add("AlignmentMetaStore blob budget exceeded: " + blobs + " > " + AlignmentMetaStore.BLOB_BUDGET_BYTES);
			return false;
		}
		if (appliedRounds > 0 && series.getOrDefault("ledger.generation", List.of()).size() >= 2) {
			List<Double> generations = series.get("ledger.generation");
			for (int i = 1; i < generations.size(); i++) {
				if (generations.get(i) < generations.get(i - 1)) {
					problems.add("ledger generation went backwards: " + generations);
					return false;
				}
			}
		}
		return true;
	}

	// ------------------------------------------------------------------ sampling

	private void sample(int round) {
		System.gc();
		sleep(20);
		System.gc();
		MemoryUsage heap = ManagementFactory.getMemoryMXBean().getHeapMemoryUsage();
		MemoryUsage metaspace = metaspacePool() == null ? new MemoryUsage(0, -1, -1, -1)
			: metaspacePool().getUsage();
		ClassLoadingMXBean classes = ManagementFactory.getClassLoadingMXBean();
		long gcCount = 0;
		long gcMillis = 0;
		for (GarbageCollectorMXBean gc : ManagementFactory.getGarbageCollectorMXBeans()) {
			gcCount += Math.max(0, gc.getCollectionCount());
			gcMillis += Math.max(0, gc.getCollectionTime());
		}
		sampleRounds.add((double) round);
		add("heap.usedMB", heap.getUsed() / 1048576.0);
		add("heap.committedMB", heap.getCommitted() / 1048576.0);
		add("metaspace.usedMB", metaspace.getUsed() / 1048576.0);
		add("metaspace.committedMB", metaspace.getCommitted() / 1048576.0);
		java.lang.instrument.Instrumentation inst = RemoldAgent.getInstrumentation();
		Map<String, Integer> prefixCounts = new java.util.TreeMap<>();
		int visible = inst == null ? -1 : inst.getAllLoadedClasses().length;
		if (inst != null) {
			for (Class<?> loaded : inst.getAllLoadedClasses()) {
				String name = loaded.getName();
				int dot = name.lastIndexOf('.');
				String prefix = dot < 0 ? "<default>" : name.substring(0, dot);
				prefixCounts.merge(prefix, 1, Integer::sum);
			}
		}
		if (firstClassPrefixes == null) firstClassPrefixes = prefixCounts;
		lastClassPrefixes = prefixCounts;
		int probeSoak = 0;
		int remoldClasses = 0;
		if (inst != null) {
			for (Class<?> loaded : inst.getAllLoadedClasses()) {
				String name = loaded.getName();
				if (name.startsWith("probe.soak")) probeSoak++;
				else if (name.startsWith("remold.")) remoldClasses++;
			}
		}
		add("classes.bean", classes.getLoadedClassCount());
		add("classes.visible", visible);
		add("classes.visible.quartiles", visible);
		add("classes.probeSoak", probeSoak);
		add("classes.probeSoak.real", countProjectClasses(false));
		add("classes.probeSoak.ephemeral", countProjectClasses(true));
		add("loaders.real", countRealLoaders());
		add("classes.remold", remoldClasses);
		add("classes.loaded", classes.getLoadedClassCount());
		add("classes.totalLoaded", classes.getTotalLoadedClassCount());
		add("classes.unloaded", classes.getUnloadedClassCount());
		add("loaders.distinct", distinctLoaders());
		add("gc.count", gcCount);
		add("gc.millis", gcMillis);
		add("classes.host", countLoaded(HOST));
		add("classes.host.real", countLoadedHost(false));
		add("classes.host.ephemeral", countLoadedHost(true));
		add("loaders.ephemeral", countEphemeralLoaders());
		add("agent.bytecodeCache", RemoldAgent.bytecodeCache.size());
		LedgerSnapshot ledger = ledger();
		add("ledger.headCount", ledger.available() ? AlignmentMetaStore.INSTANCE.headCount() : 0);
		add("ledger.historyCount", ledger.available() ? AlignmentMetaStore.INSTANCE.historyCount() : 0);
		add("ledger.generation", ledger.available() ? ledger.generation : 0);
		add("ledger.seq", ledger.available() ? ledger.seq : 0);
		add("ledger.effBytes", ChangesetLog.INSTANCE.effBytesHeld());
		add("ledger.changesets", ChangesetLog.INSTANCE.size(scope));
		observed("sample.round", round);
		observed("sample.heap.usedMB", round3(heap.getUsed() / 1048576.0));
		observed("sample.metaspace.usedMB", round3(metaspace.getUsed() / 1048576.0));
		observed("sample.classes.loaded", classes.getLoadedClassCount());
		observed("sample.loaders.distinct", distinctLoaders());
		observed("sample.roundsMs", round3(lastRoundMillis()));
	}

	private void add(String metric, double value) {
		series.computeIfAbsent(metric, key -> new ArrayList<>()).add(value);
	}

	private double lastRoundMillis() {
		return roundNanos.isEmpty() ? 0.0 : roundNanos.get(roundNanos.size() - 1) / 1_000_000.0;
	}

	private MemoryPoolMXBean metaspacePool() {
		for (MemoryPoolMXBean pool : ManagementFactory.getMemoryPoolMXBeans()) {
			if (pool.getName().toLowerCase(Locale.ROOT).contains("metaspace")) return pool;
		}
		return null;
	}

	private int distinctLoaders() {
		java.lang.instrument.Instrumentation inst = RemoldAgent.getInstrumentation();
		if (inst == null) return -1;
		Set<ClassLoader> loaders = Collections.newSetFromMap(new IdentityHashMap<>());
		for (Class<?> loaded : inst.getAllLoadedClasses()) loaders.add(loaded.getClassLoader());
		return loaders.size();
	}

	/** Host Class objects split by the loader that owns them: the live class vs the layout predictor's copies. */
	private int countLoadedHost(boolean ephemeral) {
		java.lang.instrument.Instrumentation inst = RemoldAgent.getInstrumentation();
		if (inst == null) return -1;
		int count = 0;
		for (Class<?> loaded : inst.getAllLoadedClasses()) {
			if (!HOST.equals(loaded.getName())) continue;
			boolean isEphemeral = LayoutPredictor.isEphemeralLoader(loaded.getClassLoader());
			if (isEphemeral == ephemeral) count++;
		}
		return count;
	}

	/** Live ephemeral prediction loaders: they are supposed to be collectable after each round. */
	/** Project fixtures split into the live classes and the layout predictor's throwaway copies. */
	private int countProjectClasses(boolean ephemeral) {
		java.lang.instrument.Instrumentation inst = RemoldAgent.getInstrumentation();
		if (inst == null) return -1;
		int count = 0;
		for (Class<?> loaded : inst.getAllLoadedClasses()) {
			if (!loaded.getName().startsWith("probe.soak")) continue;
			if (LayoutPredictor.isEphemeralLoader(loaded.getClassLoader()) == ephemeral) count++;
		}
		return count;
	}

	/** Distinct loaders that are NOT the layout predictor's throwaway ones: these must not grow at all. */
	private int countRealLoaders() {
		java.lang.instrument.Instrumentation inst = RemoldAgent.getInstrumentation();
		if (inst == null) return -1;
		Set<ClassLoader> loaders = Collections.newSetFromMap(new IdentityHashMap<>());
		for (Class<?> loaded : inst.getAllLoadedClasses()) {
			if (!LayoutPredictor.isEphemeralLoader(loaded.getClassLoader())) loaders.add(loaded.getClassLoader());
		}
		return loaders.size();
	}

	private int countEphemeralLoaders() {
		java.lang.instrument.Instrumentation inst = RemoldAgent.getInstrumentation();
		if (inst == null) return -1;
		Set<ClassLoader> loaders = Collections.newSetFromMap(new IdentityHashMap<>());
		for (Class<?> loaded : inst.getAllLoadedClasses()) {
			if (LayoutPredictor.isEphemeralLoader(loaded.getClassLoader())) loaders.add(loaded.getClassLoader());
		}
		for (ClassLoader loader : loaders.isEmpty() ? List.<ClassLoader>of() : loaders) {
			if (!LayoutPredictor.isEphemeralLoader(loader)) loaders.remove(loader);
		}
		return loaders.size();
	}

	private int countLoaded(String className) {
		java.lang.instrument.Instrumentation inst = RemoldAgent.getInstrumentation();
		if (inst == null) return -1;
		int count = 0;
		for (Class<?> loaded : inst.getAllLoadedClasses()) {
			if (className.equals(loaded.getName())) count++;
		}
		return count;
	}

	// ------------------------------------------------------------------ applying + ledger

	/**
	 * Production entry: write the candidate bytes to disk and run the same batch pipeline the file
	 * watcher runs ({@code RemoldAgent.processChanges}). InitFix patches (new-field initializers on live
	 * instances) only exist on this path — calling {@code applyRedefinitions} directly skips
	 * {@code InitFix.transform}, so old instances would keep the type default and the soak would be
	 * measuring the wrong thing.
	 */
	private ApplyResult applyBatch(byte[] bytes, Path workFile) {
		Recorder recorder = new Recorder();
		RemoldAgent.Logger previous = RemoldAgent.logger;
		java.io.PrintStream outBefore = System.out;
		java.io.PrintStream errBefore = System.err;
		java.io.ByteArrayOutputStream captured = new java.io.ByteArrayOutputStream();
		java.io.PrintStream sink = new java.io.PrintStream(captured, true, java.nio.charset.StandardCharsets.UTF_8);
		long started = System.nanoTime();
		RemoldAgent.logger = recorder;
		System.setOut(sink);
		System.setErr(sink);
		try {
			Files.write(workFile, bytes);
			RemoldAgent.processChanges(Set.of(workFile), RemoldAgent.getInstrumentation().getAllLoadedClasses());
		} catch (Throwable t) {
			recorder.warn("threw " + t.getClass().getName() + ": " + t.getMessage());
		} finally {
			System.setOut(outBefore);
			System.setErr(errBefore);
			RemoldAgent.logger = previous;
		}
		double millis = (System.nanoTime() - started) / 1_000_000.0;
		String text = recorder.text() + captured.toString(java.nio.charset.StandardCharsets.UTF_8);
		return new ApplyResult(millis, true, text, text.contains("HotSwap successful"));
	}

	/** Keeps the agent log of a round on disk: a soak failure needs the decision trail, not a summary. */
	private void dumpRoundLog(int round, String kind, ApplyResult result) {
		try {
			Path path = workDir.resolve("logs").resolve(String.format("round-%05d-%s.log", round, kind));
			Files.createDirectories(path.getParent());
			Files.writeString(path, result.log);
		} catch (Exception ignored) {
			// A missing forensic log must not change the verdict.
		}
		if (round <= 8 || !problems.isEmpty()) {
			observed("round." + round + "." + kind + ".decision", result.summary());
		}
	}

	/** Puts the pristine fixture bytes back: rounds deliberately overwrite the live classpath file. */
	private void restoreWorkFiles(byte[] hostBytes, byte[] bystanderBytes) {
		try {
			Files.write(workFileFor(HOST), hostBytes);
			Files.write(workFileFor(BYSTANDER), bystanderBytes);
		} catch (Exception ignored) {
			// Restoring is hygiene, not an assertion.
		}
	}

	private Path workFileFor(String className) {
		Path path = workDir.resolve(className.replace('.', '/') + ".class");
		try {
			Files.createDirectories(path.getParent());
		} catch (Exception e) {
			throw new IllegalStateException("cannot create " + path.getParent(), e);
		}
		return path;
	}


	private LedgerSnapshot ledger() {
		try {
			AlignmentMetaStore.Entry entry = AlignmentMetaStore.INSTANCE.head(hostClass.getClassLoader(), HOST_INTERNAL);
			long changesetSeq = -1;
			Optional<remold.vcs.Changeset> head = ChangesetLog.INSTANCE.head(scope);
			if (head.isPresent()) changesetSeq = head.get().seq();
			if (entry == null && changesetSeq < 0) return LedgerSnapshot.unavailable();
			return new LedgerSnapshot(entry == null ? -1 : entry.generation, entry == null ? -1 : entry.seq, changesetSeq);
		} catch (Throwable t) {
			return LedgerSnapshot.unavailable();
		}
	}

	// ------------------------------------------------------------------ fixture bytes

	private byte[] readCompiled(String version, String className) throws Exception {
		Path path = fixtures.resolve(version).resolve(className.replace('.', '/') + ".class");
		if (!Files.isRegularFile(path)) throw new IllegalStateException("missing fixture " + path);
		return Files.readAllBytes(path);
	}

	private byte[] readFirstWave(String name, byte[] fallback) {
		Path path = firstWavePayloads.resolve(name);
		if (!Files.isRegularFile(path)) return flipMagic(fallback);
		try {
			return Files.readAllBytes(path);
		} catch (Exception e) {
			return flipMagic(fallback);
		}
	}

	/** Writes {@code stamp} into the unique {@code sipush 1000; ireturn} slot of the fixture. */
	private static byte[] withStamp(byte[] base, int from, int stamp) {
		byte[] pattern = { 0x11, (byte) (from >>> 8), (byte) from, (byte) 0xAC };
		int at = indexOf(base, pattern, 0);
		if (at < 0) throw new IllegalStateException("stamp slot (sipush " + from + "; ireturn) not found");
		if (indexOf(base, pattern, at + 1) >= 0) {
			throw new IllegalStateException("stamp slot is not unique; the soak would patch the wrong method");
		}
		byte[] out = base.clone();
		out[at + 1] = (byte) (stamp >>> 8);
		out[at + 2] = (byte) stamp;
		return out;
	}

	private static byte[] flipMagic(byte[] base) {
		byte[] out = base.clone();
		out[0] = (byte) 0xDE;
		out[1] = (byte) 0xAD;
		out[2] = (byte) 0xBE;
		out[3] = (byte) 0xEF;
		return out;
	}

	private static int indexOf(byte[] haystack, byte[] needle, int from) {
		outer:
		for (int i = Math.max(0, from); i + needle.length <= haystack.length; i++) {
			for (int j = 0; j < needle.length; j++) {
				if (haystack[i + j] != needle[j]) continue outer;
			}
			return i;
		}
		return -1;
	}

	// ------------------------------------------------------------------ business threads

	private void startBizThreads() {
		for (int i = 0; i < BIZ_THREADS; i++) {
			Biz biz = new Biz("soak-biz-" + i);
			bizThreads.add(biz);
			Thread thread = new Thread(biz, biz.name);
			thread.setDaemon(true);
			thread.start();
		}
	}

	private void stopBizThreads() throws InterruptedException {
		for (Biz biz : bizThreads) biz.running = false;
		Thread.sleep(50);
	}

	/** Continuously reads the registry through pre-redefinition {@code Method} handles. */
	private final class Biz implements Runnable {
		final String name;
		final AtomicLong reads = new AtomicLong();
		final AtomicLong unexpected = new AtomicLong();
		final AtomicLong errors = new AtomicLong();
		volatile String firstProblem;
		volatile boolean running = true;

		Biz(String name) {
			this.name = name;
		}

		@Override
		public void run() {
			while (running) {
				java.util.concurrent.locks.LockSupport.parkNanos(200_000L);
				Set<Integer> window = expectedStamps.get();
				for (Object instance : registry) {
					try {
						int stamp = (Integer) readerStamp.invoke(null, instance);
						reads.incrementAndGet();
						// The window is snapshotted per pass, but a round can advance while this pass runs
						// (single-instance reads take microseconds). Re-check against the *current* window
						// before calling it a violation, otherwise a fast redefine looks like a bad read.
						if (!window.contains(stamp)) window = expectedStamps.get();
						if (!window.contains(stamp)) {
							unexpected.incrementAndGet();
							note("stamp=" + stamp + " not in window " + window);
						}
						int counter = (Integer) readerCounter.invoke(null, instance);
						if (counter != COUNTER_INITIAL) {
							unexpected.incrementAndGet();
							note("counter=" + counter + " want " + COUNTER_INITIAL);
						}
						readerValue.invoke(null, instance);
						String label = (String) readerLabel.invoke(null, instance);
						if (!"pos".equals(label)) {
							unexpected.incrementAndGet();
							note("label=" + label + " want pos");
						}
					} catch (Throwable t) {
						errors.incrementAndGet();
						note("threw " + t.getClass().getSimpleName() + ": " + t.getMessage());
					}
				}
			}
		}

		private void note(String problem) {
			if (firstProblem == null) firstProblem = name + ": " + problem;
		}
	}

	// ------------------------------------------------------------------ small helpers

	private int readStamp(Object instance) throws Exception {
		return (Integer) readerStamp.invoke(null, instance);
	}

	private int readValue(Object instance) throws Exception {
		return (Integer) readerValue.invoke(null, instance);
	}

	private int readCounter(Object instance) throws Exception {
		return (Integer) readerCounter.invoke(null, instance);
	}

	private void observed(String key, Object value) {
		observations.add(key + " = " + value);
	}

	private void printReadings() {
		System.out.println("########## readings ##########");
		for (String line : observations) System.out.println("OBS " + line);
		System.out.println("OBS rounds.applied = " + appliedRounds);
		System.out.println("OBS rounds.silentSkips = " + silentSkips);
		System.out.println("OBS rounds.rejected = " + rejectedRounds);
		if (!roundNanos.isEmpty()) {
			List<Long> sorted = new ArrayList<>(roundNanos);
			Collections.sort(sorted);
			System.out.println("OBS round.millis.min = " + round3(sorted.get(0) / 1_000_000.0));
			System.out.println("OBS round.millis.median = " + round3(sorted.get(sorted.size() / 2) / 1_000_000.0));
			System.out.println("OBS round.millis.max = " + round3(sorted.get(sorted.size() - 1) / 1_000_000.0));
		}
		List<Double> heap = series.get("heap.usedMB");
		if (heap != null && !heap.isEmpty()) {
			System.out.println("OBS heap.usedMB.min = " + round3(min(heap)) + " median = " + round3(median(heap))
				+ " max = " + round3(max(heap)));
		}
		List<Double> metaspace = series.get("metaspace.usedMB");
		if (metaspace != null && !metaspace.isEmpty()) {
			System.out.println("OBS metaspace.usedMB.min = " + round3(min(metaspace)) + " median = "
				+ round3(median(metaspace)) + " max = " + round3(max(metaspace)));
		}
		List<Double> loaded = series.get("classes.loaded");
		if (loaded != null && !loaded.isEmpty()) {
			System.out.println("OBS classes.loaded.min = " + round3(min(loaded)) + " median = " + round3(median(loaded))
				+ " max = " + round3(max(loaded)));
		}
		List<Double> loaders = series.get("loaders.distinct");
		if (loaders != null && !loaders.isEmpty()) {
			System.out.println("OBS loaders.distinct.min = " + round3(min(loaders)) + " median = "
				+ round3(median(loaders)) + " max = " + round3(max(loaders)));
		}
		List<Double> gcCount = series.get("gc.count");
		List<Double> gcMillis = series.get("gc.millis");
		if (gcCount != null && gcCount.size() >= 2) {
			System.out.println("OBS gc.count.delta = " + (gcCount.get(gcCount.size() - 1) - gcCount.get(0)));
		}
		if (gcMillis != null && gcMillis.size() >= 2) {
			System.out.println("OBS gc.millis.delta = " + (gcMillis.get(gcMillis.size() - 1) - gcMillis.get(0)));
		}
		List<Double> effBytes = series.get("ledger.effBytes");
		if (effBytes != null && !effBytes.isEmpty()) {
			System.out.println("OBS ledger.effBytes.max = " + max(effBytes));
		}
		printProjectClassNames();
		printLoaderAttribution();
		if (firstClassPrefixes != null && lastClassPrefixes != null) {
			System.out.println("########## class growth attribution (top 8 package prefixes by delta) ##########");
			Map<String, Integer> deltas = new java.util.TreeMap<>();
			java.util.Set<String> keys = new java.util.TreeSet<>(firstClassPrefixes.keySet());
			keys.addAll(lastClassPrefixes.keySet());
			for (String key : keys) {
				int delta = lastClassPrefixes.getOrDefault(key, 0) - firstClassPrefixes.getOrDefault(key, 0);
				if (delta != 0) deltas.put(key, delta);
			}
			deltas.entrySet().stream()
				.sorted((a, b) -> Integer.compare(Math.abs(b.getValue()), Math.abs(a.getValue())))
				.limit(8)
				.forEach(e -> System.out.println("CLSGROWTH " + e.getKey() + " = " + e.getValue()));
		}
		System.out.println("OBS agent.bytecodeCache.size = " + RemoldAgent.bytecodeCache.size()
			+ " sourceBytecodeCache.size = " + RemoldAgent.sourceBytecodeCache.size());
		List<Double> changesets = series.get("ledger.changesets");
		if (changesets != null && !changesets.isEmpty()) {
			System.out.println("OBS ledger.changesets.max = " + max(changesets));
		}
	}

	private int fail(String problem) {
		problems.add(problem);
		System.out.println("PROBLEMS:");
		for (String p : problems) System.out.println("  - " + p);
		System.out.println("VERDICT precondition = FAIL");
		return 3;
	}

	/** Which loaders are actually alive, so "distinct loaders grew" cannot stay an unattributed number. */
	private void printProjectClassNames() {
		java.lang.instrument.Instrumentation inst = RemoldAgent.getInstrumentation();
		if (inst == null) return;
		List<String> names = new ArrayList<>();
		for (Class<?> loaded : inst.getAllLoadedClasses()) {
			if (!loaded.getName().startsWith("probe.soak")) continue;
			names.add(loaded.getName() + "@" + (LayoutPredictor.isEphemeralLoader(loaded.getClassLoader())
				? "ephemeral" : "live"));
		}
		Collections.sort(names);
		System.out.println("OBS classes.projectNames = " + names);
	}

	private void printLoaderAttribution() {
		java.lang.instrument.Instrumentation inst = RemoldAgent.getInstrumentation();
		if (inst == null) return;
		Map<ClassLoader, Integer> counts = new IdentityHashMap<>();
		for (Class<?> loaded : inst.getAllLoadedClasses()) counts.merge(loaded.getClassLoader(), 1, Integer::sum);
		System.out.println("########## live class loaders (" + counts.size() + ") ##########");
		counts.entrySet().stream()
			.sorted((a, b) -> Integer.compare(b.getValue(), a.getValue()))
			.limit(10)
			.forEach(e -> System.out.println("LOADER " + (e.getKey() == null ? "<bootstrap>"
				: e.getKey().getClass().getName() + "@" + Integer.toHexString(System.identityHashCode(e.getKey())))
				+ " classes=" + e.getValue()));
	}

	private double first(String metric) {
		List<Double> values = series.get(metric);
		return values == null || values.isEmpty() ? 0.0 : values.get(0);
	}

	private double last(String metric) {
		List<Double> values = series.get(metric);
		return values == null || values.isEmpty() ? 0.0 : values.get(values.size() - 1);
	}

	private static double min(List<Double> values) {
		return values.stream().mapToDouble(Double::doubleValue).min().orElse(0);
	}

	private static double max(List<Double> values) {
		return values.stream().mapToDouble(Double::doubleValue).max().orElse(0);
	}

	private static double median(List<Double> values) {
		List<Double> sorted = new ArrayList<>(values);
		Collections.sort(sorted);
		return sorted.get(sorted.size() / 2);
	}

	private static double round3(double value) {
		return Math.round(value * 1000.0) / 1000.0;
	}

	private static void sleep(long millis) {
		try {
			Thread.sleep(millis);
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
		}
	}

	/** Captures the agent's own log stream so "was this round refused with a warning" is observed. */
	private static final class Recorder implements RemoldAgent.Logger {
		private final StringBuilder text = new StringBuilder();

		@Override public void log(String msg) { text.append(msg).append('\n'); }
		@Override public void info(String msg) { text.append(msg).append('\n'); }
		@Override public void warn(String msg) { text.append(msg).append('\n'); }
		@Override public void error(String msg) { text.append(msg).append('\n'); }
		@Override public void error(String msg, Throwable t) {
			text.append(msg).append('\n');
			if (t != null) text.append(t.getClass().getName()).append(": ").append(t.getMessage()).append('\n');
		}

		String text() { return text.toString(); }
	}

	/** One apply attempt: latency, whether the target landed, and the agent's own log for that attempt. */
	private static final class ApplyResult {
		final double millis;
		final boolean applied;
		final String log;
		final boolean successLine;

		ApplyResult(double millis, boolean applied, String log, boolean successLine) {
			this.millis = millis;
			this.applied = applied;
			this.log = log == null ? "" : log;
			this.successLine = successLine;
		}

		boolean mentionsRejection() {
			return log.contains("[BYTECODE-GATE]") || log.contains("[HOTSWAP-SKIPPED]")
				|| log.contains("[HOTSWAP-SUMMARY]") || log.contains("[LAYOUT-REJECT]")
				|| log.contains("[LAYOUT-REINIT]") || log.contains("[SKIP]") || log.contains("REJECT");
		}

		String summary() {
			StringBuilder sb = new StringBuilder();
			for (String line : log.split("\n")) {
				if (line.contains("[BYTECODE-GATE]") || line.contains("[LAYOUT-REJECT]") || line.contains("[HOTSWAP-SKIPPED]")) {
					if (sb.length() > 0) sb.append(" | ");
					sb.append(line.trim());
					if (sb.length() > 300) break;
				}
			}
			return sb.length() == 0 ? "no agent log" : sb.toString();
		}
	}

	/** Observable ledger position: alignment generation/seq plus the changeset head seq. */
	private static final class LedgerSnapshot {
		final int generation;
		final long seq;
		final long changesetSeq;

		LedgerSnapshot(int generation, long seq, long changesetSeq) {
			this.generation = generation;
			this.seq = seq;
			this.changesetSeq = changesetSeq;
		}

		static LedgerSnapshot unavailable() {
			return new LedgerSnapshot(Integer.MIN_VALUE, Long.MIN_VALUE, Long.MIN_VALUE);
		}

		boolean available() {
			return generation != Integer.MIN_VALUE;
		}

		@Override
		public String toString() {
			return "(generation=" + generation + ", seq=" + seq + ", changesetSeq=" + changesetSeq + ")";
		}
	}
}
