package remold;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.OutputStream;
import java.lang.instrument.Instrumentation;
import java.lang.reflect.Proxy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.HashSet;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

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

	private final HotswapPlugin recorder = new HotswapPlugin() {
		@Override
		public String getName() {
			return "stub-debounce-drain";
		}

		@Override
		public void onAssetsChanged(Set<Path> changedAssets) {
			notified.addAll(changedAssets);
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
