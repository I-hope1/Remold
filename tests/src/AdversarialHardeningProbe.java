import remold.Reflect;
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
import remold.ref.migration.CustomMigrationEngine.CommitObserver;
import remold.ref.migration.CustomMigrationEngine.ExecutionOptions;
import remold.ref.migration.CustomMigrationEngine.GateVerdict;
import remold.ref.migration.CustomMigrationEngine.InstanceCollector;
import remold.ref.migration.CustomMigrationEngine.RedefineOp;
import remold.ref.migration.CustomMigrationEngine.SafetyGate;
import remold.ref.migration.HotSwapCircuitBreaker;
import remold.ref.migration.SchemaFingerprint;
import remold.ref.migration.StageAMigrationSkeleton;
import remold.util.LibTool;
import sun.misc.Unsafe;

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
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;

/**
 * Comprehensive adversarial hardening probe covering {@code CM-X21} through {@code CM-X32} on real JBR 21/25:
 * <ul>
 *   <li>{@code CM-X21}: Stage B writes target fields ({@code newCounter = counter + 100}, {@code point})
 *       then throws BEFORE writing {@code +migGen}; verifies non-idempotent fail-closed ({@code ABORTED_PARTIAL_TAINT})
 *       and idempotent recovery keeping {@code 110} (never double-applying to {@code 210}).</li>
 *   <li>{@code CM-X22}: Fault between writing {@code newCounter} and {@code point}; proves {@code +migGen} is NEVER
 *       written prematurely (marker stays {@code -gen}), so recovery fills missing {@code point} with zero misses.</li>
 *   <li>{@code CM-X23}: R1 chunked partial success (4/10) with {@code fn1}; R2 with different {@code fn2} is rejected
 *       under default {@code STRICT_SAME_PLAN} and skips R1-completed instances under {@code RESUME_PARTIAL}.</li>
 *   <li>{@code CM-X24}: R1 fails, R2 switches target directly V2 -> V3: allowed after 0-commit strict failure,
 *       rejected after partial commits / V2 window instances ({@code REJECTED_RECOVERY_PLAN_DRIFT}).</li>
 *   <li>{@code CM-X25}: Constructor pauses mid-{@code <init>} across Stage A -> B -> C; verifies half-constructed
 *       instance is skipped by Stage B and completes cleanly after Stage C.</li>
 *   <li>{@code CM-X26}: Late Stage B external {@link Field} acquisition vs Stage C layout compaction; verifies
 *       actual offset shift and {@link MigrationReport#layoutShiftedAtStageC()} signal.</li>
 *   <li>{@code CM-X27}: Pre-flight cross-loader rejection of {@code loaderB} (covering affected subclasses),
 *       unloading {@code loaderB}, then loading same-named classes in fresh {@code loaderC} with zero Dictionary residue.</li>
 *   <li>{@code CM-X28}: Stage C {@link InternalError} trips global {@link HotSwapCircuitBreaker} ({@code FATAL_JVM_INTERNAL}),
 *       immediately rejecting migration of an unrelated class ({@code REJECTED_GLOBAL_CIRCUIT_OPEN}, 0 redefines).</li>
 *   <li>{@code CM-X29}: Active contended {@code synchronized (obj)} monitor + pre-computed {@code identityHashCode(obj)}
 *       across Stage A -> B -> C; verifies object header integrity.</li>
 *   <li>{@code CM-X30}: Obsolete V1 method frame paused until after Stage C; verifies retained field access succeeds
 *       and deleted field access throws {@link NoSuchFieldError} cleanly without VM crash.</li>
 *   <li>{@code CM-X31}: Parent and child classes enter migration with different generations and one fails; verifies
 *       per-class isolated marker fields ({@code $remold$migGen$<hash>}) prevent shadowing and cross-talk.</li>
 *   <li>{@code CM-X32}: Stage B/C heap commit succeeds but report/ledger commit hook throws; verifies
 *       {@code ABORTED_REPORT_COMMIT} reports truthful {@code migratedCount} and stage flags (INV-08).</li>
 * </ul>
 */
@SuppressWarnings("removal")
public final class AdversarialHardeningProbe {

	private static final Unsafe UNSAFE = Reflect.UNSAFE;
	private static int failures;
	private static Instrumentation inst;

	public static void main(String[] args) throws Exception {
		inst = P05Agent.instrumentation();
		System.out.println("=== Adversarial Hardening Probe (CM-X21 .. CM-X32) ===");
		System.out.printf(Locale.ROOT, "   java.version=%s  libtool=%s%n",
			System.getProperty("java.version"),
			System.getProperty("remold.path.libtool", "<default>"));
		check("P05Agent instrumentation attached", inst != null);
		check("native LibTool initialized", LibTool.initialized() || LibTool.tryInit());

		testCmX21WriteTargetThenThrowBeforeMigGen();
		testCmX22FaultBetweenTargetFieldsNoPrematureMigGen();
		testCmX23PartialSuccessThenDifferentFunctionInR2();
		testCmX23cInlineSameNameModifiedBodyRejectedByStrictSamePlan();
		testCmX24AbortV2ThenSwitchTargetToV3();
		testCmX25ConstructorBlockedAcrossStageABC();
		testCmX26LateStageBFieldHandleVsStageCLayoutShift();
		testCmX27LoaderBUnloadThenLoaderCSameNameZeroResidue();
		testCmX28StageCInternalErrorTripsGlobalCircuitBreaker();
		testCmX29IdentityHashAndContendedMonitorAcrossMigration();
		testCmX30ObsoleteV1MethodFrameBlockedUntilAfterStageC();
		testCmX31ParentChildDifferentGenerationsOneFails();
		testCmX32ReportCommitHookFailurePreservesTruthfulHeapCounts();

		check("final JVMTI taggedObjectCount == 0", LibTool.taggedObjectCount() == 0);
		check("global circuit breaker clean at exit", !HotSwapCircuitBreaker.isTripped());
		System.out.println("\n=== ADVERSARIAL HARDENING PROBE SUMMARY: "
			+ (failures == 0 ? "ALL 12 SCENARIOS (CM-X21..CM-X32) PASSED" : failures + " CHECK(S) FAILED") + " ===");
		if (failures != 0) System.exit(1);
	}

	// ---- CM-X21: Stage B writes target fields (counter=10->110, point) then throws BEFORE +migGen ----
	private static void testCmX21WriteTargetThenThrowBeforeMigGen() throws Exception {
		System.out.println("\n--- [CM-X21] Write Target Fields -> Throw Before +migGen -> Non-Idempotent vs Idempotent Recovery ---");
		String ptName = "probe.hard.Pt21";
		String clsName = "probe.hard.CounterItem21";
		String ptSrc = "package probe.hard; public final class Pt21 { public final float x, y; public Pt21(float x, float y) { this.x=x; this.y=y; } }";
		String v1Src = """
			package probe.hard;
			public class CounterItem21 {
				public int oldCounter;
				public float oldX;
				public float oldY;
				public CounterItem21(int c, float x, float y) { this.oldCounter = c; this.oldX = x; this.oldY = y; }
			}
			""";
		String v2Src = """
			package probe.hard;
			public class CounterItem21 {
				public int counter;
				public Pt21 point;
				public CounterItem21(int c, float x, float y) { this.counter = c + 100; this.point = new Pt21(x, y); }
			}
			""";
		Map<String, byte[]> c1 = compileAll(Map.of(ptName, ptSrc, clsName, v1Src));
		Map<String, byte[]> c2 = compileAll(Map.of(ptName, ptSrc, clsName, v2Src));
		byte[] v1 = c1.get(clsName);
		byte[] v2 = c2.get(clsName);

		ClassLoader loader = new MapLoader(c1);
		Class<?> ptCls = Class.forName(ptName, true, loader);
		Class<?> cls = Class.forName(clsName, true, loader);
		Constructor<?> ptCtor = ptCls.getConstructor(float.class, float.class);
		Object obj = cls.getConstructor(int.class, float.class, float.class).newInstance(10, 3.0f, 4.0f);

		SafetyGate waiveAll = diff -> GateVerdict.waiveNoReaders("CM-X21");
		MigrationKey key = MigrationKey.of(
			SchemaFingerprint.compute(v1), SchemaFingerprint.compute(v2),
			Set.of("oldCounter:I", "oldX:F", "oldY:F"), Set.of("counter:I", "point:Lprobe/hard/Pt21;")
		);

		// R1: Writes BOTH counter (10 + 100 = 110) and point (3, 4), then throws right BEFORE +migGen is written!
		ExecutionOptions faultBeforeMark = ExecutionOptions.builder()
			.commitObserver(new CommitObserver() {
				@Override
				public void beforeMarkCompleted(Object instance, int roundGenId) {
					throw new IllegalStateException("Injected crash after target field writes, before +migGen");
				}
			})
			.build();
		try (MigrationHandle ignored = RemoldMigrations.register(
			loader, clsName, key,
			(old, ctx) -> MigrationResult.builder()
				.setInt("counter", old.getInt("oldCounter") + 100)
				.setRef("point", ptCtor.newInstance(old.getFloat("oldX"), old.getFloat("oldY")))
				.build()
		)) {
			MigrationReport r1 = CustomMigrationEngine.execute(
				cls, v1, v2, null, waiveAll, RedefineOp.of(inst),
				InstanceCollector.defaultNative(), null, faultBeforeMark
			);
			Field fMarker = cls.getDeclaredField(StageAMigrationSkeleton.markerFieldName(cls));
			int markerVal = UNSAFE.getIntVolatile(obj, UNSAFE.objectFieldOffset(fMarker));
			check("[CM-X21] R1 aborted after writing target fields; marker remained negative IN_PROGRESS (" + markerVal + ")",
				r1.status() == Status.ABORTED_EXECUTION && r1.stageAApplied() && !r1.stageCApplied()
					&& r1.partialTaintedCount() == 1 && markerVal < 0);
			check("[CM-X21] target fields already hold counter=110 and non-null point before recovery",
				cls.getField("counter").getInt(obj) == 110 && cls.getField("point").get(obj) != null);
		}

		// R2a: Non-idempotent recovery (idempotent=false) MUST fail-closed with ABORTED_PARTIAL_TAINT (0 callback runs)!
		AtomicInteger nonIdempCalls = new AtomicInteger();
		try (MigrationHandle ignored = RemoldMigrations.register(
			loader, clsName, key,
			(old, ctx) -> {
				nonIdempCalls.incrementAndGet();
				return MigrationResult.builder()
					.setInt("counter", old.getInt("oldCounter") + 100)
					.setRef("point", ptCtor.newInstance(old.getFloat("oldX"), old.getFloat("oldY")))
					.build();
			},
			MigrationConfig.builder().idempotent(false).recoveryPolicy(RecoveryPolicy.RESUME_PARTIAL).build()
		)) {
			MigrationReport r2a = CustomMigrationEngine.execute(
				cls, v1, v2, null, waiveAll, RedefineOp.of(inst),
				InstanceCollector.defaultNative(), null
			);
			check("[CM-X21a] non-idempotent recovery refuses tainted instance (ABORTED_PARTIAL_TAINT, 0 calls) (" + r2a + ")",
				r2a.status() == Status.ABORTED_PARTIAL_TAINT && r2a.partialTaintedCount() == 1
					&& nonIdempCalls.get() == 0 && cls.getField("counter").getInt(obj) == 110);
		}

		// R2b: Idempotent recovery (default) completes cleanly via zero-guarded CAS -> counter stays 110 (NEVER 210)!
		try (MigrationHandle ignored = RemoldMigrations.register(
			loader, clsName, key,
			(old, ctx) -> MigrationResult.builder()
				.setInt("counter", old.getInt("oldCounter") + 100)
				.setRef("point", ptCtor.newInstance(old.getFloat("oldX"), old.getFloat("oldY")))
				.build(),
			MigrationConfig.builder().idempotent(true).recoveryPolicy(RecoveryPolicy.RESUME_PARTIAL).build()
		)) {
			MigrationReport r2b = CustomMigrationEngine.execute(
				cls, v1, v2, null, waiveAll, RedefineOp.of(inst),
				InstanceCollector.defaultNative(), null
			);
			Object pt = cls.getField("point").get(obj);
			check("[CM-X21b] idempotent recovery converged to Stage C with counter==110 (not 210) (" + r2b + ")",
				r2b.status() == Status.APPLIED && r2b.stageCApplied()
					&& cls.getField("counter").getInt(obj) == 110
					&& pt != null && ptCls.getField("x").getFloat(pt) == 3.0f && ptCls.getField("y").getFloat(pt) == 4.0f);
		}
	}

	// ---- CM-X22: Fault BETWEEN writing counter (110) and writing point -> +migGen NOT written, 0 missed fields ----
	private static void testCmX22FaultBetweenTargetFieldsNoPrematureMigGen() throws Exception {
		System.out.println("\n--- [CM-X22] Fault Between Target Field Writes -> Zero Premature +migGen & Zero Missed Fields ---");
		String ptName = "probe.hard.Pt22";
		String clsName = "probe.hard.PartialPair22";
		String ptSrc = "package probe.hard; public final class Pt22 { public final float x, y; public Pt22(float x, float y) { this.x=x; this.y=y; } }";
		String v1Src = """
			package probe.hard;
			public class PartialPair22 {
				public int oldCounter;
				public float oldX;
				public float oldY;
				public PartialPair22(int c, float x, float y) { this.oldCounter = c; this.oldX = x; this.oldY = y; }
			}
			""";
		String v2Src = """
			package probe.hard;
			public class PartialPair22 {
				public int counter;
				public Pt22 point;
				public PartialPair22(int c, float x, float y) { this.counter = c + 100; this.point = new Pt22(x, y); }
			}
			""";
		Map<String, byte[]> c1 = compileAll(Map.of(ptName, ptSrc, clsName, v1Src));
		Map<String, byte[]> c2 = compileAll(Map.of(ptName, ptSrc, clsName, v2Src));
		byte[] v1 = c1.get(clsName);
		byte[] v2 = c2.get(clsName);

		ClassLoader loader = new MapLoader(c1);
		Class<?> ptCls = Class.forName(ptName, true, loader);
		Class<?> cls = Class.forName(clsName, true, loader);
		Constructor<?> ptCtor = ptCls.getConstructor(float.class, float.class);
		Object obj = cls.getConstructor(int.class, float.class, float.class).newInstance(10, 5.0f, 12.0f);

		SafetyGate waiveAll = diff -> GateVerdict.waiveNoReaders("CM-X22");
		MigrationKey key = MigrationKey.of(
			SchemaFingerprint.compute(v1), SchemaFingerprint.compute(v2),
			Set.of("oldCounter:I", "oldX:F", "oldY:F"), Set.of("counter:I", "point:Lprobe/hard/Pt22;")
		);

		// Inject failure immediately AFTER writing `counter` (110) and BEFORE writing `point`!
		ExecutionOptions midWriteFault = ExecutionOptions.builder()
			.commitObserver(new CommitObserver() {
				@Override
				public void afterFieldWrite(Object instance, String fieldName) {
					if ("counter".equals(fieldName)) {
						throw new IllegalStateException("Injected fault between counter and point writes");
					}
				}
			})
			.build();
		try (MigrationHandle ignored = RemoldMigrations.register(
			loader, clsName, key,
			(old, ctx) -> MigrationResult.builder()
				.setInt("counter", old.getInt("oldCounter") + 100)
				.setRef("point", ptCtor.newInstance(old.getFloat("oldX"), old.getFloat("oldY")))
				.build()
		)) {
			MigrationReport r1 = CustomMigrationEngine.execute(
				cls, v1, v2, null, waiveAll, RedefineOp.of(inst),
				InstanceCollector.defaultNative(), null, midWriteFault
			);
			Field fMarker = cls.getDeclaredField(StageAMigrationSkeleton.markerFieldName(cls));
			int markerAfterFault = UNSAFE.getIntVolatile(obj, UNSAFE.objectFieldOffset(fMarker));
			check("[CM-X22] R1 aborted between counter & point: counter==110, point==null, marker<0 (NOT +gen!)",
				r1.status() == Status.ABORTED_EXECUTION && cls.getField("counter").getInt(obj) == 110
					&& cls.getField("point").get(obj) == null && markerAfterFault < 0);
		}

		// R2 recovery: MUST NOT skip this instance! Preserves counter==110 and completes missing point=(5, 12)!
		try (MigrationHandle ignored = RemoldMigrations.register(
			loader, clsName, key,
			(old, ctx) -> MigrationResult.builder()
				.setInt("counter", old.getInt("oldCounter") + 100)
				.setRef("point", ptCtor.newInstance(old.getFloat("oldX"), old.getFloat("oldY")))
				.build(),
			MigrationConfig.builder().recoveryPolicy(RecoveryPolicy.RESUME_PARTIAL).build()
		)) {
			MigrationReport r2 = CustomMigrationEngine.execute(
				cls, v1, v2, null, waiveAll, RedefineOp.of(inst),
				InstanceCollector.defaultNative(), null
			);
			Object pt = cls.getField("point").get(obj);
			check("[CM-X22] R2 completed missing point=(5,12) while keeping counter==110 (zero missed fields, zero double-add) (" + r2 + ")",
				r2.status() == Status.APPLIED && r2.stageCApplied()
					&& cls.getField("counter").getInt(obj) == 110
					&& pt != null && ptCls.getField("x").getFloat(pt) == 5.0f && ptCls.getField("y").getFloat(pt) == 12.0f);
		}
	}

	// ---- CM-X23: R1 partial success (4/10) with fn1 -> R2 with DIFFERENT fn2 ----
	private static void testCmX23PartialSuccessThenDifferentFunctionInR2() throws Exception {
		System.out.println("\n--- [CM-X23] R1 Partial Success -> R2 Different Migration Function (Generation Semantics) ---");
		String clsName = "probe.hard.GenDrift23";
		byte[] v1 = compileSingle(clsName, "package probe.hard; public class GenDrift23 { public int id; public GenDrift23(int id) { this.id=id; } }");
		byte[] v2 = compileSingle(clsName, "package probe.hard; public class GenDrift23 { public int id; public String label; public GenDrift23(int id) { this.id=id; this.label=\"ctor\"; } }");

		ClassLoader loader = new MapLoader(Map.of(clsName, v1));
		Class<?> cls = Class.forName(clsName, true, loader);
		Constructor<?> ctor = cls.getConstructor(int.class);
		List<Object> items = new ArrayList<>();
		for (int i = 0; i < 10; i++) items.add(ctor.newInstance(i));

		MigrationKey key = MigrationKey.of(
			SchemaFingerprint.compute(v1), SchemaFingerprint.compute(v2),
			Set.of("id:I"), Set.of("label:Ljava/lang/String;")
		);
		AtomicInteger r1Calls = new AtomicInteger();
		try (MigrationHandle ignored = RemoldMigrations.register(
			loader, clsName, key,
			(old, ctx) -> {
				int idx = r1Calls.getAndIncrement();
				if (idx >= 4) throw new IllegalStateException("R1 failure at " + idx);
				return MigrationResult.builder().setRef("label", "R1-" + old.getInt("id")).build();
			},
			MigrationConfig.builder().chunked(true).chunkSize(4).maxFailuresPerRound(2).build()
		)) {
			MigrationReport r1 = CustomMigrationEngine.execute(cls, v1, v2, inst);
			check("[CM-X23] R1 partially committed 4/10 then aborted (" + r1 + ")",
				r1.status() == Status.ABORTED_EXECUTION && r1.migratedCount() == 4);
		}

		// R2a: Different function under default STRICT_SAME_PLAN -> MUST reject with REJECTED_RECOVERY_PLAN_DRIFT!
		AtomicInteger r2aCalls = new AtomicInteger();
		try (MigrationHandle ignored = RemoldMigrations.register(
			loader, clsName, key,
			(old, ctx) -> {
				r2aCalls.incrementAndGet();
				return MigrationResult.builder().setRef("label", "R2-" + old.getInt("id")).build();
			}
		)) {
			MigrationReport r2a = CustomMigrationEngine.execute(cls, v1, v2, inst);
			check("[CM-X23a] default STRICT_SAME_PLAN rejects changed function after partial commits (" + r2a.status() + ")",
				r2a.status() == Status.REJECTED_RECOVERY_PLAN_DRIFT && r2aCalls.get() == 0);
		}

		// R2b: Explicit RESUME_PARTIAL with fn2 -> skips 4 R1-completed (+G1) instances, migrates ONLY 6 remaining!
		AtomicInteger r2bCalls = new AtomicInteger();
		try (MigrationHandle ignored = RemoldMigrations.register(
			loader, clsName, key,
			(old, ctx) -> {
				r2bCalls.incrementAndGet();
				return MigrationResult.builder().setRef("label", "R2-" + old.getInt("id")).build();
			},
			MigrationConfig.builder().recoveryPolicy(RecoveryPolicy.RESUME_PARTIAL).build()
		)) {
			MigrationReport r2b = CustomMigrationEngine.execute(cls, v1, v2, inst);
			Field fLabel = cls.getField("label");
			int r1Labels = 0;
			int r2Labels = 0;
			for (Object it : items) {
				String lbl = (String) fLabel.get(it);
				if (lbl != null && lbl.startsWith("R1-")) r1Labels++;
				if (lbl != null && lbl.startsWith("R2-")) r2Labels++;
			}
			check("[CM-X23b] RESUME_PARTIAL skipped 4 already-completed R1 instances (r2Calls==6, 4 R1 + 6 R2) (" + r2b + ")",
				r2b.status() == Status.APPLIED && r2b.windowSkipped() == 4 && r2b.migratedCount() == 6
					&& r2bCalls.get() == 6 && r1Labels == 4 && r2Labels == 6);
		}
	}

	// ---- CM-X23c: Inline @RemoldMigration partial success -> R2 modifies body of SAME-NAMED method ----
	private static void testCmX23cInlineSameNameModifiedBodyRejectedByStrictSamePlan() throws Exception {
		System.out.println("\n--- [CM-X23c] Inline @RemoldMigration Partial Success -> R2 Modified Same-Named Method Body ---");
		String clsName = "probe.hard.InlineDrift23";
		byte[] v1 = compileSingle(clsName, """
			package probe.hard;
			public class InlineDrift23 {
				public int id;
				public InlineDrift23(int id) { this.id = id; }
				public String view() { return "V1:" + id; }
			}
			""");
		byte[] v2R1 = compileSingle(clsName, """
			package probe.hard;
			import remold.annotation.RemoldMigration;
			import remold.migration.MigrationContext;
			import remold.migration.MigrationResult;
			import remold.migration.OldStateSnapshot;
			public class InlineDrift23 {
				public int id;
				public String label;
				public InlineDrift23(int id) { this.id = id; this.label = "ctor"; }
				public String view() { return "V2:" + id + ":" + label; }
				@RemoldMigration(
					reads = { "id:I" },
					writes = { "label:Ljava/lang/String;" },
					chunked = true
				)
				private static MigrationResult migrate(OldStateSnapshot old, MigrationContext ctx) {
					int v = old.getInt("id");
					if (ctx.instanceIndex() >= Integer.getInteger("remold.probe.x23c.failFrom", 4)) {
						throw new IllegalStateException("inline R1 failure at idx=" + ctx.instanceIndex());
					}
					return MigrationResult.builder().setRef("label", "R1-" + v).build();
				}
			}
			""");
		// Same method name `migrate`, same reads/writes, same schema pair, DIFFERENT method body!
		byte[] v2R2ModifiedBody = compileSingle(clsName, """
			package probe.hard;
			import remold.annotation.RemoldMigration;
			import remold.migration.MigrationContext;
			import remold.migration.MigrationResult;
			import remold.migration.OldStateSnapshot;
			public class InlineDrift23 {
				public int id;
				public String label;
				public InlineDrift23(int id) { this.id = id; this.label = "ctor"; }
				public String view() { return "V2:" + id + ":" + label; }
				@RemoldMigration(
					reads = { "id:I" },
					writes = { "label:Ljava/lang/String;" },
					chunked = true
				)
				private static MigrationResult migrate(OldStateSnapshot old, MigrationContext ctx) {
					int calls = Integer.getInteger("remold.probe.x23c.r2Calls", 0) + 1;
					System.setProperty("remold.probe.x23c.r2Calls", Integer.toString(calls));
					int v = old.getInt("id");
					return MigrationResult.builder().setRef("label", "R2-" + v).build();
				}
			}
			""");
		// Positive control: UNCHANGED `migrate` method body, only unrelated `view()` method changed.
		byte[] v2R2SameBodyUnrelatedEdit = compileSingle(clsName, """
			package probe.hard;
			import remold.annotation.RemoldMigration;
			import remold.migration.MigrationContext;
			import remold.migration.MigrationResult;
			import remold.migration.OldStateSnapshot;
			public class InlineDrift23 {
				public int id;
				public String label;
				public InlineDrift23(int id) { this.id = id; this.label = "ctor"; }
				public String view() { return "V2-EDITED:" + id + ":" + label; }
				@RemoldMigration(
					reads = { "id:I" },
					writes = { "label:Ljava/lang/String;" },
					chunked = true
				)
				private static MigrationResult migrate(OldStateSnapshot old, MigrationContext ctx) {
					int v = old.getInt("id");
					if (ctx.instanceIndex() >= Integer.getInteger("remold.probe.x23c.failFrom", 4)) {
						throw new IllegalStateException("inline R1 failure at idx=" + ctx.instanceIndex());
					}
					return MigrationResult.builder().setRef("label", "R1-" + v).build();
				}
			}
			""");

		ClassLoader loader = new MapLoader(Map.of(clsName, v1));
		Class<?> cls = Class.forName(clsName, true, loader);
		Constructor<?> ctor = cls.getConstructor(int.class);
		List<Object> items = new ArrayList<>();
		for (int i = 0; i < 12; i++) items.add(ctor.newInstance(i));

		System.setProperty("remold.probe.x23c.failFrom", "4");
		System.setProperty("remold.probe.x23c.r2Calls", "0");
		try {
			MigrationReport r1 = CustomMigrationEngine.execute(cls, v1, v2R1, inst);
			check("[CM-X23c] R1 inline chunked migration partially committed 4/12 then aborted (" + r1 + ")",
				r1.status() == Status.ABORTED_EXECUTION && r1.migratedCount() == 4
					&& r1.stageAApplied() && !r1.stageCApplied());

			// R2 with modified body of SAME-NAMED inline method -> MUST be rejected under default STRICT_SAME_PLAN!
			MigrationReport r2Mod = CustomMigrationEngine.execute(cls, v1, v2R2ModifiedBody, inst);
			Field fLabel = cls.getField("label");
			int r1AfterMod = 0;
			int r2AfterMod = 0;
			int nullAfterMod = 0;
			for (Object it : items) {
				String lbl = (String) fLabel.get(it);
				if (lbl == null) nullAfterMod++;
				else if (lbl.startsWith("R1-")) r1AfterMod++;
				else if (lbl.startsWith("R2-")) r2AfterMod++;
			}
			int r2Calls = Integer.getInteger("remold.probe.x23c.r2Calls", 0);
			check("[CM-X23c-1] STRICT_SAME_PLAN rejects modified same-named inline method body (" + r2Mod.status()
				+ ", r2Calls=" + r2Calls + ", r1=" + r1AfterMod + ", r2=" + r2AfterMod
				+ ", null=" + nullAfterMod + ")",
				r2Mod.status() == Status.REJECTED_RECOVERY_PLAN_DRIFT
					&& r2Calls == 0
					&& r1AfterMod == 4 && r2AfterMod == 0 && nullAfterMod == 8);

			// Positive control: clear transient failure and retry with UNCHANGED migrate body (only unrelated method edited).
			System.setProperty("remold.probe.x23c.failFrom", "100");
			MigrationReport r2Same = CustomMigrationEngine.execute(cls, v1, v2R2SameBodyUnrelatedEdit, inst);
			Field fLabelAfter = cls.getField("label");
			int allR1Count = 0;
			for (int i = 0; i < items.size(); i++) {
				if (("R1-" + i).equals(fLabelAfter.get(items.get(i)))) allR1Count++;
			}
			check("[CM-X23c-2] STRICT_SAME_PLAN allows unchanged inline body (with unrelated edit) and completes remaining 8 ("
				+ r2Same + ", allR1=" + allR1Count + ")",
				r2Same.status() == Status.APPLIED && r2Same.stageCApplied()
					&& r2Same.windowSkipped() == 4 && r2Same.migratedCount() == 8 && allR1Count == 12);
		} finally {
			System.clearProperty("remold.probe.x23c.failFrom");
			System.clearProperty("remold.probe.x23c.r2Calls");
		}
	}

	// ---- CM-X24: R1 fails -> R2 switches target directly from V2 to V3 ----
	private static void testCmX24AbortV2ThenSwitchTargetToV3() throws Exception {
		System.out.println("\n--- [CM-X24] R1 Failed (V2) -> R2 Directly Targets V3 (Safe 0-Commit vs Unsafe Partial-Commit) ---");
		// Sub-case 24A: R1 strict-mode fails with 0 commits & 0 window instances -> direct switch V1 -> V3 ALLOWED!
		String safeName = "probe.hard.SwitchSafe24";
		byte[] sV1 = compileSingle(safeName, "package probe.hard; public class SwitchSafe24 { public int x; public SwitchSafe24(int x) { this.x=x; } }");
		byte[] sV2 = compileSingle(safeName, "package probe.hard; public class SwitchSafe24 { public int x; public long v2f; public SwitchSafe24(int x) { this.x=x; } }");
		byte[] sV3 = compileSingle(safeName, "package probe.hard; public class SwitchSafe24 { public int x; public long v3f; public SwitchSafe24(int x) { this.x=x; } }");
		ClassLoader loaderSafe = new MapLoader(Map.of(safeName, sV1));
		Class<?> clsSafe = Class.forName(safeName, true, loaderSafe);
		Object objSafe = clsSafe.getConstructor(int.class).newInstance(7);

		try (MigrationHandle ignored = RemoldMigrations.register(
			loaderSafe, safeName, MigrationKey.of(SchemaFingerprint.compute(sV1), SchemaFingerprint.compute(sV2)),
			(old, ctx) -> { throw new IllegalStateException("Strict R1 abort before any write"); }
		)) {
			MigrationReport r1 = CustomMigrationEngine.execute(clsSafe, sV1, sV2, inst);
			check("[CM-X24a] strict R1 aborted with 0 writes and 0 window instances",
				r1.status() == Status.ABORTED_EXECUTION && r1.migratedCount() == 0 && r1.windowSkipped() == 0);
		}
		try (MigrationHandle ignored = RemoldMigrations.register(
			loaderSafe, safeName, MigrationKey.of(SchemaFingerprint.compute(sV1), SchemaFingerprint.compute(sV3)),
			(old, ctx) -> MigrationResult.builder().setLong("v3f", old.getInt("x") * 100L).build()
		)) {
			MigrationReport r2 = CustomMigrationEngine.execute(clsSafe, sV1, sV3, inst);
			check("[CM-X24a] after 0-commit strict failure, R2 switching directly V1->V3 succeeded (" + r2 + ")",
				r2.status() == Status.APPLIED && clsSafe.getField("v3f").getLong(objSafe) == 700L
					&& fieldAbsent(clsSafe, "v2f"));
		}

		// Sub-case 24B: R1 chunked commits partial V2 instances -> R2 attempting V1 -> V3 MUST BE REJECTED!
		String unsafeName = "probe.hard.SwitchUnsafe24";
		byte[] uV1 = compileSingle(unsafeName, "package probe.hard; public class SwitchUnsafe24 { public int x; public SwitchUnsafe24(int x) { this.x=x; } }");
		byte[] uV2 = compileSingle(unsafeName, "package probe.hard; public class SwitchUnsafe24 { public int x; public long v2f; public SwitchUnsafe24(int x) { this.x=x; } }");
		byte[] uV3 = compileSingle(unsafeName, "package probe.hard; public class SwitchUnsafe24 { public int x; public long v3f; public SwitchUnsafe24(int x) { this.x=x; } }");
		ClassLoader loaderUnsafe = new MapLoader(Map.of(unsafeName, uV1));
		Class<?> clsUnsafe = Class.forName(unsafeName, true, loaderUnsafe);
		List<Object> unsafeList = new ArrayList<>();
		for (int i = 0; i < 6; i++) unsafeList.add(clsUnsafe.getConstructor(int.class).newInstance(i));
		AtomicInteger uCalls = new AtomicInteger();
		try (MigrationHandle ignored = RemoldMigrations.register(
			loaderUnsafe, unsafeName, MigrationKey.of(SchemaFingerprint.compute(uV1), SchemaFingerprint.compute(uV2)),
			(old, ctx) -> {
				if (uCalls.getAndIncrement() >= 2) throw new IllegalStateException("fail after 2 commits");
				return MigrationResult.builder().setLong("v2f", 1L).build();
			},
			MigrationConfig.builder().chunked(true).chunkSize(2).maxFailuresPerRound(1).build()
		)) {
			MigrationReport r1 = CustomMigrationEngine.execute(clsUnsafe, uV1, uV2, inst);
			check("[CM-X24b] chunked R1 committed 2 instances before abort",
				r1.status() == Status.ABORTED_EXECUTION && r1.migratedCount() == 2);
		}
		try (MigrationHandle ignored = RemoldMigrations.register(
			loaderUnsafe, unsafeName, MigrationKey.of(SchemaFingerprint.compute(uV1), SchemaFingerprint.compute(uV3)),
			(old, ctx) -> MigrationResult.builder().setLong("v3f", 99L).build(),
			MigrationConfig.builder().recoveryPolicy(RecoveryPolicy.RESUME_PARTIAL).build()
		)) {
			MigrationReport r2 = CustomMigrationEngine.execute(clsUnsafe, uV1, uV3, inst);
			check("[CM-X24b] after partial V2 commits, R2 switching directly V1->V3 rejected (" + r2.status() + ")",
				r2.status() == Status.REJECTED_RECOVERY_PLAN_DRIFT && !r2.stageCApplied() && unsafeList.size() == 6);
		}
	}

	// ---- CM-X25: Object paused mid-constructor spanning Stage A -> B -> C ----
	private static void testCmX25ConstructorBlockedAcrossStageABC() throws Exception {
		System.out.println("\n--- [CM-X25] Constructor Paused Across Full Stage A -> B -> C ---");
		String gateName = "probe.hard.CtorGate25";
		String clsName = "probe.hard.SlowCtor25";
		String gateSrc = """
			package probe.hard;
			import java.util.concurrent.CountDownLatch;
			public final class CtorGate25 {
				public static volatile boolean pause = false;
				public static final CountDownLatch ENTERED = new CountDownLatch(1);
				public static final CountDownLatch RELEASE = new CountDownLatch(1);
			}
			""";
		Map<String, byte[]> c1 = compileAll(Map.of(
			gateName, gateSrc,
			clsName, "package probe.hard; public class SlowCtor25 { public int a; public SlowCtor25(int a) { this.a = a; } }"
		));
		byte[] v2 = compileAll(Map.of(
			gateName, gateSrc,
			clsName, """
				package probe.hard;
				public class SlowCtor25 {
					public int a;
					public long b;
					public SlowCtor25(int a) {
						this.a = a;
						if (CtorGate25.pause) {
							CtorGate25.ENTERED.countDown();
							try { CtorGate25.RELEASE.await(); } catch (InterruptedException ignored) { }
						}
						this.b = 888L;
					}
				}
				"""
		)).get(clsName);

		ClassLoader loader = new MapLoader(c1);
		Class<?> gateCls = Class.forName(gateName, true, loader);
		Class<?> cls = Class.forName(clsName, true, loader);
		Constructor<?> ctor = cls.getConstructor(int.class);
		Object pre = ctor.newInstance(5);

		CountDownLatch entered = (CountDownLatch) gateCls.getField("ENTERED").get(null);
		CountDownLatch release = (CountDownLatch) gateCls.getField("RELEASE").get(null);
		AtomicReference<Object> blockedInst = new AtomicReference<>();
		Thread ctorThread = new Thread(() -> {
			try { blockedInst.set(ctor.newInstance(99)); } catch (Throwable t) { fail("[CM-X25] ctor threw: " + t); }
		}, "cm-x25-ctor");
		ctorThread.setDaemon(true);

		try (MigrationHandle ignored = RemoldMigrations.register(
			loader, clsName,
			MigrationKey.of(SchemaFingerprint.compute(c1.get(clsName)), SchemaFingerprint.compute(v2)),
			(old, ctx) -> MigrationResult.builder().setLong("b", old.getInt("a") * 100L).build()
		)) {
			MigrationReport r = CustomMigrationEngine.execute(
				cls, c1.get(clsName), v2, null, SafetyGate.defaultConservative(), RedefineOp.of(inst),
				InstanceCollector.defaultNative(),
				() -> {
					try {
						gateCls.getField("pause").setBoolean(null, true);
						ctorThread.start();
						if (!entered.await(5, TimeUnit.SECONDS)) throw new RuntimeException("ctor did not pause");
					} catch (Exception e) {
						throw new RuntimeException(e);
					}
				}
			);
			// Release constructor ONLY AFTER Stage C has completely converged!
			check("[CM-X25] Stage C converged while ctor thread was still blocked inside <init>",
				r.status() == Status.APPLIED && r.stageCApplied() && ctorThread.isAlive()
					&& r.windowSkipped() == 1 && r.migratedCount() == 1);
			release.countDown();
			ctorThread.join(5000);
			Field fB = cls.getField("b");
			check("[CM-X25] pre-existing migrated to 500L; blocked V2 ctor completed cleanly to 888L",
				fB.getLong(pre) == 500L && blockedInst.get() != null && fB.getLong(blockedInst.get()) == 888L);
		}
	}

	// ---- CM-X26: Late Stage B Field handle vs Stage C layout compaction ----
	private static void testCmX26LateStageBFieldHandleVsStageCLayoutShift() throws Exception {
		System.out.println("\n--- [CM-X26] Late Stage B Field Acquisition vs Stage C Layout Shift Detection ---");
		String ptName = "probe.hard.Pt26";
		String clsName = "probe.hard.Shift26";
		String ptSrc = "package probe.hard; public final class Pt26 { public final float x, y; public Pt26(float x, float y) { this.x=x; this.y=y; } }";
		String v1Src = "package probe.hard; public class Shift26 { public long pad1=1, pad2=2; public float x, y; public Shift26(float x, float y) { this.x=x; this.y=y; } }";
		String v2Src = "package probe.hard; public class Shift26 { public Pt26 p; public Shift26(float x, float y) { this.p=new Pt26(x,y); } }";
		Map<String, byte[]> c1 = compileAll(Map.of(ptName, ptSrc, clsName, v1Src));
		Map<String, byte[]> c2 = compileAll(Map.of(ptName, ptSrc, clsName, v2Src));
		byte[] v1 = c1.get(clsName);
		byte[] v2 = c2.get(clsName);

		ClassLoader loader = new MapLoader(c1);
		Class<?> ptCls = Class.forName(ptName, true, loader);
		Class<?> cls = Class.forName(clsName, true, loader);
		Constructor<?> ptCtor = ptCls.getConstructor(float.class, float.class);
		Object obj = cls.getConstructor(float.class, float.class).newInstance(3.0f, 4.0f);

		AtomicLong stageAOffset = new AtomicLong(-1L);
		AtomicReference<Field> lateStageBField = new AtomicReference<>();
		SafetyGate waiveAll = diff -> GateVerdict.waiveNoReaders("CM-X26");
		try (MigrationHandle ignored = RemoldMigrations.register(
			loader, clsName,
			MigrationKey.of(SchemaFingerprint.compute(v1), SchemaFingerprint.compute(v2),
				Set.of("x:F", "y:F"), Set.of("p:Lprobe/hard/Pt26;")),
			(old, ctx) -> {
				// Simulate an external library acquiring & caching Field("p") late during Stage B (Stage A layout)!
				Field fStageA = cls.getDeclaredField("p");
				lateStageBField.set(fStageA);
				stageAOffset.set(UNSAFE.objectFieldOffset(fStageA));
				return MigrationResult.builder()
					.setRef("p", ptCtor.newInstance(old.getFloat("x"), old.getFloat("y")))
					.build();
			}
		)) {
			MigrationReport r = CustomMigrationEngine.execute(
				cls, v1, v2, null, waiveAll, RedefineOp.of(inst),
				InstanceCollector.defaultNative(), null
			);
			Field freshStageCField = cls.getDeclaredField("p");
			long stageCOffset = UNSAFE.objectFieldOffset(freshStageCField);
			Object pt = freshStageCField.get(obj);
			check("[CM-X26] Stage C compacted layout (stageAOffset=" + stageAOffset.get() + " -> stageCOffset=" + stageCOffset
				+ ") and MigrationReport signaled layoutShiftedAtStageC=true",
				r.status() == Status.APPLIED && r.layoutShiftedAtStageC()
					&& lateStageBField.get() != null && stageAOffset.get() != stageCOffset
					&& pt != null && ptCls.getField("x").getFloat(pt) == 3.0f);
		}
	}

	// ---- CM-X27: Pre-flight rejection of loaderB (incl. subclass), unload loaderB, create loaderC same name ----
	private static void testCmX27LoaderBUnloadThenLoaderCSameNameZeroResidue() throws Exception {
		System.out.println("\n--- [CM-X27] Pre-Flight Cross-Loader Rejection -> Unload loaderB -> Fresh loaderC Same Name ---");
		String baseName = "probe.hard.Base27";
		String subName = "probe.hard.Sub27";
		Map<String, byte[]> c1 = compileAll(Map.of(
			baseName, "package probe.hard; public class Base27 { public int a = 1; }",
			subName, "package probe.hard; public class Sub27 extends Base27 { public int b = 2; }"
		));
		Map<String, byte[]> c2 = compileAll(Map.of(
			baseName, "package probe.hard; public class Base27 { public int a = 1; public long a2; }",
			subName, "package probe.hard; public class Sub27 extends Base27 { public int b = 2; }"
		));

		ClassLoader loaderA = new MapLoader(c1);
		Class<?> baseA = Class.forName(baseName, true, loaderA);
		Class<?> subA = Class.forName(subName, true, loaderA);
		Object instSubA = subA.getConstructor().newInstance();

		// Migrate loaderA cleanly while it is the sole defining loader.
		try (MigrationHandle ignored = RemoldMigrations.register(
			loaderA, baseName,
			MigrationKey.of(SchemaFingerprint.compute(c1.get(baseName)), SchemaFingerprint.compute(c2.get(baseName))),
			(old, ctx) -> MigrationResult.builder().setLong("a2", old.getInt("a") * 10L).build()
		)) {
			MigrationReport rA = CustomMigrationEngine.execute(baseA, c1.get(baseName), c2.get(baseName), inst);
			check("[CM-X27] loaderA sole-loader migration succeeded", rA.status() == Status.APPLIED);
		}

		// Load loaderB in an isolated frame, assert pre-flight rejection, then drop and GC-unload loaderB!
		WeakReference<ClassLoader> weakB = runLoaderBConflictAttempt(c1, c2, baseName, subName);
		for (int i = 0; i < 40 && weakB.get() != null; i++) {
			byte[] junk = new byte[1024 * 1024];
			if (junk.length == 0) System.out.print("");
			System.gc();
			Thread.sleep(20);
		}
		check("[CM-X27] loaderB fully unloaded by GC", weakB.get() == null);

		// Create fresh loaderC loading the exact same binary names Base27 / Sub27!
		ClassLoader loaderC = new MapLoader(c1);
		Class<?> baseC = Class.forName(baseName, true, loaderC);
		Class<?> subC = Class.forName(subName, true, loaderC);
		Object instSubC = subC.getConstructor().newInstance();

		check("[CM-X27] loaderA Dictionary completely unpoisoned after loaderB unload + loaderC load",
			Class.forName(baseName, false, loaderA) == baseA
				&& Class.forName(subName, false, loaderA) == subA
				&& baseA.getField("a2").getLong(instSubA) == 10L);
		check("[CM-X27] loaderC resolved its own fresh Base27/Sub27 with zero Dictionary residue",
			Class.forName(baseName, false, loaderC) == baseC
				&& baseC != baseA && baseC.getClassLoader() == loaderC
				&& subC.getSuperclass() == baseC && subC.getField("b").getInt(instSubC) == 2);
	}

	private static WeakReference<ClassLoader> runLoaderBConflictAttempt(
		Map<String, byte[]> c1, Map<String, byte[]> c2, String baseName, String subName
	) throws Exception {
		ClassLoader loaderB = new MapLoader(c1);
		Class<?> baseB = Class.forName(baseName, true, loaderB);
		Class<?> subB = Class.forName(subName, true, loaderB);
		try (MigrationHandle ignored = RemoldMigrations.register(
			loaderB, baseName,
			MigrationKey.of(SchemaFingerprint.compute(c1.get(baseName)), SchemaFingerprint.compute(c2.get(baseName))),
			(old, ctx) -> MigrationResult.builder().setLong("a2", 99L).build()
		)) {
			MigrationReport rB = CustomMigrationEngine.execute(baseB, c1.get(baseName), c2.get(baseName), inst);
			check("[CM-X27] pre-flight CrossLoaderConflictGate blocked loaderB before Stage A (" + rB.status() + ")",
				rB.status() == Status.REJECTED_CROSS_LOADER_CONFLICT && !rB.stageAApplied() && subB != null);
		}
		return new WeakReference<>(loaderB);
	}

	// ---- CM-X28: Stage C InternalError trips global HotSwapCircuitBreaker -> blocks unrelated class ----
	private static void testCmX28StageCInternalErrorTripsGlobalCircuitBreaker() throws Exception {
		System.out.println("\n--- [CM-X28] Stage C InternalError -> Global Circuit Breaker Blocks Unrelated Class ---");
		String doomedName = "probe.hard.Doomed28";
		String otherName = "probe.hard.Unrelated28";
		byte[] dV1 = compileSingle(doomedName, "package probe.hard; public class Doomed28 { public int a = 1; }");
		byte[] dV2 = compileSingle(doomedName, "package probe.hard; public class Doomed28 { public int a = 1; public long b; }");
		byte[] oV1 = compileSingle(otherName, "package probe.hard; public class Unrelated28 { public int x = 1; }");
		byte[] oV2 = compileSingle(otherName, "package probe.hard; public class Unrelated28 { public int x = 1; public long y; }");

		ClassLoader loader = new MapLoader(Map.of(doomedName, dV1, otherName, oV1));
		Class<?> doomedCls = Class.forName(doomedName, true, loader);
		Class<?> otherCls = Class.forName(otherName, true, loader);
		Object doomedObj = doomedCls.getConstructor().newInstance();
		Object otherObj = otherCls.getConstructor().newInstance();

		AtomicInteger stageCount = new AtomicInteger();
		RedefineOp stageCFailsWithInternalError = (c, bytes) -> {
			if (stageCount.incrementAndGet() == 2) {
				throw new InternalError("Simulated JVMTI_ERROR_INTERNAL at Stage C");
			}
			inst.redefineClasses(new ClassDefinition(c, bytes));
		};
		AtomicInteger unrelatedRedefineCalls = new AtomicInteger();
		RedefineOp countingOp = (c, bytes) -> {
			unrelatedRedefineCalls.incrementAndGet();
			inst.redefineClasses(new ClassDefinition(c, bytes));
		};

		try {
			try (MigrationHandle h1 = RemoldMigrations.register(
				loader, doomedName, MigrationKey.of(SchemaFingerprint.compute(dV1), SchemaFingerprint.compute(dV2)),
				(old, ctx) -> MigrationResult.builder().setLong("b", 10L).build()
			); MigrationHandle h2 = RemoldMigrations.register(
				loader, otherName, MigrationKey.of(SchemaFingerprint.compute(oV1), SchemaFingerprint.compute(oV2)),
				(old, ctx) -> MigrationResult.builder().setLong("y", 20L).build()
			)) {
				MigrationReport rDoomed = CustomMigrationEngine.execute(
					doomedCls, dV1, dV2, null, SafetyGate.defaultConservative(),
					stageCFailsWithInternalError, InstanceCollector.defaultNative(), null
				);
				check("[CM-X28] Stage C InternalError returns FATAL_JVM_INTERNAL and trips global breaker (" + rDoomed + ")",
					rDoomed.status() == Status.FATAL_JVM_INTERNAL
						&& rDoomed.failureSeverity() == FailureSeverity.FATAL_GLOBAL_TRIP
						&& rDoomed.requiresJvmRestart()
						&& rDoomed.migratedCount() == 1
						&& doomedObj != null
						&& HotSwapCircuitBreaker.isTripped());

				MigrationReport rOther = CustomMigrationEngine.execute(
					otherCls, oV1, oV2, null, SafetyGate.defaultConservative(),
					countingOp, InstanceCollector.defaultNative(), null
				);
				check("[CM-X28] unrelated class rejected immediately with REJECTED_GLOBAL_CIRCUIT_OPEN & 0 redefines (" + rOther + ")",
					rOther.status() == Status.REJECTED_GLOBAL_CIRCUIT_OPEN
						&& rOther.failureSeverity() == FailureSeverity.FATAL_GLOBAL_TRIP
						&& rOther.requiresJvmRestart()
						&& otherObj != null
						&& unrelatedRedefineCalls.get() == 0);
			}
		} finally {
			HotSwapCircuitBreaker.resetForTesting();
		}
	}

	// ---- CM-X29: Pre-computed identityHashCode + contended synchronized(obj) monitor across migration ----
	private static void testCmX29IdentityHashAndContendedMonitorAcrossMigration() throws Exception {
		System.out.println("\n--- [CM-X29] Object Header Integrity: identityHashCode + Contended Monitor Across Migration ---");
		String clsName = "probe.hard.Monitored29";
		byte[] v1 = compileSingle(clsName, "package probe.hard; public class Monitored29 { public int balance; public int reserved; public Monitored29(int b, int r) { this.balance=b; this.reserved=r; } }");
		byte[] v2 = compileSingle(clsName, "package probe.hard; public class Monitored29 { public long available; public long frozen; public Monitored29(int b, int r) { this.available=(long)b-r; this.frozen=r; } }");

		ClassLoader loader = new MapLoader(Map.of(clsName, v1));
		Class<?> cls = Class.forName(clsName, true, loader);
		Object obj = cls.getConstructor(int.class, int.class).newInstance(5000, 1200);

		int hashBefore = System.identityHashCode(obj);
		CountDownLatch lockHeld = new CountDownLatch(1);
		CountDownLatch releaseLock = new CountDownLatch(1);
		AtomicBoolean contenderAcquired = new AtomicBoolean(false);

		Thread holder = new Thread(() -> {
			synchronized (obj) {
				lockHeld.countDown();
				try { releaseLock.await(10, TimeUnit.SECONDS); } catch (InterruptedException ignored) { }
			}
		}, "cm-x29-monitor-holder");
		holder.setDaemon(true);
		holder.start();
		check("[CM-X29] monitor holder acquired synchronized(obj)", lockHeld.await(5, TimeUnit.SECONDS));

		// Start contender thread to inflate monitor before Stage A!
		Thread contender = new Thread(() -> {
			synchronized (obj) {
				contenderAcquired.set(true);
			}
		}, "cm-x29-monitor-contender");
		contender.setDaemon(true);
		contender.start();
		Thread.sleep(25);

		SafetyGate waiveAll = diff -> GateVerdict.waiveNoReaders("CM-X29");
		try (MigrationHandle ignored = RemoldMigrations.register(
			loader, clsName,
			MigrationKey.of(SchemaFingerprint.compute(v1), SchemaFingerprint.compute(v2),
				Set.of("balance:I", "reserved:I"), Set.of("available:J", "frozen:J")),
			(old, ctx) -> MigrationResult.builder()
				.setLong("available", (long) old.getInt("balance") - old.getInt("reserved"))
				.setLong("frozen", old.getInt("reserved"))
				.build()
		)) {
			MigrationReport r = CustomMigrationEngine.execute(
				cls, v1, v2, null, waiveAll, RedefineOp.of(inst),
				InstanceCollector.defaultNative(), null
			);
			check("[CM-X29] migration succeeded while monitor actively held & contended (" + r + ")",
				r.status() == Status.APPLIED && r.stageCApplied() && !contenderAcquired.get());
		} finally {
			releaseLock.countDown();
		}
		holder.join(5000);
		contender.join(5000);
		check("[CM-X29] identityHashCode preserved & contended monitor released cleanly & migrated values exact",
			System.identityHashCode(obj) == hashBefore
				&& contenderAcquired.get()
				&& cls.getField("available").getLong(obj) == 3800L
				&& cls.getField("frozen").getLong(obj) == 1200L);
	}

	// ---- CM-X30: Obsolete V1 method frame blocked until Stage C completes (retained vs deleted field) ----
	private static void testCmX30ObsoleteV1MethodFrameBlockedUntilAfterStageC() throws Exception {
		System.out.println("\n--- [CM-X30] Obsolete V1 Method Frame Blocked Across Stage A/B/C ---");
		String clsName = "probe.hard.ObsFrame30";
		byte[] v1 = compileSingle(clsName, """
			package probe.hard;
			import java.util.concurrent.CountDownLatch;
			public class ObsFrame30 {
				public int oldVal;
				public String retained;
				public ObsFrame30(int v, String r) { this.oldVal = v; this.retained = r; }
				public String waitAndReadRetained(CountDownLatch in, CountDownLatch go) throws Exception {
					in.countDown();
					go.await();
					return "retained=" + this.retained;
				}
				public int waitAndReadDeleted(CountDownLatch in, CountDownLatch go) throws Exception {
					in.countDown();
					go.await();
					return this.oldVal;
				}
			}
			""");
		byte[] v2 = compileSingle(clsName, """
			package probe.hard;
			import java.util.concurrent.CountDownLatch;
			public class ObsFrame30 {
				public long newVal;
				public String retained;
				public ObsFrame30(int v, String r) { this.newVal = v * 2L; this.retained = r; }
				public String waitAndReadRetained(CountDownLatch in, CountDownLatch go) { return "v2:" + retained; }
				public int waitAndReadDeleted(CountDownLatch in, CountDownLatch go) { return (int) newVal; }
			}
			""");

		ClassLoader loader = new MapLoader(Map.of(clsName, v1));
		Class<?> cls = Class.forName(clsName, true, loader);
		Object obj = cls.getConstructor(int.class, String.class).newInstance(42, "keep-me");
		Method mRetained = cls.getMethod("waitAndReadRetained", CountDownLatch.class, CountDownLatch.class);
		Method mDeleted = cls.getMethod("waitAndReadDeleted", CountDownLatch.class, CountDownLatch.class);

		CountDownLatch inRet = new CountDownLatch(1), goRet = new CountDownLatch(1);
		CountDownLatch inDel = new CountDownLatch(1), goDel = new CountDownLatch(1);
		AtomicReference<String> retOut = new AtomicReference<>();
		AtomicReference<Throwable> delErr = new AtomicReference<>();

		Thread tRet = new Thread(() -> {
			try { retOut.set((String) mRetained.invoke(obj, inRet, goRet)); } catch (Throwable t) { fail("[CM-X30] retained threw: " + t); }
		}, "cm-x30-retained");
		Thread tDel = new Thread(() -> {
			try { mDeleted.invoke(obj, inDel, goDel); }
			catch (Throwable t) { delErr.set(t.getCause() != null ? t.getCause() : t); }
		}, "cm-x30-deleted");
		tRet.setDaemon(true); tDel.setDaemon(true);
		tRet.start(); tDel.start();
		check("[CM-X30] both V1 obsolete frames paused on stack before Stage A",
			inRet.await(5, TimeUnit.SECONDS) && inDel.await(5, TimeUnit.SECONDS));

		SafetyGate waiveAll = diff -> GateVerdict.waiveNoReaders("CM-X30");
		try (MigrationHandle ignored = RemoldMigrations.register(
			loader, clsName,
			MigrationKey.of(SchemaFingerprint.compute(v1), SchemaFingerprint.compute(v2),
				Set.of("oldVal:I"), Set.of("newVal:J")),
			(old, ctx) -> MigrationResult.builder().setLong("newVal", old.getInt("oldVal") * 2L).build()
		)) {
			MigrationReport r = CustomMigrationEngine.execute(
				cls, v1, v2, null, waiveAll, RedefineOp.of(inst),
				InstanceCollector.defaultNative(), null
			);
			check("[CM-X30] Stage A->B->C completed while 2 V1 frames paused on stack", r.status() == Status.APPLIED);
		} finally {
			goRet.countDown();
			goDel.countDown();
		}
		tRet.join(5000);
		tDel.join(5000);
		check("[CM-X30] obsolete V1 frame reading retained field succeeded (retained=keep-me)",
			"retained=keep-me".equals(retOut.get()));
		check("[CM-X30] obsolete V1 frame reading Stage-C-deleted field threw NoSuchFieldError cleanly",
			delErr.get() instanceof NoSuchFieldError);
	}

	// ---- CM-X31: Parent & Child use different generations and one fails -> isolated marker slots ----
	private static void testCmX31ParentChildDifferentGenerationsOneFails() throws Exception {
		System.out.println("\n--- [CM-X31] Parent & Child Independent Generations (One Fails, One Succeeds) ---");
		String baseName = "probe.hard.Parent31";
		String subName = "probe.hard.Child31";
		Map<String, byte[]> c1 = compileAll(Map.of(
			baseName, "package probe.hard; public class Parent31 { public int p; public Parent31(int p) { this.p=p; } }",
			subName, "package probe.hard; public class Child31 extends Parent31 { public int c; public Child31(int p, int c) { super(p); this.c=c; } }"
		));
		Map<String, byte[]> c2 = compileAll(Map.of(
			baseName, "package probe.hard; public class Parent31 { public int p; public long p2; public Parent31(int p) { this.p=p; this.p2=p*10L; } }",
			subName, "package probe.hard; public class Child31 extends Parent31 { public int c; public long c2; public Child31(int p, int c) { super(p); this.c=c; this.c2=c*100L; } }"
		));

		ClassLoader loader = new MapLoader(c1);
		Class<?> baseCls = Class.forName(baseName, true, loader);
		Class<?> subCls = Class.forName(subName, true, loader);
		Object child = subCls.getConstructor(int.class, int.class).newInstance(3, 7);

		String baseMarker = StageAMigrationSkeleton.markerFieldName(baseCls);
		String subMarker = StageAMigrationSkeleton.markerFieldName(subCls);
		check("[CM-X31] parent and child have distinct Stage A marker field names (" + baseMarker + " != " + subMarker + ")",
			!baseMarker.equals(subMarker));

		// Step 1: Parent31 enters Stage A and ABORTS -> Parent31 keeps its Stage A marker field!
		byte[] bV1 = c1.get(baseName);
		byte[] bV2 = c2.get(baseName);
		try (MigrationHandle ignored = RemoldMigrations.register(
			loader, baseName, MigrationKey.of(SchemaFingerprint.compute(bV1), SchemaFingerprint.compute(bV2)),
			(old, ctx) -> { throw new IllegalStateException("Parent31 intentional Stage B failure"); }
		)) {
			MigrationReport rParent = CustomMigrationEngine.execute(baseCls, bV1, bV2, inst);
			check("[CM-X31] Parent31 aborted at Stage A retaining its own marker field",
				rParent.status() == Status.ABORTED_EXECUTION && rParent.stageAApplied() && !rParent.stageCApplied()
					&& !fieldAbsent(baseCls, baseMarker));
		}

		// Step 2: Child31 migrates cleanly to Stage C WHILE Parent31 is still sitting at Stage A!
		// Pass Parent31's live Stage A super schema (bV2 has {p, p2}) to superResolver.
		Function<String, byte[]> superRes = internal -> "probe/hard/Parent31".equals(internal) ? bV2 : null;
		byte[] sV1 = c1.get(subName);
		byte[] sV2 = c2.get(subName);
		try (MigrationHandle ignored = RemoldMigrations.register(
			loader, subName,
			MigrationKey.of(SchemaFingerprint.compute(sV1, superRes), SchemaFingerprint.compute(sV2, superRes),
				Set.of("c:I"), Set.of("c2:J")),
			(old, ctx) -> MigrationResult.builder().setLong("c2", old.getInt("c") * 100L).build()
		)) {
			MigrationReport rChild = CustomMigrationEngine.execute(
				subCls, sV1, sV2, superRes, SafetyGate.defaultConservative(),
				RedefineOp.of(inst), InstanceCollector.defaultNative(), null
			);
			check("[CM-X31] Child31 converged cleanly to Stage C while Parent31 remained at Stage A (" + rChild + ")",
				rChild.status() == Status.APPLIED && rChild.stageCApplied()
					&& subCls.getField("c2").getLong(child) == 700L
					&& fieldAbsent(subCls, subMarker)
					&& !fieldAbsent(baseCls, baseMarker));
		}
	}

	// ---- CM-X32: Callback & Stage C succeed, but report/ledger commit hook throws ----
	private static void testCmX32ReportCommitHookFailurePreservesTruthfulHeapCounts() throws Exception {
		System.out.println("\n--- [CM-X32] Heap Migration Succeeds, Report/Ledger Commit Hook Throws ---");
		String clsName = "probe.hard.Ledger32";
		byte[] v1 = compileSingle(clsName, "package probe.hard; public class Ledger32 { public int a; public Ledger32(int a) { this.a=a; } }");
		byte[] v2 = compileSingle(clsName, "package probe.hard; public class Ledger32 { public int a; public long b; public Ledger32(int a) { this.a=a; this.b=a*10L; } }");

		ClassLoader loader = new MapLoader(Map.of(clsName, v1));
		Class<?> cls = Class.forName(clsName, true, loader);
		List<Object> list = new ArrayList<>();
		for (int i = 0; i < 5; i++) list.add(cls.getConstructor(int.class).newInstance(i + 1));

		ExecutionOptions failingReportCommit = ExecutionOptions.builder()
			.reportCommitHook(rep -> { throw new RuntimeException("Simulated ledger persistence I/O failure"); })
			.build();
		try (MigrationHandle ignored = RemoldMigrations.register(
			loader, clsName, MigrationKey.of(SchemaFingerprint.compute(v1), SchemaFingerprint.compute(v2)),
			(old, ctx) -> MigrationResult.builder().setLong("b", old.getInt("a") * 10L).build()
		)) {
			MigrationReport r = CustomMigrationEngine.execute(
				cls, v1, v2, null, SafetyGate.defaultConservative(),
				RedefineOp.of(inst), InstanceCollector.defaultNative(), null, failingReportCommit
			);
			Field fB = cls.getField("b");
			int actualMigrated = 0;
			for (int i = 0; i < 5; i++) {
				if (fB.getLong(list.get(i)) == (i + 1) * 10L) actualMigrated++;
			}
			check("[CM-X32] ABORTED_REPORT_COMMIT preserves exact real heap state (migrated==5, stageA=true, stageC=true) (" + r + ")",
				r.status() == Status.ABORTED_REPORT_COMMIT
					&& r.stageAApplied() && r.stageCApplied()
					&& r.migratedCount() == 5 && actualMigrated == 5);
		}
	}

	// ---- Helpers ----

	private static boolean fieldAbsent(Class<?> cls, String name) {
		try {
			cls.getDeclaredField(name);
			return false;
		} catch (NoSuchFieldException expected) {
			return true;
		}
	}

	private static byte[] compileSingle(String className, String src) throws Exception {
		return compileAll(Map.of(className, src)).get(className);
	}

	private static final class MapLoader extends ClassLoader {
		private final Map<String, byte[]> map;

		MapLoader(Map<String, byte[]> map) {
			super(AdversarialHardeningProbe.class.getClassLoader());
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
			throw new IllegalStateException("Compile failed: " + diags.getDiagnostics());
		}
		Map<String, byte[]> res = new LinkedHashMap<>();
		for (Map.Entry<String, ByteArrayOutputStream> e : out.entrySet()) {
			res.put(e.getKey(), e.getValue().toByteArray());
		}
		return res;
	}

	private static void check(String label, boolean cond) {
		if (cond) {
			System.out.println("   [OK]   " + label);
		} else {
			System.out.println("   [FAIL] " + label);
			failures++;
		}
	}

	private static void fail(String msg) {
		System.out.println("   [FAIL] " + msg);
		failures++;
	}
}
