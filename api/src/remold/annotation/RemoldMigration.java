package remold.annotation;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Declares an explicit Custom Migration method for a class undergoing schema evolution
 * (see {@code docs/initfix/15-custom-migration-design.md}).
 *
 * <p>The annotated method must be {@code static}, non-{@code abstract}, non-{@code native},
 * and declare exact parameters {@code (OldStateSnapshot, MigrationContext)} returning
 * {@code MigrationResult}.</p>
 */
@Retention(RetentionPolicy.RUNTIME)
@Target(ElementType.METHOD)
public @interface RemoldMigration {

	/**
	 * Old-schema instance fields read by this migration, formatted as {@code "name:descriptor"}
	 * (for example {@code "level:I"}, {@code "rawTag:Ljava/lang/String;"}).
	 */
	String[] reads() default {};

	/**
	 * New-schema instance fields populated by this migration, formatted as {@code "name:descriptor"}
	 * (for example {@code "totalExperience:J"}, {@code "tagPrefix:Ljava/lang/String;"}).
	 */
	String[] writes();

	/** Optional exact canonical SHA-256 fingerprint of the source (old) schema. */
	String fromSchema() default "";

	/** Optional exact canonical SHA-256 fingerprint of the target (new) schema. */
	String toSchema() default "";

	/** Opt-in chunked streaming mode when instance count exceeds the strict pre-compute limit. */
	boolean chunked() default false;

	/** Total timeout budget in milliseconds for executing the migration batch. */
	long timeoutMs() default 5000L;

	/** Optimistic source re-verification retry budget per instance on concurrent mutation. */
	int maxRetries() default 2;
}
