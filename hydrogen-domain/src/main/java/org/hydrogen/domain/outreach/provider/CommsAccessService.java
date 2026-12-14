package org.hydrogen.domain.outreach.provider;

import java.util.Objects;
import javax.sql.DataSource;
import org.hydrogen.domain.outreach.provider.CommsProviderModels.CommsAccessDeniedException;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Evaluates district communications permissions ({@code comms.view}, {@code comms.manage},
 * {@code comms.test_send}) against active {@code dbo.user_role_assignments} and {@code dbo.role_permissions}.
 *
 * <p>Intentionally independent of {@code roles.reach} so technical staff roles with {@code reach = 'none'}
 * (such as {@code it_technician}) can inspect delivery health and run test dispatches without holding
 * any student-record reach.
 */
public class CommsAccessService {

    public boolean hasViewAccess(DataSource ds, long userId) {
        return hasAnyPermission(ds, userId,
                CommsProviderModels.PERM_COMMS_VIEW,
                CommsProviderModels.PERM_COMMS_MANAGE);
    }

    public boolean hasManageAccess(DataSource ds, long userId) {
        return hasAnyPermission(ds, userId, CommsProviderModels.PERM_COMMS_MANAGE);
    }

    public boolean hasTestSendAccess(DataSource ds, long userId) {
        return hasAnyPermission(ds, userId,
                CommsProviderModels.PERM_COMMS_TEST_SEND,
                CommsProviderModels.PERM_COMMS_MANAGE);
    }

    public void requireViewAccess(DataSource ds, long userId) {
        if (!hasViewAccess(ds, userId)) {
            throw new CommsAccessDeniedException(
                    "You do not have permission to view district communications health.");
        }
    }

    public void requireManageAccess(DataSource ds, long userId) {
        if (!hasManageAccess(ds, userId)) {
            throw new CommsAccessDeniedException(
                    "You do not have permission to modify SMTP or Twilio provider settings.");
        }
    }

    public void requireTestSendAccess(DataSource ds, long userId) {
        if (!hasTestSendAccess(ds, userId)) {
            throw new CommsAccessDeniedException(
                    "You do not have permission to send communications test messages.");
        }
    }

    private boolean hasAnyPermission(DataSource ds, long userId, String... permissionKeys) {
        Objects.requireNonNull(ds, "ds");
        if (userId <= 0 || permissionKeys == null || permissionKeys.length == 0) {
            return false;
        }
        StringBuilder placeholders = new StringBuilder();
        for (int i = 0; i < permissionKeys.length; i++) {
            if (i > 0) {
                placeholders.append(", ");
            }
            placeholders.append("?");
        }
        Object[] params = new Object[permissionKeys.length + 1];
        params[0] = userId;
        System.arraycopy(permissionKeys, 0, params, 1, permissionKeys.length);

        Integer count = JdbcClient.create(ds)
                .sql("""
                        SELECT COUNT(*)
                        FROM dbo.user_role_assignments AS ura
                        JOIN dbo.users AS u ON u.id = ura.user_id
                        JOIN dbo.role_permissions AS rp ON rp.role_id = ura.role_id
                        WHERE ura.user_id = ?
                          AND ura.active = 1
                          AND (ura.ended_at IS NULL OR ura.ended_at > SYSUTCDATETIME())
                          AND u.status = N'active'
                          AND rp.permission_key IN (""" + placeholders + ")")
                .params(params)
                .query(Integer.class)
                .single();
        return count != null && count > 0;
    }
}
