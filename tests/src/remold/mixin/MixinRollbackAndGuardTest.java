package remold.mixin;

import java.io.IOException;
import java.io.InputStream;
import java.lang.instrument.Instrumentation;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.Collections;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Regression tests for plugin-mixin rollback completeness, single-pass live-instance probing,
 * and cyclic Throwable cause traversal safety.
 */
class MixinRollbackAndGuardTest {

	@Test
	void rollbackPreReloadClearsInnerAndSelfOverlayBytes() {
		String mixinDot = "com.example.rollback.TestMixin";
		String innerDot = "com.example.rollback.TestMixin$1";
		String innerInternal = "com/example/rollback/TestMixin$1";
		byte[] dummyMixin = new byte[] {1, 2, 3};
		byte[] dummyInner = new byte[] {4, 5, 6};

		try {
			MixinBytecodeOverlay.register(mixinDot, dummyMixin);
			MixinBytecodeOverlay.register(innerDot, dummyInner);
			assertNotNull(MixinBytecodeOverlay.lookup(mixinDot));
			assertNotNull(MixinBytecodeOverlay.lookup(innerDot));

			MixinHotSwap.rollbackPreReload(
				null,
				mixinDot,
				Collections.singletonList(innerInternal),
				MixinClassInfoSync.SyncToken.EMPTY,
				null,
				null,
				true
			);

			assertNull(MixinBytecodeOverlay.lookup(mixinDot),
				"rollbackPreReload must evict self overlay bytes when overlayedSelf is true");
			assertNull(MixinBytecodeOverlay.lookup(innerDot),
				"rollbackPreReload must evict inner-class overlay bytes");

			// When overlayedSelf is false, only inner classes should be evicted.
			MixinBytecodeOverlay.register(mixinDot, dummyMixin);
			MixinBytecodeOverlay.register(innerDot, dummyInner);

			MixinHotSwap.rollbackPreReload(
				null,
				mixinDot,
				Collections.singletonList(innerInternal),
				MixinClassInfoSync.SyncToken.EMPTY,
				null,
				null,
				false
			);

			assertNotNull(MixinBytecodeOverlay.lookup(mixinDot),
				"rollbackPreReload must not evict unrelated mixin overlay bytes when overlayedSelf is false");
			assertNull(MixinBytecodeOverlay.lookup(innerDot),
				"rollbackPreReload must still evict inner-class overlay bytes");
		} finally {
			MixinBytecodeOverlay.clear(Collections.singletonList(mixinDot));
			MixinBytecodeOverlay.clear(Collections.singletonList(innerDot));
		}
	}

	@Test
	void redefineSyntheticSafelyProbesLiveInstancesOnlyOnceWhenAccepted() throws Exception {
		byte[] fixtureBytes = readClassBytes(SyntheticFixture.class);
		AtomicInteger probeCalls = new AtomicInteger();

		Instrumentation stubInst = noopInstrumentation();
		Method redefine = MixinInnerClassHotSwap.class.getDeclaredMethod(
			"redefineSyntheticSafely",
			Instrumentation.class, Class.class, String.class, byte[].class, String.class
		);
		redefine.setAccessible(true);

		try {
			MixinInnerClassHotSwap.setInstanceProbeForTest(type -> {
				probeCalls.incrementAndGet();
				return new Object[0];
			});

			redefine.invoke(null, stubInst, SyntheticFixture.class, SyntheticFixture.class.getName(),
				fixtureBytes, null);

			assertEquals(1, probeCalls.get(),
				"redefineSyntheticSafely must invoke the JVMTI instance probe at most once per accepted candidate");
		} finally {
			MixinInnerClassHotSwap.setInstanceProbeForTest(null);
		}
	}

	@Test
	void isIllegalClassLoadErrorTerminatesOnCauseCycleAndMatchesTargetError() throws Exception {
		Method check = MixinReWeaver.class.getDeclaredMethod("isIllegalClassLoadError", Throwable.class);
		check.setAccessible(true);

		Throwable selfCycle = new RuntimeException("self-cycle") {
			@Override
			public synchronized Throwable getCause() {
				return this;
			}
		};
		assertFalse((Boolean) check.invoke(null, selfCycle),
			"self-referential cause chain must terminate and return false");

		Throwable[] holder = new Throwable[2];
		holder[0] = new RuntimeException("node-a") {
			@Override
			public synchronized Throwable getCause() {
				return holder[1];
			}
		};
		holder[1] = new RuntimeException("node-b") {
			@Override
			public synchronized Throwable getCause() {
				return holder[0];
			}
		};
		assertFalse((Boolean) check.invoke(null, holder[0]),
			"multi-node cause cycle must terminate and return false");

		Throwable wrapped = new RuntimeException("outer", new IllegalClassLoadError("mixin package"));
		assertTrue((Boolean) check.invoke(null, wrapped),
			"wrapped IllegalClassLoadError must still be detected");
	}

	private static byte[] readClassBytes(Class<?> type) throws IOException {
		String resource = type.getName().replace('.', '/') + ".class";
		try (InputStream in = type.getClassLoader().getResourceAsStream(resource)) {
			assertNotNull(in, "class resource must be readable: " + resource);
			return in.readAllBytes();
		}
	}

	private static Instrumentation noopInstrumentation() {
		InvocationHandler handler = (proxy, method, args) -> {
			Class<?> rt = method.getReturnType();
			if (rt == boolean.class) return Boolean.FALSE;
			if (rt == int.class) return 0;
			if (rt == long.class) return 0L;
			return null;
		};
		return (Instrumentation) Proxy.newProxyInstance(
			MixinRollbackAndGuardTest.class.getClassLoader(),
			new Class<?>[] {Instrumentation.class},
			handler
		);
	}

	static final class SyntheticFixture {
		int value() {
			return 1;
		}
	}

	static final class IllegalClassLoadError extends Error {
		IllegalClassLoadError(String message) {
			super(message);
		}
	}
}
