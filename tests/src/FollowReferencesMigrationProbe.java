import jdk.internal.misc.Unsafe;
import remold.ref.StageASkeleton;
import remold.util.LibTool;

import javax.tools.DiagnosticCollector;
import javax.tools.FileObject;
import javax.tools.ForwardingJavaFileManager;
import javax.tools.JavaCompiler;
import javax.tools.JavaFileManager;
import javax.tools.JavaFileObject;
import javax.tools.SimpleJavaFileObject;
import javax.tools.StandardJavaFileManager;
import javax.tools.ToolProvider;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.lang.instrument.ClassDefinition;
import java.lang.instrument.Instrumentation;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Empirical verification probe comparing JVMTI {@code FollowReferences} against Remold's
 * {@code IterateOverInstancesOfClass / IterateThroughHeap + Stage A + Unsafe} path for PR #105
 * (Custom Migration, {@code docs/initfix/15-custom-migration-design.md}).
 *
 * <p>Four paired experiments in the same JVM process:</p>
 * <ol>
 *   <li><b>[1] Same-heap paired snapshot benchmark &amp; equivalence</b>:
 *       {@code IterateOverInstancesOfClass + Unsafe} vs {@code FollowReferences (PrimOnly)},
 *       {@code FollowReferences (Full: Prim+Ref)}, and {@code FollowReferences (Per-Object 1-hop)}
 *       on a populated heap with cyclic object graphs (MIG-X11).</li>
 *   <li><b>[2] Real JBR Stage A + Stage C Custom Migration E2E</b>:
 *       verifies new-field computation and field rename/split using Remold's real
 *       {@link StageASkeleton#buildWithLiveConstructors} + {@link Instrumentation#redefineClasses}
 *       + {@code LibTool.getInstances} + {@code Unsafe} conditional CAS (no {@code FollowReferences}).</li>
 *   <li><b>[3] Concurrency window proof (MIG-X07 TOCTOU)</b>:
 *       proves {@code FollowReferences} STW eliminates intra-snapshot tearing at P1,
 *       yet still produces stale writes across the {@code P1 -> P2 -> T2} window.</li>
 *   <li><b>[4] GC root / stack local / monitor blindspot proof</b>:
 *       proves {@code FollowReferences} reports {@code referrer_tag_ptr == null} for stack locals and
 *       monitors, so object-replacement migration causes split-brain identity and broken locks.</li>
 * </ol>
 */
public final class FollowReferencesMigrationProbe {

	private static final Unsafe UNSAFE = Unsafe.getUnsafe();
	private static int failures;

	/** Background heap filler to simulate realistic object graph density (~400k+ ref edges). */
	@SuppressWarnings("unused")
	private static final class BgNode {
		final int id;
		final String label;
		BgNode next;
		Object[] children;

		BgNode(int id, String label) {
			this.id = id;
			this.label = label;
		}
	}

	/** Benchmark target matching PR #105's PlayerData plus cyclic partner (MIG-X11). */
	@SuppressWarnings("unused")
	private static final class BenchPlayer {
		int level;
		int experience;
		String name;
		Object payload;
		BenchPlayer partner;

		BenchPlayer(int level, int experience, String name, Object payload) {
			this.level = level;
			this.experience = experience;
			this.name = name;
			this.payload = payload;
		}
	}

	/** Immutable snapshot used by both Unsafe and FollowReferences paths in [1]. */
	private record BenchSnapshot(int level, int experience, String name, Object payload, BenchPlayer partner) { }

	/** Concurrent mutation target for [3] (MIG-X07 TOCTOU proof). */
	@SuppressWarnings("unused")
	private static final class LiveCounter {
		int level;
		int experience;
		long totalExperience;
	}

	/** Heap holder for [4] (GC root blindspot proof). */
	private static final class HeapHolder {
		volatile Object ref;
	}

	/** Lockable identity target for [4]. */
	private static final class LockTarget {
		final String tag;

		LockTarget(String tag) {
			this.tag = tag;
		}
	}

	// Keep background heap reachable for the entire benchmark phase.
	private static BgNode[] backgroundHeap;

	public static void main(String[] args) throws Exception {
		System.out.println("=== FollowReferences vs Stage A + Unsafe Custom Migration Probe ===");
		System.out.printf(Locale.ROOT, "   java.version=%s  vm=%s  libtool=%s%n",
			System.getProperty("java.version"),
			System.getProperty("java.vm.name"),
			System.getProperty("remold.path.libtool", "<default>"));

		check("native LibTool must initialize", LibTool.initialized() || LibTool.tryInit());
		check("P05Agent instrumentation must be attached", P05Agent.instrumentation() != null);
		check("initial taggedObjectCount must be 0", LibTool.taggedObjectCount() == 0);

		runExperiment1Benchmark();
		runExperiment2RealStageAMigration();
		runExperiment3ConcurrencyToctou();
		runExperiment4RootBlindspot();

		check("final taggedObjectCount must be 0", LibTool.taggedObjectCount() == 0);
		System.out.println("\n=== PROBE SUMMARY: "
			+ (failures == 0 ? "ALL CHECKS PASSED" : failures + " CHECK(S) FAILED") + " ===");
		if (failures != 0) {
			System.exit(1);
		}
	}

	// =========================================================================
	// [1] Paired same-heap snapshot benchmark & equivalence
	// =========================================================================

	private static void runExperiment1Benchmark() throws Exception {
		System.out.println("\n--- [1] Paired Same-Heap Snapshot Benchmark (200k background nodes) ---");
		final int bgCount = 200_000;
		backgroundHeap = new BgNode[bgCount];
		for (int i = 0; i < bgCount; i++) {
			BgNode node = new BgNode(i, "bg-" + i);
			if (i > 0) {
				node.next = backgroundHeap[i - 1];
			}
			if ((i & 3) == 0) {
				node.children = new Object[] { node.label, node.next };
			}
			backgroundHeap[i] = node;
		}

		// Warm up class metadata & field offsets.
		final Field fLevel = BenchPlayer.class.getDeclaredField("level");
		final Field fExp = BenchPlayer.class.getDeclaredField("experience");
		final Field fName = BenchPlayer.class.getDeclaredField("name");
		final Field fPayload = BenchPlayer.class.getDeclaredField("payload");
		final Field fPartner = BenchPlayer.class.getDeclaredField("partner");
		final long offLevel = UNSAFE.objectFieldOffset(fLevel);
		final long offExp = UNSAFE.objectFieldOffset(fExp);
		final long offName = UNSAFE.objectFieldOffset(fName);
		final long offPayload = UNSAFE.objectFieldOffset(fPayload);
		final long offPartner = UNSAFE.objectFieldOffset(fPartner);

		int[] sizes = { 100, 1_000, 5_000 };
		final int warmupRounds = 2;
		final int measureRounds = 7;

		List<BenchPlayer> players = new ArrayList<>(5_000);
		for (int n : sizes) {
			while (players.size() < n) {
				int idx = players.size();
				players.add(new BenchPlayer(idx + 1, (idx + 1) * 100, "player-" + idx, new Object()));
			}
			// Wire cyclic references (MIG-X11: partner forms a ring + self-loop on element 0).
			for (int i = 0; i < n; i++) {
				players.get(i).partner = (i == 0) ? players.get(0) : players.get((i + 1) % n);
			}
			System.out.printf(Locale.ROOT, "%n[1] Target N=%d (background=%d nodes, cycles=true)%n", n, bgCount);

			// First verify 100% data equivalence (anti-spin) and field_index mapping.
			Map<BenchPlayer, BenchSnapshot> unsafeSnap = snapshotViaIterateAndUnsafe(
				offLevel, offExp, offName, offPayload, offPartner, new long[3]);
			check("[1] Unsafe snapshot must capture all " + n + " players", unsafeSnap.size() == n);

			long[] primOnlyStats = new long[9];
			Object[] primOnlyPack = LibTool.followReferencesSnapshotProbe(BenchPlayer.class, false, primOnlyStats);
			check("[1] FR-PrimOnly must leave 0 lingering tags", LibTool.taggedObjectCount() == 0);
			check("[1] FR-PrimOnly captures 0 reference fields (klass filters referree, not referrer)",
				primOnlyStats[7] == 0);

			long[] fullStats = new long[9];
			Object[] fullPack = LibTool.followReferencesSnapshotProbe(BenchPlayer.class, true, fullStats);
			check("[1] FR-Full must leave 0 lingering tags", LibTool.taggedObjectCount() == 0);
			Map<BenchPlayer, BenchSnapshot> frSnap = decodeFollowSnapshot(fullPack);
			check("[1] FR-Full snapshot count must equal N=" + n + " (got " + frSnap.size() + ")",
				frSnap.size() == n);
			verifyExactEquivalence(n, players, unsafeSnap, frSnap);

			// Paired alternating rounds (same JVM, same heap).
			long[] unsafeTotal = new long[measureRounds];
			long[] unsafeEnum = new long[measureRounds];
			long[] unsafeRead = new long[measureRounds];

			long[] frPrimTotal = new long[measureRounds];
			long[] frPrimFollow = new long[measureRounds];
			long[] frPrimCollect = new long[measureRounds];
			long[] frPrimCleanup = new long[measureRounds];

			long[] frFullTotal = new long[measureRounds];
			long[] frFullFollow = new long[measureRounds];
			long[] frFullCollect = new long[measureRounds];
			long[] frFullCleanup = new long[measureRounds];
			long lastTotalRefCallbacks = 0;
			long lastMatchedRefFields = 0;
			long lastFullTagsAssigned = 0;
			long lastPrimTagsAssigned = 0;

			for (int r = -warmupRounds; r < measureRounds; r++) {
				// (A) IterateOverInstancesOfClass + Unsafe
				long[] uTimings = new long[3];
				Map<BenchPlayer, BenchSnapshot> uMap = snapshotViaIterateAndUnsafe(
					offLevel, offExp, offName, offPayload, offPartner, uTimings);
				if (uMap.size() != n) fail("[1] Unsafe round count mismatch");

				// (B) FollowReferences (PrimOnly)
				long[] pStats = new long[9];
				long pStart = System.nanoTime();
				Object[] pPack = LibTool.followReferencesSnapshotProbe(BenchPlayer.class, false, pStats);
				long pEnd = System.nanoTime();
				if (((Object[]) pPack[0]).length != n) fail("[1] FR-PrimOnly round count mismatch");

				// (C) FollowReferences (Full: Prim+Ref)
				long[] fStats = new long[9];
				long fStart = System.nanoTime();
				Object[] fPack = LibTool.followReferencesSnapshotProbe(BenchPlayer.class, true, fStats);
				long fEnd = System.nanoTime();
				if (((Object[]) fPack[0]).length != n) fail("[1] FR-Full round count mismatch");

				if (r >= 0) {
					unsafeTotal[r] = uTimings[0];
					unsafeEnum[r] = uTimings[1];
					unsafeRead[r] = uTimings[2];

					frPrimTotal[r] = pEnd - pStart;
					frPrimFollow[r] = pStats[0];
					frPrimCollect[r] = pStats[1];
					frPrimCleanup[r] = pStats[3];
					lastPrimTagsAssigned = pStats[8];

					frFullTotal[r] = fEnd - fStart;
					frFullFollow[r] = fStats[0];
					frFullCollect[r] = fStats[1];
					frFullCleanup[r] = fStats[3];
					lastTotalRefCallbacks = fStats[6];
					lastMatchedRefFields = fStats[7];
					lastFullTagsAssigned = fStats[8];
				}
			}

			printLatencyLine("Iterate+Unsafe (all 5 fields)", unsafeTotal,
				"enum=" + fmtMs(median(unsafeEnum)) + ", unsafeRead=" + fmtMs(median(unsafeRead))
				+ ", buckets<=64");
			printLatencyLine("FR-PrimOnly    (2 prim only) ", frPrimTotal,
				"followSTW=" + fmtMs(median(frPrimFollow))
				+ ", getObjs=" + fmtMs(median(frPrimCollect))
				+ ", clean=" + fmtMs(median(frPrimCleanup))
				+ ", tags=" + lastPrimTagsAssigned);
			printLatencyLine("FR-Full        (all 5 fields)", frFullTotal,
				"followSTW=" + fmtMs(median(frFullFollow))
				+ ", getObjs=" + fmtMs(median(frFullCollect))
				+ ", clean=" + fmtMs(median(frFullCleanup))
				+ ", tags=" + lastFullTagsAssigned
				+ ", refCallbacks=" + lastTotalRefCallbacks + " (matched=" + lastMatchedRefFields + ")");

			check("[1] FR-Full must observe full-heap edge callback storm (refCallbacks >> matchedRefFields)",
				lastTotalRefCallbacks > lastMatchedRefFields * 5);
			check("[1] FR-Full tag inflation must exceed instance count N (tags=" + lastFullTagsAssigned + ")",
				lastFullTagsAssigned > n * 2L);
			check("[1] zero lingering tags after N=" + n + " rounds", LibTool.taggedObjectCount() == 0);
		}

		// (D) Per-object 1-hop FollowReferences(initial_object) control on N=50 and N=200.
		System.out.println("\n[1d] Per-Object 1-hop FollowReferences(initial_object) control:");
		for (int m : new int[] { 50, 200 }) {
			Object[] arr = players.subList(0, m).toArray(new Object[0]);
			long[] perObjTotal = new long[5];
			long lastPrims = 0;
			long lastRefs = 0;
			for (int r = -1; r < 5; r++) {
				long[] stats = new long[4];
				int err = LibTool.followReferencesPerObjectProbe(arr, stats);
				check("[1d] per-object FollowReferences must succeed (err=" + err + ")", err == 0);
				if (r >= 0) {
					perObjTotal[r] = stats[0];
					lastPrims = stats[2];
					lastRefs = stats[3];
				}
			}
			double medMs = median(perObjTotal) / 1_000_000.0;
			System.out.printf(Locale.ROOT,
				"   PerObject-FR (N=%3d): total min=%.2fms  median=%.2fms  max=%.2fms  (%.3fms/instance, prims=%d, refs=%d)%n",
				m, min(perObjTotal) / 1e6, medMs, max(perObjTotal) / 1e6, medMs / m, lastPrims, lastRefs);
			check("[1d] per-object 1-hop must visit 2*N prim fields", lastPrims == 2L * m);
			check("[1d] per-object 1-hop must visit 3*N ref fields", lastRefs == 3L * m);
		}

		// Release benchmark heap before subsequent experiments.
		players.clear();
		backgroundHeap = null;
		System.gc();
	}

	private static Map<BenchPlayer, BenchSnapshot> snapshotViaIterateAndUnsafe(
		long offLevel, long offExp, long offName, long offPayload, long offPartner, long[] outTimings
	) {
		long t0 = System.nanoTime();
		Object[] raw = LibTool.getInstances(BenchPlayer.class);
		long t1 = System.nanoTime();
		IdentityHashMap<BenchPlayer, BenchSnapshot> map = new IdentityHashMap<>(raw.length * 2);
		for (Object o : raw) {
			BenchPlayer p = (BenchPlayer) o;
			int lvl = UNSAFE.getInt(p, offLevel);
			int exp = UNSAFE.getInt(p, offExp);
			String name = (String) UNSAFE.getReference(p, offName);
			Object payload = UNSAFE.getReference(p, offPayload);
			BenchPlayer partner = (BenchPlayer) UNSAFE.getReference(p, offPartner);
			map.put(p, new BenchSnapshot(lvl, exp, name, payload, partner));
		}
		long t2 = System.nanoTime();
		outTimings[0] = t2 - t0;
		outTimings[1] = t1 - t0;
		outTimings[2] = t2 - t1;
		return map;
	}

	/**
	 * Decodes native FollowReferences snapshot arrays into per-instance BenchSnapshot.
	 * Note: JVMTI field_index is ordered by class hierarchy declaration order (0..4 for BenchPlayer).
	 */
	private static Map<BenchPlayer, BenchSnapshot> decodeFollowSnapshot(Object[] pack) {
		Object[] instances = (Object[]) pack[0];
		long[] prims = (long[]) pack[1];
		int[] refMeta = (int[]) pack[2];
		Object[] refObjs = (Object[]) pack[3];

		int m = instances.length;
		int[] levels = new int[m];
		int[] exps = new int[m];
		String[] names = new String[m];
		Object[] payloads = new Object[m];
		BenchPlayer[] partners = new BenchPlayer[m];

		// BenchPlayer has no superclass fields (extends Object), so JVMTI field indices are:
		// 0: level (int), 1: experience (int), 2: name (String), 3: payload (Object), 4: partner (BenchPlayer)
		for (int i = 0; i < prims.length; i += 3) {
			int instIdx = (int) prims[i];
			int fieldIdx = (int) prims[i + 1];
			long bits = prims[i + 2];
			if (fieldIdx == 0) levels[instIdx] = (int) bits;
			else if (fieldIdx == 1) exps[instIdx] = (int) bits;
		}
		for (int i = 0; i < refMeta.length; i += 3) {
			int instIdx = refMeta[i];
			int fieldIdx = refMeta[i + 1];
			int refIdx = refMeta[i + 2];
			Object val = refObjs[refIdx];
			if (fieldIdx == 2) names[instIdx] = (String) val;
			else if (fieldIdx == 3) payloads[instIdx] = val;
			else if (fieldIdx == 4) partners[instIdx] = (BenchPlayer) val;
		}

		IdentityHashMap<BenchPlayer, BenchSnapshot> map = new IdentityHashMap<>(m * 2);
		for (int i = 0; i < m; i++) {
			BenchPlayer p = (BenchPlayer) instances[i];
			map.put(p, new BenchSnapshot(levels[i], exps[i], names[i], payloads[i], partners[i]));
		}
		return map;
	}

	private static void verifyExactEquivalence(
		int n, List<BenchPlayer> players,
		Map<BenchPlayer, BenchSnapshot> unsafeSnap,
		Map<BenchPlayer, BenchSnapshot> frSnap
	) {
		int matched = 0;
		for (BenchPlayer p : players) {
			BenchSnapshot u = unsafeSnap.get(p);
			BenchSnapshot f = frSnap.get(p);
			if (u == null || f == null) {
				fail("[1] Missing player in snapshot (unsafe=" + (u != null) + ", fr=" + (f != null) + ")");
				return;
			}
			if (u.level != f.level || u.experience != f.experience
				|| u.name != f.name || u.payload != f.payload || u.partner != f.partner) {
				fail("[1] Snapshot mismatch: unsafe=" + u + " vs fr=" + f);
				return;
			}
			matched++;
		}
		check("[1] FR-Full and Unsafe snapshots match 100% by value and object identity (" + matched + "/" + n + ")",
			matched == n);
	}

	// =========================================================================
	// [2] Real JBR Stage A + Stage C Custom Migration E2E (no FollowReferences)
	// =========================================================================

	private static void runExperiment2RealStageAMigration() throws Exception {
		System.out.println("\n--- [2] Real JBR Stage A + Stage C Custom Migration E2E (New Field + Rename/Split) ---");
		Instrumentation inst = P05Agent.instrumentation();
		String className = "probe.mig.PlayerRecord";

		String v1Source = """
			package probe.mig;
			public class PlayerRecord {
				public int level;
				public int experience;
				public String rawTag;

				public PlayerRecord(int level, int experience, String rawTag) {
					this.level = level;
					this.experience = experience;
					this.rawTag = rawTag;
				}

				public String describe() {
					return "V1:" + level + ":" + experience + ":" + rawTag;
				}
			}
			""";

		String v2Source = """
			package probe.mig;
			public class PlayerRecord {
				public int level;
				public int experience;
				public long totalExperience;
				public String tagPrefix;
				public String tagSuffix;

				public PlayerRecord(int level, int experience, String rawTag) {
					this.level = level;
					this.experience = experience;
					this.totalExperience = level * 1000L + experience * 3L;
					int sep = rawTag.indexOf(':');
					this.tagPrefix = sep >= 0 ? rawTag.substring(0, sep) : rawTag;
					this.tagSuffix = sep >= 0 ? rawTag.substring(sep + 1) : "";
				}

				public String describe() {
					return "V2:" + level + ":" + experience + ":" + totalExperience + ":" + tagPrefix + "/" + tagSuffix;
				}
			}
			""";

		byte[] v1Bytes = compileSingle(className, v1Source);
		byte[] v2Bytes = compileSingle(className, v2Source);
		byte[] stageABytes = StageASkeleton.buildWithLiveConstructors(v1Bytes, v2Bytes);

		SingleClassLoader loader = new SingleClassLoader(className, v1Bytes);
		Class<?> cls = Class.forName(className, true, loader);
		Constructor<?> ctor = cls.getConstructor(int.class, int.class, String.class);
		Method describe = cls.getMethod("describe");

		final int preCount = 200;
		List<Object> preExisting = new ArrayList<>(preCount);
		for (int i = 0; i < preCount; i++) {
			preExisting.add(ctor.newInstance(i + 1, (i + 1) * 10, "tier" + (i % 5) + ":hero" + i));
		}
		// Baseline before redefine.
		check("[2] V1 baseline describe() must match expected state",
			"V1:1:10:tier0:hero0".equals(describe.invoke(preExisting.get(0))));

		// T1: Stage A redefine (union of old + new fields, old non-ctor methods, live V2 constructor).
		inst.redefineClasses(new ClassDefinition(cls, stageABytes));

		Field fLevel = cls.getDeclaredField("level");
		Field fExp = cls.getDeclaredField("experience");
		Field fRawTag = cls.getDeclaredField("rawTag");
		Field fTotal = cls.getDeclaredField("totalExperience");
		Field fPrefix = cls.getDeclaredField("tagPrefix");
		Field fSuffix = cls.getDeclaredField("tagSuffix");

		// Verify old + new fields physically coexist in Stage A.
		check("[2] Stage A retains old field rawTag alongside new fields",
			fRawTag != null && fTotal != null && fPrefix != null && fSuffix != null);
		check("[2] Stage A keeps V1 describe() active (no read-through NPE on new fields)",
			"V1:1:10:tier0:hero0".equals(describe.invoke(preExisting.get(0))));

		// Window instances created AFTER Stage A use V2 constructor immediately.
		List<Object> windowCreated = new ArrayList<>();
		for (int i = 0; i < 5; i++) {
			windowCreated.add(ctor.newInstance(900 + i, 50, "win:new" + i));
		}
		check("[2] Stage A window-created instance already initialized by V2 ctor",
			fTotal.getLong(windowCreated.get(0)) == 900_150L
				&& "win".equals(fPrefix.get(windowCreated.get(0)))
				&& "new0".equals(fSuffix.get(windowCreated.get(0))));

		// Negative control (before commit): pre-existing instances are still at type zero/null.
		check("[2] Negative control: before commit, pre-existing instances hold default zero/null",
			fTotal.getLong(preExisting.get(0)) == 0L && fPrefix.get(preExisting.get(0)) == null);

		// P1: Capture OldStateSnapshot via IterateOverInstancesOfClass + Unsafe (NO FollowReferences!).
		long offLevel = UNSAFE.objectFieldOffset(fLevel);
		long offExp = UNSAFE.objectFieldOffset(fExp);
		long offRawTag = UNSAFE.objectFieldOffset(fRawTag);
		long offTotal = UNSAFE.objectFieldOffset(fTotal);
		long offPrefix = UNSAFE.objectFieldOffset(fPrefix);
		long offSuffix = UNSAFE.objectFieldOffset(fSuffix);

		Object[] liveInstances = LibTool.getInstances(cls);
		check("[2] LibTool.getInstances finds all 205 instances (200 pre + 5 window)",
			liveInstances.length == preCount + windowCreated.size());

		// P2 + P3 + V1: Pure computation -> declarative MigrationResult -> pre-commit type/field validation.
		Map<Object, Map<String, Object>> plans = new IdentityHashMap<>(liveInstances.length * 2);
		for (Object instObj : liveInstances) {
			int lvl = UNSAFE.getInt(instObj, offLevel);
			int exp = UNSAFE.getInt(instObj, offExp);
			String raw = (String) UNSAFE.getReference(instObj, offRawTag);
			if (raw == null) {
				// Window-created instance: V2 ctor did not populate rawTag; skip migration plan.
				continue;
			}
			long computedTotal = lvl * 1000L + exp * 3L;
			int sep = raw.indexOf(':');
			String pref = sep >= 0 ? raw.substring(0, sep) : raw;
			String suff = sep >= 0 ? raw.substring(sep + 1) : "";
			Map<String, Object> result = new LinkedHashMap<>();
			result.put("totalExperience", computedTotal);
			result.put("tagPrefix", pref);
			result.put("tagSuffix", suff);
			plans.put(instObj, result);
		}

		// MIG-X10 validation control: bad field name or wrong type must be rejected before commit.
		check("[2] MIG-X10 validation rejects unknown target field",
			!validateMigrationResult(cls, Map.of("nonExistentField", 123L)));
		check("[2] MIG-X10 validation rejects incompatible value type",
			!validateMigrationResult(cls, Map.of("totalExperience", "not-a-long")));

		for (Map<String, Object> plan : plans.values()) {
			if (!validateMigrationResult(cls, plan)) {
				fail("[2] Valid migration plan failed V1 validation");
			}
		}

		// T2: Commit via conditional CAS (zero-value guard protects window-created instances).
		int committed = 0;
		for (Map.Entry<Object, Map<String, Object>> entry : plans.entrySet()) {
			Object obj = entry.getKey();
			Map<String, Object> plan = entry.getValue();
			boolean ok1 = UNSAFE.compareAndSetLong(obj, offTotal, 0L, (Long) plan.get("totalExperience"));
			boolean ok2 = UNSAFE.compareAndSetReference(obj, offPrefix, null, plan.get("tagPrefix"));
			boolean ok3 = UNSAFE.compareAndSetReference(obj, offSuffix, null, plan.get("tagSuffix"));
			if (ok1 && ok2 && ok3) committed++;
		}
		check("[2] Conditional CAS committed all 200 pre-existing instances", committed == preCount);

		// T3: Stage C redefine (converges schema to strict V2, drops rawTag, activates V2 methods).
		inst.redefineClasses(new ClassDefinition(cls, v2Bytes));

		boolean rawTagDropped = false;
		try {
			cls.getDeclaredField("rawTag");
		} catch (NoSuchFieldException expected) {
			rawTagDropped = true;
		}
		check("[2] Stage C dropped old renamed/split field rawTag", rawTagDropped);

		// Causal end-state assertions on V2 business method describe().
		int preVerified = 0;
		for (int i = 0; i < preCount; i++) {
			int lvl = i + 1;
			int exp = lvl * 10;
			long expectedTotal = lvl * 1000L + exp * 3L;
			String expected = "V2:" + lvl + ":" + exp + ":" + expectedTotal + ":tier" + (i % 5) + "/hero" + i;
			String actual = (String) describe.invoke(preExisting.get(i));
			if (expected.equals(actual)) preVerified++;
		}
		check("[2] All 200 pre-existing instances observe migrated V2 state (" + preVerified + "/" + preCount + ")",
			preVerified == preCount);

		int winVerified = 0;
		for (int i = 0; i < windowCreated.size(); i++) {
			int lvl = 900 + i;
			String expected = "V2:" + lvl + ":50:" + (lvl * 1000L + 150L) + ":win/new" + i;
			if (expected.equals(describe.invoke(windowCreated.get(i)))) winVerified++;
		}
		check("[2] All 5 Stage-A window instances preserved intact V2 ctor state (" + winVerified + "/5)",
			winVerified == 5);
		System.out.printf(Locale.ROOT,
			"   Stage A -> Migrate(Unsafe) -> Stage C: %d pre-existing migrated + %d window intact, rawTag dropped=true%n",
			preVerified, winVerified);
	}

	private static boolean validateMigrationResult(Class<?> cls, Map<String, Object> plan) {
		for (Map.Entry<String, Object> e : plan.entrySet()) {
			try {
				Field f = cls.getDeclaredField(e.getKey());
				Class<?> ft = f.getType();
				Object val = e.getValue();
				if (ft == long.class && !(val instanceof Long)) return false;
				if (ft == int.class && !(val instanceof Integer)) return false;
				if (!ft.isPrimitive() && val != null && !ft.isInstance(val)) return false;
			} catch (NoSuchFieldException ex) {
				return false;
			}
		}
		return true;
	}

	// =========================================================================
	// [3] Concurrency window proof (MIG-X07 TOCTOU)
	// =========================================================================

	private static void runExperiment3ConcurrencyToctou() throws Exception {
		System.out.println("\n--- [3] Concurrency Window Proof (MIG-X07 TOCTOU with FollowReferences STW) ---");
		LiveCounter target = new LiveCounter();
		target.level = 1;
		target.experience = 100;

		AtomicBoolean running = new AtomicBoolean(true);
		AtomicBoolean paused = new AtomicBoolean(false);
		CountDownLatch mutatorStarted = new CountDownLatch(1);
		Thread mutator = new Thread(() -> {
			mutatorStarted.countDown();
			while (running.get()) {
				if (paused.get()) {
					Thread.yield();
					continue;
				}
				synchronized (target) {
					target.level++;
					target.experience = target.level * 100;
				}
			}
		}, "mig-x07-mutator");
		mutator.setDaemon(true);
		mutator.start();
		check("[3] mutator thread started", mutatorStarted.await(5, TimeUnit.SECONDS));

		// [3a] P1 intra-snapshot consistency under FollowReferences STW.
		int p1Consistent = 0;
		final int p1Trials = 20;
		for (int i = 0; i < p1Trials; i++) {
			long[] stats = new long[9];
			Object[] pack = LibTool.followReferencesSnapshotProbe(LiveCounter.class, false, stats);
			int[] pair = extractCounterPair(pack, target);
			if (pair != null && pair[1] == pair[0] * 100) {
				p1Consistent++;
			}
		}
		check("[3a] FollowReferences STW eliminates P1 intra-snapshot tearing (" + p1Consistent + "/" + p1Trials + ")",
			p1Consistent == p1Trials);

		// [3b] P1 (FollowReferences STW) -> P2 (Java MigrationFunction, 5ms) -> T2 (commit): TOCTOU!
		long offTotal = UNSAFE.objectFieldOffset(LiveCounter.class.getDeclaredField("totalExperience"));
		int staleWrites = 0;
		int liveAdvanceSum = 0;
		final int toctouTrials = 10;
		for (int i = 0; i < toctouTrials; i++) {
			long[] stats = new long[9];
			Object[] pack = LibTool.followReferencesSnapshotProbe(LiveCounter.class, false, stats);
			int[] snap = extractCounterPair(pack, target);
			check("[3b] snapshot must contain target", snap != null);

			// P2: Pure Java MigrationFunction cannot execute inside JVMTI STW callback.
			Thread.sleep(5);
			long computedTotal = snap[0] * 1000L + snap[1];

			// T2: Commit computed value.
			UNSAFE.putLongVolatile(target, offTotal, computedTotal);

			// Observe live state atomically right after commit.
			int liveLevel;
			int liveExp;
			long liveTotal;
			synchronized (target) {
				liveLevel = target.level;
				liveExp = target.experience;
				liveTotal = target.totalExperience;
			}
			long expectedNow = liveLevel * 1000L + liveExp;
			if (liveTotal != expectedNow) {
				staleWrites++;
				liveAdvanceSum += (liveLevel - snap[0]);
			}
		}
		check("[3b] TOCTOU stale writes MUST occur across P1->P2->T2 despite FollowReferences STW ("
			+ staleWrites + "/" + toctouTrials + ")", staleWrites == toctouTrials);

		// [3c] Negative control: pause mutator -> 0 stale writes.
		paused.set(true);
		Thread.sleep(10);
		int controlConsistent = 0;
		for (int i = 0; i < toctouTrials; i++) {
			long[] stats = new long[9];
			Object[] pack = LibTool.followReferencesSnapshotProbe(LiveCounter.class, false, stats);
			int[] snap = extractCounterPair(pack, target);
			Thread.sleep(2);
			long computedTotal = snap[0] * 1000L + snap[1];
			UNSAFE.putLongVolatile(target, offTotal, computedTotal);
			synchronized (target) {
				if (target.totalExperience == target.level * 1000L + target.experience) {
					controlConsistent++;
				}
			}
		}
		running.set(false);
		mutator.join(2000);
		check("[3c] Control (mutator paused): 0 stale writes (" + controlConsistent + "/" + toctouTrials + ")",
			controlConsistent == toctouTrials);
		System.out.printf(Locale.ROOT,
			"   P1 STW tear-free=%d/%d | Active mutator stale writes=%d/%d (avg drift=%d steps) | Paused control consistent=%d/%d%n",
			p1Consistent, p1Trials, staleWrites, toctouTrials, liveAdvanceSum / toctouTrials,
			controlConsistent, toctouTrials);
	}

	private static int[] extractCounterPair(Object[] pack, LiveCounter target) {
		Object[] instances = (Object[]) pack[0];
		long[] prims = (long[]) pack[1];
		int idx = -1;
		for (int i = 0; i < instances.length; i++) {
			if (instances[i] == target) {
				idx = i;
				break;
			}
		}
		if (idx < 0) return null;
		int level = -1;
		int exp = -1;
		for (int i = 0; i < prims.length; i += 3) {
			if ((int) prims[i] != idx) continue;
			int fIdx = (int) prims[i + 1];
			if (fIdx == 0) level = (int) prims[i + 2];
			else if (fIdx == 1) exp = (int) prims[i + 2];
		}
		return new int[] { level, exp };
	}

	// =========================================================================
	// [4] GC Root / Stack Local / Monitor Blindspot Proof
	// =========================================================================

	private static void runExperiment4RootBlindspot() throws Exception {
		System.out.println("\n--- [4] GC Root / Stack Local / Monitor Blindspot Proof ---");
		LockTarget original = new LockTarget("v1-instance");
		HeapHolder holder = new HeapHolder();
		holder.ref = original;

		CountDownLatch lockedAndWaiting = new CountDownLatch(1);
		CountDownLatch releaseWorker = new CountDownLatch(1);
		AtomicReference<Object> workerObservedAfterSwap = new AtomicReference<>();

		Thread worker = new Thread(() -> {
			// Hold `original` in a stack local AND acquire its intrinsic monitor.
			LockTarget stackLocal = (LockTarget) holder.ref;
			synchronized (stackLocal) {
				lockedAndWaiting.countDown();
				try {
					releaseWorker.await(10, TimeUnit.SECONDS);
				} catch (InterruptedException ignored) {
					Thread.currentThread().interrupt();
				}
				workerObservedAfterSwap.set(stackLocal);
			}
		}, "root-blindspot-worker");
		worker.setDaemon(true);
		worker.start();
		check("[4] worker thread acquired monitor on original target",
			lockedAndWaiting.await(5, TimeUnit.SECONDS));

		// Probe native FollowReferences incoming edge classification.
		long[] rootStats = new long[6];
		int err = LibTool.followReferencesRootBlindspotProbe(original, rootStats);
		check("[4] native root blindspot probe must succeed (err=" + err + ")", err == 0);
		Object[] referrers = LibTool.getReferrers(original);

		boolean foundHeapHolder = false;
		for (Object r : referrers) {
			if (r == holder) {
				foundHeapHolder = true;
				break;
			}
		}
		check("[4] positive control: LibTool.getReferrers finds HeapHolder", foundHeapHolder);
		check("[4] FollowReferences sees >=1 heap field edge with non-null referrer_tag_ptr",
			rootStats[0] >= 1);
		check("[4] FollowReferences sees >=1 STACK_LOCAL edge with referrer_tag_ptr == null (observed="
			+ rootStats[1] + ")", rootStats[1] >= 1);

		// Simulate object-replacement migration: rewrite every discovered heap referrer to a new instance.
		LockTarget replacement = new LockTarget("v2-replacement");
		holder.ref = replacement;

		// Proof of broken mutual exclusion: worker STILL holds monitor on `original`,
		// yet another thread immediately acquires monitor on `holder.ref` (`replacement`) concurrently!
		AtomicBoolean concurrentLockAcquired = new AtomicBoolean(false);
		Thread contender = new Thread(() -> {
			synchronized (holder.ref) {
				concurrentLockAcquired.set(true);
			}
		}, "contender-thread");
		contender.start();
		contender.join(2000);
		check("[4] Broken mutual exclusion: contender entered synchronized(holder.ref) while worker still locks original",
			concurrentLockAcquired.get());

		releaseWorker.countDown();
		worker.join(2000);

		// Proof of split-brain identity: worker's stack local remained the old instance.
		check("[4] Split-brain identity: worker stack local still equals original (!= holder.ref)",
			workerObservedAfterSwap.get() == original && holder.ref == replacement && original != replacement);

		System.out.printf(Locale.ROOT,
			"   Incoming edges to target: heapField=%d | null-referrer roots: STACK_LOCAL=%d, JNI_LOCAL=%d, JNI_GLOBAL=%d, MONITOR=%d, OTHER=%d%n",
			rootStats[0], rootStats[1], rootStats[2], rootStats[3], rootStats[4], rootStats[5]);
		System.out.println("   After rewriting heap referrers: splitBrain=true, brokenMutualExclusion=true");
	}

	// =========================================================================
	// Helpers: in-memory javac, classloader, stats, assertions
	// =========================================================================

	private static byte[] compileSingle(String className, String source) throws Exception {
		JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
		if (compiler == null) throw new IllegalStateException("System JavaCompiler is unavailable");
		DiagnosticCollector<JavaFileObject> diags = new DiagnosticCollector<>();
		StandardJavaFileManager std = compiler.getStandardFileManager(diags, Locale.ROOT, StandardCharsets.UTF_8);
		Map<String, ByteArrayOutputStream> out = new LinkedHashMap<>();
		JavaFileManager fm = new ForwardingJavaFileManager<>(std) {
			@Override
			public JavaFileObject getJavaFileForOutput(
				Location location, String name, JavaFileObject.Kind kind, FileObject sibling
			) {
				ByteArrayOutputStream baos = new ByteArrayOutputStream();
				out.put(name, baos);
				return new SimpleJavaFileObject(
					URI.create("mem:///" + name.replace('.', '/') + kind.extension), kind
				) {
					@Override
					public OutputStream openOutputStream() {
						return baos;
					}
				};
			}
		};
		JavaFileObject unit = new SimpleJavaFileObject(
			URI.create("string:///" + className.replace('.', '/') + ".java"), JavaFileObject.Kind.SOURCE
		) {
			@Override
			public CharSequence getCharContent(boolean ignoreEncodingErrors) {
				return source;
			}
		};
		Boolean ok = compiler.getTask(
			null, fm, diags, List.of("-g", "-proc:none"), null, Collections.singletonList(unit)
		).call();
		try {
			fm.close();
		} catch (IOException ignored) { }
		if (!Boolean.TRUE.equals(ok) || !out.containsKey(className)) {
			throw new IllegalStateException("Compilation failed for " + className + ": " + diags.getDiagnostics());
		}
		return out.get(className).toByteArray();
	}

	private static final class SingleClassLoader extends ClassLoader {
		private final String targetName;
		private final byte[] bytes;

		SingleClassLoader(String targetName, byte[] bytes) {
			super(FollowReferencesMigrationProbe.class.getClassLoader());
			this.targetName = targetName;
			this.bytes = bytes;
		}

		@Override
		protected Class<?> findClass(String name) throws ClassNotFoundException {
			if (name.equals(targetName)) {
				return defineClass(name, bytes, 0, bytes.length);
			}
			return super.findClass(name);
		}
	}

	private static void printLatencyLine(String label, long[] nanos, String detail) {
		System.out.printf(Locale.ROOT,
			"   %s: min=%7s  median=%7s  max=%7s  [%s]%n",
			label, fmtMs(min(nanos)), fmtMs(median(nanos)), fmtMs(max(nanos)), detail);
	}

	private static String fmtMs(long ns) {
		return String.format(Locale.ROOT, "%.2fms", ns / 1_000_000.0);
	}

	private static long min(long[] values) {
		long[] copy = Arrays.copyOf(values, values.length);
		Arrays.sort(copy);
		return copy[0];
	}

	private static long median(long[] values) {
		long[] copy = Arrays.copyOf(values, values.length);
		Arrays.sort(copy);
		return copy[copy.length / 2];
	}

	private static long max(long[] values) {
		long[] copy = Arrays.copyOf(values, values.length);
		Arrays.sort(copy);
		return copy[copy.length - 1];
	}

	private static void check(String description, boolean condition) {
		if (!condition) {
			fail(description);
		} else {
			System.out.println("   [OK]   " + description);
		}
	}

	private static void fail(String description) {
		failures++;
		System.err.println("   [FAIL] " + description);
	}
}
