package io.github.curton;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Marks a method or class as non-production code (demo / self-test / generated data).
 * JaCoCo (0.8.2+) automatically excludes methods and classes carrying an
 * annotation whose simple name is {@code Generated} from coverage reports, so
 * generated data and demos do not dilute the codec library's coverage numbers.
 */
@Documented
@Retention(RetentionPolicy.RUNTIME)
@Target({ElementType.METHOD, ElementType.TYPE})
public @interface Generated {
}
