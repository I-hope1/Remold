import remold.migration.MigrationHandle;
import remold.migration.MigrationKey;
import remold.migration.MigrationReport;
import remold.migration.MigrationReport.Status;
import remold.migration.MigrationResult;
import remold.migration.RemoldMigrations;
import remold.ref.migration.CustomMigrationEngine;
import remold.ref.migration.CustomMigrationEngine.GateVerdict;
import remold.ref.migration.CustomMigrationEngine.InstanceCollector;
import remold.ref.migration.CustomMigrationEngine.RedefineOp;
import remold.ref.migration.CustomMigrationEngine.SafetyGate;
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
import java.util.concurrent.atomic.AtomicReference;

/**
 * Real JBR 21 regression and empirical probe covering:
 * <ol>
 *   <li><b>[R1] Bug #1 regression</b>: {@code <clinit>} in flight on another thread must withhold Stage A/C
 *       with {@code ABORTED_INITIALIZING}, whereas a truly never-initialized class skips migration and
 *       proceeds to Stage C with {@code SKIPPED_UNINITIALIZED}.</li>
 *   <li><b>[R2] Bug #2 regression</b>: An in-flight V2 {@code <init>} paused mid-constructor (after
 *       {@code super()}, before body &amp; {@code RETURN}) already carries {@code $remold$migGen == roundGenId},
 *       so Stage B skips it instead of mistaking it for a V1 pre-existing instance.</li>
 *   <li><b>[R3] Bug #3 regression</b>: Round 1 aborts at Stage A leaving Round-1 window instances marked with
 *       {@code gen = G1}; Round 2 allocates monotonic {@code gen = G2 != G1}, migrating both V1 ({@code 0})
 *       and Round-1 ({@code G1}) instances while skipping only Round-2 ({@code G2}) window instances.</li>
 *   <li><b>[J1] C2 JIT deopt barrier</b>: Hot C2-compiled reader warmed up on V1 and Stage A (reading {@code 0L}
 *       from new field) immediately observes migrated V2 values after Stage C deoptimization.</li>
 *   <li><b>[J2] On-stack obsolete V1 method</b>: Empirical observation of what JBR 21 DCEVM actually does
 *       when an already-active V1 stack frame executes {@code GETFIELD} on a field deleted by Stage C.</li>
 * </ol>
 */
public final class MigrationJitAndObsoleteProbe {

	private static int failures;
	private static Instrumentation inst;

	public static void main(String[] args) throws Exception {
		inst = P05Agent.instrumentation();
		System.out.println("=== Migration Bug Regressions (R1..R3) + C2 JIT & Obsolete Method Probe (J1..J2) ===");
		System.out.printf(Locale.ROOT, "   java.version=%s  libtool=%s%n",
			System.getProperty("java.version"),
			System.getProperty("remold.path.libtool", "<default>"));
		check("P05Agent instrumentation attached", inst != null);
		check("native LibTool initialized", LibTool.initialized() || LibTool.tryInit());

		testR1ClinitInFlightVsNeverInitialized();
		testR2InFlightV2ConstructorMarkedRightAfterSuper();
		testR3MultiRoundStageAAbortMonotonicGenId();
		testJ1C2JitDeoptBarrier();
		testJ2OnStackObsoleteV1MethodEmpirical();

		check("final JVMTI taggedObjectCount == 0", LibTool.taggedObjectCount() == 0);
		System.out.println("\n=== JIT & REGRESSION PROBE SUMMARY: "
			+ (failures == 0 ? "ALL CHECKS PASSED" : failures + " CHECK(S) FAILED") + " ===");
		if (failures != 0) System.exit(1);
	}

	// ---- [R1] Bug #1: <clinit> in flight vs truly never initialized ----
	private static void testR1ClinitInFlightVsNeverInitialized() throws Exception {
		System.out.println("\n--- [R1] <clinit> In-Flight Guard vs Truly Uninitialized Control ---");
		String barrierName = "probe.jit.ClinitBarrier";
		String targetNameInFlight = "probe.jit.SlowInitInFlight";
		String targetNameNever = "probe.jit.SlowInitNever";

		Map<String, byte[]> v1Map = compileAll(Map.of(
			barrierName, """
				package probe.jit;
				import java.util.concurrent.CountDownLatch;
				public final class ClinitBarrier {
					public static final CountDownLatch ENTERED = new CountDownLatch(1);
					public static final CountDownLatch RELEASE = new CountDownLatch(1);
				}
				""",
			targetNameInFlight, """
				package probe.jit;
				public class SlowInitInFlight {
					static {
						ClinitBarrier.ENTERED.countDown();
						try { ClinitBarrier.RELEASE.await(); } catch (InterruptedException ignored) { }
					}
					public int a = 1;
				}
				""",
			targetNameNever, """
				package probe.jit;
				public class SlowInitNever {
					static {
						ClinitBarrier.ENTERED.countDown();
						try { ClinitBarrier.RELEASE.await(); } catch (InterruptedException ignored) { }
					}
					public int a = 1;
				}
				"""
		));
		Map<String, byte[]> v2Map = compileAll(Map.of(
			barrierName, """
				package probe.jit;
				import java.util.concurrent.CountDownLatch;
				public final class ClinitBarrier {
					public static final CountDownLatch ENTERED = new CountDownLatch(1);
					public static final CountDownLatch RELEASE = new CountDownLatch(1);
				}
				""",
			targetNameInFlight, """
				package probe.jit;
				public class SlowInitInFlight {
					public int a = 1;
					public long b;
				}
				""",
			targetNameNever, """
				package probe.jit;
				public class SlowInitNever {
					public int a = 1;
					public long b;
				}
				"""
		));

		// Case 1A: <clinit> actively in-flight on another thread -> MUST return ABORTED_INITIALIZING (withhold Stage A/C)!
		ClassLoader loaderInFlight = new MapLoader(v1Map);
		Class<?> barrierCls = Class.forName(barrierName, true, loaderInFlight);
		Class<?> clsInFlight = Class.forName(targetNameInFlight, false, loaderInFlight);
		CountDownLatch entered = (CountDownLatch) barrierCls.getField("ENTERED").get(null);
		CountDownLatch release = (CountDownLatch) barrierCls.getField("RELEASE").get(null);

		Thread initThread = new Thread(() -> {
			try {
				Class.forName(targetNameInFlight, true, loaderInFlight);
			} catch (Throwable ignored) { }
		}, "r1-clinit-thread");
		initThread.setDaemon(true);
		initThread.start();
		check("[R1] background thread entered <clinit>", entered.await(5, TimeUnit.SECONDS));

		String fromFpInFlight = SchemaFingerprint.compute(v1Map.get(targetNameInFlight));
		String toFpInFlight = SchemaFingerprint.compute(v2Map.get(targetNameInFlight));
		try (MigrationHandle ignored = RemoldMigrations.register(
			loaderInFlight, targetNameInFlight, MigrationKey.of(fromFpInFlight, toFpInFlight),
			(old, ctx) -> MigrationResult.builder().setLong("b", 42L).build()
		)) {
			MigrationReport r = CustomMigrationEngine.execute(
				clsInFlight, v1Map.get(targetNameInFlight), v2Map.get(targetNameInFlight), inst);
			check("[R1] <clinit> in flight returns ABORTED_INITIALIZING without applying Stage C (" + r + ")",
				r.status() == Status.ABORTED_INITIALIZING && !r.stageCApplied());
		} finally {
			release.countDown();
			initThread.join(2000);
		}

		// Case 1B: Control — truly never initialized (no thread in <clinit>) -> SKIPPED_UNINITIALIZED & Stage C succeeds!
		ClassLoader loaderNever = new MapLoader(v1Map);
		Class<?> clsNever = Class.forName(targetNameNever, false, loaderNever);
		String fromFpNever = SchemaFingerprint.compute(v1Map.get(targetNameNever));
		String toFpNever = SchemaFingerprint.compute(v2Map.get(targetNameNever));
		try (MigrationHandle ignored = RemoldMigrations.register(
			loaderNever, targetNameNever, MigrationKey.of(fromFpNever, toFpNever),
			(old, ctx) -> MigrationResult.builder().setLong("b", 42L).build()
		)) {
			MigrationReport rNever = CustomMigrationEngine.execute(
				clsNever, v1Map.get(targetNameNever), v2Map.get(targetNameNever), inst);
			check("[R1] control (truly never initialized) skips migration and commits Stage C (" + rNever + ")",
				rNever.status() == Status.SKIPPED_UNINITIALIZED && rNever.stageAApplied() && rNever.stageCApplied());
		}
	}

	// ---- [R2] Bug #2: In-flight V2 <init> paused mid-constructor already carries $remold$migGen ----
	private static void testR2InFlightV2ConstructorMarkedRightAfterSuper() throws Exception {
		System.out.println("\n--- [R2] In-Flight V2 <init> Marked Immediately After super() ---");
		String gateName = "probe.jit.CtorGate";
		String clsName = "probe.jit.HalfBuilt";

		String gateSrc = """
			package probe.jit;
			import java.util.concurrent.CountDownLatch;
			public final class CtorGate {
				public static volatile boolean block = false;
				public static final CountDownLatch MID_CTOR = new CountDownLatch(1);
				public static final CountDownLatch RESUME_CTOR = new CountDownLatch(1);
			}
			""";
		Map<String, byte[]> v1Map = compileAll(Map.of(
			gateName, gateSrc,
			clsName, """
				package probe.jit;
				public class HalfBuilt {
					public int seed;
					public HalfBuilt(int seed) {
						super();
						this.seed = seed;
					}
				}
				"""
		));
		byte[] v2 = compileAll(Map.of(
			gateName, gateSrc,
			clsName, """
				package probe.jit;
				public class HalfBuilt {
					public int seed;
					public long total;
					public HalfBuilt(int seed) {
						super();
						this.seed = seed;
						if (CtorGate.block) {
							CtorGate.MID_CTOR.countDown();
							try { CtorGate.RESUME_CTOR.await(); } catch (InterruptedException ignored) { }
						}
						this.total = 999L;
					}
				}
				"""
		)).get(clsName);

		ClassLoader loader = new MapLoader(v1Map);
		Class<?> gateCls = Class.forName(gateName, true, loader);
		Class<?> cls = Class.forName(clsName, true, loader);
		Constructor<?> ctor = cls.getConstructor(int.class);

		Object preExisting = ctor.newInstance(42);
		CountDownLatch midCtor = (CountDownLatch) gateCls.getField("MID_CTOR").get(null);
		CountDownLatch resumeCtor = (CountDownLatch) gateCls.getField("RESUME_CTOR").get(null);
		AtomicReference<Object> halfBuiltRef = new AtomicReference<>();
		AtomicReference<Thread> ctorThreadRef = new AtomicReference<>();

		String fromFp = SchemaFingerprint.compute(v1Map.get(clsName));
		String toFp = SchemaFingerprint.compute(v2);
		try (MigrationHandle ignored = RemoldMigrations.register(
			loader, clsName, MigrationKey.of(fromFp, toFp),
			(old, ctx) -> MigrationResult.builder().setLong("total", old.getInt("seed") * 100L).build()
		)) {
			MigrationReport r = CustomMigrationEngine.execute(
				cls, v1Map.get(clsName), v2, null, SafetyGate.defaultConservative(),
				RedefineOp.of(inst), InstanceCollector.defaultNative(),
				() -> {
					try {
						gateCls.getField("block").setBoolean(null, true);
						Thread t = new Thread(() -> {
							try {
								halfBuiltRef.set(ctor.newInstance(42));
							} catch (Throwable ex) {
								ex.printStackTrace();
							}
						}, "r2-half-ctor");
						t.setDaemon(true);
						t.start();
						ctorThreadRef.set(t);
						if (!midCtor.await(5, TimeUnit.SECONDS)) {
							throw new RuntimeException("Timed out waiting for mid-constructor barrier");
						}
					} catch (Exception ex) {
						throw new RuntimeException(ex);
					}
				}
			);
			// Release V2 constructor AFTER Stage B & Stage C finished!
			resumeCtor.countDown();
			ctorThreadRef.get().join(2000);

			Field fTotal = cls.getField("total");
			check("[R2] in-flight half-constructed V2 instance was skipped (windowSkipped==1, migrated==1) (" + r + ")",
				r.status() == Status.APPLIED && r.windowSkipped() == 1 && r.migratedCount() == 1);
			check("[R2] pre-existing V1 instance migrated to 4200L", fTotal.getLong(preExisting) == 4200L);
			check("[R2] half-constructed V2 instance completed with its own ctor value 999L (not clobbered to 4200L)",
				fTotal.getLong(halfBuiltRef.get()) == 999L);
		}
	}

	// ---- [R3] Bug #3: Multi-round Stage A abort -> Round 2 monotonic roundGenId ----
	private static void testR3MultiRoundStageAAbortMonotonicGenId() throws Exception {
		System.out.println("\n--- [R3] Multi-Round Stage A Abort -> Monotonic roundGenId ---");
		String clsName = "probe.jit.MultiRound";
		byte[] v1 = compileSingle(clsName, """
			package probe.jit;
			public class MultiRound {
				public int a;
				public MultiRound(int a) { this.a = a; }
			}
			""");
		byte[] v2 = compileSingle(clsName, """
			package probe.jit;
			public class MultiRound {
				public int a;
				public long b;
				public MultiRound(int a) { this.a = a; this.b = 111L; }
			}
			""");
		byte[] v3 = compileSingle(clsName, """
			package probe.jit;
			public class MultiRound {
				public int a;
				public long b;
				public long c;
				public MultiRound(int a) { this.a = a; this.b = 111L; this.c = 222L; }
			}
			""");

		ClassLoader loader = new MapLoader(Map.of(clsName, v1));
		Class<?> cls = Class.forName(clsName, true, loader);
		Constructor<?> ctor = cls.getConstructor(int.class);
		Object v1Inst = ctor.newInstance(10);
		AtomicReference<Object> r1WindowInst = new AtomicReference<>();
		AtomicReference<Object> r2WindowInst = new AtomicReference<>();
		AtomicReference<byte[]> r1StageABytes = new AtomicReference<>();

		// Round 1: V1 -> V2 aborts at Stage B, leaving class at Stage A and r1WindowInst marked with G1!
		RedefineOp captureStageARedefine = (c, bytes) -> {
			if (r1StageABytes.get() == null) r1StageABytes.set(bytes);
			inst.redefineClasses(new ClassDefinition(c, bytes));
		};
		try (MigrationHandle ignored = RemoldMigrations.register(
			loader, clsName, MigrationKey.of(SchemaFingerprint.compute(v1), SchemaFingerprint.compute(v2)),
			(old, ctx) -> { throw new IllegalStateException("Intentional Round 1 abort"); }
		)) {
			MigrationReport r1 = CustomMigrationEngine.execute(
				cls, v1, v2, null, SafetyGate.defaultConservative(), captureStageARedefine,
				InstanceCollector.defaultNative(),
				() -> {
					try { r1WindowInst.set(ctor.newInstance(20)); } catch (Exception e) { throw new RuntimeException(e); }
				}
			);
			check("[R3] Round 1 aborted at Stage A with 1 window instance skipped (" + r1 + ")",
				r1.status() == Status.ABORTED_EXECUTION && r1.stageAApplied() && !r1.stageCApplied()
					&& r1.windowSkipped() == 1);
		}

		// Round 2: From Round 1's Stage A baseline -> V3 (adds c).
		// Both v1Inst (gen=0) AND r1WindowInst (gen=G1 != G2) MUST be migrated for c! Only r2WindowInst (gen=G2) skipped!
		byte[] baselineAfterR1 = r1StageABytes.get();
		try (MigrationHandle ignored = RemoldMigrations.register(
			loader, clsName,
			MigrationKey.of(SchemaFingerprint.compute(baselineAfterR1), SchemaFingerprint.compute(v3),
				Set.of("a:I"), Set.of("c:J")),
			(old, ctx) -> MigrationResult.builder().setLong("c", old.getInt("a") * 1000L).build()
		)) {
			MigrationReport r2 = CustomMigrationEngine.execute(
				cls, baselineAfterR1, v3, null, SafetyGate.defaultConservative(), RedefineOp.of(inst),
				InstanceCollector.defaultNative(),
				() -> {
					try { r2WindowInst.set(ctor.newInstance(30)); } catch (Exception e) { throw new RuntimeException(e); }
				}
			);
			Field fC = cls.getField("c");
			check("[R3] Round 2 migrated BOTH v1Inst AND r1WindowInst (migrated==2, windowSkipped==1) (" + r2 + ")",
				r2.status() == Status.APPLIED && r2.migratedCount() == 2 && r2.windowSkipped() == 1);
			check("[R3] v1Inst.c == 10000, r1WindowInst.c == 20000, r2WindowInst.c == 222",
				fC.getLong(v1Inst) == 10_000L
					&& fC.getLong(r1WindowInst.get()) == 20_000L
					&& fC.getLong(r2WindowInst.get()) == 222L);
		}
	}

	// ---- [J1] C2 JIT Warmup + Stage C Deoptimization Barrier ----
	private static void testJ1C2JitDeoptBarrier() throws Exception {
		System.out.println("\n--- [J1] C2 JIT Warmup + Stage C Deoptimization Barrier ---");
		String accName = "probe.jit.HotAccount";
		String readerName = "probe.jit.HotReader";

		Map<String, byte[]> v1Map = compileAll(Map.of(
			accName, """
				package probe.jit;
				public class HotAccount {
					public int balance;
					public int reserved;
					public HotAccount(int b, int r) { this.balance = b; this.reserved = r; }
					public long compute() { return (long) balance - (long) reserved; }
				}
				""",
			readerName, """
				package probe.jit;
				public final class HotReader {
					public static long sumCompute(HotAccount a, int iters) {
						long acc = 0;
						for (int i = 0; i < iters; i++) {
							acc += a.compute();
						}
						return acc;
					}
				}
				"""
		));
		byte[] accV2 = compileAll(Map.of(
			accName, """
				package probe.jit;
				import remold.annotation.RemoldMigration;
				import remold.migration.MigrationContext;
				import remold.migration.MigrationResult;
				import remold.migration.OldStateSnapshot;
				public class HotAccount {
					public final long available;
					public final long frozen;
					public HotAccount(int b, int r) {
						this.available = (long) b - (long) r;
						this.frozen = (long) r;
					}
					@RemoldMigration(
						reads  = { "balance:I", "reserved:I" },
						writes = { "available:J", "frozen:J" }
					)
					private static MigrationResult mig(OldStateSnapshot old, MigrationContext ctx) {
						long b = old.getInt("balance");
						long r = old.getInt("reserved");
						return MigrationResult.builder()
							.setLong("available", b - r + 1000L) // +1000L marker to prove V2 body + migrated value!
							.setLong("frozen", r)
							.build();
					}
					public long compute() { return available; }
				}
				""",
			readerName, """
				package probe.jit;
				public final class HotReader {
					public static long sumCompute(HotAccount a, int iters) {
						long acc = 0;
						for (int i = 0; i < iters; i++) {
							acc += a.compute();
						}
						return acc;
					}
				}
				"""
		)).get(accName);

		ClassLoader loader = new MapLoader(v1Map);
		Class<?> accCls = Class.forName(accName, true, loader);
		Class<?> readerCls = Class.forName(readerName, true, loader);
		Object acc = accCls.getConstructor(int.class, int.class).newInstance(1000, 350);
		Method sumCompute = readerCls.getMethod("sumCompute", accCls, int.class);

		// Heavy C2 warmup on V1: 200k iterations -> HotReader.sumCompute + HotAccount.compute() JIT-inlined!
		long v1Sum = (Long) sumCompute.invoke(null, acc, 200_000);
		check("[J1] C2-warmed V1 sumCompute == 650 * 200_000", v1Sum == 650L * 200_000L);

		SafetyGate waiveAll = diff -> GateVerdict.waiveNoReaders("HotReader calls compute(), not balance/reserved");
		MigrationReport r = CustomMigrationEngine.execute(
			accCls, v1Map.get(accName), accV2, null, waiveAll, RedefineOp.of(inst),
			InstanceCollector.defaultNative(),
			() -> {
				try {
					// Also hit hot loop during Stage A to verify zero read-through while still on V1 body!
					long stageASum = (Long) sumCompute.invoke(null, acc, 50_000);
					if (stageASum != 650L * 50_000L) {
						throw new AssertionError("Stage A read-through detected: " + stageASum);
					}
				} catch (Exception ex) {
					throw new RuntimeException(ex);
				}
			}
		);
		check("[J1] migration applied (" + r + ")", r.status() == Status.APPLIED);

		// Immediately re-invoke the C2-warmed HotReader after Stage C!
		long v2Sum = (Long) sumCompute.invoke(null, acc, 200_000);
		check("[J1] Stage C deopt flushed C2 inline cache: hot sumCompute == 1650 * 200_000 (got " + v2Sum + ")",
			v2Sum == 1650L * 200_000L);
	}

	// ---- [J2] Empirical Probe: On-Stack Obsolete V1 Method Reading Deleted Field After Stage C ----
	private static void testJ2OnStackObsoleteV1MethodEmpirical() throws Exception {
		System.out.println("\n--- [J2] Empirical Observation: On-Stack Obsolete V1 Method After Stage C Deletes Field ---");
		String accName = "probe.jit.ObsoleteAcc";
		byte[] v1 = compileSingle(accName, """
			package probe.jit;
			import java.util.concurrent.CountDownLatch;
			public class ObsoleteAcc {
				public int balance;
				public int reserved;
				public ObsoleteAcc(int b, int r) { this.balance = b; this.reserved = r; }
				public String holdOldFrame(CountDownLatch entered, CountDownLatch proceed) throws Exception {
					int beforeBal = this.balance;
					int beforeRes = this.reserved;
					entered.countDown();
					proceed.await();
					// Now executing inside the SAME obsolete V1 activation frame AFTER Stage C dropped balance/reserved!
					int afterBal = this.balance;
					int afterRes = this.reserved;
					return "before=(" + beforeBal + "," + beforeRes + "),after=(" + afterBal + "," + afterRes + ")";
				}
			}
			""");
		byte[] v2 = compileSingle(accName, """
			package probe.jit;
			import java.util.concurrent.CountDownLatch;
			import remold.annotation.RemoldMigration;
			import remold.migration.MigrationContext;
			import remold.migration.MigrationResult;
			import remold.migration.OldStateSnapshot;
			public class ObsoleteAcc {
				public long available;
				public long frozen;
				public ObsoleteAcc(int b, int r) { this.available = (long) b - r; this.frozen = r; }
				@RemoldMigration(reads = { "balance:I", "reserved:I" }, writes = { "available:J", "frozen:J" })
				private static MigrationResult mig(OldStateSnapshot old, MigrationContext ctx) {
					long b = old.getInt("balance");
					long r = old.getInt("reserved");
					return MigrationResult.builder().setLong("available", b - r).setLong("frozen", r).build();
				}
				public String holdOldFrame(CountDownLatch entered, CountDownLatch proceed) {
					return "V2(" + available + "," + frozen + ")";
				}
			}
			""");

		ClassLoader loader = new MapLoader(Map.of(accName, v1));
		Class<?> cls = Class.forName(accName, true, loader);
		Object acc = cls.getConstructor(int.class, int.class).newInstance(1000, 350);
		Method holdOldFrame = cls.getMethod("holdOldFrame", CountDownLatch.class, CountDownLatch.class);

		CountDownLatch entered = new CountDownLatch(1);
		CountDownLatch proceed = new CountDownLatch(1);
		AtomicReference<String> observedOutcome = new AtomicReference<>();
		AtomicReference<Throwable> observedError = new AtomicReference<>();

		Thread obsoleteThread = new Thread(() -> {
			try {
				observedOutcome.set((String) holdOldFrame.invoke(acc, entered, proceed));
			} catch (Throwable t) {
				observedError.set(t.getCause() != null ? t.getCause() : t);
			}
		}, "j2-obsolete-frame");
		obsoleteThread.setDaemon(true);
		obsoleteThread.start();
		check("[J2] worker entered V1 holdOldFrame before Stage A", entered.await(5, TimeUnit.SECONDS));

		// Run Stage A -> B -> C while obsolete V1 frame is paused on stack!
		SafetyGate waiveAll = diff -> GateVerdict.waiveNoReaders("empirical probe");
		MigrationReport r = CustomMigrationEngine.execute(
			cls, v1, v2, null, waiveAll, RedefineOp.of(inst), InstanceCollector.defaultNative(), null
		);
		check("[J2] Stage A->B->C completed while V1 frame paused on stack (" + r + ")",
			r.status() == Status.APPLIED && cls.getField("available").getLong(acc) == 650L);

		// Resume the obsolete V1 frame so it executes GETFIELD balance/reserved AFTER Stage C deleted them!
		proceed.countDown();
		obsoleteThread.join(5000);
		check("[J2] obsolete V1 frame exited cleanly without VM crash", !obsoleteThread.isAlive());
		System.out.println("   [OBSERVED J2] obsolete V1 frame after Stage C dropped balance/reserved -> "
			+ (observedError.get() != null
				? "THREW " + observedError.get().getClass().getName() + ": " + observedError.get().getMessage()
				: "RETURNED " + observedOutcome.get()));
	}

	// ---- Helpers ----

	private static final class MapLoader extends ClassLoader {
		private final Map<String, byte[]> map;

		MapLoader(Map<String, byte[]> map) {
			super(MigrationJitAndObsoleteProbe.class.getClassLoader());
			this.map = map;
		}

		@Override
		protected Class<?> findClass(String name) throws ClassNotFoundException {
			byte[] b = map.get(name);
			if (b != null) return defineClass(name, b, 0, b.length);
			return super.findClass(name);
		}
	}

	private static byte[] compileSingle(String name, String src) throws Exception {
		return compileAll(Map.of(name, src)).get(name);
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
			failures++;
			System.err.println("   [FAIL] " + desc);
		}
	}
}
