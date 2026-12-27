package remold;

import org.junit.jupiter.api.Test;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link BatchWatchdog} 锁边界与单次 dump 回归测试。
 */
class BatchWatchdogStallTest {

	private static final long MS = 1_000_000L;

	@Test
	void stallCheckReleasesMonitorBeforeSinkAndDisarmDoesNotBlock() throws Exception {
		AtomicBoolean disarmCompletedDuringDump = new AtomicBoolean(false);
		AtomicInteger dumpCount = new AtomicInteger(0);
		BatchWatchdog[] holder = new BatchWatchdog[1];

		BatchWatchdog watchdog = new BatchWatchdog(BatchWatchdog.MIN_STALL_MS, report -> {
			dumpCount.incrementAndGet();
			assertFalse(Thread.holdsLock(holder[0]), "Watchdog monitor must not be held during dump");
			CountDownLatch done = new CountDownLatch(1);
			Thread t = new Thread(() -> {
				holder[0].disarm();
				done.countDown();
			}, "disarm-during-dump");
			t.start();
			try {
				disarmCompletedDuringDump.set(done.await(5, TimeUnit.SECONDS));
			} catch (InterruptedException e) {
				Thread.currentThread().interrupt();
			}
		});
		holder[0] = watchdog;

		long t0 = System.nanoTime();
		watchdog.arm(t0, "test-batch");
		try {
			assertFalse(watchdog.stallCheck(t0 + (BatchWatchdog.MIN_STALL_MS - 1) * MS));
			assertTrue(watchdog.stallCheck(t0 + BatchWatchdog.MIN_STALL_MS * MS));
			assertTrue(disarmCompletedDuringDump.get(), "disarm() must complete without waiting on dump");
			assertFalse(watchdog.isArmed());
			assertEquals(1, dumpCount.get());
			assertFalse(watchdog.stallCheck(t0 + (BatchWatchdog.MIN_STALL_MS + 5_000L) * MS));
		} finally {
			watchdog.disarm();
		}
	}
}
