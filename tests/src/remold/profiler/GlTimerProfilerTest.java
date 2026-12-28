package remold.profiler;

import arc.Core;
import arc.graphics.GL30;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Proxy;
import java.nio.IntBuffer;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Regression tests for {@link GlTimerProfiler} query lifecycle and disposal safety.
 */
@DisplayName("GlTimerProfiler Lifecycle")
public class GlTimerProfilerTest {

	private GL30 previousGl30;
	private boolean previousEnabled;

	@BeforeEach
	public void setUp() {
		previousGl30 = Core.gl30;
		previousEnabled = GlTimerProfiler.enabled;
		GlTimerProfiler.enabled = false;
		GlTimerProfiler.dispose();
		GlTimerProfiler.clear();
	}

	@AfterEach
	public void tearDown() {
		GlTimerProfiler.enabled = false;
		GlTimerProfiler.dispose();
		GlTimerProfiler.clear();
		Core.gl30 = previousGl30;
		GlTimerProfiler.enabled = previousEnabled;
	}

	private static GL30 createMockGl30(AtomicInteger begins, AtomicInteger ends,
	                                   AtomicInteger deletes, AtomicInteger activeQuery) {
		return (GL30) Proxy.newProxyInstance(
			GL30.class.getClassLoader(),
			new Class<?>[]{GL30.class},
			(proxy, method, args) -> {
				switch (method.getName()) {
					case "glGenQueries" -> {
						int n = (Integer) args[0];
						IntBuffer buf = (IntBuffer) args[1];
						for (int i = 0; i < n; i++) {
							buf.put(i, i + 1);
						}
						return null;
					}
					case "glBeginQuery" -> {
						begins.incrementAndGet();
						activeQuery.set((Integer) args[1]);
						return null;
					}
					case "glEndQuery" -> {
						ends.incrementAndGet();
						activeQuery.set(0);
						return null;
					}
					case "glDeleteQueries" -> {
						deletes.incrementAndGet();
						return null;
					}
					default -> {
						Class<?> ret = method.getReturnType();
						if (ret == boolean.class) return false;
						if (ret == int.class) return 0;
						if (ret == long.class) return 0L;
						if (ret == float.class) return 0f;
						if (ret == double.class) return 0d;
						return null;
					}
				}
			}
		);
	}

	@Test
	@DisplayName("disabling profiler mid-flush still ends the active GL query and allows re-enabling")
	public void testDisableMidFlushClosesActiveQuery() {
		AtomicInteger begins = new AtomicInteger();
		AtomicInteger ends = new AtomicInteger();
		AtomicInteger deletes = new AtomicInteger();
		AtomicInteger activeQuery = new AtomicInteger();
		Core.gl30 = createMockGl30(begins, ends, deletes, activeQuery);

		GlTimerProfiler.enabled = true;
		GlTimerProfiler.onFlushEnter("test#mid");
		assertEquals(1, begins.get());
		assertEquals(1, activeQuery.get());

		// Toggle off between onFlushEnter and onFlushExit (e.g. from UI thread)
		GlTimerProfiler.enabled = false;
		GlTimerProfiler.onFlushExit();
		assertEquals(1, ends.get(), "onFlushExit must still close active GL query when disabled mid-flush");
		assertEquals(0, activeQuery.get(), "active GL query must be cleared");

		// Re-enabling must not be permanently wedged by a stuck isQuerying flag
		GlTimerProfiler.enabled = true;
		GlTimerProfiler.onFlushEnter("test#after");
		assertEquals(2, begins.get(), "profiler must resume querying after re-enabling");
		GlTimerProfiler.onFlushExit();
		assertEquals(2, ends.get());
		assertEquals(0, activeQuery.get());
	}

	@Test
	@DisplayName("dispose closes any in-flight query, handles null Core.gl30, and resets state")
	public void testDisposeResetsStateAndHandlesNullGl() {
		AtomicInteger begins = new AtomicInteger();
		AtomicInteger ends = new AtomicInteger();
		AtomicInteger deletes = new AtomicInteger();
		AtomicInteger activeQuery = new AtomicInteger();
		Core.gl30 = createMockGl30(begins, ends, deletes, activeQuery);

		GlTimerProfiler.enabled = true;
		GlTimerProfiler.onFlushEnter("test#dispose");
		assertEquals(1, begins.get());
		assertEquals(1, activeQuery.get());

		GlTimerProfiler.dispose();
		assertEquals(1, ends.get(), "dispose must end an active in-flight query");
		assertEquals(1, deletes.get(), "dispose must delete allocated queries");
		assertEquals(0, activeQuery.get());

		// Re-initializing after dispose works cleanly, and null Core.gl30 during dispose does not NPE
		GlTimerProfiler.onFlushEnter("test#reinit");
		assertEquals(2, begins.get());
		Core.gl30 = null;
		assertDoesNotThrow(GlTimerProfiler::dispose);
	}
}
