package org.hydrogen.domain.sped;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.sql.Date;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Types;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import javax.sql.DataSource;
import org.hydrogen.db.audit.ActorContextConnection;
import org.hydrogen.domain.sped.SpecialProgramsPhase2Models.AccommodationReceiptAuditMatrix;
import org.hydrogen.domain.sped.SpecialProgramsPhase2Models.AccommodationReceiptRecord;
import org.hydrogen.domain.sped.SpecialProgramsPhase2Models.PlanReceiptAuditRow;
import org.hydrogen.domain.sped.SpecialProgramsPhase2Models.PlanTeacherReceiptStatus;
import org.hydrogen.domain.sped.SpecialProgramsPhase2Models.TeacherAccommodationQueueItem;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Domain service for Phase 2 Teacher Tier-1 Accommodation Read-Receipts and Case-Manager / Director
 * Compliance Audit Matrix ({@code dbo.plan_accommodation_receipts}).
 *
 * <p>Computes a deterministic {@code plan_revision_sha256} across sorted active {@code dbo.plan_accommodations}
 * rows of a support plan so adding, modifying, or deactivating any accommodation automatically invalidates
 * prior teacher acknowledgments until teachers re-acknowledge the updated revision.
 */
public class SpedAccommodationReceiptService {

    private static final int IN_CHUNK_SIZE = 500;
    private static final BigDecimal HUNDRED = new BigDecimal("100.00");

    private final SpedAccessService accessService;
    private final SpedDistrictSettingsService settingsService;

    public SpedAccommodationReceiptService(
            SpedAccessService accessService, SpedDistrictSettingsService settingsService) {
        this.accessService = Objects.requireNonNull(accessService, "accessService");
        this.settingsService = Objects.requireNonNull(settingsService, "settingsService");
    }

    // ---- 1. Deterministic Plan Revision SHA-256 --------------------------------------------------------

    /**
     * Computes a deterministic 64-character lowercase SHA-256 digest over all active
     * {@code dbo.plan_accommodations} rows belonging to {@code supportPlanId}, ordered by
     * {@code sort_order ASC, id ASC}.
     */
    public String computePlanRevisionSha256(DataSource ds, long supportPlanId) {
        Objects.requireNonNull(ds, "ds");
        return computePlanRevisionSha256(JdbcClient.create(ds), supportPlanId);
    }

    static String computePlanRevisionSha256(JdbcClient jdbc, long supportPlanId) {
        List<String> lines = jdbc.sql("""
                        SELECT id,
                               category,
                               description,
                               applies_to_host_schools,
                               accommodation_scope,
                               state_assessment_program,
                               state_accommodation_code,
                               is_modification,
                               frequency_or_condition,
                               sort_order
                        FROM dbo.plan_accommodations
                        WHERE support_plan_id = ?
                          AND active = 1
                        ORDER BY sort_order ASC, id ASC
                        """)
                .param(supportPlanId)
                .query((rs, n) -> rs.getLong("id")
                        + "|" + safe(rs.getString("category"))
                        + "|" + safe(rs.getString("description"))
                        + "|" + (rs.getBoolean("applies_to_host_schools") ? "1" : "0")
                        + "|" + safe(rs.getString("accommodation_scope"))
                        + "|" + safe(rs.getString("state_assessment_program"))
                        + "|" + safe(rs.getString("state_accommodation_code"))
                        + "|" + (rs.getBoolean("is_modification") ? "1" : "0")
                        + "|" + safe(rs.getString("frequency_or_condition"))
                        + "|" + rs.getInt("sort_order"))
                .list();

        StringBuilder canonical = new StringBuilder("v1|plan=").append(supportPlanId).append('\n');
        for (String line : lines) {
            canonical.append(line).append('\n');
        }
        return sha256Hex(canonical.toString());
    }

    // ---- 2. Teacher Tier-1 "My Students' Accommodations" Queue -----------------------------------------

    /**
     * Loads the Tier-1 "My Students' Accommodations" queue for {@code teacherUserId}, showing ONLY
     * active students currently on {@code teacherUserId}'s active section roster with active support plans
     * and active accommodations, plus whether the teacher has acknowledged the current revision SHA-256.
     *
     * <p>Strictly enforces Tier-1 host-school isolation ({@code applies_to_host_schools = 1}) and NEVER
     * exposes disability codes, LRE, goals, PLAAFP, or Tier-3 clinical data.
     */
    public List<TeacherAccommodationQueueItem> listMyStudentsAccommodationsQueue(
            DataSource ds, long teacherUserId, Long schoolYearId) {
        Objects.requireNonNull(ds, "ds");
        accessService.requirePermission(ds, teacherUserId, SpedAccessService.PERM_ACCOMMODATIONS_ACK);

        long effectiveYear = (schoolYearId != null && schoolYearId > 0)
                ? schoolYearId
                : settingsService.resolveCurrentSchoolYearId(ds);
        LocalDate today = LocalDate.now();
        JdbcClient jdbc = JdbcClient.create(ds);

        record RosterPlanRow(
                long supportPlanId,
                long studentId,
                String sisId,
                String firstName,
                String lastName,
                long planSchoolId,
                long sectionSchoolYearId,
                long sectionId,
                long sectionSchoolId,
                Long hostSchoolId,
                String courseTitle,
                String sectionNumber,
                String planType) {

            boolean isHomeSection() {
                return hostSchoolId == null && sectionSchoolId == planSchoolId;
            }
        }

        List<RosterPlanRow> rawRows = jdbc.sql("""
                        SELECT sp.id AS support_plan_id,
                               sp.student_id,
                               st.sis_id,
                               st.first_name,
                               st.last_name,
                               sp.school_id AS plan_school_id,
                               sec.school_year_id AS section_school_year_id,
                               sec.id AS section_id,
                               sec.school_id AS section_school_id,
                               sec.host_school_id,
                               c.title AS course_title,
                               sec.section_number,
                               sp.plan_type
                        FROM dbo.section_teachers stch
                        JOIN dbo.sections sec
                          ON sec.id = stch.section_id
                         AND sec.active = 1
                         AND sec.school_year_id = ?
                        JOIN dbo.courses c ON c.id = sec.course_id
                        JOIN dbo.student_schedules ss
                          ON ss.section_id = sec.id
                         AND ss.status = N'active'
                         AND (ss.end_date IS NULL OR ss.end_date >= ?)
                        JOIN dbo.support_plans sp
                          ON sp.student_id = ss.student_id
                         AND sp.status = N'active'
                        JOIN dbo.students st ON st.id = sp.student_id
                        WHERE stch.user_id = ?
                          AND stch.active = 1
                          AND (stch.starts_on IS NULL OR stch.starts_on <= ?)
                          AND (stch.ends_on IS NULL OR stch.ends_on >= ?)
                          AND EXISTS (
                              SELECT 1 FROM dbo.plan_accommodations pa
                              WHERE pa.support_plan_id = sp.id AND pa.active = 1
                          )
                        ORDER BY st.last_name ASC, st.first_name ASC, sp.id ASC, sec.id ASC
                        """)
                .params(effectiveYear, Date.valueOf(today), teacherUserId, Date.valueOf(today), Date.valueOf(today))
                .query((rs, n) -> new RosterPlanRow(
                        rs.getLong("support_plan_id"),
                        rs.getLong("student_id"),
                        rs.getString("sis_id"),
                        rs.getString("first_name"),
                        rs.getString("last_name"),
                        rs.getLong("plan_school_id"),
                        rs.getLong("section_school_year_id"),
                        rs.getLong("section_id"),
                        rs.getLong("section_school_id"),
                        nullableLong(rs, "host_school_id"),
                        rs.getString("course_title"),
                        rs.getString("section_number"),
                        rs.getString("plan_type")))
                .list();

        if (rawRows.isEmpty()) {
            return List.of();
        }

        // Deduplicate per support_plan_id; if any taught section is a home section, full Tier-1 accommodations apply.
        Map<Long, RosterPlanRow> representativeByPlan = new LinkedHashMap<>();
        Map<Long, Boolean> hostOnlyByPlan = new HashMap<>();
        for (RosterPlanRow row : rawRows) {
            representativeByPlan.putIfAbsent(row.supportPlanId(), row);
            boolean currentlyHostOnly = hostOnlyByPlan.getOrDefault(row.supportPlanId(), true);
            if (row.isHomeSection()) {
                hostOnlyByPlan.put(row.supportPlanId(), false);
                representativeByPlan.put(row.supportPlanId(), row);
            } else {
                hostOnlyByPlan.put(row.supportPlanId(), currentlyHostOnly);
            }
        }

        List<TeacherAccommodationQueueItem> out = new ArrayList<>(representativeByPlan.size());
        for (RosterPlanRow row : representativeByPlan.values()) {
            boolean hostOnly = hostOnlyByPlan.getOrDefault(row.supportPlanId(), false);
            List<PlanAccommodation> accommodations = loadActiveAccommodations(jdbc, row.supportPlanId(), row.planType(), hostOnly);
            if (accommodations.isEmpty()) {
                continue;
            }
            String currentSha = computePlanRevisionSha256(jdbc, row.supportPlanId());
            Optional<Instant> ackAt = findReceiptAcknowledgedAt(jdbc, row.supportPlanId(), teacherUserId, currentSha);
            out.add(new TeacherAccommodationQueueItem(
                    row.supportPlanId(),
                    row.studentId(),
                    row.sisId(),
                    row.firstName(),
                    row.lastName(),
                    row.planSchoolId(),
                    row.sectionSchoolYearId(),
                    row.sectionId(),
                    row.courseTitle(),
                    row.sectionNumber(),
                    row.planType(),
                    hostOnly,
                    currentSha,
                    ackAt.isPresent(),
                    ackAt.orElse(null),
                    accommodations));
        }
        return List.copyOf(out);
    }

    // ---- 3. Idempotent 1-Click Teacher Read-Receipt Upsert ---------------------------------------------

    /**
     * Records an idempotent teacher/staff read-receipt acknowledgment for the current revision SHA-256 of
     * {@code supportPlanId}. Calling this twice for the same revision returns the existing receipt cleanly
     * without duplicating rows.
     */
    public AccommodationReceiptRecord acknowledgePlanAccommodations(
            DataSource ds, long teacherUserId, long supportPlanId, Long sectionId) {
        Objects.requireNonNull(ds, "ds");
        accessService.requirePermission(ds, teacherUserId, SpedAccessService.PERM_ACCOMMODATIONS_ACK);

        JdbcClient jdbc = JdbcClient.create(ds);
        PlanRef plan = loadPlanRef(jdbc, supportPlanId)
                .orElseThrow(() -> new SpedNotFoundException("Support plan " + supportPlanId + " not found"));
        if (!"active".equalsIgnoreCase(plan.status())) {
            throw new SpedValidationException("Cannot acknowledge accommodations on a non-active support plan");
        }

        SpedAccessDecision access = accessService.evaluatePlanAccess(ds, teacherUserId, plan.studentId(), supportPlanId);
        if (!access.tier().canViewAccommodations()) {
            throw new SpedAccessDeniedException(
                    "User " + teacherUserId + " lacks Tier-1 accommodation access for support plan " + supportPlanId);
        }

        List<PlanAccommodation> visibleAccomms = loadActiveAccommodations(
                jdbc, supportPlanId, plan.planType(), access.hostOnlyAccommodations());
        if (visibleAccomms.isEmpty()) {
            throw new SpedValidationException("Support plan " + supportPlanId + " has no active accommodations to acknowledge");
        }

        LocalDate today = LocalDate.now();
        SectionContext sectionCtx = resolveSectionContext(jdbc, teacherUserId, plan.studentId(), sectionId, today);
        if (sectionId != null && sectionCtx == null) {
            throw new SpedAccessDeniedException(
                    "Section " + sectionId + " is not an active roster section linking teacher " + teacherUserId
                            + " and student " + plan.studentId());
        }
        Long resolvedSectionId = sectionCtx != null ? sectionCtx.sectionId() : null;
        long resolvedYearId = sectionCtx != null
                ? sectionCtx.schoolYearId()
                : (plan.schoolYearId() != null ? plan.schoolYearId() : settingsService.resolveCurrentSchoolYearId(ds));

        String currentSha = computePlanRevisionSha256(jdbc, supportPlanId);

        long receiptId = inAuditedTx(ds, teacherUserId, conn -> {
            try (PreparedStatement find = conn.prepareStatement("""
                    SELECT id
                    FROM dbo.plan_accommodation_receipts WITH (UPDLOCK, HOLDLOCK)
                    WHERE support_plan_id = ?
                      AND teacher_user_id = ?
                      AND plan_revision_sha256 = ?
                    """)) {
                find.setLong(1, supportPlanId);
                find.setLong(2, teacherUserId);
                find.setString(3, currentSha);
                try (ResultSet rs = find.executeQuery()) {
                    if (rs.next()) {
                        return rs.getLong("id");
                    }
                }
            }

            try (PreparedStatement ins = conn.prepareStatement("""
                    INSERT INTO dbo.plan_accommodation_receipts (
                        support_plan_id, student_id, school_year_id, teacher_user_id,
                        section_id, plan_revision_sha256
                    )
                    VALUES (?, ?, ?, ?, ?, ?)
                    """, Statement.RETURN_GENERATED_KEYS)) {
                ins.setLong(1, supportPlanId);
                ins.setLong(2, plan.studentId());
                ins.setLong(3, resolvedYearId);
                ins.setLong(4, teacherUserId);
                setNullableLong(ins, 5, resolvedSectionId);
                ins.setString(6, currentSha);
                ins.executeUpdate();
                try (ResultSet keys = ins.getGeneratedKeys()) {
                    if (!keys.next()) {
                        throw new IllegalStateException("Insert into plan_accommodation_receipts returned no key");
                    }
                    return keys.getLong(1);
                }
            }
        });

        return JdbcClient.create(ds)
                .sql("""
                        SELECT id, support_plan_id, student_id, school_year_id,
                               teacher_user_id, section_id, plan_revision_sha256, acknowledged_at
                        FROM dbo.plan_accommodation_receipts
                        WHERE id = ?
                        """)
                .param(receiptId)
                .query((rs, n) -> new AccommodationReceiptRecord(
                        rs.getLong("id"),
                        rs.getLong("support_plan_id"),
                        rs.getLong("student_id"),
                        rs.getLong("school_year_id"),
                        rs.getLong("teacher_user_id"),
                        nullableLong(rs, "section_id"),
                        rs.getString("plan_revision_sha256"),
                        utcInstant(rs, "acknowledged_at")))
                .single();
    }

    // ---- 4. Case-Manager / Director Compliance Audit Matrix --------------------------------------------

    /**
     * Computes per-plan and overall teacher accommodation read-receipt compliance rates for all active plans
     * visible to {@code actorUserId} (requires {@code sped.view_plans}, {@code sped.manage_iep}, or
     * {@code sped.manage_504}).
     */
    public AccommodationReceiptAuditMatrix loadComplianceAuditMatrix(
            DataSource ds, long actorUserId, Long schoolIdFilter, Long schoolYearId) {
        Objects.requireNonNull(ds, "ds");
        boolean permitted = accessService.hasPermission(ds, actorUserId, SpedAccessService.PERM_VIEW_PLANS)
                || accessService.hasPermission(ds, actorUserId, SpedAccessService.PERM_MANAGE_IEP)
                || accessService.hasPermission(ds, actorUserId, SpedAccessService.PERM_MANAGE_504);
        if (!permitted) {
            throw new SpedAccessDeniedException(
                    "User " + actorUserId + " lacks permission to view the accommodation receipts audit matrix");
        }

        Set<Long> visiblePlanIds = accessService.visibleFullPlanIdsDistrictWide(ds, actorUserId);
        if (visiblePlanIds.isEmpty()) {
            return new AccommodationReceiptAuditMatrix(0, 0, 0, 0, HUNDRED, List.of());
        }

        long effectiveYear = (schoolYearId != null && schoolYearId > 0)
                ? schoolYearId
                : settingsService.resolveCurrentSchoolYearId(ds);
        LocalDate today = LocalDate.now();
        JdbcClient jdbc = JdbcClient.create(ds);

        record ActivePlanMeta(
                long supportPlanId,
                long studentId,
                String sisId,
                String firstName,
                String lastName,
                long schoolId,
                String schoolName,
                String planType,
                int activeAccommodationCount) {}

        List<ActivePlanMeta> plans = new ArrayList<>();
        for (List<Long> chunk : chunks(visiblePlanIds, IN_CHUNK_SIZE)) {
            String placeholders = String.join(", ", chunk.stream().map(id -> "?").toList());
            List<Object> params = new ArrayList<>(chunk);
            StringBuilder sql = new StringBuilder("""
                    SELECT sp.id,
                           sp.student_id,
                           st.sis_id,
                           st.first_name,
                           st.last_name,
                           sp.school_id,
                           sc.name AS school_name,
                           sp.plan_type,
                           (SELECT COUNT(*) FROM dbo.plan_accommodations pa
                            WHERE pa.support_plan_id = sp.id AND pa.active = 1) AS accomm_cnt
                    FROM dbo.support_plans sp
                    JOIN dbo.students st ON st.id = sp.student_id
                    JOIN dbo.schools sc ON sc.id = sp.school_id
                    WHERE sp.id IN (""").append(placeholders).append(")")
                    .append(" AND sp.status = N'active'")
                    .append(" AND EXISTS (SELECT 1 FROM dbo.plan_accommodations pa"
                            + " WHERE pa.support_plan_id = sp.id AND pa.active = 1)");
            if (schoolIdFilter != null && schoolIdFilter > 0) {
                sql.append(" AND sp.school_id = ?");
                params.add(schoolIdFilter);
            }
            plans.addAll(jdbc.sql(sql.toString())
                    .params(params)
                    .query((rs, n) -> new ActivePlanMeta(
                            rs.getLong("id"),
                            rs.getLong("student_id"),
                            rs.getString("sis_id"),
                            rs.getString("first_name"),
                            rs.getString("last_name"),
                            rs.getLong("school_id"),
                            rs.getString("school_name"),
                            rs.getString("plan_type"),
                            rs.getInt("accomm_cnt")))
                    .list());
        }

        plans.sort(Comparator.comparing(ActivePlanMeta::lastName, String.CASE_INSENSITIVE_ORDER)
                .thenComparing(ActivePlanMeta::firstName, String.CASE_INSENSITIVE_ORDER)
                .thenComparingLong(ActivePlanMeta::supportPlanId));

        List<PlanReceiptAuditRow> auditRows = new ArrayList<>(plans.size());
        int fullyAckPlans = 0;
        int totalAssignments = 0;
        int ackAssignments = 0;

        for (ActivePlanMeta plan : plans) {
            String currentSha = computePlanRevisionSha256(jdbc, plan.supportPlanId());
            List<PlanTeacherReceiptStatus> teachers = loadPlanTeacherReceiptStatuses(
                    jdbc, plan.supportPlanId(), plan.studentId(), effectiveYear, today, currentSha);
            int assigned = teachers.size();
            int acknowledged = (int) teachers.stream().filter(PlanTeacherReceiptStatus::acknowledgedCurrentRevision).count();
            BigDecimal pct = assigned == 0
                    ? HUNDRED
                    : BigDecimal.valueOf(acknowledged).multiply(HUNDRED)
                            .divide(BigDecimal.valueOf(assigned), 2, RoundingMode.HALF_UP);
            if (assigned > 0 && acknowledged == assigned) {
                fullyAckPlans++;
            }
            totalAssignments += assigned;
            ackAssignments += acknowledged;

            auditRows.add(new PlanReceiptAuditRow(
                    plan.supportPlanId(),
                    plan.studentId(),
                    plan.sisId(),
                    plan.firstName(),
                    plan.lastName(),
                    plan.schoolId(),
                    plan.schoolName(),
                    plan.planType(),
                    currentSha,
                    plan.activeAccommodationCount(),
                    assigned,
                    acknowledged,
                    pct,
                    teachers));
        }

        BigDecimal overallPct = totalAssignments == 0
                ? HUNDRED
                : BigDecimal.valueOf(ackAssignments).multiply(HUNDRED)
                        .divide(BigDecimal.valueOf(totalAssignments), 2, RoundingMode.HALF_UP);

        return new AccommodationReceiptAuditMatrix(
                auditRows.size(),
                fullyAckPlans,
                totalAssignments,
                ackAssignments,
                overallPct,
                auditRows);
    }

    // ---- Internal helpers ------------------------------------------------------------------------------

    private record PlanRef(long id, long studentId, long schoolId, Long schoolYearId, String planType, String status) {}

    private record SectionContext(long sectionId, long schoolYearId) {}

    private Optional<PlanRef> loadPlanRef(JdbcClient jdbc, long planId) {
        return jdbc.sql("""
                        SELECT id, student_id, school_id, school_year_id, plan_type, status
                        FROM dbo.support_plans
                        WHERE id = ?
                        """)
                .param(planId)
                .query((rs, n) -> new PlanRef(
                        rs.getLong("id"),
                        rs.getLong("student_id"),
                        rs.getLong("school_id"),
                        nullableLong(rs, "school_year_id"),
                        rs.getString("plan_type"),
                        rs.getString("status")))
                .optional();
    }

    private SectionContext resolveSectionContext(
            JdbcClient jdbc, long teacherUserId, long studentId, Long explicitSectionId, LocalDate today) {
        StringBuilder sql = new StringBuilder("""
                SELECT TOP (1) sec.id, sec.school_year_id
                FROM dbo.section_teachers stch
                JOIN dbo.sections sec ON sec.id = stch.section_id AND sec.active = 1
                JOIN dbo.student_schedules ss
                  ON ss.section_id = sec.id
                 AND ss.student_id = ?
                 AND ss.status = N'active'
                 AND (ss.end_date IS NULL OR ss.end_date >= ?)
                WHERE stch.user_id = ?
                  AND stch.active = 1
                  AND (stch.starts_on IS NULL OR stch.starts_on <= ?)
                  AND (stch.ends_on IS NULL OR stch.ends_on >= ?)
                """);
        List<Object> params = new ArrayList<>();
        params.add(studentId);
        params.add(Date.valueOf(today));
        params.add(teacherUserId);
        params.add(Date.valueOf(today));
        params.add(Date.valueOf(today));
        if (explicitSectionId != null) {
            sql.append(" AND sec.id = ?");
            params.add(explicitSectionId);
        }
        sql.append(" ORDER BY sec.id ASC");
        return jdbc.sql(sql.toString())
                .params(params)
                .query((rs, n) -> new SectionContext(rs.getLong("id"), rs.getLong("school_year_id")))
                .optional()
                .orElse(null);
    }

    private List<PlanAccommodation> loadActiveAccommodations(
            JdbcClient jdbc, long supportPlanId, String planType, boolean hostOnly) {
        String sql = """
                SELECT id, support_plan_id, category, description, applies_to_host_schools, active, sort_order
                FROM dbo.plan_accommodations
                WHERE support_plan_id = ?
                  AND active = 1
                """ + (hostOnly ? " AND applies_to_host_schools = 1" : "") + " ORDER BY sort_order ASC, id ASC";
        return jdbc.sql(sql)
                .param(supportPlanId)
                .query((rs, n) -> new PlanAccommodation(
                        rs.getLong("id"),
                        rs.getLong("support_plan_id"),
                        planType,
                        rs.getString("category"),
                        rs.getString("description"),
                        rs.getBoolean("applies_to_host_schools"),
                        rs.getBoolean("active"),
                        rs.getInt("sort_order")))
                .list();
    }

    private Optional<Instant> findReceiptAcknowledgedAt(
            JdbcClient jdbc, long supportPlanId, long teacherUserId, String planRevisionSha256) {
        return jdbc.sql("""
                        SELECT TOP (1) acknowledged_at
                        FROM dbo.plan_accommodation_receipts
                        WHERE support_plan_id = ?
                          AND teacher_user_id = ?
                          AND plan_revision_sha256 = ?
                        ORDER BY acknowledged_at DESC, id DESC
                        """)
                .params(supportPlanId, teacherUserId, planRevisionSha256)
                .query((rs, n) -> utcInstant(rs, "acknowledged_at"))
                .optional();
    }

    private List<PlanTeacherReceiptStatus> loadPlanTeacherReceiptStatuses(
            JdbcClient jdbc,
            long supportPlanId,
            long studentId,
            long schoolYearId,
            LocalDate today,
            String currentSha) {
        record RawTeacherRow(
                long teacherUserId,
                String displayName,
                long sectionId,
                String courseTitle,
                String sectionNumber) {}

        List<RawTeacherRow> rosterTeachers = jdbc.sql("""
                        SELECT stch.user_id AS teacher_user_id,
                               u.display_name,
                               sec.id AS section_id,
                               c.title AS course_title,
                               sec.section_number
                        FROM dbo.student_schedules ss
                        JOIN dbo.sections sec
                          ON sec.id = ss.section_id
                         AND sec.active = 1
                         AND sec.school_year_id = ?
                        JOIN dbo.courses c ON c.id = sec.course_id
                        JOIN dbo.section_teachers stch
                          ON stch.section_id = sec.id
                         AND stch.active = 1
                         AND (stch.starts_on IS NULL OR stch.starts_on <= ?)
                         AND (stch.ends_on IS NULL OR stch.ends_on >= ?)
                        JOIN dbo.users u ON u.id = stch.user_id AND u.status = N'active'
                        WHERE ss.student_id = ?
                          AND ss.status = N'active'
                          AND (ss.end_date IS NULL OR ss.end_date >= ?)
                        ORDER BY u.display_name ASC, sec.id ASC
                        """)
                .params(schoolYearId, Date.valueOf(today), Date.valueOf(today), studentId, Date.valueOf(today))
                .query((rs, n) -> new RawTeacherRow(
                        rs.getLong("teacher_user_id"),
                        rs.getString("display_name"),
                        rs.getLong("section_id"),
                        rs.getString("course_title"),
                        rs.getString("section_number")))
                .list();

        if (rosterTeachers.isEmpty()) {
            return List.of();
        }

        // Deduplicate by teacher_user_id for this plan.
        Map<Long, RawTeacherRow> uniqueTeachers = new LinkedHashMap<>();
        for (RawTeacherRow row : rosterTeachers) {
            uniqueTeachers.putIfAbsent(row.teacherUserId(), row);
        }

        record LatestReceipt(String sha256, Instant ackAt) {}
        Map<Long, LatestReceipt> latestByTeacher = new HashMap<>();
        Map<Long, Instant> currentAckByTeacher = new HashMap<>();
        jdbc.sql("""
                        SELECT teacher_user_id, plan_revision_sha256, acknowledged_at
                        FROM dbo.plan_accommodation_receipts
                        WHERE support_plan_id = ?
                        ORDER BY acknowledged_at DESC, id DESC
                        """)
                .param(supportPlanId)
                .query((rs, n) -> {
                    long tid = rs.getLong("teacher_user_id");
                    String sha = rs.getString("plan_revision_sha256");
                    Instant ackAt = utcInstant(rs, "acknowledged_at");
                    latestByTeacher.putIfAbsent(tid, new LatestReceipt(sha, ackAt));
                    if (currentSha.equals(sha)) {
                        currentAckByTeacher.putIfAbsent(tid, ackAt);
                    }
                    return null;
                })
                .list();

        List<PlanTeacherReceiptStatus> out = new ArrayList<>(uniqueTeachers.size());
        for (RawTeacherRow t : uniqueTeachers.values()) {
            Instant curAck = currentAckByTeacher.get(t.teacherUserId());
            LatestReceipt latest = latestByTeacher.get(t.teacherUserId());
            out.add(new PlanTeacherReceiptStatus(
                    t.teacherUserId(),
                    t.displayName(),
                    t.sectionId(),
                    t.courseTitle(),
                    t.sectionNumber(),
                    curAck != null,
                    latest != null ? latest.sha256() : null,
                    curAck != null ? curAck : (latest != null ? latest.ackAt() : null)));
        }
        return List.copyOf(out);
    }

    private <T> T inAuditedTx(
            DataSource ds,
            long actorUserId,
            ActorContextConnection.ConnectionCallback<T> work) {
        TransactionTemplate tx = new TransactionTemplate(new DataSourceTransactionManager(ds));
        return tx.execute(status -> {
            try {
                return new ActorContextConnection(ds).callAs(actorUserId, work);
            } catch (SQLException e) {
                throw new IllegalStateException("Accommodation receipt database write failed", e);
            }
        });
    }

    private static List<List<Long>> chunks(Collection<Long> ids, int size) {
        List<Long> all = new ArrayList<>(ids);
        List<List<Long>> result = new ArrayList<>();
        for (int i = 0; i < all.size(); i += size) {
            result.add(all.subList(i, Math.min(i + size, all.size())));
        }
        return result;
    }

    private static String sha256Hex(String text) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(text.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    private static String safe(String s) {
        return s == null ? "" : s.trim();
    }

    private static Instant utcInstant(ResultSet rs, String col) throws SQLException {
        LocalDateTime ldt = rs.getObject(col, LocalDateTime.class);
        return ldt == null ? null : ldt.toInstant(ZoneOffset.UTC);
    }

    private static Long nullableLong(ResultSet rs, String col) throws SQLException {
        long val = rs.getLong(col);
        return rs.wasNull() ? null : val;
    }

    private static void setNullableLong(PreparedStatement ps, int idx, Long val) throws SQLException {
        if (val == null) {
            ps.setNull(idx, Types.BIGINT);
        } else {
            ps.setLong(idx, val);
        }
    }
}
