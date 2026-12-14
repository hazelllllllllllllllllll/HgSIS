package org.hydrogen.domain.substitute;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import javax.sql.DataSource;
import org.hydrogen.db.lock.AppLockService;
import org.hydrogen.domain.scheduling.SchedulingClock;
import org.hydrogen.domain.substitute.SubstituteAccessService.DeskAccess;
import org.hydrogen.domain.substitute.SubstituteModels.AssignmentRequest;
import org.hydrogen.domain.substitute.SubstituteModels.AssignmentResult;
import org.hydrogen.domain.substitute.SubstituteModels.BoardRow;
import org.hydrogen.domain.substitute.SubstituteModels.DeskBoard;
import org.hydrogen.domain.substitute.SubstituteModels.DeskFormData;
import org.hydrogen.domain.substitute.SubstituteModels.IssuedPass;
import org.hydrogen.domain.substitute.SubstituteModels.PersonOption;
import org.hydrogen.domain.substitute.SubstituteModels.TeacherSection;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * The Coverage Desk: create, split and cancel coverage assignments, keep {@code dbo.section_teachers} in step for
 * rostered substitutes and internal prep coverage, issue and revoke Day Passes, and confirm substitute-submitted
 * attendance sheets.
 *
 * <p>Writes to {@code dbo.section_teachers} touch ONLY {@code teacher_role = 'substitute'} rows linked through
 * {@code substitute_assignment_sections}; a cancellation never touches a {@code primary} or {@code co_teacher} row.
 * Every write runs in one transaction under the acting user, so the audit triggers name them.
 */
public class SubstituteCoverageService {

    private static final AppLockService LOCKS = new AppLockService();
    private static final int LOCK_TIMEOUT_SECONDS = 15;
    private static final DateTimeFormatter CLOCK = DateTimeFormatter.ofPattern("h:mm a", Locale.US);

    private final SubstituteAccessService access;
    private final SubstituteDayPassService passes;

    public SubstituteCoverageService(SubstituteAccessService access, SubstituteDayPassService passes) {
        this.access = Objects.requireNonNull(access, "access");
        this.passes = Objects.requireNonNull(passes, "passes");
    }

    // ---- Create ----------------------------------------------------------------------------------------------

    /**
     * Creates a coverage assignment over {@code request.sectionIds()}. A rostered substitute or internal prep teacher
     * is synced onto each section as a date-bounded {@code substitute} row; a walk-in substitute gets a Day Pass,
     * returned once with its plaintext. An unfilled placeholder on the same section and dates is released.
     *
     * @throws SecurityException if the actor may not assign coverage (or issue passes, or grant the gradebook) there
     * @throws IllegalArgumentException for invalid input or a section that already has coverage on those dates
     */
    public AssignmentResult createAssignment(DataSource ds, long actorUserId, AssignmentRequest request) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(request, "request");
        String tier = request.coverageTier();
        if (tier == null || !SubstituteModels.TIERS.containsKey(tier)) {
            throw new IllegalArgumentException("Choose who is covering.");
        }
        String span = SubstituteDb.clean(request.coverageSpan()) == null ? "full_day" : request.coverageSpan();
        if (!SubstituteModels.SPANS.containsKey(span)) {
            throw new IllegalArgumentException("Choose a coverage scope.");
        }
        if (request.startsOn() == null || request.endsOn() == null || request.endsOn().isBefore(request.startsOn())) {
            throw new IllegalArgumentException("Choose a valid date range.");
        }
        if (request.startsOn().plusDays(SubstituteModels.MAX_ASSIGNMENT_DAYS).isBefore(request.endsOn())) {
            throw new IllegalArgumentException("Coverage can span at most one year.");
        }
        Set<Long> sectionIds = new TreeSet<>();
        if (request.sectionIds() != null) {
            for (Long id : request.sectionIds()) {
                if (id != null && id > 0) {
                    sectionIds.add(id);
                }
            }
        }
        if (sectionIds.isEmpty()) {
            throw new IllegalArgumentException("Choose at least one section to cover.");
        }
        String vendor = SubstituteDb.clean(request.externalVendor());
        if (vendor != null && !SubstituteModels.VENDORS.containsKey(vendor)) {
            throw new IllegalArgumentException("Choose a listed agency, or leave it blank.");
        }
        String jobId = SubstituteDb.clean(request.externalJobId());
        if (jobId != null && jobId.length() > 80) {
            throw new IllegalArgumentException("The agency job number can be at most 80 characters.");
        }
        String deskNotes = SubstituteDb.clean(request.deskNotes());
        if (deskNotes != null && deskNotes.length() > 500) {
            throw new IllegalArgumentException("Desk notes can be at most 500 characters.");
        }

        DeskAccess desk = access.deskAccess(ds, actorUserId);
        long schoolId = request.schoolId();
        if (!desk.can(SubstituteAccessService.PERM_ASSIGN, schoolId)) {
            throw new SecurityException("Not authorized to assign coverage at this school.");
        }
        boolean dayPass = SubstituteModels.TIER_DAY_PASS.equals(tier);
        boolean rostered = SubstituteModels.TIER_SUB_ACCOUNT.equals(tier) || SubstituteModels.TIER_INTERNAL_PREP.equals(tier);
        if (dayPass && !desk.can(SubstituteAccessService.PERM_ISSUE_PASS, schoolId)) {
            throw new SecurityException("Not authorized to issue substitute Day Passes at this school.");
        }
        if (request.allowGradebook()) {
            if (!rostered) {
                throw new IllegalArgumentException("Gradebook access is only for a rostered substitute or internal coverage.");
            }
            if (!desk.can(SubstituteAccessService.PERM_GRANT_GRADEBOOK, schoolId)) {
                throw new SecurityException("Not authorized to grant long-term gradebook access.");
            }
        }
        String first = SubstituteDb.clean(request.substituteFirstName());
        String last = SubstituteDb.clean(request.substituteLastName());
        if (dayPass && (first == null || last == null)) {
            throw new IllegalArgumentException("Enter the substitute's first and last name.");
        }
        if (rostered && (request.substituteUserId() == null || request.substituteUserId() <= 0)) {
            throw new IllegalArgumentException("Choose who is covering.");
        }
        if (request.substituteUserId() != null && request.substituteUserId() == request.absentTeacherUserId()) {
            throw new IllegalArgumentException("A teacher cannot cover their own absence.");
        }

        return SubstituteDb.inTransaction(ds, actorUserId, jdbc -> {
            if (rostered) {
                requireRosteredPerson(jdbc, tier, request.substituteUserId(), schoolId);
            }
            for (long sectionId : sectionIds) {
                LOCKS.withTransactionLock(ds, "substitute-section:" + sectionId, LOCK_TIMEOUT_SECONDS, j -> null);
            }
            for (long sectionId : sectionIds) {
                requireTaughtSection(jdbc, sectionId, request.absentTeacherUserId(), schoolId);
                releaseOrRejectOverlap(jdbc, sectionId, request.startsOn(), request.endsOn());
            }

            long assignmentId = jdbc.sql("""
                            INSERT INTO dbo.substitute_assignments
                                (school_id, school_year_id, absent_teacher_user_id, coverage_tier, coverage_span,
                                 substitute_user_id, substitute_first_name, substitute_last_name, substitute_email,
                                 starts_on, ends_on, allow_gradebook, gradebook_granted_by_user_id,
                                 external_vendor, external_job_id, desk_notes, created_by_user_id)
                            VALUES (?, (SELECT TOP (1) id FROM dbo.school_years WHERE is_current = 1 ORDER BY id DESC),
                                    ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?);
                            SELECT CAST(SCOPE_IDENTITY() AS BIGINT)
                            """)
                    .params(schoolId, request.absentTeacherUserId(), tier, span,
                            SubstituteDb.bigint(rostered ? request.substituteUserId() : null),
                            SubstituteDb.text(dayPass ? first : null), SubstituteDb.text(dayPass ? last : null),
                            SubstituteDb.text(SubstituteDb.clean(request.substituteEmail())),
                            SubstituteDb.date(request.startsOn()), SubstituteDb.date(request.endsOn()),
                            request.allowGradebook(),
                            SubstituteDb.bigint(request.allowGradebook() ? actorUserId : null),
                            SubstituteDb.text(vendor), SubstituteDb.text(jobId), SubstituteDb.text(deskNotes),
                            actorUserId)
                    .query(Long.class)
                    .single();

            for (long sectionId : sectionIds) {
                Long sectionTeacherId = null;
                if (rostered) {
                    sectionTeacherId = jdbc.sql("""
                                    INSERT INTO dbo.section_teachers (section_id, user_id, teacher_role, starts_on, ends_on, active)
                                    VALUES (?, ?, N'substitute', ?, ?, 1);
                                    SELECT CAST(SCOPE_IDENTITY() AS BIGINT)
                                    """)
                            .params(sectionId, request.substituteUserId(),
                                    SubstituteDb.date(request.startsOn()), SubstituteDb.date(request.endsOn()))
                            .query(Long.class)
                            .single();
                }
                jdbc.sql("""
                                INSERT INTO dbo.substitute_assignment_sections (assignment_id, section_id, section_teacher_id)
                                VALUES (?, ?, ?)
                                """)
                        .params(assignmentId, sectionId, SubstituteDb.bigint(sectionTeacherId))
                        .update();
            }

            IssuedPass pass = dayPass ? passes.issueInTransaction(ds, jdbc, actorUserId, assignmentId) : null;
            return new AssignmentResult(assignmentId, pass);
        });
    }

    private static void requireRosteredPerson(JdbcClient jdbc, String tier, Long userId, long schoolId) {
        String roleKey = SubstituteModels.TIER_SUB_ACCOUNT.equals(tier) ? "substitute" : "teacher";
        Integer match = jdbc.sql("""
                        SELECT COUNT(*)
                        FROM dbo.user_role_assignments AS ura
                        JOIN dbo.roles AS r ON r.id = ura.role_id
                        JOIN dbo.users AS u ON u.id = ura.user_id AND u.status = N'active'
                        WHERE ura.user_id = ?
                          AND r.role_key = ?
                          AND ura.active = 1
                          AND (ura.ended_at IS NULL OR ura.ended_at > SYSUTCDATETIME())
                          AND (ura.school_id IS NULL OR ura.school_id = ?)
                        """)
                .params(userId, roleKey, schoolId)
                .query(Integer.class)
                .single();
        if (match == null || match == 0) {
            throw new IllegalArgumentException(SubstituteModels.TIER_SUB_ACCOUNT.equals(tier)
                    ? "Choose an active substitute account at this school."
                    : "Choose an active teacher at this school.");
        }
    }

    private static void requireTaughtSection(JdbcClient jdbc, long sectionId, long absentTeacherId, long schoolId) {
        Integer ok = jdbc.sql("""
                        SELECT COUNT(*)
                        FROM dbo.sections AS s
                        WHERE s.id = ?
                          AND s.active = 1
                          AND COALESCE(s.host_school_id, s.school_id) = ?
                          AND EXISTS (
                              SELECT 1 FROM dbo.section_teachers AS st
                              WHERE st.section_id = s.id AND st.user_id = ? AND st.active = 1
                                AND st.teacher_role IN (N'primary', N'co_teacher'))
                        """)
                .params(sectionId, schoolId, absentTeacherId)
                .query(Integer.class)
                .single();
        if (ok == null || ok == 0) {
            throw new IllegalArgumentException("Every covered section must be an active section the absent teacher teaches at this school.");
        }
    }

    /** Overlapping real coverage is refused; an unfilled placeholder on the same section is released. */
    private static void releaseOrRejectOverlap(JdbcClient jdbc, long sectionId, LocalDate startsOn, LocalDate endsOn) {
        record Overlap(long assignmentId, String tier) {}
        List<Overlap> overlaps = jdbc.sql("""
                        SELECT a.id, a.coverage_tier
                        FROM dbo.substitute_assignment_sections AS sas
                        JOIN dbo.substitute_assignments AS a ON a.id = sas.assignment_id
                        WHERE sas.section_id = ?
                          AND a.status = N'active'
                          AND a.starts_on <= ?
                          AND a.ends_on >= ?
                        """)
                .params(sectionId, SubstituteDb.date(endsOn), SubstituteDb.date(startsOn))
                .query((rs, n) -> new Overlap(rs.getLong("id"), rs.getString("coverage_tier")))
                .list();
        for (Overlap overlap : overlaps) {
            if (!SubstituteModels.TIER_UNFILLED.equals(overlap.tier())) {
                throw new IllegalArgumentException("A section already has coverage on those dates.");
            }
            jdbc.sql("DELETE FROM dbo.substitute_assignment_sections WHERE assignment_id = ? AND section_id = ?")
                    .params(overlap.assignmentId(), sectionId)
                    .update();
            jdbc.sql("""
                            UPDATE dbo.substitute_assignments
                            SET status = N'cancelled', updated_at = SYSUTCDATETIME()
                            WHERE id = ?
                              AND NOT EXISTS (SELECT 1 FROM dbo.substitute_assignment_sections WHERE assignment_id = ?)
                            """)
                    .params(overlap.assignmentId(), overlap.assignmentId())
                    .update();
        }
    }

    // ---- Change ------------------------------------------------------------------------------------------------

    /**
     * Cancels an assignment: it stops covering, its synced {@code substitute} section rows go inactive (never a
     * {@code primary} or {@code co_teacher} row), and every live Day Pass is revoked.
     */
    public void cancelAssignment(DataSource ds, long actorUserId, long assignmentId) {
        long schoolId = schoolOfAssignment(ds, assignmentId);
        if (!access.deskAccess(ds, actorUserId).can(SubstituteAccessService.PERM_ASSIGN, schoolId)) {
            throw new SecurityException("Not authorized to change coverage at this school.");
        }
        SubstituteDb.inTransaction(ds, actorUserId, jdbc -> {
            jdbc.sql("""
                            UPDATE dbo.substitute_assignments
                            SET status = N'cancelled', updated_at = SYSUTCDATETIME()
                            WHERE id = ? AND status = N'active'
                            """)
                    .param(assignmentId)
                    .update();
            jdbc.sql("""
                            UPDATE st
                            SET st.active = 0, st.updated_at = SYSUTCDATETIME()
                            FROM dbo.section_teachers AS st
                            JOIN dbo.substitute_assignment_sections AS sas ON sas.section_teacher_id = st.id
                            WHERE sas.assignment_id = ? AND st.teacher_role = N'substitute' AND st.active = 1
                            """)
                    .param(assignmentId)
                    .update();
            passes.revokeForAssignment(jdbc, actorUserId, assignmentId, "assignment_cancelled");
            return null;
        });
    }

    /** Grants or withdraws opt-in long-term gradebook access (rostered substitute or internal coverage only). */
    public void setGradebookAccess(DataSource ds, long actorUserId, long assignmentId, boolean allow) {
        long schoolId = schoolOfAssignment(ds, assignmentId);
        if (!access.deskAccess(ds, actorUserId).can(SubstituteAccessService.PERM_GRANT_GRADEBOOK, schoolId)) {
            throw new SecurityException("Not authorized to grant long-term gradebook access.");
        }
        SubstituteDb.inTransaction(ds, actorUserId, jdbc -> {
            int changed = jdbc.sql("""
                            UPDATE dbo.substitute_assignments
                            SET allow_gradebook = ?, gradebook_granted_by_user_id = ?, updated_at = SYSUTCDATETIME()
                            WHERE id = ? AND status = N'active'
                              AND (? = 0 OR (coverage_tier IN (N'sub_account', N'internal_prep') AND substitute_user_id IS NOT NULL))
                            """)
                    .params(allow, SubstituteDb.bigint(allow ? actorUserId : null), assignmentId, allow ? 1 : 0)
                    .update();
            if (changed == 0) {
                throw new IllegalArgumentException("Gradebook access is only for an active rostered substitute or internal coverage.");
            }
            return null;
        });
    }

    /** Links a Front Desk substitute check-in to the assignment it matches. */
    public void linkVisitor(DataSource ds, long actorUserId, long assignmentId, long visitorEntryId) {
        long schoolId = schoolOfAssignment(ds, assignmentId);
        if (!access.deskAccess(ds, actorUserId).can(SubstituteAccessService.PERM_ISSUE_PASS, schoolId)) {
            throw new SecurityException("Not authorized to link a Day Pass at this school.");
        }
        SubstituteDb.inTransaction(ds, actorUserId, jdbc -> jdbc.sql("""
                                UPDATE dbo.substitute_assignments
                                SET visitor_entry_id = ?, updated_at = SYSUTCDATETIME()
                                WHERE id = ?
                                """)
                        .params(visitorEntryId, assignmentId)
                        .update());
    }

    /**
     * Front Desk check-out hook: revokes the Day Pass of any assignment linked to the visitor entry when the school's
     * {@code auto_revoke_pass_on_visitor_checkout} is on. Returns how many passes were revoked.
     */
    public int onVisitorCheckedOut(DataSource ds, long actorUserId, long visitorEntryId) {
        record Linked(long assignmentId, long schoolId) {}
        List<Linked> linked = JdbcClient.create(ds)
                .sql("SELECT id, school_id FROM dbo.substitute_assignments WHERE visitor_entry_id = ? AND status = N'active'")
                .param(visitorEntryId)
                .query((rs, n) -> new Linked(rs.getLong("id"), rs.getLong("school_id")))
                .list();
        int revoked = 0;
        for (Linked l : linked) {
            if (!access.settings(ds, l.schoolId()).autoRevokeOnVisitorCheckout()) {
                continue;
            }
            revoked += SubstituteDb.inTransaction(ds, actorUserId, jdbc -> jdbc.sql("""
                                    UPDATE dbo.substitute_day_passes
                                    SET revoked_at = SYSUTCDATETIME(), revoked_by_user_id = ?, revoke_reason = N'visitor_checked_out'
                                    WHERE assignment_id = ? AND revoked_at IS NULL
                                    """)
                            .params(actorUserId, l.assignmentId())
                            .update());
        }
        return revoked;
    }

    private long schoolOfAssignment(DataSource ds, long assignmentId) {
        return JdbcClient.create(ds)
                .sql("SELECT school_id FROM dbo.substitute_assignments WHERE id = ?")
                .param(assignmentId)
                .query(Long.class)
                .optional()
                .orElseThrow(() -> new IllegalArgumentException("Coverage assignment not found."));
    }

    // ---- Spot-check ----------------------------------------------------------------------------------------------

    /**
     * Confirms a substitute-submitted attendance sheet: stamps the submission and every substitute mark on it with the
     * clerk and the time. Returns false when the sheet was already confirmed.
     */
    public boolean confirmSubSheet(DataSource ds, long actorUserId, long submissionId) {
        record Sub(long sectionId, LocalDate date, long schoolId) {}
        Sub sub = JdbcClient.create(ds).sql("""
                        SELECT su.section_id, su.attendance_date, a.school_id
                        FROM dbo.attendance_submissions AS su
                        JOIN dbo.substitute_assignments AS a ON a.id = su.substitute_assignment_id
                        WHERE su.id = ?
                        """)
                .param(submissionId)
                .query((rs, n) -> new Sub(rs.getLong("section_id"), rs.getObject("attendance_date", LocalDate.class),
                        rs.getLong("school_id")))
                .optional()
                .orElseThrow(() -> new IllegalArgumentException("That sheet was not submitted by a substitute."));
        if (!access.deskAccess(ds, actorUserId).can(SubstituteAccessService.PERM_ASSIGN, sub.schoolId())) {
            throw new SecurityException("Not authorized to confirm substitute sheets at this school.");
        }
        return SubstituteDb.inTransaction(ds, actorUserId, jdbc -> {
            int changed = jdbc.sql("""
                            UPDATE dbo.attendance_submissions
                            SET clerk_confirmed_at = SYSUTCDATETIME(), clerk_confirmed_by_user_id = ?
                            WHERE id = ? AND clerk_confirmed_at IS NULL
                            """)
                    .params(actorUserId, submissionId)
                    .update();
            if (changed == 0) {
                return false;
            }
            jdbc.sql("""
                            UPDATE dbo.attendance_records
                            SET sub_verified_at = SYSUTCDATETIME(), sub_verified_by_user_id = ?
                            WHERE section_id = ? AND attendance_date = ? AND source = N'substitute' AND sub_verified_at IS NULL
                            """)
                    .params(actorUserId, sub.sectionId(), SubstituteDb.date(sub.date()))
                    .update();
            return true;
        });
    }

    // ---- Reads -----------------------------------------------------------------------------------------------

    /** Today's coverage board for one school. */
    public DeskBoard board(DataSource ds, long actorUserId, long schoolId, LocalDate date) {
        if (!access.deskAccess(ds, actorUserId).can(SubstituteAccessService.PERM_DESK, schoolId)) {
            throw new SecurityException("Not authorized to view the Coverage Desk at this school.");
        }
        List<BoardRow> rows = JdbcClient.create(ds).sql("""
                        SELECT a.id, a.coverage_tier, a.coverage_span, a.starts_on, a.ends_on, a.allow_gradebook,
                               a.absent_teacher_user_id,
                               absent.display_name AS absent_name,
                               CASE WHEN a.substitute_user_id IS NOT NULL THEN subu.display_name COLLATE DATABASE_DEFAULT
                                    WHEN a.substitute_last_name IS NOT NULL
                                         THEN LTRIM(RTRIM(COALESCE(a.substitute_first_name, N'') + N' ' + a.substitute_last_name)) COLLATE DATABASE_DEFAULT
                                    ELSE NULL END AS sub_name,
                               (SELECT COUNT(*) FROM dbo.substitute_assignment_sections AS sas
                                 WHERE sas.assignment_id = a.id) AS section_count,
                               (SELECT STRING_AGG(CAST((c.title COLLATE DATABASE_DEFAULT) + N' ' + (s.section_number COLLATE DATABASE_DEFAULT) AS NVARCHAR(MAX)), N', ')
                                  FROM dbo.substitute_assignment_sections AS sas
                                  JOIN dbo.sections AS s ON s.id = sas.section_id
                                  JOIN dbo.courses AS c ON c.id = s.course_id
                                 WHERE sas.assignment_id = a.id) AS section_summary,
                               (SELECT COUNT(*) FROM dbo.substitute_assignment_sections AS sas
                                  JOIN dbo.attendance_submissions AS su
                                    ON su.section_id = sas.section_id AND su.attendance_date = ?
                                   AND su.substitute_assignment_id = a.id
                                 WHERE sas.assignment_id = a.id) AS submitted_count,
                               (SELECT COUNT(*) FROM dbo.substitute_assignment_sections AS sas
                                  JOIN dbo.attendance_submissions AS su
                                    ON su.section_id = sas.section_id AND su.attendance_date = ?
                                   AND su.substitute_assignment_id = a.id AND su.clerk_confirmed_at IS NULL
                                 WHERE sas.assignment_id = a.id) AS spot_check_count,
                               (SELECT TOP (1) su.id FROM dbo.substitute_assignment_sections AS sas
                                  JOIN dbo.attendance_submissions AS su
                                    ON su.section_id = sas.section_id AND su.attendance_date = ?
                                   AND su.substitute_assignment_id = a.id AND su.clerk_confirmed_at IS NULL
                                 WHERE sas.assignment_id = a.id ORDER BY su.id) AS spot_check_id,
                               p.pass_id, p.code_prefix, p.expires_at, p.revoked_at, p.locked_at, p.expired
                        FROM dbo.substitute_assignments AS a
                        JOIN dbo.users AS absent ON absent.id = a.absent_teacher_user_id
                        LEFT JOIN dbo.users AS subu ON subu.id = a.substitute_user_id
                        OUTER APPLY (
                            SELECT TOP (1) dp.id AS pass_id, dp.code_prefix, dp.expires_at, dp.revoked_at, dp.locked_at,
                                   CASE WHEN dp.expires_at <= SYSUTCDATETIME() THEN 1 ELSE 0 END AS expired
                            FROM dbo.substitute_day_passes AS dp
                            WHERE dp.assignment_id = a.id
                            ORDER BY dp.id DESC
                        ) AS p
                        WHERE a.school_id = ?
                          AND a.status <> N'cancelled'
                          AND a.starts_on <= ?
                          AND a.ends_on >= ?
                        ORDER BY absent.display_name, a.id
                        """)
                .params(SubstituteDb.date(date), SubstituteDb.date(date), SubstituteDb.date(date), schoolId,
                        SubstituteDb.date(date), SubstituteDb.date(date))
                .query((rs, n) -> boardRow(rs))
                .list();

        Set<Long> absent = new HashSet<>();
        JdbcClient.create(ds).sql("""
                        SELECT DISTINCT absent_teacher_user_id FROM dbo.substitute_assignments
                        WHERE school_id = ? AND status <> N'cancelled' AND starts_on <= ? AND ends_on >= ?
                        """)
                .params(schoolId, SubstituteDb.date(date), SubstituteDb.date(date))
                .query(Long.class)
                .list()
                .forEach(absent::add);
        int uncovered = 0;
        int done = 0;
        int total = 0;
        int spot = 0;
        for (BoardRow row : rows) {
            if (row.unfilled()) {
                uncovered += row.sectionCount();
            } else {
                total += row.sectionCount();
            }
            done += row.submittedCount();
            spot += row.needsSpotCheckCount();
        }
        return new DeskBoard(rows, absent.size(), uncovered, done, total, spot);
    }

    private static BoardRow boardRow(ResultSet rs) throws SQLException {
        String tier = rs.getString("coverage_tier");
        long passIdRaw = rs.getLong("pass_id");
        Long passId = rs.wasNull() ? null : passIdRaw;
        String status = null;
        String expires = null;
        if (passId != null) {
            LocalDateTime exp = rs.getObject("expires_at", LocalDateTime.class);
            expires = "Exp " + CLOCK.format(ZonedDateTime.ofInstant(exp.toInstant(ZoneOffset.UTC), SchedulingClock.districtZone()));
            if (rs.getObject("revoked_at") != null) {
                status = "Revoked";
            } else if (rs.getObject("locked_at") != null) {
                status = "Locked";
            } else if (rs.getInt("expired") == 1) {
                status = "Expired";
            } else {
                status = "Active";
            }
        }
        long spotId = rs.getLong("spot_check_id");
        Long spotCheckSubmission = rs.wasNull() ? null : spotId;
        String subName = rs.getString("sub_name");
        return new BoardRow(
                rs.getLong("id"),
                rs.getString("absent_name"),
                subName,
                tier,
                SubstituteModels.TIERS.getOrDefault(tier, tier),
                SubstituteModels.SPANS.getOrDefault(rs.getString("coverage_span"), rs.getString("coverage_span")),
                rs.getObject("starts_on", LocalDate.class).toString(),
                rs.getObject("ends_on", LocalDate.class).toString(),
                rs.getString("section_summary") == null ? "" : rs.getString("section_summary"),
                rs.getInt("section_count"),
                passId,
                passId == null ? null : rs.getString("code_prefix"),
                status,
                expires,
                rs.getInt("submitted_count"),
                rs.getInt("spot_check_count"),
                spotCheckSubmission,
                rs.getBoolean("allow_gradebook"));
    }

    /** The pick lists for the assign-coverage form: teachers with sections at the school, and substitute accounts. */
    public DeskFormData formData(DataSource ds, long actorUserId, long schoolId) {
        if (!access.deskAccess(ds, actorUserId).can(SubstituteAccessService.PERM_DESK, schoolId)) {
            throw new SecurityException("Not authorized to view the Coverage Desk at this school.");
        }
        JdbcClient jdbc = JdbcClient.create(ds);
        List<TeacherSection> sections = jdbc.sql("""
                        SELECT s.id AS section_id, u.id AS teacher_id, u.display_name,
                               (c.title COLLATE DATABASE_DEFAULT) + N' ' + (s.section_number COLLATE DATABASE_DEFAULT)
                               + COALESCE(N' (' + (bp.name COLLATE DATABASE_DEFAULT) + N')', N'') AS label
                        FROM dbo.section_teachers AS st
                        JOIN dbo.sections AS s ON s.id = st.section_id
                        JOIN dbo.courses AS c ON c.id = s.course_id
                        JOIN dbo.users AS u ON u.id = st.user_id AND u.status = N'active'
                        LEFT JOIN dbo.bell_periods AS bp ON bp.id = s.bell_period_id
                        WHERE st.active = 1
                          AND st.teacher_role IN (N'primary', N'co_teacher')
                          AND s.active = 1
                          AND COALESCE(s.host_school_id, s.school_id) = ?
                        ORDER BY u.display_name, bp.sort_order, s.id
                        """)
                .param(schoolId)
                .query((rs, n) -> new TeacherSection(
                        rs.getLong("section_id"), rs.getLong("teacher_id"), rs.getString("display_name"),
                        rs.getString("label")))
                .list();
        List<PersonOption> teachers = new ArrayList<>();
        Set<Long> seen = new HashSet<>();
        for (TeacherSection s : sections) {
            if (seen.add(s.teacherUserId())) {
                teachers.add(new PersonOption(s.teacherUserId(), s.teacherName()));
            }
        }
        List<PersonOption> substituteAccounts = jdbc.sql("""
                        SELECT DISTINCT u.id, u.display_name
                        FROM dbo.user_role_assignments AS ura
                        JOIN dbo.roles AS r ON r.id = ura.role_id AND r.role_key = N'substitute'
                        JOIN dbo.users AS u ON u.id = ura.user_id AND u.status = N'active'
                        WHERE ura.active = 1
                          AND (ura.ended_at IS NULL OR ura.ended_at > SYSUTCDATETIME())
                          AND (ura.school_id IS NULL OR ura.school_id = ?)
                        ORDER BY u.display_name
                        """)
                .param(schoolId)
                .query((rs, n) -> new PersonOption(rs.getLong("id"), rs.getString("display_name")))
                .list();
        return new DeskFormData(teachers, sections, substituteAccounts);
    }

    /** The Day Pass state the desk shows for an assignment, if any (never the secrets). */
    public Optional<Long> latestPassId(DataSource ds, long assignmentId) {
        return JdbcClient.create(ds)
                .sql("SELECT TOP (1) id FROM dbo.substitute_day_passes WHERE assignment_id = ? ORDER BY id DESC")
                .param(assignmentId)
                .query(Long.class)
                .optional();
    }

    /** Convenience for callers that need an {@link Instant} in the district zone. */
    static String clock(Instant instant) {
        return CLOCK.format(ZonedDateTime.ofInstant(instant, SchedulingClock.districtZone()));
    }
}
