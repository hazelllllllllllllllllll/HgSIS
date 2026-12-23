package org.hydrogen.domain.registrar;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.Date;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;
import javax.sql.DataSource;
import org.hydrogen.db.audit.ActorContextConnection;
import org.hydrogen.db.lock.AppLockService;
import org.hydrogen.documents.DistrictHeader;
import org.hydrogen.documents.MichiganCa60PacketDocument;
import org.hydrogen.documents.MichiganCa60PacketDocument.AttendanceYearSummary;
import org.hydrogen.documents.MichiganCa60PacketDocument.EnrollmentEntry;
import org.hydrogen.documents.MichiganCa60PacketDocument.GuardianEntry;
import org.hydrogen.documents.MichiganCa60PacketDocument.ImmunizationSummary;
import org.hydrogen.documents.MichiganCa60PacketDocument.MmcAreaRow;
import org.hydrogen.documents.MichiganCa60PacketDocument.MmcProgressSummary;
import org.hydrogen.documents.MichiganCa60PacketDocument.TranscriptCourseEntry;
import org.hydrogen.documents.MichiganCa60PacketRenderer;
import org.hydrogen.documents.StudentHeader;
import org.hydrogen.domain.assets.AssetModels.GuardAssetItem;
import org.hydrogen.domain.assets.AssetModels.WithdrawalGuardSummary;
import org.hydrogen.domain.assets.AssetWithdrawalGuardService;
import org.hydrogen.domain.privacy.HouseholdAddressPolicy;
import org.hydrogen.domain.privacy.HouseholdAddressPolicy.SafeAddress;
import org.hydrogen.domain.registrar.RegistrarLifecycleModels.CreateRecordsRequestCommand;
import org.hydrogen.domain.registrar.RegistrarLifecycleModels.FeederRuleRow;
import org.hydrogen.domain.registrar.RegistrarLifecycleModels.FlagMissingChildCommand;
import org.hydrogen.domain.registrar.RegistrarLifecycleModels.HolisticWithdrawCommand;
import org.hydrogen.domain.registrar.RegistrarLifecycleModels.HolisticWithdrawResult;
import org.hydrogen.domain.registrar.RegistrarLifecycleModels.IdentityProofKind;
import org.hydrogen.domain.registrar.RegistrarLifecycleModels.IdentityVerificationRow;
import org.hydrogen.domain.registrar.RegistrarLifecycleModels.MissingChildAlertRow;
import org.hydrogen.domain.registrar.RegistrarLifecycleModels.MissingChildFlagRow;
import org.hydrogen.domain.registrar.RegistrarLifecycleModels.MissingChildFlagStatus;
import org.hydrogen.domain.registrar.RegistrarLifecycleModels.MissingChildTransferBlockedException;
import org.hydrogen.domain.registrar.RegistrarLifecycleModels.RecordIdentityVerificationCommand;
import org.hydrogen.domain.registrar.RegistrarLifecycleModels.RecordsDirection;
import org.hydrogen.domain.registrar.RegistrarLifecycleModels.RecordsRequestStatus;
import org.hydrogen.domain.registrar.RegistrarLifecycleModels.RecordsTransferDashboard;
import org.hydrogen.domain.registrar.RegistrarLifecycleModels.RecordsTransferRow;
import org.hydrogen.domain.registrar.RegistrarLifecycleModels.RolloverAction;
import org.hydrogen.domain.registrar.RegistrarLifecycleModels.RolloverDashboard;
import org.hydrogen.domain.registrar.RegistrarLifecycleModels.RolloverDecisionRow;
import org.hydrogen.domain.registrar.RegistrarLifecycleModels.RolloverOverrideUpdate;
import org.hydrogen.domain.registrar.RegistrarLifecycleModels.RolloverRunStatus;
import org.hydrogen.domain.registrar.RegistrarLifecycleModels.RolloverRunSummary;
import org.hydrogen.domain.registrar.RegistrarLifecycleModels.SchoolOption;
import org.hydrogen.domain.registrar.RegistrarLifecycleModels.SchoolYearOption;
import org.hydrogen.domain.registrar.RegistrarLifecycleModels.WithdrawWizardSnapshot;
import org.hydrogen.domain.roles.StudentScopeService;
import org.hydrogen.spi.grading.GraduationAudit;
import org.hydrogen.spi.grading.GraduationAuditInput;
import org.hydrogen.spi.grading.GraduationAuditInput.CurriculumOverride;
import org.hydrogen.spi.grading.TranscriptEntry;
import org.hydrogen.state.mi.grading.MichiganMmcAudit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.SqlParameterValue;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Domain service for the Registrar Lifecycle Core ({@code V055}):
 * <ul>
 *   <li>School feeder path configuration and annual Year-End Rollover preview, override, atomic execution,
 *       and atomic rollback under {@link AppLockService};</li>
 *   <li>Michigan MCL 380.1135 statutory 14-day inbound/outbound records transfer tracking;</li>
 *   <li>Non-blocking Holistic Student Transfer-Out / Withdrawal wizard;</li>
 *   <li>Official Michigan CA-60 Cumulative Record Folder PDF generation (strictly excluding Tier-3 clinical
 *       notes, housing-stability / McKinney-Vento status, and confidential discipline records).</li>
 * </ul>
 */
@Service
public class RegistrarLifecycleService {

    private static final Logger log = LoggerFactory.getLogger(RegistrarLifecycleService.class);
    private static final ZoneId DEFAULT_ZONE = ZoneId.of("America/Detroit");
    public static final int DEFAULT_ROLLOVER_LOCK_SECONDS = 300;
    public static final int ROLLOVER_BATCH_SIZE = 500;
    private static final int WITHDRAW_LOCK_SECONDS = 15;
    private static final int STATUTORY_RECORDS_DAYS = 14;
    private static final int MISSING_CHILD_REMOVAL_DAYS = 7;
    private static final int IDENTITY_VERIFICATION_DAYS = 30;
    private static final BigDecimal ZERO_CREDITS = new BigDecimal("0.00");
    private static final BigDecimal ZERO_GPA = new BigDecimal("0.000");

    private final StudentScopeService studentScopeService;
    private final AppLockService appLockService;
    private final AssetWithdrawalGuardService assetGuard;
    private final MichiganCa60PacketRenderer ca60Renderer;
    private final Clock clock;
    private final int rolloverLockSeconds;

    @Autowired
    public RegistrarLifecycleService(
            StudentScopeService studentScopeService,
            ObjectProvider<AppLockService> appLockServiceProvider,
            ObjectProvider<AssetWithdrawalGuardService> assetGuardProvider,
            @Value("${hydrogen.registrar.rollover.lock-seconds:300}") int rolloverLockSeconds) {
        this(
                studentScopeService != null ? studentScopeService : new StudentScopeService(),
                appLockServiceProvider != null ? appLockServiceProvider.getIfAvailable(AppLockService::new) : new AppLockService(),
                assetGuardProvider != null ? assetGuardProvider.getIfAvailable() : null,
                new MichiganCa60PacketRenderer(),
                Clock.system(DEFAULT_ZONE),
                rolloverLockSeconds);
    }

    public RegistrarLifecycleService(
            StudentScopeService studentScopeService,
            ObjectProvider<AppLockService> appLockServiceProvider,
            ObjectProvider<AssetWithdrawalGuardService> assetGuardProvider) {
        this(studentScopeService, appLockServiceProvider, assetGuardProvider, DEFAULT_ROLLOVER_LOCK_SECONDS);
    }

    public RegistrarLifecycleService() {
        this(
                new StudentScopeService(),
                new AppLockService(),
                null,
                new MichiganCa60PacketRenderer(),
                Clock.system(DEFAULT_ZONE),
                DEFAULT_ROLLOVER_LOCK_SECONDS);
    }

    public RegistrarLifecycleService(
            StudentScopeService studentScopeService,
            AppLockService appLockService,
            AssetWithdrawalGuardService assetGuard) {
        this(
                studentScopeService,
                appLockService,
                assetGuard,
                new MichiganCa60PacketRenderer(),
                Clock.system(DEFAULT_ZONE),
                DEFAULT_ROLLOVER_LOCK_SECONDS);
    }

    RegistrarLifecycleService(
            StudentScopeService studentScopeService,
            AppLockService appLockService,
            AssetWithdrawalGuardService assetGuard,
            MichiganCa60PacketRenderer ca60Renderer,
            Clock clock) {
        this(
                studentScopeService,
                appLockService,
                assetGuard,
                ca60Renderer,
                clock,
                DEFAULT_ROLLOVER_LOCK_SECONDS);
    }

    RegistrarLifecycleService(
            StudentScopeService studentScopeService,
            AppLockService appLockService,
            AssetWithdrawalGuardService assetGuard,
            MichiganCa60PacketRenderer ca60Renderer,
            Clock clock,
            int rolloverLockSeconds) {
        if (rolloverLockSeconds <= 0) {
            throw new IllegalArgumentException(
                    "rolloverLockSeconds must be positive, got " + rolloverLockSeconds);
        }
        this.studentScopeService = Objects.requireNonNull(studentScopeService, "studentScopeService");
        this.appLockService = Objects.requireNonNull(appLockService, "appLockService");
        this.assetGuard = assetGuard;
        this.ca60Renderer = Objects.requireNonNull(ca60Renderer, "ca60Renderer");
        this.clock = Objects.requireNonNull(clock, "clock");
        this.rolloverLockSeconds = rolloverLockSeconds;
    }

    // ---- Permission Checks ------------------------------------------------------------------------------

    public boolean canManageRollover(DataSource ds, long actorUserId) {
        Objects.requireNonNull(ds, "ds");
        return !resolvePermissionScope(ds, actorUserId, RegistrarLifecycleModels.PERM_ROLLOVER).isNone();
    }

    public boolean canManageRecordsTransfer(DataSource ds, long actorUserId) {
        Objects.requireNonNull(ds, "ds");
        return !resolvePermissionScope(ds, actorUserId, RegistrarLifecycleModels.PERM_RECORDS_TRANSFER).isNone();
    }

    public boolean canExportCa60(DataSource ds, long actorUserId) {
        Objects.requireNonNull(ds, "ds");
        return !resolvePermissionScope(ds, actorUserId, RegistrarLifecycleModels.PERM_CA60_EXPORT).isNone();
    }

    public boolean canManageMissingChild(DataSource ds, long actorUserId) {
        Objects.requireNonNull(ds, "ds");
        return !resolvePermissionScope(ds, actorUserId, RegistrarLifecycleModels.PERM_MISSING_CHILD_MANAGE).isNone();
    }

    // ---- Year-End Rollover Dashboard & Feeder Rules -----------------------------------------------------

    public RolloverDashboard loadRolloverDashboard(
            DataSource ds,
            long actorUserId,
            Long selectedRunId,
            Long filterSchoolId,
            String filterGrade,
            String filterAction) {
        Objects.requireNonNull(ds, "ds");
        PermissionScope scope = requireScope(ds, actorUserId, RegistrarLifecycleModels.PERM_ROLLOVER,
                "You are not authorized to access Year-End Rollover.");
        if (filterSchoolId != null && !scope.allowsSchool(filterSchoolId)) {
            throw new RegistrarAccessDeniedException("You are not authorized to view rollover data for that school.");
        }

        JdbcClient jdbc = JdbcClient.create(ds);
        List<SchoolYearOption> schoolYears = loadSchoolYears(jdbc);
        List<SchoolOption> schools = loadSchools(jdbc, scope);
        List<FeederRuleRow> feederRules = loadFeederRules(jdbc, scope);
        List<RolloverRunSummary> recentRuns = loadRecentRuns(jdbc, scope);

        RolloverRunSummary selectedRun = null;
        if (selectedRunId != null) {
            for (RolloverRunSummary run : recentRuns) {
                if (run.id() == selectedRunId) {
                    selectedRun = run;
                    break;
                }
            }
        }
        if (selectedRun == null && !recentRuns.isEmpty()) {
            selectedRun = recentRuns.getFirst();
        }

        List<RolloverDecisionRow> decisions = selectedRun == null
                ? List.of()
                : loadDecisionsForRun(jdbc, selectedRun.id(), scope, filterSchoolId, filterGrade, filterAction);

        return new RolloverDashboard(schoolYears, schools, feederRules, recentRuns, selectedRun, decisions, true);
    }

    public FeederRuleRow saveFeederRule(
            DataSource ds,
            long actorUserId,
            long fromSchoolId,
            String fromGrade,
            long toSchoolId,
            String toGrade) {
        Objects.requireNonNull(ds, "ds");
        PermissionScope scope = requireScope(ds, actorUserId, RegistrarLifecycleModels.PERM_ROLLOVER,
                "You are not authorized to configure school feeder rules.");
        if (!scope.allowsSchool(fromSchoolId)) {
            throw new RegistrarAccessDeniedException("You are not authorized to configure feeder rules for that origin school.");
        }

        String cleanFromGrade = normalizeGradeLabel(fromGrade);
        String cleanToGrade = normalizeGradeLabel(toGrade);
        if (cleanFromGrade.isEmpty() || cleanToGrade.isEmpty()) {
            throw new IllegalArgumentException("Both origin grade and destination grade are required.");
        }

        return runAuditedTransaction(ds, actorUserId, jdbc -> {
            ensureSchoolExists(jdbc, fromSchoolId, "Origin school not found.");
            ensureSchoolExists(jdbc, toSchoolId, "Destination school not found.");

            Long existingId = jdbc.sql("""
                    SELECT id
                    FROM dbo.school_feeder_rules
                    WHERE from_school_id = ?
                      AND from_grade COLLATE DATABASE_DEFAULT = ?
                    """)
                    .params(fromSchoolId, cleanFromGrade)
                    .query(Long.class)
                    .optional()
                    .orElse(null);

            long ruleId;
            if (existingId != null) {
                jdbc.sql("""
                        UPDATE dbo.school_feeder_rules
                        SET to_school_id = ?,
                            to_grade = ?,
                            is_active = 1,
                            updated_at = SYSUTCDATETIME()
                        WHERE id = ?
                        """)
                        .params(toSchoolId, cleanToGrade, existingId)
                        .update();
                ruleId = existingId;
            } else {
                ruleId = jdbc.sql("""
                        INSERT INTO dbo.school_feeder_rules
                            (from_school_id, from_grade, to_school_id, to_grade, is_active)
                        VALUES (?, ?, ?, ?, 1);
                        SELECT CAST(SCOPE_IDENTITY() AS BIGINT)
                        """)
                        .params(fromSchoolId, cleanFromGrade, toSchoolId, cleanToGrade)
                        .query(Long.class)
                        .single();
            }

            return jdbc.sql("""
                    SELECT r.id, r.from_school_id, fs.name AS from_school_name, r.from_grade,
                           r.to_school_id, ts.name AS to_school_name, r.to_grade, r.is_active
                    FROM dbo.school_feeder_rules AS r
                    JOIN dbo.schools AS fs ON fs.id = r.from_school_id
                    JOIN dbo.schools AS ts ON ts.id = r.to_school_id
                    WHERE r.id = ?
                    """)
                    .param(ruleId)
                    .query((rs, n) -> new FeederRuleRow(
                            rs.getLong("id"),
                            rs.getLong("from_school_id"),
                            rs.getString("from_school_name"),
                            rs.getString("from_grade"),
                            rs.getLong("to_school_id"),
                            rs.getString("to_school_name"),
                            rs.getString("to_grade"),
                            rs.getBoolean("is_active")))
                    .single();
        });
    }

    public void deleteFeederRule(DataSource ds, long actorUserId, long ruleId) {
        Objects.requireNonNull(ds, "ds");
        PermissionScope scope = requireScope(ds, actorUserId, RegistrarLifecycleModels.PERM_ROLLOVER,
                "You are not authorized to delete school feeder rules.");

        runAuditedTransaction(ds, actorUserId, jdbc -> {
            Long fromSchoolId = jdbc.sql("SELECT from_school_id FROM dbo.school_feeder_rules WHERE id = ?")
                    .param(ruleId)
                    .query(Long.class)
                    .optional()
                    .orElseThrow(() -> new IllegalArgumentException("Feeder rule not found."));
            if (!scope.allowsSchool(fromSchoolId)) {
                throw new RegistrarAccessDeniedException("You are not authorized to delete feeder rules for that school.");
            }
            jdbc.sql("DELETE FROM dbo.school_feeder_rules WHERE id = ?")
                    .param(ruleId)
                    .update();
            return null;
        });
    }

    // ---- Year-End Rollover Preview, Override, Execute & Rollback ----------------------------------------

    public RolloverRunSummary createRolloverPreview(
            DataSource ds,
            long actorUserId,
            long sourceYearId,
            long targetYearId) {
        Objects.requireNonNull(ds, "ds");
        PermissionScope scope = requireScope(ds, actorUserId, RegistrarLifecycleModels.PERM_ROLLOVER,
                "You are not authorized to generate a Year-End Rollover preview.");
        if (sourceYearId == targetYearId) {
            throw new IllegalArgumentException("Source and target school years must be distinct.");
        }

        return runAuditedTransaction(ds, actorUserId, jdbc -> {
            ensureSchoolYearExists(jdbc, sourceYearId, "Source school year not found.");
            ensureSchoolYearExists(jdbc, targetYearId, "Target school year not found.");

            // Load active feeder rules keyed by (fromSchoolId, canonicalGrade).
            record RuleTarget(long toSchoolId, String toGrade) {}
            Map<String, RuleTarget> feederMap = new HashMap<>();
            jdbc.sql("""
                    SELECT from_school_id, from_grade, to_school_id, to_grade
                    FROM dbo.school_feeder_rules
                    WHERE is_active = 1
                    """)
                    .query((rs, n) -> {
                        long fromSchool = rs.getLong("from_school_id");
                        String fromGr = rs.getString("from_grade");
                        RuleTarget target = new RuleTarget(rs.getLong("to_school_id"), rs.getString("to_grade"));
                        feederMap.put(feederKey(fromSchool, fromGr), target);
                        feederMap.put(feederKey(fromSchool, canonicalGrade(fromGr)), target);
                        return null;
                    })
                    .list();

            // Active students with primary open enrollment in sourceYearId (or active students whose
            // enrollments lack school_year_id / bare active students when no year-tagged enrollment exists).
            record Candidate(long studentId, long schoolId, String gradeLevel) {}
            List<Candidate> candidates = jdbc.sql("""
                    SELECT s.id AS student_id,
                           COALESCE(e.school_id, s.school_id) AS school_id,
                           COALESCE(NULLIF(LTRIM(RTRIM(e.grade_level)), N''), NULLIF(LTRIM(RTRIM(s.grade_level)), N''), N'K') AS grade_level
                    FROM dbo.students AS s
                    OUTER APPLY (
                        SELECT TOP (1) en.school_id, en.grade_level, en.school_year_id
                        FROM dbo.enrollments AS en
                        WHERE en.student_id = s.id
                          AND en.end_date IS NULL
                          AND en.is_primary = 1
                          AND (en.school_year_id = ? OR en.school_year_id IS NULL)
                        ORDER BY CASE WHEN en.school_year_id = ? THEN 0 ELSE 1 END, en.start_date DESC, en.id DESC
                    ) AS e
                    WHERE s.status COLLATE DATABASE_DEFAULT = N'active'
                      AND (
                          e.school_id IS NOT NULL
                          OR NOT EXISTS (
                              SELECT 1
                              FROM dbo.enrollments AS other_en
                              WHERE other_en.student_id = s.id
                                AND other_en.end_date IS NULL
                                AND other_en.school_year_id IS NOT NULL
                          )
                      )
                    ORDER BY s.last_name, s.first_name, s.id
                    """)
                    .params(sourceYearId, sourceYearId)
                    .query((rs, n) -> new Candidate(
                            rs.getLong("student_id"),
                            rs.getLong("school_id"),
                            rs.getString("grade_level")))
                    .list();

            List<Candidate> scopedCandidates = candidates.stream()
                    .filter(c -> scope.allowsSchool(c.schoolId()))
                    .toList();

            long runId = jdbc.sql("""
                    INSERT INTO dbo.rollover_runs
                        (source_school_year_id, target_school_year_id, status, total_students, created_by_user_id)
                    VALUES (?, ?, N'preview', ?, ?);
                    SELECT CAST(SCOPE_IDENTITY() AS BIGINT)
                    """)
                    .params(sourceYearId, targetYearId, scopedCandidates.size(), actorUserId)
                    .query(Long.class)
                    .single();

            for (Candidate c : scopedCandidates) {
                String fromGrade = normalizeGradeLabel(c.gradeLevel());
                RuleTarget rule = feederMap.get(feederKey(c.schoolId(), fromGrade));
                if (rule == null) {
                    rule = feederMap.get(feederKey(c.schoolId(), canonicalGrade(fromGrade)));
                }

                String action;
                Long targetSchoolId;
                String targetGrade;
                if (rule != null) {
                    action = RolloverAction.PROMOTE.dbValue();
                    targetSchoolId = rule.toSchoolId();
                    targetGrade = rule.toGrade();
                } else {
                    GradeProgression next = nextGradeProgression(fromGrade, c.schoolId());
                    action = next.action().dbValue();
                    targetSchoolId = next.targetSchoolId();
                    targetGrade = next.targetGrade();
                }

                jdbc.sql("""
                        INSERT INTO dbo.rollover_student_decisions
                            (rollover_run_id, student_id, from_school_id, from_grade, action,
                             target_school_id, target_grade, manual_override, applied)
                        VALUES (?, ?, ?, ?, ?, ?, ?, 0, 0)
                        """)
                        .params(
                                runId,
                                c.studentId(),
                                c.schoolId(),
                                fromGrade,
                                action,
                                nullableBigint(targetSchoolId),
                                nullableText(targetGrade))
                        .update();
            }

            return loadRunSummaryById(jdbc, runId, scope);
        });
    }

    public RolloverRunSummary saveRolloverOverrides(
            DataSource ds,
            long actorUserId,
            long runId,
            List<RolloverOverrideUpdate> updates) {
        Objects.requireNonNull(ds, "ds");
        PermissionScope scope = requireScope(ds, actorUserId, RegistrarLifecycleModels.PERM_ROLLOVER,
                "You are not authorized to edit rollover decisions.");
        List<RolloverOverrideUpdate> safeUpdates = updates == null ? List.of() : updates;

        return runAuditedTransaction(ds, actorUserId, jdbc -> {
            String runStatus = jdbc.sql("SELECT status FROM dbo.rollover_runs WHERE id = ?")
                    .param(runId)
                    .query(String.class)
                    .optional()
                    .orElseThrow(() -> new IllegalArgumentException("Rollover run not found."));
            if (!RolloverRunStatus.PREVIEW.dbValue().equalsIgnoreCase(runStatus)) {
                throw new IllegalStateException("Overrides can only be saved while a rollover run is in preview status.");
            }

            for (RolloverOverrideUpdate u : safeUpdates) {
                RolloverAction action = RolloverAction.fromDbValue(u.action());
                record ExistingDec(long fromSchoolId, String fromGrade) {}
                ExistingDec existing = jdbc.sql("""
                        SELECT from_school_id, from_grade
                        FROM dbo.rollover_student_decisions
                        WHERE id = ? AND rollover_run_id = ?
                        """)
                        .params(u.decisionId(), runId)
                        .query((rs, n) -> new ExistingDec(rs.getLong("from_school_id"), rs.getString("from_grade")))
                        .optional()
                        .orElseThrow(() -> new IllegalArgumentException("Rollover decision " + u.decisionId() + " not found in run " + runId + "."));

                if (!scope.allowsSchool(existing.fromSchoolId())) {
                    throw new RegistrarAccessDeniedException("Not authorized to override rollover decision for that school.");
                }

                Long targetSchoolId = u.targetSchoolId();
                String targetGrade = u.targetGrade() == null || u.targetGrade().isBlank()
                        ? null
                        : normalizeGradeLabel(u.targetGrade());
                if (action == RolloverAction.RETAIN) {
                    if (targetSchoolId == null) {
                        targetSchoolId = existing.fromSchoolId();
                    }
                    if (targetGrade == null) {
                        targetGrade = existing.fromGrade();
                    }
                } else if (action == RolloverAction.PROMOTE) {
                    if (targetSchoolId == null) {
                        targetSchoolId = existing.fromSchoolId();
                    }
                    if (targetGrade == null) {
                        throw new IllegalArgumentException("Target grade is required when action is promote.");
                    }
                } else if (action == RolloverAction.GRADUATE || action == RolloverAction.TRANSFER_OUT) {
                    targetSchoolId = null;
                    targetGrade = null;
                }

                if (targetSchoolId != null) {
                    ensureSchoolExists(jdbc, targetSchoolId, "Target school not found.");
                }

                String cleanNote = trimToNull(u.note(), 500);
                jdbc.sql("""
                        UPDATE dbo.rollover_student_decisions
                        SET action = ?,
                            target_school_id = ?,
                            target_grade = ?,
                            note = ?,
                            manual_override = 1,
                            updated_at = SYSUTCDATETIME()
                        WHERE id = ? AND rollover_run_id = ?
                        """)
                        .params(
                                action.dbValue(),
                                nullableBigint(targetSchoolId),
                                nullableText(targetGrade),
                                nullableText(cleanNote),
                                u.decisionId(),
                                runId)
                        .update();
            }

            return loadRunSummaryById(jdbc, runId, scope);
        });
    }

    /**
     * Validates that {@code actorUserId} holds {@code registrar.rollover} permission covering every
     * student school in {@code runId} and that the run is in the required pre-state ({@code preview}
     * for {@code execute}; {@code executed} for {@code rollback}) before enqueuing an async job.
     */
    public RolloverRunSummary validateRolloverActionAllowed(
            DataSource ds, long actorUserId, long runId, String operation) {
        Objects.requireNonNull(ds, "ds");
        String normOp = operation == null ? "" : operation.strip().toLowerCase(Locale.ROOT);
        boolean isExecute;
        if (RolloverAsyncDispatcher.OPERATION_EXECUTE.equals(normOp)) {
            isExecute = true;
        } else if (RolloverAsyncDispatcher.OPERATION_ROLLBACK.equals(normOp)) {
            isExecute = false;
        } else {
            throw new IllegalArgumentException("Unsupported rollover operation: " + operation);
        }

        PermissionScope scope = requireScope(
                ds,
                actorUserId,
                RegistrarLifecycleModels.PERM_ROLLOVER,
                isExecute
                        ? "You are not authorized to execute a Year-End Rollover."
                        : "You are not authorized to roll back a Year-End Rollover.");

        JdbcClient jdbc = JdbcClient.create(ds);
        String status = jdbc.sql("SELECT status FROM dbo.rollover_runs WHERE id = ?")
                .param(runId)
                .query(String.class)
                .optional()
                .orElseThrow(() -> new IllegalArgumentException("Rollover run not found."));

        if (isExecute && !RolloverRunStatus.PREVIEW.dbValue().equalsIgnoreCase(status)) {
            throw new IllegalStateException("Only a preview rollover run can be executed.");
        }
        if (!isExecute && !RolloverRunStatus.EXECUTED.dbValue().equalsIgnoreCase(status)) {
            throw new IllegalStateException("Only an executed rollover run can be rolled back.");
        }

        if (!scope.districtWide()) {
            List<Long> runSchools = jdbc.sql("""
                    SELECT DISTINCT from_school_id
                    FROM dbo.rollover_student_decisions
                    WHERE rollover_run_id = ?
                    """)
                    .param(runId)
                    .query(Long.class)
                    .list();
            for (Long schoolId : runSchools) {
                if (schoolId != null && !scope.allowsSchool(schoolId)) {
                    throw new RegistrarAccessDeniedException(
                            "Rollover run includes students outside your school scope.");
                }
            }
        }

        return loadRunSummaryById(jdbc, runId, scope);
    }

    /**
     * Checks whether {@code runId} currently has {@code expectedStatus} (used by background worker
     * retry handlers to recognize an already-committed run as an idempotent no-op).
     */
    public boolean isRolloverRunInStatus(DataSource ds, long runId, RolloverRunStatus expectedStatus) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(expectedStatus, "expectedStatus");
        return JdbcClient.create(ds)
                .sql("SELECT status FROM dbo.rollover_runs WHERE id = ?")
                .param(runId)
                .query(String.class)
                .optional()
                .map(s -> expectedStatus.dbValue().equalsIgnoreCase(s))
                .orElse(false);
    }

    public RolloverRunSummary executeRolloverRun(DataSource ds, long actorUserId, long runId) {
        Objects.requireNonNull(ds, "ds");
        PermissionScope scope = requireScope(ds, actorUserId, RegistrarLifecycleModels.PERM_ROLLOVER,
                "You are not authorized to execute a Year-End Rollover.");

        return runLockedAuditedTransaction(ds, actorUserId, "registrar:rollover:" + runId, rolloverLockSeconds, jdbc -> {
            record RunMeta(long sourceYearId, long targetYearId, String status) {}
            RunMeta run = jdbc.sql("""
                    SELECT source_school_year_id, target_school_year_id, status
                    FROM dbo.rollover_runs
                    WHERE id = ?
                    """)
                    .param(runId)
                    .query((rs, n) -> new RunMeta(
                            rs.getLong("source_school_year_id"),
                            rs.getLong("target_school_year_id"),
                            rs.getString("status")))
                    .optional()
                    .orElseThrow(() -> new IllegalArgumentException("Rollover run not found."));

            if (!RolloverRunStatus.PREVIEW.dbValue().equalsIgnoreCase(run.status())) {
                throw new IllegalStateException("Only a preview rollover run can be executed.");
            }

            LocalDate targetStartDate = jdbc.sql("SELECT starts_on FROM dbo.school_years WHERE id = ?")
                    .param(run.targetYearId())
                    .query((rs, n) -> rs.getDate(1).toLocalDate())
                    .optional()
                    .orElseThrow(() -> new IllegalStateException("Target school year not found."));

            record DecisionWork(long id, long studentId, long fromSchoolId, String fromGrade, String action,
                                Long targetSchoolId, String targetGrade, boolean applied) {}
            List<DecisionWork> decisions = jdbc.sql("""
                    SELECT id, student_id, from_school_id, from_grade, action, target_school_id, target_grade, applied
                    FROM dbo.rollover_student_decisions
                    WHERE rollover_run_id = ?
                    ORDER BY id
                    """)
                    .param(runId)
                    .query((rs, n) -> {
                        long tgtSchool = rs.getLong("target_school_id");
                        boolean tgtNull = rs.wasNull();
                        return new DecisionWork(
                                rs.getLong("id"),
                                rs.getLong("student_id"),
                                rs.getLong("from_school_id"),
                                rs.getString("from_grade"),
                                rs.getString("action"),
                                tgtNull ? null : tgtSchool,
                                rs.getString("target_grade"),
                                rs.getBoolean("applied"));
                    })
                    .list();

            int totalDecisions = decisions.size();
            int totalChunks = totalDecisions == 0 ? 0 : ((totalDecisions + ROLLOVER_BATCH_SIZE - 1) / ROLLOVER_BATCH_SIZE);
            int appliedCount = 0;

            for (int offset = 0, chunkIdx = 1; offset < totalDecisions; offset += ROLLOVER_BATCH_SIZE, chunkIdx++) {
                int end = Math.min(offset + ROLLOVER_BATCH_SIZE, totalDecisions);
                List<DecisionWork> chunk = decisions.subList(offset, end);
                int chunkApplied = 0;

                for (DecisionWork dec : chunk) {
                    if (!scope.allowsSchool(dec.fromSchoolId())) {
                        throw new RegistrarAccessDeniedException("Rollover run includes students outside your school scope.");
                    }
                    if (dec.applied()) {
                        continue;
                    }

                    record StudentSnapshot(long schoolId, String gradeLevel, String status) {}
                    StudentSnapshot prev = jdbc.sql("""
                            SELECT school_id, grade_level, status
                            FROM dbo.students
                            WHERE id = ?
                            """)
                            .param(dec.studentId())
                            .query((rs, n) -> new StudentSnapshot(
                                    rs.getLong("school_id"),
                                    rs.getString("grade_level"),
                                    rs.getString("status")))
                            .single();

                    RolloverAction action = RolloverAction.fromDbValue(dec.action());
                    Long createdEnrollmentId = null;

                    switch (action) {
                        case PROMOTE, RETAIN -> {
                            long tgtSchoolId = dec.targetSchoolId() != null ? dec.targetSchoolId() : dec.fromSchoolId();
                            String tgtGrade = (dec.targetGrade() != null && !dec.targetGrade().isBlank())
                                    ? dec.targetGrade()
                                    : dec.fromGrade();

                            long existingTargetOpen = jdbc.sql("""
                                    SELECT COUNT(*)
                                    FROM dbo.enrollments
                                    WHERE student_id = ?
                                      AND school_year_id = ?
                                      AND is_primary = 1
                                      AND end_date IS NULL
                                    """)
                                    .params(dec.studentId(), run.targetYearId())
                                    .query(Long.class)
                                    .single();
                            if (existingTargetOpen > 0) {
                                throw new IllegalStateException(
                                        "Student " + dec.studentId() + " already has an open primary enrollment in the target school year.");
                            }

                            createdEnrollmentId = jdbc.sql("""
                                    INSERT INTO dbo.enrollments
                                        (student_id, school_id, school_year_id, grade_level, start_date, end_date,
                                         status, is_primary, enrollment_role, fte)
                                    VALUES (?, ?, ?, ?, ?, NULL, N'active', 1, N'home', 1.00);
                                    SELECT CAST(SCOPE_IDENTITY() AS BIGINT)
                                    """)
                                    .params(dec.studentId(), tgtSchoolId, run.targetYearId(), tgtGrade, Date.valueOf(targetStartDate))
                                    .query(Long.class)
                                    .single();

                            jdbc.sql("""
                                    UPDATE dbo.students
                                    SET school_id = ?,
                                        grade_level = ?,
                                        updated_at = SYSUTCDATETIME()
                                    WHERE id = ?
                                    """)
                                    .params(tgtSchoolId, tgtGrade, dec.studentId())
                                    .update();
                        }
                        case GRADUATE -> jdbc.sql("""
                                UPDATE dbo.students
                                SET status = N'graduated',
                                    updated_at = SYSUTCDATETIME()
                                WHERE id = ?
                                """)
                                .param(dec.studentId())
                                .update();
                        case TRANSFER_OUT -> jdbc.sql("""
                                UPDATE dbo.students
                                SET status = N'inactive',
                                    updated_at = SYSUTCDATETIME()
                                WHERE id = ?
                                """)
                                .param(dec.studentId())
                                .update();
                        case SUMMER_HOLD -> {
                            // Student record intentionally left untouched during summer hold.
                        }
                    }

                    jdbc.sql("""
                            UPDATE dbo.rollover_student_decisions
                            SET created_enrollment_id = ?,
                                previous_student_school_id = ?,
                                previous_student_grade = ?,
                                previous_student_status = ?,
                                applied = 1,
                                updated_at = SYSUTCDATETIME()
                            WHERE id = ?
                            """)
                            .params(
                                    nullableBigint(createdEnrollmentId),
                                    prev.schoolId(),
                                    nullableText(prev.gradeLevel()),
                                    nullableText(prev.status()),
                                    dec.id())
                            .update();
                    chunkApplied++;
                    appliedCount++;
                }

                log.info(
                        "Rollover execute runId={} chunk {}/{}: applied={} cumulative={}/{}",
                        runId,
                        chunkIdx,
                        totalChunks,
                        chunkApplied,
                        appliedCount,
                        totalDecisions);
            }

            jdbc.sql("""
                    UPDATE dbo.rollover_runs
                    SET status = N'executed',
                        executed_by_user_id = ?,
                        executed_at = SYSUTCDATETIME(),
                        updated_at = SYSUTCDATETIME()
                    WHERE id = ?
                    """)
                    .params(actorUserId, runId)
                    .update();

            log.info("Rollover execute completed runId={} totalApplied={}", runId, appliedCount);
            return loadRunSummaryById(jdbc, runId, scope);
        });
    }

    public RolloverRunSummary rollbackRolloverRun(DataSource ds, long actorUserId, long runId) {
        Objects.requireNonNull(ds, "ds");
        PermissionScope scope = requireScope(ds, actorUserId, RegistrarLifecycleModels.PERM_ROLLOVER,
                "You are not authorized to roll back a Year-End Rollover.");

        return runLockedAuditedTransaction(ds, actorUserId, "registrar:rollover:" + runId, rolloverLockSeconds, jdbc -> {
            String status = jdbc.sql("SELECT status FROM dbo.rollover_runs WHERE id = ?")
                    .param(runId)
                    .query(String.class)
                    .optional()
                    .orElseThrow(() -> new IllegalArgumentException("Rollover run not found."));
            if (!RolloverRunStatus.EXECUTED.dbValue().equalsIgnoreCase(status)) {
                throw new IllegalStateException("Only an executed rollover run can be rolled back.");
            }

            record AppliedDec(long id, long studentId, long fromSchoolId, Long createdEnrollmentId,
                              Long prevSchoolId, String prevGrade, String prevStatus) {}
            List<AppliedDec> applied = jdbc.sql("""
                    SELECT id, student_id, from_school_id, created_enrollment_id,
                           previous_student_school_id, previous_student_grade, previous_student_status
                    FROM dbo.rollover_student_decisions
                    WHERE rollover_run_id = ?
                      AND applied = 1
                    ORDER BY id DESC
                    """)
                    .param(runId)
                    .query((rs, n) -> {
                        long enrId = rs.getLong("created_enrollment_id");
                        boolean enrNull = rs.wasNull();
                        long prevSch = rs.getLong("previous_student_school_id");
                        boolean prevSchNull = rs.wasNull();
                        return new AppliedDec(
                                rs.getLong("id"),
                                rs.getLong("student_id"),
                                rs.getLong("from_school_id"),
                                enrNull ? null : enrId,
                                prevSchNull ? null : prevSch,
                                rs.getString("previous_student_grade"),
                                rs.getString("previous_student_status"));
                    })
                    .list();

            int totalApplied = applied.size();
            int totalChunks = totalApplied == 0 ? 0 : ((totalApplied + ROLLOVER_BATCH_SIZE - 1) / ROLLOVER_BATCH_SIZE);
            int revertedCount = 0;

            for (int offset = 0, chunkIdx = 1; offset < totalApplied; offset += ROLLOVER_BATCH_SIZE, chunkIdx++) {
                int end = Math.min(offset + ROLLOVER_BATCH_SIZE, totalApplied);
                List<AppliedDec> chunk = applied.subList(offset, end);
                int chunkReverted = 0;

                for (AppliedDec dec : chunk) {
                    if (!scope.allowsSchool(dec.fromSchoolId())) {
                        throw new RegistrarAccessDeniedException("Rollover run includes students outside your school scope.");
                    }
                    if (dec.createdEnrollmentId() != null) {
                        jdbc.sql("""
                                UPDATE dbo.enrollments
                                SET status = N'cancelled',
                                    end_date = start_date,
                                    is_primary = 0,
                                    updated_at = SYSUTCDATETIME()
                                WHERE id = ?
                                """)
                                .param(dec.createdEnrollmentId())
                                .update();
                    }

                    if (dec.prevSchoolId() != null || dec.prevStatus() != null) {
                        jdbc.sql("""
                                UPDATE dbo.students
                                SET school_id = COALESCE(?, school_id),
                                    grade_level = ?,
                                    status = COALESCE(?, status),
                                    updated_at = SYSUTCDATETIME()
                                WHERE id = ?
                                """)
                                .params(
                                        nullableBigint(dec.prevSchoolId()),
                                        nullableText(dec.prevGrade()),
                                        nullableText(dec.prevStatus()),
                                        dec.studentId())
                                .update();
                    }

                    jdbc.sql("""
                            UPDATE dbo.rollover_student_decisions
                            SET applied = 0,
                                updated_at = SYSUTCDATETIME()
                            WHERE id = ?
                            """)
                            .param(dec.id())
                            .update();
                    chunkReverted++;
                    revertedCount++;
                }

                log.info(
                        "Rollover rollback runId={} chunk {}/{}: reverted={} cumulative={}/{}",
                        runId,
                        chunkIdx,
                        totalChunks,
                        chunkReverted,
                        revertedCount,
                        totalApplied);
            }

            jdbc.sql("""
                    UPDATE dbo.rollover_runs
                    SET status = N'rolled_back',
                        rolled_back_by_user_id = ?,
                        rolled_back_at = SYSUTCDATETIME(),
                        updated_at = SYSUTCDATETIME()
                    WHERE id = ?
                    """)
                    .params(actorUserId, runId)
                    .update();

            log.info("Rollover rollback completed runId={} totalReverted={}", runId, revertedCount);
            return loadRunSummaryById(jdbc, runId, scope);
        });
    }

    // ---- MCL 380.1135 Records Transfer Requests ---------------------------------------------------------

    public RecordsTransferDashboard loadRecordsDashboard(
            DataSource ds,
            long actorUserId,
            String filterDirection,
            String filterStatus,
            Long filterSchoolId) {
        Objects.requireNonNull(ds, "ds");
        PermissionScope scope = requireScope(ds, actorUserId, RegistrarLifecycleModels.PERM_RECORDS_TRANSFER,
                "You are not authorized to access Records Transfer Requests.");
        if (filterSchoolId != null && !scope.allowsSchool(filterSchoolId)) {
            throw new RegistrarAccessDeniedException("You are not authorized to view records requests for that school.");
        }

        JdbcClient jdbc = JdbcClient.create(ds);
        List<SchoolOption> schools = loadSchools(jdbc, scope);
        LocalDate today = LocalDate.now(clock);

        StringBuilder sql = new StringBuilder("""
                SELECT r.id,
                       r.student_id,
                       s.first_name,
                       s.last_name,
                       s.sis_id,
                       r.school_id,
                       sc.name AS school_name,
                       r.direction,
                       r.partner_district_name,
                       r.partner_district_code,
                       r.partner_contact_email,
                       r.requested_date,
                       r.due_date,
                       r.completed_date,
                       r.status,
                       r.tracking_note
                FROM dbo.records_transfer_requests AS r
                JOIN dbo.schools AS sc ON sc.id = r.school_id
                LEFT JOIN dbo.students AS s ON s.id = r.student_id
                WHERE 1 = 1
                """);
        List<Object> params = new ArrayList<>();
        if (filterSchoolId != null) {
            sql.append(" AND r.school_id = ?");
            params.add(filterSchoolId);
        } else if (!scope.districtWide()) {
            appendInClause(sql, " AND r.school_id", scope.schoolIds(), params);
        }
        sql.append(" ORDER BY CASE WHEN r.status COLLATE DATABASE_DEFAULT = N'complete' THEN 1 ELSE 0 END, r.due_date ASC, r.id DESC");

        List<RecordsTransferRow> allRows = jdbc.sql(sql.toString())
                .params(params)
                .query((rs, n) -> mapRecordsTransferRow(rs, today))
                .list();

        int openInbound = 0;
        int openOutbound = 0;
        int overdueCount = 0;
        int completedCount = 0;
        for (RecordsTransferRow r : allRows) {
            if (RecordsRequestStatus.COMPLETE.dbValue().equalsIgnoreCase(r.status())) {
                completedCount++;
            } else {
                if (RecordsDirection.INBOUND.dbValue().equalsIgnoreCase(r.direction())) {
                    openInbound++;
                } else if (RecordsDirection.OUTBOUND.dbValue().equalsIgnoreCase(r.direction())) {
                    openOutbound++;
                }
                if (r.overdue()) {
                    overdueCount++;
                }
            }
        }

        String normDir = filterDirection == null || filterDirection.isBlank()
                ? null
                : filterDirection.strip().toLowerCase(Locale.ROOT);
        String normStatus = filterStatus == null || filterStatus.isBlank()
                ? null
                : filterStatus.strip().toLowerCase(Locale.ROOT);

        List<RecordsTransferRow> filtered = allRows.stream()
                .filter(r -> normDir == null || normDir.equalsIgnoreCase(r.direction()))
                .filter(r -> {
                    if (normStatus == null) {
                        return true;
                    }
                    if (RecordsRequestStatus.OVERDUE.dbValue().equals(normStatus)) {
                        return r.overdue();
                    }
                    return normStatus.equalsIgnoreCase(r.status());
                })
                .toList();

        return new RecordsTransferDashboard(schools, filtered, openInbound, openOutbound, overdueCount, completedCount, true);
    }

    public RecordsTransferRow createRecordsRequest(
            DataSource ds,
            long actorUserId,
            CreateRecordsRequestCommand command) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(command, "command");
        PermissionScope scope = requireScope(ds, actorUserId, RegistrarLifecycleModels.PERM_RECORDS_TRANSFER,
                "You are not authorized to create records transfer requests.");
        if (!scope.allowsSchool(command.schoolId())) {
            throw new RegistrarAccessDeniedException("You are not authorized to create records requests for that school.");
        }
        if (command.studentId() != null && !studentScopeService.canView(ds, actorUserId, command.studentId())) {
            throw new RegistrarAccessDeniedException("You are not authorized to reference that student.");
        }

        RecordsDirection direction = RecordsDirection.fromDbValue(command.direction());
        String partnerName = trimToNull(command.partnerDistrictName(), 200);
        if (partnerName == null) {
            throw new IllegalArgumentException("Partner district name is required.");
        }
        LocalDate requestedDate = command.requestedDate() != null ? command.requestedDate() : LocalDate.now(clock);
        LocalDate dueDate = requestedDate.plusDays(STATUTORY_RECORDS_DAYS);

        // MCL 380.1134 / 380.1135(5): hard-block outbound transfer requests for missing-child-flagged students
        // and persist an immediate law enforcement alert BEFORE throwing.
        if (direction == RecordsDirection.OUTBOUND && command.studentId() != null) {
            enforceNotMissingChildOrAlert(
                    ds,
                    actorUserId,
                    command.studentId(),
                    partnerName,
                    partnerName,
                    trimToNull(command.partnerContactEmail(), 240),
                    "Blocked outbound MCL 380.1135 records transfer request from " + partnerName + ".");
        }

        return runAuditedTransaction(ds, actorUserId, jdbc -> {
            ensureSchoolExists(jdbc, command.schoolId(), "School not found.");
            long requestId = jdbc.sql("""
                    INSERT INTO dbo.records_transfer_requests
                        (student_id, school_id, direction, partner_district_name, partner_district_code,
                         partner_contact_email, requested_date, due_date, status, tracking_note, created_by_user_id)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, N'requested', ?, ?);
                    SELECT CAST(SCOPE_IDENTITY() AS BIGINT)
                    """)
                    .params(
                            nullableBigint(command.studentId()),
                            command.schoolId(),
                            direction.dbValue(),
                            partnerName,
                            nullableText(trimToNull(command.partnerDistrictCode(), 32)),
                            nullableText(trimToNull(command.partnerContactEmail(), 200)),
                            Date.valueOf(requestedDate),
                            Date.valueOf(dueDate),
                            nullableText(trimToNull(command.trackingNote(), 1000)),
                            actorUserId)
                    .query(Long.class)
                    .single();
            return loadRecordsRequestById(jdbc, requestId, LocalDate.now(clock));
        });
    }

    public RecordsTransferRow advanceRecordsRequest(
            DataSource ds,
            long actorUserId,
            long requestId,
            String newStatus,
            String trackingNote) {
        return updateRecordsRequestStatus(ds, actorUserId, requestId, newStatus, null, trackingNote);
    }

    public RecordsTransferRow updateRecordsRequestStatus(
            DataSource ds,
            long actorUserId,
            long requestId,
            String newStatus,
            String trackingNote) {
        return updateRecordsRequestStatus(ds, actorUserId, requestId, newStatus, null, trackingNote);
    }

    public RecordsTransferRow updateRecordsRequestStatus(
            DataSource ds,
            long actorUserId,
            long requestId,
            String newStatus,
            LocalDate completedDateOverride,
            String trackingNote) {
        Objects.requireNonNull(ds, "ds");
        PermissionScope scope = requireScope(ds, actorUserId, RegistrarLifecycleModels.PERM_RECORDS_TRANSFER,
                "You are not authorized to update records transfer requests.");
        RecordsRequestStatus targetStatus = RecordsRequestStatus.fromDbValue(newStatus);
        LocalDate today = LocalDate.now(clock);

        record RequestTarget(Long studentId, long schoolId, String direction, String partnerName, String partnerEmail) {}
        RequestTarget existingReq = JdbcClient.create(ds).sql("""
                SELECT student_id, school_id, direction, partner_district_name, partner_contact_email
                FROM dbo.records_transfer_requests
                WHERE id = ?
                """)
                .param(requestId)
                .query((rs, n) -> {
                    long sid = rs.getLong("student_id");
                    boolean sidNull = rs.wasNull();
                    return new RequestTarget(
                            sidNull ? null : sid,
                            rs.getLong("school_id"),
                            rs.getString("direction"),
                            rs.getString("partner_district_name"),
                            rs.getString("partner_contact_email"));
                })
                .optional()
                .orElseThrow(() -> new IllegalArgumentException("Records transfer request not found."));
        if (!scope.allowsSchool(existingReq.schoolId())) {
            throw new RegistrarAccessDeniedException("You are not authorized to update records requests for that school.");
        }

        // MCL 380.1134 / 380.1135(5): hard-block transmitting ('sent') or completing an outbound transfer
        // when the student has an active missing-child hold. Alert is committed before throwing.
        boolean transmitsRecords = targetStatus == RecordsRequestStatus.SENT
                || (RecordsDirection.OUTBOUND.dbValue().equalsIgnoreCase(existingReq.direction())
                        && targetStatus == RecordsRequestStatus.COMPLETE);
        if (transmitsRecords && existingReq.studentId() != null) {
            String requesterName = trimToNull(existingReq.partnerName(), 240);
            if (requesterName == null) {
                requesterName = "External Records Requester";
            }
            enforceNotMissingChildOrAlert(
                    ds,
                    actorUserId,
                    existingReq.studentId(),
                    requesterName,
                    requesterName,
                    trimToNull(existingReq.partnerEmail(), 240),
                    "Blocked advancing records transfer request #" + requestId + " to '" + targetStatus.dbValue() + "'.");
        }

        return runAuditedTransaction(ds, actorUserId, jdbc -> {

            LocalDate effectiveCompleted = completedDateOverride != null
                    ? completedDateOverride
                    : (targetStatus == RecordsRequestStatus.COMPLETE ? today : null);
            Date completedDate = effectiveCompleted == null ? null : Date.valueOf(effectiveCompleted);
            if (trackingNote != null) {
                String cleanNote = trimToNull(trackingNote, 1000);
                jdbc.sql("""
                        UPDATE dbo.records_transfer_requests
                        SET status = ?,
                            completed_date = CASE WHEN ? IS NOT NULL THEN COALESCE(?, completed_date) ELSE NULL END,
                            tracking_note = ?,
                            updated_at = SYSUTCDATETIME()
                        WHERE id = ?
                        """)
                        .params(
                                targetStatus.dbValue(),
                                nullableDate(completedDate),
                                nullableDate(completedDate),
                                nullableText(cleanNote),
                                requestId)
                        .update();
            } else {
                jdbc.sql("""
                        UPDATE dbo.records_transfer_requests
                        SET status = ?,
                            completed_date = CASE WHEN ? IS NOT NULL THEN COALESCE(?, completed_date) ELSE NULL END,
                            updated_at = SYSUTCDATETIME()
                        WHERE id = ?
                        """)
                        .params(
                                targetStatus.dbValue(),
                                nullableDate(completedDate),
                                nullableDate(completedDate),
                                requestId)
                        .update();
            }
            return loadRecordsRequestById(jdbc, requestId, today);
        });
    }

    // ---- Holistic Transfer-Out / Withdraw Wizard --------------------------------------------------------

    public WithdrawWizardSnapshot loadWithdrawWizard(DataSource ds, long actorUserId, long studentId) {
        Objects.requireNonNull(ds, "ds");
        if (!canViewStudent(ds, actorUserId, studentId)) {
            throw new RegistrarAccessDeniedException("You are not authorized to view this student's withdrawal profile.");
        }

        JdbcClient jdbc = JdbcClient.create(ds);
        record StudentCore(long id, String studentName, String localId, String stateId, String gradeLevel,
                           long schoolId, String schoolName, String status) {}
        StudentCore stu = jdbc.sql("""
                SELECT s.id,
                       s.first_name,
                       s.last_name,
                       s.sis_id,
                       COALESCE(NULLIF(LTRIM(RTRIM(s.state_student_id)), N''), s.uic) AS state_id,
                       s.grade_level,
                       s.school_id,
                       sc.name AS school_name,
                       s.status
                FROM dbo.students AS s
                JOIN dbo.schools AS sc ON sc.id = s.school_id
                WHERE s.id = ?
                """)
                .param(studentId)
                .query((rs, n) -> new StudentCore(
                        rs.getLong("id"),
                        (rs.getString("first_name") + " " + rs.getString("last_name")).strip(),
                        rs.getString("sis_id"),
                        rs.getString("state_id"),
                        rs.getString("grade_level"),
                        rs.getLong("school_id"),
                        rs.getString("school_name"),
                        rs.getString("status")))
                .optional()
                .orElseThrow(() -> new IllegalArgumentException("Student not found."));

        record ActiveEnr(long id, LocalDate startDate) {}
        ActiveEnr activeEnrollment = jdbc.sql("""
                SELECT TOP (1) id, start_date
                FROM dbo.enrollments
                WHERE student_id = ?
                  AND end_date IS NULL
                ORDER BY is_primary DESC, start_date DESC, id DESC
                """)
                .param(studentId)
                .query((rs, n) -> new ActiveEnr(rs.getLong("id"), rs.getDate("start_date").toLocalDate()))
                .optional()
                .orElse(null);

        int activeSectionCount = jdbc.sql("""
                SELECT COUNT(*)
                FROM dbo.student_schedules
                WHERE student_id = ?
                  AND status COLLATE DATABASE_DEFAULT = N'active'
                  AND end_date IS NULL
                """)
                .param(studentId)
                .query(Integer.class)
                .single();

        int unreturnedAssetCount = 0;
        int assetReplacementTotalCents = 0;
        List<String> unreturnedAssetLabels = new ArrayList<>();

        Optional<WithdrawalGuardSummary> guardSummary = assetGuard != null
                ? assetGuard.previewWithdrawalGuard(ds, studentId)
                : Optional.empty();
        if (guardSummary.isPresent()) {
            WithdrawalGuardSummary summary = guardSummary.get();
            unreturnedAssetCount = summary.allUnreturned().size();
            assetReplacementTotalCents = summary.totalReplacementCents();
            for (GuardAssetItem item : summary.allUnreturned()) {
                unreturnedAssetLabels.add(formatAssetLabel(item.category(), item.assetTag(), item.modelDisplay()));
            }
        } else {
            record AssetRow(String category, String assetTag, String modelName, int replacementCents) {}
            List<AssetRow> openAssets = jdbc.sql("""
                    SELECT a.category, a.asset_tag, am.model_name, am.default_replacement_cost_cents
                    FROM dbo.asset_assignments AS aa
                    JOIN dbo.assets AS a ON a.id = aa.asset_id
                    JOIN dbo.asset_models AS am ON am.id = a.model_id
                    WHERE aa.student_id = ?
                      AND aa.returned_at IS NULL
                    ORDER BY aa.checked_out_at DESC, aa.id DESC
                    """)
                    .param(studentId)
                    .query((rs, n) -> new AssetRow(
                            rs.getString("category"),
                            rs.getString("asset_tag"),
                            rs.getString("model_name"),
                            rs.getInt("default_replacement_cost_cents")))
                    .list();
            unreturnedAssetCount = openAssets.size();
            for (AssetRow row : openAssets) {
                assetReplacementTotalCents += Math.max(0, row.replacementCents());
                unreturnedAssetLabels.add(formatAssetLabel(row.category(), row.assetTag(), row.modelName()));
            }
        }

        BigDecimal openObligations = jdbc.sql("""
                SELECT COALESCE(SUM(remaining_balance), 0.00)
                FROM dbo.fee_student_obligations
                WHERE student_id = ?
                  AND status COLLATE DATABASE_DEFAULT IN (N'open', N'partially_paid')
                """)
                .param(studentId)
                .query(BigDecimal.class)
                .single();
        if (openObligations.compareTo(BigDecimal.ZERO) == 0) {
            BigDecimal accountBalance = jdbc.sql("""
                    SELECT COALESCE(current_balance, 0.00)
                    FROM dbo.fee_student_accounts
                    WHERE student_id = ?
                    """)
                    .param(studentId)
                    .query(BigDecimal.class)
                    .optional()
                    .orElse(BigDecimal.ZERO);
            if (accountBalance.compareTo(BigDecimal.ZERO) > 0) {
                openObligations = accountBalance;
            }
        }
        int openFeeBalanceCents = dollarsToCents(openObligations);

        long cafeteriaCentsLong = jdbc.sql("""
                SELECT COALESCE(SUM(balance_cents), 0)
                FROM dbo.cafeteria_accounts
                WHERE student_id = ?
                  AND account_type COLLATE DATABASE_DEFAULT = N'student'
                """)
                .param(studentId)
                .query(Long.class)
                .single();
        int cafeteriaBalanceCents = Math.toIntExact(cafeteriaCentsLong);

        boolean hasActiveSpedPlan = jdbc.sql("""
                SELECT COUNT(*)
                FROM dbo.support_plans
                WHERE student_id = ?
                  AND status COLLATE DATABASE_DEFAULT = N'active'
                """)
                .param(studentId)
                .query(Integer.class)
                .single() > 0;

        boolean hasActiveHealthAlert = jdbc.sql("""
                SELECT COUNT(*)
                FROM dbo.health_alerts
                WHERE student_id = ?
                  AND active = 1
                """)
                .param(studentId)
                .query(Integer.class)
                .single() > 0;

        LocalDate today = LocalDate.now(clock);
        boolean hasActiveTransportAssignment = jdbc.sql("""
                SELECT COUNT(*)
                FROM dbo.student_transport_assignments
                WHERE student_id = ?
                  AND active = 1
                  AND (effective_to IS NULL OR effective_to >= ?)
                """)
                .params(studentId, Date.valueOf(today))
                .query(Integer.class)
                .single() > 0;

        boolean canWithdraw = studentScopeService.canEdit(ds, actorUserId, studentId)
                && studentScopeService.canRecordEnrollmentAtSchool(ds, actorUserId, stu.schoolId());
        boolean canExport = canExportCa60(ds, actorUserId);
        boolean canCreateReq = canManageRecordsTransfer(ds, actorUserId);

        return new WithdrawWizardSnapshot(
                stu.id(),
                stu.studentName(),
                stu.localId(),
                stu.stateId(),
                stu.gradeLevel(),
                stu.schoolId(),
                stu.schoolName(),
                stu.status(),
                activeEnrollment != null ? activeEnrollment.id() : null,
                activeEnrollment != null ? activeEnrollment.startDate() : null,
                activeSectionCount,
                unreturnedAssetCount,
                assetReplacementTotalCents,
                unreturnedAssetLabels,
                openFeeBalanceCents,
                cafeteriaBalanceCents,
                hasActiveSpedPlan,
                hasActiveHealthAlert,
                hasActiveTransportAssignment,
                canWithdraw,
                canExport,
                canCreateReq);
    }

    public HolisticWithdrawResult executeHolisticWithdraw(
            DataSource ds,
            long actorUserId,
            long studentId,
            HolisticWithdrawCommand command) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(command, "command");
        if (!studentScopeService.canEdit(ds, actorUserId, studentId)) {
            throw new RegistrarAccessDeniedException("You are not authorized to withdraw this student.");
        }

        LocalDate exitDate = command.exitDate() != null ? command.exitDate() : LocalDate.now(clock);
        String exitCode = trimToNull(command.exitCode(), 10);
        if (exitCode == null) {
            throw new IllegalArgumentException("State exit code is required for withdrawal.");
        }
        String destinationDistrictName = trimToNull(command.destinationDistrictName(), 200);
        if (command.createOutboundRecordsRequest() && destinationDistrictName == null) {
            throw new IllegalArgumentException("Destination district name is required to create an outbound records request.");
        }

        if (command.createOutboundRecordsRequest()) {
            enforceNotMissingChildOrAlert(
                    ds,
                    actorUserId,
                    studentId,
                    destinationDistrictName,
                    destinationDistrictName,
                    trimToNull(command.destinationContactEmail(), 240),
                    "Blocked outbound transfer request during withdrawal for " + destinationDistrictName + ".");
        }

        record TxOutcome(int droppedSections, Long recordsRequestId, boolean fallbackAssetsFlagged) {}
        TxOutcome outcome = runLockedAuditedTransaction(
                ds, actorUserId, "enrollment:student:" + studentId, WITHDRAW_LOCK_SECONDS, jdbc -> {
                    Long schoolId = jdbc.sql("SELECT school_id FROM dbo.students WHERE id = ?")
                            .param(studentId)
                            .query(Long.class)
                            .optional()
                            .orElseThrow(() -> new IllegalArgumentException("Student not found."));
                    if (!studentScopeService.canRecordEnrollmentAtSchool(ds, actorUserId, schoolId)) {
                        throw new RegistrarAccessDeniedException("You lack enrollment-code permission for this student's school.");
                    }

                    // Validate exitDate against open enrollment start_date(s).
                    List<LocalDate> openStartDates = jdbc.sql("""
                            SELECT start_date
                            FROM dbo.enrollments
                            WHERE student_id = ?
                              AND end_date IS NULL
                            """)
                            .param(studentId)
                            .query((rs, n) -> rs.getDate("start_date").toLocalDate())
                            .list();
                    for (LocalDate start : openStartDates) {
                        if (exitDate.isBefore(start)) {
                            throw new IllegalArgumentException(
                                    "Exit date " + exitDate + " cannot precede open enrollment start date " + start + ".");
                        }
                    }

                    jdbc.sql("""
                            UPDATE dbo.enrollments
                            SET end_date = ?,
                                exit_code = ?,
                                status = N'withdrawn',
                                updated_at = SYSUTCDATETIME()
                            WHERE student_id = ?
                              AND end_date IS NULL
                            """)
                            .params(Date.valueOf(exitDate), exitCode, studentId)
                            .update();

                    int droppedSections = 0;
                    if (command.dropActiveSections()) {
                        droppedSections = jdbc.sql("""
                                UPDATE dbo.student_schedules
                                SET status = N'dropped',
                                    end_date = CASE WHEN ? < start_date THEN start_date ELSE ? END,
                                    updated_at = SYSUTCDATETIME()
                                WHERE student_id = ?
                                  AND status COLLATE DATABASE_DEFAULT = N'active'
                                  AND end_date IS NULL
                                """)
                                .params(Date.valueOf(exitDate), Date.valueOf(exitDate), studentId)
                                .update();
                    }

                    jdbc.sql("""
                            UPDATE dbo.students
                            SET status = N'withdrawn',
                                updated_at = SYSUTCDATETIME()
                            WHERE id = ?
                            """)
                            .param(studentId)
                            .update();

                    Long recordsRequestId = null;
                    if (command.createOutboundRecordsRequest()) {
                        LocalDate dueDate = exitDate.plusDays(STATUTORY_RECORDS_DAYS);
                        recordsRequestId = jdbc.sql("""
                                INSERT INTO dbo.records_transfer_requests
                                    (student_id, school_id, direction, partner_district_name, partner_district_code,
                                     partner_contact_email, requested_date, due_date, status, tracking_note, created_by_user_id)
                                VALUES (?, ?, N'outbound', ?, ?, ?, ?, ?, N'requested', ?, ?);
                                SELECT CAST(SCOPE_IDENTITY() AS BIGINT)
                                """)
                                .params(
                                        studentId,
                                        schoolId,
                                        destinationDistrictName,
                                        nullableText(trimToNull(command.destinationDistrictCode(), 32)),
                                        nullableText(trimToNull(command.destinationContactEmail(), 200)),
                                        Date.valueOf(exitDate),
                                        Date.valueOf(dueDate),
                                        nullableText(trimToNull(command.note(), 1000)),
                                        actorUserId)
                                .query(Long.class)
                                .single();
                    }

                    boolean fallbackAssetsFlagged = false;
                    if (command.flagUnreturnedAssets() && assetGuard == null) {
                        int updatedAssets = jdbc.sql("""
                                UPDATE dbo.asset_assignments
                                SET clearance_status = N'withdrawn_unreturned',
                                    clearance_flagged_at = SYSUTCDATETIME(),
                                    updated_at = SYSUTCDATETIME()
                                WHERE student_id = ?
                                  AND returned_at IS NULL
                                  AND clearance_status COLLATE DATABASE_DEFAULT <> N'withdrawn_unreturned'
                                """)
                                .param(studentId)
                                .update();
                        fallbackAssetsFlagged = updatedAssets > 0;
                    }

                    return new TxOutcome(droppedSections, recordsRequestId, fallbackAssetsFlagged);
                });

        boolean assetsFlagged = outcome.fallbackAssetsFlagged();
        if (command.flagUnreturnedAssets() && assetGuard != null) {
            assetsFlagged = assetGuard.onStudentWithdrawn(ds, actorUserId, studentId) > 0;
        }

        StringBuilder summary = new StringBuilder("Student withdrawn effective ")
                .append(exitDate)
                .append(" (exit code ")
                .append(exitCode)
                .append(")");
        if (outcome.droppedSections() > 0) {
            summary.append("; dropped ").append(outcome.droppedSections()).append(" active section(s)");
        }
        if (assetsFlagged) {
            summary.append("; flagged unreturned equipment for clearance");
        }
        if (outcome.recordsRequestId() != null) {
            summary.append("; opened 14-day outbound records request #").append(outcome.recordsRequestId());
        }
        summary.append(".");

        return new HolisticWithdrawResult(
                studentId,
                outcome.droppedSections(),
                assetsFlagged,
                outcome.recordsRequestId(),
                summary.toString());
    }

    // ---- MCL 380.1134 Missing-Child Tagging, Cancellation & Law Enforcement Alerts ----------------------

    public MissingChildFlagRow flagMissingChild(
            DataSource ds,
            long actorUserId,
            long studentId,
            String lawEnforcementAgency,
            String agencyPhone,
            String caseReference,
            LocalDate flaggedOn) {
        return flagMissingChild(
                ds,
                actorUserId,
                new FlagMissingChildCommand(studentId, lawEnforcementAgency, agencyPhone, caseReference, flaggedOn));
    }

    public MissingChildFlagRow flagMissingChild(
            DataSource ds,
            long actorUserId,
            FlagMissingChildCommand command) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(command, "command");
        PermissionScope scope = requireScope(ds, actorUserId, RegistrarLifecycleModels.PERM_MISSING_CHILD_MANAGE,
                "You are not authorized to manage missing-child record holds.");
        if (!studentScopeService.canView(ds, actorUserId, command.studentId())) {
            throw new RegistrarAccessDeniedException("You are not authorized to access that student.");
        }

        String agency = trimToNull(command.lawEnforcementAgency(), 200);
        String phone = trimToNull(command.agencyPhone(), 40);
        String caseRef = trimToNull(command.caseReference(), 120);
        if (agency == null) {
            throw new IllegalArgumentException("Law enforcement agency is required.");
        }
        if (phone == null) {
            throw new IllegalArgumentException("Agency phone number is required.");
        }
        if (caseRef == null) {
            throw new IllegalArgumentException("Law enforcement case reference is required.");
        }
        LocalDate flaggedOn = command.flaggedOn() != null ? command.flaggedOn() : LocalDate.now(clock);
        LocalDate today = LocalDate.now(clock);

        return runAuditedTransaction(ds, actorUserId, jdbc -> {
            Long schoolId = jdbc.sql("SELECT school_id FROM dbo.students WHERE id = ?")
                    .param(command.studentId())
                    .query(Long.class)
                    .optional()
                    .orElseThrow(() -> new IllegalArgumentException("Student not found."));
            if (!scope.allowsSchool(schoolId)) {
                throw new RegistrarAccessDeniedException("You are not authorized to flag students at that school.");
            }
            int activeCount = jdbc.sql("""
                    SELECT COUNT(*)
                    FROM dbo.student_missing_child_flags
                    WHERE student_id = ?
                      AND status COLLATE DATABASE_DEFAULT = N'active'
                    """)
                    .param(command.studentId())
                    .query(Integer.class)
                    .single();
            if (activeCount > 0) {
                throw new IllegalStateException("An active MCL 380.1134 missing-child hold already exists for this student.");
            }

            long flagId = jdbc.sql("""
                    INSERT INTO dbo.student_missing_child_flags
                        (student_id, law_enforcement_agency, agency_phone, case_reference,
                         flagged_on, status, recorded_by_user_id)
                    VALUES (?, ?, ?, ?, ?, N'active', ?);
                    SELECT CAST(SCOPE_IDENTITY() AS BIGINT)
                    """)
                    .params(command.studentId(), agency, phone, caseRef, Date.valueOf(flaggedOn), actorUserId)
                    .query(Long.class)
                    .single();
            return loadMissingChildFlagById(jdbc, flagId, today);
        });
    }

    public MissingChildFlagRow cancelMissingChildFlag(
            DataSource ds,
            long actorUserId,
            long flagId,
            LocalDate cancellationReceivedOn) {
        Objects.requireNonNull(ds, "ds");
        PermissionScope scope = requireScope(ds, actorUserId, RegistrarLifecycleModels.PERM_MISSING_CHILD_MANAGE,
                "You are not authorized to cancel missing-child record holds.");
        LocalDate today = LocalDate.now(clock);
        LocalDate cancelDate = cancellationReceivedOn != null ? cancellationReceivedOn : today;
        LocalDate removalDueOn = cancelDate.plusDays(MISSING_CHILD_REMOVAL_DAYS);

        return runAuditedTransaction(ds, actorUserId, jdbc -> {
            record FlagMeta(long schoolId, String status) {}
            FlagMeta meta = jdbc.sql("""
                    SELECT s.school_id, f.status
                    FROM dbo.student_missing_child_flags AS f
                    JOIN dbo.students AS s ON s.id = f.student_id
                    WHERE f.id = ?
                    """)
                    .param(flagId)
                    .query((rs, n) -> new FlagMeta(rs.getLong("school_id"), rs.getString("status")))
                    .optional()
                    .orElseThrow(() -> new IllegalArgumentException("Missing-child hold not found."));
            if (!scope.allowsSchool(meta.schoolId())) {
                throw new RegistrarAccessDeniedException("You are not authorized to cancel holds for that school.");
            }
            if (!MissingChildFlagStatus.ACTIVE.dbValue().equalsIgnoreCase(meta.status())) {
                throw new IllegalStateException("Only an active missing-child hold can be cancelled.");
            }

            jdbc.sql("""
                    UPDATE dbo.student_missing_child_flags
                    SET status = N'cancelled_pending_removal',
                        cancellation_received_on = ?,
                        removal_due_on = ?,
                        updated_at = SYSUTCDATETIME()
                    WHERE id = ?
                    """)
                    .params(Date.valueOf(cancelDate), Date.valueOf(removalDueOn), flagId)
                    .update();
            return loadMissingChildFlagById(jdbc, flagId, today);
        });
    }

    public MissingChildFlagRow completeMissingChildRemoval(
            DataSource ds,
            long actorUserId,
            long flagId,
            LocalDate removedOn) {
        Objects.requireNonNull(ds, "ds");
        PermissionScope scope = requireScope(ds, actorUserId, RegistrarLifecycleModels.PERM_MISSING_CHILD_MANAGE,
                "You are not authorized to complete missing-child tag removal.");
        LocalDate today = LocalDate.now(clock);
        LocalDate effectiveRemovedOn = removedOn != null ? removedOn : today;

        return runAuditedTransaction(ds, actorUserId, jdbc -> {
            record FlagMeta(long schoolId, String status) {}
            FlagMeta meta = jdbc.sql("""
                    SELECT s.school_id, f.status
                    FROM dbo.student_missing_child_flags AS f
                    JOIN dbo.students AS s ON s.id = f.student_id
                    WHERE f.id = ?
                    """)
                    .param(flagId)
                    .query((rs, n) -> new FlagMeta(rs.getLong("school_id"), rs.getString("status")))
                    .optional()
                    .orElseThrow(() -> new IllegalArgumentException("Missing-child hold not found."));
            if (!scope.allowsSchool(meta.schoolId())) {
                throw new RegistrarAccessDeniedException("You are not authorized to remove holds for that school.");
            }
            if (!MissingChildFlagStatus.CANCELLED_PENDING_REMOVAL.dbValue().equalsIgnoreCase(meta.status())) {
                throw new IllegalStateException(
                        "A missing-child hold must receive law enforcement cancellation before tag removal can be completed.");
            }

            jdbc.sql("""
                    UPDATE dbo.student_missing_child_flags
                    SET status = N'removed',
                        removed_on = ?,
                        updated_at = SYSUTCDATETIME()
                    WHERE id = ?
                    """)
                    .params(Date.valueOf(effectiveRemovedOn), flagId)
                    .update();
            return loadMissingChildFlagById(jdbc, flagId, today);
        });
    }

    public boolean hasActiveMissingChildFlag(DataSource ds, long studentId) {
        Objects.requireNonNull(ds, "ds");
        if (studentId <= 0) {
            return false;
        }
        Integer count = JdbcClient.create(ds).sql("""
                SELECT COUNT(*)
                FROM dbo.student_missing_child_flags
                WHERE student_id = ?
                  AND status COLLATE DATABASE_DEFAULT = N'active'
                """)
                .param(studentId)
                .query(Integer.class)
                .single();
        return count != null && count > 0;
    }

    public List<MissingChildFlagRow> listActiveMissingChildFlags(DataSource ds, long actorUserId) {
        return listMissingChildFlagsByStatuses(ds, actorUserId, List.of(MissingChildFlagStatus.ACTIVE.dbValue()));
    }

    public List<MissingChildFlagRow> listMissingChildFlags(DataSource ds, long actorUserId) {
        return listMissingChildFlagsByStatuses(
                ds,
                actorUserId,
                List.of(MissingChildFlagStatus.ACTIVE.dbValue(), MissingChildFlagStatus.CANCELLED_PENDING_REMOVAL.dbValue()));
    }

    private List<MissingChildFlagRow> listMissingChildFlagsByStatuses(
            DataSource ds, long actorUserId, List<String> statuses) {
        Objects.requireNonNull(ds, "ds");
        PermissionScope scope = requireScope(ds, actorUserId, RegistrarLifecycleModels.PERM_MISSING_CHILD_MANAGE,
                "You are not authorized to view missing-child record holds.");
        LocalDate today = LocalDate.now(clock);

        StringBuilder sql = new StringBuilder("""
                SELECT f.id,
                       f.student_id,
                       s.first_name,
                       s.last_name,
                       s.sis_id,
                       s.school_id,
                       sc.name AS school_name,
                       f.law_enforcement_agency,
                       f.agency_phone,
                       f.case_reference,
                       f.flagged_on,
                       f.status,
                       f.cancellation_received_on,
                       f.removal_due_on,
                       f.removed_on
                FROM dbo.student_missing_child_flags AS f
                JOIN dbo.students AS s ON s.id = f.student_id
                JOIN dbo.schools AS sc ON sc.id = s.school_id
                WHERE f.status COLLATE DATABASE_DEFAULT IN (
                """);
        List<Object> params = new ArrayList<>();
        for (int i = 0; i < statuses.size(); i++) {
            if (i > 0) {
                sql.append(", ");
            }
            sql.append("?");
            params.add(statuses.get(i));
        }
        sql.append(")");
        if (!scope.districtWide()) {
            appendInClause(sql, " AND s.school_id", scope.schoolIds(), params);
        }
        sql.append(" ORDER BY CASE WHEN f.status COLLATE DATABASE_DEFAULT = N'active' THEN 0 ELSE 1 END, f.flagged_on DESC, f.id DESC");

        return JdbcClient.create(ds).sql(sql.toString())
                .params(params)
                .query((rs, n) -> mapMissingChildFlagRow(rs, today))
                .list();
    }

    public List<MissingChildAlertRow> listMissingChildAlerts(DataSource ds, long actorUserId) {
        Objects.requireNonNull(ds, "ds");
        PermissionScope scope = requireScope(ds, actorUserId, RegistrarLifecycleModels.PERM_MISSING_CHILD_MANAGE,
                "You are not authorized to view missing-child transfer alerts.");

        StringBuilder sql = new StringBuilder("""
                SELECT a.id,
                       a.flag_id,
                       a.student_id,
                       s.first_name,
                       s.last_name,
                       s.sis_id,
                       f.law_enforcement_agency,
                       f.agency_phone,
                       f.case_reference,
                       a.requester_name,
                       a.requester_school,
                       a.requester_contact,
                       a.requested_at,
                       a.law_enforcement_notified_at,
                       a.notes
                FROM dbo.missing_child_request_alerts AS a
                JOIN dbo.student_missing_child_flags AS f ON f.id = a.flag_id
                JOIN dbo.students AS s ON s.id = a.student_id
                WHERE 1 = 1
                """);
        List<Object> params = new ArrayList<>();
        if (!scope.districtWide()) {
            appendInClause(sql, " AND s.school_id", scope.schoolIds(), params);
        }
        sql.append(" ORDER BY a.requested_at DESC, a.id DESC");

        return JdbcClient.create(ds).sql(sql.toString())
                .params(params)
                .query((rs, n) -> {
                    Timestamp reqTs = rs.getTimestamp("requested_at");
                    Timestamp notifTs = rs.getTimestamp("law_enforcement_notified_at");
                    String studentName = ((rs.getString("first_name") == null ? "" : rs.getString("first_name"))
                            + " " + (rs.getString("last_name") == null ? "" : rs.getString("last_name"))).strip();
                    return new MissingChildAlertRow(
                            rs.getLong("id"),
                            rs.getLong("flag_id"),
                            rs.getLong("student_id"),
                            studentName,
                            rs.getString("sis_id"),
                            rs.getString("law_enforcement_agency"),
                            rs.getString("agency_phone"),
                            rs.getString("case_reference"),
                            rs.getString("requester_name"),
                            rs.getString("requester_school"),
                            rs.getString("requester_contact"),
                            reqTs == null ? null : reqTs.toInstant(),
                            notifTs == null ? null : notifTs.toInstant(),
                            rs.getString("notes"));
                })
                .list();
    }

    // ---- MCL 380.1135(1)-(4) 30/60-Day Student Identity Verification ------------------------------------

    public IdentityVerificationRow recordIdentityVerification(
            DataSource ds,
            long actorUserId,
            RecordIdentityVerificationCommand command) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(command, "command");
        PermissionScope scope = requireAnyScope(
                ds,
                actorUserId,
                "You are not authorized to record MCL 380.1135 student identity verifications.",
                RegistrarLifecycleModels.PERM_RECORDS_TRANSFER,
                RegistrarLifecycleModels.PERM_MISSING_CHILD_MANAGE);
        if (!studentScopeService.canView(ds, actorUserId, command.studentId())) {
            throw new RegistrarAccessDeniedException("You are not authorized to access that student.");
        }

        IdentityProofKind proofKind = IdentityProofKind.fromDbValue(command.proofKind());
        LocalDate today = LocalDate.now(clock);

        return runAuditedTransaction(ds, actorUserId, jdbc -> {
            Long schoolId = jdbc.sql("SELECT school_id FROM dbo.students WHERE id = ?")
                    .param(command.studentId())
                    .query(Long.class)
                    .optional()
                    .orElseThrow(() -> new IllegalArgumentException("Student not found."));
            if (!scope.allowsSchool(schoolId)) {
                throw new RegistrarAccessDeniedException("You are not authorized to record identity verification for that school.");
            }

            LocalDate enrollmentDate = command.enrollmentDate();
            if (enrollmentDate == null) {
                enrollmentDate = jdbc.sql("""
                        SELECT TOP (1) start_date
                        FROM dbo.enrollments
                        WHERE student_id = ?
                        ORDER BY start_date ASC, id ASC
                        """)
                        .param(command.studentId())
                        .query((rs, n) -> rs.getDate("start_date").toLocalDate())
                        .optional()
                        .orElse(today);
            }

            LocalDate thirtyDayDueOn = enrollmentDate.plusDays(IDENTITY_VERIFICATION_DAYS);
            LocalDate verifiedOn = proofKind == IdentityProofKind.PENDING
                    ? null
                    : (command.verifiedOn() != null ? command.verifiedOn() : today);
            Long verifiedBy = proofKind == IdentityProofKind.PENDING ? null : actorUserId;

            LocalDate firstNotice = command.firstNoticeSentOn();
            LocalDate secondNoticeDue = firstNotice != null
                    ? firstNotice.plusDays(IDENTITY_VERIFICATION_DAYS)
                    : thirtyDayDueOn.plusDays(IDENTITY_VERIFICATION_DAYS);
            LocalDate secondNoticeSent = command.secondNoticeSentOn();
            LocalDate referralOn = command.lawEnforcementReferralOn();
            String cleanNotes = trimToNull(command.notes(), 500);

            Long existingId = jdbc.sql("SELECT id FROM dbo.student_identity_verifications WHERE student_id = ?")
                    .param(command.studentId())
                    .query(Long.class)
                    .optional()
                    .orElse(null);

            long rowId;
            if (existingId != null) {
                jdbc.sql("""
                        UPDATE dbo.student_identity_verifications
                        SET enrollment_date = ?,
                            proof_kind = ?,
                            verified_on = ?,
                            thirty_day_due_on = ?,
                            first_notice_sent_on = ?,
                            second_notice_due_on = ?,
                            second_notice_sent_on = ?,
                            law_enforcement_referral_on = ?,
                            suspicious_affidavit_flagged = ?,
                            verified_by_user_id = ?,
                            notes = ?,
                            updated_at = SYSUTCDATETIME()
                        WHERE id = ?
                        """)
                        .params(
                                Date.valueOf(enrollmentDate),
                                proofKind.dbValue(),
                                nullableDate(verifiedOn == null ? null : Date.valueOf(verifiedOn)),
                                Date.valueOf(thirtyDayDueOn),
                                nullableDate(firstNotice == null ? null : Date.valueOf(firstNotice)),
                                Date.valueOf(secondNoticeDue),
                                nullableDate(secondNoticeSent == null ? null : Date.valueOf(secondNoticeSent)),
                                nullableDate(referralOn == null ? null : Date.valueOf(referralOn)),
                                command.suspiciousAffidavitFlagged() ? 1 : 0,
                                nullableBigint(verifiedBy),
                                nullableText(cleanNotes),
                                existingId)
                        .update();
                rowId = existingId;
            } else {
                rowId = jdbc.sql("""
                        INSERT INTO dbo.student_identity_verifications
                            (student_id, enrollment_date, proof_kind, verified_on, thirty_day_due_on,
                             first_notice_sent_on, second_notice_due_on, second_notice_sent_on,
                             law_enforcement_referral_on, suspicious_affidavit_flagged, verified_by_user_id, notes)
                        VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?);
                        SELECT CAST(SCOPE_IDENTITY() AS BIGINT)
                        """)
                        .params(
                                command.studentId(),
                                Date.valueOf(enrollmentDate),
                                proofKind.dbValue(),
                                nullableDate(verifiedOn == null ? null : Date.valueOf(verifiedOn)),
                                Date.valueOf(thirtyDayDueOn),
                                nullableDate(firstNotice == null ? null : Date.valueOf(firstNotice)),
                                Date.valueOf(secondNoticeDue),
                                nullableDate(secondNoticeSent == null ? null : Date.valueOf(secondNoticeSent)),
                                nullableDate(referralOn == null ? null : Date.valueOf(referralOn)),
                                command.suspiciousAffidavitFlagged() ? 1 : 0,
                                nullableBigint(verifiedBy),
                                nullableText(cleanNotes))
                        .query(Long.class)
                        .single();
            }
            return loadIdentityVerificationById(jdbc, rowId, today);
        });
    }

    public List<IdentityVerificationRow> listIdentityVerifications(DataSource ds, long actorUserId) {
        return queryIdentityVerifications(ds, actorUserId, false);
    }

    public List<IdentityVerificationRow> listOverdueIdentityVerifications(DataSource ds, long actorUserId) {
        return queryIdentityVerifications(ds, actorUserId, true);
    }

    private List<IdentityVerificationRow> queryIdentityVerifications(
            DataSource ds, long actorUserId, boolean overdueOnly) {
        Objects.requireNonNull(ds, "ds");
        PermissionScope scope = requireAnyScope(
                ds,
                actorUserId,
                "You are not authorized to view MCL 380.1135 student identity verifications.",
                RegistrarLifecycleModels.PERM_RECORDS_TRANSFER,
                RegistrarLifecycleModels.PERM_MISSING_CHILD_MANAGE);
        LocalDate today = LocalDate.now(clock);

        StringBuilder sql = new StringBuilder("""
                SELECT v.id,
                       v.student_id,
                       s.first_name,
                       s.last_name,
                       s.sis_id,
                       s.school_id,
                       sc.name AS school_name,
                       v.enrollment_date,
                       v.proof_kind,
                       v.verified_on,
                       v.thirty_day_due_on,
                       v.first_notice_sent_on,
                       v.second_notice_due_on,
                       v.second_notice_sent_on,
                       v.law_enforcement_referral_on,
                       v.suspicious_affidavit_flagged,
                       v.notes
                FROM dbo.student_identity_verifications AS v
                JOIN dbo.students AS s ON s.id = v.student_id
                JOIN dbo.schools AS sc ON sc.id = s.school_id
                WHERE s.status COLLATE DATABASE_DEFAULT <> N'merged'
                """);
        List<Object> params = new ArrayList<>();
        if (overdueOnly) {
            sql.append("""
                     AND (
                         (v.proof_kind COLLATE DATABASE_DEFAULT = N'pending' AND v.thirty_day_due_on < ?)
                         OR (v.suspicious_affidavit_flagged = 1 AND v.law_enforcement_referral_on IS NULL)
                     )
                    """);
            params.add(Date.valueOf(today));
        }
        if (!scope.districtWide()) {
            appendInClause(sql, " AND s.school_id", scope.schoolIds(), params);
        }
        sql.append("""
                 ORDER BY CASE WHEN v.proof_kind COLLATE DATABASE_DEFAULT = N'pending' THEN 0 ELSE 1 END,
                          v.thirty_day_due_on ASC, v.id DESC
                """);

        return JdbcClient.create(ds).sql(sql.toString())
                .params(params)
                .query((rs, n) -> mapIdentityVerificationRow(rs, today))
                .list();
    }

    // ---- Official Michigan CA-60 Cumulative Folder PDF --------------------------------------------------

    public byte[] renderCa60Pdf(DataSource ds, long actorUserId, long studentId, String districtName) {
        MichiganCa60PacketDocument document = buildCa60Document(ds, actorUserId, studentId, districtName);
        return ca60Renderer.renderPdf(document);
    }

    MichiganCa60PacketDocument buildCa60Document(DataSource ds, long actorUserId, long studentId, String districtName) {
        Objects.requireNonNull(ds, "ds");
        if (!canExportCa60(ds, actorUserId) || !studentScopeService.canView(ds, actorUserId, studentId)) {
            throw new RegistrarAccessDeniedException("You are not authorized to export the CA-60 packet for this student.");
        }

        // MCL 380.1134 / 380.1135(5): hard-block CA-60 export and log immediate law enforcement alert.
        if (hasActiveMissingChildFlag(ds, studentId)) {
            record ActorInfo(String displayName, String email) {}
            ActorInfo actor = JdbcClient.create(ds)
                    .sql("SELECT display_name, email FROM dbo.users WHERE id = ?")
                    .param(actorUserId)
                    .query((rs, n) -> new ActorInfo(rs.getString("display_name"), rs.getString("email")))
                    .optional()
                    .orElse(new ActorInfo("Staff User #" + actorUserId, null));
            String reqName = trimToNull(actor.displayName(), 240);
            if (reqName == null) {
                reqName = "Staff User #" + actorUserId;
            }
            enforceNotMissingChildOrAlert(
                    ds,
                    actorUserId,
                    studentId,
                    reqName,
                    trimToNull(districtName, 240),
                    trimToNull(actor.email(), 240),
                    "Blocked CA-60 cumulative record PDF export attempt.");
        }

        JdbcClient jdbc = JdbcClient.create(ds);
        LocalDate today = LocalDate.now(clock);

        record StudentRecord(
                long id,
                String firstName,
                String middleName,
                String lastName,
                LocalDate birthDate,
                String sisId,
                String stateUic,
                String gradeLevel,
                Integer graduationCohortYear,
                String gender,
                String status,
                String schoolName,
                String buildingCode,
                String dbDistrictName,
                String stateDistrictCode) {}

        StudentRecord stu = jdbc.sql("""
                SELECT s.id,
                       s.first_name,
                       s.middle_name,
                       s.last_name,
                       s.birth_date,
                       s.sis_id,
                       COALESCE(NULLIF(LTRIM(RTRIM(s.state_student_id)), N''), s.uic) AS state_uic,
                       s.grade_level,
                       s.graduation_cohort_year,
                       s.gender,
                       s.status,
                       sc.name AS school_name,
                       sc.state_school_code AS building_code,
                       d.name AS district_name,
                       d.state_district_code
                FROM dbo.students AS s
                JOIN dbo.schools AS sc ON sc.id = s.school_id
                JOIN dbo.districts AS d ON d.id = sc.district_id
                WHERE s.id = ?
                """)
                .param(studentId)
                .query((rs, n) -> {
                    Date dob = rs.getDate("birth_date");
                    int cohort = rs.getInt("graduation_cohort_year");
                    boolean cohortNull = rs.wasNull();
                    return new StudentRecord(
                            rs.getLong("id"),
                            rs.getString("first_name"),
                            rs.getString("middle_name"),
                            rs.getString("last_name"),
                            dob == null ? null : dob.toLocalDate(),
                            rs.getString("sis_id"),
                            rs.getString("state_uic"),
                            rs.getString("grade_level"),
                            cohortNull ? null : cohort,
                            rs.getString("gender"),
                            rs.getString("status"),
                            rs.getString("school_name"),
                            rs.getString("building_code"),
                            rs.getString("district_name"),
                            rs.getString("state_district_code"));
                })
                .optional()
                .orElseThrow(() -> new IllegalArgumentException("Student not found."));

        String resolvedDistrictName = (districtName != null && !districtName.isBlank())
                ? districtName.strip()
                : (stu.dbDistrictName() != null && !stu.dbDistrictName().isBlank() ? stu.dbDistrictName() : "School District");

        boolean isConfidentialShelterCase = hasActiveConfidentialShelterStatus(jdbc, studentId, today);
        String homeAddress = jdbc.sql("""
                SELECT TOP (1)
                       h.address_confidentiality_mode,
                       h.street_line_1,
                       h.street_line_2,
                       h.city,
                       h.state_code,
                       h.postal_code
                FROM dbo.household_members AS hm
                JOIN dbo.households AS h ON h.id = hm.household_id
                WHERE hm.student_id = ?
                ORDER BY hm.id ASC
                """)
                .param(studentId)
                .query((rs, n) -> {
                    SafeAddress safe = HouseholdAddressPolicy.resolveHouseholdAddress(
                            rs.getString("address_confidentiality_mode"),
                            rs.getString("street_line_1"),
                            rs.getString("street_line_2"),
                            rs.getString("city"),
                            rs.getString("state_code"),
                            rs.getString("postal_code"),
                            isConfidentialShelterCase);
                    if (safe.suppressed()) {
                        return "";
                    }
                    return formatAddress(
                            safe.streetLine1(),
                            safe.streetLine2(),
                            safe.city(),
                            safe.stateCode(),
                            safe.postalCode());
                })
                .optional()
                .orElse("");

        List<GuardianEntry> guardians = jdbc.sql("""
                SELECT g.first_name, g.last_name, sg.relationship,
                       COALESCE(NULLIF(LTRIM(RTRIM(g.phone_mobile)), N''),
                                NULLIF(LTRIM(RTRIM(g.phone_home)), N''),
                                NULLIF(LTRIM(RTRIM(g.phone_work)), N'')) AS primary_phone,
                       g.email,
                       COALESCE(sg.educational_rights, 0) AS educational_rights,
                       sg.lives_with
                FROM dbo.student_guardians AS sg
                JOIN dbo.guardians AS g ON g.id = sg.guardian_id
                WHERE sg.student_id = ?
                  AND sg.ended_at IS NULL
                ORDER BY COALESCE(sg.emergency_priority, 99), sg.id
                """)
                .param(studentId)
                .query((rs, n) -> {
                    String fn = rs.getString("first_name");
                    String ln = rs.getString("last_name");
                    String full = ((fn == null ? "" : fn.strip()) + " " + (ln == null ? "" : ln.strip())).strip();
                    return new GuardianEntry(
                            full,
                            rs.getString("relationship"),
                            rs.getString("primary_phone"),
                            rs.getString("email"),
                            rs.getBoolean("educational_rights"),
                            rs.getBoolean("lives_with"));
                })
                .list();

        List<EnrollmentEntry> enrollmentHistory = jdbc.sql("""
                SELECT COALESCE(sy.name, N'-') AS school_year_name,
                       sc.name AS school_name,
                       e.grade_level,
                       e.start_date,
                       e.end_date,
                       e.entry_code,
                       e.exit_code,
                       e.status
                FROM dbo.enrollments AS e
                JOIN dbo.schools AS sc ON sc.id = e.school_id
                LEFT JOIN dbo.school_years AS sy ON sy.id = e.school_year_id
                WHERE e.student_id = ?
                ORDER BY e.start_date DESC, e.id DESC
                """)
                .param(studentId)
                .query((rs, n) -> {
                    Date start = rs.getDate("start_date");
                    Date end = rs.getDate("end_date");
                    return new EnrollmentEntry(
                            rs.getString("school_year_name"),
                            rs.getString("school_name"),
                            rs.getString("grade_level"),
                            start == null ? null : start.toLocalDate(),
                            end == null ? null : end.toLocalDate(),
                            rs.getString("entry_code"),
                            rs.getString("exit_code"),
                            rs.getString("status"));
                })
                .list();

        LocalDate earliestEntry = enrollmentHistory.stream()
                .map(EnrollmentEntry::startDate)
                .filter(Objects::nonNull)
                .min(LocalDate::compareTo)
                .orElse(null);

        List<AttendanceYearSummary> attendanceSummary = loadCa60AttendanceSummary(jdbc, studentId);

        record RawTranscriptRow(
                long id,
                String schoolYearName,
                String termLabel,
                String gradeLevel,
                String courseCode,
                String courseTitle,
                String subjectArea,
                String letterGrade,
                BigDecimal creditsAttempted,
                BigDecimal creditsEarned,
                BigDecimal gpaPoints,
                BigDecimal weightedGpaPoints,
                String courseLevel,
                boolean retakeExcluded,
                Instant postedAt) {}

        List<RawTranscriptRow> rawTranscript = jdbc.sql("""
                SELECT te.id,
                       sy.name AS school_year_name,
                       te.term_label,
                       te.grade_level,
                       te.course_code,
                       te.course_title,
                       te.subject_area,
                       te.letter_grade,
                       te.credits_attempted,
                       te.credits_earned,
                       te.gpa_points,
                       te.weighted_gpa_points,
                       te.course_level,
                       te.retake_excluded,
                       te.posted_at
                FROM dbo.transcript_entries AS te
                JOIN dbo.school_years AS sy ON sy.id = te.school_year_id
                WHERE te.student_id = ?
                ORDER BY sy.starts_on ASC, te.term_label ASC, te.course_code ASC, te.id ASC
                """)
                .param(studentId)
                .query((rs, n) -> {
                    Timestamp posted = rs.getTimestamp("posted_at");
                    return new RawTranscriptRow(
                            rs.getLong("id"),
                            rs.getString("school_year_name"),
                            rs.getString("term_label"),
                            rs.getString("grade_level"),
                            rs.getString("course_code"),
                            rs.getString("course_title"),
                            rs.getString("subject_area"),
                            rs.getString("letter_grade"),
                            rs.getBigDecimal("credits_attempted"),
                            rs.getBigDecimal("credits_earned"),
                            rs.getBigDecimal("gpa_points"),
                            rs.getBigDecimal("weighted_gpa_points"),
                            rs.getString("course_level"),
                            rs.getBoolean("retake_excluded"),
                            posted == null ? null : posted.toInstant());
                })
                .list();

        List<TranscriptCourseEntry> transcriptCourses = new ArrayList<>(rawTranscript.size());
        List<TranscriptEntry> spiEntries = new ArrayList<>(rawTranscript.size());
        BigDecimal totalAttempted = ZERO_CREDITS;
        BigDecimal totalEarned = ZERO_CREDITS;
        BigDecimal gpaCreditDenom = ZERO_CREDITS;
        BigDecimal unweightedNumerator = BigDecimal.ZERO;
        BigDecimal weightedNumerator = BigDecimal.ZERO;

        for (RawTranscriptRow row : rawTranscript) {
            BigDecimal att = row.creditsAttempted() == null ? ZERO_CREDITS : row.creditsAttempted();
            BigDecimal earn = row.creditsEarned() == null ? ZERO_CREDITS : row.creditsEarned();
            BigDecimal pts = row.gpaPoints() == null ? ZERO_GPA : row.gpaPoints();
            BigDecimal wPts = row.weightedGpaPoints() == null ? pts : row.weightedGpaPoints();

            transcriptCourses.add(new TranscriptCourseEntry(
                    row.schoolYearName(),
                    row.termLabel(),
                    row.gradeLevel(),
                    row.courseCode(),
                    row.courseTitle(),
                    row.subjectArea(),
                    row.letterGrade(),
                    att,
                    earn,
                    pts));

            if (!row.retakeExcluded()) {
                totalAttempted = totalAttempted.add(att);
                totalEarned = totalEarned.add(earn);
                if (att.signum() > 0) {
                    gpaCreditDenom = gpaCreditDenom.add(att);
                    unweightedNumerator = unweightedNumerator.add(pts.multiply(att));
                    weightedNumerator = weightedNumerator.add(wPts.multiply(att));
                }
            }

            spiEntries.add(new TranscriptEntry(
                    row.id(),
                    row.courseCode(),
                    row.courseTitle(),
                    row.letterGrade(),
                    row.courseLevel(),
                    true,
                    normalizeMmcArea(row.subjectArea()),
                    att,
                    earn,
                    att.signum() > 0,
                    att,
                    pts,
                    wPts,
                    row.retakeExcluded(),
                    row.retakeExcluded(),
                    row.postedAt()));
        }

        BigDecimal unweightedGpa = gpaCreditDenom.signum() > 0
                ? unweightedNumerator.divide(gpaCreditDenom, 3, RoundingMode.HALF_UP)
                : ZERO_GPA;
        BigDecimal weightedGpa = gpaCreditDenom.signum() > 0
                ? weightedNumerator.divide(gpaCreditDenom, 3, RoundingMode.HALF_UP)
                : ZERO_GPA;

        List<CurriculumOverride> pcOverrides = jdbc.sql("""
                SELECT mmc_requirement_area, required_credits
                FROM dbo.student_personal_curriculum_overrides
                WHERE student_id = ?
                  AND active = 1
                """)
                .param(studentId)
                .query((rs, n) -> new CurriculumOverride(
                        rs.getString("mmc_requirement_area"),
                        rs.getBigDecimal("required_credits")))
                .list();

        GraduationAudit mmcAudit = new MichiganMmcAudit().audit(new GraduationAuditInput(
                MichiganMmcAudit.defaultRequirements(),
                spiEntries,
                pcOverrides,
                stu.gradeLevel()));
        List<MmcAreaRow> mmcAreas = mmcAudit.areas().stream()
                .map(a -> new MmcAreaRow(a.label(), a.earned(), a.required(), a.met()))
                .toList();
        MmcProgressSummary mmcSummary = new MmcProgressSummary(
                formatGraduationStatus(mmcAudit.status()),
                mmcAudit.totalEarned(),
                mmcAudit.totalRequired(),
                mmcAreas);

        ImmunizationSummary immunizationSummary = loadCa60ImmunizationSummary(jdbc, studentId, today);

        DistrictHeader districtHeader = new DistrictHeader(
                resolvedDistrictName,
                stu.stateDistrictCode(),
                stu.schoolName(),
                stu.buildingCode());
        StudentHeader studentHeader = new StudentHeader(
                stu.firstName(),
                stu.lastName(),
                stu.birthDate(),
                stu.sisId(),
                stu.stateUic(),
                stu.gradeLevel(),
                stu.graduationCohortYear(),
                earliestEntry);

        return new MichiganCa60PacketDocument(
                districtHeader,
                studentHeader,
                stu.middleName(),
                stu.gender(),
                stu.status(),
                homeAddress,
                today,
                guardians,
                enrollmentHistory,
                attendanceSummary,
                transcriptCourses,
                unweightedGpa,
                weightedGpa,
                totalAttempted,
                totalEarned,
                immunizationSummary,
                mmcSummary);
    }

    // ---- Internal Query Helpers -------------------------------------------------------------------------

    private List<AttendanceYearSummary> loadCa60AttendanceSummary(JdbcClient jdbc, long studentId) {
        List<AttendanceYearSummary> dailyRows = jdbc.sql("""
                SELECT sy.name AS school_year_name,
                       SUM(CASE WHEN da.daily_status COLLATE DATABASE_DEFAULT IN (N'present', N'half_day_present', N'tardy') THEN 1 ELSE 0 END) AS days_present,
                       SUM(CASE WHEN da.daily_status COLLATE DATABASE_DEFAULT = N'absent_excused' THEN 1 ELSE 0 END) AS days_excused,
                       SUM(CASE WHEN da.daily_status COLLATE DATABASE_DEFAULT = N'absent_unexcused' THEN 1 ELSE 0 END) AS days_unexcused,
                       SUM(CASE WHEN da.daily_status COLLATE DATABASE_DEFAULT = N'tardy' THEN 1 ELSE 0 END) AS days_tardy,
                       COUNT(*) AS total_days
                FROM dbo.daily_attendances AS da
                JOIN dbo.school_years AS sy ON da.attendance_date BETWEEN sy.starts_on AND sy.ends_on
                WHERE da.student_id = ?
                  AND da.daily_status COLLATE DATABASE_DEFAULT <> N'not_in_session'
                GROUP BY sy.id, sy.name, sy.starts_on
                ORDER BY sy.starts_on DESC
                """)
                .param(studentId)
                .query((rs, n) -> buildAttendanceYearSummary(
                        rs.getString("school_year_name"),
                        rs.getInt("days_present"),
                        rs.getInt("days_excused"),
                        rs.getInt("days_unexcused"),
                        rs.getInt("days_tardy"),
                        rs.getInt("total_days")))
                .list();

        if (!dailyRows.isEmpty()) {
            return dailyRows;
        }

        // Fallback to period attendance records if daily rollups have not yet been computed.
        return jdbc.sql("""
                SELECT sy.name AS school_year_name,
                       COUNT(DISTINCT CASE WHEN ac.counts_as_present = 1 THEN ar.attendance_date END) AS days_present,
                       COUNT(DISTINCT CASE WHEN ac.category COLLATE DATABASE_DEFAULT = N'absent_excused' THEN ar.attendance_date END) AS days_excused,
                       COUNT(DISTINCT CASE WHEN ac.category COLLATE DATABASE_DEFAULT = N'absent_unexcused' THEN ar.attendance_date END) AS days_unexcused,
                       COUNT(DISTINCT CASE WHEN ac.category COLLATE DATABASE_DEFAULT IN (N'tardy', N'tardy_excused') THEN ar.attendance_date END) AS days_tardy,
                       COUNT(DISTINCT ar.attendance_date) AS total_days
                FROM dbo.attendance_records AS ar
                JOIN dbo.attendance_codes AS ac ON ac.id = ar.attendance_code_id
                JOIN dbo.sections AS sec ON sec.id = ar.section_id
                JOIN dbo.school_years AS sy ON sy.id = sec.school_year_id
                WHERE ar.student_id = ?
                GROUP BY sy.id, sy.name, sy.starts_on
                ORDER BY sy.starts_on DESC
                """)
                .param(studentId)
                .query((rs, n) -> buildAttendanceYearSummary(
                        rs.getString("school_year_name"),
                        rs.getInt("days_present"),
                        rs.getInt("days_excused"),
                        rs.getInt("days_unexcused"),
                        rs.getInt("days_tardy"),
                        rs.getInt("total_days")))
                .list();
    }

    private static AttendanceYearSummary buildAttendanceYearSummary(
            String yearName, int present, int excused, int unexcused, int tardy, int total) {
        BigDecimal rate = total > 0
                ? BigDecimal.valueOf(present).multiply(BigDecimal.valueOf(100))
                        .divide(BigDecimal.valueOf(total), 1, RoundingMode.HALF_UP)
                : new BigDecimal("0.0");
        return new AttendanceYearSummary(yearName, present, excused, unexcused, tardy, total, rate);
    }

    private ImmunizationSummary loadCa60ImmunizationSummary(JdbcClient jdbc, long studentId, LocalDate today) {
        record McirRow(String status, String cohort, LocalDate verifiedDate) {}
        McirRow mcir = jdbc.sql("""
                SELECT TOP (1) mcir_status, reportable_cohort, CAST(last_reconciled_at AS DATE) AS verified_date
                FROM dbo.health_mcir_statuses
                WHERE student_id = ?
                ORDER BY updated_at DESC, id DESC
                """)
                .param(studentId)
                .query((rs, n) -> {
                    Date d = rs.getDate("verified_date");
                    return new McirRow(
                            rs.getString("mcir_status"),
                            rs.getString("reportable_cohort"),
                            d == null ? null : d.toLocalDate());
                })
                .optional()
                .orElse(null);

        int doseCount = jdbc.sql("""
                SELECT COUNT(*)
                FROM dbo.health_immunization_doses
                WHERE student_id = ?
                  AND voided_at IS NULL
                """)
                .param(studentId)
                .query(Integer.class)
                .single();

        boolean hasWaiver = jdbc.sql("""
                SELECT COUNT(*)
                FROM dbo.health_immunization_waivers
                WHERE student_id = ?
                  AND revoked_at IS NULL
                  AND (expires_on IS NULL OR expires_on >= ?)
                  AND (
                      (waiver_type = N'medical' AND NULLIF(LTRIM(RTRIM(physician_name)), N'') IS NOT NULL)
                      OR lhd_certified = 1
                  )
                """)
                .params(studentId, Date.valueOf(today))
                .query(Integer.class)
                .single() > 0;

        if (mcir == null) {
            String inferredStatus = hasWaiver ? "waived" : (doseCount > 0 ? "provisional" : "Not Recorded");
            return new ImmunizationSummary(inferredStatus, "", null, doseCount, hasWaiver);
        }
        return new ImmunizationSummary(mcir.status(), mcir.cohort(), mcir.verifiedDate(), doseCount, hasWaiver);
    }

    private List<SchoolYearOption> loadSchoolYears(JdbcClient jdbc) {
        return jdbc.sql("""
                SELECT id, name, starts_on, ends_on, is_current
                FROM dbo.school_years
                ORDER BY starts_on DESC, id DESC
                """)
                .query((rs, n) -> new SchoolYearOption(
                        rs.getLong("id"),
                        rs.getString("name"),
                        rs.getDate("starts_on").toLocalDate(),
                        rs.getDate("ends_on").toLocalDate(),
                        rs.getBoolean("is_current")))
                .list();
    }

    private List<SchoolOption> loadSchools(JdbcClient jdbc, PermissionScope scope) {
        StringBuilder sql = new StringBuilder("""
                SELECT id, COALESCE(state_school_code, N'') AS code, name
                FROM dbo.schools
                WHERE active = 1
                """);
        List<Object> params = new ArrayList<>();
        if (!scope.districtWide()) {
            appendInClause(sql, " AND id", scope.schoolIds(), params);
        }
        sql.append(" ORDER BY name, id");
        return jdbc.sql(sql.toString())
                .params(params)
                .query((rs, n) -> new SchoolOption(rs.getLong("id"), rs.getString("code"), rs.getString("name")))
                .list();
    }

    private List<FeederRuleRow> loadFeederRules(JdbcClient jdbc, PermissionScope scope) {
        StringBuilder sql = new StringBuilder("""
                SELECT r.id, r.from_school_id, fs.name AS from_school_name, r.from_grade,
                       r.to_school_id, ts.name AS to_school_name, r.to_grade, r.is_active
                FROM dbo.school_feeder_rules AS r
                JOIN dbo.schools AS fs ON fs.id = r.from_school_id
                JOIN dbo.schools AS ts ON ts.id = r.to_school_id
                WHERE r.is_active = 1
                """);
        List<Object> params = new ArrayList<>();
        if (!scope.districtWide()) {
            appendInClause(sql, " AND r.from_school_id", scope.schoolIds(), params);
        }
        sql.append(" ORDER BY fs.name, r.from_grade, r.id");
        return jdbc.sql(sql.toString())
                .params(params)
                .query((rs, n) -> new FeederRuleRow(
                        rs.getLong("id"),
                        rs.getLong("from_school_id"),
                        rs.getString("from_school_name"),
                        rs.getString("from_grade"),
                        rs.getLong("to_school_id"),
                        rs.getString("to_school_name"),
                        rs.getString("to_grade"),
                        rs.getBoolean("is_active")))
                .list();
    }

    private List<RolloverRunSummary> loadRecentRuns(JdbcClient jdbc, PermissionScope scope) {
        StringBuilder sql = new StringBuilder("""
                SELECT TOP (25)
                       rr.id,
                       rr.source_school_year_id,
                       sy_src.name AS source_year_name,
                       rr.target_school_year_id,
                       sy_tgt.name AS target_year_name,
                       rr.status,
                       rr.total_students,
                       rr.created_at,
                       rr.executed_at,
                       rr.rolled_back_at,
                       COALESCE(agg.promote_cnt, 0) AS promote_count,
                       COALESCE(agg.retain_cnt, 0) AS retain_count,
                       COALESCE(agg.graduate_cnt, 0) AS graduate_count,
                       COALESCE(agg.hold_cnt, 0) AS hold_count,
                       COALESCE(agg.transfer_cnt, 0) AS transfer_out_count
                FROM dbo.rollover_runs AS rr
                JOIN dbo.school_years AS sy_src ON sy_src.id = rr.source_school_year_id
                JOIN dbo.school_years AS sy_tgt ON sy_tgt.id = rr.target_school_year_id
                OUTER APPLY (
                    SELECT
                        SUM(CASE WHEN d.action COLLATE DATABASE_DEFAULT = N'promote' THEN 1 ELSE 0 END) AS promote_cnt,
                        SUM(CASE WHEN d.action COLLATE DATABASE_DEFAULT = N'retain' THEN 1 ELSE 0 END) AS retain_cnt,
                        SUM(CASE WHEN d.action COLLATE DATABASE_DEFAULT = N'graduate' THEN 1 ELSE 0 END) AS graduate_cnt,
                        SUM(CASE WHEN d.action COLLATE DATABASE_DEFAULT = N'summer_hold' THEN 1 ELSE 0 END) AS hold_cnt,
                        SUM(CASE WHEN d.action COLLATE DATABASE_DEFAULT = N'transfer_out' THEN 1 ELSE 0 END) AS transfer_cnt
                    FROM dbo.rollover_student_decisions AS d
                    WHERE d.rollover_run_id = rr.id
                """);
        List<Object> params = new ArrayList<>();
        if (!scope.districtWide()) {
            appendInClause(sql, " AND d.from_school_id", scope.schoolIds(), params);
        }
        sql.append("""
                ) AS agg
                ORDER BY rr.created_at DESC, rr.id DESC
                """);

        return jdbc.sql(sql.toString())
                .params(params)
                .query((rs, n) -> mapRunSummary(rs))
                .list();
    }

    private RolloverRunSummary loadRunSummaryById(JdbcClient jdbc, long runId, PermissionScope scope) {
        StringBuilder sql = new StringBuilder("""
                SELECT rr.id,
                       rr.source_school_year_id,
                       sy_src.name AS source_year_name,
                       rr.target_school_year_id,
                       sy_tgt.name AS target_year_name,
                       rr.status,
                       rr.total_students,
                       rr.created_at,
                       rr.executed_at,
                       rr.rolled_back_at,
                       COALESCE(agg.promote_cnt, 0) AS promote_count,
                       COALESCE(agg.retain_cnt, 0) AS retain_count,
                       COALESCE(agg.graduate_cnt, 0) AS graduate_count,
                       COALESCE(agg.hold_cnt, 0) AS hold_count,
                       COALESCE(agg.transfer_cnt, 0) AS transfer_out_count
                FROM dbo.rollover_runs AS rr
                JOIN dbo.school_years AS sy_src ON sy_src.id = rr.source_school_year_id
                JOIN dbo.school_years AS sy_tgt ON sy_tgt.id = rr.target_school_year_id
                OUTER APPLY (
                    SELECT
                        SUM(CASE WHEN d.action COLLATE DATABASE_DEFAULT = N'promote' THEN 1 ELSE 0 END) AS promote_cnt,
                        SUM(CASE WHEN d.action COLLATE DATABASE_DEFAULT = N'retain' THEN 1 ELSE 0 END) AS retain_cnt,
                        SUM(CASE WHEN d.action COLLATE DATABASE_DEFAULT = N'graduate' THEN 1 ELSE 0 END) AS graduate_cnt,
                        SUM(CASE WHEN d.action COLLATE DATABASE_DEFAULT = N'summer_hold' THEN 1 ELSE 0 END) AS hold_cnt,
                        SUM(CASE WHEN d.action COLLATE DATABASE_DEFAULT = N'transfer_out' THEN 1 ELSE 0 END) AS transfer_cnt
                    FROM dbo.rollover_student_decisions AS d
                    WHERE d.rollover_run_id = rr.id
                """);
        List<Object> params = new ArrayList<>();
        if (!scope.districtWide()) {
            appendInClause(sql, " AND d.from_school_id", scope.schoolIds(), params);
        }
        sql.append(") AS agg WHERE rr.id = ?");
        params.add(runId);

        return jdbc.sql(sql.toString())
                .params(params)
                .query((rs, n) -> mapRunSummary(rs))
                .single();
    }

    private static RolloverRunSummary mapRunSummary(java.sql.ResultSet rs) throws SQLException {
        Timestamp created = rs.getTimestamp("created_at");
        Timestamp executed = rs.getTimestamp("executed_at");
        Timestamp rolledBack = rs.getTimestamp("rolled_back_at");
        return new RolloverRunSummary(
                rs.getLong("id"),
                rs.getLong("source_school_year_id"),
                rs.getString("source_year_name"),
                rs.getLong("target_school_year_id"),
                rs.getString("target_year_name"),
                rs.getString("status"),
                rs.getInt("total_students"),
                rs.getInt("promote_count"),
                rs.getInt("retain_count"),
                rs.getInt("graduate_count"),
                rs.getInt("hold_count"),
                rs.getInt("transfer_out_count"),
                created == null ? null : created.toLocalDateTime().toInstant(ZoneOffset.UTC),
                executed == null ? null : executed.toLocalDateTime().toInstant(ZoneOffset.UTC),
                rolledBack == null ? null : rolledBack.toLocalDateTime().toInstant(ZoneOffset.UTC));
    }

    private List<RolloverDecisionRow> loadDecisionsForRun(
            JdbcClient jdbc,
            long runId,
            PermissionScope scope,
            Long filterSchoolId,
            String filterGrade,
            String filterAction) {
        StringBuilder sql = new StringBuilder("""
                SELECT d.id,
                       d.student_id,
                       s.first_name,
                       s.last_name,
                       s.sis_id,
                       d.from_school_id,
                       fs.name AS from_school_name,
                       d.from_grade,
                       d.action,
                       d.target_school_id,
                       ts.name AS target_school_name,
                       d.target_grade,
                       d.note,
                       d.manual_override,
                       d.applied
                FROM dbo.rollover_student_decisions AS d
                JOIN dbo.students AS s ON s.id = d.student_id
                JOIN dbo.schools AS fs ON fs.id = d.from_school_id
                LEFT JOIN dbo.schools AS ts ON ts.id = d.target_school_id
                WHERE d.rollover_run_id = ?
                """);
        List<Object> params = new ArrayList<>();
        params.add(runId);

        if (filterSchoolId != null) {
            sql.append(" AND d.from_school_id = ?");
            params.add(filterSchoolId);
        } else if (!scope.districtWide()) {
            appendInClause(sql, " AND d.from_school_id", scope.schoolIds(), params);
        }
        if (filterGrade != null && !filterGrade.isBlank()) {
            sql.append(" AND d.from_grade COLLATE DATABASE_DEFAULT = ?");
            params.add(normalizeGradeLabel(filterGrade));
        }
        if (filterAction != null && !filterAction.isBlank()) {
            sql.append(" AND d.action COLLATE DATABASE_DEFAULT = ?");
            params.add(filterAction.strip().toLowerCase(Locale.ROOT));
        }
        sql.append(" ORDER BY fs.name, d.from_grade, s.last_name, s.first_name, d.id");

        return jdbc.sql(sql.toString())
                .params(params)
                .query((rs, n) -> {
                    long tgtId = rs.getLong("target_school_id");
                    boolean tgtNull = rs.wasNull();
                    String studentName = (rs.getString("first_name") + " " + rs.getString("last_name")).strip();
                    return new RolloverDecisionRow(
                            rs.getLong("id"),
                            rs.getLong("student_id"),
                            studentName,
                            rs.getString("sis_id"),
                            rs.getLong("from_school_id"),
                            rs.getString("from_school_name"),
                            rs.getString("from_grade"),
                            rs.getString("action"),
                            tgtNull ? null : tgtId,
                            rs.getString("target_school_name"),
                            rs.getString("target_grade"),
                            rs.getString("note"),
                            rs.getBoolean("manual_override"),
                            rs.getBoolean("applied"));
                })
                .list();
    }

    private RecordsTransferRow loadRecordsRequestById(JdbcClient jdbc, long requestId, LocalDate today) {
        return jdbc.sql("""
                SELECT r.id,
                       r.student_id,
                       s.first_name,
                       s.last_name,
                       s.sis_id,
                       r.school_id,
                       sc.name AS school_name,
                       r.direction,
                       r.partner_district_name,
                       r.partner_district_code,
                       r.partner_contact_email,
                       r.requested_date,
                       r.due_date,
                       r.completed_date,
                       r.status,
                       r.tracking_note
                FROM dbo.records_transfer_requests AS r
                JOIN dbo.schools AS sc ON sc.id = r.school_id
                LEFT JOIN dbo.students AS s ON s.id = r.student_id
                WHERE r.id = ?
                """)
                .param(requestId)
                .query((rs, n) -> mapRecordsTransferRow(rs, today))
                .single();
    }

    private static RecordsTransferRow mapRecordsTransferRow(java.sql.ResultSet rs, LocalDate today) throws SQLException {
        long stuId = rs.getLong("student_id");
        boolean stuNull = rs.wasNull();
        String first = rs.getString("first_name");
        String last = rs.getString("last_name");
        String studentName = stuNull ? null : ((first == null ? "" : first) + " " + (last == null ? "" : last)).strip();
        LocalDate requested = rs.getDate("requested_date").toLocalDate();
        LocalDate due = rs.getDate("due_date").toLocalDate();
        Date completedSql = rs.getDate("completed_date");
        LocalDate completed = completedSql == null ? null : completedSql.toLocalDate();
        String status = rs.getString("status");
        boolean isComplete = RecordsRequestStatus.COMPLETE.dbValue().equalsIgnoreCase(status);
        long daysRemaining = isComplete ? 0L : ChronoUnit.DAYS.between(today, due);
        boolean overdue = !isComplete && (due.isBefore(today) || RecordsRequestStatus.OVERDUE.dbValue().equalsIgnoreCase(status));

        return new RecordsTransferRow(
                rs.getLong("id"),
                stuNull ? null : stuId,
                studentName,
                rs.getString("sis_id"),
                rs.getLong("school_id"),
                rs.getString("school_name"),
                rs.getString("direction"),
                rs.getString("partner_district_name"),
                rs.getString("partner_district_code"),
                rs.getString("partner_contact_email"),
                requested,
                due,
                completed,
                status,
                rs.getString("tracking_note"),
                overdue,
                daysRemaining);
    }

    // ---- Scope, Transaction & Formatting Helpers --------------------------------------------------------

    private record PermissionScope(boolean districtWide, Set<Long> schoolIds) {
        boolean isNone() {
            return !districtWide && schoolIds.isEmpty();
        }

        boolean allowsSchool(long schoolId) {
            return districtWide || schoolIds.contains(schoolId);
        }
    }

    private PermissionScope resolvePermissionScope(DataSource ds, long actorUserId, String permissionKey) {
        if (actorUserId <= 0) {
            return new PermissionScope(false, Set.of());
        }
        List<Long> schoolIds = JdbcClient.create(ds).sql("""
                SELECT ura.school_id
                FROM dbo.user_role_assignments AS ura
                JOIN dbo.users AS u ON u.id = ura.user_id
                JOIN dbo.role_permissions AS rp ON rp.role_id = ura.role_id
                WHERE ura.user_id = ?
                  AND ura.active = 1
                  AND (ura.ended_at IS NULL OR ura.ended_at > SYSUTCDATETIME())
                  AND u.status COLLATE DATABASE_DEFAULT = N'active'
                  AND rp.permission_key COLLATE DATABASE_DEFAULT = ?
                """)
                .params(actorUserId, permissionKey)
                .query((rs, n) -> {
                    long sid = rs.getLong("school_id");
                    return rs.wasNull() ? null : sid;
                })
                .list();

        boolean districtWide = false;
        Set<Long> schools = new LinkedHashSet<>();
        for (Long sid : schoolIds) {
            if (sid == null) {
                districtWide = true;
            } else {
                schools.add(sid);
            }
        }
        return new PermissionScope(districtWide, Set.copyOf(schools));
    }

    private void enforceNotMissingChildOrAlert(
            DataSource ds,
            long actorUserId,
            long studentId,
            String requesterName,
            String requesterSchool,
            String requesterContact,
            String notes) {
        record ActiveFlag(long id, String agency, String phone, String caseRef) {}
        ActiveFlag activeFlag = JdbcClient.create(ds).sql("""
                SELECT TOP (1) id, law_enforcement_agency, agency_phone, case_reference
                FROM dbo.student_missing_child_flags
                WHERE student_id = ?
                  AND status COLLATE DATABASE_DEFAULT = N'active'
                ORDER BY id DESC
                """)
                .param(studentId)
                .query((rs, n) -> new ActiveFlag(
                        rs.getLong("id"),
                        rs.getString("law_enforcement_agency"),
                        rs.getString("agency_phone"),
                        rs.getString("case_reference")))
                .optional()
                .orElse(null);

        if (activeFlag == null) {
            return;
        }

        String safeRequester = trimToNull(requesterName, 240);
        if (safeRequester == null) {
            safeRequester = "Unknown Requester";
        }
        String safeSchool = trimToNull(requesterSchool, 240);
        String safeContact = trimToNull(requesterContact, 240);
        String safeNotes = trimToNull(notes, 500);

        // Commit the alert in its own audited transaction BEFORE throwing so the alert cannot roll back.
        final String finalRequester = safeRequester;
        long alertId = runAuditedTransaction(ds, actorUserId, jdbc -> jdbc.sql("""
                INSERT INTO dbo.missing_child_request_alerts
                    (flag_id, student_id, requester_name, requester_school, requester_contact, notes)
                VALUES (?, ?, ?, ?, ?, ?);
                SELECT CAST(SCOPE_IDENTITY() AS BIGINT)
                """)
                .params(
                        activeFlag.id(),
                        studentId,
                        finalRequester,
                        nullableText(safeSchool),
                        nullableText(safeContact),
                        nullableText(safeNotes))
                .query(Long.class)
                .single());

        throw new MissingChildTransferBlockedException(
                studentId,
                activeFlag.id(),
                alertId,
                activeFlag.agency(),
                activeFlag.phone(),
                activeFlag.caseRef(),
                "Records transfer blocked under MCL 380.1134 / 380.1135(5): active missing-child hold (Case "
                        + activeFlag.caseRef() + "). Contact " + activeFlag.agency() + " at " + activeFlag.phone()
                        + " immediately without notifying the requester.");
    }

    private boolean hasActiveConfidentialShelterStatus(JdbcClient jdbc, long studentId, LocalDate today) {
        Integer stabilityCount = jdbc.sql("""
                SELECT COUNT(*)
                FROM dbo.student_stability_cases
                WHERE student_id = ?
                  AND status COLLATE DATABASE_DEFAULT = N'active'
                """)
                .param(studentId)
                .query(Integer.class)
                .single();
        if (stabilityCount != null && stabilityCount > 0) {
            return true;
        }
        Integer transportConfCount = jdbc.sql("""
                SELECT COUNT(*)
                FROM dbo.transport_confidential_arrangements
                WHERE student_id = ?
                  AND status COLLATE DATABASE_DEFAULT = N'active'
                  AND (effective_to IS NULL OR effective_to >= ?)
                """)
                .params(studentId, Date.valueOf(today))
                .query(Integer.class)
                .single();
        return transportConfCount != null && transportConfCount > 0;
    }

    private MissingChildFlagRow loadMissingChildFlagById(JdbcClient jdbc, long flagId, LocalDate today) {
        return jdbc.sql("""
                SELECT f.id,
                       f.student_id,
                       s.first_name,
                       s.last_name,
                       s.sis_id,
                       s.school_id,
                       sc.name AS school_name,
                       f.law_enforcement_agency,
                       f.agency_phone,
                       f.case_reference,
                       f.flagged_on,
                       f.status,
                       f.cancellation_received_on,
                       f.removal_due_on,
                       f.removed_on
                FROM dbo.student_missing_child_flags AS f
                JOIN dbo.students AS s ON s.id = f.student_id
                JOIN dbo.schools AS sc ON sc.id = s.school_id
                WHERE f.id = ?
                """)
                .param(flagId)
                .query((rs, n) -> mapMissingChildFlagRow(rs, today))
                .single();
    }

    private static MissingChildFlagRow mapMissingChildFlagRow(java.sql.ResultSet rs, LocalDate today) throws SQLException {
        String first = rs.getString("first_name");
        String last = rs.getString("last_name");
        String studentName = ((first == null ? "" : first) + " " + (last == null ? "" : last)).strip();
        Date flaggedSql = rs.getDate("flagged_on");
        Date cancelSql = rs.getDate("cancellation_received_on");
        Date removalDueSql = rs.getDate("removal_due_on");
        Date removedSql = rs.getDate("removed_on");
        LocalDate removalDue = removalDueSql == null ? null : removalDueSql.toLocalDate();
        String status = rs.getString("status");
        boolean removalOverdue = MissingChildFlagStatus.CANCELLED_PENDING_REMOVAL.dbValue().equalsIgnoreCase(status)
                && removalDue != null
                && removalDue.isBefore(today);

        return new MissingChildFlagRow(
                rs.getLong("id"),
                rs.getLong("student_id"),
                studentName,
                rs.getString("sis_id"),
                rs.getLong("school_id"),
                rs.getString("school_name"),
                rs.getString("law_enforcement_agency"),
                rs.getString("agency_phone"),
                rs.getString("case_reference"),
                flaggedSql == null ? null : flaggedSql.toLocalDate(),
                status,
                cancelSql == null ? null : cancelSql.toLocalDate(),
                removalDue,
                removedSql == null ? null : removedSql.toLocalDate(),
                removalOverdue);
    }

    private IdentityVerificationRow loadIdentityVerificationById(JdbcClient jdbc, long id, LocalDate today) {
        return jdbc.sql("""
                SELECT v.id,
                       v.student_id,
                       s.first_name,
                       s.last_name,
                       s.sis_id,
                       s.school_id,
                       sc.name AS school_name,
                       v.enrollment_date,
                       v.proof_kind,
                       v.verified_on,
                       v.thirty_day_due_on,
                       v.first_notice_sent_on,
                       v.second_notice_due_on,
                       v.second_notice_sent_on,
                       v.law_enforcement_referral_on,
                       v.suspicious_affidavit_flagged,
                       v.notes
                FROM dbo.student_identity_verifications AS v
                JOIN dbo.students AS s ON s.id = v.student_id
                JOIN dbo.schools AS sc ON sc.id = s.school_id
                WHERE v.id = ?
                """)
                .param(id)
                .query((rs, n) -> mapIdentityVerificationRow(rs, today))
                .single();
    }

    private static IdentityVerificationRow mapIdentityVerificationRow(
            java.sql.ResultSet rs, LocalDate today) throws SQLException {
        String first = rs.getString("first_name");
        String last = rs.getString("last_name");
        String studentName = ((first == null ? "" : first) + " " + (last == null ? "" : last)).strip();
        LocalDate enrollmentDate = rs.getDate("enrollment_date").toLocalDate();
        String proofKind = rs.getString("proof_kind");
        Date verifiedSql = rs.getDate("verified_on");
        LocalDate thirtyDue = rs.getDate("thirty_day_due_on").toLocalDate();
        Date firstNoticeSql = rs.getDate("first_notice_sent_on");
        Date secondDueSql = rs.getDate("second_notice_due_on");
        Date secondSentSql = rs.getDate("second_notice_sent_on");
        Date referralSql = rs.getDate("law_enforcement_referral_on");

        LocalDate secondDue = secondDueSql == null ? thirtyDue.plusDays(IDENTITY_VERIFICATION_DAYS) : secondDueSql.toLocalDate();
        boolean isPending = IdentityProofKind.PENDING.dbValue().equalsIgnoreCase(proofKind);
        boolean overdueThirty = isPending && thirtyDue.isBefore(today);
        boolean overdueSixty = isPending && secondDue.isBefore(today);
        long daysUntilThirty = isPending ? ChronoUnit.DAYS.between(today, thirtyDue) : 0L;

        return new IdentityVerificationRow(
                rs.getLong("id"),
                rs.getLong("student_id"),
                studentName,
                rs.getString("sis_id"),
                rs.getLong("school_id"),
                rs.getString("school_name"),
                enrollmentDate,
                proofKind,
                verifiedSql == null ? null : verifiedSql.toLocalDate(),
                thirtyDue,
                firstNoticeSql == null ? null : firstNoticeSql.toLocalDate(),
                secondDue,
                secondSentSql == null ? null : secondSentSql.toLocalDate(),
                referralSql == null ? null : referralSql.toLocalDate(),
                rs.getBoolean("suspicious_affidavit_flagged"),
                rs.getString("notes"),
                overdueThirty,
                overdueSixty,
                daysUntilThirty);
    }

    private PermissionScope requireAnyScope(
            DataSource ds, long actorUserId, String message, String... permissionKeys) {
        boolean districtWide = false;
        Set<Long> schools = new LinkedHashSet<>();
        for (String key : permissionKeys) {
            PermissionScope sc = resolvePermissionScope(ds, actorUserId, key);
            if (sc.districtWide()) {
                districtWide = true;
            }
            schools.addAll(sc.schoolIds());
        }
        PermissionScope combined = new PermissionScope(districtWide, Set.copyOf(schools));
        if (combined.isNone()) {
            throw new RegistrarAccessDeniedException(message);
        }
        return combined;
    }

    private PermissionScope requireScope(DataSource ds, long actorUserId, String permissionKey, String message) {
        PermissionScope scope = resolvePermissionScope(ds, actorUserId, permissionKey);
        if (scope.isNone()) {
            throw new RegistrarAccessDeniedException(message);
        }
        return scope;
    }

    private boolean canViewStudent(DataSource ds, long actorUserId, long studentId) {
        if (studentScopeService.canView(ds, actorUserId, studentId)) {
            return true;
        }
        return JdbcClient.create(ds).sql("""
                SELECT COUNT(*)
                FROM dbo.user_role_assignments AS ura
                JOIN dbo.roles AS r ON r.id = ura.role_id
                JOIN dbo.users AS u ON u.id = ura.user_id
                JOIN dbo.section_teachers AS st ON st.user_id = ura.user_id AND st.active = 1
                JOIN dbo.student_schedules AS ss ON ss.section_id = st.section_id
                     AND ss.student_id = ?
                     AND ss.status COLLATE DATABASE_DEFAULT = N'active'
                     AND ss.end_date IS NULL
                JOIN dbo.sections AS sec ON sec.id = st.section_id
                WHERE ura.user_id = ?
                  AND ura.active = 1
                  AND (ura.ended_at IS NULL OR ura.ended_at > SYSUTCDATETIME())
                  AND u.status COLLATE DATABASE_DEFAULT = N'active'
                  AND r.reach COLLATE DATABASE_DEFAULT = N'own_classes'
                  AND (ura.school_id IS NULL OR ura.school_id = sec.school_id OR ura.school_id = sec.host_school_id)
                """)
                .params(studentId, actorUserId)
                .query(Integer.class)
                .single() > 0;
    }

    private <T> T runAuditedTransaction(DataSource ds, long actorUserId, Function<JdbcClient, T> work) {
        TransactionTemplate tx = new TransactionTemplate(new DataSourceTransactionManager(ds));
        return tx.execute(status -> {
            try {
                return new ActorContextConnection(ds).callAs(actorUserId, conn -> work.apply(JdbcClient.create(ds)));
            } catch (SQLException e) {
                throw new IllegalStateException("Audited registrar transaction failed.", e);
            }
        });
    }

    private <T> T runLockedAuditedTransaction(
            DataSource ds,
            long actorUserId,
            String lockKey,
            int timeoutSeconds,
            Function<JdbcClient, T> work) {
        return appLockService.withTransactionLock(ds, lockKey, timeoutSeconds, jdbc -> {
            try {
                return new ActorContextConnection(ds).callAs(actorUserId, conn -> work.apply(jdbc));
            } catch (SQLException e) {
                throw new IllegalStateException("Audited locked registrar transaction failed.", e);
            }
        });
    }

    private static void ensureSchoolExists(JdbcClient jdbc, long schoolId, String message) {
        long count = jdbc.sql("SELECT COUNT(*) FROM dbo.schools WHERE id = ?")
                .param(schoolId)
                .query(Long.class)
                .single();
        if (count == 0) {
            throw new IllegalArgumentException(message);
        }
    }

    private static void ensureSchoolYearExists(JdbcClient jdbc, long schoolYearId, String message) {
        long count = jdbc.sql("SELECT COUNT(*) FROM dbo.school_years WHERE id = ?")
                .param(schoolYearId)
                .query(Long.class)
                .single();
        if (count == 0) {
            throw new IllegalArgumentException(message);
        }
    }

    private record GradeProgression(RolloverAction action, Long targetSchoolId, String targetGrade) {}

    private static GradeProgression nextGradeProgression(String rawGrade, long currentSchoolId) {
        String canon = canonicalGrade(rawGrade);
        return switch (canon) {
            case "PK" -> new GradeProgression(RolloverAction.PROMOTE, currentSchoolId, "K");
            case "K" -> new GradeProgression(RolloverAction.PROMOTE, currentSchoolId, "01");
            case "01" -> new GradeProgression(RolloverAction.PROMOTE, currentSchoolId, "02");
            case "02" -> new GradeProgression(RolloverAction.PROMOTE, currentSchoolId, "03");
            case "03" -> new GradeProgression(RolloverAction.PROMOTE, currentSchoolId, "04");
            case "04" -> new GradeProgression(RolloverAction.PROMOTE, currentSchoolId, "05");
            case "05" -> new GradeProgression(RolloverAction.PROMOTE, currentSchoolId, "06");
            case "06" -> new GradeProgression(RolloverAction.PROMOTE, currentSchoolId, "07");
            case "07" -> new GradeProgression(RolloverAction.PROMOTE, currentSchoolId, "08");
            case "08" -> new GradeProgression(RolloverAction.PROMOTE, currentSchoolId, "09");
            case "09" -> new GradeProgression(RolloverAction.PROMOTE, currentSchoolId, "10");
            case "10" -> new GradeProgression(RolloverAction.PROMOTE, currentSchoolId, "11");
            case "11" -> new GradeProgression(RolloverAction.PROMOTE, currentSchoolId, "12");
            case "12" -> new GradeProgression(RolloverAction.GRADUATE, null, null);
            default -> new GradeProgression(RolloverAction.SUMMER_HOLD, currentSchoolId, rawGrade);
        };
    }

    private static String normalizeGradeLabel(String raw) {
        if (raw == null) {
            return "";
        }
        String trimmed = raw.strip().toUpperCase(Locale.ROOT);
        if (trimmed.length() > 10) {
            return trimmed.substring(0, 10);
        }
        return trimmed;
    }

    private static String canonicalGrade(String raw) {
        String norm = normalizeGradeLabel(raw);
        return switch (norm) {
            case "PREK", "PRE-K", "PK" -> "PK";
            case "KG", "K", "Y5", "DK" -> "K";
            case "1", "01" -> "01";
            case "2", "02" -> "02";
            case "3", "03" -> "03";
            case "4", "04" -> "04";
            case "5", "05" -> "05";
            case "6", "06" -> "06";
            case "7", "07" -> "07";
            case "8", "08" -> "08";
            case "9", "09" -> "09";
            default -> norm;
        };
    }

    private static String feederKey(long fromSchoolId, String fromGrade) {
        return fromSchoolId + "|" + normalizeGradeLabel(fromGrade);
    }

    private static String normalizeMmcArea(String subjectArea) {
        if (subjectArea == null || subjectArea.isBlank()) {
            return "elective";
        }
        String norm = subjectArea.strip().toLowerCase(Locale.ROOT).replace(' ', '_').replace('-', '_');
        return switch (norm) {
            case "ela", "english", "english_language_arts" -> "ela";
            case "math", "mathematics" -> "math";
            case "science", "sciences" -> "science";
            case "social_studies", "history", "civics", "economics" -> "social_studies";
            case "world_language", "world_languages", "foreign_language" -> "world_language";
            case "vp_arts", "visual_performing_arts", "arts", "music", "art" -> "vp_arts";
            case "pe_health", "physical_education", "health", "pe" -> "pe_health";
            default -> "elective";
        };
    }

    private static String formatGraduationStatus(String status) {
        if (status == null || status.isBlank()) {
            return "Not Evaluated";
        }
        return switch (status.strip().toLowerCase(Locale.ROOT)) {
            case "met" -> "Requirements Met";
            case "on_track" -> "On Track";
            case "behind" -> "Behind Pace";
            case "action_needed" -> "Action Needed";
            default -> status.strip();
        };
    }

    private static String formatAddress(String line1, String line2, String city, String state, String postal) {
        StringBuilder out = new StringBuilder();
        if (line1 != null && !line1.isBlank()) {
            out.append(line1.strip());
        }
        if (line2 != null && !line2.isBlank()) {
            if (!out.isEmpty()) {
                out.append(", ");
            }
            out.append(line2.strip());
        }
        StringBuilder cityStateZip = new StringBuilder();
        if (city != null && !city.isBlank()) {
            cityStateZip.append(city.strip());
        }
        if (state != null && !state.isBlank()) {
            if (!cityStateZip.isEmpty()) {
                cityStateZip.append(", ");
            }
            cityStateZip.append(state.strip());
        }
        if (postal != null && !postal.isBlank()) {
            if (!cityStateZip.isEmpty()) {
                cityStateZip.append(" ");
            }
            cityStateZip.append(postal.strip());
        }
        if (!cityStateZip.isEmpty()) {
            if (!out.isEmpty()) {
                out.append(", ");
            }
            out.append(cityStateZip);
        }
        return out.toString();
    }

    private static String formatAssetLabel(String category, String assetTag, String modelDisplay) {
        String cat = category == null ? "Asset" : category.replace('_', ' ');
        String tag = assetTag == null ? "" : assetTag.strip();
        String model = modelDisplay == null ? "" : modelDisplay.strip();
        StringBuilder sb = new StringBuilder(cat);
        if (!tag.isEmpty()) {
            sb.append(" · ").append(tag);
        }
        if (!model.isEmpty()) {
            sb.append(" (").append(model).append(")");
        }
        return sb.toString();
    }

    private static int dollarsToCents(BigDecimal dollars) {
        if (dollars == null) {
            return 0;
        }
        return dollars.movePointRight(2).setScale(0, RoundingMode.HALF_UP).intValueExact();
    }

    private static String trimToNull(String raw, int maxLen) {
        if (raw == null) {
            return null;
        }
        String trimmed = raw.strip();
        if (trimmed.isEmpty()) {
            return null;
        }
        return trimmed.length() > maxLen ? trimmed.substring(0, maxLen) : trimmed;
    }

    private static Object nullableBigint(Long value) {
        return value == null ? new SqlParameterValue(Types.BIGINT, null) : value;
    }

    private static Object nullableText(String value) {
        return value == null ? new SqlParameterValue(Types.NVARCHAR, null) : value;
    }

    private static Object nullableDate(Date value) {
        return value == null ? new SqlParameterValue(Types.DATE, null) : value;
    }

    private static void appendInClause(StringBuilder sql, String prefix, Set<Long> ids, List<Object> params) {
        if (ids == null || ids.isEmpty()) {
            sql.append(" AND 1 = 0");
            return;
        }
        sql.append(prefix).append(" IN (");
        boolean first = true;
        for (Long id : ids) {
            if (!first) {
                sql.append(", ");
            }
            sql.append("?");
            params.add(id);
            first = false;
        }
        sql.append(")");
    }
}
