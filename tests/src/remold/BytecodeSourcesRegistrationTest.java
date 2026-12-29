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
}
