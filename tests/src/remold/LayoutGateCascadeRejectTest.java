package remold;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import remold.RemoldAgent.AlignmentTransaction;
import remold.RemoldAgent.GateCachedDiff;
import remold.RemoldAgent.RoundSkips;

import javax.tools.JavaCompiler;
import javax.tools.ToolProvider;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.lang.instrument.Instrumentation;
import java.lang.reflect.Proxy;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Regression tests for R01: fixpoint cascading rejection in {@link BatchLayoutCoordinator#applyRedefineLayoutGate}.
 *
 * <p>When class {@code B} is rejected by the layout gate, old {@code B} stays running in the JVM. Any
 * member of {@code A} that old {@code B} still references becomes live again, so {@code A} must NOT keep
 * a stale {@code WAIVE_NO_READERS} verdict from before {@code B} was dropped.</p>
 */
class LayoutGateCascadeRejectTest {

	/** Compiles a set of Java source files together into {@code outDir} and returns class-name -> bytes. */
	private static Map<String, byte[]> compileAll(Path workDir, String label,
	                                              Map<String, String> sources,
	                                              Path... extraClasspath) throws IOException {
		Path srcDir = workDir.resolve(label + "-src");
		Path outDir = workDir.resolve(label + "-out");
		Files.createDirectories(srcDir);
		Files.createDirectories(outDir);

		List<String> args = new ArrayList<>();
		args.add("-d");
		args.add(outDir.toString());
		args.add("--release");
		args.add("11");
		if (extraClasspath.length > 0) {
			StringBuilder cp = new StringBuilder();
			for (int i = 0; i < extraClasspath.length; i++) {
				if (i > 0) cp.append(File.pathSeparatorChar);
				cp.append(extraClasspath[i].toString());
			}
			args.add("-classpath");
			args.add(cp.toString());
		}

		for (Map.Entry<String, String> e : sources.entrySet()) {
			Path file = srcDir.resolve(e.getKey().replace('.', '/') + ".java");
			Files.createDirectories(file.getParent());
			Files.writeString(file, e.getValue(), StandardCharsets.UTF_8);
			args.add(file.toString());
		}

		JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
		assertNotNull(compiler, "JDK compiler must be available for fixture compilation");
		ByteArrayOutputStream err = new ByteArrayOutputStream();
		int rc = compiler.run(null, null, err, args.toArray(new String[0]));
		assertEquals(0, rc, "Fixture compilation failed for " + label + ":\n" + err.toString(StandardCharsets.UTF_8));

		Map<String, byte[]> out = new LinkedHashMap<>();
		for (String dotName : sources.keySet()) {
			Path cf = outDir.resolve(dotName.replace('.', '/') + ".class");
			out.put(dotName, Files.readAllBytes(cf));
		}
		return out;
	}

	private static Path writeClass(Path root, String dotName, byte[] bytes) throws IOException {
		Path cf = root.resolve(dotName.replace('.', '/') + ".class");
		Files.createDirectories(cf.getParent());
		Files.write(cf, bytes);
		return cf;
	}

	private static Instrumentation minimalInstrumentation() {
		return (Instrumentation) Proxy.newProxyInstance(
			LayoutGateCascadeRejectTest.class.getClassLoader(),
			new Class<?>[] { Instrumentation.class },
			(proxy, method, args) -> {
				if ("isModifiableClass".equals(method.getName())) return Boolean.TRUE;
				if ("removeTransformer".equals(method.getName())) return Boolean.TRUE;
				Class<?> rt = method.getReturnType();
				if (rt == boolean.class) return false;
				if (rt == int.class) return 0;
				if (rt == long.class) return 0L;
				return null;
			});
	}

	/** Isolated harness managing Instrumentation, loadedClassesMap, bytecodeCache, and LAYOUT_GATE. */
	private static final class GateHarness implements AutoCloseable {
		private final Instrumentation prevInst;
		private final String prevLayoutGate;
		private final List<URLClassLoader> loaders = new ArrayList<>();
		private final List<String> registeredClasses = new ArrayList<>();

		GateHarness() {
			this.prevInst = RemoldAgent.swapInstrumentationForTest(minimalInstrumentation());
			this.prevLayoutGate = RemoldAgent.LAYOUT_GATE;
			RemoldAgent.LAYOUT_GATE = LayoutGate.MODE_REJECT;
		}

		URLClassLoader openLoader(Path root) throws IOException {
			Files.createDirectories(root);
			URLClassLoader loader = new URLClassLoader(
				new URL[] { root.toUri().toURL() },
				LayoutGateCascadeRejectTest.class.getClassLoader());
			loaders.add(loader);
			return loader;
		}

		void loadAndRecordV1(URLClassLoader loader, Path root, String dotName, byte[] v1Bytes) throws Exception {
			writeClass(root, dotName, v1Bytes);
			Class<?> cls = Class.forName(dotName, false, loader);
			RemoldAgent.loadedClassesMap.put(dotName, cls);
			RemoldAgent.recordRuntimeBytecode(dotName, v1Bytes);
			RemoldAgent.clearRejected(dotName);
			registeredClasses.add(dotName);
		}

		@Override
		public void close() throws IOException {
			for (String name : registeredClasses) {
				RemoldAgent.loadedClassesMap.remove(name);
				RemoldAgent.bytecodeCache.remove(name);
				RemoldAgent.clearRejected(name);
			}
			for (URLClassLoader loader : loaders) {
				loader.close();
			}
			RemoldAgent.LAYOUT_GATE = prevLayoutGate;
			RemoldAgent.swapInstrumentationForTest(prevInst);
		}
	}

	@Test
	void staticFieldChainCascadesInABOrder(@TempDir Path tempDir) throws Exception {
		runStaticFieldChain(tempDir, "r01ab", true);
	}

	@Test
	void staticFieldChainCascadesInBAOrder(@TempDir Path tempDir) throws Exception {
		runStaticFieldChain(tempDir, "r01ba", false);
	}

	private void runStaticFieldChain(Path tempDir, String pkg, boolean aFirst) throws Exception {
		String clsA = pkg + ".A";
		String clsB = pkg + ".B";
		String clsC = pkg + ".C";

		Map<String, byte[]> v1 = compileAll(tempDir, "v1", Map.of(
			clsA, "package " + pkg + ";\npublic class A { public static int x = 7; }\n",
			clsB, "package " + pkg + ";\npublic class B { public static int y = 9; public static int read() { return A.x; } }\n",
			clsC, "package " + pkg + ";\npublic class C { public static int read() { return B.y; } }\n"
		));
		Map<String, byte[]> v2 = compileAll(tempDir, "v2", Map.of(
			clsA, "package " + pkg + ";\npublic class A { }\n",
			clsB, "package " + pkg + ";\npublic class B { public static int read() { return 1; } }\n"
		));

		Path root = tempDir.resolve("classes");
		try (GateHarness h = new GateHarness()) {
			URLClassLoader loader = h.openLoader(root);
			h.loadAndRecordV1(loader, root, clsA, v1.get(clsA));
			h.loadAndRecordV1(loader, root, clsB, v1.get(clsB));
			h.loadAndRecordV1(loader, root, clsC, v1.get(clsC));

			// Simulate post-compile build output: A.class and B.class on disk are already v2, while C.class is v1.
			Path pathA = writeClass(root, clsA, v2.get(clsA));
			Path pathB = writeClass(root, clsB, v2.get(clsB));

			Map<String, byte[]> batch = new LinkedHashMap<>();
			Map<String, Path> classToPath = new LinkedHashMap<>();
			if (aFirst) {
				batch.put(clsA, v2.get(clsA));
				batch.put(clsB, v2.get(clsB));
				classToPath.put(clsA, pathA);
				classToPath.put(clsB, pathB);
			} else {
				batch.put(clsB, v2.get(clsB));
				batch.put(clsA, v2.get(clsA));
				classToPath.put(clsB, pathB);
				classToPath.put(clsA, pathA);
			}

			Map<String, AlignmentTransaction> txs = new HashMap<>();
			RoundSkips skips = new RoundSkips();
			Map<String, GateCachedDiff> diffCache = new HashMap<>();
			long[] readersMs = new long[1];

			long rejectedBefore = RemoldAgent.LAYOUT_GATE_REJECTED.get();
			long waivedBefore = RemoldAgent.LAYOUT_GATE_WAIVED.get();

			BatchLayoutCoordinator.applyRedefineLayoutGate(batch, classToPath, txs, skips, diffCache, readersMs);

			assertFalse(batch.containsKey(clsB), "B must be rejected because out-of-batch C still reads B.y");
			assertFalse(batch.containsKey(clsA),
				"A must be cascade-rejected after B is dropped because old B still reads A.x (aFirst=" + aFirst + ")");
			assertTrue(batch.isEmpty(), "both A and B must be dropped from the batch");
			assertTrue(classToPath.isEmpty(), "both A and B must be removed from classToPath");

			assertTrue(skips.contains(clsB), "skip ledger must record B");
			assertTrue(skips.contains(clsA), "skip ledger must record A");
			assertTrue(skips.get(clsB).contains(clsC),
				"B rejection must attribute out-of-batch reader C: " + skips.get(clsB));
			assertTrue(skips.get(clsA).contains(clsB),
				"A cascade rejection must attribute rejected reader B: " + skips.get(clsA));

			assertEquals(2, RemoldAgent.LAYOUT_GATE_REJECTED.get() - rejectedBefore,
				"exact rejection count: 1 for B + 1 for A, no duplicate rejections");
			assertEquals(0, RemoldAgent.LAYOUT_GATE_WAIVED.get() - waivedBefore,
				"A must not be prematurely counted as waived before fixpoint stabilizes");
		}
	}

	@Test
	void transitiveThreeHopChainCascadesFromCToBToA(@TempDir Path tempDir) throws Exception {
		String pkg = "r01hop3";
		String clsA = pkg + ".A";
		String clsB = pkg + ".B";
		String clsC = pkg + ".C";
		String clsD = pkg + ".D";

		Map<String, byte[]> v1 = compileAll(tempDir, "v1", Map.of(
			clsA, "package " + pkg + ";\npublic class A { public static int a = 1; }\n",
			clsB, "package " + pkg + ";\npublic class B { public static int b = 2; public static int f() { return A.a; } }\n",
			clsC, "package " + pkg + ";\npublic class C { public static int c = 3; public static int f() { return B.b; } }\n",
			clsD, "package " + pkg + ";\npublic class D { public static int f() { return C.c; } }\n"
		));
		Map<String, byte[]> v2 = compileAll(tempDir, "v2", Map.of(
			clsA, "package " + pkg + ";\npublic class A { }\n",
			clsB, "package " + pkg + ";\npublic class B { public static int f() { return 10; } }\n",
			clsC, "package " + pkg + ";\npublic class C { public static int f() { return 20; } }\n"
		));

		Path root = tempDir.resolve("classes");
		try (GateHarness h = new GateHarness()) {
			URLClassLoader loader = h.openLoader(root);
			h.loadAndRecordV1(loader, root, clsA, v1.get(clsA));
			h.loadAndRecordV1(loader, root, clsB, v1.get(clsB));
			h.loadAndRecordV1(loader, root, clsC, v1.get(clsC));
			h.loadAndRecordV1(loader, root, clsD, v1.get(clsD));

			Path pathA = writeClass(root, clsA, v2.get(clsA));
			Path pathB = writeClass(root, clsB, v2.get(clsB));
			Path pathC = writeClass(root, clsC, v2.get(clsC));

			// Worst-case order: A, B, C (requires 3 cascading passes: reject C -> reject B -> reject A).
			Map<String, byte[]> batch = new LinkedHashMap<>();
			batch.put(clsA, v2.get(clsA));
			batch.put(clsB, v2.get(clsB));
			batch.put(clsC, v2.get(clsC));
			Map<String, Path> classToPath = new LinkedHashMap<>();
			classToPath.put(clsA, pathA);
			classToPath.put(clsB, pathB);
			classToPath.put(clsC, pathC);

			RoundSkips skips = new RoundSkips();
			long rejectedBefore = RemoldAgent.LAYOUT_GATE_REJECTED.get();
			long waivedBefore = RemoldAgent.LAYOUT_GATE_WAIVED.get();

			BatchLayoutCoordinator.applyRedefineLayoutGate(
				batch, classToPath, new HashMap<>(), skips, new HashMap<>(), new long[1]);

			assertTrue(batch.isEmpty(), "all three classes C -> B -> A must be rejected, remaining: " + batch.keySet());
			assertTrue(skips.contains(clsC) && skips.get(clsC).contains(clsD), "C blocked by D: " + skips.get(clsC));
			assertTrue(skips.contains(clsB) && skips.get(clsB).contains(clsC), "B blocked by C: " + skips.get(clsB));
			assertTrue(skips.contains(clsA) && skips.get(clsA).contains(clsB), "A blocked by B: " + skips.get(clsA));
			assertEquals(3, RemoldAgent.LAYOUT_GATE_REJECTED.get() - rejectedBefore);
			assertEquals(0, RemoldAgent.LAYOUT_GATE_WAIVED.get() - waivedBefore);
		}
	}

	@Test
	void removedMethodChainCascadesWhenCallerIsRejected(@TempDir Path tempDir) throws Exception {
		String pkg = "r01meth";
		String clsA = pkg + ".A";
		String clsB = pkg + ".B";
		String clsC = pkg + ".C";

		Map<String, byte[]> v1 = compileAll(tempDir, "v1", Map.of(
			clsA, "package " + pkg + ";\npublic class A { public static int helper() { return 42; } }\n",
			clsB, "package " + pkg + ";\npublic class B { public static int y = 9; public static int call() { return A.helper(); } }\n",
			clsC, "package " + pkg + ";\npublic class C { public static int read() { return B.y; } }\n"
		));
		Map<String, byte[]> v2 = compileAll(tempDir, "v2", Map.of(
			clsA, "package " + pkg + ";\npublic class A { }\n",
			clsB, "package " + pkg + ";\npublic class B { public static int call() { return 1; } }\n"
		));

		Path root = tempDir.resolve("classes");
		try (GateHarness h = new GateHarness()) {
			URLClassLoader loader = h.openLoader(root);
			h.loadAndRecordV1(loader, root, clsA, v1.get(clsA));
			h.loadAndRecordV1(loader, root, clsB, v1.get(clsB));
			h.loadAndRecordV1(loader, root, clsC, v1.get(clsC));

			Path pathA = writeClass(root, clsA, v2.get(clsA));
			Path pathB = writeClass(root, clsB, v2.get(clsB));

			Map<String, byte[]> batch = new LinkedHashMap<>();
			batch.put(clsA, v2.get(clsA));
			batch.put(clsB, v2.get(clsB));
			Map<String, Path> classToPath = new LinkedHashMap<>();
			classToPath.put(clsA, pathA);
			classToPath.put(clsB, pathB);

			RoundSkips skips = new RoundSkips();
			long rejectedBefore = RemoldAgent.LAYOUT_GATE_REJECTED.get();

			BatchLayoutCoordinator.applyRedefineLayoutGate(
				batch, classToPath, new HashMap<>(), skips, new HashMap<>(), new long[1]);

			assertFalse(batch.containsKey(clsB), "B must be rejected because C still reads B.y");
			assertFalse(batch.containsKey(clsA),
				"A must be cascade-rejected because old B still invokes A.helper()");
			assertTrue(skips.contains(clsA), "skip ledger must record A");
			assertTrue(skips.get(clsA).contains("method") || skips.get(clsA).contains(clsB),
				"A rejection must reflect removed method still called by B: " + skips.get(clsA));
			assertEquals(2, RemoldAgent.LAYOUT_GATE_REJECTED.get() - rejectedBefore);
		}
	}

	@Test
	void instanceFieldChainCascadesWhenReaderIsRejected(@TempDir Path tempDir) throws Exception {
		String pkg = "r01inst";
		String clsA = pkg + ".A";
		String clsB = pkg + ".B";
		String clsC = pkg + ".C";

		Map<String, byte[]> v1 = compileAll(tempDir, "v1", Map.of(
			clsA, "package " + pkg + ";\npublic class A { public int x = 7; }\n",
			clsB, "package " + pkg + ";\npublic class B { public int y = 9; public int read(A a) { return a.x; } }\n",
			clsC, "package " + pkg + ";\npublic class C { public int read(B b) { return b.y; } }\n"
		));
		Map<String, byte[]> v2 = compileAll(tempDir, "v2", Map.of(
			clsA, "package " + pkg + ";\npublic class A { }\n",
			clsB, "package " + pkg + ";\npublic class B { public int read(A a) { return 1; } }\n"
		));

		Path root = tempDir.resolve("classes");
		try (GateHarness h = new GateHarness()) {
			URLClassLoader loader = h.openLoader(root);
			h.loadAndRecordV1(loader, root, clsA, v1.get(clsA));
			h.loadAndRecordV1(loader, root, clsB, v1.get(clsB));
			h.loadAndRecordV1(loader, root, clsC, v1.get(clsC));

			Path pathA = writeClass(root, clsA, v2.get(clsA));
			Path pathB = writeClass(root, clsB, v2.get(clsB));

			Map<String, byte[]> batch = new LinkedHashMap<>();
			batch.put(clsA, v2.get(clsA));
			batch.put(clsB, v2.get(clsB));
			Map<String, Path> classToPath = new LinkedHashMap<>();
			classToPath.put(clsA, pathA);
			classToPath.put(clsB, pathB);

			RoundSkips skips = new RoundSkips();
			BatchLayoutCoordinator.applyRedefineLayoutGate(
				batch, classToPath, new HashMap<>(), skips, new HashMap<>(), new long[1]);

			assertTrue(batch.isEmpty(), "both instance-field classes A and B must be rejected");
			assertTrue(skips.contains(clsB) && skips.get(clsB).contains(clsC));
			assertTrue(skips.contains(clsA) && skips.get(clsA).contains(clsB));
		}
	}

	@Test
	void positiveControlPassesBothAAndBWhenCNoLongerReadsB(@TempDir Path tempDir) throws Exception {
		String pkg = "r01pos";
		String clsA = pkg + ".A";
		String clsB = pkg + ".B";
		String clsC = pkg + ".C";

		Map<String, byte[]> v1 = compileAll(tempDir, "v1", Map.of(
			clsA, "package " + pkg + ";\npublic class A { public static int x = 7; }\n",
			clsB, "package " + pkg + ";\npublic class B { public static int y = 9; public static int read() { return A.x; } }\n",
			clsC, "package " + pkg + ";\npublic class C { public static int read() { return B.y; } }\n"
		));
		Map<String, byte[]> v2 = compileAll(tempDir, "v2", Map.of(
			clsA, "package " + pkg + ";\npublic class A { }\n",
			clsB, "package " + pkg + ";\npublic class B { public static int read() { return 1; } }\n",
			clsC, "package " + pkg + ";\npublic class C { public static int read() { return 2; } }\n"
		));

		Path root = tempDir.resolve("classes");
		try (GateHarness h = new GateHarness()) {
			URLClassLoader loader = h.openLoader(root);
			h.loadAndRecordV1(loader, root, clsA, v1.get(clsA));
			h.loadAndRecordV1(loader, root, clsB, v1.get(clsB));
			h.loadAndRecordV1(loader, root, clsC, v1.get(clsC));

			// All three classes updated in the same batch: C no longer reads B.y, B no longer reads A.x.
			Path pathA = writeClass(root, clsA, v2.get(clsA));
			Path pathB = writeClass(root, clsB, v2.get(clsB));
			Path pathC = writeClass(root, clsC, v2.get(clsC));

			Map<String, byte[]> batch = new LinkedHashMap<>();
			batch.put(clsA, v2.get(clsA));
			batch.put(clsB, v2.get(clsB));
			batch.put(clsC, v2.get(clsC));
			Map<String, Path> classToPath = new LinkedHashMap<>();
			classToPath.put(clsA, pathA);
			classToPath.put(clsB, pathB);
			classToPath.put(clsC, pathC);

			RoundSkips skips = new RoundSkips();
			long rejectedBefore = RemoldAgent.LAYOUT_GATE_REJECTED.get();
			long waivedBefore = RemoldAgent.LAYOUT_GATE_WAIVED.get();

			BatchLayoutCoordinator.applyRedefineLayoutGate(
				batch, classToPath, new HashMap<>(), skips, new HashMap<>(), new long[1]);

			assertTrue(batch.containsKey(clsA), "A must pass when B and C are updated cleanly");
			assertTrue(batch.containsKey(clsB), "B must pass when C no longer reads B.y");
			assertTrue(batch.containsKey(clsC), "C must pass cleanly");
			assertTrue(skips.isEmpty(), "no skips expected in positive control");
			assertEquals(0, RemoldAgent.LAYOUT_GATE_REJECTED.get() - rejectedBefore);
			assertEquals(2, RemoldAgent.LAYOUT_GATE_WAIVED.get() - waivedBefore,
				"both A and B should be waived via WAIVE_NO_READERS exactly once");
		}
	}

	@Test
	void unrelatedSurvivorIsNotDoubleCountedAcrossCascadePasses(@TempDir Path tempDir) throws Exception {
		String pkg = "r01surv";
		String clsA = pkg + ".A";
		String clsB = pkg + ".B";
		String clsC = pkg + ".C";
		String clsZ = pkg + ".Z";

		Map<String, byte[]> v1 = compileAll(tempDir, "v1", Map.of(
			clsA, "package " + pkg + ";\npublic class A { public static int x = 7; }\n",
			clsB, "package " + pkg + ";\npublic class B { public static int y = 9; public static int read() { return A.x; } }\n",
			clsC, "package " + pkg + ";\npublic class C { public static int read() { return B.y; } }\n",
			clsZ, "package " + pkg + ";\npublic class Z { public static int unused = 3; }\n"
		));
		Map<String, byte[]> v2 = compileAll(tempDir, "v2", Map.of(
			clsA, "package " + pkg + ";\npublic class A { }\n",
			clsB, "package " + pkg + ";\npublic class B { public static int read() { return 1; } }\n",
			clsZ, "package " + pkg + ";\npublic class Z { }\n"
		));

		Path root = tempDir.resolve("classes");
		try (GateHarness h = new GateHarness()) {
			URLClassLoader loader = h.openLoader(root);
			h.loadAndRecordV1(loader, root, clsA, v1.get(clsA));
			h.loadAndRecordV1(loader, root, clsB, v1.get(clsB));
			h.loadAndRecordV1(loader, root, clsC, v1.get(clsC));
			h.loadAndRecordV1(loader, root, clsZ, v1.get(clsZ));

			Path pathA = writeClass(root, clsA, v2.get(clsA));
			Path pathB = writeClass(root, clsB, v2.get(clsB));
			Path pathZ = writeClass(root, clsZ, v2.get(clsZ));

			Map<String, byte[]> batch = new LinkedHashMap<>();
			batch.put(clsZ, v2.get(clsZ));
			batch.put(clsA, v2.get(clsA));
			batch.put(clsB, v2.get(clsB));
			Map<String, Path> classToPath = new LinkedHashMap<>();
			classToPath.put(clsZ, pathZ);
			classToPath.put(clsA, pathA);
			classToPath.put(clsB, pathB);

			RoundSkips skips = new RoundSkips();
			long rejectedBefore = RemoldAgent.LAYOUT_GATE_REJECTED.get();
			long waivedBefore = RemoldAgent.LAYOUT_GATE_WAIVED.get();

			BatchLayoutCoordinator.applyRedefineLayoutGate(
				batch, classToPath, new HashMap<>(), skips, new HashMap<>(), new long[1]);

			assertFalse(batch.containsKey(clsA), "A must be cascade-rejected");
			assertFalse(batch.containsKey(clsB), "B must be rejected");
			assertTrue(batch.containsKey(clsZ), "unrelated class Z with no readers must survive");
			assertEquals(2, RemoldAgent.LAYOUT_GATE_REJECTED.get() - rejectedBefore,
				"exactly 2 rejections (B and A)");
			assertEquals(1, RemoldAgent.LAYOUT_GATE_WAIVED.get() - waivedBefore,
				"surviving Z must be counted as waived exactly once across multi-pass fixpoint");
		}
	}

	@Test
	void multiRootCascadePreservesRejectedClassRootDuringRescan(@TempDir Path tempDir) throws Exception {
		String pkgA = "r01ma";
		String pkgB = "r01mb";
		String clsA = pkgA + ".A";
		String clsB = pkgB + ".B";
		String clsC = pkgB + ".C";

		Map<String, byte[]> v1A = compileAll(tempDir, "v1a", Map.of(
			clsA, "package " + pkgA + ";\npublic class A { public static int x = 7; }\n"
		));
		Path rootA = tempDir.resolve("rootA");
		writeClass(rootA, clsA, v1A.get(clsA));

		Map<String, byte[]> v1BC = compileAll(tempDir, "v1bc", Map.of(
			clsB, "package " + pkgB + ";\nimport " + clsA + ";\npublic class B { public static int y = 9; public static int read() { return A.x; } }\n",
			clsC, "package " + pkgB + ";\npublic class C { public static int read() { return B.y; } }\n"
		), rootA);
		Map<String, byte[]> v2 = compileAll(tempDir, "v2", Map.of(
			clsA, "package " + pkgA + ";\npublic class A { }\n",
			clsB, "package " + pkgB + ";\npublic class B { public static int read() { return 1; } }\n"
		));

		Path rootB = tempDir.resolve("rootB");
		try (GateHarness h = new GateHarness()) {
			URLClassLoader loaderA = h.openLoader(rootA);
			URLClassLoader loaderB = h.openLoader(rootB);
			h.loadAndRecordV1(loaderA, rootA, clsA, v1A.get(clsA));
			h.loadAndRecordV1(loaderB, rootB, clsB, v1BC.get(clsB));
			h.loadAndRecordV1(loaderB, rootB, clsC, v1BC.get(clsC));

			Path pathA = writeClass(rootA, clsA, v2.get(clsA));
			Path pathB = writeClass(rootB, clsB, v2.get(clsB));

			Map<String, byte[]> batch = new LinkedHashMap<>();
			batch.put(clsA, v2.get(clsA));
			batch.put(clsB, v2.get(clsB));
			Map<String, Path> classToPath = new LinkedHashMap<>();
			classToPath.put(clsA, pathA);
			classToPath.put(clsB, pathB);

			RoundSkips skips = new RoundSkips();
			BatchLayoutCoordinator.applyRedefineLayoutGate(
				batch, classToPath, new HashMap<>(), skips, new HashMap<>(), new long[1]);

			assertTrue(batch.isEmpty(),
				"dropping B from rootB must not hide B's root during rescan; A in rootA must still be rejected");
			assertTrue(skips.contains(clsA) && skips.get(clsA).contains(clsB),
				"A must still see B from rootB as an out-of-batch reader: " + skips.get(clsA));
		}
	}
}
