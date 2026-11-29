package probe.victim;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/** Runtime-visible annotation so the fixture carries a {@code RuntimeVisibleAnnotations} attribute. */
@Retention(RetentionPolicy.RUNTIME)
@Target({ElementType.TYPE, ElementType.METHOD})
public @interface Marker {
	String name();

	int[] values() default {};
}
