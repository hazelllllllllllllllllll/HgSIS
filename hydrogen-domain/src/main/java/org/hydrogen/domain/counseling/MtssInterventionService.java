package org.hydrogen.domain.counseling;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.Date;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;
import javax.sql.DataSource;
import org.hydrogen.db.audit.ActorContextConnection;
import org.hydrogen.documents.DistrictHeader;
import org.hydrogen.documents.PdfDocumentRenderer;
import org.hydrogen.documents.TabularReportDocument;
import org.hydrogen.domain.counseling.CounselingAccessService.DeskAccess;
import org.hydrogen.domain.counseling.CounselingAccessService.StudentCounselingAccess;
import org.hydrogen.domain.counseling.CounselingModels.StaffOption;
import org.hydrogen.domain.counseling.CounselingModels.SupportReferralRecord;
import org.hydrogen.domain.counseling.CounselingPhase2Models.*;
import static org.hydrogen.domain.counseling.CounselingPhase2Models.*;
import org.hydrogen.domain.portals.PortalAccessService;
import org.hydrogen.domain.portals.PortalAccessService.AccessDecision;
import org.hydrogen.spi.counseling.CounselingCompliancePack;
import org.hydrogen.state.mi.counseling.MichiganCounselingPack;
import org.springframework.jdbc.core.simple.JdbcClient;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * MTSS / RTI Tier 2-3 intervention plans, Michigan Read by Grade Three Individual Reading Improvement Plans
 * (IRIP, {@code MCL 380.1280f}), {@code DECIMAL(9,2)} progress-monitoring probes with linear aimline
 * calculation and pure-SVG flat trend chart coordinates, Delivery Fidelity logs, Child Find / SpEd Referral
 * frozen JSON evidence snapshot handoff, zero-egress IRIP/MTSS packet PDF, multilingual RTL family print
 * views ({@code en}/{@code es}/{@code ar}/{@code bn}), and FERPA Age-18-gated Portal IRIP cards.
 */
public class MtssInterventionService {

    private static final BigDecimal ZERO = new BigDecimal("0.00");
    private static final BigDecimal HUNDRED = new BigDecimal("100.00");
    private static final BigDecimal AIMLINE_TOLERANCE = new BigDecimal("1.00");
    private static final DateTimeFormatter SHORT_DATE = DateTimeFormatter.ofPattern("MMM d", Locale.US);
    private static final JsonMapper JSON = JsonMapper.builder().build();

    // Pure-SVG flat chart canvas matching ui-advisor-wave7b-student.md §1.3 (viewBox 0 0 640 240).
    private static final int CHART_X_LEFT = 56;
    private static final int CHART_X_RIGHT = 616;
    private static final int CHART_Y_TOP = 30;
    private static final int CHART_Y_BOTTOM = 196;

    private final CounselingAccessService access;
    private final CounselingCaseloadService caseloads;
    private final CounselingCompliancePack counselingPack;
    private final PortalAccessService portalAccess;
    private final PdfDocumentRenderer pdfRenderer;

    public MtssInterventionService(
            CounselingAccessService access,
            CounselingCaseloadService caseloads,
            CounselingCompliancePack counselingPack,
            PortalAccessService portalAccess,
            PdfDocumentRenderer pdfRenderer) {
        this.access = Objects.requireNonNull(access, "access");
        this.caseloads = Objects.requireNonNull(caseloads, "caseloads");
        this.counselingPack = Objects.requireNonNull(counselingPack, "counselingPack");
        this.portalAccess = Objects.requireNonNull(portalAccess, "portalAccess");
        this.pdfRenderer = Objects.requireNonNull(pdfRenderer, "pdfRenderer");
    }

    // ---- MTSS Workbench (/counseling/mtss) & Student MTSS list ------------------------------------------

    public MtssWorkbenchView loadWorkbench(
            DataSource ds,
            long actorUserId,
            Long schoolId,
            String tierFilter,
            String domainFilter,
            String statusFilter,
            boolean myAssignedOnly,
            String searchQuery) {
        Objects.requireNonNull(ds, "ds");
        DeskAccess desk = access.deskAccessFor(ds, actorUserId);
        if (!desk.canOpenMtssPivot()) {
            throw new SecurityException("Not authorized to open MTSS interventions workbench.");
        }
        if (schoolId != null && !desk.hasInterventionistRoleOnly() && !desk.allowsSchoolForDesk(schoolId)) {
            throw new SecurityException("Not authorized to view MTSS plans for school " + schoolId);
        }
        long yearId = caseloads.currentSchoolYearId(ds);
        String yearName = yearId > 0 ? caseloads.schoolYearName(ds, yearId) : "";
        int iripDeadlineDays = loadIripDeadlineDays(ds);
        LocalDate today = LocalDate.now();

        JdbcClient jdbc = JdbcClient.create(ds);
        List<Object> params = new ArrayList<>();
        StringBuilder sql = new StringBuilder(basePlanSelectSql());
        sql.append(" WHERE 1 = 1 ");
        if (yearId > 0) {
            sql.append(" AND mp.school_year_id = ? ");
            params.add(yearId);
        }

        if (desk.hasInterventionistRoleOnly() || myAssignedOnly) {
            sql.append("""
                      AND (
                          mp.lead_user_id = ?
                          OR EXISTS (
                              SELECT 1 FROM dbo.mtss_plan_staff AS mps
                              WHERE mps.plan_id = mp.id AND mps.user_id = ? AND mps.active = 1
                          )
                      )
                    """);
            params.add(actorUserId);
            params.add(actorUserId);
        } else {
            if (schoolId != null) {
                sql.append(" AND mp.school_id = ? ");
                params.add(schoolId);
            } else if (!desk.districtWide()) {
                Set<Long> schools = desk.visibleSchoolIds();
                if (!schools.isEmpty()) {
                    sql.append(" AND mp.school_id IN (")
                            .append(schools.stream().map(id -> "?").collect(Collectors.joining(",")))
                            .append(") ");
                    params.addAll(schools);
                }
            }
            if (desk.hasCaseloadReach() && !desk.hasEnrollmentReach()) {
                sql.append("""
                          AND (
                              EXISTS (SELECT 1 FROM sis_internal.student_in_counselor_caseload(mp.student_id, ?, mp.school_id, mp.school_year_id))
                              OR EXISTS (SELECT 1 FROM dbo.mtss_plan_staff AS mps WHERE mps.plan_id = mp.id AND mps.user_id = ? AND mps.active = 1)
                          )
                        """);
                params.add(actorUserId);
                params.add(actorUserId);
            }
        }
        sql.append(" ORDER BY CASE WHEN mp.status = N'active' THEN 0 ELSE 1 END, mp.tier DESC, st.last_name, st.first_name ");

        List<MtssPlanSummary> allPlans = jdbc.sql(sql.toString())
                .params(params)
                .query((rs, n) -> mapPlanSummary(rs, iripDeadlineDays, today))
                .list();

        int activeT2 = 0, activeT3 = 0, overdueChecks = 0, iripUrgent = 0;
        BigDecimal fidelitySum = ZERO;
        int fidelityCount = 0;
        for (MtssPlanSummary p : allPlans) {
            if ("active".equals(p.status())) {
                if ("tier_3".equals(p.tier())) {
                    activeT3++;
                } else {
                    activeT2++;
                }
                if (p.probeOverdue()) {
                    overdueChecks++;
                }
                if (p.iripDeadlineUrgent()) {
                    iripUrgent++;
                }
            }
            if (p.fidelityDeliveryPct() != null) {
                fidelitySum = fidelitySum.add(p.fidelityDeliveryPct());
                fidelityCount++;
            }
        }
        BigDecimal meanFidelity = fidelityCount == 0
                ? null
                : fidelitySum.divide(BigDecimal.valueOf(fidelityCount), 1, RoundingMode.HALF_UP);

        String normTier = normalizeFilter(tierFilter);
        String normDomain = normalizeFilter(domainFilter);
        String normStatus = normalizeFilter(statusFilter);
        String normQ = searchQuery == null ? "" : searchQuery.trim().toLowerCase(Locale.ROOT);

        List<MtssPlanSummary> filtered = allPlans.stream()
                .filter(p -> normTier.isEmpty() || "all".equals(normTier) || normTier.equals(p.tier()))
                .filter(p -> normDomain.isEmpty() || "all".equals(normDomain) || normDomain.equals(p.domain()))
                .filter(p -> matchesStatusFilter(p, normStatus))
                .filter(p -> normQ.isEmpty()
                        || (p.studentDisplayName() != null && p.studentDisplayName().toLowerCase(Locale.ROOT).contains(normQ))
                        || (p.sisId() != null && p.sisId().toLowerCase(Locale.ROOT).contains(normQ)))
                .toList();

        return new MtssWorkbenchView(
                yearId, yearName, activeT2, activeT3, overdueChecks, iripUrgent, meanFidelity, filtered);
    }

    public List<MtssPlanSummary> listStudentPlans(DataSource ds, long actorUserId, long studentId) {
        Objects.requireNonNull(ds, "ds");
        StudentCounselingAccess sa = access.studentAccessFor(ds, actorUserId, studentId);
        if (!sa.moduleEnabled() || !sa.canViewAny()) {
            throw new SecurityException("Not authorized to view MTSS plans for student " + studentId);
        }
        DeskAccess desk = access.deskAccessFor(ds, actorUserId);
        int iripDeadlineDays = loadIripDeadlineDays(ds);
        LocalDate today = LocalDate.now();

        List<Object> params = new ArrayList<>();
        StringBuilder sql = new StringBuilder(basePlanSelectSql());
        sql.append(" WHERE mp.student_id = ? ");
        params.add(studentId);
        if (sa.hostSchoolOnly()) {
            sql.append(" AND mp.applies_to_host_schools = 1 ");
        } else if (desk.hasInterventionistRoleOnly()) {
            sql.append("""
                      AND (
                          mp.lead_user_id = ?
                          OR EXISTS (SELECT 1 FROM dbo.mtss_plan_staff AS mps WHERE mps.plan_id = mp.id AND mps.user_id = ? AND mps.active = 1)
                      )
                    """);
            params.add(actorUserId);
            params.add(actorUserId);
        }
        sql.append(" ORDER BY CASE WHEN mp.status = N'active' THEN 0 ELSE 1 END, mp.starts_on DESC, mp.id DESC ");

        return JdbcClient.create(ds)
                .sql(sql.toString())
                .params(params)
                .query((rs, n) -> mapPlanSummary(rs, iripDeadlineDays, today))
                .list();
    }

    /** Students selectable when creating a new MTSS plan (scoped to actor's building / caseload). */
    public List<StudentOption> listEligibleStudentsForNewPlan(DataSource ds, long actorUserId, Long schoolId) {
        Objects.requireNonNull(ds, "ds");
        DeskAccess desk = access.deskAccessFor(ds, actorUserId);
        if (!desk.moduleEnabled() || !desk.canManageMtss()) {
            return List.of();
        }
        long yearId = caseloads.currentSchoolYearId(ds);
        if (yearId <= 0) {
            return List.of();
        }
        List<Object> params = new ArrayList<>();
        StringBuilder sql = new StringBuilder("""
                SELECT TOP (200) st.id, st.sis_id, st.first_name, st.last_name,
                       COALESCE(e.grade_level, st.grade_level) COLLATE DATABASE_DEFAULT AS grade_level,
                       e.school_id
                FROM dbo.enrollments AS e
                JOIN dbo.students AS st ON st.id = e.student_id
                WHERE e.is_primary = 1
                  AND e.end_date IS NULL
                  AND e.school_year_id = ?
                  AND st.status = N'active'
                """);
        params.add(yearId);
        if (desk.hasInterventionistRoleOnly()) {
            // Interventionist with reach = 'none' may only pick students at schools where they hold an active mtss_manage role.
            sql.append("""
                      AND EXISTS (
                          SELECT 1
                          FROM dbo.user_role_assignments AS ura
                          JOIN dbo.roles AS r ON r.id = ura.role_id
                          JOIN dbo.role_permissions AS rp ON rp.role_id = r.id AND rp.permission_key = N'counseling.mtss_manage'
                          WHERE ura.user_id = ?
                            AND ura.active = 1
                            AND (ura.ended_at IS NULL OR ura.ended_at > SYSUTCDATETIME())
                            AND (ura.school_id IS NULL OR ura.school_id = e.school_id)
                      )
                    """);
            params.add(actorUserId);
            if (schoolId != null) {
                sql.append(" AND e.school_id = ? ");
                params.add(schoolId);
            }
        } else {
            if (schoolId != null) {
                sql.append(" AND e.school_id = ? ");
                params.add(schoolId);
            } else if (!desk.districtWide()) {
                Set<Long> schools = desk.visibleSchoolIds();
                if (schools.isEmpty()) {
                    return List.of();
                }
                sql.append(" AND e.school_id IN (")
                        .append(schools.stream().map(id -> "?").collect(Collectors.joining(",")))
                        .append(") ");
                params.addAll(schools);
            }
            if (desk.hasCaseloadReach() && !desk.hasEnrollmentReach()) {
                sql.append(" AND EXISTS (SELECT 1 FROM sis_internal.student_in_counselor_caseload(e.student_id, ?, e.school_id, e.school_year_id)) ");
                params.add(actorUserId);
            }
        }
        sql.append(" ORDER BY st.last_name, st.first_name ");

        return JdbcClient.create(ds)
                .sql(sql.toString())
                .params(params)
                .query((rs, n) -> new StudentOption(
                        rs.getLong("id"),
                        rs.getString("sis_id"),
                        rs.getString("last_name") + ", " + rs.getString("first_name"),
                        rs.getString("grade_level"),
                        rs.getLong("school_id")))
                .list();
    }

    public record StudentOption(long studentId, String sisId, String displayName, String gradeLevel, long schoolId) {}

    // ---- Create & Update MTSS / IRIP Plans --------------------------------------------------------------

    public long createPlan(DataSource ds, long actorUserId, CreateMtssPlanRequest req) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(req, "req");
        DeskAccess desk = access.deskAccessFor(ds, actorUserId);
        if (!desk.moduleEnabled() || !desk.canManageMtss()) {
            throw new SecurityException("Not authorized to create MTSS intervention plans.");
        }
        long yearId = caseloads.currentSchoolYearId(ds);
        if (yearId <= 0) {
            throw new IllegalArgumentException("No active school year found.");
        }
        StudentSchool stuSchool = requireStudentSchool(ds, req.studentId(), yearId);
        StudentCounselingAccess sa = access.studentAccessFor(ds, actorUserId, req.studentId());
        boolean canCreate = sa.canViewTier2()
                || (desk.hasInterventionistRoleOnly() && access.canManageMtssAtSchool(ds, actorUserId, stuSchool.schoolId()));
        if (!canCreate) {
            throw new SecurityException("Not authorized to create an MTSS plan for student " + req.studentId());
        }

        String tier = requireEnum(req.tier(), VALID_MTSS_TIERS, "tier");
        String domain = requireEnum(req.domain(), VALID_MTSS_DOMAINS, "domain");
        String goal = requireText(req.goalStatement(), "Goal statement", 1000);
        String strategy = requireText(req.strategySummary(), "Intervention strategy", 1000);
        String classroom = trimToNull(req.classroomSupportsSummary(), 1000);
        String metricName = requireText(req.metricName(), "Metric name", 120);
        String metricUnit = requireText(req.metricUnit(), "Metric unit", 40);
        int cadence = req.monitoringCadenceDays() <= 0 ? 14 : req.monitoringCadenceDays();
        if (cadence < 1 || cadence > 90) {
            throw new IllegalArgumentException("Monitoring cadence must be between 1 and 90 days.");
        }
        LocalDate startsOn = req.startsOn() == null ? LocalDate.now() : req.startsOn();
        LocalDate targetEndOn = req.targetEndOn();
        if (targetEndOn != null && targetEndOn.isBefore(startsOn)) {
            throw new IllegalArgumentException("Target end date cannot be before start date.");
        }
        final String focusArea = (req.iripFocusArea() != null && !req.iripFocusArea().isBlank())
                ? requireEnum(req.iripFocusArea(), VALID_IRIP_FOCUS_AREAS, "IRIP focus area")
                : null;
        LocalDate iripIdentifiedOn = "reading_irip".equals(domain)
                ? (req.iripIdentifiedOn() == null ? startsOn : req.iripIdentifiedOn())
                : req.iripIdentifiedOn();
        long leadUserId = req.leadUserId() != null && req.leadUserId() > 0 ? req.leadUserId() : actorUserId;
        BigDecimal baseline = scale2(req.baselineScore());
        BigDecimal target = scale2(req.targetScore());
        LocalDateTime nowUtc = LocalDateTime.ofInstant(Instant.now(), ZoneOffset.UTC);

        try {
            return new ActorContextConnection(ds).callAs(actorUserId, conn -> {
                long planId;
                try (PreparedStatement ps = conn.prepareStatement("""
                        INSERT INTO dbo.mtss_intervention_plans (
                            student_id, school_id, school_year_id, tier, domain, status,
                            goal_statement, strategy_summary, classroom_supports_summary, applies_to_host_schools,
                            metric_name, metric_unit, baseline_score, target_score, monitoring_cadence_days,
                            starts_on, target_end_on, irip_identified_on, irip_parent_notified_on,
                            irip_read_at_home_provided, irip_focus_area, lead_user_id, created_at, updated_at
                        ) VALUES (?, ?, ?, ?, ?, N'active', ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                        """, Statement.RETURN_GENERATED_KEYS)) {
                    ps.setLong(1, req.studentId());
                    ps.setLong(2, stuSchool.schoolId());
                    ps.setLong(3, yearId);
                    ps.setString(4, tier);
                    ps.setString(5, domain);
                    ps.setString(6, goal);
                    ps.setString(7, strategy);
                    setNullableString(ps, 8, classroom);
                    ps.setBoolean(9, req.appliesToHostSchools());
                    ps.setString(10, metricName);
                    ps.setString(11, metricUnit);
                    setNullableDecimal(ps, 12, baseline);
                    setNullableDecimal(ps, 13, target);
                    ps.setInt(14, cadence);
                    ps.setDate(15, Date.valueOf(startsOn));
                    setNullableDate(ps, 16, targetEndOn);
                    setNullableDate(ps, 17, iripIdentifiedOn);
                    setNullableDate(ps, 18, req.iripParentNotifiedOn());
                    ps.setBoolean(19, req.iripReadAtHomeProvided());
                    setNullableString(ps, 20, focusArea);
                    ps.setLong(21, leadUserId);
                    ps.setObject(22, nowUtc);
                    ps.setObject(23, nowUtc);
                    ps.executeUpdate();
                    try (ResultSet keys = ps.getGeneratedKeys()) {
                        if (!keys.next()) {
                            throw new IllegalStateException("Failed to retrieve generated MTSS plan id.");
                        }
                        planId = keys.getLong(1);
                    }
                }
                upsertPlanStaff(conn, planId, leadUserId, "lead_interventionist", nowUtc);
                if (actorUserId != leadUserId) {
                    upsertPlanStaff(conn, planId, actorUserId, "co_interventionist", nowUtc);
                }
                return planId;
            });
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to create MTSS intervention plan", e);
        }
    }

    public void updatePlan(DataSource ds, long actorUserId, long planId, UpdateMtssPlanRequest req) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(req, "req");
        PlanAccessCheck check = requirePlanAccess(ds, actorUserId, planId, true);
        MtssPlanSummary existing = check.plan();

        String tier = req.tier() == null || req.tier().isBlank()
                ? existing.tier() : requireEnum(req.tier(), VALID_MTSS_TIERS, "tier");
        String status = req.status() == null || req.status().isBlank()
                ? existing.status() : requireEnum(req.status(), VALID_MTSS_STATUSES, "status");
        String goal = req.goalStatement() == null || req.goalStatement().isBlank()
                ? existing.goalStatement() : requireText(req.goalStatement(), "Goal statement", 1000);
        String strategy = req.strategySummary() == null || req.strategySummary().isBlank()
                ? existing.strategySummary() : requireText(req.strategySummary(), "Intervention strategy", 1000);
        String classroom = req.classroomSupportsSummary() == null
                ? existing.classroomSupportsSummary() : trimToNull(req.classroomSupportsSummary(), 1000);
        String metricName = req.metricName() == null || req.metricName().isBlank()
                ? existing.metricName() : requireText(req.metricName(), "Metric name", 120);
        String metricUnit = req.metricUnit() == null || req.metricUnit().isBlank()
                ? existing.metricUnit() : requireText(req.metricUnit(), "Metric unit", 40);
        int cadence = req.monitoringCadenceDays() <= 0 ? existing.monitoringCadenceDays() : req.monitoringCadenceDays();
        if (cadence < 1 || cadence > 90) {
            throw new IllegalArgumentException("Monitoring cadence must be between 1 and 90 days.");
        }
        if (req.targetEndOn() != null && req.targetEndOn().isBefore(existing.startsOn())) {
            throw new IllegalArgumentException("Target end date cannot be before start date.");
        }
        String focusArea = req.iripFocusArea() == null
                ? existing.iripFocusArea()
                : (req.iripFocusArea().isBlank() ? null : requireEnum(req.iripFocusArea(), VALID_IRIP_FOCUS_AREAS, "IRIP focus area"));

        LocalDateTime nowUtc = LocalDateTime.ofInstant(Instant.now(), ZoneOffset.UTC);
        try {
            new ActorContextConnection(ds).callAs(actorUserId, conn -> {
                try (PreparedStatement ps = conn.prepareStatement("""
                        UPDATE dbo.mtss_intervention_plans
                        SET tier = ?,
                            status = ?,
                            goal_statement = ?,
                            strategy_summary = ?,
                            classroom_supports_summary = ?,
                            applies_to_host_schools = ?,
                            metric_name = ?,
                            metric_unit = ?,
                            baseline_score = ?,
                            target_score = ?,
                            monitoring_cadence_days = ?,
                            target_end_on = ?,
                            irip_identified_on = ?,
                            irip_parent_notified_on = ?,
                            irip_read_at_home_provided = ?,
                            irip_focus_area = ?,
                            updated_at = ?
                        WHERE id = ?
                        """)) {
                    ps.setString(1, tier);
                    ps.setString(2, status);
                    ps.setString(3, goal);
                    ps.setString(4, strategy);
                    setNullableString(ps, 5, classroom);
                    ps.setBoolean(6, req.appliesToHostSchools());
                    ps.setString(7, metricName);
                    ps.setString(8, metricUnit);
                    setNullableDecimal(ps, 9, req.baselineScore() == null ? existing.baselineScore() : scale2(req.baselineScore()));
                    setNullableDecimal(ps, 10, req.targetScore() == null ? existing.targetScore() : scale2(req.targetScore()));
                    ps.setInt(11, cadence);
                    setNullableDate(ps, 12, req.targetEndOn() == null ? existing.targetEndOn() : req.targetEndOn());
                    setNullableDate(ps, 13, req.iripIdentifiedOn() == null ? existing.iripIdentifiedOn() : req.iripIdentifiedOn());
                    setNullableDate(ps, 14, req.iripParentNotifiedOn() == null ? existing.iripParentNotifiedOn() : req.iripParentNotifiedOn());
                    ps.setBoolean(15, req.iripReadAtHomeProvided());
                    setNullableString(ps, 16, focusArea);
                    ps.setObject(17, nowUtc);
                    ps.setLong(18, planId);
                    ps.executeUpdate();
                }
                return null;
            });
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to update MTSS plan " + planId, e);
        }
    }

    // ---- Plan Detail, Probes, Pure-SVG Trend Chart & Fidelity Logs --------------------------------------

    public MtssPlanDetail loadPlanDetail(DataSource ds, long actorUserId, long planId) {
        Objects.requireNonNull(ds, "ds");
        PlanAccessCheck check = requirePlanAccess(ds, actorUserId, planId, false);
        MtssPlanSummary plan = check.plan();
        JdbcClient jdbc = JdbcClient.create(ds);

        List<ProgressProbeRow> probes = queryProbes(jdbc, planId);
        SvgTrendChartModel chart = buildSvgTrendChart(plan, probes);
        List<FidelitySessionRow> fidelityLogs = queryFidelityLogs(jdbc, planId);

        int totalPlanned = 0;
        int totalDelivered = 0;
        for (FidelitySessionRow fl : fidelityLogs) {
            totalPlanned += fl.plannedMinutes();
            totalDelivered += fl.deliveredMinutes();
        }
        BigDecimal fidelityPct = totalPlanned > 0
                ? BigDecimal.valueOf(totalDelivered)
                        .multiply(HUNDRED)
                        .divide(BigDecimal.valueOf(totalPlanned), 2, RoundingMode.HALF_UP)
                : null;

        long weeksInTier = plan.startsOn() == null
                ? 0L
                : Math.max(0L, ChronoUnit.WEEKS.between(plan.startsOn(), LocalDate.now()));

        List<MtssStaffAssignment> team = queryTeam(jdbc, planId);
        List<StaffOption> availableStaff = queryAssignableMtssStaff(jdbc, plan.schoolId());
        List<SupportReferralRecord> referrals = check.studentAccess().canViewTier2()
                ? queryRecentReferrals(jdbc, plan.studentId())
                : List.of();
        boolean iripEligible = MichiganCounselingPack.isIripGrade(plan.gradeLevel());

        return new MtssPlanDetail(
                plan, probes, chart, fidelityLogs, totalPlanned, totalDelivered,
                fidelityPct, weeksInTier, team, availableStaff, referrals, iripEligible);
    }

    public long recordProbe(DataSource ds, long actorUserId, long planId, RecordProbeRequest req) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(req, "req");
        PlanAccessCheck check = requirePlanAccess(ds, actorUserId, planId, true);
        MtssPlanSummary plan = check.plan();
        if (req.scoreValue() == null) {
            throw new IllegalArgumentException("Probe score is required.");
        }
        LocalDate recordedOn = req.recordedOn() == null ? LocalDate.now() : req.recordedOn();
        BigDecimal score = scale2(req.scoreValue());
        BigDecimal aimline = computeAimlineValue(plan.startsOn(), plan.targetEndOn(), plan.baselineScore(), plan.targetScore(), recordedOn);
        String trend = classifyTrend(score, aimline, plan.baselineScore(), plan.targetScore());
        String note = trimToNull(req.observationNote(), 500);
        LocalDateTime nowUtc = LocalDateTime.ofInstant(Instant.now(), ZoneOffset.UTC);

        try {
            return new ActorContextConnection(ds).callAs(actorUserId, conn -> {
                try (PreparedStatement ps = conn.prepareStatement("""
                        INSERT INTO dbo.mtss_progress_points (
                            plan_id, student_id, recorded_on, score_value, target_aimline_value,
                            trend_status, observation_note, recorded_by_user_id, created_at
                        ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
                        """, Statement.RETURN_GENERATED_KEYS)) {
                    ps.setLong(1, planId);
                    ps.setLong(2, plan.studentId());
                    ps.setDate(3, Date.valueOf(recordedOn));
                    ps.setBigDecimal(4, score);
                    setNullableDecimal(ps, 5, aimline);
                    setNullableString(ps, 6, trend);
                    setNullableString(ps, 7, note);
                    ps.setLong(8, actorUserId);
                    ps.setObject(9, nowUtc);
                    ps.executeUpdate();
                    try (ResultSet keys = ps.getGeneratedKeys()) {
                        if (!keys.next()) {
                            throw new IllegalStateException("Failed to retrieve probe id.");
                        }
                        return keys.getLong(1);
                    }
                }
            });
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to record progress-monitoring probe", e);
        }
    }

    public void voidProbe(DataSource ds, long actorUserId, long planId, long probeId) {
        Objects.requireNonNull(ds, "ds");
        requirePlanAccess(ds, actorUserId, planId, true);
        LocalDateTime nowUtc = LocalDateTime.ofInstant(Instant.now(), ZoneOffset.UTC);
        try {
            new ActorContextConnection(ds).callAs(actorUserId, conn -> {
                try (PreparedStatement ps = conn.prepareStatement("""
                        UPDATE dbo.mtss_progress_points
                        SET voided_at = ?
                        WHERE id = ? AND plan_id = ? AND voided_at IS NULL
                        """)) {
                    ps.setObject(1, nowUtc);
                    ps.setLong(2, probeId);
                    ps.setLong(3, planId);
                    ps.executeUpdate();
                }
                return null;
            });
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to void progress probe " + probeId, e);
        }
    }

    public long logFidelitySession(DataSource ds, long actorUserId, long planId, LogFidelityRequest req) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(req, "req");
        PlanAccessCheck check = requirePlanAccess(ds, actorUserId, planId, true);
        MtssPlanSummary plan = check.plan();
        if (req.plannedMinutes() < 1 || req.plannedMinutes() > 480) {
            throw new IllegalArgumentException("Planned minutes must be between 1 and 480.");
        }
        if (req.deliveredMinutes() < 0 || req.deliveredMinutes() > 480) {
            throw new IllegalArgumentException("Delivered minutes must be between 0 and 480.");
        }
        String att = requireEnum(req.studentAttendance(), VALID_FIDELITY_ATTENDANCE, "student attendance");
        LocalDate sessionDate = req.sessionDate() == null ? LocalDate.now() : req.sessionDate();
        String notes = trimToNull(req.notes(), 500);
        LocalDateTime nowUtc = LocalDateTime.ofInstant(Instant.now(), ZoneOffset.UTC);

        try {
            return new ActorContextConnection(ds).callAs(actorUserId, conn -> {
                try (PreparedStatement ps = conn.prepareStatement("""
                        INSERT INTO dbo.mtss_fidelity_logs (
                            plan_id, student_id, session_date, planned_minutes, delivered_minutes,
                            student_attendance, fidelity_met, provider_user_id, notes, created_at
                        ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                        """, Statement.RETURN_GENERATED_KEYS)) {
                    ps.setLong(1, planId);
                    ps.setLong(2, plan.studentId());
                    ps.setDate(3, Date.valueOf(sessionDate));
                    ps.setInt(4, req.plannedMinutes());
                    ps.setInt(5, req.deliveredMinutes());
                    ps.setString(6, att);
                    ps.setBoolean(7, req.fidelityMet());
                    ps.setLong(8, actorUserId);
                    setNullableString(ps, 9, notes);
                    ps.setObject(10, nowUtc);
                    ps.executeUpdate();
                    try (ResultSet keys = ps.getGeneratedKeys()) {
                        if (!keys.next()) {
                            throw new IllegalStateException("Failed to retrieve fidelity log id.");
                        }
                        return keys.getLong(1);
                    }
                }
            });
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to log delivery fidelity session", e);
        }
    }

    public void addStaffMember(DataSource ds, long actorUserId, long planId, long targetUserId, String staffRole) {
        Objects.requireNonNull(ds, "ds");
        requirePlanAccess(ds, actorUserId, planId, true);
        String role = requireEnum(staffRole, VALID_STAFF_ROLES, "staff role");
        LocalDateTime nowUtc = LocalDateTime.ofInstant(Instant.now(), ZoneOffset.UTC);
        try {
            new ActorContextConnection(ds).callAs(actorUserId, conn -> {
                upsertPlanStaff(conn, planId, targetUserId, role, nowUtc);
                return null;
            });
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to add staff member to MTSS plan", e);
        }
    }

    public void endStaffMember(DataSource ds, long actorUserId, long planId, long assignmentId) {
        Objects.requireNonNull(ds, "ds");
        requirePlanAccess(ds, actorUserId, planId, true);
        LocalDateTime nowUtc = LocalDateTime.ofInstant(Instant.now(), ZoneOffset.UTC);
        try {
            new ActorContextConnection(ds).callAs(actorUserId, conn -> {
                try (PreparedStatement ps = conn.prepareStatement("""
                        UPDATE dbo.mtss_plan_staff
                        SET active = 0, updated_at = ?
                        WHERE id = ? AND plan_id = ?
                        """)) {
                    ps.setObject(1, nowUtc);
                    ps.setLong(2, assignmentId);
                    ps.setLong(3, planId);
                    ps.executeUpdate();
                }
                return null;
            });
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to end staff assignment on MTSS plan", e);
        }
    }

    // ---- Child Find / SpEd Referral with Frozen Evidence Snapshot ---------------------------------------

    public ChildFindSnapshotResult submitChildFindReferral(
            DataSource ds, long actorUserId, long planId, String referralType, String concernSummary) {
        Objects.requireNonNull(ds, "ds");
        PlanAccessCheck check = requirePlanAccess(ds, actorUserId, planId, false);
        DeskAccess desk = access.deskAccessFor(ds, actorUserId);
        if (!desk.canManageMtss() && !desk.canManageConferencesPostsecondary()) {
            throw new SecurityException("Not authorized to submit Child Find / SpEd referrals.");
        }
        String type = requireEnum(referralType, CounselingModels.VALID_REFERRAL_TYPES, "referral type");
        String summary = requireText(concernSummary, "Concern summary", 1000);

        MtssPlanDetail detail = loadPlanDetail(ds, actorUserId, planId);
        MtssPlanSummary plan = detail.plan();
        Instant now = Instant.now();
        LocalDateTime nowUtc = LocalDateTime.ofInstant(now, ZoneOffset.UTC);
        String frozenJson = buildFrozenEvidenceJson(detail, now);

        try {
            long referralId = new ActorContextConnection(ds).callAs(actorUserId, conn -> {
                long refId;
                try (PreparedStatement ps = conn.prepareStatement("""
                        INSERT INTO dbo.counseling_support_referrals (
                            student_id, school_id, school_year_id, referral_type, status,
                            concern_summary, mtss_evidence_json, submitted_by_user_id,
                            submitted_at, created_at, updated_at
                        ) VALUES (?, ?, ?, ?, N'submitted', ?, ?, ?, ?, ?, ?)
                        """, Statement.RETURN_GENERATED_KEYS)) {
                    ps.setLong(1, plan.studentId());
                    ps.setLong(2, plan.schoolId());
                    ps.setLong(3, plan.schoolYearId());
                    ps.setString(4, type);
                    ps.setString(5, summary);
                    ps.setString(6, frozenJson);
                    ps.setLong(7, actorUserId);
                    ps.setObject(8, nowUtc);
                    ps.setObject(9, nowUtc);
                    ps.setObject(10, nowUtc);
                    ps.executeUpdate();
                    try (ResultSet keys = ps.getGeneratedKeys()) {
                        if (!keys.next()) {
                            throw new IllegalStateException("Failed to retrieve referral id.");
                        }
                        refId = keys.getLong(1);
                    }
                }
                if ("active".equals(plan.status())) {
                    try (PreparedStatement upd = conn.prepareStatement("""
                            UPDATE dbo.mtss_intervention_plans
                            SET status = N'escalated', updated_at = ?
                            WHERE id = ?
                            """)) {
                        upd.setObject(1, nowUtc);
                        upd.setLong(2, planId);
                        upd.executeUpdate();
                    }
                }
                return refId;
            });
            return new ChildFindSnapshotResult(referralId, plan.studentId(), planId, type, "submitted", frozenJson, now);
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to submit Child Find referral", e);
        }
    }

    // ---- Zero-Egress IRIP / MTSS Packet PDF (PdfDocumentRenderer) ---------------------------------------

    public byte[] renderMtssOrIripPdf(DataSource ds, long actorUserId, String districtName, long planId) {
        Objects.requireNonNull(ds, "ds");
        MtssPlanDetail detail = loadPlanDetail(ds, actorUserId, planId);
        MtssPlanSummary plan = detail.plan();

        String buildingCode = JdbcClient.create(ds)
                .sql("SELECT state_school_code FROM dbo.schools WHERE id = ?")
                .param(plan.schoolId())
                .query(String.class)
                .optional()
                .orElse("");

        DistrictHeader header = new DistrictHeader(
                districtName == null || districtName.isBlank() ? "Hydrogen District" : districtName,
                "",
                plan.schoolName(),
                buildingCode == null ? "" : buildingCode);

        List<List<String>> rows = new ArrayList<>();
        rows.add(List.of("Plan Overview", "Tier and Domain",
                plan.tierLabel() + " - " + plan.domainLabel(), plan.statusLabel()));
        rows.add(List.of("Plan Overview", "Goal Statement",
                plan.goalStatement(),
                "Cadence: every " + plan.monitoringCadenceDays() + " days"));
        rows.add(List.of("Plan Overview", "Intervention Strategy",
                plan.strategySummary(),
                "Lead: " + plan.leadStaffName()));
        rows.add(List.of("Plan Overview", "Baseline and Target",
                plan.metricName() + " (" + plan.metricUnit() + "): "
                        + (plan.baselineScore() == null ? "-" : plan.baselineScore().toPlainString())
                        + " to " + (plan.targetScore() == null ? "-" : plan.targetScore().toPlainString()),
                (plan.startsOn() == null ? "-" : plan.startsOn().toString())
                        + " -> " + (plan.targetEndOn() == null ? "Ongoing" : plan.targetEndOn().toString())));

        if (plan.isIrip()) {
            rows.add(List.of("Michigan IRIP", "Statutory Citation",
                    "MCL 380.1280f (Read by Grade Three)",
                    "Focus: " + plan.focusAreaLabel()));
            rows.add(List.of("Michigan IRIP", "30-Day Creation Deadline",
                    "Identified: " + (plan.iripIdentifiedOn() == null ? "-" : plan.iripIdentifiedOn().toString())
                            + " | Deadline: " + (plan.iripDeadlineOn() == null ? "-" : plan.iripDeadlineOn().toString()),
                    plan.iripParentNotifiedOn() == null ? "Notice pending" : "Notified " + plan.iripParentNotifiedOn()));
            rows.add(List.of("Michigan IRIP", "Read-at-Home Plan",
                    plan.iripReadAtHomeProvided() ? "Provided to family" : "Pending delivery",
                    "Progress updates every " + plan.monitoringCadenceDays() + " days"));
        }

        if (detail.probes().isEmpty()) {
            rows.add(List.of("Progress Probes", "No probes recorded", "-", "-"));
        } else {
            for (ProgressProbeRow p : detail.probes()) {
                rows.add(List.of("Progress Probes",
                        p.recordedOn().toString(),
                        "Score: " + p.scoreValue().toPlainString() + " " + plan.metricUnit()
                                + (p.targetAimlineValue() == null ? "" : " (Aimline: " + p.targetAimlineValue().toPlainString() + ")"),
                        p.trendLabel()));
            }
        }

        String fidText = detail.fidelityDeliveryPct() == null
                ? "No fidelity sessions logged"
                : detail.fidelityDeliveryPct().toPlainString() + "% ("
                        + detail.totalDeliveredMinutes() + " / " + detail.totalPlannedMinutes() + " min)";
        rows.add(List.of("Delivery Fidelity", "Cumulative Delivery", fidText,
                detail.fidelityLogs().size() + " session(s)"));
        rows.add(List.of("Signatures", "Family / Guardian Signature", "_______________________________", "Date: ____________"));
        rows.add(List.of("Signatures", "Intervention Lead / School Signature", "_______________________________", "Date: ____________"));

        String title = plan.isIrip()
                ? "Michigan Read by Grade Three - Individual Reading Improvement Plan (IRIP)"
                : "MTSS / RTI Intervention Plan and Progress Packet";
        String subtitle = "Student: " + plan.studentDisplayName()
                + " | SIS ID: " + (plan.sisId() == null ? "-" : plan.sisId())
                + " | Grade: " + (plan.gradeLevel() == null ? "-" : plan.gradeLevel());

        TabularReportDocument doc = new TabularReportDocument(
                title, subtitle, Instant.now(), header,
                List.of("Section", "Item", "Details", "Status / Metric"),
                rows);
        return pdfRenderer.renderTabularReport(doc);
    }

    // ---- Multilingual RTL Family Print View (en / es / ar / bn) -----------------------------------------

    public IripPrintView loadIripPrintView(
            DataSource ds, long actorUserId, String districtName, long planId, String rawLang) {
        Objects.requireNonNull(ds, "ds");
        PlanAccessCheck check = requirePlanAccess(ds, actorUserId, planId, false);
        MtssPlanSummary plan = check.plan();
        String yearName = caseloads.schoolYearName(ds, plan.schoolYearId());
        String lang = normalizeLang(rawLang);
        boolean rtl = "ar".equals(lang);

        return new IripPrintView(
                plan.planId(),
                plan.studentId(),
                districtName == null || districtName.isBlank() ? "Hydrogen District" : districtName,
                plan.schoolName(),
                yearName,
                plan.studentDisplayName(),
                plan.sisId(),
                plan.gradeLevel(),
                lang,
                rtl,
                plan.iripIdentifiedOn(),
                plan.iripDeadlineOn(),
                plan.iripParentNotifiedOn(),
                plan.iripReadAtHomeProvided(),
                plan.iripFocusArea(),
                plan.focusAreaLabel(),
                plan.goalStatement(),
                plan.strategySummary(),
                plan.metricName(),
                plan.metricUnit(),
                plan.baselineScore(),
                plan.targetScore(),
                plan.monitoringCadenceDays(),
                plan.leadStaffName(),
                iripLabelsFor(lang));
    }

    // ---- Parent / Student Portal Read-Only IRIP & Support Goals Card (FERPA Age-18 gated) ---------------

    /**
     * Loads the parent/student-safe IRIP and Tier 2/3 support goals card.
     * Strictly gated by {@link PortalAccessService#authorizeStudentAccess} (FERPA Age-18 blocks guardians
     * without an active adult waiver; adult students retain access). Never exposes EWS tiers, discipline,
     * conference logs, referrals, or Tier-3 confidential notes.
     */
    public PortalIripCardView loadPortalIripCard(DataSource ds, long portalUserId, long studentId) {
        Objects.requireNonNull(ds, "ds");
        if (!access.isModuleEnabled(ds)) {
            return PortalIripCardView.disabled(studentId);
        }
        AccessDecision decision = portalAccess.authorizeStudentAccess(ds, portalUserId, studentId);
        if (!decision.allowed()) {
            throw new SecurityException("Portal access denied (" + decision.status() + ") for student " + studentId);
        }
        long yearId = caseloads.currentSchoolYearId(ds);
        String yearName = yearId > 0 ? caseloads.schoolYearName(ds, yearId) : "";
        int iripDeadlineDays = loadIripDeadlineDays(ds);
        LocalDate today = LocalDate.now();

        List<MtssPlanSummary> plans = JdbcClient.create(ds)
                .sql(basePlanSelectSql() + """
                        WHERE mp.student_id = ?
                          AND mp.status = N'active'
                          AND (
                              (mp.domain = N'reading_irip' AND mp.irip_parent_notified_on IS NOT NULL)
                              OR mp.domain <> N'reading_irip'
                          )
                        ORDER BY CASE WHEN mp.domain = N'reading_irip' THEN 0 ELSE 1 END, mp.starts_on DESC
                        """)
                .param(studentId)
                .query((rs, n) -> mapPlanSummary(rs, iripDeadlineDays, today))
                .list();

        List<PortalIripCardItem> items = plans.stream()
                .map(p -> new PortalIripCardItem(
                        p.planId(),
                        p.domain(),
                        p.tier(),
                        p.isIrip(),
                        p.isIrip() ? "Reading improvement plan (IRIP)" : "Academic support goal - " + p.domainLabel(),
                        p.focusAreaLabel(),
                        p.goalStatement(),
                        p.iripReadAtHomeProvided(),
                        p.iripParentNotifiedOn(),
                        p.latestProbeDate(),
                        p.latestTrendLabel(),
                        p.monitoringCadenceDays()))
                .toList();

        return new PortalIripCardView(true, studentId, yearName, items);
    }

    // ---- Pure-SVG Flat Trend Chart Computation (Zero JS, Zero Inline Style) -----------------------------

    public static SvgTrendChartModel buildSvgTrendChart(MtssPlanSummary plan, List<ProgressProbeRow> probesAsc) {
        List<ProgressProbeRow> probes = probesAsc == null ? List.of() : probesAsc;
        String unit = plan.metricUnit() == null ? "" : plan.metricUnit();
        String title = "Progress monitoring trend for " + plan.metricName();

        if (probes.isEmpty() && plan.baselineScore() == null && plan.targetScore() == null) {
            return new SvgTrendChartModel(
                    false, title, "No baseline, target, or progress probes recorded yet.",
                    unit, null, null, "", "", false, 0, 0, 0, 0, "", List.of(), List.of());
        }

        // Determine X-axis date range.
        LocalDate startDate = plan.startsOn() != null
                ? plan.startsOn()
                : (probes.isEmpty() ? LocalDate.now() : probes.getFirst().recordedOn());
        LocalDate endDate = plan.targetEndOn();
        if (endDate == null || (!probes.isEmpty() && probes.getLast().recordedOn().isAfter(endDate))) {
            endDate = probes.isEmpty() ? startDate.plusDays(60) : probes.getLast().recordedOn();
        }
        if (!endDate.isAfter(startDate)) {
            endDate = startDate.plusDays(14);
        }
        long totalDays = Math.max(1L, ChronoUnit.DAYS.between(startDate, endDate));

        // Determine Y-axis score range.
        BigDecimal minVal = null;
        BigDecimal maxVal = null;
        for (BigDecimal candidate : List.of(
                plan.baselineScore() == null ? new BigDecimal("-999999") : plan.baselineScore(),
                plan.targetScore() == null ? new BigDecimal("-999999") : plan.targetScore())) {
            if (candidate.compareTo(new BigDecimal("-999999")) > 0) {
                minVal = minVal == null ? candidate : minVal.min(candidate);
                maxVal = maxVal == null ? candidate : maxVal.max(candidate);
            }
        }
        for (ProgressProbeRow p : probes) {
            minVal = minVal == null ? p.scoreValue() : minVal.min(p.scoreValue());
            maxVal = maxVal == null ? p.scoreValue() : maxVal.max(p.scoreValue());
            if (p.targetAimlineValue() != null) {
                minVal = minVal.min(p.targetAimlineValue());
                maxVal = maxVal.max(p.targetAimlineValue());
            }
        }
        if (minVal == null || maxVal == null) {
            minVal = ZERO;
            maxVal = HUNDRED;
        }
        BigDecimal span = maxVal.subtract(minVal);
        if (span.compareTo(BigDecimal.ZERO) <= 0) {
            minVal = minVal.subtract(BigDecimal.TEN).max(ZERO);
            maxVal = maxVal.add(BigDecimal.TEN);
            span = maxVal.subtract(minVal);
        } else {
            BigDecimal pad = span.multiply(new BigDecimal("0.10")).setScale(2, RoundingMode.HALF_UP);
            minVal = minVal.subtract(pad).max(ZERO);
            maxVal = maxVal.add(pad);
            span = maxVal.subtract(minVal);
        }

        // 4 horizontal gridlines (top -> bottom).
        List<SvgGridLine> gridLines = new ArrayList<>();
        int plotHeight = CHART_Y_BOTTOM - CHART_Y_TOP;
        for (int i = 0; i < 4; i++) {
            int y = CHART_Y_TOP + (plotHeight * i) / 3;
            BigDecimal val = maxVal.subtract(
                    span.multiply(BigDecimal.valueOf(i)).divide(BigDecimal.valueOf(3), 1, RoundingMode.HALF_UP));
            gridLines.add(new SvgGridLine(y, val.stripTrailingZeros().toPlainString()));
        }

        boolean hasAimline = plan.baselineScore() != null && plan.targetScore() != null;
        int aimX1 = CHART_X_LEFT;
        int aimX2 = CHART_X_RIGHT;
        int aimY1 = hasAimline ? mapY(plan.baselineScore(), minVal, span) : CHART_Y_BOTTOM;
        int aimY2 = hasAimline ? mapY(plan.targetScore(), minVal, span) : CHART_Y_TOP;

        List<SvgChartPoint> points = new ArrayList<>();
        StringBuilder poly = new StringBuilder();
        for (ProgressProbeRow p : probes) {
            long offsetDays = Math.max(0L, Math.min(totalDays, ChronoUnit.DAYS.between(startDate, p.recordedOn())));
            int x = CHART_X_LEFT + (int) Math.round(((double) offsetDays / totalDays) * (CHART_X_RIGHT - CHART_X_LEFT));
            int y = mapY(p.scoreValue(), minVal, span);
            String mod = switch (p.trendStatus() == null ? "" : p.trendStatus()) {
                case "above_aimline" -> "cns-svg__pt--ok";
                case "below_aimline" -> "cns-svg__pt--warn";
                default -> "";
            };
            points.add(new SvgChartPoint(x, y, x - 3, y - 3, p.recordedOn(), p.scoreValue(), p.targetAimlineValue(), p.trendStatus(), mod));
            if (!poly.isEmpty()) {
                poly.append(' ');
            }
            poly.append(x).append(',').append(y);
        }

        String desc = "Baseline " + (plan.baselineScore() == null ? "unset" : plan.baselineScore().toPlainString())
                + " on " + startDate
                + " to target " + (plan.targetScore() == null ? "unset" : plan.targetScore().toPlainString())
                + " on " + endDate + "; " + probes.size() + " probe(s) recorded.";

        return new SvgTrendChartModel(
                true,
                title,
                desc,
                unit,
                plan.baselineScore(),
                plan.targetScore(),
                startDate.format(SHORT_DATE),
                endDate.format(SHORT_DATE),
                hasAimline,
                aimX1,
                aimY1,
                aimX2,
                aimY2,
                poly.toString(),
                gridLines,
                points);
    }

    public static BigDecimal computeAimlineValue(
            LocalDate startsOn, LocalDate targetEndOn, BigDecimal baseline, BigDecimal target, LocalDate recordedOn) {
        if (baseline == null || target == null || startsOn == null || recordedOn == null) {
            return null;
        }
        LocalDate end = targetEndOn == null || !targetEndOn.isAfter(startsOn) ? startsOn.plusDays(60) : targetEndOn;
        long totalDays = Math.max(1L, ChronoUnit.DAYS.between(startsOn, end));
        long elapsed = ChronoUnit.DAYS.between(startsOn, recordedOn);
        if (elapsed <= 0) {
            return baseline.setScale(2, RoundingMode.HALF_UP);
        }
        if (elapsed >= totalDays) {
            return target.setScale(2, RoundingMode.HALF_UP);
        }
        BigDecimal fraction = BigDecimal.valueOf(elapsed)
                .divide(BigDecimal.valueOf(totalDays), 6, RoundingMode.HALF_UP);
        return baseline.add(target.subtract(baseline).multiply(fraction)).setScale(2, RoundingMode.HALF_UP);
    }

    private static String classifyTrend(
            BigDecimal score, BigDecimal aimline, BigDecimal baseline, BigDecimal target) {
        if (aimline == null) {
            return "flat";
        }
        boolean higherIsBetter = baseline == null || target == null || target.compareTo(baseline) >= 0;
        BigDecimal diff = higherIsBetter ? score.subtract(aimline) : aimline.subtract(score);
        if (diff.compareTo(AIMLINE_TOLERANCE) > 0) {
            return "above_aimline";
        }
        if (diff.compareTo(AIMLINE_TOLERANCE.negate()) < 0) {
            return "below_aimline";
        }
        return "on_aimline";
    }

    private static int mapY(BigDecimal value, BigDecimal minVal, BigDecimal span) {
        if (span.compareTo(BigDecimal.ZERO) <= 0) {
            return (CHART_Y_TOP + CHART_Y_BOTTOM) / 2;
        }
        BigDecimal ratio = value.subtract(minVal).divide(span, 6, RoundingMode.HALF_UP);
        double clamped = Math.max(0.0, Math.min(1.0, ratio.doubleValue()));
        return CHART_Y_BOTTOM - (int) Math.round(clamped * (CHART_Y_BOTTOM - CHART_Y_TOP));
    }

    // ---- Internal queries & access checks ---------------------------------------------------------------

    private record PlanAccessCheck(MtssPlanSummary plan, StudentCounselingAccess studentAccess) {}
    private record StudentSchool(long schoolId, String gradeLevel) {}

    private PlanAccessCheck requirePlanAccess(DataSource ds, long actorUserId, long planId, boolean requireWrite) {
        if (!access.isModuleEnabled(ds)) {
            throw new SecurityException("Counseling module is disabled.");
        }
        int iripDeadlineDays = loadIripDeadlineDays(ds);
        MtssPlanSummary plan = JdbcClient.create(ds)
                .sql(basePlanSelectSql() + " WHERE mp.id = ? ")
                .param(planId)
                .query((rs, n) -> mapPlanSummary(rs, iripDeadlineDays, LocalDate.now()))
                .optional()
                .orElseThrow(() -> new IllegalArgumentException("MTSS intervention plan not found: " + planId));

        DeskAccess desk = access.deskAccessFor(ds, actorUserId);
        StudentCounselingAccess sa = access.studentAccessFor(ds, actorUserId, plan.studentId());
        if (!sa.canViewAny()) {
            throw new SecurityException("Not authorized to access MTSS plan " + planId);
        }
        if (sa.hostSchoolOnly() && !plan.appliesToHostSchools()) {
            throw new SecurityException("Host-school access restricted for MTSS plan " + planId);
        }
        if (desk.hasInterventionistRoleOnly()
                && plan.leadUserId() != actorUserId
                && !access.isAssignedToMtssPlan(ds, actorUserId, planId)) {
            throw new SecurityException("Interventionist is not assigned to MTSS plan " + planId);
        }
        if (requireWrite && !desk.canManageMtss()) {
            throw new SecurityException("Not authorized to modify MTSS plan " + planId);
        }
        return new PlanAccessCheck(plan, sa);
    }

    private static String basePlanSelectSql() {
        return """
                SELECT mp.id AS plan_id, mp.student_id, st.sis_id, st.first_name, st.last_name,
                       COALESCE(e.grade_level, st.grade_level) COLLATE DATABASE_DEFAULT AS grade_level,
                       mp.school_id, sc.name AS school_name, mp.school_year_id,
                       mp.tier, mp.domain, mp.status,
                       mp.goal_statement, mp.strategy_summary, mp.classroom_supports_summary,
                       mp.applies_to_host_schools, mp.metric_name, mp.metric_unit,
                       mp.baseline_score, mp.target_score, mp.monitoring_cadence_days,
                       mp.starts_on, mp.target_end_on,
                       mp.irip_identified_on, mp.irip_parent_notified_on,
                       mp.irip_read_at_home_provided, mp.irip_focus_area,
                       mp.lead_user_id, lead.display_name AS lead_name,
                       lp.recorded_on AS latest_probe_date, lp.score_value AS latest_probe_score,
                       lp.trend_status AS latest_trend_status, COALESCE(pc.probe_cnt, 0) AS probe_count,
                       fid.fidelity_delivery_pct
                FROM dbo.mtss_intervention_plans AS mp
                JOIN dbo.students AS st ON st.id = mp.student_id
                JOIN dbo.schools AS sc ON sc.id = mp.school_id
                JOIN dbo.users AS lead ON lead.id = mp.lead_user_id
                LEFT JOIN dbo.enrollments AS e
                  ON e.student_id = mp.student_id
                 AND e.school_year_id = mp.school_year_id
                 AND e.is_primary = 1
                 AND e.end_date IS NULL
                OUTER APPLY (
                    SELECT TOP (1) pp.recorded_on, pp.score_value, pp.trend_status
                    FROM dbo.mtss_progress_points AS pp
                    WHERE pp.plan_id = mp.id AND pp.voided_at IS NULL
                    ORDER BY pp.recorded_on DESC, pp.id DESC
                ) AS lp
                OUTER APPLY (
                    SELECT COUNT(*) AS probe_cnt
                    FROM dbo.mtss_progress_points AS pp2
                    WHERE pp2.plan_id = mp.id AND pp2.voided_at IS NULL
                ) AS pc
                OUTER APPLY (
                    SELECT
                        CASE WHEN SUM(CAST(fl.planned_minutes AS DECIMAL(12,2))) > 0
                             THEN CAST(ROUND(SUM(CAST(fl.delivered_minutes AS DECIMAL(12,2))) * 100.00 / SUM(CAST(fl.planned_minutes AS DECIMAL(12,2))), 2) AS DECIMAL(9,2))
                             ELSE NULL
                        END AS fidelity_delivery_pct
                    FROM dbo.mtss_fidelity_logs AS fl
                    WHERE fl.plan_id = mp.id
                ) AS fid
                """;
    }

    private static MtssPlanSummary mapPlanSummary(ResultSet rs, int iripDeadlineDays, LocalDate today) throws SQLException {
        LocalDate startsOn = toLocalDate(rs.getDate("starts_on"));
        LocalDate targetEndOn = toLocalDate(rs.getDate("target_end_on"));
        LocalDate iripIdentified = toLocalDate(rs.getDate("irip_identified_on"));
        LocalDate iripNotified = toLocalDate(rs.getDate("irip_parent_notified_on"));
        LocalDate latestProbe = toLocalDate(rs.getDate("latest_probe_date"));
        int cadence = rs.getInt("monitoring_cadence_days");
        String domain = rs.getString("domain");
        String status = rs.getString("status");

        LocalDate referenceDate = latestProbe != null ? latestProbe : startsOn;
        long daysSinceProbe = referenceDate == null ? 0L : Math.max(0L, ChronoUnit.DAYS.between(referenceDate, today));
        boolean probeOverdue = "active".equals(status) && referenceDate != null && daysSinceProbe > cadence;

        LocalDate iripDeadline = iripIdentified == null ? null : iripIdentified.plusDays(iripDeadlineDays);
        Long iripDaysRemaining = iripDeadline == null ? null : ChronoUnit.DAYS.between(today, iripDeadline);
        boolean iripUrgent = "active".equals(status)
                && "reading_irip".equals(domain)
                && iripDeadline != null
                && iripNotified == null
                && iripDaysRemaining <= 7L;

        return new MtssPlanSummary(
                rs.getLong("plan_id"),
                rs.getLong("student_id"),
                rs.getString("sis_id"),
                rs.getString("last_name") + ", " + rs.getString("first_name"),
                rs.getString("grade_level"),
                rs.getLong("school_id"),
                rs.getString("school_name"),
                rs.getLong("school_year_id"),
                rs.getString("tier"),
                domain,
                status,
                rs.getString("goal_statement"),
                rs.getString("strategy_summary"),
                rs.getString("classroom_supports_summary"),
                rs.getBoolean("applies_to_host_schools"),
                rs.getString("metric_name"),
                rs.getString("metric_unit"),
                rs.getBigDecimal("baseline_score"),
                rs.getBigDecimal("target_score"),
                cadence,
                startsOn,
                targetEndOn,
                iripIdentified,
                iripDeadline,
                iripNotified,
                rs.getBoolean("irip_read_at_home_provided"),
                rs.getString("irip_focus_area"),
                rs.getLong("lead_user_id"),
                rs.getString("lead_name"),
                latestProbe,
                rs.getBigDecimal("latest_probe_score"),
                rs.getString("latest_trend_status"),
                rs.getInt("probe_count"),
                probeOverdue,
                daysSinceProbe,
                iripUrgent,
                iripDaysRemaining,
                rs.getBigDecimal("fidelity_delivery_pct"));
    }

    private static List<ProgressProbeRow> queryProbes(JdbcClient jdbc, long planId) {
        return jdbc.sql("""
                        SELECT pp.id, pp.plan_id, pp.student_id, pp.recorded_on,
                               pp.score_value, pp.target_aimline_value, pp.trend_status,
                               pp.observation_note, u.display_name AS recorder_name, pp.created_at
                        FROM dbo.mtss_progress_points AS pp
                        JOIN dbo.users AS u ON u.id = pp.recorded_by_user_id
                        WHERE pp.plan_id = ? AND pp.voided_at IS NULL
                        ORDER BY pp.recorded_on ASC, pp.id ASC
                        """)
                .param(planId)
                .query((rs, n) -> {
                    Timestamp created = rs.getTimestamp("created_at");
                    return new ProgressProbeRow(
                            rs.getLong("id"),
                            rs.getLong("plan_id"),
                            rs.getLong("student_id"),
                            rs.getDate("recorded_on").toLocalDate(),
                            rs.getBigDecimal("score_value"),
                            rs.getBigDecimal("target_aimline_value"),
                            rs.getString("trend_status"),
                            rs.getString("observation_note"),
                            rs.getString("recorder_name"),
                            created == null ? null : created.toInstant());
                })
                .list();
    }

    private static List<FidelitySessionRow> queryFidelityLogs(JdbcClient jdbc, long planId) {
        return jdbc.sql("""
                        SELECT fl.id, fl.plan_id, fl.student_id, fl.session_date,
                               fl.planned_minutes, fl.delivered_minutes, fl.student_attendance,
                               fl.fidelity_met, u.display_name AS provider_name, fl.notes
                        FROM dbo.mtss_fidelity_logs AS fl
                        JOIN dbo.users AS u ON u.id = fl.provider_user_id
                        WHERE fl.plan_id = ?
                        ORDER BY fl.session_date DESC, fl.id DESC
                        """)
                .param(planId)
                .query((rs, n) -> new FidelitySessionRow(
                        rs.getLong("id"),
                        rs.getLong("plan_id"),
                        rs.getLong("student_id"),
                        rs.getDate("session_date").toLocalDate(),
                        rs.getInt("planned_minutes"),
                        rs.getInt("delivered_minutes"),
                        rs.getString("student_attendance"),
                        rs.getBoolean("fidelity_met"),
                        rs.getString("provider_name"),
                        rs.getString("notes")))
                .list();
    }

    private static List<MtssStaffAssignment> queryTeam(JdbcClient jdbc, long planId) {
        return jdbc.sql("""
                        SELECT mps.id, mps.plan_id, mps.user_id, u.display_name, mps.staff_role, mps.active
                        FROM dbo.mtss_plan_staff AS mps
                        JOIN dbo.users AS u ON u.id = mps.user_id
                        WHERE mps.plan_id = ? AND mps.active = 1
                        ORDER BY CASE WHEN mps.staff_role = N'lead_interventionist' THEN 0 ELSE 1 END, u.display_name
                        """)
                .param(planId)
                .query((rs, n) -> new MtssStaffAssignment(
                        rs.getLong("id"),
                        rs.getLong("plan_id"),
                        rs.getLong("user_id"),
                        rs.getString("display_name"),
                        rs.getString("staff_role"),
                        rs.getBoolean("active")))
                .list();
    }

    private static List<StaffOption> queryAssignableMtssStaff(JdbcClient jdbc, long schoolId) {
        return jdbc.sql("""
                        SELECT DISTINCT u.id, u.display_name, u.email
                        FROM dbo.users AS u
                        JOIN dbo.user_role_assignments AS ura ON ura.user_id = u.id
                        JOIN dbo.roles AS r ON r.id = ura.role_id
                        JOIN dbo.role_permissions AS rp ON rp.role_id = r.id
                        WHERE u.status = N'active'
                          AND ura.active = 1
                          AND (ura.ended_at IS NULL OR ura.ended_at > SYSUTCDATETIME())
                          AND (ura.school_id IS NULL OR ura.school_id = ?)
                          AND rp.permission_key IN (N'counseling.mtss_manage', N'counseling.mtss_view', N'counseling.desk')
                        ORDER BY u.display_name, u.id
                        """)
                .param(schoolId)
                .query((rs, n) -> new StaffOption(
                        rs.getLong("id"),
                        rs.getString("display_name"),
                        rs.getString("email")))
                .list();
    }

    private static List<SupportReferralRecord> queryRecentReferrals(JdbcClient jdbc, long studentId) {
        return jdbc.sql("""
                        SELECT r.id, r.student_id, st.sis_id, st.first_name, st.last_name, st.grade_level,
                               r.school_id, sc.name AS school_name, r.school_year_id,
                               r.referral_type, r.status, r.concern_summary, r.mtss_evidence_json,
                               sub.display_name AS submitted_by_name, r.submitted_at,
                               rev.display_name AS reviewed_by_name, r.reviewed_at,
                               r.linked_support_plan_id, r.decision_note
                        FROM dbo.counseling_support_referrals AS r
                        JOIN dbo.students AS st ON st.id = r.student_id
                        JOIN dbo.schools AS sc ON sc.id = r.school_id
                        JOIN dbo.users AS sub ON sub.id = r.submitted_by_user_id
                        LEFT JOIN dbo.users AS rev ON rev.id = r.reviewed_by_user_id
                        WHERE r.student_id = ?
                        ORDER BY r.submitted_at DESC, r.id DESC
                        """)
                .param(studentId)
                .query((rs, n) -> {
                    long linkedId = rs.getLong("linked_support_plan_id");
                    boolean linkedNull = rs.wasNull();
                    Timestamp subTs = rs.getTimestamp("submitted_at");
                    Timestamp revTs = rs.getTimestamp("reviewed_at");
                    return new SupportReferralRecord(
                            rs.getLong("id"),
                            rs.getLong("student_id"),
                            rs.getString("sis_id"),
                            rs.getString("last_name") + ", " + rs.getString("first_name"),
                            rs.getString("grade_level"),
                            rs.getLong("school_id"),
                            rs.getString("school_name"),
                            rs.getLong("school_year_id"),
                            rs.getString("referral_type"),
                            rs.getString("status"),
                            rs.getString("concern_summary"),
                            rs.getString("mtss_evidence_json"),
                            rs.getString("submitted_by_name"),
                            subTs == null ? null : subTs.toInstant(),
                            rs.getString("reviewed_by_name"),
                            revTs == null ? null : revTs.toInstant(),
                            linkedNull ? null : linkedId,
                            rs.getString("decision_note"));
                })
                .list();
    }

    private static String buildFrozenEvidenceJson(MtssPlanDetail detail, Instant frozenAt) {
        MtssPlanSummary p = detail.plan();
        ObjectNode root = JSON.createObjectNode();
        root.put("planId", p.planId());
        root.put("tier", p.tier());
        root.put("domain", p.domain());
        root.put("startsOn", p.startsOn() == null ? "" : p.startsOn().toString());
        root.put("weeksInTier", detail.weeksInTier());
        root.put("metricName", p.metricName());
        root.put("metricUnit", p.metricUnit());
        if (p.baselineScore() != null) {
            root.put("baselineScore", p.baselineScore().toPlainString());
        }
        if (p.targetScore() != null) {
            root.put("targetScore", p.targetScore().toPlainString());
        }
        root.put("probeCount", detail.probes().size());
        if (p.latestProbeScore() != null) {
            root.put("latestScore", p.latestProbeScore().toPlainString());
        }
        if (p.latestTrendStatus() != null) {
            root.put("latestTrend", p.latestTrendStatus());
        }
        root.put("fidelitySessions", detail.fidelityLogs().size());
        root.put("totalPlannedMinutes", detail.totalPlannedMinutes());
        root.put("totalDeliveredMinutes", detail.totalDeliveredMinutes());
        if (detail.fidelityDeliveryPct() != null) {
            root.put("fidelityDeliveryPct", detail.fidelityDeliveryPct().toPlainString());
        }
        if (p.isIrip()) {
            root.put("iripIdentifiedOn", p.iripIdentifiedOn() == null ? "" : p.iripIdentifiedOn().toString());
            root.put("iripParentNotifiedOn", p.iripParentNotifiedOn() == null ? "" : p.iripParentNotifiedOn().toString());
            root.put("iripReadAtHomeProvided", p.iripReadAtHomeProvided());
        }
        ArrayNode probesArr = root.putArray("probes");
        for (ProgressProbeRow pr : detail.probes()) {
            ObjectNode pn = probesArr.addObject();
            pn.put("recordedOn", pr.recordedOn().toString());
            pn.put("scoreValue", pr.scoreValue().toPlainString());
            if (pr.targetAimlineValue() != null) {
                pn.put("targetAimlineValue", pr.targetAimlineValue().toPlainString());
            }
            if (pr.trendStatus() != null) {
                pn.put("trendStatus", pr.trendStatus());
            }
        }
        root.put("frozenAtUtc", frozenAt.toString());
        return JSON.writeValueAsString(root);
    }

    private static void upsertPlanStaff(
            java.sql.Connection conn, long planId, long userId, String staffRole, LocalDateTime nowUtc)
            throws SQLException {
        Long existingId = null;
        try (PreparedStatement find = conn.prepareStatement(
                "SELECT id FROM dbo.mtss_plan_staff WHERE plan_id = ? AND user_id = ? AND active = 1")) {
            find.setLong(1, planId);
            find.setLong(2, userId);
            try (ResultSet rs = find.executeQuery()) {
                if (rs.next()) {
                    existingId = rs.getLong(1);
                }
            }
        }
        if (existingId != null) {
            try (PreparedStatement upd = conn.prepareStatement(
                    "UPDATE dbo.mtss_plan_staff SET staff_role = ?, updated_at = ? WHERE id = ?")) {
                upd.setString(1, staffRole);
                upd.setObject(2, nowUtc);
                upd.setLong(3, existingId);
                upd.executeUpdate();
            }
        } else {
            try (PreparedStatement ins = conn.prepareStatement("""
                    INSERT INTO dbo.mtss_plan_staff (plan_id, user_id, staff_role, active, created_at, updated_at)
                    VALUES (?, ?, ?, 1, ?, ?)
                    """)) {
                ins.setLong(1, planId);
                ins.setLong(2, userId);
                ins.setString(3, staffRole);
                ins.setObject(4, nowUtc);
                ins.setObject(5, nowUtc);
                ins.executeUpdate();
            }
        }
    }

    private int loadIripDeadlineDays(DataSource ds) {
        int configured = JdbcClient.create(ds)
                .sql("SELECT irip_creation_deadline_days FROM dbo.counseling_district_settings WHERE id = 1")
                .query(Integer.class)
                .optional()
                .orElse(0);
        if (configured > 0) {
            return configured;
        }
        return counselingPack.earlyLiteracySpec().map(CounselingCompliancePack.LiteracyInterventionSpec::creationDeadlineDays).orElse(30);
    }

    private static StudentSchool requireStudentSchool(DataSource ds, long studentId, long schoolYearId) {
        return JdbcClient.create(ds)
                .sql("""
                        SELECT COALESCE(e.school_id, s.school_id) AS school_id,
                               COALESCE(e.grade_level, s.grade_level) COLLATE DATABASE_DEFAULT AS grade_level
                        FROM dbo.students AS s
                        LEFT JOIN dbo.enrollments AS e
                          ON e.student_id = s.id
                         AND e.school_year_id = ?
                         AND e.is_primary = 1
                         AND e.end_date IS NULL
                        WHERE s.id = ?
                        """)
                .params(schoolYearId, studentId)
                .query((rs, n) -> new StudentSchool(rs.getLong("school_id"), rs.getString("grade_level")))
                .optional()
                .orElseThrow(() -> new IllegalArgumentException("Student not found: " + studentId));
    }

    private static boolean matchesStatusFilter(MtssPlanSummary p, String normStatus) {
        if (normStatus.isEmpty() || "all".equals(normStatus)) {
            return true;
        }
        return switch (normStatus) {
            case "overdue_check" -> p.probeOverdue();
            case "irip_deadline" -> p.iripDeadlineUrgent();
            default -> normStatus.equals(p.status());
        };
    }

    private static String normalizeLang(String raw) {
        if (raw == null || raw.isBlank()) {
            return "en";
        }
        String s = raw.trim().toLowerCase(Locale.ROOT);
        if (s.startsWith("es")) return "es";
        if (s.startsWith("ar")) return "ar";
        if (s.startsWith("bn")) return "bn";
        return "en";
    }

    private static Map<String, String> iripLabelsFor(String lang) {
        Map<String, String> m = new LinkedHashMap<>();
        switch (lang) {
            case "es" -> {
                m.put("title", "Plan Individual de Mejora de Lectura (IRIP)");
                m.put("citation", "Ley Read by Grade Three de Michigan (MCL 380.1280f)");
                m.put("back", "Volver al plan");
                m.put("print", "Imprimir aviso");
                m.put("student", "Estudiante");
                m.put("sisId", "ID del estudiante");
                m.put("grade", "Grado");
                m.put("year", "Ciclo escolar");
                m.put("identifiedOn", "Fecha de identificacion");
                m.put("deadlineOn", "Plazo legal de 30 dias");
                m.put("notifiedOn", "Fecha de notificacion familiar");
                m.put("focusArea", "Area de enfoque de lectura");
                m.put("goal", "Meta de intervencion");
                m.put("strategy", "Estrategia de apoyo escolar");
                m.put("monitoring", "Seguimiento de progreso");
                m.put("readAtHomeTitle", "Plan de Lectura en Casa");
                m.put("readAtHomeBody", "Practique lectura diaria en voz alta de 15 a 20 minutos, repase sonidos y palabras nuevas, y comente los cuentos juntos.");
                m.put("leadStaff", "Especialista responsable");
                m.put("guardianSig", "Firma del padre, madre o tutor y fecha");
                m.put("schoolSig", "Firma del representante escolar y fecha");
            }
            case "ar" -> {
                m.put("title", "\u062e\u0637\u0629 \u062a\u062d\u0633\u064a\u0646 \u0627\u0644\u0642\u0631\u0627\u0621\u0629 \u0627\u0644\u0641\u0631\u062f\u064a\u0629 (IRIP)");
                m.put("citation", "\u0642\u0627\u0646\u0648\u0646 \u0627\u0644\u0642\u0631\u0627\u0621\u0629 \u0628\u062d\u0644\u0648\u0644 \u0627\u0644\u0635\u0641 \u0627\u0644\u062b\u0627\u0644\u062b \u0641\u064a \u0645\u064a\u0634\u064a\u063a\u0627\u0646 (MCL 380.1280f)");
                m.put("back", "\u0627\u0644\u0639\u0648\u062f\u0629 \u0625\u0644\u0649 \u0627\u0644\u062e\u0637\u0629");
                m.put("print", "\u0637\u0628\u0627\u0639\u0629 \u0627\u0644\u0625\u0634\u0639\u0627\u0631");
                m.put("student", "\u0627\u0644\u0637\u0627\u0644\u0628");
                m.put("sisId", "\u0631\u0642\u0645 \u0627\u0644\u0637\u0627\u0644\u0628");
                m.put("grade", "\u0627\u0644\u0635\u0641");
                m.put("year", "\u0627\u0644\u0639\u0627\u0645 \u0627\u0644\u062f\u0631\u0627\u0633\u064a");
                m.put("identifiedOn", "\u062a\u0627\u0631\u064a\u062e \u0627\u0644\u062a\u062d\u062f\u064a\u062f");
                m.put("deadlineOn", "\u0627\u0644\u0645\u0648\u0639\u062f \u0627\u0644\u0642\u0627\u0646\u0648\u0646\u064a (30 \u064a\u0648\u0645\u0627)");
                m.put("notifiedOn", "\u062a\u0627\u0631\u064a\u062e \u0625\u0634\u0639\u0627\u0631 \u0648\u0644\u064a \u0627\u0644\u0623\u0645\u0631");
                m.put("focusArea", "\u0645\u062c\u0627\u0644 \u0627\u0644\u062a\u0631\u0643\u064a\u0632 \u0641\u064a \u0627\u0644\u0642\u0631\u0627\u0621\u0629");
                m.put("goal", "\u0647\u062f\u0641 \u0627\u0644\u062a\u062f\u062e\u0644");
                m.put("strategy", "\u062e\u0637\u0629 \u0627\u0644\u062f\u0639\u0645 \u0627\u0644\u0645\u062f\u0631\u0633\u064a");
                m.put("monitoring", "\u0645\u062a\u0627\u0628\u0639\u0629 \u0627\u0644\u062a\u0642\u062f\u0645");
                m.put("readAtHomeTitle", "\u062e\u0637\u0629 \u0627\u0644\u0642\u0631\u0627\u0621\u0629 \u0641\u064a \u0627\u0644\u0645\u0646\u0632\u0644");
                m.put("readAtHomeBody", "\u0627\u0642\u0631\u0623 \u0645\u0639 \u0637\u0641\u0644\u0643 \u064a\u0648\u0645\u064a\u0627 \u0644\u0645\u062f\u0629 15 \u0625\u0644\u0649 20 \u062f\u0642\u064a\u0642\u0629 \u0648\u0646\u0627\u0642\u0634 \u0627\u0644\u0643\u0644\u0645\u0627\u062a \u0648\u0627\u0644\u0642\u0635\u0635 \u0645\u0639\u0627.");
                m.put("leadStaff", "\u0627\u0644\u0645\u062e\u062a\u0635 \u0627\u0644\u0645\u0633\u0624\u0648\u0644");
                m.put("guardianSig", "\u062a\u0648\u0642\u064a\u0639 \u0648\u0644\u064a \u0627\u0644\u0623\u0645\u0631 \u0648\u0627\u0644\u062a\u0627\u0631\u064a\u062e");
                m.put("schoolSig", "\u062a\u0648\u0642\u064a\u0639 \u0645\u0645\u062b\u0644 \u0627\u0644\u0645\u062f\u0631\u0633\u0629 \u0648\u0627\u0644\u062a\u0627\u0631\u064a\u062e");
            }
            case "bn" -> {
                m.put("title", "\u09ac\u09cd\u09af\u0995\u09cd\u09a4\u09bf\u0997\u09a4 \u09aa\u09a0\u09a8 \u0989\u09a8\u09cd\u09a8\u09df\u09a8 \u09aa\u09b0\u09bf\u0995\u09b2\u09cd\u09aa\u09a8\u09be (IRIP)");
                m.put("citation", "\u09ae\u09bf\u09b6\u09bf\u0997\u09be\u09a8 Read by Grade Three \u0986\u0987\u09a8 (MCL 380.1280f)");
                m.put("back", "\u09aa\u09b0\u09bf\u0995\u09b2\u09cd\u09aa\u09a8\u09be\u09df \u09ab\u09bf\u09b0\u09c1\u09a8");
                m.put("print", "\u09a8\u09cb\u099f\u09bf\u09b6 \u09aa\u09cd\u09b0\u09bf\u09a8\u09cd\u099f \u0995\u09b0\u09c1\u09a8");
                m.put("student", "\u09b6\u09bf\u0995\u09cd\u09b7\u09be\u09b0\u09cd\u09a5\u09c0");
                m.put("sisId", "\u09b6\u09bf\u0995\u09cd\u09b7\u09be\u09b0\u09cd\u09a5\u09c0 \u0986\u0987\u09a1\u09bf");
                m.put("grade", "\u09b6\u09cd\u09b0\u09c7\u09a3\u09bf");
                m.put("year", "\u09b6\u09bf\u0995\u09cd\u09b7\u09be\u09ac\u09b0\u09cd\u09b7");
                m.put("identifiedOn", "\u09b6\u09a8\u09be\u0995\u09cd\u09a4\u0995\u09b0\u09a3\u09c7\u09b0 \u09a4\u09be\u09b0\u09bf\u0996");
                m.put("deadlineOn", "30 \u09a6\u09bf\u09a8\u09c7\u09b0 \u09b8\u09ae\u09df\u09b8\u09c0\u09ae\u09be");
                m.put("notifiedOn", "\u0985\u09ad\u09bf\u09ad\u09be\u09ac\u0995 \u0985\u09ac\u09b9\u09bf\u09a4\u0995\u09b0\u09a3\u09c7\u09b0 \u09a4\u09be\u09b0\u09bf\u0996");
                m.put("focusArea", "\u09aa\u09a0\u09a8 \u0997\u09c1\u09b0\u09c1\u09a4\u09cd\u09ac\u09c7\u09b0 \u0995\u09cd\u09b7\u09c7\u09a4\u09cd\u09b0");
                m.put("goal", "\u09b8\u09b9\u09be\u09df\u09a4\u09be \u09b2\u0995\u09cd\u09b7\u09cd\u09af");
                m.put("strategy", "\u09ac\u09bf\u09a6\u09cd\u09af\u09be\u09b2\u09df\u09c7\u09b0 \u09b8\u09b9\u09be\u09df\u09a4\u09be \u0995\u09cc\u09b6\u09b2");
                m.put("monitoring", "\u0985\u0997\u09cd\u09b0\u0997\u09a4\u09bf \u09aa\u09b0\u09cd\u09af\u09ac\u09c7\u0995\u09cd\u09b7\u09a3");
                m.put("readAtHomeTitle", "\u09ac\u09be\u09b8\u09be\u09df \u09aa\u09dc\u09be\u09b0 \u09aa\u09b0\u09bf\u0995\u09b2\u09cd\u09aa\u09a8\u09be");
                m.put("readAtHomeBody", "\u09aa\u09cd\u09b0\u09a4\u09bf\u09a6\u09bf\u09a8 15 \u09a5\u09c7\u0995\u09c7 20 \u09ae\u09bf\u09a8\u09bf\u099f \u098f\u0995\u09b8\u09be\u09a5\u09c7 \u099c\u09cb\u09b0\u09c7 \u09aa\u09dc\u09c1\u09a8 \u098f\u09ac\u0982 \u09a8\u09a4\u09c1\u09a8 \u09b6\u09ac\u09cd\u09a6 \u0993 \u0997\u09b2\u09cd\u09aa \u09a8\u09bf\u09df\u09c7 \u0986\u09b2\u09cb\u099a\u09a8\u09be \u0995\u09b0\u09c1\u09a8\u0964");
                m.put("leadStaff", "\u09a6\u09be\u09df\u09bf\u09a4\u09cd\u09ac\u09aa\u09cd\u09b0\u09be\u09aa\u09cd\u09a4 \u09b6\u09bf\u0995\u09cd\u09b7\u0995");
                m.put("guardianSig", "\u0985\u09ad\u09bf\u09ad\u09be\u09ac\u0995\u09c7\u09b0 \u09b8\u09cd\u09ac\u09be\u0995\u09cd\u09b7\u09b0 \u0993 \u09a4\u09be\u09b0\u09bf\u0996");
                m.put("schoolSig", "\u09ac\u09bf\u09a6\u09cd\u09af\u09be\u09b2\u09df \u09aa\u09cd\u09b0\u09a4\u09bf\u09a8\u09bf\u09a7\u09bf\u09b0 \u09b8\u09cd\u09ac\u09be\u0995\u09cd\u09b7\u09b0 \u0993 \u09a4\u09be\u09b0\u09bf\u0996");
            }
            default -> {
                m.put("title", "Individual Reading Improvement Plan (IRIP) Family Notice");
                m.put("citation", "Michigan Read by Grade Three (MCL 380.1280f)");
                m.put("back", "Back to plan");
                m.put("print", "Print notice");
                m.put("student", "Student");
                m.put("sisId", "Student ID");
                m.put("grade", "Grade");
                m.put("year", "School year");
                m.put("identifiedOn", "Identified on");
                m.put("deadlineOn", "30-day statutory deadline");
                m.put("notifiedOn", "Family notified on");
                m.put("focusArea", "Literacy focus area");
                m.put("goal", "Intervention goal");
                m.put("strategy", "School support strategy");
                m.put("monitoring", "Progress-monitoring schedule");
                m.put("readAtHomeTitle", "Read-at-Home Family Plan");
                m.put("readAtHomeBody", "Read aloud together for 15 to 20 minutes daily, practice letter sounds and high-frequency words, and talk about stories together.");
                m.put("leadStaff", "Lead intervention staff");
                m.put("guardianSig", "Parent / Guardian signature and date");
                m.put("schoolSig", "School representative signature and date");
            }
        }
        return m;
    }

    private static String requireEnum(String raw, Set<String> allowed, String label) {
        String norm = raw == null ? "" : raw.trim().toLowerCase(Locale.ROOT);
        if (!allowed.contains(norm)) {
            throw new IllegalArgumentException("Unsupported " + label + ": " + raw);
        }
        return norm;
    }

    private static String requireText(String raw, String label, int maxLen) {
        if (raw == null || raw.isBlank()) {
            throw new IllegalArgumentException(label + " is required.");
        }
        String trimmed = raw.trim();
        return trimmed.length() > maxLen ? trimmed.substring(0, maxLen) : trimmed;
    }

    private static String trimToNull(String raw, int maxLen) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String trimmed = raw.trim();
        return trimmed.length() > maxLen ? trimmed.substring(0, maxLen) : trimmed;
    }

    private static BigDecimal scale2(BigDecimal val) {
        return val == null ? null : val.setScale(2, RoundingMode.HALF_UP);
    }

    private static LocalDate toLocalDate(Date d) {
        return d == null ? null : d.toLocalDate();
    }

    private static String normalizeFilter(String raw) {
        return raw == null ? "" : raw.trim().toLowerCase(Locale.ROOT);
    }

    private static void setNullableDecimal(PreparedStatement ps, int idx, BigDecimal val) throws SQLException {
        if (val == null) {
            ps.setNull(idx, Types.DECIMAL);
        } else {
            ps.setBigDecimal(idx, val);
        }
    }

    private static void setNullableString(PreparedStatement ps, int idx, String val) throws SQLException {
        if (val == null || val.isBlank()) {
            ps.setNull(idx, Types.NVARCHAR);
        } else {
            ps.setString(idx, val);
        }
    }

    private static void setNullableDate(PreparedStatement ps, int idx, LocalDate val) throws SQLException {
        if (val == null) {
            ps.setNull(idx, Types.DATE);
        } else {
            ps.setDate(idx, Date.valueOf(val));
        }
    }
}
