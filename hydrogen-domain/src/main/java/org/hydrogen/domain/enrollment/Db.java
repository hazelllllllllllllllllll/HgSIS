package org.hydrogen.domain.enrollment;

import java.sql.SQLException;
import java.sql.Types;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.function.Supplier;
import javax.sql.DataSource;
import org.hydrogen.db.audit.ActorContextConnection;
import org.springframework.jdbc.UncategorizedSQLException;
import org.springframework.jdbc.core.SqlParameterValue;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

/** Small helpers the enrollment services share. Nothing here knows a business rule. */
final class Db {

    static final JsonMapper JSON = JsonMapper.builder().build();
    private static final TypeReference<Map<String, Object>> OBJECT = new TypeReference<>() {};

    private Db() {}

    // ---- values ---------------------------------------------------------------------------------------

    /** A parameter that may be null: SQL Server needs to be told the type of a null. */
    static Object nullable(Object value, int sqlType) {
        return value == null ? new SqlParameterValue(sqlType, null) : value;
    }

    static Object text(String value) {
        return nullable(value, Types.NVARCHAR);
    }

    static Object date(java.time.LocalDate value) {
        return nullable(value == null ? null : java.sql.Date.valueOf(value), Types.DATE);
    }

    static Object integer(Integer value) {
        return nullable(value, Types.INTEGER);
    }

    static Object bigint(Long value) {
        return nullable(value, Types.BIGINT);
    }

    static Object bool(Boolean value) {
        return nullable(value, Types.BIT);
    }

    /** Trims; blank becomes null. */
    static String clean(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    /** Escapes {@code % _ [ \} so text typed by a person is matched literally by {@code LIKE ... ESCAPE '\'}. */
    static String likeLiteral(String value) {
        return value.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_").replace("[", "\\[");
    }

    // ---- json -----------------------------------------------------------------------------------------

    static Map<String, Object> parseObject(String json) {
        if (json == null || json.isBlank()) {
            return Map.of();
        }
        return JSON.readValue(json, OBJECT);
    }

    static String writeObject(Map<String, Object> value) {
        return JSON.writeValueAsString(value == null ? Map.of() : new LinkedHashMap<>(value));
    }

    // ---- statements -----------------------------------------------------------------------------------

    /** Runs an INSERT and returns the identity it made. Works on tables with triggers, which OUTPUT does not. */
    static long insertId(JdbcClient jdbc, String insertSql, Object... params) {
        return jdbc.sql(insertSql + "; SELECT CAST(SCOPE_IDENTITY() AS BIGINT)")
                .params(params)
                .query(Long.class)
                .single();
    }

    /**
     * Runs {@code work} with {@code actor} named as the audit actor on the connection it uses, so the audit
     * triggers record who made each write. With no actor (a system job) it runs {@code work} as it is.
     *
     * <p>The actor lives on one SQL Server connection, so the work must use that same connection: outside a
     * Spring transaction every statement could take a different one from the pool, and the actor would be
     * named on a connection that never writes. So when the caller has no transaction open, this opens one.
     */
    static <T> T audited(DataSource ds, Long actor, Supplier<T> work) {
        if (actor == null) {
            return work.get();
        }
        if (!TransactionSynchronizationManager.isActualTransactionActive()) {
            return new TransactionTemplate(new DataSourceTransactionManager(ds)).execute(status -> audited(ds, actor, work));
        }
        try {
            return new ActorContextConnection(ds).callAs(actor, connection -> work.get());
        } catch (SQLException e) {
            throw new UncategorizedSQLException("Setting the audit actor", null, e);
        }
    }

    // ---- failures -------------------------------------------------------------------------------------

    static final String BUSY = "Another change is being saved right now. Please try again in a moment.";

    /**
     * Turns a database failure a person could cause into a problem they can read, or returns null when it is
     * not one (a lost connection, a bug), which the caller must rethrow.
     */
    static Problem asProblem(Throwable failure) {
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            if (cause instanceof org.hydrogen.db.lock.AppLockService.LockNotAcquiredException) {
                return Problem.of("", BUSY);
            }
            if (cause instanceof SQLException sql) {
                switch (sql.getErrorCode()) {
                    case 51010:
                        return Problem.of("fte", "The student's open enrollments for this school year would add up to more than 1.00 FTE.");
                    case 51011:
                        return Problem.of("fte", "Nonpublic shared-time enrollments for this school year would add up to more than 0.75 FTE.");
                    case 1205:
                        return Problem.of("", BUSY);
                    case 2601, 2627:
                        return duplicate(String.valueOf(sql.getMessage()));
                    default:
                        break;
                }
            }
        }
        return null;
    }

    private static Problem duplicate(String message) {
        String m = message.toLowerCase(Locale.ROOT);
        if (m.contains("ux_enrollments_one_open_primary")) {
            return Problem.of("primary", "This student already has an open primary enrollment this school year.");
        }
        if (m.contains("ux_students_state_student_id")) {
            return Problem.of("stateStudentId", "Another student already has that state student ID.");
        }
        if (m.contains("uq_students_sis_id")) {
            return Problem.of("sisId", "Another student already has that student number.");
        }
        if (m.contains("ux_student_guardians_open")) {
            return Problem.of("guardianId", "That guardian is already linked to this student.");
        }
        if (m.contains("ux_household_members")) {
            return Problem.of("householdId", "That person is already in this household.");
        }
        if (m.contains("edlink_id")) {
            return Problem.of("", "That record was already imported.");
        }
        return Problem.of("", "That would duplicate a record that already exists.");
    }
}
