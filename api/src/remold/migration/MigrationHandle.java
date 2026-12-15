package remold.migration;

/**
 * Handle returned by programmatic migration registration. Closing it unregisters the binding.
 */
public interface MigrationHandle extends AutoCloseable {

	boolean isActive();

	@Override
	void close();
}
