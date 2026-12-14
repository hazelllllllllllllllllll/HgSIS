package org.hydrogen.domain.staff;

import java.security.SecureRandom;
import java.sql.Date;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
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
import java.util.regex.Pattern;
import javax.sql.DataSource;
import org.hydrogen.db.audit.ActorContextConnection;
import org.hydrogen.db.lock.AppLockService;
import org.hydrogen.domain.auth.AuthIdentityRepository;
import org.hydrogen.domain.auth.DirectoryUser;
import org.hydrogen.domain.enrollment.Problem;
import org.hydrogen.domain.enrollment.ServiceResult;
import org.hydrogen.domain.outreach.EmailOutreachSender;
import org.hydrogen.domain.outreach.OutreachChannel;
import org.hydrogen.domain.outreach.OutreachSendRequest;
import org.hydrogen.domain.outreach.OutreachSendResult;
import org.hydrogen.domain.portals.GuardianPortalFlags;
import org.hydrogen.domain.portals.PortalAccessService;
import org.hydrogen.domain.portals.PortalAccessService.IssuedInvitation;
import org.hydrogen.domain.staff.StaffAccessService.StaffScope;
import org.hydrogen.domain.staff.StaffModels.*;
import org.hydrogen.webhooks.oauth.OpaqueTokenGenerator;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.UncategorizedSQLException;
import org.springframework.jdbc.core.SqlParameterValue;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Guardian Portal bulk invitation management, printable letter packet generation, and public anti-enumeration
 * activation/redemption ({@code V041}).
 *
 * <p>Composes {@link PortalAccessService#issueGuardianInvitation} and
 * {@link PortalAccessService#claimGuardianInvitation} without modifying {@link PortalAccessService}.
 * Raw activation codes are NEVER stored in SQL Server (only SHA-256 {@code token_hash}) and NEVER logged.
 */
public final class GuardianInvitationService {

    private static final Logger log = LoggerFactory.getLogger(GuardianInvitationService.class);
    private static final Pattern EMAIL_PATTERN = Pattern.compile("^[^@\\s]{1,64}@[^@\\s]{1,255}$");
    private static final DateTimeFormatter BATCH_DATE = DateTimeFormatter.ofPattern("yyyyMMdd");
    private static final int DEFAULT_EXPIRY_DAYS = 14;
    private static final int MIN_EXPIRY_DAYS = 1;
    private static final int MAX_EXPIRY_DAYS = 30;
    private static final SecureRandom RANDOM = new SecureRandom();

    private final StaffAccessService access;
    private final PortalAccessService portalAccessService;
    private final AuthIdentityRepository authIdentities;
    private final EmailOutreachSender emailSender;
    private final AppLockService appLockService;
    private final Clock clock;
    private final ZoneId districtZone;

    public GuardianInvitationService(
            StaffAccessService access,
            PortalAccessService portalAccessService,
            AuthIdentityRepository authIdentities,
            EmailOutreachSender emailSender,
            AppLockService appLockService,
            Clock clock,
            ZoneId districtZone) {
        this.access = Objects.requireNonNull(access, "access");
        this.portalAccessService = Objects.requireNonNull(portalAccessService, "portalAccessService");
        this.authIdentities = Objects.requireNonNull(authIdentities, "authIdentities");
        this.emailSender = emailSender;
        this.appLockService = appLockService;
        this.clock = Objects.requireNonNull(clock, "clock");
        this.districtZone = Objects.requireNonNull(districtZone, "districtZone");
    }

    public GuardianInvitationService(
            StaffAccessService access,
            PortalAccessService portalAccessService,
            AuthIdentityRepository authIdentities,
            EmailOutreachSender emailSender,
            AppLockService appLockService,
            Clock clock) {
        this(access, portalAccessService, authIdentities, emailSender, appLockService, clock, ZoneId.of("America/Detroit"));
    }

    // ---- Queries & KPI summary -------------------------------------------------------------------------

    public List<SchoolOption> listAccessibleSchools(DataSource ds, long actorUserId) {
        StaffScope scope = access.requireInvitationsManage(ds, actorUserId, null);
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

    public InvitationSummaryCounts summarizeCounts(DataSource ds, long actorUserId, Long schoolId) {
        Objects.requireNonNull(ds, "ds");
        StaffScope scope = access.requireInvitationsManage(ds, actorUserId, schoolId);
        List<UnlinkedGuardianTarget> unlinked = listUnlinkedGuardiansInternal(ds, scope, schoolId, null, null);
        Set<Long> unlinkedGuardianIds = new LinkedHashSet<>();
        for (UnlinkedGuardianTarget t : unlinked) {
            unlinkedGuardianIds.add(t.guardianId());
        }

        JdbcClient jdbc = JdbcClient.create(ds);
        Instant now = clock.instant();
        List<GuardianInvitationRow> allInvites = listInvitationsInternal(jdbc, scope, new InvitationFilter("", schoolId, "", "", "", ""));
        int pending = 0;
        int redeemed = 0;
        int expiredOrRevoked = 0;
        for (GuardianInvitationRow inv : allInvites) {
            if ("claimed".equals(inv.status())) {
                redeemed++;
            } else if (inv.isPendingAndActive(now)) {
                pending++;
            } else {
                expiredOrRevoked++;
            }
        }
        return new InvitationSummaryCounts(unlinkedGuardianIds.size(), pending, redeemed, expiredOrRevoked);
    }

    public List<GuardianInvitationRow> listInvitations(DataSource ds, long actorUserId, InvitationFilter rawFilter) {
        Objects.requireNonNull(ds, "ds");
        InvitationFilter filter = rawFilter == null ? InvitationFilter.all() : rawFilter;
        StaffScope scope = access.requireInvitationsManage(ds, actorUserId, filter.schoolId());
        return listInvitationsInternal(JdbcClient.create(ds), scope, filter);
    }

    public List<UnlinkedGuardianTarget> listUnlinkedGuardians(
            DataSource ds, long actorUserId, Long schoolId, String gradeLevel) {
        Objects.requireNonNull(ds, "ds");
        StaffScope scope = access.requireInvitationsManage(ds, actorUserId, schoolId);
        return listUnlinkedGuardiansInternal(ds, scope, schoolId, gradeLevel, null);
    }

    // ---- Bulk issuance, resend & revoke ----------------------------------------------------------------

    public ServiceResult<BulkInvitationResult> generateBulkInvitations(
            DataSource ds, long actorUserId, BulkInvitationCommand cmd) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(cmd, "cmd");
        StaffScope scope = access.requireInvitationsManage(ds, actorUserId, cmd.schoolId());

        String channel = normalizeBlankToNull(cmd.deliveryChannel());
        if (channel == null) {
            channel = "email";
        } else {
            channel = channel.toLowerCase(Locale.ROOT);
        }
        if (!StaffModels.VALID_DELIVERY_CHANNELS.contains(channel)) {
            return ServiceResult.failed("deliveryChannel", "Select a valid delivery channel (email, print letter, or both).");
        }
        int expiryDays = cmd.expiryDays() <= 0 ? DEFAULT_EXPIRY_DAYS : cmd.expiryDays();
        if (expiryDays < MIN_EXPIRY_DAYS || expiryDays > MAX_EXPIRY_DAYS) {
            return ServiceResult.failed("expiryDays", "Code expiration must be between 1 and 30 days.");
        }

        List<UnlinkedGuardianTarget> targets;
        if (!cmd.explicitTargets().isEmpty()) {
            targets = resolveExplicitTargets(ds, scope, cmd.explicitTargets());
        } else {
            targets = listUnlinkedGuardiansInternal(ds, scope, cmd.schoolId(), cmd.gradeLevel(), cmd.studentSisId());
        }
        if (targets.isEmpty()) {
            return ServiceResult.failed("", "No eligible unlinked guardians matched your selection.");
        }

        String batchKey = generateBatchKey();
        Instant now = clock.instant();
        Instant targetExpiry = now.plusSeconds(expiryDays * 86_400L);
        LocalDate expiresOn = LocalDate.ofInstant(targetExpiry, districtZone);
        LocalDate generatedOn = LocalDate.ofInstant(now, districtZone);
        String activationBase = sanitizeActivationUrl(cmd.activationBaseUrl());
        String districtName = normalizeBlankToNull(cmd.districtName());
        if (districtName == null) {
            districtName = loadDistrictName(JdbcClient.create(ds));
        }

        List<PrintInvitationLetter> printLetters = new ArrayList<>();
        int issuedCount = 0;
        int emailedCount = 0;
        int skippedEmailCount = 0;

        for (UnlinkedGuardianTarget target : targets) {
            IssuedInvitation issued = issueAndEnrichInvitation(
                    ds, actorUserId, target.studentId(), target.guardianId(), target.schoolId(),
                    target.guardianEmail(), channel, batchKey, targetExpiry);
            issuedCount++;

            if ("email".equals(channel) || "both".equals(channel)) {
                boolean sent = trySendActivationEmail(
                        ds, actorUserId, issued.invitationId(), target, issued.rawToken(), activationBase, expiresOn, districtName);
                if (sent) {
                    emailedCount++;
                } else {
                    skippedEmailCount++;
                }
            }

            printLetters.add(new PrintInvitationLetter(
                    issued.invitationId(),
                    batchKey,
                    districtName,
                    target.schoolName(),
                    target.guardianName(),
                    target.guardianEmail(),
                    target.studentDisplayName(),
                    target.studentSisId(),
                    target.gradeLevel(),
                    activationBase,
                    issued.rawToken(),
                    expiresOn,
                    generatedOn));
        }

        return ServiceResult.ok(new BulkInvitationResult(
                batchKey, issuedCount, emailedCount, skippedEmailCount, printLetters));
    }

    public ServiceResult<PrintInvitationLetter> resendInvitation(
            DataSource ds, long actorUserId, long invitationId, String activationBaseUrl, String districtName) {
        Objects.requireNonNull(ds, "ds");
        JdbcClient jdbc = JdbcClient.create(ds);

        record ExistingInv(
                long id,
                long studentId,
                Long guardianId,
                long schoolId,
                String email,
                String deliveryChannel,
                String studentSisId,
                String studentFirst,
                String studentLast,
                String studentPreferred,
                String gradeLevel,
                String schoolName,
                String guardianFirst,
                String guardianLast,
                String guardianEmail) {}

        Optional<ExistingInv> existingOpt = jdbc.sql("""
                        SELECT gi.id, gi.student_id, gi.guardian_id, gi.school_id, gi.email, gi.delivery_channel,
                               st.sis_id, st.first_name AS st_first, st.last_name AS st_last,
                               st.preferred_first_name AS st_pref, st.grade_level,
                               sc.name AS school_name,
                               g.first_name AS g_first, g.last_name AS g_last, g.email AS g_email
                        FROM dbo.guardian_invitations AS gi
                        JOIN dbo.students AS st ON st.id = gi.student_id
                        JOIN dbo.schools AS sc ON sc.id = gi.school_id
                        LEFT JOIN dbo.guardians AS g ON g.id = gi.guardian_id
                        WHERE gi.id = ?
                        """)
                .param(invitationId)
                .query((rs, n) -> new ExistingInv(
                        rs.getLong("id"),
                        rs.getLong("student_id"),
                        nullableLong(rs, "guardian_id"),
                        rs.getLong("school_id"),
                        rs.getString("email"),
                        rs.getString("delivery_channel"),
                        rs.getString("sis_id"),
                        rs.getString("st_first"),
                        rs.getString("st_last"),
                        rs.getString("st_pref"),
                        rs.getString("grade_level"),
                        rs.getString("school_name"),
                        rs.getString("g_first"),
                        rs.getString("g_last"),
                        rs.getString("g_email")))
                .optional();

        if (existingOpt.isEmpty()) {
            return ServiceResult.failed("invitationId", "Guardian invitation was not found.");
        }
        ExistingInv inv = existingOpt.get();
        access.requireInvitationsManage(ds, actorUserId, inv.schoolId());
        if (inv.guardianId() == null) {
            return ServiceResult.failed("invitationId", "Invitation is not associated with a guardian record.");
        }

        // Revoke old invitation with actor + timestamp before issuing fresh token
        inAuditedTx(ds, actorUserId, txJdbc -> {
            txJdbc.sql("""
                            UPDATE dbo.guardian_invitations
                            SET status = N'revoked',
                                revoked_at = SYSUTCDATETIME(),
                                revoked_by_user_id = ?,
                                updated_at = SYSUTCDATETIME()
                            WHERE id = ? AND status = N'pending'
                            """)
                    .params(actorUserId, invitationId)
                    .update();
            return null;
        });

        String channel = StaffModels.VALID_DELIVERY_CHANNELS.contains(inv.deliveryChannel())
                ? inv.deliveryChannel() : "email";
        String batchKey = generateBatchKey();
        Instant now = clock.instant();
        Instant targetExpiry = now.plusSeconds(DEFAULT_EXPIRY_DAYS * 86_400L);
        LocalDate expiresOn = LocalDate.ofInstant(targetExpiry, districtZone);
        LocalDate generatedOn = LocalDate.ofInstant(now, districtZone);
        String effectiveEmail = firstNonBlank(inv.email(), inv.guardianEmail());

        IssuedInvitation fresh = issueAndEnrichInvitation(
                ds, actorUserId, inv.studentId(), inv.guardianId(), inv.schoolId(),
                effectiveEmail, channel, batchKey, targetExpiry);

        String resolvedDistrict = normalizeBlankToNull(districtName);
        if (resolvedDistrict == null) {
            resolvedDistrict = loadDistrictName(jdbc);
        }
        String activationBase = sanitizeActivationUrl(activationBaseUrl);
        String studentName = formatStudentName(inv.studentPreferred(), inv.studentFirst(), inv.studentLast());
        String guardianName = formatGuardianName(inv.guardianFirst(), inv.guardianLast());

        UnlinkedGuardianTarget target = new UnlinkedGuardianTarget(
                inv.studentId(), inv.studentSisId(), studentName, inv.gradeLevel(),
                inv.schoolId(), inv.schoolName(), inv.guardianId(), guardianName, effectiveEmail, null);

        if ("email".equals(channel) || "both".equals(channel)) {
            trySendActivationEmail(
                    ds, actorUserId, fresh.invitationId(), target, fresh.rawToken(), activationBase, expiresOn, resolvedDistrict);
        }

        return ServiceResult.ok(new PrintInvitationLetter(
                fresh.invitationId(),
                batchKey,
                resolvedDistrict,
                inv.schoolName(),
                guardianName,
                effectiveEmail,
                studentName,
                inv.studentSisId(),
                inv.gradeLevel(),
                activationBase,
                fresh.rawToken(),
                expiresOn,
                generatedOn));
    }

    public ServiceResult<Long> revokeInvitation(DataSource ds, long actorUserId, long invitationId) {
        Objects.requireNonNull(ds, "ds");
        JdbcClient pre = JdbcClient.create(ds);
        Optional<Long> schoolOpt = pre.sql("SELECT school_id FROM dbo.guardian_invitations WHERE id = ?")
                .param(invitationId).query(Long.class).optional();
        if (schoolOpt.isEmpty()) {
            return ServiceResult.failed("invitationId", "Guardian invitation was not found.");
        }
        access.requireInvitationsManage(ds, actorUserId, schoolOpt.get());

        return inAuditedTx(ds, actorUserId, jdbc -> {
            int updated = jdbc.sql("""
                            UPDATE dbo.guardian_invitations
                            SET status = N'revoked',
                                revoked_at = SYSUTCDATETIME(),
                                revoked_by_user_id = ?,
                                updated_at = SYSUTCDATETIME()
                            WHERE id = ? AND status = N'pending'
                            """)
                    .params(actorUserId, invitationId)
                    .update();
            if (updated != 1) {
                return ServiceResult.failed("invitationId", "Only pending invitations can be revoked.");
            }
            return ServiceResult.ok(invitationId);
        });
    }

    // ---- Public Redemption Flow (Anti-Enumeration + Anti-Takeover) -------------------------------------

    public RedeemInvitationResult redeemInvitation(DataSource ds, RedeemInvitationCommand cmd) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(cmd, "cmd");
        String rawToken = normalizeBlankToNull(cmd.rawToken());
        if (rawToken == null) {
            return RedeemInvitationResult.invalidOrExpired();
        }
        String tokenHash = OpaqueTokenGenerator.hash(rawToken);
        String lockKey = "portal:activate:" + tokenHash.substring(0, Math.min(24, tokenHash.length()));

        Function<JdbcClient, RedeemInvitationResult> work = jdbc -> executeRedeem(ds, jdbc, cmd, rawToken, tokenHash);
        if (appLockService != null) {
            return appLockService.withTransactionLock(ds, lockKey, 5, work);
        }
        TransactionTemplate tx = new TransactionTemplate(new DataSourceTransactionManager(ds));
        return tx.execute(status -> work.apply(JdbcClient.create(ds)));
    }

    private RedeemInvitationResult executeRedeem(
            DataSource ds,
            JdbcClient jdbc,
            RedeemInvitationCommand cmd,
            String rawToken,
            String tokenHash) {
        Instant now = clock.instant();

        record PendingInvite(
                long invitationId,
                long studentId,
                Long guardianId,
                String inviteEmail,
                LocalDate studentBirthDate,
                String studentLastName,
                Long guardianUserId,
                String guardianFirst,
                String guardianLast,
                String guardianEmail) {}

        Optional<PendingInvite> inviteOpt = jdbc.sql("""
                        SELECT gi.id AS invitation_id,
                               gi.student_id,
                               gi.guardian_id,
                               gi.email AS invite_email,
                               st.birth_date AS student_birth_date,
                               st.last_name AS student_last_name,
                               g.user_id AS guardian_user_id,
                               g.first_name AS guardian_first,
                               g.last_name AS guardian_last,
                               g.email AS guardian_email
                        FROM dbo.guardian_invitations AS gi
                        JOIN dbo.students AS st ON st.id = gi.student_id
                        JOIN dbo.guardians AS g ON g.id = gi.guardian_id
                        WHERE gi.token_hash = ?
                          AND gi.status = N'pending'
                          AND gi.revoked_at IS NULL
                          AND gi.expires_at > ?
                        """)
                .params(tokenHash, Timestamp.from(now))
                .query((rs, n) -> new PendingInvite(
                        rs.getLong("invitation_id"),
                        rs.getLong("student_id"),
                        nullableLong(rs, "guardian_id"),
                        rs.getString("invite_email"),
                        toLocalDate(rs.getDate("student_birth_date")),
                        rs.getString("student_last_name"),
                        nullableLong(rs, "guardian_user_id"),
                        rs.getString("guardian_first"),
                        rs.getString("guardian_last"),
                        rs.getString("guardian_email")))
                .optional();

        if (inviteOpt.isEmpty() || inviteOpt.get().guardianId() == null) {
            return RedeemInvitationResult.invalidOrExpired();
        }
        PendingInvite inv = inviteOpt.get();

        // Step 3: Identity verification check (zero oracle between bad token & bad verification)
        if (inv.studentBirthDate() != null) {
            if (cmd.studentBirthDate() == null || !cmd.studentBirthDate().equals(inv.studentBirthDate())) {
                return RedeemInvitationResult.invalidOrExpired();
            }
        } else {
            String suppliedLast = normalizeBlankToNull(cmd.studentLastName());
            String expectedLast = normalizeBlankToNull(inv.studentLastName());
            if (suppliedLast == null || expectedLast == null || !suppliedLast.equalsIgnoreCase(expectedLast)) {
                return RedeemInvitationResult.invalidOrExpired();
            }
        }

        // Step 4: Target user resolution & hard anti-takeover guard
        boolean alreadySignedIn = false;
        long targetUserId;
        String normalizedEmail;

        if (cmd.alreadySignedInUserId() != null && cmd.alreadySignedInUserId() > 0) {
            Optional<DirectoryUser> signedIn = authIdentities.findActiveUserById(ds, cmd.alreadySignedInUserId());
            if (signedIn.isEmpty()) {
                return RedeemInvitationResult.invalidOrExpired();
            }
            targetUserId = signedIn.get().id();
            normalizedEmail = signedIn.get().email().trim().toLowerCase(Locale.ROOT);
            alreadySignedIn = true;
            if (isTakeoverOrConflict(jdbc, targetUserId, inv.guardianId(), inv.guardianUserId())) {
                return RedeemInvitationResult.accountConflict();
            }
        } else {
            String candidateEmail = firstNonBlank(cmd.guardianEmail(), firstNonBlank(inv.inviteEmail(), inv.guardianEmail()));
            if (candidateEmail == null) {
                return RedeemInvitationResult.invalidOrExpired();
            }
            normalizedEmail = candidateEmail.trim().toLowerCase(Locale.ROOT);
            if (normalizedEmail.length() > 320 || !EMAIL_PATTERN.matcher(normalizedEmail).matches()) {
                return RedeemInvitationResult.invalidOrExpired();
            }

            // Look up ANY user row (active or inactive) with that email
            record ExistingUser(long id, String status) {}
            Optional<ExistingUser> existingUserOpt = jdbc.sql("SELECT id, status FROM dbo.users WHERE email = ?")
                    .param(normalizedEmail)
                    .query((rs, n) -> new ExistingUser(rs.getLong("id"), rs.getString("status")))
                    .optional();

            if (existingUserOpt.isPresent()) {
                ExistingUser existing = existingUserOpt.get();
                if (!"active".equalsIgnoreCase(existing.status())) {
                    return RedeemInvitationResult.accountConflict();
                }
                if (isTakeoverOrConflict(jdbc, existing.id(), inv.guardianId(), inv.guardianUserId())) {
                    return RedeemInvitationResult.accountConflict();
                }
                targetUserId = existing.id();
                ensureEmailOtpIdentity(jdbc, targetUserId, normalizedEmail);
            } else {
                if (inv.guardianUserId() != null) {
                    return RedeemInvitationResult.accountConflict();
                }
                String displayName = formatGuardianName(inv.guardianFirst(), inv.guardianLast());
                targetUserId = jdbc.sql("""
                                INSERT INTO dbo.users (email, display_name, status)
                                VALUES (?, ?, N'active');
                                SELECT CAST(SCOPE_IDENTITY() AS BIGINT);
                                """)
                        .params(normalizedEmail, displayName)
                        .query(Long.class)
                        .single();
                ensureEmailOtpIdentity(jdbc, targetUserId, normalizedEmail);
            }
        }

        // Step 5: Delegate atomic claim + guardians.user_id linking to PortalAccessService
        boolean claimed = portalAccessService.claimGuardianInvitation(ds, rawToken, targetUserId);
        if (!claimed) {
            return RedeemInvitationResult.invalidOrExpired();
        }
        return RedeemInvitationResult.claimed(normalizedEmail, alreadySignedIn, targetUserId);
    }

    private static boolean isTakeoverOrConflict(
            JdbcClient jdbc, long candidateUserId, long targetGuardianId, Long currentGuardianUserId) {
        // 1. Guardian already linked to a different user
        if (currentGuardianUserId != null && currentGuardianUserId.longValue() != candidateUserId) {
            return true;
        }
        // 2. Candidate user holds ANY active staff role assignment
        Integer activeStaffRoles = jdbc.sql("""
                        SELECT COUNT(*)
                        FROM dbo.user_role_assignments
                        WHERE user_id = ?
                          AND active = 1
                          AND (ended_at IS NULL OR ended_at > SYSUTCDATETIME())
                        """)
                .param(candidateUserId)
                .query(Integer.class)
                .single();
        if (activeStaffRoles != null && activeStaffRoles > 0) {
            return true;
        }
        // 3. Candidate user is already linked to a DIFFERENT guardian row
        Integer otherGuardians = jdbc.sql("""
                        SELECT COUNT(*)
                        FROM dbo.guardians
                        WHERE user_id = ? AND id <> ?
                        """)
                .params(candidateUserId, targetGuardianId)
                .query(Integer.class)
                .single();
        if (otherGuardians != null && otherGuardians > 0) {
            return true;
        }
        // 4. Candidate user is linked as a student portal account
        Integer studentPortalLinks = jdbc.sql("""
                        SELECT COUNT(*)
                        FROM dbo.students
                        WHERE custom_fields_json IS NOT NULL
                          AND ISJSON(custom_fields_json) = 1
                          AND TRY_CAST(JSON_VALUE(custom_fields_json, '$.portalUserId') AS BIGINT) = ?
                        """)
                .param(candidateUserId)
                .query(Integer.class)
                .single();
        if (studentPortalLinks != null && studentPortalLinks > 0) {
            return true;
        }
        return false;
    }

    private static void ensureEmailOtpIdentity(JdbcClient jdbc, long userId, String normalizedEmail) {
        Integer existing = jdbc.sql("""
                        SELECT COUNT(*) FROM dbo.auth_identities
                        WHERE user_id = ? AND provider = N'email_otp'
                        """)
                .param(userId)
                .query(Integer.class)
                .single();
        if (existing == null || existing == 0) {
            jdbc.sql("""
                            INSERT INTO dbo.auth_identities (user_id, provider, email)
                            VALUES (?, N'email_otp', ?)
                            """)
                    .params(userId, normalizedEmail)
                    .update();
        }
    }

    // ---- Internal helpers ------------------------------------------------------------------------------

    private IssuedInvitation issueAndEnrichInvitation(
            DataSource ds,
            long actorUserId,
            long studentId,
            long guardianId,
            long schoolId,
            String email,
            String deliveryChannel,
            String batchKey,
            Instant expiresAt) {
        return inAuditedTx(ds, actorUserId, jdbc -> {
            IssuedInvitation issued = portalAccessService.issueGuardianInvitation(
                    ds, actorUserId, studentId, guardianId, schoolId, email);
            jdbc.sql("""
                            UPDATE dbo.guardian_invitations
                            SET delivery_channel = ?,
                                batch_key = ?,
                                expires_at = ?,
                                updated_at = SYSUTCDATETIME()
                            WHERE id = ?
                            """)
                    .params(deliveryChannel, batchKey, Timestamp.from(expiresAt), issued.invitationId())
                    .update();
            return new IssuedInvitation(issued.invitationId(), issued.rawToken(), issued.tokenHash(), expiresAt);
        });
    }

    private boolean trySendActivationEmail(
            DataSource ds,
            long actorUserId,
            long invitationId,
            UnlinkedGuardianTarget target,
            String rawToken,
            String activationBaseUrl,
            LocalDate expiresOn,
            String districtName) {
        if (emailSender == null) {
            return false;
        }
        String email = normalizeBlankToNull(target.guardianEmail());
        if (email == null || !EMAIL_PATTERN.matcher(email).matches()) {
            return false;
        }
        String subject = districtName + " Parent Portal activation code";
        String body = "Hello " + target.guardianName() + ",\n\n"
                + "You have been invited to activate your " + districtName + " Parent Portal account for "
                + target.studentDisplayName() + " (" + target.schoolName() + ").\n\n"
                + "1. Visit: " + activationBaseUrl + "\n"
                + "2. Enter your single-use activation code: " + rawToken + "\n"
                + "3. Verify your student's date of birth and email address.\n\n"
                + "This single-use code expires on " + expiresOn + ".\n";
        try {
            OutreachSendResult result = emailSender.sendEmail(new OutreachSendRequest(
                    invitationId, 0L, OutreachChannel.EMAIL, email, subject, body, false));
            if (result != null && result.sent()) {
                inAuditedTx(ds, actorUserId, jdbc -> {
                    jdbc.sql("UPDATE dbo.guardian_invitations SET sent_at = SYSUTCDATETIME(), updated_at = SYSUTCDATETIME() WHERE id = ?")
                            .param(invitationId)
                            .update();
                    return null;
                });
                return true;
            }
        } catch (RuntimeException e) {
            log.warn("Guardian invitation email transport failed for invitationId={} (continuing batch)", invitationId);
        }
        return false;
    }

    private List<GuardianInvitationRow> listInvitationsInternal(
            JdbcClient jdbc, StaffScope scope, InvitationFilter filter) {
        Instant now = clock.instant();
        List<GuardianInvitationRow> raw = jdbc.sql("""
                        SELECT gi.id,
                               gi.student_id,
                               st.sis_id,
                               st.first_name AS st_first,
                               st.last_name AS st_last,
                               st.preferred_first_name AS st_pref,
                               st.grade_level,
                               gi.guardian_id,
                               g.first_name AS g_first,
                               g.last_name AS g_last,
                               gi.school_id,
                               sc.name AS school_name,
                               COALESCE(gi.email, g.email) AS email,
                               gi.token_hash,
                               gi.status,
                               gi.delivery_channel,
                               gi.sent_at,
                               gi.expires_at,
                               gi.claimed_at,
                               gi.revoked_at,
                               gi.batch_key,
                               gi.created_at
                        FROM dbo.guardian_invitations AS gi
                        JOIN dbo.students AS st ON st.id = gi.student_id
                        JOIN dbo.schools AS sc ON sc.id = gi.school_id
                        LEFT JOIN dbo.guardians AS g ON g.id = gi.guardian_id
                        ORDER BY gi.created_at DESC, gi.id DESC
                        """)
                .query((rs, n) -> {
                    String status = rs.getString("status");
                    Instant expiresAt = toInstant(rs.getTimestamp("expires_at"));
                    Instant revokedAt = toInstant(rs.getTimestamp("revoked_at"));
                    String effectiveStatus = status;
                    if ("pending".equals(status) && (revokedAt != null)) {
                        effectiveStatus = "revoked";
                    } else if ("pending".equals(status) && expiresAt != null && !expiresAt.isAfter(now)) {
                        effectiveStatus = "expired";
                    }
                    String hash = rs.getString("token_hash");
                    return new GuardianInvitationRow(
                            rs.getLong("id"),
                            rs.getLong("student_id"),
                            rs.getString("sis_id"),
                            formatStudentName(rs.getString("st_pref"), rs.getString("st_first"), rs.getString("st_last")),
                            rs.getString("grade_level"),
                            nullableLong(rs, "guardian_id"),
                            formatGuardianName(rs.getString("g_first"), rs.getString("g_last")),
                            rs.getLong("school_id"),
                            rs.getString("school_name"),
                            rs.getString("email"),
                            maskedHashPreview(hash),
                            effectiveStatus,
                            rs.getString("delivery_channel"),
                            toInstant(rs.getTimestamp("sent_at")),
                            expiresAt,
                            toInstant(rs.getTimestamp("claimed_at")),
                            revokedAt,
                            rs.getString("batch_key"),
                            toInstant(rs.getTimestamp("created_at")));
                })
                .list();

        String qLower = filter.query().toLowerCase(Locale.ROOT);
        String grade = filter.gradeLevel();
        String status = filter.status().toLowerCase(Locale.ROOT);
        String channel = filter.deliveryChannel().toLowerCase(Locale.ROOT);
        String batchKey = filter.batchKey();

        return raw.stream()
                .filter(r -> scope.covers(r.schoolId()))
                .filter(r -> filter.schoolId() == null || filter.schoolId().equals(r.schoolId()))
                .filter(r -> grade.isEmpty() || grade.equalsIgnoreCase(r.gradeLevel()))
                .filter(r -> status.isEmpty() || "all".equals(status) || status.equalsIgnoreCase(r.status()))
                .filter(r -> channel.isEmpty() || "all".equals(channel) || channel.equalsIgnoreCase(r.deliveryChannel()))
                .filter(r -> batchKey.isEmpty() || batchKey.equalsIgnoreCase(r.batchKey()))
                .filter(r -> qLower.isEmpty()
                        || containsIgnoreCase(r.guardianName(), qLower)
                        || containsIgnoreCase(r.email(), qLower)
                        || containsIgnoreCase(r.studentDisplayName(), qLower)
                        || containsIgnoreCase(r.studentSisId(), qLower))
                .toList();
    }

    private List<UnlinkedGuardianTarget> listUnlinkedGuardiansInternal(
            DataSource ds, StaffScope scope, Long schoolId, String gradeLevel, String studentSisId) {
        String cleanGrade = normalizeBlankToNull(gradeLevel);
        String cleanSisId = normalizeBlankToNull(studentSisId);

        record RawTarget(
                long studentId,
                String sisId,
                String stFirst,
                String stLast,
                String stPref,
                String gradeLevel,
                long schoolId,
                String schoolName,
                long guardianId,
                String gFirst,
                String gLast,
                String gEmail,
                String relationship,
                Boolean educationalRights,
                String flagsJson) {}

        List<RawTarget> rows = JdbcClient.create(ds).sql("""
                        SELECT st.id AS student_id,
                               st.sis_id,
                               st.first_name AS st_first,
                               st.last_name AS st_last,
                               st.preferred_first_name AS st_pref,
                               st.grade_level,
                               st.school_id,
                               sc.name AS school_name,
                               g.id AS guardian_id,
                               g.first_name AS g_first,
                               g.last_name AS g_last,
                               g.email AS g_email,
                               sg.relationship,
                               sg.educational_rights,
                               sg.flags_json
                        FROM dbo.student_guardians AS sg
                        JOIN dbo.students AS st ON st.id = sg.student_id AND st.status = N'active'
                        JOIN dbo.schools AS sc ON sc.id = st.school_id
                        JOIN dbo.guardians AS g ON g.id = sg.guardian_id
                        WHERE sg.ended_at IS NULL
                          AND g.user_id IS NULL
                        ORDER BY sc.name, st.last_name, st.first_name, g.last_name, g.first_name
                        """)
                .query((rs, n) -> {
                    boolean rightsPresent = rs.getObject("educational_rights") != null;
                    Boolean rights = rightsPresent ? rs.getBoolean("educational_rights") : null;
                    return new RawTarget(
                            rs.getLong("student_id"),
                            rs.getString("sis_id"),
                            rs.getString("st_first"),
                            rs.getString("st_last"),
                            rs.getString("st_pref"),
                            rs.getString("grade_level"),
                            rs.getLong("school_id"),
                            rs.getString("school_name"),
                            rs.getLong("guardian_id"),
                            rs.getString("g_first"),
                            rs.getString("g_last"),
                            rs.getString("g_email"),
                            rs.getString("relationship"),
                            rights,
                            rs.getString("flags_json"));
                })
                .list();

        List<UnlinkedGuardianTarget> out = new ArrayList<>();
        for (RawTarget r : rows) {
            if (!scope.covers(r.schoolId())) {
                continue;
            }
            if (schoolId != null && !schoolId.equals(r.schoolId())) {
                continue;
            }
            if (cleanGrade != null && !cleanGrade.equalsIgnoreCase(r.gradeLevel())) {
                continue;
            }
            if (cleanSisId != null && !cleanSisId.equalsIgnoreCase(r.sisId())) {
                continue;
            }
            GuardianPortalFlags flags = GuardianPortalFlags.fromLink(r.educationalRights(), r.flagsJson());
            if (!flags.hasPortalAccess() || flags.custodyRestrictions()) {
                continue;
            }
            out.add(new UnlinkedGuardianTarget(
                    r.studentId(),
                    r.sisId(),
                    formatStudentName(r.stPref(), r.stFirst(), r.stLast()),
                    r.gradeLevel(),
                    r.schoolId(),
                    r.schoolName(),
                    r.guardianId(),
                    formatGuardianName(r.gFirst(), r.gLast()),
                    r.gEmail(),
                    r.relationship()));
        }
        return List.copyOf(out);
    }

    private List<UnlinkedGuardianTarget> resolveExplicitTargets(
            DataSource ds, StaffScope scope, List<InvitationTargetPair> pairs) {
        List<UnlinkedGuardianTarget> all = listUnlinkedGuardiansInternal(ds, scope, null, null, null);
        Map<String, UnlinkedGuardianTarget> index = new LinkedHashMap<>();
        for (UnlinkedGuardianTarget t : all) {
            index.put(t.studentId() + ":" + t.guardianId(), t);
        }
        List<UnlinkedGuardianTarget> matched = new ArrayList<>();
        for (InvitationTargetPair p : pairs) {
            UnlinkedGuardianTarget hit = index.get(p.studentId() + ":" + p.guardianId());
            if (hit != null) {
                matched.add(hit);
            }
        }
        return List.copyOf(matched);
    }

    private <T> T inAuditedTx(DataSource ds, long actorUserId, Function<JdbcClient, T> work) {
        TransactionTemplate tx = new TransactionTemplate(new DataSourceTransactionManager(ds));
        return tx.execute(status -> {
            try {
                return new ActorContextConnection(ds).callAs(actorUserId, conn -> work.apply(JdbcClient.create(ds)));
            } catch (SQLException e) {
                throw new UncategorizedSQLException("Audited guardian invitation write", null, e);
            }
        });
    }

    private String generateBatchKey() {
        byte[] bytes = new byte[4];
        RANDOM.nextBytes(bytes);
        String datePart = BATCH_DATE.format(LocalDate.ofInstant(clock.instant(), districtZone));
        return "batch-" + datePart + "-" + HexFormat.of().formatHex(bytes);
    }

    private static String maskedHashPreview(String tokenHash) {
        if (tokenHash == null || tokenHash.length() < 4) {
            return "HYD-****-****";
        }
        String tail = tokenHash.substring(tokenHash.length() - 4).toUpperCase(Locale.ROOT);
        return "HYD-****-" + tail;
    }

    private static String sanitizeActivationUrl(String raw) {
        String clean = normalizeBlankToNull(raw);
        return clean == null ? "/portal/activate" : clean;
    }

    private static String loadDistrictName(JdbcClient jdbc) {
        return jdbc.sql("SELECT TOP (1) name FROM dbo.districts ORDER BY id ASC")
                .query(String.class)
                .optional()
                .orElse("District");
    }

    private static String formatStudentName(String preferred, String first, String last) {
        String given = firstNonBlank(preferred, first);
        String combined = ((given == null ? "" : given) + " " + (last == null ? "" : last.trim())).trim();
        return combined.isEmpty() ? "Student" : combined;
    }

    private static String formatGuardianName(String first, String last) {
        String combined = ((first == null ? "" : first.trim()) + " " + (last == null ? "" : last.trim())).trim();
        return combined.isEmpty() ? "Parent / Guardian" : combined;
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

    private static boolean containsIgnoreCase(String value, String lowerNeedle) {
        return value != null && value.toLowerCase(Locale.ROOT).contains(lowerNeedle);
    }

    private static Long nullableLong(java.sql.ResultSet rs, String col) throws SQLException {
        long v = rs.getLong(col);
        return rs.wasNull() ? null : v;
    }

    private static LocalDate toLocalDate(Date d) {
        return d == null ? null : d.toLocalDate();
    }

    private static Instant toInstant(Timestamp ts) {
        return ts == null ? null : ts.toInstant();
    }
}
