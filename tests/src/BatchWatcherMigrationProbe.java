import remold.CustomMigrationCoordinator;
import remold.RemoldAgent;
import remold.migration.MigrationHandle;
import remold.migration.MigrationKey;
import remold.migration.MigrationReport;
import remold.migration.MigrationReport.Status;
import remold.migration.MigrationResult;
import remold.migration.RemoldMigrations;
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
import java.lang.instrument.Instrumentation;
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
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.ReentrantLock;

/**
 * End-to-end file-watcher &amp; {@code BatchHotswapExecutor} multi-class batch integration probe
 * for Custom Migration on real JBR 21/25 with the real {@code RemoldAgent} {@code -javaagent}.
 *
 * <p>Covers:
 * <ul>
 *   <li><b>B1</b>: Real OS {@code FileWatcherService} + {@code DebounceWindow} multi-class batch
 *       ({@code MigratedAccount} with Custom Migration + coexisting {@code InitFix} fields alongside
 *       pure-{@code InitFix} {@code SiblingLedger}), including an unrelated-file negative control;</li>
 *   <li><b>B2</b>: Single-batch isolation when {@code FailingEntity} aborts Stage B while
 *       {@code HealthySibling} succeeds in the same {@code processChangesBatch}, followed by Round 2
 *       recovery for {@code FailingEntity};</li>
 *   <li><b>B3a / B3b</b>: Real {@code RemovedMemberReaders} in {@code BatchHotswapExecutor} —
 *       rejecting removed-field migration when an out-of-batch reader still references the field (B3a),
 *       then waiving and applying cleanly when the reader is updated in the same batch (B3b).</li>
 * </ul>
 */
public final class BatchWatcherMigrationProbe {

	private static int failures;

	public static void main(String[] args) throws Exception {
		System.out.println("=== Batch Watcher & BatchHotswapExecutor Multi-Class Migration Probe ===");
		System.out.printf(Locale.ROOT, "   java.version=%s  file_shake_ms=%s%n",
			System.getProperty("java.version"), System.getProperty("remold.agent.file_shake_ms"));
		check("native LibTool initialized", LibTool.initialized() || LibTool.tryInit());

		testB1RealFileWatcherMultiClassBatch();
		testB2SingleBatchStageBAbortIsolationAndRound2Recovery();
		testB3RealRemovedMemberReadersOutOfBatchVsInBatchUpdate();

		check("final JVMTI taggedObjectCount == 0", LibTool.taggedObjectCount() == 0);
		check("global circuit breaker clean at exit", !CustomMigrationCoordinator.isCircuitBreakerOpen());
		System.out.println("\n=== BATCH WATCHER PROBE SUMMARY: "
			+ (failures == 0 ? "ALL BATCH WATCHER SCENARIOS PASSED" : failures + " CHECK(S) FAILED") + " ===");
		if (failures != 0) System.exit(1);
	}

	// ---- B1: Real OS FileWatcherService + DebounceWindow multi-class batch ----
	private static void testB1RealFileWatcherMultiClassBatch() throws Exception {
		System.out.println("\n--- [B1] Real OS FileWatcherService Multi-Class Batch (CustomMigration + InitFix + Sibling) ---");
		String accName = "probe.batch.MigratedAccount";
		String sibName = "probe.batch.SiblingLedger";

		Map<String, byte[]> v1 = compileAll(Map.of(
			accName, """
				package probe.batch;
				public class MigratedAccount {
					public int balance;
					public int reserved;
					public String owner;
					public MigratedAccount(int b, int r, String o) {
						this.balance = b;
						this.reserved = r;
						this.owner = o;
					}
					public String summary() { return "V1:" + owner + ":" + balance + ":" + reserved; }
				}
				""",
			sibName, """
				package probe.batch;
				public class SiblingLedger {
					public int count;
					public SiblingLedger(int c) { this.count = c; }
					public String view() { return "S1:" + count; }
				}
				"""
		));
		Map<String, byte[]> v2 = compileAll(Map.of(
			accName, """
				package probe.batch;
				import remold.annotation.RemoldMigration;
				import remold.migration.MigrationContext;
				import remold.migration.MigrationResult;
				import remold.migration.OldStateSnapshot;
				public class MigratedAccount {
					public long available;
					public long frozen;
					public String owner;
					public String tier = "GOLD";
					public int rev = 3;
					public MigratedAccount(int b, int r, String o) {
						this.available = (long) b - r;
						this.frozen = r;
						this.owner = o;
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
					public String summary() { return "V2:" + owner + ":" + available + ":" + frozen + ":" + tier + ":r" + rev; }
				}
				""",
			sibName, """
				package probe.batch;
				public class SiblingLedger {
					public int count;
					public String tag = "batch-ok";
					public SiblingLedger(int c) { this.count = c; }
					public String view() { return "S2:" + count + ":" + tag; }
				}
				"""
		));

		Path watchDir = stageProjectDir(v1);
		RemoldAgent.setWatchPaths("batch-probe-b1", List.of(watchDir), List.of());
		// Allow WatchService registration thread to register the directory cleanly before writing.
		Thread.sleep(250);
		try (URLClassLoader loader = new URLClassLoader(
			new URL[] { watchDir.toUri().toURL() }, BatchWatcherMigrationProbe.class.getClassLoader()
		)) {
			Class<?> accCls = Class.forName(accName, true, loader);
			Class<?> sibCls = Class.forName(sibName, true, loader);
			RemoldAgent.recordRuntimeBytecode(accName, v1.get(accName));
			RemoldAgent.recordRuntimeBytecode(sibName, v1.get(sibName));

			String ownerRef = new String("alice-batch");
			Object acc = accCls.getConstructor(int.class, int.class, String.class).newInstance(900, 250, ownerRef);
			Object sib = sibCls.getConstructor(int.class).newInstance(17);
			Method accSummary = accCls.getMethod("summary");
			Method sibView = sibCls.getMethod("view");

			check("[B1] V1 baseline verified",
				"V1:alice-batch:900:250".equals(accSummary.invoke(acc))
					&& "S1:17".equals(sibView.invoke(sib)));

			// Unrelated-input negative control: writing a non-class file must NOT alter either class.
			Files.writeString(watchDir.resolve("unrelated-note.txt"), "ignore-me");
			Thread.sleep(350);
			check("[B1] unrelated-file control leaves both classes on V1",
				"V1:alice-batch:900:250".equals(accSummary.invoke(acc))
					&& "S1:17".equals(sibView.invoke(sib)));

			// Write both V2 .class files to disk inside the watched directory (no triggerHotswap call!).
			writeClassFile(watchDir, accName, v2.get(accName));
			writeClassFile(watchDir, sibName, v2.get(sibName));

			// Strict bounded window [T0, T0 + 10s] for real FileWatcherService + DebounceWindow.
			// Wait for both redefined behavior AND post-Stage-C MigrationReport publication, since
			// CustomMigrationCoordinator records LAST_REPORTS right after Stage C redefine returns.
			long deadline = System.nanoTime() + 10_000_000_000L;
			boolean converged = false;
			MigrationReport rep = null;
			while (System.nanoTime() < deadline) {
				String sAcc = (String) accSummary.invoke(acc);
				String sSib = (String) sibView.invoke(sib);
				rep = CustomMigrationCoordinator.lastReport(accCls);
				if ("V2:alice-batch:650:250:GOLD:r3".equals(sAcc)
					&& "S2:17:batch-ok".equals(sSib)
					&& rep != null) {
					converged = true;
					break;
				}
				Thread.sleep(50);
			}
			if (rep == null) {
				rep = CustomMigrationCoordinator.lastReport(accCls);
			}
			check("[B1] real FileWatcherService applied BOTH classes in [T0, T0+10s] (report=" + rep
				+ ", acc=" + accSummary.invoke(acc) + ", sib=" + sibView.invoke(sib) + ")", converged);
			check("[B1] CustomMigration report is APPLIED with migratedCount==1, stageA && stageC",
				rep != null && rep.status() == Status.APPLIED && rep.stageAApplied() && rep.stageCApplied()
					&& rep.migratedCount() == 1);
			check("[B1] untouched owner field preserves exact reference identity",
				accCls.getField("owner").get(acc) == ownerRef);
			check("[B1] Stage C dropped old balance, reserved, and temporary marker",
				fieldAbsent(accCls, "balance") && fieldAbsent(accCls, "reserved")
					&& fieldAbsent(accCls, StageAMigrationSkeleton.markerFieldName(accCls)));
		} finally {
			RemoldAgent.removeWatchSource("batch-probe-b1");
			deleteRecursive(watchDir);
		}
	}

	// ---- B2: Single-batch Stage B abort isolation + Round 2 recovery ----
	private static void testB2SingleBatchStageBAbortIsolationAndRound2Recovery() throws Exception {
		System.out.println("\n--- [B2] Single-Batch Stage B Abort Isolation & Round 2 Recovery ---");
		String failName = "probe.batch.FailingEntity";
		String okName = "probe.batch.HealthySibling";

		Map<String, byte[]> v1 = compileAll(Map.of(
			failName, """
				package probe.batch;
				public class FailingEntity {
					public int x;
					public FailingEntity(int x) { this.x = x; }
					public String view() { return "F1:" + x; }
				}
				""",
			okName, """
				package probe.batch;
				public class HealthySibling {
					public int n;
					public HealthySibling(int n) { this.n = n; }
					public String view() { return "H1:" + n; }
				}
				"""
		));
		Map<String, byte[]> v2 = compileAll(Map.of(
			failName, """
				package probe.batch;
				public class FailingEntity {
					public long scaled;
					public FailingEntity(int x) { this.scaled = x * 100L; }
					public String view() { return "F2:" + scaled; }
				}
				""",
			okName, """
				package probe.batch;
				public class HealthySibling {
					public int n;
					public int extra = 42;
					public HealthySibling(int n) { this.n = n; }
					public String view() { return "H2:" + n + ":" + extra; }
				}
				"""
		));

		String fromFp = SchemaFingerprint.compute(v1.get(failName));
		String toFp = SchemaFingerprint.compute(v2.get(failName));
		MigrationKey key = MigrationKey.of(fromFp, toFp, Set.of("x:I"), Set.of("scaled:J"));
		AtomicBoolean shouldFail = new AtomicBoolean(true);

		Path watchDir = stageProjectDir(v1);
		RemoldAgent.setWatchPaths("batch-probe-b2", List.of(watchDir), List.of());
		try (URLClassLoader loader = new URLClassLoader(
			new URL[] { watchDir.toUri().toURL() }, BatchWatcherMigrationProbe.class.getClassLoader()
		); MigrationHandle handle = RemoldMigrations.register(
			loader, failName, key,
			(old, ctx) -> {
				if (shouldFail.get()) {
					throw new RuntimeException("injected Stage B failure in batch");
				}
				return MigrationResult.builder().setLong("scaled", old.getInt("x") * 100L).build();
			}
		)) {
			Class<?> failCls = Class.forName(failName, true, loader);
			Class<?> okCls = Class.forName(okName, true, loader);
			RemoldAgent.recordRuntimeBytecode(failName, v1.get(failName));
			RemoldAgent.recordRuntimeBytecode(okName, v1.get(okName));

			Object fObj = failCls.getConstructor(int.class).newInstance(5);
			Object okObj = okCls.getConstructor(int.class).newInstance(9);
			Method fView = failCls.getMethod("view");
			Method okView = okCls.getMethod("view");
			check("[B2] V1 baseline verified",
				"F1:5".equals(fView.invoke(fObj)) && "H1:9".equals(okView.invoke(okObj)));

			Path fPath = writeClassFile(watchDir, failName, v2.get(failName));
			Path okPath = writeClassFile(watchDir, okName, v2.get(okName));

			// Invoke processChanges directly so BOTH classes execute in the exact same single batch.
			Set<Path> batch = new LinkedHashSet<>();
			batch.add(fPath);
			batch.add(okPath);
			invokeProcessChanges(batch);

			MigrationReport rep1 = CustomMigrationCoordinator.lastReport(failCls);
			check("[B2] Round 1: HealthySibling succeeded in same batch (" + okView.invoke(okObj) + ")",
				"H2:9:42".equals(okView.invoke(okObj)));
			check("[B2] Round 1: FailingEntity aborted Stage B & withheld Stage C (" + rep1 + ")",
				rep1 != null && rep1.status() == Status.ABORTED_EXECUTION
					&& rep1.stageAApplied() && !rep1.stageCApplied());
			check("[B2] Round 1: FailingEntity safely stayed on Stage A old method body",
				"F1:5".equals(fView.invoke(fObj)));

			// Round 2: clear fault injector and re-submit FailingEntity.class in a new batch.
			shouldFail.set(false);
			invokeProcessChanges(Set.of(fPath));

			MigrationReport rep2 = CustomMigrationCoordinator.lastReport(failCls);
			check("[B2] Round 2: FailingEntity recovered cleanly via BatchHotswapExecutor (" + rep2 + ")",
				rep2 != null && rep2.status() == Status.APPLIED
					&& rep2.stageAApplied() && rep2.stageCApplied()
					&& "F2:500".equals(fView.invoke(fObj))
					&& fieldAbsent(failCls, "x"));
		} finally {
			RemoldAgent.removeWatchSource("batch-probe-b2");
			deleteRecursive(watchDir);
		}
	}

	// ---- B3: RemovedMemberReaders out-of-batch reject vs in-batch reader update waive ----
	private static void testB3RealRemovedMemberReadersOutOfBatchVsInBatchUpdate() throws Exception {
		System.out.println("\n--- [B3] BatchHotswapExecutor RemovedMemberReaders: Out-of-Batch Reject -> In-Batch Waive ---");
		String itemName = "probe.batch.GuardedItem";
		String readerName = "probe.batch.ItemReader";

		Map<String, byte[]> v1 = compileAll(Map.of(
			itemName, """
				package probe.batch;
				public class GuardedItem {
					public int x;
					public GuardedItem(int x) { this.x = x; }
				}
				""",
			readerName, """
				package probe.batch;
				public class ItemReader {
					public static long read(GuardedItem it) { return it.x; }
				}
				"""
		));
		Map<String, byte[]> v2 = compileAll(Map.of(
			itemName, """
				package probe.batch;
				import remold.annotation.RemoldMigration;
				import remold.migration.MigrationContext;
				import remold.migration.MigrationResult;
				import remold.migration.OldStateSnapshot;
				public class GuardedItem {
					public long y;
					public GuardedItem(int x) { this.y = x * 10L; }
					@RemoldMigration(reads = { "x:I" }, writes = { "y:J" })
					private static MigrationResult mig(OldStateSnapshot old, MigrationContext ctx) {
						return MigrationResult.builder().setLong("y", old.getInt("x") * 10L).build();
					}
				}
				""",
			readerName, """
				package probe.batch;
				public class ItemReader {
					public static long read(GuardedItem it) { return it.y; }
				}
				"""
		));

		Path watchDir = stageProjectDir(v1);
		RemoldAgent.setWatchPaths("batch-probe-b3", List.of(watchDir), List.of());
		try (URLClassLoader loader = new URLClassLoader(
			new URL[] { watchDir.toUri().toURL() }, BatchWatcherMigrationProbe.class.getClassLoader()
		)) {
			Class<?> itemCls = Class.forName(itemName, true, loader);
			Class<?> readerCls = Class.forName(readerName, true, loader);
			RemoldAgent.recordRuntimeBytecode(itemName, v1.get(itemName));
			RemoldAgent.recordRuntimeBytecode(readerName, v1.get(readerName));

			Object item = itemCls.getConstructor(int.class).newInstance(12);
			Method read = readerCls.getMethod("read", itemCls);
			check("[B3] V1 baseline reader returns 12", ((Long) read.invoke(null, item)) == 12L);

			// B3a: update ONLY GuardedItem (ItemReader still reads x) -> MUST reject before Stage A.
			Path itemPath = writeClassFile(watchDir, itemName, v2.get(itemName));
			invokeProcessChanges(Set.of(itemPath));
			check("[B3a] out-of-batch reader blocked GuardedItem removal before Stage A",
				fieldAbsent(itemCls, "y") && !fieldAbsent(itemCls, "x")
					&& ((Long) read.invoke(null, item)) == 12L);

			// B3b: now update BOTH GuardedItem AND ItemReader in the same batch -> MUST waive & apply.
			Path readerPath = writeClassFile(watchDir, readerName, v2.get(readerName));
			Set<Path> both = new LinkedHashSet<>();
			both.add(itemPath);
			both.add(readerPath);
			invokeProcessChanges(both);
			MigrationReport rep = CustomMigrationCoordinator.lastReport(itemCls);
			check("[B3b] co-batch reader update waived removal & applied cleanly (" + rep + ")",
				rep != null && rep.status() == Status.APPLIED && rep.stageAApplied() && rep.stageCApplied()
					&& fieldAbsent(itemCls, "x")
					&& ((Long) readerCls.getMethod("read", itemCls).invoke(null, item)) == 120L);
		} finally {
			RemoldAgent.removeWatchSource("batch-probe-b3");
			deleteRecursive(watchDir);
		}
	}

	// ---- Helpers ----

	private static void invokeProcessChanges(Set<Path> changedFiles) throws Exception {
		Field lockField = RemoldAgent.class.getDeclaredField("HOTSWAP_LOCK");
		lockField.setAccessible(true);
		ReentrantLock lock = (ReentrantLock) lockField.get(null);
		Field pendingField = RemoldAgent.class.getDeclaredField("pendingChanges");
		pendingField.setAccessible(true);
		@SuppressWarnings("unchecked")
		Set<Path> pending = (Set<Path>) pendingField.get(null);
		Field instField = RemoldAgent.class.getDeclaredField("inst");
		instField.setAccessible(true);
		Instrumentation inst = (Instrumentation) instField.get(null);
		if (inst == null) throw new IllegalStateException("RemoldAgent.inst is null; attach -javaagent");
		Method m = RemoldAgent.class.getDeclaredMethod("processChanges", Set.class, Class[].class);
		m.setAccessible(true);
		lock.lock();
		try {
			synchronized (pending) {
				pending.removeAll(changedFiles);
			}
			m.invoke(null, changedFiles, inst.getAllLoadedClasses());
		} finally {
			lock.unlock();
		}
	}

	private static boolean fieldAbsent(Class<?> cls, String name) {
		try {
			cls.getDeclaredField(name);
			return false;
		} catch (NoSuchFieldException e) {
			return true;
		}
	}

	private static Path stageProjectDir(Map<String, byte[]> classes) throws IOException {
		Path dir = Files.createTempDirectory("remold-batch-probe-");
		for (Map.Entry<String, byte[]> e : classes.entrySet()) {
			writeClassFile(dir, e.getKey(), e.getValue());
		}
		return dir;
	}

	private static Path writeClassFile(Path root, String fqcn, byte[] bytes) throws IOException {
		Path p = root.resolve(fqcn.replace('.', '/') + ".class");
		Files.createDirectories(p.getParent());
		Files.write(p, bytes);
		return p;
	}

	private static void deleteRecursive(Path root) {
		if (root == null) return;
		try (var stream = Files.walk(root)) {
			List<Path> paths = new ArrayList<>();
			stream.forEach(paths::add);
			for (int i = paths.size() - 1; i >= 0; i--) {
				Files.deleteIfExists(paths.get(i));
			}
		} catch (IOException ignored) { }
	}

	private static Map<String, byte[]> compileAll(Map<String, String> sources) {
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

	private static void check(String label, boolean cond) {
		if (cond) {
			System.out.println("   [OK]   " + label);
		} else {
			failures++;
			System.out.println("   [FAIL] " + label);
		}
	}
}
