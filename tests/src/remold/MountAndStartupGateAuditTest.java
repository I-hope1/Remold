package remold;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;

import java.lang.ref.WeakReference;
import java.net.URL;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link MountManager}、{@link StartupGate}、{@link WatchPathRegistry} 与 {@link PackageUnsealer} 边界回归测试。
 */
class MountAndStartupGateAuditTest {

	@Test
	void startupGateSaturatesLargeTimeoutMillisWithoutOverflow() {
		long overflowBoundary = (Long.MAX_VALUE / 1_000_000L) + 1L;
		for (long timeoutMs : new long[]{overflowBoundary, Long.MAX_VALUE}) {
			StartupGate gate = new StartupGate(timeoutMs);
			assertTrue(gate.getTimeoutMillis() > 0L, "timeoutMillis must saturate positively for " + timeoutMs);
			long t0 = 1_000_000L;
			assertFalse(gate.isReadyAt(t0));
			assertEquals(500L, gate.getPendingElapsedNanos(t0 + 500L),
			             "timeout must be armed instead of silently disabled by negative overflow");
			assertFalse(gate.isTimedOutRelease());
		}

		StartupGate normal = new StartupGate(10L);
		assertFalse(normal.isReadyAt(100L));
		assertTrue(normal.isReadyAt(100L + 10_000_000L));
		assertTrue(normal.isTimedOutRelease());
	}

	@Test
	void mountManagerNormalizesRootMatchAndReplacesClearedWeakReference(@TempDir Path tempDir) {
		Path normalizedRoot = tempDir.toAbsolutePath().normalize();
		Path subDir = normalizedRoot.resolve("sub");
		Path unnormalizedClass = subDir.resolve("..").resolve("pkg").resolve("Foo.class");

		Set<Path> prevDirs = new HashSet<>(RemoldAgent.activeWatchDirs);
		WeakReference<ClassLoader> prevBinding = MountManager.rootToLoader.get(normalizedRoot);
		try {
			RemoldAgent.activeWatchDirs.add(normalizedRoot);

			Path matched = MountManager.findMatchingRoot(unnormalizedClass);
			assertEquals(normalizedRoot, matched, "findMatchingRoot must match normalized paths");

			// 模拟已被 GC 回收的过期 WeakReference 槽位
			MountManager.rootToLoader.put(normalizedRoot, new WeakReference<>(null));
			ClassLoader liveLoader = new ClassLoader(null) { };
			MountManager.bindRoot(unnormalizedClass, liveLoader);

			WeakReference<ClassLoader> updated = MountManager.rootToLoader.get(normalizedRoot);
			assertNotNull(updated);
			assertSame(liveLoader, updated.get(), "bindRoot must replace cleared WeakReference");
		} finally {
			RemoldAgent.activeWatchDirs.clear();
			RemoldAgent.activeWatchDirs.addAll(prevDirs);
			if (prevBinding == null) {
				MountManager.rootToLoader.remove(normalizedRoot);
			} else {
				MountManager.rootToLoader.put(normalizedRoot, prevBinding);
			}
		}
	}

	@Test
	void mountManagerPrefersMostSpecificOverlappingRoot(@TempDir Path tempDir) {
		Path broad = tempDir.resolve("build").toAbsolutePath().normalize();
		Path nested = broad.resolve("classes/java/main");
		Path classFile = nested.resolve("pkg/Foo.class");
		var previous = new ArrayList<>(RemoldAgent.activeWatchDirs);
		try {
			RemoldAgent.activeWatchDirs.clear();
			RemoldAgent.activeWatchDirs.add(broad);
			RemoldAgent.activeWatchDirs.add(nested);
			assertEquals(nested, MountManager.findMatchingRoot(classFile),
				"an ancestor registered first must not hide the classpath root");

			RemoldAgent.activeWatchDirs.clear();
			RemoldAgent.activeWatchDirs.add(nested);
			RemoldAgent.activeWatchDirs.add(broad);
			assertEquals(nested, MountManager.findMatchingRoot(classFile));
			assertEquals(broad, MountManager.findMatchingRoot(broad.resolve("other/Foo.class")));
		} finally {
			RemoldAgent.activeWatchDirs.clear();
			RemoldAgent.activeWatchDirs.addAll(previous);
		}
	}

	@Test
	void watchPathRegistryParseHandlesNullAndNormalizesPaths(@TempDir Path tempDir) throws Exception {
		Set<Path> dirs = new HashSet<>();
		Set<Path> jars = new HashSet<>();
		WatchPathRegistry.parse(null, dirs, jars);
		assertTrue(dirs.isEmpty());
		assertTrue(jars.isEmpty());

		Path sub = Files.createDirectories(tempDir.resolve("a").resolve("b"));
		Path unnormalized = sub.resolve("..").resolve("b");
		WatchPathRegistry.parse(unnormalized.toString(), dirs, jars);
		assertTrue(dirs.contains(sub.toAbsolutePath().normalize()),
		           "parse must normalize parsed directory paths");
	}

	@Test
	void watchPathRegistryConcurrentSetAndRemoveConvergeDeterministically(@TempDir Path tempDir) throws Exception {
		Path dirA = Files.createDirectories(tempDir.resolve("dirA")).toAbsolutePath().normalize();
		Path dirB = Files.createDirectories(tempDir.resolve("dirB")).toAbsolutePath().normalize();
		String srcA = "test-audit-src-a";
		String srcB = "test-audit-src-b";

		Set<Path> prevDirs = new HashSet<>(RemoldAgent.activeWatchDirs);
		Set<Path> prevJars = new HashSet<>(RemoldAgent.activeWatchJars);
		ExecutorService pool = Executors.newFixedThreadPool(2);
		try {
			CountDownLatch start = new CountDownLatch(1);
			var f1 = pool.submit(() -> {
				start.await();
				for (int i = 0; i < 40; i++) {
					WatchPathRegistry.set(srcA, Collections.singleton(dirA), Collections.emptySet());
				}
				return null;
			});
			var f2 = pool.submit(() -> {
				start.await();
				for (int i = 0; i < 40; i++) {
					WatchPathRegistry.set(srcB, Collections.singleton(dirB), Collections.emptySet());
					WatchPathRegistry.remove(srcB);
				}
				WatchPathRegistry.set(srcB, Collections.singleton(dirB), Collections.emptySet());
				return null;
			});
			start.countDown();
			f1.get(10, TimeUnit.SECONDS);
			f2.get(10, TimeUnit.SECONDS);

			assertTrue(RemoldAgent.activeWatchDirs.contains(dirA));
			assertTrue(RemoldAgent.activeWatchDirs.contains(dirB));
		} finally {
			pool.shutdownNow();
			WatchPathRegistry.remove(srcA);
			WatchPathRegistry.remove(srcB);
			RemoldAgent.activeWatchDirs.clear();
			RemoldAgent.activeWatchDirs.addAll(prevDirs);
			RemoldAgent.activeWatchJars.clear();
			RemoldAgent.activeWatchJars.addAll(prevJars);
		}
	}

	@Test
	void packageUnsealerUnsealsAllSealedCopiesAlongParentChain() throws Exception {
		URL sealUrl = new URL("file:///remold-sealed-test.jar");
		String pkgName = "remold.sealedtest.chain";

		SealedTestLoader parent = new SealedTestLoader(null);
		SealedTestLoader child = new SealedTestLoader(parent);
		Package parentPkg = parent.defineSealed(pkgName, sealUrl);
		Package childPkg = child.defineSealed(pkgName, sealUrl);

		assertTrue(parentPkg.isSealed());
		assertTrue(childPkg.isSealed());

		PackageUnsealer.unsealPackage(child, pkgName);

		assertFalse(childPkg.isSealed(), "child sealed package must be unsealed");
		assertFalse(parentPkg.isSealed(), "parent sealed package must also be unsealed");
	}

	@Test
	void surveyWatchDirSkipsBootstrapClassesAndPrefersHigherRankedLoader(@TempDir Path tempDir) throws Exception {
		Path bootOnlyRoot = Files.createDirectories(tempDir.resolve("boot-only")).toAbsolutePath().normalize();
		Path mixedRoot = Files.createDirectories(tempDir.resolve("mixed")).toAbsolutePath().normalize();

		String hostClassName = "surveytest.neighbor.Host" + System.nanoTime();
		byte[] hostBytes = emptyClassBytes(hostClassName);
		ByteDefLoader hostLoader = new ByteDefLoader(ClassLoader.getSystemClassLoader(), hostClassName, hostBytes);
		Class<?> hostClass = Class.forName(hostClassName, false, hostLoader);

		// Bootstrap-loaded class bytes (java.lang.String -> getClassLoader() == null)
		byte[] bootBytes = emptyClassBytes("java.lang.String");
		Files.write(bootOnlyRoot.resolve("00_String.class"), bootBytes);

		Files.write(mixedRoot.resolve("00_String.class"), bootBytes);
		Files.write(mixedRoot.resolve("01_System.class"), emptyClassBytes(MountAndStartupGateAuditTest.class.getName()));
		Files.write(mixedRoot.resolve("02_Host.class"), hostBytes);

		Set<Path> prevDirs = new HashSet<>(RemoldAgent.activeWatchDirs);
		Class<?> prevString = RemoldAgent.loadedClassesMap.get("java.lang.String");
		Class<?> prevTestCls = RemoldAgent.loadedClassesMap.get(MountAndStartupGateAuditTest.class.getName());
		try {
			RemoldAgent.activeWatchDirs.add(bootOnlyRoot);
			RemoldAgent.activeWatchDirs.add(mixedRoot);
			RemoldAgent.loadedClassesMap.put("java.lang.String", String.class);
			RemoldAgent.loadedClassesMap.put(MountAndStartupGateAuditTest.class.getName(), MountAndStartupGateAuditTest.class);
			RemoldAgent.loadedClassesMap.put(hostClassName, hostClass);

			String targetBoot = "surveytest.unseen.boot" + System.nanoTime() + ".Target";
			assertNull(
				MountManager.findTargetClassLoader(targetBoot, bootOnlyRoot.resolve("Target.class")),
				"bootstrap-only watch root must return null without throwing NullPointerException");

			String targetMixed = "surveytest.unseen.mixed" + System.nanoTime() + ".Target";
			ClassLoader resolved = MountManager.findTargetClassLoader(targetMixed, mixedRoot.resolve("Target.class"));
			assertSame(hostLoader, resolved,
				"surveyWatchDir must skip bootstrap neighbors and prefer rank-2 host loader over rank-1 system loader");
		} finally {
			RemoldAgent.activeWatchDirs.clear();
			RemoldAgent.activeWatchDirs.addAll(prevDirs);
			MountManager.rootToLoader.remove(bootOnlyRoot);
			MountManager.rootToLoader.remove(mixedRoot);
			RemoldAgent.loadedClassesMap.remove(hostClassName);
			if (prevString == null) {
				RemoldAgent.loadedClassesMap.remove("java.lang.String");
			} else {
				RemoldAgent.loadedClassesMap.put("java.lang.String", prevString);
			}
			if (prevTestCls == null) {
				RemoldAgent.loadedClassesMap.remove(MountAndStartupGateAuditTest.class.getName());
			} else {
				RemoldAgent.loadedClassesMap.put(MountAndStartupGateAuditTest.class.getName(), prevTestCls);
			}
		}
	}

	@Test
	void findTargetClassLoaderPrefixScanArbitratesAcrossCopies() throws Exception {
		String pkg = "prefixscan.test" + System.nanoTime();
		String subClass = pkg + ".sub.ChildTarget";
		byte[] bytes = emptyClassBytes(subClass);

		ByteDefLoader parentLoader = new ByteDefLoader(ClassLoader.getSystemClassLoader(), subClass, bytes);
		ByteDefLoader childLoader = new ByteDefLoader(parentLoader, subClass, bytes);
		Class<?> parentCls = parentLoader.defineTarget();
		Class<?> childCls = childLoader.defineTarget();
		assertSame(parentLoader, parentCls.getClassLoader());
		assertSame(childLoader, childCls.getClassLoader());

		try {
			RemoldAgent.loadedClassesMap.put(subClass, parentCls);
			RemoldAgent.loadedClassesMap.put(subClass, childCls);

			ClassLoader resolved = MountManager.findTargetClassLoader(pkg + ".NewSibling");
			assertSame(childLoader, resolved,
				"prefix scan over loadedClassesMap.values() must prefer child loader over parent loader");
		} finally {
			RemoldAgent.loadedClassesMap.remove(subClass);
		}
	}

	@Test
	void bindRootUpgradesLowerRankLoaderAndSupportsTmpMountRoot(@TempDir Path tempDir) throws Exception {
		Path watchRoot = Files.createDirectories(tempDir.resolve("watch")).toAbsolutePath().normalize();
		Path watchClassFile = watchRoot.resolve("pkg/Foo.class");
		Path tmpRoot = Files.createDirectories(tempDir.resolve("remold-hotswap").resolve("demo-1234"))
			.toAbsolutePath().normalize();
		Path tmpClassFile = tmpRoot.resolve("pkg/Bar.class");

		ClassLoader systemLoader = ClassLoader.getSystemClassLoader();
		ClassLoader hostParent = new SealedTestLoader(systemLoader);
		ClassLoader hostChild = new SealedTestLoader(hostParent);

		Set<Path> prevDirs = new HashSet<>(RemoldAgent.activeWatchDirs);
		try {
			RemoldAgent.activeWatchDirs.add(watchRoot);

			MountManager.bindRoot(watchClassFile, systemLoader);
			assertSame(systemLoader, MountManager.rootToLoader.get(watchRoot).get());

			MountManager.bindRoot(watchClassFile, hostParent);
			assertSame(hostParent, MountManager.rootToLoader.get(watchRoot).get(),
				"bindRoot must upgrade rank-1 system loader to rank-2 host loader");

			MountManager.bindRoot(watchClassFile, hostChild);
			assertSame(hostChild, MountManager.rootToLoader.get(watchRoot).get(),
				"bindRoot must upgrade parent loader to child loader of the same rank");

			MountManager.bindRoot(watchClassFile, systemLoader);
			assertSame(hostChild, MountManager.rootToLoader.get(watchRoot).get(),
				"bindRoot must not downgrade a higher-ranked loader to a lower-ranked loader");

			MountManager.bindRoot(tmpClassFile, hostChild);
			assertNotNull(MountManager.rootToLoader.get(tmpRoot));
			assertSame(hostChild, MountManager.rootToLoader.get(tmpRoot).get(),
				"bindRoot must fall back to findTmpMountRoot for jar-extracted class paths");
		} finally {
			RemoldAgent.activeWatchDirs.clear();
			RemoldAgent.activeWatchDirs.addAll(prevDirs);
			MountManager.rootToLoader.remove(watchRoot);
			MountManager.rootToLoader.remove(tmpRoot);
		}
	}

	private static byte[] emptyClassBytes(String dotName) {
		ClassWriter cw = new ClassWriter(0);
		cw.visit(Opcodes.V11, Opcodes.ACC_PUBLIC, dotName.replace('.', '/'),
			null, "java/lang/Object", null);
		cw.visitEnd();
		return cw.toByteArray();
	}

	private static final class ByteDefLoader extends ClassLoader {
		private final String targetName;
		private final byte[] bytes;

		ByteDefLoader(ClassLoader parent, String targetName, byte[] bytes) {
			super(parent);
			this.targetName = targetName;
			this.bytes = bytes;
		}

		Class<?> defineTarget() {
			return defineClass(targetName, bytes, 0, bytes.length);
		}

		@Override
		protected Class<?> findClass(String name) throws ClassNotFoundException {
			if (targetName.equals(name)) {
				return defineClass(name, bytes, 0, bytes.length);
			}
			throw new ClassNotFoundException(name);
		}
	}

	private static final class SealedTestLoader extends ClassLoader {
		SealedTestLoader(ClassLoader parent) {
			super(parent);
		}

		Package defineSealed(String name, URL sealBase) {
			return definePackage(name, null, null, null, null, null, null, sealBase);
		}
	}
}
