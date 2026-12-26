package org.hydrogen.domain.sped;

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
import java.util.Comparator;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import javax.sql.DataSource;
import org.hydrogen.db.audit.ActorContextConnection;
import org.hydrogen.domain.forms.DigitalFormModels.FormFieldDefinition;
import org.hydrogen.domain.forms.DigitalFormModels.LocalizedFormCopy;
import org.hydrogen.domain.forms.DigitalFormTemplateService;
import org.hydrogen.domain.portals.PortalAccessService;
import org.hydrogen.domain.portals.PortalAccessService.AccessDecision;
import org.hydrogen.domain.portals.PortalAccessService.ViewerRole;
import org.hydrogen.domain.sped.SpedComplianceDocumentService.StudentRightsContext;
import org.springframework.jdbc.core.simple.JdbcClient;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

/**
 * Custom Visual Form Designer attachments and portal electronic signing for IEP &amp; Section 504 plans ({@code V100}).
 *
 * <p>Enforces the strict 3-tier Special Education boundary for staff reads/writes ({@link SpedAccessService}:
 * Tier 1 general-education teachers receive zero access) and enforces {@link PortalAccessService} custody,
 * {@code no_contact}, and IDEA/FERPA Age-18 Transfer of Rights gates for portal reads and electronic signing.
 */
public class SpedCustomFormService {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final TypeReference<Map<String, Object>> MAP_TYPE = new TypeReference<>() {};
    private static final HexFormat LOWER_HEX = HexFormat.of();

    private final SpedAccessService accessService;
    private final PortalAccessService portalAccessService;
    private final SpedComplianceDocumentService complianceDocumentService;
    private final SpedDistrictSettingsService settingsService;
    private final Clock clock;

    public SpedCustomFormService(
            SpedAccessService accessService,
            PortalAccessService portalAccessService,
            SpedComplianceDocumentService complianceDocumentService,
            SpedDistrictSettingsService settingsService) {
        this(accessService, portalAccessService, complianceDocumentService, settingsService, Clock.systemUTC());
    }

    public SpedCustomFormService(
            SpedAccessService accessService,
            PortalAccessService portalAccessService,
            SpedComplianceDocumentService complianceDocumentService,
            SpedDistrictSettingsService settingsService,
            Clock clock) {
        this.accessService = Objects.requireNonNull(accessService, "accessService");
        this.portalAccessService = portalAccessService != null ? portalAccessService : new PortalAccessService();
        this.complianceDocumentService = Objects.requireNonNull(
                complianceDocumentService, "complianceDocumentService");
        this.settingsService = Objects.requireNonNull(settingsService, "settingsService");
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    // ---- Immutable View & Command Models ---------------------------------------------------------------

    /** Single rendered field label + answer line for display in SpEd workspace or Family Portal. */
    public record SpedFormAnswerLine(String fieldKey, String label, String value) {}

    /** Active Visual Form Designer template option attachable to an IEP or 504 plan. */
    public record SpedAttachableFormOption(
            long templateId,
            String templateKey,
            String title,
            String body,
            String category,
            String signerAudience,
            int versionNumber,
            boolean spedRecommended,
            List<FormFieldDefinition> fields,
            Map<String, LocalizedFormCopy> labelsByLanguage) {

        public SpedAttachableFormOption {
            fields = fields == null ? List.of() : List.copyOf(fields);
            labelsByLanguage = labelsByLanguage == null ? Map.of() : Map.copyOf(labelsByLanguage);
        }

        public String fieldLabel(String fieldKey) {
            LocalizedFormCopy en = labelsByLanguage.get("en");
            if (en != null && en.fieldLabels().containsKey(fieldKey)) {
                String lbl = en.fieldLabels().get(fieldKey);
                if (lbl != null && !lbl.isBlank()) {
                    return lbl;
                }
            }
            return fieldKey;
        }
    }

    /** Custom Visual Form Designer record attached to a student's IEP or Section 504 workspace. */
    public record SpedPlanFormView(
            long id,
            long studentId,
            Long supportPlanId,
            long templateId,
            String templateKey,
            String title,
            String body,
            String category,
            int templateVersion,
            String status,
            boolean shareWithFamily,
            String staffNotes,
            String createdByName,
            String signedByName,
            String signerRole,
            Instant signedAt,
            String contentSha256,
            Instant createdAt,
            List<FormFieldDefinition> fields,
            Map<String, LocalizedFormCopy> labelsByLanguage,
            List<SpedFormAnswerLine> answers) {

        public SpedPlanFormView {
            fields = fields == null ? List.of() : List.copyOf(fields);
            labelsByLanguage = labelsByLanguage == null ? Map.of() : Map.copyOf(labelsByLanguage);
            answers = answers == null ? List.of() : List.copyOf(answers);
        }

        public String fieldLabel(String fieldKey) {
            LocalizedFormCopy en = labelsByLanguage.get("en");
            if (en != null && en.fieldLabels().containsKey(fieldKey)) {
                String lbl = en.fieldLabels().get(fieldKey);
                if (lbl != null && !lbl.isBlank()) {
                    return lbl;
                }
            }
            return fieldKey;
        }

        public String statusLabel() {
            return switch (status == null ? "" : status) {
                case "draft" -> "Draft";
                case "awaiting_family" -> "Awaiting family signature";
                case "completed" -> "Completed by staff";
                case "signed" -> "Signed";
                default -> status == null ? "Draft" : status;
            };
        }

        public boolean isSigned() {
            return "signed".equals(status);
        }
    }

    public record AttachSpedFormCommand(
            long studentId,
            Long supportPlanId,
            long templateId,
            boolean shareWithFamily,
            String staffNotes,
            Map<String, String> fieldValues) {}

    public record SignSpedPortalFormCommand(
            long studentId,
            long formId,
            String typedSignatureName,
            Map<String, String> fieldValues) {}

    // ---- Staff Queries & Mutations (Tier 2+ Only) ------------------------------------------------------

    /** Lists all active Visual Form Designer templates, sorting IEP/504/Evaluation presets first. */
    public List<SpedAttachableFormOption> listAttachableTemplates(DataSource ds) {
        Objects.requireNonNull(ds, "ds");
        List<SpedAttachableFormOption> list = JdbcClient.create(ds).sql("""
                        SELECT id, template_key, category, signer_audience, version_number,
                               fields_schema_json, labels_json
                        FROM dbo.digital_form_templates
                        WHERE active = 1
                        ORDER BY id ASC
                        """)
                .query((rs, n) -> {
                    String key = rs.getString("template_key");
                    Map<String, LocalizedFormCopy> labels =
                            DigitalFormTemplateService.parseLabelsJson(rs.getString("labels_json"));
                    List<FormFieldDefinition> fields =
                            DigitalFormTemplateService.parseFieldsSchema(rs.getString("fields_schema_json"));
                    LocalizedFormCopy en = labels.get("en");
                    String title = (en != null && en.title() != null && !en.title().isBlank()) ? en.title() : key;
                    String body = (en != null && en.body() != null) ? en.body() : "";
                    boolean spedRecommended = isSpedTemplateKey(key, title);
                    return new SpedAttachableFormOption(
                            rs.getLong("id"),
                            key,
                            title,
                            body,
                            rs.getString("category"),
                            rs.getString("signer_audience"),
                            rs.getInt("version_number"),
                            spedRecommended,
                            fields,
                            labels);
                })
                .list();
        return list.stream()
                .sorted(Comparator.comparing((SpedAttachableFormOption o) -> !o.spedRecommended())
                        .thenComparing(SpedAttachableFormOption::title, String.CASE_INSENSITIVE_ORDER))
                .toList();
    }

    /** Lists custom Visual Form Designer forms attached to a student's SpEd workspace (Tier 2+ only). */
    public List<SpedPlanFormView> listFormsForStudent(
            DataSource ds, long actorUserId, long studentId, Long supportPlanId) {
        Objects.requireNonNull(ds, "ds");
        SpedAccessDecision access = accessService.evaluateStudentAccess(ds, actorUserId, studentId);
        if (!access.tier().canViewFullPlan()) {
            throw new SpedAccessDeniedException("Full Special Education access required to view custom plan forms.");
        }
        return queryStudentForms(ds, studentId, supportPlanId, false);
    }

    /** Attaches a Visual Form Designer template to a student's IEP/504 plan or SpEd workspace. */
    public SpedPlanFormView attachForm(DataSource ds, long actorUserId, AttachSpedFormCommand cmd) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(cmd, "cmd");
        SpedAccessDecision access = accessService.evaluateStudentAccess(ds, actorUserId, cmd.studentId());
        if (!access.tier().canViewFullPlan() || (!access.canManageIep() && !access.canManage504())) {
            throw new SpedAccessDeniedException("IEP or Section 504 management role required to attach custom forms.");
        }

        SpedAttachableFormOption tpl = listAttachableTemplates(ds).stream()
                .filter(t -> t.templateId() == cmd.templateId())
                .findFirst()
                .orElseThrow(() -> new SpedValidationException("Selected form template was not found or is inactive."));

        if (cmd.supportPlanId() != null && cmd.supportPlanId() > 0) {
            Integer exists = JdbcClient.create(ds)
                    .sql("SELECT COUNT(*) FROM dbo.support_plans WHERE id = ? AND student_id = ?")
                    .params(cmd.supportPlanId(), cmd.studentId())
                    .query(Integer.class)
                    .single();
            if (exists == null || exists == 0) {
                throw new SpedNotFoundException("Support plan " + cmd.supportPlanId() + " not found for student.");
            }
        }

        Map<String, Object> answers = extractFieldValues(tpl.fields(), cmd.fieldValues());
        String status = cmd.shareWithFamily()
                ? "awaiting_family"
                : (answers.isEmpty() ? "draft" : "completed");
        String notes = clean(cmd.staffNotes(), 1000);
        String responsesJson = JSON.writeValueAsString(answers);
        Timestamp nowUtc = Timestamp.valueOf(LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC));

        long newId;
        try {
            newId = new ActorContextConnection(ds).callAs(actorUserId, conn -> {
                try (PreparedStatement ps = conn.prepareStatement("""
                        INSERT INTO dbo.sped_plan_forms (
                            student_id, support_plan_id, template_id, template_version,
                            status, share_with_family, responses_json, staff_notes,
                            created_by_user_id, created_at, updated_at
                        )
                        VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?);
                        SELECT CAST(SCOPE_IDENTITY() AS BIGINT);
                        """)) {
                    ps.setLong(1, cmd.studentId());
                    if (cmd.supportPlanId() != null && cmd.supportPlanId() > 0) {
                        ps.setLong(2, cmd.supportPlanId());
                    } else {
                        ps.setNull(2, Types.BIGINT);
                    }
                    ps.setLong(3, tpl.templateId());
                    ps.setInt(4, tpl.versionNumber());
                    ps.setString(5, status);
                    ps.setBoolean(6, cmd.shareWithFamily());
                    ps.setString(7, responsesJson);
                    if (notes != null) {
                        ps.setString(8, notes);
                    } else {
                        ps.setNull(8, Types.NVARCHAR);
                    }
                    if (actorUserId > 0) {
                        ps.setLong(9, actorUserId);
                    } else {
                        ps.setNull(9, Types.BIGINT);
                    }
                    ps.setTimestamp(10, nowUtc);
                    ps.setTimestamp(11, nowUtc);
                    boolean hasResult = ps.execute();
                    while (!hasResult) {
                        if (ps.getUpdateCount() == -1) {
                            throw new IllegalStateException("INSERT INTO dbo.sped_plan_forms returned no id");
                        }
                        hasResult = ps.getMoreResults();
                    }
                    try (ResultSet rs = ps.getResultSet()) {
                        if (rs == null || !rs.next()) {
                            throw new IllegalStateException("INSERT INTO dbo.sped_plan_forms returned no id");
                        }
                        return rs.getLong(1);
                    }
                }
            });
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to attach custom SpEd form", ex);
        }

        return querySingleForm(ds, cmd.studentId(), newId)
                .orElseThrow(() -> new SpedNotFoundException("Attached SpEd form not found."));
    }

    /** Shares an attached form with the Family &amp; Adult-Student Portal for viewing/signing. */
    public SpedPlanFormView shareWithFamily(DataSource ds, long actorUserId, long studentId, long formId) {
        Objects.requireNonNull(ds, "ds");
        SpedAccessDecision access = accessService.evaluateStudentAccess(ds, actorUserId, studentId);
        if (!access.tier().canViewFullPlan() || (!access.canManageIep() && !access.canManage504())) {
            throw new SpedAccessDeniedException("IEP or Section 504 management role required to share custom forms.");
        }
        SpedPlanFormView existing = querySingleForm(ds, studentId, formId)
                .orElseThrow(() -> new SpedNotFoundException("Custom SpEd form " + formId + " not found."));
        String nextStatus = existing.isSigned() ? "signed" : "awaiting_family";
        Timestamp nowUtc = Timestamp.valueOf(LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC));
        try {
            new ActorContextConnection(ds).callAs(actorUserId, conn -> {
                try (PreparedStatement ps = conn.prepareStatement("""
                        UPDATE dbo.sped_plan_forms
                        SET share_with_family = 1,
                            status = ?,
                            updated_at = ?
                        WHERE id = ? AND student_id = ?
                        """)) {
                    ps.setString(1, nextStatus);
                    ps.setTimestamp(2, nowUtc);
                    ps.setLong(3, formId);
                    ps.setLong(4, studentId);
                    ps.executeUpdate();
                    return null;
                }
            });
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to share custom SpEd form with family portal", ex);
        }
        return querySingleForm(ds, studentId, formId)
                .orElseThrow(() -> new SpedNotFoundException("Custom SpEd form " + formId + " not found."));
    }

    // ---- Family & Adult-Student Portal Queries & Electronic Signing ------------------------------------

    /** Lists portal-shared custom IEP/504 forms for {@code studentId}, enforcing custody &amp; Age-18 gates. */
    public List<SpedPlanFormView> listPortalFormsForStudent(DataSource ds, long actorUserId, long studentId) {
        Objects.requireNonNull(ds, "ds");
        AccessDecision decision = portalAccessService.authorizeStudentAccess(ds, actorUserId, studentId);
        if (!decision.allowed()) {
            throw new SpedAccessDeniedException("Portal access denied for student " + studentId);
        }
        ensureNotNoContact(JdbcClient.create(ds), decision, studentId);
        return queryStudentForms(ds, studentId, null, true);
    }

    /**
     * Completes and electronically signs a portal-shared IEP/504 custom form, enforcing custody,
     * {@code no_contact}, district e-signature policy, and IDEA/FERPA Age-18 Transfer of Rights.
     */
    public SpedPlanFormView signPortalForm(DataSource ds, long actorUserId, SignSpedPortalFormCommand cmd) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(cmd, "cmd");
        AccessDecision decision = portalAccessService.authorizeStudentAccess(ds, actorUserId, cmd.studentId());
        if (!decision.allowed()) {
            throw new SpedAccessDeniedException("Portal access denied for student " + cmd.studentId());
        }
        JdbcClient jdbc = JdbcClient.create(ds);
        ensureNotNoContact(jdbc, decision, cmd.studentId());

        if (!settingsService.getSettings(ds).allowPortalEsignature()) {
            throw new SpedAccessDeniedException("Portal electronic signatures are disabled by district policy.");
        }

        StudentRightsContext rights = complianceDocumentService.loadStudentRightsContext(jdbc, cmd.studentId(), null);
        boolean age18Transferred = rights.adultStudent() && !rights.courtGuardianshipOnFile();
        String signerRole;
        if (age18Transferred) {
            if (decision.viewerRole() != ViewerRole.STUDENT) {
                throw new SpedAccessDeniedException(
                        "Educational decision-making rights have transferred to the adult student at age 18.");
            }
            signerRole = "adult_student";
        } else {
            if (decision.viewerRole() != ViewerRole.GUARDIAN
                    || decision.guardianId() == null
                    || !complianceDocumentService.guardianHasLegalSigningRights(
                            jdbc, cmd.studentId(), decision.guardianId())) {
                throw new SpedAccessDeniedException("Guardian does not have legal signing authority for this student.");
            }
            signerRole = "guardian";
        }

        String typedName = clean(cmd.typedSignatureName(), 200);
        if (typedName == null || typedName.length() < 2) {
            throw new SpedValidationException("Please type your full legal name to sign this form.");
        }

        SpedPlanFormView existing = querySingleForm(ds, cmd.studentId(), cmd.formId())
                .orElseThrow(() -> new SpedNotFoundException("Custom SpEd form not found."));
        if (!existing.shareWithFamily()) {
            throw new SpedAccessDeniedException("This form has not been shared with the family portal.");
        }
        if (existing.isSigned()) {
            throw new SpedValidationException("This form has already been signed.");
        }

        Map<String, Object> mergedAnswers = new LinkedHashMap<>();
        for (SpedFormAnswerLine existingLine : existing.answers()) {
            mergedAnswers.put(existingLine.fieldKey(), existingLine.value());
        }
        Map<String, Object> submitted = extractFieldValues(existing.fields(), cmd.fieldValues());
        mergedAnswers.putAll(submitted);

        // Enforce required fields on portal signature submission.
        for (FormFieldDefinition field : existing.fields()) {
            if (!field.required()) {
                continue;
            }
            Object v = mergedAnswers.get(field.key());
            if (v == null || v.toString().isBlank() || ("attestation".equalsIgnoreCase(field.type()) && !"true".equalsIgnoreCase(v.toString()))) {
                throw new SpedValidationException("Please complete required field: " + existing.fieldLabel(field.key()));
            }
        }

        String responsesJson = JSON.writeValueAsString(mergedAnswers);
        String canonicalPayload = existing.id() + "|" + existing.studentId() + "|" + existing.templateKey()
                + "|v" + existing.templateVersion() + "|" + signerRole + "|" + typedName + "|" + responsesJson;
        String digestHex = sha256Hex(canonicalPayload);
        Timestamp nowUtc = Timestamp.valueOf(LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC));

        try {
            new ActorContextConnection(ds).callAs(actorUserId, conn -> {
                try (PreparedStatement ps = conn.prepareStatement("""
                        UPDATE dbo.sped_plan_forms
                        SET status = N'signed',
                            responses_json = ?,
                            signed_by_user_id = ?,
                            signed_by_name = ?,
                            signer_role = ?,
                            signed_at = ?,
                            content_sha256 = ?,
                            updated_at = ?
                        WHERE id = ? AND student_id = ? AND share_with_family = 1 AND status <> N'signed'
                        """)) {
                    ps.setString(1, responsesJson);
                    ps.setLong(2, actorUserId);
                    ps.setString(3, typedName);
                    ps.setString(4, signerRole);
                    ps.setTimestamp(5, nowUtc);
                    ps.setString(6, digestHex);
                    ps.setTimestamp(7, nowUtc);
                    ps.setLong(8, cmd.formId());
                    ps.setLong(9, cmd.studentId());
                    int updated = ps.executeUpdate();
                    if (updated == 0) {
                        throw new SpedValidationException("This form could not be signed or was already signed.");
                    }
                    return null;
                }
            });
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to sign custom SpEd form", ex);
        }

        return querySingleForm(ds, cmd.studentId(), cmd.formId())
                .orElseThrow(() -> new SpedNotFoundException("Signed SpEd form not found."));
    }

    // ---- Internal Query & Parsing Helpers --------------------------------------------------------------

    private void ensureNotNoContact(JdbcClient jdbc, AccessDecision decision, long studentId) {
        if (decision.viewerRole() == ViewerRole.GUARDIAN && decision.guardianId() != null) {
            String rawFlags = jdbc.sql("""
                            SELECT TOP (1) flags_json
                            FROM dbo.student_guardians
                            WHERE student_id = ? AND guardian_id = ? AND ended_at IS NULL
                            ORDER BY id DESC
                            """)
                    .params(studentId, decision.guardianId())
                    .query(String.class)
                    .optional()
                    .orElse(null);
            if (SpedComplianceDocumentService.containsNoContactFlag(rawFlags)) {
                throw new SpedAccessDeniedException("Portal access denied due to no_contact restriction.");
            }
        }
    }

    private List<SpedPlanFormView> queryStudentForms(
            DataSource ds, long studentId, Long supportPlanId, boolean portalSharedOnly) {
        StringBuilder sql = new StringBuilder("""
                SELECT f.id, f.student_id, f.support_plan_id, f.template_id, f.template_version,
                       f.status, f.share_with_family, f.responses_json, f.staff_notes,
                       f.signed_by_name, f.signer_role, f.signed_at, f.content_sha256, f.created_at,
                       cu.display_name AS created_by_display_name,
                       cu.email AS created_by_email,
                       t.template_key, t.category, t.fields_schema_json, t.labels_json
                FROM dbo.sped_plan_forms AS f
                JOIN dbo.digital_form_templates AS t ON t.id = f.template_id
                LEFT JOIN dbo.users AS cu ON cu.id = f.created_by_user_id
                WHERE f.student_id = ?
                """);
        List<Object> params = new ArrayList<>();
        params.add(studentId);
        if (supportPlanId != null && supportPlanId > 0) {
            sql.append(" AND (f.support_plan_id = ? OR f.support_plan_id IS NULL)");
            params.add(supportPlanId);
        }
        if (portalSharedOnly) {
            sql.append(" AND f.share_with_family = 1");
        }
        sql.append(" ORDER BY CASE WHEN f.status = N'awaiting_family' THEN 0 WHEN f.status = N'draft' THEN 1 ELSE 2 END, f.id DESC");

        var spec = JdbcClient.create(ds).sql(sql.toString());
        for (Object p : params) {
            spec = spec.param(p);
        }
        return spec.query((rs, n) -> mapFormRow(rs)).list();
    }

    private java.util.Optional<SpedPlanFormView> querySingleForm(DataSource ds, long studentId, long formId) {
        return JdbcClient.create(ds).sql("""
                        SELECT f.id, f.student_id, f.support_plan_id, f.template_id, f.template_version,
                               f.status, f.share_with_family, f.responses_json, f.staff_notes,
                               f.signed_by_name, f.signer_role, f.signed_at, f.content_sha256, f.created_at,
                               cu.display_name AS created_by_display_name,
                               cu.email AS created_by_email,
                               t.template_key, t.category, t.fields_schema_json, t.labels_json
                        FROM dbo.sped_plan_forms AS f
                        JOIN dbo.digital_form_templates AS t ON t.id = f.template_id
                        LEFT JOIN dbo.users AS cu ON cu.id = f.created_by_user_id
                        WHERE f.student_id = ? AND f.id = ?
                        """)
                .params(studentId, formId)
                .query((rs, n) -> mapFormRow(rs))
                .optional();
    }

    private static SpedPlanFormView mapFormRow(ResultSet rs) throws SQLException {
        String key = rs.getString("template_key");
        Map<String, LocalizedFormCopy> labels =
                DigitalFormTemplateService.parseLabelsJson(rs.getString("labels_json"));
        List<FormFieldDefinition> fields =
                DigitalFormTemplateService.parseFieldsSchema(rs.getString("fields_schema_json"));
        LocalizedFormCopy en = labels.get("en");
        String title = (en != null && en.title() != null && !en.title().isBlank()) ? en.title() : key;
        String body = (en != null && en.body() != null) ? en.body() : "";
        Map<String, Object> parsed = parseJsonMap(rs.getString("responses_json"));
        List<SpedFormAnswerLine> answers = new ArrayList<>();
        for (FormFieldDefinition field : fields) {
            Object rawVal = parsed.get(field.key());
            if (rawVal == null || rawVal.toString().isBlank()) {
                continue;
            }
            String lbl = (en != null && en.fieldLabels().containsKey(field.key()))
                    ? en.fieldLabels().get(field.key())
                    : field.key();
            answers.add(new SpedFormAnswerLine(field.key(), lbl, formatAnswer(field.type(), rawVal)));
        }
        String disp = rs.getString("created_by_display_name");
        String email = rs.getString("created_by_email");
        String createdBy = (disp != null && !disp.isBlank())
                ? disp
                : (email != null && !email.isBlank() ? email : "Special Ed Staff");
        long spRaw = rs.getLong("support_plan_id");
        Long supportPlanId = rs.wasNull() ? null : spRaw;
        return new SpedPlanFormView(
                rs.getLong("id"),
                rs.getLong("student_id"),
                supportPlanId,
                rs.getLong("template_id"),
                key,
                title,
                body,
                rs.getString("category"),
                rs.getInt("template_version"),
                rs.getString("status"),
                rs.getBoolean("share_with_family"),
                rs.getString("staff_notes"),
                createdBy,
                rs.getString("signed_by_name"),
                rs.getString("signer_role"),
                toUtcInstant(rs.getTimestamp("signed_at")),
                rs.getString("content_sha256"),
                toUtcInstant(rs.getTimestamp("created_at")),
                fields,
                labels,
                answers);
    }

    private static Map<String, Object> extractFieldValues(
            List<FormFieldDefinition> fields, Map<String, String> rawParams) {
        Map<String, Object> out = new LinkedHashMap<>();
        if (fields == null || rawParams == null || rawParams.isEmpty()) {
            return out;
        }
        for (FormFieldDefinition field : fields) {
            String raw = rawParams.get("field_" + field.key());
            if (raw == null) {
                raw = rawParams.get(field.key());
            }
            if (raw == null) {
                continue;
            }
            String trimmed = raw.trim();
            if (trimmed.isEmpty()) {
                continue;
            }
            if ("attestation".equalsIgnoreCase(field.type())) {
                if ("true".equalsIgnoreCase(trimmed) || "on".equalsIgnoreCase(trimmed) || "1".equals(trimmed) || "yes".equalsIgnoreCase(trimmed)) {
                    out.put(field.key(), true);
                }
            } else {
                out.put(field.key(), trimmed.length() > 2000 ? trimmed.substring(0, 2000) : trimmed);
            }
        }
        return out;
    }

    private static boolean isSpedTemplateKey(String key, String title) {
        String hay = ((key == null ? "" : key) + " " + (title == null ? "" : title)).toLowerCase(Locale.ROOT);
        return hay.contains("iep")
                || hay.contains("504")
                || hay.contains("sped")
                || hay.contains("eval")
                || hay.contains("special ed")
                || hay.contains("accommodation");
    }

    private static Map<String, Object> parseJsonMap(String json) {
        if (json == null || json.isBlank()) {
            return Map.of();
        }
        try {
            Map<String, Object> m = JSON.readValue(json, MAP_TYPE);
            return m == null ? Map.of() : m;
        } catch (RuntimeException ex) {
            return Map.of();
        }
    }

    private static String formatAnswer(String fieldType, Object rawVal) {
        String s = rawVal.toString().trim();
        if ("attestation".equalsIgnoreCase(fieldType)) {
            return "true".equalsIgnoreCase(s) ? "Confirmed" : "Not confirmed";
        }
        if ("yes_no".equalsIgnoreCase(fieldType)) {
            if ("yes".equalsIgnoreCase(s) || "true".equalsIgnoreCase(s)) {
                return "Yes";
            }
            if ("no".equalsIgnoreCase(s) || "false".equalsIgnoreCase(s)) {
                return "No";
            }
        }
        return s;
    }

    private static Instant toUtcInstant(Timestamp ts) {
        return ts == null ? null : ts.toLocalDateTime().toInstant(ZoneOffset.UTC);
    }

    private static String clean(String raw, int maxLen) {
        if (raw == null) {
            return null;
        }
        String trimmed = raw.trim();
        if (trimmed.isEmpty()) {
            return null;
        }
        return trimmed.length() > maxLen ? trimmed.substring(0, maxLen) : trimmed;
    }

    private static String sha256Hex(String input) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(input.getBytes(StandardCharsets.UTF_8));
            return LOWER_HEX.formatHex(digest);
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 unavailable", ex);
        }
    }
}
