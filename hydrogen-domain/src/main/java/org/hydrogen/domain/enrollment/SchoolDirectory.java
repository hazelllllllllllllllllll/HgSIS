package org.hydrogen.domain.enrollment;

import java.util.List;
import javax.sql.DataSource;
import org.springframework.jdbc.core.simple.JdbcClient;

/** The district's schools that can take enrollments, for the pickers on the enrollment forms. */
public final class SchoolDirectory {

    /** Active schools by name. */
    public List<SchoolOption> active(DataSource ds) {
        return JdbcClient.create(ds)
                .sql("SELECT id, name FROM dbo.schools WHERE active = 1 ORDER BY name, id")
                .query((row, n) -> new SchoolOption(row.getLong("id"), row.getString("name")))
                .list();
    }
}
