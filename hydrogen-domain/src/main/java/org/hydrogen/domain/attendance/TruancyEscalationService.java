package org.hydrogen.domain.attendance;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Date;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import javax.sql.DataSource;
import org.hydrogen.documents.DistrictHeader;
import org.hydrogen.documents.PdfDocumentRenderer;
import org.hydrogen.documents.TabularReportDocument;
import org.hydrogen.domain.attendance.AttendanceAccessService.SchoolAccess;
import org.hydrogen.domain.attendance.AttendanceProductivityModels.AttendanceProductivityAccessDeniedException;
import org.hydrogen.domain.attendance.AttendanceProductivityModels.SchoolYearOption;
import org.hydrogen.domain.attendance.AttendanceProductivityModels.TruancyAbsenceDateItem;
import org.hydrogen.domain.attendance.AttendanceProductivityModels.TruancyActionResult;
import org.hydrogen.domain.attendance.AttendanceProductivityModels.TruancyDashboardCounts;
import org.hydrogen.domain.attendance.AttendanceProductivityModels.TruancyNoticeRenderModel;
import org.hydrogen.domain.attendance.AttendanceProductivityModels.TruancyNoticeRow;
import org.hydrogen.domain.attendance.AttendanceProductivityModels.TruancyPdfArtifact;
import org.hydrogen.domain.attendance.AttendanceProductivityModels.TruancyPolicy;
import org.hydrogen.domain.attendance.AttendanceProductivityModels.TruancyWatchCandidate;
import org.hydrogen.domain.roles.StudentScopeService;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Automated Truancy &amp; Chronic Absenteeism Escalation Engine (Track 2B / {@code V045}).
 *
 * <p>Evaluates active students against {@code dbo.daily_attendances} + {@code dbo.attendance_codes.counts_toward_truancy}
 * ({@code V040}) and singleton {@code dbo.attendance_truancy_policies} using exact {@link BigDecimal} math,
 * issues multilingual notices ({@code en}/{@code es}/{@code ar} RTL/{@code bn}), logs family conferences,
 * enforces counselor caseload scoping via {@link StudentScopeService}, and generates Latin-script Notice PDFs
 * and English Michigan County ISD Referral Packet PDFs (stamping {@code referral_packet_sha256}) through
 * {@link PdfDocumentRenderer#renderTabularReport(TabularReportDocument)}.
 */
public class TruancyEscalationService {

    private static final BigDecimal ZERO = new BigDecimal("0.00");
    private static final BigDecimal HALF = new BigDecimal("0.50");
    private static final BigDecimal HUNDRED = new BigDecimal("100");
    private static final BigDecimal MAX_TIER_DAYS = new BigDecimal("365.00");
    private static final Set<String> VALID_TIERS = Set.of("tier_1", "tier_2", "tier_3", "chronic_10pct", "isd_referral");
    private static final Set<String> VALID_STATUSES = Set.of("draft", "issued", "conference_held", "referred_isd", "resolved");
    private static final Set<String> VALID_CHANNELS = Set.of("print_letter", "email", "certified_mail", "portal_and_print");

    private final AttendanceProductivityAccessService access;
    private final StudentScopeService studentScope;
    private final AttendanceSettings settings;
    private final PdfDocumentRenderer pdfRenderer;

    public TruancyEscalationService(
            AttendanceProductivityAccessService access,
            StudentScopeService studentScope,
            AttendanceSettings settings) {
        this(access, studentScope, settings, new PdfDocumentRenderer());
    }

    public TruancyEscalationService(
            AttendanceProductivityAccessService access,
            StudentScopeService studentScope,
            AttendanceSettings settings,
            PdfDocumentRenderer pdfRenderer) {
        this.access = Objects.requireNonNull(access, "access");
        this.studentScope = Objects.requireNonNull(studentScope, "studentScope");
        this.settings = Objects.requireNonNull(settings, "settings");
        this.pdfRenderer = Objects.requireNonNull(pdfRenderer, "pdfRenderer");
    }

    public LocalDate today() {
        return settings.today();
    }

    // ---- Policy Management --------------------------------------------------------------------------

    public TruancyPolicy loadPolicy(DataSource ds, long actorUserId) {
        Objects.requireNonNull(ds, "ds");
        requireTruancyAccess(ds, actorUserId);
        return readPolicy(ds);
    }

    public TruancyActionResult updatePolicy(DataSource ds, long actorUserId, TruancyPolicy policy) {
        Objects.requireNonNull(ds, "ds");
        if (!access.canEditTruancyPolicy(ds, actorUserId)) {
            throw new AttendanceProductivityAccessDeniedException(
                    "You do not have permission to edit the district truancy policy.");
        }
        if (policy == null
                || policy.tier1UnexcusedDays() == null
                || policy.tier2UnexcusedDays() == null
                || policy.tier3UnexcusedDays() == null
                || policy.chronicAbsenteeismPct() == null) {
            return TruancyActionResult.failure("All truancy threshold fields are required.");
        }
        BigDecimal t1 = policy.tier1UnexcusedDays().setScale(2, RoundingMode.HALF_UP);
        BigDecimal t2 = policy.tier2UnexcusedDays().setScale(2, RoundingMode.HALF_UP);
        BigDecimal t3 = policy.tier3UnexcusedDays().setScale(2, RoundingMode.HALF_UP);
        BigDecimal chronic = policy.chronicAbsenteeismPct().setScale(2, RoundingMode.HALF_UP);

        if (t1.compareTo(BigDecimal.ZERO) <= 0
                || t2.compareTo(t1) <= 0
                || t3.compareTo(t2) <= 0
                || t3.compareTo(MAX_TIER_DAYS) > 0) {
            return TruancyActionResult.failure(
                    "Unexcused day thresholds must satisfy 0 < Tier 1 < Tier 2 < Tier 3 <= 365.");
        }
        if (chronic.compareTo(BigDecimal.ZERO) <= 0 || chronic.compareTo(HUNDRED) > 0) {
            return TruancyActionResult.failure("Chronic absenteeism threshold must be between 0.01% and 100.00%.");
        }
        if (policy.minEnrolledDays() < 1 || policy.minEnrolledDays() > 365) {
            return TruancyActionResult.failure("Minimum enrolled days must be between 1 and 365.");
        }
        String fallbackLang = TruancyNoticeTemplates.normalizeLanguage(policy.noticeLanguageFallback(), "en");

        AttendanceDb.auditedInTransaction(ds, actorUserId, conn -> {
            try (PreparedStatement ps = conn.prepareStatement("""
                    UPDATE dbo.attendance_truancy_policies
                    SET tier1_unexcused_days = ?,
                        tier2_unexcused_days = ?,
                        tier3_unexcused_days = ?,
                        chronic_absenteeism_pct = ?,
                        min_enrolled_days = ?,
                        notice_language_fallback = ?,
                        updated_by_user_id = ?,
                        updated_at = SYSUTCDATETIME()
                    WHERE id = 1
                    """)) {
                ps.setBigDecimal(1, t1);
                ps.setBigDecimal(2, t2);
                ps.setBigDecimal(3, t3);
                ps.setBigDecimal(4, chronic);
                ps.setInt(5, policy.minEnrolledDays());
                ps.setString(6, fallbackLang);
                ps.setLong(7, actorUserId);
                ps.executeUpdate();
            }
            return null;
        });
        return TruancyActionResult.success(1L);
    }

    // ---- School Years -------------------------------------------------------------------------------

    public List<SchoolYearOption> listSchoolYears(DataSource ds) {
        Objects.requireNonNull(ds, "ds");
        return JdbcClient.create(ds)
                .sql("SELECT id, name, starts_on, ends_on, is_current FROM dbo.school_years ORDER BY is_current DESC, starts_on DESC, id DESC")
                .query((rs, n) -> new SchoolYearOption(
                        rs.getLong("id"),
                        rs.getString("name"),
                        rs.getDate("starts_on").toLocalDate(),
                        rs.getDate("ends_on").toLocalDate(),
                        rs.getBoolean("is_current")))
                .list();
    }

    public Optional<SchoolYearOption> resolveSchoolYear(DataSource ds, Long schoolYearId) {
        Objects.requireNonNull(ds, "ds");
        if (schoolYearId != null && schoolYearId > 0) {
            return JdbcClient.create(ds)
                    .sql("SELECT id, name, starts_on, ends_on, is_current FROM dbo.school_years WHERE id = ?")
                    .param(schoolYearId)
                    .query((rs, n) -> new SchoolYearOption(
                            rs.getLong("id"),
                            rs.getString("name"),
                            rs.getDate("starts_on").toLocalDate(),
                            rs.getDate("ends_on").toLocalDate(),
                            rs.getBoolean("is_current")))
                    .optional();
        }
        return JdbcClient.create(ds)
                .sql("SELECT TOP (1) id, name, starts_on, ends_on, is_current FROM dbo.school_years ORDER BY is_current DESC, starts_on DESC, id DESC")
                .query((rs, n) -> new SchoolYearOption(
                        rs.getLong("id"),
                        rs.getString("name"),
                        rs.getDate("starts_on").toLocalDate(),
                        rs.getDate("ends_on").toLocalDate(),
                        rs.getBoolean("is_current")))
                .optional();
    }

    // ---- Automated Watch Queue Evaluation -----------------------------------------------------------

    private record StudentMetricRow(
            long studentId,
            String sisId,
            String displayName,
            String gradeLevel,
            long schoolId,
            String schoolName,
            int enrolledDays,
            BigDecimal unexcusedDays,
            BigDecimal totalAbsentDays,
            BigDecimal absenceRatePct,
            String preferredLanguage) {}

    private record ActiveNoticeSummary(long id, String tier, String status) {}

    /**
     * Evaluates active students in the actor's school &amp; caseload scope against {@code dbo.attendance_truancy_policies},
     * returning every student who has crossed an unissued truancy or chronic absenteeism threshold.
     */
    public List<TruancyWatchCandidate> evaluateWatchQueue(
            DataSource ds, long actorUserId, Long schoolFilter, Long schoolYearId) {
        Objects.requireNonNull(ds, "ds");
        SchoolAccess scope = requireTruancyAccess(ds, actorUserId);
        if (schoolFilter != null && !scope.covers(schoolFilter)) {
            throw new AttendanceProductivityAccessDeniedException("You do not have truancy access at this school.");
        }
        StudentScopeService.ScopeFilter studentFilter = access.truancyViewStudentFilter(ds, actorUserId);
        if (studentFilter.isNone()) {
            return List.of();
        }
        Optional<SchoolYearOption> yearOpt = resolveSchoolYear(ds, schoolYearId);
        if (yearOpt.isEmpty()) {
            return List.of();
        }
        SchoolYearOption sy = yearOpt.get();
        TruancyPolicy policy = readPolicy(ds);
        LocalDate cutoff = settings.today().isBefore(sy.endsOn()) ? settings.today() : sy.endsOn();

        List<StudentMetricRow> metrics = queryStudentMetrics(ds, scope, studentFilter, schoolFilter, sy, cutoff, policy, null);
        if (metrics.isEmpty()) {
            return List.of();
        }

        // Load all unresolved notices for the school year in one query (zero N+1).
        Map<Long, List<ActiveNoticeSummary>> activeByStudent = loadUnresolvedNoticesByStudent(ds, sy.id());

        List<TruancyWatchCandidate> queue = new ArrayList<>();
        for (StudentMetricRow m : metrics) {
            List<ActiveNoticeSummary> active = activeByStudent.getOrDefault(m.studentId(), List.of());
            Map<String, ActiveNoticeSummary> byTier = new HashMap<>();
            for (ActiveNoticeSummary a : active) {
                byTier.put(a.tier(), a);
            }

            boolean chronicFlag = m.enrolledDays() >= policy.minEnrolledDays()
                    && m.absenceRatePct().compareTo(policy.chronicAbsenteeismPct()) >= 0;

            String recommendedTier = null;
            if (m.unexcusedDays().compareTo(policy.tier3UnexcusedDays()) >= 0) {
                ActiveNoticeSummary t3 = byTier.get("tier_3");
                if (t3 == null) {
                    recommendedTier = "tier_3";
                } else if (("issued".equals(t3.status()) || "conference_held".equals(t3.status()))
                        && !byTier.containsKey("isd_referral")) {
                    recommendedTier = "isd_referral";
                }
            } else if (m.unexcusedDays().compareTo(policy.tier2UnexcusedDays()) >= 0) {
                if (!byTier.containsKey("tier_2")) {
                    recommendedTier = "tier_2";
                }
            } else if (m.unexcusedDays().compareTo(policy.tier1UnexcusedDays()) >= 0) {
                if (!byTier.containsKey("tier_1")) {
                    recommendedTier = "tier_1";
                }
            }

            if (recommendedTier == null && chronicFlag && !byTier.containsKey("chronic_10pct")) {
                recommendedTier = "chronic_10pct";
            }

            if (recommendedTier == null) {
                continue;
            }

            ActiveNoticeSummary latest = active.isEmpty() ? null : active.get(0);
            queue.add(new TruancyWatchCandidate(
                    m.studentId(),
                    m.sisId(),
                    m.displayName(),
                    m.gradeLevel(),
                    m.schoolId(),
                    m.schoolName(),
                    m.unexcusedDays(),
                    m.totalAbsentDays(),
                    m.enrolledDays(),
                    m.absenceRatePct(),
                    recommendedTier,
                    m.preferredLanguage(),
                    chronicFlag,
                    latest != null ? latest.id() : null,
                    latest != null ? latest.status() : null));
        }

        queue.sort(Comparator
                .comparingInt((TruancyWatchCandidate c) -> tierPriority(c.recommendedTier()))
                .thenComparing(TruancyWatchCandidate::unexcusedDays, Comparator.reverseOrder())
                .thenComparing(TruancyWatchCandidate::absenceRatePct, Comparator.reverseOrder())
                .thenComparing(TruancyWatchCandidate::displayName, String.CASE_INSENSITIVE_ORDER));
        return queue;
    }

    // ---- Notices Listing, Issuing, Conference & Status Lifecycle ------------------------------------

    public List<TruancyNoticeRow> listNotices(
            DataSource ds, long actorUserId, Long schoolFilter, Long schoolYearId, String statusFilter, String tierFilter) {
        Objects.requireNonNull(ds, "ds");
        SchoolAccess scope = requireTruancyAccess(ds, actorUserId);
        if (schoolFilter != null && !scope.covers(schoolFilter)) {
            throw new AttendanceProductivityAccessDeniedException("You do not have truancy access at this school.");
        }
        StudentScopeService.ScopeFilter studentFilter = access.truancyViewStudentFilter(ds, actorUserId);
        if (studentFilter.isNone()) {
            return List.of();
        }
        Optional<SchoolYearOption> yearOpt = resolveSchoolYear(ds, schoolYearId);
        if (yearOpt.isEmpty()) {
            return List.of();
        }

        StringBuilder sql = new StringBuilder("""
                SELECT n.id, n.student_id, s.sis_id,
                       CONCAT(COALESCE(NULLIF(LTRIM(RTRIM(s.preferred_first_name)), N''), s.first_name),
                              N' ', s.last_name) AS student_name,
                       s.grade_level, n.school_id, sc.name AS school_name,
                       n.school_year_id, sy.name AS school_year_name,
                       n.tier, n.unexcused_days_snapshot, n.absence_rate_pct_snapshot, n.enrolled_days_snapshot,
                       n.status, n.language_code, n.issued_at, n.delivery_channel,
                       n.conference_date, n.conference_notes, n.referral_packet_sha256,
                       u.display_name AS created_by_name, n.created_at
                FROM dbo.attendance_truancy_notices n
                JOIN dbo.students s ON s.id = n.student_id
                JOIN dbo.schools sc ON sc.id = n.school_id
                JOIN dbo.school_years sy ON sy.id = n.school_year_id
                JOIN dbo.users u ON u.id = n.created_by_user_id
                WHERE n.school_year_id = ?
                """);
        List<Object> params = new ArrayList<>();
        params.add(yearOpt.get().id());

        if (schoolFilter != null) {
            sql.append(" AND n.school_id = ?");
            params.add(schoolFilter);
        } else if (!scope.districtWide()) {
            String placeholders = String.join(", ", scope.schoolIds().stream().map(id -> "?").toList());
            sql.append(" AND n.school_id IN (").append(placeholders).append(")");
            params.addAll(scope.schoolIds());
        }
        if (!studentFilter.isUnrestricted()) {
            sql.append(" AND ").append(studentFilter.sql());
            params.addAll(studentFilter.params());
        }
        String cleanStatus = AttendanceDb.clean(statusFilter);
        if (cleanStatus != null && VALID_STATUSES.contains(cleanStatus.toLowerCase(Locale.ROOT))) {
            sql.append(" AND n.status = ?");
            params.add(cleanStatus.toLowerCase(Locale.ROOT));
        }
        String cleanTier = AttendanceDb.clean(tierFilter);
        if (cleanTier != null && VALID_TIERS.contains(cleanTier.toLowerCase(Locale.ROOT))) {
            sql.append(" AND n.tier = ?");
            params.add(cleanTier.toLowerCase(Locale.ROOT));
        }
        sql.append(" ORDER BY n.created_at DESC, n.id DESC");

        return JdbcClient.create(ds)
                .sql(sql.toString())
                .params(params)
                .query(TruancyEscalationService::mapNoticeRow)
                .list();
    }

    public Optional<TruancyNoticeRow> findNotice(DataSource ds, long actorUserId, long noticeId) {
        Objects.requireNonNull(ds, "ds");
        requireTruancyAccess(ds, actorUserId);
        Optional<TruancyNoticeRow> opt = JdbcClient.create(ds)
                .sql("""
                        SELECT n.id, n.student_id, s.sis_id,
                               CONCAT(COALESCE(NULLIF(LTRIM(RTRIM(s.preferred_first_name)), N''), s.first_name),
                                      N' ', s.last_name) AS student_name,
                               s.grade_level, n.school_id, sc.name AS school_name,
                               n.school_year_id, sy.name AS school_year_name,
                               n.tier, n.unexcused_days_snapshot, n.absence_rate_pct_snapshot, n.enrolled_days_snapshot,
                               n.status, n.language_code, n.issued_at, n.delivery_channel,
                               n.conference_date, n.conference_notes, n.referral_packet_sha256,
                               u.display_name AS created_by_name, n.created_at
                        FROM dbo.attendance_truancy_notices n
                        JOIN dbo.students s ON s.id = n.student_id
                        JOIN dbo.schools sc ON sc.id = n.school_id
                        JOIN dbo.school_years sy ON sy.id = n.school_year_id
                        JOIN dbo.users u ON u.id = n.created_by_user_id
                        WHERE n.id = ?
                        """)
                .param(noticeId)
                .query(TruancyEscalationService::mapNoticeRow)
                .optional();
        if (opt.isEmpty()) {
            return Optional.empty();
        }
        TruancyNoticeRow row = opt.get();
        if (!access.canManageStudentTruancy(ds, actorUserId, row.studentId(), row.schoolId())) {
            throw new AttendanceProductivityAccessDeniedException("You do not have access to this truancy notice.");
        }
        return opt;
    }

    public TruancyDashboardCounts computeDashboardCounts(
            List<TruancyWatchCandidate> queue, List<TruancyNoticeRow> notices) {
        int tier1Open = 0;
        int tier2Open = 0;
        int tier3Open = 0;
        int chronic = 0;
        int isdReferred = 0;
        int resolved = 0;
        for (TruancyNoticeRow n : notices) {
            if ("resolved".equals(n.status())) {
                resolved++;
                continue;
            }
            if ("referred_isd".equals(n.status()) || "isd_referral".equals(n.tier())) {
                isdReferred++;
            }
            switch (n.tier()) {
                case "tier_1" -> tier1Open++;
                case "tier_2" -> tier2Open++;
                case "tier_3" -> tier3Open++;
                case "chronic_10pct" -> chronic++;
                default -> {}
            }
        }
        for (TruancyWatchCandidate c : queue) {
            if (c.chronicFlag()) {
                chronic++;
            }
        }
        return new TruancyDashboardCounts(queue.size(), tier1Open, tier2Open, tier3Open, chronic, isdReferred, resolved);
    }

    public TruancyActionResult issueNotice(
            DataSource ds,
            long actorUserId,
            long studentId,
            Long schoolYearId,
            String tier,
            String languageCode,
            String deliveryChannel) {
        Objects.requireNonNull(ds, "ds");
        SchoolAccess scope = requireTruancyAccess(ds, actorUserId);

        String cleanTier = AttendanceDb.clean(tier);
        if (cleanTier == null || !VALID_TIERS.contains(cleanTier.toLowerCase(Locale.ROOT))) {
            return TruancyActionResult.failure("Select a valid truancy escalation tier.");
        }
        String normalizedTier = cleanTier.toLowerCase(Locale.ROOT);

        String cleanChannel = AttendanceDb.clean(deliveryChannel);
        String normalizedChannel = (cleanChannel != null && VALID_CHANNELS.contains(cleanChannel.toLowerCase(Locale.ROOT)))
                ? cleanChannel.toLowerCase(Locale.ROOT)
                : "print_letter";

        Optional<SchoolYearOption> yearOpt = resolveSchoolYear(ds, schoolYearId);
        if (yearOpt.isEmpty()) {
            return TruancyActionResult.failure("No active school year is configured.");
        }
        SchoolYearOption sy = yearOpt.get();
        TruancyPolicy policy = readPolicy(ds);
        LocalDate cutoff = settings.today().isBefore(sy.endsOn()) ? settings.today() : sy.endsOn();

        StudentScopeService.ScopeFilter filter = access.truancyViewStudentFilter(ds, actorUserId);
        if (filter.isNone()) {
            throw new AttendanceProductivityAccessDeniedException("You do not have access to this student.");
        }
        List<StudentMetricRow> singleList = queryStudentMetrics(ds, scope, filter, null, sy, cutoff, policy, studentId);
        if (singleList.isEmpty()) {
            throw new AttendanceProductivityAccessDeniedException("Student was not found in your truancy scope.");
        }
        StudentMetricRow metrics = singleList.get(0);
        if (!access.canManageStudentTruancy(ds, actorUserId, studentId, metrics.schoolId())) {
            throw new AttendanceProductivityAccessDeniedException("You do not have truancy access for this student.");
        }

        String resolvedLang = (languageCode != null && TruancyNoticeTemplates.isSupported(languageCode))
                ? languageCode.trim().toLowerCase(Locale.ROOT)
                : metrics.preferredLanguage();

        try {
            return AttendanceDb.auditedInTransaction(ds, actorUserId, conn -> {
                try (PreparedStatement check = conn.prepareStatement("""
                        SELECT COUNT(*)
                        FROM dbo.attendance_truancy_notices
                        WHERE student_id = ? AND school_year_id = ? AND tier = ? AND status <> N'resolved'
                        """)) {
                    check.setLong(1, studentId);
                    check.setLong(2, sy.id());
                    check.setString(3, normalizedTier);
                    try (ResultSet rs = check.executeQuery()) {
                        if (rs.next() && rs.getInt(1) > 0) {
                            return TruancyActionResult.failure(
                                    "An unresolved notice for this tier already exists in " + sy.name() + ".");
                        }
                    }
                }

                try (PreparedStatement insert = conn.prepareStatement("""
                        INSERT INTO dbo.attendance_truancy_notices
                            (student_id, school_id, school_year_id, tier, unexcused_days_snapshot,
                             absence_rate_pct_snapshot, enrolled_days_snapshot, status, language_code,
                             issued_at, delivery_channel, created_by_user_id, updated_by_user_id)
                        VALUES (?, ?, ?, ?, ?, ?, ?, N'issued', ?, SYSUTCDATETIME(), ?, ?, ?);
                        SELECT CAST(SCOPE_IDENTITY() AS BIGINT);
                        """)) {
                    insert.setLong(1, studentId);
                    insert.setLong(2, metrics.schoolId());
                    insert.setLong(3, sy.id());
                    insert.setString(4, normalizedTier);
                    insert.setBigDecimal(5, metrics.unexcusedDays());
                    insert.setBigDecimal(6, metrics.absenceRatePct());
                    insert.setInt(7, metrics.enrolledDays());
                    insert.setString(8, resolvedLang);
                    insert.setString(9, normalizedChannel);
                    insert.setLong(10, actorUserId);
                    insert.setLong(11, actorUserId);
                    try (ResultSet rs = insert.executeQuery()) {
                        if (!rs.next()) {
                            throw new SQLException("Failed to obtain generated attendance_truancy_notices id.");
                        }
                        return TruancyActionResult.success(rs.getLong(1));
                    }
                }
            });
        } catch (DataAccessException e) {
            if (isDuplicateKeyError(e)) {
                return TruancyActionResult.failure("An unresolved notice for this tier already exists.");
            }
            throw e;
        }
    }

    public TruancyActionResult logConference(
            DataSource ds, long actorUserId, long noticeId, LocalDate conferenceDate, String conferenceNotes) {
        Objects.requireNonNull(ds, "ds");
        TruancyNoticeRow existing = findNotice(ds, actorUserId, noticeId)
                .orElse(null);
        if (existing == null) {
            return TruancyActionResult.failure("Truancy notice was not found.");
        }
        if (conferenceDate == null) {
            return TruancyActionResult.failure("Conference date is required.");
        }
        String cleanNotes = AttendanceDb.clean(conferenceNotes);
        if (cleanNotes != null && cleanNotes.length() > 2000) {
            return TruancyActionResult.failure("Conference notes must be 2000 characters or fewer.");
        }

        AttendanceDb.auditedInTransaction(ds, actorUserId, conn -> {
            try (PreparedStatement ps = conn.prepareStatement("""
                    UPDATE dbo.attendance_truancy_notices
                    SET status = N'conference_held',
                        conference_date = ?,
                        conference_notes = ?,
                        updated_by_user_id = ?,
                        updated_at = SYSUTCDATETIME()
                    WHERE id = ?
                    """)) {
                ps.setDate(1, Date.valueOf(conferenceDate));
                if (cleanNotes == null) {
                    ps.setNull(2, java.sql.Types.NVARCHAR);
                } else {
                    ps.setString(2, cleanNotes);
                }
                ps.setLong(3, actorUserId);
                ps.setLong(4, noticeId);
                ps.executeUpdate();
            }
            return null;
        });
        return TruancyActionResult.success(noticeId);
    }

    public TruancyActionResult updateNoticeStatus(DataSource ds, long actorUserId, long noticeId, String nextStatus) {
        Objects.requireNonNull(ds, "ds");
        TruancyNoticeRow existing = findNotice(ds, actorUserId, noticeId).orElse(null);
        if (existing == null) {
            return TruancyActionResult.failure("Truancy notice was not found.");
        }
        String clean = AttendanceDb.clean(nextStatus);
        if (clean == null || !Set.of("referred_isd", "resolved", "issued", "conference_held")
                .contains(clean.toLowerCase(Locale.ROOT))) {
            return TruancyActionResult.failure("Select a valid status transition.");
        }
        String normalized = clean.toLowerCase(Locale.ROOT);
        AttendanceDb.auditedInTransaction(ds, actorUserId, conn -> {
            try (PreparedStatement ps = conn.prepareStatement("""
                    UPDATE dbo.attendance_truancy_notices
                    SET status = ?,
                        updated_by_user_id = ?,
                        updated_at = SYSUTCDATETIME()
                    WHERE id = ?
                    """)) {
                ps.setString(1, normalized);
                ps.setLong(2, actorUserId);
                ps.setLong(3, noticeId);
                ps.executeUpdate();
            }
            return null;
        });
        return TruancyActionResult.success(noticeId);
    }

    // ---- Multilingual Print Rendering & Latin / ISD PDF Exports -------------------------------------

    public TruancyNoticeRenderModel buildPrintableNotice(
            DataSource ds, long actorUserId, long noticeId, String districtName, String languageOverride) {
        Objects.requireNonNull(ds, "ds");
        TruancyNoticeRow notice = findNotice(ds, actorUserId, noticeId)
                .orElseThrow(() -> new IllegalArgumentException("Truancy notice not found: " + noticeId));

        String lang = (languageOverride != null && TruancyNoticeTemplates.isSupported(languageOverride))
                ? languageOverride.trim().toLowerCase(Locale.ROOT)
                : TruancyNoticeTemplates.normalizeLanguage(notice.languageCode(), "en");

        String safeDistrict = (districtName == null || districtName.isBlank()) ? "Hydrogen School District" : districtName.trim();
        String guardianName = loadPrimaryGuardianName(ds, notice.studentId());
        LocalDate issuedOn = notice.issuedAt() != null
                ? notice.issuedAt().atZone(settings.zone()).toLocalDate()
                : notice.createdAt().atZone(settings.zone()).toLocalDate();

        TruancyNoticeTemplates.LocalizedCopy copy = TruancyNoticeTemplates.buildCopy(
                lang,
                notice.tier(),
                guardianName,
                notice.studentDisplayName(),
                notice.schoolName(),
                notice.schoolYearName(),
                notice.unexcusedDaysSnapshot(),
                notice.absenceRatePctSnapshot(),
                notice.enrolledDaysSnapshot());

        List<TruancyAbsenceDateItem> absences = loadAbsenceDates(ds, notice.studentId(), notice.schoolYearId(), lang);

        return new TruancyNoticeRenderModel(
                notice.id(),
                notice.studentId(),
                notice.studentDisplayName(),
                notice.sisId(),
                notice.gradeLevel(),
                safeDistrict,
                notice.schoolName(),
                notice.schoolYearName(),
                notice.tier(),
                notice.status(),
                copy.languageCode(),
                copy.rtl(),
                issuedOn,
                notice.unexcusedDaysSnapshot(),
                notice.absenceRatePctSnapshot(),
                notice.enrolledDaysSnapshot(),
                copy.heading(),
                copy.tierLabel(),
                copy.salutation(),
                copy.openingParagraph(),
                copy.absenceTableHeading(),
                copy.nextStepsHeading(),
                copy.statutoryParagraph(),
                copy.conferenceInstructions(),
                copy.footer(),
                copy.labelStudent(),
                copy.labelStudentId(),
                copy.labelGrade(),
                copy.labelUnexcusedDays(),
                copy.labelAbsenceRate(),
                copy.labelSchoolYear(),
                copy.labelDate(),
                copy.labelCode(),
                copy.labelStatus(),
                copy.labelSchoolSignature(),
                copy.labelGuardianSignature(),
                absences);
    }

    /**
     * Generates a Latin-script PDF for {@code en} or {@code es} notices via
     * {@link PdfDocumentRenderer#renderTabularReport(TabularReportDocument)}.
     * Returns {@link Optional#empty()} for non-Latin notices ({@code ar}, {@code bn}) so LiberationSans
     * never receives unsupported Arabic/Bengali glyphs.
     */
    public Optional<TruancyPdfArtifact> buildNoticePdf(
            DataSource ds, long actorUserId, long noticeId, String districtName) {
        Objects.requireNonNull(ds, "ds");
        TruancyNoticeRow notice = findNotice(ds, actorUserId, noticeId)
                .orElseThrow(() -> new IllegalArgumentException("Truancy notice not found: " + noticeId));

        if (!TruancyNoticeTemplates.isLatinPdfSupported(notice.languageCode())) {
            return Optional.empty();
        }

        TruancyNoticeRenderModel model = buildPrintableNotice(ds, actorUserId, noticeId, districtName, notice.languageCode());
        DistrictHeader header = new DistrictHeader(latinSafe(model.districtName()), "", latinSafe(model.schoolName()), "");

        List<List<String>> rows = new ArrayList<>();
        rows.add(List.of(latinSafe(model.labelStudent()), latinSafe(model.studentDisplayName()), latinSafe(model.labelStudentId()) + ": " + latinSafe(model.studentSisId())));
        rows.add(List.of(latinSafe(model.labelGrade()), latinSafe(model.gradeLevelOrDash()), latinSafe(model.labelSchoolYear()) + ": " + latinSafe(model.schoolYearName())));
        rows.add(List.of(latinSafe(model.labelUnexcusedDays()), model.unexcusedDays().toPlainString(), latinSafe(model.labelAbsenceRate()) + ": " + model.absenceRateText()));
        rows.add(List.of(latinSafe(model.localizedNextStepsHeading()), latinSafe(model.localizedOpeningParagraph()), latinSafe(model.localizedConferenceInstructions())));
        rows.add(List.of("Statutory Notice", latinSafe(model.localizedStatutoryParagraph()), ""));
        for (TruancyAbsenceDateItem item : model.absenceDates()) {
            rows.add(List.of(item.date().toString(), latinSafe(item.code()), latinSafe(item.localizedStatus())));
        }

        TabularReportDocument doc = new TabularReportDocument(
                latinSafe(model.localizedHeading() + " — " + model.localizedTierLabel()),
                latinSafe(model.studentDisplayName() + " · " + model.schoolName() + " · " + model.issuedOn()),
                Instant.now(settings.clock()),
                header,
                List.of(latinSafe(model.labelDate() + " / Field"), latinSafe(model.labelCode() + " / Value"), latinSafe(model.labelStatus() + " / Details")),
                rows);
        byte[] pdfBytes = pdfRenderer.renderTabularReport(doc);
        String sha256 = sha256Hex(pdfBytes);
        String fileName = "truancy-notice-" + notice.id() + "-" + notice.languageCode() + ".pdf";
        return Optional.of(new TruancyPdfArtifact(fileName, pdfBytes, sha256));
    }

    /**
     * Generates an English Michigan County ISD Referral Packet PDF via
     * {@link PdfDocumentRenderer#renderTabularReport(TabularReportDocument)}, stamps {@code referral_packet_sha256}
     * on {@code dbo.attendance_truancy_notices} inside {@code ActorContextConnection}, and optionally marks
     * the notice {@code referred_isd}.
     */
    public TruancyPdfArtifact buildIsdReferralPacketPdf(
            DataSource ds, long actorUserId, long noticeId, String districtName, boolean markReferred) {
        Objects.requireNonNull(ds, "ds");
        TruancyNoticeRow notice = findNotice(ds, actorUserId, noticeId)
                .orElseThrow(() -> new IllegalArgumentException("Truancy notice not found: " + noticeId));

        String safeDistrict = latinSafe((districtName == null || districtName.isBlank())
                ? "Hydrogen School District" : districtName.trim());
        DistrictHeader header = new DistrictHeader(safeDistrict, "", latinSafe(notice.schoolName()), "");

        List<TruancyAbsenceDateItem> absences = loadAbsenceDates(ds, notice.studentId(), notice.schoolYearId(), "en");
        List<TruancyNoticeRow> priorNotices = loadStudentYearNotices(ds, notice.studentId(), notice.schoolYearId());

        List<List<String>> rows = new ArrayList<>();
        rows.add(List.of("1. Student Summary", "Student / SIS ID", latinSafe(notice.studentDisplayName() + " (" + notice.sisId() + ")"), "Grade " + latinSafe(notice.gradeLevel() == null ? "—" : notice.gradeLevel())));
        rows.add(List.of("1. Student Summary", "School & Year", latinSafe(notice.schoolName()), latinSafe(notice.schoolYearName())));
        rows.add(List.of("1. Student Summary", "Attendance Metrics",
                notice.unexcusedDaysSnapshot().toPlainString() + " unexcused days",
                notice.absenceRatePctSnapshot().toPlainString() + "% absence rate across " + notice.enrolledDaysSnapshot() + " enrolled days"));
        rows.add(List.of("1. Student Summary", "Escalation Tier", latinSafe(notice.tier()), "Current status: " + latinSafe(notice.status())));

        if (absences.isEmpty()) {
            rows.add(List.of("2. Daily Absence Log", "None recorded", "—", "No absence dates found in current school year."));
        } else {
            for (TruancyAbsenceDateItem item : absences) {
                rows.add(List.of("2. Daily Absence Log", item.date().toString(), latinSafe(item.code()), latinSafe(item.localizedStatus())));
            }
        }

        for (TruancyNoticeRow prior : priorNotices) {
            String issuedDate = prior.issuedAt() != null
                    ? prior.issuedAt().atZone(settings.zone()).toLocalDate().toString()
                    : prior.createdAt().atZone(settings.zone()).toLocalDate().toString();
            String confDetail = prior.conferenceDate() != null
                    ? "Conference " + prior.conferenceDate() + (prior.conferenceNotes() != null ? ": " + prior.conferenceNotes() : "")
                    : "No conference recorded";
            rows.add(List.of(
                    "3. Notice & Conference History",
                    latinSafe(prior.tier() + " (" + prior.status() + ")"),
                    "Issued " + issuedDate + " [" + prior.languageCode() + "]",
                    latinSafe(confDetail)));
        }

        TabularReportDocument doc = new TabularReportDocument(
                "Michigan County ISD Truancy Referral Packet",
                latinSafe(notice.studentDisplayName() + " (" + notice.sisId() + ") · " + notice.schoolName() + " · " + notice.schoolYearName()),
                Instant.now(settings.clock()),
                header,
                List.of("Packet Section", "Item / Date", "Code / Reference", "Summary & Conference Notes"),
                rows);

        byte[] pdfBytes = pdfRenderer.renderTabularReport(doc);
        String sha256 = sha256Hex(pdfBytes);

        AttendanceDb.auditedInTransaction(ds, actorUserId, conn -> {
            String sql = markReferred
                    ? """
                      UPDATE dbo.attendance_truancy_notices
                      SET referral_packet_sha256 = ?,
                          status = N'referred_isd',
                          updated_by_user_id = ?,
                          updated_at = SYSUTCDATETIME()
                      WHERE id = ?
                      """
                    : """
                      UPDATE dbo.attendance_truancy_notices
                      SET referral_packet_sha256 = ?,
                          updated_by_user_id = ?,
                          updated_at = SYSUTCDATETIME()
                      WHERE id = ?
                      """;
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setString(1, sha256);
                ps.setLong(2, actorUserId);
                ps.setLong(3, noticeId);
                ps.executeUpdate();
            }
            return null;
        });

        String fileName = "isd-truancy-referral-" + notice.id() + ".pdf";
        return new TruancyPdfArtifact(fileName, pdfBytes, sha256);
    }

    // ---- Internal Queries & Helpers -----------------------------------------------------------------

    private SchoolAccess requireTruancyAccess(DataSource ds, long actorUserId) {
        if (actorUserId <= 0) {
            throw new AttendanceProductivityAccessDeniedException("Signed-in staff member is required.");
        }
        SchoolAccess scope = access.truancyManageScope(ds, actorUserId);
        if (!scope.hasAny()) {
            throw new AttendanceProductivityAccessDeniedException("You do not have truancy management access.");
        }
        return scope;
    }

    private TruancyPolicy readPolicy(DataSource ds) {
        return JdbcClient.create(ds)
                .sql("""
                        SELECT tier1_unexcused_days, tier2_unexcused_days, tier3_unexcused_days,
                               chronic_absenteeism_pct, min_enrolled_days, notice_language_fallback
                        FROM dbo.attendance_truancy_policies
                        WHERE id = 1
                        """)
                .query((rs, n) -> new TruancyPolicy(
                        rs.getBigDecimal("tier1_unexcused_days"),
                        rs.getBigDecimal("tier2_unexcused_days"),
                        rs.getBigDecimal("tier3_unexcused_days"),
                        rs.getBigDecimal("chronic_absenteeism_pct"),
                        rs.getInt("min_enrolled_days"),
                        rs.getString("notice_language_fallback")))
                .optional()
                .orElse(new TruancyPolicy(
                        new BigDecimal("3.00"),
                        new BigDecimal("5.00"),
                        new BigDecimal("10.00"),
                        new BigDecimal("10.00"),
                        10,
                        "en"));
    }

    private List<StudentMetricRow> queryStudentMetrics(
            DataSource ds,
            SchoolAccess scope,
            StudentScopeService.ScopeFilter studentFilter,
            Long schoolFilter,
            SchoolYearOption sy,
            LocalDate cutoffDate,
            TruancyPolicy policy,
            Long singleStudentId) {
        StringBuilder sql = new StringBuilder("""
                SELECT s.id AS student_id,
                       s.sis_id,
                       CONCAT(COALESCE(NULLIF(LTRIM(RTRIM(s.preferred_first_name)), N''), s.first_name),
                              N' ', s.last_name) AS display_name,
                       COALESCE(pe.grade_level, s.grade_level) AS grade_level,
                       COALESCE(pe.school_id, s.school_id) AS effective_school_id,
                       sc.name AS school_name,
                       COUNT(da.id) AS enrolled_days,
                       COALESCE(SUM(CASE
                           WHEN (da.clerk_override = 1 AND oc.counts_toward_truancy = 1 AND da.daily_status <> N'half_day_present')
                             OR (da.clerk_override = 0 AND da.daily_status = N'absent_unexcused' AND tr.counts_for_truancy = 1)
                           THEN 1 ELSE 0 END), 0) AS unexcused_full_days,
                       COALESCE(SUM(CASE
                           WHEN da.clerk_override = 1 AND da.daily_status = N'half_day_present' AND oc.counts_toward_truancy = 1
                           THEN 1 ELSE 0 END), 0) AS unexcused_half_days,
                       COALESCE(SUM(CASE
                           WHEN da.daily_status IN (N'absent_unexcused', N'absent_excused') THEN 1 ELSE 0 END), 0) AS absent_full_days,
                       COALESCE(SUM(CASE
                           WHEN da.daily_status = N'half_day_present' THEN 1 ELSE 0 END), 0) AS absent_half_days,
                       pg.preferred_language
                FROM dbo.students s
                OUTER APPLY (
                    SELECT TOP (1) e.school_id, e.grade_level
                    FROM dbo.enrollments e
                    WHERE e.student_id = s.id
                      AND e.is_primary = 1
                      AND (e.end_date IS NULL OR e.school_year_id = ?)
                    ORDER BY CASE WHEN e.end_date IS NULL THEN 0 ELSE 1 END, e.start_date DESC, e.id DESC
                ) pe
                JOIN dbo.schools sc ON sc.id = COALESCE(pe.school_id, s.school_id)
                LEFT JOIN dbo.daily_attendances da
                  ON da.student_id = s.id
                 AND da.attendance_date BETWEEN ? AND ?
                 AND da.daily_status <> N'not_in_session'
                LEFT JOIN dbo.attendance_codes oc ON oc.id = da.override_code_id
                OUTER APPLY (
                    SELECT CASE
                        WHEN da.id IS NULL THEN 0
                        WHEN EXISTS (
                            SELECT 1
                            FROM dbo.attendance_records ar
                            JOIN dbo.attendance_codes ac ON ac.id = ar.attendance_code_id
                            WHERE ar.student_id = da.student_id
                              AND ar.attendance_date = da.attendance_date
                              AND ac.counts_toward_truancy = 1
                        ) THEN 1
                        WHEN NOT EXISTS (
                            SELECT 1
                            FROM dbo.attendance_records ar
                            WHERE ar.student_id = da.student_id
                              AND ar.attendance_date = da.attendance_date
                        ) THEN 1
                        ELSE 0
                    END AS counts_for_truancy
                ) tr
                OUTER APPLY (
                    SELECT TOP (1) g.preferred_language
                    FROM dbo.student_guardians sg
                    JOIN dbo.guardians g ON g.id = sg.guardian_id
                    WHERE sg.student_id = s.id AND sg.ended_at IS NULL
                    ORDER BY CASE WHEN sg.emergency_priority IS NULL THEN 99 ELSE sg.emergency_priority END, sg.id
                ) pg
                WHERE s.status = N'active'
                """);
        List<Object> params = new ArrayList<>();
        params.add(sy.id());
        params.add(Date.valueOf(sy.startsOn()));
        params.add(Date.valueOf(cutoffDate));

        if (singleStudentId != null) {
            sql.append(" AND s.id = ?");
            params.add(singleStudentId);
        }
        if (schoolFilter != null) {
            sql.append(" AND COALESCE(pe.school_id, s.school_id) = ?");
            params.add(schoolFilter);
        } else if (!scope.districtWide()) {
            String placeholders = String.join(", ", scope.schoolIds().stream().map(id -> "?").toList());
            sql.append(" AND COALESCE(pe.school_id, s.school_id) IN (").append(placeholders).append(")");
            params.addAll(scope.schoolIds());
        }
        if (!studentFilter.isUnrestricted()) {
            sql.append(" AND ").append(studentFilter.sql());
            params.addAll(studentFilter.params());
        }

        sql.append("""
                 GROUP BY s.id, s.sis_id, s.preferred_first_name, s.first_name, s.last_name,
                          COALESCE(pe.grade_level, s.grade_level), COALESCE(pe.school_id, s.school_id),
                          sc.name, pg.preferred_language
                """);

        return JdbcClient.create(ds)
                .sql(sql.toString())
                .params(params)
                .query((rs, n) -> {
                    int enrolledDays = rs.getInt("enrolled_days");
                    int unexcusedFull = rs.getInt("unexcused_full_days");
                    int unexcusedHalf = rs.getInt("unexcused_half_days");
                    int absentFull = rs.getInt("absent_full_days");
                    int absentHalf = rs.getInt("absent_half_days");

                    BigDecimal unexcusedDays = BigDecimal.valueOf(unexcusedFull)
                            .add(HALF.multiply(BigDecimal.valueOf(unexcusedHalf)))
                            .setScale(2, RoundingMode.HALF_UP);
                    BigDecimal totalAbsentDays = BigDecimal.valueOf(absentFull)
                            .add(HALF.multiply(BigDecimal.valueOf(absentHalf)))
                            .setScale(2, RoundingMode.HALF_UP);
                    BigDecimal absenceRatePct = enrolledDays > 0
                            ? totalAbsentDays.multiply(HUNDRED)
                                    .divide(BigDecimal.valueOf(enrolledDays), 2, RoundingMode.HALF_UP)
                            : ZERO;

                    String preferredLang = TruancyNoticeTemplates.normalizeLanguage(
                            rs.getString("preferred_language"), policy.noticeLanguageFallback());

                    return new StudentMetricRow(
                            rs.getLong("student_id"),
                            rs.getString("sis_id"),
                            rs.getString("display_name"),
                            rs.getString("grade_level"),
                            rs.getLong("effective_school_id"),
                            rs.getString("school_name"),
                            enrolledDays,
                            unexcusedDays,
                            totalAbsentDays,
                            absenceRatePct,
                            preferredLang);
                })
                .list();
    }

    private Map<Long, List<ActiveNoticeSummary>> loadUnresolvedNoticesByStudent(DataSource ds, long schoolYearId) {
        Map<Long, List<ActiveNoticeSummary>> map = new LinkedHashMap<>();
        JdbcClient.create(ds)
                .sql("""
                        SELECT id, student_id, tier, status
                        FROM dbo.attendance_truancy_notices
                        WHERE school_year_id = ? AND status <> N'resolved'
                        ORDER BY created_at DESC, id DESC
                        """)
                .param(schoolYearId)
                .query((rs, n) -> {
                    long sid = rs.getLong("student_id");
                    map.computeIfAbsent(sid, k -> new ArrayList<>())
                            .add(new ActiveNoticeSummary(rs.getLong("id"), rs.getString("tier"), rs.getString("status")));
                    return null;
                })
                .list();
        return map;
    }

    private List<TruancyAbsenceDateItem> loadAbsenceDates(
            DataSource ds, long studentId, long schoolYearId, String languageCode) {
        return JdbcClient.create(ds)
                .sql("""
                        SELECT da.attendance_date,
                               da.daily_status,
                               COALESCE(oc.code,
                                        CASE da.daily_status
                                            WHEN N'absent_unexcused' THEN N'A'
                                            WHEN N'absent_excused' THEN N'E'
                                            WHEN N'half_day_present' THEN N'HD'
                                            ELSE N'—'
                                        END) AS display_code
                        FROM dbo.daily_attendances da
                        JOIN dbo.school_years sy ON sy.id = ?
                        LEFT JOIN dbo.attendance_codes oc ON oc.id = da.override_code_id
                        WHERE da.student_id = ?
                          AND da.attendance_date BETWEEN sy.starts_on AND sy.ends_on
                          AND da.daily_status IN (N'absent_unexcused', N'absent_excused', N'half_day_present')
                        ORDER BY da.attendance_date DESC
                        """)
                .params(schoolYearId, studentId)
                .query((rs, n) -> {
                    String rawStatus = rs.getString("daily_status");
                    return new TruancyAbsenceDateItem(
                            rs.getDate("attendance_date").toLocalDate(),
                            rs.getString("display_code"),
                            rawStatus,
                            TruancyNoticeTemplates.localizedDailyStatus(languageCode, rawStatus));
                })
                .list();
    }

    private List<TruancyNoticeRow> loadStudentYearNotices(DataSource ds, long studentId, long schoolYearId) {
        return JdbcClient.create(ds)
                .sql("""
                        SELECT n.id, n.student_id, s.sis_id,
                               CONCAT(COALESCE(NULLIF(LTRIM(RTRIM(s.preferred_first_name)), N''), s.first_name),
                                      N' ', s.last_name) AS student_name,
                               s.grade_level, n.school_id, sc.name AS school_name,
                               n.school_year_id, sy.name AS school_year_name,
                               n.tier, n.unexcused_days_snapshot, n.absence_rate_pct_snapshot, n.enrolled_days_snapshot,
                               n.status, n.language_code, n.issued_at, n.delivery_channel,
                               n.conference_date, n.conference_notes, n.referral_packet_sha256,
                               u.display_name AS created_by_name, n.created_at
                        FROM dbo.attendance_truancy_notices n
                        JOIN dbo.students s ON s.id = n.student_id
                        JOIN dbo.schools sc ON sc.id = n.school_id
                        JOIN dbo.school_years sy ON sy.id = n.school_year_id
                        JOIN dbo.users u ON u.id = n.created_by_user_id
                        WHERE n.student_id = ? AND n.school_year_id = ?
                        ORDER BY n.created_at ASC, n.id ASC
                        """)
                .params(studentId, schoolYearId)
                .query(TruancyEscalationService::mapNoticeRow)
                .list();
    }

    private String loadPrimaryGuardianName(DataSource ds, long studentId) {
        return JdbcClient.create(ds)
                .sql("""
                        SELECT TOP (1)
                               LTRIM(RTRIM(CONCAT(COALESCE(g.first_name, N''), N' ', COALESCE(g.last_name, N'')))) AS full_name
                        FROM dbo.student_guardians sg
                        JOIN dbo.guardians g ON g.id = sg.guardian_id
                        WHERE sg.student_id = ? AND sg.ended_at IS NULL
                        ORDER BY CASE WHEN sg.emergency_priority IS NULL THEN 99 ELSE sg.emergency_priority END, sg.id
                        """)
                .param(studentId)
                .query(String.class)
                .optional()
                .map(AttendanceDb::clean)
                .orElse(null);
    }

    private static TruancyNoticeRow mapNoticeRow(ResultSet rs, int rowNum) throws SQLException {
        Timestamp issuedTs = rs.getTimestamp("issued_at");
        Date confDate = rs.getDate("conference_date");
        return new TruancyNoticeRow(
                rs.getLong("id"),
                rs.getLong("student_id"),
                rs.getString("sis_id"),
                rs.getString("student_name"),
                rs.getString("grade_level"),
                rs.getLong("school_id"),
                rs.getString("school_name"),
                rs.getLong("school_year_id"),
                rs.getString("school_year_name"),
                rs.getString("tier"),
                rs.getBigDecimal("unexcused_days_snapshot"),
                rs.getBigDecimal("absence_rate_pct_snapshot"),
                rs.getInt("enrolled_days_snapshot"),
                rs.getString("status"),
                rs.getString("language_code"),
                issuedTs == null ? null : issuedTs.toInstant(),
                rs.getString("delivery_channel"),
                confDate == null ? null : confDate.toLocalDate(),
                rs.getString("conference_notes"),
                rs.getString("referral_packet_sha256"),
                rs.getString("created_by_name"),
                rs.getTimestamp("created_at").toInstant());
    }

    private static int tierPriority(String tier) {
        return switch (tier) {
            case "isd_referral" -> 1;
            case "tier_3" -> 2;
            case "tier_2" -> 3;
            case "chronic_10pct" -> 4;
            case "tier_1" -> 5;
            default -> 9;
        };
    }

    private static boolean isDuplicateKeyError(Throwable failure) {
        for (Throwable t = failure; t != null; t = t.getCause() == t ? null : t.getCause()) {
            if (t instanceof SQLException sql) {
                for (SQLException s = sql; s != null; s = s.getNextException()) {
                    if (s.getErrorCode() == 2601 || s.getErrorCode() == 2627) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    private static String sha256Hex(byte[] bytes) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(md.digest(bytes));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 not available", e);
        }
    }

    /**
     * Filters text destined for {@link PdfDocumentRenderer} (LiberationSans) to Latin/general punctuation codepoints
     * so free-form notes containing non-Latin scripts never cause fail-closed CMAP exceptions during English ISD export.
     */
    static String latinSafe(String raw) {
        if (raw == null) {
            return "";
        }
        StringBuilder sb = new StringBuilder(raw.length());
        raw.codePoints().forEach(cp -> {
            if ((cp >= 0x20 && cp <= 0x7E)
                    || (cp >= 0xA0 && cp <= 0x024F)
                    || cp == '\n' || cp == '\r' || cp == '\t'
                    || cp == 0x2013 || cp == 0x2014 || cp == 0x2018 || cp == 0x2019
                    || cp == 0x201C || cp == 0x201D || cp == 0x2022 || cp == 0x00B7) {
                sb.appendCodePoint(cp);
            } else {
                sb.append(' ');
            }
        });
        return sb.toString();
    }
}
