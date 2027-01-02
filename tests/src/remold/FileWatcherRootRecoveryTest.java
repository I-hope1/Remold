package remold;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.lang.reflect.Constructor;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardWatchEventKinds;
import java.nio.file.WatchKey;
import java.nio.file.WatchService;
import java.nio.file.attribute.FileTime;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Real WatchService events, no loaded classes or game required. Assert delivery into the
 * actual debounce queues, not just the presence/aliveness of a watcher thread.
 */
class FileWatcherRootRecoveryTest {

	@TempDir
	Path tmp;

	private Thread watcher;
	private int previousClassDelay;
	private int previousAssetDelay;

	@BeforeEach
	void setUp() {
		previousClassDelay = RemoldAgent.getFileShakeMs();
		previousAssetDelay = RemoldAgent.getAssetShakeMs();
		RemoldAgent.resetBuildTriggerForTest();
		// Keep events in the real queues for the duration of a test (no extraction/notification).
		RemoldAgent.setFileShakeMs(120_000);
		RemoldAgent.setAssetShakeMs(120_000);
	}

	@AfterEach
	void tearDown() throws InterruptedException {
		try {
			if (watcher != null) {
				watcher.interrupt();
				watcher.join(5_000);
				assertFalse(watcher.isAlive(), "watcher must stop even when waiting for a missing root");
			}
		} finally {
			RemoldAgent.resetBuildTriggerForTest();
			RemoldAgent.setFileShakeMs(previousClassDelay);
			RemoldAgent.setAssetShakeMs(previousAssetDelay);
		}
	}

	@Test
	void reCreatedRootDeliversBufferedAndSubsequentAssets() throws Exception {
		Path root = Files.createDirectory(tmp.resolve("classes"));
		Path existing = Files.writeString(root.resolve("existing.txt"), "unchanged");
		startWatcher(root, null);
		awaitWatcherWaiting();

		// Positive control: normal startup watches changes without treating old files as edits.
		Path initial = root.resolve("control.txt");
		awaitInitialAssetDelivery(initial);
		assertFalse(queued(RemoldAgent.pendingAssetChanges, existing));

		deleteRootAndObserveInvalidation(root, existing, initial);
		Files.createDirectory(root);
		// The compiler can finish writing before the watcher has recovered its registration.
		Path first = Files.writeString(root.resolve("after-clean.txt"), "second");
		awaitQueued(RemoldAgent.pendingAssetChanges, first);

		// A distinct later resource checks ongoing event delivery after the recovery scan.
		awaitWatcherWaiting();
		Path later = Files.writeString(root.resolve("later.txt"), "third");
		awaitQueued(RemoldAgent.pendingAssetChanges, later);
	}

	@Test
	void markerWrittenDuringCleanIsConsumedOnReregistration() throws Exception {
		Path parent = Files.createDirectory(tmp.resolve("build"));
		Path marker = parent.resolve("build-trigger").toAbsolutePath().normalize();
		Path classes = Files.createDirectory(tmp.resolve("classes"));
		RemoldAgent.BUILD_TRIGGER_FILE = marker;
		RemoldAgent.activeWatchDirs.add(classes);
		try {
			Class<?> type = Class.forName(FileWatcherService.class.getName() + "$TriggerWatcher");
			Constructor<?> constructor = type.getDeclaredConstructor(Path.class);
			constructor.setAccessible(true);
			watcher = (Thread) constructor.newInstance(marker);
			watcher.setDaemon(true);
			watcher.start();
			awaitWatcherWaiting();

			long initialDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
			do {
				Files.writeString(marker, BuildTriggerMarker.format(System.currentTimeMillis(), "first", "classes"));
				Thread.sleep(50);
			} while (!"first".equals(RemoldAgent.lastProcessedBuildId)
			         && System.nanoTime() - initialDeadline < 0);
			assertEquals("first", RemoldAgent.lastProcessedBuildId, "initial marker missed");
			deleteRootAndObserveInvalidation(parent, marker);
			await(() -> watcher.getState() == Thread.State.TIMED_WAITING, "no retry window after clean");

			Path next = Files.write(classes.resolve("Next.class"), new byte[]{1});
			Files.setLastModifiedTime(next, FileTime.fromMillis(RemoldAgent.lastProcessedBuildEndMillis + 1_000L));
			assertFalse(queued(RemoldAgent.pendingChanges, next));
			Files.createDirectories(parent);
			Files.writeString(marker,
				BuildTriggerMarker.format(System.currentTimeMillis(), "rebuilt", "classes"));
			awaitQueued(RemoldAgent.pendingChanges, next);
			assertTrue(RemoldAgent.DEBOUNCE.isClassDue(System.nanoTime()));
			assertEquals("rebuilt", RemoldAgent.lastProcessedBuildId);

			// A different class and build ID require live delivery after the recovery read.
			Path later = Files.write(classes.resolve("Later.class"), new byte[]{2});
			Files.setLastModifiedTime(later, FileTime.fromMillis(RemoldAgent.lastProcessedBuildEndMillis + 1_000L));
			assertFalse(queued(RemoldAgent.pendingChanges, later));
			Files.writeString(marker, BuildTriggerMarker.format(System.currentTimeMillis(), "later", "classes"));
			awaitQueued(RemoldAgent.pendingChanges, later);
			assertEquals("later", RemoldAgent.lastProcessedBuildId);
		} finally {
			RemoldAgent.activeWatchDirs.remove(classes);
		}
	}

	@Test
	void missingRootAtStartupEventuallyRegistersAndSweeps() throws Exception {
		Path root = tmp.resolve("not-built-yet");
		startWatcher(root, null);
		awaitWatcherWaiting();

		Path nested = Files.createDirectories(root.resolve("package"));
		Path asset = Files.writeString(nested.resolve("first.txt"), "generated before registration");
		awaitQueued(RemoldAgent.pendingAssetChanges, asset);
	}

	@Test
	void uppercaseZipChangeIsQueuedByLiveWatcherUnderTurkishLocale() throws Exception {
		Path root = Files.createDirectory(tmp.resolve("archives"));
		startWatcher(root, null);
		awaitWatcherWaiting();

		Path unrelated = root.resolve("unrelated.txt");
		awaitInitialAssetDelivery(unrelated);
		Path archive = root.resolve("bundle.ZIP").toAbsolutePath().normalize();
		assertFalse(queued(RemoldAgent.pendingJars, archive), "archive must not be queued before its event");

		Locale previous = Locale.getDefault();
		try {
			Locale.setDefault(Locale.forLanguageTag("tr-TR"));
			Files.writeString(archive, "candidate archive");
			awaitQueued(RemoldAgent.pendingJars, archive);
		} finally {
			Locale.setDefault(previous);
		}
	}

	@Test
	void recreatedDirectJarParentQueuesOnlyTheConfiguredTarget() throws Exception {
		Path parent = Files.createDirectory(tmp.resolve("libs"));
		Path target = parent.resolve("target.jar");
		startWatcher(parent, target);
		awaitWatcherWaiting();

		deleteRootAndObserveInvalidation(parent);
		Files.createDirectory(parent);
		Path other = Files.writeString(parent.resolve("other.jar"), "not configured");
		Path resource = Files.writeString(parent.resolve("unrelated.txt"), "not configured");
		Files.writeString(target, "candidate jar");
		awaitQueued(RemoldAgent.pendingJars, target);
		awaitWatcherWaiting();

		assertFalse(queued(RemoldAgent.pendingJars, other), "specific jar watcher must ignore other jars");
		assertFalse(queued(RemoldAgent.pendingAssetChanges, resource), "specific jar watcher must ignore resources");
	}

	private void startWatcher(Path root, Path jar) throws Exception {
		// Instantiate the same production watcher as restart(), without replacing global
		// watch sources or interrupting unrelated watcher threads from other tests.
		Class<?> type = Class.forName(FileWatcherService.class.getName() + "$WatcherThread");
		Constructor<?> constructor = type.getDeclaredConstructor(Path.class, Path.class);
		constructor.setAccessible(true);
		watcher = (Thread) constructor.newInstance(root, jar);
		watcher.setDaemon(true);
		watcher.start();
	}

	private void awaitWatcherWaiting() throws InterruptedException {
		await(() -> watcher.getState() == Thread.State.WAITING
		            || watcher.getState() == Thread.State.TIMED_WAITING,
			"watcher did not reach its event/retry wait");
	}

	/**
	 * Wait for the real platform provider to invalidate a separately registered root key.
	 * This avoids relying on a fixed clean duration (particularly on polling providers).
	 */
	private static void deleteRootAndObserveInvalidation(Path root, Path... children) throws Exception {
		try (WatchService observer = FileSystems.getDefault().newWatchService()) {
			WatchKey rootKey = root.register(observer, StandardWatchEventKinds.ENTRY_CREATE,
			                                 StandardWatchEventKinds.ENTRY_MODIFY);
			for (Path child : children) Files.delete(child);
			Files.delete(root);
			await(() -> !rootKey.isValid(), "platform did not invalidate the deleted root");
		}
	}

	private static void awaitInitialAssetDelivery(Path probe) throws Exception {
		long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
		do {
			Files.writeString(probe, Long.toString(System.nanoTime()));
			Thread.sleep(50);
		} while (!queued(RemoldAgent.pendingAssetChanges, probe)
		         && System.nanoTime() - deadline < 0);
		assertTrue(queued(RemoldAgent.pendingAssetChanges, probe), "normal event was not delivered: " + probe);
	}

	private static boolean queued(Set<Path> queue, Path p) {
		synchronized (RemoldAgent.pendingChanges) {
			return queue.contains(p);
		}
	}

	private static void awaitQueued(Set<Path> queue, Path p) throws InterruptedException {
		await(() -> queued(queue, p), "event not delivered: " + p);
	}

	private static void await(BooleanSupplier condition, String message) throws InterruptedException {
		long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
		while (!condition.getAsBoolean() && System.nanoTime() - deadline < 0) Thread.sleep(20);
		assertTrue(condition.getAsBoolean(), message);
	}
}
