package remold;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class InstanceTrackerTest {

	private static final class EqualValue {
		final int id;

		EqualValue(int id) {
			this.id = id;
		}

		@Override
		public int hashCode() {
			return Integer.hashCode(id);
		}

		@Override
		public boolean equals(Object obj) {
			return obj instanceof EqualValue && ((EqualValue) obj).id == this.id;
		}
	}

	private static final class BrokenEquals {
		@Override
		public int hashCode() {
			throw new NullPointerException("hashCode must not be called by InstanceTracker");
		}

		@Override
		public boolean equals(Object obj) {
			throw new NullPointerException("equals must not be called by InstanceTracker");
		}
	}

	@Test
	void tracksDistinctEqualInstancesByIdentity() {
		EqualValue first = new EqualValue(42);
		EqualValue second = new EqualValue(42);

		InstanceTracker.register(first);
		InstanceTracker.register(second);
		InstanceTracker.register(first); // duplicate registration of same identity

		List<EqualValue> found = InstanceTracker.getInstances(EqualValue.class);
		int matches = 0;
		boolean sawFirst = false;
		boolean sawSecond = false;
		for (EqualValue v : found) {
			if (v == first) {
				sawFirst = true;
				matches++;
			} else if (v == second) {
				sawSecond = true;
				matches++;
			}
		}
		assertTrue(sawFirst && sawSecond, "both distinct equal instances must be tracked");
		assertEquals(2, matches, "duplicate registration of the same instance must be deduplicated");
	}

	@Test
	void doesNotInvokeEqualsOrHashCodeOnRegisterOrQuery() {
		BrokenEquals inst = new BrokenEquals();

		InstanceTracker.register(inst);
		List<BrokenEquals> found = InstanceTracker.getInstances(BrokenEquals.class);

		boolean present = false;
		for (BrokenEquals b : found) {
			if (b == inst) {
				present = true;
				break;
			}
		}
		assertTrue(present, "instance with throwing equals/hashCode must be tracked safely by identity");
	}

	@Test
	void nullClassReturnsEmptyList() {
		assertTrue(InstanceTracker.getInstances(null).isEmpty());
	}
}
