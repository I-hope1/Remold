import remold.migration.MigrationConfig;
import remold.migration.MigrationHandle;
import remold.migration.MigrationKey;
import remold.migration.MigrationReport;
import remold.migration.MigrationReport.Status;
import remold.migration.MigrationResult;
import remold.migration.RemoldMigrations;
import remold.ref.migration.CustomMigrationEngine;
import remold.ref.migration.CustomMigrationEngine.GateVerdict;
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
import java.lang.ref.WeakReference;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * End-to-end JBR verification oracle covering {@code MIG-X01} through {@code MIG-X15} from
 * {@code docs/initfix/15-custom-migration-design.md} §7.
 *
 * <p>Runs on a real enhanced-redefinition JVM (JBR 21+ with {@code -XX:+AllowEnhancedClassRedefinition}),
 * executing real {@code Instrumentation.redefineClasses} (Stage A + Stage C) and real native
 * {@code LibTool.getInstances} linear heap scans.</p>
 */
public final class MigrationFunctionOracleProbe {

	private static int failures;
	private static Instrumentation inst;

	public static void main(String[] args) throws Exception {
		inst = P05Agent.instrumentation();
		System.out.println("=== Custom Migration Oracle (MIG-X01 .. MIG-X15) ===");
		System.out.printf(Locale.ROOT, "   java.version=%s  libtool=%s%n",
			System.getProperty("java.version"),
			System.getProperty("remold.path.libtool", "<default>"));
		check("P05Agent instrumentation attached", inst != null);
		check("native LibTool initialized", LibTool.initialized() || LibTool.tryInit());

		testMigX01NoMigrationFailClosed();
		testMigX02InlineMigrationAndPrepareOnce();
		testMigX03SchemaMismatchRejected();
		testMigX04StrictPrecomputeExceptionZeroWrites();
		testMigX05ChunkedPartialIsolationAndQuota();
		testMigX06IdempotentBodyOnlyNoRerun();
		testMigX07ConcurrencyOptimisticReverifyAndConflict();
		testMigX08MultiRoundV1V2V3WithRenameSplit();
		testMigX09TimeoutAbortsSafely();
		testMigX10ValidationRejectsBadFieldAndType();
		testMigX11SharedAndCyclicReferences();
		testMigX12StageCFailurePreservesStageA();
		testMigX13WindowInstancesDistinguishedByMarker();
		testMigX14RemovedFieldWithoutWaiveRejected();
		testMigX15RecursionBlockedAndWeakLoaderGC();

		check("final JVMTI taggedObjectCount == 0", LibTool.taggedObjectCount() == 0);
		System.out.println("\n=== MIGRATION ORACLE SUMMARY: "
			+ (failures == 0 ? "ALL 15 SCENARIOS PASSED" : failures + " CHECK(S) FAILED") + " ===");
		if (failures != 0) System.exit(1);
	}

	// ---- MIG-X01: No matching migration -> fail-closed ----
	private static void testMigX01NoMigrationFailClosed() throws Exception {
		String cn = "probe.oracle.X01";
		byte[] v1 = compile(cn, "package probe.oracle; public class X01 { public int a = 7; }");
		byte[] v2 = compile(cn, "package probe.oracle; public class X01 { public int a = 7; public long b = 99L; }");
		Class<?> cls = load(cn, v1);
		Object obj = cls.getConstructor().newInstance();

		MigrationReport r = CustomMigrationEngine.execute(cls, v1, v2, inst);
		check("MIG-X01: status == NO_MIGRATION", r.status() == Status.NO_MIGRATION);
		check("MIG-X01: Stage A not applied", !r.stageAApplied() && !r.stageCApplied());
		check("MIG-X01: V1 field unchanged", cls.getField("a").getInt(obj) == 7);
	}

	// ---- MIG-X02: Inline @RemoldMigration + @RemoldMigrationPrepare (once per round) ----
	private static void testMigX02InlineMigrationAndPrepareOnce() throws Exception {
		String cn = "probe.oracle.X02";
		byte[] v1 = compile(cn, """
			package probe.oracle;
			public class X02 {
				public static int prepareCalls = 0;
				public int level;
				public int exp;
				public X02(int l, int e) { this.level = l; this.exp = e; }
				public String describe() { return "V1:" + level + ":" + exp; }
			}
			""");
		byte[] v2 = compile(cn, """
			package probe.oracle;
			import remold.annotation.RemoldMigration;
			import remold.annotation.RemoldMigrationPrepare;
			import remold.migration.MigrationContext;
			import remold.migration.MigrationResult;
			import remold.migration.OldStateSnapshot;
			public class X02 {
				public static int prepareCalls = 0;
				public int level;
				public int exp;
				public long total;
				public float ratio;
				public double score;
				public String label;
				public X02(int l, int e) {
					this.level = l; this.exp = e;
					this.total = l * 1000L + e;
					this.ratio = l / 10.0f;
					this.score = e * 1.5d;
					this.label = "ctor";
				}
				@RemoldMigrationPrepare
				private static Object prepareOnce() {
					prepareCalls++;
					return "PREF";
				}
				@RemoldMigration(
					reads  = { "level:I", "exp:I" },
					writes = { "total:J", "ratio:F", "score:D", "label:Ljava/lang/String;" }
				)
				private static MigrationResult migrate(OldStateSnapshot old, MigrationContext ctx) {
					int l = old.getInt("level");
					int e = old.getInt("exp");
					return MigrationResult.builder()
						.setLong("total", l * 1000L + e)
						.setFloat("ratio", l / 10.0f)
						.setDouble("score", e * 1.5d)
						.setRef("label", ctx.sharedState() + "-" + l)
						.build();
				}
				public String describe() {
					return "V2:" + total + ":" + ratio + ":" + score + ":" + label;
				}
			}
			""");
		Class<?> cls = load(cn, v1);
		Constructor<?> ctor = cls.getConstructor(int.class, int.class);
		Method describe = cls.getMethod("describe");
		List<Object> list = new ArrayList<>();
		for (int i = 1; i <= 50; i++) list.add(ctor.newInstance(i, i * 10));
		check("MIG-X02: V1 baseline verified", "V1:1:10".equals(describe.invoke(list.get(0))));

		MigrationReport r = CustomMigrationEngine.execute(cls, v1, v2, inst);
		check("MIG-X02: status == APPLIED (" + r + ")", r.status() == Status.APPLIED);
		check("MIG-X02: migratedCount == 50", r.migratedCount() == 50);
		check("MIG-X02: @RemoldMigrationPrepare ran exactly once across 50 instances",
			cls.getField("prepareCalls").getInt(null) == 1);

		int ok = 0;
		for (int i = 1; i <= 50; i++) {
			String exp = "V2:" + (i * 1000L + i * 10) + ":" + (i / 10.0f) + ":" + (i * 10 * 1.5d) + ":PREF-" + i;
			if (exp.equals(describe.invoke(list.get(i - 1)))) ok++;
		}
		check("MIG-X02: all 50 pre-existing instances observe migrated V2 fields (including float/double raw-bits)",
			ok == 50);
	}

	// ---- MIG-X03: Schema Fingerprint mismatch rejected ----
	private static void testMigX03SchemaMismatchRejected() throws Exception {
		String cn = "probe.oracle.X03";
		byte[] v1 = compile(cn, "package probe.oracle; public class X03 { public int a = 1; }");
		byte[] v2 = compile(cn, "package probe.oracle; public class X03 { public int a = 1; public long b; }");
		Class<?> cls = load(cn, v1);
		Object obj = cls.getConstructor().newInstance();
		AtomicInteger calls = new AtomicInteger();

		try (MigrationHandle ignored = RemoldMigrations.register(
			cls.getClassLoader(), cn, MigrationKey.of("0000deadbeef", "ffffdeadbeef"),
			(old, ctx) -> {
				calls.incrementAndGet();
				return MigrationResult.builder().setLong("b", 123L).build();
			}
		)) {
			MigrationReport r = CustomMigrationEngine.execute(cls, v1, v2, inst);
			check("MIG-X03: status == REJECTED_SCHEMA_MISMATCH", r.status() == Status.REJECTED_SCHEMA_MISMATCH);
			check("MIG-X03: migration function invoked 0 times", calls.get() == 0);
			check("MIG-X03: object still on V1", obj != null && !r.stageAApplied());
		}
	}

	// ---- MIG-X04: Strict pre-compute mode exception -> 0 instances written ----
	private static void testMigX04StrictPrecomputeExceptionZeroWrites() throws Exception {
		String cn = "probe.oracle.X04";
		byte[] v1 = compile(cn, "package probe.oracle; public class X04 { public int id; public X04(int id) { this.id = id; } }");
		byte[] v2 = compile(cn, "package probe.oracle; public class X04 { public int id; public long out; public X04(int id) { this.id = id; } }");
		Class<?> cls = load(cn, v1);
		Constructor<?> ctor = cls.getConstructor(int.class);
		List<Object> objs = new ArrayList<>();
		for (int i = 0; i < 20; i++) objs.add(ctor.newInstance(i));

		String fromFp = SchemaFingerprint.compute(v1);
		String toFp = SchemaFingerprint.compute(v2);
		try (MigrationHandle ignored = RemoldMigrations.register(
			cls.getClassLoader(), cn, MigrationKey.of(fromFp, toFp),
			(old, ctx) -> {
				int id = old.getInt("id");
				if (id == 10) throw new IllegalStateException("boom on id=10");
				return MigrationResult.builder().setLong("out", id + 100L).build();
			}
		)) {
			MigrationReport r = CustomMigrationEngine.execute(cls, v1, v2, inst);
			check("MIG-X04: status == ABORTED_EXECUTION", r.status() == Status.ABORTED_EXECUTION);
			check("MIG-X04: Stage C withheld", r.stageAApplied() && !r.stageCApplied());
			Field fOut = cls.getDeclaredField("out");
			int nonZero = 0;
			for (Object o : objs) {
				if (fOut.getLong(o) != 0L) nonZero++;
			}
			check("MIG-X04: 0 of 20 instances written (strict zero partial commit)", nonZero == 0);
		}
	}

	// ---- MIG-X05: Chunked mode per-instance isolation + quota abort ----
	private static void testMigX05ChunkedPartialIsolationAndQuota() throws Exception {
		String cn = "probe.oracle.X05";
		byte[] v1 = compile(cn, "package probe.oracle; public class X05 { public int id; public X05(int id) { this.id = id; } }");
		byte[] v2 = compile(cn, "package probe.oracle; public class X05 { public int id; public long out; public X05(int id) { this.id = id; } }");
		Class<?> cls = load(cn, v1);
		Constructor<?> ctor = cls.getConstructor(int.class);
		List<Object> objs = new ArrayList<>();
		for (int i = 0; i < 30; i++) objs.add(ctor.newInstance(i));

		String fromFp = SchemaFingerprint.compute(v1);
		String toFp = SchemaFingerprint.compute(v2);
		MigrationConfig cfg = MigrationConfig.builder().chunked(true).chunkSize(10).maxFailuresPerRound(5).build();
		try (MigrationHandle ignored = RemoldMigrations.register(
			cls.getClassLoader(), cn, MigrationKey.of(fromFp, toFp),
			(old, ctx) -> {
				int id = old.getInt("id");
				if (id == 3 || id == 17) throw new RuntimeException("bad row " + id);
				return MigrationResult.builder().setLong("out", id * 10L + 1L).build();
			}, cfg
		)) {
			MigrationReport r = CustomMigrationEngine.execute(cls, v1, v2, inst);
			check("MIG-X05: status == PARTIAL_COMMIT (" + r + ")", r.status() == Status.PARTIAL_COMMIT);
			check("MIG-X05: 28 migrated, 2 failed isolated", r.migratedCount() == 28 && r.failedCount() == 2);
			Field fOut = cls.getDeclaredField("out");
			check("MIG-X05: failed instances stayed at 0",
				fOut.getLong(objs.get(3)) == 0L && fOut.getLong(objs.get(17)) == 0L);
			check("MIG-X05: healthy instances migrated",
				fOut.getLong(objs.get(0)) == 1L && fOut.getLong(objs.get(29)) == 291L);
		}
	}

	// ---- MIG-X06: V2 -> V3 body-only change does NOT re-trigger V1->V2 migration ----
	private static void testMigX06IdempotentBodyOnlyNoRerun() throws Exception {
		String cn = "probe.oracle.X06";
		byte[] v1 = compile(cn, "package probe.oracle; public class X06 { public static int runs = 0; public int a = 5; }");
		byte[] v2 = compile(cn, """
			package probe.oracle;
			import remold.annotation.RemoldMigration;
			import remold.migration.MigrationContext;
			import remold.migration.MigrationResult;
			import remold.migration.OldStateSnapshot;
			public class X06 {
				public static int runs = 0;
				public int a = 5;
				public long b;
				@RemoldMigration(reads = { "a:I" }, writes = { "b:J" })
				private static MigrationResult mig(OldStateSnapshot old, MigrationContext ctx) {
					runs++;
					return MigrationResult.builder().setLong("b", old.getInt("a") * 10L).build();
				}
				public String ver() { return "V2"; }
			}
			""");
		byte[] v3BodyOnly = compile(cn, """
			package probe.oracle;
			import remold.annotation.RemoldMigration;
			import remold.migration.MigrationContext;
			import remold.migration.MigrationResult;
			import remold.migration.OldStateSnapshot;
			public class X06 {
				public static int runs = 0;
				public int a = 5;
				public long b;
				@RemoldMigration(reads = { "a:I" }, writes = { "b:J" })
				private static MigrationResult mig(OldStateSnapshot old, MigrationContext ctx) {
					runs++;
					return MigrationResult.builder().setLong("b", old.getInt("a") * 10L).build();
				}
				public String ver() { return "V3"; }
			}
			""");

		Class<?> cls = load(cn, v1);
		Object obj = cls.getConstructor().newInstance();
		MigrationReport r1 = CustomMigrationEngine.execute(cls, v1, v2, inst);
		check("MIG-X06: V1->V2 applied", r1.status() == Status.APPLIED);
		check("MIG-X06: ran once on V1->V2",
			cls.getField("runs").getInt(null) == 1 && cls.getField("b").getLong(obj) == 50L);

		// Now mutate b at runtime to 999L, then attempt V2->V3 (body only).
		cls.getField("b").setLong(obj, 999L);
		MigrationReport r2 = CustomMigrationEngine.execute(cls, v2, v3BodyOnly, inst);
		check("MIG-X06: V2->V3 schema mismatch/no-op (b is no longer newly added)",
			r2.status() == Status.REJECTED_SCHEMA_MISMATCH || r2.status() == Status.NO_MIGRATION);
		check("MIG-X06: migration did not re-run and did not overwrite runtime value 999",
			cls.getField("runs").getInt(null) == 1 && cls.getField("b").getLong(obj) == 999L);
	}

	// ---- MIG-X07: Concurrent mutation -> optimistic Re-Verify retry succeeds; continuous conflict aborts safely ----
	private static void testMigX07ConcurrencyOptimisticReverifyAndConflict() throws Exception {
		// Sub-case A: transient mutation during first compute -> retry catches drift and writes consistent value.
		String cnA = "probe.oracle.X07A";
		byte[] v1A = compile(cnA, "package probe.oracle; public class X07A { public volatile int level = 1; public volatile int exp = 100; }");
		byte[] v2A = compile(cnA, "package probe.oracle; public class X07A { public volatile int level = 1; public volatile int exp = 100; public long total; }");
		Class<?> clsA = load(cnA, v1A);
		Object objA = clsA.getConstructor().newInstance();
		Field fLvlA = clsA.getField("level");
		Field fExpA = clsA.getField("exp");
		AtomicBoolean mutatedOnce = new AtomicBoolean(false);

		try (MigrationHandle ignored = RemoldMigrations.register(
			clsA.getClassLoader(), cnA,
			MigrationKey.of(SchemaFingerprint.compute(v1A), SchemaFingerprint.compute(v2A)),
			(old, ctx) -> {
				int l = old.getInt("level");
				int e = old.getInt("exp");
				if (mutatedOnce.compareAndSet(false, true)) {
					// Simulate concurrent business write during P2!
					fLvlA.setInt(objA, 2);
					fExpA.setInt(objA, 200);
				}
				return MigrationResult.builder().setLong("total", l * 1000L + e).build();
			}
		)) {
			MigrationReport r = CustomMigrationEngine.execute(clsA, v1A, v2A, inst);
			check("MIG-X07A: transient drift detected & retried cleanly (" + r + ")",
				r.status() == Status.APPLIED && r.retryCount() == 1);
			check("MIG-X07A: committed value matches post-drift live state (2200, NOT stale 1100)",
				clsA.getField("total").getLong(objA) == 2200L);
		}

		// Sub-case B: continuous high-frequency mutator exhausts retry budget -> ABORTED_CONFLICT, 0 stale writes!
		String cnB = "probe.oracle.X07B";
		byte[] v1B = compile(cnB, "package probe.oracle; public class X07B { public volatile int level = 1; public volatile int exp = 100; }");
		byte[] v2B = compile(cnB, "package probe.oracle; public class X07B { public volatile int level = 1; public volatile int exp = 100; public long total; }");
		Class<?> clsB = load(cnB, v1B);
		Object objB = clsB.getConstructor().newInstance();
		Field fLvlB = clsB.getField("level");
		Field fExpB = clsB.getField("exp");

		AtomicBoolean running = new AtomicBoolean(true);
		CountDownLatch started = new CountDownLatch(1);
		Thread mutator = new Thread(() -> {
			started.countDown();
			int step = 1;
			while (running.get()) {
				step++;
				try {
					fLvlB.setInt(objB, step);
					fExpB.setInt(objB, step * 100);
				} catch (IllegalAccessException ignored) { }
			}
		}, "x07b-mutator");
		mutator.setDaemon(true);
		mutator.start();
		check("MIG-X07B: mutator started", started.await(5, TimeUnit.SECONDS));

		MigrationConfig cfgB = MigrationConfig.builder().maxRetries(2).abortStageCOnConflict(true).build();
		try (MigrationHandle ignored = RemoldMigrations.register(
			clsB.getClassLoader(), cnB,
			MigrationKey.of(SchemaFingerprint.compute(v1B), SchemaFingerprint.compute(v2B)),
			(old, ctx) -> {
				Thread.sleep(5);
				return MigrationResult.builder()
					.setLong("total", old.getInt("level") * 1000L + old.getInt("exp"))
					.build();
			}, cfgB
		)) {
			MigrationReport r = CustomMigrationEngine.execute(clsB, v1B, v2B, inst);
			running.set(false);
			mutator.join(2000);
			check("MIG-X07B: continuous conflict triggers ABORTED_CONFLICT (" + r + ")",
				r.status() == Status.ABORTED_CONFLICT && r.conflictSkippedCount() == 1 && !r.stageCApplied());
			check("MIG-X07B: zero stale write committed (total stayed 0)",
				clsB.getField("total").getLong(objB) == 0L);
		}
	}

	// ---- MIG-X08: Multi-round V1 -> V2 -> V3 with rename/split under WAIVE_NO_READERS ----
	private static void testMigX08MultiRoundV1V2V3WithRenameSplit() throws Exception {
		String cn = "probe.oracle.X08";
		byte[] v1 = compile(cn, """
			package probe.oracle;
			public class X08 {
				public int level;
				public String rawTag;
				public X08(int l, String t) { this.level = l; this.rawTag = t; }
			}
			""");
		byte[] v2 = compile(cn, """
			package probe.oracle;
			import remold.annotation.RemoldMigration;
			import remold.migration.MigrationContext;
			import remold.migration.MigrationResult;
			import remold.migration.OldStateSnapshot;
			public class X08 {
				public int level;
				public String rawTag;
				public long score;
				public X08(int l, String t) { this.level = l; this.rawTag = t; this.score = l * 100L; }
				@RemoldMigration(reads = { "level:I" }, writes = { "score:J" })
				private static MigrationResult m12(OldStateSnapshot old, MigrationContext ctx) {
					return MigrationResult.builder().setLong("score", old.getInt("level") * 100L).build();
				}
			}
			""");
		byte[] v3 = compile(cn, """
			package probe.oracle;
			import remold.annotation.RemoldMigration;
			import remold.migration.MigrationContext;
			import remold.migration.MigrationResult;
			import remold.migration.OldStateSnapshot;
			public class X08 {
				public int level;
				public long score;
				public String prefix;
				public String suffix;
				public X08(int l, String t) {
					this.level = l; this.score = l * 100L;
					int sep = t.indexOf(':');
					this.prefix = t.substring(0, sep);
					this.suffix = t.substring(sep + 1);
				}
				@RemoldMigration(
					reads  = { "rawTag:Ljava/lang/String;" },
					writes = { "prefix:Ljava/lang/String;", "suffix:Ljava/lang/String;" }
				)
				private static MigrationResult m23(OldStateSnapshot old, MigrationContext ctx) {
					String raw = old.getRef("rawTag", String.class);
					int sep = raw.indexOf(':');
					return MigrationResult.builder()
						.setRef("prefix", raw.substring(0, sep))
						.setRef("suffix", raw.substring(sep + 1))
						.build();
				}
				public String describe() { return level + ":" + score + ":" + prefix + "/" + suffix; }
			}
			""");

		Class<?> cls = load(cn, v1);
		Object obj = cls.getConstructor(int.class, String.class).newInstance(7, "gold:knight");

		MigrationReport r12 = CustomMigrationEngine.execute(cls, v1, v2, inst);
		check("MIG-X08: V1->V2 applied", r12.status() == Status.APPLIED && cls.getField("score").getLong(obj) == 700L);

		// V2->V3 deletes rawTag -> requires explicit WAIVE_NO_READERS safety gate verdict.
		SafetyGate waiveGate = diff -> GateVerdict.waiveNoReaders("verified no out-of-batch readers");
		MigrationReport r23 = CustomMigrationEngine.execute(
			cls, v2, v3, null, waiveGate, RedefineOp.of(inst), CustomMigrationEngine.InstanceCollector.defaultNative(), null
		);
		check("MIG-X08: V2->V3 rename/split applied (" + r23 + ")", r23.status() == Status.APPLIED);
		boolean rawGone = false;
		try { cls.getDeclaredField("rawTag"); } catch (NoSuchFieldException expected) { rawGone = true; }
		check("MIG-X08: rawTag dropped after Stage C", rawGone);
		check("MIG-X08: V3 describe() observes full chain state",
			"7:700:gold/knight".equals(cls.getMethod("describe").invoke(obj)));
	}

	// ---- MIG-X09: Timeout aborts cleanly without hanging ----
	private static void testMigX09TimeoutAbortsSafely() throws Exception {
		String cn = "probe.oracle.X09";
		byte[] v1 = compile(cn, "package probe.oracle; public class X09 { public int a = 1; }");
		byte[] v2 = compile(cn, "package probe.oracle; public class X09 { public int a = 1; public long b; }");
		Class<?> cls = load(cn, v1);
		Object obj = cls.getConstructor().newInstance();

		MigrationConfig cfg = MigrationConfig.builder().timeoutMs(150L).build();
		try (MigrationHandle ignored = RemoldMigrations.register(
			cls.getClassLoader(), cn,
			MigrationKey.of(SchemaFingerprint.compute(v1), SchemaFingerprint.compute(v2)),
			(old, ctx) -> {
				Thread.sleep(10_000L);
				return MigrationResult.builder().setLong("b", 1L).build();
			}, cfg
		)) {
			long t0 = System.nanoTime();
			MigrationReport r = CustomMigrationEngine.execute(cls, v1, v2, inst);
			long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0);
			check("MIG-X09: status == ABORTED_TIMEOUT", r.status() == Status.ABORTED_TIMEOUT);
			check("MIG-X09: returned promptly (" + elapsedMs + "ms < 1500ms) with 0 writes",
				elapsedMs < 1500L && cls.getField("b").getLong(obj) == 0L);
		}
	}

	// ---- MIG-X10: Validation rejects unknown field and incompatible type ----
	private static void testMigX10ValidationRejectsBadFieldAndType() throws Exception {
		String cn = "probe.oracle.X10";
		byte[] v1 = compile(cn, "package probe.oracle; public class X10 { public int a = 3; }");
		byte[] v2 = compile(cn, "package probe.oracle; public class X10 { public int a = 3; public long b; }");
		Class<?> cls = load(cn, v1);
		Object obj = cls.getConstructor().newInstance();

		try (MigrationHandle ignored = RemoldMigrations.register(
			cls.getClassLoader(), cn,
			MigrationKey.of(SchemaFingerprint.compute(v1), SchemaFingerprint.compute(v2)),
			(old, ctx) -> MigrationResult.builder().setInt("b", 42).build() // INT instead of LONG!
		)) {
			MigrationReport r = CustomMigrationEngine.execute(cls, v1, v2, inst);
			check("MIG-X10: type mismatch rejected before commit",
				r.status() == Status.ABORTED_VALIDATION && !r.stageCApplied() && cls.getField("b").getLong(obj) == 0L);
		}
	}

	// ---- MIG-X11: Shared and cyclic references ----
	private static void testMigX11SharedAndCyclicReferences() throws Exception {
		String cn = "probe.oracle.X11";
		byte[] v1 = compile(cn, "package probe.oracle; public class X11 { public int id; public X11 partner; public X11(int id) { this.id = id; } }");
		byte[] v2 = compile(cn, "package probe.oracle; public class X11 { public int id; public X11 partner; public Object mirror; public X11(int id) { this.id = id; } }");
		Class<?> cls = load(cn, v1);
		Constructor<?> ctor = cls.getConstructor(int.class);
		Object a = ctor.newInstance(1);
		Object b = ctor.newInstance(2);
		Field fPartner = cls.getField("partner");
		fPartner.set(a, b);
		fPartner.set(b, a); // mutual cycle
		Object self = ctor.newInstance(3);
		fPartner.set(self, self); // self-loop

		try (MigrationHandle ignored = RemoldMigrations.register(
			cls.getClassLoader(), cn,
			MigrationKey.of(SchemaFingerprint.compute(v1), SchemaFingerprint.compute(v2)),
			(old, ctx) -> MigrationResult.builder().setRef("mirror", old.getRef("partner")).build()
		)) {
			MigrationReport r = CustomMigrationEngine.execute(cls, v1, v2, inst);
			Field fMirror = cls.getField("mirror");
			check("MIG-X11: cyclic graph migrated cleanly", r.status() == Status.APPLIED && r.migratedCount() == 3);
			check("MIG-X11: exact reference identity preserved without infinite loop",
				fMirror.get(a) == b && fMirror.get(b) == a && fMirror.get(self) == self);
		}
	}

	// ---- MIG-X12: Stage C failure preserves Stage A (old methods usable, not claimed APPLIED) ----
	private static void testMigX12StageCFailurePreservesStageA() throws Exception {
		String cn = "probe.oracle.X12";
		byte[] v1 = compile(cn, "package probe.oracle; public class X12 { public int a = 4; public String tag() { return \"V1:\" + a; } }");
		byte[] v2 = compile(cn, "package probe.oracle; public class X12 { public int a = 4; public long b; public String tag() { return \"V2:\" + b; } }");
		Class<?> cls = load(cn, v1);
		Object obj = cls.getConstructor().newInstance();

		AtomicInteger redefineCalls = new AtomicInteger();
		RedefineOp failingStageC = (c, bytes) -> {
			if (redefineCalls.incrementAndGet() == 2) {
				throw new UnsupportedOperationException("Simulated Stage C JVM rejection");
			}
			inst.redefineClasses(new ClassDefinition(c, bytes));
		};

		try (MigrationHandle ignored = RemoldMigrations.register(
			cls.getClassLoader(), cn,
			MigrationKey.of(SchemaFingerprint.compute(v1), SchemaFingerprint.compute(v2)),
			(old, ctx) -> MigrationResult.builder().setLong("b", 400L).build()
		)) {
			MigrationReport r = CustomMigrationEngine.execute(
				cls, v1, v2, null, SafetyGate.defaultConservative(), failingStageC,
				CustomMigrationEngine.InstanceCollector.defaultNative(), null
			);
			check("MIG-X12: status == ABORTED_STAGE_C",
				r.status() == Status.ABORTED_STAGE_C && r.stageAApplied() && !r.stageCApplied());
			check("MIG-X12: class remains safely on Stage A old method body",
				"V1:4".equals(cls.getMethod("tag").invoke(obj)));
		}
	}

	// ---- MIG-X13: Stage-A window-created instances distinguished deterministically by $remold$migGen ----
	private static void testMigX13WindowInstancesDistinguishedByMarker() throws Exception {
		String cn = "probe.oracle.X13";
		byte[] v1 = compile(cn, """
			package probe.oracle;
			public class X13 {
				public int level;
				public X13(int l) { this.level = l; }
			}
			""");
		byte[] v2 = compile(cn, """
			package probe.oracle;
			public class X13 {
				public int level;
				public long total;
				public X13(int l) {
					this.level = l;
					// Deliberately writes 0L when l == 0 to prove zero-value CAS alone cannot distinguish it!
					this.total = l == 0 ? 0L : l * 100L;
				}
			}
			""");
		Class<?> cls = load(cn, v1);
		Constructor<?> ctor = cls.getConstructor(int.class);
		List<Object> pre = new ArrayList<>();
		for (int i = 0; i < 10; i++) pre.add(ctor.newInstance(i)); // includes level=0 pre-existing!
		List<Object> win = new ArrayList<>();

		try (MigrationHandle ignored = RemoldMigrations.register(
			cls.getClassLoader(), cn,
			MigrationKey.of(SchemaFingerprint.compute(v1), SchemaFingerprint.compute(v2)),
			(old, ctx) -> MigrationResult.builder().setLong("total", 7777L).build()
		)) {
			MigrationReport r = CustomMigrationEngine.execute(
				cls, v1, v2, null, SafetyGate.defaultConservative(), RedefineOp.of(inst),
				CustomMigrationEngine.InstanceCollector.defaultNative(),
				() -> {
					try {
						// Create 5 window instances AFTER Stage A, including l=0 whose V2 ctor sets total=0L!
						win.add(ctor.newInstance(0));
						for (int i = 1; i <= 4; i++) win.add(ctor.newInstance(i));
					} catch (Exception e) {
						throw new RuntimeException(e);
					}
				}
			);
			check("MIG-X13: applied with 10 migrated and 5 windowSkipped (" + r + ")",
				r.status() == Status.APPLIED && r.migratedCount() == 10 && r.windowSkipped() == 5);
			Field fTotal = cls.getField("total");
			check("MIG-X13: pre-existing l=0 instance migrated to 7777", fTotal.getLong(pre.get(0)) == 7777L);
			check("MIG-X13: window-created l=0 instance kept its legitimate V2 ctor 0L (NOT overwritten by 7777)",
				fTotal.getLong(win.get(0)) == 0L);
			check("MIG-X13: window-created l=3 instance kept V2 ctor 300L", fTotal.getLong(win.get(3)) == 300L);
			boolean markerGone = false;
			try {
				cls.getDeclaredField(StageAMigrationSkeleton.MIGRATION_GEN_FIELD);
			} catch (NoSuchFieldException expected) {
				markerGone = true;
			}
			check("MIG-X13: temporary $remold$migGen marker converged away at Stage C", markerGone);
		}
	}

	// ---- MIG-X14: Removed field without WAIVE_NO_READERS rejected even with matching migration ----
	private static void testMigX14RemovedFieldWithoutWaiveRejected() throws Exception {
		String cn = "probe.oracle.X14";
		byte[] v1 = compile(cn, "package probe.oracle; public class X14 { public String oldName = \"x\"; }");
		byte[] v2 = compile(cn, "package probe.oracle; public class X14 { public String newName; }");
		Class<?> cls = load(cn, v1);
		Object obj = cls.getConstructor().newInstance();
		AtomicInteger calls = new AtomicInteger();

		try (MigrationHandle ignored = RemoldMigrations.register(
			cls.getClassLoader(), cn,
			MigrationKey.of(SchemaFingerprint.compute(v1), SchemaFingerprint.compute(v2)),
			(old, ctx) -> {
				calls.incrementAndGet();
				return MigrationResult.builder().setRef("newName", old.getRef("oldName")).build();
			}
		)) {
			// Default conservative gate rejects removed fields unless WAIVE_NO_READERS is proven.
			MigrationReport r = CustomMigrationEngine.execute(cls, v1, v2, inst);
			check("MIG-X14: status == REJECTED_SAFETY_GATE", r.status() == Status.REJECTED_SAFETY_GATE);
			check("MIG-X14: migration function never called", calls.get() == 0 && !r.stageAApplied());
			// Also verify a buggy gate returning pass() without waivedNoReaders=true is STILL rejected!
			MigrationReport r2 = CustomMigrationEngine.execute(
				cls, v1, v2, null, diff -> GateVerdict.pass(), RedefineOp.of(inst),
				CustomMigrationEngine.InstanceCollector.defaultNative(), null
			);
			check("MIG-X14: removed field without waivedNoReaders=true still rejected",
				r2.status() == Status.REJECTED_SAFETY_GATE && obj != null);
		}
	}

	// ---- MIG-X15: Recursive hot-swap blocked + weak ClassLoader reclamation ----
	private static void testMigX15RecursionBlockedAndWeakLoaderGC() throws Exception {
		String cn = "probe.oracle.X15";
		byte[] v1 = compile(cn, "package probe.oracle; public class X15 { public int a = 1; }");
		byte[] v2 = compile(cn, "package probe.oracle; public class X15 { public int a = 1; public long b; }");
		Class<?> cls = load(cn, v1);
		Object obj = cls.getConstructor().newInstance();

		try (MigrationHandle ignored = RemoldMigrations.register(
			cls.getClassLoader(), cn,
			MigrationKey.of(SchemaFingerprint.compute(v1), SchemaFingerprint.compute(v2)),
			(old, ctx) -> {
				// Attempt illegal recursive hot-swap inside MigrationFunction!
				CustomMigrationEngine.execute(cls, v1, v2, inst);
				return MigrationResult.builder().setLong("b", 1L).build();
			}
		)) {
			MigrationReport r = CustomMigrationEngine.execute(cls, v1, v2, inst);
			check("MIG-X15: recursive hot-swap aborted with forbidden message",
				r.status() == Status.ABORTED_EXECUTION
					&& r.reason().contains("Recursive hot-swap")
					&& cls.getField("b").getLong(obj) == 0L);
		}

		ClassLoader ephemeral = new ClassLoader(MigrationFunctionOracleProbe.class.getClassLoader()) { };
		RemoldMigrations.register(ephemeral, "probe.oracle.Ephemeral",
			MigrationKey.of("f1", "f2"), (o, c) -> MigrationResult.empty());
		WeakReference<ClassLoader> weak = new WeakReference<>(ephemeral);
		ephemeral = null;
		for (int i = 0; i < 20 && weak.get() != null; i++) {
			System.gc();
			Thread.sleep(15);
		}
		check("MIG-X15: ephemeral ClassLoader reclaimed by GC (Invariant 2)", weak.get() == null);
	}

	// ---- Helpers ----

	private static Class<?> load(String name, byte[] bytes) throws Exception {
		ClassLoader loader = new ClassLoader(MigrationFunctionOracleProbe.class.getClassLoader()) {
			@Override
			protected Class<?> findClass(String n) throws ClassNotFoundException {
				if (n.equals(name)) return defineClass(n, bytes, 0, bytes.length);
				return super.findClass(n);
			}
		};
		return Class.forName(name, true, loader);
	}

	private static byte[] compile(String className, String source) throws Exception {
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
		JavaFileObject unit = new SimpleJavaFileObject(
			URI.create("string:///" + className.replace('.', '/') + ".java"), JavaFileObject.Kind.SOURCE
		) {
			@Override public CharSequence getCharContent(boolean ignoreEncodingErrors) { return source; }
		};
		Boolean ok = compiler.getTask(
			null, fm, diags, List.of("-g", "-proc:none"), null, Collections.singletonList(unit)
		).call();
		try { fm.close(); } catch (IOException ignored) { }
		if (!Boolean.TRUE.equals(ok) || !out.containsKey(className)) {
			throw new IllegalStateException("Compilation failed for " + className + ": " + diags.getDiagnostics());
		}
		return out.get(className).toByteArray();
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
