import remold.CustomMigrationCoordinator;
import remold.RemoldAgent;
import remold.migration.MigrationHandle;
import remold.migration.MigrationKey;
import remold.migration.MigrationReport;
import remold.migration.MigrationReport.FailureSeverity;
import remold.migration.MigrationReport.Status;
import remold.migration.MigrationResult;
import remold.migration.RemoldMigrations;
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
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.net.URI;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * End-to-end production pipeline integration probe exercising REAL {@link RemoldAgent#redefineDynamic}
 * (full {@code LayoutGate} / {@code RemovedMemberReaders} + {@code CustomMigrationCoordinator} +
 * {@code InitFix} coexistence + Stage A/B/C + {@code ReflectionCacheManager} eviction +
 * {@code HotSwapCircuitBreaker}) on live JBR 21/25.
 */
public final class ProductionMigrationIntegrationProbe {

	private static int failures;

	public static void main(String[] args) throws Exception {
		boolean expectCompactHeadersReject = Boolean.getBoolean("prod.expectCompactHeadersReject");
		System.out.println("=== Production Pipeline Integration Probe (RemoldAgent + InitFix + LayoutGate + CustomMigration) ===");
		System.out.printf(Locale.ROOT, "   java.version=%s  expectCompactHeadersReject=%s%n",
			System.getProperty("java.version"), expectCompactHeadersReject);
		check("native LibTool initialized", LibTool.initialized() || LibTool.tryInit());

		if (expectCompactHeadersReject) {
			testCompactObjectHeadersPreFlightRejection();
		} else {
			testP1SameClassInitFixAndCustomMigrationCoexistence();
			testP2RealRemovedMemberReadersBlocksBeforeStageA();
			testP3StageBAbortWithholdsStageCThenRound2Recovers();
			testP4CrossLoaderConflictPreFlightRejection();
			testP5GlobalCircuitBreakerBlocksUnrelatedRedefineDynamic();
		}

		check("final JVMTI taggedObjectCount == 0", LibTool.taggedObjectCount() == 0);
		check("global circuit breaker clean at exit", !CustomMigrationCoordinator.isCircuitBreakerOpen());
		System.out.println("\n=== PRODUCTION INTEGRATION PROBE SUMMARY: "
			+ (failures == 0 ? "ALL PRODUCTION SCENARIOS PASSED" : failures + " CHECK(S) FAILED") + " ===");
		if (failures != 0) System.exit(1);
	}

	// ---- P1: Same-class coexistence: InitFix (tier="STANDARD", version=2) + Custom Migration (available, frozen) ----
	private static void testP1SameClassInitFixAndCustomMigrationCoexistence() throws Exception {
		System.out.println("\n--- [P1] Same-Class Coexistence: InitFix + Custom Migration via RemoldAgent.redefineDynamic ---");
		String cn = "probe.prod.CoexistAccount";
		byte[] v1 = compileSingle(cn, """
			package probe.prod;
			public class CoexistAccount {
				public int balance;
				public int reserved;
				public String owner;
				public CoexistAccount(int balance, int reserved, String owner) {
					this.balance = balance;
					this.reserved = reserved;
					this.owner = owner;
				}
				public String summary() {
					return "V1:" + owner + ":" + balance + ":" + reserved;
				}
			}
			""");
		byte[] v2 = compileSingle(cn, """
			package probe.prod;
			import remold.annotation.RemoldMigration;
			import remold.migration.MigrationContext;
			import remold.migration.MigrationResult;
			import remold.migration.OldStateSnapshot;
			public class CoexistAccount {
				public long available;
				public long frozen;
				public String owner;
				public String tier = "STANDARD";
				public int version = 2;
				public CoexistAccount(int balance, int reserved, String owner) {
					this.available = (long) balance - (long) reserved;
					this.frozen = (long) reserved;
					this.owner = owner;
				}
				@RemoldMigration(
					reads  = { "balance:I", "reserved:I" },
					writes = { "available:J", "frozen:J" }
				)
				private static MigrationResult migrate(OldStateSnapshot old, MigrationContext ctx) {
					long b = old.getInt("balance");
					long r = old.getInt("reserved");
					return MigrationResult.builder()
						.setLong("available", b - r)
						.setLong("frozen", r)
						.build();
				}
				public String summary() {
					return "V2:" + owner + ":" + available + ":" + frozen + ":" + tier + ":v" + version;
				}
			}
			""");

		Path watchDir = stageProjectDir(Map.of(cn, v1));
		RemoldAgent.setWatchPaths("prod-probe", List.of(watchDir), List.of());
		try (URLClassLoader loader = new URLClassLoader(
			new URL[] { watchDir.toUri().toURL() }, ProductionMigrationIntegrationProbe.class.getClassLoader()
		)) {
			Class<?> cls = Class.forName(cn, true, loader);
			RemoldAgent.recordRuntimeBytecode(cn, v1);

			String ownerRef = new String("alice-prod");
			Object acc1 = cls.getConstructor(int.class, int.class, String.class).newInstance(1000, 350, ownerRef);
			Object acc2 = cls.getConstructor(int.class, int.class, String.class).newInstance(Integer.MAX_VALUE, -50, "bob");
			Method summary = cls.getMethod("summary");
			check("[P1] V1 baseline summary verified", "V1:alice-prod:1000:350".equals(summary.invoke(acc1)));

			boolean applied = RemoldAgent.redefineDynamic(cls, v2);
			MigrationReport rep = CustomMigrationCoordinator.lastReport(cls);
			check("[P1] RemoldAgent.redefineDynamic succeeded with InitFix + Custom Migration (" + rep + ")",
				applied && rep != null && rep.status() == Status.APPLIED && rep.stageAApplied() && rep.stageCApplied()
					&& rep.migratedCount() == 2);
			check("[P1] pre-existing acc1 got BOTH Custom Migration (650,350) AND InitFix (STANDARD,2) + exact owner ref",
				"V2:alice-prod:650:350:STANDARD:v2".equals(summary.invoke(acc1))
					&& cls.getField("owner").get(acc1) == ownerRef);
			check("[P1] pre-existing acc2 handled 64-bit widening + InitFix fields",
				cls.getField("available").getLong(acc2) == ((long) Integer.MAX_VALUE + 50L)
					&& cls.getField("frozen").getLong(acc2) == -50L
					&& "STANDARD".equals(cls.getField("tier").get(acc2))
					&& cls.getField("version").getInt(acc2) == 2);
			check("[P1] Stage C dropped old balance, reserved, and temporary marker",
				fieldAbsent(cls, "balance") && fieldAbsent(cls, "reserved")
					&& fieldAbsent(cls, StageAMigrationSkeleton.markerFieldName(cls)));
		} finally {
			RemoldAgent.removeWatchSource("prod-probe");
		}
	}

	// ---- P2: Real RemovedMemberReaders blocks field removal via RemoldAgent.redefineDynamic ----
	private static void testP2RealRemovedMemberReadersBlocksBeforeStageA() throws Exception {
		System.out.println("\n--- [P2] Real RemovedMemberReaders Blocks Removal Before Stage A ---");
		String accName = "probe.prod.GuardedAccount";
		String readerName = "probe.prod.ExternalReader";
		Map<String, byte[]> c1 = compileAll(Map.of(
			accName, """
				package probe.prod;
				public class GuardedAccount {
					public int balance;
					public int reserved;
					public GuardedAccount(int b, int r) { this.balance = b; this.reserved = r; }
				}
				""",
			readerName, """
				package probe.prod;
				public class ExternalReader {
					public static int readBalance(GuardedAccount a) { return a.balance; }
				}
				"""
		));
		byte[] accV2 = compileSingle(accName, """
			package probe.prod;
			import remold.annotation.RemoldMigration;
			import remold.migration.MigrationContext;
			import remold.migration.MigrationResult;
			import remold.migration.OldStateSnapshot;
			public class GuardedAccount {
				public static int calls = 0;
				public long available;
				public GuardedAccount(int b, int r) { this.available = (long) b - r; }
				@RemoldMigration(reads = { "balance:I", "reserved:I" }, writes = { "available:J" })
				private static MigrationResult mig(OldStateSnapshot old, MigrationContext ctx) {
					calls++;
					return MigrationResult.builder().setLong("available", (long) old.getInt("balance") - old.getInt("reserved")).build();
				}
			}
			""");

		Path watchDir = stageProjectDir(c1);
		RemoldAgent.setWatchPaths("prod-probe", List.of(watchDir), List.of());
		try (URLClassLoader loader = new URLClassLoader(
			new URL[] { watchDir.toUri().toURL() }, ProductionMigrationIntegrationProbe.class.getClassLoader()
		)) {
			Class<?> accCls = Class.forName(accName, true, loader);
			Class<?> readerCls = Class.forName(readerName, true, loader);
			RemoldAgent.recordRuntimeBytecode(accName, c1.get(accName));
			RemoldAgent.recordRuntimeBytecode(readerName, c1.get(readerName));
			Object acc = accCls.getConstructor(int.class, int.class).newInstance(500, 100);
			check("[P2] baseline ExternalReader reads 500",
				((Integer) readerCls.getMethod("readBalance", accCls).invoke(null, acc)) == 500);

			boolean applied = RemoldAgent.redefineDynamic(accCls, accV2);
			check("[P2] real RemovedMemberReaders rejected redefineDynamic while ExternalReader still reads balance",
				!applied && fieldAbsent(accCls, "available")
					&& ((Integer) readerCls.getMethod("readBalance", accCls).invoke(null, acc)) == 500);
		} finally {
			RemoldAgent.removeWatchSource("prod-probe");
		}
	}

	// ---- P3: Stage B abort withholds Stage C, then immediate Round 2 recovery via RemoldAgent.redefineDynamic ----
	private static void testP3StageBAbortWithholdsStageCThenRound2Recovers() throws Exception {
		System.out.println("\n--- [P3] Stage B Abort Withholds Stage C -> Immediate Round 2 Recovery via RemoldAgent ---");
		String cn = "probe.prod.RecoverableBox";
		byte[] v1 = compileSingle(cn, """
			package probe.prod;
			public class RecoverableBox {
				public int x;
				public RecoverableBox(int x) { this.x = x; }
				public String view() { return "V1:" + x; }
			}
			""");
		byte[] v2 = compileSingle(cn, """
			package probe.prod;
			public class RecoverableBox {
				public long scaled;
				public RecoverableBox(int x) { this.scaled = x * 100L; }
				public String view() { return "V2:" + scaled; }
			}
			""");

		Path watchDir = stageProjectDir(Map.of(cn, v1));
		RemoldAgent.setWatchPaths("prod-probe", List.of(watchDir), List.of());
		try (URLClassLoader loader = new URLClassLoader(
			new URL[] { watchDir.toUri().toURL() }, ProductionMigrationIntegrationProbe.class.getClassLoader()
		)) {
			Class<?> cls = Class.forName(cn, true, loader);
			RemoldAgent.recordRuntimeBytecode(cn, v1);
			Object b0 = cls.getConstructor(int.class).newInstance(3);
			Object b1 = cls.getConstructor(int.class).newInstance(7);
			Method view = cls.getMethod("view");

			MigrationKey key = MigrationKey.of(
				SchemaFingerprint.compute(v1), SchemaFingerprint.compute(v2),
				Set.of("x:I"), Set.of("scaled:J")
			);

			// Round 1: throws -> must withhold Stage C (redefineDynamic returns false, V1 view() still active, 0 writes)!
			AtomicBoolean shouldFail = new AtomicBoolean(true);
			try (MigrationHandle ignored = RemoldMigrations.register(
				loader, cn, key,
				(old, ctx) -> {
					if (shouldFail.get()) throw new IllegalStateException("Transient Stage B failure");
					return MigrationResult.builder().setLong("scaled", old.getInt("x") * 100L).build();
				}
			)) {
				boolean r1Ok = RemoldAgent.redefineDynamic(cls, v2);
				MigrationReport r1 = CustomMigrationCoordinator.lastReport(cls);
				check("[P3] Round 1 aborted Stage B and withheld Stage C (" + r1 + ")",
					!r1Ok && r1 != null && r1.status() == Status.ABORTED_EXECUTION
						&& r1.stageAApplied() && !r1.stageCApplied()
						&& "V1:3".equals(view.invoke(b0)) && cls.getField("scaled").getLong(b0) == 0L);

				// Round 2: fix failure -> immediate RemoldAgent.redefineDynamic recovers cleanly to Stage C!
				shouldFail.set(false);
				boolean r2Ok = RemoldAgent.redefineDynamic(cls, v2);
				MigrationReport r2 = CustomMigrationCoordinator.lastReport(cls);
				check("[P3] Round 2 recovered cleanly via RemoldAgent.redefineDynamic (" + r2 + ")",
					r2Ok && r2 != null && r2.status() == Status.APPLIED && r2.stageCApplied()
						&& "V2:300".equals(view.invoke(b0)) && "V2:700".equals(view.invoke(b1))
						&& fieldAbsent(cls, "x"));
			}
		} finally {
			RemoldAgent.removeWatchSource("prod-probe");
		}
	}

	// ---- P4: Pre-flight Cross-ClassLoader Conflict Gate via RemoldAgent.redefineDynamic ----
	private static void testP4CrossLoaderConflictPreFlightRejection() throws Exception {
		System.out.println("\n--- [P4] Pre-Flight Cross-ClassLoader Conflict Gate via RemoldAgent.redefineDynamic ---");
		String cn = "probe.prod.DupTarget";
		byte[] v1 = compileSingle(cn, "package probe.prod; public class DupTarget { public int a = 1; }");
		byte[] v2 = compileSingle(cn, "package probe.prod; public class DupTarget { public int a = 1; public long b; }");

		ClassLoader loaderA = new MapLoader(Map.of(cn, v1));
		ClassLoader loaderB = new MapLoader(Map.of(cn, v1));
		Class<?> clsA = Class.forName(cn, true, loaderA);
		Class<?> clsB = Class.forName(cn, true, loaderB);
		RemoldAgent.recordRuntimeBytecode(cn, v1);

		try (MigrationHandle ignored = RemoldMigrations.register(
			loaderB, cn, MigrationKey.of(SchemaFingerprint.compute(v1), SchemaFingerprint.compute(v2)),
			(old, ctx) -> MigrationResult.builder().setLong("b", 99L).build()
		)) {
			boolean ok = RemoldAgent.redefineDynamic(clsB, v2);
			MigrationReport rep = CustomMigrationCoordinator.lastReport(clsB);
			check("[P4] duplicate-name redefineDynamic rejected pre-flight BEFORE Stage A (" + rep + ")",
				!ok && rep != null && rep.status() == Status.REJECTED_CROSS_LOADER_CONFLICT
					&& rep.failureSeverity() == FailureSeverity.SAFE_REJECT && !rep.stageAApplied());
			check("[P4] loaderA Dictionary remained unpoisoned",
				Class.forName(cn, false, loaderA) == clsA);
		}
	}

	// ---- P5: Global HotSwapCircuitBreaker blocks unrelated RemoldAgent.redefineDynamic ----
	private static void testP5GlobalCircuitBreakerBlocksUnrelatedRedefineDynamic() throws Exception {
		System.out.println("\n--- [P5] Global Circuit Breaker Blocks Unrelated RemoldAgent.redefineDynamic ---");
		String cn = "probe.prod.PlainTarget";
		byte[] v1 = compileSingle(cn, "package probe.prod; public class PlainTarget { public int v() { return 1; } }");
		byte[] v2 = compileSingle(cn, "package probe.prod; public class PlainTarget { public int v() { return 2; } }");

		ClassLoader loader = new MapLoader(Map.of(cn, v1));
		Class<?> cls = Class.forName(cn, true, loader);
		RemoldAgent.recordRuntimeBytecode(cn, v1);
		Object obj = cls.getConstructor().newInstance();

		try {
			HotSwapCircuitBreaker.trip(Status.FATAL_JVM_INTERNAL, "Simulated prior JVMTI_ERROR_INTERNAL");
			boolean ok = RemoldAgent.redefineDynamic(cls, v2);
			check("[P5] tripped global breaker refused unrelated RemoldAgent.redefineDynamic",
				!ok && ((Integer) cls.getMethod("v").invoke(obj)) == 1);
		} finally {
			HotSwapCircuitBreaker.resetForTesting();
		}
	}

	// ---- P6: -XX:+UseCompactObjectHeaders pre-flight guard (JBR-10785) ----
	private static void testCompactObjectHeadersPreFlightRejection() throws Exception {
		System.out.println("\n--- [P6] -XX:+UseCompactObjectHeaders Pre-Flight Guard (JBR-10785) ---");
		String cn = "probe.prod.CompactTarget";
		byte[] v1 = compileSingle(cn, "package probe.prod; public class CompactTarget { public int a = 1; }");
		byte[] v2 = compileSingle(cn, "package probe.prod; public class CompactTarget { public int a = 1; public long b; }");

		ClassLoader loader = new MapLoader(Map.of(cn, v1));
		Class<?> cls = Class.forName(cn, true, loader);
		RemoldAgent.recordRuntimeBytecode(cn, v1);
		Object obj = cls.getConstructor().newInstance();

		try (MigrationHandle ignored = RemoldMigrations.register(
			loader, cn, MigrationKey.of(SchemaFingerprint.compute(v1), SchemaFingerprint.compute(v2)),
			(old, ctx) -> MigrationResult.builder().setLong("b", 123L).build()
		)) {
			boolean ok = RemoldAgent.redefineDynamic(cls, v2);
			MigrationReport rep = CustomMigrationCoordinator.lastReport(cls);
			check("[P6] -XX:+UseCompactObjectHeaders rejected pre-flight with REJECTED_UNSUPPORTED_JVM_OPTION (" + rep + ")",
				!ok && rep != null && rep.status() == Status.REJECTED_UNSUPPORTED_JVM_OPTION
					&& rep.failureSeverity() == FailureSeverity.SAFE_REJECT
					&& !rep.stageAApplied() && cls.getField("a").getInt(obj) == 1);
		}
	}

	// ---- Helpers ----

	private static Path stageProjectDir(Map<String, byte[]> classes) throws IOException {
		Path dir = Files.createTempDirectory("remold-prod-mig-probe-");
		for (Map.Entry<String, byte[]> e : classes.entrySet()) {
			Path file = dir.resolve(e.getKey().replace('.', '/') + ".class");
			Files.createDirectories(file.getParent());
			Files.write(file, e.getValue());
		}
		return dir.toAbsolutePath().normalize();
	}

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
			super(ProductionMigrationIntegrationProbe.class.getClassLoader());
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
}
