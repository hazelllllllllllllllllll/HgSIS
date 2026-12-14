package org.hydrogen.domain.substitute;

import java.sql.SQLException;
import java.sql.Types;
import java.time.LocalDate;
import java.util.function.Function;
import javax.sql.DataSource;
import org.hydrogen.db.audit.ActorContextConnection;
import org.springframework.jdbc.UncategorizedSQLException;
import org.springframework.jdbc.core.SqlParameterValue;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** Package-private transaction, audit-actor and typed-null helpers shared by the substitute services. */
final class SubstituteDb {

    private SubstituteDb() {}

    /**
     * Runs {@code work} in one transaction. When {@code actor} is set the audit triggers record that user in
     * {@code dbo.record_changes}; a Day Pass has no user, so its writes are recorded with no actor.
     */
    static <T> T inTransaction(DataSource ds, Long actor, Function<JdbcClient, T> work) {
        return new TransactionTemplate(new DataSourceTransactionManager(ds)).execute(status -> {
            if (actor == null) {
                return work.apply(JdbcClient.create(ds));
            }
            try {
                return new ActorContextConnection(ds).callAs(actor, connection -> work.apply(JdbcClient.create(ds)));
            } catch (SQLException e) {
                throw new UncategorizedSQLException("Executing substitute operation", null, e);
            }
        });
    }

    static Object bigint(Long value) {
        return value == null ? new SqlParameterValue(Types.BIGINT, null) : value;
    }

    static Object text(String value) {
        return value == null ? new SqlParameterValue(Types.NVARCHAR, null) : value;
    }

    static Object date(LocalDate value) {
        return value == null ? new SqlParameterValue(Types.DATE, null) : java.sql.Date.valueOf(value);
    }

    static String clean(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }
}
