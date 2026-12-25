package org.hydrogen.domain.olr;

import static org.hydrogen.domain.olr.OlrModels.*;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import javax.sql.DataSource;
import org.hydrogen.db.audit.ActorContextConnection;
import org.hydrogen.domain.forms.DigitalFormModels.FormFieldDefinition;
import org.hydrogen.domain.forms.DigitalFormModels.LocalizedFormCopy;
import org.hydrogen.domain.forms.DigitalFormTemplateService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Domain service connecting reusable Digital Form templates ({@code V090}) — such as 1:1 Device
 * Take-Home Program agreements, AUPs, and Photo Releases — into Open Enrollment campaigns
 * ({@code V098}), saving family responses onto pre-enrollment packets, and promoting signed forms
 * onto the student's permanent {@code dbo.digital_form_submissions} ledger upon registrar approval.
 */
@Service
public class OlrCustomFormService {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final TypeReference<Map<String, Object>> MAP_TYPE = new TypeReference<>() {};
    private static final Set<String> VALID_GRADES = Set.of(
            "PK", "KG", "01", "02", "03", "04", "05", "06", "07", "08", "09", "10", "11", "12");

    private final Clock clock;

    @Autowired
    public OlrCustomFormService() {
        this(Clock.systemUTC());
    }

    public OlrCustomFormService(Clock clock) {
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    /** Lists all active reusable Digital Form templates that can be attached to an OLR campaign. */
    public List<OlrAttachableFormTemplate> listAvailableTemplates(DataSource ds) {
        Objects.requireNonNull(ds, "ds");
        return JdbcClient.create(ds).sql("""
                        SELECT t.id, t.template_key, t.category, t.version_number,
                               t.school_id, sc.name AS school_name, t.default_fee_catalog_id,
                               t.fields_schema_json, t.labels_json
                        FROM dbo.digital_form_templates AS t
                        LEFT JOIN dbo.schools AS sc ON sc.id = t.school_id
                        WHERE t.active = 1
                        ORDER BY t.category ASC, t.template_key ASC, t.id ASC
                        """)
                .query((rs, n) -> {
                    String templateKey = rs.getString("template_key");
                    Map<String, LocalizedFormCopy> labels =
                            DigitalFormTemplateService.parseLabelsJson(rs.getString("labels_json"));
                    LocalizedFormCopy en = labels.get("en");
                    String title = (en != null && en.title() != null && !en.title().isBlank())
                            ? en.title()
                            : templateKey;
                    List<FormFieldDefinition> fields =
                            DigitalFormTemplateService.parseFieldsSchema(rs.getString("fields_schema_json"));
                    return new OlrAttachableFormTemplate(
                            rs.getLong("id"),
                            templateKey,
                            title,
                            rs.getString("category"),
                            rs.getInt("version_number"),
                            nullableLong(rs, "school_id"),
                            rs.getString("school_name"),
                            nullableLong(rs, "default_fee_catalog_id"),
                            fields.size());
                })
                .list();
    }

    /** Lists active custom Digital Forms attached to the current school year's OLR campaign. */
    public List<OlrCampaignFormView> listCurrentCampaignForms(DataSource ds) {
        Objects.requireNonNull(ds, "ds");
        Long campaignId = JdbcClient.create(ds).sql("""
                        SELECT TOP 1 c.id
                        FROM dbo.olr_public_campaigns AS c
                        JOIN dbo.school_years AS sy ON sy.id = c.school_year_id
                        ORDER BY sy.is_current DESC, sy.start_date DESC, sy.id DESC
                        """)
                .query(Long.class)
                .optional()
                .orElse(null);
        if (campaignId == null) {
            return List.of();
        }
        return listCampaignForms(ds, campaignId);
    }

    /** Lists active custom Digital Forms attached to a specific OLR campaign. */
    public List<OlrCampaignFormView> listCampaignForms(DataSource ds, long campaignId) {
        Objects.requireNonNull(ds, "ds");
        if (campaignId <= 0) {
            return List.of();
        }
        return JdbcClient.create(ds).sql("""
                        SELECT f.id, f.campaign_id, f.template_id, f.requirement_mode,
                               f.grade_levels_json, f.include_in_data_confirmation, f.sort_order,
                               t.template_key, t.category, t.version_number, t.default_fee_catalog_id,
                               t.fields_schema_json, t.labels_json
                        FROM dbo.olr_campaign_forms AS f
                        JOIN dbo.digital_form_templates AS t ON t.id = f.template_id
                        WHERE f.campaign_id = ?
                          AND t.active = 1
                        ORDER BY f.sort_order ASC, f.id ASC
                        """)
                .param(campaignId)
                .query((rs, n) -> new OlrCampaignFormView(
                        rs.getLong("id"),
                        rs.getLong("campaign_id"),
                        rs.getLong("template_id"),
                        rs.getString("template_key"),
                        rs.getString("category"),
                        rs.getInt("version_number"),
                        rs.getString("requirement_mode"),
                        parseGradeLevels(rs.getString("grade_levels_json")),
                        rs.getBoolean("include_in_data_confirmation"),
                        rs.getInt("sort_order"),
                        nullableLong(rs, "default_fee_catalog_id"),
                        DigitalFormTemplateService.parseFieldsSchema(rs.getString("fields_schema_json")),
                        DigitalFormTemplateService.parseLabelsJson(rs.getString("labels_json"))))
                .list();
    }

    /** Replaces the attached custom Digital Forms for the current school year's OLR campaign. */
    public void saveCampaignForms(
            DataSource ds, long actorUserId, long campaignId, List<OlrCampaignFormBinding> bindings) {
        Objects.requireNonNull(ds, "ds");
        if (actorUserId <= 0 || campaignId <= 0) {
            throw new IllegalArgumentException("Valid actorUserId and campaignId are required.");
        }
        List<OlrCampaignFormBinding> cleanBindings = new ArrayList<>();
        Set<Long> seenTemplateIds = new LinkedHashSet<>();
        if (bindings != null) {
            int idx = 1;
            for (OlrCampaignFormBinding b : bindings) {
                if (b == null || b.templateId() <= 0 || !seenTemplateIds.add(b.templateId())) {
                    continue;
                }
                String mode = "required".equalsIgnoreCase(b.requirementMode()) ? "required" : "optional";
                List<String> grades = normalizeGrades(b.gradeLevels());
                int order = b.sortOrder() > 0 ? b.sortOrder() : idx * 10;
                cleanBindings.add(new OlrCampaignFormBinding(
                        b.templateId(), mode, grades, b.includeInDataConfirmation(), order));
                idx++;
            }
        }

        try {
            new ActorContextConnection(ds).runAs(actorUserId, conn -> {
                if (cleanBindings.isEmpty()) {
                    try (PreparedStatement del = conn.prepareStatement(
                            "DELETE FROM dbo.olr_campaign_forms WHERE campaign_id = ?")) {
                        del.setLong(1, campaignId);
                        del.executeUpdate();
                    }
                    return;
                }

                // Delete bindings no longer selected.
                StringBuilder delSql = new StringBuilder(
                        "DELETE FROM dbo.olr_campaign_forms WHERE campaign_id = ? AND template_id NOT IN (");
                for (int i = 0; i < cleanBindings.size(); i++) {
                    if (i > 0) {
                        delSql.append(", ");
                    }
                    delSql.append('?');
                }
                delSql.append(')');
                try (PreparedStatement del = conn.prepareStatement(delSql.toString())) {
                    del.setLong(1, campaignId);
                    for (int i = 0; i < cleanBindings.size(); i++) {
                        del.setLong(i + 2, cleanBindings.get(i).templateId());
                    }
                    del.executeUpdate();
                }

                for (OlrCampaignFormBinding b : cleanBindings) {
                    String gradesJson = JSON.writeValueAsString(b.gradeLevels());
                    int updated;
                    try (PreparedStatement upd = conn.prepareStatement("""
                            UPDATE dbo.olr_campaign_forms
                               SET requirement_mode = ?,
                                   grade_levels_json = ?,
                                   include_in_data_confirmation = ?,
                                   sort_order = ?,
                                   updated_at = SYSUTCDATETIME()
                             WHERE campaign_id = ? AND template_id = ?
                            """)) {
                        upd.setString(1, b.requirementMode());
                        upd.setString(2, gradesJson);
                        upd.setBoolean(3, b.includeInDataConfirmation());
                        upd.setInt(4, b.sortOrder());
                        upd.setLong(5, campaignId);
                        upd.setLong(6, b.templateId());
                        updated = upd.executeUpdate();
                    }
                    if (updated == 0) {
                        try (PreparedStatement ins = conn.prepareStatement("""
                                INSERT INTO dbo.olr_campaign_forms (
                                    campaign_id, template_id, requirement_mode, grade_levels_json,
                                    include_in_data_confirmation, sort_order, created_by_user_id
                                )
                                VALUES (?, ?, ?, ?, ?, ?, ?)
                                """)) {
                            ins.setLong(1, campaignId);
                            ins.setLong(2, b.templateId());
                            ins.setString(3, b.requirementMode());
                            ins.setString(4, gradesJson);
                            ins.setBoolean(5, b.includeInDataConfirmation());
                            ins.setInt(6, b.sortOrder());
                            ins.setLong(7, actorUserId);
                            ins.executeUpdate();
                        }
                    }
                }
            });
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to save custom enrollment form settings.", ex);
        }
    }

    /**
     * Validates all custom enrollment forms applicable to {@code gradeLevel} BEFORE packet creation so
     * missing required agreements fail fast with a clear message and never leave a partial packet.
     */
    public List<PreparedFormResponse> validateSubmittedForms(
            List<OlrCampaignFormView> campaignForms,
            String gradeLevel,
            String language,
            String eSignedName,
            Map<String, String> params) {
        if (campaignForms == null || campaignForms.isEmpty()) {
            return List.of();
        }
        String lang = normalizeLanguage(language);
        String cleanSigner = eSignedName == null ? "" : eSignedName.trim();
        Map<String, String> safeParams = params == null ? Map.of() : params;
        List<PreparedFormResponse> prepared = new ArrayList<>();

        for (OlrCampaignFormView form : campaignForms) {
            if (!form.appliesToGrade(gradeLevel)) {
                continue;
            }
            String title = form.copyFor(lang).title();
            String prefix = "cf_" + form.templateId() + "_";
            boolean optedIn;
            if (form.isRequired()) {
                optedIn = true;
            } else {
                String optRaw = safeParams.get(prefix + "opt");
                optedIn = "yes".equalsIgnoreCase(optRaw) || "true".equalsIgnoreCase(optRaw);
            }

            Map<String, Object> answers = new LinkedHashMap<>();
            if (optedIn) {
                for (FormFieldDefinition field : form.fields()) {
                    String fieldParam = prefix + field.key();
                    String label = form.fieldLabel(field.key(), lang);
                    String value = extractFieldValue(field, fieldParam, safeParams);
                    if (field.required() && (value == null || value.isBlank() || "false".equals(value))) {
                        throw new IllegalArgumentException(
                                "Please complete \"" + label + "\" under " + title + ".");
                    }
                    if (value != null && !value.isBlank()) {
                        answers.put(field.key(), value);
                    }
                }
            }

            prepared.add(new PreparedFormResponse(
                    form.templateId(),
                    form.versionNumber(),
                    optedIn,
                    JSON.writeValueAsString(answers),
                    optedIn ? cleanSigner : null,
                    lang));
        }
        return prepared;
    }

    /** Persists validated custom form responses onto a newly created pre-enrollment packet. */
    public void savePacketFormResponses(
            DataSource ds, long packetId, List<PreparedFormResponse> preparedResponses) {
        Objects.requireNonNull(ds, "ds");
        if (packetId <= 0 || preparedResponses == null || preparedResponses.isEmpty()) {
            return;
        }
        Timestamp nowUtc = toUtcTimestamp(clock.instant());
        JdbcClient jdbc = JdbcClient.create(ds);
        for (PreparedFormResponse item : preparedResponses) {
            jdbc.sql("""
                    INSERT INTO dbo.pre_enrollment_form_responses (
                        packet_id, template_id, template_version, opted_in,
                        responses_json, signed_name, signed_language, signed_at
                    )
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                    """)
                    .params(
                            packetId,
                            item.templateId(),
                            item.templateVersion(),
                            item.optedIn(),
                            item.responsesJson(),
                            item.signedName(),
                            item.signedLanguage(),
                            item.optedIn() ? nowUtc : null)
                    .update();
        }
    }

    /** Loads all custom Digital Form responses submitted on a pre-enrollment packet for registrar review. */
    public List<PacketFormResponseView> listPacketFormResponses(DataSource ds, long packetId) {
        Objects.requireNonNull(ds, "ds");
        if (packetId <= 0) {
            return List.of();
        }
        return JdbcClient.create(ds).sql("""
                        SELECT r.id, r.packet_id, r.template_id, r.template_version, r.opted_in,
                               r.responses_json, r.signed_name, r.signed_language, r.signed_at,
                               r.promoted_submission_id,
                               t.template_key, t.category, t.fields_schema_json, t.labels_json
                        FROM dbo.pre_enrollment_form_responses AS r
                        JOIN dbo.digital_form_templates AS t ON t.id = r.template_id
                        WHERE r.packet_id = ?
                        ORDER BY r.id ASC
                        """)
                .param(packetId)
                .query((rs, n) -> {
                    String templateKey = rs.getString("template_key");
                    String lang = rs.getString("signed_language");
                    Map<String, LocalizedFormCopy> labels =
                            DigitalFormTemplateService.parseLabelsJson(rs.getString("labels_json"));
                    List<FormFieldDefinition> fields =
                            DigitalFormTemplateService.parseFieldsSchema(rs.getString("fields_schema_json"));
                    LocalizedFormCopy enCopy = labels.get("en");
                    String title = (enCopy != null && enCopy.title() != null && !enCopy.title().isBlank())
                            ? enCopy.title()
                            : templateKey;
                    Map<String, Object> rawResponses = parseResponsesMap(rs.getString("responses_json"));
                    List<PacketFormAnswerLine> lines = new ArrayList<>();
                    for (FormFieldDefinition f : fields) {
                        Object val = rawResponses.get(f.key());
                        if (val == null) {
                            continue;
                        }
                        String fieldLabel = (enCopy != null && enCopy.fieldLabels().containsKey(f.key()))
                                ? enCopy.fieldLabels().get(f.key())
                                : f.key();
                        lines.add(new PacketFormAnswerLine(f.key(), fieldLabel, formatAnswerDisplay(f.type(), val)));
                    }
                    return new PacketFormResponseView(
                            rs.getLong("id"),
                            rs.getLong("packet_id"),
                            rs.getLong("template_id"),
                            templateKey,
                            title,
                            rs.getString("category"),
                            rs.getInt("template_version"),
                            rs.getBoolean("opted_in"),
                            rs.getString("signed_name"),
                            lang,
                            toUtcInstant(rs.getTimestamp("signed_at")),
                            nullableLong(rs, "promoted_submission_id"),
                            lines);
                })
                .list();
    }

    /** Convenience overload that reads {@code school_id} and {@code school_year_id} from the packet row. */
    public int promotePacketFormsToStudent(
            DataSource ds, long actorUserId, long packetId, long studentId) {
        Objects.requireNonNull(ds, "ds");
        if (actorUserId <= 0 || packetId <= 0 || studentId <= 0) {
            return 0;
        }
        record PacketScope(long schoolId, long schoolYearId) {}
        PacketScope scope = JdbcClient.create(ds).sql("""
                        SELECT school_id, school_year_id
                        FROM dbo.pre_enrollment_packets
                        WHERE id = ?
                        """)
                .param(packetId)
                .query((rs, n) -> new PacketScope(rs.getLong("school_id"), rs.getLong("school_year_id")))
                .optional()
                .orElse(null);
        if (scope == null) {
            return 0;
        }
        return promotePacketFormsToStudent(ds, actorUserId, packetId, studentId, scope.schoolId(), scope.schoolYearId());
    }

    /**
     * Promotes all opted-in custom form responses on an approved pre-enrollment packet into permanent,
     * immutable {@code dbo.digital_form_submissions} records on the newly enrolled student. Idempotent.
     *
     * @return number of custom forms promoted to the student's permanent Digital Forms ledger
     */
    public int promotePacketFormsToStudent(
            DataSource ds,
            long actorUserId,
            long packetId,
            long studentId,
            long schoolId,
            long schoolYearId) {
        Objects.requireNonNull(ds, "ds");
        if (actorUserId <= 0 || packetId <= 0 || studentId <= 0 || schoolId <= 0 || schoolYearId <= 0) {
            return 0;
        }
        record PendingPromotion(
                long responseId,
                long templateId,
                int templateVersion,
                String templateKey,
                String formTitle,
                Long defaultFeeCatalogId,
                String responsesJson,
                String signedName,
                String signedLanguage,
                Instant signedAt) {}

        JdbcClient jdbc = JdbcClient.create(ds);
        List<PendingPromotion> pending = jdbc.sql("""
                        SELECT r.id, r.template_id, r.template_version, r.responses_json,
                               r.signed_name, r.signed_language, r.signed_at,
                               t.template_key, t.labels_json, t.default_fee_catalog_id
                        FROM dbo.pre_enrollment_form_responses AS r
                        JOIN dbo.digital_form_templates AS t ON t.id = r.template_id
                        WHERE r.packet_id = ?
                          AND r.opted_in = 1
                          AND r.promoted_submission_id IS NULL
                        ORDER BY r.id ASC
                        """)
                .param(packetId)
                .query((rs, n) -> {
                    String key = rs.getString("template_key");
                    Map<String, LocalizedFormCopy> labels =
                            DigitalFormTemplateService.parseLabelsJson(rs.getString("labels_json"));
                    LocalizedFormCopy en = labels.get("en");
                    String title = (en != null && en.title() != null && !en.title().isBlank()) ? en.title() : key;
                    return new PendingPromotion(
                            rs.getLong("id"),
                            rs.getLong("template_id"),
                            rs.getInt("template_version"),
                            key,
                            title,
                            nullableLong(rs, "default_fee_catalog_id"),
                            rs.getString("responses_json"),
                            rs.getString("signed_name"),
                            rs.getString("signed_language"),
                            toUtcInstant(rs.getTimestamp("signed_at")));
                })
                .list();

        if (pending.isEmpty()) {
            return 0;
        }

        // Resolve the student's primary guardian and (if linked) Family Access user id.
        record PrimaryGuardianInfo(long guardianId, Long userId) {}
        PrimaryGuardianInfo guardian = jdbc.sql("""
                        SELECT TOP 1 g.id, g.user_id
                        FROM dbo.student_guardians AS sg
                        JOIN dbo.guardians AS g ON g.id = sg.guardian_id
                        WHERE sg.student_id = ?
                        ORDER BY sg.emergency_priority ASC, sg.id ASC
                        """)
                .param(studentId)
                .query((rs, n) -> new PrimaryGuardianInfo(rs.getLong("id"), nullableLong(rs, "user_id")))
                .optional()
                .orElse(null);
        if (guardian == null) {
            return 0;
        }
        long signerUserId = guardian.userId() != null && guardian.userId() > 0 ? guardian.userId() : actorUserId;

        try {
            return new ActorContextConnection(ds).callAs(actorUserId, conn -> {
                int promotedCount = 0;
                for (PendingPromotion item : pending) {
                    long assignmentId = ensureSchoolEnrollmentAssignment(
                            conn, item.templateId(), item.templateVersion(), schoolYearId,
                            schoolId, item.formTitle(), item.defaultFeeCatalogId(), actorUserId);

                    Long existingSubId = null;
                    try (PreparedStatement check = conn.prepareStatement("""
                            SELECT id FROM dbo.digital_form_submissions
                            WHERE assignment_id = ? AND student_id = ? AND signer_role = N'guardian'
                            """)) {
                        check.setLong(1, assignmentId);
                        check.setLong(2, studentId);
                        try (ResultSet rs = check.executeQuery()) {
                            if (rs.next()) {
                                existingSubId = rs.getLong(1);
                            }
                        }
                    }

                    long submissionId;
                    if (existingSubId != null) {
                        submissionId = existingSubId;
                    } else {
                        String effectiveSigner = (item.signedName() != null && !item.signedName().isBlank())
                                ? item.signedName().trim()
                                : "Parent/Guardian";
                        Instant effectiveSignedAt = item.signedAt() != null ? item.signedAt() : clock.instant();
                        Map<String, Object> snapshot = new LinkedHashMap<>();
                        snapshot.put("source", "open_enrollment");
                        snapshot.put("packetId", packetId);
                        snapshot.put("templateKey", item.templateKey());
                        snapshot.put("templateVersion", item.templateVersion());
                        snapshot.put("formTitle", item.formTitle());
                        snapshot.put("signedName", effectiveSigner);
                        snapshot.put("signedLanguage", item.signedLanguage());
                        snapshot.put("signedAtUtc", effectiveSignedAt.toString());
                        snapshot.put("responses", parseResponsesMap(item.responsesJson()));
                        String snapshotJson = JSON.writeValueAsString(snapshot);
                        String contentSha256 = sha256Hex(snapshotJson);

                        try (PreparedStatement ins = conn.prepareStatement("""
                                INSERT INTO dbo.digital_form_submissions (
                                    assignment_id, student_id, signer_role, signer_user_id, guardian_id,
                                    signed_name, signed_language, signed_at,
                                    responses_json, signed_snapshot_json, content_sha256
                                )
                                VALUES (?, ?, N'guardian', ?, ?, ?, ?, ?, ?, ?, ?);
                                SELECT CAST(SCOPE_IDENTITY() AS BIGINT);
                                """)) {
                            ins.setLong(1, assignmentId);
                            ins.setLong(2, studentId);
                            ins.setLong(3, signerUserId);
                            ins.setLong(4, guardian.guardianId());
                            ins.setString(5, effectiveSigner);
                            ins.setString(6, normalizeLanguage(item.signedLanguage()));
                            ins.setTimestamp(7, toUtcTimestamp(effectiveSignedAt));
                            ins.setString(8, item.responsesJson());
                            ins.setString(9, snapshotJson);
                            ins.setString(10, contentSha256);
                            submissionId = readInsertedId(ins);
                        }
                    }

                    try (PreparedStatement upd = conn.prepareStatement("""
                            UPDATE dbo.pre_enrollment_form_responses
                               SET promoted_submission_id = ?, updated_at = SYSUTCDATETIME()
                             WHERE id = ?
                            """)) {
                        upd.setLong(1, submissionId);
                        upd.setLong(2, item.responseId());
                        upd.executeUpdate();
                    }
                    promotedCount++;
                }
                return promotedCount;
            });
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to promote custom enrollment forms for packet " + packetId, ex);
        }
    }

    /** Validated response staged in memory prior to packet persistence. */
    public record PreparedFormResponse(
            long templateId,
            int templateVersion,
            boolean optedIn,
            String responsesJson,
            String signedName,
            String signedLanguage) {}

    // ---- Internal helpers ------------------------------------------------------------------------------

    private static long ensureSchoolEnrollmentAssignment(
            java.sql.Connection conn,
            long templateId,
            int templateVersion,
            long schoolYearId,
            long schoolId,
            String formTitle,
            Long defaultFeeCatalogId,
            long actorUserId) throws SQLException {
        try (PreparedStatement find = conn.prepareStatement("""
                SELECT TOP 1 id
                FROM dbo.digital_form_assignments
                WHERE template_id = ?
                  AND school_year_id = ?
                  AND target_scope = N'school'
                  AND target_school_id = ?
                  AND status = N'published'
                ORDER BY id DESC
                """)) {
            find.setLong(1, templateId);
            find.setLong(2, schoolYearId);
            find.setLong(3, schoolId);
            try (ResultSet rs = find.executeQuery()) {
                if (rs.next()) {
                    return rs.getLong(1);
                }
            }
        }

        String title = (formTitle == null || formTitle.isBlank()) ? "Enrollment Form" : formTitle.trim();
        if (title.length() > 200) {
            title = title.substring(0, 200);
        }
        try (PreparedStatement ins = conn.prepareStatement("""
                INSERT INTO dbo.digital_form_assignments (
                    template_id, template_version, school_year_id, title,
                    target_scope, target_school_id, portal_targets,
                    fee_catalog_id, auto_assess_fee, status, published_at, created_by_user_id
                )
                VALUES (?, ?, ?, ?, N'school', ?, N'family', ?, 0, N'published', SYSUTCDATETIME(), ?);
                SELECT CAST(SCOPE_IDENTITY() AS BIGINT);
                """)) {
            ins.setLong(1, templateId);
            ins.setInt(2, templateVersion);
            ins.setLong(3, schoolYearId);
            ins.setString(4, title);
            ins.setLong(5, schoolId);
            if (defaultFeeCatalogId != null && defaultFeeCatalogId > 0) {
                ins.setLong(6, defaultFeeCatalogId);
            } else {
                ins.setNull(6, Types.BIGINT);
            }
            ins.setLong(7, actorUserId);
            return readInsertedId(ins);
        }
    }

    private static String extractFieldValue(
            FormFieldDefinition field, String paramName, Map<String, String> params) {
        String type = field.type() == null ? "text" : field.type().toLowerCase(Locale.ROOT);
        return switch (type) {
            case "checkbox", "attestation" -> {
                String raw = params.get(paramName);
                yield ("true".equalsIgnoreCase(raw) || "yes".equalsIgnoreCase(raw) || "on".equalsIgnoreCase(raw))
                        ? "true"
                        : "false";
            }
            case "yes_no" -> {
                String raw = params.get(paramName);
                if ("yes".equalsIgnoreCase(raw)) {
                    yield "yes";
                }
                if ("no".equalsIgnoreCase(raw)) {
                    yield "no";
                }
                yield "";
            }
            case "emergency_contact" -> {
                String direct = trimToEmpty(params.get(paramName), 240);
                if (!direct.isEmpty()) {
                    yield direct;
                }
                String name = trimToEmpty(params.get(paramName + "_name"), 120);
                String phone = trimToEmpty(params.get(paramName + "_phone"), 40);
                if (name.isEmpty() && phone.isEmpty()) {
                    yield "";
                }
                yield phone.isEmpty() ? name : (name.isEmpty() ? phone : name + " (" + phone + ")");
            }
            default -> trimToEmpty(params.get(paramName), 500);
        };
    }

    private static String formatAnswerDisplay(String fieldType, Object value) {
        String raw = value == null ? "" : value.toString().trim();
        String type = fieldType == null ? "text" : fieldType.toLowerCase(Locale.ROOT);
        return switch (type) {
            case "checkbox", "attestation" -> "true".equalsIgnoreCase(raw) ? "Agreed / Checked" : "Not checked";
            case "yes_no" -> "yes".equalsIgnoreCase(raw) ? "Yes" : ("no".equalsIgnoreCase(raw) ? "No" : raw);
            default -> raw;
        };
    }

    public static List<String> parseGradeLevelsCsv(String csv) {
        if (csv == null || csv.isBlank()) {
            return List.of();
        }
        List<String> raw = new ArrayList<>();
        for (String part : csv.split("[,\\s]+")) {
            if (!part.isBlank()) {
                raw.add(part.trim());
            }
        }
        return normalizeGrades(raw);
    }

    private static List<String> normalizeGrades(List<String> raw) {
        if (raw == null || raw.isEmpty()) {
            return List.of();
        }
        Set<String> out = new LinkedHashSet<>();
        for (String item : raw) {
            if (item == null || item.isBlank()) {
                continue;
            }
            String up = item.trim().toUpperCase(Locale.ROOT);
            if (up.length() == 1 && Character.isDigit(up.charAt(0))) {
                up = "0" + up;
            } else if ("K".equals(up)) {
                up = "KG";
            }
            if (VALID_GRADES.contains(up)) {
                out.add(up);
            }
        }
        return List.copyOf(out);
    }

    private static List<String> parseGradeLevels(String json) {
        if (json == null || json.isBlank()) {
            return List.of();
        }
        try {
            JsonNode root = JSON.readTree(json);
            if (root == null || !root.isArray()) {
                return List.of();
            }
            List<String> out = new ArrayList<>();
            for (JsonNode n : root) {
                if (n != null && n.isString() && !n.asString().isBlank()) {
                    out.add(n.asString().trim().toUpperCase(Locale.ROOT));
                }
            }
            return normalizeGrades(out);
        } catch (RuntimeException ex) {
            return List.of();
        }
    }

    private static Map<String, Object> parseResponsesMap(String json) {
        if (json == null || json.isBlank()) {
            return Map.of();
        }
        try {
            Map<String, Object> parsed = JSON.readValue(json, MAP_TYPE);
            return parsed == null ? Map.of() : parsed;
        } catch (RuntimeException ex) {
            return Map.of();
        }
    }

    private static String normalizeLanguage(String raw) {
        if (raw == null || raw.isBlank()) {
            return "en";
        }
        String lower = raw.trim().toLowerCase(Locale.ROOT);
        return PublicOlrService.SUPPORTED_LANGUAGES.contains(lower) ? lower : "en";
    }

    private static String trimToEmpty(String raw, int maxLen) {
        if (raw == null) {
            return "";
        }
        String t = raw.trim();
        return t.length() > maxLen ? t.substring(0, maxLen) : t;
    }

    private static Long nullableLong(ResultSet rs, String col) throws SQLException {
        long v = rs.getLong(col);
        return rs.wasNull() ? null : v;
    }

    private static Timestamp toUtcTimestamp(Instant instant) {
        return Timestamp.valueOf(LocalDateTime.ofInstant(instant, ZoneOffset.UTC));
    }

    private static Instant toUtcInstant(Timestamp ts) {
        return ts == null ? null : ts.toLocalDateTime().toInstant(ZoneOffset.UTC);
    }

    private static long readInsertedId(PreparedStatement ps) throws SQLException {
        boolean hasResult = ps.execute();
        while (true) {
            if (hasResult) {
                try (ResultSet rs = ps.getResultSet()) {
                    if (rs.next()) {
                        return rs.getLong(1);
                    }
                }
            } else if (ps.getUpdateCount() == -1) {
                throw new SQLException("INSERT did not return SCOPE_IDENTITY()");
            }
            hasResult = ps.getMoreResults();
        }
    }

    private static String sha256Hex(String input) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(md.digest(input.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 unavailable", ex);
        }
    }
}
