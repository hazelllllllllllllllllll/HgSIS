package org.hydrogen.domain.scheduling;

import java.sql.SQLException;
import java.sql.Types;
import java.time.LocalDate;
import java.time.LocalTime;
import java.util.Locale;
import java.util.function.Supplier;
import javax.sql.DataSource;
import org.hydrogen.db.audit.ActorContextConnection;
import org.hydrogen.db.lock.AppLockService;
import org.hydrogen.domain.enrollment.Problem;
import org.springframework.jdbc.UncategorizedSQLException;
import org.springframework.jdbc.core.SqlParameterValue;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

/** Package-internal JDBC helpers for scheduling domain services. */
final class SchedulingDb {

    static final String BUSY = "Another schedule change is being saved right now. Please try again in a moment.";

    private SchedulingDb() {}

    static Object nullable(Object value, int sqlType) {
        return value == null ? new SqlParameterValue(sqlType, null) : value;
    }

    static Object text(String value) {
        return nullable(value, Types.NVARCHAR);
    }

    static Object date(LocalDate value) {
        return nullable(value == null ? null : java.sql.Date.valueOf(value), Types.DATE);
    }

    static Object time(LocalTime value) {
        return nullable(value, Types.TIME);
    }

    static Object integer(Integer value) {
        return nullable(value, Types.INTEGER);
    }

    static Object bigint(Long value) {
        return nullable(value, Types.BIGINT);
    }

    static String clean(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    static String cleanUpper(String value) {
        String cleaned = clean(value);
        return cleaned == null ? null : cleaned.toUpperCase(Locale.ROOT);
    }

    static long insertId(JdbcClient jdbc, String insertSql, Object... params) {
        return jdbc.sql(insertSql + "; SELECT CAST(SCOPE_IDENTITY() AS BIGINT)")
                .params(params)
                .query(Long.class)
                .single();
    }

    static <T> T inTransaction(DataSource ds, Supplier<T> work) {
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            return work.get();
        }
        return new TransactionTemplate(new DataSourceTransactionManager(ds)).execute(status -> work.get());
    }

    static <T> T audited(DataSource ds, Long actor, Supplier<T> work) {
        if (actor == null) {
            return work.get();
        }
        if (!TransactionSynchronizationManager.isActualTransactionActive()) {
            return new TransactionTemplate(new DataSourceTransactionManager(ds))
                    .execute(status -> audited(ds, actor, work));
        }
        try {
            return new ActorContextConnection(ds).callAs(actor, connection -> work.get());
        } catch (SQLException e) {
            throw new UncategorizedSQLException("Setting the audit actor", null, e);
        }
    }

    static Problem asProblem(Throwable failure) {
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            if (cause instanceof AppLockService.LockNotAcquiredException) {
                return Problem.of("", BUSY);
            }
            if (cause instanceof SQLException sql) {
                switch (sql.getErrorCode()) {
                    case 1205, 1222 -> {
                        // 1205: chosen as deadlock victim; 1222: lock request timed out (SET LOCK_TIMEOUT)
                        return Problem.of("", BUSY);
                    }
                    case 2601, 2627 -> {
                        return duplicate(String.valueOf(sql.getMessage()));
                    }
                    default -> {
                        // fall through
                    }
                }
            }
        }
        return null;
    }

    private static Problem duplicate(String message) {
        String m = message.toLowerCase(Locale.ROOT);
        if (m.contains("ux_bell_schedules_name")) {
            return Problem.of("name", "A bell schedule with that name already exists for this school and year.");
        }
        if (m.contains("ux_bell_schedules_one_default")) {
            return Problem.of("isDefault", "This school already has an active default bell schedule for the year.");
        }
        if (m.contains("uq_bell_periods_code")) {
            return Problem.of("code", "Another period on this bell schedule already uses that code.");
        }
        if (m.contains("uq_rotation_days_school_date")) {
            return Problem.of("calendarDate", "A rotation calendar entry already exists for that school and date.");
        }
        if (m.contains("ux_courses_code")) {
            return Problem.of("courseCode", "A course with that course code already exists.");
        }
        if (m.contains("ux_section_teachers_active")) {
            return Problem.of("userId", "That teacher is already actively assigned to this section in that role.");
        }
        if (m.contains("ux_student_schedules_active")) {
            return Problem.of("sectionId", "This student is already actively enrolled in that section.");
        }
        return Problem.of("", "That would duplicate a record that already exists.");
    }
}
