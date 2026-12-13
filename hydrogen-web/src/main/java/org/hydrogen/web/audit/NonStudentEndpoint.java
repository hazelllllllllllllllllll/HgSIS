package org.hydrogen.web.audit;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;
import org.springframework.core.annotation.AliasFor;

/**
 * Says a route under a student-data prefix, such as {@code /api/v1/status}, returns no student data and
 * so is not audited. The reason is required, and is what a reviewer reads to agree.
 *
 * <p>Write {@code @NonStudentEndpoint("Liveness only")} or {@code @NonStudentEndpoint(reason = ...)}.
 * An annotation on a method overrides one on its class.
 */
@Documented
@Retention(RetentionPolicy.RUNTIME)
@Target({ElementType.METHOD, ElementType.TYPE})
public @interface NonStudentEndpoint {

    /** Why this route has no student data. */
    @AliasFor("value")
    String reason() default "";

    /** Alias for {@link #reason()}. */
    @AliasFor("reason")
    String value() default "";
}
