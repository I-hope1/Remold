package remold.ref.migration;

import remold.migration.MigrationReport.Status;

import java.util.Objects;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Process-wide hot-swap circuit breaker for Custom Migration.
 *
 * <p>Trips permanently (until JVM restart) when a fatal JVM-level invariant breach is observed:
 * <ul>
 *   <li>{@link Status#FATAL_JVM_INTERNAL}: {@code java.lang.InternalError} ({@code JVMTI_ERROR_INTERNAL})
 *       during enhanced redefinition on known hazardous DCEVM rollback paths;</li>
 *   <li>{@link Status#FATAL_DICTIONARY_POISONED}: observed HotSpot {@code SystemDictionary} corruption
 *       where {@code Class.forName(name, false, loader)} resolves a class from an unrelated defining
 *       {@link ClassLoader}.</li>
 * </ul>
 * Once tripped, every subsequent Custom Migration execution — even on completely unrelated classes —
 * is rejected immediately with {@link Status#REJECTED_GLOBAL_CIRCUIT_OPEN} before invoking
 * {@code redefineClasses}.</p>
 */
public final class HotSwapCircuitBreaker {

	public static final class TripState {
		private final Status causeStatus;
		private final String reason;
		private final long trippedAtNanos;

		TripState(Status causeStatus, String reason, long trippedAtNanos) {
			this.causeStatus = causeStatus;
			this.reason = reason;
			this.trippedAtNanos = trippedAtNanos;
		}

		public Status causeStatus() { return causeStatus; }
		public String reason() { return reason; }
		public long trippedAtNanos() { return trippedAtNanos; }
	}

	private static final AtomicReference<TripState> TRIPPED = new AtomicReference<>();

	private HotSwapCircuitBreaker() { }

	public static boolean isTripped() {
		return TRIPPED.get() != null;
	}

	public static TripState state() {
		return TRIPPED.get();
	}

	/**
	 * Trips the global breaker if not already tripped; preserves the first root-cause trip record.
	 */
	public static TripState trip(Status causeStatus, String reason) {
		Objects.requireNonNull(causeStatus, "causeStatus");
		String msg = reason == null ? "" : reason;
		TripState candidate = new TripState(causeStatus, msg, System.nanoTime());
		if (TRIPPED.compareAndSet(null, candidate)) {
			return candidate;
		}
		return TRIPPED.get();
	}

	/**
	 * Test-only reset hook allowing isolated probes in a single JVM to verify breaker tripping
	 * without poisoning subsequent independent probe scenarios.
	 */
	public static void resetForTesting() {
		TRIPPED.set(null);
	}
}
