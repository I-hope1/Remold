package remold.annotation;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Marks a zero-argument {@code static} method evaluated once per Custom Migration round.
 *
 * <p>Its return value is exposed via {@code MigrationContext.sharedState()} to every
 * per-instance migration invocation in the same round, avoiding repeated I/O or table lookups.</p>
 */
@Retention(RetentionPolicy.RUNTIME)
@Target(ElementType.METHOD)
public @interface RemoldMigrationPrepare {
}
