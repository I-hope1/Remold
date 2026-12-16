package remold.migration;

/**
 * Pure business migration function mapping an immutable {@link OldStateSnapshot}
 * to a declarative {@link MigrationResult} write plan.
 */
@FunctionalInterface
public interface MigrationFunction {

	MigrationResult migrate(OldStateSnapshot oldState, MigrationContext context) throws Exception;
}
