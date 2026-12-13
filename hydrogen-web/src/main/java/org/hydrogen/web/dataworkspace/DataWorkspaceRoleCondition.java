package org.hydrogen.web.dataworkspace;

import org.hydrogen.core.role.HydrogenRole;
import org.hydrogen.core.role.HydrogenRoleProperties;
import org.springframework.context.annotation.Condition;
import org.springframework.context.annotation.ConditionContext;
import org.springframework.core.type.AnnotatedTypeMetadata;

/**
 * Matches when {@code hydrogen.roles} enables either {@link HydrogenRole#WEB} or
 * {@link HydrogenRole#REPORTING}.
 *
 * <p>This allows a combined {@code web} node or a dedicated {@code roles=reporting} node to serve
 * {@code /data} while non-reporting nodes (such as {@code worker}, {@code voice}, or {@code hub})
 * cleanly exclude the Data Workspace web surface.
 */
public final class DataWorkspaceRoleCondition implements Condition {

    @Override
    public boolean matches(ConditionContext context, AnnotatedTypeMetadata metadata) {
        HydrogenRoleProperties roles = HydrogenRoleProperties.from(context.getEnvironment());
        return roles.isEnabled(HydrogenRole.WEB) || roles.isEnabled(HydrogenRole.REPORTING);
    }
}
