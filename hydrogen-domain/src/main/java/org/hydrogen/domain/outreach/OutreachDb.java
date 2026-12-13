package org.hydrogen.domain.outreach;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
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

/**
 * Shared SQL Server parameter binding, Jackson 3 JSON helpers, and {@link ActorContextConnection} transaction
 * execution for family outreach services.
 */
final class OutreachDb {

    static final JsonMapper JSON = JsonMapper.builder().build();
    private static final TypeReference<List<String>> STRING_LIST = new TypeReference<>() {};
    private static final TypeReference<Map<String, Object>> OBJECT_MAP = new TypeReference<>() {};

    private OutreachDb() {}

    static Object nullable(Object value, int sqlType) {
        return value == null ? new SqlParameterValue(sqlType, null) : value;
    }

    static Object text(String value) {
        return nullable(value, Types.NVARCHAR);
    }

    static Object bigint(Long value) {
        return nullable(value, Types.BIGINT);
    }

    static Object date(LocalDate value) {
        return nullable(value == null ? null : java.sql.Date.valueOf(value), Types.DATE);
    }

    static Object time(LocalTime value) {
        return nullable(value == null ? null : java.sql.Time.valueOf(value), Types.TIME);
    }

    static Object timestamp(Instant value) {
        return nullable(value == null ? null : Timestamp.from(value), Types.TIMESTAMP);
    }

    static String clean(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    static List<String> parseStringList(String json) {
        if (json == null || json.isBlank()) {
            return List.of();
        }
        return JSON.readValue(json, STRING_LIST);
    }

    static Map<String, Object> parseObject(String json) {
        if (json == null || json.isBlank()) {
            return Map.of();
        }
        return JSON.readValue(json, OBJECT_MAP);
    }

    static String writeJson(Object value) {
        return JSON.writeValueAsString(value);
    }

    static String writeObject(Map<String, Object> value) {
        return JSON.writeValueAsString(value == null ? Map.of() : new LinkedHashMap<>(value));
    }

    /** Runs an INSERT on a trigger-enabled table and returns the generated BIGINT identity. */
    static long insertId(JdbcClient jdbc, String insertSql, Object... params) {
        return jdbc.sql(insertSql + "; SELECT CAST(SCOPE_IDENTITY() AS BIGINT)")
                .params(params)
                .query(Long.class)
                .single();
    }

    /**
     * Executes {@code work} inside a transaction bound to {@code actor} via {@link ActorContextConnection}
     * so all {@code record_changes} audit triggers record {@code sis_actor_user_id}.
     */
    static <T> T audited(DataSource ds, Long actor, Supplier<T> work) {
        if (!TransactionSynchronizationManager.isActualTransactionActive()) {
            return new TransactionTemplate(new DataSourceTransactionManager(ds))
                    .execute(status -> audited(ds, actor, work));
        }
        if (actor == null || actor <= 0) {
            return work.get();
        }
        try {
            return new ActorContextConnection(ds).callAs(actor, connection -> work.get());
        } catch (SQLException e) {
            throw new UncategorizedSQLException("Setting outreach audit actor", null, e);
        }
    }

    static String sha256HexPrefix(String input, int hexChars) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(input.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest).substring(0, hexChars);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }
}
