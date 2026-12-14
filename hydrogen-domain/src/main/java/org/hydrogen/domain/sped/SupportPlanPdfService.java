package org.hydrogen.domain.sped;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.Date;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import javax.sql.DataSource;
import org.hydrogen.documents.DistrictHeader;
import org.hydrogen.documents.IepPlanDocument;
import org.hydrogen.documents.PdfDocumentRenderer;
import org.hydrogen.documents.StudentHeader;
import org.springframework.jdbc.core.simple.JdbcClient;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Renders real IEP / Section 504 PDF packets using {@code hydrogen-documents} ({@link PdfDocumentRenderer} and
 * {@link IepPlanDocument}).
 *
 * <p><strong>FERPA/IDEA Tier 3 boundary:</strong> Standard IEP/504 PDF packets NEVER query, decrypt, or embed
 * Tier 3 {@code dbo.plan_clinical_notes}. Clinical notes are appended ONLY when {@code includeClinicalNotes} is
 * explicitly {@code true} AND the caller passes {@link SpedAccessTier#CLINICAL_NOTES} authorization for this
 * exact support plan.
 */
public class SupportPlanPdfService {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final TypeReference<List<String>> STRING_LIST = new TypeReference<>() {};

    private final SpedAccessService accessService;
    private final SupportPlanService planService;
    private final ClinicalNoteService clinicalNoteService;
    private final PdfDocumentRenderer pdfRenderer;

    public SupportPlanPdfService(
            SpedAccessService accessService,
            SupportPlanService planService,
            ClinicalNoteService clinicalNoteService,
            PdfDocumentRenderer pdfRenderer) {
        this.accessService = Objects.requireNonNull(accessService, "accessService");
        this.planService = Objects.requireNonNull(planService, "planService");
        this.clinicalNoteService = Objects.requireNonNull(clinicalNoteService, "clinicalNoteService");
        this.pdfRenderer = Objects.requireNonNull(pdfRenderer, "pdfRenderer");
    }

    /** Renders the standard educational IEP/504 PDF packet (NEVER includes Tier 3 clinical notes). */
    public byte[] renderStandardPlanPdf(
            DataSource ds,
            String districtSlug,
            String districtName,
            long actorUserId,
            long studentId,
            long planId) {
        return renderPlanPdf(ds, districtSlug, districtName, actorUserId, studentId, planId, false);
    }

    /**
     * Renders an IEP/504 PDF packet.
     *
     * @param includeClinicalNotes if {@code true}, requires Tier 3 ({@link SpedAccessTier#CLINICAL_NOTES})
     *     authorization on this exact plan and appends decrypted clinical notes as a clearly marked restricted
     *     addendum; if {@code false}, clinical notes are NEVER loaded or decrypted.
     */
    public byte[] renderPlanPdf(
            DataSource ds,
            String districtSlug,
            String districtName,
            long actorUserId,
            long studentId,
            long planId,
            boolean includeClinicalNotes) {
        IepPlanDocument doc = buildDocument(
                ds, districtSlug, districtName, actorUserId, studentId, planId, includeClinicalNotes);
        return pdfRenderer.renderIepPlan(doc);
    }

    /** Builds the underlying {@link IepPlanDocument} (also useful for XHTML inspection in tests). */
    public IepPlanDocument buildDocument(
            DataSource ds,
            String districtSlug,
            String districtName,
            long actorUserId,
            long studentId,
            long planId,
            boolean includeClinicalNotes) {
        Objects.requireNonNull(ds, "ds");
        SpedAccessTier required = includeClinicalNotes ? SpedAccessTier.CLINICAL_NOTES : SpedAccessTier.FULL_PLAN;
        accessService.requirePlanTier(ds, actorUserId, studentId, planId, required);

        SupportPlan plan = planService.getPlan(ds, actorUserId, studentId, planId);
        List<PlanAccommodation> accommodations =
                planService.listAccommodationsForPlan(ds, actorUserId, studentId, planId).stream()
                        .filter(PlanAccommodation::active)
                        .toList();
        List<PlanServiceLog> services =
                planService.listServiceLogsForPlan(ds, actorUserId, studentId, planId).stream()
                        .filter(PlanServiceLog::active)
                        .toList();
        List<PlanTeamMember> team = planService.listTeamMembersForPlan(ds, actorUserId, studentId, planId);

        JdbcClient jdbc = JdbcClient.create(ds);
        StudentHeader studentHeader = loadStudentHeader(jdbc, studentId);
        DistrictHeader districtHeader = loadDistrictHeader(jdbc, districtName, plan.schoolId(), plan.schoolName());
        PlanPdfExtras extras = loadPlanPdfExtras(jdbc, planId, studentId);

        IepPlanDocument.PlanKind kind = plan.isIep()
                ? IepPlanDocument.PlanKind.IEP
                : IepPlanDocument.PlanKind.SECTION_504;

        IepPlanDocument.EligibilitySummary eligibility = null;
        if (plan.primaryDisabilityCode() != null && !plan.primaryDisabilityCode().isBlank()) {
            Integer pctGenEd = extras.lreGenEdPct() == null
                    ? null
                    : extras.lreGenEdPct().setScale(0, RoundingMode.HALF_UP).intValue();
            eligibility = new IepPlanDocument.EligibilitySummary(
                    plan.primaryDisabilityCode(),
                    extras.secondaryDisabilityCodes(),
                    plan.lreCode() == null ? "" : plan.lreCode(),
                    pctGenEd,
                    extras.esyRequired(),
                    extras.specializedTransportationRequired(),
                    extras.reedDate(),
                    extras.metDate());
        }

        StringBuilder presentLevels = new StringBuilder();
        appendSection(presentLevels, "Academic Present Levels", extras.plaafpAcademic());
        appendSection(presentLevels, "Functional Present Levels", extras.plaafpFunctional());
        appendSection(presentLevels, "Student Strengths", extras.plaafpStudentStrengths());
        appendSection(presentLevels, "Parent Input", extras.plaafpParentInput());
        String summaryText = extractSummaryText(plan.summaryJson());
        if (summaryText != null && !summaryText.isBlank()) {
            if (!presentLevels.isEmpty()) {
                presentLevels.append("\n\n");
            }
            presentLevels.append(summaryText);
        }

        // Clinical notes are NEVER fetched or decrypted unless explicitly requested by an authorized Tier 3 user.
        if (includeClinicalNotes) {
            List<ClinicalNote> notes =
                    clinicalNoteService.listDecryptedNotes(ds, districtSlug, actorUserId, studentId, planId);
            if (!notes.isEmpty()) {
                if (!presentLevels.isEmpty()) {
                    presentLevels.append("\n\n");
                }
                presentLevels.append("RESTRICTED CLINICAL NOTES ADDENDUM (TIER 3 AUTHORIZED ONLY):");
                for (ClinicalNote note : notes) {
                    presentLevels.append("\n[")
                            .append(note.noteTypeLabel())
                            .append("] ")
                            .append(note.title())
                            .append(": ")
                            .append(note.bodyPlaintext());
                }
            }
        }

        List<GoalPdfRow> detailedGoals = loadGoalPdfRows(jdbc, planId);
        List<IepPlanDocument.AnnualGoal> docGoals = new ArrayList<>(detailedGoals.size());
        int fallbackNumber = 1;
        for (GoalPdfRow g : detailedGoals) {
            int num = g.goalNumber() != null ? g.goalNumber() : fallbackNumber;
            fallbackNumber++;
            String evalMethod = (g.evaluationMethod() != null && !g.evaluationMethod().isBlank())
                    ? g.evaluationMethod()
                    : (g.progressStatus() == null ? "" : g.progressStatus());
            String schedule = formatProgressSchedule(g.progressReportingSchedule(), g.targetDate());
            docGoals.add(new IepPlanDocument.AnnualGoal(
                    num,
                    g.domain(),
                    g.baseline(),
                    g.goalText(),
                    g.targetCriteria(),
                    evalMethod,
                    schedule,
                    g.standardCode() == null ? "" : g.standardCode(),
                    g.responsibleRole() == null ? "" : g.responsibleRole()));
        }

        List<IepPlanDocument.AccommodationItem> docAccommodations = accommodations.stream()
                .map(a -> new IepPlanDocument.AccommodationItem(
                        a.categoryLabel(),
                        a.description(),
                        a.appliesToHostSchools() ? "Applies to home and host schools" : "Home school only"))
                .toList();

        List<IepPlanDocument.RelatedService> docServices = services.stream()
                .map(s -> new IepPlanDocument.RelatedService(
                        s.serviceType(),
                        "Related Service",
                        s.minutesPerPeriod().setScale(0, RoundingMode.HALF_UP).intValue(),
                        s.frequencyLabel(),
                        plan.effectiveOn(),
                        plan.annualReviewDueOn(),
                        s.setting(),
                        s.providerRole()))
                .toList();

        List<IepPlanDocument.TeamSignature> docTeam = team.stream()
                .map(tm -> new IepPlanDocument.TeamSignature(
                        tm.memberName() == null ? "Team Member" : tm.memberName(),
                        tm.roleLabel(),
                        tm.attendedOn(),
                        tm.attendedOn() != null))
                .toList();

        return new IepPlanDocument(
                districtHeader,
                studentHeader,
                kind,
                plan.statusLabel(),
                plan.caseManagerName(),
                plan.effectiveOn(),
                plan.annualReviewDueOn(),
                plan.reevalDueOn(),
                eligibility,
                presentLevels.toString(),
                docGoals,
                docAccommodations,
                docServices,
                docTeam);
    }

    private StudentHeader loadStudentHeader(JdbcClient jdbc, long studentId) {
        return jdbc.sql("""
                        SELECT s.first_name,
                               s.last_name,
                               s.birth_date,
                               s.sis_id,
                               COALESCE(s.state_student_id, s.uic) AS state_id,
                               s.grade_level,
                               s.graduation_cohort_year,
                               (SELECT TOP 1 e.start_date
                                  FROM dbo.enrollments e
                                 WHERE e.student_id = s.id AND e.is_primary = 1
                                 ORDER BY e.start_date DESC, e.id DESC) AS entry_date
                        FROM dbo.students s
                        WHERE s.id = ?
                        """)
                .param(studentId)
                .query((rs, n) -> {
                    int grad = rs.getInt("graduation_cohort_year");
                    Integer gradYear = rs.wasNull() ? null : grad;
                    java.sql.Date dob = rs.getDate("birth_date");
                    java.sql.Date entry = rs.getDate("entry_date");
                    return new StudentHeader(
                            rs.getString("first_name"),
                            rs.getString("last_name"),
                            dob == null ? null : dob.toLocalDate(),
                            rs.getString("sis_id"),
                            rs.getString("state_id"),
                            rs.getString("grade_level"),
                            gradYear,
                            entry == null ? null : entry.toLocalDate());
                })
                .optional()
                .orElseThrow(() -> new SpedNotFoundException("Student " + studentId + " not found"));
    }

    private DistrictHeader loadDistrictHeader(
            JdbcClient jdbc, String districtName, long schoolId, String fallbackSchoolName) {
        String resolvedDistrictName = districtName == null || districtName.isBlank()
                ? jdbc.sql("SELECT TOP 1 name FROM dbo.districts ORDER BY id ASC")
                        .query(String.class)
                        .optional()
                        .orElse("Hydrogen District")
                : districtName;
        record SchoolMeta(String name, String code) {}
        SchoolMeta school = jdbc.sql("SELECT name, state_school_code FROM dbo.schools WHERE id = ?")
                .param(schoolId)
                .query((rs, n) -> new SchoolMeta(rs.getString("name"), rs.getString("state_school_code")))
                .optional()
                .orElse(new SchoolMeta(fallbackSchoolName == null ? "" : fallbackSchoolName, ""));
        return new DistrictHeader(resolvedDistrictName, "", school.name(), school.code());
    }

    private record PlanPdfExtras(
            List<String> secondaryDisabilityCodes,
            BigDecimal lreGenEdPct,
            boolean esyRequired,
            boolean specializedTransportationRequired,
            LocalDate reedDate,
            LocalDate metDate,
            String plaafpAcademic,
            String plaafpFunctional,
            String plaafpParentInput,
            String plaafpStudentStrengths) {

        static final PlanPdfExtras EMPTY = new PlanPdfExtras(
                List.of(), null, false, false, null, null, null, null, null, null);
    }

    private record GoalPdfRow(
            Integer goalNumber,
            String domain,
            String baseline,
            String goalText,
            String targetCriteria,
            String progressStatus,
            LocalDate targetDate,
            String evaluationMethod,
            String progressReportingSchedule,
            String standardCode,
            String responsibleRole) {}

    private PlanPdfExtras loadPlanPdfExtras(JdbcClient jdbc, long planId, long studentId) {
        return jdbc.sql("""
                        SELECT sp.secondary_disability_codes_json,
                               sp.lre_gen_ed_pct,
                               sp.esy_required,
                               sp.specialized_transportation_required,
                               sp.plaafp_academic,
                               sp.plaafp_functional,
                               sp.plaafp_parent_input,
                               sp.plaafp_student_strengths,
                               ev.reed_completed_on,
                               ev.met_completed_on
                        FROM dbo.support_plans sp
                        LEFT JOIN dbo.sped_evaluations ev ON ev.id = sp.eligibility_evaluation_id
                        WHERE sp.id = ? AND sp.student_id = ?
                        """)
                .params(planId, studentId)
                .query((rs, n) -> {
                    Date reed = rs.getDate("reed_completed_on");
                    Date met = rs.getDate("met_completed_on");
                    return new PlanPdfExtras(
                            parseStringList(rs.getString("secondary_disability_codes_json")),
                            rs.getBigDecimal("lre_gen_ed_pct"),
                            rs.getBoolean("esy_required"),
                            rs.getBoolean("specialized_transportation_required"),
                            reed == null ? null : reed.toLocalDate(),
                            met == null ? null : met.toLocalDate(),
                            rs.getString("plaafp_academic"),
                            rs.getString("plaafp_functional"),
                            rs.getString("plaafp_parent_input"),
                            rs.getString("plaafp_student_strengths"));
                })
                .optional()
                .orElse(PlanPdfExtras.EMPTY);
    }

    private List<GoalPdfRow> loadGoalPdfRows(JdbcClient jdbc, long planId) {
        return jdbc.sql("""
                        SELECT goal_number, domain, baseline, goal_text, target_criteria,
                               progress_status, target_date, evaluation_method,
                               progress_reporting_schedule, standard_code, responsible_role
                        FROM dbo.plan_goals
                        WHERE support_plan_id = ? AND active = 1
                        ORDER BY sort_order ASC, CASE WHEN goal_number IS NULL THEN 1 ELSE 0 END, goal_number ASC, id ASC
                        """)
                .param(planId)
                .query((rs, n) -> {
                    int gn = rs.getInt("goal_number");
                    Integer goalNumber = rs.wasNull() ? null : gn;
                    Date target = rs.getDate("target_date");
                    return new GoalPdfRow(
                            goalNumber,
                            rs.getString("domain"),
                            rs.getString("baseline"),
                            rs.getString("goal_text"),
                            rs.getString("target_criteria"),
                            rs.getString("progress_status"),
                            target == null ? null : target.toLocalDate(),
                            rs.getString("evaluation_method"),
                            rs.getString("progress_reporting_schedule"),
                            rs.getString("standard_code"),
                            rs.getString("responsible_role"));
                })
                .list();
    }

    private static List<String> parseStringList(String json) {
        if (json == null || json.isBlank()) {
            return List.of();
        }
        try {
            List<String> parsed = JSON.readValue(json, STRING_LIST);
            return parsed == null ? List.of() : List.copyOf(parsed);
        } catch (RuntimeException e) {
            return List.of();
        }
    }

    private static void appendSection(StringBuilder sb, String heading, String body) {
        if (body == null || body.isBlank()) {
            return;
        }
        if (!sb.isEmpty()) {
            sb.append("\n\n");
        }
        sb.append(heading).append(": ").append(body.trim());
    }

    private static String formatProgressSchedule(String schedule, LocalDate targetDate) {
        String label = "";
        if (schedule != null && !schedule.isBlank()) {
            label = switch (schedule.trim().toLowerCase(Locale.ROOT)) {
                case "each_grading_period" -> "Each grading period";
                case "quarterly" -> "Quarterly";
                case "trimester" -> "Each trimester";
                case "semester" -> "Each semester";
                case "monthly" -> "Monthly";
                default -> schedule.trim();
            };
        }
        if (targetDate != null) {
            return label.isEmpty() ? "Target: " + targetDate : label + " (Target: " + targetDate + ")";
        }
        return label;
    }

    private static String extractSummaryText(String summaryJson) {
        if (summaryJson == null || summaryJson.isBlank()) {
            return null;
        }
        try {
            JsonNode node = JSON.readTree(summaryJson);
            if (node.isTextual()) {
                return node.asString();
            }
            for (String key : List.of("presentLevels", "present_levels", "summary", "notes")) {
                JsonNode field = node.get(key);
                if (field != null && field.isTextual() && !field.asString().isBlank()) {
                    return field.asString();
                }
            }
            return null;
        } catch (RuntimeException e) {
            return null;
        }
    }
}
