package org.hydrogen.core.role;

import java.util.Map;
import org.springframework.context.annotation.Condition;
import org.springframework.context.annotation.ConditionContext;
import org.springframework.core.type.AnnotatedTypeMetadata;

/** Matches when the role named by {@link ConditionalOnHydrogenRole} is enabled in {@code hydrogen.roles}. */
class HydrogenRoleCondition implements Condition {

    @Override
    public boolean matches(ConditionContext context, AnnotatedTypeMetadata metadata) {
        Map<String, Object> attributes =
                metadata.getAnnotationAttributes(ConditionalOnHydrogenRole.class.getName());
        if (attributes == null) {
            return true;
        }
        HydrogenRole required = (HydrogenRole) attributes.get("value");
        return HydrogenRoleProperties.from(context.getEnvironment()).isEnabled(required);
    }
}
