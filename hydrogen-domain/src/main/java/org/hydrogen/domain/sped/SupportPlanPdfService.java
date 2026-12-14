package org.hydrogen.domain.sped;

import java.math.RoundingMode;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import javax.sql.DataSource;
import org.hydrogen.documents.DistrictHeader;
import org.hydrogen.documents.IepPlanDocument;
import org.hydrogen.documents.PdfDocumentRenderer;
import org.hydrogen.documents.StudentHeader;
import org.springframework.jdbc.core.simple.JdbcClient;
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
        List<PlanGoal> goals =
                planService.listGoalsForPlan(ds, actorUserId, studentId, planId).stream()
                        .filter(PlanGoal::active)
                        .toList();
        List<PlanServiceLog> services =
                planService.listServiceLogsForPlan(ds, actorUserId, studentId, planId).stream()
                        .filter(PlanServiceLog::active)
                        .toList();
        List<PlanTeamMember> team = planService.listTeamMembersForPlan(ds, actorUserId, studentId, planId);

        JdbcClient jdbc = JdbcClient.create(ds);
        StudentHeader studentHeader = loadStudentHeader(jdbc, studentId);
        DistrictHeader districtHeader = loadDistrictHeader(jdbc, districtName, plan.schoolId(), plan.schoolName());

        IepPlanDocument.PlanKind kind = plan.isIep()
                ? IepPlanDocument.PlanKind.IEP
                : IepPlanDocument.PlanKind.SECTION_504;

        IepPlanDocument.EligibilitySummary eligibility = null;
        if (plan.primaryDisabilityCode() != null && !plan.primaryDisabilityCode().isBlank()) {
            eligibility = new IepPlanDocument.EligibilitySummary(
                    plan.primaryDisabilityCode(),
                    List.of(),
                    plan.lreCode() == null ? "" : plan.lreCode(),
                    null,
                    false,
                    false,
                    null,
                    null);
        }

        StringBuilder presentLevels = new StringBuilder();
        String summaryText = extractSummaryText(plan.summaryJson());
        if (summaryText != null && !summaryText.isBlank()) {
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

        List<IepPlanDocument.AnnualGoal> docGoals = new ArrayList<>(goals.size());
        int goalNumber = 1;
        for (PlanGoal g : goals) {
            docGoals.add(new IepPlanDocument.AnnualGoal(
                    goalNumber++,
                    g.domain(),
                    g.baseline(),
                    g.goalText(),
                    g.targetCriteria(),
                    g.progressStatus(),
                    g.targetDate() == null ? "" : "Target: " + g.targetDate(),
                    "",
                    ""));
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
