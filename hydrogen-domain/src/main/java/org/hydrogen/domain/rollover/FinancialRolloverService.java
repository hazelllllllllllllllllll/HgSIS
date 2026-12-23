package org.hydrogen.domain.rollover;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.sql.Date;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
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
import java.util.UUID;
import javax.sql.DataSource;
import org.hydrogen.db.audit.ActorContextConnection;
import org.hydrogen.db.lock.AppLockService;
import org.hydrogen.domain.rollover.FinancialRolloverModels.*;
import org.springframework.jdbc.core.SqlParameterValue;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

/**
 * Bulk year-end financial balance rollover engine separating Fund 11/29 Student Fees ({@code V028})
 * and Fund 25 Cafeteria / Child Nutrition ({@code V026}) accounts ({@code V092}).
 *
 * <p>Enforces:
 * <ul>
 *   <li>Permission {@code rollover.financial} on every operation;</li>
 *   <li>Read-only dry-run preview ({@link #previewRollover}) classifying {@code returning},
 *       {@code graduating}, and {@code withdrawn} students from linked {@code dbo.rollover_student_decisions}
 *       or grade 12 / enrollment exit status;</li>
 *   <li>Atomic, idempotent execution ({@link #executeRollover}) serialized under {@link AppLockService}
 *       lock {@code financial-rollover:<sourceYearId>:<targetYearId>} inside {@link ActorContextConnection},
 *       posting immutable carry-forward entries and balanced Fund 11/29 GL journal lines without
 *       duplicating ledger postings on retry;</li>
 *   <li>Strict Fund 11/29 vs. Fund 25 isolation on carry-forwards and graduating closeouts
 *       ({@link #resolveGraduatingItem}) — sibling transfers never cross funds;</li>
 *   <li>Automatic transition of graduating cafeteria accounts to {@code graduated_pending_closeout}
 *       during execution and {@code closed} once settled, transferred, or written off.</li>
 * </ul>
 */
public class FinancialRolloverService {

    private static final int LOCK_TIMEOUT_SECONDS = 30;
    private static final Set<String> VALID_SCOPES = Set.of(
            FinancialRolloverModels.SCOPE_BOTH,
            FinancialRolloverModels.SCOPE_FEES,
            FinancialRolloverModels.SCOPE_CAFETERIA);
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final TypeReference<Map<String, Object>> MAP_TYPE = new TypeReference<>() {};

    private final AppLockService locks;
    private final Clock clock;

    public FinancialRolloverService() {
        this(new AppLockService(), Clock.systemUTC());
    }

    public FinancialRolloverService(AppLockService locks) {
        this(locks, Clock.systemUTC());
    }

    public FinancialRolloverService(AppLockService locks, Clock clock) {
        this.locks = Objects.requireNonNull(locks, "locks");
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    // ---- Authorization & Scope --------------------------------------------------------------------------

    private record RolloverScope(boolean granted, boolean districtWide, Set<Long> schoolIds) {
        static RolloverScope denied() {
            return new RolloverScope(false, false, Set.of());
        }

        boolean allowsSchool(Long schoolId) {
            if (!granted) {
                return false;
            }
            if (districtWide || schoolId == null) {
                return true;
            }
            return schoolIds.contains(schoolId);
        }
    }

    public boolean hasFinancialRolloverAccess(DataSource ds, long actorUserId) {
        Objects.requireNonNull(ds, "ds");
        return resolveScope(ds, actorUserId).granted();
    }

    private RolloverScope requireRolloverScope(DataSource ds, long actorUserId) {
        RolloverScope scope = resolveScope(ds, actorUserId);
        if (!scope.granted()) {
            throw new SecurityException(
                    "Not authorized for financial rollover (requires " + FinancialRolloverModels.PERM_FINANCIAL_ROLLOVER + ").");
        }
        return scope;
    }

    private RolloverScope resolveScope(DataSource ds, long actorUserId) {
        if (actorUserId <= 0) {
            return RolloverScope.denied();
        }
        record Row(Long schoolId) {}
        List<Row> rows = JdbcClient.create(ds)
                .sql("""
                        SELECT ura.school_id
                        FROM dbo.user_role_assignments AS ura
                        JOIN dbo.roles AS r ON r.id = ura.role_id
                        JOIN dbo.users AS u ON u.id = ura.user_id
                             AND u.status COLLATE DATABASE_DEFAULT = N'active' COLLATE DATABASE_DEFAULT
                        JOIN dbo.role_permissions AS rp ON rp.role_id = r.id
                        WHERE ura.user_id = ?
                          AND ura.active = 1
                          AND (ura.ended_at IS NULL OR ura.ended_at > SYSUTCDATETIME())
                          AND rp.permission_key COLLATE DATABASE_DEFAULT = N'rollover.financial' COLLATE DATABASE_DEFAULT
                        """)
                .param(actorUserId)
                .query((rs, n) -> {
                    long sid = rs.getLong("school_id");
                    return new Row(rs.wasNull() ? null : sid);
                })
                .list();
        if (rows.isEmpty()) {
            return RolloverScope.denied();
        }
        boolean districtWide = false;
        Set<Long> schoolIds = new LinkedHashSet<>();
        for (Row row : rows) {
            if (row.schoolId() == null) {
                districtWide = true;
            } else {
                schoolIds.add(row.schoolId());
            }
        }
        return new RolloverScope(true, districtWide, Set.copyOf(schoolIds));
    }

    // ---- Dashboard & Read Operations --------------------------------------------------------------------

    public RolloverDashboard loadDashboard(DataSource ds, long actorUserId) {
        Objects.requireNonNull(ds, "ds");
        RolloverScope scope = requireRolloverScope(ds, actorUserId);
        JdbcClient jdbc = JdbcClient.create(ds);

        List<SchoolYearOption> years = jdbc.sql("""
                        SELECT id, name, starts_on, ends_on, is_current
                        FROM dbo.school_years
                        ORDER BY starts_on DESC, id DESC
                        """)
                .query((rs, n) -> new SchoolYearOption(
                        rs.getLong("id"),
                        rs.getString("name"),
                        toLocalDate(rs.getDate("starts_on")),
                        toLocalDate(rs.getDate("ends_on")),
                        rs.getBoolean("is_current")))
                .list();

        List<EnrollmentRolloverRunOption> enrollmentRuns = jdbc.sql("""
                        SELECT TOP 20 rr.id, rr.source_school_year_id, sy1.name AS source_year_name,
                               rr.target_school_year_id, sy2.name AS target_year_name,
                               rr.status, rr.total_students
                        FROM dbo.rollover_runs AS rr
                        JOIN dbo.school_years AS sy1 ON sy1.id = rr.source_school_year_id
                        JOIN dbo.school_years AS sy2 ON sy2.id = rr.target_school_year_id
                        WHERE rr.status COLLATE DATABASE_DEFAULT <> N'rolled_back' COLLATE DATABASE_DEFAULT
                        ORDER BY rr.created_at DESC, rr.id DESC
                        """)
                .query((rs, n) -> new EnrollmentRolloverRunOption(
                        rs.getLong("id"),
                        rs.getLong("source_school_year_id"),
                        rs.getString("source_year_name"),
                        rs.getLong("target_school_year_id"),
                        rs.getString("target_year_name"),
                        rs.getString("status"),
                        rs.getInt("total_students")))
                .list();

        List<RolloverRunSummary> recentRuns = jdbc.sql("""
                        SELECT TOP 30 fr.id, fr.source_school_year_id, sy1.name AS source_year_name,
                               fr.target_school_year_id, sy2.name AS target_year_name,
                               fr.enrollment_rollover_run_id, fr.scope, fr.status,
                               fr.total_items, fr.carry_forward_count, fr.graduating_queue_count,
                               fr.fee_carry_forward_cents, fr.cafeteria_carry_forward_cents,
                               fr.graduating_credit_cents, fr.graduating_debit_cents,
                               fr.summary_json, fr.created_by_user_id, fr.executed_by_user_id,
                               fr.executed_at, fr.created_at
                        FROM dbo.financial_rollover_runs AS fr
                        JOIN dbo.school_years AS sy1 ON sy1.id = fr.source_school_year_id
                        JOIN dbo.school_years AS sy2 ON sy2.id = fr.target_school_year_id
                        ORDER BY fr.created_at DESC, fr.id DESC
                        """)
                .query(FinancialRolloverService::mapRunSummary)
                .list();

        return new RolloverDashboard(years, enrollmentRuns, recentRuns, scope.districtWide());
    }

    public RolloverRunDetail loadRunDetail(
            DataSource ds,
            long actorUserId,
            long rolloverRunId,
            String domainFilter,
            String progressionFilter,
            String dispositionFilter) {
        Objects.requireNonNull(ds, "ds");
        RolloverScope scope = requireRolloverScope(ds, actorUserId);
        JdbcClient jdbc = JdbcClient.create(ds);
        RolloverRunSummary run = loadRunSummaryOrThrow(jdbc, rolloverRunId);
        List<RolloverItemView> items = loadItemsForRun(
                jdbc, rolloverRunId, scope, domainFilter, progressionFilter, dispositionFilter, false);
        return new RolloverRunDetail(run, items, run.isExecuted());
    }

    public RolloverRunDetail loadGraduatingQueue(
            DataSource ds,
            long actorUserId,
            long rolloverRunId,
            String domainFilter) {
        Objects.requireNonNull(ds, "ds");
        RolloverScope scope = requireRolloverScope(ds, actorUserId);
        JdbcClient jdbc = JdbcClient.create(ds);
        RolloverRunSummary run = loadRunSummaryOrThrow(jdbc, rolloverRunId);
        List<RolloverItemView> items = loadItemsForRun(
                jdbc, rolloverRunId, scope, domainFilter, "graduating_or_withdrawn", null, true);
        return new RolloverRunDetail(run, items, run.isExecuted());
    }

    // ---- 1. Preview Rollover (Read-Only Calculation -> Preview Run + Items) -----------------------------

    /**
     * Calculates a read-only financial rollover preview separating Fund 11/29 ({@code fees}) and
     * Fund 25 ({@code cafeteria}) balances, classifying each student as {@code returning},
     * {@code graduating}, or {@code withdrawn}, and persisting a {@code preview} run without
     * mutating any student fee or cafeteria ledger.
     */
    public RolloverRunDetail previewRollover(
            DataSource ds, long actorUserId, PreviewRolloverRequest req) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(req, "req");
        RolloverScope scope = requireRolloverScope(ds, actorUserId);

        if (req.sourceSchoolYearId() <= 0 || req.targetSchoolYearId() <= 0) {
            throw new IllegalArgumentException("Source and target school years are required.");
        }
        if (req.sourceSchoolYearId() == req.targetSchoolYearId()) {
            throw new IllegalArgumentException("Source and target school years must be different.");
        }
        String rolloverScope = normalizeScope(req.scope());
        Long enrollmentRunId = req.enrollmentRolloverRunId();
        if (enrollmentRunId != null && enrollmentRunId <= 0) {
            enrollmentRunId = null;
        }
        final Long linkedEnrollmentRunId = enrollmentRunId;

        JdbcClient outer = JdbcClient.create(ds);
        ensureSchoolYearExists(outer, req.sourceSchoolYearId(), "Source school year not found.");
        ensureSchoolYearExists(outer, req.targetSchoolYearId(), "Target school year not found.");
        if (linkedEnrollmentRunId != null) {
            String enrStatus = outer.sql("SELECT status FROM dbo.rollover_runs WHERE id = ?")
                    .param(linkedEnrollmentRunId)
                    .query(String.class)
                    .optional()
                    .orElseThrow(() -> new IllegalArgumentException(
                            "Enrollment rollover run not found: " + linkedEnrollmentRunId));
            if ("rolled_back".equalsIgnoreCase(enrStatus)) {
                throw new IllegalArgumentException(
                        "Cannot link a rolled-back enrollment rollover run: " + linkedEnrollmentRunId);
            }
        }

        // Load optional enrollment rollover decisions map: student_id -> action
        Map<Long, String> decisionByStudent = linkedEnrollmentRunId == null
                ? Map.of()
                : loadEnrollmentDecisions(outer, linkedEnrollmentRunId);

        record CandidateItem(
                long studentId,
                Long schoolId,
                String ledgerDomain,
                String fundCode,
                long openingBalanceCents,
                BigDecimal openingBalanceDollars,
                String studentProgression,
                String disposition) {}

        List<CandidateItem> candidates = new ArrayList<>();

        // Fees (Fund 11 / Fund 29)
        if (FinancialRolloverModels.SCOPE_BOTH.equals(rolloverScope)
                || FinancialRolloverModels.SCOPE_FEES.equals(rolloverScope)) {
            record FeeRow(long studentId, Long schoolId, String gradeLevel, String studentStatus,
                          String latestEnrollmentStatus, BigDecimal currentBalance) {}
            List<FeeRow> feeRows = outer.sql("""
                            SELECT a.student_id, s.school_id, s.grade_level, s.status AS student_status,
                                   (SELECT TOP 1 e.status
                                    FROM dbo.enrollments AS e
                                    WHERE e.student_id = s.id
                                    ORDER BY CASE WHEN e.status COLLATE DATABASE_DEFAULT = N'active' COLLATE DATABASE_DEFAULT THEN 0 ELSE 1 END,
                                             e.start_date DESC, e.id DESC) AS latest_enrollment_status,
                                   a.current_balance
                            FROM dbo.fee_student_accounts AS a
                            JOIN dbo.students AS s ON s.id = a.student_id
                            WHERE a.current_balance <> 0.00
                            ORDER BY s.last_name ASC, s.first_name ASC, a.student_id ASC
                            """)
                    .query((rs, n) -> {
                        long sid = rs.getLong("school_id");
                        Long schId = rs.wasNull() ? null : sid;
                        return new FeeRow(
                                rs.getLong("student_id"),
                                schId,
                                rs.getString("grade_level"),
                                rs.getString("student_status"),
                                rs.getString("latest_enrollment_status"),
                                rs.getBigDecimal("current_balance"));
                    })
                    .list();

            Map<Long, String> feeFundByStudent = loadPrimaryFeeFunds(outer, req.sourceSchoolYearId());
            for (FeeRow row : feeRows) {
                if (!scope.allowsSchool(row.schoolId())) {
                    continue;
                }
                BigDecimal dollars = FinancialRolloverModels.money(row.currentBalance());
                long cents = FinancialRolloverModels.dollarsToCents(dollars);
                if (cents == 0L) {
                    continue;
                }
                String fundCode = normalizeFeeFundCode(feeFundByStudent.get(row.studentId()));
                String progression = classifyProgression(
                        decisionByStudent.get(row.studentId()),
                        row.studentStatus(),
                        row.latestEnrollmentStatus(),
                        row.gradeLevel());
                String disposition = initialDisposition(FinancialRolloverModels.DOMAIN_FEES, cents, progression);
                candidates.add(new CandidateItem(
                        row.studentId(), row.schoolId(), FinancialRolloverModels.DOMAIN_FEES,
                        fundCode, cents, dollars, progression, disposition));
            }
        }

        // Cafeteria (Fund 25)
        if (FinancialRolloverModels.SCOPE_BOTH.equals(rolloverScope)
                || FinancialRolloverModels.SCOPE_CAFETERIA.equals(rolloverScope)) {
            record CafRow(long studentId, Long schoolId, String gradeLevel, String studentStatus,
                          String latestEnrollmentStatus, long balanceCents) {}
            List<CafRow> cafRows = outer.sql("""
                            SELECT a.student_id, COALESCE(s.school_id, a.school_id) AS school_id,
                                   s.grade_level, s.status AS student_status,
                                   (SELECT TOP 1 e.status
                                    FROM dbo.enrollments AS e
                                    WHERE e.student_id = s.id
                                    ORDER BY CASE WHEN e.status COLLATE DATABASE_DEFAULT = N'active' COLLATE DATABASE_DEFAULT THEN 0 ELSE 1 END,
                                             e.start_date DESC, e.id DESC) AS latest_enrollment_status,
                                   a.balance_cents
                            FROM dbo.cafeteria_accounts AS a
                            JOIN dbo.students AS s ON s.id = a.student_id
                            WHERE a.account_type COLLATE DATABASE_DEFAULT = N'student' COLLATE DATABASE_DEFAULT
                              AND a.balance_cents <> 0
                              AND a.status COLLATE DATABASE_DEFAULT <> N'closed' COLLATE DATABASE_DEFAULT
                            ORDER BY s.last_name ASC, s.first_name ASC, a.student_id ASC
                            """)
                    .query((rs, n) -> {
                        long sid = rs.getLong("school_id");
                        Long schId = rs.wasNull() ? null : sid;
                        return new CafRow(
                                rs.getLong("student_id"),
                                schId,
                                rs.getString("grade_level"),
                                rs.getString("student_status"),
                                rs.getString("latest_enrollment_status"),
                                rs.getLong("balance_cents"));
                    })
                    .list();

            for (CafRow row : cafRows) {
                if (!scope.allowsSchool(row.schoolId())) {
                    continue;
                }
                long cents = row.balanceCents();
                if (cents == 0L) {
                    continue;
                }
                BigDecimal dollars = FinancialRolloverModels.centsToDollars(cents);
                String progression = classifyProgression(
                        decisionByStudent.get(row.studentId()),
                        row.studentStatus(),
                        row.latestEnrollmentStatus(),
                        row.gradeLevel());
                String disposition = initialDisposition(FinancialRolloverModels.DOMAIN_CAFETERIA, cents, progression);
                candidates.add(new CandidateItem(
                        row.studentId(), row.schoolId(), FinancialRolloverModels.DOMAIN_CAFETERIA,
                        FinancialRolloverModels.FUND_FOOD_SERVICE, cents, dollars, progression, disposition));
            }
        }

        // Compute exact run summary totals
        int totalItems = candidates.size();
        int carryForwardCount = 0;
        int graduatingQueueCount = 0;
        long feeCarryForwardCents = 0L;
        long cafeteriaCarryForwardCents = 0L;
        long graduatingCreditCents = 0L;
        long graduatingDebitCents = 0L;

        long fund11CarryForwardCents = 0L;
        long fund29CarryForwardCents = 0L;
        long fund25CarryForwardCents = 0L;
        int feesItemCount = 0;
        int cafeteriaItemCount = 0;
        int returningCount = 0;
        int graduatingCount = 0;
        int withdrawnCount = 0;

        for (CandidateItem item : candidates) {
            boolean isFees = FinancialRolloverModels.DOMAIN_FEES.equals(item.ledgerDomain());
            if (isFees) {
                feesItemCount++;
            } else {
                cafeteriaItemCount++;
            }

            if (FinancialRolloverModels.PROG_RETURNING.equals(item.studentProgression())) {
                returningCount++;
                carryForwardCount++;
                if (isFees) {
                    feeCarryForwardCents += item.openingBalanceCents();
                    if (FinancialRolloverModels.FUND_ACTIVITY.equals(item.fundCode())) {
                        fund29CarryForwardCents += item.openingBalanceCents();
                    } else {
                        fund11CarryForwardCents += item.openingBalanceCents();
                    }
                } else {
                    cafeteriaCarryForwardCents += item.openingBalanceCents();
                    fund25CarryForwardCents += item.openingBalanceCents();
                }
            } else {
                if (FinancialRolloverModels.PROG_GRADUATING.equals(item.studentProgression())) {
                    graduatingCount++;
                } else {
                    withdrawnCount++;
                }
                graduatingQueueCount++;
                if (isStudentCredit(item.ledgerDomain(), item.openingBalanceCents())) {
                    graduatingCreditCents += Math.abs(item.openingBalanceCents());
                } else {
                    graduatingDebitCents += Math.abs(item.openingBalanceCents());
                }
            }
        }

        FundBreakdownSummary breakdown = new FundBreakdownSummary(
                fund11CarryForwardCents,
                fund29CarryForwardCents,
                fund25CarryForwardCents,
                feesItemCount,
                cafeteriaItemCount,
                returningCount,
                graduatingCount,
                withdrawnCount);
        String summaryJson = serializeBreakdown(breakdown);

        final int finalTotalItems = totalItems;
        final int finalCarryForwardCount = carryForwardCount;
        final int finalGraduatingQueueCount = graduatingQueueCount;
        final long finalFeeCarryForwardCents = feeCarryForwardCents;
        final long finalCafCarryForwardCents = cafeteriaCarryForwardCents;
        final long finalGradCreditCents = graduatingCreditCents;
        final long finalGradDebitCents = graduatingDebitCents;

        long runId = runAuditedTransaction(ds, actorUserId, jdbc -> {
            long insertedRunId = jdbc.sql("""
                            SET NOCOUNT ON;
                            INSERT INTO dbo.financial_rollover_runs (
                                source_school_year_id, target_school_year_id, enrollment_rollover_run_id,
                                scope, status, total_items, carry_forward_count, graduating_queue_count,
                                fee_carry_forward_cents, cafeteria_carry_forward_cents,
                                graduating_credit_cents, graduating_debit_cents,
                                summary_json, created_by_user_id
                            ) VALUES (?, ?, ?, ?, N'preview', ?, ?, ?, ?, ?, ?, ?, ?, ?);
                            SELECT CAST(SCOPE_IDENTITY() AS BIGINT);
                            """)
                    .params(
                            req.sourceSchoolYearId(),
                            req.targetSchoolYearId(),
                            sqlLong(linkedEnrollmentRunId),
                            rolloverScope,
                            finalTotalItems,
                            finalCarryForwardCount,
                            finalGraduatingQueueCount,
                            finalFeeCarryForwardCents,
                            finalCafCarryForwardCents,
                            finalGradCreditCents,
                            finalGradDebitCents,
                            summaryJson,
                            actorUserId)
                    .query(Long.class)
                    .single();

            for (CandidateItem item : candidates) {
                String idempKey = "fin-rollover:" + insertedRunId + ":" + item.ledgerDomain() + ":" + item.studentId();
                jdbc.sql("""
                                INSERT INTO dbo.financial_rollover_items (
                                    rollover_run_id, student_id, school_id, ledger_domain, fund_code,
                                    opening_balance_cents, opening_balance_dollars,
                                    student_progression, disposition, idempotency_key
                                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                                """)
                        .params(
                                insertedRunId,
                                item.studentId(),
                                sqlLong(item.schoolId()),
                                item.ledgerDomain(),
                                item.fundCode(),
                                item.openingBalanceCents(),
                                item.openingBalanceDollars(),
                                item.studentProgression(),
                                item.disposition(),
                                idempKey)
                        .update();
            }
            return insertedRunId;
        });

        return loadRunDetail(ds, actorUserId, runId, null, null, null);
    }

    // ---- 2. Atomic, Idempotent Execution Under AppLockService -------------------------------------------

    /**
     * Atomically executes a previewed financial rollover run under {@link AppLockService} lock
     * {@code financial-rollover:<sourceYearId>:<targetYearId>} inside {@link ActorContextConnection}.
     *
     * <p>Idempotent: calling {@code executeRollover} on an already-{@code executed} run returns the
     * existing run summary and items with {@code alreadyExecuted = true} and posts zero duplicate
     * ledger entries.
     */
    public RolloverRunDetail executeRollover(DataSource ds, long actorUserId, long rolloverRunId) {
        Objects.requireNonNull(ds, "ds");
        RolloverScope scope = requireRolloverScope(ds, actorUserId);

        JdbcClient outer = JdbcClient.create(ds);
        RolloverRunSummary preCheck = loadRunSummaryOrThrow(outer, rolloverRunId);
        String lockKey = "financial-rollover:" + preCheck.sourceSchoolYearId() + ":" + preCheck.targetSchoolYearId();

        return locks.withTransactionLock(ds, lockKey, LOCK_TIMEOUT_SECONDS, jdbc -> {
            try {
                return new ActorContextConnection(ds).callAs(actorUserId, conn -> {
                    RolloverRunSummary currentRun = loadRunSummaryOrThrow(jdbc, rolloverRunId);
                    if (currentRun.isExecuted()) {
                        List<RolloverItemView> existingItems = loadItemsForRun(
                                jdbc, rolloverRunId, scope, null, null, null, false);
                        return new RolloverRunDetail(currentRun, existingItems, true);
                    }

                    FeeGlDefaults glDefaults = loadFeeGlDefaults(jdbc);
                    LocalDate postingDate = LocalDate.now(clock.withZone(ZoneOffset.UTC));
                    LocalDateTime nowUtc = LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC);

                    List<RolloverItemView> items = loadItemsForRun(
                            jdbc, rolloverRunId, scope, null, null, null, false);

                    for (RolloverItemView item : items) {
                        if (FinancialRolloverModels.PROG_RETURNING.equalsIgnoreCase(item.studentProgression())
                                && FinancialRolloverModels.DISP_CARRY_FORWARD.equalsIgnoreCase(item.disposition())) {
                            if (FinancialRolloverModels.DOMAIN_FEES.equalsIgnoreCase(item.ledgerDomain())) {
                                if (item.feeLedgerTxnId() != null) {
                                    continue;
                                }
                                executeFeeCarryForward(jdbc, currentRun, item, glDefaults, postingDate, actorUserId);
                            } else if (FinancialRolloverModels.DOMAIN_CAFETERIA.equalsIgnoreCase(item.ledgerDomain())) {
                                if (item.cafeteriaLedgerTxnId() != null) {
                                    continue;
                                }
                                executeCafeteriaCarryForward(jdbc, currentRun, item, nowUtc, actorUserId);
                            }
                        } else if (FinancialRolloverModels.PROG_GRADUATING.equalsIgnoreCase(item.studentProgression())
                                && FinancialRolloverModels.DOMAIN_CAFETERIA.equalsIgnoreCase(item.ledgerDomain())) {
                            // Transition graduating senior cafeteria accounts to graduated_pending_closeout
                            jdbc.sql("""
                                            UPDATE dbo.cafeteria_accounts
                                            SET status = N'graduated_pending_closeout',
                                                updated_at = SYSUTCDATETIME()
                                            WHERE student_id = ?
                                              AND account_type COLLATE DATABASE_DEFAULT = N'student' COLLATE DATABASE_DEFAULT
                                              AND status COLLATE DATABASE_DEFAULT = N'active' COLLATE DATABASE_DEFAULT
                                            """)
                                    .param(item.studentId())
                                    .update();
                        }
                    }

                    jdbc.sql("""
                                    UPDATE dbo.financial_rollover_runs
                                    SET status = N'executed',
                                        executed_by_user_id = ?,
                                        executed_at = SYSUTCDATETIME(),
                                        updated_at = SYSUTCDATETIME()
                                    WHERE id = ?
                                    """)
                            .params(actorUserId, rolloverRunId)
                            .update();

                    RolloverRunSummary updatedRun = loadRunSummaryOrThrow(jdbc, rolloverRunId);
                    List<RolloverItemView> updatedItems = loadItemsForRun(
                            jdbc, rolloverRunId, scope, null, null, null, false);
                    return new RolloverRunDetail(updatedRun, updatedItems, false);
                });
            } catch (SQLException e) {
                throw new IllegalStateException("Failed to execute financial rollover run " + rolloverRunId, e);
            }
        });
    }

    private void executeFeeCarryForward(
            JdbcClient jdbc,
            RolloverRunSummary run,
            RolloverItemView item,
            FeeGlDefaults glDefaults,
            LocalDate postingDate,
            long actorUserId) {
        String fundCode = normalizeFeeFundCode(item.fundCode());
        if (FinancialRolloverModels.FUND_FOOD_SERVICE.equals(fundCode)) {
            throw new IllegalStateException("Fund 25 cannot be posted in fee carry-forward.");
        }

        record FeeAccountRow(long accountId, BigDecimal currentBalance) {}
        FeeAccountRow acct = jdbc.sql("""
                        SELECT id, current_balance
                        FROM dbo.fee_student_accounts
                        WHERE student_id = ?
                        """)
                .param(item.studentId())
                .query((rs, n) -> new FeeAccountRow(rs.getLong("id"), rs.getBigDecimal("current_balance")))
                .optional()
                .orElseThrow(() -> new IllegalStateException(
                        "Fee student account not found for student " + item.studentId()));

        BigDecimal carryAmt = FinancialRolloverModels.centsToDollars(item.openingBalanceCents());
        if (carryAmt.signum() == 0) {
            return;
        }
        long schoolId = item.schoolId() != null ? item.schoolId() : loadStudentSchoolId(jdbc, item.studentId());
        BigDecimal curBal = FinancialRolloverModels.money(acct.currentBalance());
        BigDecimal midBal = FinancialRolloverModels.money(curBal.subtract(carryAmt));
        String pairUuid = UUID.randomUUID().toString();
        String closeMemo = truncate(
                "Year-end Fund " + fundCode + " carry-forward closeout (" + run.sourceYearName()
                        + " -> " + run.targetYearName() + ")", 300);
        String openMemo = truncate(
                "Year-end Fund " + fundCode + " balance carry-forward (" + run.sourceYearName()
                        + " -> " + run.targetYearName() + ")", 300);

        // 1. Source-year closeout entry (keeps SUM(signed_amount) == current_balance)
        insertFeeLedgerTxn(
                jdbc, acct.accountId(), item.studentId(), schoolId, run.sourceSchoolYearId(),
                "adjustment", "year_end_carryforward", carryAmt.negate(), midBal,
                "none", pairUuid, closeMemo, actorUserId);

        // 2. Target-year opening carry-forward entry (restores exact current_balance in target year)
        long openTxnId = insertFeeLedgerTxn(
                jdbc, acct.accountId(), item.studentId(), schoolId, run.targetSchoolYearId(),
                "adjustment", "year_end_carryforward", carryAmt, curBal,
                "none", pairUuid, openMemo, actorUserId);

        // 3. Balanced Fund 11/29 GL journal lines on target-year carry-forward
        String eem = loadSchoolEemCode(jdbc, schoolId);
        String arGl = arGlForFund(glDefaults, fundCode);
        String carryRevenueGl = formatMpsamAccount(fundCode, "0199", "0000", "000", "0000", eem);
        BigDecimal absAmt = carryAmt.abs();
        if (carryAmt.signum() > 0) {
            // Student owes fees: Debit AR, Credit Carry-Forward Revenue/Equity
            postBalancedFeeGlLines(jdbc, openTxnId, schoolId, run.targetSchoolYearId(), postingDate,
                    fundCode, "0199", arGl, carryRevenueGl, absAmt, openMemo);
        } else {
            // Student holds fee credit: Debit Carry-Forward Credit Control, Credit Unearned/AR
            postBalancedFeeGlLines(jdbc, openTxnId, schoolId, run.targetSchoolYearId(), postingDate,
                    fundCode, "0199", carryRevenueGl, arGl, absAmt, openMemo);
        }

        jdbc.sql("""
                        UPDATE dbo.fee_student_accounts
                        SET current_balance = ?,
                            last_activity_at = SYSUTCDATETIME(),
                            updated_at = SYSUTCDATETIME()
                        WHERE id = ?
                        """)
                .params(curBal, acct.accountId())
                .update();

        jdbc.sql("""
                        UPDATE dbo.financial_rollover_items
                        SET fee_ledger_txn_id = ?,
                            resolved_by_user_id = ?,
                            resolved_at = SYSUTCDATETIME(),
                            updated_at = SYSUTCDATETIME()
                        WHERE id = ?
                        """)
                .params(openTxnId, actorUserId, item.id())
                .update();
    }

    private void executeCafeteriaCarryForward(
            JdbcClient jdbc,
            RolloverRunSummary run,
            RolloverItemView item,
            LocalDateTime nowUtc,
            long actorUserId) {
        if (!FinancialRolloverModels.FUND_FOOD_SERVICE.equals(item.fundCode())) {
            throw new IllegalStateException("Cafeteria carry-forward must strictly use Fund 25.");
        }

        record CafAccountRow(long accountId, long balanceCents) {}
        CafAccountRow acct = jdbc.sql("""
                        SELECT id, balance_cents
                        FROM dbo.cafeteria_accounts
                        WHERE student_id = ?
                          AND account_type COLLATE DATABASE_DEFAULT = N'student' COLLATE DATABASE_DEFAULT
                        """)
                .param(item.studentId())
                .query((rs, n) -> new CafAccountRow(rs.getLong("id"), rs.getLong("balance_cents")))
                .optional()
                .orElseThrow(() -> new IllegalStateException(
                        "Cafeteria student account not found for student " + item.studentId()));

        long carryCents = item.openingBalanceCents();
        if (carryCents == 0L) {
            return;
        }
        long curBalCents = acct.balanceCents();
        long midBalCents = curBalCents - carryCents;
        String pairUuid = UUID.randomUUID().toString();
        String baseRef = item.idempotencyKey() != null
                ? item.idempotencyKey()
                : ("fin-rollover:" + run.id() + ":cafeteria:" + item.studentId());
        String closeMemo = truncate(
                "Year-end Fund 25 carry-forward closeout (" + run.sourceYearName()
                        + " -> " + run.targetYearName() + ")", 300);
        String openMemo = truncate(
                "Year-end Fund 25 balance carry-forward (" + run.sourceYearName()
                        + " -> " + run.targetYearName() + ")", 300);

        // 1. Source-year closeout entry (preserves SUM(amount_cents) == balance_cents)
        insertCafeteriaLedgerTxn(
                jdbc, acct.accountId(), "year_end_carryforward",
                -carryCents, midBalCents, pairUuid, truncate(baseRef + ":close", 100),
                closeMemo, actorUserId, nowUtc);

        // 2. Target-year opening carry-forward entry (restores exact balance_cents)
        long openTxnId = insertCafeteriaLedgerTxn(
                jdbc, acct.accountId(), "year_end_carryforward",
                carryCents, curBalCents, pairUuid, truncate(baseRef + ":open", 100),
                openMemo, actorUserId, nowUtc);

        jdbc.sql("""
                        UPDATE dbo.cafeteria_accounts
                        SET balance_cents = ?,
                            balance_dollars = ?,
                            updated_at = SYSUTCDATETIME()
                        WHERE id = ?
                        """)
                .params(curBalCents, FinancialRolloverModels.centsToDollars(curBalCents), acct.accountId())
                .update();

        jdbc.sql("""
                        UPDATE dbo.financial_rollover_items
                        SET cafeteria_ledger_txn_id = ?,
                            resolved_by_user_id = ?,
                            resolved_at = SYSUTCDATETIME(),
                            updated_at = SYSUTCDATETIME()
                        WHERE id = ?
                        """)
                .params(openTxnId, actorUserId, item.id())
                .update();
    }

    // ---- 3. Graduating / Withdrawn Closeout Resolution (Strict Same-Fund Isolation) ---------------------

    /**
     * Resolves a graduating or withdrawn student's closeout item via immutable ledger entries:
     * <ul>
     *   <li>{@code settled} (or {@code refund}): issues a refund entry for positive credit balances
     *       (or marks already-zeroed debt settled) and closes cafeteria accounts;</li>
     *   <li>{@code sibling_transfer}: transfers a student's credit balance to a verified active household
     *       sibling strictly within the SAME fund (Fund 11/29 -> Fund 11/29, Fund 25 -> Fund 25);</li>
     *   <li>{@code write_off}: writes off the remaining balance via {@code year_end_writeoff} and
     *       reconciles open obligations / closes cafeteria accounts.</li>
     * </ul>
     */
    public RolloverItemView resolveGraduatingItem(
            DataSource ds, long actorUserId, long itemId, ResolveGraduatingItemRequest req) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(req, "req");
        RolloverScope scope = requireRolloverScope(ds, actorUserId);

        String action = normalizeResolutionAction(req.disposition());
        String note = req.resolutionNote() == null ? null : truncate(req.resolutionNote().trim(), 500);
        if (note != null && note.isEmpty()) {
            note = null;
        }
        final String cleanNote = note;
        final Long targetSiblingId = req.targetSiblingStudentId();

        return locks.withTransactionLock(ds, "financial-rollover:item:" + itemId, LOCK_TIMEOUT_SECONDS, jdbc -> {
            try {
                return new ActorContextConnection(ds).callAs(actorUserId, conn -> {
                    RolloverItemView item = loadSingleItemOrThrow(jdbc, itemId);
                    if (!scope.allowsSchool(item.schoolId())) {
                        throw new SecurityException("Rollover item is outside your school reach.");
                    }
                    RolloverRunSummary run = loadRunSummaryOrThrow(jdbc, item.rolloverRunId());
                    if (!run.isExecuted()) {
                        throw new IllegalStateException(
                                "Execute rollover run #" + run.id() + " before resolving graduating closeout items.");
                    }
                    if (!item.isGraduatingOrWithdrawn()) {
                        throw new IllegalArgumentException(
                                "Only graduating or withdrawn student items can be resolved in the closeout queue.");
                    }
                    if (item.isResolved() || item.feeLedgerTxnId() != null || item.cafeteriaLedgerTxnId() != null) {
                        throw new IllegalStateException("This graduating closeout item has already been resolved.");
                    }

                    FeeGlDefaults glDefaults = loadFeeGlDefaults(jdbc);
                    LocalDate postingDate = LocalDate.now(clock.withZone(ZoneOffset.UTC));
                    LocalDateTime nowUtc = LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC);

                    if (FinancialRolloverModels.DOMAIN_FEES.equalsIgnoreCase(item.ledgerDomain())) {
                        resolveFeeGraduatingItem(
                                jdbc, run, item, action, targetSiblingId, cleanNote, glDefaults, postingDate, actorUserId);
                    } else if (FinancialRolloverModels.DOMAIN_CAFETERIA.equalsIgnoreCase(item.ledgerDomain())) {
                        resolveCafeteriaGraduatingItem(
                                jdbc, run, item, action, targetSiblingId, cleanNote, nowUtc, actorUserId);
                    } else {
                        throw new IllegalStateException("Unsupported ledger domain: " + item.ledgerDomain());
                    }

                    RolloverItemView refreshed = loadSingleItemOrThrow(jdbc, itemId);
                    List<EligibleSiblingOption> siblings = loadEligibleSiblings(jdbc, refreshed.studentId());
                    return withSiblings(refreshed, siblings);
                });
            } catch (SQLException e) {
                throw new IllegalStateException("Failed to resolve graduating rollover item " + itemId, e);
            }
        });
    }

    private void resolveFeeGraduatingItem(
            JdbcClient jdbc,
            RolloverRunSummary run,
            RolloverItemView item,
            String action,
            Long targetSiblingId,
            String note,
            FeeGlDefaults glDefaults,
            LocalDate postingDate,
            long actorUserId) {
        String fundCode = normalizeFeeFundCode(item.fundCode());
        if (FinancialRolloverModels.FUND_FOOD_SERVICE.equals(fundCode)) {
            throw new IllegalStateException("Fund 25 cannot be resolved in the Fees ledger.");
        }

        long acctId = ensureFeeAccount(jdbc, item.studentId());
        BigDecimal curBal = FinancialRolloverModels.money(jdbc.sql(
                        "SELECT current_balance FROM dbo.fee_student_accounts WHERE id = ?")
                .param(acctId)
                .query(BigDecimal.class)
                .single());
        long schoolId = item.schoolId() != null ? item.schoolId() : loadStudentSchoolId(jdbc, item.studentId());

        switch (action) {
            case FinancialRolloverModels.DISP_SETTLED -> {
                if (curBal.signum() < 0) {
                    // Refund positive credit balance to zero
                    BigDecimal refundAmt = curBal.abs();
                    String memo = truncate(
                            note != null ? note : ("Year-end Fund " + fundCode + " graduating refund"), 300);
                    long txnId = insertFeeLedgerTxn(
                            jdbc, acctId, item.studentId(), schoolId, run.sourceSchoolYearId(),
                            "refund", "year_end_refund", refundAmt, FinancialRolloverModels.ZERO,
                            "check", null, memo, actorUserId);
                    String eem = loadSchoolEemCode(jdbc, schoolId);
                    String revGl = formatMpsamAccount(fundCode, "0199", "0000", "000", "0000", eem);
                    postBalancedFeeGlLines(jdbc, txnId, schoolId, run.sourceSchoolYearId(), postingDate,
                            fundCode, "0199", revGl, cashGlForFund(glDefaults, fundCode), refundAmt, memo);
                    updateFeeAccountBalance(jdbc, acctId, FinancialRolloverModels.ZERO);
                    markItemResolved(jdbc, item.id(), FinancialRolloverModels.DISP_SETTLED, null, txnId, null, note, actorUserId);
                } else if (curBal.signum() == 0) {
                    markItemResolved(jdbc, item.id(), FinancialRolloverModels.DISP_SETTLED, null, null, null, note, actorUserId);
                } else {
                    throw new IllegalArgumentException(
                            "Student still owes " + FinancialRolloverModels.formatDollarsUsd(curBal)
                                    + " in fees; collect payment or select write_off.");
                }
            }
            case FinancialRolloverModels.DISP_SIBLING_TRANSFER -> {
                if (curBal.signum() >= 0) {
                    throw new IllegalArgumentException(
                            "Sibling transfer requires a credit balance; unpaid balances cannot be transferred to a sibling.");
                }
                long siblingStudentId = validateVerifiedActiveSibling(jdbc, item.studentId(), targetSiblingId);
                BigDecimal transferAmt = curBal.abs();
                long siblingAcctId = ensureFeeAccount(jdbc, siblingStudentId);
                BigDecimal siblingBal = FinancialRolloverModels.money(jdbc.sql(
                                "SELECT current_balance FROM dbo.fee_student_accounts WHERE id = ?")
                        .param(siblingAcctId)
                        .query(BigDecimal.class)
                        .single());
                long siblingSchoolId = loadStudentSchoolId(jdbc, siblingStudentId);
                String pairUuid = UUID.randomUUID().toString();
                String memoOut = truncate(
                        note != null ? note : ("Year-end Fund " + fundCode + " sibling credit transfer out"), 300);
                String memoIn = truncate(
                        note != null ? note : ("Year-end Fund " + fundCode + " sibling credit transfer in"), 300);

                // Strictly same-fund (Fund 11/29 -> Fund 11/29 in fee_ledger_transactions only)
                long outTxnId = insertFeeLedgerTxn(
                        jdbc, acctId, item.studentId(), schoolId, run.targetSchoolYearId(),
                        "adjustment", "sibling_transfer_out", transferAmt, FinancialRolloverModels.ZERO,
                        "none", pairUuid, memoOut, actorUserId);
                BigDecimal newSiblingBal = FinancialRolloverModels.money(siblingBal.subtract(transferAmt));
                insertFeeLedgerTxn(
                        jdbc, siblingAcctId, siblingStudentId, siblingSchoolId, run.targetSchoolYearId(),
                        "adjustment", "sibling_transfer_in", transferAmt.negate(), newSiblingBal,
                        "none", pairUuid, memoIn, actorUserId);

                updateFeeAccountBalance(jdbc, acctId, FinancialRolloverModels.ZERO);
                updateFeeAccountBalance(jdbc, siblingAcctId, newSiblingBal);
                markItemResolved(
                        jdbc, item.id(), FinancialRolloverModels.DISP_SIBLING_TRANSFER,
                        siblingStudentId, outTxnId, null, note, actorUserId);
            }
            case FinancialRolloverModels.DISP_WRITE_OFF -> {
                if (curBal.signum() == 0) {
                    throw new IllegalArgumentException("Fee account balance is already $0.00.");
                }
                String memo = truncate(
                        note != null ? note : ("Year-end Fund " + fundCode + " graduating balance write-off"), 300);
                long txnId = insertFeeLedgerTxn(
                        jdbc, acctId, item.studentId(), schoolId, run.sourceSchoolYearId(),
                        "adjustment", "year_end_writeoff", curBal.negate(), FinancialRolloverModels.ZERO,
                        "none", null, memo, actorUserId);

                if (curBal.signum() > 0) {
                    reverseOpenFeeObligationsUpTo(jdbc, item.studentId(), txnId, curBal);
                }

                String eem = loadSchoolEemCode(jdbc, schoolId);
                String revGl = formatMpsamAccount(fundCode, "0199", "0000", "000", "0000", eem);
                String arGl = arGlForFund(glDefaults, fundCode);
                if (curBal.signum() > 0) {
                    postBalancedFeeGlLines(jdbc, txnId, schoolId, run.sourceSchoolYearId(), postingDate,
                            fundCode, "0199", revGl, arGl, curBal, memo);
                } else {
                    postBalancedFeeGlLines(jdbc, txnId, schoolId, run.sourceSchoolYearId(), postingDate,
                            fundCode, "0199", arGl, revGl, curBal.abs(), memo);
                }

                updateFeeAccountBalance(jdbc, acctId, FinancialRolloverModels.ZERO);
                markItemResolved(jdbc, item.id(), FinancialRolloverModels.DISP_WRITE_OFF, null, txnId, null, note, actorUserId);
            }
            default -> throw new IllegalArgumentException("Unsupported graduating resolution: " + action);
        }
    }

    private void resolveCafeteriaGraduatingItem(
            JdbcClient jdbc,
            RolloverRunSummary run,
            RolloverItemView item,
            String action,
            Long targetSiblingId,
            String note,
            LocalDateTime nowUtc,
            long actorUserId) {
        if (!FinancialRolloverModels.FUND_FOOD_SERVICE.equals(item.fundCode())) {
            throw new IllegalStateException("Cafeteria closeout must strictly use Fund 25.");
        }

        record CafAcct(long accountId, long balanceCents) {}
        CafAcct acct = jdbc.sql("""
                        SELECT id, balance_cents
                        FROM dbo.cafeteria_accounts
                        WHERE student_id = ?
                          AND account_type COLLATE DATABASE_DEFAULT = N'student' COLLATE DATABASE_DEFAULT
                        """)
                .param(item.studentId())
                .query((rs, n) -> new CafAcct(rs.getLong("id"), rs.getLong("balance_cents")))
                .optional()
                .orElseThrow(() -> new IllegalStateException(
                        "Cafeteria student account not found for student " + item.studentId()));

        long curBalCents = acct.balanceCents();

        switch (action) {
            case FinancialRolloverModels.DISP_SETTLED -> {
                if (curBalCents > 0L) {
                    String memo = truncate(
                            note != null ? note : "Year-end Fund 25 graduating balance refund issued", 300);
                    long txnId = insertCafeteriaLedgerTxn(
                            jdbc, acct.accountId(), "refund_issued",
                            -curBalCents, 0L, null, "fin-rollover-refund:" + item.id(),
                            memo, actorUserId, nowUtc);
                    closeCafeteriaAccount(jdbc, acct.accountId(), 0L);
                    markItemResolved(jdbc, item.id(), FinancialRolloverModels.DISP_SETTLED, null, null, txnId, note, actorUserId);
                } else if (curBalCents == 0L) {
                    closeCafeteriaAccount(jdbc, acct.accountId(), 0L);
                    markItemResolved(jdbc, item.id(), FinancialRolloverModels.DISP_SETTLED, null, null, null, note, actorUserId);
                } else {
                    throw new IllegalArgumentException(
                            "Student still has a negative Fund 25 balance ("
                                    + FinancialRolloverModels.formatCentsUsd(curBalCents)
                                    + "); collect deposit or select write_off.");
                }
            }
            case FinancialRolloverModels.DISP_SIBLING_TRANSFER -> {
                if (curBalCents <= 0L) {
                    throw new IllegalArgumentException(
                            "Sibling transfer requires a positive Fund 25 meal credit balance.");
                }
                long siblingStudentId = validateVerifiedActiveSibling(jdbc, item.studentId(), targetSiblingId);
                long siblingSchoolId = loadStudentSchoolId(jdbc, siblingStudentId);
                long siblingAcctId = ensureCafeteriaAccount(jdbc, siblingStudentId, siblingSchoolId);
                long siblingBalCents = jdbc.sql("SELECT balance_cents FROM dbo.cafeteria_accounts WHERE id = ?")
                        .param(siblingAcctId)
                        .query(Long.class)
                        .single();
                long newSiblingBal = siblingBalCents + curBalCents;
                String pairUuid = UUID.randomUUID().toString();
                String memoOut = truncate(
                        note != null ? note : "Year-end Fund 25 graduating sibling transfer out", 300);
                String memoIn = truncate(
                        note != null ? note : "Year-end Fund 25 graduating sibling transfer in", 300);

                // Strictly same-fund (Fund 25 -> Fund 25 in cafeteria_ledger_transactions only)
                long outTxnId = insertCafeteriaLedgerTxn(
                        jdbc, acct.accountId(), "sibling_transfer_out",
                        -curBalCents, 0L, pairUuid, "fin-rollover-sib-out:" + item.id(),
                        memoOut, actorUserId, nowUtc);
                insertCafeteriaLedgerTxn(
                        jdbc, siblingAcctId, "sibling_transfer_in",
                        curBalCents, newSiblingBal, pairUuid, "fin-rollover-sib-in:" + item.id(),
                        memoIn, actorUserId, nowUtc);

                closeCafeteriaAccount(jdbc, acct.accountId(), 0L);
                jdbc.sql("""
                                UPDATE dbo.cafeteria_accounts
                                SET balance_cents = ?,
                                    balance_dollars = ?,
                                    updated_at = SYSUTCDATETIME()
                                WHERE id = ?
                                """)
                        .params(newSiblingBal, FinancialRolloverModels.centsToDollars(newSiblingBal), siblingAcctId)
                        .update();

                markItemResolved(
                        jdbc, item.id(), FinancialRolloverModels.DISP_SIBLING_TRANSFER,
                        siblingStudentId, null, outTxnId, note, actorUserId);
            }
            case FinancialRolloverModels.DISP_WRITE_OFF -> {
                if (curBalCents == 0L) {
                    throw new IllegalArgumentException("Cafeteria meal account balance is already $0.00.");
                }
                String memo = truncate(
                        note != null ? note : "Year-end Fund 25 graduating balance write-off", 300);
                long txnId = insertCafeteriaLedgerTxn(
                        jdbc, acct.accountId(), "year_end_writeoff",
                        -curBalCents, 0L, null, "fin-rollover-writeoff:" + item.id(),
                        memo, actorUserId, nowUtc);
                closeCafeteriaAccount(jdbc, acct.accountId(), 0L);
                markItemResolved(jdbc, item.id(), FinancialRolloverModels.DISP_WRITE_OFF, null, null, txnId, note, actorUserId);
            }
            default -> throw new IllegalArgumentException("Unsupported graduating resolution: " + action);
        }
    }

    // ---- 4. Graduating Closeout CSV Export --------------------------------------------------------------

    public byte[] exportGraduatingCsv(DataSource ds, long actorUserId, long rolloverRunId) {
        RolloverRunDetail queue = loadGraduatingQueue(ds, actorUserId, rolloverRunId, null);
        StringBuilder csv = new StringBuilder();
        csv.append("Run ID,Source Year,Target Year,SIS ID,Student Name,Grade,School,Domain,Fund Code,")
                .append("Balance Direction,Balance Amount,Progression,Disposition,Target Sibling,")
                .append("Fee Ledger Txn ID,Cafeteria Ledger Txn ID,Resolved At (UTC),Resolution Note\r\n");

        RolloverRunSummary run = queue.run();
        for (RolloverItemView item : queue.items()) {
            csv.append(run.id()).append(',')
                    .append(csvCell(run.sourceYearName())).append(',')
                    .append(csvCell(run.targetYearName())).append(',')
                    .append(csvCell(item.sisId())).append(',')
                    .append(csvCell(item.studentName())).append(',')
                    .append(csvCell(item.gradeLevel())).append(',')
                    .append(csvCell(item.schoolName())).append(',')
                    .append(csvCell(item.ledgerDomain())).append(',')
                    .append(csvCell(item.fundCode())).append(',')
                    .append(csvCell(item.balanceDirectionLabel())).append(',')
                    .append(csvCell(FinancialRolloverModels.formatCentsUsd(item.absBalanceCents()))).append(',')
                    .append(csvCell(item.studentProgression())).append(',')
                    .append(csvCell(item.disposition())).append(',')
                    .append(csvCell(item.targetSiblingName())).append(',')
                    .append(item.feeLedgerTxnId() != null ? item.feeLedgerTxnId() : "").append(',')
                    .append(item.cafeteriaLedgerTxnId() != null ? item.cafeteriaLedgerTxnId() : "").append(',')
                    .append(csvCell(item.resolvedAt() != null ? item.resolvedAt().toString() : "")).append(',')
                    .append(csvCell(item.resolutionNote()))
                    .append("\r\n");
        }
        return csv.toString().getBytes(StandardCharsets.UTF_8);
    }

    // ---- Internal Helpers: Queries, Ledgers, GL, Siblings -----------------------------------------------

    private record FeeGlDefaults(
            String defaultCashGlFund11,
            String defaultCashGlFund29,
            String defaultArGlFund11,
            String defaultArGlFund29) {}

    private FeeGlDefaults loadFeeGlDefaults(JdbcClient jdbc) {
        return jdbc.sql("""
                        SELECT default_cash_gl_fund11, default_cash_gl_fund29,
                               default_ar_gl_fund11, default_ar_gl_fund29
                        FROM dbo.fee_district_settings
                        WHERE id = 1
                        """)
                .query((rs, n) -> new FeeGlDefaults(
                        rs.getString("default_cash_gl_fund11"),
                        rs.getString("default_cash_gl_fund29"),
                        rs.getString("default_ar_gl_fund11"),
                        rs.getString("default_ar_gl_fund29")))
                .optional()
                .orElse(new FeeGlDefaults(
                        "11-0101-0000-000-0000-00000",
                        "29-0101-0000-000-0000-00000",
                        "11-0121-0000-000-0000-00000",
                        "29-0121-0000-000-0000-00000"));
    }

    private RolloverRunSummary loadRunSummaryOrThrow(JdbcClient jdbc, long rolloverRunId) {
        return jdbc.sql("""
                        SELECT fr.id, fr.source_school_year_id, sy1.name AS source_year_name,
                               fr.target_school_year_id, sy2.name AS target_year_name,
                               fr.enrollment_rollover_run_id, fr.scope, fr.status,
                               fr.total_items, fr.carry_forward_count, fr.graduating_queue_count,
                               fr.fee_carry_forward_cents, fr.cafeteria_carry_forward_cents,
                               fr.graduating_credit_cents, fr.graduating_debit_cents,
                               fr.summary_json, fr.created_by_user_id, fr.executed_by_user_id,
                               fr.executed_at, fr.created_at
                        FROM dbo.financial_rollover_runs AS fr
                        JOIN dbo.school_years AS sy1 ON sy1.id = fr.source_school_year_id
                        JOIN dbo.school_years AS sy2 ON sy2.id = fr.target_school_year_id
                        WHERE fr.id = ?
                        """)
                .param(rolloverRunId)
                .query(FinancialRolloverService::mapRunSummary)
                .optional()
                .orElseThrow(() -> new IllegalArgumentException(
                        "Financial rollover run not found: " + rolloverRunId));
    }

    private RolloverItemView loadSingleItemOrThrow(JdbcClient jdbc, long itemId) {
        return jdbc.sql("""
                        SELECT i.id, i.rollover_run_id, i.student_id,
                               s.sis_id,
                               (s.last_name COLLATE DATABASE_DEFAULT + N', ' + s.first_name COLLATE DATABASE_DEFAULT) AS student_name,
                               s.grade_level, i.school_id, sc.name AS school_name,
                               i.ledger_domain, i.fund_code, i.opening_balance_cents, i.opening_balance_dollars,
                               i.student_progression, i.disposition,
                               i.target_sibling_student_id,
                               CASE WHEN sib.id IS NULL THEN NULL
                                    ELSE (sib.last_name COLLATE DATABASE_DEFAULT + N', ' + sib.first_name COLLATE DATABASE_DEFAULT)
                               END AS target_sibling_name,
                               i.fee_ledger_txn_id, i.cafeteria_ledger_txn_id,
                               i.idempotency_key, i.resolution_note, i.resolved_by_user_id, i.resolved_at
                        FROM dbo.financial_rollover_items AS i
                        JOIN dbo.students AS s ON s.id = i.student_id
                        LEFT JOIN dbo.schools AS sc ON sc.id = i.school_id
                        LEFT JOIN dbo.students AS sib ON sib.id = i.target_sibling_student_id
                        WHERE i.id = ?
                        """)
                .param(itemId)
                .query(FinancialRolloverService::mapItemView)
                .optional()
                .orElseThrow(() -> new IllegalArgumentException(
                        "Financial rollover item not found: " + itemId));
    }

    private List<RolloverItemView> loadItemsForRun(
            JdbcClient jdbc,
            long rolloverRunId,
            RolloverScope scope,
            String domainFilter,
            String progressionFilter,
            String dispositionFilter,
            boolean loadSiblings) {
        StringBuilder sql = new StringBuilder("""
                SELECT i.id, i.rollover_run_id, i.student_id,
                       s.sis_id,
                       (s.last_name COLLATE DATABASE_DEFAULT + N', ' + s.first_name COLLATE DATABASE_DEFAULT) AS student_name,
                       s.grade_level, i.school_id, sc.name AS school_name,
                       i.ledger_domain, i.fund_code, i.opening_balance_cents, i.opening_balance_dollars,
                       i.student_progression, i.disposition,
                       i.target_sibling_student_id,
                       CASE WHEN sib.id IS NULL THEN NULL
                            ELSE (sib.last_name COLLATE DATABASE_DEFAULT + N', ' + sib.first_name COLLATE DATABASE_DEFAULT)
                       END AS target_sibling_name,
                       i.fee_ledger_txn_id, i.cafeteria_ledger_txn_id,
                       i.idempotency_key, i.resolution_note, i.resolved_by_user_id, i.resolved_at
                FROM dbo.financial_rollover_items AS i
                JOIN dbo.students AS s ON s.id = i.student_id
                LEFT JOIN dbo.schools AS sc ON sc.id = i.school_id
                LEFT JOIN dbo.students AS sib ON sib.id = i.target_sibling_student_id
                WHERE i.rollover_run_id = ?
                """);
        List<Object> params = new ArrayList<>();
        params.add(rolloverRunId);

        if (!scope.districtWide()) {
            if (scope.schoolIds().isEmpty()) {
                return List.of();
            }
            sql.append(" AND (i.school_id IS NULL OR i.school_id IN (");
            appendPlaceholders(sql, scope.schoolIds().size());
            sql.append(")) ");
            params.addAll(scope.schoolIds());
        }

        if (domainFilter != null && !domainFilter.isBlank()) {
            sql.append(" AND i.ledger_domain COLLATE DATABASE_DEFAULT = ? COLLATE DATABASE_DEFAULT ");
            params.add(domainFilter.trim().toLowerCase(Locale.ROOT));
        }
        if ("graduating_or_withdrawn".equals(progressionFilter)) {
            sql.append(" AND i.student_progression COLLATE DATABASE_DEFAULT IN (N'graduating', N'withdrawn') ");
        } else if (progressionFilter != null && !progressionFilter.isBlank()) {
            sql.append(" AND i.student_progression COLLATE DATABASE_DEFAULT = ? COLLATE DATABASE_DEFAULT ");
            params.add(progressionFilter.trim().toLowerCase(Locale.ROOT));
        }
        if (dispositionFilter != null && !dispositionFilter.isBlank()) {
            sql.append(" AND i.disposition COLLATE DATABASE_DEFAULT = ? COLLATE DATABASE_DEFAULT ");
            params.add(dispositionFilter.trim().toLowerCase(Locale.ROOT));
        }

        sql.append(" ORDER BY i.ledger_domain ASC, CASE WHEN i.resolved_at IS NULL THEN 0 ELSE 1 END, ")
                .append("s.last_name ASC, s.first_name ASC, i.id ASC");

        List<RolloverItemView> base = jdbc.sql(sql.toString())
                .params(params)
                .query(FinancialRolloverService::mapItemView)
                .list();

        if (!loadSiblings || base.isEmpty()) {
            return base;
        }
        Map<Long, List<EligibleSiblingOption>> sibCache = new HashMap<>();
        List<RolloverItemView> enriched = new ArrayList<>(base.size());
        for (RolloverItemView item : base) {
            if (item.isStudentCredit() && !item.isResolved()) {
                List<EligibleSiblingOption> siblings = sibCache.computeIfAbsent(
                        item.studentId(), sid -> loadEligibleSiblings(jdbc, sid));
                enriched.add(withSiblings(item, siblings));
            } else {
                enriched.add(item);
            }
        }
        return enriched;
    }

    private Map<Long, String> loadEnrollmentDecisions(JdbcClient jdbc, long enrollmentRolloverRunId) {
        Map<Long, String> map = new HashMap<>();
        jdbc.sql("""
                        SELECT student_id, action
                        FROM dbo.rollover_student_decisions
                        WHERE rollover_run_id = ?
                        """)
                .param(enrollmentRolloverRunId)
                .query((rs, n) -> {
                    map.put(rs.getLong("student_id"), rs.getString("action"));
                    return null;
                })
                .list();
        return map;
    }

    /** Determines each student's primary fee fund ('11' or '29') from open obligations, defaulting to '11'. */
    private Map<Long, String> loadPrimaryFeeFunds(JdbcClient jdbc, long sourceSchoolYearId) {
        record FundTotal(long studentId, String fundCode, BigDecimal totalRem) {}
        List<FundTotal> rows = jdbc.sql("""
                        SELECT student_id, fund_code, SUM(remaining_balance) AS total_rem
                        FROM dbo.fee_student_obligations
                        WHERE remaining_balance > 0.00
                          AND status COLLATE DATABASE_DEFAULT IN (N'open', N'partially_paid')
                          AND fund_code COLLATE DATABASE_DEFAULT IN (N'11', N'29')
                        GROUP BY student_id, fund_code
                        ORDER BY student_id ASC, SUM(remaining_balance) DESC, fund_code ASC
                        """)
                .query((rs, n) -> new FundTotal(
                        rs.getLong("student_id"),
                        rs.getString("fund_code"),
                        rs.getBigDecimal("total_rem")))
                .list();
        Map<Long, String> byStudent = new HashMap<>();
        for (FundTotal row : rows) {
            byStudent.putIfAbsent(row.studentId(), normalizeFeeFundCode(row.fundCode()));
        }
        // Fallback: latest assessed obligation in source year if no open obligations (e.g., credit overpayment)
        List<FundTotal> fallback = jdbc.sql("""
                        SELECT student_id, fund_code, SUM(assessed_amount) AS total_amt
                        FROM dbo.fee_student_obligations
                        WHERE school_year_id = ?
                          AND fund_code COLLATE DATABASE_DEFAULT IN (N'11', N'29')
                        GROUP BY student_id, fund_code
                        ORDER BY student_id ASC, SUM(assessed_amount) DESC, fund_code ASC
                        """)
                .param(sourceSchoolYearId)
                .query((rs, n) -> new FundTotal(
                        rs.getLong("student_id"),
                        rs.getString("fund_code"),
                        rs.getBigDecimal("total_amt")))
                .list();
        for (FundTotal row : fallback) {
            byStudent.putIfAbsent(row.studentId(), normalizeFeeFundCode(row.fundCode()));
        }
        return byStudent;
    }

    private List<EligibleSiblingOption> loadEligibleSiblings(JdbcClient jdbc, long studentId) {
        Set<Long> siblingIds = new LinkedHashSet<>();
        siblingIds.addAll(jdbc.sql("""
                        SELECT DISTINCT hm2.student_id
                        FROM dbo.household_members AS hm1
                        JOIN dbo.household_members AS hm2 ON hm2.household_id = hm1.household_id
                        JOIN dbo.students AS st ON st.id = hm2.student_id
                             AND st.status COLLATE DATABASE_DEFAULT = N'active' COLLATE DATABASE_DEFAULT
                        WHERE hm1.student_id = ?
                          AND hm2.student_id IS NOT NULL
                          AND hm2.student_id <> ?
                        """)
                .params(studentId, studentId)
                .query(Long.class)
                .list());

        siblingIds.addAll(jdbc.sql("""
                        SELECT DISTINCT sg2.student_id
                        FROM dbo.student_guardians AS sg1
                        JOIN dbo.student_guardians AS sg2 ON sg2.guardian_id = sg1.guardian_id
                        JOIN dbo.students AS st ON st.id = sg2.student_id
                             AND st.status COLLATE DATABASE_DEFAULT = N'active' COLLATE DATABASE_DEFAULT
                        WHERE sg1.student_id = ?
                          AND sg2.student_id <> ?
                          AND sg1.ended_at IS NULL
                          AND sg2.ended_at IS NULL
                          AND sg1.flags_json NOT LIKE N'%no_contact%'
                          AND sg2.flags_json NOT LIKE N'%no_contact%'
                        """)
                .params(studentId, studentId)
                .query(Long.class)
                .list());

        if (siblingIds.isEmpty()) {
            return List.of();
        }
        StringBuilder sql = new StringBuilder("""
                SELECT s.id AS student_id, s.sis_id,
                       (s.last_name COLLATE DATABASE_DEFAULT + N', ' + s.first_name COLLATE DATABASE_DEFAULT) AS display_name,
                       s.grade_level, s.school_id, sc.name AS school_name
                FROM dbo.students AS s
                JOIN dbo.schools AS sc ON sc.id = s.school_id
                WHERE s.id IN (
                """);
        appendPlaceholders(sql, siblingIds.size());
        sql.append(") ORDER BY s.last_name ASC, s.first_name ASC, s.id ASC");

        return jdbc.sql(sql.toString())
                .params(new ArrayList<>(siblingIds))
                .query((rs, n) -> new EligibleSiblingOption(
                        rs.getLong("student_id"),
                        rs.getString("sis_id"),
                        rs.getString("display_name"),
                        rs.getString("grade_level"),
                        rs.getLong("school_id"),
                        rs.getString("school_name")))
                .list();
    }

    private long validateVerifiedActiveSibling(JdbcClient jdbc, long fromStudentId, Long targetSiblingId) {
        if (targetSiblingId == null || targetSiblingId <= 0) {
            throw new IllegalArgumentException("Select a verified household sibling for sibling_transfer.");
        }
        if (targetSiblingId == fromStudentId) {
            throw new IllegalArgumentException("Target sibling must be a different student.");
        }
        List<EligibleSiblingOption> eligible = loadEligibleSiblings(jdbc, fromStudentId);
        boolean match = eligible.stream().anyMatch(opt -> opt.studentId() == targetSiblingId);
        if (!match) {
            throw new IllegalArgumentException(
                    "Credit transfers are permitted only to verified active household siblings.");
        }
        return targetSiblingId;
    }

    private long ensureFeeAccount(JdbcClient jdbc, long studentId) {
        Optional<Long> existing = jdbc.sql("SELECT id FROM dbo.fee_student_accounts WHERE student_id = ?")
                .param(studentId)
                .query(Long.class)
                .optional();
        if (existing.isPresent()) {
            return existing.get();
        }
        return jdbc.sql("""
                        SET NOCOUNT ON;
                        INSERT INTO dbo.fee_student_accounts (student_id, current_balance)
                        VALUES (?, 0.00);
                        SELECT CAST(SCOPE_IDENTITY() AS BIGINT);
                        """)
                .param(studentId)
                .query(Long.class)
                .single();
    }

    private long ensureCafeteriaAccount(JdbcClient jdbc, long studentId, long schoolId) {
        Optional<Long> existing = jdbc.sql("""
                        SELECT id
                        FROM dbo.cafeteria_accounts
                        WHERE student_id = ?
                          AND account_type COLLATE DATABASE_DEFAULT = N'student' COLLATE DATABASE_DEFAULT
                        """)
                .param(studentId)
                .query(Long.class)
                .optional();
        if (existing.isPresent()) {
            return existing.get();
        }
        String sisId = jdbc.sql("SELECT sis_id FROM dbo.students WHERE id = ?")
                .param(studentId)
                .query(String.class)
                .optional()
                .orElse(null);
        return jdbc.sql("""
                        SET NOCOUNT ON;
                        INSERT INTO dbo.cafeteria_accounts (
                            account_type, student_id, school_id, balance_cents, balance_dollars, barcode_token, status
                        ) VALUES (N'student', ?, ?, 0, 0.00, ?, N'active');
                        SELECT CAST(SCOPE_IDENTITY() AS BIGINT);
                        """)
                .params(studentId, schoolId, sqlStr(sisId))
                .query(Long.class)
                .single();
    }

    private long insertFeeLedgerTxn(
            JdbcClient jdbc,
            long accountId,
            long studentId,
            long schoolId,
            long schoolYearId,
            String txnType,
            String subtypeCode,
            BigDecimal signedAmount,
            BigDecimal balanceAfter,
            String tenderType,
            String transferPairUuid,
            String memo,
            long actorUserId) {
        BigDecimal amt = FinancialRolloverModels.money(signedAmount);
        if (amt.signum() == 0) {
            throw new IllegalArgumentException("Fee ledger transaction amount cannot be zero.");
        }
        return jdbc.sql("""
                        SET NOCOUNT ON;
                        INSERT INTO dbo.fee_ledger_transactions (
                            account_id, student_id, school_id, school_year_id, txn_type, subtype_code,
                            signed_amount, balance_after, tender_type, transfer_pair_uuid, memo, actor_user_id
                        ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?);
                        SELECT CAST(SCOPE_IDENTITY() AS BIGINT);
                        """)
                .params(
                        accountId, studentId, schoolId, schoolYearId, txnType, sqlStr(subtypeCode),
                        amt, FinancialRolloverModels.money(balanceAfter), sqlStr(tenderType),
                        sqlStr(transferPairUuid), truncate(memo, 300), actorUserId)
                .query(Long.class)
                .single();
    }

    private void postBalancedFeeGlLines(
            JdbcClient jdbc,
            long ledgerTxnId,
            long schoolId,
            long schoolYearId,
            LocalDate postingDate,
            String fundCode,
            String objectCode,
            String debitAccount,
            String creditAccount,
            BigDecimal amount,
            String description) {
        BigDecimal amt = FinancialRolloverModels.money(amount);
        if (amt.signum() <= 0) {
            throw new IllegalArgumentException("GL journal posting amount must be positive.");
        }
        if (FinancialRolloverModels.FUND_FOOD_SERVICE.equals(fundCode)) {
            throw new IllegalArgumentException("Fund 25 cannot be posted in fee_gl_journal_lines.");
        }
        String eem = loadSchoolEemCode(jdbc, schoolId);
        String desc = truncate(description, 200);
        Date postDt = Date.valueOf(postingDate);

        jdbc.sql("""
                        INSERT INTO dbo.fee_gl_journal_lines (
                            ledger_txn_id, school_id, school_year_id, posting_date, fund_code,
                            object_code, school_eem_code, gl_account_string, debit_amount, credit_amount, line_description
                        ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, 0.00, ?)
                        """)
                .params(ledgerTxnId, schoolId, schoolYearId, postDt, fundCode,
                        sqlStr(objectCode), sqlStr(eem), debitAccount, amt, desc)
                .update();

        jdbc.sql("""
                        INSERT INTO dbo.fee_gl_journal_lines (
                            ledger_txn_id, school_id, school_year_id, posting_date, fund_code,
                            object_code, school_eem_code, gl_account_string, debit_amount, credit_amount, line_description
                        ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, 0.00, ?, ?)
                        """)
                .params(ledgerTxnId, schoolId, schoolYearId, postDt, fundCode,
                        sqlStr(objectCode), sqlStr(eem), creditAccount, amt, desc)
                .update();
    }

    private void reverseOpenFeeObligationsUpTo(
            JdbcClient jdbc, long studentId, long ledgerTxnId, BigDecimal maxAmount) {
        record OpenOb(long id, BigDecimal remaining) {}
        List<OpenOb> obs = jdbc.sql("""
                        SELECT id, remaining_balance
                        FROM dbo.fee_student_obligations
                        WHERE student_id = ?
                          AND remaining_balance > 0.00
                          AND status COLLATE DATABASE_DEFAULT IN (N'open', N'partially_paid')
                        ORDER BY assessed_at ASC, id ASC
                        """)
                .param(studentId)
                .query((rs, n) -> new OpenOb(rs.getLong("id"), rs.getBigDecimal("remaining_balance")))
                .list();

        BigDecimal left = FinancialRolloverModels.money(maxAmount);
        for (OpenOb ob : obs) {
            if (left.signum() <= 0) {
                break;
            }
            BigDecimal rem = FinancialRolloverModels.money(ob.remaining());
            BigDecimal apply = rem.compareTo(left) <= 0 ? rem : left;
            if (apply.signum() <= 0) {
                continue;
            }
            BigDecimal nextRem = FinancialRolloverModels.money(rem.subtract(apply));
            String nextStatus = nextRem.signum() == 0 ? "reversed" : "partially_paid";
            jdbc.sql("""
                            INSERT INTO dbo.fee_ledger_allocations (ledger_txn_id, obligation_id, allocated_amount)
                            VALUES (?, ?, ?)
                            """)
                    .params(ledgerTxnId, ob.id(), apply.negate())
                    .update();
            jdbc.sql("""
                            UPDATE dbo.fee_student_obligations
                            SET reversed_amount = reversed_amount + ?,
                                remaining_balance = ?,
                                status = ?,
                                updated_at = SYSUTCDATETIME()
                            WHERE id = ?
                            """)
                    .params(apply, nextRem, nextStatus, ob.id())
                    .update();
            left = FinancialRolloverModels.money(left.subtract(apply));
        }
    }

    private void updateFeeAccountBalance(JdbcClient jdbc, long accountId, BigDecimal newBalance) {
        jdbc.sql("""
                        UPDATE dbo.fee_student_accounts
                        SET current_balance = ?,
                            last_activity_at = SYSUTCDATETIME(),
                            updated_at = SYSUTCDATETIME()
                        WHERE id = ?
                        """)
                .params(FinancialRolloverModels.money(newBalance), accountId)
                .update();
    }

    private long insertCafeteriaLedgerTxn(
            JdbcClient jdbc,
            long accountId,
            String entryType,
            long amountCents,
            long balanceAfterCents,
            String transferPairUuid,
            String externalRef,
            String memo,
            long actorUserId,
            LocalDateTime nowUtc) {
        return jdbc.sql("""
                        SET NOCOUNT ON;
                        INSERT INTO dbo.cafeteria_ledger_transactions (
                            account_id, entry_type, amount_cents, amount_dollars,
                            balance_after_cents, balance_after_dollars,
                            transfer_pair_uuid, external_ref, memo, created_by_user_id, created_at
                        ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?);
                        SELECT CAST(SCOPE_IDENTITY() AS BIGINT);
                        """)
                .params(
                        accountId,
                        entryType,
                        amountCents,
                        FinancialRolloverModels.centsToDollars(amountCents),
                        balanceAfterCents,
                        FinancialRolloverModels.centsToDollars(balanceAfterCents),
                        sqlStr(transferPairUuid),
                        sqlStr(truncateOrNull(externalRef, 100)),
                        sqlStr(truncateOrNull(memo, 300)),
                        actorUserId,
                        nowUtc)
                .query(Long.class)
                .single();
    }

    private void closeCafeteriaAccount(JdbcClient jdbc, long accountId, long balanceCents) {
        jdbc.sql("""
                        UPDATE dbo.cafeteria_accounts
                        SET balance_cents = ?,
                            balance_dollars = ?,
                            status = N'closed',
                            updated_at = SYSUTCDATETIME()
                        WHERE id = ?
                        """)
                .params(balanceCents, FinancialRolloverModels.centsToDollars(balanceCents), accountId)
                .update();
    }

    private void markItemResolved(
            JdbcClient jdbc,
            long itemId,
            String disposition,
            Long targetSiblingId,
            Long feeLedgerTxnId,
            Long cafeteriaLedgerTxnId,
            String note,
            long actorUserId) {
        jdbc.sql("""
                        UPDATE dbo.financial_rollover_items
                        SET disposition = ?,
                            target_sibling_student_id = ?,
                            fee_ledger_txn_id = COALESCE(?, fee_ledger_txn_id),
                            cafeteria_ledger_txn_id = COALESCE(?, cafeteria_ledger_txn_id),
                            resolution_note = ?,
                            resolved_by_user_id = ?,
                            resolved_at = SYSUTCDATETIME(),
                            updated_at = SYSUTCDATETIME()
                        WHERE id = ?
                        """)
                .params(
                        disposition,
                        sqlLong(targetSiblingId),
                        sqlLong(feeLedgerTxnId),
                        sqlLong(cafeteriaLedgerTxnId),
                        sqlStr(note),
                        actorUserId,
                        itemId)
                .update();
    }

    private long loadStudentSchoolId(JdbcClient jdbc, long studentId) {
        return jdbc.sql("SELECT school_id FROM dbo.students WHERE id = ?")
                .param(studentId)
                .query(Long.class)
                .optional()
                .orElseThrow(() -> new IllegalArgumentException("Student not found: " + studentId));
    }

    private String loadSchoolEemCode(JdbcClient jdbc, long schoolId) {
        return jdbc.sql("SELECT state_school_code FROM dbo.schools WHERE id = ?")
                .param(schoolId)
                .query(String.class)
                .optional()
                .filter(s -> !s.isBlank())
                .orElse("00000");
    }

    private void ensureSchoolYearExists(JdbcClient jdbc, long schoolYearId, String errorMsg) {
        Integer found = jdbc.sql("SELECT 1 FROM dbo.school_years WHERE id = ?")
                .param(schoolYearId)
                .query(Integer.class)
                .optional()
                .orElse(null);
        if (found == null) {
            throw new IllegalArgumentException(errorMsg);
        }
    }

    private <T> T runAuditedTransaction(DataSource ds, long actorUserId, java.util.function.Function<JdbcClient, T> work) {
        TransactionTemplate tx = new TransactionTemplate(new DataSourceTransactionManager(ds));
        JdbcClient jdbc = JdbcClient.create(ds);
        return tx.execute(status -> {
            try {
                return new ActorContextConnection(ds).callAs(actorUserId, conn -> work.apply(jdbc));
            } catch (SQLException e) {
                throw new IllegalStateException("Audited financial rollover transaction failed.", e);
            }
        });
    }

    // ---- Static Classification, Mapping & Formatting Helpers --------------------------------------------

    static String classifyProgression(
            String rolloverDecisionAction,
            String studentStatus,
            String latestEnrollmentStatus,
            String gradeLevel) {
        if (rolloverDecisionAction != null && !rolloverDecisionAction.isBlank()) {
            String act = rolloverDecisionAction.trim().toLowerCase(Locale.ROOT);
            return switch (act) {
                case "graduate" -> FinancialRolloverModels.PROG_GRADUATING;
                case "transfer_out" -> FinancialRolloverModels.PROG_WITHDRAWN;
                default -> FinancialRolloverModels.PROG_RETURNING;
            };
        }
        String st = studentStatus == null ? "" : studentStatus.trim().toLowerCase(Locale.ROOT);
        if ("graduated".equals(st)) {
            return FinancialRolloverModels.PROG_GRADUATING;
        }
        if (!st.isEmpty() && !"active".equals(st)) {
            return FinancialRolloverModels.PROG_WITHDRAWN;
        }
        String enr = latestEnrollmentStatus == null ? "" : latestEnrollmentStatus.trim().toLowerCase(Locale.ROOT);
        if ("graduated".equals(enr)) {
            return FinancialRolloverModels.PROG_GRADUATING;
        }
        if ("withdrawn".equals(enr) || "transferred".equals(enr) || "exited".equals(enr)) {
            return FinancialRolloverModels.PROG_WITHDRAWN;
        }
        if (isGradeTwelve(gradeLevel)) {
            return FinancialRolloverModels.PROG_GRADUATING;
        }
        return FinancialRolloverModels.PROG_RETURNING;
    }

    private static boolean isGradeTwelve(String gradeLevel) {
        if (gradeLevel == null) {
            return false;
        }
        String clean = gradeLevel.trim().toUpperCase(Locale.ROOT);
        if (clean.startsWith("GR")) {
            clean = clean.substring(2).trim();
        }
        return "12".equals(clean) || "12TH".equals(clean);
    }

    private static String initialDisposition(String ledgerDomain, long openingBalanceCents, String progression) {
        if (FinancialRolloverModels.PROG_RETURNING.equals(progression)) {
            return FinancialRolloverModels.DISP_CARRY_FORWARD;
        }
        if (isStudentCredit(ledgerDomain, openingBalanceCents)) {
            return FinancialRolloverModels.DISP_PENDING_REFUND;
        }
        return FinancialRolloverModels.DISP_WRITE_OFF;
    }

    private static boolean isStudentCredit(String ledgerDomain, long openingBalanceCents) {
        if (FinancialRolloverModels.DOMAIN_CAFETERIA.equalsIgnoreCase(ledgerDomain)) {
            return openingBalanceCents > 0L;
        }
        return openingBalanceCents < 0L;
    }

    private static String normalizeScope(String scope) {
        if (scope == null || scope.isBlank()) {
            return FinancialRolloverModels.SCOPE_BOTH;
        }
        String clean = scope.trim().toLowerCase(Locale.ROOT);
        if (!VALID_SCOPES.contains(clean)) {
            throw new IllegalArgumentException("Rollover scope must be both, fees, or cafeteria.");
        }
        return clean;
    }

    private static String normalizeFeeFundCode(String fundCode) {
        if (FinancialRolloverModels.FUND_ACTIVITY.equals(fundCode)) {
            return FinancialRolloverModels.FUND_ACTIVITY;
        }
        return FinancialRolloverModels.FUND_GENERAL;
    }

    private static String normalizeResolutionAction(String raw) {
        if (raw == null || raw.isBlank()) {
            throw new IllegalArgumentException("Resolution disposition is required.");
        }
        String clean = raw.trim().toLowerCase(Locale.ROOT);
        return switch (clean) {
            case "settled", "refund", "issue_refund" -> FinancialRolloverModels.DISP_SETTLED;
            case "sibling_transfer" -> FinancialRolloverModels.DISP_SIBLING_TRANSFER;
            case "write_off", "writeoff" -> FinancialRolloverModels.DISP_WRITE_OFF;
            default -> throw new IllegalArgumentException(
                    "Disposition must be settled, sibling_transfer, or write_off.");
        };
    }

    private static String cashGlForFund(FeeGlDefaults defaults, String fundCode) {
        return FinancialRolloverModels.FUND_ACTIVITY.equals(fundCode)
                ? defaults.defaultCashGlFund29()
                : defaults.defaultCashGlFund11();
    }

    private static String arGlForFund(FeeGlDefaults defaults, String fundCode) {
        if (FinancialRolloverModels.FUND_ACTIVITY.equals(fundCode)) {
            return (defaults.defaultArGlFund29() != null && !defaults.defaultArGlFund29().isBlank())
                    ? defaults.defaultArGlFund29()
                    : "29-0121-0000-000-0000-00000";
        }
        return (defaults.defaultArGlFund11() != null && !defaults.defaultArGlFund11().isBlank())
                ? defaults.defaultArGlFund11()
                : "11-0121-0000-000-0000-00000";
    }

    private static String formatMpsamAccount(
            String fund, String object, String function, String program, String grant, String eem) {
        return fund + "-" + object + "-" + function + "-" + program + "-" + grant + "-" + eem;
    }

    private static String serializeBreakdown(FundBreakdownSummary breakdown) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("fund11CarryForwardCents", breakdown.fund11CarryForwardCents());
        payload.put("fund29CarryForwardCents", breakdown.fund29CarryForwardCents());
        payload.put("fund25CarryForwardCents", breakdown.fund25CarryForwardCents());
        payload.put("feesItemCount", breakdown.feesItemCount());
        payload.put("cafeteriaItemCount", breakdown.cafeteriaItemCount());
        payload.put("returningCount", breakdown.returningCount());
        payload.put("graduatingCount", breakdown.graduatingCount());
        payload.put("withdrawnCount", breakdown.withdrawnCount());
        return JSON.writeValueAsString(payload);
    }

    private static FundBreakdownSummary parseBreakdown(String json) {
        if (json == null || json.isBlank()) {
            return FundBreakdownSummary.empty();
        }
        try {
            Map<String, Object> map = JSON.readValue(json, MAP_TYPE);
            if (map == null || map.isEmpty()) {
                return FundBreakdownSummary.empty();
            }
            return new FundBreakdownSummary(
                    asLong(map.get("fund11CarryForwardCents")),
                    asLong(map.get("fund29CarryForwardCents")),
                    asLong(map.get("fund25CarryForwardCents")),
                    asInt(map.get("feesItemCount")),
                    asInt(map.get("cafeteriaItemCount")),
                    asInt(map.get("returningCount")),
                    asInt(map.get("graduatingCount")),
                    asInt(map.get("withdrawnCount")));
        } catch (RuntimeException ignored) {
            return FundBreakdownSummary.empty();
        }
    }

    private static long asLong(Object val) {
        if (val instanceof Number num) {
            return num.longValue();
        }
        if (val instanceof String str && !str.isBlank()) {
            try {
                return Long.parseLong(str.trim());
            } catch (NumberFormatException ignored) {
                return 0L;
            }
        }
        return 0L;
    }

    private static int asInt(Object val) {
        if (val instanceof Number num) {
            return num.intValue();
        }
        if (val instanceof String str && !str.isBlank()) {
            try {
                return Integer.parseInt(str.trim());
            } catch (NumberFormatException ignored) {
                return 0;
            }
        }
        return 0;
    }

    private static RolloverRunSummary mapRunSummary(ResultSet rs, int rowNum) throws SQLException {
        long enrId = rs.getLong("enrollment_rollover_run_id");
        Long enrollmentRunId = rs.wasNull() ? null : enrId;
        long createdBy = rs.getLong("created_by_user_id");
        Long createdByUserId = rs.wasNull() ? null : createdBy;
        long executedBy = rs.getLong("executed_by_user_id");
        Long executedByUserId = rs.wasNull() ? null : executedBy;
        return new RolloverRunSummary(
                rs.getLong("id"),
                rs.getLong("source_school_year_id"),
                rs.getString("source_year_name"),
                rs.getLong("target_school_year_id"),
                rs.getString("target_year_name"),
                enrollmentRunId,
                rs.getString("scope"),
                rs.getString("status"),
                rs.getInt("total_items"),
                rs.getInt("carry_forward_count"),
                rs.getInt("graduating_queue_count"),
                rs.getLong("fee_carry_forward_cents"),
                rs.getLong("cafeteria_carry_forward_cents"),
                rs.getLong("graduating_credit_cents"),
                rs.getLong("graduating_debit_cents"),
                parseBreakdown(rs.getString("summary_json")),
                createdByUserId,
                executedByUserId,
                toInstantUtc(rs.getObject("executed_at", LocalDateTime.class)),
                toInstantUtc(rs.getObject("created_at", LocalDateTime.class)));
    }

    private static RolloverItemView mapItemView(ResultSet rs, int rowNum) throws SQLException {
        long schId = rs.getLong("school_id");
        Long schoolId = rs.wasNull() ? null : schId;
        long sibId = rs.getLong("target_sibling_student_id");
        Long targetSiblingId = rs.wasNull() ? null : sibId;
        long feeTxn = rs.getLong("fee_ledger_txn_id");
        Long feeLedgerTxnId = rs.wasNull() ? null : feeTxn;
        long cafTxn = rs.getLong("cafeteria_ledger_txn_id");
        Long cafeteriaLedgerTxnId = rs.wasNull() ? null : cafTxn;
        long resBy = rs.getLong("resolved_by_user_id");
        Long resolvedByUserId = rs.wasNull() ? null : resBy;
        return new RolloverItemView(
                rs.getLong("id"),
                rs.getLong("rollover_run_id"),
                rs.getLong("student_id"),
                rs.getString("sis_id"),
                rs.getString("student_name"),
                rs.getString("grade_level"),
                schoolId,
                rs.getString("school_name"),
                rs.getString("ledger_domain"),
                rs.getString("fund_code"),
                rs.getLong("opening_balance_cents"),
                rs.getBigDecimal("opening_balance_dollars"),
                rs.getString("student_progression"),
                rs.getString("disposition"),
                targetSiblingId,
                rs.getString("target_sibling_name"),
                feeLedgerTxnId,
                cafeteriaLedgerTxnId,
                rs.getString("idempotency_key"),
                rs.getString("resolution_note"),
                resolvedByUserId,
                toInstantUtc(rs.getObject("resolved_at", LocalDateTime.class)),
                List.of());
    }

    private static RolloverItemView withSiblings(RolloverItemView item, List<EligibleSiblingOption> siblings) {
        return new RolloverItemView(
                item.id(), item.rolloverRunId(), item.studentId(), item.sisId(), item.studentName(),
                item.gradeLevel(), item.schoolId(), item.schoolName(), item.ledgerDomain(), item.fundCode(),
                item.openingBalanceCents(), item.openingBalanceDollars(), item.studentProgression(),
                item.disposition(), item.targetSiblingStudentId(), item.targetSiblingName(),
                item.feeLedgerTxnId(), item.cafeteriaLedgerTxnId(), item.idempotencyKey(),
                item.resolutionNote(), item.resolvedByUserId(), item.resolvedAt(), siblings);
    }

    private static LocalDate toLocalDate(Date d) {
        return d == null ? null : d.toLocalDate();
    }

    private static Instant toInstantUtc(LocalDateTime ldt) {
        return ldt == null ? null : ldt.toInstant(ZoneOffset.UTC);
    }

    private static SqlParameterValue sqlLong(Long value) {
        return new SqlParameterValue(Types.BIGINT, value);
    }

    private static SqlParameterValue sqlStr(String value) {
        return new SqlParameterValue(Types.NVARCHAR, value);
    }

    private static void appendPlaceholders(StringBuilder sb, int count) {
        for (int i = 0; i < count; i++) {
            if (i > 0) {
                sb.append(", ");
            }
            sb.append('?');
        }
    }

    private static String truncate(String s, int maxLen) {
        if (s == null) {
            return "";
        }
        return s.length() <= maxLen ? s : s.substring(0, maxLen);
    }

    private static String truncateOrNull(String s, int maxLen) {
        if (s == null || s.isBlank()) {
            return null;
        }
        String trimmed = s.trim();
        return trimmed.length() <= maxLen ? trimmed : trimmed.substring(0, maxLen);
    }

    private static String csvCell(String raw) {
        if (raw == null) {
            return "";
        }
        String safe = raw;
        if (!safe.isEmpty()) {
            char first = safe.charAt(0);
            if (first == '=' || first == '+' || first == '-' || first == '@' || first == '\t' || first == '\r') {
                safe = "'" + safe;
            }
        }
        if (safe.indexOf(',') >= 0 || safe.indexOf('"') >= 0 || safe.indexOf('\n') >= 0 || safe.indexOf('\r') >= 0) {
            return "\"" + safe.replace("\"", "\"\"") + "\"";
        }
        return safe;
    }
}
