package org.hydrogen.domain.audit;

import java.util.Objects;
import javax.sql.DataSource;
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
        JdbcClient.create(ds)
                .sql("INSERT INTO dbo.access_log_entries (user_id, district_slug, action, path, http_status) "
                        + "VALUES (?, ?, ?, ?, ?)")
                .params(entry.userId(), entry.districtSlug(), entry.action(), path, entry.httpStatus())
                .update();
    }
}
