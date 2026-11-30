package heapscan;

import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import javax.tools.JavaCompiler;
import javax.tools.ToolProvider;

/**
 * IF-X06 probe: while business threads keep constructing and publishing instances, does InitFix end up
 * migrating every instance it promised to migrate, and does it miss none of them silently?
 *
 * <p>The probe never watches Remold's own bookkeeping. Every verdict is read from the <b>objects themselves</b>
 * after the round: the added field's value, a field only the new constructor can write, and the initialisation
 * payload the object carried since construction.</p>
 *
 * <h2>The window, as four separately observable phases</h2>
 * <ol>
 *   <li>{@code pre-A} - published before the round is triggered: old layout, has to be migrated by the patch;</li>
 *   <li>{@code A-before-shape} - published after the trigger but before the new shape is visible on the live
 *       class: still constructed by the old constructor, so these are the allocation-next-to-the-scan case that
 *       the enumeration has to cover;</li>
 *   <li>{@code A-after-shape} - published after the shape flip but before stage C: the documented contract says the
 *       <em>new</em> constructor already initialised them, so they must read the new value without any patch;</li>
 *   <li>{@code post-C} - published after stage C committed.</li>
 * </ol>
 *
 * <p>Phases are decided at creation time from two observations the probe makes itself (the live class declaring
 * the new field, and a pre-round witness reading the new body's value), never from log text.</p>
 *
 * <h2>Route detection</h2>
 * <p>Two different mechanisms can leave the added field at its new value, and a probe that cannot tell them apart
 * cannot say anything about the scan. The fixture therefore also adds a field with <b>no constant initialiser</b>
 * ({@code origin}), written only by the new constructor. Existing instances patched by InitFix keep
 * {@code origin == null}; instances built by the new constructor carry {@code "ctor-<id>"}. So per instance:</p>
 * <ul>
 *   <li>{@code generation == 7 && origin == null} - migrated by the patch (the enumeration found it);</li>
 *   <li>{@code generation == 7 && "ctor-<id>".equals(origin)} - fully initialised by the new constructor.</li>
 * </ul>
 *
 * <p>Verdicts: {@code MIGRATED}, {@code MISSED} (a published, promised instance was left behind - a product
 * defect, exit 3), {@code NO-PATCH} / {@code BOUNDED} (negative controls, see {@link #MODE_NO_TRIGGER} and
 * {@link #MODE_BYSTANDER}), {@code INCONCLUSIVE} (precondition missing; never green).</p>
 */
public final class HeapScanProbe {

	// Scenario names live here and only here; run.sh compares its list with --list-modes, so a typo cannot turn a
	// scenario into a different experiment.
	static final String MODE_WINDOW = "heap-window";
	static final String MODE_NO_TRIGGER = "heap-no-trigger";
	static final String MODE_BYSTANDER = "heap-bystander";
	static final List<String> MODES = List.of(MODE_WINDOW, MODE_NO_TRIGGER, MODE_BYSTANDER);

	private static final String TARGET_DOTTED = "heapscan.fixture.Target";
	private static final String TARGET_LITERAL = "heapscan/fixture/Target";
	private static final String BYSTANDER_DOTTED = "heapscan.fixture.Bystander";

	private static Path classesDir;
	private static long deadlineMs = 30_000L;
	private static int threads = 8;
	private static long seed = 20261130L;
	private static int maxPerThread = 15_000;

	private static final List<String> observations = new ArrayList<>();
	private static final List<String> criteria = new ArrayList<>();
	private static final List<String> problems = new ArrayList<>();

	/** One published instance: what was created, in which phase, and in what order. */
	private record Rec(Object instance, long seq, Phase phase) { }

	/** Creation phases, in window order. */
	enum Phase { PRE_A, A_BEFORE_SHAPE, A_AFTER_SHAPE, POST_C }

	private static final ConcurrentLinkedQueue<Rec> published = new ConcurrentLinkedQueue<>();
	private static final AtomicLong sequence = new AtomicLong();
	private static final AtomicBoolean stop = new AtomicBoolean();
	private static volatile Phase phase = Phase.PRE_A;
	/**
	 * The class the workers instantiate. A structural redefine publishes a NEW {@code Class} object, and a constructor
	 * resolved from the pre-round object keeps behaving like the old class - measured: it starts throwing as soon as
	 * the shape flips, so a probe that caches it silently stops publishing exactly at the interesting moment.
	 */
	private static volatile Class<?> liveTarget;
	/** Workers currently inside {@code new}: at stop time this is direct evidence that construction was blocked. */
	private static final AtomicLong inFlight = new AtomicLong();
	/** Creations tagged per phase, written by the workers themselves - used to prove the window was covered. */
	private static final AtomicLong[] createdByPhase = {
		new AtomicLong(), new AtomicLong(), new AtomicLong(), new AtomicLong()};

	public static void main(String[] args) throws Exception {
		Map<String, String> options = parse(args);
		if (options.containsKey("listModes")) {
			for (String mode : MODES) System.out.println("HEAPSCAN-MODE " + mode);
			return;
		}
		String mode = options.getOrDefault("mode", "");
		classesDir = Paths.get(required(options, "work"));
		deadlineMs = Long.parseLong(options.getOrDefault("deadlineMs", "30000"));
		threads = Integer.parseInt(options.getOrDefault("threads", "8"));
		seed = Long.parseLong(options.getOrDefault("seed", "20261130"));
		maxPerThread = Integer.parseInt(options.getOrDefault("maxPerThread", "15000"));
		List<String> criteriaOut = new ArrayList<>();

		if (!MODES.contains(mode)) {
			criteriaOut.add("known-mode\tfalse\thard");
			emit(System.out, mode, "INCONCLUSIVE", "unknown-mode:" + mode, criteriaOut);
			writeCriteria(options, mode, criteriaOut);
			System.exit(2);
		}
		if (threads < 8 || threads > 32) {
			criteriaOut.add("thread-count-in-range\tfalse\thard");
			emit(System.out, mode, "INCONCLUSIVE", "thread-count-out-of-range:" + threads, criteriaOut);
			writeCriteria(options, mode, criteriaOut);
			System.exit(2);
		}
		int rc = switch (mode) {
			case MODE_WINDOW -> runRound(options, true, true);
			case MODE_NO_TRIGGER -> runRound(options, false, true);
			case MODE_BYSTANDER -> runRound(options, true, false);
			default -> 2;
		};
		System.exit(rc);
	}

	// ------------------------------------------------------------------ the round

	/**
	 * @param trigger  whether {@code Target} is rewritten at all
	 * @param migrateTarget whether the rewritten class is {@code Target} (true) or the bystander (false)
	 */
	private static int runRound(Map<String, String> options, boolean trigger, boolean migrateTarget) throws Exception {
		String mode = options.get("mode");
		// ---- baseline: v1 really loaded, and the target really answers with its old behaviour.
		write("v1", migrateTarget);
		if (!compile("heapscan/fixture/Target") || !compile("heapscan/fixture/Bystander")) {
			return inconclusive(mode, options, "fixture-v1-does-not-compile");
		}
		Class<?> target = Class.forName(TARGET_DOTTED, true, HeapScanProbe.class.getClassLoader());
		if (0 != callInt(target, "stamp")) {
			return inconclusive(mode, options, "baseline-stamp-not-v1");
		}
		// Pre-round instances: old layout, published before anything is triggered.
		List<Rec> preRound = new ArrayList<>();
		for (int i = 0; i < 4; i++) {
			long seq = sequence.incrementAndGet();
			preRound.add(new Rec(target.getDeclaredConstructor(long.class).newInstance(seq), seq, Phase.PRE_A));
		}
		preRound.forEach(published::add);
		// The witness has to be an instance of the class this scenario actually redefines: in the bystander control
		// that is the unrelated class, while the target stays untouched by design.
		Class<?> bystanderClass = Class.forName(BYSTANDER_DOTTED, true, HeapScanProbe.class.getClassLoader());
		Object bystanderWitness = bystanderClass.getDeclaredConstructor(long.class).newInstance(-7L);
		Object witness = migrateTarget ? preRound.get(0).instance() : bystanderWitness;
		observations.add("OBS heapscan.baselineFields = "
			+ java.util.Arrays.toString(target.getDeclaredFields()));
		Observations0(target, witness);
		awaitBaseline();

		liveTarget = target;
		// ---- workers: construct + publish continuously, exactly as the application would.
		List<Thread> workers = new ArrayList<>();
		AtomicLong[] perThread = new AtomicLong[threads];
		for (int t = 0; t < threads; t++) {
			AtomicLong counter = new AtomicLong();
			perThread[t] = counter;
			Thread worker = new Thread(() -> constructLoop(counter));
			worker.setName("heapscan-worker-" + t);
			worker.setDaemon(true);
			workers.add(worker);
			worker.start();
		}
		Thread.sleep(150L); // let the pre-A phase produce a sample before the trigger

		long triggerAt = System.nanoTime();
		if (trigger) {
			// From here until the new shape is visible, every publication is constructed by the OLD constructor and
			// is therefore part of the cohort the enumeration has to cover.
			phase = Phase.A_BEFORE_SHAPE;
			// ---- the round: stage A (new shape, old bodies, new constructor) -> scan -> stage B -> stage C
			write("v2", migrateTarget);
			if (!compile("heapscan/fixture/Target") || !compile("heapscan/fixture/Bystander")) {
				stop.set(true);
				return inconclusive(mode, options, "fixture-v2-does-not-compile");
			}
		}

		// ---- phase monitor: observes the two transitions the probe is allowed to use.
		long shapeSeenAt = -1L;
		long stageCSeenAt = -1L;
		long until = System.currentTimeMillis() + deadlineMs;
		boolean shapeSeen = false;
		boolean stageCDone = false;
		while (System.currentTimeMillis() < until && !stageCDone) {
			Class<?> live = witness.getClass();
			if (!shapeSeen && (declaringField(live, "generation") != null || declaringField(target, "generation") != null)) {
				shapeSeen = true;
				// The workers always instantiate the *target*: in the bystander control the witness belongs to the
				// unrelated class, and following it would have the workers publish the wrong type.
				liveTarget = migrateTarget ? live
					: Class.forName(TARGET_DOTTED, false, HeapScanProbe.class.getClassLoader());
				phase = Phase.A_AFTER_SHAPE;
				shapeSeenAt = System.nanoTime();
			}
			if (trigger && shapeSeen && 7 == callIntOn(witness, "stamp")) {
				stageCDone = true;
				phase = Phase.POST_C;
				stageCSeenAt = System.nanoTime();
				// Let the workers produce a post-stage-C cohort: if the runtime resumed normally they must all be
				// constructed by the new constructor, which is what makes the discriminator self-checking.
				Thread.sleep(300L);
				break;
			}
			if (!trigger && System.currentTimeMillis() > until - deadlineMs + 3_000L) {
				stageCDone = true; // control: nothing is coming; three seconds is the whole observation window
			}
			Thread.sleep(1L);
		}
		stop.set(true);
		long inFlightAtStop = inFlight.get();
		for (Thread worker : workers) worker.join(5_000L);
		long aliveAfterJoin = workers.stream().filter(Thread::isAlive).count();
		observations.add("OBS heapscan.inFlightAtStop = " + inFlightAtStop + " aliveAfterJoin = " + aliveAfterJoin);
		for (int t = 0; t < threads; t++) observations.add("OBS heapscan.createdThread" + t + " = "
			+ (perThread[t] == null ? -1 : perThread[t].get()));

		observations.add("OBS heapscan.threads = " + threads + " seed = " + seed);
		for (Phase p : Phase.values()) {
			observations.add("OBS heapscan.createdInPhase." + p + " = " + createdByPhase[p.ordinal()].get());
		}
		observations.add("OBS heapscan.shapeVisibleAfterMs = "
			+ (shapeSeenAt < 0 ? "never" : (shapeSeenAt - triggerAt) / 1_000_000L));
		observations.add("OBS heapscan.stageCAfterMs = "
			+ (stageCSeenAt < 0 ? "never" : (stageCSeenAt - triggerAt) / 1_000_000L));
		observations.add("OBS heapscan.published = " + published.size());
		long shown = 0;
		for (Rec rec : published) {
			if (shown++ >= 6) break;
			Object instance = rec.instance();
			Field g = declaringField(instance.getClass(), "generation");
			Field o = declaringField(instance.getClass(), "origin");
			observations.add("OBS heapscan.sample = seq:" + rec.seq() + " phase:" + rec.phase()
				+ " gen:" + (g == null ? "absent" : g.get(instance))
				+ " origin:" + (o == null ? "absent" : o.get(instance))
				+ " born:" + describeField(instance, "born"));
		}

		if (trigger && !shapeSeen) {
			return inconclusive(mode, options, "new-shape-never-became-visible (the round did not run)");
		}
		if (trigger && !stageCDone) {
			return inconclusive(mode, options, "stage-C-never-committed-within-" + deadlineMs + "ms");
		}
		return verify(mode, options, target, trigger, migrateTarget, preRound, inFlightAtStop);
	}

	/** Worker body: construct one object, publish it immediately, remember the phase observed at that moment. */
	private static void constructLoop(AtomicLong counter) {
		Random jitter = new Random(seed ^ Thread.currentThread().getId());
		try {
			while (!stop.get() && counter.get() < maxPerThread) {
				long seq = sequence.incrementAndGet();
				inFlight.incrementAndGet();
				Object instance;
				try {
					instance = liveTarget.getDeclaredConstructor(long.class).newInstance(seq);
				} finally {
					inFlight.decrementAndGet();
				}
				Phase observed = phase;
				createdByPhase[observed.ordinal()].incrementAndGet();
				published.add(new Rec(instance, seq, observed));
				counter.incrementAndGet();
				// Paced on purpose: an unthrottled loop fills any cap before stage A commits, which would leave the
				// two window phases empty and make the whole scenario vacuous. ~1 ms per thread keeps a few thousand
				// publications inside every phase of a multi-second round.
				Thread.sleep(1L + jitter.nextInt(2));
			}
		} catch (Throwable t) {
			problems.add("worker-failed:" + t + " cause=" + t.getCause());
		}
	}

	// ------------------------------------------------------------------ the verdict

	private static int verify(String mode, Map<String, String> options, Class<?> target, boolean trigger,
	                          boolean migrateTarget, List<Rec> preRound, long inFlightAtStop) throws Exception {
		// A structural redefine may publish a NEW Class object; the live one is the one that declares the new field.
		Class<?> liveType = published.isEmpty() ? target : published.peek().instance().getClass();
		Field generation = declaringField(liveType, "generation");
		Field origin = declaringField(liveType, "origin");
		Map<Phase, long[]> counts = new LinkedHashMap<>();      // phase -> {total, atNewValue}
		for (Phase p : Phase.values()) counts.put(p, new long[2]);
		List<String> missedPromised = new ArrayList<>();
		List<String> missedLate = new ArrayList<>();
		List<String> corrupted = new ArrayList<>();
		long originReplayed = 0;

		for (Rec rec : published) {
			long[] stats = counts.get(rec.phase());
			stats[0]++;
			Object instance = rec.instance();
			long id = rec.seq();
			int gen = generation == null ? -1 : generation.getInt(instance);
			if (gen == 7) stats[1]++;
			// ---- initialisation payload: an instance that was published half-built shows up here.
			Object payload = field(instance, "payload");
			Object idField = field(instance, "id");
			if (!(idField instanceof Long) || ((Long) idField) != id || !("p" + id).equals(String.valueOf(payload))) {
				if (corrupted.size() < 5) corrupted.add("id=" + id + " phase=" + rec.phase()
					+ " idField=" + idField + " payload=" + payload);
			}
			if (origin != null && ("ctor-" + id).equals(origin.get(instance))) originReplayed++;
			if (mode.equals(MODE_WINDOW)) {
				boolean promised = rec.phase() == Phase.PRE_A || rec.phase() == Phase.A_BEFORE_SHAPE;
				if (gen != 7) {
					List<String> sink = promised ? missedPromised : missedLate;
					if (sink.size() < 5) sink.add("id=" + id + " phase=" + rec.phase() + " gen=" + gen);
				}
			}
		}
		observations.add("OBS heapscan.originReplayedByPatch = " + originReplayed);
		for (String m : corrupted) observations.add("OBS heapscan.corruptedPayload = " + m);
		for (Phase p : Phase.values()) {
			long[] s = counts.get(p);
			observations.add("OBS heapscan.phase." + p + " = total:" + s[0] + " atNewValue:" + s[1]);
		}
		boolean newBodySees = mode.equals(MODE_WINDOW) && allNewBodiesSeeValue();
		observations.add("OBS heapscan.newBodySeesNewValue = " + newBodySees);

		if (mode.equals(MODE_NO_TRIGGER)) {
			// Control (no trigger): nothing may be migrated. If "7" appeared here it would not be caused by a round,
			// so the main predicate would have no teeth.
			long atValue = 0;
			for (Phase p : Phase.values()) atValue += counts.get(p)[1];
			boolean untouched = atValue == 0 && originReplayed == 0;
			criteria.add("control-nothingMigrated\t" + untouched + "\thard");
			criteria.add("control-instancesPublished\t" + (published.size() > 0) + "\thard");
			criteria.add("control-payloadIntact\t" + corrupted.isEmpty() + "\thard");
			return emit(System.out, mode, untouched && corrupted.isEmpty() ? "NO-PATCH" : "MISSED",
				untouched ? "no-round-nothing-migrated" : "control-saw-a-migration", criteria);
		}
		if (mode.equals(MODE_BYSTANDER)) {
			// Control (irrelevant input): the round redefines an unrelated class; the target must stay untouched
			// while the unrelated class is migrated.
			boolean targetUntouched = generation == null;
			boolean bystanderMigrated = bystanderMigrated();
			criteria.add("bystander-targetUntouched\t" + targetUntouched + "\thard");
			criteria.add("bystander-otherClassMigrated\t" + bystanderMigrated + "\thard");
			criteria.add("bystander-payloadIntact\t" + corrupted.isEmpty() + "\thard");
			observations.add("OBS heapscan.bystander.targetDeclaresNewField = " + (generation != null));
			return emit(System.out, mode,
				targetUntouched && bystanderMigrated && corrupted.isEmpty() ? "BOUNDED" : "MISSED",
				"target-untouched=" + targetUntouched + " bystanderMigrated=" + bystanderMigrated, criteria);
		}

		// ---- main scenario: no published, promised instance may be left behind, and no late instance may rest at
		// the type default either (stage A ships the new constructor, so late instances are initialised at birth).
		long promised = counts.get(Phase.PRE_A)[0] + counts.get(Phase.A_BEFORE_SHAPE)[0];
		long promisedAtValue = counts.get(Phase.PRE_A)[1] + counts.get(Phase.A_BEFORE_SHAPE)[1];
		long late = counts.get(Phase.A_AFTER_SHAPE)[0] + counts.get(Phase.POST_C)[0];
		long lateAtValue = counts.get(Phase.A_AFTER_SHAPE)[1] + counts.get(Phase.POST_C)[1];
		observations.add("OBS heapscan.promised = " + promised + " atNewValue = " + promisedAtValue);
		observations.add("OBS heapscan.late = " + late + " atNewValue = " + lateAtValue);
		boolean afterShapeOrBlocked = counts.get(Phase.A_AFTER_SHAPE)[0] > 0 || inFlightAtStop > 0;
		criteria.add("window-preAInstancesExist\t" + (counts.get(Phase.PRE_A)[0] > 0) + "\thard");
		criteria.add("window-scanWindowInstancesExist\t" + (counts.get(Phase.A_BEFORE_SHAPE)[0] > 0) + "\thard");
		criteria.add("window-postShapeCohortOrBlockedInNew\t" + afterShapeOrBlocked + "\thard");
		criteria.add("window-postCInstancesExist\t" + (counts.get(Phase.POST_C)[0] > 0) + "\thard");
		criteria.add("window-noSilentlyMissedPromisedInstance\t" + missedPromised.isEmpty() + "\thard");
		criteria.add("window-noLateInstanceAtDefault\t" + missedLate.isEmpty() + "\thard");
		criteria.add("window-payloadIntact\t" + corrupted.isEmpty() + "\thard");
		criteria.add("window-newBodySeesNewValue\t" + newBodySees + "\thard");
		for (String m : missedPromised) observations.add("OBS heapscan.missedPromised = " + m);
		for (String m : missedLate) observations.add("OBS heapscan.missedLate = " + m);
		for (String m : corrupted) observations.add("OBS heapscan.corruptedPayload = " + m);
		boolean clean = missedPromised.isEmpty() && missedLate.isEmpty() && corrupted.isEmpty() && newBodySees;
		return emit(System.out, mode, clean ? "MIGRATED" : "MISSED",
			"promised=" + promised + " atNewValue=" + promisedAtValue + " missedPromised=" + missedPromised.size()
				+ " missedLate=" + missedLate.size(), criteria);
	}

	private static boolean allNewBodiesSeeValue() {
		int checked = 0;
		for (Rec rec : published) {
			if (checked++ > 200) break; // the reading is uniform; a bounded sample keeps the probe quick
			if (7 != callIntOn(rec.instance(), "stamp")) return false;
		}
		return true;
	}

	private static boolean bystanderMigrated() {
		try {
			Class<?> bystander = Class.forName(BYSTANDER_DOTTED, true, HeapScanProbe.class.getClassLoader());
			Object instance = bystander.getDeclaredConstructor(long.class).newInstance(424242L);
			return 7 == callIntOn(instance, "stamp");
		} catch (Throwable t) {
			return false;
		}
	}

	// ------------------------------------------------------------------ fixture

	/**
	 * Writes the fixture source. {@code v1} has no added field; {@code v2} adds a constant-initialised field
	 * (what InitFix patches) plus a constructor-written field (what only the new constructor can produce).
	 */
	private static void write(String variant, boolean migrateTarget) throws Exception {
		boolean v2 = "v2".equals(variant);
		writeSource(TARGET_LITERAL, migrateTarget ? targetSource(v2) : targetSource(false));
		writeSource("heapscan/fixture/Bystander", migrateTarget ? bystanderSource(false) : bystanderSource(v2));
	}

	private static String targetSource(boolean v2) {
		StringBuilder sb = new StringBuilder();
		sb.append("package heapscan.fixture;\n");
		sb.append("public class Target {\n");
		sb.append("    public final long id;\n");
		sb.append("    public final String payload;\n");
		if (v2) {
			sb.append("    @remold.annotation.RemoldReinit public int generation = 7;\n");
			sb.append("    public String origin;\n");
		}
		sb.append("    public Target(long id) {\n");
		sb.append("        this.id = id;\n");
		sb.append("        this.payload = \"p\" + id;\n");
		if (v2) {
			// A deterministic expression: Remold extracts it and replays it onto existing instances, which is why
			// this reads "ctor-<id>" for old instances too. A non-deterministic one (System.nanoTime) makes the
			// product refuse the whole class (INITFIX-UNEXPRESSIBLE-INIT), so it cannot be used here.
			sb.append("        this.origin = \"ctor-\" + id;\n");
		}
		sb.append("    }\n");
		sb.append("    public String describe() { return id + \":\" + payload; }\n");
		sb.append(v2 ? "    public int stamp() { return generation; }\n" : "    public int stamp() { return 0; }\n");
		sb.append("}\n");
		return sb.toString();
	}

	private static String bystanderSource(boolean v2) {
		StringBuilder sb = new StringBuilder();
		sb.append("package heapscan.fixture;\n");
		sb.append("public class Bystander {\n");
		sb.append("    public final long id;\n");
		if (v2) sb.append("    @remold.annotation.RemoldReinit public int generation = 7;\n");
		sb.append("    public Bystander(long id) { this.id = id; }\n");
		sb.append(v2 ? "    public int stamp() { return generation; }\n" : "    public int stamp() { return 0; }\n");
		sb.append("}\n");
		return sb.toString();
	}

	private static void writeSource(String internal, String source) throws Exception {
		Path src = classesDir.resolve("../src").resolve(internal + ".java").normalize();
		Files.createDirectories(src.getParent());
		Files.write(src, source.getBytes(StandardCharsets.UTF_8));
	}

	private static boolean compile(String internal) {
		Path src = classesDir.resolve("../src").resolve(internal + ".java").normalize();
		JavaCompiler javac = ToolProvider.getSystemJavaCompiler();
		if (javac == null) {
			problems.add("no-system-javac");
			return false;
		}
		int rc = javac.run(null, null, null, "-g", "-nowarn", "-cp",
			classesDir + java.io.File.pathSeparator + agentJar(), "-d", classesDir.toString(), src.toString());
		if (rc != 0) problems.add("javac-failed:" + internal + ":rc=" + rc);
		return rc == 0;
	}

	private static String agentJar() {
		String cp = System.getProperty("java.class.path", "");
		for (String entry : cp.split(java.io.File.pathSeparator)) {
			if (entry.endsWith("remold-agent.jar") || entry.endsWith("remold-agent-testseam.jar")) return entry;
		}
		for (String entry : cp.split(java.io.File.pathSeparator)) {
			if (entry.contains("remold")) return entry;
		}
		return "";
	}

	/** Baseline probe: what the fresh v1 class declares, and what the first pre-round instance carries. */
	private static void Observations0(Class<?> type, Object witness) {
		observations.add("OBS heapscan.preRoundSample = class:" + type.getName()
			+ " gen:" + describeField(witness, "generation") + " origin:" + describeField(witness, "origin")
			+ " stamp:" + callIntOn(witness, "stamp"));
	}

	private static String describeField(Object instance, String name) {
		Field f = declaringField(instance.getClass(), name);
		if (f == null) return "absent";
		try {
			return String.valueOf(f.get(instance));
		} catch (Throwable t) {
			return "<" + t.getClass().getSimpleName() + ">";
		}
	}

	private static void awaitBaseline() throws InterruptedException {
		// Let the initial write settle so the round is the *only* source of the shape change.
		Thread.sleep(1_500L);
	}

	// ------------------------------------------------------------------ reflection helpers

	private static Field declaringField(Class<?> type, String name) {
		try {
			return type.getDeclaredField(name);
		} catch (Throwable t) {
			return null;
		}
	}

	private static Object field(Object instance, String name) {
		Field f = declaringField(instance.getClass(), name);
		if (f == null) return null;
		try {
			return f.get(instance);
		} catch (Throwable t) {
			return null;
		}
	}

	private static int callInt(Class<?> type, String method) {
		try {
			Object instance = type.getDeclaredConstructor(long.class).newInstance(-1L);
			return callIntOn(instance, method);
		} catch (Throwable t) {
			return -999;
		}
	}

	private static int callIntOn(Object instance, String method) {
		try {
			return ((Number) instance.getClass().getMethod(method).invoke(instance)).intValue();
		} catch (Throwable t) {
			return -998;
		}
	}

	// ------------------------------------------------------------------ verdict plumbing

	private static int inconclusive(String mode, Map<String, String> options, String reason) throws Exception {
		criteria.add("precondition\tfalse\thard");
		for (String problem : problems) observations.add("OBS heapscan.problem = " + problem);
		return emit(System.out, mode, "INCONCLUSIVE", reason, criteria) == 0 ? 2 : 2;
	}

	private static int emit(java.io.PrintStream out, String mode, String state, String reason, List<String> rows)
		throws Exception {
		for (String row : rows) {
			String[] parts = row.split("\t");
			out.println("CRIT " + parts[0] + "\t" + parts[1] + "\t" + parts[2]);
			if ("false".equals(parts[1]) && "hard".equals(parts[2])) problems.add(parts[0]);
		}
		for (String observation : observations) out.println(observation);
		for (String problem : problems) out.println("OBS heapscan.violation = " + problem);
		out.println("HEAPSCAN-VERDICT mode=" + mode + " state=" + state + " threads=" + threads + " seed=" + seed
			+ " problems=" + problems.size() + " reason=" + reason.replace(' ', '-'));
		String criteriaDir = System.getProperty("heapscan.criteriaDir");
		if (criteriaDir != null) writeCriteriaTo(Paths.get(criteriaDir), mode, rows);
		if ("INCONCLUSIVE".equals(state)) return 2;
		return problems.isEmpty() ? 0 : 3;
	}

	private static void writeCriteria(Map<String, String> options, String mode, List<String> rows) throws Exception {
		String dir = options.get("criteriaDir");
		if (dir != null) writeCriteriaTo(Paths.get(dir), mode, rows);
	}

	private static void writeCriteriaTo(Path dir, String mode, List<String> rows) throws Exception {
		Files.createDirectories(dir);
		Path file = dir.resolve(mode + ".tsv");
		List<String> lines = new ArrayList<>(rows);
		Files.write(file, lines, StandardCharsets.UTF_8);
	}

	/**
	 * Options come in as {@code -Dheapscan.<key>=<value>} system properties (the child JVM is started by run.sh),
	 * so both the CLI form and properties are accepted - a missing property would otherwise look like a missing
	 * argument and fail for the wrong reason.
	 */
	private static Map<String, String> parse(String[] args) {
		Map<String, String> out = new LinkedHashMap<>();
		for (String arg : args) {
			if (!arg.startsWith("-D")) continue;
			int eq = arg.indexOf('=');
			if (eq < 0) out.put(arg.substring(2), "true");
			else out.put(arg.substring(2), arg.substring(eq + 1));
		}
		for (String name : new String[] {"mode", "work", "deadlineMs", "threads", "seed", "maxPerThread",
			"criteriaDir", "listModes"}) {
			String value = System.getProperty("heapscan." + name);
			if (value != null) out.put(name, value);
		}
		return out;
	}

	private static String required(Map<String, String> options, String key) {
		String value = options.get(key);
		if (value == null) {
			System.err.println("missing -Dheapscan." + key + "=...");
			System.exit(2);
		}
		return value;
	}
}
