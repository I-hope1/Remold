import remold.RemoldAgent;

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
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;

/**
 * End-to-end probe on real JBR 21 using the official Gradle {@code :core:shadowJar} agent
 * verifying initial sync ({@code AgentWatchCoordinator.initializeAgentState}) across all 3 watch
 * entry points plus negative controls and hot-swap gate preservation:
 * <ol>
 *   <li>Directory {@code .class} already at V2 when watch path is registered;</li>
 *   <li>Direct watched JAR already at V2 when watch path is registered;</li>
 *   <li>Top-level JAR under watched root directory already at V2 when watch path is registered;</li>
 *   <li>Negative control: no-trigger / in-sync watch target stays V1 with 0 reloads;</li>
 *   <li>Negative control: unrelated watch directory leaves target at V1 with 0 reloads;</li>
 *   <li>Gate preservation: illegal superclass hierarchy change during initial sync is still rejected.</li>
 * </ol>
 */
public final class InitialSyncProbe {

	private static final long CONVERGE_WINDOW_NANOS = 10_000_000_000L;
	private static int passed;
	private static int failed;

	public static void main(String[] args) throws Exception {
		System.out.println("=== InitialSyncProbe (Official ShadowJar Agent on Real JBR) ===");
		System.out.printf(Locale.ROOT, "   java.version=%s  agentInst=%s%n",
			System.getProperty("java.version"), RemoldAgent.getInstrumentation() != null);
		check("RemoldAgent instrumentation attached", RemoldAgent.getInstrumentation() != null);

		testEntry1DirectoryClassFile();
		testEntry2DirectWatchedJar();
		testEntry3RootDirectoryJar();
		testNegativeControlNoTriggerAndInSync();
		testNegativeControlUnrelatedDirectory();
		testGatePreservationSuperclassChangeRejected();

		System.out.printf(Locale.ROOT, "%n=== INITIAL SYNC PROBE SUMMARY: passed=%d, failed=%d ===%n",
			passed, failed);
		if (failed > 0) System.exit(1);
	}

	private static void testEntry1DirectoryClassFile() throws Exception {
		System.out.println("\n--- [E1] Initial Sync: .class in watched directory ---");
		String name = "probe.initsync.DirTarget";
		byte[] v1 = compileSingle(name, versionSource("probe.initsync", "DirTarget", "V1"));
		byte[] v2 = compileSingle(name, versionSource("probe.initsync", "DirTarget", "V2"));

		Path loadDir = Files.createTempDirectory("initsync-e1-load-");
		Path watchDir = Files.createTempDirectory("initsync-e1-watch-");
		try {
			writeClass(loadDir, name, v1);
			writeClass(watchDir, name, v2);

			try (URLClassLoader loader = new URLClassLoader(
				new URL[] { loadDir.toUri().toURL() }, InitialSyncProbe.class.getClassLoader()
			)) {
				Class<?> cls = Class.forName(name, true, loader);
				Method version = cls.getMethod("version");
				Method reloads = cls.getMethod("reloads");

				check("[E1] CacheWarmingTransformer populated runtime baseline automatically",
					RemoldAgent.getRuntimeBytecode(name) != null);
				check("[E1] V1 precondition baseline verified",
					"V1".equals(version.invoke(null)) && ((Integer) reloads.invoke(null)) == 0);

				RemoldAgent.setWatchPaths("initsync-e1", List.of(watchDir), List.of());

				boolean converged = waitForVersionAndReloads(version, "V2", reloads, 1, CONVERGE_WINDOW_NANOS);
				int reloadCount = (Integer) reloads.invoke(null);
				check("[E1] directory .class initial sync converged to V2 within 10s (actual="
					+ version.invoke(null) + ", reloads=" + reloadCount + ")",
					converged && reloadCount == 1);

				// Post-sync idempotency: subsequent unchanged trigger must be a no-op (fileDiskHashes recorded after success).
				RemoldAgent.triggerHotswap();
				check("[E1] unchanged follow-up trigger does not re-reload (reloads=" + reloads.invoke(null) + ")",
					((Integer) reloads.invoke(null)) == 1);
			}
		} finally {
			RemoldAgent.removeWatchSource("initsync-e1");
			deleteRecursive(loadDir);
			deleteRecursive(watchDir);
		}
	}

	private static void testEntry2DirectWatchedJar() throws Exception {
		System.out.println("\n--- [E2] Initial Sync: directly watched JAR ---");
		String name = "probe.initsync.DirectJarTarget";
		byte[] v1 = compileSingle(name, versionSource("probe.initsync", "DirectJarTarget", "V1"));
		byte[] v2 = compileSingle(name, versionSource("probe.initsync", "DirectJarTarget", "V2"));

		Path loadDir = Files.createTempDirectory("initsync-e2-load-");
		Path jarDir = Files.createTempDirectory("initsync-e2-jar-");
		Path directJar = jarDir.resolve("direct-v2.jar");
		try {
			writeClass(loadDir, name, v1);
			writeJar(directJar, Map.of(name, v2));

			try (URLClassLoader loader = new URLClassLoader(
				new URL[] { loadDir.toUri().toURL() }, InitialSyncProbe.class.getClassLoader()
			)) {
				Class<?> cls = Class.forName(name, true, loader);
				Method version = cls.getMethod("version");
				Method reloads = cls.getMethod("reloads");

				check("[E2] CacheWarmingTransformer populated runtime baseline automatically",
					RemoldAgent.getRuntimeBytecode(name) != null);
				check("[E2] V1 precondition baseline verified",
					"V1".equals(version.invoke(null)) && ((Integer) reloads.invoke(null)) == 0);

				RemoldAgent.setWatchPaths("initsync-e2", List.of(), List.of(directJar));

				boolean converged = waitForVersionAndReloads(version, "V2", reloads, 1, CONVERGE_WINDOW_NANOS);
				int reloadCount = (Integer) reloads.invoke(null);
				check("[E2] direct JAR initial sync converged to V2 within 10s (actual="
					+ version.invoke(null) + ", reloads=" + reloadCount + ")",
					converged && reloadCount == 1);

				RemoldAgent.triggerHotswap();
				check("[E2] unchanged follow-up trigger does not re-reload (reloads=" + reloads.invoke(null) + ")",
					((Integer) reloads.invoke(null)) == 1);
			}
		} finally {
			RemoldAgent.removeWatchSource("initsync-e2");
			deleteRecursive(loadDir);
			deleteRecursive(jarDir);
		}
	}

	private static void testEntry3RootDirectoryJar() throws Exception {
		System.out.println("\n--- [E3] Initial Sync: JAR under watched root directory ---");
		String name = "probe.initsync.RootJarTarget";
		byte[] v1 = compileSingle(name, versionSource("probe.initsync", "RootJarTarget", "V1"));
		byte[] v2 = compileSingle(name, versionSource("probe.initsync", "RootJarTarget", "V2"));

		Path loadDir = Files.createTempDirectory("initsync-e3-load-");
		Path watchRoot = Files.createTempDirectory("initsync-e3-root-");
		Path rootJar = watchRoot.resolve("mod-v2.jar");
		try {
			writeClass(loadDir, name, v1);
			writeJar(rootJar, Map.of(name, v2));

			try (URLClassLoader loader = new URLClassLoader(
				new URL[] { loadDir.toUri().toURL() }, InitialSyncProbe.class.getClassLoader()
			)) {
				Class<?> cls = Class.forName(name, true, loader);
				Method version = cls.getMethod("version");
				Method reloads = cls.getMethod("reloads");

				check("[E3] CacheWarmingTransformer populated runtime baseline automatically",
					RemoldAgent.getRuntimeBytecode(name) != null);
				check("[E3] V1 precondition baseline verified",
					"V1".equals(version.invoke(null)) && ((Integer) reloads.invoke(null)) == 0);

				RemoldAgent.setWatchPaths("initsync-e3", List.of(watchRoot), List.of());

				boolean converged = waitForVersionAndReloads(version, "V2", reloads, 1, CONVERGE_WINDOW_NANOS);
				int reloadCount = (Integer) reloads.invoke(null);
				check("[E3] root-directory JAR initial sync converged to V2 within 10s (actual="
					+ version.invoke(null) + ", reloads=" + reloadCount + ")",
					converged && reloadCount == 1);

				RemoldAgent.triggerHotswap();
				check("[E3] unchanged follow-up trigger does not re-reload (reloads=" + reloads.invoke(null) + ")",
					((Integer) reloads.invoke(null)) == 1);
			}
		} finally {
			RemoldAgent.removeWatchSource("initsync-e3");
			deleteRecursive(loadDir);
			deleteRecursive(watchRoot);
		}
	}

	private static void testNegativeControlNoTriggerAndInSync() throws Exception {
		System.out.println("\n--- [NC1] Negative Control: no trigger / in-sync watch target ---");
		String name = "probe.initsync.NoTriggerTarget";
		byte[] v1 = compileSingle(name, versionSource("probe.initsync", "NoTriggerTarget", "V1"));

		Path loadDir = Files.createTempDirectory("initsync-nc1-load-");
		Path sameDir = Files.createTempDirectory("initsync-nc1-same-");
		try {
			writeClass(loadDir, name, v1);
			writeClass(sameDir, name, v1);

			try (URLClassLoader loader = new URLClassLoader(
				new URL[] { loadDir.toUri().toURL() }, InitialSyncProbe.class.getClassLoader()
			)) {
				Class<?> cls = Class.forName(name, true, loader);
				Method version = cls.getMethod("version");
				Method reloads = cls.getMethod("reloads");

				check("[NC1] V1 precondition baseline verified",
					"V1".equals(version.invoke(null)) && ((Integer) reloads.invoke(null)) == 0);

				// Without registering any watch path at all: stays V1, 0 reloads.
				Thread.sleep(300);
				check("[NC1] without watch registration, target stays V1 with 0 reloads",
					"V1".equals(version.invoke(null)) && ((Integer) reloads.invoke(null)) == 0);

				// Watching a directory that holds identical V1 bytes: in-sync, stays V1, 0 reloads.
				RemoldAgent.setWatchPaths("initsync-nc1", List.of(sameDir), List.of());
				Thread.sleep(300);
				check("[NC1] watching in-sync V1 bytes keeps target at V1 with 0 reloads (reloads="
					+ reloads.invoke(null) + ")",
					"V1".equals(version.invoke(null)) && ((Integer) reloads.invoke(null)) == 0);
			}
		} finally {
			RemoldAgent.removeWatchSource("initsync-nc1");
			deleteRecursive(loadDir);
			deleteRecursive(sameDir);
		}
	}

	private static void testNegativeControlUnrelatedDirectory() throws Exception {
		System.out.println("\n--- [NC2] Negative Control: unrelated watch directory ---");
		String targetName = "probe.initsync.UnrelatedTarget";
		String otherName = "probe.initsync.OtherClass";
		byte[] targetV1 = compileSingle(targetName, versionSource("probe.initsync", "UnrelatedTarget", "V1"));
		byte[] otherV2 = compileSingle(otherName, versionSource("probe.initsync", "OtherClass", "V2"));

		Path loadDir = Files.createTempDirectory("initsync-nc2-load-");
		Path unrelatedDir = Files.createTempDirectory("initsync-nc2-unrelated-");
		try {
			writeClass(loadDir, targetName, targetV1);
			writeClass(unrelatedDir, otherName, otherV2);

			try (URLClassLoader loader = new URLClassLoader(
				new URL[] { loadDir.toUri().toURL() }, InitialSyncProbe.class.getClassLoader()
			)) {
				Class<?> cls = Class.forName(targetName, true, loader);
				Method version = cls.getMethod("version");
				Method reloads = cls.getMethod("reloads");

				check("[NC2] V1 precondition baseline verified",
					"V1".equals(version.invoke(null)) && ((Integer) reloads.invoke(null)) == 0);

				RemoldAgent.setWatchPaths("initsync-nc2", List.of(unrelatedDir), List.of());
				Thread.sleep(300);
				check("[NC2] unrelated watch directory leaves target at V1 with 0 reloads (actual="
					+ version.invoke(null) + ", reloads=" + reloads.invoke(null) + ")",
					"V1".equals(version.invoke(null)) && ((Integer) reloads.invoke(null)) == 0);
			}
		} finally {
			RemoldAgent.removeWatchSource("initsync-nc2");
			deleteRecursive(loadDir);
			deleteRecursive(unrelatedDir);
		}
	}

	private static void testGatePreservationSuperclassChangeRejected() throws Exception {
		System.out.println("\n--- [GATE] Gate Preservation: illegal superclass change during initial sync ---");
		String baseName = "probe.initsync.GateBase";
		String targetName = "probe.initsync.GateTarget";

		Map<String, byte[]> v1 = compileAll(Map.of(
			baseName, "package probe.initsync; public class GateBase {}",
			targetName, """
				package probe.initsync;
				import remold.annotation.OnReload;
				public class GateTarget {
					private static int reloadCount;
					public static String version() { return "V1"; }
					public static int reloads() { return reloadCount; }
					@OnReload public static void onReload() { reloadCount++; }
				}
				"""
		));
		Map<String, byte[]> v2Illegal = compileAll(Map.of(
			baseName, "package probe.initsync; public class GateBase {}",
			targetName, """
				package probe.initsync;
				import remold.annotation.OnReload;
				public class GateTarget extends GateBase {
					private static int reloadCount;
					public static String version() { return "V2"; }
					public static int reloads() { return reloadCount; }
					@OnReload public static void onReload() { reloadCount++; }
				}
				"""
		));

		Map<String, byte[]> v2Valid = compileAll(Map.of(
			baseName, "package probe.initsync; public class GateBase {}",
			targetName, """
				package probe.initsync;
				import remold.annotation.OnReload;
				public class GateTarget {
					private static int reloadCount;
					public static String version() { return "V2-VALID"; }
					public static int reloads() { return reloadCount; }
					@OnReload public static void onReload() { reloadCount++; }
				}
				"""
		));

		Path loadDir = Files.createTempDirectory("initsync-gate-load-");
		Path watchDir = Files.createTempDirectory("initsync-gate-watch-");
		try {
			writeClass(loadDir, baseName, v1.get(baseName));
			writeClass(loadDir, targetName, v1.get(targetName));
			writeClass(watchDir, targetName, v2Illegal.get(targetName));

			try (URLClassLoader loader = new URLClassLoader(
				new URL[] { loadDir.toUri().toURL() }, InitialSyncProbe.class.getClassLoader()
			)) {
				Class<?> cls = Class.forName(targetName, true, loader);
				Method version = cls.getMethod("version");
				Method reloads = cls.getMethod("reloads");

				check("[GATE] V1 precondition baseline verified",
					"V1".equals(version.invoke(null)) && ((Integer) reloads.invoke(null)) == 0);

				RemoldAgent.setWatchPaths("initsync-gate", List.of(watchDir), List.of());
				Thread.sleep(300);
				check("[GATE] superclass hierarchy change stays rejected during initial sync (actual="
					+ version.invoke(null) + ", reloads=" + reloads.invoke(null) + ")",
					"V1".equals(version.invoke(null)) && ((Integer) reloads.invoke(null)) == 0);

				// Replacing the rejected illegal class with a legal V2 in the watched dir must still apply cleanly.
				writeClass(watchDir, targetName, v2Valid.get(targetName));
				boolean recovered = waitForVersionAndReloads(version, "V2-VALID", reloads, 1, CONVERGE_WINDOW_NANOS);
				check("[GATE] valid V2 after rejected illegal initial sync applies cleanly (actual="
					+ version.invoke(null) + ", reloads=" + reloads.invoke(null) + ")",
					recovered && ((Integer) reloads.invoke(null)) == 1);
			}
		} finally {
			RemoldAgent.removeWatchSource("initsync-gate");
			deleteRecursive(loadDir);
			deleteRecursive(watchDir);
		}
	}

	private static boolean waitForVersionAndReloads(
		Method versionMethod, String expected, Method reloadsMethod, int expectedReloads, long timeoutNanos
	) throws Exception {
		long deadline = System.nanoTime() + timeoutNanos;
		while (System.nanoTime() < deadline) {
			if (expected.equals(versionMethod.invoke(null))
				&& ((Integer) reloadsMethod.invoke(null)) == expectedReloads) {
				return true;
			}
			Thread.sleep(50);
		}
		return expected.equals(versionMethod.invoke(null))
			&& ((Integer) reloadsMethod.invoke(null)) == expectedReloads;
	}

	private static String versionSource(String pkg, String simpleName, String tag) {
		return "package " + pkg + ";\n"
			+ "import remold.annotation.OnReload;\n"
			+ "public class " + simpleName + " {\n"
			+ "    private static int reloadCount;\n"
			+ "    public static String version() { return \"" + tag + "\"; }\n"
			+ "    public static int reloads() { return reloadCount; }\n"
			+ "    @OnReload public static void onReload() { reloadCount++; }\n"
			+ "}\n";
	}

	private static void writeClass(Path root, String fqcn, byte[] bytes) throws IOException {
		Path file = root.resolve(fqcn.replace('.', '/') + ".class");
		Files.createDirectories(file.getParent());
		Files.write(file, bytes);
	}

	private static void writeJar(Path jarFile, Map<String, byte[]> classes) throws IOException {
		Files.createDirectories(jarFile.getParent());
		try (JarOutputStream jos = new JarOutputStream(Files.newOutputStream(jarFile))) {
			for (Map.Entry<String, byte[]> e : classes.entrySet()) {
				JarEntry entry = new JarEntry(e.getKey().replace('.', '/') + ".class");
				jos.putNextEntry(entry);
				jos.write(e.getValue());
				jos.closeEntry();
			}
		}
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

	private static byte[] compileSingle(String className, String source) {
		return compileAll(Map.of(className, source)).get(className);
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
			passed++;
			System.out.println("   [OK]   " + label);
		} else {
			failed++;
			System.out.println("   [FAIL] " + label);
		}
	}
}
