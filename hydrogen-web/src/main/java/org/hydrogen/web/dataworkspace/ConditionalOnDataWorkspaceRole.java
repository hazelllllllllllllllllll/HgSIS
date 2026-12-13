package org.hydrogen.web.dataworkspace;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;
import org.springframework.context.annotation.Conditional;

/**
 * Registers the annotated Data Workspace web bean when {@code hydrogen.roles} includes
 * {@code web} or {@code reporting} (or {@code all}).
 */
@Documented
@Retention(RetentionPolicy.RUNTIME)
@Target({ElementType.TYPE, ElementType.METHOD})
@Conditional(DataWorkspaceRoleCondition.class)
public @interface ConditionalOnDataWorkspaceRole {}
