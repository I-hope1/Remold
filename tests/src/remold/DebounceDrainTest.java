package remold;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;

import java.io.IOException;
import java.io.OutputStream;
import java.lang.instrument.Instrumentation;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 防抖批次入口的队列收尾契约：到期但队列为空的标记必须清除；jar 解压出的资源必须随本批通知，
 * 且不能顺带提前取走仍在静默窗口里的散文件资源。
 */
class DebounceDrainTest {

	@TempDir
	Path tmp;

	private final Set<Path> notified = new HashSet<>();
	private Path classDuringNotification;

	private final HotswapPlugin recorder = new HotswapPlugin() {
		@Override
		public String getName() {
			return "stub-debounce-drain";
		}

		@Override
		public void onAssetsChanged(Set<Path> changedAssets) {
			notified.addAll(changedAssets);
			if (classDuringNotification != null) {
				RemoldAgent.handleFileChange(classDuringNotification);
			}
		}
	};

	private Instrumentation savedInst;
	private long            savedClassWindowMs;
	private long            savedAssetWindowMs;

	@BeforeEach
	void setUp() {
		Instrumentation fake = (Instrumentation) Proxy.newProxyInstance(
			DebounceDrainTest.class.getClassLoader(), new Class<?>[]{Instrumentation.class},
			(proxy, method, args) -> {
				if (method.getReturnType() == boolean.class) return false;
				if (method.getReturnType() == Class[].class) return new Class<?>[0];
				return null;
			});
		savedInst          = RemoldAgent.swapInstrumentationForTest(fake);
		savedClassWindowMs = RemoldAgent.DEBOUNCE.getClassWindowMillis();
		savedAssetWindowMs = RemoldAgent.DEBOUNCE.getAssetWindowMillis();
		RemoldAgent.resetBuildTriggerForTest();
		RemoldAgent.resetStartupGate();
		RemoldAgent.registerPlugin(recorder);
	}

	@AfterEach
	void tearDown() {
		RemoldAgent.unregisterPlugin(recorder);
		RemoldAgent.resetBuildTriggerForTest();
		RemoldAgent.DEBOUNCE.setWindows(savedClassWindowMs, savedAssetWindowMs);
		RemoldAgent.resetStartupGate();
		RemoldAgent.swapInstrumentationForTest(savedInst);
	}

	@Test
	void dueFlagsLeftOverAnEmptyQueueAreCleared() {
		RemoldAgent.DEBOUNCE.setWindows(0, 0);
		long now = System.nanoTime();
		RemoldAgent.DEBOUNCE.onClass(now);
		RemoldAgent.DEBOUNCE.onAsset(now);

		AgentWatchCoordinator.triggerDueHotswap();

		assertEquals(-1L, RemoldAgent.DEBOUNCE.nextDelayNanos(System.nanoTime()),
			"a due stream with nothing queued must be cleared, otherwise it is rescheduled with zero delay forever");
	}

	private static byte[] classBytes(String name, int version) {
		ClassWriter writer = new ClassWriter(0);
		writer.visit(Opcodes.V11, Opcodes.ACC_PUBLIC, name, null, "java/lang/Object", null);
		writer.visitField(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC | Opcodes.ACC_FINAL,
			"VERSION", "I", null, version).visitEnd();
		writer.visitEnd();
		return writer.toByteArray();
	}

	@Test
	void classArrivingInAssetCallbackKeepsItsOwnQuietWindow() throws IOException {
		RemoldAgent.DEBOUNCE.setWindows(60_000, 0);
		Path asset = Files.write(tmp.resolve("ready.png"), new byte[]{1});
		Path jar = tmp.resolve("ready.jar");
		byte[] ready = classBytes("watch/Ready", 1);
		try (ZipOutputStream zip = new ZipOutputStream(Files.newOutputStream(jar))) {
			zip.putNextEntry(new ZipEntry("watch/Ready.class"));
			zip.write(ready);
			zip.closeEntry();
		}
		Path next = Files.write(tmp.resolve("Next.class"), classBytes("watch/Next", 1));
		classDuringNotification = next;
		Map<String, byte[]> received = new HashMap<>();
		BytecodeTransformerBridge bridge = (loader, name, target, bytes) -> {
			received.put(name, bytes);
			// End the fixture at the bytecode consumer, before attempting a live class definition.
			throw new BytecodeTransformerBridge.Abort("fixture stops after reading batch input");
		};
		RemoldAgent.addTransformerBridge(bridge);
		try {
			synchronized (RemoldAgent.pendingChanges) {
				RemoldAgent.pendingJars.add(jar);
				RemoldAgent.pendingAssetChanges.add(asset);
				long now = System.nanoTime();
				RemoldAgent.DEBOUNCE.markClassDueNow(now);
				RemoldAgent.DEBOUNCE.onAsset(now);
				assertTrue(RemoldAgent.DEBOUNCE.isClassDue(now));
				assertTrue(RemoldAgent.DEBOUNCE.isAssetDue(now));
			}

			AgentWatchCoordinator.triggerDueHotswap();
			assertEquals(Set.of(asset), notified);
			assertEquals(Set.of("watch.Ready"), received.keySet());
			assertArrayEquals(ready, received.get("watch.Ready"));
			assertEquals(Set.of(next), RemoldAgent.pendingChanges);
			assertTrue(RemoldAgent.DEBOUNCE.nextDelayNanos(System.nanoTime()) > 0);

			byte[] finished = classBytes("watch/Next", 2);
			Files.write(next, finished);
			AgentWatchCoordinator.triggerDueHotswap();
			assertEquals(Set.of("watch.Ready"), received.keySet());
			RemoldAgent.DEBOUNCE.markClassDueNow(System.nanoTime());
			AgentWatchCoordinator.triggerDueHotswap();
			assertArrayEquals(finished, received.get("watch.Next"));
			assertTrue(RemoldAgent.pendingChanges.isEmpty());
			assertEquals(-1L, RemoldAgent.DEBOUNCE.nextDelayNanos(System.nanoTime()));
		} finally {
			RemoldAgent.removeTransformerBridge(bridge);
		}
	}

	@Test
	void manualRefreshFromAssetCallbackCannotOvertakeTheCurrentBatch() throws Exception {
		verifyCallbackOrder(true);
	}

	@Test
	void manualRefreshFromAssetCallbackCannotOvertakeADueBatch() throws Exception {
		verifyCallbackOrder(false);
	}

	private void verifyCallbackOrder(boolean manual) throws Exception {
		RemoldAgent.DEBOUNCE.setWindows(60_000, 60_000);
		Path asset = tmp.resolve("refresh.png");
		Path first = Files.write(tmp.resolve("First.class"), classBytes("watch/First", 1));
		Path second = Files.write(tmp.resolve("Second.class"), classBytes("watch/Second", 2));
		List<String> delivered = new CopyOnWriteArrayList<>();
		CountDownLatch finished = new CountDownLatch(2);
		HotswapPlugin refresh = new HotswapPlugin() {
			@Override
			public String getName() {
				return "refresh-on-asset";
			}

			@Override
			public void onAssetsChanged(Set<Path> assets) {
				if (!assets.contains(asset)) return;
				RemoldAgent.handleFileChange(second);
				RemoldAgent.triggerHotswap();
			}
		};
		BytecodeTransformerBridge bridge = (loader, name, target, bytes) -> {
			delivered.add(name);
			finished.countDown();
			throw new BytecodeTransformerBridge.Abort("fixture stops at batch input");
		};
		RemoldAgent.registerPlugin(refresh);
		RemoldAgent.addTransformerBridge(bridge);
		try {
			RemoldAgent.handleFileChange(first);
			RemoldAgent.handleAssetChange(asset);
			assertEquals(Set.of(first), RemoldAgent.pendingChanges);
			assertTrue(RemoldAgent.DEBOUNCE.nextDelayNanos(System.nanoTime()) > 0);
			if (manual) {
				RemoldAgent.triggerHotswap();
			} else {
				synchronized (RemoldAgent.pendingChanges) {
					long now = System.nanoTime();
					RemoldAgent.DEBOUNCE.markClassDueNow(now);
					RemoldAgent.DEBOUNCE.onAsset(now - TimeUnit.MINUTES.toNanos(2));
				}
				AgentWatchCoordinator.triggerDueHotswap();
			}
			assertTrue(finished.await(5, TimeUnit.SECONDS), "manual refresh must beat the 60s fallback");
			assertEquals(List.of("watch.First", "watch.Second"), delivered);
		} finally {
			RemoldAgent.removeTransformerBridge(bridge);
			RemoldAgent.unregisterPlugin(refresh);
		}
	}

	@Test
	void uppercasePropertiesReachThePluginUnderTurkishLocale() throws IOException {
		Path jar = tmp.resolve("bundle.jar");
		try (ZipOutputStream zip = new ZipOutputStream(Files.newOutputStream(jar))) {
			zip.putNextEntry(new ZipEntry("i18n/messages.PROPERTIES"));
			zip.write("key=value".getBytes(StandardCharsets.UTF_8));
			zip.closeEntry();
			zip.putNextEntry(new ZipEntry("i18n/ignored.PROPERTIES.tmp"));
			zip.closeEntry();
		}
		RemoldAgent.DEBOUNCE.setWindows(0, 0);
		synchronized (RemoldAgent.pendingChanges) {
			RemoldAgent.pendingJars.add(jar);
			RemoldAgent.DEBOUNCE.onClass(System.nanoTime());
		}
		Locale previous = Locale.getDefault();
		try {
			Locale.setDefault(Locale.forLanguageTag("tr-TR"));
			AgentWatchCoordinator.triggerDueHotswap();
		} finally {
			Locale.setDefault(previous);
		}
		assertEquals(1, notified.size());
		Path asset = notified.iterator().next();
		assertEquals(jar, RemoldAgent.sourceJarOf(asset));
		assertEquals("key=value", Files.readString(asset));
	}

	@Test
	void assetsExtractedFromAJarAreNotifiedInTheSameBatch() throws IOException {
		RemoldAgent.DEBOUNCE.setWindows(0, 60_000);
		Path jar = tmp.resolve("assets.jar");
		try (OutputStream out = Files.newOutputStream(jar);
		     ZipOutputStream zip = new ZipOutputStream(out)) {
			zip.putNextEntry(new ZipEntry("sprites/from-jar.png"));
			zip.write(1);
			zip.closeEntry();
		}
		Path loose = Paths.get("build", "debounce-drain", "still-being-written.png");
		synchronized (RemoldAgent.pendingChanges) {
			RemoldAgent.pendingJars.add(jar);
			RemoldAgent.pendingAssetChanges.add(loose);
			long now = System.nanoTime();
			RemoldAgent.DEBOUNCE.onClass(now);
			RemoldAgent.DEBOUNCE.onAsset(now);
		}

		AgentWatchCoordinator.triggerDueHotswap();

		assertEquals(1, notified.size(), "only the jar's asset may be notified by this batch: " + notified);
		assertTrue(notified.iterator().next().endsWith(Paths.get("sprites", "from-jar.png")), notified.toString());
		synchronized (RemoldAgent.pendingChanges) {
			assertEquals(Set.of(loose), RemoldAgent.pendingAssetChanges,
				"the loose asset is still inside its quiet window and must stay queued");
		}
	}
}
