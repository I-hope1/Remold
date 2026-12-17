package remold.annotation;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * T4 explicit escape hatch for {@code InitFix} ({@code docs/initfix/09-hotswapinit-design.md}).
 *
 * <p>When a newly added field's initializer cannot be sliced automatically (e.g. Kotlin {@code ?.}/{@code ?:},
 * branches, config lookups, {@code ThreadLocal}, or cross-class calls), annotate the field with
 * {@code @HotswapInit} and supply a static producer method in the same class named
 * {@code hotswapInit$<fieldName>}.</p>
 *
 * <h2>Supported Producer Signatures</h2>
 * <ul>
 *   <li>{@code static T hotswapInit$f()} — <b>evaluated once per hot-swap</b> into a static slot on the
 *       companion patch class (for both instance and static fields whose value does not depend on the instance).</li>
 *   <li>{@code static T hotswapInit$f(Host self)} — <b>evaluated once per live instance</b> (instance fields only).</li>
 * </ul>
 * <p>The producer may be {@code private} (invoked from a nestmate hidden patch class), must be {@code static},
 * must not be {@code abstract} or {@code native}, and must not read any target field of the same hot-swap round
 * (newly added, {@link RemoldReinit}, or pending ledger fields) directly or via intra-class calls.</p>
 *
 * <h2>Contract &amp; Caveats</h2>
 * <ul>
 *   <li><b>Replaces value source only</b>: does <em>not</em> expand candidate scope (already-existing fields are
 *       ignored unless also annotated with {@link RemoldReinit}) and does <em>not</em> resurrect T0 zero-equivalent
 *       fields ({@code = 0}, {@code = false}, {@code = null}, or uninitialized). Combine with
 *       {@link RemoldReinit} to overwrite existing values ({@code KIND_FORCE}) or bypass T0.</li>
 *   <li><b>Executed on the hot-swap thread</b>: reads of {@link ThreadLocal} observe the hot-swap thread's copy,
 *       not the thread that constructed the instance.</li>
 *   <li><b>Pre-existing instances only</b>: instances created after redefinition run the new constructor's
 *       initializer rather than the producer. Keep the producer's return value consistent with the field's
 *       initializer to avoid diverging instance populations.</li>
 *   <li><b>Avoid side effects</b>: the receiver-taking form is invoked once per surviving instance during the patch
 *       loop; producers should not mutate global state or perform network I/O.</li>
 *   <li><b>Runtime failures are not queued in {@code FieldLedger}</b>: exceptions thrown by the producer are caught
 *       and bounded by the per-field failure quota without re-running on unrelated future hot-swaps.</li>
 * </ul>
 */
@Documented
@Retention(RetentionPolicy.RUNTIME)
@Target(ElementType.FIELD)
public @interface HotswapInit {
}
