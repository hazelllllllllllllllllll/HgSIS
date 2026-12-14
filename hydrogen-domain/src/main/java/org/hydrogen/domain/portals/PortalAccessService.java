package org.hydrogen.domain.portals;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Supplier;
import javax.sql.DataSource;
import org.hydrogen.db.audit.ActorContextConnection;
import org.hydrogen.domain.portals.WhatIfCalculator.AssignmentEntry;
import org.hydrogen.domain.portals.WhatIfCalculator.CategorySpec;
import org.hydrogen.domain.portals.WhatIfCalculator.GradingScale;
import org.hydrogen.domain.portals.WhatIfCalculator.ProjectionResult;
import org.hydrogen.webhooks.oauth.OpaqueTokenGenerator;
import org.springframework.jdbc.UncategorizedSQLException;
import org.springframework.jdbc.core.SqlParameterValue;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

/**
 * Authorization, FERPA Age-18 Transfer of Rights gate, custody-safe contact projection, and read-only
 * snapshot loader for Parent (Family) and Student Portals.
 *
 * <p><b>FERPA Age-18 rule:</b> Once a student reaches age 18 in district time ({@code America/Detroit}) based
 * on {@code dbo.students.birth_date}, all educational rights transfer to the student. Parent/guardian portal
 * access is automatically blocked unless an active, unrevoked adult consent waiver exists in
 * {@code dbo.student_ferpa_waivers}.
 */
public final class PortalAccessService {

    public static final ZoneId DISTRICT_ZONE = ZoneId.of("America/Detroit");
    private static final String PORTAL_USER_ID_JSON_KEY = "portalUserId";
    private static final BigDecimal HUNDRED = new BigDecimal("100");
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final TypeReference<Map<String, Object>> MAP_TYPE = new TypeReference<>() {};

    public enum ViewerRole {
        GUARDIAN,
        STUDENT,
        NONE
    }

    public enum AccessStatus {
        ALLOWED,
        STUDENT_NOT_FOUND,
        UNLINKED,
        PORTAL_ACCESS_DISABLED,
        AGE_18_CONSENT_REQUIRED
    }

    /** Verdict of checking a signed-in user's portal access to one student. */
    public record AccessDecision(
            AccessStatus status,
            ViewerRole viewerRole,
            Long guardianId,
            long studentId,
            boolean adultStudent,
            boolean ferpaAdultConsentGranted,
            boolean hasPortalAccess,
            boolean canViewGrades,
            boolean canViewAttendance,
            boolean custodyRestricted) {

        public boolean allowed() {
            return status == AccessStatus.ALLOWED;
        }
    }

    /** Summary card shown on {@code GET /portal} for each linked student. */
    public record LinkedStudentCard(
            long studentId,
            String sisId,
            String displayName,
            String gradeLevel,
            String schoolName,
            String relationship,
            AccessStatus accessStatus,
            boolean adultStudent,
            boolean ferpaAdultConsentGranted,
            boolean canViewGrades,
            boolean canViewAttendance) {

        public boolean allowed() {
            return accessStatus == AccessStatus.ALLOWED;
        }
    }

    /** Guardian sharing row shown ONLY to the student themselves (with restricted contact details redacted). */
    public record StudentGuardianConsentView(
            long guardianId,
            String displayName,
            String relationship,
            boolean hasPortalAccess,
            boolean custodyRestricted,
            String safeEmail,
            String safePhone,
            boolean adultConsentGranted,
            Instant adultConsentGrantedAt) {}

    /** Landing model for {@code GET /portal}. */
    public record PortalHomeView(
            ViewerRole primaryRole,
            String viewerDisplayName,
            String safeViewerEmail,
            String safeViewerPhone,
            List<LinkedStudentCard> linkedStudents,
            Long ownStudentId) {

        public PortalHomeView {
            linkedStudents = List.copyOf(Objects.requireNonNull(linkedStudents, "linkedStudents"));
        }

        public boolean hasAccess() {
            return primaryRole != ViewerRole.NONE;
        }
    }

    /** One scheduled course section with published-only grades and What-If projection. */
    public record CoursePortalSection(
            long sectionId,
            String courseCode,
            String courseTitle,
            String sectionNumber,
            String room,
            String teacherNames,
            Long gradingPeriodId,
            String gradingPeriodName,
            BigDecimal postedTermPercentage,
            String postedTermLetter,
            String postedTermStatus,
            ProjectionResult projection) {

        public BigDecimal displayCurrentPercentage() {
            if (postedTermPercentage != null) {
                return postedTermPercentage.setScale(2, RoundingMode.HALF_UP);
            }
            return projection.current().percentage();
        }

        public String displayCurrentLetter() {
            if (postedTermLetter != null && !postedTermLetter.isBlank()) {
                return postedTermLetter;
            }
            return projection.current().letterGrade();
        }
    }

    /** Daily attendance rollup row for the portal attendance panel. */
    public record DailyAttendanceItem(
            LocalDate date,
            String dailyStatus,
            int minutesPresent,
            int minutesScheduled,
            BigDecimal attendanceRatio) {}

    /** Aggregated attendance summary for a student in the current school year. */
    public record AttendancePortalSummary(
            int daysRecorded,
            int daysPresent,
            int daysHalfDay,
            int daysAbsentExcused,
            int daysAbsentUnexcused,
            int daysTardy,
            BigDecimal attendanceRatePercent,
            List<DailyAttendanceItem> recentDays) {

        public AttendancePortalSummary {
            recentDays = List.copyOf(Objects.requireNonNull(recentDays, "recentDays"));
        }
    }

    /** Full detail model for {@code GET /portal/students/{studentId}} and {@code POST .../what-if}. */
    public record StudentPortalView(
            AccessDecision access,
            long studentId,
            String sisId,
            String studentDisplayName,
            String gradeLevel,
            long schoolId,
            String schoolName,
            String safeHouseholdAddress,
            Long selectedSectionId,
            List<CoursePortalSection> courses,
            AttendancePortalSummary attendance,
            List<StudentGuardianConsentView> guardianConsents) {

        public StudentPortalView {
            courses = List.copyOf(Objects.requireNonNull(courses, "courses"));
            guardianConsents = List.copyOf(Objects.requireNonNull(guardianConsents, "guardianConsents"));
        }

        public Optional<CoursePortalSection> selectedCourse() {
            if (courses.isEmpty()) {
                return Optional.empty();
            }
            if (selectedSectionId != null) {
                for (CoursePortalSection c : courses) {
                    if (c.sectionId() == selectedSectionId.longValue()) {
                        return Optional.of(c);
                    }
                }
            }
            return Optional.of(courses.getFirst());
        }
    }

    /** Issued one-time guardian portal invitation (raw token returned once; only SHA-256 hash stored). */
    public record IssuedInvitation(long invitationId, String rawToken, String tokenHash, Instant expiresAt) {
        @Override
        public String toString() {
            return "IssuedInvitation[invitationId=" + invitationId + ", rawToken=<redacted>, expiresAt=" + expiresAt + "]";
        }
    }

    private final Clock clock;
    private final ZoneId districtZone;
    private final WhatIfCalculator calculator;
    private final OpaqueTokenGenerator tokenGenerator;

    public PortalAccessService() {
        this(Clock.system(DISTRICT_ZONE), DISTRICT_ZONE, new WhatIfCalculator(), new OpaqueTokenGenerator());
    }

    public PortalAccessService(Clock clock, WhatIfCalculator calculator) {
        this(clock, DISTRICT_ZONE, calculator, new OpaqueTokenGenerator());
    }

    public PortalAccessService(Clock clock, ZoneId districtZone, WhatIfCalculator calculator) {
        this(clock, districtZone, calculator, new OpaqueTokenGenerator());
    }

    PortalAccessService(Clock clock, WhatIfCalculator calculator, OpaqueTokenGenerator tokenGenerator) {
        this(clock, DISTRICT_ZONE, calculator, tokenGenerator);
    }

    PortalAccessService(
            Clock clock, ZoneId districtZone, WhatIfCalculator calculator, OpaqueTokenGenerator tokenGenerator) {
        this.clock = Objects.requireNonNull(clock, "clock");
        this.districtZone = Objects.requireNonNull(districtZone, "districtZone");
        this.calculator = Objects.requireNonNull(calculator, "calculator");
        this.tokenGenerator = Objects.requireNonNull(tokenGenerator, "tokenGenerator");
    }

    /** Today's calendar date in the configured district time zone (default {@code America/Detroit}). */
    public LocalDate todayInDistrictZone() {
        return LocalDate.now(clock.withZone(districtZone));
    }

    /** True once {@code birthDate + 18 years <= todayInDetroit}. Null birth dates are treated as minor. */
    public static boolean isAdultStudent(LocalDate birthDate, LocalDate todayInDetroit) {
        Objects.requireNonNull(todayInDetroit, "todayInDetroit");
        if (birthDate == null) {
            return false;
        }
        return !birthDate.plusYears(18).isAfter(todayInDetroit);
    }

    /**
     * Resolves the portal home dashboard for {@code actorUserId} (guardian linked students and/or own student account).
     */
    public PortalHomeView resolvePortalHome(DataSource ds, long actorUserId) {
        Objects.requireNonNull(ds, "ds");
        JdbcClient jdbc = JdbcClient.create(ds);

        Optional<UserRow> userOpt = findActiveUser(jdbc, actorUserId);
        if (userOpt.isEmpty()) {
            return new PortalHomeView(ViewerRole.NONE, "", null, null, List.of(), null);
        }
        UserRow user = userOpt.get();
        LocalDate today = todayInDistrictZone();

        Optional<Long> ownStudentId = findOwnStudentId(jdbc, actorUserId);
        Optional<GuardianRow> guardianOpt = findGuardianForUser(jdbc, actorUserId);

        if (guardianOpt.isPresent()) {
            GuardianRow guardian = guardianOpt.get();
            List<LinkedStudentCard> cards = loadGuardianStudentCards(jdbc, guardian.id(), today);
            if (!cards.isEmpty() || ownStudentId.isEmpty()) {
                ViewerRole role = !cards.isEmpty() ? ViewerRole.GUARDIAN : ViewerRole.NONE;
                boolean anyCustodyRestriction = hasAnyCustodyRestrictionOnGuardian(jdbc, guardian.id());
                String safeEmail = anyCustodyRestriction ? null : guardian.email();
                String safePhone = anyCustodyRestriction ? null : guardian.preferredPhone();
                return new PortalHomeView(role, user.displayName(), safeEmail, safePhone, cards, ownStudentId.orElse(null));
            }
        }

        if (ownStudentId.isPresent()) {
            long studentId = ownStudentId.get();
            Optional<StudentBasicRow> studentOpt = findStudentBasic(jdbc, studentId);
            if (studentOpt.isPresent()) {
                StudentBasicRow st = studentOpt.get();
                boolean adult = isAdultStudent(st.birthDate(), today);
                LinkedStudentCard selfCard = new LinkedStudentCard(
                        st.id(), st.sisId(), st.displayName(), st.gradeLevel(), st.schoolName(),
                        "Self", AccessStatus.ALLOWED, adult, true, true, true);
                return new PortalHomeView(ViewerRole.STUDENT, user.displayName(), user.email(), null,
                        List.of(selfCard), studentId);
            }
        }

        return new PortalHomeView(ViewerRole.NONE, user.displayName(), null, null, List.of(), null);
    }

    /**
     * Evaluates whether {@code actorUserId} may access {@code studentId} in the portal, enforcing link status,
     * {@code has_portal_access}, {@code can_view_grades}, {@code can_view_attendance}, {@code custody_restrictions},
     * and the FERPA Age-18 Transfer of Rights gate.
     */
    public AccessDecision authorizeStudentAccess(DataSource ds, long actorUserId, long studentId) {
        Objects.requireNonNull(ds, "ds");
        JdbcClient jdbc = JdbcClient.create(ds);

        if (findActiveUser(jdbc, actorUserId).isEmpty()) {
            return new AccessDecision(AccessStatus.UNLINKED, ViewerRole.NONE, null, studentId,
                    false, false, false, false, false, false);
        }

        Optional<StudentBasicRow> studentOpt = findStudentBasic(jdbc, studentId);
        if (studentOpt.isEmpty()) {
            return new AccessDecision(AccessStatus.STUDENT_NOT_FOUND, ViewerRole.NONE, null, studentId,
                    false, false, false, false, false, false);
        }
        StudentBasicRow student = studentOpt.get();
        LocalDate today = todayInDistrictZone();
        boolean adult = isAdultStudent(student.birthDate(), today);

        Optional<Long> ownStudentId = findOwnStudentId(jdbc, actorUserId);
        if (ownStudentId.isPresent() && ownStudentId.get().longValue() == studentId) {
            return new AccessDecision(AccessStatus.ALLOWED, ViewerRole.STUDENT, null, studentId,
                    adult, true, true, true, true, false);
        }

        Optional<GuardianRow> guardianOpt = findGuardianForUser(jdbc, actorUserId);
        if (guardianOpt.isEmpty()) {
            return new AccessDecision(AccessStatus.UNLINKED, ViewerRole.NONE, null, studentId,
                    adult, false, false, false, false, false);
        }
        long guardianId = guardianOpt.get().id();

        Optional<LinkRow> linkOpt = findActiveGuardianLink(jdbc, studentId, guardianId);
        if (linkOpt.isEmpty()) {
            return new AccessDecision(AccessStatus.UNLINKED, ViewerRole.GUARDIAN, guardianId, studentId,
                    adult, false, false, false, false, false);
        }
        LinkRow link = linkOpt.get();
        GuardianPortalFlags flags = GuardianPortalFlags.fromLink(link.educationalRights(), link.flagsJson());

        if (!flags.hasPortalAccess()) {
            return new AccessDecision(AccessStatus.PORTAL_ACCESS_DISABLED, ViewerRole.GUARDIAN, guardianId, studentId,
                    adult, false, false, false, false, flags.custodyRestrictions());
        }

        boolean consentGranted = hasActiveFerpaWaiver(jdbc, studentId, guardianId, today);
        if (adult && !consentGranted) {
            return new AccessDecision(AccessStatus.AGE_18_CONSENT_REQUIRED, ViewerRole.GUARDIAN, guardianId, studentId,
                    true, false, true, false, false, flags.custodyRestrictions());
        }

        return new AccessDecision(
                AccessStatus.ALLOWED,
                ViewerRole.GUARDIAN,
                guardianId,
                studentId,
                adult,
                consentGranted,
                true,
                flags.canViewGrades(),
                flags.canViewAttendance(),
                flags.custodyRestrictions());
    }

    /**
     * Returns every student ID in the district that {@code actorUserId} is permitted to view as a portal user
     * (honoring {@code has_portal_access} and the FERPA Age-18 gate). Used by {@code /api/v1} for guardian and
     * student tokens.
     */
    public List<Long> portalVisibleStudentIds(DataSource ds, long actorUserId) {
        Objects.requireNonNull(ds, "ds");
        JdbcClient jdbc = JdbcClient.create(ds);
        if (findActiveUser(jdbc, actorUserId).isEmpty()) {
            return List.of();
        }
        List<Long> visible = new ArrayList<>();
        findOwnStudentId(jdbc, actorUserId).ifPresent(visible::add);

        LocalDate today = todayInDistrictZone();
        Optional<GuardianRow> guardianOpt = findGuardianForUser(jdbc, actorUserId);
        if (guardianOpt.isPresent()) {
            for (LinkedStudentCard card : loadGuardianStudentCards(jdbc, guardianOpt.get().id(), today)) {
                if (card.allowed() && !visible.contains(card.studentId())) {
                    visible.add(card.studentId());
                }
            }
        }
        return List.copyOf(visible);
    }

    /**
     * Loads the student's portal snapshot and runs {@link WhatIfCalculator} purely in memory for the selected
     * course section when {@code hypotheticalScores} is non-empty. Performs ZERO database writes.
     */
    public Optional<StudentPortalView> loadStudentPortalView(
            DataSource ds,
            long actorUserId,
            long studentId,
            Long selectedSectionId,
            Map<Long, BigDecimal> hypotheticalScores) {
        Objects.requireNonNull(ds, "ds");
        AccessDecision decision = authorizeStudentAccess(ds, actorUserId, studentId);
        if (!decision.allowed()) {
            return Optional.empty();
        }

        JdbcClient jdbc = JdbcClient.create(ds);
        StudentBasicRow student = findStudentBasic(jdbc, studentId).orElseThrow();

        String safeAddress = resolveSafeHouseholdAddress(jdbc, studentId, decision);

        List<CoursePortalSection> courses = decision.canViewGrades()
                ? loadPublishedCourses(jdbc, studentId, selectedSectionId, hypotheticalScores)
                : List.of();

        Long effectiveSectionId = selectedSectionId;
        if (!courses.isEmpty()) {
            boolean matched = selectedSectionId != null
                    && courses.stream().anyMatch(c -> c.sectionId() == selectedSectionId.longValue());
            if (!matched) {
                effectiveSectionId = courses.getFirst().sectionId();
            }
        }

        AttendancePortalSummary attendance = decision.canViewAttendance()
                ? loadAttendanceSummary(jdbc, studentId)
                : null;

        List<StudentGuardianConsentView> consents = decision.viewerRole() == ViewerRole.STUDENT
                ? loadGuardianConsentsForStudent(jdbc, studentId, todayInDistrictZone())
                : List.of();

        return Optional.of(new StudentPortalView(
                decision,
                student.id(),
                student.sisId(),
                student.displayName(),
                student.gradeLevel(),
                student.schoolId(),
                student.schoolName(),
                safeAddress,
                effectiveSectionId,
                courses,
                attendance,
                consents));
    }

    /**
     * Records an adult FERPA waiver ({@code student_consent} or {@code tax_dependent}) in
     * {@code dbo.student_ferpa_waivers}, audited via {@link ActorContextConnection}.
     *
     * <p>When invoked by a student portal user, verifies the student is accessing their own record and has
     * reached age 18 in {@code America/Detroit}.
     */
    public long grantAdultFerpaConsent(
            DataSource ds,
            long actorUserId,
            long studentId,
            long guardianId,
            String waiverType,
            LocalDate expiresOn,
            String note) {
        Objects.requireNonNull(ds, "ds");
        String effectiveType = waiverType == null || waiverType.isBlank() ? "student_consent" : waiverType.trim();
        if (!"student_consent".equals(effectiveType) && !"tax_dependent".equals(effectiveType)) {
            throw new IllegalArgumentException("waiverType must be student_consent or tax_dependent");
        }
        LocalDate today = todayInDistrictZone();
        if (expiresOn != null && expiresOn.isBefore(today)) {
            throw new IllegalArgumentException("expiresOn cannot be before effective_on");
        }

        return inAuditedTx(ds, actorUserId, jdbc -> {
            StudentBasicRow student = findStudentBasic(jdbc, studentId)
                    .orElseThrow(() -> new IllegalArgumentException("Student not found"));
            if ("student_consent".equals(effectiveType) && !isAdultStudent(student.birthDate(), today)) {
                throw new IllegalStateException("FERPA adult student consent requires the student to be 18 or older.");
            }
            if (findActiveGuardianLink(jdbc, studentId, guardianId).isEmpty()) {
                throw new IllegalArgumentException("Guardian is not actively linked to this student.");
            }
            return jdbc.sql("""
                    INSERT INTO dbo.student_ferpa_waivers
                        (student_id, guardian_id, waiver_type, effective_on, expires_on, recorded_by_user_id, note)
                    VALUES (?, ?, ?, ?, ?, ?, ?);
                    SELECT CAST(SCOPE_IDENTITY() AS BIGINT)
                    """)
                    .params(
                            studentId,
                            guardianId,
                            effectiveType,
                            java.sql.Date.valueOf(today),
                            expiresOn == null ? new SqlParameterValue(Types.DATE, null) : java.sql.Date.valueOf(expiresOn),
                            actorUserId,
                            note == null || note.isBlank() ? new SqlParameterValue(Types.NVARCHAR, null) : note.trim())
                    .query(Long.class)
                    .single();
        });
    }

    /**
     * Revokes all active FERPA adult waivers for {@code (studentId, guardianId)}, immediately re-blocking
     * parent/guardian portal and API access for an 18+ student.
     */
    public int revokeAdultFerpaConsent(DataSource ds, long actorUserId, long studentId, long guardianId) {
        Objects.requireNonNull(ds, "ds");
        return inAuditedTx(ds, actorUserId, jdbc -> jdbc.sql("""
                UPDATE dbo.student_ferpa_waivers
                SET revoked_at = SYSUTCDATETIME(),
                    revoked_by_user_id = ?,
                    updated_at = SYSUTCDATETIME()
                WHERE student_id = ?
                  AND guardian_id = ?
                  AND revoked_at IS NULL
                """)
                .params(actorUserId, studentId, guardianId)
                .update());
    }

    /**
     * Links {@code studentUserId} as the portal sign-in account for {@code studentId}, refusing collisions with
     * staff role holders, guardians, or another student.
     */
    public void linkStudentAccount(DataSource ds, long actorUserId, long studentId, long studentUserId) {
        Objects.requireNonNull(ds, "ds");
        inAuditedTx(ds, actorUserId, jdbc -> {
            if (findActiveUser(jdbc, studentUserId).isEmpty()) {
                throw new IllegalArgumentException("Target user account was not found or is inactive.");
            }
            Integer staffCount = jdbc.sql("SELECT COUNT(*) FROM dbo.user_role_assignments WHERE user_id = ? AND active = 1")
                    .param(studentUserId).query(Integer.class).single();
            if (staffCount != null && staffCount > 0) {
                throw new IllegalStateException("Cannot link an active staff user account as a student portal account.");
            }
            Integer guardianCount = jdbc.sql("SELECT COUNT(*) FROM dbo.guardians WHERE user_id = ?")
                    .param(studentUserId).query(Integer.class).single();
            if (guardianCount != null && guardianCount > 0) {
                throw new IllegalStateException("Cannot link a guardian user account as a student portal account.");
            }
            Optional<Long> existingOwner = findOwnStudentId(jdbc, studentUserId);
            if (existingOwner.isPresent() && existingOwner.get().longValue() != studentId) {
                throw new IllegalStateException("That user account is already linked to another student.");
            }

            String existingJson = jdbc.sql("SELECT custom_fields_json FROM dbo.students WHERE id = ?")
                    .param(studentId)
                    .query((rs, n) -> {
                        String raw = rs.getString(1);
                        return raw == null ? "" : raw;
                    })
                    .optional()
                    .orElseThrow(() -> new IllegalArgumentException("Student not found"));
            Map<String, Object> fields = new LinkedHashMap<>();
            if (existingJson != null && !existingJson.isBlank()) {
                fields.putAll(JSON.readValue(existingJson, MAP_TYPE));
            }
            fields.put(PORTAL_USER_ID_JSON_KEY, studentUserId);
            jdbc.sql("UPDATE dbo.students SET custom_fields_json = ?, updated_at = SYSUTCDATETIME() WHERE id = ?")
                    .params(JSON.writeValueAsString(fields), studentId)
                    .update();
            return null;
        });
    }

    /**
     * Updates {@code dbo.student_guardians.flags_json} with typed portal access and custody flags, recording
     * the change in {@code dbo.record_changes}.
     */
    public void updateGuardianPortalFlags(
            DataSource ds,
            long actorUserId,
            long studentGuardianLinkId,
            GuardianPortalFlags flags) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(flags, "flags");
        inAuditedTx(ds, actorUserId, jdbc -> {
            String oldFlags = jdbc.sql("SELECT flags_json FROM dbo.student_guardians WHERE id = ? AND ended_at IS NULL")
                    .param(studentGuardianLinkId)
                    .query(String.class)
                    .optional()
                    .orElseThrow(() -> new IllegalArgumentException("Active guardian link not found"));
            String updatedFlags = flags.mergeIntoFlagsJson(oldFlags);
            jdbc.sql("UPDATE dbo.student_guardians SET flags_json = ?, updated_at = SYSUTCDATETIME() WHERE id = ?")
                    .params(updatedFlags, studentGuardianLinkId)
                    .update();
            if (!Objects.equals(oldFlags, updatedFlags)) {
                jdbc.sql("""
                        INSERT INTO dbo.record_changes
                            (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
                        VALUES (N'student_guardians', ?, 'UPDATE', N'flags_json', ?, ?, ?)
                        """)
                        .params(studentGuardianLinkId, oldFlags, updatedFlags, actorUserId)
                        .update();
            }
            return null;
        });
    }

    /**
     * Issues a single-use 7-day guardian portal invitation storing ONLY the SHA-256 {@code token_hash} in
     * {@code dbo.guardian_invitations}.
     */
    public IssuedInvitation issueGuardianInvitation(
            DataSource ds,
            long actorUserId,
            long studentId,
            long guardianId,
            long schoolId,
            String email) {
        Objects.requireNonNull(ds, "ds");
        OpaqueTokenGenerator.IssuedToken issued =
                tokenGenerator.issue(OpaqueTokenGenerator.TokenType.AUTHORIZATION_CODE);
        Instant expiresAt = clock.instant().plusSeconds(7L * 24 * 3600);
        return inAuditedTx(ds, actorUserId, jdbc -> {
            jdbc.sql("""
                    UPDATE dbo.guardian_invitations
                    SET status = N'revoked', updated_at = SYSUTCDATETIME()
                    WHERE guardian_id = ? AND student_id = ? AND status = N'pending'
                    """)
                    .params(guardianId, studentId)
                    .update();
            long id = jdbc.sql("""
                    INSERT INTO dbo.guardian_invitations
                        (student_id, guardian_id, school_id, email, token_hash, status, expires_at, created_by_user_id)
                    VALUES (?, ?, ?, ?, ?, N'pending', ?, ?);
                    SELECT CAST(SCOPE_IDENTITY() AS BIGINT)
                    """)
                    .params(
                            studentId,
                            guardianId,
                            schoolId,
                            email == null || email.isBlank() ? new SqlParameterValue(Types.NVARCHAR, null) : email.trim(),
                            issued.tokenHash(),
                            Timestamp.from(expiresAt),
                            actorUserId)
                    .query(Long.class)
                    .single();
            return new IssuedInvitation(id, issued.rawToken(), issued.tokenHash(), expiresAt);
        });
    }

    /** Claims a pending guardian invitation and links {@code claimingUserId} to {@code dbo.guardians.user_id}. */
    public boolean claimGuardianInvitation(DataSource ds, String rawToken, long claimingUserId) {
        Objects.requireNonNull(ds, "ds");
        if (rawToken == null || rawToken.isBlank()) {
            return false;
        }
        String tokenHash = OpaqueTokenGenerator.hash(rawToken.trim());
        Instant now = clock.instant();
        return inAuditedTx(ds, claimingUserId, jdbc -> {
            Optional<Long> guardianIdOpt = jdbc.sql("""
                    SELECT guardian_id
                    FROM dbo.guardian_invitations
                    WHERE token_hash = ?
                      AND status = N'pending'
                      AND expires_at > ?
                    """)
                    .params(tokenHash, Timestamp.from(now))
                    .query(Long.class)
                    .optional();
            if (guardianIdOpt.isEmpty()) {
                return false;
            }
            int claimed = jdbc.sql("""
                    UPDATE dbo.guardian_invitations
                    SET status = N'claimed',
                        claimed_by_user_id = ?,
                        claimed_at = ?,
                        updated_at = SYSUTCDATETIME()
                    WHERE token_hash = ?
                      AND status = N'pending'
                      AND expires_at > ?
                    """)
                    .params(claimingUserId, Timestamp.from(now), tokenHash, Timestamp.from(now))
                    .update();
            if (claimed != 1) {
                return false;
            }
            int linked = jdbc.sql("""
                    UPDATE dbo.guardians
                    SET user_id = ?, updated_at = SYSUTCDATETIME()
                    WHERE id = ? AND (user_id IS NULL OR user_id = ?)
                    """)
                    .params(claimingUserId, guardianIdOpt.get(), claimingUserId)
                    .update();
            if (linked != 1) {
                throw new IllegalStateException("Guardian record is already linked to a different user.");
            }
            return true;
        });
    }

    // ---- Internal queries -------------------------------------------------------------------------------

    private record UserRow(long id, String email, String displayName) {}

    private record GuardianRow(
            long id,
            String firstName,
            String lastName,
            String email,
            String phoneMobile,
            String phoneHome,
            String phoneWork,
            String preferredPhoneKind) {

        String preferredPhone() {
            String candidate = switch (preferredPhoneKind == null ? "mobile" : preferredPhoneKind) {
                case "home" -> phoneHome;
                case "work" -> phoneWork;
                default -> phoneMobile;
            };
            if (candidate != null && !candidate.isBlank()) {
                return candidate;
            }
            for (String p : new String[] {phoneMobile, phoneHome, phoneWork}) {
                if (p != null && !p.isBlank()) {
                    return p;
                }
            }
            return null;
        }
    }

    private record StudentBasicRow(
            long id,
            String sisId,
            String firstName,
            String lastName,
            String preferredFirstName,
            String gradeLevel,
            LocalDate birthDate,
            long schoolId,
            String schoolName) {

        String displayName() {
            String given = preferredFirstName != null && !preferredFirstName.isBlank()
                    ? preferredFirstName
                    : firstName;
            return given + " " + lastName;
        }
    }

    private record LinkRow(long id, Boolean educationalRights, boolean livesWith, String flagsJson, String relationship) {}

    private static Optional<UserRow> findActiveUser(JdbcClient jdbc, long userId) {
        return jdbc.sql("SELECT id, email, display_name FROM dbo.users WHERE id = ? AND status = N'active'")
                .param(userId)
                .query((rs, n) -> new UserRow(rs.getLong("id"), rs.getString("email"), rs.getString("display_name")))
                .optional();
    }

    private static Optional<GuardianRow> findGuardianForUser(JdbcClient jdbc, long userId) {
        return jdbc.sql("""
                SELECT id, first_name, last_name, email, phone_mobile, phone_home, phone_work, preferred_phone_kind
                FROM dbo.guardians
                WHERE user_id = ?
                """)
                .param(userId)
                .query((rs, n) -> new GuardianRow(
                        rs.getLong("id"),
                        rs.getString("first_name"),
                        rs.getString("last_name"),
                        rs.getString("email"),
                        rs.getString("phone_mobile"),
                        rs.getString("phone_home"),
                        rs.getString("phone_work"),
                        rs.getString("preferred_phone_kind")))
                .optional();
    }

    private static Optional<Long> findOwnStudentId(JdbcClient jdbc, long userId) {
        return jdbc.sql("""
                SELECT TOP (1) s.id
                FROM dbo.students s
                JOIN dbo.users u ON u.id = ? AND u.status = N'active'
                WHERE s.status = N'active'
                  AND (
                      TRY_CAST(JSON_VALUE(s.custom_fields_json, N'$.portalUserId') AS BIGINT) = u.id
                      OR (s.edlink_id IS NOT NULL AND u.edlink_id IS NOT NULL AND s.edlink_id = u.edlink_id)
                  )
                ORDER BY s.id
                """)
                .param(userId)
                .query(Long.class)
                .optional();
    }

    private static Optional<StudentBasicRow> findStudentBasic(JdbcClient jdbc, long studentId) {
        return jdbc.sql("""
                SELECT s.id, s.sis_id, s.first_name, s.last_name, s.preferred_first_name, s.grade_level,
                       s.birth_date, s.school_id, sc.name AS school_name
                FROM dbo.students s
                JOIN dbo.schools sc ON sc.id = s.school_id
                WHERE s.id = ?
                """)
                .param(studentId)
                .query((rs, n) -> {
                    java.sql.Date dob = rs.getDate("birth_date");
                    return new StudentBasicRow(
                            rs.getLong("id"),
                            rs.getString("sis_id"),
                            rs.getString("first_name"),
                            rs.getString("last_name"),
                            rs.getString("preferred_first_name"),
                            rs.getString("grade_level"),
                            dob == null ? null : dob.toLocalDate(),
                            rs.getLong("school_id"),
                            rs.getString("school_name"));
                })
                .optional();
    }

    private static Optional<LinkRow> findActiveGuardianLink(JdbcClient jdbc, long studentId, long guardianId) {
        return jdbc.sql("""
                SELECT id, educational_rights, lives_with, flags_json, relationship
                FROM dbo.student_guardians
                WHERE student_id = ? AND guardian_id = ? AND ended_at IS NULL
                """)
                .params(studentId, guardianId)
                .query((rs, n) -> {
                    boolean rightsNotNull = rs.getObject("educational_rights") != null;
                    boolean rightsVal = rs.getBoolean("educational_rights");
                    return new LinkRow(
                            rs.getLong("id"),
                            rightsNotNull ? rightsVal : null,
                            rs.getBoolean("lives_with"),
                            rs.getString("flags_json"),
                            rs.getString("relationship"));
                })
                .optional();
    }

    private static boolean hasActiveFerpaWaiver(JdbcClient jdbc, long studentId, long guardianId, LocalDate today) {
        java.sql.Date sqlToday = java.sql.Date.valueOf(today);
        Integer count = jdbc.sql("""
                SELECT COUNT(*)
                FROM dbo.student_ferpa_waivers
                WHERE student_id = ?
                  AND guardian_id = ?
                  AND revoked_at IS NULL
                  AND effective_on <= ?
                  AND (expires_on IS NULL OR expires_on >= ?)
                """)
                .params(studentId, guardianId, sqlToday, sqlToday)
                .query(Integer.class)
                .single();
        return count != null && count > 0;
    }

    private static boolean hasAnyCustodyRestrictionOnGuardian(JdbcClient jdbc, long guardianId) {
        List<LinkRow> links = jdbc.sql("""
                SELECT id, educational_rights, lives_with, flags_json, relationship
                FROM dbo.student_guardians
                WHERE guardian_id = ? AND ended_at IS NULL
                """)
                .param(guardianId)
                .query((rs, n) -> {
                    boolean rightsNotNull = rs.getObject("educational_rights") != null;
                    boolean rightsVal = rs.getBoolean("educational_rights");
                    return new LinkRow(rs.getLong("id"), rightsNotNull ? rightsVal : null,
                            rs.getBoolean("lives_with"), rs.getString("flags_json"), rs.getString("relationship"));
                })
                .list();
        return links.stream().anyMatch(l -> GuardianPortalFlags.fromLink(l.educationalRights(), l.flagsJson()).custodyRestrictions());
    }

    private static List<LinkedStudentCard> loadGuardianStudentCards(JdbcClient jdbc, long guardianId, LocalDate today) {
        record RawCard(
                long studentId,
                String sisId,
                String firstName,
                String lastName,
                String preferredFirstName,
                String gradeLevel,
                LocalDate birthDate,
                String schoolName,
                String relationship,
                Boolean educationalRights,
                String flagsJson) {}

        List<RawCard> rows = jdbc.sql("""
                SELECT s.id AS student_id, s.sis_id, s.first_name, s.last_name, s.preferred_first_name,
                       s.grade_level, s.birth_date, sc.name AS school_name, sg.relationship,
                       sg.educational_rights, sg.flags_json
                FROM dbo.student_guardians sg
                JOIN dbo.students s ON s.id = sg.student_id
                JOIN dbo.schools sc ON sc.id = s.school_id
                WHERE sg.guardian_id = ?
                  AND sg.ended_at IS NULL
                  AND s.status = N'active'
                ORDER BY s.last_name, s.first_name, s.id
                """)
                .param(guardianId)
                .query((rs, n) -> {
                    boolean rightsNotNull = rs.getObject("educational_rights") != null;
                    boolean rightsVal = rs.getBoolean("educational_rights");
                    java.sql.Date dob = rs.getDate("birth_date");
                    return new RawCard(
                            rs.getLong("student_id"),
                            rs.getString("sis_id"),
                            rs.getString("first_name"),
                            rs.getString("last_name"),
                            rs.getString("preferred_first_name"),
                            rs.getString("grade_level"),
                            dob == null ? null : dob.toLocalDate(),
                            rs.getString("school_name"),
                            rs.getString("relationship"),
                            rightsNotNull ? rightsVal : null,
                            rs.getString("flags_json"));
                })
                .list();

        List<LinkedStudentCard> cards = new ArrayList<>();
        for (RawCard row : rows) {
            GuardianPortalFlags flags = GuardianPortalFlags.fromLink(row.educationalRights(), row.flagsJson());
            if (!flags.hasPortalAccess()) {
                continue;
            }
            boolean adult = isAdultStudent(row.birthDate(), today);
            boolean consent = hasActiveFerpaWaiver(jdbc, row.studentId(), guardianId, today);
            AccessStatus status = (adult && !consent) ? AccessStatus.AGE_18_CONSENT_REQUIRED : AccessStatus.ALLOWED;
            String given = row.preferredFirstName() != null && !row.preferredFirstName().isBlank()
                    ? row.preferredFirstName()
                    : row.firstName();
            // A card locked behind the FERPA Age-18 gate discloses only the name and relationship: no SIS id,
            // grade level, or school, which are education-record data the adult student has not shared.
            boolean locked = status != AccessStatus.ALLOWED;
            cards.add(new LinkedStudentCard(
                    row.studentId(),
                    locked ? null : row.sisId(),
                    given + " " + row.lastName(),
                    locked ? null : row.gradeLevel(),
                    locked ? null : row.schoolName(),
                    row.relationship(),
                    status,
                    adult,
                    consent,
                    status == AccessStatus.ALLOWED && flags.canViewGrades(),
                    status == AccessStatus.ALLOWED && flags.canViewAttendance()));
        }
        return List.copyOf(cards);
    }

    /**
     * Enforces custody address redaction:
     * <ul>
     *   <li>Never shows an address if ANY active guardian link on the student carries {@code custody_restrictions}.</li>
     *   <li>For a guardian viewer, shows the household address ONLY when the viewing guardian shares that exact
     *       household row ({@code dbo.household_members}) and {@code lives_with = 1} — never leaking a co-parent's
     *       separate residential address!</li>
     * </ul>
     */
    private static String resolveSafeHouseholdAddress(JdbcClient jdbc, long studentId, AccessDecision decision) {
        if (decision.custodyRestricted()) {
            return null;
        }
        List<String> allFlags = jdbc.sql("""
                SELECT flags_json
                FROM dbo.student_guardians
                WHERE student_id = ? AND ended_at IS NULL
                """)
                .param(studentId)
                .query(String.class)
                .list();
        for (String flagsJson : allFlags) {
            if (GuardianPortalFlags.fromLink(Boolean.TRUE, flagsJson).custodyRestrictions()) {
                return null;
            }
        }

        if (decision.viewerRole() == ViewerRole.GUARDIAN && decision.guardianId() != null) {
            Optional<LinkRow> link = findActiveGuardianLink(jdbc, studentId, decision.guardianId());
            if (link.isEmpty() || !link.get().livesWith()) {
                return null;
            }
            return jdbc.sql("""
                    SELECT TOP (1) h.street_line_1, h.street_line_2, h.city, h.state_code, h.postal_code
                    FROM dbo.households h
                    JOIN dbo.household_members hs ON hs.household_id = h.id AND hs.student_id = ?
                    JOIN dbo.household_members hg ON hg.household_id = h.id AND hg.guardian_id = ?
                    ORDER BY h.id
                    """)
                    .params(studentId, decision.guardianId())
                    .query((rs, n) -> formatAddress(
                            rs.getString("street_line_1"),
                            rs.getString("street_line_2"),
                            rs.getString("city"),
                            rs.getString("state_code"),
                            rs.getString("postal_code")))
                    .optional()
                    .orElse(null);
        }

        return jdbc.sql("""
                SELECT TOP (1) h.street_line_1, h.street_line_2, h.city, h.state_code, h.postal_code
                FROM dbo.households h
                JOIN dbo.household_members hs ON hs.household_id = h.id AND hs.student_id = ?
                ORDER BY h.id
                """)
                .param(studentId)
                .query((rs, n) -> formatAddress(
                        rs.getString("street_line_1"),
                        rs.getString("street_line_2"),
                        rs.getString("city"),
                        rs.getString("state_code"),
                        rs.getString("postal_code")))
                .optional()
                .orElse(null);
    }

    private static String formatAddress(String s1, String s2, String city, String state, String zip) {
        List<String> parts = new ArrayList<>();
        if (s1 != null && !s1.isBlank()) {
            parts.add(s1.trim());
        }
        if (s2 != null && !s2.isBlank()) {
            parts.add(s2.trim());
        }
        StringBuilder locality = new StringBuilder();
        if (city != null && !city.isBlank()) {
            locality.append(city.trim());
        }
        if (state != null && !state.isBlank()) {
            if (!locality.isEmpty()) {
                locality.append(", ");
            }
            locality.append(state.trim());
        }
        if (zip != null && !zip.isBlank()) {
            if (!locality.isEmpty()) {
                locality.append(' ');
            }
            locality.append(zip.trim());
        }
        if (!locality.isEmpty()) {
            parts.add(locality.toString());
        }
        return parts.isEmpty() ? null : String.join(", ", parts);
    }

    private List<CoursePortalSection> loadPublishedCourses(
            JdbcClient jdbc,
            long studentId,
            Long selectedSectionId,
            Map<Long, BigDecimal> hypotheticalScores) {
        record SectionRow(
                long sectionId,
                long schoolId,
                long schoolYearId,
                Long termId,
                String sectionNumber,
                String room,
                String courseCode,
                String courseTitle) {}

        List<SectionRow> sections = jdbc.sql("""
                SELECT sec.id AS section_id, sec.school_id, sec.school_year_id, sec.term_id,
                       sec.section_number, sec.room, c.course_code, c.title AS course_title
                FROM dbo.student_schedules ss
                JOIN dbo.sections sec ON sec.id = ss.section_id
                JOIN dbo.courses c ON c.id = sec.course_id
                WHERE ss.student_id = ?
                  AND ss.status = N'active'
                  AND sec.active = 1
                ORDER BY c.course_code, sec.section_number, sec.id
                """)
                .param(studentId)
                .query((rs, n) -> {
                    long term = rs.getLong("term_id");
                    Long termObj = rs.wasNull() ? null : term;
                    return new SectionRow(
                            rs.getLong("section_id"),
                            rs.getLong("school_id"),
                            rs.getLong("school_year_id"),
                            termObj,
                            rs.getString("section_number"),
                            rs.getString("room"),
                            rs.getString("course_code"),
                            rs.getString("course_title"));
                })
                .list();

        if (sections.isEmpty()) {
            return List.of();
        }

        LocalDate today = todayInDistrictZone();
        List<CoursePortalSection> result = new ArrayList<>(sections.size());
        boolean hasExplicitSelection = selectedSectionId != null
                && sections.stream().anyMatch(s -> s.sectionId() == selectedSectionId.longValue());

        for (int idx = 0; idx < sections.size(); idx++) {
            SectionRow sec = sections.get(idx);
            String teachers = loadSectionTeacherNames(jdbc, sec.sectionId());
            GradingScale scale = loadScaleForSchool(jdbc, sec.schoolId());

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
                            java.sql.Date.valueOf(today),
                            java.sql.Date.valueOf(today))
                    .query((rs, n) -> new PeriodRow(rs.getLong("id"), rs.getString("name")))
                    .optional();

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

            List<AssignmentEntry> publishedAssignments = periodOpt.isEmpty() ? List.of() : jdbc.sql("""
                    SELECT a.id AS assignment_id, a.category_id, ac.name AS category_name, a.title,
                           a.due_date, a.points_possible, a.counts_in_grade, a.extra_credit,
                           gs.raw_score, gs.status_code
                    FROM dbo.assignments a
                    LEFT JOIN dbo.assignment_categories ac ON ac.id = a.category_id
                    LEFT JOIN dbo.gradebook_scores gs ON gs.assignment_id = a.id AND gs.student_id = ?
                    WHERE a.section_id = ?
                      AND a.grading_period_id = ?
                      AND a.published = 1
                      AND a.active = 1
                    ORDER BY a.sort_order, a.due_date, a.id
                    """)
                    .params(studentId, sec.sectionId(), periodOpt.get().id())
                    .query((rs, n) -> {
                        long catVal = rs.getLong("category_id");
                        Long catId = rs.wasNull() ? null : catVal;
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

            record TermMarkRow(BigDecimal percentage, String letterGrade, String status) {}
            Optional<TermMarkRow> postedMark = periodOpt.isEmpty() ? Optional.empty() : jdbc.sql("""
                    SELECT percentage, letter_grade, status
                    FROM dbo.term_marks
                    WHERE student_id = ?
                      AND section_id = ?
                      AND grading_period_id = ?
                      AND status IN (N'posted', N'approved')
                    """)
                    .params(studentId, sec.sectionId(), periodOpt.get().id())
                    .query((rs, n) -> new TermMarkRow(
                            rs.getBigDecimal("percentage"),
                            rs.getString("letter_grade"),
                            rs.getString("status")))
                    .optional();

            boolean applyWhatIf = (hasExplicitSelection && sec.sectionId() == selectedSectionId.longValue())
                    || (!hasExplicitSelection && idx == 0);
            Map<Long, BigDecimal> overridesForSection = applyWhatIf && hypotheticalScores != null
                    ? hypotheticalScores
                    : Map.of();

            ProjectionResult projection = calculator.project(categories, publishedAssignments, overridesForSection, scale);

            result.add(new CoursePortalSection(
                    sec.sectionId(),
                    sec.courseCode(),
                    sec.courseTitle(),
                    sec.sectionNumber(),
                    sec.room(),
                    teachers,
                    periodOpt.map(PeriodRow::id).orElse(null),
                    periodOpt.map(PeriodRow::name).orElse(null),
                    postedMark.map(TermMarkRow::percentage).orElse(null),
                    postedMark.map(TermMarkRow::letterGrade).orElse(null),
                    postedMark.map(TermMarkRow::status).orElse(null),
                    projection));
        }

        return List.copyOf(result);
    }

    private static String loadSectionTeacherNames(JdbcClient jdbc, long sectionId) {
        List<String> names = jdbc.sql("""
                SELECT u.display_name
                FROM dbo.section_teachers st
                JOIN dbo.users u ON u.id = st.user_id
                WHERE st.section_id = ? AND st.active = 1
                ORDER BY CASE WHEN st.teacher_role = N'primary' THEN 0 ELSE 1 END, st.id
                """)
                .param(sectionId)
                .query(String.class)
                .list();
        return names.isEmpty() ? "Unassigned" : String.join(", ", names);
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

    private static AttendancePortalSummary loadAttendanceSummary(JdbcClient jdbc, long studentId) {
        List<DailyAttendanceItem> allDays = jdbc.sql("""
                SELECT da.attendance_date, da.daily_status, da.minutes_present, da.minutes_scheduled, da.attendance_ratio
                FROM dbo.daily_attendances da
                WHERE da.student_id = ?
                  AND da.daily_status <> N'not_in_session'
                ORDER BY da.attendance_date DESC
                """)
                .param(studentId)
                .query((rs, n) -> new DailyAttendanceItem(
                        rs.getDate("attendance_date").toLocalDate(),
                        rs.getString("daily_status"),
                        rs.getInt("minutes_present"),
                        rs.getInt("minutes_scheduled"),
                        rs.getBigDecimal("attendance_ratio")))
                .list();

        int recorded = allDays.size();
        int present = 0;
        int halfDay = 0;
        int absentExcused = 0;
        int absentUnexcused = 0;
        int tardy = 0;
        BigDecimal attendedEquivalent = BigDecimal.ZERO;

        for (DailyAttendanceItem day : allDays) {
            switch (day.dailyStatus()) {
                case "present" -> {
                    present++;
                    attendedEquivalent = attendedEquivalent.add(BigDecimal.ONE);
                }
                case "tardy" -> {
                    tardy++;
                    attendedEquivalent = attendedEquivalent.add(BigDecimal.ONE);
                }
                case "half_day_present" -> {
                    halfDay++;
                    attendedEquivalent = attendedEquivalent.add(new BigDecimal("0.50"));
                }
                case "absent_excused" -> absentExcused++;
                case "absent_unexcused" -> absentUnexcused++;
                default -> {
                }
            }
        }

        BigDecimal rate = recorded > 0
                ? attendedEquivalent.multiply(HUNDRED).divide(BigDecimal.valueOf(recorded), 2, RoundingMode.HALF_UP)
                : new BigDecimal("100.00");

        List<DailyAttendanceItem> recent = allDays.size() > 20 ? allDays.subList(0, 20) : allDays;
        return new AttendancePortalSummary(
                recorded, present, halfDay, absentExcused, absentUnexcused, tardy, rate, recent);
    }

    private static List<StudentGuardianConsentView> loadGuardianConsentsForStudent(
            JdbcClient jdbc, long studentId, LocalDate today) {
        java.sql.Date sqlToday = java.sql.Date.valueOf(today);
        return jdbc.sql("""
                SELECT g.id AS guardian_id, g.first_name, g.last_name, g.email,
                       g.phone_mobile, g.phone_home, g.phone_work, g.preferred_phone_kind,
                       sg.relationship, sg.educational_rights, sg.flags_json,
                       (SELECT TOP (1) w.created_at
                        FROM dbo.student_ferpa_waivers w
                        WHERE w.student_id = sg.student_id
                          AND w.guardian_id = sg.guardian_id
                          AND w.revoked_at IS NULL
                          AND w.effective_on <= ?
                          AND (w.expires_on IS NULL OR w.expires_on >= ?)
                        ORDER BY w.id DESC) AS consent_granted_at
                FROM dbo.student_guardians sg
                JOIN dbo.guardians g ON g.id = sg.guardian_id
                WHERE sg.student_id = ?
                  AND sg.ended_at IS NULL
                ORDER BY g.last_name, g.first_name, g.id
                """)
                .params(sqlToday, sqlToday, studentId)
                .query((rs, n) -> {
                    boolean rightsNotNull = rs.getObject("educational_rights") != null;
                    boolean rightsVal = rs.getBoolean("educational_rights");
                    GuardianPortalFlags flags = GuardianPortalFlags.fromLink(
                            rightsNotNull ? rightsVal : null,
                            rs.getString("flags_json"));
                    GuardianRow gRow = new GuardianRow(
                            rs.getLong("guardian_id"),
                            rs.getString("first_name"),
                            rs.getString("last_name"),
                            rs.getString("email"),
                            rs.getString("phone_mobile"),
                            rs.getString("phone_home"),
                            rs.getString("phone_work"),
                            rs.getString("preferred_phone_kind"));
                    String display = ((gRow.firstName() == null ? "" : gRow.firstName().trim()) + " "
                            + (gRow.lastName() == null ? "" : gRow.lastName().trim())).trim();
                    Timestamp grantedTs = rs.getTimestamp("consent_granted_at");
                    return new StudentGuardianConsentView(
                            gRow.id(),
                            display.isEmpty() ? "Guardian" : display,
                            rs.getString("relationship"),
                            flags.hasPortalAccess(),
                            flags.custodyRestrictions(),
                            flags.custodyRestrictions() ? null : gRow.email(),
                            flags.custodyRestrictions() ? null : gRow.preferredPhone(),
                            grantedTs != null,
                            grantedTs == null ? null : grantedTs.toInstant());
                })
                .list();
    }

    private static <T> T inAuditedTx(DataSource ds, long actorUserId, java.util.function.Function<JdbcClient, T> work) {
        if (!TransactionSynchronizationManager.isActualTransactionActive()) {
            return new TransactionTemplate(new DataSourceTransactionManager(ds))
                    .execute(status -> inAuditedTx(ds, actorUserId, work));
        }
        Supplier<T> action = () -> work.apply(JdbcClient.create(ds));
        if (actorUserId <= 0) {
            return action.get();
        }
        try {
            return new ActorContextConnection(ds).callAs(actorUserId, c -> action.get());
        } catch (SQLException e) {
            throw new UncategorizedSQLException("Setting audit actor context", null, e);
        }
    }
}
