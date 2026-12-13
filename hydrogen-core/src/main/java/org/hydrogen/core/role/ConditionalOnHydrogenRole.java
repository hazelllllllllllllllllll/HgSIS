package org.hydrogen.core.role;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;
import org.springframework.context.annotation.Conditional;

/**
 * Registers the annotated {@code @Component}, {@code @Configuration} or {@code @Bean} only when the
 * given role is enabled by {@code hydrogen.roles}.
 */
@Documented
@Retention(RetentionPolicy.RUNTIME)
@Target({ElementType.TYPE, ElementType.METHOD})
@Conditional(HydrogenRoleCondition.class)
public @interface ConditionalOnHydrogenRole {

    HydrogenRole value();
}
