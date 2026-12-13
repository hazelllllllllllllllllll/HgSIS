-- District database: reporting views over sections, student schedules, period attendance and the daily rollup,
-- scoped to the session's user by that user's active role assignments (V004) and the role's reach.
--
-- No row-level security policy: each view filters itself, and sis_query reads it through the ownership chain
-- (every object here and every dbo table is owned by dbo, so SQL Server checks SELECT on the view only, and
-- V003's DENY on dbo and sis_internal still stops sis_query reading the tables or calling the helpers directly).
--
-- The user is whoever the session named in SESSION_CONTEXT(N'sis_user_id'). Unlike V003's students_v these views
-- use TRY_CAST, so a session that named nobody, a blank value or something that is not a number sees no rows
-- rather than an error. An inactive user, or one with no active assignment, sees no rows.
--
-- How an assignment reaches rows (school_id null on the assignment means every school):
--   * open_enrollments / all_enrollments ("office" reach): every row of a student whose PRIMARY enrollment is at
--     the assignment's school (open_enrollments: end_date IS NULL; all_enrollments: any), or any student at all
--     when the assignment is district-wide; plus the rows of any section the school offers (sections.school_id)
--     or hosts (sections.host_school_id). A non-primary enrollment (center program, shared time) does not give
--     whole-student reach, so a center's office sees a visiting student in the center's sections only, even when
--     the student holds a center_program enrollment there.
--   * own_classes: the rows of the sections the user actively teaches (section_teachers), at the assignment's
--     school or host school, and nothing else.
--   * caseload, iep_caseload, none: no student rows here yet (the caseload tables arrive later).
-- The daily rollup is the home school's record: only an office-reach assignment at daily_attendances.home_school_id
-- (with the matching enrollment) or district-wide reaches it. A host-school teacher or office does not.

-- The session user's active assignments, with their role's reach.
CREATE FUNCTION sis_internal.session_grants()
RETURNS TABLE
AS
RETURN
    SELECT ura.school_id, r.reach
    FROM dbo.user_role_assignments AS ura
    JOIN dbo.roles AS r ON r.id = ura.role_id
    JOIN dbo.users AS u ON u.id = ura.user_id
    WHERE ura.active = 1
      AND (ura.ended_at IS NULL OR ura.ended_at > SYSUTCDATETIME())
      AND u.status = N'active'
      AND ura.user_id = TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_user_id') AS NVARCHAR(32)))), N'') AS BIGINT);
GO

-- One row when an office-reach assignment reaches the student through an enrollment.
--   @school_id null: whole-student reach; a school assignment needs the student's primary enrollment there
--   (and matching @school_year_id when supplied, so a prior-year school cannot view a transferred student's
--   new school's current-year schedule or attendance).
--   @school_id set: reach to that school's own record of the student (the daily rollup); only assignments at that
--   school (with an enrollment there) or district-wide count.
CREATE FUNCTION sis_internal.student_reached_by_enrollment(@student_id BIGINT, @school_id BIGINT, @school_year_id BIGINT)
RETURNS TABLE
AS
RETURN
    SELECT 1 AS reached
    WHERE EXISTS (
        SELECT 1
        FROM sis_internal.session_grants() AS g
        JOIN dbo.enrollments AS e
          ON e.student_id = @student_id
         AND (g.school_id IS NULL OR e.school_id = g.school_id)
         AND (g.reach = N'all_enrollments' OR e.end_date IS NULL)
         AND (@school_year_id IS NULL OR g.school_id IS NULL OR e.school_year_id = @school_year_id)
        WHERE g.reach IN (N'open_enrollments', N'all_enrollments')
          AND (
            (@school_id IS NULL AND (g.school_id IS NULL OR e.is_primary = 1))
            OR (@school_id IS NOT NULL AND (g.school_id IS NULL OR g.school_id = @school_id))
          )
    );
GO

-- One row when the session user may see a section's roster rows: an office-reach assignment district-wide or at
-- the school that offers or hosts it, or an own_classes assignment there and a currently active, in-date
-- section_teachers row (UTC date boundary).
CREATE FUNCTION sis_internal.section_roster_reached(@section_id BIGINT)
RETURNS TABLE
AS
RETURN
    SELECT 1 AS reached
    FROM dbo.sections AS s
    WHERE s.id = @section_id
      AND (
        EXISTS (
            SELECT 1
            FROM sis_internal.session_grants() AS g
            WHERE g.reach IN (N'open_enrollments', N'all_enrollments')
              AND (g.school_id IS NULL OR g.school_id = s.school_id OR g.school_id = s.host_school_id)
        )
        OR (
            EXISTS (
                SELECT 1
                FROM dbo.section_teachers AS st
                WHERE st.section_id = s.id
                  AND st.active = 1
                  AND (st.starts_on IS NULL OR st.starts_on <= CAST(SYSUTCDATETIME() AS DATE))
                  AND (st.ends_on IS NULL OR st.ends_on >= CAST(SYSUTCDATETIME() AS DATE))
                  AND st.user_id = TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
            )
            AND EXISTS (
                SELECT 1
                FROM sis_internal.session_grants() AS g
                WHERE g.reach = N'own_classes'
                  AND (g.school_id IS NULL OR g.school_id = s.school_id OR g.school_id = s.host_school_id)
            )
        )
      );
GO

-- Active sections the session user may see: office-reach assignment district-wide or at the offering/host
-- school, or an own_classes assignment at that school/host with a currently active, in-date section_teachers row.
CREATE VIEW reporting.sections_v
AS
SELECT
    s.id,
    s.school_year_id,
    s.term_id,
    s.school_id,
    s.host_school_id,
    s.course_id,
    c.course_code,
    c.title AS course_title,
    s.section_number,
    s.bell_period_id,
    bp.code AS period_code,
    s.rotation_day_code,
    s.room,
    s.max_enrollment,
    s.takes_attendance
FROM dbo.sections AS s
JOIN dbo.courses AS c ON c.id = s.course_id
LEFT JOIN dbo.bell_periods AS bp ON bp.id = s.bell_period_id
WHERE s.active = 1
  AND (
    EXISTS (
        SELECT 1
        FROM sis_internal.session_grants() AS g
        WHERE g.reach IN (N'open_enrollments', N'all_enrollments')
          AND (g.school_id IS NULL OR g.school_id = s.school_id OR g.school_id = s.host_school_id)
    )
    OR (
        EXISTS (
            SELECT 1
            FROM dbo.section_teachers AS st
            WHERE st.section_id = s.id
              AND st.active = 1
              AND (st.starts_on IS NULL OR st.starts_on <= CAST(SYSUTCDATETIME() AS DATE))
              AND (st.ends_on IS NULL OR st.ends_on >= CAST(SYSUTCDATETIME() AS DATE))
              AND st.user_id = TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
        )
        AND EXISTS (
            SELECT 1
            FROM sis_internal.session_grants() AS g
            WHERE g.reach = N'own_classes'
              AND (g.school_id IS NULL OR g.school_id = s.school_id OR g.school_id = s.host_school_id)
        )
    )
  );
GO

-- Students' seats in sections: every row of a student an office-reach assignment reaches by enrollment, plus the
-- rows of sections whose roster the user may see.
CREATE VIEW reporting.student_schedules_v
AS
SELECT
    ss.id,
    ss.student_id,
    st.sis_id,
    st.first_name,
    st.last_name,
    ss.section_id,
    s.school_id,
    s.host_school_id,
    c.course_code,
    s.section_number,
    s.bell_period_id,
    s.rotation_day_code,
    ss.enrollment_id,
    ss.start_date,
    ss.end_date,
    ss.seat_number,
    ss.status
FROM dbo.student_schedules AS ss
JOIN dbo.students AS st ON st.id = ss.student_id
JOIN dbo.sections AS s ON s.id = ss.section_id
JOIN dbo.courses AS c ON c.id = s.course_id
WHERE EXISTS (SELECT 1 FROM sis_internal.student_reached_by_enrollment(ss.student_id, NULL, s.school_year_id))
   OR EXISTS (SELECT 1 FROM sis_internal.section_roster_reached(ss.section_id));
GO

-- Period marks, scoped exactly like student_schedules_v.
CREATE VIEW reporting.attendance_records_v
AS
SELECT
    ar.id,
    ar.student_id,
    st.sis_id,
    ar.section_id,
    s.school_id AS section_school_id,
    s.host_school_id,
    ar.school_id AS taken_at_school_id,
    ar.attendance_date,
    ac.code AS attendance_code,
    ac.category AS attendance_category,
    ac.counts_as_present,
    ar.minutes_present,
    ar.minutes_possible,
    ar.source,
    ar.clerk_locked,
    ar.recorded_at
FROM dbo.attendance_records AS ar
JOIN dbo.students AS st ON st.id = ar.student_id
JOIN dbo.sections AS s ON s.id = ar.section_id
JOIN dbo.attendance_codes AS ac ON ac.id = ar.attendance_code_id
WHERE EXISTS (SELECT 1 FROM sis_internal.student_reached_by_enrollment(ar.student_id, NULL, s.school_year_id))
   OR EXISTS (SELECT 1 FROM sis_internal.section_roster_reached(ar.section_id));
GO

-- The home school's daily rollup: only office reach at the home school, or district-wide, sees it.
CREATE VIEW reporting.daily_attendances_v
AS
SELECT
    da.id,
    da.student_id,
    st.sis_id,
    da.home_school_id,
    da.attendance_date,
    da.daily_status,
    da.minutes_present,
    da.minutes_scheduled,
    da.attendance_ratio,
    da.clerk_override,
    oc.code AS override_code
FROM dbo.daily_attendances AS da
JOIN dbo.students AS st ON st.id = da.student_id
LEFT JOIN dbo.attendance_codes AS oc ON oc.id = da.override_code_id
WHERE EXISTS (SELECT 1 FROM sis_internal.student_reached_by_enrollment(da.student_id, da.home_school_id, NULL));
GO
