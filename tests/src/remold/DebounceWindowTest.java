package remold;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link DebounceWindow} 的无 sleep 契约测试：Class 与资源流各自的 trailing-edge 静默窗口
 * 必须独立，Class 事件不能被资源事件重置，反之亦然。
 */
class DebounceWindowTest {

	private static final long MS = 1_000_000L;

	@Test
	void everyClassEventResetsTheClassQuietWindow() {
		DebounceWindow window = new DebounceWindow(800, 250);
		window.onClass(0);
		assertEquals(800 * MS, window.nextDelayNanos(0));
		assertFalse(window.isClassDue(799 * MS));

		window.onClass(500 * MS);
		assertEquals(800 * MS, window.nextDelayNanos(500 * MS));
		assertFalse(window.isClassDue(1299 * MS));
		assertTrue(window.isClassDue(1300 * MS));
	}

	@Test
	void assetEventsDoNotResetTheClassWindow() {
		DebounceWindow window = new DebounceWindow(800, 250);
		window.onClass(0);
		window.onAsset(100 * MS);
		// Class deadline remains t=800ms; asset deadline is t=350ms.
		assertFalse(window.isClassDue(700 * MS));
		assertTrue(window.isClassDue(800 * MS));
		assertFalse(window.isAssetDue(349 * MS));
		assertTrue(window.isAssetDue(350 * MS));
	}

	@Test
	void classEventsDoNotResetTheAssetWindow() {
		DebounceWindow window = new DebounceWindow(800, 250);
		window.onAsset(0);
		window.onClass(100 * MS);
		assertTrue(window.isAssetDue(250 * MS));
		assertFalse(window.isClassDue(899 * MS));
		assertTrue(window.isClassDue(900 * MS));
	}

	@Test
	void nextDelayUsesTheEarlierOfTheTwoDeadlines() {
		DebounceWindow window = new DebounceWindow(800, 250);
		window.onClass(0);
		window.onAsset(100 * MS);
		assertEquals(150 * MS, window.nextDelayNanos(200 * MS));
		window.clearAsset();
		assertEquals(600 * MS, window.nextDelayNanos(200 * MS));
		window.clearClass();
		assertEquals(-1L, window.nextDelayNanos(200 * MS));
	}

	@Test
	void zeroWidthWindowIsDueImmediately() {
		DebounceWindow window = new DebounceWindow(0, 0);
		window.onClass(123);
		window.onAsset(123);
		assertTrue(window.isClassDue(123));
		assertTrue(window.isAssetDue(123));
		assertEquals(0L, window.nextDelayNanos(123));
	}

	@Test
	void markerDueIsStickyAcrossFollowingClassEvents() {
		DebounceWindow window = new DebounceWindow(800, 250);
		long t0 = 5 * MS;
		window.markClassDueNow(t0);
		assertTrue(window.isClassDue(t0));
		assertEquals(0L, window.nextDelayNanos(t0));

		// A late class event from the same build must not push the deadline back to now + window.
		window.onClass(t0 + 50 * MS);
		assertTrue(window.isClassDue(t0 + 50 * MS));
		assertEquals(0L, window.nextDelayNanos(t0 + 50 * MS));

		// Once the batch is taken, the normal trailing-edge window applies again.
		window.clearClass();
		window.onClass(t0 + 60 * MS);
		assertFalse(window.isClassDue(t0 + 60 * MS));
		assertTrue(window.isClassDue(t0 + 60 * MS + 800 * MS));
	}

	@Test
	void clearAllResetsBothStreams() {
		DebounceWindow window = new DebounceWindow(800, 250);
		window.onClass(0);
		window.onAsset(0);
		window.clearAll();
		assertFalse(window.hasPendingClass());
		assertFalse(window.hasPendingAsset());
		assertEquals(-1L, window.nextDelayNanos(0));
	}

	@Test
	void nanoTimeWrapAroundPreservesDueAndLatchedOrdering() {
		DebounceWindow window = new DebounceWindow(800, 250);
		long nearMax = Long.MAX_VALUE - 100 * MS;

		// Deadline wraps past Long.MAX_VALUE into negative signed longs.
		window.onClass(nearMax);
		window.onAsset(nearMax);
		assertFalse(window.isClassDue(Long.MAX_VALUE));
		assertFalse(window.isAssetDue(Long.MAX_VALUE));
		// At nearMax + 100ms, asset deadline (250ms) is 150ms away while class (800ms) is 700ms away.
		assertEquals(150 * MS, window.nextDelayNanos(nearMax + 100 * MS));

		long wrappedAssetDue = nearMax + 250 * MS;
		assertTrue(window.isAssetDue(wrappedAssetDue));
		assertFalse(window.isClassDue(wrappedAssetDue));

		long wrappedClassDue = nearMax + 800 * MS;
		assertTrue(window.isClassDue(wrappedClassDue));
		assertEquals(0L, window.nextDelayNanos(wrappedClassDue));

		// Sticky latched due must not move deadline forward across wrap-around.
		window.clearAll();
		long latchAt = Long.MAX_VALUE - 10 * MS;
		window.markClassDueNow(latchAt);
		long lateEventAfterWrap = latchAt + 50 * MS;
		window.onClass(lateEventAfterWrap);
		assertTrue(window.isClassDue(lateEventAfterWrap));
		assertTrue(window.isClassDue(latchAt));
		assertEquals(0L, window.nextDelayNanos(lateEventAfterWrap));
	}
}
