package org.hydrogen.domain.lottery;

import java.sql.Connection;
import java.sql.Date;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import javax.sql.DataSource;
import org.hydrogen.db.audit.ActorContextConnection;
import org.hydrogen.db.lock.AppLockService;
import org.hydrogen.domain.lottery.LotteryCryptoEngine.ApplicantDrawInput;
import org.hydrogen.domain.lottery.LotteryCryptoEngine.DrawReplayResult;
import org.hydrogen.domain.lottery.LotteryModels.ChainVerificationResult;
import org.hydrogen.domain.lottery.LotteryModels.CommitSeedResult;
import org.hydrogen.domain.lottery.LotteryModels.CreateCycleRequest;
import org.hydrogen.domain.lottery.LotteryModels.DrawExecutionResult;
import org.hydrogen.domain.lottery.LotteryModels.LotteryApplicationRow;
import org.hydrogen.domain.lottery.LotteryModels.LotteryAuditEntry;
import org.hydrogen.domain.lottery.LotteryModels.LotteryCycleDetail;
import org.hydrogen.domain.lottery.LotteryModels.LotteryCycleSummary;
import org.hydrogen.domain.lottery.LotteryModels.LotteryWaitlistOfferRow;
import org.hydrogen.domain.lottery.LotteryModels.PublicLotteryStatus;
import org.hydrogen.domain.lottery.LotteryModels.RankedEntry;
import org.hydrogen.domain.lottery.LotteryModels.SubmitApplicationRequest;
import org.hydrogen.domain.lottery.LotteryModels.VerificationTranscript;
import org.hydrogen.domain.lottery.LotteryModels.VerifyPriorityRequest;
import org.springframework.jdbc.core.simple.JdbcClient;
import tools.jackson.databind.json.JsonMapper;

/**
 * Core domain service for the Charter &amp; School-of-Choice Cryptographic Lottery Engine ({@code V095}).
 *
 * <p>Enforces school-scoped RBAC ({@code lottery.manage} / {@code lottery.audit}), two-step commit-reveal
 * cryptographic draw execution inside {@link AppLockService} + {@link ActorContextConnection}, an
 * append-only SHA-256 hash-chained audit ledger, independent replay verification transcripts, and a
 * strictly zero-PII public status lookup.
 */
public class LotteryService {

    static final int LOCK_SECONDS = 30;
    static final String CYCLE_LOCK_PREFIX = "lottery:cycle:";
    private static final int MAX_CODE_GENERATION_ATTEMPTS = 16;
    private static final JsonMapper JSON = JsonMapper.builder().build();

    private final AppLockService locks;
    private final Clock clock;

    public LotteryService() {
        this(new AppLockService(), Clock.systemUTC());
    }

    public LotteryService(AppLockService locks, Clock clock) {
        this.locks = locks != null ? locks : new AppLockService();
        this.clock = clock != null ? clock : Clock.systemUTC();
    }

    // ---- RBAC Access Checks ----------------------------------------------------------------------------

    public boolean hasManageAccess(DataSource ds, long actorUserId) {
        Objects.requireNonNull(ds, "ds");
        if (actorUserId <= 0) {
            return false;
        }
        return !loadSchoolScope(ds, actorUserId, true).isEmpty();
    }

    public boolean hasManageAccess(DataSource ds, long actorUserId, long schoolId) {
        Objects.requireNonNull(ds, "ds");
        if (actorUserId <= 0 || schoolId <= 0) {
            return false;
        }
        return loadSchoolScope(ds, actorUserId, true).allows(schoolId);
    }

    public boolean hasAuditAccess(DataSource ds, long actorUserId) {
        Objects.requireNonNull(ds, "ds");
        if (actorUserId <= 0) {
            return false;
        }
        return !loadSchoolScope(ds, actorUserId, false).isEmpty();
    }

    public boolean hasAuditAccess(DataSource ds, long actorUserId, long schoolId) {
        Objects.requireNonNull(ds, "ds");
        if (actorUserId <= 0 || schoolId <= 0) {
            return false;
        }
        return loadSchoolScope(ds, actorUserId, false).allows(schoolId);
    }

    // ---- Read Queries ----------------------------------------------------------------------------------

    public List<LotteryCycleSummary> listCycles(
            DataSource ds, long actorUserId, Long schoolIdFilter, String statusFilter) {
        Objects.requireNonNull(ds, "ds");
        SchoolScope scope = loadSchoolScope(ds, actorUserId, false);
        if (scope.isEmpty()) {
            throw new SecurityException("Not authorized to access lottery cycles.");
        }
        if (schoolIdFilter != null && schoolIdFilter > 0 && !scope.allows(schoolIdFilter)) {
            throw new SecurityException("Not authorized to view lottery cycles for school " + schoolIdFilter);
        }

        List<Object> params = new ArrayList<>();
        StringBuilder sql = new StringBuilder(CYCLE_SUMMARY_SELECT).append(" WHERE 1 = 1 ");
        if (!scope.districtWide()) {
            sql.append(" AND c.school_id IN (");
            int i = 0;
            for (Long sid : scope.schoolIds()) {
                if (i++ > 0) {
                    sql.append(", ");
                }
                sql.append('?');
                params.add(sid);
            }
            sql.append(')');
        }
        if (schoolIdFilter != null && schoolIdFilter > 0) {
            sql.append(" AND c.school_id = ?");
            params.add(schoolIdFilter);
        }
        if (statusFilter != null && !statusFilter.isBlank()) {
            sql.append(" AND c.status COLLATE DATABASE_DEFAULT = ?");
            params.add(statusFilter.trim().toLowerCase(Locale.ROOT));
        }
        sql.append(" ORDER BY c.opens_at DESC, c.id DESC");

        return JdbcClient.create(ds)
                .sql(sql.toString())
                .params(params)
                .query((rs, n) -> mapCycleSummary(rs))
                .list();
    }

    public Optional<LotteryCycleDetail> getCycleDetail(DataSource ds, long actorUserId, long cycleId) {
        Objects.requireNonNull(ds, "ds");
        if (cycleId <= 0) {
            return Optional.empty();
        }
        Optional<LotteryCycleSummary> summaryOpt = loadCycleSummary(JdbcClient.create(ds), cycleId);
        if (summaryOpt.isEmpty()) {
            return Optional.empty();
        }
        LotteryCycleSummary cycle = summaryOpt.get();
        requireAuditAccess(ds, actorUserId, cycle.schoolId());

        JdbcClient jdbc = JdbcClient.create(ds);
        List<LotteryApplicationRow> applications = loadApplicationsForCycle(jdbc, cycleId);
        List<LotteryWaitlistOfferRow> offers = loadOffersForCycle(jdbc, cycleId);
        List<LotteryAuditEntry> auditLog = loadAuditEntries(jdbc, cycleId);
        ChainVerificationResult chain = LotteryCryptoEngine.verifyChain(cycleId, auditLog);
        return Optional.of(new LotteryCycleDetail(cycle, applications, offers, auditLog, chain));
    }

    // ---- Cycle & Application Mutations -----------------------------------------------------------------

    public LotteryCycleSummary createCycle(DataSource ds, long actorUserId, CreateCycleRequest request) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(request, "request");
        if (request.schoolId() <= 0) {
            throw new IllegalArgumentException("schoolId must be positive.");
        }
        if (request.schoolYearId() <= 0) {
            throw new IllegalArgumentException("schoolYearId must be positive.");
        }
        requireManageAccess(ds, actorUserId, request.schoolId());

        String cycleCode = requireText(request.cycleCode(), "cycleCode", 40).toUpperCase(Locale.ROOT);
        String title = requireText(request.title(), "title", 160);
        String gradeLevel = requireText(request.gradeLevel(), "gradeLevel", 10);
        if (request.seatCapacity() < 0) {
            throw new IllegalArgumentException("seatCapacity must be >= 0.");
        }
        if (request.opensAt() == null || request.closesAt() == null) {
            throw new IllegalArgumentException("opensAt and closesAt are required.");
        }
        if (request.closesAt().isBefore(request.opensAt())) {
            throw new IllegalArgumentException("closesAt must be on or after opensAt.");
        }
        int expiryHours = request.offerExpiryHours() > 0 ? request.offerExpiryHours() : 72;
        if (expiryHours < 1 || expiryHours > 720) {
            throw new IllegalArgumentException("offerExpiryHours must be between 1 and 720.");
        }

        Instant now = nowUtc();
        String lockKey = "lottery:create-cycle:" + cycleCode;

        long cycleId = locks.withTransactionLock(ds, lockKey, LOCK_SECONDS, lockedJdbc -> {
            try {
                return new ActorContextConnection(ds).callAs(actorUserId, conn -> {
                    long insertedId;
                    try (PreparedStatement ps = conn.prepareStatement("""
                            INSERT INTO dbo.lottery_cycles (
                                school_id, school_year_id, cycle_code, title, grade_level,
                                seat_capacity, opens_at, closes_at, offer_expiry_hours,
                                status, created_by_user_id, created_at, updated_at
                            )
                            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, N'draft', ?, ?, ?);
                            SELECT CAST(SCOPE_IDENTITY() AS BIGINT);
                            """)) {
                        ps.setLong(1, request.schoolId());
                        ps.setLong(2, request.schoolYearId());
                        ps.setString(3, cycleCode);
                        ps.setString(4, title);
                        ps.setString(5, gradeLevel);
                        ps.setInt(6, request.seatCapacity());
                        ps.setTimestamp(7, toTimestamp(request.opensAt()));
                        ps.setTimestamp(8, toTimestamp(request.closesAt()));
                        ps.setInt(9, expiryHours);
                        ps.setLong(10, actorUserId);
                        ps.setTimestamp(11, toTimestamp(now));
                        ps.setTimestamp(12, toTimestamp(now));
                        insertedId = readInsertedId(ps);
                    }

                    Map<String, Object> payload = new LinkedHashMap<>();
                    payload.put("cycleCode", cycleCode);
                    payload.put("schoolId", request.schoolId());
                    payload.put("schoolYearId", request.schoolYearId());
                    payload.put("gradeLevel", gradeLevel);
                    payload.put("seatCapacity", request.seatCapacity());
                    payload.put("offerExpiryHours", expiryHours);
                    appendAuditEntry(conn, insertedId, LotteryModels.EVENT_CYCLE_CREATED, payload, actorUserId, now);
                    return insertedId;
                });
            } catch (SQLException e) {
                throw new IllegalStateException("Failed to create lottery cycle " + cycleCode, e);
            }
        });

        return loadCycleSummary(JdbcClient.create(ds), cycleId)
                .orElseThrow(() -> new IllegalStateException("Created lottery cycle not found: " + cycleId));
    }

    public LotteryCycleSummary openCycle(DataSource ds, long actorUserId, long cycleId) {
        Objects.requireNonNull(ds, "ds");
        LotteryCycleSummary existing = requireCycle(ds, cycleId);
        requireManageAccess(ds, actorUserId, existing.schoolId());

        Instant now = nowUtc();
        locks.withTransactionLock(ds, cycleLockKey(cycleId), LOCK_SECONDS, lockedJdbc -> {
            try {
                return new ActorContextConnection(ds).callAs(actorUserId, conn -> {
                    String status = lockCycleStatus(conn, cycleId);
                    if (!LotteryModels.CYCLE_DRAFT.equals(status)) {
                        throw new IllegalStateException(
                                "Only draft lottery cycles can be opened (current status: " + status + ").");
                    }
                    try (PreparedStatement ps = conn.prepareStatement("""
                            UPDATE dbo.lottery_cycles
                               SET status = N'open',
                                   updated_at = ?
                             WHERE id = ?
                            """)) {
                        ps.setTimestamp(1, toTimestamp(now));
                        ps.setLong(2, cycleId);
                        ps.executeUpdate();
                    }
                    Map<String, Object> payload = new LinkedHashMap<>();
                    payload.put("cycleCode", existing.cycleCode());
                    payload.put("openedAt", now.toString());
                    appendAuditEntry(conn, cycleId, LotteryModels.EVENT_CYCLE_OPENED, payload, actorUserId, now);
                    return null;
                });
            } catch (SQLException e) {
                throw new IllegalStateException("Failed to open lottery cycle " + cycleId, e);
            }
        });

        return loadCycleSummary(JdbcClient.create(ds), cycleId)
                .orElseThrow(() -> new IllegalStateException("Lottery cycle not found: " + cycleId));
    }

    public LotteryCycleSummary closeCycle(DataSource ds, long actorUserId, long cycleId) {
        Objects.requireNonNull(ds, "ds");
        LotteryCycleSummary existing = requireCycle(ds, cycleId);
        requireManageAccess(ds, actorUserId, existing.schoolId());

        Instant now = nowUtc();
        locks.withTransactionLock(ds, cycleLockKey(cycleId), LOCK_SECONDS, lockedJdbc -> {
            try {
                return new ActorContextConnection(ds).callAs(actorUserId, conn -> {
                    String status = lockCycleStatus(conn, cycleId);
                    if (LotteryModels.CYCLE_CLOSED.equals(status)) {
                        throw new IllegalStateException("Lottery cycle is already closed.");
                    }
                    try (PreparedStatement ps = conn.prepareStatement("""
                            UPDATE dbo.lottery_cycles
                               SET status = N'closed',
                                   updated_at = ?
                             WHERE id = ?
                            """)) {
                        ps.setTimestamp(1, toTimestamp(now));
                        ps.setLong(2, cycleId);
                        ps.executeUpdate();
                    }
                    Map<String, Object> payload = new LinkedHashMap<>();
                    payload.put("cycleCode", existing.cycleCode());
                    payload.put("previousStatus", status);
                    payload.put("closedAt", now.toString());
                    appendAuditEntry(conn, cycleId, LotteryModels.EVENT_CYCLE_CLOSED, payload, actorUserId, now);
                    return null;
                });
            } catch (SQLException e) {
                throw new IllegalStateException("Failed to close lottery cycle " + cycleId, e);
            }
        });

        return loadCycleSummary(JdbcClient.create(ds), cycleId)
                .orElseThrow(() -> new IllegalStateException("Lottery cycle not found: " + cycleId));
    }

    public LotteryApplicationRow submitApplication(
            DataSource ds, long actorUserId, SubmitApplicationRequest request) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(request, "request");
        LotteryCycleSummary cycle = requireCycle(ds, request.cycleId());
        requireManageAccess(ds, actorUserId, cycle.schoolId());

        String firstName = requireText(request.applicantFirstName(), "applicantFirstName", 100);
        String lastName = requireText(request.applicantLastName(), "applicantLastName", 100);
        if (request.applicantBirthDate() == null) {
            throw new IllegalArgumentException("applicantBirthDate is required.");
        }
        String guardianName = requireText(request.guardianName(), "guardianName", 160);
        String guardianEmail = trimToNull(request.guardianEmail(), 320);
        String guardianPhone = trimToNull(request.guardianPhone(), 30);
        int priorityTier = request.priorityTier();
        if (priorityTier < LotteryModels.TIER_SIBLING || priorityTier > LotteryModels.TIER_GENERAL) {
            throw new IllegalArgumentException("priorityTier must be between 1 and 4.");
        }

        Instant now = nowUtc();
        long applicationId = locks.withTransactionLock(ds, cycleLockKey(cycle.id()), LOCK_SECONDS, lockedJdbc -> {
            try {
                return new ActorContextConnection(ds).callAs(actorUserId, conn -> {
                    String status = lockCycleStatus(conn, cycle.id());
                    if (!LotteryModels.CYCLE_OPEN.equals(status)) {
                        throw new IllegalStateException(
                                "Applications can only be submitted while a cycle is open (current status: " + status + ").");
                    }

                    String lookupCode = allocateUniqueLookupCode(conn);
                    long insertedId;
                    try (PreparedStatement ps = conn.prepareStatement("""
                            INSERT INTO dbo.lottery_applications (
                                cycle_id, public_lookup_code,
                                applicant_first_name, applicant_last_name, applicant_birth_date,
                                guardian_name, guardian_email, guardian_phone,
                                priority_tier, priority_verified, effective_priority_tier,
                                status, submitted_at, updated_at
                            )
                            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, 0, 4, N'submitted', ?, ?);
                            SELECT CAST(SCOPE_IDENTITY() AS BIGINT);
                            """)) {
                        ps.setLong(1, cycle.id());
                        ps.setString(2, lookupCode);
                        ps.setString(3, firstName);
                        ps.setString(4, lastName);
                        ps.setDate(5, Date.valueOf(request.applicantBirthDate()));
                        ps.setString(6, guardianName);
                        setNullableString(ps, 7, guardianEmail);
                        setNullableString(ps, 8, guardianPhone);
                        ps.setInt(9, priorityTier);
                        ps.setTimestamp(10, toTimestamp(now));
                        ps.setTimestamp(11, toTimestamp(now));
                        insertedId = readInsertedId(ps);
                    }

                    // Strictly anonymized audit payload (ZERO PII).
                    Map<String, Object> payload = new LinkedHashMap<>();
                    payload.put("applicationId", insertedId);
                    payload.put("publicLookupCode", lookupCode);
                    payload.put("declaredPriorityTier", priorityTier);
                    payload.put("effectivePriorityTier", LotteryModels.TIER_GENERAL);
                    appendAuditEntry(
                            conn, cycle.id(), LotteryModels.EVENT_APPLICATION_SUBMITTED, payload, actorUserId, now);
                    return insertedId;
                });
            } catch (SQLException e) {
                throw new IllegalStateException("Failed to submit lottery application for cycle " + cycle.id(), e);
            }
        });

        return loadApplicationById(JdbcClient.create(ds), applicationId)
                .orElseThrow(() -> new IllegalStateException("Submitted lottery application not found: " + applicationId));
    }

    public LotteryApplicationRow verifyPriorityProof(
            DataSource ds, long actorUserId, VerifyPriorityRequest request) {
        Objects.requireNonNull(request, "request");
        return verifyPriorityProof(ds, actorUserId, request.applicationId(), request.verified(), request.verificationNote());
    }

    public LotteryApplicationRow verifyPriorityProof(
            DataSource ds, long actorUserId, long applicationId, boolean verified, String verificationNote) {
        Objects.requireNonNull(ds, "ds");
        LotteryApplicationRow app = loadApplicationById(JdbcClient.create(ds), applicationId)
                .orElseThrow(() -> new IllegalArgumentException("Lottery application not found: " + applicationId));
        LotteryCycleSummary cycle = requireCycle(ds, app.cycleId());
        requireManageAccess(ds, actorUserId, cycle.schoolId());

        String cleanNote = trimToNull(verificationNote, 500);
        Instant now = nowUtc();

        locks.withTransactionLock(ds, cycleLockKey(cycle.id()), LOCK_SECONDS, lockedJdbc -> {
            try {
                return new ActorContextConnection(ds).callAs(actorUserId, conn -> {
                    String cycleStatus = lockCycleStatus(conn, cycle.id());
                    if (LotteryModels.CYCLE_DRAWN.equals(cycleStatus) || LotteryModels.CYCLE_CLOSED.equals(cycleStatus)) {
                        throw new IllegalStateException(
                                "Cannot modify priority verification after the lottery draw has executed.");
                    }

                    int declaredTier;
                    String lookupCode;
                    try (PreparedStatement sel = conn.prepareStatement("""
                            SELECT priority_tier, public_lookup_code
                            FROM dbo.lottery_applications WITH (UPDLOCK, HOLDLOCK)
                            WHERE id = ?
                            """)) {
                        sel.setLong(1, applicationId);
                        try (ResultSet rs = sel.executeQuery()) {
                            if (!rs.next()) {
                                throw new IllegalArgumentException("Lottery application not found: " + applicationId);
                            }
                            declaredTier = rs.getInt(1);
                            lookupCode = rs.getString(2);
                        }
                    }

                    int effectiveTier = verified ? declaredTier : LotteryModels.TIER_GENERAL;
                    String tierCode = LotteryModels.priorityTierCode(declaredTier);

                    try (PreparedStatement insProof = conn.prepareStatement("""
                            INSERT INTO dbo.lottery_priority_proofs (
                                application_id, tier_code, verified,
                                verified_by_user_id, verified_at, verification_note, created_at
                            )
                            VALUES (?, ?, ?, ?, ?, ?, ?);
                            SELECT CAST(SCOPE_IDENTITY() AS BIGINT);
                            """)) {
                        insProof.setLong(1, applicationId);
                        insProof.setString(2, tierCode);
                        insProof.setBoolean(3, verified);
                        insProof.setLong(4, actorUserId);
                        insProof.setTimestamp(5, toTimestamp(now));
                        setNullableString(insProof, 6, cleanNote);
                        insProof.setTimestamp(7, toTimestamp(now));
                        readInsertedId(insProof);
                    }

                    try (PreparedStatement updApp = conn.prepareStatement("""
                            UPDATE dbo.lottery_applications
                               SET priority_verified = ?,
                                   effective_priority_tier = ?,
                                   updated_at = ?
                             WHERE id = ?
                            """)) {
                        updApp.setBoolean(1, verified);
                        updApp.setInt(2, effectiveTier);
                        updApp.setTimestamp(3, toTimestamp(now));
                        updApp.setLong(4, applicationId);
                        updApp.executeUpdate();
                    }

                    Map<String, Object> payload = new LinkedHashMap<>();
                    payload.put("applicationId", applicationId);
                    payload.put("publicLookupCode", lookupCode);
                    payload.put("tierCode", tierCode);
                    payload.put("verified", verified);
                    payload.put("effectivePriorityTier", effectiveTier);
                    appendAuditEntry(conn, cycle.id(), LotteryModels.EVENT_PRIORITY_VERIFIED, payload, actorUserId, now);
                    return null;
                });
            } catch (SQLException e) {
                throw new IllegalStateException("Failed to verify priority proof for application " + applicationId, e);
            }
        });

        return loadApplicationById(JdbcClient.create(ds), applicationId)
                .orElseThrow(() -> new IllegalStateException("Lottery application not found: " + applicationId));
    }

    // ---- Two-Step Cryptographic Commit & Deterministic Draw --------------------------------------------

    /**
     * Generates a fresh 32-byte random seed, persists ONLY {@code SHA-256(seedHex)} on the cycle,
     * transitions the cycle from {@code open} to {@code committed}, appends an audit chain entry, and
     * returns the one-time {@code secretSeedHex} to escrow until {@link #executeDeterministicDraw}.
     */
    public CommitSeedResult commitDrawSeed(DataSource ds, long actorUserId, long cycleId) {
        return commitDrawSeed(ds, actorUserId, cycleId, null);
    }

    /**
     * Commits either a generated seed (when {@code suppliedSeedHex} is null/blank) or an explicitly
     * supplied 64-character hex seed, publishing {@code SHA-256(seedHex)} prior to draw execution.
     */
    public CommitSeedResult commitDrawSeed(
            DataSource ds, long actorUserId, long cycleId, String suppliedSeedHex) {
        Objects.requireNonNull(ds, "ds");
        LotteryCycleSummary cycle = requireCycle(ds, cycleId);
        requireManageAccess(ds, actorUserId, cycle.schoolId());

        String secretSeedHex = (suppliedSeedHex == null || suppliedSeedHex.isBlank())
                ? LotteryCryptoEngine.generateSeedHex()
                : LotteryCryptoEngine.normalizeHex64(suppliedSeedHex, "suppliedSeedHex");
        String commitmentSha256 = LotteryCryptoEngine.computeCommitmentSha256(secretSeedHex);
        Instant now = nowUtc();

        locks.withTransactionLock(ds, cycleLockKey(cycleId), LOCK_SECONDS, lockedJdbc -> {
            try {
                return new ActorContextConnection(ds).callAs(actorUserId, conn -> {
                    String status = lockCycleStatus(conn, cycleId);
                    if (!LotteryModels.CYCLE_OPEN.equals(status)) {
                        throw new IllegalStateException(
                                "Draw seed can only be committed on an open cycle (current status: " + status + ").");
                    }

                    int appCount;
                    try (PreparedStatement cnt = conn.prepareStatement("""
                            SELECT COUNT(*)
                            FROM dbo.lottery_applications
                            WHERE cycle_id = ?
                              AND status COLLATE DATABASE_DEFAULT = N'submitted'
                            """)) {
                        cnt.setLong(1, cycleId);
                        try (ResultSet rs = cnt.executeQuery()) {
                            appCount = rs.next() ? rs.getInt(1) : 0;
                        }
                    }

                    try (PreparedStatement upd = conn.prepareStatement("""
                            UPDATE dbo.lottery_cycles
                               SET status = N'committed',
                                   seed_commitment_sha256 = ?,
                                   committed_at = ?,
                                   updated_at = ?
                             WHERE id = ?
                               AND seed_commitment_sha256 IS NULL
                            """)) {
                        upd.setString(1, commitmentSha256);
                        upd.setTimestamp(2, toTimestamp(now));
                        upd.setTimestamp(3, toTimestamp(now));
                        upd.setLong(4, cycleId);
                        if (upd.executeUpdate() != 1) {
                            throw new IllegalStateException("Lottery cycle already has a seed commitment.");
                        }
                    }

                    Map<String, Object> payload = new LinkedHashMap<>();
                    payload.put("cycleCode", cycle.cycleCode());
                    payload.put("seedCommitmentSha256", commitmentSha256);
                    payload.put("submittedApplicationCount", appCount);
                    payload.put("committedAt", now.toString());
                    appendAuditEntry(conn, cycleId, LotteryModels.EVENT_SEED_COMMITTED, payload, actorUserId, now);
                    return null;
                });
            } catch (SQLException e) {
                throw new IllegalStateException("Failed to commit draw seed for cycle " + cycleId, e);
            }
        });

        return new CommitSeedResult(cycleId, cycle.cycleCode(), commitmentSha256, secretSeedHex, now);
    }

    /**
     * Reveals {@code revealedSeedHex}, verifies {@code SHA-256(revealedSeedHex) == seed_commitment_sha256}
     * fail-closed, deterministically ranks all submitted applications by
     * {@code (effectivePriorityTier ASC, drawHashSha256 ASC, applicationId ASC)}, issues initial seat
     * offers up to {@code seat_capacity}, waitlists remaining entries, and appends verifiable audit-chain
     * records inside a single serialized {@link AppLockService} + {@link ActorContextConnection} transaction.
     */
    public DrawExecutionResult executeDeterministicDraw(
            DataSource ds, long actorUserId, long cycleId, String revealedSeedHex) {
        Objects.requireNonNull(ds, "ds");
        LotteryCycleSummary existing = requireCycle(ds, cycleId);
        requireManageAccess(ds, actorUserId, existing.schoolId());

        if (revealedSeedHex == null || revealedSeedHex.isBlank()) {
            throw new IllegalArgumentException("revealedSeedHex is required.");
        }
        String canonicalSeed = LotteryCryptoEngine.normalizeHex64(revealedSeedHex, "revealedSeedHex");
        Instant now = nowUtc();

        return locks.withTransactionLock(ds, cycleLockKey(cycleId), LOCK_SECONDS, lockedJdbc -> {
            try {
                return new ActorContextConnection(ds).callAs(actorUserId, conn -> {
                    String status;
                    String cycleCode;
                    String commitmentSha256;
                    String existingRevealed;
                    int seatCapacity;
                    int offerExpiryHours;

                    try (PreparedStatement sel = conn.prepareStatement("""
                            SELECT status, cycle_code, seed_commitment_sha256, revealed_seed_hex,
                                   seat_capacity, offer_expiry_hours
                            FROM dbo.lottery_cycles WITH (UPDLOCK, HOLDLOCK)
                            WHERE id = ?
                            """)) {
                        sel.setLong(1, cycleId);
                        try (ResultSet rs = sel.executeQuery()) {
                            if (!rs.next()) {
                                throw new IllegalArgumentException("Lottery cycle not found: " + cycleId);
                            }
                            status = rs.getString("status");
                            cycleCode = rs.getString("cycle_code");
                            commitmentSha256 = trimNullableChar(rs.getString("seed_commitment_sha256"));
                            existingRevealed = trimNullableChar(rs.getString("revealed_seed_hex"));
                            seatCapacity = rs.getInt("seat_capacity");
                            offerExpiryHours = rs.getInt("offer_expiry_hours");
                        }
                    }

                    if (!LotteryModels.CYCLE_COMMITTED.equals(status) || commitmentSha256 == null || existingRevealed != null) {
                        throw new IllegalStateException(
                                "Deterministic draw requires a committed cycle with an unrevealed seed (current status: "
                                        + status + ").");
                    }

                    // Fail-closed cryptographic commitment verification before ANY state mutation.
                    if (!LotteryCryptoEngine.verifyCommitment(canonicalSeed, commitmentSha256)) {
                        throw new IllegalArgumentException(
                                "Revealed seed SHA-256 digest does not match committed seed_commitment_sha256.");
                    }

                    record AppStub(long id, String publicLookupCode, int effectivePriorityTier) {}
                    List<AppStub> submitted = new ArrayList<>();
                    Map<Long, String> lookupCodeByAppId = new LinkedHashMap<>();
                    try (PreparedStatement selApps = conn.prepareStatement("""
                            SELECT id, public_lookup_code, effective_priority_tier
                            FROM dbo.lottery_applications WITH (UPDLOCK, HOLDLOCK)
                            WHERE cycle_id = ?
                              AND status COLLATE DATABASE_DEFAULT = N'submitted'
                            ORDER BY id ASC
                            """)) {
                        selApps.setLong(1, cycleId);
                        try (ResultSet rs = selApps.executeQuery()) {
                            while (rs.next()) {
                                long appId = rs.getLong("id");
                                String code = rs.getString("public_lookup_code");
                                int effTier = rs.getInt("effective_priority_tier");
                                submitted.add(new AppStub(appId, code, effTier));
                                lookupCodeByAppId.put(appId, code);
                            }
                        }
                    }

                    List<ApplicantDrawInput> drawInputs = submitted.stream()
                            .map(a -> new ApplicantDrawInput(a.id(), a.effectivePriorityTier()))
                            .toList();
                    List<RankedEntry> rankings = LotteryCryptoEngine.rankApplicants(canonicalSeed, cycleId, drawInputs);

                    try (PreparedStatement updCycle = conn.prepareStatement("""
                            UPDATE dbo.lottery_cycles
                               SET status = N'drawn',
                                   revealed_seed_hex = ?,
                                   drawn_at = ?,
                                   updated_at = ?
                             WHERE id = ?
                            """)) {
                        updCycle.setString(1, canonicalSeed);
                        updCycle.setTimestamp(2, toTimestamp(now));
                        updCycle.setTimestamp(3, toTimestamp(now));
                        updCycle.setLong(4, cycleId);
                        updCycle.executeUpdate();
                    }

                    int nextOfferSeq = nextOfferSequence(conn, cycleId);
                    Instant expiresAt = now.plus(offerExpiryHours, ChronoUnit.HOURS);
                    int offersIssued = 0;
                    int waitlisted = 0;

                    record IssuedOfferAudit(long offerId, long appId, String code, int seq, int rank) {}
                    List<IssuedOfferAudit> issuedAudits = new ArrayList<>();

                    for (RankedEntry entry : rankings) {
                        boolean offered = entry.lotteryRank() <= seatCapacity;
                        String newAppStatus = offered ? LotteryModels.APP_OFFERED : LotteryModels.APP_WAITLISTED;

                        try (PreparedStatement updApp = conn.prepareStatement("""
                                UPDATE dbo.lottery_applications
                                   SET draw_hash_sha256 = ?,
                                       lottery_rank = ?,
                                       status = ?,
                                       updated_at = ?
                                 WHERE id = ?
                                """)) {
                            updApp.setString(1, entry.drawHashSha256());
                            updApp.setInt(2, entry.lotteryRank());
                            updApp.setString(3, newAppStatus);
                            updApp.setTimestamp(4, toTimestamp(now));
                            updApp.setLong(5, entry.applicationId());
                            updApp.executeUpdate();
                        }

                        if (offered) {
                            int seq = nextOfferSeq++;
                            long offerId = insertWaitlistOffer(
                                    conn, cycleId, entry.applicationId(), seq, entry.lotteryRank(),
                                    now, expiresAt, null, actorUserId);
                            offersIssued++;
                            issuedAudits.add(new IssuedOfferAudit(
                                    offerId,
                                    entry.applicationId(),
                                    lookupCodeByAppId.getOrDefault(entry.applicationId(), ""),
                                    seq,
                                    entry.lotteryRank()));
                        } else {
                            waitlisted++;
                        }
                    }

                    Map<String, Object> drawPayload = new LinkedHashMap<>();
                    drawPayload.put("cycleCode", cycleCode);
                    drawPayload.put("seedCommitmentSha256", commitmentSha256);
                    drawPayload.put("revealedSeedHex", canonicalSeed);
                    drawPayload.put("seatCapacity", seatCapacity);
                    drawPayload.put("totalRanked", rankings.size());
                    drawPayload.put("initialOffersIssued", offersIssued);
                    drawPayload.put("waitlistedCount", waitlisted);
                    drawPayload.put("drawnAt", now.toString());
                    appendAuditEntry(conn, cycleId, LotteryModels.EVENT_DRAW_EXECUTED, drawPayload, actorUserId, now);

                    for (IssuedOfferAudit issued : issuedAudits) {
                        Map<String, Object> offerPayload = new LinkedHashMap<>();
                        offerPayload.put("offerId", issued.offerId());
                        offerPayload.put("applicationId", issued.appId());
                        offerPayload.put("publicLookupCode", issued.code());
                        offerPayload.put("offerSequence", issued.seq());
                        offerPayload.put("offeredRank", issued.rank());
                        offerPayload.put("expiresAt", expiresAt.toString());
                        appendAuditEntry(
                                conn, cycleId, LotteryModels.EVENT_OFFER_ISSUED, offerPayload, actorUserId, now);
                    }

                    return new DrawExecutionResult(
                            cycleId,
                            cycleCode,
                            commitmentSha256,
                            canonicalSeed,
                            now,
                            rankings.size(),
                            offersIssued,
                            waitlisted,
                            rankings);
                });
            } catch (SQLException e) {
                throw new IllegalStateException("Failed to execute deterministic lottery draw for cycle " + cycleId, e);
            }
        });
    }

    // ---- Audit Chain Verification & Exportable Replay Transcript ---------------------------------------

    public ChainVerificationResult verifyAuditChain(DataSource ds, long cycleId) {
        Objects.requireNonNull(ds, "ds");
        if (cycleId <= 0) {
            throw new IllegalArgumentException("cycleId must be positive.");
        }
        List<LotteryAuditEntry> entries = loadAuditEntries(JdbcClient.create(ds), cycleId);
        return LotteryCryptoEngine.verifyChain(cycleId, entries);
    }

    public ChainVerificationResult verifyAuditChain(DataSource ds, long actorUserId, long cycleId) {
        Objects.requireNonNull(ds, "ds");
        LotteryCycleSummary cycle = requireCycle(ds, cycleId);
        requireAuditAccess(ds, actorUserId, cycle.schoolId());
        return verifyAuditChain(ds, cycleId);
    }

    public VerificationTranscript exportVerificationTranscript(DataSource ds, long actorUserId, long cycleId) {
        Objects.requireNonNull(ds, "ds");
        LotteryCycleSummary cycle = requireCycle(ds, cycleId);
        requireAuditAccess(ds, actorUserId, cycle.schoolId());

        JdbcClient jdbc = JdbcClient.create(ds);
        List<LotteryApplicationRow> applications = loadApplicationsForCycle(jdbc, cycleId);
        List<LotteryAuditEntry> auditLog = loadAuditEntries(jdbc, cycleId);
        ChainVerificationResult chainVerification = LotteryCryptoEngine.verifyChain(cycleId, auditLog);

        boolean commitmentMatches = cycle.seedCommitmentSha256() != null
                && cycle.revealedSeedHex() != null
                && LotteryCryptoEngine.verifyCommitment(cycle.revealedSeedHex(), cycle.seedCommitmentSha256());

        boolean drawReplayValid = false;
        List<LotteryModels.DrawReplayEntry> replayEntries = List.of();
        if (cycle.revealedSeedHex() != null && cycle.seedCommitmentSha256() != null) {
            DrawReplayResult replay = LotteryCryptoEngine.replayDraw(
                    cycleId, cycle.seedCommitmentSha256(), cycle.revealedSeedHex(), applications);
            drawReplayValid = replay.isValid();
            replayEntries = replay.entries();
        }

        return new VerificationTranscript(
                cycle.id(),
                cycle.cycleCode(),
                cycle.schoolName(),
                cycle.schoolYearName(),
                cycle.title(),
                cycle.gradeLevel(),
                cycle.seatCapacity(),
                cycle.status(),
                cycle.seedCommitmentSha256(),
                cycle.revealedSeedHex(),
                commitmentMatches,
                cycle.committedAt(),
                cycle.drawnAt(),
                chainVerification,
                drawReplayValid,
                replayEntries,
                auditLog,
                nowUtc());
    }

    // ---- Public Zero-PII Status Lookup -----------------------------------------------------------------

    /**
     * Publicly accessible, strictly anonymized lottery status lookup by opaque {@code publicLookupCode}
     * (optionally scoped by {@code cycleCodeOrId}, which accepts either {@code cycle_code} or numeric
     * {@code cycle_id}). Returns ZERO student or guardian PII.
     */
    public Optional<PublicLotteryStatus> lookupPublicStatus(
            DataSource ds, String cycleCodeOrId, String publicLookupCode) {
        Objects.requireNonNull(ds, "ds");
        if (publicLookupCode == null || publicLookupCode.isBlank()) {
            return Optional.empty();
        }
        String normalizedCode = publicLookupCode.trim().toUpperCase(Locale.ROOT);
        if (normalizedCode.length() > 24) {
            return Optional.empty();
        }

        StringBuilder sql = new StringBuilder("""
                SELECT
                    c.id AS cycle_id,
                    c.cycle_code,
                    c.title AS cycle_title,
                    sc.name AS school_name,
                    c.grade_level,
                    a.id AS application_id,
                    a.public_lookup_code,
                    a.status,
                    a.lottery_rank,
                    a.updated_at,
                    po.expires_at AS pending_offer_expires_at
                FROM dbo.lottery_applications AS a
                JOIN dbo.lottery_cycles AS c ON c.id = a.cycle_id
                JOIN dbo.schools AS sc ON sc.id = c.school_id
                OUTER APPLY (
                    SELECT TOP (1) o.expires_at
                    FROM dbo.lottery_waitlist_offers AS o
                    WHERE o.application_id = a.id
                      AND o.response_status COLLATE DATABASE_DEFAULT = N'pending'
                    ORDER BY o.id DESC
                ) AS po
                WHERE a.public_lookup_code COLLATE DATABASE_DEFAULT = ?
                """);

        List<Object> params = new ArrayList<>();
        params.add(normalizedCode);

        if (cycleCodeOrId != null && !cycleCodeOrId.isBlank()) {
            String filter = cycleCodeOrId.trim();
            Long parsedId = tryParsePositiveLong(filter);
            if (parsedId != null) {
                sql.append(" AND (c.id = ? OR c.cycle_code COLLATE DATABASE_DEFAULT = ?)");
                params.add(parsedId);
                params.add(filter.toUpperCase(Locale.ROOT));
            } else {
                sql.append(" AND c.cycle_code COLLATE DATABASE_DEFAULT = ?");
                params.add(filter.toUpperCase(Locale.ROOT));
            }
        }

        JdbcClient jdbc = JdbcClient.create(ds);
        record Row(
                long cycleId,
                String cycleCode,
                String cycleTitle,
                String schoolName,
                String gradeLevel,
                String publicLookupCode,
                String status,
                Integer lotteryRank,
                Instant offerExpiresAt,
                Instant updatedAt) {}

        Optional<Row> rowOpt = jdbc.sql(sql.toString())
                .params(params)
                .query((rs, n) -> {
                    int r = rs.getInt("lottery_rank");
                    Integer rank = rs.wasNull() ? null : r;
                    return new Row(
                            rs.getLong("cycle_id"),
                            rs.getString("cycle_code"),
                            rs.getString("cycle_title"),
                            rs.getString("school_name"),
                            rs.getString("grade_level"),
                            rs.getString("public_lookup_code"),
                            rs.getString("status"),
                            rank,
                            toInstant(rs.getTimestamp("pending_offer_expires_at")),
                            toInstant(rs.getTimestamp("updated_at")));
                })
                .optional();

        if (rowOpt.isEmpty()) {
            return Optional.empty();
        }
        Row row = rowOpt.get();

        Integer waitlistPosition = null;
        if (LotteryModels.APP_WAITLISTED.equals(row.status()) && row.lotteryRank() != null) {
            Integer ahead = jdbc.sql("""
                            SELECT COUNT(*)
                            FROM dbo.lottery_applications
                            WHERE cycle_id = ?
                              AND status COLLATE DATABASE_DEFAULT = N'waitlisted'
                              AND lottery_rank < ?
                            """)
                    .params(row.cycleId(), row.lotteryRank())
                    .query(Integer.class)
                    .single();
            waitlistPosition = (ahead != null ? ahead : 0) + 1;
        }

        String label = LotteryModels.publicStatusLabel(row.status(), waitlistPosition);
        return Optional.of(new PublicLotteryStatus(
                row.cycleCode(),
                row.cycleTitle(),
                row.schoolName(),
                row.gradeLevel(),
                row.publicLookupCode(),
                row.status(),
                label,
                waitlistPosition,
                row.lotteryRank(),
                row.offerExpiresAt(),
                row.updatedAt()));
    }

    // ---- Package-Private Shared Helpers (used by LotteryWaitlistService) -------------------------------

    void requireManageAccess(DataSource ds, long actorUserId, long schoolId) {
        if (!hasManageAccess(ds, actorUserId, schoolId)) {
            throw new SecurityException("Not authorized to manage lottery records for school " + schoolId);
        }
    }

    void requireAuditAccess(DataSource ds, long actorUserId, long schoolId) {
        if (!hasAuditAccess(ds, actorUserId, schoolId)) {
            throw new SecurityException("Not authorized to audit lottery records for school " + schoolId);
        }
    }

    LotteryCycleSummary requireCycle(DataSource ds, long cycleId) {
        if (cycleId <= 0) {
            throw new IllegalArgumentException("cycleId must be positive.");
        }
        return loadCycleSummary(JdbcClient.create(ds), cycleId)
                .orElseThrow(() -> new IllegalArgumentException("Lottery cycle not found: " + cycleId));
    }

    static String cycleLockKey(long cycleId) {
        return CYCLE_LOCK_PREFIX + cycleId;
    }

    static long appendAuditEntry(
            Connection conn,
            long cycleId,
            String eventType,
            Map<String, Object> payload,
            Long actorUserId,
            Instant createdAt) throws SQLException {
        int nextSeq = 1;
        String prevHash = LotteryCryptoEngine.GENESIS_PREV_HASH;

        try (PreparedStatement sel = conn.prepareStatement("""
                SELECT TOP (1) sequence_num, entry_sha256
                FROM dbo.lottery_draw_audit_log WITH (UPDLOCK, HOLDLOCK)
                WHERE cycle_id = ?
                ORDER BY sequence_num DESC
                """)) {
            sel.setLong(1, cycleId);
            try (ResultSet rs = sel.executeQuery()) {
                if (rs.next()) {
                    nextSeq = rs.getInt("sequence_num") + 1;
                    prevHash = rs.getString("entry_sha256").trim().toLowerCase(Locale.ROOT);
                }
            }
        }

        String payloadJson = JSON.writeValueAsString(payload != null ? payload : Map.of());
        String entryHash = LotteryCryptoEngine.computeAuditEntrySha256(
                prevHash, cycleId, nextSeq, eventType, payloadJson);

        try (PreparedStatement ins = conn.prepareStatement("""
                INSERT INTO dbo.lottery_draw_audit_log (
                    cycle_id, sequence_num, prev_entry_sha256, entry_sha256,
                    event_type, payload_json, actor_user_id, created_at
                )
                VALUES (?, ?, ?, ?, ?, ?, ?, ?);
                SELECT CAST(SCOPE_IDENTITY() AS BIGINT);
                """)) {
            ins.setLong(1, cycleId);
            ins.setInt(2, nextSeq);
            ins.setString(3, prevHash);
            ins.setString(4, entryHash);
            ins.setString(5, eventType);
            ins.setString(6, payloadJson);
            if (actorUserId != null && actorUserId > 0) {
                ins.setLong(7, actorUserId);
            } else {
                ins.setNull(7, Types.BIGINT);
            }
            ins.setTimestamp(8, toTimestamp(createdAt));
            return readInsertedId(ins);
        }
    }

    static int nextOfferSequence(Connection conn, long cycleId) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT ISNULL(MAX(offer_sequence), 0)
                FROM dbo.lottery_waitlist_offers WITH (UPDLOCK, HOLDLOCK)
                WHERE cycle_id = ?
                """)) {
            ps.setLong(1, cycleId);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getInt(1) + 1 : 1;
            }
        }
    }

    static long insertWaitlistOffer(
            Connection conn,
            long cycleId,
            long applicationId,
            int offerSequence,
            int offeredRank,
            Instant offeredAt,
            Instant expiresAt,
            Long promotedFromOfferId,
            Long actorUserId) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("""
                INSERT INTO dbo.lottery_waitlist_offers (
                    cycle_id, application_id, offer_sequence, offered_rank,
                    offered_at, expires_at, response_status,
                    promoted_from_offer_id, actor_user_id, created_at
                )
                VALUES (?, ?, ?, ?, ?, ?, N'pending', ?, ?, ?);
                SELECT CAST(SCOPE_IDENTITY() AS BIGINT);
                """)) {
            ps.setLong(1, cycleId);
            ps.setLong(2, applicationId);
            ps.setInt(3, offerSequence);
            ps.setInt(4, offeredRank);
            ps.setTimestamp(5, toTimestamp(offeredAt));
            ps.setTimestamp(6, toTimestamp(expiresAt));
            if (promotedFromOfferId != null && promotedFromOfferId > 0) {
                ps.setLong(7, promotedFromOfferId);
            } else {
                ps.setNull(7, Types.BIGINT);
            }
            if (actorUserId != null && actorUserId > 0) {
                ps.setLong(8, actorUserId);
            } else {
                ps.setNull(8, Types.BIGINT);
            }
            ps.setTimestamp(9, toTimestamp(offeredAt));
            return readInsertedId(ps);
        }
    }

    static long readInsertedId(PreparedStatement ps) throws SQLException {
        boolean hasResult = ps.execute();
        while (true) {
            if (hasResult) {
                try (ResultSet rs = ps.getResultSet()) {
                    if (rs.next()) {
                        return rs.getLong(1);
                    }
                }
            } else if (ps.getUpdateCount() == -1) {
                throw new SQLException("INSERT did not return SCOPE_IDENTITY()");
            }
            hasResult = ps.getMoreResults();
        }
    }

    static Timestamp toTimestamp(Instant instant) {
        return Timestamp.from(instant.truncatedTo(ChronoUnit.MILLIS));
    }

    static Instant toInstant(Timestamp ts) {
        return ts != null ? ts.toInstant() : null;
    }

    static void setNullableString(PreparedStatement ps, int index, String value) throws SQLException {
        if (value == null) {
            ps.setNull(index, Types.NVARCHAR);
        } else {
            ps.setString(index, value);
        }
    }

    static Optional<LotteryApplicationRow> loadApplicationById(JdbcClient jdbc, long applicationId) {
        return jdbc.sql("""
                        SELECT
                            id, cycle_id, public_lookup_code,
                            applicant_first_name, applicant_last_name, applicant_birth_date,
                            guardian_name, guardian_email, guardian_phone,
                            priority_tier, priority_verified, effective_priority_tier,
                            draw_hash_sha256, lottery_rank, status,
                            pre_enrollment_packet_id, submitted_at, updated_at
                        FROM dbo.lottery_applications
                        WHERE id = ?
                        """)
                .param(applicationId)
                .query((rs, n) -> mapApplicationRow(rs))
                .optional();
    }

    static Optional<LotteryWaitlistOfferRow> loadOfferById(JdbcClient jdbc, long offerId) {
        return jdbc.sql("""
                        SELECT
                            o.id, o.cycle_id, o.application_id, a.public_lookup_code,
                            o.offer_sequence, o.offered_rank, o.offered_at, o.expires_at,
                            o.responded_at, o.response_status, o.promoted_from_offer_id,
                            o.actor_user_id, o.created_at
                        FROM dbo.lottery_waitlist_offers AS o
                        JOIN dbo.lottery_applications AS a ON a.id = o.application_id
                        WHERE o.id = ?
                        """)
                .param(offerId)
                .query((rs, n) -> mapOfferRow(rs))
                .optional();
    }

    // ---- Internal Helpers ------------------------------------------------------------------------------

    private Instant nowUtc() {
        return Instant.now(clock).truncatedTo(ChronoUnit.MILLIS);
    }

    private record SchoolScope(boolean districtWide, Set<Long> schoolIds) {
        boolean isEmpty() {
            return !districtWide && schoolIds.isEmpty();
        }

        boolean allows(long schoolId) {
            return districtWide || schoolIds.contains(schoolId);
        }
    }

    private SchoolScope loadSchoolScope(DataSource ds, long actorUserId, boolean requireManage) {
        String sql = requireManage
                ? """
                  SELECT DISTINCT ura.school_id
                  FROM dbo.user_role_assignments AS ura
                  JOIN dbo.users AS u
                    ON u.id = ura.user_id
                   AND u.status COLLATE DATABASE_DEFAULT = N'active'
                  JOIN dbo.roles AS r ON r.id = ura.role_id
                  JOIN dbo.role_permissions AS rp ON rp.role_id = r.id
                  WHERE ura.user_id = ?
                    AND ura.active = 1
                    AND (ura.ended_at IS NULL OR ura.ended_at > SYSUTCDATETIME())
                    AND rp.permission_key COLLATE DATABASE_DEFAULT = N'lottery.manage'
                  """
                : """
                  SELECT DISTINCT ura.school_id
                  FROM dbo.user_role_assignments AS ura
                  JOIN dbo.users AS u
                    ON u.id = ura.user_id
                   AND u.status COLLATE DATABASE_DEFAULT = N'active'
                  JOIN dbo.roles AS r ON r.id = ura.role_id
                  JOIN dbo.role_permissions AS rp ON rp.role_id = r.id
                  WHERE ura.user_id = ?
                    AND ura.active = 1
                    AND (ura.ended_at IS NULL OR ura.ended_at > SYSUTCDATETIME())
                    AND rp.permission_key COLLATE DATABASE_DEFAULT IN (N'lottery.audit', N'lottery.manage')
                  """;

        List<Long> rows = JdbcClient.create(ds)
                .sql(sql)
                .param(actorUserId)
                .query((rs, n) -> {
                    long s = rs.getLong("school_id");
                    return rs.wasNull() ? null : s;
                })
                .list();

        boolean districtWide = false;
        Set<Long> schoolIds = new LinkedHashSet<>();
        for (Long sid : rows) {
            if (sid == null) {
                districtWide = true;
            } else {
                schoolIds.add(sid);
            }
        }
        return new SchoolScope(districtWide, Set.copyOf(schoolIds));
    }

    private static String lockCycleStatus(Connection conn, long cycleId) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT status
                FROM dbo.lottery_cycles WITH (UPDLOCK, HOLDLOCK)
                WHERE id = ?
                """)) {
            ps.setLong(1, cycleId);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    throw new IllegalArgumentException("Lottery cycle not found: " + cycleId);
                }
                return rs.getString(1);
            }
        }
    }

    private static String allocateUniqueLookupCode(Connection conn) throws SQLException {
        for (int attempt = 0; attempt < MAX_CODE_GENERATION_ATTEMPTS; attempt++) {
            String candidate = LotteryCryptoEngine.generatePublicLookupCode();
            try (PreparedStatement ps = conn.prepareStatement("""
                    SELECT COUNT(*)
                    FROM dbo.lottery_applications
                    WHERE public_lookup_code COLLATE DATABASE_DEFAULT = ?
                    """)) {
                ps.setString(1, candidate);
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next() && rs.getInt(1) == 0) {
                        return candidate;
                    }
                }
            }
        }
        throw new IllegalStateException("Unable to allocate unique public lookup code.");
    }

    private static final String CYCLE_SUMMARY_SELECT = """
            SELECT
                c.id,
                c.school_id,
                sc.name AS school_name,
                c.school_year_id,
                sy.name AS school_year_name,
                c.cycle_code,
                c.title,
                c.grade_level,
                c.seat_capacity,
                c.opens_at,
                c.closes_at,
                c.offer_expiry_hours,
                c.status,
                c.seed_commitment_sha256,
                c.revealed_seed_hex,
                c.committed_at,
                c.drawn_at,
                ISNULL(agg.total_apps, 0) AS total_apps,
                ISNULL(agg.offered_cnt, 0) AS offered_cnt,
                ISNULL(agg.accepted_cnt, 0) AS accepted_cnt,
                ISNULL(agg.waitlisted_cnt, 0) AS waitlisted_cnt,
                ISNULL(agg.enrolled_cnt, 0) AS enrolled_cnt,
                c.created_at,
                c.updated_at
            FROM dbo.lottery_cycles AS c
            JOIN dbo.schools AS sc ON sc.id = c.school_id
            JOIN dbo.school_years AS sy ON sy.id = c.school_year_id
            OUTER APPLY (
                SELECT
                    COUNT(*) AS total_apps,
                    SUM(CASE WHEN a.status COLLATE DATABASE_DEFAULT = N'offered' THEN 1 ELSE 0 END) AS offered_cnt,
                    SUM(CASE WHEN a.status COLLATE DATABASE_DEFAULT = N'accepted' THEN 1 ELSE 0 END) AS accepted_cnt,
                    SUM(CASE WHEN a.status COLLATE DATABASE_DEFAULT = N'waitlisted' THEN 1 ELSE 0 END) AS waitlisted_cnt,
                    SUM(CASE WHEN a.status COLLATE DATABASE_DEFAULT = N'enrolled' THEN 1 ELSE 0 END) AS enrolled_cnt
                FROM dbo.lottery_applications AS a
                WHERE a.cycle_id = c.id
            ) AS agg
            """;

    private static Optional<LotteryCycleSummary> loadCycleSummary(JdbcClient jdbc, long cycleId) {
        return jdbc.sql(CYCLE_SUMMARY_SELECT + " WHERE c.id = ?")
                .param(cycleId)
                .query((rs, n) -> mapCycleSummary(rs))
                .optional();
    }

    private static List<LotteryApplicationRow> loadApplicationsForCycle(JdbcClient jdbc, long cycleId) {
        return jdbc.sql("""
                        SELECT
                            id, cycle_id, public_lookup_code,
                            applicant_first_name, applicant_last_name, applicant_birth_date,
                            guardian_name, guardian_email, guardian_phone,
                            priority_tier, priority_verified, effective_priority_tier,
                            draw_hash_sha256, lottery_rank, status,
                            pre_enrollment_packet_id, submitted_at, updated_at
                        FROM dbo.lottery_applications
                        WHERE cycle_id = ?
                        ORDER BY
                            CASE WHEN lottery_rank IS NULL THEN 1 ELSE 0 END ASC,
                            lottery_rank ASC,
                            effective_priority_tier ASC,
                            id ASC
                        """)
                .param(cycleId)
                .query((rs, n) -> mapApplicationRow(rs))
                .list();
    }

    private static List<LotteryWaitlistOfferRow> loadOffersForCycle(JdbcClient jdbc, long cycleId) {
        return jdbc.sql("""
                        SELECT
                            o.id, o.cycle_id, o.application_id, a.public_lookup_code,
                            o.offer_sequence, o.offered_rank, o.offered_at, o.expires_at,
                            o.responded_at, o.response_status, o.promoted_from_offer_id,
                            o.actor_user_id, o.created_at
                        FROM dbo.lottery_waitlist_offers AS o
                        JOIN dbo.lottery_applications AS a ON a.id = o.application_id
                        WHERE o.cycle_id = ?
                        ORDER BY o.offer_sequence ASC, o.id ASC
                        """)
                .param(cycleId)
                .query((rs, n) -> mapOfferRow(rs))
                .list();
    }

    private static List<LotteryAuditEntry> loadAuditEntries(JdbcClient jdbc, long cycleId) {
        return jdbc.sql("""
                        SELECT
                            id, cycle_id, sequence_num, prev_entry_sha256, entry_sha256,
                            event_type, payload_json, actor_user_id, created_at
                        FROM dbo.lottery_draw_audit_log
                        WHERE cycle_id = ?
                        ORDER BY sequence_num ASC, id ASC
                        """)
                .param(cycleId)
                .query((rs, n) -> {
                    long actor = rs.getLong("actor_user_id");
                    Long actorUserId = rs.wasNull() ? null : actor;
                    return new LotteryAuditEntry(
                            rs.getLong("id"),
                            rs.getLong("cycle_id"),
                            rs.getInt("sequence_num"),
                            trimNullableChar(rs.getString("prev_entry_sha256")),
                            trimNullableChar(rs.getString("entry_sha256")),
                            rs.getString("event_type"),
                            rs.getString("payload_json"),
                            actorUserId,
                            toInstant(rs.getTimestamp("created_at")));
                })
                .list();
    }

    private static LotteryCycleSummary mapCycleSummary(ResultSet rs) throws SQLException {
        return new LotteryCycleSummary(
                rs.getLong("id"),
                rs.getLong("school_id"),
                rs.getString("school_name"),
                rs.getLong("school_year_id"),
                rs.getString("school_year_name"),
                rs.getString("cycle_code"),
                rs.getString("title"),
                rs.getString("grade_level"),
                rs.getInt("seat_capacity"),
                toInstant(rs.getTimestamp("opens_at")),
                toInstant(rs.getTimestamp("closes_at")),
                rs.getInt("offer_expiry_hours"),
                rs.getString("status"),
                trimNullableChar(rs.getString("seed_commitment_sha256")),
                trimNullableChar(rs.getString("revealed_seed_hex")),
                toInstant(rs.getTimestamp("committed_at")),
                toInstant(rs.getTimestamp("drawn_at")),
                rs.getInt("total_apps"),
                rs.getInt("offered_cnt"),
                rs.getInt("accepted_cnt"),
                rs.getInt("waitlisted_cnt"),
                rs.getInt("enrolled_cnt"),
                toInstant(rs.getTimestamp("created_at")),
                toInstant(rs.getTimestamp("updated_at")));
    }

    private static LotteryApplicationRow mapApplicationRow(ResultSet rs) throws SQLException {
        int r = rs.getInt("lottery_rank");
        Integer rank = rs.wasNull() ? null : r;
        long pkt = rs.getLong("pre_enrollment_packet_id");
        Long packetId = rs.wasNull() ? null : pkt;
        Date dob = rs.getDate("applicant_birth_date");
        return new LotteryApplicationRow(
                rs.getLong("id"),
                rs.getLong("cycle_id"),
                rs.getString("public_lookup_code"),
                rs.getString("applicant_first_name"),
                rs.getString("applicant_last_name"),
                dob != null ? dob.toLocalDate() : null,
                rs.getString("guardian_name"),
                rs.getString("guardian_email"),
                rs.getString("guardian_phone"),
                rs.getInt("priority_tier"),
                rs.getBoolean("priority_verified"),
                rs.getInt("effective_priority_tier"),
                trimNullableChar(rs.getString("draw_hash_sha256")),
                rank,
                rs.getString("status"),
                packetId,
                toInstant(rs.getTimestamp("submitted_at")),
                toInstant(rs.getTimestamp("updated_at")));
    }

    private static LotteryWaitlistOfferRow mapOfferRow(ResultSet rs) throws SQLException {
        long promotedFrom = rs.getLong("promoted_from_offer_id");
        Long promotedFromId = rs.wasNull() ? null : promotedFrom;
        long actor = rs.getLong("actor_user_id");
        Long actorUserId = rs.wasNull() ? null : actor;
        return new LotteryWaitlistOfferRow(
                rs.getLong("id"),
                rs.getLong("cycle_id"),
                rs.getLong("application_id"),
                rs.getString("public_lookup_code"),
                rs.getInt("offer_sequence"),
                rs.getInt("offered_rank"),
                toInstant(rs.getTimestamp("offered_at")),
                toInstant(rs.getTimestamp("expires_at")),
                toInstant(rs.getTimestamp("responded_at")),
                rs.getString("response_status"),
                promotedFromId,
                actorUserId,
                toInstant(rs.getTimestamp("created_at")));
    }

    private static String trimNullableChar(String raw) {
        if (raw == null) {
            return null;
        }
        String trimmed = raw.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    private static String requireText(String raw, String field, int maxLen) {
        String trimmed = trimToNull(raw, maxLen);
        if (trimmed == null) {
            throw new IllegalArgumentException(field + " is required.");
        }
        return trimmed;
    }

    private static String trimToNull(String raw, int maxLen) {
        if (raw == null) {
            return null;
        }
        String trimmed = raw.trim();
        if (trimmed.isEmpty()) {
            return null;
        }
        return trimmed.length() > maxLen ? trimmed.substring(0, maxLen) : trimmed;
    }

    private static Long tryParsePositiveLong(String value) {
        try {
            long parsed = Long.parseLong(value);
            return parsed > 0 ? parsed : null;
        } catch (NumberFormatException ignored) {
            return null;
        }
    }
}
