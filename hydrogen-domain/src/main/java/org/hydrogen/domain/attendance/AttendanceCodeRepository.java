package org.hydrogen.domain.attendance;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import javax.sql.DataSource;
import org.springframework.jdbc.core.simple.JdbcClient;

/** Reads district attendance codes from {@code dbo.attendance_codes}. */
public class AttendanceCodeRepository {

    private static final String SELECT_BASE = """
            SELECT id, code, label, category, counts_as_present, counts_for_count_day,
                   is_default_present, requires_note, teacher_selectable, sort_order, active
            FROM dbo.attendance_codes
            """;

    public List<AttendanceCode> listActive(DataSource ds) {
        Objects.requireNonNull(ds, "ds");
        return JdbcClient.create(ds)
                .sql(SELECT_BASE + " WHERE active = 1 ORDER BY sort_order, id")
                .query(AttendanceCodeRepository::mapRow)
                .list();
    }

    public List<AttendanceCode> listTeacherSelectable(DataSource ds) {
        Objects.requireNonNull(ds, "ds");
        return JdbcClient.create(ds)
                .sql(SELECT_BASE + " WHERE active = 1 AND teacher_selectable = 1 ORDER BY sort_order, id")
                .query(AttendanceCodeRepository::mapRow)
                .list();
    }

    public Optional<AttendanceCode> findActiveByCode(DataSource ds, String code) {
        Objects.requireNonNull(ds, "ds");
        String normalized = normalizeCode(code);
        if (normalized == null) {
            return Optional.empty();
        }
        return JdbcClient.create(ds)
                .sql(SELECT_BASE + " WHERE active = 1 AND code = ?")
                .param(normalized)
                .query(AttendanceCodeRepository::mapRow)
                .optional();
    }

    public Optional<AttendanceCode> findDefaultPresent(DataSource ds) {
        Objects.requireNonNull(ds, "ds");
        return JdbcClient.create(ds)
                .sql(SELECT_BASE + " WHERE active = 1 AND is_default_present = 1 ORDER BY sort_order, id")
                .query(AttendanceCodeRepository::mapRow)
                .list()
                .stream()
                .findFirst();
    }

    Map<String, AttendanceCode> activeByCode(Connection connection) throws SQLException {
        Map<String, AttendanceCode> map = new LinkedHashMap<>();
        try (PreparedStatement ps = connection.prepareStatement(
                SELECT_BASE + " WHERE active = 1 ORDER BY sort_order, id");
                ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                AttendanceCode c = mapRow(rs, 0);
                map.put(c.code().toUpperCase(Locale.ROOT), c);
            }
        }
        return map;
    }

    List<AttendanceCode> activeList(Connection connection) throws SQLException {
        List<AttendanceCode> list = new ArrayList<>();
        try (PreparedStatement ps = connection.prepareStatement(
                SELECT_BASE + " WHERE active = 1 ORDER BY sort_order, id");
                ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                list.add(mapRow(rs, 0));
            }
        }
        return list;
    }

    static String normalizeCode(String raw) {
        String cleaned = AttendanceDb.clean(raw);
        return cleaned == null ? null : cleaned.toUpperCase(Locale.ROOT);
    }

    private static AttendanceCode mapRow(ResultSet rs, int rowNum) throws SQLException {
        return new AttendanceCode(
                rs.getLong("id"),
                rs.getString("code"),
                rs.getString("label"),
                rs.getString("category"),
                rs.getBoolean("counts_as_present"),
                rs.getBoolean("counts_for_count_day"),
                rs.getBoolean("is_default_present"),
                rs.getBoolean("requires_note"),
                rs.getBoolean("teacher_selectable"),
                rs.getInt("sort_order"),
                rs.getBoolean("active"));
    }
}
