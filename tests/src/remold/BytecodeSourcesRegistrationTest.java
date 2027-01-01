package remold;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;

import org.junit.jupiter.api.Test;

class BytecodeSourcesRegistrationTest {
	private static final String NAME = "remold/test/RegistrationProbe";

	@Test
	void repeatedRegistrationIsRemovedWithOneUnregister() {
		byte[] bytes = { 1, 2, 3 };
		Function<String, byte[]> source = name -> NAME.equals(name) ? bytes : null;
		assertNull(BytecodeSources.lookup(NAME));
		try {
			BytecodeSources.register(source);
			BytecodeSources.register(source);
			assertSame(bytes, BytecodeSources.lookup(NAME));
			assertTrue(BytecodeSources.unregister(source));
			assertNull(BytecodeSources.lookup(NAME));
			assertFalse(BytecodeSources.unregister(source));
		} finally {
			while (BytecodeSources.unregister(source)) { }
		}
	}

	@Test
	void concurrentRegistrationDoesNotSurviveOneUnregister() throws Exception {
		byte[] bytes = { 4, 5, 6 };
		Function<String, byte[]> sentinel = name -> null;
		CyclicBarrier bothChecking = new CyclicBarrier(2);
		AtomicInteger comparisons = new AtomicInteger();
		// Equality with the sentinel coordinates the first membership check on each
		// registering thread; both must observe the same pre-registration snapshot.
		Function<String, byte[]> source = new Function<String, byte[]>() {
			@Override
			public byte[] apply(String name) {
				return NAME.equals(name) ? bytes : null;
			}

			@Override
			public boolean equals(Object other) {
				if (other == sentinel && comparisons.incrementAndGet() <= 2) {
					try {
						bothChecking.await(5, TimeUnit.SECONDS);
					} catch (Exception e) {
						throw new AssertionError("registration rendezvous failed", e);
					}
				}
				return this == other;
			}

			@Override
			public int hashCode() {
				return System.identityHashCode(this);
			}
		};
		assertNull(BytecodeSources.lookup(NAME));
		ExecutorService pool = Executors.newFixedThreadPool(2);
		BytecodeSources.register(sentinel);
		try {
			Future<?> a = pool.submit(() -> BytecodeSources.register(source));
			Future<?> b = pool.submit(() -> BytecodeSources.register(source));
			a.get(10, TimeUnit.SECONDS);
			b.get(10, TimeUnit.SECONDS);
			assertSame(bytes, BytecodeSources.lookup(NAME));
			assertTrue(BytecodeSources.unregister(source));
			assertNull(BytecodeSources.lookup(NAME), "one removal must unregister the source");
			assertFalse(BytecodeSources.unregister(source));
		} finally {
			pool.shutdownNow();
			while (BytecodeSources.unregister(source)) { }
			BytecodeSources.unregister(sentinel);
		}
	}

	@Test
	void cyclicFailureDoesNotBlockFallbackLookup() throws Exception {
		java.lang.reflect.Field field = BytecodeSources.class.getDeclaredField("DIAGNOSED");
		field.setAccessible(true);
		java.util.concurrent.atomic.AtomicBoolean diagnosed = (java.util.concurrent.atomic.AtomicBoolean) field.get(null);
		boolean previous = diagnosed.getAndSet(false);
		CyclicFailure first = new CyclicFailure();
		CyclicFailure second = new CyclicFailure();
		first.next = second;
		second.next = first;
		byte[] bytes = { 7, 8, 9 };
		Function<String, byte[]> broken = name -> { throw first; };
		Function<String, byte[]> fallback = name -> NAME.equals(name) ? bytes : null;
		BytecodeSources.register(broken);
		BytecodeSources.register(fallback);
		try {
			assertSame(bytes, BytecodeSources.lookup(NAME));
			assertTrue(first.calls + second.calls <= 2, "cause traversal must stop at a cycle");
		} finally {
			BytecodeSources.unregister(broken);
			BytecodeSources.unregister(fallback);
			diagnosed.set(previous);
		}
	}

	private static final class CyclicFailure extends RuntimeException {
		Throwable next;
		int calls;

		@Override
		public synchronized Throwable getCause() {
			if (++calls > 20) throw new IllegalStateException("cause traversal did not terminate");
			return next;
		}
	}
}
