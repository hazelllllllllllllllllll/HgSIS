package org.hydrogen.domain.sped;

import java.math.BigDecimal;
import java.math.RoundingMode;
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
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import javax.sql.DataSource;
import org.hydrogen.db.audit.ActorContextConnection;
import org.hydrogen.db.lock.AppLockService;
import org.hydrogen.domain.sped.SpecialProgramsModels.SpedDistrictSettings;
import org.hydrogen.domain.sped.SpecialProgramsPhase3Models.AdvanceFlepMonitoringCommand;
import org.hydrogen.domain.sped.SpecialProgramsPhase3Models.CreateProgramEnrollmentCommand;
import org.hydrogen.domain.sped.SpecialProgramsPhase3Models.ElDashboardSummary;
import org.hydrogen.domain.sped.SpecialProgramsPhase3Models.ProgramEnrollmentDashboard;
import org.hydrogen.domain.sped.SpecialProgramsPhase3Models.RecordWidaScoresCommand;
import org.hydrogen.domain.sped.SpecialProgramsPhase3Models.StudentElProfile;
import org.hydrogen.domain.sped.SpecialProgramsPhase3Models.StudentProgramEnrollment;
import org.hydrogen.domain.sped.SpecialProgramsPhase3Models.TitleIiiNoticeView;
import org.hydrogen.domain.sped.SpecialProgramsPhase3Models.UpdateProgramEnrollmentCommand;
import org.hydrogen.domain.sped.SpecialProgramsPhase3Models.UpsertElProfileCommand;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.json.JsonMapper;

/**
 * Phase 3 domain service for non-confidential multi-program tracking:
 * <ul>
 *   <li>English Learners ({@code dbo.student_el_profiles}, gated by {@code special_programs.el_manage}):
 *       Home Language Survey, WIDA Screener &amp; WIDA ACCESS exact {@link BigDecimal} scores,
 *       4-year FLEP monitoring progression, and multilingual Title III parent notices
 *       ({@code en}/{@code es}/{@code ar} RTL/{@code bn});</li>
 *   <li>Special Program Enrollments ({@code dbo.student_program_enrollments}, gated by
 *       {@code special_programs.gifted_title_i} or {@code special_programs.el_manage}):
 *       Gifted &amp; Talented ALP, Title I Targeted/Schoolwide, Section 31a At-Risk, and Migrant Education.</li>
 * </ul>
 *
 * <p>NEVER touches Tier-3A clinical notes or Tier-3B sealed McKinney-Vento / Foster Care records.
 */
public class SpecialProgramsMultiService {

    public static final String PERM_EL_MANAGE = "special_programs.el_manage";
    public static final String PERM_GIFTED_TITLE_I = "special_programs.gifted_title_i";

    public static final Set<String> VALID_EL_STATUSES = Set.of(
            "initial_screening", "active_el", "flep_monitoring", "exited_monitored", "never_el");

    public static final Set<String> VALID_PROGRAM_CODES = Set.of(
            "gifted_alp", "title_i_targeted", "title_i_schoolwide", "migrant_ed", "section_31a");

    public static final Set<String> VALID_ENROLLMENT_STATUSES = Set.of("active", "monitoring", "exited");

    public static final Set<String> VALID_NOTICE_LANGUAGES = Set.of("en", "es", "ar", "bn");

    public static final Set<String> VALID_WIDA_ASSESSMENT_KINDS = Set.of(
            "wida_screener", "wida_access", "wida_alt_access");

    public static final Set<String> VALID_FLEP_ACADEMIC_STATUSES = Set.of(
            "on_track", "needs_support", "re_identified");

    public static final BigDecimal MICHIGAN_WIDA_ACCESS_EXIT_THRESHOLD = new BigDecimal("4.80");
    public static final BigDecimal MICHIGAN_WIDA_ALT_ACCESS_EXIT_THRESHOLD = new BigDecimal("5.00");

    private static final BigDecimal WIDA_MIN = new BigDecimal("1.00");
    private static final BigDecimal WIDA_MAX = new BigDecimal("6.00");
    private static final int LOCK_TIMEOUT_SECONDS = 10;
    private static final JsonMapper JSON = JsonMapper.builder().build();

    /** Longitudinal WIDA assessment entry stored in {@code dbo.student_el_wida_history} ({@code V069}). */
    public record WidaHistoryEntry(
            long id,
            long studentId,
            String assessmentKind,
            LocalDate administeredOn,
            BigDecimal compositeScore,
            BigDecimal listeningScore,
            BigDecimal speakingScore,
            BigDecimal readingScore,
            BigDecimal writingScore,
            Instant createdAt) {}

    /** Command to append a WIDA Screener, WIDA ACCESS, or WIDA Alt ACCESS score row. */
    public record RecordWidaAssessmentCommand(
            String assessmentKind,
            LocalDate administeredOn,
            BigDecimal compositeScore,
            BigDecimal listeningScore,
            BigDecimal speakingScore,
            BigDecimal readingScore,
            BigDecimal writingScore,
            LocalDate titleIiiNoticeDate) {}

    /** Annual FLEP M1–M4 academic monitoring review stored in {@code dbo.el_flep_monitoring_reviews}. */
    public record FlepMonitoringReview(
            long id,
            long studentId,
            int monitoringYear,
            LocalDate reviewedOn,
            String academicStatus,
            Long reviewerUserId,
            String reviewerName,
            String notes,
            Instant createdAt) {}

    /** Command to record or update a FLEP M1–M4 academic monitoring review. */
    public record RecordFlepReviewCommand(
            int monitoringYear,
            LocalDate reviewedOn,
            String academicStatus,
            String notes) {}

    /** Statutory 30-day (start-of-year) / 14-day (mid-year) EL screening &amp; parent-notice compliance alert. */
    public record ElComplianceAlert(
            long profileId,
            long studentId,
            String studentDisplayName,
            long schoolId,
            String schoolName,
            String elStatus,
            LocalDate screeningDueOn,
            LocalDate parentNoticeDueOn,
            LocalDate parentNoticeSentOn,
            boolean screeningOverdue,
            boolean parentNoticeOverdue) {}

    /**
     * Minimal read-only English Learner summary authorized by {@link SpedAccessTier#FULL_PLAN} so
     * {@code case_manager} and {@code sped_director} users can evaluate IDEA Special Factor #2
     * (Limited English Proficiency) in the IEP Studio without requiring {@code special_programs.el_manage}.
     */
    public record ReadOnlyElSummary(
            boolean identifiedEl,
            String elStatus,
            String homeLanguage,
            String latestCompositeProficiency,
            LocalDate latestAssessmentDate) {}

    /**
     * Computes federal Title III / Michigan MDE screening and parent-notice statutory deadline:
     * 30 calendar days for start-of-year enrollment (within 30 days of {@code schoolYearStartDate})
     * or 14 calendar days (2 weeks) for mid-year enrollment ({@code 20 U.S.C. 6312(e)(3)}).
     */
    public static LocalDate computeStatutoryDueDate(LocalDate entryDate, LocalDate schoolYearStartDate) {
        LocalDate effectiveEntry = entryDate != null ? entryDate : LocalDate.now();
        boolean startOfYear = schoolYearStartDate == null || !effectiveEntry.isAfter(schoolYearStartDate.plusDays(30));
        return effectiveEntry.plusDays(startOfYear ? 30 : 14);
    }

    private final SpedDistrictSettingsService settingsService;
    private final AppLockService appLockService;
    private final SpedAccessService spedAccessService;

    public SpecialProgramsMultiService(
            SpedDistrictSettingsService settingsService, AppLockService appLockService) {
        this(settingsService, appLockService, new SpedAccessService());
    }

    public SpecialProgramsMultiService(
            SpedDistrictSettingsService settingsService,
            AppLockService appLockService,
            SpedAccessService spedAccessService) {
        this.settingsService = Objects.requireNonNull(settingsService, "settingsService");
        this.appLockService = appLockService;
        this.spedAccessService = Objects.requireNonNull(spedAccessService, "spedAccessService");
    }

    private record SchoolScope(boolean districtWide, Set<Long> schoolIds) {
        static final SchoolScope NONE = new SchoolScope(false, Set.of());

        boolean hasAccess() {
            return districtWide || !schoolIds.isEmpty();
        }

        boolean coversSchool(long schoolId) {
            return districtWide || schoolIds.contains(schoolId);
        }
    }

    private record NormalizedElStatus(String elStatus, Integer flepMonitoringYear, boolean parentWaived) {}

    // ---- 1. English Learners (EL / WIDA ACCESS / 4-Year FLEP / Title III Notice) -----------------------

    /** Creates or updates a student's English Learner profile ({@code dbo.student_el_profiles}). */
    public StudentElProfile upsertElProfile(DataSource ds, long actorUserId, UpsertElProfileCommand cmd) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(cmd, "cmd");
        if (cmd.studentId() <= 0) {
            throw new SpedValidationException("student_id must be positive");
        }
        JdbcClient jdbc = JdbcClient.create(ds);
        long schoolId = cmd.schoolId() != null && cmd.schoolId() > 0
                ? cmd.schoolId()
                : resolveStudentSchoolId(jdbc, cmd.studentId());
        requireElAccessAtSchool(ds, actorUserId, schoolId);

        String homeLang = requireTrimmed(cmd.homeLanguageCode(), "home_language_code", 16).toLowerCase(Locale.ROOT);
        String primaryLang = requireTrimmed(cmd.primaryLanguageCode(), "primary_language_code", 16).toLowerCase(Locale.ROOT);
        NormalizedElStatus normalized = normalizeElStatus(
                cmd.elStatus(), cmd.flepMonitoringYear(), cmd.parentWaivedElServices());

        Integer flepYear = normalized.flepMonitoringYear();
        LocalDate flepEndsOn = cmd.flepMonitoringEndsOn();
        int flepYearsConfig = settingsService.compliancePack().statutoryClocks().flepMonitoringYears();
        if ("flep_monitoring".equals(normalized.elStatus())) {
            if (flepYear == null) {
                flepYear = 1;
            }
            if (flepEndsOn == null && cmd.exitDate() != null) {
                flepEndsOn = cmd.exitDate().plusYears(flepYearsConfig);
            }
        } else {
            flepYear = null;
        }
        validateFlepYear(flepYear);

        if (cmd.entryDate() != null && cmd.exitDate() != null && cmd.exitDate().isBefore(cmd.entryDate())) {
            throw new SpedValidationException("exit_date cannot precede entry_date");
        }
        if (cmd.latestWidaYear() != null && (cmd.latestWidaYear() < 2000 || cmd.latestWidaYear() > 2100)) {
            throw new SpedValidationException("latest_wida_year must be between 2000 and 2100");
        }
        BigDecimal composite = validateWidaScore(cmd.widaCompositeScore(), "wida_composite_score");
        BigDecimal listening = validateWidaScore(cmd.widaListeningScore(), "wida_listening_score");
        BigDecimal speaking = validateWidaScore(cmd.widaSpeakingScore(), "wida_speaking_score");
        BigDecimal reading = validateWidaScore(cmd.widaReadingScore(), "wida_reading_score");
        BigDecimal writing = validateWidaScore(cmd.widaWritingScore(), "wida_writing_score");
        String titleIiiCode = cleanMax(cmd.titleIiiProgramCode(), 32);

        if (cmd.linkedElPlanId() != null) {
            verifySupportPlanForStudent(jdbc, cmd.linkedElPlanId(), cmd.studentId());
        }

        final Integer finalFlepYear = flepYear;
        final LocalDate finalFlepEndsOn = flepEndsOn;
        String lockKey = "sped:el:student:" + cmd.studentId();
        long profileId = inAuditedTx(ds, actorUserId, lockKey, conn -> {
            Long existingId = null;
            try (PreparedStatement check = conn.prepareStatement("""
                    SELECT id FROM dbo.student_el_profiles WITH (UPDLOCK, HOLDLOCK)
                    WHERE student_id = ?
                    """)) {
                check.setLong(1, cmd.studentId());
                try (ResultSet rs = check.executeQuery()) {
                    if (rs.next()) {
                        existingId = rs.getLong(1);
                    }
                }
            }

            if (existingId == null) {
                try (PreparedStatement ins = conn.prepareStatement("""
                        INSERT INTO dbo.student_el_profiles (
                            student_id, school_id, home_language_code, primary_language_code,
                            hls_completed_on, el_status, entry_date, exit_date,
                            flep_monitoring_year, flep_monitoring_ends_on,
                            latest_wida_year, wida_composite_score, wida_listening_score,
                            wida_speaking_score, wida_reading_score, wida_writing_score,
                            title_iii_program_code, parent_waived_el_services,
                            last_title_iii_notice_on, linked_el_plan_id
                        )
                        VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                        """, Statement.RETURN_GENERATED_KEYS)) {
                    ins.setLong(1, cmd.studentId());
                    ins.setLong(2, schoolId);
                    ins.setString(3, homeLang);
                    ins.setString(4, primaryLang);
                    setNullableDate(ins, 5, cmd.hlsCompletedOn());
                    ins.setString(6, normalized.elStatus());
                    setNullableDate(ins, 7, cmd.entryDate());
                    setNullableDate(ins, 8, cmd.exitDate());
                    setNullableTinyInt(ins, 9, finalFlepYear);
                    setNullableDate(ins, 10, finalFlepEndsOn);
                    setNullableSmallInt(ins, 11, cmd.latestWidaYear());
                    setNullableDecimal(ins, 12, composite);
                    setNullableDecimal(ins, 13, listening);
                    setNullableDecimal(ins, 14, speaking);
                    setNullableDecimal(ins, 15, reading);
                    setNullableDecimal(ins, 16, writing);
                    setNullableString(ins, 17, titleIiiCode);
                    ins.setBoolean(18, normalized.parentWaived());
                    setNullableDate(ins, 19, cmd.lastTitleIiiNoticeOn());
                    setNullableLong(ins, 20, cmd.linkedElPlanId());
                    ins.executeUpdate();
                    try (ResultSet keys = ins.getGeneratedKeys()) {
                        if (!keys.next()) {
                            throw new IllegalStateException("Insert into student_el_profiles returned no key");
                        }
                        return keys.getLong(1);
                    }
                }
            } else {
                try (PreparedStatement upd = conn.prepareStatement("""
                        UPDATE dbo.student_el_profiles
                        SET school_id = ?,
                            home_language_code = ?,
                            primary_language_code = ?,
                            hls_completed_on = ?,
                            el_status = ?,
                            entry_date = ?,
                            exit_date = ?,
                            flep_monitoring_year = ?,
                            flep_monitoring_ends_on = ?,
                            latest_wida_year = ?,
                            wida_composite_score = ?,
                            wida_listening_score = ?,
                            wida_speaking_score = ?,
                            wida_reading_score = ?,
                            wida_writing_score = ?,
                            title_iii_program_code = ?,
                            parent_waived_el_services = ?,
                            last_title_iii_notice_on = ?,
                            linked_el_plan_id = ?,
                            updated_at = SYSUTCDATETIME()
                        WHERE id = ?
                        """)) {
                    upd.setLong(1, schoolId);
                    upd.setString(2, homeLang);
                    upd.setString(3, primaryLang);
                    setNullableDate(upd, 4, cmd.hlsCompletedOn());
                    upd.setString(5, normalized.elStatus());
                    setNullableDate(upd, 6, cmd.entryDate());
                    setNullableDate(upd, 7, cmd.exitDate());
                    setNullableTinyInt(upd, 8, finalFlepYear);
                    setNullableDate(upd, 9, finalFlepEndsOn);
                    setNullableSmallInt(upd, 10, cmd.latestWidaYear());
                    setNullableDecimal(upd, 11, composite);
                    setNullableDecimal(upd, 12, listening);
                    setNullableDecimal(upd, 13, speaking);
                    setNullableDecimal(upd, 14, reading);
                    setNullableDecimal(upd, 15, writing);
                    setNullableString(upd, 16, titleIiiCode);
                    upd.setBoolean(17, normalized.parentWaived());
                    setNullableDate(upd, 18, cmd.lastTitleIiiNoticeOn());
                    setNullableLong(upd, 19, cmd.linkedElPlanId());
                    upd.setLong(20, existingId);
                    upd.executeUpdate();
                    return existingId;
                }
            }
        });

        return loadElProfileById(JdbcClient.create(ds), profileId)
                .orElseThrow(() -> new SpedNotFoundException("EL profile " + profileId + " not found"));
    }

    /**
     * Records WIDA ACCESS exact {@link BigDecimal} composite and domain scores, appending to
     * longitudinal {@code dbo.student_el_wida_history} while updating the profile's latest snapshot.
     */
    public StudentElProfile recordWidaScores(
            DataSource ds, long actorUserId, long studentId, RecordWidaScoresCommand cmd) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(cmd, "cmd");
        if (cmd.widaYear() < 2000 || cmd.widaYear() > 2100) {
            throw new SpedValidationException("wida_year must be between 2000 and 2100");
        }
        LocalDate administeredOn = LocalDate.of(cmd.widaYear(), 3, 1);
        recordWidaAssessment(
                ds,
                actorUserId,
                studentId,
                new RecordWidaAssessmentCommand(
                        "wida_access",
                        administeredOn,
                        cmd.compositeScore(),
                        cmd.listeningScore(),
                        cmd.speakingScore(),
                        cmd.readingScore(),
                        cmd.writingScore(),
                        cmd.titleIiiNoticeDate()));
        return loadElProfileByStudent(JdbcClient.create(ds), studentId)
                .orElseThrow(() -> new SpedNotFoundException("EL profile for student " + studentId + " not found"));
    }

    /**
     * Appends a longitudinal WIDA score row ({@code wida_screener}, {@code wida_access}, or
     * {@code wida_alt_access}) into {@code dbo.student_el_wida_history} without overwriting prior years,
     * updates {@code dbo.student_el_profiles}' latest WIDA snapshot, and transitions
     * {@code initial_screening} students scoring below 4.80 on {@code wida_screener} to {@code active_el}.
     */
    public WidaHistoryEntry recordWidaAssessment(
            DataSource ds, long actorUserId, long studentId, RecordWidaAssessmentCommand cmd) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(cmd, "cmd");
        String kind = normalizeEnum(cmd.assessmentKind(), VALID_WIDA_ASSESSMENT_KINDS, "assessment_kind");
        LocalDate administeredOn = cmd.administeredOn() != null ? cmd.administeredOn() : LocalDate.now();
        if (administeredOn.getYear() < 2000 || administeredOn.getYear() > 2100) {
            throw new SpedValidationException("administered_on year must be between 2000 and 2100");
        }
        BigDecimal composite = validateWidaScore(cmd.compositeScore(), "wida_composite_score");
        BigDecimal listening = validateWidaScore(cmd.listeningScore(), "wida_listening_score");
        BigDecimal speaking = validateWidaScore(cmd.speakingScore(), "wida_speaking_score");
        BigDecimal reading = validateWidaScore(cmd.readingScore(), "wida_reading_score");
        BigDecimal writing = validateWidaScore(cmd.writingScore(), "wida_writing_score");
        if (composite == null) {
            throw new SpedValidationException("wida_composite_score is required");
        }

        JdbcClient jdbc = JdbcClient.create(ds);
        StudentElProfile existing = loadElProfileByStudent(jdbc, studentId)
                .orElseThrow(() -> new SpedNotFoundException("EL profile for student " + studentId + " not found"));
        requireElAccessAtSchool(ds, actorUserId, existing.schoolId());

        String nextStatus = existing.elStatus();
        LocalDate nextEntryDate = existing.entryDate();
        if ("wida_screener".equals(kind) && "initial_screening".equalsIgnoreCase(existing.elStatus())) {
            if (composite.compareTo(MICHIGAN_WIDA_ACCESS_EXIT_THRESHOLD) < 0) {
                nextStatus = "active_el";
                if (nextEntryDate == null) {
                    nextEntryDate = administeredOn;
                }
            } else {
                nextStatus = "never_el";
            }
        }

        final String finalStatus = nextStatus;
        final LocalDate finalEntryDate = nextEntryDate;
        String lockKey = "sped:el:student:" + studentId;
        long historyId = inAuditedTx(ds, actorUserId, lockKey, conn -> {
            long insertedId;
            try (PreparedStatement ins = conn.prepareStatement("""
                    INSERT INTO dbo.student_el_wida_history (
                        student_id, assessment_kind, administered_on,
                        composite_score, listening_score, speaking_score, reading_score, writing_score
                    )
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                    """, Statement.RETURN_GENERATED_KEYS)) {
                ins.setLong(1, studentId);
                ins.setString(2, kind);
                ins.setDate(3, Date.valueOf(administeredOn));
                ins.setBigDecimal(4, composite);
                setNullableDecimal(ins, 5, listening);
                setNullableDecimal(ins, 6, speaking);
                setNullableDecimal(ins, 7, reading);
                setNullableDecimal(ins, 8, writing);
                ins.executeUpdate();
                try (ResultSet keys = ins.getGeneratedKeys()) {
                    if (!keys.next()) {
                        throw new IllegalStateException("Insert into student_el_wida_history returned no key");
                    }
                    insertedId = keys.getLong(1);
                }
            }

            try (PreparedStatement ps = conn.prepareStatement("""
                    UPDATE dbo.student_el_profiles
                    SET el_status = ?,
                        entry_date = COALESCE(?, entry_date),
                        latest_wida_year = ?,
                        wida_composite_score = ?,
                        wida_listening_score = ?,
                        wida_speaking_score = ?,
                        wida_reading_score = ?,
                        wida_writing_score = ?,
                        last_title_iii_notice_on = COALESCE(?, last_title_iii_notice_on),
                        parent_notice_sent_on = COALESCE(?, parent_notice_sent_on),
                        updated_at = SYSUTCDATETIME()
                    WHERE id = ?
                    """)) {
                ps.setString(1, finalStatus);
                setNullableDate(ps, 2, finalEntryDate);
                ps.setShort(3, (short) administeredOn.getYear());
                ps.setBigDecimal(4, composite);
                setNullableDecimal(ps, 5, listening);
                setNullableDecimal(ps, 6, speaking);
                setNullableDecimal(ps, 7, reading);
                setNullableDecimal(ps, 8, writing);
                setNullableDate(ps, 9, cmd.titleIiiNoticeDate());
                setNullableDate(ps, 10, cmd.titleIiiNoticeDate());
                ps.setLong(11, existing.id());
                ps.executeUpdate();
            }
            return insertedId;
        });

        return loadWidaHistoryById(JdbcClient.create(ds), historyId)
                .orElseThrow(() -> new SpedNotFoundException("WIDA history row " + historyId + " not found"));
    }

    /** Returns longitudinal WIDA Screener / ACCESS / Alt ACCESS history for a student (newest first). */
    public List<WidaHistoryEntry> listWidaHistory(DataSource ds, long actorUserId, long studentId) {
        Objects.requireNonNull(ds, "ds");
        JdbcClient jdbc = JdbcClient.create(ds);
        long schoolId = resolveStudentSchoolId(jdbc, studentId);
        requireElAccessAtSchool(ds, actorUserId, schoolId);
        return jdbc.sql("""
                        SELECT id, student_id, assessment_kind, administered_on,
                               composite_score, listening_score, speaking_score, reading_score, writing_score, created_at
                        FROM dbo.student_el_wida_history
                        WHERE student_id = ?
                        ORDER BY administered_on DESC, id DESC
                        """)
                .param(studentId)
                .query((rs, n) -> mapWidaHistory(rs))
                .list();
    }

    /**
     * Advances a student through the 4-year FLEP monitoring lifecycle
     * ({@code active_el -> flep_monitoring Year 1 -> Year 2 -> Year 3 -> Year 4 -> exited_monitored}),
     * enforcing Michigan's statutory WIDA ACCESS ({@code >= 4.80}) or WIDA Alt ACCESS ({@code >= 5.00})
     * exit gate before transitioning out of {@code active_el} ({@code P1-26}).
     */
    public StudentElProfile advanceFlepMonitoring(
            DataSource ds, long actorUserId, long studentId, AdvanceFlepMonitoringCommand cmd) {
        Objects.requireNonNull(ds, "ds");
        AdvanceFlepMonitoringCommand effectiveCmd =
                cmd != null ? cmd : new AdvanceFlepMonitoringCommand(null, null, null);

        JdbcClient jdbc = JdbcClient.create(ds);
        StudentElProfile existing = loadElProfileByStudent(jdbc, studentId)
                .orElseThrow(() -> new SpedNotFoundException("EL profile for student " + studentId + " not found"));
        requireElAccessAtSchool(ds, actorUserId, existing.schoolId());

        int maxFlepYears = Math.min(4, Math.max(1,
                settingsService.compliancePack().statutoryClocks().flepMonitoringYears()));

        LocalDate exitDate = effectiveCmd.exitDate() != null
                ? effectiveCmd.exitDate()
                : (existing.exitDate() != null ? existing.exitDate() : LocalDate.now());
        if (existing.entryDate() != null && exitDate.isBefore(existing.entryDate())) {
            throw new SpedValidationException("exit_date cannot precede entry_date");
        }

        String nextStatus;
        Integer nextYear;
        LocalDate endsOn = effectiveCmd.monitoringEndsOn() != null
                ? effectiveCmd.monitoringEndsOn()
                : (existing.flepMonitoringEndsOn() != null
                        ? existing.flepMonitoringEndsOn()
                        : exitDate.plusYears(maxFlepYears));

        if (effectiveCmd.targetMonitoringYear() != null) {
            validateFlepYear(effectiveCmd.targetMonitoringYear());
            nextStatus = "flep_monitoring";
            nextYear = effectiveCmd.targetMonitoringYear();
        } else if (!existing.isFlepMonitoring()) {
            nextStatus = "flep_monitoring";
            nextYear = 1;
        } else {
            int currentYear = existing.flepMonitoringYear() != null ? existing.flepMonitoringYear() : 1;
            if (currentYear < maxFlepYears) {
                nextStatus = "flep_monitoring";
                nextYear = currentYear + 1;
            } else {
                nextStatus = "exited_monitored";
                nextYear = null;
            }
        }

        // P1-26: Enforce Michigan WIDA exit threshold before transitioning active_el/initial_screening -> flep_monitoring.
        if (!existing.isFlepMonitoring() && "flep_monitoring".equals(nextStatus)) {
            enforceMichiganWidaExitGate(jdbc, studentId, existing);
        }

        final String finalStatus = nextStatus;
        final Integer finalYear = nextYear;
        final LocalDate finalExitDate = exitDate;
        final LocalDate finalEndsOn = endsOn;
        String lockKey = "sped:el:student:" + studentId;
        inAuditedTx(ds, actorUserId, lockKey, conn -> {
            try (PreparedStatement ps = conn.prepareStatement("""
                    UPDATE dbo.student_el_profiles
                    SET el_status = ?,
                        exit_date = ?,
                        flep_monitoring_year = ?,
                        flep_monitoring_ends_on = ?,
                        updated_at = SYSUTCDATETIME()
                    WHERE id = ?
                    """)) {
                ps.setString(1, finalStatus);
                ps.setDate(2, Date.valueOf(finalExitDate));
                setNullableTinyInt(ps, 3, finalYear);
                setNullableDate(ps, 4, finalEndsOn);
                ps.setLong(5, existing.id());
                ps.executeUpdate();
            }
            return null;
        });

        return loadElProfileById(JdbcClient.create(ds), existing.id())
                .orElseThrow(() -> new SpedNotFoundException("EL profile " + existing.id() + " not found"));
    }

    /**
     * Records a FLEP Year 1–4 (M1–M4) academic monitoring review ({@code dbo.el_flep_monitoring_reviews}).
     * If {@code academicStatus} is {@code re_identified}, automatically transitions the student back to
     * {@code active_el}.
     */
    public FlepMonitoringReview recordFlepMonitoringReview(
            DataSource ds, long actorUserId, long studentId, RecordFlepReviewCommand cmd) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(cmd, "cmd");
        validateFlepYear(cmd.monitoringYear());
        String academicStatus = normalizeEnum(cmd.academicStatus(), VALID_FLEP_ACADEMIC_STATUSES, "academic_status");
        LocalDate reviewedOn = cmd.reviewedOn() != null ? cmd.reviewedOn() : LocalDate.now();
        String notes = cleanMax(cmd.notes(), 500);

        JdbcClient jdbc = JdbcClient.create(ds);
        StudentElProfile existing = loadElProfileByStudent(jdbc, studentId)
                .orElseThrow(() -> new SpedNotFoundException("EL profile for student " + studentId + " not found"));
        requireElAccessAtSchool(ds, actorUserId, existing.schoolId());

        String lockKey = "sped:el:student:" + studentId;
        long reviewId = inAuditedTx(ds, actorUserId, lockKey, conn -> {
            Long existingReviewId = null;
            try (PreparedStatement find = conn.prepareStatement("""
                    SELECT id FROM dbo.el_flep_monitoring_reviews WITH (UPDLOCK, HOLDLOCK)
                    WHERE student_id = ? AND monitoring_year = ?
                    """)) {
                find.setLong(1, studentId);
                find.setByte(2, (byte) cmd.monitoringYear());
                try (ResultSet rs = find.executeQuery()) {
                    if (rs.next()) {
                        existingReviewId = rs.getLong(1);
                    }
                }
            }

            long resultId;
            if (existingReviewId == null) {
                try (PreparedStatement ins = conn.prepareStatement("""
                        INSERT INTO dbo.el_flep_monitoring_reviews (
                            student_id, monitoring_year, reviewed_on, academic_status, reviewer_user_id, notes
                        )
                        VALUES (?, ?, ?, ?, ?, ?)
                        """, Statement.RETURN_GENERATED_KEYS)) {
                    ins.setLong(1, studentId);
                    ins.setByte(2, (byte) cmd.monitoringYear());
                    ins.setDate(3, Date.valueOf(reviewedOn));
                    ins.setString(4, academicStatus);
                    ins.setLong(5, actorUserId);
                    setNullableString(ins, 6, notes);
                    ins.executeUpdate();
                    try (ResultSet keys = ins.getGeneratedKeys()) {
                        if (!keys.next()) {
                            throw new IllegalStateException("Insert into el_flep_monitoring_reviews returned no key");
                        }
                        resultId = keys.getLong(1);
                    }
                }
            } else {
                try (PreparedStatement upd = conn.prepareStatement("""
                        UPDATE dbo.el_flep_monitoring_reviews
                        SET reviewed_on = ?,
                            academic_status = ?,
                            reviewer_user_id = ?,
                            notes = ?
                        WHERE id = ?
                        """)) {
                    upd.setDate(1, Date.valueOf(reviewedOn));
                    upd.setString(2, academicStatus);
                    upd.setLong(3, actorUserId);
                    setNullableString(upd, 4, notes);
                    upd.setLong(5, existingReviewId);
                    upd.executeUpdate();
                }
                resultId = existingReviewId;
            }

            if ("re_identified".equals(academicStatus)) {
                try (PreparedStatement reid = conn.prepareStatement("""
                        UPDATE dbo.student_el_profiles
                        SET el_status = N'active_el',
                            flep_monitoring_year = NULL,
                            updated_at = SYSUTCDATETIME()
                        WHERE id = ?
                        """)) {
                    reid.setLong(1, existing.id());
                    reid.executeUpdate();
                }
            }
            return resultId;
        });

        return loadFlepReviewById(JdbcClient.create(ds), reviewId)
                .orElseThrow(() -> new SpedNotFoundException("FLEP monitoring review " + reviewId + " not found"));
    }

    /** Lists recorded FLEP M1–M4 academic monitoring reviews for a student. */
    public List<FlepMonitoringReview> listFlepMonitoringReviews(DataSource ds, long actorUserId, long studentId) {
        Objects.requireNonNull(ds, "ds");
        JdbcClient jdbc = JdbcClient.create(ds);
        long schoolId = resolveStudentSchoolId(jdbc, studentId);
        requireElAccessAtSchool(ds, actorUserId, schoolId);
        return jdbc.sql("""
                        SELECT r.id, r.student_id, r.monitoring_year, r.reviewed_on, r.academic_status,
                               r.reviewer_user_id, u.display_name AS reviewer_name, r.notes, r.created_at
                        FROM dbo.el_flep_monitoring_reviews r
                        LEFT JOIN dbo.users u ON u.id = r.reviewer_user_id
                        WHERE r.student_id = ?
                        ORDER BY r.monitoring_year ASC, r.id ASC
                        """)
                .param(studentId)
                .query((rs, n) -> mapFlepReview(rs))
                .list();
    }

    /**
     * Surfaces overdue 30-day (start-of-year) and 14-day (mid-year) WIDA screening and Title III parent
     * notification clocks ({@code 20 U.S.C. 6312(e)(3)}, {@code P0-23}).
     */
    public List<ElComplianceAlert> listOverdueElClocks(
            DataSource ds, long actorUserId, Long schoolIdFilter, LocalDate asOfDate) {
        Objects.requireNonNull(ds, "ds");
        SchoolScope scope = requireElDeskScope(ds, actorUserId);
        LocalDate effectiveAsOf = asOfDate != null ? asOfDate : LocalDate.now();

        StringBuilder sql = new StringBuilder("""
                SELECT el.id, el.student_id, st.first_name, st.last_name,
                       el.school_id, sc.name AS school_name, el.el_status,
                       el.screening_due_on, el.parent_notice_due_on,
                       el.parent_notice_sent_on, el.last_title_iii_notice_on
                FROM dbo.student_el_profiles el
                JOIN dbo.students st ON st.id = el.student_id
                JOIN dbo.schools sc ON sc.id = el.school_id
                WHERE el.el_status IN (N'initial_screening', N'active_el')
                """);
        List<Object> params = new ArrayList<>();
        appendSchoolScopeFilter(sql, params, scope, "el.school_id");
        if (schoolIdFilter != null && schoolIdFilter > 0) {
            if (!scope.coversSchool(schoolIdFilter)) {
                throw new SpedAccessDeniedException(
                        "User " + actorUserId + " lacks EL access to school " + schoolIdFilter);
            }
            sql.append(" AND el.school_id = ?");
            params.add(schoolIdFilter);
        }
        sql.append(" ORDER BY el.screening_due_on ASC, el.parent_notice_due_on ASC, el.id ASC");

        List<ElComplianceAlert> alerts = new ArrayList<>();
        JdbcClient.create(ds)
                .sql(sql.toString())
                .params(params)
                .query((rs, n) -> {
                    String status = rs.getString("el_status");
                    LocalDate screeningDue = localDate(rs.getDate("screening_due_on"));
                    LocalDate noticeDue = localDate(rs.getDate("parent_notice_due_on"));
                    LocalDate noticeSent = localDate(rs.getDate("parent_notice_sent_on"));
                    LocalDate lastNotice = localDate(rs.getDate("last_title_iii_notice_on"));
                    LocalDate effectiveSent = noticeSent != null ? noticeSent : lastNotice;
                    boolean screeningOverdue = "initial_screening".equalsIgnoreCase(status)
                            && screeningDue != null
                            && effectiveAsOf.isAfter(screeningDue);
                    boolean noticeOverdue = noticeDue != null
                            && effectiveSent == null
                            && effectiveAsOf.isAfter(noticeDue);
                    if (screeningOverdue || noticeOverdue) {
                        alerts.add(new ElComplianceAlert(
                                rs.getLong("id"),
                                rs.getLong("student_id"),
                                rs.getString("last_name") + ", " + rs.getString("first_name"),
                                rs.getLong("school_id"),
                                rs.getString("school_name"),
                                status,
                                screeningDue,
                                noticeDue,
                                effectiveSent,
                                screeningOverdue,
                                noticeOverdue));
                    }
                    return null;
                })
                .list();
        return List.copyOf(alerts);
    }

    /** Records the date a Title III parent notification was delivered to the family. */
    public StudentElProfile recordTitleIiiNoticeDelivered(
            DataSource ds, long actorUserId, long studentId, LocalDate noticeDate) {
        Objects.requireNonNull(ds, "ds");
        LocalDate effectiveDate = noticeDate != null ? noticeDate : LocalDate.now();
        JdbcClient jdbc = JdbcClient.create(ds);
        StudentElProfile existing = loadElProfileByStudent(jdbc, studentId)
                .orElseThrow(() -> new SpedNotFoundException("EL profile for student " + studentId + " not found"));
        requireElAccessAtSchool(ds, actorUserId, existing.schoolId());

        String lockKey = "sped:el:student:" + studentId;
        inAuditedTx(ds, actorUserId, lockKey, conn -> {
            try (PreparedStatement ps = conn.prepareStatement("""
                    UPDATE dbo.student_el_profiles
                    SET last_title_iii_notice_on = ?,
                        parent_notice_sent_on = ?,
                        updated_at = SYSUTCDATETIME()
                    WHERE id = ?
                    """)) {
                ps.setDate(1, Date.valueOf(effectiveDate));
                ps.setDate(2, Date.valueOf(effectiveDate));
                ps.setLong(3, existing.id());
                ps.executeUpdate();
            }
            return null;
        });

        return loadElProfileById(JdbcClient.create(ds), existing.id())
                .orElseThrow(() -> new SpedNotFoundException("EL profile " + existing.id() + " not found"));
    }

    /** Returns the student's EL profile if present, strictly enforcing {@code special_programs.el_manage}. */
    public Optional<StudentElProfile> getElProfileForStudent(DataSource ds, long actorUserId, long studentId) {
        Objects.requireNonNull(ds, "ds");
        JdbcClient jdbc = JdbcClient.create(ds);
        long schoolId = resolveStudentSchoolId(jdbc, studentId);
        requireElAccessAtSchool(ds, actorUserId, schoolId);
        return loadElProfileByStudent(jdbc, studentId);
    }

    /**
     * Returns a minimal, strictly read-only English Learner summary (EL status, home language, and latest
     * composite WIDA proficiency score/date only — zero edit rights and zero Title III management) authorized
     * by {@link SpedAccessService} ({@link SpedAccessTier#FULL_PLAN}) so IEP case managers and directors can
     * evaluate IDEA Special Factor #2 without holding {@code special_programs.el_manage}.
     */
    public Optional<ReadOnlyElSummary> getReadOnlyElSummaryForSped(
            DataSource ds, long actorUserId, long studentId) {
        Objects.requireNonNull(ds, "ds");
        if (actorUserId <= 0 || studentId <= 0) {
            throw new SpedAccessDeniedException("Valid actor and student IDs are required");
        }
        SpedAccessDecision decision = spedAccessService.evaluateStudentAccess(ds, actorUserId, studentId);
        if (!decision.tier().atLeast(SpedAccessTier.FULL_PLAN)) {
            throw new SpedAccessDeniedException(
                    "User " + actorUserId + " lacks FULL_PLAN Special Ed access for student " + studentId);
        }
        if (!settingsService.getSettings(ds).elProgramEnabled()) {
            return Optional.empty();
        }

        JdbcClient jdbc = JdbcClient.create(ds);
        record ProfileRow(String elStatus, String homeLanguage, BigDecimal compositeScore) {}
        Optional<ProfileRow> profileOpt = jdbc.sql("""
                        SELECT el.el_status,
                               el.home_language_code,
                               el.wida_composite_score
                        FROM dbo.student_el_profiles el
                        WHERE el.student_id = ?
                        """)
                .param(studentId)
                .query((rs, n) -> new ProfileRow(
                        rs.getString("el_status"),
                        rs.getString("home_language_code"),
                        scale2(rs.getBigDecimal("wida_composite_score"))))
                .optional();
        if (profileOpt.isEmpty()) {
            return Optional.empty();
        }

        record LatestWida(LocalDate administeredOn, BigDecimal compositeScore) {}
        Optional<LatestWida> latestWida = jdbc.sql("""
                        SELECT TOP (1) administered_on, composite_score
                        FROM dbo.student_el_wida_history
                        WHERE student_id = ?
                        ORDER BY administered_on DESC, id DESC
                        """)
                .param(studentId)
                .query((rs, n) -> new LatestWida(
                        localDate(rs.getDate("administered_on")),
                        scale2(rs.getBigDecimal("composite_score"))))
                .optional();

        ProfileRow profile = profileOpt.get();
        String status = profile.elStatus();
        boolean identifiedEl = "active_el".equalsIgnoreCase(status)
                || "initial_screening".equalsIgnoreCase(status);
        BigDecimal effectiveComposite = latestWida
                .map(LatestWida::compositeScore)
                .orElse(profile.compositeScore());
        String compositeText = effectiveComposite == null ? null : effectiveComposite.toPlainString();
        LocalDate assessmentDate = latestWida.map(LatestWida::administeredOn).orElse(null);

        return Optional.of(new ReadOnlyElSummary(
                identifiedEl,
                status,
                profile.homeLanguage(),
                compositeText,
                assessmentDate));
    }

    /** Builds the school/district English Learner dashboard strictly scoped to {@code special_programs.el_manage}. */
    public ElDashboardSummary getElDashboard(
            DataSource ds, long actorUserId, Long schoolIdFilter, String statusFilter) {
        Objects.requireNonNull(ds, "ds");
        SchoolScope scope = requireElDeskScope(ds, actorUserId);

        StringBuilder sql = new StringBuilder(EL_SELECT_SQL + " WHERE 1 = 1");
        List<Object> params = new ArrayList<>();
        appendSchoolScopeFilter(sql, params, scope, "el.school_id");
        if (schoolIdFilter != null && schoolIdFilter > 0) {
            if (!scope.coversSchool(schoolIdFilter)) {
                throw new SpedAccessDeniedException(
                        "User " + actorUserId + " lacks EL access to school " + schoolIdFilter);
            }
            sql.append(" AND el.school_id = ?");
            params.add(schoolIdFilter);
        }
        if (statusFilter != null && !statusFilter.isBlank() && !"all".equalsIgnoreCase(statusFilter.trim())) {
            NormalizedElStatus norm = normalizeElStatus(statusFilter, null, false);
            sql.append(" AND el.el_status = ?");
            params.add(norm.elStatus());
        }
        sql.append(" ORDER BY st.last_name ASC, st.first_name ASC, el.id ASC");

        List<StudentElProfile> profiles = JdbcClient.create(ds)
                .sql(sql.toString())
                .params(params)
                .query((rs, n) -> mapElProfile(rs))
                .list();

        LocalDate noticeThreshold = LocalDate.now().minusDays(365);
        int screening = 0;
        int active = 0;
        int flep = 0;
        int exited = 0;
        int waived = 0;
        int missingNotice = 0;
        for (StudentElProfile p : profiles) {
            switch (p.elStatus()) {
                case "initial_screening" -> screening++;
                case "active_el" -> active++;
                case "flep_monitoring" -> flep++;
                case "exited_monitored" -> exited++;
                default -> {}
            }
            if (p.parentWaivedElServices()) {
                waived++;
            }
            if (p.isActiveEl()
                    && (p.lastTitleIiiNoticeOn() == null || p.lastTitleIiiNoticeOn().isBefore(noticeThreshold))) {
                missingNotice++;
            }
        }
        return new ElDashboardSummary(
                profiles.size(), screening, active, flep, exited, waived, missingNotice, profiles);
    }

    /**
     * Builds a multilingual Title III Parent Notification view supporting {@code en}, {@code es},
     * {@code ar} ({@code rtl = true}), and {@code bn}.
     */
    public TitleIiiNoticeView buildTitleIiiNoticeView(
            DataSource ds, String districtName, long actorUserId, long studentId, String languageCode) {
        Objects.requireNonNull(ds, "ds");
        String lang = (languageCode == null || languageCode.isBlank())
                ? "en"
                : normalizeEnum(languageCode, VALID_NOTICE_LANGUAGES, "language_code");

        JdbcClient jdbc = JdbcClient.create(ds);
        StudentElProfile profile = loadElProfileByStudent(jdbc, studentId)
                .orElseThrow(() -> new SpedNotFoundException("EL profile for student " + studentId + " not found"));
        requireElAccessAtSchool(ds, actorUserId, profile.schoolId());

        String resolvedDistrict = (districtName == null || districtName.isBlank())
                ? jdbc.sql("SELECT TOP (1) name FROM dbo.districts ORDER BY id ASC")
                        .query(String.class)
                        .optional()
                        .orElse("Hydrogen District")
                : districtName.trim();
        String studentFullName = profile.studentFirstName() + " " + profile.studentLastName();
        boolean rtl = "ar".equals(lang);

        String scoreText = profile.widaCompositeScore() != null
                ? profile.widaCompositeScore().toPlainString()
                : "N/A";
        String yearText = profile.latestWidaYear() != null
                ? String.valueOf(profile.latestWidaYear())
                : String.valueOf(LocalDate.now().getYear());
        String programText = profile.titleIiiProgramCode() != null && !profile.titleIiiProgramCode().isBlank()
                ? profile.titleIiiProgramCode()
                : "ESL / ELD Support";

        String heading;
        String greeting;
        String identification;
        String assessment;
        String programDesc;
        String rights;

        switch (lang) {
            case "es" -> {
                heading = "Notificación Anual para Padres — Programa de Estudiantes de Inglés (Título III)";
                greeting = "Estimada familia de " + studentFullName + ":";
                identification = "Según la Encuesta de Idioma del Hogar (idioma: " + profile.homeLanguageCode()
                        + ") y la evaluación estatal de dominio del inglés, el estado actual de su estudiante es: "
                        + profile.elStatusLabel() + ".";
                assessment = "Puntuación compuesta WIDA ACCESS (" + yearText + "): " + scoreText
                        + " (escala 1.00–6.00).";
                programDesc = "Programa de instrucción de idioma inglés asignado: " + programText
                        + ". El programa desarrolla habilidades académicas en comprensión auditiva, expresión oral, lectura y escritura.";
                rights = "Usted tiene derecho a solicitar una reunión con el personal escolar, conocer los criterios de salida "
                        + "del programa y rechazar o retirar a su estudiante de los servicios suplementarios de Título III en cualquier momento.";
            }
            case "ar" -> {
                heading = "إشعار أولياء الأمور السنوي — برنامج متعلمي اللغة الإنجليزية (الباب الثالث Title III)";
                greeting = "عائلة الطالب/الطالبة " + studentFullName + " الكريمة:";
                identification = "بناءً على استبيان لغة المنزل (" + profile.homeLanguageCode()
                        + ") وتقييم إتقان اللغة الإنجليزية، فإن الحالة الحالية للطالب هي: "
                        + profile.elStatusLabel() + ".";
                assessment = "الدرجة المركبة لاختبار WIDA ACCESS (" + yearText + "): " + scoreText
                        + " (من 1.00 إلى 6.00).";
                programDesc = "برنامج دعم اللغة الإنجليزية المخصص: " + programText
                        + ". يهدف البرنامج إلى تطوير مهارات الاستماع والتحدث والقراءة والكتابة الأكاديمية.";
                rights = "يحق لكم طلب اجتماع مع إدارة المدرسة، ومراجعة معايير التخرج من البرنامج، ورفض أو إيقاف خدمات الدعم الإضافية في أي وقت.";
            }
            case "bn" -> {
                heading = "বার্ষিক অভিভাবক বিজ্ঞপ্তি — ইংরেজি ভাষা শিক্ষার্থী কর্মসূচি (Title III)";
                greeting = "প্রিয় " + studentFullName + "-এর অভিভাবক,";
                identification = "গৃহ ভাষা জরিপ (" + profile.homeLanguageCode()
                        + ") এবং ইংরেজি দক্ষতা মূল্যায়নের ভিত্তিতে আপনার শিক্ষার্থীর বর্তমান অবস্থা: "
                        + profile.elStatusLabel() + "।";
                assessment = "WIDA ACCESS সামগ্রিক স্কোর (" + yearText + "): " + scoreText
                        + " (স্কেল 1.00–6.00)।";
                programDesc = "নির্ধারিত ইংরেজি ভাষা সহায়তা কর্মসূচি: " + programText
                        + "। এই কর্মসূচি শোনা, বলা, পড়া এবং লেখার একাডেমিক দক্ষতা বিকাশে সহায়তা করে।";
                rights = "আপনার বিদ্যালয়ের সাথে বৈঠক করার, কর্মসূচি থেকে উত্তীর্ণ হওয়ার মানদণ্ড জানার এবং যেকোনো সময় "
                        + "Title III সহায়তা সেবা প্রত্যাখ্যান বা প্রত্যাহার করার পূর্ণ অধিকার রয়েছে।";
            }
            default -> {
                heading = "Annual Title III Parent Notification — English Learner Program";
                greeting = "Dear Parent or Guardian of " + studentFullName + ",";
                identification = "Based on the Home Language Survey (" + profile.homeLanguageCode()
                        + ") and English language proficiency assessment, your student's current status is: "
                        + profile.elStatusLabel() + ".";
                assessment = "WIDA ACCESS Composite Score (" + yearText + "): " + scoreText
                        + " (1.00–6.00 scale).";
                programDesc = "Assigned English Language Development program: " + programText
                        + ". Instruction supports academic listening, speaking, reading, and writing proficiency.";
                rights = "You have the right to meet with school staff, review reclassification criteria, "
                        + "and decline or withdraw your student from supplemental Title III language services at any time.";
            }
        }

        return new TitleIiiNoticeView(
                profile.id(),
                resolvedDistrict,
                profile.schoolName(),
                profile.studentId(),
                profile.studentSisId(),
                studentFullName,
                profile.gradeLevel(),
                lang,
                rtl,
                heading,
                greeting,
                identification,
                assessment,
                programDesc,
                rights,
                profile.homeLanguageCode(),
                profile.primaryLanguageCode(),
                profile.elStatus(),
                profile.flepMonitoringYear(),
                profile.latestWidaYear(),
                profile.widaCompositeScore(),
                profile.widaListeningScore(),
                profile.widaSpeakingScore(),
                profile.widaReadingScore(),
                profile.widaWritingScore(),
                profile.titleIiiProgramCode(),
                profile.parentWaivedElServices(),
                profile.lastTitleIiiNoticeOn(),
                LocalDate.now());
    }

    // ---- 2. Special Program Enrollments (Gifted ALP, Title I, Section 31a, Migrant Ed) -----------------

    /** Enrolls a student in Gifted ALP, Title I, Section 31a At-Risk, or Migrant Education. */
    public StudentProgramEnrollment enrollStudentInProgram(
            DataSource ds, long actorUserId, CreateProgramEnrollmentCommand cmd) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(cmd, "cmd");
        if (cmd.studentId() <= 0) {
            throw new SpedValidationException("student_id must be positive");
        }
        String programCode = normalizeProgramCode(cmd.programCode());
        String status = (cmd.status() == null || cmd.status().isBlank())
                ? "active"
                : normalizeEnum(cmd.status(), VALID_ENROLLMENT_STATUSES, "status");
        LocalDate identifiedOn = cmd.identifiedOn() != null ? cmd.identifiedOn() : LocalDate.now();
        String areaOrFocus = cleanMax(cmd.areaOrFocus(), 120);
        String summaryJson = validateJsonOrDefault(cmd.summaryJson(), "{}", "summary_json");

        JdbcClient jdbc = JdbcClient.create(ds);
        long schoolId = cmd.schoolId() != null && cmd.schoolId() > 0
                ? cmd.schoolId()
                : resolveStudentSchoolId(jdbc, cmd.studentId());
        long schoolYearId = cmd.schoolYearId() != null && cmd.schoolYearId() > 0
                ? cmd.schoolYearId()
                : settingsService.resolveCurrentSchoolYearId(ds);
        requireProgramAccessAtSchool(ds, actorUserId, schoolId);

        if (cmd.linkedSupportPlanId() != null) {
            verifySupportPlanForStudent(jdbc, cmd.linkedSupportPlanId(), cmd.studentId());
        }

        Long coordinatorId = cmd.coordinatorUserId() != null && cmd.coordinatorUserId() > 0
                ? cmd.coordinatorUserId()
                : actorUserId;
        String lockKey = "sped:program:student:" + cmd.studentId() + ":" + programCode;

        long enrollmentId = inAuditedTx(ds, actorUserId, lockKey, conn -> {
            try (PreparedStatement ps = conn.prepareStatement("""
                    INSERT INTO dbo.student_program_enrollments (
                        student_id, school_id, school_year_id, program_code, status,
                        identified_on, exited_on, area_or_focus, linked_support_plan_id,
                        coordinator_user_id, summary_json
                    )
                    VALUES (?, ?, ?, ?, ?, ?, NULL, ?, ?, ?, ?)
                    """, Statement.RETURN_GENERATED_KEYS)) {
                ps.setLong(1, cmd.studentId());
                ps.setLong(2, schoolId);
                ps.setLong(3, schoolYearId);
                ps.setString(4, programCode);
                ps.setString(5, status);
                ps.setDate(6, Date.valueOf(identifiedOn));
                setNullableString(ps, 7, areaOrFocus);
                setNullableLong(ps, 8, cmd.linkedSupportPlanId());
                setNullableLong(ps, 9, coordinatorId);
                ps.setString(10, summaryJson);
                ps.executeUpdate();
                try (ResultSet keys = ps.getGeneratedKeys()) {
                    if (!keys.next()) {
                        throw new IllegalStateException("Insert into student_program_enrollments returned no key");
                    }
                    return keys.getLong(1);
                }
            }
        });

        return loadProgramEnrollmentById(JdbcClient.create(ds), enrollmentId)
                .orElseThrow(() -> new SpedNotFoundException("Program enrollment " + enrollmentId + " not found"));
    }

    /** Updates an existing special program enrollment (status, focus, exit date, coordinator, summary JSON). */
    public StudentProgramEnrollment updateProgramEnrollment(
            DataSource ds, long actorUserId, long enrollmentId, UpdateProgramEnrollmentCommand cmd) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(cmd, "cmd");

        JdbcClient jdbc = JdbcClient.create(ds);
        StudentProgramEnrollment existing = loadProgramEnrollmentById(jdbc, enrollmentId)
                .orElseThrow(() -> new SpedNotFoundException("Program enrollment " + enrollmentId + " not found"));
        requireProgramAccessAtSchool(ds, actorUserId, existing.schoolId());

        String status = (cmd.status() == null || cmd.status().isBlank())
                ? existing.status()
                : normalizeEnum(cmd.status(), VALID_ENROLLMENT_STATUSES, "status");
        LocalDate exitedOn = cmd.exitedOn() != null ? cmd.exitedOn() : existing.exitedOn();
        if ("exited".equals(status) && exitedOn == null) {
            LocalDate today = LocalDate.now();
            exitedOn = today.isBefore(existing.identifiedOn()) ? existing.identifiedOn() : today;
        }
        if (exitedOn != null && exitedOn.isBefore(existing.identifiedOn())) {
            throw new SpedValidationException("exited_on cannot precede identified_on");
        }
        if ("active".equals(status)) {
            exitedOn = null;
        }

        String areaOrFocus = cmd.areaOrFocus() != null
                ? cleanMax(cmd.areaOrFocus(), 120)
                : existing.areaOrFocus();
        Long linkedPlanId = cmd.linkedSupportPlanId() != null
                ? (cmd.linkedSupportPlanId() <= 0 ? null : cmd.linkedSupportPlanId())
                : existing.linkedSupportPlanId();
        if (linkedPlanId != null) {
            verifySupportPlanForStudent(jdbc, linkedPlanId, existing.studentId());
        }
        Long coordinatorId = cmd.coordinatorUserId() != null
                ? (cmd.coordinatorUserId() <= 0 ? null : cmd.coordinatorUserId())
                : existing.coordinatorUserId();
        String summaryJson = cmd.summaryJson() != null
                ? validateJsonOrDefault(cmd.summaryJson(), "{}", "summary_json")
                : existing.summaryJson();

        final LocalDate finalExitedOn = exitedOn;
        String lockKey = "sped:program:student:" + existing.studentId() + ":" + existing.programCode();
        inAuditedTx(ds, actorUserId, lockKey, conn -> {
            try (PreparedStatement ps = conn.prepareStatement("""
                    UPDATE dbo.student_program_enrollments
                    SET status = ?,
                        exited_on = ?,
                        area_or_focus = ?,
                        linked_support_plan_id = ?,
                        coordinator_user_id = ?,
                        summary_json = ?,
                        updated_at = SYSUTCDATETIME()
                    WHERE id = ?
                    """)) {
                ps.setString(1, status);
                setNullableDate(ps, 2, finalExitedOn);
                setNullableString(ps, 3, areaOrFocus);
                setNullableLong(ps, 4, linkedPlanId);
                setNullableLong(ps, 5, coordinatorId);
                ps.setString(6, summaryJson);
                ps.setLong(7, enrollmentId);
                ps.executeUpdate();
            }
            return null;
        });

        return loadProgramEnrollmentById(JdbcClient.create(ds), enrollmentId)
                .orElseThrow(() -> new SpedNotFoundException("Program enrollment " + enrollmentId + " not found"));
    }

    /** Exits a student from a special program enrollment on {@code exitedOn}. */
    public StudentProgramEnrollment exitProgramEnrollment(
            DataSource ds, long actorUserId, long enrollmentId, LocalDate exitedOn, String updatedSummaryJson) {
        return updateProgramEnrollment(
                ds,
                actorUserId,
                enrollmentId,
                new UpdateProgramEnrollmentCommand(
                        "exited",
                        exitedOn != null ? exitedOn : LocalDate.now(),
                        null,
                        null,
                        null,
                        updatedSummaryJson));
    }

    /** Loads a single special program enrollment enforcing school-scoped program permissions. */
    public StudentProgramEnrollment getProgramEnrollment(DataSource ds, long actorUserId, long enrollmentId) {
        Objects.requireNonNull(ds, "ds");
        StudentProgramEnrollment enrollment = loadProgramEnrollmentById(JdbcClient.create(ds), enrollmentId)
                .orElseThrow(() -> new SpedNotFoundException("Program enrollment " + enrollmentId + " not found"));
        requireProgramAccessAtSchool(ds, actorUserId, enrollment.schoolId());
        return enrollment;
    }

    /** Lists all special program enrollments for one student. */
    public List<StudentProgramEnrollment> listProgramEnrollmentsForStudent(
            DataSource ds, long actorUserId, long studentId) {
        Objects.requireNonNull(ds, "ds");
        JdbcClient jdbc = JdbcClient.create(ds);
        long schoolId = resolveStudentSchoolId(jdbc, studentId);
        requireProgramAccessAtSchool(ds, actorUserId, schoolId);
        return jdbc.sql(PROGRAM_SELECT_SQL
                        + " WHERE pe.student_id = ? ORDER BY CASE pe.status WHEN N'active' THEN 0 WHEN N'monitoring' THEN 1 ELSE 2 END, pe.identified_on DESC, pe.id DESC")
                .param(studentId)
                .query((rs, n) -> mapProgramEnrollment(rs))
                .list();
    }

    /** Builds the school/district special program enrollments dashboard. */
    public ProgramEnrollmentDashboard getProgramDashboard(
            DataSource ds,
            long actorUserId,
            Long schoolYearIdFilter,
            Long schoolIdFilter,
            String programCodeFilter,
            String statusFilter) {
        Objects.requireNonNull(ds, "ds");
        SchoolScope scope = requireProgramDeskScope(ds, actorUserId);

        StringBuilder sql = new StringBuilder(PROGRAM_SELECT_SQL + " WHERE 1 = 1");
        List<Object> params = new ArrayList<>();
        appendSchoolScopeFilter(sql, params, scope, "pe.school_id");
        if (schoolYearIdFilter != null && schoolYearIdFilter > 0) {
            sql.append(" AND pe.school_year_id = ?");
            params.add(schoolYearIdFilter);
        }
        if (schoolIdFilter != null && schoolIdFilter > 0) {
            if (!scope.coversSchool(schoolIdFilter)) {
                throw new SpedAccessDeniedException(
                        "User " + actorUserId + " lacks program access to school " + schoolIdFilter);
            }
            sql.append(" AND pe.school_id = ?");
            params.add(schoolIdFilter);
        }
        if (programCodeFilter != null && !programCodeFilter.isBlank()
                && !"all".equalsIgnoreCase(programCodeFilter.trim())) {
            sql.append(" AND pe.program_code = ?");
            params.add(normalizeProgramCode(programCodeFilter));
        }
        if (statusFilter != null && !statusFilter.isBlank()
                && !"all".equalsIgnoreCase(statusFilter.trim())) {
            sql.append(" AND pe.status = ?");
            params.add(normalizeEnum(statusFilter, VALID_ENROLLMENT_STATUSES, "status"));
        }
        sql.append(" ORDER BY CASE pe.status WHEN N'active' THEN 0 WHEN N'monitoring' THEN 1 ELSE 2 END, st.last_name ASC, st.first_name ASC, pe.id DESC");

        List<StudentProgramEnrollment> rows = JdbcClient.create(ds)
                .sql(sql.toString())
                .params(params)
                .query((rs, n) -> mapProgramEnrollment(rs))
                .list();

        int active = 0;
        int monitoring = 0;
        int exited = 0;
        int gifted = 0;
        int titleI = 0;
        int sec31a = 0;
        int migrant = 0;
        for (StudentProgramEnrollment e : rows) {
            switch (e.status()) {
                case "active" -> active++;
                case "monitoring" -> monitoring++;
                case "exited" -> exited++;
                default -> {}
            }
            switch (e.programCode()) {
                case "gifted_alp" -> gifted++;
                case "title_i_targeted", "title_i_schoolwide" -> titleI++;
                case "section_31a" -> sec31a++;
                case "migrant_ed" -> migrant++;
                default -> {}
            }
        }
        return new ProgramEnrollmentDashboard(
                rows.size(), active, monitoring, exited, gifted, titleI, sec31a, migrant, rows);
    }

    // ---- Authorization helpers -------------------------------------------------------------------------

    private SchoolScope requireElDeskScope(DataSource ds, long userId) {
        ensureModuleAndSettingEnabled(ds, true);
        SchoolScope scope = resolvePermissionSchoolScope(ds, userId, List.of(PERM_EL_MANAGE));
        if (!scope.hasAccess()) {
            throw new SpedAccessDeniedException("User " + userId + " lacks " + PERM_EL_MANAGE + " permission");
        }
        return scope;
    }

    private void requireElAccessAtSchool(DataSource ds, long userId, long schoolId) {
        SchoolScope scope = requireElDeskScope(ds, userId);
        if (!scope.coversSchool(schoolId)) {
            throw new SpedAccessDeniedException(
                    "User " + userId + " lacks " + PERM_EL_MANAGE + " access for school " + schoolId);
        }
    }

    private SchoolScope requireProgramDeskScope(DataSource ds, long userId) {
        ensureModuleAndSettingEnabled(ds, false);
        SchoolScope scope = resolvePermissionSchoolScope(
                ds, userId, List.of(PERM_GIFTED_TITLE_I, PERM_EL_MANAGE));
        if (!scope.hasAccess()) {
            throw new SpedAccessDeniedException(
                    "User " + userId + " lacks " + PERM_GIFTED_TITLE_I + " permission");
        }
        return scope;
    }

    private void requireProgramAccessAtSchool(DataSource ds, long userId, long schoolId) {
        SchoolScope scope = requireProgramDeskScope(ds, userId);
        if (!scope.coversSchool(schoolId)) {
            throw new SpedAccessDeniedException(
                    "User " + userId + " lacks " + PERM_GIFTED_TITLE_I + " access for school " + schoolId);
        }
    }

    private void ensureModuleAndSettingEnabled(DataSource ds, boolean elProgram) {
        JdbcClient jdbc = JdbcClient.create(ds);
        boolean moduleEnabled = jdbc.sql(
                        "SELECT enabled FROM dbo.district_modules WHERE module_key = N'special_ed'")
                .query(Boolean.class)
                .optional()
                .orElse(false);
        if (!moduleEnabled) {
            throw new SpedAccessDeniedException("Special Programs module is disabled for this district");
        }
        SpedDistrictSettings settings = settingsService.getSettings(ds);
        if (elProgram && !settings.elProgramEnabled()) {
            throw new SpedAccessDeniedException("English Learner program tracking is disabled for this district");
        }
        if (!elProgram && !settings.giftedTitleIEnabled()) {
            throw new SpedAccessDeniedException("Gifted & Title I program tracking is disabled for this district");
        }
    }

    private static SchoolScope resolvePermissionSchoolScope(
            DataSource ds, long userId, List<String> permissionKeys) {
        if (userId <= 0 || permissionKeys.isEmpty()) {
            return SchoolScope.NONE;
        }
        JdbcClient jdbc = JdbcClient.create(ds);
        Integer active = jdbc.sql("SELECT COUNT(*) FROM dbo.users WHERE id = ? AND status = N'active'")
                .param(userId)
                .query(Integer.class)
                .single();
        if (active == null || active == 0) {
            return SchoolScope.NONE;
        }
        StringBuilder sql = new StringBuilder("""
                SELECT ura.school_id
                FROM dbo.user_role_assignments ura
                JOIN dbo.roles r ON r.id = ura.role_id
                JOIN dbo.role_permissions rp ON rp.role_id = r.id
                WHERE ura.user_id = ?
                  AND ura.active = 1
                  AND (ura.ended_at IS NULL OR ura.ended_at > SYSUTCDATETIME())
                  AND rp.permission_key IN (
                """);
        List<Object> params = new ArrayList<>();
        params.add(userId);
        for (int i = 0; i < permissionKeys.size(); i++) {
            if (i > 0) {
                sql.append(',');
            }
            sql.append('?');
            params.add(permissionKeys.get(i));
        }
        sql.append(")");

        record ScopeRow(Long schoolId) {}
        List<ScopeRow> rows = jdbc.sql(sql.toString())
                .params(params)
                .query((rs, n) -> {
                    long raw = rs.getLong("school_id");
                    return new ScopeRow(rs.wasNull() ? null : raw);
                })
                .list();
        if (rows.isEmpty()) {
            return SchoolScope.NONE;
        }
        boolean districtWide = false;
        Set<Long> schools = new LinkedHashSet<>();
        for (ScopeRow row : rows) {
            if (row.schoolId() == null) {
                districtWide = true;
            } else {
                schools.add(row.schoolId());
            }
        }
        return new SchoolScope(districtWide, Set.copyOf(schools));
    }

    private static void appendSchoolScopeFilter(
            StringBuilder sql, List<Object> params, SchoolScope scope, String schoolCol) {
        if (scope.districtWide()) {
            return;
        }
        if (scope.schoolIds().isEmpty()) {
            sql.append(" AND 1 = 0");
            return;
        }
        sql.append(" AND ").append(schoolCol).append(" IN (");
        int idx = 0;
        for (Long id : scope.schoolIds()) {
            if (idx++ > 0) {
                sql.append(',');
            }
            sql.append('?');
            params.add(id);
        }
        sql.append(")");
    }

    // ---- Internal queries, mappers, validation & transaction helpers -----------------------------------

    private <T> T inAuditedTx(
            DataSource ds,
            long actorUserId,
            String lockKey,
            ActorContextConnection.ConnectionCallback<T> work) {
        if (lockKey != null && appLockService != null) {
            return appLockService.withTransactionLock(ds, lockKey, LOCK_TIMEOUT_SECONDS, jdbc -> {
                try {
                    return new ActorContextConnection(ds).callAs(actorUserId, work);
                } catch (SQLException e) {
                    throw new IllegalStateException("Special Programs Phase 3 write failed", e);
                }
            });
        }
        TransactionTemplate tx = new TransactionTemplate(new DataSourceTransactionManager(ds));
        return tx.execute(status -> {
            try {
                return new ActorContextConnection(ds).callAs(actorUserId, work);
            } catch (SQLException e) {
                throw new IllegalStateException("Special Programs Phase 3 write failed", e);
            }
        });
    }

    private static final String EL_SELECT_SQL = """
            SELECT el.id, el.student_id, st.sis_id, st.first_name, st.last_name, st.grade_level,
                   el.school_id, sc.name AS school_name, el.home_language_code, el.primary_language_code,
                   el.hls_completed_on, el.el_status, el.entry_date, el.exit_date,
                   el.flep_monitoring_year, el.flep_monitoring_ends_on, el.latest_wida_year,
                   el.wida_composite_score, el.wida_listening_score, el.wida_speaking_score,
                   el.wida_reading_score, el.wida_writing_score, el.title_iii_program_code,
                   el.parent_waived_el_services, el.last_title_iii_notice_on, el.linked_el_plan_id,
                   el.created_at, el.updated_at
            FROM dbo.student_el_profiles el
            JOIN dbo.students st ON st.id = el.student_id
            JOIN dbo.schools sc ON sc.id = el.school_id
            """;

    private static final String PROGRAM_SELECT_SQL = """
            SELECT pe.id, pe.student_id, st.sis_id, st.first_name, st.last_name, st.grade_level,
                   pe.school_id, sc.name AS school_name, pe.school_year_id, sy.name AS school_year_name,
                   pe.program_code, pe.status, pe.identified_on, pe.exited_on, pe.area_or_focus,
                   pe.linked_support_plan_id, pe.coordinator_user_id, u.display_name AS coordinator_name,
                   pe.summary_json, pe.created_at, pe.updated_at
            FROM dbo.student_program_enrollments pe
            JOIN dbo.students st ON st.id = pe.student_id
            JOIN dbo.schools sc ON sc.id = pe.school_id
            JOIN dbo.school_years sy ON sy.id = pe.school_year_id
            LEFT JOIN dbo.users u ON u.id = pe.coordinator_user_id
            """;

    private void enforceMichiganWidaExitGate(JdbcClient jdbc, long studentId, StudentElProfile existing) {
        record LatestSummative(String assessmentKind, BigDecimal compositeScore) {}
        Optional<LatestSummative> latestHistory = jdbc.sql("""
                        SELECT TOP (1) assessment_kind, composite_score
                        FROM dbo.student_el_wida_history
                        WHERE student_id = ?
                          AND assessment_kind IN (N'wida_access', N'wida_alt_access')
                        ORDER BY administered_on DESC, id DESC
                        """)
                .param(studentId)
                .query((rs, n) -> new LatestSummative(
                        rs.getString("assessment_kind"),
                        scale2(rs.getBigDecimal("composite_score"))))
                .optional();

        String kind = latestHistory.map(LatestSummative::assessmentKind).orElse("wida_access");
        BigDecimal score = latestHistory.map(LatestSummative::compositeScore).orElse(existing.widaCompositeScore());
        BigDecimal threshold = "wida_alt_access".equalsIgnoreCase(kind)
                ? MICHIGAN_WIDA_ALT_ACCESS_EXIT_THRESHOLD
                : MICHIGAN_WIDA_ACCESS_EXIT_THRESHOLD;

        if (score == null || score.compareTo(threshold) < 0) {
            throw new SpedValidationException(
                    "Student does not meet Michigan " + kind + " exit threshold (>= " + threshold.toPlainString()
                            + "); recorded composite score is " + (score == null ? "missing" : score.toPlainString()) + ".");
        }
    }

    private Optional<WidaHistoryEntry> loadWidaHistoryById(JdbcClient jdbc, long id) {
        return jdbc.sql("""
                        SELECT id, student_id, assessment_kind, administered_on,
                               composite_score, listening_score, speaking_score, reading_score, writing_score, created_at
                        FROM dbo.student_el_wida_history
                        WHERE id = ?
                        """)
                .param(id)
                .query((rs, n) -> mapWidaHistory(rs))
                .optional();
    }

    private static WidaHistoryEntry mapWidaHistory(ResultSet rs) throws SQLException {
        return new WidaHistoryEntry(
                rs.getLong("id"),
                rs.getLong("student_id"),
                rs.getString("assessment_kind"),
                localDate(rs.getDate("administered_on")),
                scale2(rs.getBigDecimal("composite_score")),
                scale2(rs.getBigDecimal("listening_score")),
                scale2(rs.getBigDecimal("speaking_score")),
                scale2(rs.getBigDecimal("reading_score")),
                scale2(rs.getBigDecimal("writing_score")),
                utcInstant(rs, "created_at"));
    }

    private Optional<FlepMonitoringReview> loadFlepReviewById(JdbcClient jdbc, long id) {
        return jdbc.sql("""
                        SELECT r.id, r.student_id, r.monitoring_year, r.reviewed_on, r.academic_status,
                               r.reviewer_user_id, u.display_name AS reviewer_name, r.notes, r.created_at
                        FROM dbo.el_flep_monitoring_reviews r
                        LEFT JOIN dbo.users u ON u.id = r.reviewer_user_id
                        WHERE r.id = ?
                        """)
                .param(id)
                .query((rs, n) -> mapFlepReview(rs))
                .optional();
    }

    private static FlepMonitoringReview mapFlepReview(ResultSet rs) throws SQLException {
        return new FlepMonitoringReview(
                rs.getLong("id"),
                rs.getLong("student_id"),
                rs.getInt("monitoring_year"),
                localDate(rs.getDate("reviewed_on")),
                rs.getString("academic_status"),
                nullableLong(rs, "reviewer_user_id"),
                rs.getString("reviewer_name"),
                rs.getString("notes"),
                utcInstant(rs, "created_at"));
    }

    private Optional<StudentElProfile> loadElProfileById(JdbcClient jdbc, long id) {
        return jdbc.sql(EL_SELECT_SQL + " WHERE el.id = ?")
                .param(id)
                .query((rs, n) -> mapElProfile(rs))
                .optional();
    }

    private Optional<StudentElProfile> loadElProfileByStudent(JdbcClient jdbc, long studentId) {
        return jdbc.sql(EL_SELECT_SQL + " WHERE el.student_id = ?")
                .param(studentId)
                .query((rs, n) -> mapElProfile(rs))
                .optional();
    }

    private Optional<StudentProgramEnrollment> loadProgramEnrollmentById(JdbcClient jdbc, long id) {
        return jdbc.sql(PROGRAM_SELECT_SQL + " WHERE pe.id = ?")
                .param(id)
                .query((rs, n) -> mapProgramEnrollment(rs))
                .optional();
    }

    private static StudentElProfile mapElProfile(ResultSet rs) throws SQLException {
        return new StudentElProfile(
                rs.getLong("id"),
                rs.getLong("student_id"),
                rs.getString("sis_id"),
                rs.getString("first_name"),
                rs.getString("last_name"),
                rs.getString("grade_level"),
                rs.getLong("school_id"),
                rs.getString("school_name"),
                rs.getString("home_language_code"),
                rs.getString("primary_language_code"),
                localDate(rs.getDate("hls_completed_on")),
                rs.getString("el_status"),
                localDate(rs.getDate("entry_date")),
                localDate(rs.getDate("exit_date")),
                nullableInt(rs, "flep_monitoring_year"),
                localDate(rs.getDate("flep_monitoring_ends_on")),
                nullableInt(rs, "latest_wida_year"),
                scale2(rs.getBigDecimal("wida_composite_score")),
                scale2(rs.getBigDecimal("wida_listening_score")),
                scale2(rs.getBigDecimal("wida_speaking_score")),
                scale2(rs.getBigDecimal("wida_reading_score")),
                scale2(rs.getBigDecimal("wida_writing_score")),
                rs.getString("title_iii_program_code"),
                rs.getBoolean("parent_waived_el_services"),
                localDate(rs.getDate("last_title_iii_notice_on")),
                nullableLong(rs, "linked_el_plan_id"),
                utcInstant(rs, "created_at"),
                utcInstant(rs, "updated_at"));
    }

    private static StudentProgramEnrollment mapProgramEnrollment(ResultSet rs) throws SQLException {
        return new StudentProgramEnrollment(
                rs.getLong("id"),
                rs.getLong("student_id"),
                rs.getString("sis_id"),
                rs.getString("first_name"),
                rs.getString("last_name"),
                rs.getString("grade_level"),
                rs.getLong("school_id"),
                rs.getString("school_name"),
                rs.getLong("school_year_id"),
                rs.getString("school_year_name"),
                rs.getString("program_code"),
                rs.getString("status"),
                localDate(rs.getDate("identified_on")),
                localDate(rs.getDate("exited_on")),
                rs.getString("area_or_focus"),
                nullableLong(rs, "linked_support_plan_id"),
                nullableLong(rs, "coordinator_user_id"),
                rs.getString("coordinator_name"),
                rs.getString("summary_json"),
                utcInstant(rs, "created_at"),
                utcInstant(rs, "updated_at"));
    }

    private static NormalizedElStatus normalizeElStatus(
            String rawStatus, Integer flepYearInput, boolean parentWaivedInput) {
        if (rawStatus == null || rawStatus.isBlank()) {
            return new NormalizedElStatus("initial_screening", null, parentWaivedInput);
        }
        String norm = rawStatus.trim().toLowerCase(Locale.ROOT);
        return switch (norm) {
            case "initial_screening", "active_el", "flep_monitoring", "exited_monitored", "never_el" ->
                    new NormalizedElStatus(norm, flepYearInput, parentWaivedInput);
            case "identified_el" -> new NormalizedElStatus("active_el", null, parentWaivedInput);
            case "parent_refused" -> new NormalizedElStatus("active_el", null, true);
            case "flep_year_1" -> new NormalizedElStatus("flep_monitoring", 1, parentWaivedInput);
            case "flep_year_2" -> new NormalizedElStatus("flep_monitoring", 2, parentWaivedInput);
            case "flep_year_3" -> new NormalizedElStatus("flep_monitoring", 3, parentWaivedInput);
            case "flep_year_4" -> new NormalizedElStatus("flep_monitoring", 4, parentWaivedInput);
            case "reclassified_complete" -> new NormalizedElStatus("exited_monitored", null, parentWaivedInput);
            default -> throw new SpedValidationException("Invalid el_status: " + rawStatus);
        };
    }

    private static String normalizeProgramCode(String raw) {
        if (raw == null || raw.isBlank()) {
            throw new SpedValidationException("program_code is required");
        }
        String norm = raw.trim().toLowerCase(Locale.ROOT);
        return switch (norm) {
            case "gifted_alp", "title_i_targeted", "title_i_schoolwide", "migrant_ed", "section_31a" -> norm;
            case "title_i" -> "title_i_targeted";
            case "at_risk_31a" -> "section_31a";
            case "migrant" -> "migrant_ed";
            default -> throw new SpedValidationException("Invalid program_code: " + raw);
        };
    }

    private static void validateFlepYear(Integer year) {
        if (year != null && (year < 1 || year > 4)) {
            throw new SpedValidationException("flep_monitoring_year must be between 1 and 4");
        }
    }

    private static BigDecimal validateWidaScore(BigDecimal score, String field) {
        if (score == null) {
            return null;
        }
        BigDecimal scaled = score.setScale(2, RoundingMode.HALF_UP);
        if (scaled.compareTo(WIDA_MIN) < 0 || scaled.compareTo(WIDA_MAX) > 0) {
            throw new SpedValidationException(field + " must be between 1.00 and 6.00");
        }
        return scaled;
    }

    private static long resolveStudentSchoolId(JdbcClient jdbc, long studentId) {
        Optional<Long> openPrimary = jdbc.sql("""
                        SELECT TOP (1) e.school_id
                        FROM dbo.enrollments e
                        WHERE e.student_id = ? AND e.is_primary = 1 AND e.end_date IS NULL
                        ORDER BY e.start_date DESC, e.id DESC
                        """)
                .param(studentId)
                .query(Long.class)
                .optional();
        if (openPrimary.isPresent()) {
            return openPrimary.get();
        }
        return jdbc.sql("SELECT school_id FROM dbo.students WHERE id = ?")
                .param(studentId)
                .query(Long.class)
                .optional()
                .orElseThrow(() -> new SpedNotFoundException("Student " + studentId + " not found"));
    }

    private static void verifySupportPlanForStudent(JdbcClient jdbc, long planId, long studentId) {
        Integer count = jdbc.sql(
                        "SELECT COUNT(*) FROM dbo.support_plans WHERE id = ? AND student_id = ?")
                .params(planId, studentId)
                .query(Integer.class)
                .single();
        if (count == null || count == 0) {
            throw new SpedValidationException(
                    "Support plan " + planId + " does not belong to student " + studentId);
        }
    }

    private static String normalizeEnum(String raw, Set<String> allowed, String field) {
        if (raw == null || raw.isBlank()) {
            throw new SpedValidationException(field + " is required");
        }
        String norm = raw.trim().toLowerCase(Locale.ROOT);
        if (!allowed.contains(norm)) {
            throw new SpedValidationException("Invalid " + field + ": " + raw);
        }
        return norm;
    }

    private static String requireTrimmed(String raw, String field, int maxLen) {
        if (raw == null || raw.isBlank()) {
            throw new SpedValidationException(field + " is required");
        }
        String trimmed = raw.trim();
        if (trimmed.length() > maxLen) {
            throw new SpedValidationException(field + " must be at most " + maxLen + " characters");
        }
        return trimmed;
    }

    private static String cleanMax(String raw, int maxLen) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String trimmed = raw.trim();
        if (trimmed.length() > maxLen) {
            throw new SpedValidationException("Field exceeds maximum length of " + maxLen);
        }
        return trimmed;
    }

    private static String validateJsonOrDefault(String raw, String defaultJson, String field) {
        if (raw == null || raw.isBlank()) {
            return defaultJson;
        }
        String trimmed = raw.trim();
        try {
            JSON.readTree(trimmed);
            return trimmed;
        } catch (RuntimeException e) {
            throw new SpedValidationException(field + " must be valid JSON");
        }
    }

    private static BigDecimal scale2(BigDecimal val) {
        return val == null ? null : val.setScale(2, RoundingMode.HALF_UP);
    }

    private static LocalDate localDate(Date d) {
        return d == null ? null : d.toLocalDate();
    }

    private static Instant utcInstant(ResultSet rs, String col) throws SQLException {
        LocalDateTime ldt = rs.getObject(col, LocalDateTime.class);
        return ldt == null ? null : ldt.toInstant(ZoneOffset.UTC);
    }

    private static Long nullableLong(ResultSet rs, String col) throws SQLException {
        long val = rs.getLong(col);
        return rs.wasNull() ? null : val;
    }

    private static Integer nullableInt(ResultSet rs, String col) throws SQLException {
        int val = rs.getInt(col);
        return rs.wasNull() ? null : val;
    }

    private static void setNullableLong(PreparedStatement ps, int idx, Long val) throws SQLException {
        if (val == null) {
            ps.setNull(idx, Types.BIGINT);
        } else {
            ps.setLong(idx, val);
        }
    }

    private static void setNullableTinyInt(PreparedStatement ps, int idx, Integer val) throws SQLException {
        if (val == null) {
            ps.setNull(idx, Types.TINYINT);
        } else {
            ps.setByte(idx, val.byteValue());
        }
    }

    private static void setNullableSmallInt(PreparedStatement ps, int idx, Integer val) throws SQLException {
        if (val == null) {
            ps.setNull(idx, Types.SMALLINT);
        } else {
            ps.setShort(idx, val.shortValue());
        }
    }

    private static void setNullableDecimal(PreparedStatement ps, int idx, BigDecimal val) throws SQLException {
        if (val == null) {
            ps.setNull(idx, Types.DECIMAL);
        } else {
            ps.setBigDecimal(idx, val);
        }
    }

    private static void setNullableDate(PreparedStatement ps, int idx, LocalDate val) throws SQLException {
        if (val == null) {
            ps.setNull(idx, Types.DATE);
        } else {
            ps.setDate(idx, Date.valueOf(val));
        }
    }

    private static void setNullableString(PreparedStatement ps, int idx, String val) throws SQLException {
        if (val == null) {
            ps.setNull(idx, Types.NVARCHAR);
        } else {
            ps.setString(idx, val);
        }
    }
}
