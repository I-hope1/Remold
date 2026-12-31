package remold;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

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

	private static final class SealedTestLoader extends ClassLoader {
		SealedTestLoader(ClassLoader parent) {
			super(parent);
		}

		Package defineSealed(String name, URL sealBase) {
			return definePackage(name, null, null, null, null, null, null, sealBase);
		}
	}
}
