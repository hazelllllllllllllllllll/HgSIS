package org.hydrogen.domain.grading.transcript;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import javax.sql.DataSource;
import org.hydrogen.domain.roles.StudentScopeService;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Authorization checks for transcripts, append-only amendments, official/unofficial PDFs,
 * report card PDFs, and registrar term-mark posting / controlled unlock.
 *
 * <p><b>Strict cross-campus FERPA boundary:</b> Transcript access is strictly home-school scoped
 * (matching V010's {@code sis_internal.student_transcript_reached} and V004's seeded permissions).
 * Staff at a host building ({@code center_program} non-primary enrollment), cross-school staff,
 * teachers, and attendance clerks are unconditionally denied access to a student's transcript and PDFs.
 */
public class TranscriptAccessService {

    public static final String PERM_TRANSCRIPTS_DESK = "transcripts.desk";
    public static final String PERM_TRANSCRIPTS_DESK_SCHOOL_WIDE = "transcripts.desk_school_wide";
    public static final String PERM_TRANSCRIPTS_VIEW_SCHOOL = "transcripts.view_school";
    public static final String PERM_TRANSCRIPTS_VIEW_CASELOAD = "transcripts.view_caseload";
    public static final String PERM_TRANSCRIPTS_EDIT = "transcripts.edit";

    /** Schools covered by a user's active role assignments for a given transcript capability. */
    public record SchoolScope(boolean districtWide, Set<Long> schoolIds) {
        public static final SchoolScope NONE = new SchoolScope(false, Set.of());

        public SchoolScope {
            schoolIds = Set.copyOf(Objects.requireNonNull(schoolIds, "schoolIds"));
        }

        public boolean hasAny() {
            return districtWide || !schoolIds.isEmpty();
        }

        public boolean covers(long schoolId) {
            return districtWide || schoolIds.contains(schoolId);
        }
    }

    private final StudentScopeService studentScope;

    public TranscriptAccessService(StudentScopeService studentScope) {
        this.studentScope = Objects.requireNonNull(studentScope, "studentScope");
    }

    /**
     * Whether {@code userId} may view {@code studentId}'s transcript, unofficial transcript PDF, or
     * term report card PDF. Requires {@link StudentScopeService#canView}, a transcript view/edit
     * permission, and an active home-school primary enrollment (or district-wide) assignment.
     */
    public boolean canViewStudentTranscript(DataSource ds, long userId, long studentId) {
        Objects.requireNonNull(ds, "ds");
        if (userId <= 0 || studentId <= 0) {
            return false;
        }
        if (!studentScope.canView(ds, userId, studentId)) {
            return false;
        }
        return hasPrimaryHomeSchoolPermission(
                ds, userId, studentId,
                List.of(PERM_TRANSCRIPTS_VIEW_SCHOOL, PERM_TRANSCRIPTS_VIEW_CASELOAD, PERM_TRANSCRIPTS_EDIT));
    }

    /**
     * Whether {@code userId} may amend {@code studentId}'s transcript entries. Strictly requires
     * {@code transcripts.edit} at the student's home (primary) school or district-wide.
     */
    public boolean canAmendStudentTranscript(DataSource ds, long userId, long studentId) {
        Objects.requireNonNull(ds, "ds");
        if (userId <= 0 || studentId <= 0) {
            return false;
        }
        if (!studentScope.canView(ds, userId, studentId)) {
            return false;
        }
        return hasPrimaryHomeSchoolPermission(ds, userId, studentId, List.of(PERM_TRANSCRIPTS_EDIT));
    }

    /** Whether {@code userId} may download an official (unwatermarked, signed) transcript PDF. */
    public boolean canDownloadOfficialTranscript(DataSource ds, long userId, long studentId) {
        return canAmendStudentTranscript(ds, userId, studentId);
    }

    /**
     * Schools where {@code userId} may open the Term Marks Posting desk. The desk lists every student's marks
     * at a school, so it needs a school-wide permission; the bare {@code transcripts.desk} menu permission
     * (which only shows the menu entry, e.g. to a counselor with a caseload) is not enough.
     */
    public SchoolScope postingViewScope(DataSource ds, long userId) {
        return schoolScopeForPermissions(
                ds, userId,
                List.of(PERM_TRANSCRIPTS_DESK_SCHOOL_WIDE, PERM_TRANSCRIPTS_VIEW_SCHOOL, PERM_TRANSCRIPTS_EDIT));
    }

    /** Schools where {@code userId} may post term marks or perform controlled unlocks. */
    public SchoolScope postingWriteScope(DataSource ds, long userId) {
        return schoolScopeForPermissions(ds, userId, List.of(PERM_TRANSCRIPTS_EDIT));
    }

    public boolean canViewPostingDesk(DataSource ds, long userId) {
        return postingViewScope(ds, userId).hasAny();
    }

    public boolean canPostOrUnlockAtSchool(DataSource ds, long userId, long schoolId) {
        return schoolId > 0 && postingWriteScope(ds, userId).covers(schoolId);
    }

    public void requireCanViewStudentTranscript(DataSource ds, long userId, long studentId) {
        if (!canViewStudentTranscript(ds, userId, studentId)) {
            throw new TranscriptAccessDeniedException(
                    "You do not have home-school transcript view access for this student.");
        }
    }

    public void requireCanAmendStudentTranscript(DataSource ds, long userId, long studentId) {
        if (!canAmendStudentTranscript(ds, userId, studentId)) {
            throw new TranscriptAccessDeniedException(
                    "You do not have permission to amend this student's transcript.");
        }
    }

    /**
     * Refuses {@code userId} unless they may post or unlock at <em>some</em> school, and returns that scope.
     * Run before any lookup or input validation so an unprivileged caller always gets the same refusal.
     */
    public SchoolScope requirePostingWriteScope(DataSource ds, long userId) {
        SchoolScope scope = postingWriteScope(ds, userId);
        if (!scope.hasAny()) {
            throw new TranscriptAccessDeniedException(
                    "You do not have permission to post or unlock term marks.");
        }
        return scope;
    }

    public void requireCanPostOrUnlockAtSchool(DataSource ds, long userId, long schoolId) {
        if (!canPostOrUnlockAtSchool(ds, userId, schoolId)) {
            throw new TranscriptAccessDeniedException(
                    "You do not have permission to post or unlock term marks for this school.");
        }
    }

    private static boolean hasPrimaryHomeSchoolPermission(
            DataSource ds, long userId, long studentId, List<String> permissionKeys) {
        String placeholders = String.join(", ", permissionKeys.stream().map(k -> "?").toList());
        List<Object> params = new ArrayList<>();
        params.add(studentId);
        params.add(userId);
        params.addAll(permissionKeys);

        String sql = """
                SELECT COUNT(*)
                FROM dbo.students s
                WHERE s.id = ?
                  AND EXISTS (
                      SELECT 1
                      FROM dbo.user_role_assignments ura
                      JOIN dbo.roles r ON r.id = ura.role_id
                      JOIN dbo.users u ON u.id = ura.user_id
                      JOIN dbo.role_permissions rp ON rp.role_id = r.id
                      WHERE ura.user_id = ?
                        AND ura.active = 1
                        AND (ura.ended_at IS NULL OR ura.ended_at > SYSUTCDATETIME())
                        AND u.status = N'active'
                        AND r.reach IN (N'open_enrollments', N'all_enrollments')
                        AND rp.permission_key IN (""" + placeholders + """
                        )
                        AND (
                            ura.school_id IS NULL
                            OR EXISTS (
                                SELECT 1
                                FROM dbo.enrollments e
                                WHERE e.student_id = s.id
                                  AND e.school_id = ura.school_id
                                  AND e.is_primary = 1
                                  AND e.enrollment_role <> N'center_program'
                                  AND (r.reach = N'all_enrollments' OR e.end_date IS NULL)
                            )
                            OR (
                                NOT EXISTS (
                                    SELECT 1 FROM dbo.enrollments ep
                                    WHERE ep.student_id = s.id AND ep.is_primary = 1
                                )
                                AND NOT EXISTS (
                                    SELECT 1 FROM dbo.enrollments ec
                                    WHERE ec.student_id = s.id
                                      AND ec.school_id = ura.school_id
                                      AND ec.enrollment_role = N'center_program'
                                )
                                AND s.school_id = ura.school_id
                            )
                        )
                  )
                """;
        Integer count = JdbcClient.create(ds).sql(sql).params(params).query(Integer.class).single();
        return count != null && count > 0;
    }

    private static SchoolScope schoolScopeForPermissions(DataSource ds, long userId, List<String> permissionKeys) {
        Objects.requireNonNull(ds, "ds");
        if (userId <= 0 || permissionKeys.isEmpty()) {
            return SchoolScope.NONE;
        }
        String placeholders = String.join(", ", permissionKeys.stream().map(k -> "?").toList());
        List<Object> params = new ArrayList<>();
        params.add(userId);
        params.addAll(permissionKeys);
        List<Long> rows = JdbcClient.create(ds)
                .sql("""
                        SELECT DISTINCT ura.school_id
                        FROM dbo.user_role_assignments ura
                        JOIN dbo.users u ON u.id = ura.user_id
                        JOIN dbo.roles r ON r.id = ura.role_id
                        JOIN dbo.role_permissions rp ON rp.role_id = r.id
                        WHERE ura.user_id = ?
                          AND ura.active = 1
                          AND (ura.ended_at IS NULL OR ura.ended_at > SYSUTCDATETIME())
                          AND u.status = N'active'
                          AND r.reach IN (N'open_enrollments', N'all_enrollments')
                          AND rp.permission_key IN (""" + placeholders + ")")
                .params(params)
                .query((rs, n) -> {
                    long schoolId = rs.getLong("school_id");
                    return rs.wasNull() ? null : schoolId;
                })
                .list();
        if (rows.isEmpty()) {
            return SchoolScope.NONE;
        }
        Set<Long> schools = new LinkedHashSet<>();
        for (Long schoolId : rows) {
            if (schoolId == null) {
                return new SchoolScope(true, Set.of());
            }
            schools.add(schoolId);
        }
        return new SchoolScope(false, schools);
    }
}
