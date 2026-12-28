package remold;

import org.junit.jupiter.api.Test;
import remold.util.RoundSkips;

import java.lang.instrument.ClassDefinition;
import java.lang.instrument.Instrumentation;
import java.lang.reflect.Proxy;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RemoldAgentSafetyGuardsTest {

	@Test
	void retransformLoadedHandlesNullInstrumentationAndEmptyOrNullArray() {
		Instrumentation saved = RemoldAgent.inst;
		try {
			RemoldAgent.inst = null;
			assertDoesNotThrow(() -> RemoldAgent.retransformLoaded());
			assertDoesNotThrow(() -> RemoldAgent.retransformLoaded(null));
			assertDoesNotThrow(() -> RemoldAgent.retransformLoaded(new Class<?>[0]));
		} finally {
			RemoldAgent.inst = saved;
		}
	}

	@Test
	void unregisterPluginAllowsReinitializationOnSubsequentRegister() {
		Instrumentation saved = RemoldAgent.inst;
		AtomicInteger initCount = new AtomicInteger();
		HotswapPlugin plugin = new HotswapPlugin() {
			@Override
			public String getName() {
				return "RemoldAgentSafetyGuardsTest-Plugin-" + System.identityHashCode(this);
			}

			@Override
			public void onAgentInit(Instrumentation instrumentation) {
				initCount.incrementAndGet();
			}
		};
		Instrumentation stubInst = (Instrumentation) Proxy.newProxyInstance(
			Instrumentation.class.getClassLoader(),
			new Class<?>[]{ Instrumentation.class },
			(proxy, method, args) -> {
				if (method.getReturnType() == boolean.class) return false;
				if (method.getReturnType() == long.class) return 0L;
				return null;
			}
		);
		try {
			RemoldAgent.inst = stubInst;
			RemoldAgent.registerPlugin(plugin);
			assertEquals(1, initCount.get(), "First registration must invoke onAgentInit");

			RemoldAgent.unregisterPlugin(plugin);
			RemoldAgent.registerPlugin(plugin);
			assertEquals(2, initCount.get(), "Re-registration after unregister must invoke onAgentInit again");
		} finally {
			RemoldAgent.unregisterPlugin(plugin);
			RemoldAgent.inst = saved;
		}
	}

	@Test
	void setBuildModeIsLocaleIndependentUnderTurkishLocale() {
		Locale prevLocale = Locale.getDefault();
		String prevMode = RemoldAgent.getBuildMode();
		try {
			Locale.setDefault(Locale.forLanguageTag("tr-TR"));
			RemoldAgent.setBuildMode("IDEA");
			assertEquals("idea", RemoldAgent.getBuildMode());
		} finally {
			Locale.setDefault(prevLocale);
			RemoldAgent.setBuildMode(prevMode);
		}
	}

	@Test
	void updateInitialBaselineArbitrationPreventsBareLoaderFromOverwritingHostCopy() throws Exception {
		ClassLoader appLoader = ClassLoader.getSystemClassLoader();
		ClassLoader hostLoader = new ClassLoader(appLoader) {
			@Override
			public String toString() {
				return "KnotHostClassLoader";
			}
		};
		byte[] bareBytes = new byte[]{ 1, 2, 3, 4 };
		byte[] wovenBytes = new byte[]{ 9, 8, 7, 6 };

		ExecutorService pool = Executors.newFixedThreadPool(2);
		List<String> keysToClean = new ArrayList<>();
		try {
			for (int i = 0; i < 20; i++) {
				String className = "remold.test.ConcurrentBaselineTarget$" + System.nanoTime() + "$" + i;
				keysToClean.add(className);
				CyclicBarrier barrier = new CyclicBarrier(2);
				Future<?> f1 = pool.submit(() -> {
					try {
						barrier.await(5, TimeUnit.SECONDS);
					} catch (Exception e) {
						throw new RuntimeException(e);
					}
					RemoldAgent.updateInitialBaseline(className, bareBytes, bareBytes, appLoader, false);
				});
				Future<?> f2 = pool.submit(() -> {
					try {
						barrier.await(5, TimeUnit.SECONDS);
					} catch (Exception e) {
						throw new RuntimeException(e);
					}
					RemoldAgent.updateInitialBaseline(className, wovenBytes, wovenBytes, hostLoader, false);
				});
				f1.get(10, TimeUnit.SECONDS);
				f2.get(10, TimeUnit.SECONDS);

				assertArrayEquals(wovenBytes, RemoldAgent.bytecodeCache.get(className),
					"Higher-rank host loader baseline must win regardless of arrival order");
				assertArrayEquals(wovenBytes, RemoldAgent.sourceBytecodeCache.get(className),
					"Source baseline must stay consistent with runtime baseline");
			}
		} finally {
			pool.shutdownNow();
			for (String k : keysToClean) {
				RemoldAgent.bytecodeCache.remove(k);
				RemoldAgent.sourceBytecodeCache.remove(k);
			}
		}
	}

	@Test
	void abortRoundForAnnotationDefaultClearsStagedCollectionsAndRecordsSkip() {
		Map<String, RemoldAgent.AlignmentTransaction> transactions = new LinkedHashMap<>();
		List<ClassDefinition> definitions = new ArrayList<>();
		definitions.add(new ClassDefinition(String.class, new byte[]{ 1 }));
		Map<String, byte[]> oldEffectiveBytes = new LinkedHashMap<>();
		oldEffectiveBytes.put("java.lang.String", new byte[]{ 0 });
		Map<String, Path> retryCandidates = new LinkedHashMap<>();
		retryCandidates.put("java.lang.String", Path.of("String.class"));
		RoundSkips skips = new RoundSkips();

		int dropped = RemoldAgent.abortRoundForAnnotationDefault(
			"pkg.ChangedAnn", "value: 1 -> 2",
			transactions, definitions, oldEffectiveBytes, retryCandidates, skips
		);

		assertEquals(1, dropped);
		assertTrue(definitions.isEmpty());
		assertTrue(oldEffectiveBytes.isEmpty());
		assertTrue(retryCandidates.isEmpty());
		assertEquals(1, skips.size());
	}
}
