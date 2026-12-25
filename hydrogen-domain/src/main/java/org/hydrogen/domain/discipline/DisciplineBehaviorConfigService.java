package org.hydrogen.domain.discipline;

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
import java.util.LinkedHashMap;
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
import org.springframework.jdbc.core.simple.JdbcClient;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

/**
 * Domain service for customizable Behavior Quick-Chips ({@code dbo.discipline_behavior_chips}),
 * conditional Visual Form Designer triggers ({@code dbo.discipline_form_triggers}), and attached
 * incident form responses ({@code dbo.discipline_incident_forms}) ({@code V099}).
 */
public class DisciplineBehaviorConfigService {

    public static final Set<String> VALID_TRIGGER_KINDS =
            Set.of("behavior", "location", "severity", "manual_only");

    public static final List<String> DEFAULT_ALREADY_TRIED_STRATEGIES = List.of(
            "Verbal redirect",
            "Seat / proximity change",
            "Cool-down / break pass",
            "1-on-1 check-in",
            "Messaged family");

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final TypeReference<Map<String, Object>> MAP_TYPE = new TypeReference<>() {};

    private final Clock clock;

    public DisciplineBehaviorConfigService() {
        this(Clock.systemUTC());
    }

    public DisciplineBehaviorConfigService(Clock clock) {
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    // ---- Immutable view models -------------------------------------------------------------------------

    /** Plain-English teacher quick-chip mapped silently to an MSDS behavior code. */
    public record BehaviorChip(
            long id,
            Long schoolId,
            String schoolName,
            String severityTier,
            String label,
            String msdsBehaviorCode,
            int sortOrder,
            boolean builtInDefault) {

        public String msdsBehaviorLabel() {
            return DisciplineTaxonomy.label(DisciplineTaxonomy.BEHAVIORS, msdsBehaviorCode);
        }

        public String severityLabel() {
            return DisciplineTaxonomy.label(DisciplineTaxonomy.SEVERITIES, severityTier);
        }
    }

    /** Conditional Visual Form Designer template triggered on behavior intake or attached by admin. */
    public record FormTriggerRule(
            long id,
            Long schoolId,
            String schoolName,
            long templateId,
            String templateKey,
            String formTitle,
            String formBody,
            String category,
            int templateVersion,
            String triggerKind,
            String triggerValue,
            boolean requiredOnIntake,
            int sortOrder,
            List<FormFieldDefinition> fields,
            Map<String, LocalizedFormCopy> labelsByLanguage) {

        public FormTriggerRule {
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

        public String triggerSummary() {
            return switch (triggerKind) {
                case "behavior" -> "When behavior is " + DisciplineTaxonomy.label(DisciplineTaxonomy.BEHAVIORS, triggerValue);
                case "location" -> "When location is " + DisciplineTaxonomy.label(DisciplineTaxonomy.LOCATIONS, triggerValue);
                case "severity" -> "When severity is " + DisciplineTaxonomy.label(DisciplineTaxonomy.SEVERITIES, triggerValue);
                default -> "Manual admin attachment only";
            };
        }

        public boolean matchesIncident(String behaviorCode, String locationCode, String severity) {
            if ("behavior".equals(triggerKind)) {
                return triggerValue != null && triggerValue.equalsIgnoreCase(behaviorCode);
            }
            if ("location".equals(triggerKind)) {
                return triggerValue != null && triggerValue.equalsIgnoreCase(locationCode);
            }
            if ("severity".equals(triggerKind)) {
                return triggerValue != null && triggerValue.equalsIgnoreCase(severity);
            }
            return false;
        }
    }

    /** Formatted field answer rendered on {@code /discipline/{id}} for an attached custom form. */
    public record IncidentFormAnswerLine(String fieldKey, String label, String displayValue) {}

    /** Completed or attached custom Visual Form Designer record on an incident. */
    public record IncidentFormResponseView(
            long id,
            long incidentId,
            long templateId,
            String templateKey,
            String formTitle,
            String category,
            int templateVersion,
            String triggerSource,
            String status,
            String completedByName,
            Instant completedAt,
            List<IncidentFormAnswerLine> answers) {

        public IncidentFormResponseView {
            answers = answers == null ? List.of() : List.copyOf(answers);
        }
    }

    /** Active Visual Form Designer template option for admin trigger settings or manual attachment. */
    public record AttachableFormOption(
            long templateId,
            String templateKey,
            String title,
            String body,
            String category,
            int versionNumber,
            List<FormFieldDefinition> fields,
            Map<String, LocalizedFormCopy> labelsByLanguage) {

        public AttachableFormOption {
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

    // ---- Built-in defaults when a district/school has not customized chips yet -------------------------

    public static List<BehaviorChip> defaultChips() {
        return List.of(
                // Minor (classroom-managed)
                new BehaviorChip(-1, null, "District default", "minor", "Classroom disruption", "disruption", 10, true),
                new BehaviorChip(-2, null, "District default", "minor", "Phone / tech misuse", "technology_misuse", 20, true),
                new BehaviorChip(-3, null, "District default", "minor", "Tardy / skipping", "truancy_skipping", 30, true),
                new BehaviorChip(-4, null, "District default", "minor", "Refusal / non-compliance", "insubordination", 40, true),
                new BehaviorChip(-5, null, "District default", "minor", "Minor peer conflict", "other", 50, true),
                // Major (send to dean / admin)
                new BehaviorChip(-11, null, "District default", "major", "Bullying / harassment", "bullying_harassment", 10, true),
                new BehaviorChip(-12, null, "District default", "major", "Physical aggression", "physical_aggression", 20, true),
                new BehaviorChip(-13, null, "District default", "major", "Fighting", "fighting", 30, true),
                new BehaviorChip(-14, null, "District default", "major", "Vandalism / property damage", "vandalism", 40, true),
                new BehaviorChip(-15, null, "District default", "major", "Theft", "theft", 50, true),
                new BehaviorChip(-16, null, "District default", "major", "Vaping / tobacco", "substance_tobacco_vape", 60, true),
                new BehaviorChip(-17, null, "District default", "major", "Defiance / walk-out", "insubordination", 70, true),
                // Safety critical
                new BehaviorChip(-21, null, "District default", "safety_critical", "Weapon (non-firearm)", "weapon_non_firearm", 10, true),
                new BehaviorChip(-22, null, "District default", "safety_critical", "Firearm (mandatory report)", "weapon_firearm", 20, true),
                new BehaviorChip(-23, null, "District default", "safety_critical", "Controlled substance", "substance_drugs", 30, true),
                new BehaviorChip(-24, null, "District default", "safety_critical", "Alcohol violation", "substance_alcohol", 40, true));
    }

    // ---- Quick-Chip Queries & Mutations ----------------------------------------------------------------

    /**
     * Lists effective quick-chips for intake: school-specific chips if configured for {@code schoolId},
     * else district-wide custom chips, else {@link #defaultChips()}.
     */
    public List<BehaviorChip> listEffectiveChips(DataSource ds, Long schoolId) {
        Objects.requireNonNull(ds, "ds");
        List<BehaviorChip> saved = listConfiguredChips(ds, schoolId);
        if (!saved.isEmpty()) {
            return saved;
        }
        return defaultChips();
    }

    /** Lists stored custom chips (optional school filter; includes district-wide chips when schoolId != null). */
    public List<BehaviorChip> listConfiguredChips(DataSource ds, Long schoolId) {
        Objects.requireNonNull(ds, "ds");
        String sql = schoolId != null && schoolId > 0
                ? """
                  SELECT c.id, c.school_id, sc.name AS school_name, c.severity_tier,
                         c.label, c.msds_behavior_code, c.sort_order
                  FROM dbo.discipline_behavior_chips AS c
                  LEFT JOIN dbo.schools AS sc ON sc.id = c.school_id
                  WHERE c.active = 1 AND (c.school_id IS NULL OR c.school_id = ?)
                  ORDER BY CASE WHEN c.school_id IS NOT NULL THEN 0 ELSE 1 END,
                           c.severity_tier ASC, c.sort_order ASC, c.id ASC
                  """
                : """
                  SELECT c.id, c.school_id, sc.name AS school_name, c.severity_tier,
                         c.label, c.msds_behavior_code, c.sort_order
                  FROM dbo.discipline_behavior_chips AS c
                  LEFT JOIN dbo.schools AS sc ON sc.id = c.school_id
                  WHERE c.active = 1
                  ORDER BY c.school_id ASC, c.severity_tier ASC, c.sort_order ASC, c.id ASC
                  """;
        var spec = JdbcClient.create(ds).sql(sql);
        if (schoolId != null && schoolId > 0) {
            spec = spec.param(schoolId);
        }
        return spec.query((rs, n) -> new BehaviorChip(
                        rs.getLong("id"),
                        nullableLong(rs, "school_id"),
                        rs.getString("school_name") != null ? rs.getString("school_name") : "All schools",
                        rs.getString("severity_tier"),
                        rs.getString("label"),
                        rs.getString("msds_behavior_code"),
                        rs.getInt("sort_order"),
                        false))
                .list();
    }

    public long createChip(
            DataSource ds,
            long actorUserId,
            Long schoolId,
            String severityTier,
            String label,
            String msdsBehaviorCode,
            int sortOrder) {
        Objects.requireNonNull(ds, "ds");
        String cleanTier = requireInSet(severityTier, DisciplineTaxonomy.SEVERITIES.keySet(), "Severity tier");
        String cleanLabel = requireText(label, "Chip label", 80);
        String cleanCode = requireInSet(msdsBehaviorCode, DisciplineTaxonomy.BEHAVIORS.keySet(), "MSDS behavior code");
        int cleanOrder = sortOrder > 0 ? sortOrder : 100;
        try {
            return new ActorContextConnection(ds).callAs(actorUserId, conn -> {
                try (PreparedStatement ps = conn.prepareStatement("""
                        INSERT INTO dbo.discipline_behavior_chips (
                            school_id, severity_tier, label, msds_behavior_code, sort_order, active, created_by_user_id
                        )
                        VALUES (?, ?, ?, ?, ?, 1, ?);
                        SELECT CAST(SCOPE_IDENTITY() AS BIGINT);
                        """)) {
                    if (schoolId != null && schoolId > 0) {
                        ps.setLong(1, schoolId);
                    } else {
                        ps.setNull(1, Types.BIGINT);
                    }
                    ps.setString(2, cleanTier);
                    ps.setString(3, cleanLabel);
                    ps.setString(4, cleanCode);
                    ps.setInt(5, cleanOrder);
                    ps.setLong(6, actorUserId);
                    return readInsertedId(ps);
                }
            });
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to create behavior chip.", ex);
        }
    }

    public void deleteChip(DataSource ds, long actorUserId, long chipId) {
        Objects.requireNonNull(ds, "ds");
        try {
            new ActorContextConnection(ds).runAs(actorUserId, conn -> {
                try (PreparedStatement ps = conn.prepareStatement("""
                        UPDATE dbo.discipline_behavior_chips
                           SET active = 0, updated_at = SYSUTCDATETIME()
                         WHERE id = ?
                        """)) {
                    ps.setLong(1, chipId);
                    ps.executeUpdate();
                }
            });
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to archive behavior chip " + chipId, ex);
        }
    }

    // ---- Conditional Form Triggers ---------------------------------------------------------------------

    public List<FormTriggerRule> listActiveTriggers(DataSource ds, Long schoolId) {
        Objects.requireNonNull(ds, "ds");
        String sql = schoolId != null && schoolId > 0
                ? """
                  SELECT tr.id, tr.school_id, sc.name AS school_name, tr.template_id,
                         tr.trigger_kind, tr.trigger_value, tr.required_on_intake, tr.sort_order,
                         t.template_key, t.category, t.version_number, t.fields_schema_json, t.labels_json
                  FROM dbo.discipline_form_triggers AS tr
                  JOIN dbo.digital_form_templates AS t ON t.id = tr.template_id
                  LEFT JOIN dbo.schools AS sc ON sc.id = tr.school_id
                  WHERE tr.active = 1 AND t.active = 1
                    AND (tr.school_id IS NULL OR tr.school_id = ?)
                  ORDER BY tr.sort_order ASC, tr.id ASC
                  """
                : """
                  SELECT tr.id, tr.school_id, sc.name AS school_name, tr.template_id,
                         tr.trigger_kind, tr.trigger_value, tr.required_on_intake, tr.sort_order,
                         t.template_key, t.category, t.version_number, t.fields_schema_json, t.labels_json
                  FROM dbo.discipline_form_triggers AS tr
                  JOIN dbo.digital_form_templates AS t ON t.id = tr.template_id
                  LEFT JOIN dbo.schools AS sc ON sc.id = tr.school_id
                  WHERE tr.active = 1 AND t.active = 1
                  ORDER BY tr.sort_order ASC, tr.id ASC
                  """;
        var spec = JdbcClient.create(ds).sql(sql);
        if (schoolId != null && schoolId > 0) {
            spec = spec.param(schoolId);
        }
        return spec.query((rs, n) -> {
            String key = rs.getString("template_key");
            Map<String, LocalizedFormCopy> labels =
                    DigitalFormTemplateService.parseLabelsJson(rs.getString("labels_json"));
            LocalizedFormCopy en = labels.get("en");
            String title = (en != null && en.title() != null && !en.title().isBlank()) ? en.title() : key;
            String body = en != null && en.body() != null ? en.body() : "";
            return new FormTriggerRule(
                    rs.getLong("id"),
                    nullableLong(rs, "school_id"),
                    rs.getString("school_name") != null ? rs.getString("school_name") : "All schools",
                    rs.getLong("template_id"),
                    key,
                    title,
                    body,
                    rs.getString("category"),
                    rs.getInt("version_number"),
                    rs.getString("trigger_kind"),
                    rs.getString("trigger_value"),
                    rs.getBoolean("required_on_intake"),
                    rs.getInt("sort_order"),
                    DigitalFormTemplateService.parseFieldsSchema(rs.getString("fields_schema_json")),
                    labels);
        }).list();
    }

    public long createTrigger(
            DataSource ds,
            long actorUserId,
            Long schoolId,
            long templateId,
            String triggerKind,
            String triggerValue,
            boolean requiredOnIntake) {
        Objects.requireNonNull(ds, "ds");
        if (templateId <= 0) {
            throw new IllegalArgumentException("Choose a Visual Form Designer template.");
        }
        String cleanKind = requireInSet(triggerKind, VALID_TRIGGER_KINDS, "Trigger type");
        String cleanVal = null;
        if ("behavior".equals(cleanKind)) {
            cleanVal = requireInSet(triggerValue, DisciplineTaxonomy.BEHAVIORS.keySet(), "Behavior code");
        } else if ("location".equals(cleanKind)) {
            cleanVal = requireInSet(triggerValue, DisciplineTaxonomy.LOCATIONS.keySet(), "Location code");
        } else if ("severity".equals(cleanKind)) {
            cleanVal = requireInSet(triggerValue, DisciplineTaxonomy.SEVERITIES.keySet(), "Severity");
        }
        String finalVal = cleanVal;
        try {
            return new ActorContextConnection(ds).callAs(actorUserId, conn -> {
                try (PreparedStatement ps = conn.prepareStatement("""
                        INSERT INTO dbo.discipline_form_triggers (
                            school_id, template_id, trigger_kind, trigger_value,
                            required_on_intake, sort_order, active, created_by_user_id
                        )
                        VALUES (?, ?, ?, ?, ?, 100, 1, ?);
                        SELECT CAST(SCOPE_IDENTITY() AS BIGINT);
                        """)) {
                    if (schoolId != null && schoolId > 0) {
                        ps.setLong(1, schoolId);
                    } else {
                        ps.setNull(1, Types.BIGINT);
                    }
                    ps.setLong(2, templateId);
                    ps.setString(3, cleanKind);
                    if (finalVal == null) {
                        ps.setNull(4, Types.NVARCHAR);
                    } else {
                        ps.setString(4, finalVal);
                    }
                    ps.setBoolean(5, requiredOnIntake);
                    ps.setLong(6, actorUserId);
                    return readInsertedId(ps);
                }
            });
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to create discipline form trigger.", ex);
        }
    }

    public void deleteTrigger(DataSource ds, long actorUserId, long triggerId) {
        Objects.requireNonNull(ds, "ds");
        try {
            new ActorContextConnection(ds).runAs(actorUserId, conn -> {
                try (PreparedStatement ps = conn.prepareStatement("""
                        UPDATE dbo.discipline_form_triggers
                           SET active = 0, updated_at = SYSUTCDATETIME()
                         WHERE id = ?
                        """)) {
                    ps.setLong(1, triggerId);
                    ps.executeUpdate();
                }
            });
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to remove form trigger " + triggerId, ex);
        }
    }

    public List<AttachableFormOption> listAttachableTemplates(DataSource ds) {
        Objects.requireNonNull(ds, "ds");
        return JdbcClient.create(ds).sql("""
                        SELECT id, template_key, category, version_number, fields_schema_json, labels_json
                        FROM dbo.digital_form_templates
                        WHERE active = 1
                        ORDER BY category ASC, template_key ASC, id ASC
                        """)
                .query((rs, n) -> {
                    String key = rs.getString("template_key");
                    Map<String, LocalizedFormCopy> labels =
                            DigitalFormTemplateService.parseLabelsJson(rs.getString("labels_json"));
                    LocalizedFormCopy en = labels.get("en");
                    String title = (en != null && en.title() != null && !en.title().isBlank()) ? en.title() : key;
                    String body = en != null && en.body() != null ? en.body() : "";
                    return new AttachableFormOption(
                            rs.getLong("id"),
                            key,
                            title,
                            body,
                            rs.getString("category"),
                            rs.getInt("version_number"),
                            DigitalFormTemplateService.parseFieldsSchema(rs.getString("fields_schema_json")),
                            labels);
                })
                .list();
    }

    // ---- Incident Form Attachment & Retrieval ----------------------------------------------------------

    /**
     * Evaluates active conditional triggers for a newly logged incident and saves any matching
     * custom form responses submitted in {@code formParams} (keyed as {@code df_<templateId>_<fieldKey>}).
     */
    public int saveTriggeredIntakeForms(
            DataSource ds,
            long actorUserId,
            long incidentId,
            long schoolId,
            String behaviorCode,
            String locationCode,
            String severity,
            Map<String, String> formParams) {
        Objects.requireNonNull(ds, "ds");
        List<FormTriggerRule> triggers = listActiveTriggers(ds, schoolId);
        if (triggers.isEmpty()) {
            return 0;
        }
        Map<String, String> safeParams = formParams == null ? Map.of() : formParams;
        int saved = 0;
        Set<Long> seenTemplates = new java.util.LinkedHashSet<>();
        for (FormTriggerRule rule : triggers) {
            if (!rule.matchesIncident(behaviorCode, locationCode, severity) || !seenTemplates.add(rule.templateId())) {
                continue;
            }
            Map<String, Object> answers = extractAnswers(rule.templateId(), rule.fields(), safeParams);
            if (!answers.isEmpty() || rule.requiredOnIntake()) {
                insertIncidentForm(
                        ds,
                        actorUserId,
                        incidentId,
                        rule.templateId(),
                        rule.templateVersion(),
                        "auto_trigger",
                        answers.isEmpty() ? "pending" : "completed",
                        answers);
                saved++;
            }
        }
        return saved;
    }

    /** Attaches and saves a custom Visual Form Designer template directly onto an existing incident. */
    public long attachFormToIncident(
            DataSource ds,
            long actorUserId,
            long incidentId,
            long templateId,
            Map<String, String> formParams) {
        Objects.requireNonNull(ds, "ds");
        AttachableFormOption tpl = listAttachableTemplates(ds).stream()
                .filter(t -> t.templateId() == templateId)
                .findFirst()
                .orElseThrow(() -> new IllegalArgumentException("Selected form template was not found."));
        Map<String, Object> answers = extractAnswers(tpl.templateId(), tpl.fields(), formParams == null ? Map.of() : formParams);
        return insertIncidentForm(
                ds,
                actorUserId,
                incidentId,
                tpl.templateId(),
                tpl.versionNumber(),
                "admin_attached",
                "completed",
                answers);
    }

    public List<IncidentFormResponseView> listIncidentForms(DataSource ds, long incidentId) {
        Objects.requireNonNull(ds, "ds");
        if (incidentId <= 0) {
            return List.of();
        }
        return JdbcClient.create(ds).sql("""
                        SELECT f.id, f.incident_id, f.template_id, f.template_version,
                               f.trigger_source, f.status, f.responses_json, f.completed_at,
                               u.display_name AS completed_by_display_name,
                               u.email AS completed_by_email,
                               t.template_key, t.category, t.fields_schema_json, t.labels_json
                        FROM dbo.discipline_incident_forms AS f
                        JOIN dbo.digital_form_templates AS t ON t.id = f.template_id
                        LEFT JOIN dbo.users AS u ON u.id = f.completed_by_user_id
                        WHERE f.incident_id = ?
                        ORDER BY f.id ASC
                        """)
                .param(incidentId)
                .query((rs, n) -> {
                    String key = rs.getString("template_key");
                    Map<String, LocalizedFormCopy> labels =
                            DigitalFormTemplateService.parseLabelsJson(rs.getString("labels_json"));
                    List<FormFieldDefinition> fields =
                            DigitalFormTemplateService.parseFieldsSchema(rs.getString("fields_schema_json"));
                    LocalizedFormCopy en = labels.get("en");
                    String title = (en != null && en.title() != null && !en.title().isBlank()) ? en.title() : key;
                    Map<String, Object> parsed = parseJsonMap(rs.getString("responses_json"));
                    List<IncidentFormAnswerLine> lines = new ArrayList<>();
                    for (FormFieldDefinition field : fields) {
                        Object rawVal = parsed.get(field.key());
                        if (rawVal == null || rawVal.toString().isBlank()) {
                            continue;
                        }
                        String lbl = (en != null && en.fieldLabels().containsKey(field.key()))
                                ? en.fieldLabels().get(field.key())
                                : field.key();
                        lines.add(new IncidentFormAnswerLine(field.key(), lbl, formatAnswer(field.type(), rawVal)));
                    }
                    String dispName = rs.getString("completed_by_display_name");
                    String email = rs.getString("completed_by_email");
                    String completedByName = (dispName != null && !dispName.isBlank())
                            ? dispName
                            : (email != null && !email.isBlank() ? email : "Staff");
                    return new IncidentFormResponseView(
                            rs.getLong("id"),
                            rs.getLong("incident_id"),
                            rs.getLong("template_id"),
                            key,
                            title,
                            rs.getString("category"),
                            rs.getInt("template_version"),
                            rs.getString("trigger_source"),
                            rs.getString("status"),
                            completedByName,
                            toUtcInstant(rs.getTimestamp("completed_at")),
                            lines);
                })
                .list();
    }

    // ---- Helpers ---------------------------------------------------------------------------------------

    private long insertIncidentForm(
            DataSource ds,
            long actorUserId,
            long incidentId,
            long templateId,
            int templateVersion,
            String triggerSource,
            String status,
            Map<String, Object> answers) {
        String responsesJson = JSON.writeValueAsString(answers);
        Timestamp nowUtc = Timestamp.valueOf(LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC));
        try {
            return new ActorContextConnection(ds).callAs(actorUserId, conn -> {
                try (PreparedStatement ps = conn.prepareStatement("""
                        INSERT INTO dbo.discipline_incident_forms (
                            incident_id, template_id, template_version, trigger_source,
                            status, responses_json, completed_by_user_id, completed_at
                        )
                        VALUES (?, ?, ?, ?, ?, ?, ?, ?);
                        SELECT CAST(SCOPE_IDENTITY() AS BIGINT);
                        """)) {
                    ps.setLong(1, incidentId);
                    ps.setLong(2, templateId);
                    ps.setInt(3, templateVersion);
                    ps.setString(4, triggerSource);
                    ps.setString(5, status);
                    ps.setString(6, responsesJson);
                    ps.setLong(7, actorUserId);
                    if ("completed".equals(status)) {
                        ps.setTimestamp(8, nowUtc);
                    } else {
                        ps.setNull(8, Types.TIMESTAMP);
                    }
                    return readInsertedId(ps);
                }
            });
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to attach custom form to incident " + incidentId, ex);
        }
    }

    private static Map<String, Object> extractAnswers(
            long templateId, List<FormFieldDefinition> fields, Map<String, String> params) {
        Map<String, Object> out = new LinkedHashMap<>();
        String prefix = "df_" + templateId + "_";
        for (FormFieldDefinition f : fields) {
            String raw = params.get(prefix + f.key());
            String type = f.type() == null ? "text" : f.type().toLowerCase(Locale.ROOT);
            if ("checkbox".equals(type) || "attestation".equals(type)) {
                if ("true".equalsIgnoreCase(raw) || "yes".equalsIgnoreCase(raw) || "on".equalsIgnoreCase(raw)) {
                    out.put(f.key(), "true");
                }
            } else if (raw != null && !raw.isBlank()) {
                String clean = raw.trim();
                out.put(f.key(), clean.length() > 500 ? clean.substring(0, 500) : clean);
            }
        }
        return out;
    }

    private static String formatAnswer(String fieldType, Object value) {
        String raw = value == null ? "" : value.toString().trim();
        String type = fieldType == null ? "text" : fieldType.toLowerCase(Locale.ROOT);
        return switch (type) {
            case "checkbox", "attestation" -> "true".equalsIgnoreCase(raw) ? "Checked / Confirmed" : "Not checked";
            case "yes_no" -> "yes".equalsIgnoreCase(raw) ? "Yes" : ("no".equalsIgnoreCase(raw) ? "No" : raw);
            default -> raw;
        };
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

    private static String requireInSet(String raw, Set<String> allowed, String name) {
        if (raw == null || raw.isBlank()) {
            throw new IllegalArgumentException(name + " is required.");
        }
        String clean = raw.trim().toLowerCase(Locale.ROOT);
        if (!allowed.contains(clean)) {
            throw new IllegalArgumentException("Invalid " + name + ": " + raw);
        }
        return clean;
    }

    private static String requireText(String raw, String name, int maxLen) {
        if (raw == null || raw.trim().isEmpty()) {
            throw new IllegalArgumentException(name + " is required.");
        }
        String t = raw.trim();
        return t.length() > maxLen ? t.substring(0, maxLen) : t;
    }

    private static Long nullableLong(ResultSet rs, String col) throws SQLException {
        long v = rs.getLong(col);
        return rs.wasNull() ? null : v;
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
}
