package org.hydrogen.web.audit;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;
import org.springframework.core.annotation.AliasFor;

/**
 * Marks a handler (or every handler of a controller) that serves student data. {@link AccessLogInterceptor}
 * writes one {@code access_log_entries} row for each request it handles, whatever the outcome.
 *
 * <p>Write {@code @AuditsStudentAccess("students.profile.view")} or {@code @AuditsStudentAccess(action = ...)}.
 * The action is 1-100 characters. An annotation on a method overrides one on its class.
 *
 * <p>Every route under a student-data prefix needs this or {@link NonStudentEndpoint}; the build fails
 * otherwise ({@link AccessLogRouteSweep}).
 */
@Documented
@Retention(RetentionPolicy.RUNTIME)
@Target({ElementType.METHOD, ElementType.TYPE})
public @interface AuditsStudentAccess {

    /** What was done, such as {@code students.profile.view}. */
    @AliasFor("value")
    String action() default "";

    /** Alias for {@link #action()}. */
    @AliasFor("action")
    String value() default "";
}
