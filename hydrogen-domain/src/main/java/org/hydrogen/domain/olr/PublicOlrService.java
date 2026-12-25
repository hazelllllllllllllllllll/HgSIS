package org.hydrogen.domain.olr;

import static org.hydrogen.domain.olr.OlrModels.*;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.sql.Connection;
import java.sql.Date;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HexFormat;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import javax.sql.DataSource;
import org.hydrogen.db.audit.ActorContextConnection;
import org.hydrogen.domain.preenrollment.PreEnrollmentTaxonomy;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceUtils;
import org.springframework.stereotype.Service;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Domain service for Public Parent Online Registration (OLR) campaign settings, unauthenticated
 * packet intake, and constant-time SHA-256 save-and-resume status lookups ({@code V081}).
 */
@Service
public class PublicOlrService {

    public static final String PERM_OLR_MANAGE = "olr.manage";
    public static final Set<String> SUPPORTED_LANGUAGES = Set.of("en", "es", "ar", "bn");

    private static final ZoneId DISTRICT_ZONE = ZoneId.of("America/Detroit");
    private static final String PACKET_ALPHABET = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789";
    private static final SecureRandom RNG = new SecureRandom();
    private static final JsonMapper JSON = JsonMapper.builder().build();

    private final Clock clock;

    @Autowired
    public PublicOlrService() {
        this(Clock.systemUTC());
    }

    public PublicOlrService(Clock clock) {
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    /**
     * Loads the OLR &amp; Annual Data Confirmation campaign settings for the district's current
     * {@code dbo.school_years} row, returning a default disabled view when no campaign row exists.
     */
    public OlrCampaignView loadCurrentCampaign(DataSource ds) {
        Objects.requireNonNull(ds, "ds");
        JdbcClient jdbc = JdbcClient.create(ds);
        Optional<SchoolYearRow> yearOpt = findCurrentSchoolYear(jdbc);
        if (yearOpt.isEmpty()) {
            return new OlrCampaignView(0L, 0L, "", false, List.of(), null, false, false, null);
        }
        SchoolYearRow year = yearOpt.get();
        return jdbc.sql("""
                        SELECT id, school_year_id, public_olr_enabled, allowed_school_ids_json,
                               welcome_message, data_confirmation_enabled, gate_schedule_until_confirmed,
                               updated_at
                        FROM dbo.olr_public_campaigns
                        WHERE school_year_id = ?
                        """)
                .param(year.id())
                .query((rs, rowNum) -> new OlrCampaignView(
                        rs.getLong("id"),
                        rs.getLong("school_year_id"),
                        year.name(),
                        rs.getBoolean("public_olr_enabled"),
                        parseSchoolIdsJson(rs.getString("allowed_school_ids_json")),
                        rs.getString("welcome_message"),
                        rs.getBoolean("data_confirmation_enabled"),
                        rs.getBoolean("gate_schedule_until_confirmed"),
                        toUtcInstant(rs.getTimestamp("updated_at"))))
                .optional()
                .orElseGet(() -> new OlrCampaignView(
                        0L, year.id(), year.name(), false, List.of(), null, false, false, null));
    }

    /**
     * Creates or updates the district's OLR &amp; Annual Data Confirmation campaign for the current
     * school year under {@link ActorContextConnection} attribution.
     */
    public OlrCampaignView saveCampaign(
            DataSource ds,
            long actorUserId,
            boolean publicOlrEnabled,
            List<Long> allowedSchoolIds,
            String welcomeMessage,
            boolean dataConfirmationEnabled,
            boolean gateScheduleUntilConfirmed) {
        Objects.requireNonNull(ds, "ds");
        if (actorUserId <= 0) {
            throw new IllegalArgumentException("actorUserId must be positive.");
        }
        JdbcClient jdbc = JdbcClient.create(ds);
        SchoolYearRow year = findCurrentSchoolYear(jdbc)
                .orElseThrow(() -> new IllegalStateException("No school year is configured in this district."));

        List<Long> cleanSchoolIds = normalizeSchoolIds(allowedSchoolIds);
        String allowedSchoolsJson = JSON.writeValueAsString(cleanSchoolIds);
        String cleanWelcome = trimToNull(welcomeMessage, 1000);

        try {
            new ActorContextConnection(ds).runAs(actorUserId, conn -> {
                Long existingId = null;
                try (PreparedStatement check = conn.prepareStatement(
                        "SELECT id FROM dbo.olr_public_campaigns WHERE school_year_id = ?")) {
                    check.setLong(1, year.id());
                    try (ResultSet rs = check.executeQuery()) {
                        if (rs.next()) {
                            existingId = rs.getLong(1);
                        }
                    }
                }

                if (existingId != null) {
                    try (PreparedStatement upd = conn.prepareStatement("""
                            UPDATE dbo.olr_public_campaigns
                               SET public_olr_enabled = ?,
                                   allowed_school_ids_json = ?,
                                   welcome_message = ?,
                                   data_confirmation_enabled = ?,
                                   gate_schedule_until_confirmed = ?,
                                   updated_by_user_id = ?,
                                   updated_at = SYSUTCDATETIME()
                             WHERE id = ?
                            """)) {
                        upd.setBoolean(1, publicOlrEnabled);
                        upd.setString(2, allowedSchoolsJson);
                        setNullableString(upd, 3, cleanWelcome);
                        upd.setBoolean(4, dataConfirmationEnabled);
                        upd.setBoolean(5, gateScheduleUntilConfirmed);
                        upd.setLong(6, actorUserId);
                        upd.setLong(7, existingId);
                        upd.executeUpdate();
                    }
                } else {
                    try (PreparedStatement ins = conn.prepareStatement("""
                            INSERT INTO dbo.olr_public_campaigns (
                                school_year_id, public_olr_enabled, allowed_school_ids_json,
                                welcome_message, data_confirmation_enabled, gate_schedule_until_confirmed,
                                updated_by_user_id
                            )
                            VALUES (?, ?, ?, ?, ?, ?, ?)
                            """)) {
                        ins.setLong(1, year.id());
                        ins.setBoolean(2, publicOlrEnabled);
                        ins.setString(3, allowedSchoolsJson);
                        setNullableString(ins, 4, cleanWelcome);
                        ins.setBoolean(5, dataConfirmationEnabled);
                        ins.setBoolean(6, gateScheduleUntilConfirmed);
                        ins.setLong(7, actorUserId);
                        ins.executeUpdate();
                    }
                }
            });
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to save OLR campaign settings.", ex);
        }

        return loadCurrentCampaign(ds);
    }

    /**
     * Lists active schools currently open for public Online Registration. Returns an empty list when
     * public OLR is closed; when open with an empty allowlist, returns all active district schools.
     */
    public List<PublicOlrSchoolOption> listEligibleSchools(DataSource ds) {
        Objects.requireNonNull(ds, "ds");
        OlrCampaignView campaign = loadCurrentCampaign(ds);
        if (!campaign.publicOlrEnabled()) {
            return List.of();
        }
        List<Long> allowed = campaign.allowedSchoolIds();
        JdbcClient jdbc = JdbcClient.create(ds);
        if (allowed.isEmpty()) {
            return jdbc.sql("""
                            SELECT id, name
                            FROM dbo.schools
                            WHERE active = 1
                            ORDER BY name ASC, id ASC
                            """)
                    .query((rs, rowNum) -> new PublicOlrSchoolOption(rs.getLong("id"), rs.getString("name")))
                    .list();
        }

        StringBuilder sql = new StringBuilder("""
                SELECT id, name
                FROM dbo.schools
                WHERE active = 1
                  AND id IN (""");
        for (int i = 0; i < allowed.size(); i++) {
            if (i > 0) {
                sql.append(", ");
            }
            sql.append('?');
        }
        sql.append(") ORDER BY name ASC, id ASC");

        return jdbc.sql(sql.toString())
                .params(new ArrayList<>(allowed))
                .query((rs, rowNum) -> new PublicOlrSchoolOption(rs.getLong("id"), rs.getString("name")))
                .list();
    }

    /** Returns {@code true} when {@code actorUserId} is active and holds {@code olr.manage}. */
    public boolean hasManagePermission(DataSource ds, long actorUserId) {
        Objects.requireNonNull(ds, "ds");
        if (actorUserId <= 0) {
            return false;
        }
        try {
            Long count = JdbcClient.create(ds).sql("""
                            SELECT COUNT(*)
                            FROM dbo.user_role_assignments AS ura
                            JOIN dbo.role_permissions AS rp ON rp.role_id = ura.role_id
                            JOIN dbo.users AS u ON u.id = ura.user_id
                            WHERE ura.user_id = ?
                              AND ura.active = 1
                              AND (ura.ended_at IS NULL OR ura.ended_at > SYSUTCDATETIME())
                              AND u.status = N'active'
                              AND rp.permission_key COLLATE DATABASE_DEFAULT = N'olr.manage'
                            """)
                    .param(actorUserId)
                    .query(Long.class)
                    .single();
            return count != null && count > 0;
        } catch (DataAccessException ex) {
            return false;
        }
    }

    /**
     * Submits a public unauthenticated Online Registration packet into {@code dbo.pre_enrollment_packets},
     * inserts the primary guardian into {@code dbo.pre_enrollment_guardians}, seeds all 6 standard
     * compliance checklist items (marking {@code home_language_survey} as {@code received} when a home
     * language is provided), and returns a one-time plaintext resume token whose SHA-256 hash is stored.
     */
    public PublicOlrSubmittedResult submitPublicPacket(DataSource ds, PublicOlrSubmissionRequest req) {
        return submitPacketInternal(ds, req, null);
    }

    /**
     * Submits an Online Registration packet on behalf of a signed-in Family Access guardian, tagging
     * {@code created_by_user_id} so the registrar queue recognizes the existing Family Access account,
     * the parent can track status directly in Family Access, and approval links the new student to
     * their existing guardian record automatically.
     */
    public PublicOlrSubmittedResult submitGuardianPortalPacket(
            DataSource ds, long guardianUserId, PublicOlrSubmissionRequest req) {
        Objects.requireNonNull(ds, "ds");
        if (guardianUserId <= 0) {
            throw new IllegalArgumentException("guardianUserId must be positive.");
        }
        Long guardianId = JdbcClient.create(ds).sql("""
                        SELECT TOP 1 g.id
                        FROM dbo.guardians AS g
                        JOIN dbo.users AS u ON u.id = g.user_id
                        WHERE g.user_id = ?
                          AND u.status = N'active'
                        ORDER BY g.id ASC
                        """)
                .param(guardianUserId)
                .query(Long.class)
                .optional()
                .orElse(null);
        if (guardianId == null) {
            throw new SecurityException("Only active Family Access guardian accounts can submit here.");
        }
        return submitPacketInternal(ds, req, guardianUserId);
    }

    /**
     * Loads the signed-in guardian's verified name, contact info, language preference, and most recent
     * household address (from their own household or linked students' household) to pre-fill the
     * Family Access "Enroll a new student" form.
     */
    public Optional<GuardianHouseholdPrefill> loadGuardianHouseholdPrefill(DataSource ds, long guardianUserId) {
        Objects.requireNonNull(ds, "ds");
        if (guardianUserId <= 0) {
            return Optional.empty();
        }
        JdbcClient jdbc = JdbcClient.create(ds);
        record GuardianCore(
                long id,
                String firstName,
                String lastName,
                String email,
                String phone,
                String preferredLanguage,
                boolean interpreterNeeded) {}
        Optional<GuardianCore> coreOpt = jdbc.sql("""
                        SELECT TOP 1 g.id, g.first_name, g.last_name,
                               COALESCE(NULLIF(LTRIM(RTRIM(g.email)), N''), u.email) AS effective_email,
                               COALESCE(NULLIF(LTRIM(RTRIM(g.phone_mobile)), N''), g.phone_home) AS effective_phone,
                               g.preferred_language, g.interpreter_needed
                        FROM dbo.guardians AS g
                        JOIN dbo.users AS u ON u.id = g.user_id
                        WHERE g.user_id = ?
                          AND u.status = N'active'
                        ORDER BY g.id ASC
                        """)
                .param(guardianUserId)
                .query((rs, n) -> new GuardianCore(
                        rs.getLong("id"),
                        rs.getString("first_name"),
                        rs.getString("last_name"),
                        rs.getString("effective_email"),
                        rs.getString("effective_phone"),
                        rs.getString("preferred_language"),
                        rs.getBoolean("interpreter_needed")))
                .optional();
        if (coreOpt.isEmpty()) {
            return Optional.empty();
        }
        GuardianCore core = coreOpt.get();

        record AddressRow(String street1, String street2, String city, String stateCode, String postalCode) {}
        Optional<AddressRow> addrOpt = jdbc.sql("""
                        SELECT TOP 1 h.street_line_1, h.street_line_2, h.city, h.state_code, h.postal_code
                        FROM dbo.households AS h
                        JOIN dbo.household_members AS hm ON hm.household_id = h.id
                        WHERE hm.guardian_id = ?
                           OR hm.student_id IN (
                               SELECT sg.student_id FROM dbo.student_guardians AS sg WHERE sg.guardian_id = ?
                           )
                        ORDER BY CASE WHEN hm.guardian_id = ? THEN 0 ELSE 1 END, h.id DESC
                        """)
                .params(core.id(), core.id(), core.id())
                .query((rs, n) -> new AddressRow(
                        rs.getString("street_line_1"),
                        rs.getString("street_line_2"),
                        rs.getString("city"),
                        rs.getString("state_code"),
                        rs.getString("postal_code")))
                .optional();

        AddressRow addr = addrOpt.orElse(new AddressRow(null, null, null, "MI", null));
        return Optional.of(new GuardianHouseholdPrefill(
                core.id(),
                core.firstName(),
                core.lastName(),
                core.email(),
                core.phone(),
                core.preferredLanguage(),
                core.interpreterNeeded(),
                addr.street1(),
                addr.street2(),
                addr.city(),
                addr.stateCode(),
                addr.postalCode()));
    }

    /** Lists Online Registration packets previously submitted by the signed-in Family Access guardian. */
    public List<GuardianSubmittedPacketSummary> listGuardianSubmittedPackets(DataSource ds, long guardianUserId) {
        Objects.requireNonNull(ds, "ds");
        if (guardianUserId <= 0) {
            return List.of();
        }
        return JdbcClient.create(ds).sql("""
                        SELECT p.id, p.packet_number, p.status, sc.name AS school_name,
                               p.student_first_name, p.student_last_name, p.grade_level,
                               p.requested_entry_date, p.submitted_at, p.review_notes,
                               p.promoted_student_id
                        FROM dbo.pre_enrollment_packets AS p
                        JOIN dbo.schools AS sc ON sc.id = p.school_id
                        WHERE p.created_by_user_id = ?
                          AND p.submission_channel = N'public_olr'
                        ORDER BY p.updated_at DESC, p.id DESC
                        """)
                .param(guardianUserId)
                .query((rs, n) -> {
                    Date reqDate = rs.getDate("requested_entry_date");
                    Object promoted = rs.getObject("promoted_student_id");
                    Long promotedId = promoted instanceof Number num ? num.longValue() : null;
                    return new GuardianSubmittedPacketSummary(
                            rs.getLong("id"),
                            rs.getString("packet_number"),
                            rs.getString("status"),
                            rs.getString("school_name"),
                            rs.getString("student_first_name"),
                            rs.getString("student_last_name"),
                            rs.getString("grade_level"),
                            reqDate == null ? null : reqDate.toLocalDate(),
                            toUtcInstant(rs.getTimestamp("submitted_at")),
                            rs.getString("review_notes"),
                            promotedId);
                })
                .list();
    }

    private PublicOlrSubmittedResult submitPacketInternal(
            DataSource ds, PublicOlrSubmissionRequest req, Long createdByUserId) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(req, "req");

        OlrCampaignView campaign = loadCurrentCampaign(ds);
        if (!campaign.publicOlrEnabled() || campaign.schoolYearId() <= 0) {
            throw new IllegalStateException("Public Online Registration is currently closed.");
        }

        if (req.schoolId() <= 0) {
            throw new IllegalArgumentException("A valid school must be selected.");
        }
        List<PublicOlrSchoolOption> eligible = listEligibleSchools(ds);
        boolean schoolEligible = eligible.stream().anyMatch(s -> s.id() == req.schoolId());
        if (!schoolEligible) {
            throw new IllegalArgumentException("Selected school is not open for public Online Registration.");
        }

        String studentFirst = requireText(req.studentFirstName(), "Student first name", 100);
        String studentMiddle = trimToNull(req.studentMiddleName(), 100);
        String studentLast = requireText(req.studentLastName(), "Student last name", 100);
        if (req.birthDate() == null) {
            throw new IllegalArgumentException("Student birth date is required.");
        }
        String gender = trimToNull(req.gender(), 20);
        String gradeLevel = requireText(req.gradeLevel(), "Grade level", 10);
        String homeLanguage = trimToNull(req.homeLanguage(), 50);
        String hlsHomeLanguage = trimToNull(req.homeLanguage(), 80);
        String priorSchool = trimToNull(req.priorSchoolName(), 200);
        String street1 = trimToNull(req.streetLine1(), 200);
        String street2 = trimToNull(req.streetLine2(), 200);
        String city = trimToNull(req.city(), 100);
        String stateCode = trimToNull(req.stateCode(), 2);
        if (stateCode != null) {
            stateCode = stateCode.toUpperCase(Locale.ROOT);
        }
        String postalCode = trimToNull(req.postalCode(), 10);
        LocalDate requestedEntryDate = req.requestedEntryDate() != null
                ? req.requestedEntryDate()
                : LocalDate.now(clock.withZone(DISTRICT_ZONE));
        String preferredLanguage = normalizeLanguage(req.preferredLanguage());

        String guardianFirst = requireText(req.guardianFirstName(), "Guardian first name", 100);
        String guardianLast = requireText(req.guardianLastName(), "Guardian last name", 100);
        String guardianRelationship = trimToNull(req.guardianRelationship(), 50);
        if (guardianRelationship == null) {
            guardianRelationship = "Parent/Guardian";
        }
        String guardianEmail = trimToNull(req.guardianEmail(), 320);
        String guardianPhone = trimToNull(req.guardianPhone(), 30);
        String applicantEmail = trimToNull(req.applicantEmail(), 320);
        if (applicantEmail == null) {
            applicantEmail = guardianEmail;
        }
        String eSignedName = requireText(req.eSignedName(), "Electronic signature name", 160);
        String siblingGroupKey = trimToNull(req.siblingGroupKey(), 64);
        if (siblingGroupKey == null) {
            siblingGroupKey = "SIB-" + randomUrlSafe(12);
        }

        String packetNumber = generatePacketNumber(requestedEntryDate.getYear());
        String rawResumeToken = "olr_" + randomUrlSafe(24);
        String resumeTokenHash = sha256Hex(rawResumeToken);
        Timestamp nowUtc = toUtcTimestamp(clock.instant());

        Connection conn = DataSourceUtils.getConnection(ds);
        boolean transactional = DataSourceUtils.isConnectionTransactional(conn, ds);
        boolean previousAutoCommit = true;
        try {
            previousAutoCommit = conn.getAutoCommit();
            if (!transactional && previousAutoCommit) {
                conn.setAutoCommit(false);
            }

            long packetId;
            try (PreparedStatement ps = conn.prepareStatement("""
                    INSERT INTO dbo.pre_enrollment_packets (
                        packet_number, school_id, school_year_id, status,
                        student_first_name, student_middle_name, student_last_name,
                        birth_date, gender, grade_level, home_language, hls_home_language,
                        prior_school_name, street_line_1, street_line_2, city, state_code, postal_code,
                        requested_entry_date, submitted_at, created_by_user_id,
                        submission_channel, applicant_email, resume_token_hash_sha256,
                        preferred_language, e_signed_name, e_signed_at, sibling_group_key
                    )
                    VALUES (?, ?, ?, N'submitted',
                            ?, ?, ?,
                            ?, ?, ?, ?, ?,
                            ?, ?, ?, ?, ?, ?,
                            ?, ?, ?,
                            N'public_olr', ?, ?,
                            ?, ?, ?, ?);
                    SELECT CAST(SCOPE_IDENTITY() AS BIGINT);
                    """)) {
                ps.setString(1, packetNumber);
                ps.setLong(2, req.schoolId());
                ps.setLong(3, campaign.schoolYearId());
                ps.setString(4, studentFirst);
                setNullableString(ps, 5, studentMiddle);
                ps.setString(6, studentLast);
                ps.setDate(7, Date.valueOf(req.birthDate()));
                setNullableString(ps, 8, gender);
                ps.setString(9, gradeLevel);
                setNullableString(ps, 10, homeLanguage);
                setNullableString(ps, 11, hlsHomeLanguage);
                setNullableString(ps, 12, priorSchool);
                setNullableString(ps, 13, street1);
                setNullableString(ps, 14, street2);
                setNullableString(ps, 15, city);
                setNullableString(ps, 16, stateCode);
                setNullableString(ps, 17, postalCode);
                ps.setDate(18, Date.valueOf(requestedEntryDate));
                ps.setTimestamp(19, nowUtc);
                if (createdByUserId != null && createdByUserId > 0) {
                    ps.setLong(20, createdByUserId);
                } else {
                    ps.setNull(20, Types.BIGINT);
                }
                setNullableString(ps, 21, applicantEmail);
                ps.setString(22, resumeTokenHash);
                ps.setString(23, preferredLanguage);
                ps.setString(24, eSignedName);
                ps.setTimestamp(25, nowUtc);
                ps.setString(26, siblingGroupKey);
                packetId = readInsertedId(ps);
            }

            try (PreparedStatement gPs = conn.prepareStatement("""
                    INSERT INTO dbo.pre_enrollment_guardians (
                        packet_id, first_name, last_name, relationship, email, phone_mobile,
                        preferred_language, interpreter_needed, educational_rights, lives_with, emergency_priority
                    )
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, 1, 1, 1)
                    """)) {
                gPs.setLong(1, packetId);
                gPs.setString(2, guardianFirst);
                gPs.setString(3, guardianLast);
                gPs.setString(4, guardianRelationship);
                setNullableString(gPs, 5, guardianEmail);
                setNullableString(gPs, 6, guardianPhone);
                gPs.setString(7, preferredLanguage);
                gPs.setBoolean(8, req.interpreterNeeded());
                gPs.executeUpdate();
            }

            try (PreparedStatement chk = conn.prepareStatement("""
                    INSERT INTO dbo.pre_enrollment_checklist_items (packet_id, item_key, status)
                    VALUES (?, ?, ?)
                    """)) {
                for (var def : PreEnrollmentTaxonomy.CHECKLIST_DEFINITIONS) {
                    String itemStatus = "home_language_survey".equals(def.key()) && homeLanguage != null
                            ? "received"
                            : "missing";
                    chk.setLong(1, packetId);
                    chk.setString(2, def.key());
                    chk.setString(3, itemStatus);
                    chk.executeUpdate();
                }
            }

            if (!transactional && previousAutoCommit) {
                conn.commit();
            }

            return new PublicOlrSubmittedResult(
                    packetId, packetNumber, rawResumeToken, siblingGroupKey, "submitted");
        } catch (SQLException ex) {
            if (!transactional) {
                try {
                    conn.rollback();
                } catch (SQLException rollbackEx) {
                    ex.addSuppressed(rollbackEx);
                }
            }
            throw new IllegalStateException("Failed to submit public Online Registration packet.", ex);
        } finally {
            if (!transactional && previousAutoCommit) {
                try {
                    conn.setAutoCommit(true);
                } catch (SQLException ignored) {
                    // Connection is being returned to pool.
                }
            }
            DataSourceUtils.releaseConnection(conn, ds);
        }
    }

    /**
     * Looks up a public OLR packet status using constant-time SHA-256 verification of the one-time
     * resume token. Returns {@link Optional#empty()} when either the packet number or token does not
     * match so zero student PII is ever leaked.
     */
    public Optional<PublicOlrPacketStatusView> lookupPacketStatus(
            DataSource ds, String packetNumber, String rawResumeToken) {
        Objects.requireNonNull(ds, "ds");
        String cleanNumber = trimToNull(packetNumber, 32);
        String cleanToken = rawResumeToken == null ? null : rawResumeToken.trim();
        if (cleanNumber == null || cleanToken == null || cleanToken.isEmpty()) {
            return Optional.empty();
        }

        JdbcClient jdbc = JdbcClient.create(ds);
        record PacketLookupRow(
                long id,
                String packetNumber,
                String status,
                String schoolName,
                String studentFirstName,
                String studentLastName,
                String gradeLevel,
                String preferredLanguage,
                Instant submittedAt,
                String reviewNotes,
                String resumeTokenHash) {}

        Optional<PacketLookupRow> rowOpt = jdbc.sql("""
                        SELECT p.id, p.packet_number, p.status, sc.name AS school_name,
                               p.student_first_name, p.student_last_name, p.grade_level,
                               p.preferred_language, p.submitted_at, p.review_notes,
                               p.resume_token_hash_sha256
                        FROM dbo.pre_enrollment_packets AS p
                        JOIN dbo.schools AS sc ON sc.id = p.school_id
                        WHERE p.packet_number = ?
                          AND p.submission_channel = N'public_olr'
                          AND p.resume_token_hash_sha256 IS NOT NULL
                        """)
                .param(cleanNumber)
                .query((rs, rowNum) -> new PacketLookupRow(
                        rs.getLong("id"),
                        rs.getString("packet_number"),
                        rs.getString("status"),
                        rs.getString("school_name"),
                        rs.getString("student_first_name"),
                        rs.getString("student_last_name"),
                        rs.getString("grade_level"),
                        rs.getString("preferred_language"),
                        toUtcInstant(rs.getTimestamp("submitted_at")),
                        rs.getString("review_notes"),
                        rs.getString("resume_token_hash_sha256")))
                .optional();

        if (rowOpt.isEmpty()) {
            return Optional.empty();
        }
        PacketLookupRow row = rowOpt.get();
        String storedHash = row.resumeTokenHash() == null
                ? ""
                : row.resumeTokenHash().trim().toLowerCase(Locale.ROOT);
        String candidateHash = sha256Hex(cleanToken);
        boolean matched = MessageDigest.isEqual(
                candidateHash.getBytes(StandardCharsets.US_ASCII),
                storedHash.getBytes(StandardCharsets.US_ASCII));
        if (!matched) {
            return Optional.empty();
        }

        List<String> missingItems = jdbc.sql("""
                        SELECT item_key
                        FROM dbo.pre_enrollment_checklist_items
                        WHERE packet_id = ?
                          AND status = N'missing'
                        ORDER BY id ASC
                        """)
                .param(row.id())
                .query((rs, rowNum) -> PreEnrollmentTaxonomy.checklistLabel(rs.getString("item_key")))
                .list();

        return Optional.of(new PublicOlrPacketStatusView(
                row.id(),
                row.packetNumber(),
                row.status(),
                row.schoolName(),
                row.studentFirstName(),
                row.studentLastName(),
                row.gradeLevel(),
                row.preferredLanguage(),
                row.submittedAt(),
                row.reviewNotes(),
                missingItems));
    }

    // ---- Internal helpers ------------------------------------------------------------------------------

    private record SchoolYearRow(long id, String name) {}

    private static Optional<SchoolYearRow> findCurrentSchoolYear(JdbcClient jdbc) {
        return jdbc.sql("""
                        SELECT TOP (1) id, name
                        FROM dbo.school_years
                        ORDER BY is_current DESC, ends_on DESC, id DESC
                        """)
                .query((rs, rowNum) -> new SchoolYearRow(rs.getLong("id"), rs.getString("name")))
                .optional();
    }

    private static String normalizeLanguage(String raw) {
        if (raw == null || raw.isBlank()) {
            return "en";
        }
        String norm = raw.trim().toLowerCase(Locale.ROOT);
        if (!SUPPORTED_LANGUAGES.contains(norm)) {
            throw new IllegalArgumentException("Unsupported preferred language: " + raw);
        }
        return norm;
    }

    private static List<Long> normalizeSchoolIds(List<Long> ids) {
        if (ids == null || ids.isEmpty()) {
            return List.of();
        }
        Set<Long> out = new LinkedHashSet<>();
        for (Long id : ids) {
            if (id != null && id > 0) {
                out.add(id);
            }
        }
        return List.copyOf(out);
    }

    private static List<Long> parseSchoolIdsJson(String json) {
        if (json == null || json.isBlank()) {
            return List.of();
        }
        try {
            JsonNode root = JSON.readTree(json);
            if (root == null || !root.isArray()) {
                return List.of();
            }
            List<Long> out = new ArrayList<>();
            for (JsonNode item : root) {
                long v = item.isIntegralNumber() ? item.longValue() : -1L;
                if (v > 0) {
                    out.add(v);
                }
            }
            return List.copyOf(out);
        } catch (RuntimeException ex) {
            return List.of();
        }
    }

    private static String generatePacketNumber(int year) {
        StringBuilder sb = new StringBuilder(15);
        sb.append("OLR-").append(year).append('-');
        for (int i = 0; i < 6; i++) {
            sb.append(PACKET_ALPHABET.charAt(RNG.nextInt(PACKET_ALPHABET.length())));
        }
        return sb.toString();
    }

    private static String randomUrlSafe(int numBytes) {
        byte[] buf = new byte[numBytes];
        RNG.nextBytes(buf);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(buf);
    }

    static String sha256Hex(String input) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(md.digest(input.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 unavailable", ex);
        }
    }

    private static long readInsertedId(PreparedStatement ps) throws SQLException {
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

    private static void setNullableString(PreparedStatement ps, int idx, String value) throws SQLException {
        if (value == null) {
            ps.setNull(idx, Types.NVARCHAR);
        } else {
            ps.setString(idx, value);
        }
    }

    private static String requireText(String raw, String field, int maxLen) {
        String s = trimToNull(raw, maxLen);
        if (s == null) {
            throw new IllegalArgumentException(field + " is required.");
        }
        return s;
    }

    private static String trimToNull(String raw, int maxLen) {
        if (raw == null) {
            return null;
        }
        String t = raw.trim();
        if (t.isEmpty()) {
            return null;
        }
        return t.length() > maxLen ? t.substring(0, maxLen) : t;
    }

    private static Timestamp toUtcTimestamp(Instant instant) {
        return Timestamp.valueOf(LocalDateTime.ofInstant(instant, ZoneOffset.UTC));
    }

    private static Instant toUtcInstant(Timestamp ts) {
        return ts == null ? null : ts.toLocalDateTime().toInstant(ZoneOffset.UTC);
    }
}
