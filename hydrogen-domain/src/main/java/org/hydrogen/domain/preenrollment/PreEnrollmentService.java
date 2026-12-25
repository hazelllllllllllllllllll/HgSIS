package org.hydrogen.domain.preenrollment;

import java.security.SecureRandom;
import java.sql.Date;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import javax.sql.DataSource;
import org.hydrogen.db.audit.ActorContextConnection;
import org.hydrogen.db.lock.AppLockService;
import org.hydrogen.domain.documents.StudentDocumentLinkService;
import org.hydrogen.domain.enrollment.DuplicateCandidate;
import org.hydrogen.domain.enrollment.StudentService;
import org.hydrogen.domain.preenrollment.PreEnrollmentAccessService.QueueAccess;
import org.hydrogen.domain.preenrollment.PreEnrollmentModels.*;
import org.hydrogen.domain.roles.StudentScopeService;
import org.hydrogen.domain.roles.StudentScopeService.ScopeFilter;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Core service for Pre-Enrollment &amp; Online Registration ({@code V015}):
 * <ul>
 *   <li>Intake packet creation with 6-item Michigan compliance checklist auto-seeding;</li>
 *   <li>Registrar queue filtering, checklist verification, guardian entry, info-request / denial;</li>
 *   <li>Live scope-safe duplicate detection against {@code dbo.students} without leaking out-of-scope PII;</li>
 *   <li>Atomic {@link #approveAndEnroll} promotion inside one {@code AppLockService} +
 *       {@link ActorContextConnection} transaction writing {@code dbo.students}, {@code dbo.enrollments},
 *       {@code dbo.households}, {@code dbo.guardians}, and {@code dbo.student_guardians}.</li>
 * </ul>
 */
public class PreEnrollmentService {

    private static final long FIRST_ASSIGNED_SIS_ID = 3_000_000L;
    private static final int LOCK_SECONDS = 10;
    private static final String PACKET_ALPHABET = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789";
    private static final SecureRandom RANDOM = new SecureRandom();

    /**
     * Extended V069 intake options capturing Michigan's 2-question Home Language Survey and neutral
     * McKinney-Vento / Foster immediate-enrollment bypass flags (zero homeless labels in unsealed notes).
     */
    public record ComplianceIntakeOptions(
            String hlsPrimaryLanguage,
            String hlsHomeLanguage,
            boolean immediateEnrollmentPathway,
            boolean unaccompaniedYouthSelfEnroll) {

        public static final ComplianceIntakeOptions STANDARD =
                new ComplianceIntakeOptions(null, null, false, false);

        public boolean bypassesEnrollmentDocumentBlocks() {
            return immediateEnrollmentPathway || unaccompaniedYouthSelfEnroll;
        }
    }

    /** Stored V069 Home Language Survey and immediate-enrollment pathway flags for a packet. */
    public record PacketComplianceFlags(
            String hlsPrimaryLanguage,
            String hlsHomeLanguage,
            boolean immediateEnrollmentPathway,
            boolean unaccompaniedYouthSelfEnroll) {

        public boolean bypassesEnrollmentDocumentBlocks() {
            return immediateEnrollmentPathway || unaccompaniedYouthSelfEnroll;
        }
    }

    private final PreEnrollmentAccessService access;
    private final StudentService studentService;
    private final StudentScopeService studentScope;
    private final AppLockService locks;
    private volatile StudentDocumentLinkService documentLinkService;

    public PreEnrollmentService(
            PreEnrollmentAccessService access,
            StudentService studentService,
            StudentScopeService studentScope,
            AppLockService locks) {
        this.access = Objects.requireNonNull(access, "access");
        this.studentService = Objects.requireNonNull(studentService, "studentService");
        this.studentScope = Objects.requireNonNull(studentScope, "studentScope");
        this.locks = Objects.requireNonNull(locks, "locks");
    }

    @Autowired(required = false)
    public void setDocumentLinkService(StudentDocumentLinkService documentLinkService) {
        this.documentLinkService = documentLinkService;
    }

    public PacketCounts counts(DataSource ds, long userId) {
        QueueAccess qa = requireAccess(ds, userId);
        List<Object> params = new ArrayList<>();
        String scopeClause = schoolScopeClause("p.school_id", qa, params);
        return JdbcClient.create(ds)
                .sql("""
                        SELECT
                            COUNT(*) AS total,
                            SUM(CASE WHEN p.status = N'submitted' THEN 1 ELSE 0 END) AS submitted,
                            SUM(CASE WHEN p.status = N'info_requested' THEN 1 ELSE 0 END) AS info_requested,
                            SUM(CASE WHEN p.status = N'draft' THEN 1 ELSE 0 END) AS draft,
                            SUM(CASE WHEN p.status = N'enrolled' THEN 1 ELSE 0 END) AS enrolled,
                            SUM(CASE WHEN p.status = N'denied' THEN 1 ELSE 0 END) AS denied
                        FROM dbo.pre_enrollment_packets AS p
                        WHERE 1 = 1
                        """ + scopeClause)
                .params(params)
                .query((rs, n) -> new PacketCounts(
                        rs.getInt("total"),
                        rs.getInt("submitted"),
                        rs.getInt("info_requested"),
                        rs.getInt("draft"),
                        rs.getInt("enrolled"),
                        rs.getInt("denied")))
                .single();
    }

    public List<PacketSummary> listPackets(DataSource ds, long userId, Long schoolIdFilter, String statusFilter) {
        QueueAccess qa = requireAccess(ds, userId);
        List<Object> params = new ArrayList<>();
        StringBuilder sql = new StringBuilder("""
                SELECT
                    p.id, p.packet_number, p.school_id, sc.name AS school_name, sy.name AS school_year_name,
                    p.status, p.student_first_name, p.student_last_name, p.birth_date, p.grade_level,
                    p.requested_entry_date, p.promoted_student_id, st.sis_id AS promoted_sis_id, p.updated_at,
                    ISNULL(chk.total_items, 0) AS checklist_total,
                    ISNULL(chk.ready_items, 0) AS checklist_ready,
                    ISNULL(chk.req_missing, 0) AS req_missing
                FROM dbo.pre_enrollment_packets AS p
                JOIN dbo.schools AS sc ON sc.id = p.school_id
                JOIN dbo.school_years AS sy ON sy.id = p.school_year_id
                LEFT JOIN dbo.students AS st ON st.id = p.promoted_student_id
                OUTER APPLY (
                    SELECT
                        COUNT(*) AS total_items,
                        SUM(CASE WHEN ci.status IN (N'verified', N'waived') THEN 1 ELSE 0 END) AS ready_items,
                        SUM(CASE WHEN ci.item_key IN (N'residency_proof', N'birth_certificate', N'immunization_mcir')
                                  AND ci.status NOT IN (N'verified', N'waived') THEN 1 ELSE 0 END) AS req_missing
                    FROM dbo.pre_enrollment_checklist_items AS ci
                    WHERE ci.packet_id = p.id
                ) AS chk
                WHERE 1 = 1
                """);
        sql.append(schoolScopeClause("p.school_id", qa, params));
        if (schoolIdFilter != null && schoolIdFilter > 0) {
            if (!qa.allowsSchool(schoolIdFilter)) {
                throw new SecurityException("Not authorized to view pre-enrollment packets for school " + schoolIdFilter);
            }
            sql.append(" AND p.school_id = ?");
            params.add(schoolIdFilter);
        }
        if (statusFilter != null && !statusFilter.isBlank() && PreEnrollmentTaxonomy.PACKET_STATUSES.containsKey(statusFilter)) {
            sql.append(" AND p.status = ?");
            params.add(statusFilter);
        }
        sql.append(" ORDER BY CASE p.status WHEN N'submitted' THEN 0 WHEN N'info_requested' THEN 1 WHEN N'draft' THEN 2 WHEN N'enrolled' THEN 3 ELSE 4 END, p.updated_at DESC, p.id DESC");
        return JdbcClient.create(ds).sql(sql.toString()).params(params).query((rs, n) -> {
            long promotedId = rs.getLong("promoted_student_id");
            Long promoted = rs.wasNull() ? null : promotedId;
            Timestamp upd = rs.getTimestamp("updated_at");
            Date dob = rs.getDate("birth_date");
            return new PacketSummary(
                    rs.getLong("id"),
                    rs.getString("packet_number"),
                    rs.getLong("school_id"),
                    rs.getString("school_name"),
                    rs.getString("school_year_name"),
                    rs.getString("status"),
                    rs.getString("student_first_name"),
                    rs.getString("student_last_name"),
                    dob != null ? dob.toLocalDate() : null,
                    rs.getString("grade_level"),
                    rs.getDate("requested_entry_date").toLocalDate(),
                    rs.getInt("checklist_total"),
                    rs.getInt("checklist_ready"),
                    rs.getInt("req_missing"),
                    promoted,
                    rs.getString("promoted_sis_id"),
                    upd != null ? upd.toInstant() : Instant.now());
        }).list();
    }

    public Optional<PacketDetail> getPacket(DataSource ds, long userId, long packetId) {
        QueueAccess qa = requireAccess(ds, userId);
        JdbcClient jdbc = JdbcClient.create(ds);

        record Header(
                long id, String packetNumber, long schoolId, String schoolName, long schoolYearId,
                String schoolYearName, String status, String firstName, String middleName, String lastName,
                String preferredFirstName, LocalDate birthDate, String gender, String gradeLevel,
                String stateStudentId, String homeLanguage, String priorSchoolName, String street1, String street2,
                String city, String stateCode, String postalCode, LocalDate requestedEntryDate, String entryCode,
                Instant submittedAt, String reviewedByName, Instant reviewedAt, String reviewNotes,
                Long promotedStudentId, Long promotedEnrollmentId, String promotedSisId) {}

        Optional<Header> headerOpt = jdbc.sql("""
                        SELECT
                            p.id, p.packet_number, p.school_id, sc.name AS school_name,
                            p.school_year_id, sy.name AS school_year_name, p.status,
                            p.student_first_name, p.student_middle_name, p.student_last_name,
                            p.preferred_first_name, p.birth_date, p.gender, p.grade_level,
                            p.state_student_id, p.home_language, p.prior_school_name,
                            p.street_line_1, p.street_line_2, p.city, p.state_code, p.postal_code,
                            p.requested_entry_date, p.entry_code, p.submitted_at,
                            ru.display_name AS reviewed_by_name, p.reviewed_at, p.review_notes,
                            p.promoted_student_id, p.promoted_enrollment_id, st.sis_id AS promoted_sis_id
                        FROM dbo.pre_enrollment_packets AS p
                        JOIN dbo.schools AS sc ON sc.id = p.school_id
                        JOIN dbo.school_years AS sy ON sy.id = p.school_year_id
                        LEFT JOIN dbo.users AS ru ON ru.id = p.reviewed_by_user_id
                        LEFT JOIN dbo.students AS st ON st.id = p.promoted_student_id
                        WHERE p.id = ?
                        """)
                .param(packetId)
                .query((rs, n) -> {
                    long psId = rs.getLong("promoted_student_id");
                    Long promotedStudentId = rs.wasNull() ? null : psId;
                    long peId = rs.getLong("promoted_enrollment_id");
                    Long promotedEnrollmentId = rs.wasNull() ? null : peId;
                    Timestamp sub = rs.getTimestamp("submitted_at");
                    Timestamp rev = rs.getTimestamp("reviewed_at");
                    Date dob = rs.getDate("birth_date");
                    return new Header(
                            rs.getLong("id"), rs.getString("packet_number"), rs.getLong("school_id"),
                            rs.getString("school_name"), rs.getLong("school_year_id"), rs.getString("school_year_name"),
                            rs.getString("status"), rs.getString("student_first_name"), rs.getString("student_middle_name"),
                            rs.getString("student_last_name"), rs.getString("preferred_first_name"),
                            dob != null ? dob.toLocalDate() : null, rs.getString("gender"), rs.getString("grade_level"),
                            rs.getString("state_student_id"), rs.getString("home_language"), rs.getString("prior_school_name"),
                            rs.getString("street_line_1"), rs.getString("street_line_2"), rs.getString("city"),
                            rs.getString("state_code"), rs.getString("postal_code"),
                            rs.getDate("requested_entry_date").toLocalDate(), rs.getString("entry_code"),
                            sub != null ? sub.toInstant() : null, rs.getString("reviewed_by_name"),
                            rev != null ? rev.toInstant() : null, rs.getString("review_notes"),
                            promotedStudentId, promotedEnrollmentId, rs.getString("promoted_sis_id"));
                })
                .optional();

        if (headerOpt.isEmpty()) {
            return Optional.empty();
        }
        Header h = headerOpt.get();
        if (!qa.allowsSchool(h.schoolId())) {
            throw new SecurityException("Not authorized to view pre-enrollment packet " + packetId);
        }

        List<PacketGuardian> guardians = jdbc.sql("""
                        SELECT id, first_name, last_name, relationship, email, phone_mobile, phone_home,
                               preferred_language, interpreter_needed, educational_rights, lives_with, emergency_priority
                        FROM dbo.pre_enrollment_guardians
                        WHERE packet_id = ?
                        ORDER BY emergency_priority ASC, id ASC
                        """)
                .param(packetId)
                .query((rs, n) -> new PacketGuardian(
                        rs.getLong("id"), rs.getString("first_name"), rs.getString("last_name"),
                        rs.getString("relationship"), rs.getString("email"), rs.getString("phone_mobile"),
                        rs.getString("phone_home"), rs.getString("preferred_language"),
                        rs.getBoolean("interpreter_needed"), rs.getBoolean("educational_rights"),
                        rs.getBoolean("lives_with"), rs.getInt("emergency_priority")))
                .list();

        Map<String, ChecklistItem> itemsByKey = new LinkedHashMap<>();
        jdbc.sql("""
                        SELECT ci.id, ci.item_key, ci.status, ci.notes, u.display_name AS verified_by_name, ci.verified_at
                        FROM dbo.pre_enrollment_checklist_items AS ci
                        LEFT JOIN dbo.users AS u ON u.id = ci.verified_by_user_id
                        WHERE ci.packet_id = ?
                        """)
                .param(packetId)
                .query((rs, n) -> {
                    String key = rs.getString("item_key");
                    var def = PreEnrollmentTaxonomy.CHECKLIST_BY_KEY.get(key);
                    Timestamp vt = rs.getTimestamp("verified_at");
                    return new ChecklistItem(
                            rs.getLong("id"),
                            key,
                            def != null ? def.label() : key,
                            def != null ? def.description() : "",
                            PreEnrollmentTaxonomy.isRequiredForEnrollment(key),
                            rs.getString("status"),
                            rs.getString("notes"),
                            rs.getString("verified_by_name"),
                            vt != null ? vt.toInstant() : null);
                })
                .list()
                .forEach(item -> itemsByKey.put(item.itemKey(), item));

        List<ChecklistItem> orderedChecklist = new ArrayList<>();
        for (var def : PreEnrollmentTaxonomy.CHECKLIST_DEFINITIONS) {
            ChecklistItem item = itemsByKey.get(def.key());
            if (item != null) {
                orderedChecklist.add(item);
            }
        }

        // Duplicate detection: only for packets not yet enrolled; respect actor's school scope so out-of-scope PII is never leaked.
        List<DuplicateCandidate> inScopeDuplicates = List.of();
        boolean outOfScopeDuplicate = false;
        if (!"enrolled".equals(h.status()) && (h.birthDate() != null || (h.stateStudentId() != null && !h.stateStudentId().isBlank()))) {
            ScopeFilter scope = studentScope.viewFilter(ds, userId);
            inScopeDuplicates = studentService.findDuplicates(
                    ds, h.firstName(), h.lastName(), h.birthDate(), h.stateStudentId(), null, scope);
            if (!scope.isUnrestricted()) {
                List<DuplicateCandidate> districtWide = studentService.findDuplicates(
                        ds, h.firstName(), h.lastName(), h.birthDate(), h.stateStudentId(), null, ScopeFilter.UNRESTRICTED);
                outOfScopeDuplicate = districtWide.size() > inScopeDuplicates.size();
            }
        }

        return Optional.of(new PacketDetail(
                h.id(), h.packetNumber(), h.schoolId(), h.schoolName(), h.schoolYearId(), h.schoolYearName(),
                h.status(), h.firstName(), h.middleName(), h.lastName(), h.preferredFirstName(), h.birthDate(),
                h.gender(), h.gradeLevel(), h.stateStudentId(), h.homeLanguage(), h.priorSchoolName(),
                h.street1(), h.street2(), h.city(), h.stateCode(), h.postalCode(), h.requestedEntryDate(),
                h.entryCode(), h.submittedAt(), h.reviewedByName(), h.reviewedAt(), h.reviewNotes(),
                h.promotedStudentId(), h.promotedEnrollmentId(), h.promotedSisId(),
                List.copyOf(guardians), List.copyOf(orderedChecklist),
                inScopeDuplicates, outOfScopeDuplicate));
    }

    public PacketComplianceFlags getPacketComplianceFlags(DataSource ds, long userId, long packetId) {
        PacketDetail packet = getPacket(ds, userId, packetId)
                .orElseThrow(() -> new IllegalArgumentException("Pre-enrollment packet not found: " + packetId));
        return loadComplianceFlags(JdbcClient.create(ds), packet.id());
    }

    public void updatePacketHlsAndPathway(
            DataSource ds, long userId, long packetId, ComplianceIntakeOptions options) {
        Objects.requireNonNull(options, "options");
        PacketDetail packet = requireMutablePacket(ds, userId, packetId);
        String hlsPrimary = trimToNull(options.hlsPrimaryLanguage(), 80);
        String hlsHome = trimToNull(options.hlsHomeLanguage(), 80);
        boolean immediatePathway = options.bypassesEnrollmentDocumentBlocks();
        boolean unaccompanied = options.unaccompaniedYouthSelfEnroll();
        try {
            new ActorContextConnection(ds).callAs(userId, conn -> {
                try (PreparedStatement ps = conn.prepareStatement("""
                        UPDATE dbo.pre_enrollment_packets
                           SET hls_primary_language = ?,
                               hls_home_language = ?,
                               immediate_enrollment_pathway = ?,
                               unaccompanied_youth_self_enroll = ?,
                               updated_at = SYSUTCDATETIME()
                         WHERE id = ?
                        """)) {
                    setNullableString(ps, 1, hlsPrimary);
                    setNullableString(ps, 2, hlsHome);
                    ps.setBoolean(3, immediatePathway);
                    ps.setBoolean(4, unaccompanied);
                    ps.setLong(5, packet.id());
                    ps.executeUpdate();
                }
                if (immediatePathway) {
                    ensureSilentStabilityReferral(conn, packet.id(), null, packet.schoolId(), userId, unaccompanied);
                }
                return null;
            });
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to update HLS and immediate-enrollment flags for packet " + packetId, e);
        }
    }

    public long createPacket(DataSource ds, long userId, CreatePacketRequest req) {
        return createPacket(ds, userId, req, ComplianceIntakeOptions.STANDARD);
    }

    /**
     * Creates a pre-enrollment packet with Michigan's 2-question Home Language Survey and optional
     * McKinney-Vento / Foster immediate-enrollment bypass ({@code P0-23}, {@code P0-24}).
     * When {@code immediateEnrollmentPathway} or {@code unaccompaniedYouthSelfEnroll} is enabled,
     * missing DOB is permitted and a silent write-only referral is queued in
     * {@code dbo.stability_intake_referrals} with zero homeless labels in unsealed notes.
     */
    public long createPacket(
            DataSource ds, long userId, CreatePacketRequest req, ComplianceIntakeOptions options) {
        Objects.requireNonNull(req, "req");
        ComplianceIntakeOptions effectiveOpts = options != null ? options : ComplianceIntakeOptions.STANDARD;
        QueueAccess qa = requireAccess(ds, userId);
        if (!qa.allowsSchool(req.schoolId())) {
            throw new SecurityException("Not authorized to create pre-enrollment packets for school " + req.schoolId());
        }
        String first = requireText(req.studentFirstName(), "Student first name", 100);
        String last = requireText(req.studentLastName(), "Student last name", 100);
        String grade = requireText(req.gradeLevel(), "Grade level", 10);
        boolean immediatePathway = effectiveOpts.bypassesEnrollmentDocumentBlocks();
        boolean unaccompanied = effectiveOpts.unaccompaniedYouthSelfEnroll();
        if (req.birthDate() == null && !immediatePathway) {
            throw new IllegalArgumentException("Student birth date is required.");
        }
        if (req.requestedEntryDate() == null) {
            throw new IllegalArgumentException("Requested entry date is required.");
        }
        String stateCode = trimToNull(req.stateCode(), 2);
        if (stateCode != null) {
            stateCode = stateCode.toUpperCase(Locale.ROOT);
        }

        String hlsPrimary = trimToNull(effectiveOpts.hlsPrimaryLanguage(), 80);
        String hlsHome = trimToNull(effectiveOpts.hlsHomeLanguage(), 80);
        if (hlsHome == null) {
            hlsHome = trimToNull(req.homeLanguage(), 80);
        }
        String legacyHomeLang = trimToNull(req.homeLanguage(), 50);
        if (legacyHomeLang == null && hlsHome != null) {
            legacyHomeLang = trimToNull(hlsHome, 50);
        }

        long schoolYearId = currentSchoolYearId(ds);
        String status = req.submitImmediately() ? "submitted" : "draft";
        String packetNumber = generatePacketNumber(req.requestedEntryDate().getYear());
        String finalStateCode = stateCode;
        String finalHlsPrimary = hlsPrimary;
        String finalHlsHome = hlsHome;
        String finalLegacyHomeLang = legacyHomeLang;

        try {
            return new ActorContextConnection(ds).callAs(userId, conn -> {
                long packetId;
                try (PreparedStatement ps = conn.prepareStatement("""
                        INSERT INTO dbo.pre_enrollment_packets (
                            packet_number, school_id, school_year_id, status,
                            student_first_name, student_middle_name, student_last_name, preferred_first_name,
                            birth_date, gender, grade_level, state_student_id, home_language, prior_school_name,
                            street_line_1, street_line_2, city, state_code, postal_code,
                            requested_entry_date, entry_code, submitted_at, created_by_user_id,
                            hls_primary_language, hls_home_language,
                            immediate_enrollment_pathway, unaccompanied_youth_self_enroll
                        )
                        VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?,
                                CASE WHEN ? = N'submitted' THEN SYSUTCDATETIME() ELSE NULL END, ?,
                                ?, ?, ?, ?);
                        SELECT CAST(SCOPE_IDENTITY() AS BIGINT);
                        """)) {
                    ps.setString(1, packetNumber);
                    ps.setLong(2, req.schoolId());
                    ps.setLong(3, schoolYearId);
                    ps.setString(4, status);
                    ps.setString(5, first);
                    setNullableString(ps, 6, trimToNull(req.studentMiddleName(), 100));
                    ps.setString(7, last);
                    setNullableString(ps, 8, trimToNull(req.preferredFirstName(), 100));
                    if (req.birthDate() != null) {
                        ps.setDate(9, Date.valueOf(req.birthDate()));
                    } else {
                        ps.setNull(9, Types.DATE);
                    }
                    setNullableString(ps, 10, trimToNull(req.gender(), 20));
                    ps.setString(11, grade);
                    setNullableString(ps, 12, trimToNull(req.stateStudentId(), 32));
                    setNullableString(ps, 13, finalLegacyHomeLang);
                    setNullableString(ps, 14, trimToNull(req.priorSchoolName(), 200));
                    setNullableString(ps, 15, trimToNull(req.streetLine1(), 200));
                    setNullableString(ps, 16, trimToNull(req.streetLine2(), 200));
                    setNullableString(ps, 17, trimToNull(req.city(), 100));
                    setNullableString(ps, 18, finalStateCode);
                    setNullableString(ps, 19, trimToNull(req.postalCode(), 10));
                    ps.setDate(20, Date.valueOf(req.requestedEntryDate()));
                    setNullableString(ps, 21, trimToNull(req.entryCode(), 10));
                    ps.setString(22, status);
                    ps.setLong(23, userId);
                    setNullableString(ps, 24, finalHlsPrimary);
                    setNullableString(ps, 25, finalHlsHome);
                    ps.setBoolean(26, immediatePathway);
                    ps.setBoolean(27, unaccompanied);
                    packetId = readInsertedId(ps);
                }

                // Auto-seed all 6 compliance checklist items.
                try (PreparedStatement chk = conn.prepareStatement("""
                        INSERT INTO dbo.pre_enrollment_checklist_items (packet_id, item_key, status)
                        VALUES (?, ?, N'missing')
                        """)) {
                    for (var def : PreEnrollmentTaxonomy.CHECKLIST_DEFINITIONS) {
                        chk.setLong(1, packetId);
                        chk.setString(2, def.key());
                        chk.executeUpdate();
                    }
                }

                if (req.primaryGuardian() != null
                        && req.primaryGuardian().firstName() != null
                        && !req.primaryGuardian().firstName().isBlank()
                        && req.primaryGuardian().lastName() != null
                        && !req.primaryGuardian().lastName().isBlank()) {
                    insertGuardianRow(conn, packetId, req.primaryGuardian());
                }

                // P0-24: Silently notify student_stability_liaison via write-only referral queue.
                if (immediatePathway) {
                    ensureSilentStabilityReferral(conn, packetId, null, req.schoolId(), userId, unaccompanied);
                }

                return packetId;
            });
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to create pre-enrollment packet", e);
        }
    }

    public void addGuardian(DataSource ds, long userId, long packetId, GuardianDraft draft) {
        Objects.requireNonNull(draft, "draft");
        PacketDetail packet = requireMutablePacket(ds, userId, packetId);
        requireText(draft.firstName(), "Guardian first name", 100);
        requireText(draft.lastName(), "Guardian last name", 100);
        try {
            new ActorContextConnection(ds).callAs(userId, conn -> {
                insertGuardianRow(conn, packet.id(), draft);
                touchPacket(conn, packet.id());
                return null;
            });
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to add guardian to pre-enrollment packet " + packetId, e);
        }
    }

    public void updateChecklistItem(
            DataSource ds, long userId, long packetId, String itemKey, String status, String notes) {
        if (!PreEnrollmentTaxonomy.CHECKLIST_BY_KEY.containsKey(itemKey)) {
            throw new IllegalArgumentException("Unknown checklist item: " + itemKey);
        }
        if (!PreEnrollmentTaxonomy.CHECKLIST_STATUSES.containsKey(status)) {
            throw new IllegalArgumentException("Unknown checklist status: " + status);
        }
        PacketDetail packet = requireMutablePacket(ds, userId, packetId);
        boolean markVerified = "verified".equals(status) || "waived".equals(status);
        String cleanNotes = trimToNull(notes, 500);
        try {
            new ActorContextConnection(ds).callAs(userId, conn -> {
                try (PreparedStatement ps = conn.prepareStatement("""
                        UPDATE dbo.pre_enrollment_checklist_items
                           SET status = ?,
                               notes = ?,
                               verified_by_user_id = CASE WHEN ? = 1 THEN ? ELSE NULL END,
                               verified_at = CASE WHEN ? = 1 THEN SYSUTCDATETIME() ELSE NULL END,
                               updated_at = SYSUTCDATETIME()
                         WHERE packet_id = ? AND item_key = ?
                        """)) {
                    ps.setString(1, status);
                    setNullableString(ps, 2, cleanNotes);
                    ps.setInt(3, markVerified ? 1 : 0);
                    ps.setLong(4, userId);
                    ps.setInt(5, markVerified ? 1 : 0);
                    ps.setLong(6, packet.id());
                    ps.setString(7, itemKey);
                    ps.executeUpdate();
                }
                touchPacket(conn, packet.id());
                return null;
            });
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to update checklist item " + itemKey, e);
        }
    }

    public void submitPacket(DataSource ds, long userId, long packetId) {
        PacketDetail packet = requireMutablePacket(ds, userId, packetId);
        try {
            new ActorContextConnection(ds).callAs(userId, conn -> {
                try (PreparedStatement ps = conn.prepareStatement("""
                        UPDATE dbo.pre_enrollment_packets
                           SET status = N'submitted',
                               submitted_at = COALESCE(submitted_at, SYSUTCDATETIME()),
                               updated_at = SYSUTCDATETIME()
                         WHERE id = ? AND status IN (N'draft', N'info_requested')
                        """)) {
                    ps.setLong(1, packet.id());
                    ps.executeUpdate();
                }
                return null;
            });
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to submit packet " + packetId, e);
        }
    }

    public void requestInfo(DataSource ds, long userId, long packetId, String reviewNotes) {
        PacketDetail packet = requireMutablePacket(ds, userId, packetId);
        String clean = requireText(reviewNotes, "Review notes explaining what information is needed", 1000);
        try {
            new ActorContextConnection(ds).callAs(userId, conn -> {
                try (PreparedStatement ps = conn.prepareStatement("""
                        UPDATE dbo.pre_enrollment_packets
                           SET status = N'info_requested',
                               reviewed_by_user_id = ?,
                               reviewed_at = SYSUTCDATETIME(),
                               review_notes = ?,
                               updated_at = SYSUTCDATETIME()
                         WHERE id = ? AND status IN (N'draft', N'submitted', N'info_requested')
                        """)) {
                    ps.setLong(1, userId);
                    ps.setString(2, clean);
                    ps.setLong(3, packet.id());
                    ps.executeUpdate();
                }
                return null;
            });
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to request info for packet " + packetId, e);
        }
    }

    public void denyPacket(DataSource ds, long userId, long packetId, String reviewNotes) {
        PacketDetail packet = requireMutablePacket(ds, userId, packetId);
        String clean = requireText(reviewNotes, "Reason for denying packet", 1000);
        try {
            new ActorContextConnection(ds).callAs(userId, conn -> {
                try (PreparedStatement ps = conn.prepareStatement("""
                        UPDATE dbo.pre_enrollment_packets
                           SET status = N'denied',
                               reviewed_by_user_id = ?,
                               reviewed_at = SYSUTCDATETIME(),
                               review_notes = ?,
                               updated_at = SYSUTCDATETIME()
                         WHERE id = ? AND status IN (N'draft', N'submitted', N'info_requested')
                        """)) {
                    ps.setLong(1, userId);
                    ps.setString(2, clean);
                    ps.setLong(3, packet.id());
                    ps.executeUpdate();
                }
                return null;
            });
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to deny packet " + packetId, e);
        }
    }

    /**
     * Atomically promotes an approved pre-enrollment packet into live SIS records inside one transaction:
     * {@code dbo.students} + {@code dbo.enrollments} + {@code dbo.households} + {@code dbo.guardians} +
     * {@code dbo.student_guardians}, and transitions the packet to {@code enrolled} so it can never be
     * double-promoted.
     */
    public PromotionResult approveAndEnroll(
            DataSource ds, long userId, long packetId, boolean confirmedNotDuplicate, String reviewNotes) {
        QueueAccess qa = requireAccess(ds, userId);
        String cleanNotes = trimToNull(reviewNotes, 1000);

        PromotionResult result = locks.withTransactionLock(ds, "student:create", LOCK_SECONDS, lockedJdbc -> {
            // Re-read packet state inside the serialized lock so concurrent double-clicks cannot double-promote.
            PacketDetail packet = getPacket(ds, userId, packetId)
                    .orElseThrow(() -> new IllegalArgumentException("Pre-enrollment packet not found: " + packetId));
            if (!qa.allowsSchool(packet.schoolId())) {
                throw new SecurityException("Not authorized to approve pre-enrollment packet " + packetId);
            }
            if (packet.isFinalized()) {
                throw new IllegalStateException("Packet " + packet.packetNumber() + " is already " + packet.status() + ".");
            }
            PacketComplianceFlags complianceFlags = loadComplianceFlags(lockedJdbc, packetId);
            boolean immediateBypass = complianceFlags.bypassesEnrollmentDocumentBlocks();
            if (!immediateBypass && !packet.hasRequiredChecklistComplete()) {
                throw new IllegalStateException(
                        "Verify or waive required documents (Proof of Residency, Birth Certificate, and Immunization) before enrolling.");
            }
            if (packet.hasExactStateIdConflict()) {
                throw new IllegalStateException(
                        "Cannot enroll: another student already holds state student ID " + packet.stateStudentId() + ".");
            }
            if (packet.outOfScopeDuplicateSuspected() && !confirmedNotDuplicate) {
                throw new IllegalStateException(
                        "A possible matching student exists at another school in the district; confirm this is a new student or contact the district registrar.");
            }
            if (!packet.inScopeDuplicates().isEmpty() && !confirmedNotDuplicate) {
                throw new IllegalStateException(
                        "Possible duplicate student detected; review matches and check 'Confirmed not a duplicate' to continue.");
            }

            try {
                return new ActorContextConnection(ds).callAs(userId, conn -> {
                    // Double-check state inside this connection with UPDLOCK to guarantee single promotion,
                    // and check whether this packet came from a signed-in Family Access guardian account.
                    Long packetCreatedByUserId = null;
                    String packetChannel = null;
                    try (PreparedStatement check = conn.prepareStatement("""
                            SELECT status, created_by_user_id, submission_channel
                            FROM dbo.pre_enrollment_packets WITH (UPDLOCK, HOLDLOCK)
                            WHERE id = ?
                            """)) {
                        check.setLong(1, packetId);
                        try (ResultSet rs = check.executeQuery()) {
                            if (!rs.next()) {
                                throw new IllegalArgumentException("Pre-enrollment packet not found: " + packetId);
                            }
                            String liveStatus = rs.getString(1);
                            if ("enrolled".equals(liveStatus) || "denied".equals(liveStatus) || "withdrawn".equals(liveStatus)) {
                                throw new IllegalStateException("Packet is already " + liveStatus + ".");
                            }
                            Object createdByObj = rs.getObject(2);
                            if (createdByObj instanceof Number num && num.longValue() > 0) {
                                packetCreatedByUserId = num.longValue();
                            }
                            packetChannel = rs.getString(3);
                        }
                    }

                    Long existingFamilyGuardianId = null;
                    if ("public_olr".equals(packetChannel) && packetCreatedByUserId != null) {
                        try (PreparedStatement findG = conn.prepareStatement("""
                                SELECT TOP 1 id FROM dbo.guardians WHERE user_id = ? ORDER BY id ASC
                                """)) {
                            findG.setLong(1, packetCreatedByUserId);
                            try (ResultSet rs = findG.executeQuery()) {
                                if (rs.next()) {
                                    existingFamilyGuardianId = rs.getLong(1);
                                }
                            }
                        }
                    }

                    // 1. Assign next 7-digit 3-series SIS ID.
                    String assignedSisId = nextSisId(conn);

                    // 2. Create dbo.students row.
                    long studentId;
                    try (PreparedStatement insStudent = conn.prepareStatement("""
                            INSERT INTO dbo.students (
                                school_id, sis_id, uic, state_student_id, first_name, middle_name, last_name,
                                preferred_first_name, birth_date, gender, grade_level, status, state_fields_json
                            )
                            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, N'active', N'{}');
                            SELECT CAST(SCOPE_IDENTITY() AS BIGINT);
                            """)) {
                        insStudent.setLong(1, packet.schoolId());
                        insStudent.setString(2, assignedSisId);
                        String uicVal = packet.stateStudentId() != null && packet.stateStudentId().length() <= 10
                                ? packet.stateStudentId()
                                : null;
                        setNullableString(insStudent, 3, uicVal);
                        setNullableString(insStudent, 4, packet.stateStudentId());
                        insStudent.setString(5, packet.studentFirstName());
                        setNullableString(insStudent, 6, packet.studentMiddleName());
                        insStudent.setString(7, packet.studentLastName());
                        setNullableString(insStudent, 8, packet.preferredFirstName());
                        if (packet.birthDate() != null) {
                            insStudent.setDate(9, Date.valueOf(packet.birthDate()));
                        } else {
                            insStudent.setNull(9, Types.DATE);
                        }
                        setNullableString(insStudent, 10, packet.gender());
                        insStudent.setString(11, packet.gradeLevel());
                        studentId = readInsertedId(insStudent);
                    }

                    // 3. Create primary dbo.enrollments row.
                    long enrollmentId;
                    try (PreparedStatement insEnr = conn.prepareStatement("""
                            INSERT INTO dbo.enrollments (
                                student_id, school_id, school_year_id, grade_level, start_date, status,
                                is_primary, enrollment_role, fte, entry_code, state_fields_json
                            )
                            VALUES (?, ?, ?, ?, ?, N'active', 1, N'home', 1.00, ?, N'{}');
                            SELECT CAST(SCOPE_IDENTITY() AS BIGINT);
                            """)) {
                        insEnr.setLong(1, studentId);
                        insEnr.setLong(2, packet.schoolId());
                        insEnr.setLong(3, packet.schoolYearId());
                        insEnr.setString(4, packet.gradeLevel());
                        insEnr.setDate(5, Date.valueOf(packet.requestedEntryDate()));
                        setNullableString(insEnr, 6, packet.entryCode());
                        enrollmentId = readInsertedId(insEnr);
                    }

                    // 4. Create household if street address is provided, and link student.
                    Long householdId = null;
                    boolean residencyVerified = packet.checklist().stream()
                            .anyMatch(c -> "residency_proof".equals(c.itemKey()) && "verified".equals(c.status()));
                    if (packet.streetLine1() != null && !packet.streetLine1().isBlank()) {
                        try (PreparedStatement insHh = conn.prepareStatement("""
                                INSERT INTO dbo.households (
                                    street_line_1, street_line_2, city, state_code, postal_code, residency_verified_on
                                )
                                VALUES (?, ?, ?, ?, ?, ?);
                                SELECT CAST(SCOPE_IDENTITY() AS BIGINT);
                                """)) {
                            insHh.setString(1, packet.streetLine1());
                            setNullableString(insHh, 2, packet.streetLine2());
                            setNullableString(insHh, 3, packet.city());
                            setNullableString(insHh, 4, packet.stateCode());
                            setNullableString(insHh, 5, packet.postalCode());
                            if (residencyVerified) {
                                insHh.setDate(6, Date.valueOf(LocalDate.now()));
                            } else {
                                insHh.setNull(6, Types.DATE);
                            }
                            householdId = readInsertedId(insHh);
                        }
                        try (PreparedStatement insMem = conn.prepareStatement("""
                                INSERT INTO dbo.household_members (household_id, student_id) VALUES (?, ?)
                                """)) {
                            insMem.setLong(1, householdId);
                            insMem.setLong(2, studentId);
                            insMem.executeUpdate();
                        }
                    }

                    // 5. Create (or reuse existing Family Access) guardians + student_guardians + household links.
                    int guardiansCreated = 0;
                    boolean linkedExistingFamilyAccount = false;
                    Long primaryUnlinkedGuardianId = null;
                    String primaryUnlinkedGuardianEmail = null;
                    for (int gIdx = 0; gIdx < packet.guardians().size(); gIdx++) {
                        PacketGuardian g = packet.guardians().get(gIdx);
                        long guardianId;
                        if (gIdx == 0 && existingFamilyGuardianId != null) {
                            guardianId = existingFamilyGuardianId;
                            linkedExistingFamilyAccount = true;
                        } else {
                            try (PreparedStatement insG = conn.prepareStatement("""
                                    INSERT INTO dbo.guardians (
                                        first_name, last_name, email, phone_mobile, phone_home,
                                        preferred_phone_kind, preferred_language, interpreter_needed
                                    )
                                    VALUES (?, ?, ?, ?, ?, N'mobile', ?, ?);
                                    SELECT CAST(SCOPE_IDENTITY() AS BIGINT);
                                    """)) {
                                insG.setString(1, g.firstName());
                                insG.setString(2, g.lastName());
                                setNullableString(insG, 3, g.email());
                                setNullableString(insG, 4, g.phoneMobile());
                                setNullableString(insG, 5, g.phoneHome());
                                setNullableString(insG, 6, g.preferredLanguage());
                                insG.setBoolean(7, g.interpreterNeeded());
                                guardianId = readInsertedId(insG);
                            }
                            if (primaryUnlinkedGuardianId == null && g.email() != null && !g.email().isBlank()) {
                                primaryUnlinkedGuardianId = guardianId;
                                primaryUnlinkedGuardianEmail = g.email().trim();
                            }
                        }
                        try (PreparedStatement insLink = conn.prepareStatement("""
                                INSERT INTO dbo.student_guardians (
                                    student_id, guardian_id, relationship, educational_rights,
                                    lives_with, emergency_priority, flags_json
                                )
                                VALUES (?, ?, ?, ?, ?, ?, N'[]')
                                """)) {
                            insLink.setLong(1, studentId);
                            insLink.setLong(2, guardianId);
                            insLink.setString(3, g.relationship());
                            insLink.setBoolean(4, g.educationalRights());
                            insLink.setBoolean(5, g.livesWith());
                            insLink.setInt(6, g.emergencyPriority());
                            insLink.executeUpdate();
                        }
                        if (householdId != null && g.livesWith()) {
                            try (PreparedStatement insGMem = conn.prepareStatement("""
                                    IF NOT EXISTS (
                                        SELECT 1 FROM dbo.household_members WHERE household_id = ? AND guardian_id = ?
                                    )
                                    INSERT INTO dbo.household_members (household_id, guardian_id) VALUES (?, ?)
                                    """)) {
                                insGMem.setLong(1, householdId);
                                insGMem.setLong(2, guardianId);
                                insGMem.setLong(3, householdId);
                                insGMem.setLong(4, guardianId);
                                insGMem.executeUpdate();
                            }
                        }
                        guardiansCreated++;
                    }
                    // Even if packet had no guardian draft rows, still link existing Family Access parent if present.
                    if (packet.guardians().isEmpty() && existingFamilyGuardianId != null) {
                        try (PreparedStatement insLink = conn.prepareStatement("""
                                INSERT INTO dbo.student_guardians (
                                    student_id, guardian_id, relationship, educational_rights,
                                    lives_with, emergency_priority, flags_json
                                )
                                VALUES (?, ?, N'Parent/Guardian', 1, 1, 1, N'[]')
                                """)) {
                            insLink.setLong(1, studentId);
                            insLink.setLong(2, existingFamilyGuardianId);
                            insLink.executeUpdate();
                        }
                        linkedExistingFamilyAccount = true;
                        guardiansCreated = 1;
                    }

                    // 6. P0-23: Auto-seed dbo.student_el_profiles with 30-day/14-day statutory clocks on non-English HLS.
                    if (PreEnrollmentTaxonomy.requiresElInitialScreening(
                            complianceFlags.hlsPrimaryLanguage(),
                            complianceFlags.hlsHomeLanguage(),
                            packet.homeLanguage())) {
                        autoSeedElInitialScreening(conn, studentId, packet, complianceFlags);
                    }

                    // 7. P0-24: Link silent stability referral & auto-initiate inbound records transfer request.
                    if (immediateBypass) {
                        ensureSilentStabilityReferral(
                                conn, packetId, studentId, packet.schoolId(), userId,
                                complianceFlags.unaccompaniedYouthSelfEnroll());
                        if (packet.priorSchoolName() != null && !packet.priorSchoolName().isBlank()) {
                            autoCreateInboundRecordsRequest(
                                    conn, studentId, packet.schoolId(), packet.priorSchoolName(),
                                    packet.requestedEntryDate(), userId);
                        }
                    }

                    // 8. Mark packet enrolled with promoted IDs.
                    try (PreparedStatement upd = conn.prepareStatement("""
                            UPDATE dbo.pre_enrollment_packets
                               SET status = N'enrolled',
                                   promoted_student_id = ?,
                                   promoted_enrollment_id = ?,
                                   reviewed_by_user_id = ?,
                                   reviewed_at = SYSUTCDATETIME(),
                                   review_notes = COALESCE(?, review_notes),
                                   updated_at = SYSUTCDATETIME()
                             WHERE id = ?
                            """)) {
                        upd.setLong(1, studentId);
                        upd.setLong(2, enrollmentId);
                        upd.setLong(3, userId);
                        setNullableString(upd, 4, cleanNotes);
                        upd.setLong(5, packetId);
                        upd.executeUpdate();
                    }

                    return new PromotionResult(
                            packetId,
                            studentId,
                            enrollmentId,
                            assignedSisId,
                            guardiansCreated,
                            householdId != null,
                            linkedExistingFamilyAccount,
                            primaryUnlinkedGuardianId,
                            primaryUnlinkedGuardianEmail,
                            packet.schoolId());
                });
            } catch (SQLException e) {
                throw new IllegalStateException("Failed to enroll student from pre-enrollment packet " + packetId, e);
            }
        });
        StudentDocumentLinkService linkSvc = this.documentLinkService;
        if (linkSvc != null) {
            linkSvc.promotePacketDocumentsToStudent(ds, userId, packetId, result.studentId());
        }
        return result;
    }

    // ---- helpers ----------------------------------------------------------------------------------------

    private QueueAccess requireAccess(DataSource ds, long userId) {
        QueueAccess qa = access.accessFor(ds, userId);
        if (!qa.canAccess()) {
            throw new SecurityException("Not authorized to access Pre-Enrollment");
        }
        return qa;
    }

    private PacketDetail requireMutablePacket(DataSource ds, long userId, long packetId) {
        PacketDetail packet = getPacket(ds, userId, packetId)
                .orElseThrow(() -> new IllegalArgumentException("Pre-enrollment packet not found: " + packetId));
        if (packet.isFinalized()) {
            throw new IllegalStateException("Packet " + packet.packetNumber() + " is already " + packet.status() + " and cannot be modified.");
        }
        return packet;
    }

    private static String schoolScopeClause(String column, QueueAccess qa, List<Object> params) {
        if (qa.districtWide()) {
            return "";
        }
        StringBuilder sb = new StringBuilder(" AND ").append(column).append(" IN (");
        int i = 0;
        for (Long sid : qa.schoolIds()) {
            if (i++ > 0) sb.append(", ");
            sb.append('?');
            params.add(sid);
        }
        sb.append(')');
        return sb.toString();
    }

    private static PacketComplianceFlags loadComplianceFlags(JdbcClient jdbc, long packetId) {
        return jdbc.sql("""
                        SELECT hls_primary_language, hls_home_language,
                               immediate_enrollment_pathway, unaccompanied_youth_self_enroll
                        FROM dbo.pre_enrollment_packets
                        WHERE id = ?
                        """)
                .param(packetId)
                .query((rs, n) -> new PacketComplianceFlags(
                        rs.getString("hls_primary_language"),
                        rs.getString("hls_home_language"),
                        rs.getBoolean("immediate_enrollment_pathway"),
                        rs.getBoolean("unaccompanied_youth_self_enroll")))
                .optional()
                .orElse(new PacketComplianceFlags(null, null, false, false));
    }

    private static void autoSeedElInitialScreening(
            java.sql.Connection conn,
            long studentId,
            PacketDetail packet,
            PacketComplianceFlags flags) throws SQLException {
        try (PreparedStatement exists = conn.prepareStatement(
                "SELECT COUNT(*) FROM dbo.student_el_profiles WHERE student_id = ?")) {
            exists.setLong(1, studentId);
            try (ResultSet rs = exists.executeQuery()) {
                if (rs.next() && rs.getInt(1) > 0) {
                    return;
                }
            }
        }

        LocalDate schoolYearStart = null;
        try (PreparedStatement sy = conn.prepareStatement(
                "SELECT starts_on FROM dbo.school_years WHERE id = ?")) {
            sy.setLong(1, packet.schoolYearId());
            try (ResultSet rs = sy.executeQuery()) {
                if (rs.next()) {
                    Date d = rs.getDate(1);
                    if (d != null) {
                        schoolYearStart = d.toLocalDate();
                    }
                }
            }
        }

        LocalDate entryDate = packet.requestedEntryDate() != null ? packet.requestedEntryDate() : LocalDate.now();
        // Start-of-year (within first 30 days of school year): 30-day screening & parent notice deadline.
        // Mid-year entry: 14-day (2-week) statutory screening & parent notice deadline (20 U.S.C. 6312(e)(3)).
        boolean startOfYear = schoolYearStart == null || !entryDate.isAfter(schoolYearStart.plusDays(30));
        int deadlineDays = startOfYear ? 30 : 14;
        LocalDate screeningDueOn = entryDate.plusDays(deadlineDays);
        LocalDate parentNoticeDueOn = entryDate.plusDays(deadlineDays);

        String rawHome = flags.hlsHomeLanguage() != null && !flags.hlsHomeLanguage().isBlank()
                ? flags.hlsHomeLanguage()
                : packet.homeLanguage();
        String rawPrimary = flags.hlsPrimaryLanguage() != null && !flags.hlsPrimaryLanguage().isBlank()
                ? flags.hlsPrimaryLanguage()
                : rawHome;
        if ((rawHome == null || rawHome.isBlank()) && rawPrimary != null) {
            rawHome = rawPrimary;
        }
        String homeCode = PreEnrollmentTaxonomy.normalizeLanguageCode(rawHome);
        String primaryCode = PreEnrollmentTaxonomy.normalizeLanguageCode(rawPrimary);

        try (PreparedStatement ins = conn.prepareStatement("""
                INSERT INTO dbo.student_el_profiles (
                    student_id, school_id, home_language_code, primary_language_code,
                    hls_completed_on, el_status, screening_due_on, parent_notice_due_on, parent_notice_sent_on
                )
                VALUES (?, ?, ?, ?, ?, N'initial_screening', ?, ?, NULL)
                """)) {
            ins.setLong(1, studentId);
            ins.setLong(2, packet.schoolId());
            ins.setString(3, homeCode);
            ins.setString(4, primaryCode);
            ins.setDate(5, Date.valueOf(entryDate));
            ins.setDate(6, Date.valueOf(screeningDueOn));
            ins.setDate(7, Date.valueOf(parentNoticeDueOn));
            ins.executeUpdate();
        }
    }

    private static void ensureSilentStabilityReferral(
            java.sql.Connection conn,
            long packetId,
            Long studentId,
            long schoolId,
            long referredByUserId,
            boolean unaccompaniedYouth) throws SQLException {
        Long existingId = null;
        try (PreparedStatement find = conn.prepareStatement("""
                SELECT TOP (1) id
                FROM dbo.stability_intake_referrals
                WHERE pre_enrollment_packet_id = ?
                ORDER BY id DESC
                """)) {
            find.setLong(1, packetId);
            try (ResultSet rs = find.executeQuery()) {
                if (rs.next()) {
                    existingId = rs.getLong(1);
                }
            }
        }
        if (existingId != null) {
            try (PreparedStatement upd = conn.prepareStatement("""
                    UPDATE dbo.stability_intake_referrals
                       SET student_id = COALESCE(?, student_id),
                           unaccompanied_youth = ?
                     WHERE id = ?
                    """)) {
                if (studentId != null) {
                    upd.setLong(1, studentId);
                } else {
                    upd.setNull(1, Types.BIGINT);
                }
                upd.setBoolean(2, unaccompaniedYouth);
                upd.setLong(3, existingId);
                upd.executeUpdate();
            }
        } else {
            try (PreparedStatement ins = conn.prepareStatement("""
                    INSERT INTO dbo.stability_intake_referrals (
                        pre_enrollment_packet_id, student_id, school_id,
                        referred_by_user_id, status, unaccompanied_youth
                    )
                    VALUES (?, ?, ?, ?, N'pending', ?)
                    """)) {
                ins.setLong(1, packetId);
                if (studentId != null) {
                    ins.setLong(2, studentId);
                } else {
                    ins.setNull(2, Types.BIGINT);
                }
                ins.setLong(3, schoolId);
                ins.setLong(4, referredByUserId);
                ins.setBoolean(5, unaccompaniedYouth);
                ins.executeUpdate();
            }
        }
    }

    private static void autoCreateInboundRecordsRequest(
            java.sql.Connection conn,
            long studentId,
            long schoolId,
            String priorSchoolName,
            LocalDate requestedDate,
            long createdByUserId) throws SQLException {
        String cleanPartner = trimToNull(priorSchoolName, 200);
        if (cleanPartner == null) {
            return;
        }
        LocalDate reqDate = requestedDate != null ? requestedDate : LocalDate.now();
        try (PreparedStatement ins = conn.prepareStatement("""
                INSERT INTO dbo.records_transfer_requests (
                    student_id, school_id, direction, partner_district_name,
                    requested_date, due_date, status, tracking_note, created_by_user_id
                )
                VALUES (?, ?, N'inbound', ?, ?, ?, N'requested', N'Auto-initiated on immediate enrollment', ?)
                """)) {
            ins.setLong(1, studentId);
            ins.setLong(2, schoolId);
            ins.setString(3, cleanPartner);
            ins.setDate(4, Date.valueOf(reqDate));
            ins.setDate(5, Date.valueOf(reqDate.plusDays(14)));
            ins.setLong(6, createdByUserId);
            ins.executeUpdate();
        }
    }

    private static long currentSchoolYearId(DataSource ds) {
        return JdbcClient.create(ds)
                .sql("SELECT TOP (1) id FROM dbo.school_years ORDER BY is_current DESC, ends_on DESC, id DESC")
                .query(Long.class)
                .optional()
                .orElseThrow(() -> new IllegalStateException("No school year is configured in this district."));
    }

    private static String nextSisId(java.sql.Connection conn) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT MAX(TRY_CAST(sis_id AS BIGINT)) FROM dbo.students WHERE sis_id LIKE '3[0-9][0-9][0-9][0-9][0-9][0-9]'");
             ResultSet rs = ps.executeQuery()) {
            long highest = 0;
            if (rs.next()) {
                long v = rs.getLong(1);
                if (!rs.wasNull()) {
                    highest = v;
                }
            }
            return Long.toString(highest == 0 ? FIRST_ASSIGNED_SIS_ID : highest + 1);
        }
    }

    private static void insertGuardianRow(java.sql.Connection conn, long packetId, GuardianDraft g) throws SQLException {
        String rel = trimToNull(g.relationship(), 50);
        if (rel == null) {
            rel = "Parent/Guardian";
        }
        int priority = Math.max(1, Math.min(20, g.emergencyPriority() <= 0 ? 1 : g.emergencyPriority()));
        try (PreparedStatement ps = conn.prepareStatement("""
                INSERT INTO dbo.pre_enrollment_guardians (
                    packet_id, first_name, last_name, relationship, email, phone_mobile, phone_home,
                    preferred_language, interpreter_needed, educational_rights, lives_with, emergency_priority
                )
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """)) {
            ps.setLong(1, packetId);
            ps.setString(2, requireText(g.firstName(), "Guardian first name", 100));
            ps.setString(3, requireText(g.lastName(), "Guardian last name", 100));
            ps.setString(4, rel);
            setNullableString(ps, 5, trimToNull(g.email(), 320));
            setNullableString(ps, 6, trimToNull(g.phoneMobile(), 30));
            setNullableString(ps, 7, trimToNull(g.phoneHome(), 30));
            setNullableString(ps, 8, trimToNull(g.preferredLanguage(), 50));
            ps.setBoolean(9, g.interpreterNeeded());
            ps.setBoolean(10, g.educationalRights());
            ps.setBoolean(11, g.livesWith());
            ps.setInt(12, priority);
            ps.executeUpdate();
        }
    }

    private static void touchPacket(java.sql.Connection conn, long packetId) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
                "UPDATE dbo.pre_enrollment_packets SET updated_at = SYSUTCDATETIME() WHERE id = ?")) {
            ps.setLong(1, packetId);
            ps.executeUpdate();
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

    private static String generatePacketNumber(int year) {
        StringBuilder sb = new StringBuilder(15);
        sb.append("REG-").append(year).append('-');
        for (int i = 0; i < 6; i++) {
            sb.append(PACKET_ALPHABET.charAt(RANDOM.nextInt(PACKET_ALPHABET.length())));
        }
        return sb.toString();
    }
}
