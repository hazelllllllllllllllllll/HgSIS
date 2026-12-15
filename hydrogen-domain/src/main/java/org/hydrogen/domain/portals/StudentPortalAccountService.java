package org.hydrogen.domain.portals;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.text.Normalizer;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.sql.DataSource;
import org.hydrogen.core.tenant.TenantContext;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.audit.ActorContextConnection;
import org.hydrogen.db.lock.AppLockService;
import org.hydrogen.db.ops.OpsDataSourceProvider;
import org.hydrogen.domain.auth.AuthIdentityRepository;
import org.hydrogen.domain.enrollment.Problem;
import org.hydrogen.domain.outreach.EmailOutreachSender;
import org.hydrogen.domain.outreach.OutreachChannel;
import org.hydrogen.domain.outreach.OutreachDestinationNormalizer;
import org.hydrogen.domain.outreach.OutreachSendRequest;
import org.hydrogen.domain.outreach.OutreachSendResult;
import org.hydrogen.domain.portals.StudentPortalAccountAccessService.SchoolScope;
import org.hydrogen.domain.portals.StudentPortalAccountModels.*;
import static org.hydrogen.domain.portals.StudentPortalAccountModels.*;
import org.hydrogen.domain.reports.ReportEmailSender;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.UncategorizedSQLException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 1-Click Student Portal Login Provisioning &amp; Bulk Student Portal Onboarding service ({@code V044}).
 *
 * <p>Synchronizes BOTH {@code dbo.student_portal_accounts} and {@code dbo.students.custom_fields_json}
 * ({@code $.portalUserId}) atomically inside {@link ActorContextConnection} and deterministic transaction-scoped
 * {@code sp_getapplock} guards so {@link PortalAccessService} immediately recognizes enabled students and
 * immediately blocks revoked students without modifying {@link PortalAccessService}.
 */
public final class StudentPortalAccountService {

    public static final int MAX_BULK_ROWS = 500;
    public static final String DEFAULT_EMAIL_PATTERN = "{sis_id}@students.district.org";
    private static final int LOCK_TIMEOUT_SECONDS = 10;
    private static final Pattern TOKEN_PATTERN = Pattern.compile("\\{([a-zA-Z_]+)\\}");
    private static final Pattern COMBINING_MARKS = Pattern.compile("\\p{InCombiningDiacriticalMarks}+");
    private static final Pattern DISALLOWED_LOCAL_CHARS = Pattern.compile("[^a-z0-9._-]");
    private static final Pattern REPEATED_DOTS = Pattern.compile("\\.{2,}");

    private static final Logger log = LoggerFactory.getLogger(StudentPortalAccountService.class);

    private final StudentPortalAccountAccessService access;
    private final EmailOutreachSender emailSender;
    private final OpsDataSourceProvider opsDataSourceProvider;
    private final AuthIdentityRepository authIdentities;
    private final AppLockService appLockService;
    private final Clock clock;
    private final ZoneId districtZone;

    public StudentPortalAccountService(
            StudentPortalAccountAccessService access,
            EmailOutreachSender emailSender,
            Clock clock,
            ZoneId districtZone) {
        this(access, emailSender, null, new AuthIdentityRepository(), new AppLockService(), clock, districtZone);
    }

    public StudentPortalAccountService(
            StudentPortalAccountAccessService access,
            EmailOutreachSender emailSender,
            OpsDataSourceProvider opsDataSourceProvider,
            AuthIdentityRepository authIdentities,
            AppLockService appLockService,
            Clock clock,
            ZoneId districtZone) {
        this.access = Objects.requireNonNull(access, "access");
        this.emailSender = emailSender;
        this.opsDataSourceProvider = opsDataSourceProvider;
        this.authIdentities = authIdentities != null ? authIdentities : new AuthIdentityRepository();
        this.appLockService = appLockService != null ? appLockService : new AppLockService();
        this.clock = Objects.requireNonNull(clock, "clock");
        this.districtZone = Objects.requireNonNull(districtZone, "districtZone");
    }

    /** Whether an outbound email sender is wired and ready to deliver welcome notices. */
    public boolean isEmailDeliveryAvailable() {
        if (emailSender == null) {
            return false;
        }
        if (emailSender instanceof ReportEmailSender reportEmailSender) {
            return reportEmailSender.delivers();
        }
        return true;
    }

    // ---- Queries ---------------------------------------------------------------------------------------

    /** Loads a single student's portal provisioning status; returns empty when the student ID does not exist. */
    public Optional<StudentPortalStatus> loadStudentStatus(DataSource ds, long actorUserId, long studentId) {
        Objects.requireNonNull(ds, "ds");
        SchoolScope viewScope = access.viewScope(ds, actorUserId);
        if (!viewScope.hasAccess()) {
            throw new StudentPortalAccessDeniedException(
                    "You do not have permission to view student portal account status.");
        }

        JdbcClient jdbc = JdbcClient.create(ds);
        Optional<RawStudentStatusRow> rowOpt = jdbc.sql("""
                        SELECT s.id AS student_id,
                               s.sis_id,
                               s.first_name,
                               s.last_name,
                               s.preferred_first_name,
                               s.grade_level,
                               s.school_id,
                               sc.name AS school_name,
                               s.status AS student_status,
                               TRY_CAST(JSON_VALUE(s.custom_fields_json, N'$.portalUserId') AS BIGINT) AS legacy_portal_user_id,
                               spa.id AS account_id,
                               spa.user_id AS spa_user_id,
                               spa.email AS spa_email,
                               spa.enabled AS spa_enabled,
                               spa.provisioned_at,
                               pb.display_name AS provisioned_by_name,
                               spa.revoked_at,
                               rb.display_name AS revoked_by_name,
                               spa.last_invite_sent_at,
                               u.status AS user_status,
                               u.email AS user_email,
                               lu.status AS legacy_user_status,
                               lu.email AS legacy_user_email
                        FROM dbo.students AS s
                        JOIN dbo.schools AS sc ON sc.id = s.school_id
                        LEFT JOIN dbo.student_portal_accounts AS spa ON spa.student_id = s.id
                        LEFT JOIN dbo.users AS u ON u.id = spa.user_id
                        LEFT JOIN dbo.users AS pb ON pb.id = spa.provisioned_by_user_id
                        LEFT JOIN dbo.users AS rb ON rb.id = spa.revoked_by_user_id
                        LEFT JOIN dbo.users AS lu
                            ON lu.id = TRY_CAST(JSON_VALUE(s.custom_fields_json, N'$.portalUserId') AS BIGINT)
                        WHERE s.id = ?
                        """)
                .param(studentId)
                .query((rs, n) -> new RawStudentStatusRow(
                        rs.getLong("student_id"),
                        rs.getString("sis_id"),
                        rs.getString("first_name"),
                        rs.getString("last_name"),
                        rs.getString("preferred_first_name"),
                        rs.getString("grade_level"),
                        rs.getLong("school_id"),
                        rs.getString("school_name"),
                        rs.getString("student_status"),
                        nullableLong(rs, "legacy_portal_user_id"),
                        nullableLong(rs, "account_id"),
                        nullableLong(rs, "spa_user_id"),
                        rs.getString("spa_email"),
                        rs.getObject("spa_enabled") != null && rs.getBoolean("spa_enabled"),
                        toInstant(rs.getTimestamp("provisioned_at")),
                        rs.getString("provisioned_by_name"),
                        toInstant(rs.getTimestamp("revoked_at")),
                        rs.getString("revoked_by_name"),
                        toInstant(rs.getTimestamp("last_invite_sent_at")),
                        rs.getString("user_status"),
                        rs.getString("user_email"),
                        rs.getString("legacy_user_status"),
                        rs.getString("legacy_user_email")))
                .optional();

        if (rowOpt.isEmpty()) {
            return Optional.empty();
        }
        RawStudentStatusRow r = rowOpt.get();
        if (!access.canViewStudent(ds, actorUserId, studentId)) {
            throw new StudentPortalAccessDeniedException(
                    "You do not have permission to view this student's portal account.");
        }

        boolean legacyOnly = r.accountId() == null && r.legacyPortalUserId() != null;
        Long effectiveUserId = r.spaUserId() != null ? r.spaUserId() : r.legacyPortalUserId();
        String effectiveEmail = r.spaEmail() != null
                ? r.spaEmail()
                : (r.userEmail() != null ? r.userEmail() : r.legacyUserEmail());
        boolean enabled;
        if (r.accountId() != null) {
            enabled = r.spaEnabled() && "active".equalsIgnoreCase(r.userStatus());
        } else if (legacyOnly) {
            enabled = "active".equalsIgnoreCase(r.legacyUserStatus());
        } else {
            enabled = false;
        }

        Instant lastSignInAt = null;
        if (effectiveUserId != null) {
            lastSignInAt = jdbc.sql("SELECT MAX(last_sign_in_at) FROM dbo.auth_identities WHERE user_id = ?")
                    .param(effectiveUserId)
                    .query((rs, n) -> toInstant(rs.getTimestamp(1)))
                    .optional()
                    .orElse(null);
        }

        String authMode = resolveAuthMode(ds, jdbc, effectiveUserId, effectiveEmail);
        boolean studentActive = "active".equalsIgnoreCase(r.studentStatus());

        return Optional.of(new StudentPortalStatus(
                r.studentId(),
                r.sisId(),
                formatStudentDisplayName(r.preferredFirstName(), r.firstName(), r.lastName()),
                r.gradeLevel(),
                r.schoolId(),
                r.schoolName(),
                studentActive,
                enabled,
                effectiveUserId,
                effectiveEmail,
                authMode,
                r.provisionedAt(),
                r.provisionedByName(),
                r.revokedAt(),
                r.revokedByName(),
                r.lastInviteSentAt(),
                lastSignInAt,
                legacyOnly));
    }

    public List<SchoolOption> listAccessibleSchools(DataSource ds, long actorUserId) {
        Objects.requireNonNull(ds, "ds");
        SchoolScope scope = access.requireManageScope(ds, actorUserId, null);
        List<SchoolOption> all = JdbcClient.create(ds).sql("""
                        SELECT id, name, state_school_code
                        FROM dbo.schools
                        WHERE active = 1
                        ORDER BY name
                        """)
                .query((rs, n) -> new SchoolOption(
                        rs.getLong("id"), rs.getString("name"), rs.getString("state_school_code")))
                .list();
        return scope.districtWide() ? all : all.stream().filter(s -> scope.covers(s.id())).toList();
    }

    public StudentPortalRosterSummary summarizeRoster(DataSource ds, long actorUserId, Long schoolId) {
        Objects.requireNonNull(ds, "ds");
        SchoolScope scope = access.requireManageScope(ds, actorUserId, schoolId);

        record SummaryRow(long schoolId, boolean enabled, boolean hasAccount, boolean userActive) {}

        List<SummaryRow> rows = JdbcClient.create(ds).sql("""
                        SELECT s.school_id,
                               spa.id AS account_id,
                               spa.enabled AS spa_enabled,
                               u.status AS user_status
                        FROM dbo.students AS s
                        LEFT JOIN dbo.student_portal_accounts AS spa ON spa.student_id = s.id
                        LEFT JOIN dbo.users AS u ON u.id = spa.user_id
                        WHERE s.status = N'active'
                        """)
                .query((rs, n) -> {
                    boolean hasAccount = rs.getObject("account_id") != null;
                    boolean spaEnabled = hasAccount && rs.getBoolean("spa_enabled");
                    boolean userActive = "active".equalsIgnoreCase(rs.getString("user_status"));
                    return new SummaryRow(rs.getLong("school_id"), spaEnabled, hasAccount, userActive);
                })
                .list();

        int active = 0;
        int enabled = 0;
        int revoked = 0;
        int unprovisioned = 0;
        for (SummaryRow r : rows) {
            if (!scope.covers(r.schoolId())) {
                continue;
            }
            if (schoolId != null && !schoolId.equals(r.schoolId())) {
                continue;
            }
            active++;
            if (!r.hasAccount()) {
                unprovisioned++;
            } else if (r.enabled() && r.userActive()) {
                enabled++;
            } else {
                revoked++;
            }
        }
        return new StudentPortalRosterSummary(active, enabled, revoked, unprovisioned);
    }

    public List<StudentPortalAccountRow> listRecentAccounts(
            DataSource ds, long actorUserId, Long schoolId, int limit) {
        Objects.requireNonNull(ds, "ds");
        SchoolScope scope = access.requireManageScope(ds, actorUserId, schoolId);
        int effectiveLimit = Math.max(1, Math.min(limit, 200));

        JdbcClient jdbc = JdbcClient.create(ds);
        Set<String> oidcDomains = loadEnabledOidcDomains(jdbc);

        List<StudentPortalAccountRow> all = jdbc.sql("""
                        SELECT spa.id AS account_id,
                               spa.student_id,
                               s.sis_id,
                               s.first_name,
                               s.last_name,
                               s.preferred_first_name,
                               s.grade_level,
                               s.school_id,
                               sc.name AS school_name,
                               spa.user_id,
                               spa.email,
                               spa.enabled,
                               u.status AS user_status,
                               spa.provisioned_at,
                               spa.revoked_at,
                               spa.last_invite_sent_at,
                               (SELECT MAX(ai.last_sign_in_at) FROM dbo.auth_identities AS ai WHERE ai.user_id = spa.user_id) AS last_sign_in_at
                        FROM dbo.student_portal_accounts AS spa
                        JOIN dbo.students AS s ON s.id = spa.student_id
                        JOIN dbo.schools AS sc ON sc.id = s.school_id
                        JOIN dbo.users AS u ON u.id = spa.user_id
                        ORDER BY spa.updated_at DESC, spa.id DESC
                        """)
                .query((rs, n) -> {
                    String email = rs.getString("email");
                    boolean isEnabled = rs.getBoolean("enabled") && "active".equalsIgnoreCase(rs.getString("user_status"));
                    String mode = isDomainInSet(email, oidcDomains) ? AUTH_MODE_OIDC_SSO : AUTH_MODE_EMAIL_OTP;
                    return new StudentPortalAccountRow(
                            rs.getLong("account_id"),
                            rs.getLong("student_id"),
                            rs.getString("sis_id"),
                            formatStudentDisplayName(
                                    rs.getString("preferred_first_name"),
                                    rs.getString("first_name"),
                                    rs.getString("last_name")),
                            rs.getString("grade_level"),
                            rs.getLong("school_id"),
                            rs.getString("school_name"),
                            rs.getLong("user_id"),
                            email,
                            isEnabled,
                            mode,
                            toInstant(rs.getTimestamp("provisioned_at")),
                            toInstant(rs.getTimestamp("revoked_at")),
                            toInstant(rs.getTimestamp("last_invite_sent_at")),
                            toInstant(rs.getTimestamp("last_sign_in_at")));
                })
                .list();

        return all.stream()
                .filter(r -> scope.covers(r.schoolId()))
                .filter(r -> schoolId == null || schoolId.equals(r.schoolId()))
                .limit(effectiveLimit)
                .toList();
    }

    // ---- 1-Click Enable, Resend Welcome & Revoke -------------------------------------------------------

    /**
     * Enables (or re-enables) a student's portal login atomically, syncing BOTH
     * {@code dbo.student_portal_accounts} and {@code dbo.students.custom_fields_json.portalUserId}.
     */
    public ProvisionResult enableStudentLogin(
            DataSource ds, long actorUserId, long studentId, String rawEmail, boolean sendWelcomeEmail) {
        Objects.requireNonNull(ds, "ds");
        access.requireManageStudent(ds, actorUserId, studentId);

        Optional<String> normalizedOpt = OutreachDestinationNormalizer.normalizeEmail(rawEmail);
        if (normalizedOpt.isEmpty()) {
            return ProvisionResult.failed(studentId, Problem.of("email", "Enter a valid student email address."));
        }
        String email = normalizedOpt.get();

        String lockA = "student-portal:" + studentId;
        String lockB = "portal-email:" + sha256Hex(email);
        String firstLock = lockA.compareTo(lockB) <= 0 ? lockA : lockB;
        String secondLock = lockA.compareTo(lockB) <= 0 ? lockB : lockA;

        record TxOutcome(
                boolean ok,
                Long userId,
                boolean reusedExistingUser,
                String studentFirstName,
                String schoolName,
                Problem problem) {}

        TxOutcome txOutcome = inAuditedDualLockTx(ds, actorUserId, firstLock, secondLock, txJdbc -> {
            Optional<StudentBasicRow> studentOpt = loadStudentBasic(txJdbc, studentId);
            if (studentOpt.isEmpty()) {
                return new TxOutcome(false, null, false, null, null,
                        Problem.of("studentId", "Student record was not found."));
            }
            StudentBasicRow student = studentOpt.get();
            if (!"active".equalsIgnoreCase(student.status())) {
                return new TxOutcome(false, null, false, null, null,
                        Problem.of("studentId", "Portal access can only be enabled for an active student."));
            }

            Optional<ExistingAccountRow> existingAccountOpt = loadAccountByStudentId(txJdbc, studentId);
            if (existingAccountOpt.isPresent()) {
                ExistingAccountRow acc = existingAccountOpt.get();
                if (acc.enabled() && !acc.email().equalsIgnoreCase(email)) {
                    return new TxOutcome(false, null, false, null, null,
                            Problem.of("email",
                                    "This student already has an enabled portal login with a different email address. Revoke the current login first before changing emails."));
                }
            }

            // Anti-cross-wiring check against any active guardian email
            Integer activeGuardianEmailMatch = txJdbc.sql("""
                            SELECT COUNT(*)
                            FROM dbo.guardians AS g
                            JOIN dbo.student_guardians AS sg ON sg.guardian_id = g.id AND sg.ended_at IS NULL
                            WHERE g.email = ?
                            """)
                    .param(email)
                    .query(Integer.class)
                    .single();
            if (activeGuardianEmailMatch != null && activeGuardianEmailMatch > 0) {
                return new TxOutcome(false, null, false, null, null,
                        Problem.of("email",
                                "Cannot enable login: this email address belongs to an active guardian record."));
            }

            Optional<ExistingUserRow> existingUserOpt = findUserByEmail(txJdbc, email);
            if (existingUserOpt.isPresent()) {
                ExistingUserRow existingUser = existingUserOpt.get();
                Problem conflict = checkUserCrossWiring(txJdbc, existingUser.id(), studentId);
                if (conflict != null) {
                    return new TxOutcome(false, null, false, null, null, conflict);
                }
            }

            String displayName = formatStudentDisplayName(
                    student.preferredFirstName(), student.firstName(), student.lastName());
            long userId;
            boolean reusedExistingUser;

            if (existingUserOpt.isPresent()) {
                userId = existingUserOpt.get().id();
                reusedExistingUser = true;
                txJdbc.sql("""
                                UPDATE dbo.users
                                SET status = N'active',
                                    display_name = ?,
                                    updated_at = SYSUTCDATETIME()
                                WHERE id = ?
                                """)
                        .params(displayName, userId)
                        .update();
            } else if (existingAccountOpt.isPresent()) {
                // Re-enabling a revoked student account with a brand-new unused email:
                // verify the student's prior user_id is still strictly student-only before updating its email.
                long priorUserId = existingAccountOpt.get().userId();
                Problem priorConflict = checkUserCrossWiring(txJdbc, priorUserId, studentId);
                if (priorConflict != null) {
                    return new TxOutcome(false, null, false, null, null, priorConflict);
                }
                userId = priorUserId;
                reusedExistingUser = true;
                txJdbc.sql("""
                                UPDATE dbo.users
                                SET email = ?,
                                    display_name = ?,
                                    status = N'active',
                                    updated_at = SYSUTCDATETIME()
                                WHERE id = ?
                                """)
                        .params(email, displayName, userId)
                        .update();
            } else {
                userId = txJdbc.sql("""
                                INSERT INTO dbo.users (email, display_name, status)
                                VALUES (?, ?, N'active');
                                SELECT CAST(SCOPE_IDENTITY() AS BIGINT);
                                """)
                        .params(email, displayName)
                        .query(Long.class)
                        .single();
                reusedExistingUser = false;
            }

            // Ensure email_otp identity exists for passwordless sign-in (OIDC districts still honor OIDC via isEmailOtpForbidden)
            txJdbc.sql("""
                            UPDATE dbo.auth_identities
                            SET email = ?, updated_at = SYSUTCDATETIME()
                            WHERE user_id = ? AND provider = N'email_otp';
                            IF @@ROWCOUNT = 0
                                INSERT INTO dbo.auth_identities (user_id, provider, email)
                                VALUES (?, N'email_otp', ?);
                            """)
                    .params(email, userId, userId, email)
                    .update();

            // Upsert dbo.student_portal_accounts
            if (existingAccountOpt.isPresent()) {
                txJdbc.sql("""
                                UPDATE dbo.student_portal_accounts
                                SET user_id = ?,
                                    email = ?,
                                    enabled = 1,
                                    provisioned_by_user_id = ?,
                                    provisioned_at = SYSUTCDATETIME(),
                                    revoked_at = NULL,
                                    revoked_by_user_id = NULL,
                                    updated_at = SYSUTCDATETIME()
                                WHERE id = ?
                                """)
                        .params(userId, email, actorUserId, existingAccountOpt.get().id())
                        .update();
            } else {
                txJdbc.sql("""
                                INSERT INTO dbo.student_portal_accounts
                                    (student_id, user_id, email, enabled, provisioned_by_user_id, provisioned_at)
                                VALUES (?, ?, ?, 1, ?, SYSUTCDATETIME())
                                """)
                        .params(studentId, userId, email, actorUserId)
                        .update();
            }

            // Synchronize dbo.students.custom_fields_json ($.portalUserId) for immediate PortalAccessService visibility
            txJdbc.sql("""
                            UPDATE dbo.students
                            SET custom_fields_json = JSON_MODIFY(
                                    CASE WHEN custom_fields_json IS NULL
                                              OR LTRIM(RTRIM(custom_fields_json)) = N''
                                              OR ISJSON(custom_fields_json) = 0
                                         THEN N'{}' ELSE custom_fields_json END,
                                    N'$.portalUserId',
                                    CAST(? AS BIGINT)
                                ),
                                updated_at = SYSUTCDATETIME()
                            WHERE id = ?
                            """)
                    .params(userId, studentId)
                    .update();

            String first = firstNonBlank(student.preferredFirstName(), student.firstName());
            return new TxOutcome(true, userId, reusedExistingUser, first, student.schoolName(), null);
        });

        if (!txOutcome.ok()) {
            return ProvisionResult.failed(studentId, txOutcome.problem());
        }

        JdbcClient jdbc = JdbcClient.create(ds);
        String authMode = resolveAuthMode(ds, jdbc, txOutcome.userId(), email);

        boolean welcomeSent = false;
        String welcomeNote = null;
        if (sendWelcomeEmail) {
            WelcomeDispatchResult dispatch = dispatchWelcomeEmail(
                    ds, jdbc, actorUserId, studentId, email, authMode,
                    txOutcome.studentFirstName(), txOutcome.schoolName());
            welcomeSent = dispatch.sent();
            welcomeNote = dispatch.note();
        }

        return new ProvisionResult(
                true,
                studentId,
                txOutcome.userId(),
                email,
                authMode,
                txOutcome.reusedExistingUser(),
                welcomeSent,
                welcomeNote,
                null,
                null);
    }

    /** Re-dispatches the student portal welcome email for an already-enabled student account. */
    public ProvisionResult resendWelcomeEmail(DataSource ds, long actorUserId, long studentId) {
        Objects.requireNonNull(ds, "ds");
        access.requireManageStudent(ds, actorUserId, studentId);

        Optional<StudentPortalStatus> statusOpt = loadStudentStatus(ds, actorUserId, studentId);
        if (statusOpt.isEmpty()) {
            return ProvisionResult.failed(studentId, Problem.of("studentId", "Student record was not found."));
        }
        StudentPortalStatus status = statusOpt.get();
        if (!status.enabled() || status.email() == null || status.email().isBlank()) {
            return ProvisionResult.failed(studentId,
                    Problem.of("email", "Enable the student portal account before sending a welcome email."));
        }

        JdbcClient jdbc = JdbcClient.create(ds);
        String firstName = loadStudentBasic(jdbc, studentId)
                .map(s -> firstNonBlank(s.preferredFirstName(), s.firstName()))
                .orElse("Student");
        WelcomeDispatchResult dispatch = dispatchWelcomeEmail(
                ds, jdbc, actorUserId, studentId, status.email(), status.authMode(), firstName, status.schoolName());
        if (!dispatch.sent()) {
            return new ProvisionResult(
                    false, studentId, status.userId(), status.email(), status.authMode(),
                    true, false, dispatch.note(), dispatch.note(),
                    Problem.of("email", dispatch.note()));
        }
        return new ProvisionResult(
                true, studentId, status.userId(), status.email(), status.authMode(),
                true, true, dispatch.note(), null, null);
    }

    /** Revokes a student's portal login, clears {@code $.portalUserId}, and purges sessions when ops DB is available. */
    public RevokeResult revokeStudentLogin(DataSource ds, long actorUserId, long studentId) {
        return revokeStudentLogin(ds, actorUserId, studentId, null);
    }

    /** Revokes a student's portal login with an explicit district slug for Spring Session cleanup. */
    public RevokeResult revokeStudentLogin(DataSource ds, long actorUserId, long studentId, String explicitTenantSlug) {
        Objects.requireNonNull(ds, "ds");
        access.requireManageStudent(ds, actorUserId, studentId);

        record RevokeTxOutcome(boolean ok, Long revokedUserId, boolean deactivatedUser, Problem problem) {}

        RevokeTxOutcome txOutcome = inAuditedLockTx(ds, actorUserId, "student-portal:" + studentId, txJdbc -> {
            Optional<StudentBasicRow> studentOpt = loadStudentBasic(txJdbc, studentId);
            if (studentOpt.isEmpty()) {
                return new RevokeTxOutcome(false, null, false,
                        Problem.of("studentId", "Student record was not found."));
            }
            Long legacyUserId = txJdbc.sql("""
                            SELECT TRY_CAST(JSON_VALUE(custom_fields_json, N'$.portalUserId') AS BIGINT)
                            FROM dbo.students
                            WHERE id = ?
                            """)
                    .param(studentId)
                    .query((rs, n) -> nullableLong(rs, 1))
                    .optional()
                    .orElse(null);

            Optional<ExistingAccountRow> existingAccOpt = loadAccountByStudentId(txJdbc, studentId);
            Long revokedUserId = existingAccOpt.map(ExistingAccountRow::userId).orElse(legacyUserId);

            if (existingAccOpt.isPresent()) {
                txJdbc.sql("""
                                UPDATE dbo.student_portal_accounts
                                SET enabled = 0,
                                    revoked_at = SYSUTCDATETIME(),
                                    revoked_by_user_id = ?,
                                    updated_at = SYSUTCDATETIME()
                                WHERE id = ?
                                """)
                        .params(actorUserId, existingAccOpt.get().id())
                        .update();
            }

            txJdbc.sql("""
                            UPDATE dbo.students
                            SET custom_fields_json = CASE
                                    WHEN custom_fields_json IS NOT NULL AND ISJSON(custom_fields_json) = 1
                                    THEN JSON_MODIFY(custom_fields_json, N'$.portalUserId', NULL)
                                    ELSE custom_fields_json
                                END,
                                updated_at = SYSUTCDATETIME()
                            WHERE id = ?
                            """)
                    .param(studentId)
                    .update();

            boolean deactivatedUser = false;
            if (revokedUserId != null && isStrictlyStudentOnlyUnlinkedElsewhere(txJdbc, revokedUserId, studentId)) {
                int updated = txJdbc.sql("""
                                UPDATE dbo.users
                                SET status = N'inactive',
                                    updated_at = SYSUTCDATETIME()
                                WHERE id = ? AND status = N'active'
                                """)
                        .param(revokedUserId)
                        .update();
                deactivatedUser = updated > 0;
            }
            return new RevokeTxOutcome(true, revokedUserId, deactivatedUser, null);
        });

        if (!txOutcome.ok()) {
            return RevokeResult.failed(studentId, txOutcome.problem());
        }

        int purgedSessions = 0;
        if (txOutcome.revokedUserId() != null) {
            purgedSessions = purgeOpsSessionsIfAvailable(explicitTenantSlug, txOutcome.revokedUserId());
        }

        return new RevokeResult(
                true, studentId, txOutcome.revokedUserId(), txOutcome.deactivatedUser(), purgedSessions, null, null);
    }

    // ---- Bulk Preview & Commit -------------------------------------------------------------------------

    /**
     * Dry-run preview for bulk student portal provisioning. Performs full conflict checks without writing any rows.
     */
    public BulkStudentPortalPreview previewBulkProvision(
            DataSource ds,
            long actorUserId,
            Long schoolId,
            String gradeLevel,
            String emailPattern,
            Map<Long, String> explicitOverrides) {
        Objects.requireNonNull(ds, "ds");
        SchoolScope scope = access.requireManageScope(ds, actorUserId, schoolId);
        String cleanGrade = normalizeBlankToNull(gradeLevel);
        String pattern = normalizeBlankToNull(emailPattern);
        if (pattern == null) {
            pattern = DEFAULT_EMAIL_PATTERN;
        }
        Map<Long, String> overrides = explicitOverrides == null ? Map.of() : explicitOverrides;

        JdbcClient jdbc = JdbcClient.create(ds);

        record CandidateRow(
                long studentId,
                String sisId,
                String firstName,
                String lastName,
                String preferredFirstName,
                String gradeLevel,
                Integer graduationCohortYear,
                long schoolId,
                String schoolName,
                String status,
                Long accountId,
                Long accountUserId,
                String accountEmail,
                boolean accountEnabled,
                String accountUserStatus) {}

        List<CandidateRow> allCandidates = jdbc.sql("""
                        SELECT s.id AS student_id,
                               s.sis_id,
                               s.first_name,
                               s.last_name,
                               s.preferred_first_name,
                               s.grade_level,
                               s.graduation_cohort_year,
                               s.school_id,
                               sc.name AS school_name,
                               s.status,
                               spa.id AS account_id,
                               spa.user_id AS account_user_id,
                               spa.email AS account_email,
                               spa.enabled AS account_enabled,
                               u.status AS account_user_status
                        FROM dbo.students AS s
                        JOIN dbo.schools AS sc ON sc.id = s.school_id
                        LEFT JOIN dbo.student_portal_accounts AS spa ON spa.student_id = s.id
                        LEFT JOIN dbo.users AS u ON u.id = spa.user_id
                        WHERE s.status = N'active'
                        ORDER BY sc.name, s.grade_level, s.last_name, s.first_name, s.id
                        """)
                .query((rs, n) -> {
                    Integer gradYear = rs.getObject("graduation_cohort_year") == null
                            ? null
                            : rs.getInt("graduation_cohort_year");
                    boolean hasAcc = rs.getObject("account_id") != null;
                    return new CandidateRow(
                            rs.getLong("student_id"),
                            rs.getString("sis_id"),
                            rs.getString("first_name"),
                            rs.getString("last_name"),
                            rs.getString("preferred_first_name"),
                            rs.getString("grade_level"),
                            gradYear,
                            rs.getLong("school_id"),
                            rs.getString("school_name"),
                            rs.getString("status"),
                            nullableLong(rs, "account_id"),
                            nullableLong(rs, "account_user_id"),
                            rs.getString("account_email"),
                            hasAcc && rs.getBoolean("account_enabled"),
                            rs.getString("account_user_status"));
                })
                .list();

        List<CandidateRow> matched = allCandidates.stream()
                .filter(c -> scope.covers(c.schoolId()))
                .filter(c -> schoolId == null || schoolId.equals(c.schoolId()))
                .filter(c -> cleanGrade == null || cleanGrade.equalsIgnoreCase(c.gradeLevel()))
                .limit(MAX_BULK_ROWS)
                .toList();

        // Precompute emails and count intra-batch collisions across non-already-enabled students
        Map<Long, String> proposedEmails = new LinkedHashMap<>();
        Map<String, Integer> proposedCounts = new HashMap<>();
        for (CandidateRow c : matched) {
            boolean alreadyEnabled = c.accountId() != null
                    && c.accountEnabled()
                    && "active".equalsIgnoreCase(c.accountUserStatus());
            if (alreadyEnabled) {
                proposedEmails.put(c.studentId(), c.accountEmail());
                continue;
            }
            String rawProposed = overrides.containsKey(c.studentId())
                    ? overrides.get(c.studentId())
                    : expandEmailPattern(pattern, c.sisId(), c.firstName(), c.lastName(), c.graduationCohortYear());
            Optional<String> normalized = OutreachDestinationNormalizer.normalizeEmail(rawProposed);
            String emailValue = normalized.orElse(rawProposed == null ? "" : rawProposed.trim());
            proposedEmails.put(c.studentId(), emailValue);
            if (normalized.isPresent()) {
                proposedCounts.merge(normalized.get(), 1, Integer::sum);
            }
        }

        // Load lookup indices for conflict detection in batch
        ConflictDirectory directory = loadConflictDirectory(jdbc);

        List<BulkStudentPortalPreviewRow> rows = new ArrayList<>(matched.size());
        int readyCount = 0;
        int alreadyEnabledCount = 0;
        int conflictCount = 0;
        int invalidCount = 0;

        for (CandidateRow c : matched) {
            String displayName = formatStudentDisplayName(c.preferredFirstName(), c.firstName(), c.lastName());
            String proposed = proposedEmails.getOrDefault(c.studentId(), "");

            if (!"active".equalsIgnoreCase(c.status())) {
                invalidCount++;
                rows.add(new BulkStudentPortalPreviewRow(
                        c.studentId(), c.sisId(), displayName, c.gradeLevel(),
                        c.schoolId(), c.schoolName(), proposed,
                        BULK_STATUS_INACTIVE_STUDENT, "Student record is not active."));
                continue;
            }

            boolean alreadyEnabled = c.accountId() != null
                    && c.accountEnabled()
                    && "active".equalsIgnoreCase(c.accountUserStatus());
            if (alreadyEnabled) {
                alreadyEnabledCount++;
                rows.add(new BulkStudentPortalPreviewRow(
                        c.studentId(), c.sisId(), displayName, c.gradeLevel(),
                        c.schoolId(), c.schoolName(), c.accountEmail(),
                        BULK_STATUS_ALREADY_ENABLED, "Already enabled."));
                continue;
            }

            Optional<String> normalizedOpt = OutreachDestinationNormalizer.normalizeEmail(proposed);
            if (normalizedOpt.isEmpty()) {
                invalidCount++;
                rows.add(new BulkStudentPortalPreviewRow(
                        c.studentId(), c.sisId(), displayName, c.gradeLevel(),
                        c.schoolId(), c.schoolName(), proposed,
                        BULK_STATUS_INVALID_EMAIL, "Generated email is not a valid email address."));
                continue;
            }
            String email = normalizedOpt.get();

            if (proposedCounts.getOrDefault(email, 0) > 1) {
                conflictCount++;
                rows.add(new BulkStudentPortalPreviewRow(
                        c.studentId(), c.sisId(), displayName, c.gradeLevel(),
                        c.schoolId(), c.schoolName(), email,
                        BULK_STATUS_CONFLICT_OTHER_STUDENT, "Duplicate email generated within this batch."));
                continue;
            }

            BulkConflict conflict = directory.check(email, c.studentId());
            if (conflict != null) {
                conflictCount++;
                rows.add(new BulkStudentPortalPreviewRow(
                        c.studentId(), c.sisId(), displayName, c.gradeLevel(),
                        c.schoolId(), c.schoolName(), email,
                        conflict.status(), conflict.reason()));
                continue;
            }

            readyCount++;
            rows.add(new BulkStudentPortalPreviewRow(
                    c.studentId(), c.sisId(), displayName, c.gradeLevel(),
                    c.schoolId(), c.schoolName(), email,
                    BULK_STATUS_READY, "Ready to provision."));
        }

        return new BulkStudentPortalPreview(
                schoolId,
                cleanGrade,
                pattern,
                matched.size(),
                readyCount,
                alreadyEnabledCount,
                conflictCount,
                invalidCount,
                rows);
    }

    /**
     * Re-validates every candidate via {@link #previewBulkProvision} and provisions all {@code ready} rows,
     * cleanly skipping already-enabled and conflicted students.
     */
    public BulkStudentPortalCommitResult bulkProvisionStudents(
            DataSource ds,
            long actorUserId,
            Long schoolId,
            String gradeLevel,
            String emailPattern,
            Map<Long, String> explicitOverrides,
            boolean sendEmails) {
        BulkStudentPortalPreview preview = previewBulkProvision(
                ds, actorUserId, schoolId, gradeLevel, emailPattern, explicitOverrides);

        int provisioned = 0;
        int skippedAlreadyEnabled = 0;
        int skippedConflict = 0;
        int emailsSent = 0;
        int emailsSkipped = 0;
        List<BulkStudentPortalPreviewRow> outcomes = new ArrayList<>(preview.rows().size());

        for (BulkStudentPortalPreviewRow row : preview.rows()) {
            if (BULK_STATUS_ALREADY_ENABLED.equals(row.status())) {
                skippedAlreadyEnabled++;
                outcomes.add(row);
                continue;
            }
            if (!BULK_STATUS_READY.equals(row.status())) {
                skippedConflict++;
                outcomes.add(row);
                continue;
            }

            ProvisionResult result = enableStudentLogin(
                    ds, actorUserId, row.studentId(), row.proposedEmail(), sendEmails);
            if (result.ok()) {
                provisioned++;
                if (sendEmails) {
                    if (result.welcomeEmailSent()) {
                        emailsSent++;
                    } else {
                        emailsSkipped++;
                    }
                }
                outcomes.add(new BulkStudentPortalPreviewRow(
                        row.studentId(), row.sisId(), row.displayName(), row.gradeLevel(),
                        row.schoolId(), row.schoolName(), result.email(),
                        BULK_STATUS_ALREADY_ENABLED, "Provisioned."));
            } else {
                skippedConflict++;
                outcomes.add(new BulkStudentPortalPreviewRow(
                        row.studentId(), row.sisId(), row.displayName(), row.gradeLevel(),
                        row.schoolId(), row.schoolName(), row.proposedEmail(),
                        BULK_STATUS_CONFLICT_OTHER_STUDENT,
                        result.error() != null ? result.error() : "Could not provision account."));
            }
        }

        return new BulkStudentPortalCommitResult(
                provisioned, skippedAlreadyEnabled, skippedConflict, emailsSent, emailsSkipped, outcomes);
    }

    /**
     * Parses pasted {@code sis_id,email} override lines (comma or tab separated) and resolves them to
     * {@code studentId -> rawEmail} for students visible in the district.
     */
    public Map<Long, String> parseSisIdOverrides(DataSource ds, String rawOverrideText) {
        Objects.requireNonNull(ds, "ds");
        if (rawOverrideText == null || rawOverrideText.isBlank()) {
            return Map.of();
        }
        Map<String, String> bySisId = new LinkedHashMap<>();
        for (String line : rawOverrideText.split("\\R")) {
            String trimmed = line.trim();
            if (trimmed.isEmpty() || trimmed.startsWith("#")) {
                continue;
            }
            String[] parts = trimmed.split("[,\\t]", 2);
            if (parts.length < 2) {
                continue;
            }
            String sisId = parts[0].trim();
            String email = parts[1].trim();
            if (!sisId.isEmpty() && !email.isEmpty()) {
                bySisId.put(sisId.toLowerCase(Locale.ROOT), email);
            }
            if (bySisId.size() >= MAX_BULK_ROWS) {
                break;
            }
        }
        if (bySisId.isEmpty()) {
            return Map.of();
        }

        JdbcClient jdbc = JdbcClient.create(ds);
        Map<Long, String> resolved = new LinkedHashMap<>();
        jdbc.sql("SELECT id, sis_id FROM dbo.students")
                .query((rs, n) -> {
                    long id = rs.getLong("id");
                    String sis = rs.getString("sis_id");
                    if (sis != null) {
                        String overrideEmail = bySisId.get(sis.trim().toLowerCase(Locale.ROOT));
                        if (overrideEmail != null) {
                            resolved.put(id, overrideEmail);
                        }
                    }
                    return null;
                })
                .list();
        return Map.copyOf(resolved);
    }

    /** Expands an email pattern for a student record, sanitizing local-part tokens to RFC-safe ASCII. */
    public static String expandEmailPattern(
            String pattern, String sisId, String firstName, String lastName, Integer gradYear) {
        String effective = (pattern == null || pattern.isBlank()) ? DEFAULT_EMAIL_PATTERN : pattern.trim();
        String safeSis = sanitizeLocalToken(sisId);
        String safeFirst = sanitizeLocalToken(firstName);
        String safeLast = sanitizeLocalToken(lastName);
        String firstInitial = safeFirst.isEmpty() ? "" : safeFirst.substring(0, 1);
        String gradText = gradYear == null ? "" : Integer.toString(gradYear);

        Matcher matcher = TOKEN_PATTERN.matcher(effective);
        StringBuilder out = new StringBuilder();
        while (matcher.find()) {
            String token = matcher.group(1).toLowerCase(Locale.ROOT);
            String replacement = switch (token) {
                case "sis_id" -> safeSis;
                case "first", "first_lower" -> safeFirst;
                case "last", "last_lower" -> safeLast;
                case "first_initial" -> firstInitial;
                case "grad_year" -> gradText;
                default -> "";
            };
            matcher.appendReplacement(out, Matcher.quoteReplacement(replacement));
        }
        matcher.appendTail(out);

        String candidate = out.toString().trim().toLowerCase(Locale.ROOT);
        int at = candidate.indexOf('@');
        if (at <= 0) {
            return candidate;
        }
        String local = REPEATED_DOTS.matcher(candidate.substring(0, at)).replaceAll(".");
        while (local.startsWith(".")) {
            local = local.substring(1);
        }
        while (local.endsWith(".")) {
            local = local.substring(0, local.length() - 1);
        }
        String domain = candidate.substring(at + 1).trim();
        return local + "@" + domain;
    }

    /** Computes a deterministic sample output for the UI pattern helper (zero real student PII). */
    public static String sampleEmailForPattern(String emailPattern) {
        return expandEmailPattern(emailPattern, "100421", "Alex", "Rivera", 2028);
    }

    // ---- Internal Helpers ------------------------------------------------------------------------------

    private WelcomeDispatchResult dispatchWelcomeEmail(
            DataSource ds,
            JdbcClient jdbc,
            long actorUserId,
            long studentId,
            String email,
            String authMode,
            String studentFirstName,
            String schoolName) {
        if (!isEmailDeliveryAvailable()) {
            return new WelcomeDispatchResult(
                    false, "Email relay is not configured; account enabled without sending a welcome email.");
        }
        String districtName = jdbc.sql("SELECT TOP (1) name FROM dbo.districts ORDER BY id ASC")
                .query(String.class)
                .optional()
                .orElse("Your school district");
        String greetingName = (studentFirstName == null || studentFirstName.isBlank()) ? "Student" : studentFirstName.trim();
        String schoolLabel = (schoolName == null || schoolName.isBlank()) ? districtName : schoolName.trim();
        String signInMethod = AUTH_MODE_OIDC_SSO.equals(authMode)
                ? "Sign in with your school single sign-on account (OIDC SSO) using " + email + "."
                : "Sign in at /portal using " + email + " and request a 6-digit email verification code.";

        String subject = districtName + " Student Portal access is ready";
        String body = "Hello " + greetingName + ",\n\n"
                + "Your Student Portal account for " + schoolLabel + " is now enabled.\n\n"
                + signInMethod + "\n\n"
                + "If you have trouble signing in, contact your school front desk.";

        try {
            OutreachSendResult sendResult = emailSender.sendEmail(new OutreachSendRequest(
                    0L, 0L, OutreachChannel.EMAIL, email, subject, body, false));
            if (sendResult != null && sendResult.sent()) {
                inAuditedLockTx(ds, actorUserId, "student-portal:" + studentId, txJdbc -> {
                    txJdbc.sql("""
                                    UPDATE dbo.student_portal_accounts
                                    SET last_invite_sent_at = SYSUTCDATETIME(),
                                        updated_at = SYSUTCDATETIME()
                                    WHERE student_id = ?
                                    """)
                            .param(studentId)
                            .update();
                    return null;
                });
                return new WelcomeDispatchResult(true, "Welcome email sent.");
            }
            String errCode = sendResult == null ? "delivery_failed" : sendResult.errorCode();
            log.warn("Student portal welcome email not delivered for studentId={} (code={})", studentId, errCode);
            return new WelcomeDispatchResult(false, "Account enabled, but welcome email could not be delivered (" + errCode + ").");
        } catch (RuntimeException ex) {
            log.warn("Student portal welcome email threw an exception for studentId={}", studentId, ex);
            return new WelcomeDispatchResult(false, "Account enabled, but welcome email relay returned an error.");
        }
    }

    private int purgeOpsSessionsIfAvailable(String explicitTenantSlug, long revokedUserId) {
        if (opsDataSourceProvider == null) {
            return 0;
        }
        String slug = normalizeBlankToNull(explicitTenantSlug);
        if (slug == null) {
            slug = TenantContext.current().map(TenantDescriptor::slug).orElse(null);
        }
        if (slug == null) {
            return 0;
        }
        String principalIndex = slug + ":" + revokedUserId;
        try {
            DataSource opsDs = opsDataSourceProvider.opsDataSource();
            return JdbcClient.create(opsDs)
                    .sql("DELETE FROM dbo.spring_session WHERE principal_name = ?")
                    .param(principalIndex)
                    .update();
        } catch (RuntimeException ex) {
            log.warn("Could not purge Spring Sessions from ops database for principal index {}", principalIndex, ex);
            return 0;
        }
    }

    private String resolveAuthMode(DataSource ds, JdbcClient jdbc, Long userId, String email) {
        if (email == null || email.isBlank()) {
            return AUTH_MODE_EMAIL_OTP;
        }
        String normalized = email.trim().toLowerCase(Locale.ROOT);
        if (isDomainInSet(normalized, loadEnabledOidcDomains(jdbc))) {
            return AUTH_MODE_OIDC_SSO;
        }
        if (userId != null) {
            Integer oidcCount = jdbc.sql("""
                            SELECT COUNT(*) FROM dbo.auth_identities
                            WHERE user_id = ? AND provider = N'oidc'
                            """)
                    .param(userId)
                    .query(Integer.class)
                    .single();
            if (oidcCount != null && oidcCount > 0) {
                return AUTH_MODE_OIDC_SSO;
            }
            if (authIdentities.isEmailOtpForbidden(ds, userId, normalized)) {
                return AUTH_MODE_OIDC_SSO;
            }
        }
        return AUTH_MODE_EMAIL_OTP;
    }

    private Problem checkUserCrossWiring(JdbcClient jdbc, long userId, long targetStudentId) {
        Integer activeStaffRoles = jdbc.sql("""
                        SELECT COUNT(*) FROM dbo.user_role_assignments
                        WHERE user_id = ? AND active = 1
                        """)
                .param(userId)
                .query(Integer.class)
                .single();
        if (activeStaffRoles != null && activeStaffRoles > 0) {
            return Problem.of("email",
                    "Cannot enable login: this email address belongs to an active staff account.");
        }

        Integer staffProfiles = jdbc.sql("SELECT COUNT(*) FROM dbo.staff_profiles WHERE user_id = ?")
                .param(userId)
                .query(Integer.class)
                .single();
        if (staffProfiles != null && staffProfiles > 0) {
            return Problem.of("email",
                    "Cannot enable login: this email address belongs to a staff profile.");
        }

        Integer localIdentities = jdbc.sql("""
                        SELECT COUNT(*) FROM dbo.auth_identities
                        WHERE user_id = ? AND provider = N'local'
                        """)
                .param(userId)
                .query(Integer.class)
                .single();
        if (localIdentities != null && localIdentities > 0) {
            return Problem.of("email",
                    "Cannot enable login: this email address belongs to a protected local account.");
        }

        Integer linkedGuardians = jdbc.sql("SELECT COUNT(*) FROM dbo.guardians WHERE user_id = ?")
                .param(userId)
                .query(Integer.class)
                .single();
        if (linkedGuardians != null && linkedGuardians > 0) {
            return Problem.of("email",
                    "Cannot enable login: this email address is already assigned to a guardian account.");
        }

        Integer otherSpa = jdbc.sql("""
                        SELECT COUNT(*) FROM dbo.student_portal_accounts
                        WHERE user_id = ? AND student_id <> ?
                        """)
                .params(userId, targetStudentId)
                .query(Integer.class)
                .single();
        if (otherSpa != null && otherSpa > 0) {
            return Problem.of("email",
                    "Cannot enable login: this email address is already assigned to another student account.");
        }

        Integer otherCustomField = jdbc.sql("""
                        SELECT COUNT(*) FROM dbo.students
                        WHERE id <> ?
                          AND status = N'active'
                          AND TRY_CAST(JSON_VALUE(custom_fields_json, N'$.portalUserId') AS BIGINT) = ?
                        """)
                .params(targetStudentId, userId)
                .query(Integer.class)
                .single();
        if (otherCustomField != null && otherCustomField > 0) {
            return Problem.of("email",
                    "Cannot enable login: this email address is already assigned to another student account.");
        }

        return null;
    }

    private boolean isStrictlyStudentOnlyUnlinkedElsewhere(JdbcClient jdbc, long userId, long revokedStudentId) {
        Integer staffRoles = jdbc.sql("SELECT COUNT(*) FROM dbo.user_role_assignments WHERE user_id = ? AND active = 1")
                .param(userId).query(Integer.class).single();
        if (staffRoles != null && staffRoles > 0) {
            return false;
        }
        Integer staffProfiles = jdbc.sql("SELECT COUNT(*) FROM dbo.staff_profiles WHERE user_id = ?")
                .param(userId).query(Integer.class).single();
        if (staffProfiles != null && staffProfiles > 0) {
            return false;
        }
        Integer localAuth = jdbc.sql("SELECT COUNT(*) FROM dbo.auth_identities WHERE user_id = ? AND provider = N'local'")
                .param(userId).query(Integer.class).single();
        if (localAuth != null && localAuth > 0) {
            return false;
        }
        Integer guardians = jdbc.sql("SELECT COUNT(*) FROM dbo.guardians WHERE user_id = ?")
                .param(userId).query(Integer.class).single();
        if (guardians != null && guardians > 0) {
            return false;
        }
        Integer otherSpa = jdbc.sql("SELECT COUNT(*) FROM dbo.student_portal_accounts WHERE user_id = ? AND student_id <> ? AND enabled = 1")
                .params(userId, revokedStudentId).query(Integer.class).single();
        if (otherSpa != null && otherSpa > 0) {
            return false;
        }
        Integer otherStudents = jdbc.sql("""
                        SELECT COUNT(*) FROM dbo.students
                        WHERE id <> ?
                          AND status = N'active'
                          AND TRY_CAST(JSON_VALUE(custom_fields_json, N'$.portalUserId') AS BIGINT) = ?
                        """)
                .params(revokedStudentId, userId).query(Integer.class).single();
        return otherStudents == null || otherStudents == 0;
    }

    private ConflictDirectory loadConflictDirectory(JdbcClient jdbc) {
        Map<String, Long> emailToUserId = new HashMap<>();
        jdbc.sql("SELECT id, email FROM dbo.users")
                .query((rs, n) -> {
                    String em = rs.getString("email");
                    if (em != null) {
                        emailToUserId.put(em.trim().toLowerCase(Locale.ROOT), rs.getLong("id"));
                    }
                    return null;
                })
                .list();

        Set<Long> staffUserIds = new LinkedHashSet<>(jdbc.sql("""
                        SELECT user_id FROM dbo.user_role_assignments WHERE active = 1
                        UNION
                        SELECT user_id FROM dbo.staff_profiles
                        UNION
                        SELECT user_id FROM dbo.auth_identities WHERE provider = N'local'
                        """)
                .query(Long.class)
                .list());

        Set<Long> guardianUserIds = new LinkedHashSet<>(jdbc.sql("""
                        SELECT user_id FROM dbo.guardians WHERE user_id IS NOT NULL
                        """)
                .query(Long.class)
                .list());

        Set<String> activeGuardianEmails = new LinkedHashSet<>();
        jdbc.sql("""
                        SELECT DISTINCT g.email
                        FROM dbo.guardians AS g
                        JOIN dbo.student_guardians AS sg ON sg.guardian_id = g.id AND sg.ended_at IS NULL
                        WHERE g.email IS NOT NULL AND LTRIM(RTRIM(g.email)) <> N''
                        """)
                .query((rs, n) -> {
                    activeGuardianEmails.add(rs.getString(1).trim().toLowerCase(Locale.ROOT));
                    return null;
                })
                .list();

        Map<Long, Long> userIdToStudentId = new HashMap<>();
        jdbc.sql("SELECT user_id, student_id FROM dbo.student_portal_accounts")
                .query((rs, n) -> {
                    userIdToStudentId.put(rs.getLong("user_id"), rs.getLong("student_id"));
                    return null;
                })
                .list();
        jdbc.sql("""
                        SELECT id AS student_id,
                               TRY_CAST(JSON_VALUE(custom_fields_json, N'$.portalUserId') AS BIGINT) AS portal_user_id
                        FROM dbo.students
                        WHERE status = N'active'
                          AND TRY_CAST(JSON_VALUE(custom_fields_json, N'$.portalUserId') AS BIGINT) IS NOT NULL
                        """)
                .query((rs, n) -> {
                    userIdToStudentId.putIfAbsent(rs.getLong("portal_user_id"), rs.getLong("student_id"));
                    return null;
                })
                .list();

        return new ConflictDirectory(
                emailToUserId, staffUserIds, guardianUserIds, activeGuardianEmails, userIdToStudentId);
    }

    private <T> T inAuditedDualLockTx(
            DataSource ds, long actorUserId, String lockOne, String lockTwo, Function<JdbcClient, T> work) {
        TransactionTemplate tx = new TransactionTemplate(new DataSourceTransactionManager(ds));
        return tx.execute(status -> appLockService.withTransactionLock(
                ds, lockOne, LOCK_TIMEOUT_SECONDS,
                ignored1 -> appLockService.withTransactionLock(
                        ds, lockTwo, LOCK_TIMEOUT_SECONDS,
                        jdbc -> runAsActor(ds, actorUserId, () -> work.apply(jdbc)))));
    }

    private <T> T inAuditedLockTx(
            DataSource ds, long actorUserId, String lockKey, Function<JdbcClient, T> work) {
        TransactionTemplate tx = new TransactionTemplate(new DataSourceTransactionManager(ds));
        return tx.execute(status -> appLockService.withTransactionLock(
                ds, lockKey, LOCK_TIMEOUT_SECONDS,
                jdbc -> runAsActor(ds, actorUserId, () -> work.apply(jdbc))));
    }

    private static <T> T runAsActor(DataSource ds, long actorUserId, java.util.function.Supplier<T> work) {
        try {
            return new ActorContextConnection(ds).callAs(actorUserId, conn -> work.get());
        } catch (SQLException e) {
            throw new UncategorizedSQLException("Audited student portal account write", null, e);
        }
    }

    private static Optional<StudentBasicRow> loadStudentBasic(JdbcClient jdbc, long studentId) {
        return jdbc.sql("""
                        SELECT s.id, s.sis_id, s.first_name, s.last_name, s.preferred_first_name,
                               s.grade_level, s.status, s.school_id, sc.name AS school_name
                        FROM dbo.students AS s
                        JOIN dbo.schools AS sc ON sc.id = s.school_id
                        WHERE s.id = ?
                        """)
                .param(studentId)
                .query((rs, n) -> new StudentBasicRow(
                        rs.getLong("id"),
                        rs.getString("sis_id"),
                        rs.getString("first_name"),
                        rs.getString("last_name"),
                        rs.getString("preferred_first_name"),
                        rs.getString("grade_level"),
                        rs.getString("status"),
                        rs.getLong("school_id"),
                        rs.getString("school_name")))
                .optional();
    }

    private static Optional<ExistingAccountRow> loadAccountByStudentId(JdbcClient jdbc, long studentId) {
        return jdbc.sql("""
                        SELECT id, student_id, user_id, email, enabled
                        FROM dbo.student_portal_accounts
                        WHERE student_id = ?
                        """)
                .param(studentId)
                .query((rs, n) -> new ExistingAccountRow(
                        rs.getLong("id"),
                        rs.getLong("student_id"),
                        rs.getLong("user_id"),
                        rs.getString("email"),
                        rs.getBoolean("enabled")))
                .optional();
    }

    private static Optional<ExistingUserRow> findUserByEmail(JdbcClient jdbc, String email) {
        return jdbc.sql("SELECT id, email, status FROM dbo.users WHERE email = ?")
                .param(email)
                .query((rs, n) -> new ExistingUserRow(rs.getLong("id"), rs.getString("email"), rs.getString("status")))
                .optional();
    }

    private static Set<String> loadEnabledOidcDomains(JdbcClient jdbc) {
        List<String> lists = jdbc.sql("SELECT allowed_email_domains FROM dbo.district_oidc_configs WHERE enabled = 1")
                .query((rs, n) -> rs.getString(1))
                .list();
        Set<String> domains = new LinkedHashSet<>();
        for (String csv : lists) {
            if (csv == null || csv.isBlank()) {
                continue;
            }
            Arrays.stream(csv.split(","))
                    .map(s -> s.trim().toLowerCase(Locale.ROOT))
                    .filter(s -> !s.isEmpty())
                    .forEach(domains::add);
        }
        return domains;
    }

    private static boolean isDomainInSet(String email, Set<String> domains) {
        if (email == null || domains.isEmpty()) {
            return false;
        }
        int at = email.lastIndexOf('@');
        if (at <= 0 || at >= email.length() - 1) {
            return false;
        }
        String domain = email.substring(at + 1).trim().toLowerCase(Locale.ROOT);
        return domains.contains(domain);
    }

    private static String sanitizeLocalToken(String raw) {
        if (raw == null || raw.isBlank()) {
            return "";
        }
        String decomposed = Normalizer.normalize(raw.trim(), Normalizer.Form.NFD);
        String ascii = COMBINING_MARKS.matcher(decomposed).replaceAll("").toLowerCase(Locale.ROOT);
        return DISALLOWED_LOCAL_CHARS.matcher(ascii).replaceAll("");
    }

    private static String formatStudentDisplayName(String preferred, String first, String last) {
        String given = firstNonBlank(preferred, first);
        String combined = ((given == null ? "" : given) + " " + (last == null ? "" : last.trim())).trim();
        return combined.isEmpty() ? "Student" : combined;
    }

    private static String firstNonBlank(String a, String b) {
        String cleanA = normalizeBlankToNull(a);
        return cleanA != null ? cleanA : normalizeBlankToNull(b);
    }

    private static String normalizeBlankToNull(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    private static String sha256Hex(String value) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(md.digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    private static Long nullableLong(java.sql.ResultSet rs, String col) throws SQLException {
        long v = rs.getLong(col);
        return rs.wasNull() ? null : v;
    }

    private static Long nullableLong(java.sql.ResultSet rs, int colIndex) throws SQLException {
        long v = rs.getLong(colIndex);
        return rs.wasNull() ? null : v;
    }

    private static Instant toInstant(Timestamp ts) {
        return ts == null ? null : ts.toInstant();
    }

    // ---- Internal records ------------------------------------------------------------------------------

    private record WelcomeDispatchResult(boolean sent, String note) {}

    private record StudentBasicRow(
            long id,
            String sisId,
            String firstName,
            String lastName,
            String preferredFirstName,
            String gradeLevel,
            String status,
            long schoolId,
            String schoolName) {}

    private record ExistingAccountRow(long id, long studentId, long userId, String email, boolean enabled) {}

    private record ExistingUserRow(long id, String email, String status) {}

    private record RawStudentStatusRow(
            long studentId,
            String sisId,
            String firstName,
            String lastName,
            String preferredFirstName,
            String gradeLevel,
            long schoolId,
            String schoolName,
            String studentStatus,
            Long legacyPortalUserId,
            Long accountId,
            Long spaUserId,
            String spaEmail,
            boolean spaEnabled,
            Instant provisionedAt,
            String provisionedByName,
            Instant revokedAt,
            String revokedByName,
            Instant lastInviteSentAt,
            String userStatus,
            String userEmail,
            String legacyUserStatus,
            String legacyUserEmail) {}

    private record BulkConflict(String status, String reason) {}

    private record ConflictDirectory(
            Map<String, Long> emailToUserId,
            Set<Long> staffUserIds,
            Set<Long> guardianUserIds,
            Set<String> activeGuardianEmails,
            Map<Long, Long> userIdToStudentId) {

        BulkConflict check(String normalizedEmail, long candidateStudentId) {
            if (activeGuardianEmails.contains(normalizedEmail)) {
                return new BulkConflict(BULK_STATUS_CONFLICT_GUARDIAN, "Used by a guardian record.");
            }
            Long existingUserId = emailToUserId.get(normalizedEmail);
            if (existingUserId == null) {
                return null;
            }
            if (staffUserIds.contains(existingUserId)) {
                return new BulkConflict(BULK_STATUS_CONFLICT_STAFF, "Used by an active staff account.");
            }
            if (guardianUserIds.contains(existingUserId)) {
                return new BulkConflict(BULK_STATUS_CONFLICT_GUARDIAN, "Used by a guardian account.");
            }
            Long linkedStudentId = userIdToStudentId.get(existingUserId);
            if (linkedStudentId != null && linkedStudentId.longValue() != candidateStudentId) {
                return new BulkConflict(BULK_STATUS_CONFLICT_OTHER_STUDENT, "Assigned to another student account.");
            }
            return null;
        }
    }
}
