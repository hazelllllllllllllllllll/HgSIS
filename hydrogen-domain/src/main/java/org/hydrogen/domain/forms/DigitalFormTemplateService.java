package org.hydrogen.domain.forms;

import java.math.BigDecimal;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;
import javax.sql.DataSource;
import org.hydrogen.db.audit.ActorContextConnection;
import org.hydrogen.domain.forms.DigitalFormModels.CreateTemplateRequest;
import org.hydrogen.domain.forms.DigitalFormModels.FeeCatalogOption;
import org.hydrogen.domain.forms.DigitalFormModels.FormFieldDefinition;
import org.hydrogen.domain.forms.DigitalFormModels.FormTemplate;
import org.hydrogen.domain.forms.DigitalFormModels.FormsWorkspaceAccess;
import org.hydrogen.domain.forms.DigitalFormModels.LocalizedFormCopy;
import org.hydrogen.domain.forms.DigitalFormModels.UpdateTemplateRequest;
import org.springframework.jdbc.core.SqlParameterValue;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

/**
 * Reusable Digital Form template authoring, versioning, and typed JSON schema/label validation ({@code V090}).
 *
 * <p>Validates typed field definitions ({@code checkbox}, {@code yes_no}, {@code text}, {@code date},
 * {@code select}, {@code emergency_contact}, {@code attestation}) and multilingual copy ({@code en},
 * {@code es}, {@code ar}, {@code bn}) before persisting to {@code dbo.digital_form_templates}.
 */
public class DigitalFormTemplateService {

    private static final Pattern TEMPLATE_KEY_PATTERN = Pattern.compile("^[a-zA-Z0-9][a-zA-Z0-9._-]{1,79}$");
    private static final Pattern FIELD_KEY_PATTERN = Pattern.compile("^[a-zA-Z0-9][a-zA-Z0-9_.-]{0,63}$");
    private static final int MAX_FIELDS_PER_TEMPLATE = 50;

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final TypeReference<List<Map<String, Object>>> LIST_OF_MAPS = new TypeReference<>() {};
    private static final TypeReference<Map<String, Map<String, Object>>> LABELS_MAP_TYPE = new TypeReference<>() {};

    private final DigitalFormAccessService access;

    public DigitalFormTemplateService(DigitalFormAccessService access) {
        this.access = Objects.requireNonNull(access, "access");
    }

    // ---- Template Queries ------------------------------------------------------------------------------

    public List<FormTemplate> listTemplates(
            DataSource ds, long actorUserId, Long schoolIdFilter, boolean activeOnly) {
        Objects.requireNonNull(ds, "ds");
        FormsWorkspaceAccess workspace = access.workspaceAccessFor(ds, actorUserId);
        if (!workspace.hasAnyFormsAccess()) {
            throw new SecurityException("Not authorized to view digital form templates.");
        }
        if (schoolIdFilter != null && !workspace.canTrackSchool(schoolIdFilter) && !workspace.canManageSchool(schoolIdFilter)) {
            throw new SecurityException("Not authorized to view digital form templates for school " + schoolIdFilter + ".");
        }

        List<Object> params = new ArrayList<>();
        StringBuilder sql = new StringBuilder("""
                SELECT t.id, t.school_id, sc.name AS school_name, t.template_key, t.category,
                       t.signer_audience, t.version_number, t.fields_schema_json, t.labels_json,
                       t.default_fee_catalog_id, fci.title AS default_fee_title, fci.default_amount AS default_fee_amount,
                       t.active, t.created_by_user_id, t.created_at, t.updated_at
                FROM dbo.digital_form_templates AS t
                LEFT JOIN dbo.schools AS sc ON sc.id = t.school_id
                LEFT JOIN dbo.fee_catalog_items AS fci ON fci.id = t.default_fee_catalog_id
                WHERE 1 = 1
                """);
        if (activeOnly) {
            sql.append(" AND t.active = 1 ");
        }
        if (schoolIdFilter != null) {
            sql.append(" AND (t.school_id IS NULL OR t.school_id = ?) ");
            params.add(schoolIdFilter);
        } else if (!workspace.districtWideTrack() && !workspace.districtWideManage()) {
            Set<Long> allowedSchools = new LinkedHashSet<>();
            allowedSchools.addAll(workspace.manageSchoolIds());
            allowedSchools.addAll(workspace.trackSchoolIds());
            if (allowedSchools.isEmpty()) {
                sql.append(" AND t.school_id IS NULL ");
            } else {
                String placeholders = String.join(", ", allowedSchools.stream().map(id -> "?").toList());
                sql.append(" AND (t.school_id IS NULL OR t.school_id IN (").append(placeholders).append(")) ");
                params.addAll(allowedSchools);
            }
        }
        sql.append(" ORDER BY t.active DESC, t.category, t.template_key, t.id");

        return JdbcClient.create(ds)
                .sql(sql.toString())
                .params(params)
                .query(DigitalFormTemplateService::mapTemplate)
                .list();
    }

    public Optional<FormTemplate> findTemplate(DataSource ds, long actorUserId, long templateId) {
        Objects.requireNonNull(ds, "ds");
        FormsWorkspaceAccess workspace = access.workspaceAccessFor(ds, actorUserId);
        if (!workspace.hasAnyFormsAccess()) {
            throw new SecurityException("Not authorized to view digital form templates.");
        }
        Optional<FormTemplate> found = loadTemplateUnchecked(ds, templateId);
        if (found.isEmpty()) {
            return Optional.empty();
        }
        FormTemplate tpl = found.get();
        if (tpl.schoolId() != null
                && !workspace.canTrackSchool(tpl.schoolId())
                && !workspace.canManageSchool(tpl.schoolId())) {
            throw new SecurityException("Not authorized to access template for school " + tpl.schoolId() + ".");
        }
        return found;
    }

    /** Internal/portal lookup used after caller authorization has already been verified. */
    public Optional<FormTemplate> loadTemplateUnchecked(DataSource ds, long templateId) {
        Objects.requireNonNull(ds, "ds");
        if (templateId <= 0) {
            return Optional.empty();
        }
        return JdbcClient.create(ds)
                .sql("""
                        SELECT t.id, t.school_id, sc.name AS school_name, t.template_key, t.category,
                               t.signer_audience, t.version_number, t.fields_schema_json, t.labels_json,
                               t.default_fee_catalog_id, fci.title AS default_fee_title, fci.default_amount AS default_fee_amount,
                               t.active, t.created_by_user_id, t.created_at, t.updated_at
                        FROM dbo.digital_form_templates AS t
                        LEFT JOIN dbo.schools AS sc ON sc.id = t.school_id
                        LEFT JOIN dbo.fee_catalog_items AS fci ON fci.id = t.default_fee_catalog_id
                        WHERE t.id = ?
                        """)
                .param(templateId)
                .query(DigitalFormTemplateService::mapTemplate)
                .optional();
    }

    public List<FeeCatalogOption> listLinkableFeeCatalogItems(DataSource ds, long actorUserId, Long schoolId) {
        Objects.requireNonNull(ds, "ds");
        FormsWorkspaceAccess workspace = access.workspaceAccessFor(ds, actorUserId);
        if (!workspace.hasAnyFormsAccess()) {
            throw new SecurityException("Not authorized to list fee catalog options for digital forms.");
        }
        Boolean feesEnabled = JdbcClient.create(ds)
                .sql("SELECT enabled FROM dbo.district_modules WHERE module_key COLLATE DATABASE_DEFAULT = N'fees'")
                .query(Boolean.class)
                .optional()
                .orElse(false);
        if (!Boolean.TRUE.equals(feesEnabled)) {
            return List.of();
        }
        List<Object> params = new ArrayList<>();
        StringBuilder sql = new StringBuilder("""
                SELECT id, school_id, item_code, title, fee_category, default_amount
                FROM dbo.fee_catalog_items
                WHERE active = 1
                  AND fund_code COLLATE DATABASE_DEFAULT <> N'25'
                """);
        if (schoolId != null) {
            sql.append(" AND (school_id IS NULL OR school_id = ?) ");
            params.add(schoolId);
        }
        sql.append(" ORDER BY CASE WHEN fee_category COLLATE DATABASE_DEFAULT IN (N'field_trip', N'athletics') THEN 0 ELSE 1 END, title, id");
        return JdbcClient.create(ds)
                .sql(sql.toString())
                .params(params)
                .query((rs, n) -> {
                    long sId = rs.getLong("school_id");
                    boolean sNull = rs.wasNull();
                    return new FeeCatalogOption(
                            rs.getLong("id"),
                            sNull ? null : sId,
                            rs.getString("item_code"),
                            rs.getString("title"),
                            rs.getString("fee_category"),
                            rs.getBigDecimal("default_amount"));
                })
                .list();
    }

    // ---- Template Mutations ----------------------------------------------------------------------------

    public FormTemplate createTemplate(DataSource ds, long actorUserId, CreateTemplateRequest request) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(request, "request");

        access.requireManage(ds, actorUserId, request.schoolId());

        String templateKey = requireValidTemplateKey(request.templateKey());
        String category = requireAllowed(request.category(), DigitalFormModels.VALID_CATEGORIES, "category");
        String signerAudience = requireAllowed(
                request.signerAudience(), DigitalFormModels.VALID_SIGNER_AUDIENCES, "signerAudience");

        String fieldsSchemaJson = validateAndSerializeFields(request.fields());
        String labelsJson = validateAndSerializeLabels(request.labelsByLanguage(), request.fields());

        JdbcClient jdbc = JdbcClient.create(ds);
        if (request.schoolId() != null) {
            requireActiveSchool(jdbc, request.schoolId());
        }
        if (request.defaultFeeCatalogId() != null) {
            validateFeeCatalogLink(jdbc, request.defaultFeeCatalogId());
        }

        Integer existingKey = jdbc.sql("""
                        SELECT COUNT(*)
                        FROM dbo.digital_form_templates
                        WHERE template_key COLLATE DATABASE_DEFAULT = ?
                        """)
                .param(templateKey)
                .query(Integer.class)
                .single();
        if (existingKey != null && existingKey > 0) {
            throw new IllegalArgumentException("Template key already exists: " + templateKey);
        }

        long id = runAudited(ds, actorUserId, () -> JdbcClient.create(ds)
                .sql("""
                        SET NOCOUNT ON;
                        INSERT INTO dbo.digital_form_templates (
                            school_id, template_key, category, signer_audience, version_number,
                            fields_schema_json, labels_json, default_fee_catalog_id, active, created_by_user_id
                        ) VALUES (?, ?, ?, ?, 1, ?, ?, ?, 1, ?);
                        SELECT CAST(SCOPE_IDENTITY() AS BIGINT);
                        """)
                .params(
                        nullableBigInt(request.schoolId()),
                        templateKey,
                        category,
                        signerAudience,
                        fieldsSchemaJson,
                        labelsJson,
                        nullableBigInt(request.defaultFeeCatalogId()),
                        actorUserId)
                .query(Long.class)
                .single());

        return loadTemplateUnchecked(ds, id).orElseThrow();
    }

    public FormTemplate updateTemplate(
            DataSource ds, long actorUserId, long templateId, UpdateTemplateRequest request) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(request, "request");

        FormTemplate existing = loadTemplateUnchecked(ds, templateId)
                .orElseThrow(() -> new IllegalArgumentException("Form template not found: " + templateId));
        access.requireManage(ds, actorUserId, existing.schoolId());

        String category = request.category() != null
                ? requireAllowed(request.category(), DigitalFormModels.VALID_CATEGORIES, "category")
                : existing.category();
        String signerAudience = request.signerAudience() != null
                ? requireAllowed(request.signerAudience(), DigitalFormModels.VALID_SIGNER_AUDIENCES, "signerAudience")
                : existing.signerAudience();

        List<FormFieldDefinition> nextFields = request.fields() != null ? request.fields() : existing.fields();
        String fieldsSchemaJson = validateAndSerializeFields(nextFields);

        Map<String, LocalizedFormCopy> nextLabels = request.labelsByLanguage() != null
                ? request.labelsByLanguage()
                : existing.labelsByLanguage();
        String labelsJson = validateAndSerializeLabels(nextLabels, nextFields);

        Long nextFeeCatalogId = request.defaultFeeCatalogId();
        if (nextFeeCatalogId != null) {
            validateFeeCatalogLink(JdbcClient.create(ds), nextFeeCatalogId);
        }
        boolean nextActive = request.active() != null ? request.active() : existing.active();

        boolean contentChanged = !fieldsSchemaJson.equals(existing.fieldsSchemaJson())
                || !labelsJson.equals(existing.labelsJson())
                || !category.equals(existing.category())
                || !signerAudience.equals(existing.signerAudience());
        int nextVersion = contentChanged ? existing.versionNumber() + 1 : existing.versionNumber();

        runAudited(ds, actorUserId, () -> JdbcClient.create(ds)
                .sql("""
                        UPDATE dbo.digital_form_templates
                        SET category = ?,
                            signer_audience = ?,
                            version_number = ?,
                            fields_schema_json = ?,
                            labels_json = ?,
                            default_fee_catalog_id = ?,
                            active = ?,
                            updated_at = SYSUTCDATETIME()
                        WHERE id = ?
                        """)
                .params(
                        category,
                        signerAudience,
                        nextVersion,
                        fieldsSchemaJson,
                        labelsJson,
                        nullableBigInt(nextFeeCatalogId),
                        nextActive,
                        templateId)
                .update());

        return loadTemplateUnchecked(ds, templateId).orElseThrow();
    }

    public void setTemplateActive(DataSource ds, long actorUserId, long templateId, boolean active) {
        Objects.requireNonNull(ds, "ds");
        FormTemplate existing = loadTemplateUnchecked(ds, templateId)
                .orElseThrow(() -> new IllegalArgumentException("Form template not found: " + templateId));
        access.requireManage(ds, actorUserId, existing.schoolId());

        runAudited(ds, actorUserId, () -> JdbcClient.create(ds)
                .sql("""
                        UPDATE dbo.digital_form_templates
                        SET active = ?, updated_at = SYSUTCDATETIME()
                        WHERE id = ?
                        """)
                .params(active, templateId)
                .update());
    }

    // ---- Typed JSON Schema & Multilingual Label Validation ---------------------------------------------

    public static String validateAndSerializeFields(List<FormFieldDefinition> fields) {
        if (fields == null || fields.isEmpty()) {
            throw new IllegalArgumentException("At least one form field definition is required.");
        }
        if (fields.size() > MAX_FIELDS_PER_TEMPLATE) {
            throw new IllegalArgumentException("Form templates may define at most " + MAX_FIELDS_PER_TEMPLATE + " fields.");
        }
        Set<String> seenKeys = new LinkedHashSet<>();
        List<Map<String, Object>> normalized = new ArrayList<>();
        for (FormFieldDefinition field : fields) {
            if (field == null) {
                throw new IllegalArgumentException("Form field definition must not be null.");
            }
            String key = field.key() == null ? "" : field.key().trim();
            if (!FIELD_KEY_PATTERN.matcher(key).matches()) {
                throw new IllegalArgumentException(
                        "Invalid field key '" + key + "': use 1-64 alphanumeric, underscore, dot, or hyphen characters.");
            }
            if (!seenKeys.add(key.toLowerCase(Locale.ROOT))) {
                throw new IllegalArgumentException("Duplicate field key: " + key);
            }
            String type = requireAllowed(field.type(), DigitalFormModels.VALID_FIELD_TYPES, "field type");
            List<String> cleanedOptions = new ArrayList<>();
            if (field.options() != null) {
                for (String opt : field.options()) {
                    if (opt != null && !opt.isBlank()) {
                        cleanedOptions.add(opt.trim());
                    }
                }
            }
            if ("select".equals(type) && cleanedOptions.isEmpty()) {
                throw new IllegalArgumentException("Select field '" + key + "' must define at least one option.");
            }
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("key", key);
            item.put("type", type);
            item.put("required", field.required());
            if (!cleanedOptions.isEmpty()) {
                item.put("options", cleanedOptions);
            }
            if (field.defaultValue() != null && !field.defaultValue().isBlank()) {
                item.put("defaultValue", field.defaultValue().trim());
            }
            normalized.add(item);
        }
        return JSON.writeValueAsString(normalized);
    }

    public static List<FormFieldDefinition> parseFieldsSchema(String fieldsSchemaJson) {
        if (fieldsSchemaJson == null || fieldsSchemaJson.isBlank()) {
            return List.of();
        }
        List<Map<String, Object>> raw = JSON.readValue(fieldsSchemaJson, LIST_OF_MAPS);
        List<FormFieldDefinition> out = new ArrayList<>(raw.size());
        for (Map<String, Object> entry : raw) {
            String key = entry.get("key") == null ? "" : entry.get("key").toString().trim();
            String type = entry.get("type") == null ? "text" : entry.get("type").toString().trim().toLowerCase(Locale.ROOT);
            boolean required = Boolean.TRUE.equals(entry.get("required"));
            List<String> options = new ArrayList<>();
            Object rawOpts = entry.get("options");
            if (rawOpts instanceof List<?> list) {
                for (Object item : list) {
                    if (item != null && !item.toString().isBlank()) {
                        options.add(item.toString().trim());
                    }
                }
            }
            String defaultValue = entry.get("defaultValue") == null ? null : entry.get("defaultValue").toString();
            out.add(new FormFieldDefinition(key, type, required, options, defaultValue));
        }
        return List.copyOf(out);
    }

    public static String validateAndSerializeLabels(
            Map<String, LocalizedFormCopy> labelsByLanguage, List<FormFieldDefinition> fields) {
        if (labelsByLanguage == null || labelsByLanguage.isEmpty()) {
            throw new IllegalArgumentException("Multilingual labels_json must include at least English ('en').");
        }
        Set<String> fieldKeys = new LinkedHashSet<>();
        if (fields != null) {
            for (FormFieldDefinition f : fields) {
                if (f != null && f.key() != null) {
                    fieldKeys.add(f.key().trim());
                }
            }
        }
        Map<String, Map<String, Object>> normalized = new LinkedHashMap<>();
        for (Map.Entry<String, LocalizedFormCopy> entry : labelsByLanguage.entrySet()) {
            String lang = entry.getKey() == null ? "" : entry.getKey().trim().toLowerCase(Locale.ROOT);
            if (!DigitalFormModels.VALID_LANGUAGES.contains(lang)) {
                throw new IllegalArgumentException(
                        "Unsupported language '" + lang + "'. Allowed languages: en, es, ar, bn.");
            }
            LocalizedFormCopy copy = entry.getValue();
            if (copy == null) {
                continue;
            }
            String title = copy.title() == null ? "" : copy.title().trim();
            String body = copy.body() == null ? "" : copy.body().trim();
            if ("en".equals(lang) && title.isEmpty()) {
                throw new IllegalArgumentException("English ('en') template title is required.");
            }
            if (title.length() > 200) {
                throw new IllegalArgumentException("Template title for '" + lang + "' must be at most 200 characters.");
            }
            Map<String, String> cleanedFieldLabels = new LinkedHashMap<>();
            if (copy.fieldLabels() != null) {
                for (Map.Entry<String, String> fl : copy.fieldLabels().entrySet()) {
                    if (fl.getKey() == null || fl.getValue() == null || fl.getValue().isBlank()) {
                        continue;
                    }
                    String fKey = fl.getKey().trim();
                    if (!fieldKeys.isEmpty() && !fieldKeys.contains(fKey)) {
                        throw new IllegalArgumentException(
                                "Localized label references unknown field key '" + fKey + "' in language '" + lang + "'.");
                    }
                    cleanedFieldLabels.put(fKey, fl.getValue().trim());
                }
            }
            Map<String, Object> langObj = new LinkedHashMap<>();
            langObj.put("title", title);
            langObj.put("body", body);
            langObj.put("fields", cleanedFieldLabels);
            normalized.put(lang, langObj);
        }
        if (!normalized.containsKey("en")) {
            throw new IllegalArgumentException("Multilingual labels_json must include an English ('en') entry.");
        }
        return JSON.writeValueAsString(normalized);
    }

    public static Map<String, LocalizedFormCopy> parseLabelsJson(String labelsJson) {
        if (labelsJson == null || labelsJson.isBlank()) {
            return Map.of();
        }
        Map<String, Map<String, Object>> raw = JSON.readValue(labelsJson, LABELS_MAP_TYPE);
        Map<String, LocalizedFormCopy> out = new LinkedHashMap<>();
        for (Map.Entry<String, Map<String, Object>> entry : raw.entrySet()) {
            String lang = entry.getKey().trim().toLowerCase(Locale.ROOT);
            Map<String, Object> val = entry.getValue();
            if (val == null) {
                continue;
            }
            String title = val.get("title") == null ? "" : val.get("title").toString();
            String body = val.get("body") == null ? "" : val.get("body").toString();
            Map<String, String> fieldLabels = new LinkedHashMap<>();
            Object fieldsObj = val.get("fields");
            if (fieldsObj instanceof Map<?, ?> map) {
                for (Map.Entry<?, ?> fe : map.entrySet()) {
                    if (fe.getKey() != null && fe.getValue() != null) {
                        fieldLabels.put(fe.getKey().toString(), fe.getValue().toString());
                    }
                }
            }
            out.put(lang, new LocalizedFormCopy(title, body, fieldLabels));
        }
        return out;
    }

    // ---- Internal Helpers ------------------------------------------------------------------------------

    static FormTemplate mapTemplate(ResultSet rs, int rowNum) throws SQLException {
        long id = rs.getLong("id");
        long schoolIdRaw = rs.getLong("school_id");
        boolean schoolNull = rs.wasNull();
        String schoolName = rs.getString("school_name");
        String templateKey = rs.getString("template_key");
        String category = rs.getString("category");
        String signerAudience = rs.getString("signer_audience");
        int versionNumber = rs.getInt("version_number");
        String fieldsJson = rs.getString("fields_schema_json");
        String labelsJson = rs.getString("labels_json");
        long feeCatRaw = rs.getLong("default_fee_catalog_id");
        boolean feeCatNull = rs.wasNull();
        String feeTitle = rs.getString("default_fee_title");
        BigDecimal feeAmount = rs.getBigDecimal("default_fee_amount");
        boolean active = rs.getBoolean("active");
        long createdByRaw = rs.getLong("created_by_user_id");
        boolean createdByNull = rs.wasNull();
        Instant createdAt = readUtcInstant(rs, "created_at");
        Instant updatedAt = readUtcInstant(rs, "updated_at");

        return new FormTemplate(
                id,
                schoolNull ? null : schoolIdRaw,
                schoolName,
                templateKey,
                category,
                signerAudience,
                versionNumber,
                parseFieldsSchema(fieldsJson),
                fieldsJson,
                parseLabelsJson(labelsJson),
                labelsJson,
                feeCatNull ? null : feeCatRaw,
                feeTitle,
                feeAmount,
                active,
                createdByNull ? null : createdByRaw,
                createdAt,
                updatedAt);
    }

    static Instant readUtcInstant(ResultSet rs, String column) throws SQLException {
        Timestamp ts = rs.getTimestamp(column);
        return ts == null ? null : ts.toLocalDateTime().toInstant(ZoneOffset.UTC);
    }

    private static String requireValidTemplateKey(String raw) {
        if (raw == null || raw.isBlank()) {
            throw new IllegalArgumentException("templateKey is required.");
        }
        String trimmed = raw.trim().toLowerCase(Locale.ROOT);
        if (!TEMPLATE_KEY_PATTERN.matcher(trimmed).matches()) {
            throw new IllegalArgumentException(
                    "templateKey must be 2-80 characters (letters, digits, '.', '_', '-').");
        }
        return trimmed;
    }

    private static String requireAllowed(String raw, Set<String> allowed, String label) {
        if (raw == null || raw.isBlank()) {
            throw new IllegalArgumentException(label + " is required.");
        }
        String normalized = raw.trim().toLowerCase(Locale.ROOT);
        if (!allowed.contains(normalized)) {
            throw new IllegalArgumentException("Unsupported " + label + ": " + raw);
        }
        return normalized;
    }

    private static void requireActiveSchool(JdbcClient jdbc, long schoolId) {
        Integer count = jdbc.sql("SELECT COUNT(*) FROM dbo.schools WHERE id = ? AND active = 1")
                .param(schoolId)
                .query(Integer.class)
                .single();
        if (count == null || count == 0) {
            throw new IllegalArgumentException("Active school not found: " + schoolId);
        }
    }

    static void validateFeeCatalogLink(JdbcClient jdbc, long feeCatalogId) {
        record CatCheck(boolean active, String fundCode) {}
        CatCheck cat = jdbc.sql("""
                        SELECT active, fund_code
                        FROM dbo.fee_catalog_items
                        WHERE id = ?
                        """)
                .param(feeCatalogId)
                .query((rs, n) -> new CatCheck(rs.getBoolean("active"), rs.getString("fund_code")))
                .optional()
                .orElseThrow(() -> new IllegalArgumentException("Fee catalog item not found: " + feeCatalogId));
        if (!cat.active()) {
            throw new IllegalArgumentException("Selected fee catalog item is inactive.");
        }
        if ("25".equals(cat.fundCode())) {
            throw new IllegalArgumentException(
                    "Fund 25 (Food Service) items cannot be linked to digital forms; use Fund 11 or Fund 29.");
        }
    }

    private static Object nullableBigInt(Long value) {
        return value == null ? new SqlParameterValue(Types.BIGINT, null) : value;
    }

    private static <T> T runAudited(DataSource ds, long actorUserId, java.util.function.Supplier<T> work) {
        if (!TransactionSynchronizationManager.isActualTransactionActive()) {
            return new TransactionTemplate(new DataSourceTransactionManager(ds))
                    .execute(status -> runAudited(ds, actorUserId, work));
        }
        try {
            return new ActorContextConnection(ds).callAs(actorUserId, conn -> work.get());
        } catch (SQLException e) {
            throw new IllegalStateException("Audited digital form template write failed.", e);
        }
    }
}
