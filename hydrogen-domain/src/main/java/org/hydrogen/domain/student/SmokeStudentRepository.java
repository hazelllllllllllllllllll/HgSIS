package org.hydrogen.domain.student;

import java.util.Objects;
import java.util.Optional;
import javax.sql.DataSource;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/**
 * Reads one student of one district for the walking-skeleton student page.
 *
 * <p>The caller picks the district by passing that district's {@link DataSource}; the repository holds
 * no tenant state, so a student of another district cannot be returned.
 */
@Component
public class SmokeStudentRepository {

    private static final String FIND_BY_ID = """
            SELECT s.id, s.sis_id, s.uic, s.first_name, s.last_name, s.preferred_first_name, s.grade_level, s.status,
                   sc.name AS school_name,
                   (SELECT COUNT_BIG(*) FROM dbo.students p WHERE p.id <= s.id) AS position,
                   (SELECT COUNT_BIG(*) FROM dbo.students) AS total,
                   (SELECT MAX(p.id) FROM dbo.students p WHERE p.id < s.id) AS previous_id,
                   (SELECT MIN(n.id) FROM dbo.students n WHERE n.id > s.id) AS next_id
            FROM dbo.students s
            JOIN dbo.schools sc ON sc.id = s.school_id
            WHERE s.id = ?
            """;

    public Optional<SmokeStudent> findById(DataSource ds, long id) {
        Objects.requireNonNull(ds, "ds");
        return JdbcClient.create(ds)
                .sql(FIND_BY_ID)
                .param(id)
                .query((row, n) -> new SmokeStudent(
                        row.getLong("id"),
                        row.getString("sis_id"),
                        row.getString("uic"),
                        row.getString("first_name"),
                        row.getString("last_name"),
                        row.getString("preferred_first_name"),
                        row.getString("grade_level"),
                        row.getString("status"),
                        row.getString("school_name"),
                        row.getLong("position"),
                        row.getLong("total"),
                        nullableLong(row, "previous_id"),
                        nullableLong(row, "next_id")))
                .optional();
    }

    private static Long nullableLong(java.sql.ResultSet row, String column) throws java.sql.SQLException {
        long value = row.getLong(column);
        return row.wasNull() ? null : value;
    }
}
