package org.hydrogen.domain.registrar;

import java.sql.Connection;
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
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;
import javax.sql.DataSource;
import org.hydrogen.db.audit.ActorContextConnection;
import org.hydrogen.db.lock.AppLockService;
import org.hydrogen.domain.registrar.RegistrarDataOpsModels.DuplicateCandidatePair;
import org.hydrogen.domain.registrar.RegistrarDataOpsModels.StudentMergeDashboard;
import org.hydrogen.domain.registrar.RegistrarDataOpsModels.StudentMergeLogRow;
import org.hydrogen.domain.registrar.RegistrarDataOpsModels.StudentMergePreview;
import org.hydrogen.domain.registrar.RegistrarDataOpsModels.StudentMergeResult;
import org.hydrogen.domain.roles.StudentScopeService;
import org.hydrogen.domain.roles.StudentScopeService.ScopeFilter;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import tools.jackson.databind.json.JsonMapper;

/**
 * Transactional student and guardian duplicate detection and merge engine ({@code V056}).
 *
 * <p>Serializes every merge under {@link AppLockService} ({@code registrar:merge:{minId}:{maxId}})
 * and runs all audited SQL mutations inside one {@link ActorContextConnection} transaction so
 * SQL Server's set-based {@code dbo.record_changes} triggers capture {@code sis_actor_user_id}.
 */
@Service
public class StudentMergeService {

    private static final int LOCK_TIMEOUT_SECONDS = 15;
    private static final int MAX_REASON_LENGTH = 500;
    private static final int SQL_INVALID_OBJECT_NAME = 208;
    private static final Pattern SAFE_IDENTIFIER = Pattern.compile("^[A-Za-z_][A-Za-z0-9_]*$");
    private static final JsonMapper JSON = JsonMapper.builder().build();

    /**
     * Core child tables always displayed in {@link StudentMergePreview#childCountsToMove()} and
     * {@link StudentMergeResult#movedByTable()} even when zero rows exist. All other mutable tables
     * referencing {@code dbo.students(id)} are discovered dynamically via SQL Server catalog
     * introspection ({@code sys.foreign_keys} / {@code sys.foreign_key_columns}) and repointed
     * exhaustively during every merge.
     */
    private static final List<String> CORE_CHILD_TABLES = List.of(
            "enrollments",
            "student_schedules",
            "attendance_records",
            "gradebook_scores",
            "transcript_entries",
            "student_guardians",
            "household_members",
            "emergency_contacts",
            "student_photos",
            "asset_assignments",
            "fee_student_obligations",
            "support_plans",
            "residency_change_requests",
            "student_portal_accounts");

    /**
     * Tables referencing {@code dbo.students(id)} that are intentionally excluded from generic
     * {@code UPDATE student_id} repointing because they are either self-referencing pointers,
     * historical merge ledgers, or strictly immutable/append-only compliance ledgers protected by
     * SQL Server {@code AFTER UPDATE, DELETE} immutability triggers:
     * <ul>
     *   <li>{@code students}: self-referencing {@code merged_into_student_id} pointer set directly.</li>
     *   <li>{@code student_merge_log} / {@code student_merge_events}: merge audit ledger preserving
     *       {@code (survivor_student_id, retired_student_id)} provenance.</li>
     *   <li>{@code ferpa_disclosure_logs}: immutable 34 CFR 99.32 disclosure ledger (trigger THROW 51030).</li>
     *   <li>{@code transcript_amendments}: append-only transcript audit ledger (trigger THROW 51020).</li>
     *   <li>{@code health_mar_administrations}: append-only clinical MAR ledger (trigger THROW 51020).</li>
     *   <li>{@code report_card_snapshots}: immutable published report-card snapshots (trigger THROW 51020).</li>
     *   <li>{@code fee_ledger_transactions}: append-only financial double-entry ledger (trigger THROW 51020).</li>
     *   <li>{@code asset_custody_events}: append-only equipment custody ledger (trigger THROW 51020).</li>
     *   <li>{@code sped_consent_signatures}: append-only IDEA/504 signature ledger (trigger THROW 51022).</li>
     *   <li>{@code transport_ridership_scans}: append-only bus ridership scan ledger (trigger THROW 51026).</li>
     * </ul>
     */
    public static final Set<String> IMMUTABLE_OR_LEDGER_STUDENT_TABLES = Set.of(
            "students",
            "student_merge_log",
            "student_merge_events",
            "ferpa_disclosure_logs",
            "transcript_amendments",
            "health_mar_administrations",
            "report_card_snapshots",
            "fee_ledger_transactions",
            "asset_custody_events",
            "sped_consent_signatures",
            "transport_ridership_scans");

    /** Discovered foreign key column on a {@code dbo.*} table referencing {@code dbo.students(id)}. */
    record StudentForeignKeyRef(String tableName, String columnName, boolean hasUpdatedAt) {
        String key() {
            return tableName.toLowerCase(Locale.ROOT) + "." + columnName.toLowerCase(Locale.ROOT);
        }
    }

    private final StudentScopeService studentScopeService;
    private final AppLockService appLockService;

    @Autowired
    public StudentMergeService(
            StudentScopeService studentScopeService,
            ObjectProvider<AppLockService> appLockServiceProvider) {
        this(
                studentScopeService,
                appLockServiceProvider == null
                        ? new AppLockService()
                        : Objects.requireNonNullElseGet(appLockServiceProvider.getIfAvailable(), AppLockService::new));
    }

    public StudentMergeService(StudentScopeService studentScopeService, AppLockService appLockService) {
        this.studentScopeService = Objects.requireNonNull(studentScopeService, "studentScopeService");
        this.appLockService = Objects.requireNonNullElseGet(appLockService, AppLockService::new);
    }

    public StudentMergeService() {
        this(new StudentScopeService(), new AppLockService());
    }

    /**
     * Returns {@code true} when {@code actorUserId} is an active user with an active, non-ended
     * role assignment holding {@code registrar.merge}.
     */
    public boolean canMerge(DataSource ds, long actorUserId) {
        Objects.requireNonNull(ds, "ds");
        if (actorUserId <= 0) {
            return false;
        }
        Long count = JdbcClient.create(ds)
                .sql("""
                        SELECT COUNT(*)
                        FROM dbo.user_role_assignments AS ura
                        JOIN dbo.role_permissions AS rp ON rp.role_id = ura.role_id
                        JOIN dbo.users AS u ON u.id = ura.user_id
                        WHERE ura.user_id = ?
                          AND ura.active = 1
                          AND (ura.ended_at IS NULL OR ura.ended_at > SYSUTCDATETIME())
                          AND u.status COLLATE DATABASE_DEFAULT = N'active'
                          AND rp.permission_key COLLATE DATABASE_DEFAULT = ?
                        """)
                .params(actorUserId, RegistrarDataOpsModels.PERM_MERGE)
                .query(Long.class)
                .single();
        return count != null && count > 0;
    }

    /**
     * Detects likely duplicate non-merged students within the actor's {@link StudentScopeService} scope
     * and loads recent {@code dbo.student_merge_log} history rows.
     */
    public StudentMergeDashboard loadDashboard(DataSource ds, long actorUserId) {
        Objects.requireNonNull(ds, "ds");
        if (!canMerge(ds, actorUserId)) {
            throw new RegistrarDataOpsAccessDeniedException(
                    "You do not have permission to access student and guardian merge tools.");
        }

        ScopeFilter filter = studentScopeService.viewFilter(ds, actorUserId);
        if (filter.isNone()) {
            return new StudentMergeDashboard(List.of(), List.of(), true);
        }

        JdbcClient jdbc = JdbcClient.create(ds);

        String duplicateSql = """
                WITH visible_students AS (
                    SELECT s.id, s.sis_id, s.uic, s.state_student_id,
                           s.first_name, s.last_name, s.birth_date, s.grade_level,
                           COALESCE(sc.name, N'') AS school_name
                    FROM dbo.students AS s
                    LEFT JOIN dbo.schools AS sc ON sc.id = s.school_id
                    WHERE s.status COLLATE DATABASE_DEFAULT <> N'merged'
                      AND s.merged_into_student_id IS NULL
                      AND (%s)
                )
                SELECT TOP (100)
                    a.id AS primary_id,
                    a.first_name AS primary_first,
                    a.last_name AS primary_last,
                    a.sis_id AS primary_sis_id,
                    COALESCE(a.state_student_id, a.uic) AS primary_state_id,
                    a.school_name AS primary_school,
                    a.grade_level AS primary_grade,
                    a.birth_date AS primary_dob,
                    b.id AS dup_id,
                    b.first_name AS dup_first,
                    b.last_name AS dup_last,
                    b.sis_id AS dup_sis_id,
                    COALESCE(b.state_student_id, b.uic) AS dup_state_id,
                    b.school_name AS dup_school,
                    b.grade_level AS dup_grade,
                    b.birth_date AS dup_dob
                FROM visible_students AS a
                JOIN visible_students AS b ON b.id > a.id
                WHERE (LTRIM(RTRIM(a.last_name)) = LTRIM(RTRIM(b.last_name))
                       AND LTRIM(RTRIM(a.first_name)) = LTRIM(RTRIM(b.first_name)))
                   OR (a.birth_date IS NOT NULL
                       AND b.birth_date IS NOT NULL
                       AND a.birth_date = b.birth_date
                       AND LTRIM(RTRIM(a.last_name)) = LTRIM(RTRIM(b.last_name)))
                ORDER BY
                    CASE
                        WHEN LTRIM(RTRIM(a.last_name)) = LTRIM(RTRIM(b.last_name))
                         AND LTRIM(RTRIM(a.first_name)) = LTRIM(RTRIM(b.first_name))
                         AND a.birth_date IS NOT NULL AND a.birth_date = b.birth_date THEN 0
                        WHEN LTRIM(RTRIM(a.last_name)) = LTRIM(RTRIM(b.last_name))
                         AND LTRIM(RTRIM(a.first_name)) = LTRIM(RTRIM(b.first_name)) THEN 1
                        ELSE 2
                    END,
                    a.last_name, a.first_name, a.id, b.id
                """.formatted(filter.sql());

        List<DuplicateCandidatePair> duplicates = jdbc.sql(duplicateSql)
                .params(filter.params())
                .query((rs, rowNum) -> {
                    String pFirst = trimToEmpty(rs.getString("primary_first"));
                    String pLast = trimToEmpty(rs.getString("primary_last"));
                    String dFirst = trimToEmpty(rs.getString("dup_first"));
                    String dLast = trimToEmpty(rs.getString("dup_last"));
                    LocalDate pDob = rs.getObject("primary_dob", LocalDate.class);
                    LocalDate dDob = rs.getObject("dup_dob", LocalDate.class);
                    boolean sameName = pLast.equalsIgnoreCase(dLast) && pFirst.equalsIgnoreCase(dFirst);
                    boolean sameDob = pDob != null && pDob.equals(dDob);
                    String matchReason;
                    if (sameName && sameDob) {
                        matchReason = "Exact name & date of birth match";
                    } else if (sameName) {
                        matchReason = "Exact first & last name match";
                    } else {
                        matchReason = "Matching date of birth & last name";
                    }
                    return new DuplicateCandidatePair(
                            rs.getLong("primary_id"),
                            formatFullName(pFirst, pLast),
                            trimToEmpty(rs.getString("primary_sis_id")),
                            trimToNull(rs.getString("primary_state_id")),
                            trimToEmpty(rs.getString("primary_school")),
                            trimToEmpty(rs.getString("primary_grade")),
                            rs.getLong("dup_id"),
                            formatFullName(dFirst, dLast),
                            trimToEmpty(rs.getString("dup_sis_id")),
                            trimToNull(rs.getString("dup_state_id")),
                            trimToEmpty(rs.getString("dup_school")),
                            trimToEmpty(rs.getString("dup_grade")),
                            matchReason);
                })
                .list();

        String historySql = """
                SELECT TOP (50)
                    ml.id,
                    ml.survivor_student_id,
                    s.first_name AS survivor_first,
                    s.last_name AS survivor_last,
                    ml.retired_student_id,
                    r.first_name AS retired_first,
                    r.last_name AS retired_last,
                    ml.retired_sis_id,
                    ml.summary_json,
                    u.display_name AS merged_by_name,
                    ml.merged_at
                FROM dbo.student_merge_log AS ml
                JOIN dbo.students AS s ON s.id = ml.survivor_student_id
                JOIN dbo.students AS r ON r.id = ml.retired_student_id
                JOIN dbo.users AS u ON u.id = ml.merged_by_user_id
                WHERE (%s)
                ORDER BY ml.merged_at DESC, ml.id DESC
                """.formatted(filter.sql());

        List<StudentMergeLogRow> history = jdbc.sql(historySql)
                .params(filter.params())
                .query((rs, rowNum) -> new StudentMergeLogRow(
                        rs.getLong("id"),
                        rs.getLong("survivor_student_id"),
                        formatFullName(rs.getString("survivor_first"), rs.getString("survivor_last")),
                        rs.getLong("retired_student_id"),
                        formatFullName(rs.getString("retired_first"), rs.getString("retired_last")),
                        trimToEmpty(rs.getString("retired_sis_id")),
                        trimToEmpty(rs.getString("summary_json")),
                        trimToEmpty(rs.getString("merged_by_name")),
                        readUtcInstant(rs, "merged_at")))
                .list();

        return new StudentMergeDashboard(duplicates, history, true);
    }

    /**
     * Previews merging {@code retiredStudentId} into {@code survivorStudentId}, counting child records
     * to be repointed and flagging identifier or portal conflicts.
     */
    public StudentMergePreview previewMerge(
            DataSource ds, long actorUserId, long survivorStudentId, long retiredStudentId) {
        Objects.requireNonNull(ds, "ds");
        requireMergeAccess(ds, actorUserId);
        validateDistinctPositiveIds("student", survivorStudentId, retiredStudentId);
        requireStudentsInScope(ds, actorUserId, survivorStudentId, retiredStudentId);

        JdbcClient jdbc = JdbcClient.create(ds);
        StudentSnapshot survivor = loadStudentSnapshot(jdbc, survivorStudentId);
        StudentSnapshot retired = loadStudentSnapshot(jdbc, retiredStudentId);

        Map<String, Integer> childCounts = new LinkedHashMap<>();
        for (String table : CORE_CHILD_TABLES) {
            childCounts.put(table, 0);
        }
        for (StudentForeignKeyRef ref : discoverStudentForeignKeys(jdbc)) {
            if (isImmutableOrLedgerTable(ref.tableName())) {
                continue;
            }
            int count = countChildRows(jdbc, ref.tableName(), ref.columnName(), retiredStudentId);
            if (count > 0 || childCounts.containsKey(ref.tableName())) {
                childCounts.merge(ref.tableName(), count, Integer::sum);
            }
        }

        List<String> warnings = new ArrayList<>();
        boolean canExecute = true;

        if ("merged".equalsIgnoreCase(survivor.status()) || survivor.mergedIntoStudentId() != null) {
            warnings.add("Survivor student is already marked merged and cannot receive merged records.");
            canExecute = false;
        }
        if ("merged".equalsIgnoreCase(retired.status()) || retired.mergedIntoStudentId() != null) {
            warnings.add("Duplicate student is already marked merged.");
            canExecute = false;
        }

        String survivorStateId = effectiveStateId(survivor);
        String retiredStateId = effectiveStateId(retired);
        if (survivorStateId != null && retiredStateId != null && !survivorStateId.equalsIgnoreCase(retiredStateId)) {
            warnings.add("Both students have different state IDs / UICs (" + survivorStateId + " vs. "
                    + retiredStateId + "); survivor state ID will be retained and a CEPI UIC resolution queue entry will be created.");
        }
        if (survivor.birthDate() != null && retired.birthDate() != null
                && !survivor.birthDate().equals(retired.birthDate())) {
            warnings.add("Birth dates differ (" + survivor.birthDate() + " vs. " + retired.birthDate() + ").");
        }
        if (hasActivePortalAccount(jdbc, survivorStudentId) && hasActivePortalAccount(jdbc, retiredStudentId)) {
            warnings.add("Both students have active student portal accounts; the duplicate's portal account will be disabled.");
        }

        return new StudentMergePreview(
                survivor.id(),
                formatFullName(survivor.firstName(), survivor.lastName()),
                survivor.sisId(),
                survivorStateId,
                survivor.schoolName(),
                trimToEmpty(survivor.gradeLevel()),
                retired.id(),
                formatFullName(retired.firstName(), retired.lastName()),
                retired.sisId(),
                retiredStateId,
                retired.schoolName(),
                trimToEmpty(retired.gradeLevel()),
                childCounts,
                warnings,
                canExecute);
    }

    /**
     * Transactionally merges {@code retiredStudentId} into {@code survivorStudentId} under an
     * exclusive SQL Server application lock ({@code registrar:merge:{minId}:{maxId}}).
     */
    public StudentMergeResult executeMerge(
            DataSource ds, long actorUserId, long survivorStudentId, long retiredStudentId, String reason) {
        Objects.requireNonNull(ds, "ds");
        requireMergeAccess(ds, actorUserId);
        validateDistinctPositiveIds("student", survivorStudentId, retiredStudentId);
        requireStudentsInScope(ds, actorUserId, survivorStudentId, retiredStudentId);

        long lo = Math.min(survivorStudentId, retiredStudentId);
        long hi = Math.max(survivorStudentId, retiredStudentId);
        String lockKey = "registrar:merge:" + lo + ":" + hi;
        String cleanReason = truncate(trimToNull(reason), MAX_REASON_LENGTH);

        return appLockService.withTransactionLock(ds, lockKey, LOCK_TIMEOUT_SECONDS, lockedJdbc -> {
            try {
                return new ActorContextConnection(ds).callAs(actorUserId, conn ->
                        executeMergeInTransaction(conn, actorUserId, survivorStudentId, retiredStudentId, cleanReason));
            } catch (SQLException ex) {
                throw new IllegalStateException(
                        "Failed to merge student " + retiredStudentId + " into " + survivorStudentId, ex);
            }
        });
    }

    /**
     * Transactionally merges {@code retiredGuardianId} into {@code survivorGuardianId} under
     * {@link AppLockService}, repointing open {@code dbo.student_guardians} links (ending duplicate
     * open links when the survivor is already linked), {@code dbo.household_members} (skipping
     * duplicates), {@code dbo.guardian_invitations}, and {@code dbo.student_ferpa_waivers}.
     *
     * @return total child rows repointed to the survivor guardian
     */
    public int mergeGuardians(
            DataSource ds, long actorUserId, long survivorGuardianId, long retiredGuardianId) {
        Objects.requireNonNull(ds, "ds");
        requireMergeAccess(ds, actorUserId);
        validateDistinctPositiveIds("guardian", survivorGuardianId, retiredGuardianId);

        JdbcClient jdbc = JdbcClient.create(ds);
        if (!guardianExists(jdbc, survivorGuardianId)) {
            throw new IllegalArgumentException("Survivor guardian not found: " + survivorGuardianId);
        }
        if (!guardianExists(jdbc, retiredGuardianId)) {
            throw new IllegalArgumentException("Retired guardian not found: " + retiredGuardianId);
        }

        if (guardianHasAnyStudentLink(jdbc, survivorGuardianId)
                && !studentScopeService.canViewGuardian(ds, actorUserId, survivorGuardianId)) {
            throw new RegistrarDataOpsAccessDeniedException(
                    "Survivor guardian " + survivorGuardianId + " is outside your student scope.");
        }
        if (guardianHasAnyStudentLink(jdbc, retiredGuardianId)
                && !studentScopeService.canViewGuardian(ds, actorUserId, retiredGuardianId)) {
            throw new RegistrarDataOpsAccessDeniedException(
                    "Retired guardian " + retiredGuardianId + " is outside your student scope.");
        }

        long lo = Math.min(survivorGuardianId, retiredGuardianId);
        long hi = Math.max(survivorGuardianId, retiredGuardianId);
        String lockKey = "registrar:guardian-merge:" + lo + ":" + hi;

        return appLockService.withTransactionLock(ds, lockKey, LOCK_TIMEOUT_SECONDS, lockedJdbc -> {
            try {
                return new ActorContextConnection(ds).callAs(actorUserId, conn ->
                        executeGuardianMergeInTransaction(conn, survivorGuardianId, retiredGuardianId));
            } catch (SQLException ex) {
                throw new IllegalStateException(
                        "Failed to merge guardian " + retiredGuardianId + " into " + survivorGuardianId, ex);
            }
        });
    }

    // ---- Transactional Student Merge Implementation ------------------------------------------------------

    private StudentMergeResult executeMergeInTransaction(
            Connection conn,
            long actorUserId,
            long survivorStudentId,
            long retiredStudentId,
            String reason) throws SQLException {
        StudentSnapshot survivor = loadStudentSnapshot(conn, survivorStudentId);
        StudentSnapshot retired = loadStudentSnapshot(conn, retiredStudentId);

        if ("merged".equalsIgnoreCase(survivor.status()) || survivor.mergedIntoStudentId() != null) {
            throw new IllegalStateException("Survivor student " + survivorStudentId + " is already merged.");
        }
        if ("merged".equalsIgnoreCase(retired.status()) || retired.mergedIntoStudentId() != null) {
            throw new IllegalStateException("Retired student " + retiredStudentId + " is already merged.");
        }

        Map<String, Integer> movedByTable = new LinkedHashMap<>();
        for (String core : CORE_CHILD_TABLES) {
            movedByTable.put(core, 0);
        }

        List<StudentForeignKeyRef> allRefs = discoverStudentForeignKeys(conn);
        Map<String, StudentForeignKeyRef> refsByKey = new LinkedHashMap<>();
        for (StudentForeignKeyRef ref : allRefs) {
            refsByKey.put(ref.key(), ref);
        }

        Set<String> handledKeys = new LinkedHashSet<>();

        // 1. Domain-specialized handlers for tables with multi-table dependencies or semantic merge rules.
        if (refsByKey.containsKey("enrollments.student_id")) {
            recordMoved(movedByTable, "enrollments", mergeEnrollments(conn, survivorStudentId, retiredStudentId));
            handledKeys.add("enrollments.student_id");
        }
        if (refsByKey.containsKey("student_schedules.student_id")) {
            recordMoved(movedByTable, "student_schedules", mergeStudentSchedules(conn, survivorStudentId, retiredStudentId));
            handledKeys.add("student_schedules.student_id");
        }
        if (refsByKey.containsKey("student_guardians.student_id")) {
            recordMoved(movedByTable, "student_guardians", mergeStudentGuardians(conn, survivorStudentId, retiredStudentId));
            handledKeys.add("student_guardians.student_id");
        }
        if (refsByKey.containsKey("household_members.student_id")) {
            recordMoved(movedByTable, "household_members", mergeHouseholdMembersForStudent(conn, survivorStudentId, retiredStudentId));
            handledKeys.add("household_members.student_id");
        }
        if (refsByKey.containsKey("student_photos.student_id")) {
            recordMoved(movedByTable, "student_photos", mergeStudentPhotos(conn, survivorStudentId, retiredStudentId));
            handledKeys.add("student_photos.student_id");
        }
        if (refsByKey.containsKey("student_directory_opt_outs.student_id")) {
            recordMoved(movedByTable, "student_directory_opt_outs",
                    mergeStudentDirectoryOptOuts(conn, survivorStudentId, retiredStudentId));
            handledKeys.add("student_directory_opt_outs.student_id");
        }
        if (refsByKey.containsKey("student_missing_child_flags.student_id")) {
            recordMoved(movedByTable, "student_missing_child_flags",
                    mergeStudentMissingChildFlags(conn, survivorStudentId, retiredStudentId));
            handledKeys.add("student_missing_child_flags.student_id");
        }
        if (refsByKey.containsKey("student_identity_verifications.student_id")) {
            recordMoved(movedByTable, "student_identity_verifications",
                    mergeStudentIdentityVerifications(conn, survivorStudentId, retiredStudentId));
            handledKeys.add("student_identity_verifications.student_id");
        }
        if (refsByKey.containsKey("student_edps.student_id")) {
            recordMoved(movedByTable, "student_edps", mergeStudentEdps(conn, survivorStudentId, retiredStudentId));
            handledKeys.add("student_edps.student_id");
        }
        if (refsByKey.containsKey("fee_student_obligations.student_id")
                || refsByKey.containsKey("fee_student_accounts.student_id")) {
            mergeFeeAccountsAndObligations(conn, movedByTable, survivorStudentId, retiredStudentId);
            handledKeys.add("fee_student_obligations.student_id");
            handledKeys.add("fee_student_accounts.student_id");
        }
        if (refsByKey.containsKey("cafeteria_accounts.student_id")) {
            recordMoved(movedByTable, "cafeteria_accounts", mergeCafeteriaAccounts(conn, survivorStudentId, retiredStudentId));
            handledKeys.add("cafeteria_accounts.student_id");
        }
        if (refsByKey.containsKey("student_portal_accounts.student_id")) {
            recordMoved(movedByTable, "student_portal_accounts",
                    mergeStudentPortalAccounts(conn, actorUserId, survivorStudentId, retiredStudentId));
            handledKeys.add("student_portal_accounts.student_id");
        }
        if (refsByKey.containsKey("pre_enrollment_packets.promoted_student_id")) {
            recordMoved(movedByTable, "pre_enrollment_packets",
                    mergePreEnrollmentPackets(conn, survivorStudentId, retiredStudentId));
            handledKeys.add("pre_enrollment_packets.promoted_student_id");
        }
        if (refsByKey.containsKey("sped_medicaid_claim_lines.student_id")) {
            recordMoved(movedByTable, "sped_medicaid_claim_lines",
                    mergeSpedMedicaidClaimLines(conn, survivorStudentId, retiredStudentId));
            handledKeys.add("sped_medicaid_claim_lines.student_id");
        }

        // 2. Exhaustive schema-introspected repointing for EVERY remaining mutable FK referencing dbo.students(id).
        for (StudentForeignKeyRef ref : allRefs) {
            if (isImmutableOrLedgerTable(ref.tableName()) || handledKeys.contains(ref.key())) {
                continue;
            }
            int moved = repointGenericForeignKey(conn, ref, survivorStudentId, retiredStudentId);
            recordMoved(movedByTable, ref.tableName(), moved);
            handledKeys.add(ref.key());
        }

        // 3. Dual-UIC synchronization & automatic CEPI UIC resolution queue enrollment on distinct UIC collision.
        String effectiveSurvivorUic = effectiveStateId(survivor);
        String effectiveRetiredUic = effectiveStateId(retired);
        boolean dualUicCollision = effectiveSurvivorUic != null
                && effectiveRetiredUic != null
                && !effectiveSurvivorUic.equalsIgnoreCase(effectiveRetiredUic);
        String targetSurvivorUic = effectiveSurvivorUic != null ? effectiveSurvivorUic : effectiveRetiredUic;
        boolean clearRetiredIdentifiers = effectiveRetiredUic != null
                && (effectiveSurvivorUic == null || effectiveSurvivorUic.equalsIgnoreCase(effectiveRetiredUic));
        boolean copiedUicFromRetired = effectiveSurvivorUic == null && effectiveRetiredUic != null;

        try (PreparedStatement retire = conn.prepareStatement("""
                UPDATE dbo.students
                SET status = N'merged',
                    merged_into_student_id = ?,
                    uic = CASE WHEN ? = 1 THEN NULL ELSE uic END,
                    state_student_id = CASE WHEN ? = 1 THEN NULL ELSE state_student_id END,
                    updated_at = SYSUTCDATETIME()
                WHERE id = ?
                """)) {
            retire.setLong(1, survivorStudentId);
            retire.setInt(2, clearRetiredIdentifiers ? 1 : 0);
            retire.setInt(3, clearRetiredIdentifiers ? 1 : 0);
            retire.setLong(4, retiredStudentId);
            retire.executeUpdate();
        }

        try (PreparedStatement backfill = conn.prepareStatement("""
                UPDATE dbo.students
                SET uic = COALESCE(?, uic),
                    state_student_id = COALESCE(?, state_student_id),
                    middle_name = COALESCE(middle_name, ?),
                    preferred_first_name = COALESCE(preferred_first_name, ?),
                    birth_date = COALESCE(birth_date, ?),
                    gender = COALESCE(gender, ?),
                    grade_level = COALESCE(grade_level, ?),
                    graduation_cohort_year = COALESCE(graduation_cohort_year, ?),
                    updated_at = SYSUTCDATETIME()
                WHERE id = ?
                """)) {
            setNullableString(backfill, 1, targetSurvivorUic);
            setNullableString(backfill, 2, targetSurvivorUic);
            setNullableString(backfill, 3, trimToNull(retired.middleName()));
            setNullableString(backfill, 4, trimToNull(retired.preferredFirstName()));
            if (retired.birthDate() != null) {
                backfill.setDate(5, Date.valueOf(retired.birthDate()));
            } else {
                backfill.setNull(5, Types.DATE);
            }
            setNullableString(backfill, 6, trimToNull(retired.gender()));
            setNullableString(backfill, 7, trimToNull(retired.gradeLevel()));
            if (retired.graduationCohortYear() != null) {
                backfill.setShort(8, retired.graduationCohortYear().shortValue());
            } else {
                backfill.setNull(8, Types.SMALLINT);
            }
            backfill.setLong(9, survivorStudentId);
            backfill.executeUpdate();
        }

        Long cepiUicQueueId = null;
        if (dualUicCollision) {
            cepiUicQueueId = enqueueDualUicCollision(
                    conn, survivorStudentId, retiredStudentId, effectiveSurvivorUic, effectiveRetiredUic);
        }

        int totalMoved = 0;
        for (int count : movedByTable.values()) {
            totalMoved += count;
        }

        Map<String, Object> summaryPayload = new LinkedHashMap<>();
        summaryPayload.put("survivorStudentId", survivorStudentId);
        summaryPayload.put("retiredStudentId", retiredStudentId);
        summaryPayload.put("retiredSisId", retired.sisId());
        summaryPayload.put("totalRowsMoved", totalMoved);
        summaryPayload.put("movedByTable", movedByTable);
        summaryPayload.put("copiedUic", copiedUicFromRetired);
        summaryPayload.put("copiedStateStudentId", copiedUicFromRetired);
        summaryPayload.put("dualUicCollision", dualUicCollision);
        if (cepiUicQueueId != null) {
            summaryPayload.put("cepiUicResolutionQueueId", cepiUicQueueId);
            summaryPayload.put("survivorUic", effectiveSurvivorUic);
            summaryPayload.put("retiredUic", effectiveRetiredUic);
        }
        if (reason != null) {
            summaryPayload.put("reason", reason);
        }
        String summaryJson = JSON.writeValueAsString(summaryPayload);

        long mergeLogId;
        try (PreparedStatement insertLog = conn.prepareStatement("""
                INSERT INTO dbo.student_merge_log
                    (survivor_student_id, retired_student_id, retired_sis_id, reason, summary_json, merged_by_user_id)
                VALUES (?, ?, ?, ?, ?, ?)
                """, Statement.RETURN_GENERATED_KEYS)) {
            insertLog.setLong(1, survivorStudentId);
            insertLog.setLong(2, retiredStudentId);
            insertLog.setString(3, retired.sisId());
            setNullableString(insertLog, 4, reason);
            insertLog.setString(5, summaryJson);
            insertLog.setLong(6, actorUserId);
            insertLog.executeUpdate();
            try (ResultSet keys = insertLog.getGeneratedKeys()) {
                if (!keys.next()) {
                    throw new SQLException("Failed to read generated id from dbo.student_merge_log");
                }
                mergeLogId = keys.getLong(1);
            }
        }

        return new StudentMergeResult(mergeLogId, survivorStudentId, retiredStudentId, totalMoved, movedByTable);
    }

    private int mergeEnrollments(Connection conn, long survivorId, long retiredId) throws SQLException {
        // Close retired open enrollments that collide with an open survivor enrollment in the same school year
        // so ux_enrollments_one_open_primary and trg_enrollments_fte_guard are never violated.
        try (PreparedStatement closeColliding = conn.prepareStatement("""
                UPDATE r
                SET r.is_primary = 0,
                    r.end_date = CASE
                        WHEN r.start_date > CAST(SYSUTCDATETIME() AS DATE) THEN r.start_date
                        ELSE CAST(SYSUTCDATETIME() AS DATE)
                    END,
                    r.status = N'withdrawn',
                    r.updated_at = SYSUTCDATETIME()
                FROM dbo.enrollments AS r
                WHERE r.student_id = ?
                  AND r.end_date IS NULL
                  AND EXISTS (
                      SELECT 1
                      FROM dbo.enrollments AS s
                      WHERE s.student_id = ?
                        AND s.end_date IS NULL
                        AND ((s.school_year_id IS NULL AND r.school_year_id IS NULL)
                             OR s.school_year_id = r.school_year_id)
                  )
                """)) {
            closeColliding.setLong(1, retiredId);
            closeColliding.setLong(2, survivorId);
            closeColliding.executeUpdate();
        }

        try (PreparedStatement move = conn.prepareStatement("""
                UPDATE dbo.enrollments
                SET student_id = ?, updated_at = SYSUTCDATETIME()
                WHERE student_id = ?
                """)) {
            move.setLong(1, survivorId);
            move.setLong(2, retiredId);
            return move.executeUpdate();
        }
    }

    private int mergeStudentSchedules(Connection conn, long survivorId, long retiredId) throws SQLException {
        // Drop active duplicate section seats on retired before repointing so ux_student_schedules_active holds.
        try (PreparedStatement dropColliding = conn.prepareStatement("""
                UPDATE r
                SET r.status = N'dropped',
                    r.end_date = COALESCE(
                        r.end_date,
                        CASE
                            WHEN r.start_date > CAST(SYSUTCDATETIME() AS DATE) THEN r.start_date
                            ELSE CAST(SYSUTCDATETIME() AS DATE)
                        END),
                    r.updated_at = SYSUTCDATETIME()
                FROM dbo.student_schedules AS r
                WHERE r.student_id = ?
                  AND r.status COLLATE DATABASE_DEFAULT = N'active'
                  AND EXISTS (
                      SELECT 1
                      FROM dbo.student_schedules AS s
                      WHERE s.student_id = ?
                        AND s.section_id = r.section_id
                        AND s.status COLLATE DATABASE_DEFAULT = N'active'
                  )
                """)) {
            dropColliding.setLong(1, retiredId);
            dropColliding.setLong(2, survivorId);
            dropColliding.executeUpdate();
        }

        try (PreparedStatement move = conn.prepareStatement("""
                UPDATE dbo.student_schedules
                SET student_id = ?, updated_at = SYSUTCDATETIME()
                WHERE student_id = ?
                """)) {
            move.setLong(1, survivorId);
            move.setLong(2, retiredId);
            return move.executeUpdate();
        }
    }

    private int mergeStudentGuardians(Connection conn, long survivorId, long retiredId) throws SQLException {
        // Remove duplicate open guardian links on retired where survivor already holds an open link to the same guardian
        // (trg_student_guardians_record_changes audits every DELETE into dbo.record_changes).
        try (PreparedStatement deleteDup = conn.prepareStatement("""
                DELETE sg
                FROM dbo.student_guardians AS sg
                WHERE sg.student_id = ?
                  AND sg.ended_at IS NULL
                  AND EXISTS (
                      SELECT 1
                      FROM dbo.student_guardians AS s
                      WHERE s.student_id = ?
                        AND s.guardian_id = sg.guardian_id
                        AND s.ended_at IS NULL
                  )
                """)) {
            deleteDup.setLong(1, retiredId);
            deleteDup.setLong(2, survivorId);
            deleteDup.executeUpdate();
        }

        // Move all remaining open and historical links to survivor (zero orphaned rows on retired).
        try (PreparedStatement move = conn.prepareStatement("""
                UPDATE dbo.student_guardians
                SET student_id = ?, updated_at = SYSUTCDATETIME()
                WHERE student_id = ?
                """)) {
            move.setLong(1, survivorId);
            move.setLong(2, retiredId);
            return move.executeUpdate();
        }
    }

    private int mergeHouseholdMembersForStudent(Connection conn, long survivorId, long retiredId) throws SQLException {
        // Delete colliding household memberships where survivor is already linked to the same household.
        try (PreparedStatement deleteDup = conn.prepareStatement("""
                DELETE hm
                FROM dbo.household_members AS hm
                WHERE hm.student_id = ?
                  AND EXISTS (
                      SELECT 1
                      FROM dbo.household_members AS s
                      WHERE s.student_id = ?
                        AND s.household_id = hm.household_id
                  )
                """)) {
            deleteDup.setLong(1, retiredId);
            deleteDup.setLong(2, survivorId);
            deleteDup.executeUpdate();
        }

        try (PreparedStatement move = conn.prepareStatement("""
                UPDATE dbo.household_members
                SET student_id = ?
                WHERE student_id = ?
                """)) {
            move.setLong(1, survivorId);
            move.setLong(2, retiredId);
            return move.executeUpdate();
        }
    }

    private int mergeStudentPhotos(Connection conn, long survivorId, long retiredId) throws SQLException {
        boolean survivorHasCurrent;
        try (PreparedStatement check = conn.prepareStatement(
                "SELECT COUNT(*) FROM dbo.student_photos WHERE student_id = ? AND is_current = 1")) {
            check.setLong(1, survivorId);
            try (ResultSet rs = check.executeQuery()) {
                survivorHasCurrent = rs.next() && rs.getInt(1) > 0;
            }
        }

        if (survivorHasCurrent) {
            try (PreparedStatement deactivate = conn.prepareStatement(
                    "UPDATE dbo.student_photos SET is_current = 0 WHERE student_id = ? AND is_current = 1")) {
                deactivate.setLong(1, retiredId);
                deactivate.executeUpdate();
            }
        }

        try (PreparedStatement move = conn.prepareStatement(
                "UPDATE dbo.student_photos SET student_id = ? WHERE student_id = ?")) {
            move.setLong(1, survivorId);
            move.setLong(2, retiredId);
            return move.executeUpdate();
        }
    }

    private int mergeStudentDirectoryOptOuts(Connection conn, long survivorId, long retiredId) throws SQLException {
        // Keep the union of opt-outs: if retired opted out on a use_key that survivor already has, set opted_out = 1.
        try (PreparedStatement unionOptOut = conn.prepareStatement("""
                UPDATE s
                SET s.opted_out = 1
                FROM dbo.student_directory_opt_outs AS s
                JOIN dbo.student_directory_opt_outs AS r
                  ON r.student_id = ?
                 AND r.use_key COLLATE DATABASE_DEFAULT = s.use_key COLLATE DATABASE_DEFAULT
                WHERE s.student_id = ?
                  AND r.opted_out = 1
                  AND s.opted_out = 0
                """)) {
            unionOptOut.setLong(1, retiredId);
            unionOptOut.setLong(2, survivorId);
            unionOptOut.executeUpdate();
        }

        // Remove colliding use_key rows on retired, then repoint all remaining opt-outs to survivor.
        try (PreparedStatement deleteDup = conn.prepareStatement("""
                DELETE r
                FROM dbo.student_directory_opt_outs AS r
                WHERE r.student_id = ?
                  AND EXISTS (
                      SELECT 1
                      FROM dbo.student_directory_opt_outs AS s
                      WHERE s.student_id = ?
                        AND s.use_key COLLATE DATABASE_DEFAULT = r.use_key COLLATE DATABASE_DEFAULT
                  )
                """)) {
            deleteDup.setLong(1, retiredId);
            deleteDup.setLong(2, survivorId);
            deleteDup.executeUpdate();
        }

        try (PreparedStatement move = conn.prepareStatement(
                "UPDATE dbo.student_directory_opt_outs SET student_id = ? WHERE student_id = ?")) {
            move.setLong(1, survivorId);
            move.setLong(2, retiredId);
            return move.executeUpdate();
        }
    }

    private int mergeStudentMissingChildFlags(Connection conn, long survivorId, long retiredId) throws SQLException {
        // Preserve survivor's active hold if both have active holds; otherwise survivor inherits retired's active hold.
        boolean survivorHasActive;
        try (PreparedStatement check = conn.prepareStatement("""
                SELECT COUNT(*)
                FROM dbo.student_missing_child_flags
                WHERE student_id = ?
                  AND status COLLATE DATABASE_DEFAULT = N'active'
                """)) {
            check.setLong(1, survivorId);
            try (ResultSet rs = check.executeQuery()) {
                survivorHasActive = rs.next() && rs.getInt(1) > 0;
            }
        }

        if (survivorHasActive) {
            try (PreparedStatement closeRetiredActive = conn.prepareStatement("""
                    UPDATE dbo.student_missing_child_flags
                    SET status = N'removed',
                        removed_on = COALESCE(removed_on, CAST(SYSUTCDATETIME() AS DATE)),
                        updated_at = SYSUTCDATETIME()
                    WHERE student_id = ?
                      AND status COLLATE DATABASE_DEFAULT = N'active'
                    """)) {
                closeRetiredActive.setLong(1, retiredId);
                closeRetiredActive.executeUpdate();
            }
        }

        try (PreparedStatement move = conn.prepareStatement("""
                UPDATE dbo.student_missing_child_flags
                SET student_id = ?, updated_at = SYSUTCDATETIME()
                WHERE student_id = ?
                """)) {
            move.setLong(1, survivorId);
            move.setLong(2, retiredId);
            return move.executeUpdate();
        }
    }

    private int mergeStudentIdentityVerifications(Connection conn, long survivorId, long retiredId) throws SQLException {
        String retiredProof = null;
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT proof_kind FROM dbo.student_identity_verifications WHERE student_id = ?")) {
            ps.setLong(1, retiredId);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    retiredProof = rs.getString("proof_kind");
                }
            }
        }
        if (retiredProof == null) {
            return 0;
        }

        String survivorProof = null;
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT proof_kind FROM dbo.student_identity_verifications WHERE student_id = ?")) {
            ps.setLong(1, survivorId);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    survivorProof = rs.getString("proof_kind");
                }
            }
        }

        if (survivorProof != null) {
            boolean survivorPending = "pending".equalsIgnoreCase(survivorProof);
            boolean retiredVerified = !"pending".equalsIgnoreCase(retiredProof);
            if (survivorPending && retiredVerified) {
                // Retired holds verified proof while survivor is still pending -> promote retired's verified row.
                try (PreparedStatement delSurv = conn.prepareStatement(
                        "DELETE FROM dbo.student_identity_verifications WHERE student_id = ?")) {
                    delSurv.setLong(1, survivorId);
                    delSurv.executeUpdate();
                }
            } else {
                // Keep survivor's row and delete retired's duplicate row.
                try (PreparedStatement delRet = conn.prepareStatement(
                        "DELETE FROM dbo.student_identity_verifications WHERE student_id = ?")) {
                    delRet.setLong(1, retiredId);
                    delRet.executeUpdate();
                }
                return 0;
            }
        }

        try (PreparedStatement move = conn.prepareStatement("""
                UPDATE dbo.student_identity_verifications
                SET student_id = ?, updated_at = SYSUTCDATETIME()
                WHERE student_id = ?
                """)) {
            move.setLong(1, survivorId);
            move.setLong(2, retiredId);
            return move.executeUpdate();
        }
    }

    private int mergeStudentEdps(Connection conn, long survivorId, long retiredId) throws SQLException {
        // Repoint child planned courses & transition plans before deleting any colliding same-year EDP.
        try (PreparedStatement repointCourses = conn.prepareStatement("""
                UPDATE pc
                SET pc.edp_id = s.id
                FROM dbo.student_edp_planned_courses AS pc
                JOIN dbo.student_edps AS r ON r.id = pc.edp_id AND r.student_id = ?
                JOIN dbo.student_edps AS s ON s.student_id = ? AND s.school_year_id = r.school_year_id
                """)) {
            repointCourses.setLong(1, retiredId);
            repointCourses.setLong(2, survivorId);
            repointCourses.executeUpdate();
        }
        try (PreparedStatement repointTransitions = conn.prepareStatement("""
                UPDATE tp
                SET tp.linked_edp_id = s.id
                FROM dbo.plan_transition_plans AS tp
                JOIN dbo.student_edps AS r ON r.id = tp.linked_edp_id AND r.student_id = ?
                JOIN dbo.student_edps AS s ON s.student_id = ? AND s.school_year_id = r.school_year_id
                """)) {
            repointTransitions.setLong(1, retiredId);
            repointTransitions.setLong(2, survivorId);
            repointTransitions.executeUpdate();
        }
        try (PreparedStatement deleteDup = conn.prepareStatement("""
                DELETE r
                FROM dbo.student_edps AS r
                WHERE r.student_id = ?
                  AND EXISTS (
                      SELECT 1
                      FROM dbo.student_edps AS s
                      WHERE s.student_id = ?
                        AND s.school_year_id = r.school_year_id
                  )
                """)) {
            deleteDup.setLong(1, retiredId);
            deleteDup.setLong(2, survivorId);
            deleteDup.executeUpdate();
        }
        try (PreparedStatement move = conn.prepareStatement("""
                UPDATE dbo.student_edps
                SET student_id = ?, updated_at = SYSUTCDATETIME()
                WHERE student_id = ?
                """)) {
            move.setLong(1, survivorId);
            move.setLong(2, retiredId);
            return move.executeUpdate();
        }
    }

    private void mergeFeeAccountsAndObligations(
            Connection conn, Map<String, Integer> movedByTable, long survivorId, long retiredId) throws SQLException {
        Long survivorAcctId = findFeeStudentAccountId(conn, survivorId);
        Long retiredAcctId = findFeeStudentAccountId(conn, retiredId);

        int retiredObligations;
        try (PreparedStatement count = conn.prepareStatement(
                "SELECT COUNT(*) FROM dbo.fee_student_obligations WHERE student_id = ?")) {
            count.setLong(1, retiredId);
            try (ResultSet rs = count.executeQuery()) {
                retiredObligations = rs.next() ? rs.getInt(1) : 0;
            }
        }

        if (retiredAcctId == null && retiredObligations == 0) {
            return;
        }

        if (survivorAcctId == null && retiredAcctId != null) {
            // Survivor has no fee account yet -> transfer retired's fee account directly to survivor.
            try (PreparedStatement moveAcct = conn.prepareStatement("""
                    UPDATE dbo.fee_student_accounts
                    SET student_id = ?, updated_at = SYSUTCDATETIME()
                    WHERE id = ?
                    """)) {
                moveAcct.setLong(1, survivorId);
                moveAcct.setLong(2, retiredAcctId);
                recordMoved(movedByTable, "fee_student_accounts", moveAcct.executeUpdate());
            }
            if (retiredObligations > 0) {
                try (PreparedStatement moveOb = conn.prepareStatement("""
                        UPDATE dbo.fee_student_obligations
                        SET student_id = ?, account_id = ?, updated_at = SYSUTCDATETIME()
                        WHERE student_id = ?
                        """)) {
                    moveOb.setLong(1, survivorId);
                    moveOb.setLong(2, retiredAcctId);
                    moveOb.setLong(3, retiredId);
                    recordMoved(movedByTable, "fee_student_obligations", moveOb.executeUpdate());
                }
            }
            recalculateFeeAccountBalance(conn, survivorId);
            return;
        }

        long targetAcctId = survivorAcctId != null ? survivorAcctId : ensureFeeStudentAccount(conn, survivorId);
        if (retiredObligations > 0) {
            try (PreparedStatement moveOb = conn.prepareStatement("""
                    UPDATE dbo.fee_student_obligations
                    SET student_id = ?, account_id = ?, updated_at = SYSUTCDATETIME()
                    WHERE student_id = ?
                    """)) {
                moveOb.setLong(1, survivorId);
                moveOb.setLong(2, targetAcctId);
                moveOb.setLong(3, retiredId);
                recordMoved(movedByTable, "fee_student_obligations", moveOb.executeUpdate());
            }
        }

        recalculateFeeAccountBalance(conn, survivorId);
        recalculateFeeAccountBalance(conn, retiredId);

        if (retiredAcctId != null) {
            int ledgerRefs;
            try (PreparedStatement checkLedger = conn.prepareStatement(
                    "SELECT COUNT(*) FROM dbo.fee_ledger_transactions WHERE account_id = ?")) {
                checkLedger.setLong(1, retiredAcctId);
                try (ResultSet rs = checkLedger.executeQuery()) {
                    ledgerRefs = rs.next() ? rs.getInt(1) : 0;
                }
            }
            if (ledgerRefs == 0) {
                try (PreparedStatement delAcct = conn.prepareStatement(
                        "DELETE FROM dbo.fee_student_accounts WHERE id = ?")) {
                    delAcct.setLong(1, retiredAcctId);
                    delAcct.executeUpdate();
                }
            }
        }
    }

    private Long findFeeStudentAccountId(Connection conn, long studentId) throws SQLException {
        try (PreparedStatement find = conn.prepareStatement(
                "SELECT id FROM dbo.fee_student_accounts WHERE student_id = ?")) {
            find.setLong(1, studentId);
            try (ResultSet rs = find.executeQuery()) {
                return rs.next() ? rs.getLong(1) : null;
            }
        }
    }

    private int mergeCafeteriaAccounts(Connection conn, long survivorId, long retiredId) throws SQLException {
        Long retiredAcctId = findCafeteriaAccountId(conn, retiredId);
        if (retiredAcctId == null) {
            return 0;
        }
        Long survivorAcctId = findCafeteriaAccountId(conn, survivorId);
        if (survivorAcctId == null) {
            try (PreparedStatement move = conn.prepareStatement("""
                    UPDATE dbo.cafeteria_accounts
                    SET student_id = ?, updated_at = SYSUTCDATETIME()
                    WHERE id = ?
                    """)) {
                move.setLong(1, survivorId);
                move.setLong(2, retiredAcctId);
                return move.executeUpdate();
            }
        }

        // Both students have cafeteria accounts: repoint mutable POS sales & sync conflicts to survivor's account.
        try (PreparedStatement moveSales = conn.prepareStatement(
                "UPDATE dbo.cafeteria_pos_sales SET account_id = ? WHERE account_id = ?")) {
            moveSales.setLong(1, survivorAcctId);
            moveSales.setLong(2, retiredAcctId);
            moveSales.executeUpdate();
        }
        try (PreparedStatement moveConf = conn.prepareStatement(
                "UPDATE dbo.cafeteria_sync_conflicts SET account_id = ? WHERE account_id = ?")) {
            moveConf.setLong(1, survivorAcctId);
            moveConf.setLong(2, retiredAcctId);
            moveConf.executeUpdate();
        }

        int immutableLedgerRefs;
        try (PreparedStatement checkLedger = conn.prepareStatement(
                "SELECT COUNT(*) FROM dbo.cafeteria_ledger_transactions WHERE account_id = ?")) {
            checkLedger.setLong(1, retiredAcctId);
            try (ResultSet rs = checkLedger.executeQuery()) {
                immutableLedgerRefs = rs.next() ? rs.getInt(1) : 0;
            }
        }

        if (immutableLedgerRefs == 0) {
            try (PreparedStatement delAcct = conn.prepareStatement(
                    "DELETE FROM dbo.cafeteria_accounts WHERE id = ?")) {
                delAcct.setLong(1, retiredAcctId);
                delAcct.executeUpdate();
            }
        } else {
            try (PreparedStatement closeAcct = conn.prepareStatement("""
                    UPDATE dbo.cafeteria_accounts
                    SET status = N'closed', updated_at = SYSUTCDATETIME()
                    WHERE id = ?
                    """)) {
                closeAcct.setLong(1, retiredAcctId);
                closeAcct.executeUpdate();
            }
        }
        return 0;
    }

    private Long findCafeteriaAccountId(Connection conn, long studentId) throws SQLException {
        try (PreparedStatement find = conn.prepareStatement(
                "SELECT id FROM dbo.cafeteria_accounts WHERE student_id = ?")) {
            find.setLong(1, studentId);
            try (ResultSet rs = find.executeQuery()) {
                return rs.next() ? rs.getLong(1) : null;
            }
        }
    }

    private int mergePreEnrollmentPackets(Connection conn, long survivorId, long retiredId) throws SQLException {
        boolean survivorHasPacket;
        try (PreparedStatement check = conn.prepareStatement(
                "SELECT COUNT(*) FROM dbo.pre_enrollment_packets WHERE promoted_student_id = ?")) {
            check.setLong(1, survivorId);
            try (ResultSet rs = check.executeQuery()) {
                survivorHasPacket = rs.next() && rs.getInt(1) > 0;
            }
        }
        if (survivorHasPacket) {
            try (PreparedStatement clearDup = conn.prepareStatement("""
                    UPDATE dbo.pre_enrollment_packets
                    SET status = N'withdrawn',
                        promoted_student_id = NULL,
                        promoted_enrollment_id = NULL,
                        updated_at = SYSUTCDATETIME()
                    WHERE promoted_student_id = ?
                    """)) {
                clearDup.setLong(1, retiredId);
                clearDup.executeUpdate();
            }
            return 0;
        }
        try (PreparedStatement move = conn.prepareStatement("""
                UPDATE dbo.pre_enrollment_packets
                SET promoted_student_id = ?, updated_at = SYSUTCDATETIME()
                WHERE promoted_student_id = ?
                """)) {
            move.setLong(1, survivorId);
            move.setLong(2, retiredId);
            return move.executeUpdate();
        }
    }

    private int mergeSpedMedicaidClaimLines(Connection conn, long survivorId, long retiredId) throws SQLException {
        // Finalized Medicaid SBS claim lines are immutable (trigger THROW 51022); repoint non-finalized lines only.
        try (PreparedStatement move = conn.prepareStatement("""
                UPDATE dbo.sped_medicaid_claim_lines
                SET student_id = ?
                WHERE student_id = ?
                  AND finalized = 0
                """)) {
            move.setLong(1, survivorId);
            move.setLong(2, retiredId);
            return move.executeUpdate();
        }
    }

    private int mergeStudentPortalAccounts(
            Connection conn, long actorUserId, long survivorId, long retiredId) throws SQLException {
        boolean survivorHasPortal;
        try (PreparedStatement check = conn.prepareStatement(
                "SELECT COUNT(*) FROM dbo.student_portal_accounts WHERE student_id = ?")) {
            check.setLong(1, survivorId);
            try (ResultSet rs = check.executeQuery()) {
                survivorHasPortal = rs.next() && rs.getInt(1) > 0;
            }
        }

        if (!survivorHasPortal) {
            try (PreparedStatement move = conn.prepareStatement("""
                    UPDATE dbo.student_portal_accounts
                    SET student_id = ?, updated_at = SYSUTCDATETIME()
                    WHERE student_id = ?
                    """)) {
                move.setLong(1, survivorId);
                move.setLong(2, retiredId);
                return move.executeUpdate();
            }
        }

        // Survivor already owns a portal account; disable and remove duplicate portal account row cleanly.
        try (PreparedStatement revoke = conn.prepareStatement("""
                UPDATE dbo.student_portal_accounts
                SET enabled = 0,
                    revoked_at = SYSUTCDATETIME(),
                    revoked_by_user_id = ?,
                    updated_at = SYSUTCDATETIME()
                WHERE student_id = ?
                  AND enabled = 1
                """)) {
            revoke.setLong(1, actorUserId);
            revoke.setLong(2, retiredId);
            revoke.executeUpdate();
        }
        try (PreparedStatement delDup = conn.prepareStatement(
                "DELETE FROM dbo.student_portal_accounts WHERE student_id = ?")) {
            delDup.setLong(1, retiredId);
            delDup.executeUpdate();
        }
        return 0;
    }

    /**
     * Generic schema-introspected repoint helper for any mutable {@code dbo.*} table referencing
     * {@code dbo.students(id)}: inspects {@code sys.indexes} / {@code sys.index_columns} for every
     * unique index involving {@code ref.columnName()}, removes colliding duplicate-student rows so
     * unique constraints are never violated, and repoints all remaining rows to {@code survivorId}.
     */
    private int repointGenericForeignKey(
            Connection conn,
            StudentForeignKeyRef ref,
            long survivorId,
            long retiredId) throws SQLException {
        String table = requireSafeIdentifier(ref.tableName());
        String col = requireSafeIdentifier(ref.columnName());

        int retiredCount;
        try (PreparedStatement countPs = conn.prepareStatement(
                "SELECT COUNT(*) FROM dbo.[" + table + "] WHERE [" + col + "] = ?")) {
            countPs.setLong(1, retiredId);
            try (ResultSet rs = countPs.executeQuery()) {
                retiredCount = rs.next() ? rs.getInt(1) : 0;
            }
        }
        if (retiredCount == 0) {
            return 0;
        }

        // Discover all unique indexes (excluding PK) on dbo.[table] that include [col].
        Map<Integer, List<String>> uniqueIndexes = new LinkedHashMap<>();
        try (PreparedStatement idxPs = conn.prepareStatement("""
                SELECT i.index_id, c.name AS col_name
                FROM sys.indexes AS i
                JOIN sys.index_columns AS ic
                  ON ic.object_id = i.object_id
                 AND ic.index_id = i.index_id
                 AND ic.is_included_column = 0
                JOIN sys.columns AS c
                  ON c.object_id = ic.object_id
                 AND c.column_id = ic.column_id
                WHERE i.object_id = OBJECT_ID(N'dbo.' + ?)
                  AND i.is_unique = 1
                  AND i.is_primary_key = 0
                ORDER BY i.index_id, ic.key_ordinal
                """)) {
            idxPs.setString(1, table);
            try (ResultSet rs = idxPs.executeQuery()) {
                while (rs.next()) {
                    uniqueIndexes.computeIfAbsent(rs.getInt("index_id"), k -> new ArrayList<>())
                            .add(rs.getString("col_name"));
                }
            }
        }

        for (List<String> keyCols : uniqueIndexes.values()) {
            boolean includesFkCol = keyCols.stream().anyMatch(k -> k.equalsIgnoreCase(col));
            if (!includesFkCol) {
                continue;
            }
            List<String> otherCols = new ArrayList<>();
            for (String keyCol : keyCols) {
                if (!keyCol.equalsIgnoreCase(col)) {
                    otherCols.add(requireSafeIdentifier(keyCol));
                }
            }

            StringBuilder dedupeSql = new StringBuilder();
            dedupeSql.append("DELETE r FROM dbo.[").append(table).append("] AS r WHERE r.[").append(col).append("] = ? ")
                    .append("AND EXISTS (SELECT 1 FROM dbo.[").append(table).append("] AS s WHERE s.[").append(col).append("] = ?");
            for (String other : otherCols) {
                dedupeSql.append(" AND ((s.[").append(other).append("] = r.[").append(other).append("]) ")
                        .append("OR (s.[").append(other).append("] IS NULL AND r.[").append(other).append("] IS NULL))");
            }
            dedupeSql.append(")");

            try (PreparedStatement dedupe = conn.prepareStatement(dedupeSql.toString())) {
                dedupe.setLong(1, retiredId);
                dedupe.setLong(2, survivorId);
                dedupe.executeUpdate();
            }
        }

        String updateSql = ref.hasUpdatedAt()
                ? "UPDATE dbo.[" + table + "] SET [" + col + "] = ?, updated_at = SYSUTCDATETIME() WHERE [" + col + "] = ?"
                : "UPDATE dbo.[" + table + "] SET [" + col + "] = ? WHERE [" + col + "] = ?";
        try (PreparedStatement move = conn.prepareStatement(updateSql)) {
            move.setLong(1, survivorId);
            move.setLong(2, retiredId);
            return move.executeUpdate();
        }
    }

    private Long enqueueDualUicCollision(
            Connection conn,
            long survivorStudentId,
            long retiredStudentId,
            String survivorUic,
            String retiredUic) throws SQLException {
        String batchKey = truncate("merge-dual-uic-" + survivorStudentId + "-" + retiredStudentId, 60);
        String notes = truncate(
                "Dual-UIC collision during student merge: survivor #" + survivorStudentId
                        + " retained UIC " + survivorUic
                        + "; retired duplicate #" + retiredStudentId
                        + " held distinct UIC " + retiredUic
                        + ". Submit CEPI UIC resolution request.",
                400);
        try (PreparedStatement ps = conn.prepareStatement("""
                INSERT INTO dbo.cepi_uic_resolution_queue
                    (student_id, request_batch_key, status, matched_uic, notes)
                VALUES (?, ?, N'pending_request', NULL, ?)
                """, Statement.RETURN_GENERATED_KEYS)) {
            ps.setLong(1, survivorStudentId);
            ps.setString(2, batchKey);
            ps.setString(3, notes);
            ps.executeUpdate();
            try (ResultSet keys = ps.getGeneratedKeys()) {
                return keys.next() ? keys.getLong(1) : null;
            }
        }
    }

    private static final String DISCOVER_STUDENT_FKS_SQL = """
            SELECT
                t.name AS table_name,
                c.name AS column_name,
                CASE WHEN EXISTS (
                    SELECT 1
                    FROM sys.columns AS uc
                    WHERE uc.object_id = t.object_id
                      AND uc.name = N'updated_at'
                ) THEN 1 ELSE 0 END AS has_updated_at
            FROM sys.foreign_keys AS fk
            JOIN sys.foreign_key_columns AS fkc ON fkc.constraint_object_id = fk.object_id
            JOIN sys.tables AS t ON t.object_id = fk.parent_object_id
            JOIN sys.schemas AS s ON s.schema_id = t.schema_id
            JOIN sys.columns AS c
              ON c.object_id = fkc.parent_object_id
             AND c.column_id = fkc.parent_column_id
            JOIN sys.tables AS rt ON rt.object_id = fk.referenced_object_id
            JOIN sys.schemas AS rs ON rs.schema_id = rt.schema_id
            JOIN sys.columns AS rc
              ON rc.object_id = fkc.referenced_object_id
             AND rc.column_id = fkc.referenced_column_id
            WHERE rs.name = N'dbo'
              AND rt.name = N'students'
              AND rc.name = N'id'
              AND s.name = N'dbo'
            ORDER BY t.name, c.name
            """;

    private List<StudentForeignKeyRef> discoverStudentForeignKeys(Connection conn) throws SQLException {
        List<StudentForeignKeyRef> refs = new ArrayList<>();
        try (PreparedStatement ps = conn.prepareStatement(DISCOVER_STUDENT_FKS_SQL);
                ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                refs.add(new StudentForeignKeyRef(
                        requireSafeIdentifier(rs.getString("table_name")),
                        requireSafeIdentifier(rs.getString("column_name")),
                        rs.getInt("has_updated_at") == 1));
            }
        }
        return refs;
    }

    private List<StudentForeignKeyRef> discoverStudentForeignKeys(JdbcClient jdbc) {
        return jdbc.sql(DISCOVER_STUDENT_FKS_SQL)
                .query((rs, rowNum) -> new StudentForeignKeyRef(
                        requireSafeIdentifier(rs.getString("table_name")),
                        requireSafeIdentifier(rs.getString("column_name")),
                        rs.getInt("has_updated_at") == 1))
                .list();
    }

    private static boolean isImmutableOrLedgerTable(String tableName) {
        return tableName != null && IMMUTABLE_OR_LEDGER_STUDENT_TABLES.contains(tableName.toLowerCase(Locale.ROOT));
    }

    private static void recordMoved(Map<String, Integer> movedByTable, String tableName, int moved) {
        if (moved > 0 || movedByTable.containsKey(tableName)) {
            movedByTable.merge(tableName, moved, Integer::sum);
        }
    }

    private static String requireSafeIdentifier(String identifier) {
        if (identifier == null || !SAFE_IDENTIFIER.matcher(identifier).matches()) {
            throw new IllegalStateException("Unsafe SQL identifier encountered during student merge: " + identifier);
        }
        return identifier;
    }

    private long ensureFeeStudentAccount(Connection conn, long studentId) throws SQLException {
        Long existing = findFeeStudentAccountId(conn, studentId);
        if (existing != null) {
            return existing;
        }
        try (PreparedStatement insert = conn.prepareStatement("""
                INSERT INTO dbo.fee_student_accounts (student_id, current_balance, last_activity_at)
                VALUES (?, 0.00, SYSUTCDATETIME())
                """, Statement.RETURN_GENERATED_KEYS)) {
            insert.setLong(1, studentId);
            insert.executeUpdate();
            try (ResultSet keys = insert.getGeneratedKeys()) {
                if (!keys.next()) {
                    throw new SQLException("Failed to create fee_student_accounts row for student " + studentId);
                }
                return keys.getLong(1);
            }
        }
    }

    private void recalculateFeeAccountBalance(Connection conn, long studentId) throws SQLException {
        try (PreparedStatement recalc = conn.prepareStatement("""
                UPDATE a
                SET a.current_balance = COALESCE((
                        SELECT SUM(o.remaining_balance)
                        FROM dbo.fee_student_obligations AS o
                        WHERE o.student_id = a.student_id
                          AND o.status COLLATE DATABASE_DEFAULT IN (N'open', N'partially_paid')
                    ), 0.00),
                    a.last_activity_at = SYSUTCDATETIME(),
                    a.updated_at = SYSUTCDATETIME()
                FROM dbo.fee_student_accounts AS a
                WHERE a.student_id = ?
                """)) {
            recalc.setLong(1, studentId);
            recalc.executeUpdate();
        }
    }

    // ---- Transactional Guardian Merge Implementation -----------------------------------------------------

    private int executeGuardianMergeInTransaction(
            Connection conn, long survivorGuardianId, long retiredGuardianId) throws SQLException {
        int moved = 0;

        // 1. End duplicate open student_guardians links where survivor is already openly linked to the student.
        try (PreparedStatement endDup = conn.prepareStatement("""
                UPDATE sg
                SET sg.ended_at = SYSUTCDATETIME(),
                    sg.ended_reason = N'Duplicate link closed during guardian merge',
                    sg.updated_at = SYSUTCDATETIME()
                FROM dbo.student_guardians AS sg
                WHERE sg.guardian_id = ?
                  AND sg.ended_at IS NULL
                  AND EXISTS (
                      SELECT 1
                      FROM dbo.student_guardians AS s
                      WHERE s.guardian_id = ?
                        AND s.student_id = sg.student_id
                        AND s.ended_at IS NULL
                  )
                """)) {
            endDup.setLong(1, retiredGuardianId);
            endDup.setLong(2, survivorGuardianId);
            endDup.executeUpdate();
        }

        // 2. Repoint remaining open student_guardians links to survivor guardian.
        try (PreparedStatement moveLinks = conn.prepareStatement("""
                UPDATE dbo.student_guardians
                SET guardian_id = ?, updated_at = SYSUTCDATETIME()
                WHERE guardian_id = ?
                  AND ended_at IS NULL
                """)) {
            moveLinks.setLong(1, survivorGuardianId);
            moveLinks.setLong(2, retiredGuardianId);
            moved += moveLinks.executeUpdate();
        }

        // 3. Repoint non-duplicate household_members rows to survivor guardian.
        try (PreparedStatement moveHouseholds = conn.prepareStatement("""
                UPDATE hm
                SET hm.guardian_id = ?
                FROM dbo.household_members AS hm
                WHERE hm.guardian_id = ?
                  AND NOT EXISTS (
                      SELECT 1
                      FROM dbo.household_members AS s
                      WHERE s.guardian_id = ?
                        AND s.household_id = hm.household_id
                  )
                """)) {
            moveHouseholds.setLong(1, survivorGuardianId);
            moveHouseholds.setLong(2, retiredGuardianId);
            moveHouseholds.setLong(3, survivorGuardianId);
            moved += moveHouseholds.executeUpdate();
        }

        // 4. Repoint guardian invitations and FERPA waivers.
        try (PreparedStatement moveInvites = conn.prepareStatement("""
                UPDATE dbo.guardian_invitations
                SET guardian_id = ?, updated_at = SYSUTCDATETIME()
                WHERE guardian_id = ?
                """)) {
            moveInvites.setLong(1, survivorGuardianId);
            moveInvites.setLong(2, retiredGuardianId);
            moved += moveInvites.executeUpdate();
        }
        try (PreparedStatement moveWaivers = conn.prepareStatement("""
                UPDATE dbo.student_ferpa_waivers
                SET guardian_id = ?, updated_at = SYSUTCDATETIME()
                WHERE guardian_id = ?
                """)) {
            moveWaivers.setLong(1, survivorGuardianId);
            moveWaivers.setLong(2, retiredGuardianId);
            moved += moveWaivers.executeUpdate();
        }

        // 5. Backfill missing contact info on survivor guardian from retired guardian.
        try (PreparedStatement backfill = conn.prepareStatement("""
                UPDATE s
                SET s.email = COALESCE(s.email, r.email),
                    s.phone_mobile = COALESCE(s.phone_mobile, r.phone_mobile),
                    s.phone_home = COALESCE(s.phone_home, r.phone_home),
                    s.phone_work = COALESCE(s.phone_work, r.phone_work),
                    s.preferred_language = COALESCE(s.preferred_language, r.preferred_language),
                    s.updated_at = SYSUTCDATETIME()
                FROM dbo.guardians AS s
                JOIN dbo.guardians AS r ON r.id = ?
                WHERE s.id = ?
                """)) {
            backfill.setLong(1, retiredGuardianId);
            backfill.setLong(2, survivorGuardianId);
            backfill.executeUpdate();
        }

        return moved;
    }

    // ---- Queries & Helpers -------------------------------------------------------------------------------

    private record StudentSnapshot(
            long id,
            String sisId,
            String uic,
            String stateStudentId,
            String firstName,
            String middleName,
            String lastName,
            String preferredFirstName,
            LocalDate birthDate,
            String gender,
            String gradeLevel,
            Integer graduationCohortYear,
            String status,
            Long mergedIntoStudentId,
            String schoolName) {}

    private StudentSnapshot loadStudentSnapshot(JdbcClient jdbc, long studentId) {
        return jdbc.sql("""
                        SELECT s.id, s.sis_id, s.uic, s.state_student_id,
                               s.first_name, s.middle_name, s.last_name, s.preferred_first_name,
                               s.birth_date, s.gender, s.grade_level, s.graduation_cohort_year,
                               s.status, s.merged_into_student_id,
                               COALESCE(sc.name, N'') AS school_name
                        FROM dbo.students AS s
                        LEFT JOIN dbo.schools AS sc ON sc.id = s.school_id
                        WHERE s.id = ?
                        """)
                .param(studentId)
                .query((rs, rowNum) -> mapStudentSnapshot(rs))
                .optional()
                .orElseThrow(() -> new IllegalArgumentException("Student not found: " + studentId));
    }

    private StudentSnapshot loadStudentSnapshot(Connection conn, long studentId) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT s.id, s.sis_id, s.uic, s.state_student_id,
                       s.first_name, s.middle_name, s.last_name, s.preferred_first_name,
                       s.birth_date, s.gender, s.grade_level, s.graduation_cohort_year,
                       s.status, s.merged_into_student_id,
                       COALESCE(sc.name, N'') AS school_name
                FROM dbo.students AS s
                LEFT JOIN dbo.schools AS sc ON sc.id = s.school_id
                WHERE s.id = ?
                """)) {
            ps.setLong(1, studentId);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    throw new IllegalArgumentException("Student not found: " + studentId);
                }
                return mapStudentSnapshot(rs);
            }
        }
    }

    private static StudentSnapshot mapStudentSnapshot(ResultSet rs) throws SQLException {
        long mergedIntoVal = rs.getLong("merged_into_student_id");
        Long mergedInto = rs.wasNull() ? null : mergedIntoVal;
        int cohortVal = rs.getInt("graduation_cohort_year");
        Integer cohort = rs.wasNull() ? null : cohortVal;
        return new StudentSnapshot(
                rs.getLong("id"),
                trimToEmpty(rs.getString("sis_id")),
                trimToNull(rs.getString("uic")),
                trimToNull(rs.getString("state_student_id")),
                trimToEmpty(rs.getString("first_name")),
                trimToNull(rs.getString("middle_name")),
                trimToEmpty(rs.getString("last_name")),
                trimToNull(rs.getString("preferred_first_name")),
                rs.getObject("birth_date", LocalDate.class),
                trimToNull(rs.getString("gender")),
                trimToNull(rs.getString("grade_level")),
                cohort,
                trimToEmpty(rs.getString("status")),
                mergedInto,
                trimToEmpty(rs.getString("school_name")));
    }

    private static int countChildRows(JdbcClient jdbc, String tableName, String columnName, long studentId) {
        try {
            String safeTable = requireSafeIdentifier(tableName);
            String safeCol = requireSafeIdentifier(columnName);
            Integer count = jdbc.sql("SELECT COUNT(*) FROM dbo.[" + safeTable + "] WHERE [" + safeCol + "] = ?")
                    .param(studentId)
                    .query(Integer.class)
                    .single();
            return count == null ? 0 : count;
        } catch (RuntimeException ex) {
            if (isMissingObject(ex)) {
                return 0;
            }
            throw ex;
        }
    }

    private static boolean hasActivePortalAccount(JdbcClient jdbc, long studentId) {
        try {
            Integer count = jdbc.sql(
                            "SELECT COUNT(*) FROM dbo.student_portal_accounts WHERE student_id = ? AND enabled = 1")
                    .param(studentId)
                    .query(Integer.class)
                    .single();
            return count != null && count > 0;
        } catch (RuntimeException ex) {
            if (isMissingObject(ex)) {
                return false;
            }
            throw ex;
        }
    }

    private static boolean guardianExists(JdbcClient jdbc, long guardianId) {
        Integer count = jdbc.sql("SELECT COUNT(*) FROM dbo.guardians WHERE id = ?")
                .param(guardianId)
                .query(Integer.class)
                .single();
        return count != null && count > 0;
    }

    private static boolean guardianHasAnyStudentLink(JdbcClient jdbc, long guardianId) {
        Integer count = jdbc.sql("SELECT COUNT(*) FROM dbo.student_guardians WHERE guardian_id = ?")
                .param(guardianId)
                .query(Integer.class)
                .single();
        return count != null && count > 0;
    }

    private void requireMergeAccess(DataSource ds, long actorUserId) {
        if (!canMerge(ds, actorUserId)) {
            throw new RegistrarDataOpsAccessDeniedException(
                    "Student and guardian merge requires the registrar.merge permission.");
        }
    }

    private void requireStudentsInScope(
            DataSource ds, long actorUserId, long survivorStudentId, long retiredStudentId) {
        if (!studentScopeService.canView(ds, actorUserId, survivorStudentId)) {
            throw new RegistrarDataOpsAccessDeniedException(
                    "Survivor student " + survivorStudentId + " is outside your student scope.");
        }
        if (!studentScopeService.canView(ds, actorUserId, retiredStudentId)) {
            throw new RegistrarDataOpsAccessDeniedException(
                    "Duplicate student " + retiredStudentId + " is outside your student scope.");
        }
    }

    private static void validateDistinctPositiveIds(String kind, long survivorId, long retiredId) {
        if (survivorId <= 0 || retiredId <= 0) {
            throw new IllegalArgumentException("Both " + kind + " IDs must be positive.");
        }
        if (survivorId == retiredId) {
            throw new IllegalArgumentException("Cannot merge a " + kind + " record into itself.");
        }
    }

    private static String effectiveStateId(StudentSnapshot snapshot) {
        String stateId = trimToNull(snapshot.stateStudentId());
        return stateId != null ? stateId : trimToNull(snapshot.uic());
    }

    private static String formatFullName(String firstName, String lastName) {
        String first = trimToEmpty(firstName);
        String last = trimToEmpty(lastName);
        if (first.isEmpty()) {
            return last;
        }
        if (last.isEmpty()) {
            return first;
        }
        return last + ", " + first;
    }

    private static void setNullableString(PreparedStatement ps, int index, String value) throws SQLException {
        if (value == null) {
            ps.setNull(index, Types.NVARCHAR);
        } else {
            ps.setString(index, value);
        }
    }

    private static Instant readUtcInstant(ResultSet rs, String column) throws SQLException {
        LocalDateTime ldt = rs.getObject(column, LocalDateTime.class);
        if (ldt != null) {
            return ldt.toInstant(ZoneOffset.UTC);
        }
        Timestamp ts = rs.getTimestamp(column);
        return ts != null ? ts.toInstant() : Instant.EPOCH;
    }

    private static boolean isMissingObject(Throwable ex) {
        Throwable cur = ex;
        while (cur != null) {
            if (cur instanceof SQLException sqlEx && sqlEx.getErrorCode() == SQL_INVALID_OBJECT_NAME) {
                return true;
            }
            cur = cur.getCause();
        }
        return false;
    }

    private static String trimToEmpty(String value) {
        return value == null ? "" : value.trim();
    }

    private static String trimToNull(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    private static String truncate(String value, int maxLen) {
        if (value == null || value.length() <= maxLen) {
            return value;
        }
        return value.substring(0, maxLen);
    }
}
