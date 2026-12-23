package org.hydrogen.domain.sped;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.Date;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import javax.sql.DataSource;
import org.hydrogen.documents.DistrictHeader;
import org.hydrogen.documents.IepPlanDocument;
import org.hydrogen.documents.PdfDocumentRenderer;
import org.hydrogen.documents.StudentHeader;
import org.hydrogen.spi.sped.SpecialProgramsCompliancePack;
import org.hydrogen.state.mi.sped.MichiganSpecialProgramsPack;
import org.springframework.jdbc.core.simple.JdbcClient;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Renders real IEP / Section 504 PDF packets using {@code hydrogen-documents} ({@link PdfDocumentRenderer} and
 * {@link IepPlanDocument}).
 *
 * <p><strong>FERPA/IDEA Tier 3 boundary:</strong> Standard IEP/504 PDF packets NEVER query, decrypt, or embed
 * Tier 3 {@code dbo.plan_clinical_notes} or sealed psychological evaluation reports. Clinical notes are appended
 * ONLY when {@code includeClinicalNotes} is explicitly {@code true} AND the caller passes
 * {@link SpedAccessTier#CLINICAL_NOTES} authorization for this exact support plan.
 */
public class SupportPlanPdfService {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final TypeReference<List<String>> STRING_LIST = new TypeReference<>() {};

    private final SpedAccessService accessService;
    private final SupportPlanService planService;
    private final ClinicalNoteService clinicalNoteService;
    private final PdfDocumentRenderer pdfRenderer;
    private final SpecialProgramsCompliancePack compliancePack;

    public SupportPlanPdfService(
            SpedAccessService accessService,
            SupportPlanService planService,
            ClinicalNoteService clinicalNoteService,
            PdfDocumentRenderer pdfRenderer) {
        this(accessService, planService, clinicalNoteService, pdfRenderer, MichiganSpecialProgramsPack.INSTANCE);
    }

    public SupportPlanPdfService(
            SpedAccessService accessService,
            SupportPlanService planService,
            ClinicalNoteService clinicalNoteService,
            PdfDocumentRenderer pdfRenderer,
            SpecialProgramsCompliancePack compliancePack) {
        this.accessService = Objects.requireNonNull(accessService, "accessService");
        this.planService = Objects.requireNonNull(planService, "planService");
        this.clinicalNoteService = Objects.requireNonNull(clinicalNoteService, "clinicalNoteService");
        this.pdfRenderer = Objects.requireNonNull(pdfRenderer, "pdfRenderer");
        this.compliancePack = compliancePack != null ? compliancePack : MichiganSpecialProgramsPack.INSTANCE;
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
        boolean hasPrimaryDis = plan.primaryDisabilityCode() != null && !plan.primaryDisabilityCode().isBlank();
        boolean hasIepPlacementFields = plan.isIep() && (
                hasPrimaryDis
                        || (plan.lreCode() != null && !plan.lreCode().isBlank())
                        || extras.lreGenEdPct() != null
                        || extras.esyRequired()
                        || extras.specializedTransportationRequired()
                        || !extras.secondaryDisabilityCodes().isEmpty());
        if (hasPrimaryDis || hasIepPlacementFields) {
            Integer pctGenEd = extras.lreGenEdPct() == null
                    ? null
                    : extras.lreGenEdPct().setScale(0, RoundingMode.HALF_UP).intValue();
            String primaryCode = hasPrimaryDis ? plan.primaryDisabilityCode().trim() : "";
            String primaryDisplay = formatDisabilityLabel(primaryCode);
            List<String> secondaryDisplay = extras.secondaryDisabilityCodes().stream()
                    .map(this::formatDisabilityLabel)
                    .toList();
            String lreCode = plan.lreCode() == null ? "" : plan.lreCode().trim();
            String lreDisplay = formatLreLabel(lreCode);
            eligibility = new IepPlanDocument.EligibilitySummary(
                    primaryDisplay,
                    extras.secondaryDisabilityCodes(),
                    lreDisplay,
                    pctGenEd,
                    extras.esyRequired(),
                    extras.specializedTransportationRequired(),
                    extras.reedDate(),
                    extras.metDate(),
                    primaryDisplay,
                    secondaryDisplay,
                    lreDisplay,
                    extras.esyRationale());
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
        Map<Long, List<IepPlanDocument.GoalBenchmark>> benchmarksByGoal = loadGoalBenchmarksByGoal(jdbc, planId);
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
                    g.responsibleRole() == null ? "" : g.responsibleRole(),
                    benchmarksByGoal.getOrDefault(g.id(), List.of())));
        }

        List<IepPlanDocument.AccommodationItem> docAccommodations = loadAccommodationPdfItems(jdbc, planId);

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

        List<IepPlanDocument.SpecialFactorItem> specialFactors = buildSpecialFactorItems(extras.specialFactorsJson());
        String assessmentPathway = formatStateAssessmentPathway(extras.stateAssessmentPathway());
        List<String> supplementaryAids = parseJsonLabelList(extras.supplementaryAidsJson());

        IepPlanDocument.TransitionSummary transitionSummary = loadTransitionSummary(
                jdbc, planId, studentId, extras.transitionRequired(), extras.transferOfRightsNotifiedOn());

        List<String> majorLifeActivities = !plan.isIep()
                ? extras.majorLifeActivities().stream().map(SupportPlanPdfService::formatMajorLifeActivity).toList()
                : List.of();

        LocalDate meetingDate = extras.meetingHeldOn() != null ? extras.meetingHeldOn() : plan.effectiveOn();

        return new IepPlanDocument(
                districtHeader,
                studentHeader,
                kind,
                plan.statusLabel(),
                plan.caseManagerName(),
                meetingDate,
                plan.annualReviewDueOn(),
                plan.reevalDueOn(),
                eligibility,
                presentLevels.toString(),
                docGoals,
                docAccommodations,
                docServices,
                docTeam,
                specialFactors,
                assessmentPathway,
                supplementaryAids,
                transitionSummary,
                majorLifeActivities);
    }

    private String formatDisabilityLabel(String code) {
        if (code == null || code.isBlank()) {
            return "";
        }
        String trimmed = code.trim();
        return compliancePack.findDisabilityCategory(trimmed)
                .map(spec -> spec.label() + " (" + spec.code() + ")")
                .orElse(trimmed);
    }

    private String formatLreLabel(String code) {
        if (code == null || code.isBlank()) {
            return "";
        }
        String trimmed = code.trim();
        return compliancePack.findLreSetting(trimmed)
                .map(spec -> spec.label() + " (" + spec.code() + ")")
                .orElse(trimmed);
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
            String esyRationale,
            boolean specializedTransportationRequired,
            LocalDate reedDate,
            LocalDate metDate,
            String plaafpAcademic,
            String plaafpFunctional,
            String plaafpParentInput,
            String plaafpStudentStrengths,
            String specialFactorsJson,
            String supplementaryAidsJson,
            String stateAssessmentPathway,
            boolean transitionRequired,
            LocalDate transferOfRightsNotifiedOn,
            LocalDate meetingHeldOn,
            List<String> majorLifeActivities) {

        static final PlanPdfExtras EMPTY = new PlanPdfExtras(
                List.of(), null, false, null, false, null, null, null, null, null, null,
                null, null, null, false, null, null, List.of());
    }

    private record GoalPdfRow(
            long id,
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
                               sp.esy_rationale,
                               sp.specialized_transportation_required,
                               sp.plaafp_academic,
                               sp.plaafp_functional,
                               sp.plaafp_parent_input,
                               sp.plaafp_student_strengths,
                               sp.special_factors_json,
                               sp.supplementary_aids_json,
                               sp.state_assessment_pathway,
                               sp.transition_required,
                               sp.transfer_of_rights_notified_on,
                               sp.meeting_held_on,
                               sp.major_life_activities_json,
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
                    Date torNotified = rs.getDate("transfer_of_rights_notified_on");
                    Date meetingHeld = rs.getDate("meeting_held_on");
                    return new PlanPdfExtras(
                            parseStringList(rs.getString("secondary_disability_codes_json")),
                            rs.getBigDecimal("lre_gen_ed_pct"),
                            rs.getBoolean("esy_required"),
                            rs.getString("esy_rationale"),
                            rs.getBoolean("specialized_transportation_required"),
                            reed == null ? null : reed.toLocalDate(),
                            met == null ? null : met.toLocalDate(),
                            rs.getString("plaafp_academic"),
                            rs.getString("plaafp_functional"),
                            rs.getString("plaafp_parent_input"),
                            rs.getString("plaafp_student_strengths"),
                            rs.getString("special_factors_json"),
                            rs.getString("supplementary_aids_json"),
                            rs.getString("state_assessment_pathway"),
                            rs.getBoolean("transition_required"),
                            torNotified == null ? null : torNotified.toLocalDate(),
                            meetingHeld == null ? null : meetingHeld.toLocalDate(),
                            parseStringList(rs.getString("major_life_activities_json")));
                })
                .optional()
                .orElse(PlanPdfExtras.EMPTY);
    }

    private List<GoalPdfRow> loadGoalPdfRows(JdbcClient jdbc, long planId) {
        return jdbc.sql("""
                        SELECT id, goal_number, domain, baseline, goal_text, target_criteria,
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
                            rs.getLong("id"),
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

    private Map<Long, List<IepPlanDocument.GoalBenchmark>> loadGoalBenchmarksByGoal(JdbcClient jdbc, long planId) {
        record BenchmarkRow(long goalId, IepPlanDocument.GoalBenchmark item) {}
        List<BenchmarkRow> rows = jdbc.sql("""
                        SELECT b.plan_goal_id, b.sequence_number, b.benchmark_text,
                               b.target_criteria, b.target_date, b.status
                        FROM dbo.plan_goal_benchmarks b
                        JOIN dbo.plan_goals g ON g.id = b.plan_goal_id
                        WHERE g.support_plan_id = ?
                          AND g.active = 1
                          AND b.active = 1
                        ORDER BY b.plan_goal_id ASC, b.sequence_number ASC, b.id ASC
                        """)
                .param(planId)
                .query((rs, n) -> {
                    Date target = rs.getDate("target_date");
                    return new BenchmarkRow(
                            rs.getLong("plan_goal_id"),
                            new IepPlanDocument.GoalBenchmark(
                                    rs.getInt("sequence_number"),
                                    rs.getString("benchmark_text"),
                                    rs.getString("target_criteria"),
                                    target == null ? null : target.toLocalDate(),
                                    formatBenchmarkStatus(rs.getString("status"))));
                })
                .list();
        Map<Long, List<IepPlanDocument.GoalBenchmark>> grouped = new LinkedHashMap<>();
        for (BenchmarkRow row : rows) {
            grouped.computeIfAbsent(row.goalId(), k -> new ArrayList<>()).add(row.item());
        }
        return grouped;
    }

    private List<IepPlanDocument.AccommodationItem> loadAccommodationPdfItems(JdbcClient jdbc, long planId) {
        return jdbc.sql("""
                        SELECT category, description, applies_to_host_schools,
                               accommodation_scope, state_assessment_program, state_accommodation_code,
                               is_modification, frequency_or_condition
                        FROM dbo.plan_accommodations
                        WHERE support_plan_id = ? AND active = 1
                        ORDER BY sort_order ASC, id ASC
                        """)
                .param(planId)
                .query((rs, n) -> {
                    String category = formatAccommodationCategory(rs.getString("category"));
                    String description = rs.getString("description");
                    boolean hostSchools = rs.getBoolean("applies_to_host_schools");
                    String scope = formatAccommodationScope(rs.getString("accommodation_scope"));
                    String program = formatAssessmentProgram(rs.getString("state_assessment_program"));
                    String stateCode = rs.getString("state_accommodation_code");
                    boolean isModification = rs.getBoolean("is_modification");
                    String frequency = rs.getString("frequency_or_condition");

                    List<String> notes = new ArrayList<>();
                    if (isModification) {
                        notes.add("Modification");
                    }
                    if (!scope.isBlank()) {
                        notes.add("Scope: " + scope);
                    }
                    if (!program.isBlank()) {
                        notes.add(stateCode != null && !stateCode.isBlank()
                                ? program + " (" + stateCode.trim() + ")"
                                : program);
                    }
                    if (frequency != null && !frequency.isBlank()) {
                        notes.add(frequency.trim());
                    }
                    notes.add(hostSchools ? "Applies to home and host schools" : "Home school only");
                    return new IepPlanDocument.AccommodationItem(category, description, String.join("; ", notes));
                })
                .list();
    }

    private IepPlanDocument.TransitionSummary loadTransitionSummary(
            JdbcClient jdbc,
            long planId,
            long studentId,
            boolean transitionRequired,
            LocalDate planTorNotifiedOn) {
        Optional<IepPlanDocument.TransitionSummary> existing = jdbc.sql("""
                        SELECT postsecondary_education_goal,
                               postsecondary_employment_goal,
                               independent_living_goal,
                               transition_assessments_json,
                               course_of_study_summary,
                               agency_linkages_json,
                               agency_invite_consent_obtained,
                               transfer_of_rights_age17_notified,
                               transfer_of_rights_notified_on,
                               rights_transferred_at_18_on,
                               court_guardianship_on_file
                        FROM dbo.plan_transition_plans
                        WHERE support_plan_id = ? AND student_id = ?
                        """)
                .params(planId, studentId)
                .query((rs, n) -> {
                    Date torNotified = rs.getDate("transfer_of_rights_notified_on");
                    Date tor18 = rs.getDate("rights_transferred_at_18_on");
                    LocalDate effectiveTorNotified = torNotified != null ? torNotified.toLocalDate() : planTorNotifiedOn;
                    return new IepPlanDocument.TransitionSummary(
                            rs.getString("postsecondary_education_goal"),
                            rs.getString("postsecondary_employment_goal"),
                            rs.getString("independent_living_goal"),
                            rs.getString("course_of_study_summary"),
                            parseJsonLabelList(rs.getString("transition_assessments_json")),
                            parseJsonLabelList(rs.getString("agency_linkages_json")),
                            rs.getBoolean("agency_invite_consent_obtained"),
                            rs.getBoolean("transfer_of_rights_age17_notified") || effectiveTorNotified != null,
                            effectiveTorNotified,
                            tor18 == null ? null : tor18.toLocalDate(),
                            rs.getBoolean("court_guardianship_on_file"));
                })
                .optional();
        if (existing.isPresent()) {
            return existing.get();
        }
        if (transitionRequired) {
            return new IepPlanDocument.TransitionSummary(
                    "", "", "", "", List.of(), List.of(), false,
                    planTorNotifiedOn != null, planTorNotifiedOn, null, false);
        }
        return null;
    }

    private static List<IepPlanDocument.SpecialFactorItem> buildSpecialFactorItems(String specialFactorsJson) {
        if (!SupportPlanService.SpecialFactorsPayload.hasExplicitJsonEntries(specialFactorsJson)) {
            return List.of();
        }
        SupportPlanService.SpecialFactorsPayload sf = SupportPlanService.SpecialFactorsPayload.fromJson(specialFactorsJson);
        List<IepPlanDocument.SpecialFactorItem> items = new ArrayList<>();
        items.add(new IepPlanDocument.SpecialFactorItem(
                "Behavior impedes learning of self or others", sf.behavior(), sf.behaviorNotes()));
        items.add(new IepPlanDocument.SpecialFactorItem(
                "Limited English proficiency (English Learner)", sf.limitedEnglish(), sf.limitedEnglishNotes()));
        items.add(new IepPlanDocument.SpecialFactorItem(
                "Blind or visual impairment (Braille consideration)", sf.blindVisual(), sf.blindVisualNotes()));
        items.add(new IepPlanDocument.SpecialFactorItem(
                "Communication needs", sf.communication(), sf.communicationNotes()));
        items.add(new IepPlanDocument.SpecialFactorItem(
                "Deaf or hard of hearing", sf.deafHardOfHearing(), sf.deafHardOfHearingNotes()));
        items.add(new IepPlanDocument.SpecialFactorItem(
                "Assistive technology devices and services", sf.assistiveTech(), sf.assistiveTechNotes()));
        for (Map.Entry<String, Object> extra : sf.extraFields().entrySet()) {
            String label = humanizeKey(extra.getKey());
            Object val = extra.getValue();
            if (val instanceof Boolean b) {
                items.add(new IepPlanDocument.SpecialFactorItem(label, b, ""));
            } else if (val != null && !String.valueOf(val).isBlank()) {
                items.add(new IepPlanDocument.SpecialFactorItem(label, true, String.valueOf(val).trim()));
            }
        }
        if (!sf.legacyRawText().isBlank()) {
            items.add(new IepPlanDocument.SpecialFactorItem(
                    "Additional Special Factor Notes", true, sf.legacyRawText()));
        }
        return List.copyOf(items);
    }

    private static List<String> parseJsonLabelList(String rawJson) {
        if (rawJson == null || rawJson.isBlank()) {
            return List.of();
        }
        String trimmed = rawJson.trim();
        if ("[]".equals(trimmed) || "{}".equals(trimmed) || "null".equals(trimmed)) {
            return List.of();
        }
        try {
            JsonNode root = JSON.readTree(trimmed);
            if (root == null || root.isNull()) {
                return List.of();
            }
            if (root.isString()) {
                String text = root.asString().trim();
                return text.isEmpty() ? List.of() : List.of(text);
            }
            if (root.isArray()) {
                List<String> out = new ArrayList<>();
                for (JsonNode item : root) {
                    String formatted = formatJsonListItem(item);
                    if (!formatted.isBlank()) {
                        out.add(formatted);
                    }
                }
                return List.copyOf(out);
            }
            if (root.isObject()) {
                String formatted = formatJsonListItem(root);
                return formatted.isBlank() ? List.of() : List.of(formatted);
            }
            return List.of();
        } catch (RuntimeException e) {
            return List.of(trimmed);
        }
    }

    private static String formatJsonListItem(JsonNode item) {
        if (item == null || item.isNull()) {
            return "";
        }
        if (item.isString()) {
            return item.asString().trim();
        }
        if (item.isObject()) {
            List<String> parts = new ArrayList<>();
            for (Map.Entry<String, JsonNode> entry : item.properties()) {
                JsonNode val = entry.getValue();
                if (val == null || val.isNull()) {
                    continue;
                }
                String text = val.isString() ? val.asString().trim() : val.toString();
                if (!text.isBlank()) {
                    String key = entry.getKey();
                    if ("aid".equalsIgnoreCase(key) || "name".equalsIgnoreCase(key)
                            || "description".equalsIgnoreCase(key) || "tool".equalsIgnoreCase(key)
                            || "agency".equalsIgnoreCase(key) || "label".equalsIgnoreCase(key)) {
                        parts.add(text);
                    } else {
                        parts.add(humanizeKey(key) + ": " + text);
                    }
                }
            }
            return String.join(" - ", parts);
        }
        return item.toString();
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

    private static String formatBenchmarkStatus(String status) {
        if (status == null || status.isBlank()) {
            return "";
        }
        return switch (status.trim().toLowerCase(Locale.ROOT)) {
            case "not_started" -> "Not Started";
            case "in_progress" -> "In Progress";
            case "met" -> "Met";
            case "discontinued" -> "Discontinued";
            default -> humanizeKey(status);
        };
    }

    private static String formatStateAssessmentPathway(String pathway) {
        if (pathway == null || pathway.isBlank()) {
            return "";
        }
        return switch (pathway.trim().toLowerCase(Locale.ROOT)) {
            case "standard_without_accomm" -> "Standard State Assessment without Accommodations";
            case "standard_with_accomm" -> "Standard State Assessment with Accommodations";
            case "mi_access_functional" -> "MI-Access Functional Independence";
            case "mi_access_supported" -> "MI-Access Supported Independence";
            case "mi_access_participation" -> "MI-Access Participation";
            case "exempt_not_tested_grade" -> "Exempt (Non-Tested Grade)";
            default -> humanizeKey(pathway);
        };
    }

    private static String formatAccommodationCategory(String category) {
        if (category == null || category.isBlank()) {
            return "Classroom";
        }
        return switch (category.trim().toLowerCase(Locale.ROOT)) {
            case "instructional" -> "Instructional";
            case "testing" -> "Testing";
            case "behavioral" -> "Behavioral";
            case "assistive_tech" -> "Assistive Tech";
            case "environmental" -> "Environmental";
            default -> humanizeKey(category);
        };
    }

    private static String formatAccommodationScope(String scope) {
        if (scope == null || scope.isBlank()) {
            return "";
        }
        return switch (scope.trim().toLowerCase(Locale.ROOT)) {
            case "classroom" -> "Classroom";
            case "district_assessment" -> "District Assessment";
            case "state_assessment" -> "State Assessment";
            case "all" -> "All Settings";
            default -> humanizeKey(scope);
        };
    }

    private static String formatAssessmentProgram(String program) {
        if (program == null || program.isBlank()) {
            return "";
        }
        return switch (program.trim().toLowerCase(Locale.ROOT)) {
            case "m_step" -> "M-STEP";
            case "sat" -> "SAT";
            case "psat" -> "PSAT";
            case "mi_access" -> "MI-Access";
            case "wida_access" -> "WIDA ACCESS";
            case "act_workkeys" -> "ACT WorkKeys";
            case "nwea" -> "NWEA";
            case "other" -> "Other Assessment";
            default -> program.trim();
        };
    }

    private static String formatMajorLifeActivity(String raw) {
        if (raw == null || raw.isBlank()) {
            return "";
        }
        return humanizeKey(raw.trim());
    }

    private static String humanizeKey(String raw) {
        if (raw == null || raw.isBlank()) {
            return "";
        }
        String spaced = raw.trim()
                .replace('_', ' ')
                .replaceAll("([a-z])([A-Z])", "$1 $2");
        String[] words = spaced.split("\\s+");
        StringBuilder sb = new StringBuilder();
        for (String w : words) {
            if (w.isEmpty()) {
                continue;
            }
            if (!sb.isEmpty()) {
                sb.append(' ');
            }
            sb.append(Character.toUpperCase(w.charAt(0)));
            if (w.length() > 1) {
                sb.append(w.substring(1).toLowerCase(Locale.ROOT));
            }
        }
        return sb.toString();
    }

    private static String extractSummaryText(String summaryJson) {
        if (summaryJson == null || summaryJson.isBlank()) {
            return null;
        }
        try {
            JsonNode node = JSON.readTree(summaryJson);
            if (node.isString()) {
                return node.asString();
            }
            for (String key : List.of("presentLevels", "present_levels", "summary", "notes")) {
                JsonNode field = node.get(key);
                if (field != null && field.isString() && !field.asString().isBlank()) {
                    return field.asString();
                }
            }
            return null;
        } catch (RuntimeException e) {
            return null;
        }
    }
}
