package org.hydrogen.domain.customfields;

import java.math.BigDecimal;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.Supplier;
import java.util.regex.Pattern;
import javax.sql.DataSource;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.audit.ActorContextConnection;
import org.hydrogen.db.query.SisQueryResult;
import org.hydrogen.db.query.SisQueryRunner;
import org.hydrogen.domain.roles.Access;
import org.hydrogen.domain.roles.RoleService;
import org.hydrogen.reporting.tsql.TsqlAllowlistValidator;
import org.hydrogen.reporting.tsql.ValidationPolicy;
import org.hydrogen.reporting.tsql.ValidationResult;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.UncategorizedSQLException;
import org.springframework.jdbc.core.SqlParameterValue;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

/**
 * Zero-DDL custom field definition administration ({@code dbo.custom_field_definitions}), Jackson 3
 * read/write over {@code custom_fields_json}, and scoped {@code JSON_VALUE}/{@code OPENJSON} reporting
 * queries over {@code reporting.student_custom_fields_v}.
 */
@Component
public class CustomFieldService {

    public static final String DATA_QUERY_PERMISSION = "data.query";
    public static final Pattern FIELD_KEY_PATTERN = Pattern.compile("^[a-z0-9_]{1,64}$");
    public static final int MAX_TEXT_VALUE_LENGTH = 2_000;
    /** The longest a NUMBER value may be written, as text, digits and sign and point included. */
    public static final int MAX_NUMBER_LENGTH = 32;
    public static final int MAX_SELECT_OPTIONS = 100;
    public static final int MAX_SELECT_OPTION_LENGTH = 100;
    public static final Duration QUERY_TIMEOUT = Duration.ofSeconds(15);

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final TypeReference<List<String>> STRING_LIST = new TypeReference<>() {};
    private static final TypeReference<Map<String, Object>> MAP_TYPE = new TypeReference<>() {};

    private final RoleService roles;
    private final SisQueryRunner queryRunner;
    private final TsqlAllowlistValidator validator = new TsqlAllowlistValidator();

    @Autowired
    public CustomFieldService(RoleService roles) {
        this(roles, new SisQueryRunner());
    }

    CustomFieldService(RoleService roles, SisQueryRunner queryRunner) {
        this.roles = Objects.requireNonNull(roles, "roles");
        this.queryRunner = Objects.requireNonNull(queryRunner, "queryRunner");
    }

    public record CreateCustomFieldRequest(
            CustomFieldEntityType entityType,
            String fieldKey,
            String label,
            CustomFieldDataType fieldType,
            List<String> options,
            boolean required,
            boolean searchable,
            int sortOrder) {}

    public record UpdateCustomFieldRequest(
            String label,
            List<String> options,
            boolean required,
            boolean searchable,
            int sortOrder) {}

    public boolean isDistrictAdmin(DataSource ds, long userId) {
        Objects.requireNonNull(ds, "ds");
        return roles.accessOf(ds, userId).isDistrictAdmin();
    }

    // ---- Admin CRUD for dbo.custom_field_definitions ----------------------------------------------------

    public CustomFieldDefinition createDefinition(
            DataSource ds, long actorUserId, CreateCustomFieldRequest request) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(request, "request");
        requireDistrictAdmin(ds, actorUserId);

        if (request.entityType() == null) {
            throw new CustomFieldException(CustomFieldException.Kind.INVALID, "Entity type is required.");
        }
        if (request.fieldType() == null) {
            throw new CustomFieldException(CustomFieldException.Kind.INVALID, "Field type is required.");
        }

        String fieldKey = validateFieldKey(request.fieldKey());
        String label = validateLabel(request.label());
        String optionsJson = normalizeOptionsJson(request.fieldType(), request.options());

        JdbcClient jdbc = JdbcClient.create(ds);
        try {
            // Inside the audit actor context, so the audit trigger names who defined the field.
            long id = audited(ds, actorUserId, () -> jdbc.sql("""
                            INSERT INTO dbo.custom_field_definitions
                                (entity_type, field_key, label, field_type, options_json,
                                 required, searchable, sort_order, active)
                            VALUES (?, ?, ?, ?, ?, ?, ?, ?, 1);
                            SELECT CAST(SCOPE_IDENTITY() AS BIGINT)""")
                    .params(
                            request.entityType().dbValue(),
                            fieldKey,
                            label,
                            request.fieldType().dbValue(),
                            optionsJson == null ? new SqlParameterValue(Types.NVARCHAR, null) : optionsJson,
                            request.required() ? 1 : 0,
                            request.searchable() ? 1 : 0,
                            request.sortOrder())
                    .query(Long.class)
                    .single());
            return getDefinition(ds, id);
        } catch (DuplicateKeyException e) {
            throw new CustomFieldException(
                    CustomFieldException.Kind.DUPLICATE,
                    "A custom field with key '" + fieldKey + "' already exists for "
                            + request.entityType().dbValue() + ".",
                    e);
        }
    }

    public CustomFieldDefinition updateDefinition(
            DataSource ds, long actorUserId, long definitionId, UpdateCustomFieldRequest request) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(request, "request");
        requireDistrictAdmin(ds, actorUserId);

        CustomFieldDefinition existing = getDefinition(ds, definitionId);
        String label = validateLabel(request.label());
        String optionsJson = normalizeOptionsJson(existing.fieldType(), request.options());

        audited(ds, actorUserId, () -> JdbcClient.create(ds)
                .sql("""
                        UPDATE dbo.custom_field_definitions
                        SET label = ?,
                            options_json = ?,
                            required = ?,
                            searchable = ?,
                            sort_order = ?,
                            updated_at = SYSUTCDATETIME()
                        WHERE id = ?""")
                .params(
                        label,
                        optionsJson == null ? new SqlParameterValue(Types.NVARCHAR, null) : optionsJson,
                        request.required() ? 1 : 0,
                        request.searchable() ? 1 : 0,
                        request.sortOrder(),
                        definitionId)
                .update());

        return getDefinition(ds, definitionId);
    }

    public CustomFieldDefinition deactivateDefinition(DataSource ds, long actorUserId, long definitionId) {
        Objects.requireNonNull(ds, "ds");
        requireDistrictAdmin(ds, actorUserId);
        getDefinition(ds, definitionId);

        audited(ds, actorUserId, () -> JdbcClient.create(ds)
                .sql("""
                        UPDATE dbo.custom_field_definitions
                        SET active = 0,
                            updated_at = SYSUTCDATETIME()
                        WHERE id = ?""")
                .param(definitionId)
                .update());

        return getDefinition(ds, definitionId);
    }

    public CustomFieldDefinition getDefinition(DataSource ds, long definitionId) {
        Objects.requireNonNull(ds, "ds");
        return JdbcClient.create(ds)
                .sql("""
                        SELECT id, entity_type, field_key, label, field_type, options_json,
                               required, searchable, sort_order, active, created_at, updated_at
                        FROM dbo.custom_field_definitions
                        WHERE id = ?""")
                .param(definitionId)
                .query(CustomFieldService::mapDefinition)
                .optional()
                .orElseThrow(() -> new CustomFieldException(
                        CustomFieldException.Kind.NOT_FOUND, "Custom field definition not found."));
    }

    public List<CustomFieldDefinition> listDefinitions(
            DataSource ds, CustomFieldEntityType entityTypeFilter, boolean activeOnly) {
        Objects.requireNonNull(ds, "ds");
        StringBuilder sql = new StringBuilder("""
                SELECT id, entity_type, field_key, label, field_type, options_json,
                       required, searchable, sort_order, active, created_at, updated_at
                FROM dbo.custom_field_definitions
                WHERE entity_type IN (N'student', N'enrollment', N'section')""");
        List<Object> params = new ArrayList<>();
        if (entityTypeFilter != null) {
            sql.append(" AND entity_type = ?");
            params.add(entityTypeFilter.dbValue());
        }
        if (activeOnly) {
            sql.append(" AND active = 1");
        }
        sql.append(" ORDER BY entity_type ASC, sort_order ASC, field_key ASC");
        return JdbcClient.create(ds)
                .sql(sql.toString())
                .params(params)
                .query(CustomFieldService::mapDefinition)
                .list();
    }

    // ---- Jackson 3 read/write on custom_fields_json -----------------------------------------------------

    /**
     * Validates {@code incomingValues} against active {@link CustomFieldDefinition}s for {@code entityType}
     * and writes the merged JSON object into {@code custom_fields_json} with zero DDL.
     */
    public Map<String, Object> writeEntityValues(
            DataSource ds,
            Long actorUserId,
            CustomFieldEntityType entityType,
            long entityId,
            Map<String, Object> incomingValues) {
        Objects.requireNonNull(ds, "ds");
        // Every write is attributed: an unattributed change to a student's record is never accepted.
        Objects.requireNonNull(actorUserId, "actorUserId");
        Objects.requireNonNull(entityType, "entityType");
        Objects.requireNonNull(incomingValues, "incomingValues");

        return audited(ds, actorUserId, () -> {
            JdbcClient jdbc = JdbcClient.create(ds);
            List<CustomFieldDefinition> activeDefs = listDefinitions(ds, entityType, true);
            Map<String, CustomFieldDefinition> defsByKey = new LinkedHashMap<>();
            for (CustomFieldDefinition def : activeDefs) {
                defsByKey.put(def.fieldKey(), def);
            }

            // Validate every incoming key against active definitions.
            Map<String, Object> coercedUpdates = new LinkedHashMap<>();
            for (Map.Entry<String, Object> entry : incomingValues.entrySet()) {
                String key = entry.getKey();
                CustomFieldDefinition def = key == null ? null : defsByKey.get(key);
                if (def == null) {
                    throw new CustomFieldException(
                            CustomFieldException.Kind.INVALID,
                            "Unknown or inactive custom field '" + key + "' for " + entityType.dbValue() + ".");
                }
                coercedUpdates.put(key, coerceValue(def, entry.getValue()));
            }

            // Lock and read existing row JSON so retired keys or untouched fields are preserved safely.
            Optional<String> existingJsonOpt = jdbc.sql(
                            "SELECT COALESCE(custom_fields_json, N'{}') FROM "
                                    + entityType.tableName()
                                    + " WITH (UPDLOCK, ROWLOCK) WHERE id = ?")
                    .param(entityId)
                    .query(String.class)
                    .optional();
            if (existingJsonOpt.isEmpty()) {
                throw new CustomFieldException(
                        CustomFieldException.Kind.NOT_FOUND,
                        entityType.label() + " " + entityId + " was not found.");
            }

            Map<String, Object> merged = new LinkedHashMap<>(parseJsonObject(existingJsonOpt.get()));
            for (Map.Entry<String, Object> entry : coercedUpdates.entrySet()) {
                if (entry.getValue() == null) {
                    merged.remove(entry.getKey());
                } else {
                    merged.put(entry.getKey(), entry.getValue());
                }
            }

            // Verify all active required fields are populated after merge.
            for (CustomFieldDefinition def : activeDefs) {
                if (def.required() && !merged.containsKey(def.fieldKey())) {
                    throw new CustomFieldException(
                            CustomFieldException.Kind.INVALID,
                            "Custom field '" + def.label() + "' (" + def.fieldKey() + ") is required.");
                }
            }

            String serialized = merged.isEmpty() ? null : JSON.writeValueAsString(merged);
            jdbc.sql("UPDATE " + entityType.tableName()
                            + " SET custom_fields_json = ?, updated_at = SYSUTCDATETIME() WHERE id = ?")
                    .params(
                            serialized == null ? new SqlParameterValue(Types.NVARCHAR, null) : serialized,
                            entityId)
                    .update();

            return filterActiveValues(defsByKey, merged);
        });
    }

    /**
     * Reads active custom field values from {@code custom_fields_json} on {@code entityType} {@code entityId}.
     */
    public Map<String, Object> readEntityValues(
            DataSource ds, CustomFieldEntityType entityType, long entityId) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(entityType, "entityType");

        Optional<String> jsonOpt = JdbcClient.create(ds)
                .sql("SELECT COALESCE(custom_fields_json, N'{}') FROM " + entityType.tableName() + " WHERE id = ?")
                .param(entityId)
                .query(String.class)
                .optional();
        if (jsonOpt.isEmpty()) {
            throw new CustomFieldException(
                    CustomFieldException.Kind.NOT_FOUND,
                    entityType.label() + " " + entityId + " was not found.");
        }

        List<CustomFieldDefinition> activeDefs = listDefinitions(ds, entityType, true);
        Map<String, CustomFieldDefinition> defsByKey = new LinkedHashMap<>();
        for (CustomFieldDefinition def : activeDefs) {
            defsByKey.put(def.fieldKey(), def);
        }
        return filterActiveValues(defsByKey, parseJsonObject(jsonOpt.get()));
    }

    // ---- Scoped JSON_VALUE / OPENJSON reporting view query ----------------------------------------------

    /**
     * Queries {@code reporting.student_custom_fields_v} as {@code sis_query} scoped to {@code userId},
     * optionally filtering to one validated {@code fieldKey}.
     */
    public List<StudentCustomFieldRow> queryStudentCustomFields(
            TenantDescriptor tenant, DataSource ds, long userId, String optionalFieldKey) {
        Objects.requireNonNull(tenant, "tenant");
        Objects.requireNonNull(ds, "ds");
        Access access = roles.accessOf(ds, userId);
        boolean mayQuery = access.grants().stream().anyMatch(g -> g.permissions().contains(DATA_QUERY_PERMISSION));
        if (!mayQuery) {
            throw new CustomFieldException(
                    CustomFieldException.Kind.FORBIDDEN,
                    "Your role does not hold permission to query student custom fields (" + DATA_QUERY_PERMISSION + ").");
        }

        String sql;
        if (optionalFieldKey != null && !optionalFieldKey.isBlank()) {
            String validKey = validateFieldKey(optionalFieldKey);
            sql = "SELECT student_id, sis_id, school_id, school_name, field_key, field_label, field_type, field_value "
                    + "FROM reporting.student_custom_fields_v "
                    + "WHERE field_key = N'" + validKey + "' "
                    + "ORDER BY sis_id ASC, field_key ASC";
        } else {
            sql = "SELECT student_id, sis_id, school_id, school_name, field_key, field_label, field_type, field_value "
                    + "FROM reporting.student_custom_fields_v "
                    + "ORDER BY sis_id ASC, field_key ASC";
        }

        ValidationResult validated = validator.validate(sql, ValidationPolicy.DEFAULT);
        if (!validated.valid()) {
            throw new IllegalStateException("Internal custom field view query failed validation: " + validated.reason());
        }

        SisQueryResult qr = queryRunner.queryAsUser(tenant, userId, validated.sql(), QUERY_TIMEOUT);
        List<StudentCustomFieldRow> out = new ArrayList<>(qr.rows().size());
        for (Map<String, Object> row : qr.rows()) {
            out.add(new StudentCustomFieldRow(
                    ((Number) row.get("student_id")).longValue(),
                    Objects.toString(row.get("sis_id"), ""),
                    ((Number) row.get("school_id")).longValue(),
                    Objects.toString(row.get("school_name"), ""),
                    Objects.toString(row.get("field_key"), ""),
                    Objects.toString(row.get("field_label"), ""),
                    Objects.toString(row.get("field_type"), ""),
                    row.get("field_value") == null ? null : row.get("field_value").toString()));
        }
        return List.copyOf(out);
    }

    // ---- Validation & coercion helpers ------------------------------------------------------------------

    public static String validateFieldKey(String rawKey) {
        if (rawKey == null || rawKey.isBlank()) {
            throw new CustomFieldException(CustomFieldException.Kind.INVALID, "Field key is required.");
        }
        String key = rawKey.trim();
        if (!FIELD_KEY_PATTERN.matcher(key).matches()) {
            throw new CustomFieldException(
                    CustomFieldException.Kind.INVALID,
                    "Field key '" + key
                            + "' must be 1 to 64 lowercase letters, digits, or underscores ([a-z0-9_]+).");
        }
        return key;
    }

    private static String validateLabel(String rawLabel) {
        if (rawLabel == null || rawLabel.isBlank()) {
            throw new CustomFieldException(CustomFieldException.Kind.INVALID, "Field label is required.");
        }
        String trimmed = rawLabel.trim();
        if (trimmed.length() > 120) {
            throw new CustomFieldException(
                    CustomFieldException.Kind.INVALID, "Field label cannot exceed 120 characters.");
        }
        return trimmed;
    }

    private static String normalizeOptionsJson(CustomFieldDataType fieldType, List<String> options) {
        if (fieldType != CustomFieldDataType.SELECT) {
            if (options != null && !options.isEmpty()) {
                boolean anyNonBlank = options.stream().anyMatch(o -> o != null && !o.isBlank());
                if (anyNonBlank) {
                    throw new CustomFieldException(
                            CustomFieldException.Kind.INVALID,
                            "Options may only be specified for 'select' custom fields.");
                }
            }
            return null;
        }
        if (options == null || options.isEmpty()) {
            throw new CustomFieldException(
                    CustomFieldException.Kind.INVALID,
                    "Select custom fields require at least one allowed option.");
        }
        if (options.size() > MAX_SELECT_OPTIONS * 2) {
            // Bound the work before trimming and de-duplicating a hostile list.
            throw new CustomFieldException(
                    CustomFieldException.Kind.INVALID,
                    "A select custom field can have at most " + MAX_SELECT_OPTIONS + " options.");
        }
        Set<String> unique = new LinkedHashSet<>();
        for (String opt : options) {
            if (opt != null && !opt.isBlank()) {
                String trimmed = opt.trim();
                if (trimmed.length() > MAX_SELECT_OPTION_LENGTH) {
                    throw new CustomFieldException(
                            CustomFieldException.Kind.INVALID,
                            "A select option cannot exceed " + MAX_SELECT_OPTION_LENGTH + " characters.");
                }
                unique.add(trimmed);
            }
        }
        if (unique.size() > MAX_SELECT_OPTIONS) {
            throw new CustomFieldException(
                    CustomFieldException.Kind.INVALID,
                    "A select custom field can have at most " + MAX_SELECT_OPTIONS + " options.");
        }
        if (unique.isEmpty()) {
            throw new CustomFieldException(
                    CustomFieldException.Kind.INVALID,
                    "Select custom fields require at least one non-blank option.");
        }
        return JSON.writeValueAsString(List.copyOf(unique));
    }

    private static Object coerceValue(CustomFieldDefinition def, Object rawValue) {
        if (rawValue == null) {
            return null;
        }
        if (rawValue instanceof String s && s.trim().isEmpty()) {
            return null;
        }
        return switch (def.fieldType()) {
            case TEXT -> {
                String text = rawValue.toString().trim();
                if (text.length() > MAX_TEXT_VALUE_LENGTH) {
                    throw new CustomFieldException(
                            CustomFieldException.Kind.INVALID,
                            "Value for '" + def.label() + "' exceeds " + MAX_TEXT_VALUE_LENGTH + " characters.");
                }
                yield text;
            }
            case NUMBER -> coerceExactDecimal(def, rawValue);
            case DATE -> coerceIsoDate(def, rawValue);
            case BOOLEAN -> coerceBoolean(def, rawValue);
            case SELECT -> {
                String chosen = rawValue.toString().trim();
                if (!def.options().contains(chosen)) {
                    throw new CustomFieldException(
                            CustomFieldException.Kind.INVALID,
                            "Value '" + chosen + "' is not an allowed option for '" + def.label() + "'.");
                }
                yield chosen;
            }
        };
    }

    private static BigDecimal coerceExactDecimal(CustomFieldDefinition def, Object rawValue) {
        if (rawValue instanceof Double d && (d.isNaN() || d.isInfinite())) {
            throw new CustomFieldException(
                    CustomFieldException.Kind.INVALID, "Value for '" + def.label() + "' must be a finite number.");
        }
        if (rawValue instanceof Float f && (f.isNaN() || f.isInfinite())) {
            throw new CustomFieldException(
                    CustomFieldException.Kind.INVALID, "Value for '" + def.label() + "' must be a finite number.");
        }
        BigDecimal value;
        if (rawValue instanceof BigDecimal bd) {
            value = bd;
        } else if (rawValue instanceof Integer || rawValue instanceof Long || rawValue instanceof Short) {
            value = BigDecimal.valueOf(((Number) rawValue).longValue());
        } else {
            String text = rawValue.toString().trim();
            // Cap the text BEFORE parsing: a long digit string is parsed in full.
            if (text.length() > MAX_NUMBER_LENGTH) {
                throw tooLongNumber(def);
            }
            try {
                value = new BigDecimal(text);
            } catch (NumberFormatException e) {
                throw new CustomFieldException(
                        CustomFieldException.Kind.INVALID,
                        "Value for '" + def.label() + "' must be a valid number.",
                        e);
            }
        }
        // 1E+999999 is a short string but a million-character plain number, so bound precision and scale
        // before ever rendering it, then bound the plain text that will be stored.
        if (value.precision() > MAX_NUMBER_LENGTH
                || Math.abs((long) value.scale()) > MAX_NUMBER_LENGTH
                || value.stripTrailingZeros().toPlainString().length() > MAX_NUMBER_LENGTH) {
            throw tooLongNumber(def);
        }
        return value;
    }

    private static CustomFieldException tooLongNumber(CustomFieldDefinition def) {
        return new CustomFieldException(
                CustomFieldException.Kind.INVALID,
                "Value for '" + def.label() + "' cannot be longer than " + MAX_NUMBER_LENGTH + " characters.");
    }

    private static String coerceIsoDate(CustomFieldDefinition def, Object rawValue) {
        if (rawValue instanceof LocalDate ld) {
            return ld.toString();
        }
        try {
            return LocalDate.parse(rawValue.toString().trim()).toString();
        } catch (DateTimeParseException e) {
            throw new CustomFieldException(
                    CustomFieldException.Kind.INVALID,
                    "Value for '" + def.label() + "' must be an ISO date (YYYY-MM-DD).",
                    e);
        }
    }

    private static Boolean coerceBoolean(CustomFieldDefinition def, Object rawValue) {
        if (rawValue instanceof Boolean b) {
            return b;
        }
        String normalized = rawValue.toString().trim().toLowerCase(Locale.ROOT);
        if ("true".equals(normalized)) {
            return Boolean.TRUE;
        }
        if ("false".equals(normalized)) {
            return Boolean.FALSE;
        }
        throw new CustomFieldException(
                CustomFieldException.Kind.INVALID,
                "Value for '" + def.label() + "' must be true or false.");
    }

    private static Map<String, Object> parseJsonObject(String json) {
        if (json == null || json.isBlank()) {
            return Map.of();
        }
        Map<String, Object> parsed = JSON.readValue(json, MAP_TYPE);
        return parsed == null ? Map.of() : parsed;
    }

    private static Map<String, Object> filterActiveValues(
            Map<String, CustomFieldDefinition> activeDefs, Map<String, Object> raw) {
        Map<String, Object> filtered = new LinkedHashMap<>();
        for (String key : activeDefs.keySet()) {
            if (raw.containsKey(key) && raw.get(key) != null) {
                filtered.put(key, raw.get(key));
            }
        }
        return Collections.unmodifiableMap(filtered);
    }

    private void requireDistrictAdmin(DataSource ds, long actorUserId) {
        if (!isDistrictAdmin(ds, actorUserId)) {
            throw new CustomFieldException(
                    CustomFieldException.Kind.FORBIDDEN,
                    "Only district administrators may manage custom field definitions.");
        }
    }

    private static <T> T audited(DataSource ds, long actor, Supplier<T> work) {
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

    private static CustomFieldDefinition mapDefinition(java.sql.ResultSet rs, int rowNum) throws java.sql.SQLException {
        String optionsJson = rs.getString("options_json");
        List<String> options = optionsJson == null || optionsJson.isBlank()
                ? List.of()
                : JSON.readValue(optionsJson, STRING_LIST);
        return new CustomFieldDefinition(
                rs.getLong("id"),
                CustomFieldEntityType.fromDb(rs.getString("entity_type")),
                rs.getString("field_key"),
                rs.getString("label"),
                CustomFieldDataType.fromDb(rs.getString("field_type")),
                options,
                rs.getBoolean("required"),
                rs.getBoolean("searchable"),
                rs.getInt("sort_order"),
                rs.getBoolean("active"),
                toInstant(rs.getTimestamp("created_at")),
                toInstant(rs.getTimestamp("updated_at")));
    }

    private static Instant toInstant(Timestamp ts) {
        return ts == null ? null : ts.toInstant();
    }
}
