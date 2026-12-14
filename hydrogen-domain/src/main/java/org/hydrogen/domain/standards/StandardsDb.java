package org.hydrogen.domain.standards;

import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.Objects;
import javax.sql.DataSource;
import org.hydrogen.db.audit.ActorContextConnection;

/**
 * Small JDBC helpers shared by the standards and report card services: an audited transaction wrapper (the audit
 * triggers record the signed-in actor) plus positional parameter binding and generated-key reads.
 */
public final class StandardsDb {

    private StandardsDb() {}

    /** Work that runs on one audited connection inside a single transaction. */
    @FunctionalInterface
    public interface TxWork<T> {
        T run(Connection connection) throws SQLException;
    }

    /** Runs {@code work} as {@code actor} in one transaction; rolls back and rethrows on failure. */
    public static <T> T inTx(DataSource ds, long actor, TxWork<T> work) {
        Objects.requireNonNull(ds, "ds");
        try {
            return new ActorContextConnection(ds).callAs(actor, conn -> {
                boolean priorAuto = conn.getAutoCommit();
                if (!priorAuto) {
                    return work.run(conn);
                }
                conn.setAutoCommit(false);
                try {
                    T result = work.run(conn);
                    conn.commit();
                    return result;
                } catch (SQLException | RuntimeException e) {
                    conn.rollback();
                    throw e;
                } finally {
                    conn.setAutoCommit(true);
                }
            });
        } catch (SQLException e) {
            throw new IllegalStateException("Database operation failed: " + e.getMessage(), e);
        }
    }

    /** Executes an INSERT and returns the new identity value. */
    public static long insertId(Connection c, String insertSql, Object... params) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(insertSql + "; SELECT CAST(SCOPE_IDENTITY() AS BIGINT);")) {
            bind(ps, params);
            boolean hasResult = ps.execute();
            while (!hasResult && ps.getUpdateCount() != -1) {
                hasResult = ps.getMoreResults();
            }
            try (ResultSet rs = ps.getResultSet()) {
                if (rs == null || !rs.next()) {
                    throw new SQLException("Insert did not return an identity value.");
                }
                return rs.getLong(1);
            }
        }
    }

    /** Executes an UPDATE/DELETE/INSERT and returns the affected row count. */
    public static int update(Connection c, String sql, Object... params) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            bind(ps, params);
            return ps.executeUpdate();
        }
    }

    /** Binds positional parameters, converting java.time values to JDBC types. */
    public static void bind(PreparedStatement ps, Object... params) throws SQLException {
        for (int i = 0; i < params.length; i++) {
            Object v = params[i];
            int idx = i + 1;
            if (v == null) {
                ps.setNull(idx, Types.NVARCHAR);
            } else if (v instanceof LocalDate d) {
                ps.setDate(idx, java.sql.Date.valueOf(d));
            } else if (v instanceof LocalDateTime t) {
                ps.setTimestamp(idx, Timestamp.valueOf(t));
            } else if (v instanceof BigDecimal b) {
                ps.setBigDecimal(idx, b);
            } else if (v instanceof Boolean b) {
                ps.setBoolean(idx, b);
            } else if (v instanceof Long l) {
                ps.setLong(idx, l);
            } else if (v instanceof Integer n) {
                ps.setInt(idx, n);
            } else if (v instanceof byte[] bytes) {
                ps.setBytes(idx, bytes);
            } else {
                ps.setString(idx, v.toString());
            }
        }
    }

    /** True when {@code failure} (or a cause) is a SQL Server unique-key violation (2601 / 2627). */
    public static boolean isUniqueViolation(Throwable failure) {
        for (Throwable t = failure; t != null; t = t.getCause()) {
            if (t instanceof SQLException e && (e.getErrorCode() == 2601 || e.getErrorCode() == 2627)) {
                return true;
            }
        }
        return false;
    }

    /** Trims to {@code max} characters; blank becomes {@code null}. */
    public static String clean(String raw, int max) {
        if (raw == null) {
            return null;
        }
        String s = raw.strip();
        if (s.isEmpty()) {
            return null;
        }
        return s.length() > max ? s.substring(0, max) : s;
    }

    /** Requires a non-blank value trimmed to {@code max}. */
    public static String require(String raw, String field, int max) {
        String s = clean(raw, max);
        if (s == null) {
            throw new IllegalArgumentException(field + " is required.");
        }
        return s;
    }

    public static LocalDate localDate(ResultSet rs, String col) throws SQLException {
        java.sql.Date d = rs.getDate(col);
        return d == null ? null : d.toLocalDate();
    }

    public static LocalDateTime localDateTime(ResultSet rs, String col) throws SQLException {
        Timestamp t = rs.getTimestamp(col);
        return t == null ? null : t.toLocalDateTime();
    }
}
