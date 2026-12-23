package org.hydrogen.domain.messaging;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.DayOfWeek;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.temporal.TemporalAdjusters;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import javax.sql.DataSource;
import org.hydrogen.domain.messaging.MessagingModels.CourseGradeSnapshot;
import org.hydrogen.domain.messaging.MessagingModels.DigestDispatchCandidate;
import org.hydrogen.domain.messaging.MessagingModels.DigestHealthSummary;
import org.hydrogen.domain.messaging.MessagingModels.DigestRunChannel;
import org.hydrogen.domain.messaging.MessagingModels.DigestRunRecord;
import org.hydrogen.domain.messaging.MessagingModels.DigestRunStatus;
import org.hydrogen.domain.messaging.MessagingModels.DigestSummaryCounts;
import org.hydrogen.domain.messaging.MessagingModels.FamilyDigestPreference;
import org.hydrogen.domain.messaging.MessagingModels.GuardianPrivacyCheck;
import org.hydrogen.domain.messaging.MessagingModels.GuardianProfile;
import org.hydrogen.domain.messaging.MessagingModels.MessagingLanguage;
import org.hydrogen.domain.messaging.MessagingModels.MessagingPolicyBlockedException;
import org.hydrogen.domain.messaging.MessagingModels.MissingAssignmentItem;
import org.hydrogen.domain.messaging.MessagingModels.RenderedWeeklyDigest;
import org.hydrogen.domain.messaging.MessagingModels.StigmaFreeBalanceSummary;
import org.hydrogen.domain.messaging.MessagingModels.WeeklyAttendanceRollup;
import org.hydrogen.domain.messaging.MessagingModels.WeeklyDigestPayload;
import org.hydrogen.domain.outreach.OutreachChannel;
import org.hydrogen.domain.outreach.OutreachComplianceGuard;
import org.hydrogen.domain.outreach.OutreachDestinationNormalizer;
import org.hydrogen.domain.outreach.OutreachPriority;
import org.hydrogen.domain.portals.PortalAccessService;
import org.hydrogen.domain.portals.WhatIfCalculator;
import org.hydrogen.domain.portals.WhatIfCalculator.AssignmentEntry;
import org.hydrogen.domain.portals.WhatIfCalculator.CategorySpec;
import org.hydrogen.domain.portals.WhatIfCalculator.GradingScale;
import org.hydrogen.domain.portals.WhatIfCalculator.ProjectionResult;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.SqlParameterValue;
import org.springframework.jdbc.core.simple.JdbcClient;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

/**
 * Aggregates and records Friday Weekly Family Digests ({@code V089}).
 *
 * <p>Per eligible {@code (guardian, student)}, aggregates:
 * <ol>
 *   <li>Published missing assignments ({@code dbo.assignments.published = 1},
 *       {@code dbo.gradebook_scores.status_code = N'missing'});</li>
 *   <li>Current published course grades ({@code dbo.term_marks} posted/approved or published gradebook projection);</li>
 *   <li>Mon–Fri {@code dbo.daily_attendances} rollup ({@code V007});</li>
 *   <li>Stigma-free fee ({@code dbo.fee_student_accounts.current_balance}) and cafeteria
 *       ({@code dbo.cafeteria_accounts.balance_dollars}) balances — strictly zero meal-eligibility or waiver labels.</li>
 * </ol>
 * Records append-only idempotent rows in {@code dbo.family_digest_runs} storing ONLY
 * {@code recipient_hash_sha256} and zero-PII {@code summary_counts_json}.
 */
public class WeeklyFamilyDigestService {

    private static final BigDecimal LOW_CAFETERIA_THRESHOLD = new BigDecimal("5.00");
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final TypeReference<Map<String, Object>> MAP_TYPE = new TypeReference<>() {};

    private final MessagingAccessService accessService;
    private final FamilyDigestPreferenceService preferenceService;
    private final OutreachComplianceGuard complianceGuard;
    private final WeeklyDigestTemplateRenderer templateRenderer;
    private final WhatIfCalculator whatIfCalculator;

    public WeeklyFamilyDigestService(
            MessagingAccessService accessService,
            FamilyDigestPreferenceService preferenceService,
            OutreachComplianceGuard complianceGuard,
            WeeklyDigestTemplateRenderer templateRenderer) {
        this.accessService = Objects.requireNonNull(accessService, "accessService");
        this.preferenceService = Objects.requireNonNull(preferenceService, "preferenceService");
        this.complianceGuard = Objects.requireNonNull(complianceGuard, "complianceGuard");
        this.templateRenderer = Objects.requireNonNull(templateRenderer, "templateRenderer");
        this.whatIfCalculator = new WhatIfCalculator();
    }

    public WeeklyDigestTemplateRenderer templateRenderer() {
        return templateRenderer;
    }

    /** Resolves the Monday–Friday week-ending Friday for {@code referenceDate}. */
    public static LocalDate resolveWeekEndingFriday(LocalDate referenceDate) {
        Objects.requireNonNull(referenceDate, "referenceDate");
        LocalDate monday = referenceDate.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY));
        return monday.plusDays(4);
    }

    /** True when external digest dispatch is blocked by district quiet hours at {@code instant}. */
    public boolean isBlockedByQuietHours(Instant instant) {
        Instant effective = instant == null ? complianceGuard.settings().nowInstant() : instant;
        return complianceGuard.settings().isQuietHours(effective);
    }

    /** Computes a lowercase 64-character SHA-256 hex hash (zero plaintext PII storage in {@code family_digest_runs}). */
    public static String sha256Hex(String input) {
        String safe = input == null ? "" : input.trim().toLowerCase(Locale.ROOT);
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(safe.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    /**
     * Builds the complete weekly digest payload for one eligible {@code (guardianId, studentId)} pair.
     */
    public WeeklyDigestPayload buildDigestPayload(
            DataSource ds,
            long guardianId,
            long studentId,
            LocalDate weekEndingDate,
            FamilyDigestPreference preference) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(weekEndingDate, "weekEndingDate");
        FamilyDigestPreference pref = preference != null
                ? preference
                : preferenceService.getEffectivePreference(ds, guardianId, studentId);

        JdbcClient jdbc = JdbcClient.create(ds);
        LocalDate weekStart = weekEndingDate.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY));
        LocalDate weekEnd = weekStart.plusDays(4);

        record HeaderRow(
                long schoolId, String schoolName, String stFirst, String stLast, String stPref,
                String gradeLevel, String gFirst, String gLast) {}
        HeaderRow header = jdbc.sql("""
                        SELECT s.school_id, sc.name AS school_name,
                               s.first_name AS st_first, s.last_name AS st_last,
                               s.preferred_first_name AS st_pref, s.grade_level,
                               g.first_name AS g_first, g.last_name AS g_last
                        FROM dbo.students AS s
                        JOIN dbo.schools AS sc ON sc.id = s.school_id
                        JOIN dbo.guardians AS g ON g.id = ?
                        WHERE s.id = ?
                        """)
                .params(guardianId, studentId)
                .query((rs, n) -> new HeaderRow(
                        rs.getLong("school_id"),
                        rs.getString("school_name"),
                        rs.getString("st_first"),
                        rs.getString("st_last"),
                        rs.getString("st_pref"),
                        rs.getString("grade_level"),
                        rs.getString("g_first"),
                        rs.getString("g_last")))
                .optional()
                .orElseThrow(() -> new IllegalArgumentException("Student or guardian not found."));

        String stGiven = MessagingAccessService.cleanToNull(header.stPref());
        if (stGiven == null) {
            stGiven = header.stFirst();
        }
        String studentName = MessagingAccessService.formatName(stGiven, header.stLast(), "Student");
        String guardianName = MessagingAccessService.formatName(header.gFirst(), header.gLast(), "Guardian");

        List<MissingAssignmentItem> missing = pref.includeGrades()
                ? loadPublishedMissingAssignments(jdbc, studentId)
                : List.of();
        List<CourseGradeSnapshot> grades = pref.includeGrades()
                ? loadPublishedCourseGrades(jdbc, studentId, weekEnd)
                : List.of();
        WeeklyAttendanceRollup attendance = pref.includeAttendance()
                ? loadWeeklyAttendance(jdbc, studentId, weekStart, weekEnd)
                : new WeeklyAttendanceRollup(weekStart, weekEnd, 0, 0, 0, 0, 0, 0);
        StigmaFreeBalanceSummary balances = pref.includeBalances()
                ? loadStigmaFreeBalances(jdbc, studentId)
                : new StigmaFreeBalanceSummary(BigDecimal.ZERO, BigDecimal.ZERO, false, false);

        return new WeeklyDigestPayload(
                weekEnd,
                header.schoolId(),
                header.schoolName(),
                studentId,
                studentName,
                header.gradeLevel(),
                guardianId,
                guardianName,
                pref.preferredLanguage(),
                pref.includeGrades(),
                pref.includeAttendance(),
                pref.includeBalances(),
                missing,
                grades,
                attendance,
                balances);
    }

    /**
     * Admin preview of one guardian-student weekly digest without writing to {@code dbo.family_digest_runs}.
     * Requires {@code messaging.digest_manage} for the student's school and enforces custody/FERPA-18 gates.
     */
    public RenderedWeeklyDigest previewDigestForStudent(
            DataSource ds, long staffUserId, long studentId, long guardianId, LocalDate weekEndingDate) {
        Objects.requireNonNull(ds, "ds");
        JdbcClient jdbc = JdbcClient.create(ds);
        long schoolId = jdbc.sql("SELECT school_id FROM dbo.students WHERE id = ? AND status COLLATE DATABASE_DEFAULT = N'active'")
                .param(studentId)
                .query(Long.class)
                .optional()
                .orElseThrow(() -> new IllegalArgumentException("Active student not found."));
        accessService.requireDigestManageAccess(ds, staffUserId, schoolId);

        GuardianPrivacyCheck privacy = accessService.checkGuardianPrivacy(ds, studentId, guardianId);
        if (!privacy.allowed()) {
            throw new MessagingPolicyBlockedException(
                    privacy.blockReason() == null ? "privacy_blocked" : privacy.blockReason(),
                    "Weekly digest preview is blocked by custody or FERPA Age-18 transfer-of-rights policy.");
        }

        LocalDate friday = resolveWeekEndingFriday(
                weekEndingDate == null ? complianceGuard.settings().today() : weekEndingDate);
        FamilyDigestPreference pref = preferenceService.getEffectivePreference(ds, guardianId, studentId);
        WeeklyDigestPayload payload = buildDigestPayload(ds, guardianId, studentId, friday, pref);
        return templateRenderer.render(payload);
    }

    /**
     * Prepares all active {@code (student, guardian)} weekly digest candidates for a district (or one school),
     * evaluating custody, FERPA Age-18, preferences, and TCPA/email opt-outs. Payloads are only populated
     * for non-blocked, enabled candidates.
     */
    public List<DigestDispatchCandidate> prepareWeeklyDigestCandidates(
            DataSource ds, LocalDate weekEndingDate, Long schoolId) {
        Objects.requireNonNull(ds, "ds");
        if (!accessService.isModuleEnabled(ds)) {
            return List.of();
        }
        LocalDate friday = resolveWeekEndingFriday(
                weekEndingDate == null ? complianceGuard.settings().today() : weekEndingDate);
        LocalDate today = complianceGuard.settings().today();
        Set<String> activeOptOuts = complianceGuard.optOutService().loadActiveOptOutKeys(ds);
        JdbcClient jdbc = JdbcClient.create(ds);

        record PairRow(
                long schoolId, long studentId, LocalDate birthDate, long guardianId,
                boolean linkEnded, String flagsJson, Boolean educationalRights,
                String email, String phoneMobile, String phoneHome, String phoneWork, String prefPhoneKind) {}

        StringBuilder sql = new StringBuilder("""
                SELECT s.school_id, s.id AS student_id, s.birth_date, sg.guardian_id,
                       sg.ended_at, sg.flags_json, sg.educational_rights,
                       g.email, g.phone_mobile, g.phone_home, g.phone_work, g.preferred_phone_kind
                FROM dbo.student_guardians AS sg
                JOIN dbo.students AS s
                  ON s.id = sg.student_id
                 AND s.status COLLATE DATABASE_DEFAULT = N'active'
                JOIN dbo.guardians AS g ON g.id = sg.guardian_id
                WHERE sg.ended_at IS NULL""");
        List<Object> params = new ArrayList<>();
        if (schoolId != null) {
            sql.append(" AND s.school_id = ?");
            params.add(schoolId);
        }
        sql.append(" ORDER BY s.school_id, s.id, sg.guardian_id");

        List<PairRow> rows = jdbc.sql(sql.toString())
                .params(params)
                .query((rs, n) -> {
                    java.sql.Date dob = rs.getDate("birth_date");
                    Object rightsObj = rs.getObject("educational_rights");
                    Boolean rights = rightsObj == null ? null : rs.getBoolean("educational_rights");
                    return new PairRow(
                            rs.getLong("school_id"),
                            rs.getLong("student_id"),
                            dob == null ? null : dob.toLocalDate(),
                            rs.getLong("guardian_id"),
                            rs.getTimestamp("ended_at") != null,
                            rs.getString("flags_json"),
                            rights,
                            rs.getString("email"),
                            rs.getString("phone_mobile"),
                            rs.getString("phone_home"),
                            rs.getString("phone_work"),
                            rs.getString("preferred_phone_kind"));
                })
                .list();

        List<DigestDispatchCandidate> candidates = new ArrayList<>(rows.size());
        for (PairRow r : rows) {
            FamilyDigestPreference pref = preferenceService.getEffectivePreference(ds, r.guardianId(), r.studentId());
            boolean contactable = complianceGuard.isGuardianLinkContactable(
                    r.linkEnded(), r.flagsJson(), r.educationalRights(), OutreachPriority.ROUTINE);
            boolean custodyBlocked = !contactable;
            boolean ferpaBlocked = !custodyBlocked
                    && PortalAccessService.isAdultStudent(r.birthDate(), today)
                    && !MessagingAccessService.hasActiveFerpaWaiver(jdbc, r.studentId(), r.guardianId(), today);

            String normEmail = OutreachDestinationNormalizer.normalizeEmail(r.email()).orElse(null);
            boolean emailOptedOut = normEmail != null && (
                    OutreachComplianceGuard.hasLinkChannelOptOut(r.flagsJson(), OutreachChannel.EMAIL)
                            || complianceGuard.optOutService().isOptedOutInSnapshot(
                                    activeOptOuts, OutreachChannel.EMAIL, normEmail));

            String rawPhone = MessagingAccessService.pickPreferredPhone(
                    r.prefPhoneKind(), r.phoneMobile(), r.phoneHome(), r.phoneWork());
            String normPhone = OutreachDestinationNormalizer.normalizePhone(rawPhone).orElse(null);
            boolean smsOptedOut = normPhone != null && (
                    OutreachComplianceGuard.hasLinkChannelOptOut(r.flagsJson(), OutreachChannel.SMS)
                            || complianceGuard.optOutService().isOptedOutInSnapshot(
                                    activeOptOuts, OutreachChannel.SMS, normPhone));

            WeeklyDigestPayload payload = (!custodyBlocked && !ferpaBlocked && pref.enabled())
                    ? buildDigestPayload(ds, r.guardianId(), r.studentId(), friday, pref)
                    : null;

            candidates.add(new DigestDispatchCandidate(
                    r.schoolId(),
                    r.studentId(),
                    r.guardianId(),
                    pref.preferredLanguage(),
                    pref.deliveryChannel(),
                    normEmail,
                    normPhone,
                    smsOptedOut,
                    emailOptedOut,
                    pref.enabled(),
                    custodyBlocked,
                    ferpaBlocked,
                    payload));
        }
        return List.copyOf(candidates);
    }

    /**
     * Records an idempotent, append-only weekly digest run row in {@code dbo.family_digest_runs}.
     * If a row already exists for {@code (weekEndingDate, studentId, guardianId, channel)}, returns
     * that existing row without inserting a duplicate or attempting an update.
     */
    public DigestRunRecord recordDigestRun(
            DataSource ds,
            LocalDate weekEndingDate,
            long schoolId,
            long studentId,
            long guardianId,
            MessagingLanguage language,
            DigestRunChannel channel,
            String rawRecipientOrPortalKey,
            DigestRunStatus status,
            DigestSummaryCounts summaryCounts,
            String providerMessageId) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(weekEndingDate, "weekEndingDate");
        Objects.requireNonNull(channel, "channel");
        Objects.requireNonNull(status, "status");

        JdbcClient jdbc = JdbcClient.create(ds);
        Optional<DigestRunRecord> existing = findDigestRun(jdbc, weekEndingDate, studentId, guardianId, channel);
        if (existing.isPresent()) {
            return existing.get();
        }

        MessagingLanguage effectiveLang = language == null ? MessagingLanguage.EN : language;
        String hashInput = (rawRecipientOrPortalKey == null || rawRecipientOrPortalKey.isBlank())
                ? "guardian:" + guardianId + ":" + channel.dbValue()
                : rawRecipientOrPortalKey;
        String recipientHash = sha256Hex(hashInput);
        String countsJson = writeSummaryCountsJson(summaryCounts == null
                ? new DigestSummaryCounts(0, 0, false)
                : summaryCounts);
        String cleanProviderId = MessagingAccessService.cleanToNull(providerMessageId);

        try {
            long insertedId = jdbc.sql("""
                    INSERT INTO dbo.family_digest_runs
                        (week_ending_date, school_id, student_id, guardian_id, language_code, channel,
                         recipient_hash_sha256, status, summary_counts_json, provider_message_id, created_at)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, SYSUTCDATETIME());
                    SELECT CAST(SCOPE_IDENTITY() AS BIGINT)
                    """)
                    .params(
                            java.sql.Date.valueOf(weekEndingDate),
                            schoolId,
                            studentId,
                            guardianId,
                            effectiveLang.code(),
                            channel.dbValue(),
                            recipientHash,
                            status.dbValue(),
                            countsJson,
                            cleanProviderId == null
                                    ? new SqlParameterValue(Types.NVARCHAR, null)
                                    : cleanProviderId)
                    .query(Long.class)
                    .single();
            return findDigestRunById(jdbc, insertedId).orElseThrow();
        } catch (DuplicateKeyException race) {
            return findDigestRun(jdbc, weekEndingDate, studentId, guardianId, channel).orElseThrow(() -> race);
        }
    }

    /** Looks up an existing idempotent run row for {@code (weekEndingDate, studentId, guardianId, channel)}. */
    public Optional<DigestRunRecord> findDigestRun(
            DataSource ds, LocalDate weekEndingDate, long studentId, long guardianId, DigestRunChannel channel) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(weekEndingDate, "weekEndingDate");
        Objects.requireNonNull(channel, "channel");
        return findDigestRun(JdbcClient.create(ds), weekEndingDate, studentId, guardianId, channel);
    }

    /**
     * Loads Weekly Digest health counts and recent run records (zero plaintext PII) for an admin holding
     * {@code messaging.digest_manage}.
     */
    public DigestHealthSummary getDigestHealthSummary(
            DataSource ds, long staffUserId, Long schoolId, LocalDate weekEndingDate, int recentLimit) {
        Objects.requireNonNull(ds, "ds");
        List<Long> scopedSchools = accessService.requireDigestManageAccess(ds, staffUserId, schoolId);
        int capped = Math.max(1, Math.min(recentLimit <= 0 ? 50 : recentLimit, 500));
        JdbcClient jdbc = JdbcClient.create(ds);

        LocalDate targetWeek = weekEndingDate;
        if (targetWeek == null) {
            String placeholders = MessagingAccessService.placeholders(scopedSchools.size());
            targetWeek = jdbc.sql(
                            "SELECT MAX(week_ending_date) FROM dbo.family_digest_runs WHERE school_id IN (" + placeholders + ")")
                    .params(scopedSchools)
                    .query((rs, n) -> {
                        java.sql.Date d = rs.getDate(1);
                        return d == null ? null : d.toLocalDate();
                    })
                    .optional()
                    .orElse(null);
            if (targetWeek == null) {
                targetWeek = resolveWeekEndingFriday(complianceGuard.settings().today());
            }
        }

        String placeholders = MessagingAccessService.placeholders(scopedSchools.size());
        List<Object> countParams = new ArrayList<>();
        countParams.add(java.sql.Date.valueOf(targetWeek));
        countParams.addAll(scopedSchools);

        Map<String, Integer> statusCounts = new LinkedHashMap<>();
        jdbc.sql("""
                        SELECT status, COUNT(*) AS cnt
                        FROM dbo.family_digest_runs
                        WHERE week_ending_date = ?
                          AND school_id IN (""" + placeholders + ") GROUP BY status")
                .params(countParams)
                .query((rs, n) -> {
                    statusCounts.put(rs.getString("status"), rs.getInt("cnt"));
                    return null;
                })
                .list();

        int sent = statusCounts.getOrDefault(DigestRunStatus.SENT.dbValue(), 0);
        int optedOut = statusCounts.getOrDefault(DigestRunStatus.SKIPPED_OPTED_OUT.dbValue(), 0);
        int ferpa = statusCounts.getOrDefault(DigestRunStatus.SUPPRESSED_FERPA_AGE_18.dbValue(), 0);
        int custody = statusCounts.getOrDefault(DigestRunStatus.SUPPRESSED_CUSTODY.dbValue(), 0);
        int quiet = statusCounts.getOrDefault(DigestRunStatus.SUPPRESSED_QUIET_HOURS.dbValue(), 0);
        int failed = statusCounts.getOrDefault(DigestRunStatus.FAILED.dbValue(), 0);
        int total = sent + optedOut + ferpa + custody + quiet + failed;

        List<DigestRunRecord> recent = jdbc.sql(
                        "SELECT TOP (" + capped + ") " + DIGEST_RUN_SELECT
                                + " WHERE r.week_ending_date = ? AND r.school_id IN (" + placeholders + ")"
                                + " ORDER BY r.created_at DESC, r.id DESC")
                .params(countParams)
                .query((rs, n) -> mapDigestRunRow(rs))
                .list();

        return new DigestHealthSummary(targetWeek, total, sent, optedOut, ferpa, custody, quiet, failed, recent);
    }

    /** Lists recent digest runs for a signed-in guardian (excluding custody- or FERPA-18-blocked students). */
    public List<DigestRunRecord> listGuardianDigestHistory(DataSource ds, long guardianUserId, int limit) {
        Objects.requireNonNull(ds, "ds");
        GuardianProfile profile = accessService.requireGuardianProfile(ds, guardianUserId);
        int capped = Math.max(1, Math.min(limit <= 0 ? 50 : limit, 200));

        List<DigestRunRecord> raw = JdbcClient.create(ds)
                .sql("SELECT TOP (" + capped + ") " + DIGEST_RUN_SELECT
                        + " WHERE r.guardian_id = ?"
                        + " ORDER BY r.week_ending_date DESC, r.id DESC")
                .param(profile.guardianId())
                .query((rs, n) -> mapDigestRunRow(rs))
                .list();

        List<DigestRunRecord> visible = new ArrayList<>(raw.size());
        for (DigestRunRecord run : raw) {
            GuardianPrivacyCheck privacy = accessService.checkGuardianPrivacy(ds, run.studentId(), run.guardianId());
            if (privacy.allowed()) {
                visible.add(run);
            }
        }
        return List.copyOf(visible);
    }

    // ---- Internal Aggregations -------------------------------------------------------------------------

    private static List<MissingAssignmentItem> loadPublishedMissingAssignments(JdbcClient jdbc, long studentId) {
        return jdbc.sql("""
                        SELECT a.id AS assignment_id, c.course_code, c.title AS course_title,
                               a.title AS assignment_title, a.due_date, a.points_possible
                        FROM dbo.student_schedules AS ss
                        JOIN dbo.sections AS sec ON sec.id = ss.section_id AND sec.active = 1
                        JOIN dbo.courses AS c ON c.id = sec.course_id
                        JOIN dbo.assignments AS a
                          ON a.section_id = sec.id
                         AND a.published = 1
                         AND a.active = 1
                        JOIN dbo.gradebook_scores AS gs
                          ON gs.assignment_id = a.id
                         AND gs.student_id = ss.student_id
                         AND gs.status_code COLLATE DATABASE_DEFAULT = N'missing'
                        WHERE ss.student_id = ?
                          AND ss.status COLLATE DATABASE_DEFAULT = N'active'
                          AND ss.end_date IS NULL
                        ORDER BY a.due_date ASC, c.course_code ASC, a.id ASC
                        """)
                .param(studentId)
                .query((rs, n) -> {
                    java.sql.Date due = rs.getDate("due_date");
                    return new MissingAssignmentItem(
                            rs.getLong("assignment_id"),
                            rs.getString("course_code"),
                            rs.getString("course_title"),
                            rs.getString("assignment_title"),
                            due == null ? null : due.toLocalDate(),
                            rs.getBigDecimal("points_possible"));
                })
                .list();
    }

    private List<CourseGradeSnapshot> loadPublishedCourseGrades(
            JdbcClient jdbc, long studentId, LocalDate referenceDate) {
        record SectionRow(
                long sectionId, long schoolId, long schoolYearId, Long termId,
                String courseCode, String courseTitle) {}

        List<SectionRow> sections = jdbc.sql("""
                        SELECT sec.id AS section_id, sec.school_id, sec.school_year_id, sec.term_id,
                               c.course_code, c.title AS course_title
                        FROM dbo.student_schedules AS ss
                        JOIN dbo.sections AS sec ON sec.id = ss.section_id AND sec.active = 1
                        JOIN dbo.courses AS c ON c.id = sec.course_id
                        WHERE ss.student_id = ?
                          AND ss.status COLLATE DATABASE_DEFAULT = N'active'
                          AND ss.end_date IS NULL
                        ORDER BY c.course_code, sec.section_number, sec.id
                        """)
                .param(studentId)
                .query((rs, n) -> {
                    long termRaw = rs.getLong("term_id");
                    Long termId = rs.wasNull() ? null : termRaw;
                    return new SectionRow(
                            rs.getLong("section_id"),
                            rs.getLong("school_id"),
                            rs.getLong("school_year_id"),
                            termId,
                            rs.getString("course_code"),
                            rs.getString("course_title"));
                })
                .list();

        if (sections.isEmpty()) {
            return List.of();
        }

        List<CourseGradeSnapshot> snapshots = new ArrayList<>(sections.size());
        for (SectionRow sec : sections) {
            record PeriodRow(long id, String name) {}
            Optional<PeriodRow> periodOpt = jdbc.sql("""
                            SELECT TOP (1) id, name
                            FROM dbo.grading_periods
                            WHERE school_year_id = ?
                              AND (school_id IS NULL OR school_id = ?)
                              AND (? IS NULL OR term_id IS NULL OR term_id = ?)
                            ORDER BY CASE WHEN starts_on <= ? AND ends_on >= ? THEN 0 ELSE 1 END,
                                     starts_on DESC, id DESC
                            """)
                    .params(
                            sec.schoolYearId(),
                            sec.schoolId(),
                            sec.termId() == null ? new SqlParameterValue(Types.BIGINT, null) : sec.termId(),
                            sec.termId() == null ? new SqlParameterValue(Types.BIGINT, null) : sec.termId(),
                            java.sql.Date.valueOf(referenceDate),
                            java.sql.Date.valueOf(referenceDate))
                    .query((rs, n) -> new PeriodRow(rs.getLong("id"), rs.getString("name")))
                    .optional();

            if (periodOpt.isEmpty()) {
                continue;
            }
            PeriodRow period = periodOpt.get();

            record TermMarkRow(BigDecimal percentage, String letterGrade) {}
            Optional<TermMarkRow> postedMark = jdbc.sql("""
                            SELECT percentage, letter_grade
                            FROM dbo.term_marks
                            WHERE student_id = ?
                              AND section_id = ?
                              AND grading_period_id = ?
                              AND status COLLATE DATABASE_DEFAULT IN (N'posted', N'approved')
                            """)
                    .params(studentId, sec.sectionId(), period.id())
                    .query((rs, n) -> new TermMarkRow(
                            rs.getBigDecimal("percentage"),
                            rs.getString("letter_grade")))
                    .optional();

            if (postedMark.isPresent()
                    && (postedMark.get().percentage() != null
                            || MessagingAccessService.cleanToNull(postedMark.get().letterGrade()) != null)) {
                BigDecimal pct = postedMark.get().percentage() == null
                        ? null
                        : postedMark.get().percentage().setScale(2, RoundingMode.HALF_UP);
                snapshots.add(new CourseGradeSnapshot(
                        sec.sectionId(), sec.courseCode(), sec.courseTitle(),
                        pct, postedMark.get().letterGrade(), period.name()));
                continue;
            }

            List<CategorySpec> categories = jdbc.sql("""
                            SELECT id, name, weight_percent, drop_lowest
                            FROM dbo.assignment_categories
                            WHERE section_id = ? AND active = 1
                            ORDER BY sort_order, id
                            """)
                    .param(sec.sectionId())
                    .query((rs, n) -> new CategorySpec(
                            rs.getLong("id"),
                            rs.getString("name"),
                            rs.getBigDecimal("weight_percent"),
                            rs.getInt("drop_lowest")))
                    .list();

            List<AssignmentEntry> publishedAssignments = jdbc.sql("""
                            SELECT a.id AS assignment_id, a.category_id, ac.name AS category_name, a.title,
                                   a.due_date, a.points_possible, a.counts_in_grade, a.extra_credit,
                                   gs.raw_score, gs.status_code
                            FROM dbo.assignments AS a
                            LEFT JOIN dbo.assignment_categories AS ac ON ac.id = a.category_id
                            LEFT JOIN dbo.gradebook_scores AS gs
                              ON gs.assignment_id = a.id AND gs.student_id = ?
                            WHERE a.section_id = ?
                              AND a.grading_period_id = ?
                              AND a.published = 1
                              AND a.active = 1
                            ORDER BY a.sort_order, a.due_date, a.id
                            """)
                    .params(studentId, sec.sectionId(), period.id())
                    .query((rs, n) -> {
                        long catRaw = rs.getLong("category_id");
                        Long catId = rs.wasNull() ? null : catRaw;
                        java.sql.Date due = rs.getDate("due_date");
                        return new AssignmentEntry(
                                rs.getLong("assignment_id"),
                                catId,
                                rs.getString("category_name"),
                                rs.getString("title"),
                                due == null ? null : due.toLocalDate(),
                                rs.getBigDecimal("points_possible"),
                                rs.getBoolean("counts_in_grade"),
                                rs.getBoolean("extra_credit"),
                                rs.getBigDecimal("raw_score"),
                                rs.getString("status_code"));
                    })
                    .list();

            boolean hasScored = publishedAssignments.stream()
                    .anyMatch(a -> a.actualScore() != null
                            || "missing".equalsIgnoreCase(a.statusCode()));
            if (!hasScored) {
                continue;
            }
            GradingScale scale = loadScaleForSchool(jdbc, sec.schoolId());
            ProjectionResult projection = whatIfCalculator.project(categories, publishedAssignments, Map.of(), scale);
            snapshots.add(new CourseGradeSnapshot(
                    sec.sectionId(),
                    sec.courseCode(),
                    sec.courseTitle(),
                    projection.current().percentage(),
                    projection.current().letterGrade(),
                    period.name()));
        }

        return List.copyOf(snapshots);
    }

    private static GradingScale loadScaleForSchool(JdbcClient jdbc, long schoolId) {
        Optional<String> rulesJson = jdbc.sql("""
                        SELECT TOP (1) rules_json
                        FROM dbo.grading_scales
                        WHERE is_default = 1 AND (school_id = ? OR school_id IS NULL)
                        ORDER BY CASE WHEN school_id = ? THEN 0 ELSE 1 END, id
                        """)
                .params(schoolId, schoolId)
                .query(String.class)
                .optional();
        return rulesJson.map(GradingScale::fromRulesJson).orElseGet(GradingScale::michiganDefault);
    }

    private static WeeklyAttendanceRollup loadWeeklyAttendance(
            JdbcClient jdbc, long studentId, LocalDate weekStart, LocalDate weekEnd) {
        List<String> statuses = jdbc.sql("""
                        SELECT daily_status
                        FROM dbo.daily_attendances
                        WHERE student_id = ?
                          AND attendance_date BETWEEN ? AND ?
                          AND daily_status COLLATE DATABASE_DEFAULT <> N'not_in_session'
                        ORDER BY attendance_date ASC
                        """)
                .params(studentId, java.sql.Date.valueOf(weekStart), java.sql.Date.valueOf(weekEnd))
                .query(String.class)
                .list();

        int present = 0;
        int tardy = 0;
        int halfDay = 0;
        int excused = 0;
        int unexcused = 0;
        for (String status : statuses) {
            if (status == null) {
                continue;
            }
            switch (status.trim().toLowerCase(Locale.ROOT)) {
                case "present" -> present++;
                case "tardy" -> tardy++;
                case "half_day_present" -> halfDay++;
                case "absent_excused" -> excused++;
                case "absent_unexcused" -> unexcused++;
                default -> { /* ignore */ }
            }
        }
        return new WeeklyAttendanceRollup(weekStart, weekEnd, statuses.size(), present, tardy, halfDay, excused, unexcused);
    }

    /**
     * Loads strictly stigma-free student fee balance ({@code V028}) and cafeteria balance ({@code V026}).
     * Never queries meal eligibility, free/reduced status, or waiver flags.
     */
    private static StigmaFreeBalanceSummary loadStigmaFreeBalances(JdbcClient jdbc, long studentId) {
        BigDecimal feeBalance = jdbc.sql("""
                        SELECT current_balance
                        FROM dbo.fee_student_accounts
                        WHERE student_id = ?
                        """)
                .param(studentId)
                .query(BigDecimal.class)
                .optional()
                .orElse(BigDecimal.ZERO);

        BigDecimal cafeteriaBalance = jdbc.sql("""
                        SELECT TOP (1) balance_dollars
                        FROM dbo.cafeteria_accounts
                        WHERE student_id = ?
                          AND account_type COLLATE DATABASE_DEFAULT = N'student'
                          AND status COLLATE DATABASE_DEFAULT = N'active'
                        ORDER BY id DESC
                        """)
                .param(studentId)
                .query(BigDecimal.class)
                .optional()
                .orElse(BigDecimal.ZERO);

        BigDecimal normalizedFee = feeBalance.setScale(2, RoundingMode.HALF_UP);
        BigDecimal normalizedCafeteria = cafeteriaBalance.setScale(2, RoundingMode.HALF_UP);
        boolean hasFeeDue = normalizedFee.compareTo(BigDecimal.ZERO) > 0;
        boolean lowOrNegCafeteria = normalizedCafeteria.compareTo(LOW_CAFETERIA_THRESHOLD) < 0;
        return new StigmaFreeBalanceSummary(normalizedFee, normalizedCafeteria, hasFeeDue, lowOrNegCafeteria);
    }

    private static final String DIGEST_RUN_SELECT = """
            r.id, r.week_ending_date, r.school_id, sc.name AS school_name,
            r.student_id, r.guardian_id, r.language_code, r.channel,
            r.recipient_hash_sha256, r.status, r.summary_counts_json,
            r.provider_message_id, r.created_at
            FROM dbo.family_digest_runs AS r
            JOIN dbo.schools AS sc ON sc.id = r.school_id""";

    private static Optional<DigestRunRecord> findDigestRun(
            JdbcClient jdbc, LocalDate weekEndingDate, long studentId, long guardianId, DigestRunChannel channel) {
        return jdbc.sql("SELECT " + DIGEST_RUN_SELECT
                        + " WHERE r.week_ending_date = ?"
                        + " AND r.student_id = ?"
                        + " AND r.guardian_id = ?"
                        + " AND r.channel COLLATE DATABASE_DEFAULT = ?")
                .params(java.sql.Date.valueOf(weekEndingDate), studentId, guardianId, channel.dbValue())
                .query((rs, n) -> mapDigestRunRow(rs))
                .optional();
    }

    private static Optional<DigestRunRecord> findDigestRunById(JdbcClient jdbc, long id) {
        return jdbc.sql("SELECT " + DIGEST_RUN_SELECT + " WHERE r.id = ?")
                .param(id)
                .query((rs, n) -> mapDigestRunRow(rs))
                .optional();
    }

    private static DigestRunRecord mapDigestRunRow(ResultSet rs) throws SQLException {
        java.sql.Date weekDate = rs.getDate("week_ending_date");
        Timestamp createdTs = rs.getTimestamp("created_at");
        return new DigestRunRecord(
                rs.getLong("id"),
                weekDate == null ? null : weekDate.toLocalDate(),
                rs.getLong("school_id"),
                rs.getString("school_name"),
                rs.getLong("student_id"),
                rs.getLong("guardian_id"),
                MessagingLanguage.fromCodeOrDefault(rs.getString("language_code")),
                DigestRunChannel.fromDb(rs.getString("channel")),
                rs.getString("recipient_hash_sha256"),
                DigestRunStatus.fromDb(rs.getString("status")),
                parseSummaryCountsJson(rs.getString("summary_counts_json")),
                rs.getString("provider_message_id"),
                createdTs == null ? null : createdTs.toLocalDateTime().toInstant(ZoneOffset.UTC));
    }

    static String writeSummaryCountsJson(DigestSummaryCounts counts) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("missing_count", counts.missingCount());
        map.put("absences_count", counts.absencesCount());
        map.put("has_balance_due", counts.hasBalanceDue());
        return JSON.writeValueAsString(map);
    }

    static DigestSummaryCounts parseSummaryCountsJson(String json) {
        if (json == null || json.isBlank()) {
            return new DigestSummaryCounts(0, 0, false);
        }
        try {
            Map<String, Object> map = JSON.readValue(json, MAP_TYPE);
            int missing = toInt(map.get("missing_count"));
            int absences = toInt(map.get("absences_count"));
            boolean due = Boolean.TRUE.equals(map.get("has_balance_due"))
                    || "true".equalsIgnoreCase(String.valueOf(map.get("has_balance_due")));
            return new DigestSummaryCounts(missing, absences, due);
        } catch (RuntimeException malformed) {
            return new DigestSummaryCounts(0, 0, false);
        }
    }

    private static int toInt(Object val) {
        if (val instanceof Number n) {
            return n.intValue();
        }
        if (val == null) {
            return 0;
        }
        try {
            return Integer.parseInt(val.toString().trim());
        } catch (NumberFormatException ignored) {
            return 0;
        }
    }
}
