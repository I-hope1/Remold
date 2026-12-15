package remold.migration;

/**
 * Read-only execution context passed to a {@link MigrationFunction}.
 *
 * <p>Exposes schema identity, progress metadata, remaining timeout budget, and optional
 * once-per-round shared state. Never exposes {@code Instrumentation} or re-entrant reload hooks.</p>
 */
public interface MigrationContext {

	String className();

	String fromSchema();

	String toSchema();

	int instanceIndex();

	int totalInstances();

	long remainingNanos();

	Object sharedState();
}
