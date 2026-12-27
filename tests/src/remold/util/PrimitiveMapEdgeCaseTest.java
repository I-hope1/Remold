package remold.util;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Regression tests for capacity boundary, small-table probing, and overflow guards in
 * {@link LongObjectMap} and {@link LongLongMap}.
 */
public class PrimitiveMapEdgeCaseTest {

	@Test
	@Timeout(value = 5, unit = TimeUnit.SECONDS)
	void longObjectMapSmallOrNonPositiveInitialCapacityNeverLoopsForever() {
		for (int initCap : new int[]{-5, 0, 1, 2}) {
			LongObjectMap<String> map = new LongObjectMap<>(initCap);
			assertTrue(map.capacity() >= 4, "capacity must leave empty slots for linear probing");
			map.put(1L, "one");
			assertEquals("one", map.get(1L));
			assertNull(map.get(2L));
			assertFalse(map.containsKey(2L));
			assertNull(map.remove(2L));

			for (long k = 2; k <= 20; k++) {
				map.put(k, "v" + k);
			}
			assertEquals(20, map.size());
			assertEquals("v20", map.get(20L));
		}
	}

	@Test
	@Timeout(value = 5, unit = TimeUnit.SECONDS)
	void longObjectMapTableSizeForCapsAtMaximumCapacityWithoutInfiniteLoop() throws Exception {
		Method tableSizeFor = LongObjectMap.class.getDeclaredMethod("tableSizeFor", int.class);
		tableSizeFor.setAccessible(true);

		int maxCap = 1 << 30;
		assertEquals(4, tableSizeFor.invoke(null, Integer.MIN_VALUE));
		assertEquals(4, tableSizeFor.invoke(null, 0));
		assertEquals(4, tableSizeFor.invoke(null, 1));
		assertEquals(16, tableSizeFor.invoke(null, 16));
		assertEquals(maxCap, tableSizeFor.invoke(null, maxCap));
		assertEquals(maxCap, tableSizeFor.invoke(null, maxCap + 1));
		assertEquals(maxCap, tableSizeFor.invoke(null, Integer.MAX_VALUE));
	}

	@Test
	void longObjectMapPutAllSelfIsNoOp() {
		LongObjectMap<String> map = new LongObjectMap<>(4);
		map.put(10L, "ten");
		map.put(20L, "twenty");
		int capBefore = map.capacity();

		map.putAll(map);

		assertEquals(capBefore, map.capacity());
		assertEquals(2, map.size());
		assertEquals("ten", map.get(10L));
		assertEquals("twenty", map.get(20L));
	}

	@Test
	void longLongMapRehashAtMaximumCapacityThrowsIllegalStateWithoutCorruptingFields() throws Exception {
		LongLongMap map = new LongLongMap(4);
		int maxCap = 1 << 30;

		Field capField = LongLongMap.class.getDeclaredField("capacity");
		Field thresholdField = LongLongMap.class.getDeclaredField("threshold");
		capField.setAccessible(true);
		thresholdField.setAccessible(true);

		// Simulate a map already at MAXIMUM_CAPACITY hitting its rehash threshold without
		// allocating a gigabyte backing array.
		capField.setInt(map, maxCap);
		thresholdField.setInt(map, 0);

		IllegalStateException ex = assertThrows(IllegalStateException.class, () -> map.put(1L, 42L));
		assertTrue(ex.getMessage().contains(Integer.toString(maxCap)));
		assertEquals(maxCap, capField.getInt(map), "failed rehash must not corrupt capacity to Integer.MIN_VALUE");
	}
}
