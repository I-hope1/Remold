import remold.migration.MigrationConfig;
import remold.migration.MigrationConfig.RecoveryPolicy;
import remold.migration.MigrationHandle;
import remold.migration.MigrationKey;
import remold.migration.MigrationReport;
import remold.migration.MigrationReport.FailureSeverity;
import remold.migration.MigrationReport.Status;
import remold.migration.MigrationResult;
import remold.migration.RemoldMigrations;
import remold.ref.migration.CustomMigrationEngine;
import remold.ref.migration.CustomMigrationEngine.ExecutionOptions;
import remold.ref.migration.CustomMigrationEngine.GateVerdict;
import remold.ref.migration.CustomMigrationEngine.InstanceCollector;
import remold.ref.migration.CustomMigrationEngine.RedefineOp;
import remold.ref.migration.CustomMigrationEngine.SafetyGate;
import remold.ref.migration.HotSwapCircuitBreaker;
import remold.ref.migration.SchemaFingerprint;
import remold.ref.migration.StageAMigrationSkeleton;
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
import java.lang.ref.WeakReference;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;

/**
 * Composite adversarial torture probe on real JBR 21.0.8 ({@code -XX:+AllowEnhancedClassRedefinition}):
 * <ul>
 *   <li>Two isolated {@link ClassLoader}s ({@code loaderA}, {@code loaderB}) each loading identically named
 *       parent/child classes ({@code probe.adv.Base}, {@code probe.adv.Child extends Base}, {@code probe.adv.Point});</li>
 *   <li>Cyclic object graphs spanning {@code Base <-> Child}, {@code Child <-> Child}, and self-loops;</li>
 *   <li>Heavy C2 JIT warmup (200k iterations) on hot methods in both loaders before migration;</li>
 *   <li>Concurrent object creation thread AND concurrent GC + allocation pressure thread running across
 *       Stage A -> Stage B -> Stage C;</li>
 *   <li>Batch migration where {@code loaderA} succeeds ({@code Base} + {@code Child}) while {@code loaderB}'s
 *       chunked migration commits partial state on the first chunk and then throws exceptions exceeding failure
 *       quota (aborting at Stage A with partial heap state);</li>
 *   <li>Immediate Round 2 hot-swap on both loaders: {@code loaderA} advances {@code Child} V2 -> V3 reading
 *       inherited {@code Base.available} + {@code Child.p}; {@code loaderB} recovers cleanly from its aborted
 *       Stage A to V2;</li>
 *   <li>Finally, drops {@code loaderB} (while retaining all {@link MigrationReport}s and {@code loaderA}) and
 *       verifies full GC unloading of {@code loaderB}, its classes, and its cyclic object graph, while
 *       {@code loaderA} continues executing its C2-warmed V3 hot loop intact.</li>
 * </ul>
 */
public final class AdversarialCompositeMigrationProbe {

	private static final String POINT_NAME = "probe.adv.Point";
	private static final String BASE_NAME = "probe.adv.Base";
	private static final String CHILD_NAME = "probe.adv.Child";
	private static final String HOT_NAME = "probe.adv.HotDriver";

	private static final String POINT_SRC = """
		package probe.adv;
		public final class Point {
			public final float x;
			public final float y;
			public Point(float x, float y) { this.x = x; this.y = y; }
		}
		""";

	private static final String BASE_V1_SRC = """
		package probe.adv;
		public class Base {
			public int balance;
			public int reserved;
			public String owner;
			public Base peer;

			public Base(int balance, int reserved, String owner) {
				this.balance = balance;
				this.reserved = reserved;
				this.owner = owner;
			}

			public long netValue() {
				return (long) balance - (long) reserved;
			}
		}
		""";

	private static final String BASE_V2_SRC = """
		package probe.adv;
		public class Base {
			public long available;
			public long frozen;
			public String owner;
			public Base peer;

			public Base(int balance, int reserved, String owner) {
				this.available = (long) balance - (long) reserved;
				this.frozen = (long) reserved;
				this.owner = owner;
			}

			public long netValue() {
				return available;
			}
		}
		""";

	private static final String CHILD_V1_SRC = """
		package probe.adv;
		public class Child extends Base {
			public float x;
			public float y;
			public Child partner;

			public Child(int balance, int reserved, String owner, float x, float y) {
				super(balance, reserved, owner);
				this.x = x;
				this.y = y;
			}

			public long metric() {
				return netValue() + (long) (x * x + y * y);
			}
		}
		""";

	private static final String CHILD_V2_SRC = """
		package probe.adv;
		public class Child extends Base {
			public Point p;
			public Child partner;

			public Child(int balance, int reserved, String owner, float x, float y) {
				super(balance, reserved, owner);
				this.p = new Point(x, y);
			}

			public long metric() {
				return netValue() + (long) (p.x * p.x + p.y * p.y);
			}
		}
		""";

	private static final String CHILD_V3_SRC = """
		package probe.adv;
		public class Child extends Base {
			public Point p;
			public Child partner;
			public long checksum;

			public Child(int balance, int reserved, String owner, float x, float y) {
				super(balance, reserved, owner);
				this.p = new Point(x, y);
				this.checksum = available * 10L + (long) (p.x + p.y);
			}

			public long metric() {
				return checksum;
			}
		}
		""";

	private static final String HOT_SRC = """
		package probe.adv;
		public final class HotDriver {
			public static long runLoop(Child c, int iters) {
				long sum = 0;
				for (int i = 0; i < iters; i++) {
					sum += c.metric();
				}
				return sum;
			}
		}
		""";

	private static int failures;
	private static Instrumentation inst;

	private static byte[] pointBytes;
	private static byte[] baseV1;
	private static byte[] baseV2;
	private static byte[] childV1;
	private static byte[] childV2;
	private static byte[] childV3;
	private static byte[] hotBytes;

	private static final class World {
		final ClassLoader loader;
		final Class<?> pointCls;
		final Class<?> baseCls;
		final Class<?> childCls;
		final Class<?> hotCls;
		final Constructor<?> childCtor;
		final Method hotRunLoop;
		final List<Object> preBases;
		final List<Object> preChildren;
		final IdentityHashMap<Object, Integer> identityCheck;
		final String[] ownerRefs;

		World(ClassLoader loader, Class<?> pointCls, Class<?> baseCls, Class<?> childCls, Class<?> hotCls,
		      Constructor<?> childCtor, Method hotRunLoop,
		      List<Object> preBases, List<Object> preChildren,
		      IdentityHashMap<Object, Integer> identityCheck, String[] ownerRefs) {
			this.loader = loader;
			this.pointCls = pointCls;
			this.baseCls = baseCls;
			this.childCls = childCls;
			this.hotCls = hotCls;
			this.childCtor = childCtor;
			this.hotRunLoop = hotRunLoop;
			this.preBases = preBases;
			this.preChildren = preChildren;
			this.identityCheck = identityCheck;
			this.ownerRefs = ownerRefs;
		}
	}

	private static final class UnloadableOutcome {
		final WeakReference<ClassLoader> weakLoader;
		final WeakReference<Class<?>> weakBase;
		final WeakReference<Class<?>> weakChild;
		final WeakReference<Object> weakCycleNode;
		final List<MigrationReport> reports;
		final int concurrentCreatedCount;

		UnloadableOutcome(WeakReference<ClassLoader> weakLoader, WeakReference<Class<?>> weakBase,
		                  WeakReference<Class<?>> weakChild, WeakReference<Object> weakCycleNode,
		                  List<MigrationReport> reports, int concurrentCreatedCount) {
			this.weakLoader = weakLoader;
			this.weakBase = weakBase;
			this.weakChild = weakChild;
			this.weakCycleNode = weakCycleNode;
			this.reports = reports;
			this.concurrentCreatedCount = concurrentCreatedCount;
		}
	}

	public static void main(String[] args) throws Exception {
		inst = P05Agent.instrumentation();
		System.out.println("=== Adversarial Composite Migration Probe (Dual Loader + Cycles + C2 + Concurrency + GC + Partial Abort + Round 2 + Unload) ===");
		System.out.printf(Locale.ROOT, "   java.version=%s  libtool=%s%n",
			System.getProperty("java.version"),
			System.getProperty("remold.path.libtool", "<default>"));
		check("P05Agent instrumentation attached", inst != null);
		check("native LibTool initialized", LibTool.initialized() || LibTool.tryInit());

		compileFixtures();

		// 1. Create World A (retained to the very end) and warm up C2 JIT on World A.
		World worldA = createWorld("A", 12);
		long warmA = (Long) worldA.hotRunLoop.invoke(null, worldA.preChildren.get(0), 200_000);
		// Child 0: balance=1000, reserved=100 -> net=900; x=3, y=4 -> distSq=25; metric=925.
		check("[Phase 1] World A C2-warmed V1 hot loop == 925 * 200_000", warmA == 925L * 200_000L);

		// 2. Start background GC + allocation pressure thread!
		// Default mode: allocates pressure continuously + triggers System.gc() inside Stage B MigrationFunctions
		// (and optionally full concurrent System.gc() racing redefineClasses when -Dadv.concurrentFullGc=true).
		boolean concurrentFullGc = Boolean.getBoolean("adv.concurrentFullGc");
		AtomicBoolean stressRunning = new AtomicBoolean(true);
		AtomicInteger gcCycles = new AtomicInteger();
		Thread gcStress = new Thread(() -> {
			while (stressRunning.get()) {
				byte[] junk = new byte[512 * 1024];
				if (junk.length == 0) System.out.print("");
				if (concurrentFullGc) {
					System.gc();
				}
				gcCycles.incrementAndGet();
				try { Thread.sleep(10); } catch (InterruptedException ignored) { break; }
			}
		}, "adv-gc-stress");
		gcStress.setDaemon(true);
		gcStress.start();

		// 3. Phase 2: World A Round 1 (Base V1->V2 + Child V1->V2) WITH concurrent Child creation + GC!
		runWorldARound1(worldA);

		// 4. Phase 3: Immediate Round 2 on World A (Child V2 -> V3 reading inherited Base.available + Child.p)
		//    under concurrent creation + GC (clean baseline before loaderB redefines same-named Base).
		runWorldARound2(worldA);

		// 5. Phase 4: Dual ClassLoader same-name collision -> DEFAULT CrossLoaderConflictGate MUST reject
		//    pre-flight BEFORE Stage A so loaderA's SystemDictionary is NEVER poisoned!
		//    (Unpatched JBR 21/25 without this gate poisons loaderA's Dictionary and can SIGSEGV in
		//    MemberName.getFieldType -> SharedRuntime::generate_class_cast_message once loaderB unloads!)
		verifyPreFlightCrossLoaderRejectionOnSameName(worldA);

		// 6. Phase 5: Run World B with its own isolated class namespace (`probe.advb.*`) inside an isolated
		//    stack frame so it exercises C2 warmup -> Base V1->V2 -> Child V1->V2 chunked partial-commit ABORT ->
		//    immediate Round 2 recovery (Stage A -> V2) -> verify C2 V2 -> drop all strong refs cleanly!
		UnloadableOutcome worldBOut = runWorldBLifecycleWithPartialAbortAndRecovery(worldA);

		// 7. Phase 6: Stop GC stress thread, then force full GC cycles to unload loaderB while keeping
		//    World A AND ALL MigrationReports from World B strongly alive!
		stressRunning.set(false);
		gcStress.join(2000);
		check("[Phase 6] concurrent GC stress ran during migrations (cycles=" + gcCycles.get() + ")",
			gcCycles.get() >= 2);

		for (int i = 0; i < 40 && (worldBOut.weakLoader.get() != null
			|| worldBOut.weakBase.get() != null
			|| worldBOut.weakChild.get() != null
			|| worldBOut.weakCycleNode.get() != null); i++) {
			byte[] pressure = new byte[1024 * 1024];
			if (pressure.length == 0) System.out.print("");
			System.gc();
			Thread.sleep(25);
		}

		// Verify loaderB (including its cyclic object graph & classes) completely unloaded!
		check("[Phase 6] loaderB cyclic node reclaimed by GC", worldBOut.weakCycleNode.get() == null);
		check("[Phase 6] loaderB Base.class reclaimed by GC", worldBOut.weakBase.get() == null);
		check("[Phase 6] loaderB Child.class reclaimed by GC", worldBOut.weakChild.get() == null);
		check("[Phase 6] loaderB ClassLoader reclaimed by GC", worldBOut.weakLoader.get() == null);
		check("[Phase 6] loaderB retained MigrationReports remain readable (" + worldBOut.reports.size() + " reports)",
			worldBOut.reports.size() == 3
				&& worldBOut.reports.get(1).status() == Status.ABORTED_EXECUTION
				&& worldBOut.reports.get(2).status() == Status.APPLIED);

		// Verify World A survived loaderB's partial abort, Round 2, GC storm, and loaderB unload 100% intact!
		verifyWorldAFinalIntegrity(worldA);
		check("final JVMTI taggedObjectCount == 0", LibTool.taggedObjectCount() == 0);

		System.out.println("\n=== ADVERSARIAL COMPOSITE PROBE SUMMARY: "
			+ (failures == 0 ? "ALL ADVERSARIAL CHECKS PASSED" : failures + " CHECK(S) FAILED") + " ===");
		if (failures != 0) System.exit(1);
	}

	private static void runWorldARound1(World w) throws Exception {
		System.out.println("\n--- [Phase 2] World A Round 1: Batch Base(V1->V2) + Child(V1->V2) under Concurrency & GC ---");
		List<Object> windowCreated = Collections.synchronizedList(new ArrayList<>());
		AtomicBoolean creating = new AtomicBoolean(true);
		CountDownLatch creatorStarted = new CountDownLatch(1);
		Thread creator = new Thread(() -> {
			creatorStarted.countDown();
			int seq = 0;
			while (creating.get()) {
				try {
					Object c = w.childCtor.newInstance(5000 + seq, 500, "winA-" + seq, 10.0f, 20.0f);
					windowCreated.add(c);
					seq++;
					Thread.sleep(1);
				} catch (Throwable t) {
					fail("[Phase 2] concurrent creator threw: " + t);
					break;
				}
			}
		}, "adv-creator-A");
		creator.setDaemon(true);
		creator.start();
		check("[Phase 2] World A concurrent creator started", creatorStarted.await(5, TimeUnit.SECONDS));

		SafetyGate waiveGate = diff -> diff.removed().isEmpty()
			? GateVerdict.pass() : GateVerdict.waiveNoReaders("adversarial test");

		// Step 2a: Migrate Base V1 -> V2 (polymorphically migrates both Base AND Child instances' inherited fields!).
		try (MigrationHandle ignored = RemoldMigrations.register(
			w.loader, BASE_NAME,
			MigrationKey.of(SchemaFingerprint.compute(baseV1), SchemaFingerprint.compute(baseV2),
				Set.of("balance:I", "reserved:I"), Set.of("available:J", "frozen:J")),
			(old, ctx) -> {
				if (ctx.instanceIndex() == 0) System.gc(); // Explicit GC right inside Stage B migration!
				long b = old.getInt("balance");
				long r = old.getInt("reserved");
				return MigrationResult.builder().setLong("available", b - r).setLong("frozen", r).build();
			},
			MigrationConfig.builder().precomputeLimit(50_000).maxInstances(100_000).build()
		)) {
			MigrationReport rBase = CustomMigrationEngine.execute(
				w.baseCls, baseV1, baseV2, null, waiveGate, RedefineOp.of(inst),
				InstanceCollector.defaultNative(), null
			);
			check("[Phase 2a] World A Base V1->V2 applied under concurrency+GC (" + rBase + ")",
				rBase.status() == Status.APPLIED && rBase.migratedCount() >= w.preBases.size() + w.preChildren.size());
		}

		// Step 2b: Migrate Child V1 -> V2 (float x,y -> Point p) while creator is STILL running!
		Function<String, byte[]> superV2 = internal -> "probe/adv/Base".equals(internal) ? baseV2 : null;
		Constructor<?> pointCtor = w.pointCls.getConstructor(float.class, float.class);
		try (MigrationHandle ignored = RemoldMigrations.register(
			w.loader, CHILD_NAME,
			MigrationKey.of(SchemaFingerprint.compute(childV1, superV2), SchemaFingerprint.compute(childV2, superV2),
				Set.of("x:F", "y:F"), Set.of("p:Lprobe/adv/Point;")),
			(old, ctx) -> {
				if (ctx.instanceIndex() == 0) System.gc(); // Explicit GC right inside Child Stage B migration!
				return MigrationResult.builder()
					.setRef("p", pointCtor.newInstance(old.getFloat("x"), old.getFloat("y")))
					.build();
			},
			MigrationConfig.builder().precomputeLimit(50_000).maxInstances(100_000).build()
		)) {
			MigrationReport rChild = CustomMigrationEngine.execute(
				w.childCls, childV1, childV2, superV2, waiveGate, RedefineOp.of(inst),
				InstanceCollector.defaultNative(), null
			);
			check("[Phase 2b] World A Child V1->V2 applied under concurrency+GC (" + rChild + ")",
				rChild.status() == Status.APPLIED && rChild.migratedCount() >= w.preChildren.size());
		}

		creating.set(false);
		creator.join(2000);
		check("[Phase 2] concurrent creator produced instances during migration (count=" + windowCreated.size() + ")",
			windowCreated.size() > 0);

		// Verify EVERY single concurrently created Child has valid non-null Point(10, 20) & correct Base.available!
		Field fP = w.childCls.getField("p");
		Field fPx = w.pointCls.getField("x");
		Field fPy = w.pointCls.getField("y");
		Field fAvail = w.baseCls.getField("available");
		int badWindow = 0;
		for (int i = 0; i < windowCreated.size(); i++) {
			Object c = windowCreated.get(i);
			Object pt = fP.get(c);
			long expectedAvail = (5000L + i) - 500L;
			if (pt == null || fPx.getFloat(pt) != 10.0f || fPy.getFloat(pt) != 20.0f
				|| fAvail.getLong(c) != expectedAvail) {
				badWindow++;
			}
		}
		check("[Phase 2] 0 of " + windowCreated.size() + " concurrently created Child instances corrupted/missed",
			badWindow == 0);

		// Verify C2-warmed HotDriver immediately sees V2 values!
		long afterR1 = (Long) w.hotRunLoop.invoke(null, w.preChildren.get(0), 100_000);
		check("[Phase 2] World A C2 hot loop after Round 1 == 925 * 100_000", afterR1 == 925L * 100_000L);
	}

	/**
	 * Verifies that when a second ClassLoader loads identically named {@code probe.adv.Base} /
	 * {@code probe.adv.Child} while {@code worldA} is live, {@link CustomMigrationEngine}'s default
	 * pre-flight {@code CrossLoaderConflictGate} blocks structural redefinition BEFORE Stage A —
	 * covering both direct target-class conflict AND affected-subclass conflict — so {@code loaderA}'s
	 * {@code SystemDictionary} is never poisoned.
	 */
	private static void verifyPreFlightCrossLoaderRejectionOnSameName(World worldA) throws Exception {
		System.out.println("\n--- [Phase 4] Same-Name Dual-ClassLoader Pre-Flight Conflict Gate ---");
		World sameNameB = createWorld("B-dup", 4);
		SafetyGate waiveGate = diff -> diff.removed().isEmpty()
			? GateVerdict.pass() : GateVerdict.waiveNoReaders("adversarial test");
		try (MigrationHandle ignored = RemoldMigrations.register(
			sameNameB.loader, BASE_NAME,
			MigrationKey.of(SchemaFingerprint.compute(baseV1), SchemaFingerprint.compute(baseV2),
				Set.of("balance:I", "reserved:I"), Set.of("available:J", "frozen:J")),
			(old, ctx) -> MigrationResult.builder()
				.setLong("available", (long) old.getInt("balance") - (long) old.getInt("reserved"))
				.setLong("frozen", old.getInt("reserved"))
				.build()
		)) {
			MigrationReport rBlocked = CustomMigrationEngine.execute(
				sameNameB.baseCls, baseV1, baseV2, null, waiveGate, RedefineOp.of(inst),
				InstanceCollector.defaultNative(), null
			);
			check("[Phase 4] pre-flight CrossLoaderConflictGate rejects duplicate-name Base BEFORE Stage A ("
				+ rBlocked.status() + ")",
				rBlocked.status() == Status.REJECTED_CROSS_LOADER_CONFLICT
					&& rBlocked.failureSeverity() == FailureSeverity.SAFE_REJECT
					&& !rBlocked.stageAApplied() && !rBlocked.requiresJvmRestart());
			check("[Phase 4] loaderA Dictionary[Base] remained 100% unpoisoned",
				Class.forName(BASE_NAME, false, worldA.loader) == worldA.baseCls);
		}
	}

	/**
	 * Runs World B (using an isolated package {@code probe.advb.*} in its own unloadable ClassLoader)
	 * completely inside its own stack frame so returning drops all local strong references to loaderB,
	 * its Base/Child/Point classes, and its cyclic object graph.
	 */
	private static UnloadableOutcome runWorldBLifecycleWithPartialAbortAndRecovery(World worldA) throws Exception {
		System.out.println("\n--- [Phase 5] World B (Unloadable Loader): C2 Warmup -> Partial-Commit Abort -> Round 2 Recovery ---");
		String pkg = "probe.advb";
		String ptNameB = pkg + ".Point";
		String baseNameB = pkg + ".Base";
		String childNameB = pkg + ".Child";
		String hotNameB = pkg + ".HotDriver";
		Map<String, byte[]> b1 = compileAll(Map.of(
			ptNameB, POINT_SRC.replace("package probe.adv;", "package " + pkg + ";"),
			baseNameB, BASE_V1_SRC.replace("package probe.adv;", "package " + pkg + ";"),
			childNameB, CHILD_V1_SRC.replace("package probe.adv;", "package " + pkg + ";"),
			hotNameB, HOT_SRC.replace("package probe.adv;", "package " + pkg + ";")
		));
		Map<String, byte[]> b2 = compileAll(Map.of(
			ptNameB, POINT_SRC.replace("package probe.adv;", "package " + pkg + ";"),
			baseNameB, BASE_V2_SRC.replace("package probe.adv;", "package " + pkg + ";"),
			childNameB, CHILD_V2_SRC.replace("package probe.adv;", "package " + pkg + ";"),
			hotNameB, HOT_SRC.replace("package probe.adv;", "package " + pkg + ";")
		));
		byte[] bBaseV1 = b1.get(baseNameB);
		byte[] bBaseV2 = b2.get(baseNameB);
		byte[] bChildV1 = b1.get(childNameB);
		byte[] bChildV2 = b2.get(childNameB);

		World wB = createWorldFromBytes("B", 12, ptNameB, baseNameB, childNameB, hotNameB,
			b1.get(ptNameB), bBaseV1, bChildV1, b1.get(hotNameB));
		long warmB = (Long) wB.hotRunLoop.invoke(null, wB.preChildren.get(0), 200_000);
		check("[Phase 5] World B C2-warmed V1 hot loop == 925 * 200_000", warmB == 925L * 200_000L);

		List<MigrationReport> reports = new ArrayList<>();
		SafetyGate waiveGate = diff -> diff.removed().isEmpty()
			? GateVerdict.pass() : GateVerdict.waiveNoReaders("adversarial test");

		try (MigrationHandle ignored = RemoldMigrations.register(
			wB.loader, baseNameB,
			MigrationKey.of(SchemaFingerprint.compute(bBaseV1), SchemaFingerprint.compute(bBaseV2),
				Set.of("balance:I", "reserved:I"), Set.of("available:J", "frozen:J")),
			(old, ctx) -> {
				long b = old.getInt("balance");
				long r = old.getInt("reserved");
				return MigrationResult.builder().setLong("available", b - r).setLong("frozen", r).build();
			}
		)) {
			MigrationReport rBaseB = CustomMigrationEngine.execute(
				wB.baseCls, bBaseV1, bBaseV2, null, waiveGate, RedefineOp.of(inst),
				InstanceCollector.defaultNative(), null
			);
			reports.add(rBaseB);
			check("[Phase 5a] World B Base V1->V2 applied (" + rBaseB + ")", rBaseB.status() == Status.APPLIED);
		}

		// Step 5b: World B Child V1 -> V2 in CHUNKED mode:
		// First chunk (4 instances) commits Point p to heap, then instances #4 and #5 throw -> hits maxFailures=2 -> ABORT at Stage A!
		Function<String, byte[]> superV2 = internal -> "probe/advb/Base".equals(internal) ? bBaseV2 : null;
		Constructor<?> pointCtorB = wB.pointCls.getConstructor(float.class, float.class);
		List<Object> r1WindowB = new ArrayList<>();
		AtomicInteger callIdx = new AtomicInteger();

		MigrationConfig failingChunkCfg = MigrationConfig.builder()
			.chunked(true).chunkSize(4).maxFailuresPerRound(2).build();
		try (MigrationHandle ignored = RemoldMigrations.register(
			wB.loader, childNameB,
			MigrationKey.of(SchemaFingerprint.compute(bChildV1, superV2), SchemaFingerprint.compute(bChildV2, superV2),
				Set.of("x:F", "y:F"), Set.of("p:Lprobe/advb/Point;")),
			(old, ctx) -> {
				int idx = callIdx.getAndIncrement();
				if (idx >= 4) {
					throw new IllegalStateException("Injected mid-chunk failure at index " + idx);
				}
				return MigrationResult.builder()
					.setRef("p", pointCtorB.newInstance(old.getFloat("x"), old.getFloat("y")))
					.build();
			},
			failingChunkCfg
		)) {
			MigrationReport rAbort = CustomMigrationEngine.execute(
				wB.childCls, bChildV1, bChildV2, superV2, waiveGate, RedefineOp.of(inst),
				InstanceCollector.defaultNative(),
				() -> {
					try {
						r1WindowB.add(wB.childCtor.newInstance(3000, 100, "winB-R1-0", 7.0f, 8.0f));
						r1WindowB.add(wB.childCtor.newInstance(3001, 100, "winB-R1-1", 7.0f, 8.0f));
					} catch (Exception e) {
						throw new RuntimeException(e);
					}
				}
			);
			reports.add(rAbort);
			check("[Phase 5b] World B Child chunked migration wrote 4 partial instances then aborted at Stage A (" + rAbort + ")",
				rAbort.status() == Status.ABORTED_EXECUTION
					&& rAbort.stageAApplied() && !rAbort.stageCApplied()
					&& rAbort.migratedCount() == 4 && rAbort.failedCount() == 2);
		}

		Field fPb = wB.childCls.getField("p");
		int nonNullAfterAbort = 0;
		for (Object c : wB.preChildren) {
			if (fPb.get(c) != null) nonNullAfterAbort++;
		}
		check("[Phase 5b] partial heap state matches report (4 non-null Point, 8 still null)", nonNullAfterAbort == 4);
		long stageAMetric = (Long) wB.hotRunLoop.invoke(null, wB.preChildren.get(0), 10_000);
		check("[Phase 5b] World B V1 hot loop still works safely at Stage A after partial abort",
			stageAMetric == 925L * 10_000L);

		// Step 5c: Immediate Round 2 recovery with RecoveryPolicy.RESUME_PARTIAL + concurrent creator!
		List<Object> r2WindowB = Collections.synchronizedList(new ArrayList<>());
		AtomicBoolean creatingB = new AtomicBoolean(true);
		Thread creatorB = new Thread(() -> {
			int seq = 0;
			while (creatingB.get()) {
				try {
					r2WindowB.add(wB.childCtor.newInstance(4000 + seq, 200, "winB-R2-" + seq, 9.0f, 12.0f));
					seq++;
					Thread.sleep(1);
				} catch (Throwable t) {
					fail("[Phase 5c] World B Round 2 creator threw: " + t);
					break;
				}
			}
		}, "adv-creator-B");
		creatorB.setDaemon(true);
		creatorB.start();

		try (MigrationHandle ignored = RemoldMigrations.register(
			wB.loader, childNameB,
			MigrationKey.of(SchemaFingerprint.compute(bChildV1, superV2), SchemaFingerprint.compute(bChildV2, superV2),
				Set.of("x:F", "y:F"), Set.of("p:Lprobe/advb/Point;")),
			(old, ctx) -> MigrationResult.builder()
				.setRef("p", pointCtorB.newInstance(old.getFloat("x"), old.getFloat("y")))
				.build(),
			MigrationConfig.builder().precomputeLimit(50_000).maxInstances(100_000)
				.recoveryPolicy(RecoveryPolicy.RESUME_PARTIAL).build()
		)) {
			MigrationReport rRecover = CustomMigrationEngine.execute(
				wB.childCls, bChildV1, bChildV2, superV2, waiveGate, RedefineOp.of(inst),
				InstanceCollector.defaultNative(), null
			);
			reports.add(rRecover);
			check("[Phase 5c] World B immediate Round 2 recovery succeeded skipping already-completed R1 instances (" + rRecover + ")",
				rRecover.status() == Status.APPLIED && rRecover.stageCApplied() && rRecover.migratedCount() == 8);
		}

		creatingB.set(false);
		creatorB.join(2000);

		Field fPbAfterC = wB.childCls.getField("p");
		Field fPxB = wB.pointCls.getField("x");
		Field fPyB = wB.pointCls.getField("y");
		Field fOwnerB = wB.baseCls.getField("owner");
		Field fPartnerB = wB.childCls.getField("partner");
		int bOk = 0;
		for (int i = 0; i < wB.preChildren.size(); i++) {
			Object c = wB.preChildren.get(i);
			Object pt = fPbAfterC.get(c);
			float ex = 3.0f + i;
			float ey = 4.0f + i;
			Object expectedPartner = (i == 0) ? wB.preChildren.get(0) : wB.preChildren.get((i + 1) % wB.preChildren.size());
			if (pt != null && fPxB.getFloat(pt) == ex && fPyB.getFloat(pt) == ey
				&& fOwnerB.get(c) == wB.ownerRefs[i]
				&& fPartnerB.get(c) == expectedPartner) {
				bOk++;
			}
		}
		check("[Phase 5c] World B all 12 pre-existing cyclic instances intact after partial-abort + Round 2 recovery ("
			+ bOk + "/12)", bOk == 12);
		check("[Phase 5c] World B Round 1 window instances kept Point(7,8)",
			fPxB.getFloat(fPbAfterC.get(r1WindowB.get(0))) == 7.0f && fPyB.getFloat(fPbAfterC.get(r1WindowB.get(0))) == 8.0f);
		check("[Phase 5c] World B dropped old x, y, and per-class marker at Stage C",
			fieldAbsent(wB.childCls, "x") && fieldAbsent(wB.childCls, "y")
				&& fieldAbsent(wB.childCls, StageAMigrationSkeleton.markerFieldName(wB.childCls)));

		long bV2Hot = (Long) wB.hotRunLoop.invoke(null, wB.preChildren.get(0), 100_000);
		check("[Phase 5c] World B C2 hot loop after Round 2 recovery == 925 * 100_000", bV2Hot == 925L * 100_000L);
		check("[Phase 5c] World A still unaffected on V3 after World B chaos",
			((Long) worldA.hotRunLoop.invoke(null, worldA.preChildren.get(0), 10_000)) == 9007L * 10_000L);

		return new UnloadableOutcome(
			new WeakReference<>(wB.loader),
			new WeakReference<>(wB.baseCls),
			new WeakReference<>(wB.childCls),
			new WeakReference<>(wB.preChildren.get(0)),
			reports,
			r2WindowB.size()
		);
	}

	private static void runWorldARound2(World w) throws Exception {
		System.out.println("\n--- [Phase 3] World A Immediate Round 2: Child V2 -> V3 (reads inherited Base.available + Child.p) ---");
		Function<String, byte[]> superV2 = internal -> "probe/adv/Base".equals(internal) ? baseV2 : null;
		Field fPx = w.pointCls.getField("x");
		Field fPy = w.pointCls.getField("y");
		try (MigrationHandle ignored = RemoldMigrations.register(
			w.loader, CHILD_NAME,
			MigrationKey.of(SchemaFingerprint.compute(childV2, superV2), SchemaFingerprint.compute(childV3, superV2),
				Set.of("available:J", "p:Lprobe/adv/Point;"), Set.of("checksum:J")),
			(old, ctx) -> {
				if (ctx.instanceIndex() == 0) System.gc();
				long avail = old.getLong("available");
				Object pt = old.getRef("p");
				long sum = avail * 10L + (long) (fPx.getFloat(pt) + fPy.getFloat(pt));
				return MigrationResult.builder().setLong("checksum", sum).build();
			},
			MigrationConfig.builder().precomputeLimit(50_000).maxInstances(100_000).build()
		)) {
			MigrationReport r3 = CustomMigrationEngine.execute(
				w.childCls, childV2, childV3, superV2, SafetyGate.defaultConservative(),
				RedefineOp.of(inst), InstanceCollector.defaultNative(), null
			);
			check("[Phase 3] World A Child V2->V3 applied (" + r3 + ")", r3.status() == Status.APPLIED);
		}
		// Child 0: available=900, p=(3,4) -> checksum = 900*10 + 7 = 9007.
		long afterR2 = (Long) w.hotRunLoop.invoke(null, w.preChildren.get(0), 200_000);
		check("[Phase 3] World A C2 hot loop switched to V3 checksum == 9007 * 200_000",
			afterR2 == 9007L * 200_000L);
	}

	private static void probePostWorldBDictionaryIsolation(World w) throws Exception {
		System.out.println("\n--- [Phase 5] Post-World-B Cross-ClassLoader Dictionary Isolation Probe ---");
		Class<?> resolvedNow = Class.forName(BASE_NAME, false, w.loader);
		boolean poisonedByJbr = (resolvedNow != w.baseCls) && (resolvedNow.getClassLoader() != w.loader);
		if (poisonedByJbr) {
			System.out.printf(Locale.ROOT,
				"   [OBSERVED JBR-BUG] Dictionary::update_klass poisoned loaderA! Class.forName(%s, false, loaderA) returned loader=%s (expected %s)%n",
				BASE_NAME, resolvedNow.getClassLoader(), w.loader);
			// Attempt a trivial no-op-like migration on worldA.childCls (adding checksum2) to prove Remold fails closed
			// (ABORTED_STAGE_A) with zero VM crash and zero corruption of World A's live V3 heap!
			byte[] childV4 = compileAll(Map.of(
				POINT_NAME, POINT_SRC,
				BASE_NAME, BASE_V2_SRC,
				CHILD_NAME, CHILD_V3_SRC.replace("public long checksum;", "public long checksum; public long extra;"),
				HOT_NAME, HOT_SRC
			)).get(CHILD_NAME);
			Function<String, byte[]> superV2 = internal -> "probe/adv/Base".equals(internal) ? baseV2 : null;
			try (MigrationHandle ignored = RemoldMigrations.register(
				w.loader, CHILD_NAME,
				MigrationKey.of(SchemaFingerprint.compute(childV3, superV2), SchemaFingerprint.compute(childV4, superV2),
					Set.of("checksum:J"), Set.of("extra:J")),
				(old, ctx) -> MigrationResult.builder().setLong("extra", old.getLong("checksum") + 1L).build(),
				MigrationConfig.builder().precomputeLimit(50_000).maxInstances(100_000).build()
			)) {
				MigrationReport r4 = CustomMigrationEngine.execute(
					w.childCls, childV3, childV4, superV2, SafetyGate.defaultConservative(),
					RedefineOp.of(inst), InstanceCollector.defaultNative(), null
				);
				check("[Phase 5] JBR-poisoned World A trips FATAL_DICTIONARY_POISONED global breaker (" + r4 + ")",
					r4.status() == Status.FATAL_DICTIONARY_POISONED
						&& r4.failureSeverity() == FailureSeverity.FATAL_GLOBAL_TRIP
						&& r4.requiresJvmRestart()
						&& HotSwapCircuitBreaker.isTripped()
						&& !r4.stageAApplied() && !r4.stageCApplied());
				HotSwapCircuitBreaker.resetForTesting();
			}
		} else {
			check("[Phase 5] loaderA Dictionary[Base] remained isolated from loaderB",
				resolvedNow == w.baseCls && resolvedNow.getClassLoader() == w.loader);
		}
	}

	private static void verifyWorldAFinalIntegrity(World w) throws Exception {
		System.out.println("\n--- [Phase 7] World A Final End-to-End Integrity After loaderB Unload ---");
		Field fAvail = w.baseCls.getField("available");
		Field fFrozen = w.baseCls.getField("frozen");
		Field fOwner = w.baseCls.getField("owner");
		Field fPeer = w.baseCls.getField("peer");
		Field fP = w.childCls.getField("p");
		Field fPartner = w.childCls.getField("partner");
		Field fChecksum = w.childCls.getField("checksum");
		Field fPx = w.pointCls.getField("x");
		Field fPy = w.pointCls.getField("y");

		int intact = 0;
		for (int i = 0; i < w.preChildren.size(); i++) {
			Object c = w.preChildren.get(i);
			long expectedAvail = (1000L + i * 10L) - (100L + i);
			long expectedFrozen = 100L + i;
			float ex = 3.0f + i;
			float ey = 4.0f + i;
			long expectedChecksum = expectedAvail * 10L + (long) (ex + ey);
			Object pt = fP.get(c);
			Object expectedPartner = (i == 0) ? w.preChildren.get(0) : w.preChildren.get((i + 1) % w.preChildren.size());
			Object expectedPeer = w.preBases.get(i % w.preBases.size());

			if (Integer.valueOf(i).equals(w.identityCheck.get(c))
				&& fAvail.getLong(c) == expectedAvail
				&& fFrozen.getLong(c) == expectedFrozen
				&& fOwner.get(c) == w.ownerRefs[i]
				&& fPeer.get(c) == expectedPeer
				&& fPartner.get(c) == expectedPartner
				&& pt != null && fPx.getFloat(pt) == ex && fPy.getFloat(pt) == ey
				&& fChecksum.getLong(c) == expectedChecksum) {
				intact++;
			}
		}
		check("[Phase 7] World A all 12 cyclic Child instances 100% intact (identity, cycles, owner, Point, checksum)",
			intact == w.preChildren.size());
		long finalHot = (Long) w.hotRunLoop.invoke(null, w.preChildren.get(0), 50_000);
		check("[Phase 7] World A C2 hot loop still returns exact V3 9007 * 50_000", finalHot == 9007L * 50_000L);
	}

	private static World createWorld(String tag, int childCount) throws Exception {
		return createWorldFromBytes(tag, childCount, POINT_NAME, BASE_NAME, CHILD_NAME, HOT_NAME,
			pointBytes, baseV1, childV1, hotBytes);
	}

	private static World createWorldFromBytes(
		String tag, int childCount,
		String ptName, String bName, String cName, String hName,
		byte[] ptB, byte[] bB, byte[] cB, byte[] hB
	) throws Exception {
		ClassLoader loader = new MapLoader(Map.of(
			ptName, ptB,
			bName, bB,
			cName, cB,
			hName, hB
		));
		Class<?> pointCls = Class.forName(ptName, true, loader);
		Class<?> baseCls = Class.forName(bName, true, loader);
		Class<?> childCls = Class.forName(cName, true, loader);
		Class<?> hotCls = Class.forName(hName, true, loader);

		Constructor<?> baseCtor = baseCls.getConstructor(int.class, int.class, String.class);
		Constructor<?> childCtor = childCls.getConstructor(int.class, int.class, String.class, float.class, float.class);
		Method hotRunLoop = hotCls.getMethod("runLoop", childCls, int.class);
		Field fPeer = baseCls.getField("peer");
		Field fPartner = childCls.getField("partner");

		List<Object> bases = new ArrayList<>();
		for (int i = 0; i < 4; i++) {
			bases.add(baseCtor.newInstance(2000 + i * 10, 200 + i, new String("base-" + tag + "-" + i)));
		}
		List<Object> children = new ArrayList<>();
		IdentityHashMap<Object, Integer> idMap = new IdentityHashMap<>();
		String[] ownerRefs = new String[childCount];
		for (int i = 0; i < childCount; i++) {
			ownerRefs[i] = new String("child-" + tag + "-" + i);
			Object c = childCtor.newInstance(1000 + i * 10, 100 + i, ownerRefs[i], 3.0f + i, 4.0f + i);
			children.add(c);
			idMap.put(c, i);
		}
		// Wire dense cyclic graph: Base <-> Child, Child <-> Child ring, and Child[0] self-loop!
		for (int i = 0; i < bases.size(); i++) {
			fPeer.set(bases.get(i), children.get(i % childCount));
		}
		for (int i = 0; i < childCount; i++) {
			fPeer.set(children.get(i), bases.get(i % bases.size()));
			fPartner.set(children.get(i), i == 0 ? children.get(0) : children.get((i + 1) % childCount));
		}
		return new World(loader, pointCls, baseCls, childCls, hotCls, childCtor, hotRunLoop,
			bases, children, idMap, ownerRefs);
	}

	private static void compileFixtures() throws Exception {
		Map<String, byte[]> c1 = compileAll(Map.of(
			POINT_NAME, POINT_SRC, BASE_NAME, BASE_V1_SRC, CHILD_NAME, CHILD_V1_SRC, HOT_NAME, HOT_SRC
		));
		Map<String, byte[]> c2 = compileAll(Map.of(
			POINT_NAME, POINT_SRC, BASE_NAME, BASE_V2_SRC, CHILD_NAME, CHILD_V2_SRC, HOT_NAME, HOT_SRC
		));
		Map<String, byte[]> c3 = compileAll(Map.of(
			POINT_NAME, POINT_SRC, BASE_NAME, BASE_V2_SRC, CHILD_NAME, CHILD_V3_SRC, HOT_NAME, HOT_SRC
		));
		pointBytes = c1.get(POINT_NAME);
		baseV1 = c1.get(BASE_NAME);
		childV1 = c1.get(CHILD_NAME);
		hotBytes = c1.get(HOT_NAME);
		baseV2 = c2.get(BASE_NAME);
		childV2 = c2.get(CHILD_NAME);
		childV3 = c3.get(CHILD_NAME);
	}

	private static boolean fieldAbsent(Class<?> cls, String name) {
		try {
			cls.getDeclaredField(name);
			return false;
		} catch (NoSuchFieldException expected) {
			return true;
		}
	}

	private static final class MapLoader extends ClassLoader {
		private final Map<String, byte[]> map;

		MapLoader(Map<String, byte[]> map) {
			super(AdversarialCompositeMigrationProbe.class.getClassLoader());
			this.map = map;
		}

		@Override
		protected Class<?> findClass(String name) throws ClassNotFoundException {
			byte[] b = map.get(name);
			if (b != null) return defineClass(name, b, 0, b.length);
			return super.findClass(name);
		}
	}

	private static Map<String, byte[]> compileAll(Map<String, String> sources) throws Exception {
		JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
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
					@Override public OutputStream openOutputStream() { return baos; }
				};
			}
		};
		List<JavaFileObject> units = new ArrayList<>();
		for (Map.Entry<String, String> e : sources.entrySet()) {
			units.add(new SimpleJavaFileObject(
				URI.create("string:///" + e.getKey().replace('.', '/') + ".java"), JavaFileObject.Kind.SOURCE
			) {
				@Override public CharSequence getCharContent(boolean ignoreEncodingErrors) { return e.getValue(); }
			});
		}
		Boolean ok = compiler.getTask(null, fm, diags, List.of("-g", "-proc:none"), null, units).call();
		try { fm.close(); } catch (IOException ignored) { }
		if (!Boolean.TRUE.equals(ok)) {
			throw new IllegalStateException("Compilation failed: " + diags.getDiagnostics());
		}
		Map<String, byte[]> res = new LinkedHashMap<>();
		for (Map.Entry<String, ByteArrayOutputStream> e : out.entrySet()) {
			res.put(e.getKey(), e.getValue().toByteArray());
		}
		return res;
	}

	private static void check(String desc, boolean ok) {
		if (ok) {
			System.out.println("   [OK]   " + desc);
		} else {
			fail(desc);
		}
	}

	private static void fail(String desc) {
		failures++;
		System.err.println("   [FAIL] " + desc);
	}
}
