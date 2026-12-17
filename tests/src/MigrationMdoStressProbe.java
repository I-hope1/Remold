import remold.migration.MigrationReport;
import remold.migration.MigrationReport.Status;
import remold.ref.migration.CustomMigrationEngine;
import remold.ref.migration.CustomMigrationEngine.ExecutionOptions;
import remold.ref.migration.CustomMigrationEngine.GateVerdict;
import remold.ref.migration.CustomMigrationEngine.InstanceCollector;
import remold.ref.migration.CustomMigrationEngine.RedefineOp;
import remold.ref.migration.HotSwapCircuitBreaker;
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
import java.lang.instrument.Instrumentation;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Multi-round C2 JIT &amp; MDO profiling stress probe (targeting {@code JBR-10786}: stale old-class
 * MDO profiling entries after enhanced redefinition) on real JBR 21/25.
 *
 * <p>Warms monomorphic, bimorphic, megamorphic interface dispatch, and {@code instanceof}/{@code checkcast}
 * call sites before every round, runs 6 consecutive structural Custom Migration rounds (add, widen,
 * split, reference-swap, drop) while concurrent reader threads hammer the compiled call sites and GC
 * triggers between rounds, then verifies exact migrated values, preserved {@code identityHashCode},
 * clean final schema, zero reader exceptions, and zero JVMTI tag leaks.</p>
 */
public final class MigrationMdoStressProbe {

	private static final int INSTANCE_COUNT = 120;
	private static final int WARMUP_ITERS = 30_000;
	private static final int READER_THREADS = 2;

	private static int failures;

	public static void main(String[] args) throws Exception {
		System.out.println("=== Custom Migration C2 / MDO Profiling Stress Probe (JBR-10786) ===");
		System.out.printf(Locale.ROOT, "   java.version=%s  instances=%d  warmupIters=%d%n",
			System.getProperty("java.version"), INSTANCE_COUNT, WARMUP_ITERS);
		Instrumentation inst = P05Agent.instrumentation();
		check("P05Agent instrumentation attached", inst != null);
		check("native LibTool initialized", LibTool.initialized() || LibTool.tryInit());

		runSixRoundMdoStress(inst);

		check("final JVMTI taggedObjectCount == 0", LibTool.taggedObjectCount() == 0);
		check("global circuit breaker clean at exit", !HotSwapCircuitBreaker.isTripped());
		System.out.println("\n=== MDO STRESS PROBE SUMMARY: "
			+ (failures == 0 ? "ALL MDO STRESS CHECKS PASSED" : failures + " CHECK(S) FAILED") + " ===");
		if (failures != 0) System.exit(1);
	}

	private static void runSixRoundMdoStress(Instrumentation inst) throws Exception {
		String metricName = "probe.mdo.Metric";
		String staticAName = "probe.mdo.StaticMetricA";
		String staticBName = "probe.mdo.StaticMetricB";
		String nodeName = "probe.mdo.MetricNode";
		String driverName = "probe.mdo.ProfileDriver";

		String metricSrc = """
			package probe.mdo;
			public interface Metric {
				long score();
				int id();
			}
			""";
		String staticASrc = """
			package probe.mdo;
			public final class StaticMetricA implements Metric {
				@Override public long score() { return 11L; }
				@Override public int id() { return -1; }
			}
			""";
		String staticBSrc = """
			package probe.mdo;
			public final class StaticMetricB implements Metric {
				@Override public long score() { return 23L; }
				@Override public int id() { return -2; }
			}
			""";
		String v1Src = """
			package probe.mdo;
			public class MetricNode implements Metric {
				public int id;
				public int base;
				public MetricNode(int id, int base) { this.id = id; this.base = base; }
				@Override public long score() { return base; }
				@Override public int id() { return id; }
			}
			""";
		String driverSrc = """
			package probe.mdo;
			public class ProfileDriver {
				public static long monomorphic(MetricNode n) { return n.score(); }
				public static long polymorphic(Metric m) { return m.score(); }
				public static long checked(Object o) {
					if (o instanceof MetricNode) {
						return ((MetricNode) o).score();
					}
					return -1L;
				}
				public static Object[] buildMixed(Object[] nodes) {
					Metric[] mixed = new Metric[nodes.length + 2];
					for (int i = 0; i < nodes.length; i++) mixed[i] = (Metric) nodes[i];
					mixed[nodes.length] = new StaticMetricA();
					mixed[nodes.length + 1] = new StaticMetricB();
					return mixed;
				}
				public static long sweep(Object[] nodes, Object[] mixedObj, int iters) {
					Metric[] mixed = (Metric[]) mixedObj;
					long acc = 0;
					int nn = nodes.length;
					int nm = mixed.length;
					for (int i = 0; i < iters; i++) {
						MetricNode n = (MetricNode) nodes[i % nn];
						acc ^= monomorphic(n);
						acc ^= polymorphic(mixed[i % nm]);
						acc ^= checked(mixed[(i + 1) % nm]);
					}
					return acc;
				}
				public static String verifyScores(Object[] nodes, int versionIdx) {
					for (int i = 0; i < nodes.length; i++) {
						Metric m = (Metric) nodes[i];
						long base = 100L + i * 7L;
						long expected;
						switch (versionIdx) {
							case 0: expected = base; break;
							case 1: case 2: case 3: expected = base * 2L; break;
							case 4: case 5: expected = base * 2L + 3L; break;
							case 6: expected = base * 2L + 103L; break;
							default: throw new AssertionError(versionIdx);
						}
						if (m.id() != i || m.score() != expected) {
							return "mismatch v" + (versionIdx + 1) + " idx=" + i
								+ " id=" + m.id() + " score=" + m.score() + " expected=" + expected;
						}
					}
					return null;
				}
			}
			""";

		Map<String, byte[]> initial = compileWithDep(Map.of(
			metricName, metricSrc,
			staticAName, staticASrc,
			staticBName, staticBSrc,
			nodeName, v1Src,
			driverName, driverSrc
		));
		byte[] v1 = initial.get(nodeName);
		byte[] v2 = compileWithDep(Map.of(metricName, metricSrc, nodeName, """
			package probe.mdo;
			import remold.annotation.RemoldMigration;
			import remold.migration.MigrationContext;
			import remold.migration.MigrationResult;
			import remold.migration.OldStateSnapshot;
			public class MetricNode implements Metric {
				public int id;
				public long wide;
				public int bonus = 5;
				public MetricNode(int id, int base) { this.id = id; this.wide = base * 2L; }
				@RemoldMigration(reads = { "base:I" }, writes = { "wide:J" })
				private static MigrationResult m(OldStateSnapshot o, MigrationContext c) {
					return MigrationResult.builder().setLong("wide", o.getInt("base") * 2L).build();
				}
				@Override public long score() { return wide; }
				@Override public int id() { return id; }
			}
			""")).get(nodeName);
		byte[] v3 = compileWithDep(Map.of(metricName, metricSrc, nodeName, """
			package probe.mdo;
			import remold.annotation.RemoldMigration;
			import remold.migration.MigrationContext;
			import remold.migration.MigrationResult;
			import remold.migration.OldStateSnapshot;
			public class MetricNode implements Metric {
				public int id;
				public int hi;
				public int lo;
				public String label;
				public MetricNode(int id, int base) {
					long w = base * 2L;
					this.id = id; this.hi = (int)(w >>> 16); this.lo = (int)(w & 0xFFFF); this.label = "n" + id;
				}
				@RemoldMigration(reads = { "id:I", "wide:J" }, writes = { "hi:I", "lo:I", "label:Ljava/lang/String;" })
				private static MigrationResult m(OldStateSnapshot o, MigrationContext c) {
					long w = o.getLong("wide");
					return MigrationResult.builder()
						.setInt("hi", (int)(w >>> 16))
						.setInt("lo", (int)(w & 0xFFFF))
						.setRef("label", "n" + o.getInt("id"))
						.build();
				}
				@Override public long score() { return (((long) hi) << 16) | (lo & 0xFFFFL); }
				@Override public int id() { return id; }
			}
			""")).get(nodeName);
		byte[] v4 = compileWithDep(Map.of(metricName, metricSrc, nodeName, """
			package probe.mdo;
			import remold.annotation.RemoldMigration;
			import remold.migration.MigrationContext;
			import remold.migration.MigrationResult;
			import remold.migration.OldStateSnapshot;
			public class MetricNode implements Metric {
				public int id;
				public long[] bucket;
				public String label;
				public MetricNode(int id, int base) { this.id = id; this.bucket = new long[] { base * 2L, 7L }; this.label = "n" + id; }
				@RemoldMigration(reads = { "hi:I", "lo:I" }, writes = { "bucket:[J" })
				private static MigrationResult m(OldStateSnapshot o, MigrationContext c) {
					long w = (((long) o.getInt("hi")) << 16) | (o.getInt("lo") & 0xFFFFL);
					return MigrationResult.builder().setRef("bucket", new long[] { w, 7L }).build();
				}
				@Override public long score() { return bucket[0]; }
				@Override public int id() { return id; }
			}
			""")).get(nodeName);
		byte[] v5 = compileWithDep(Map.of(metricName, metricSrc, nodeName, """
			package probe.mdo;
			import remold.annotation.RemoldMigration;
			import remold.migration.MigrationContext;
			import remold.migration.MigrationResult;
			import remold.migration.OldStateSnapshot;
			public class MetricNode implements Metric {
				public int id;
				public double scaled;
				public MetricNode(int id, int base) { this.id = id; this.scaled = base * 2.0 + 3.0; }
				@RemoldMigration(reads = { "bucket:[J" }, writes = { "scaled:D" })
				private static MigrationResult m(OldStateSnapshot o, MigrationContext c) {
					long[] b = (long[]) o.getRef("bucket");
					return MigrationResult.builder().setDouble("scaled", b[0] + 3.0).build();
				}
				@Override public long score() { return (long) scaled; }
				@Override public int id() { return id; }
			}
			""")).get(nodeName);
		byte[] v6 = compileWithDep(Map.of(metricName, metricSrc, nodeName, """
			package probe.mdo;
			import remold.annotation.RemoldMigration;
			import remold.migration.MigrationContext;
			import remold.migration.MigrationResult;
			import remold.migration.OldStateSnapshot;
			public class MetricNode implements Metric {
				public int id;
				public long merged;
				public String tag;
				public MetricNode(int id, int base) { this.id = id; this.merged = (long) base * 2L + 3L; this.tag = "ok"; }
				@RemoldMigration(reads = { "scaled:D" }, writes = { "merged:J", "tag:Ljava/lang/String;" })
				private static MigrationResult m(OldStateSnapshot o, MigrationContext c) {
					return MigrationResult.builder()
						.setLong("merged", (long) o.getDouble("scaled"))
						.setRef("tag", "ok")
						.build();
				}
				@Override public long score() { return merged; }
				@Override public int id() { return id; }
			}
			""")).get(nodeName);
		byte[] v7 = compileWithDep(Map.of(metricName, metricSrc, nodeName, """
			package probe.mdo;
			import remold.annotation.RemoldMigration;
			import remold.migration.MigrationContext;
			import remold.migration.MigrationResult;
			import remold.migration.OldStateSnapshot;
			public class MetricNode implements Metric {
				public int id;
				public long finalScore;
				public MetricNode(int id, int base) { this.id = id; this.finalScore = (long) base * 2L + 3L + 100L; }
				@RemoldMigration(reads = { "merged:J" }, writes = { "finalScore:J" })
				private static MigrationResult m(OldStateSnapshot o, MigrationContext c) {
					return MigrationResult.builder().setLong("finalScore", o.getLong("merged") + 100L).build();
				}
				@Override public long score() { return finalScore; }
				@Override public int id() { return id; }
			}
			""")).get(nodeName);

		MapLoader loader = new MapLoader(initial, MigrationMdoStressProbe.class.getClassLoader());
		Class<?> nodeCls = Class.forName(nodeName, true, loader);
		Class<?> driverCls = Class.forName(driverName, true, loader);
		Method buildMixed = driverCls.getMethod("buildMixed", Object[].class);
		Method sweep = driverCls.getMethod("sweep", Object[].class, Object[].class, int.class);
		Method verify = driverCls.getMethod("verifyScores", Object[].class, int.class);

		Object[] nodes = new Object[INSTANCE_COUNT];
		int[] idHashes = new int[INSTANCE_COUNT];
		for (int i = 0; i < INSTANCE_COUNT; i++) {
			nodes[i] = nodeCls.getConstructor(int.class, int.class).newInstance(i, 100 + i * 7);
			idHashes[i] = System.identityHashCode(nodes[i]);
		}
		Object[] mixed = (Object[]) buildMixed.invoke(null, (Object) nodes);

		// Pre-warm MDO profiles before round 1.
		long sink = (Long) sweep.invoke(null, nodes, mixed, WARMUP_ITERS);
		check("initial MDO warmup completed (sink=" + sink + ")", true);
		String baseErr = (String) verify.invoke(null, nodes, 0);
		check("V1 baseline score matches for all instances" + (baseErr == null ? "" : " (" + baseErr + ")"),
			baseErr == null);

		AtomicBoolean stopReaders = new AtomicBoolean(false);
		List<Throwable> unexpectedErrors = new CopyOnWriteArrayList<>();
		AtomicInteger obsoleteFrameNsfe = new AtomicInteger(0);
		Thread[] readers = new Thread[READER_THREADS];
		for (int t = 0; t < READER_THREADS; t++) {
			readers[t] = new Thread(() -> {
				while (!stopReaders.get()) {
					try {
						sweep.invoke(null, nodes, mixed, 2000);
					} catch (Throwable err) {
						Throwable root = err.getCause() != null ? err.getCause() : err;
						// Expected JVM semantics (CM-X30): an in-flight obsolete MetricNode.score() frame
						// executing across Stage C field removal throws NoSuchFieldError on the dropped slot.
						// Any other Throwable (ClassCastException, NPE, VerifyError, InternalError, etc.)
						// signals MDO/stale-Klass corruption and fails the probe.
						if (root instanceof NoSuchFieldError) {
							obsoleteFrameNsfe.incrementAndGet();
							continue;
						}
						unexpectedErrors.add(root);
						return;
					}
				}
			}, "mdo-reader-" + t);
			readers[t].setDaemon(true);
			readers[t].start();
		}

		byte[][] versions = { v1, v2, v3, v4, v5, v6, v7 };
		long[] roundMs = new long[versions.length - 1];
		try {
			for (int r = 0; r < versions.length - 1; r++) {
				final int roundNum = r + 1;
				// Re-warm MDO entries before each structural redefine so C2 compiles with active profiles.
				sweep.invoke(null, nodes, mixed, WARMUP_ITERS);
				long t0 = System.nanoTime();
				MigrationReport rep = CustomMigrationEngine.execute(
					nodeCls,
					versions[r],
					versions[r + 1],
					null,
					diff -> GateVerdict.waiveNoReaders("probe-mdo-round-" + roundNum),
					RedefineOp.of(inst),
					InstanceCollector.defaultNative(),
					null,
					ExecutionOptions.defaults()
				);
				roundMs[r] = (System.nanoTime() - t0) / 1_000_000L;
				check("Round " + (r + 1) + " (V" + (r + 1) + "->V" + (r + 2) + ") APPLIED in " + roundMs[r]
					+ "ms (" + rep + ")",
					rep.status() == Status.APPLIED && rep.stageAApplied() && rep.stageCApplied()
						&& rep.migratedCount() == INSTANCE_COUNT);
				String roundErr = (String) verify.invoke(null, nodes, r + 1);
				check("Round " + (r + 1) + " scores exact for all " + INSTANCE_COUNT + " instances"
					+ (roundErr == null ? "" : " (" + roundErr + ")"), roundErr == null);
				// Trigger GC between rounds to flush unmarked/stale metadata paths.
				System.gc();
				// Exercise compiled polymorphic/monomorphic/instanceof sites immediately post-Stage-C.
				sweep.invoke(null, nodes, mixed, WARMUP_ITERS / 2);
				check("Round " + (r + 1) + " no ghost temporary marker field",
					fieldAbsent(nodeCls, StageAMigrationSkeleton.markerFieldName(nodeCls)));
			}
		} finally {
			stopReaders.set(true);
			for (Thread th : readers) th.join(5000);
		}

		Arrays.sort(roundMs);
		System.out.printf(Locale.ROOT, "   round latency (ms): min=%d median=%d max=%d%n",
			roundMs[0], roundMs[roundMs.length / 2], roundMs[roundMs.length - 1]);

		if (!unexpectedErrors.isEmpty()) {
			Throwable first = unexpectedErrors.get(0);
			System.out.println("   first unexpected reader error: " + first + " (count=" + unexpectedErrors.size() + ")");
			first.printStackTrace(System.out);
		}
		System.out.printf(Locale.ROOT, "   observed transient on-stack obsolete-frame NoSuchFieldError=%d%n",
			obsoleteFrameNsfe.get());
		check("0 unexpected concurrent reader exceptions (CCE/NPE/VerifyError/InternalError) across 6 rounds",
			unexpectedErrors.isEmpty());

		boolean hashesIntact = true;
		for (int i = 0; i < INSTANCE_COUNT; i++) {
			if (System.identityHashCode(nodes[i]) != idHashes[i]) {
				hashesIntact = false;
				break;
			}
		}
		check("identityHashCode preserved for all " + INSTANCE_COUNT + " instances across 6 rounds", hashesIntact);

		Field[] finalFields = nodeCls.getDeclaredFields();
		List<String> names = new ArrayList<>();
		for (Field f : finalFields) names.add(f.getName());
		check("final V7 declared fields are strictly [id, finalScore] (got " + names + ")",
			names.size() == 2 && names.contains("id") && names.contains("finalScore"));
	}

	private static boolean fieldAbsent(Class<?> cls, String name) {
		try {
			cls.getDeclaredField(name);
			return false;
		} catch (NoSuchFieldException e) {
			return true;
		}
	}

	private static Map<String, byte[]> compileWithDep(Map<String, String> sources) {
		JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
		if (compiler == null) throw new IllegalStateException("No system JavaCompiler available");
		DiagnosticCollector<JavaFileObject> diags = new DiagnosticCollector<>();
		StandardJavaFileManager std = compiler.getStandardFileManager(diags, Locale.ROOT, StandardCharsets.UTF_8);
		Map<String, byte[]> compiled = new LinkedHashMap<>();
		JavaFileManager fm = new ForwardingJavaFileManager<>(std) {
			@Override
			public JavaFileObject getJavaFileForOutput(
				Location location, String className, JavaFileObject.Kind kind, FileObject sibling
			) {
				return new SimpleJavaFileObject(
					URI.create("mem:///" + className.replace('.', '/') + kind.extension), kind
				) {
					@Override
					public OutputStream openOutputStream() {
						return new ByteArrayOutputStream() {
							@Override
							public void close() throws IOException {
								super.close();
								compiled.put(className, toByteArray());
							}
						};
					}
				};
			}
		};
		List<JavaFileObject> units = new ArrayList<>();
		for (Map.Entry<String, String> e : sources.entrySet()) {
			units.add(new SimpleJavaFileObject(
				URI.create("string:///" + e.getKey().replace('.', '/') + ".java"), JavaFileObject.Kind.SOURCE
			) {
				@Override
				public CharSequence getCharContent(boolean ignoreEncodingErrors) {
					return e.getValue();
				}
			});
		}
		List<String> opts = List.of("-proc:none", "-classpath", System.getProperty("java.class.path"), "-g");
		Boolean ok = compiler.getTask(null, fm, diags, opts, null, units).call();
		if (!Boolean.TRUE.equals(ok)) {
			StringBuilder sb = new StringBuilder("Compilation failed:\n");
			for (var d : diags.getDiagnostics()) sb.append("  ").append(d).append('\n');
			throw new IllegalStateException(sb.toString());
		}
		return compiled;
	}

	private static final class MapLoader extends ClassLoader {
		private final Map<String, byte[]> classes;
		MapLoader(Map<String, byte[]> classes, ClassLoader parent) {
			super(parent);
			this.classes = classes;
		}
		@Override
		protected Class<?> findClass(String name) throws ClassNotFoundException {
			byte[] b = classes.get(name);
			if (b == null) throw new ClassNotFoundException(name);
			return defineClass(name, b, 0, b.length);
		}
	}

	private static void check(String label, boolean cond) {
		if (cond) {
			System.out.println("   [OK]   " + label);
		} else {
			failures++;
			System.out.println("   [FAIL] " + label);
		}
	}
}
