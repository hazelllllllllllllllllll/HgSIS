package org.hydrogen.domain.audit;

import java.sql.SQLException;
import java.sql.Types;
import java.util.Objects;
import javax.sql.DataSource;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.SqlParameterValue;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/**
 * Writes {@code dbo.access_log_entries}, the FERPA record of who asked for student data.
 *
 * <p>The caller picks the district by passing that district's {@link DataSource}; the repository
 * holds no tenant state. Each call is its own statement and commits on its own, so a row is never
 * lost to a transaction that rolls back around it.
 */
@Component
public class AccessLogRepository {

    /** {@code path NVARCHAR(2000)}; a longer path is cut rather than refused, so the request is still logged. */
    static final int MAX_PATH_LENGTH = 2000;

    public void record(DataSource ds, AccessLogEntry entry) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(entry, "entry");
        String path = entry.path().length() > MAX_PATH_LENGTH ? entry.path().substring(0, MAX_PATH_LENGTH) : entry.path();
        JdbcClient db = JdbcClient.create(ds);
        try {
            db.sql("INSERT INTO dbo.access_log_entries "
                            + "(user_id, district_slug, action, path, http_status, impersonated_by_user_id) "
                            + "VALUES (?, ?, ?, ?, ?, ?)")
                    .params(
                            new SqlParameterValue(Types.BIGINT, entry.userId()),
                            entry.districtSlug(),
                            entry.action(),
                            path,
                            new SqlParameterValue(Types.INTEGER, entry.httpStatus()),
                            new SqlParameterValue(Types.BIGINT, entry.impersonatedByUserId()))
                    .update();
        } catch (DataAccessException e) {
            if (!isMissingImpersonatedByColumn(e)) {
                throw e;
            }
            // Pre-V075 schema compatibility for isolated test databases.
            db.sql("INSERT INTO dbo.access_log_entries (user_id, district_slug, action, path, http_status) "
                            + "VALUES (?, ?, ?, ?, ?)")
                    .params(
                            new SqlParameterValue(Types.BIGINT, entry.userId()),
                            entry.districtSlug(),
                            entry.action(),
                            path,
                            new SqlParameterValue(Types.INTEGER, entry.httpStatus()))
                    .update();
        }
    }

    private static boolean isMissingImpersonatedByColumn(Throwable error) {
        for (Throwable current = error; current != null; current = current.getCause()) {
            if (current instanceof SQLException sqlEx && sqlEx.getErrorCode() == 207) {
                return true;
            }
            String message = current.getMessage();
            if (message != null && message.contains("impersonated_by_user_id")) {
                return true;
            }
        }
        return false;
    }
}
