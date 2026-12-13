-- District database: M3 ownership-chained reporting views over term marks, transcript entries, and exact
-- DECIMAL GPA summaries.
--
-- Cross-campus FERPA boundary:
--   * reporting.term_marks_v: home-school/district office reach (via student_reached_by_enrollment) OR section
--     roster reach (via section_roster_reached, so host-school staff see marks for their hosted section only).
--   * reporting.transcript_entries_v & reporting.gpa_summary_v: home-school primary enrollment OR district-wide
--     office reach ONLY (with data.transcripts permission). Host-school teachers and host-school registrars
--     NEVER see a visiting student's home-school transcript entries or GPA summaries.

-- One row when the session user holds an active office-reach role with transcript data permission that reaches
-- the student via district-wide scope or the student's PRIMARY enrollment (never a non-primary host enrollment).
CREATE FUNCTION sis_internal.student_transcript_reached(@student_id BIGINT)
RETURNS TABLE
AS
RETURN
    SELECT 1 AS reached
    WHERE EXISTS (
        SELECT 1
        FROM dbo.user_role_assignments AS ura
        JOIN dbo.roles AS r ON r.id = ura.role_id
        JOIN dbo.users AS u ON u.id = ura.user_id
        JOIN dbo.role_permissions AS rp
          ON rp.role_id = r.id
         AND rp.permission_key = N'data.transcripts'
        JOIN dbo.enrollments AS e
          ON e.student_id = @student_id
         AND (ura.school_id IS NULL OR (e.school_id = ura.school_id AND e.is_primary = 1))
         AND (r.reach = N'all_enrollments' OR e.end_date IS NULL)
        WHERE ura.active = 1
          AND (ura.ended_at IS NULL OR ura.ended_at > SYSUTCDATETIME())
          AND u.status = N'active'
          AND r.reach IN (N'open_enrollments', N'all_enrollments')
          AND ura.user_id = TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
    );
GO

CREATE VIEW reporting.term_marks_v
AS
SELECT
    tm.id,
    tm.student_id,
    st.sis_id,
    st.first_name,
    st.last_name,
    tm.section_id,
    s.school_id,
    s.host_school_id,
    c.course_code,
    c.title AS course_title,
    tm.grading_period_id,
    gp.code AS grading_period_code,
    gp.name AS grading_period_name,
    tm.school_year_id,
    tm.percentage,
    tm.letter_grade,
    tm.gpa_points,
    tm.credits_attempted,
    tm.credits_earned,
    tm.status,
    tm.posted_at,
    tm.approved_at
FROM dbo.term_marks AS tm
JOIN dbo.students AS st ON st.id = tm.student_id
JOIN dbo.sections AS s ON s.id = tm.section_id
JOIN dbo.courses AS c ON c.id = s.course_id
JOIN dbo.grading_periods AS gp ON gp.id = tm.grading_period_id
WHERE EXISTS (SELECT 1 FROM sis_internal.student_reached_by_enrollment(tm.student_id, NULL, s.school_year_id))
   OR EXISTS (SELECT 1 FROM sis_internal.section_roster_reached(tm.section_id));
GO

CREATE VIEW reporting.transcript_entries_v
AS
SELECT
    te.id,
    te.student_id,
    st.sis_id,
    st.first_name,
    st.last_name,
    te.school_year_id,
    sy.name AS school_year_name,
    te.school_id,
    sc.name AS school_name,
    te.term_mark_id,
    te.course_code,
    te.course_title,
    te.sced_code,
    te.subject_area,
    te.grade_level,
    te.term_label,
    te.letter_grade,
    te.percentage,
    te.gpa_points,
    te.weighted_gpa_points,
    te.credits_attempted,
    te.credits_earned,
    te.course_level,
    te.is_transfer,
    te.transfer_school_name,
    te.retake_excluded,
    te.status,
    te.posted_at,
    te.amended_at
FROM dbo.transcript_entries AS te
JOIN dbo.students AS st ON st.id = te.student_id
JOIN dbo.school_years AS sy ON sy.id = te.school_year_id
JOIN dbo.schools AS sc ON sc.id = te.school_id
WHERE EXISTS (SELECT 1 FROM sis_internal.student_transcript_reached(te.student_id));
GO

CREATE VIEW reporting.gpa_summary_v
AS
SELECT
    st.id AS student_id,
    st.sis_id,
    st.first_name,
    st.last_name,
    st.school_id,
    st.grade_level,
    COUNT(te.id) AS entry_count,
    CAST(SUM(CASE WHEN te.retake_excluded = 0 THEN te.credits_attempted ELSE CAST(0.00 AS DECIMAL(5,2)) END) AS DECIMAL(7,2))
        AS credits_attempted,
    CAST(SUM(CASE WHEN te.retake_excluded = 0 THEN te.credits_earned ELSE CAST(0.00 AS DECIMAL(5,2)) END) AS DECIMAL(7,2))
        AS credits_earned,
    CAST(
        CASE
            WHEN SUM(CASE WHEN te.retake_excluded = 0 THEN CAST(te.credits_attempted AS DECIMAL(12,6)) ELSE CAST(0.000000 AS DECIMAL(12,6)) END) > 0
            THEN ROUND(
                SUM(CASE WHEN te.retake_excluded = 0
                    THEN CAST(te.gpa_points AS DECIMAL(12,6)) * CAST(te.credits_attempted AS DECIMAL(12,6))
                    ELSE CAST(0.000000 AS DECIMAL(12,6)) END)
                / NULLIF(SUM(CASE WHEN te.retake_excluded = 0
                    THEN CAST(te.credits_attempted AS DECIMAL(12,6))
                    ELSE CAST(0.000000 AS DECIMAL(12,6)) END), CAST(0.000000 AS DECIMAL(12,6))),
                3)
            ELSE CAST(0.000 AS DECIMAL(6,3))
        END
    AS DECIMAL(6,3)) AS unweighted_gpa,
    CAST(
        CASE
            WHEN SUM(CASE WHEN te.retake_excluded = 0 THEN CAST(te.credits_attempted AS DECIMAL(12,6)) ELSE CAST(0.000000 AS DECIMAL(12,6)) END) > 0
            THEN ROUND(
                SUM(CASE WHEN te.retake_excluded = 0
                    THEN CAST(te.weighted_gpa_points AS DECIMAL(12,6)) * CAST(te.credits_attempted AS DECIMAL(12,6))
                    ELSE CAST(0.000000 AS DECIMAL(12,6)) END)
                / NULLIF(SUM(CASE WHEN te.retake_excluded = 0
                    THEN CAST(te.credits_attempted AS DECIMAL(12,6))
                    ELSE CAST(0.000000 AS DECIMAL(12,6)) END), CAST(0.000000 AS DECIMAL(12,6))),
                3)
            ELSE CAST(0.000 AS DECIMAL(6,3))
        END
    AS DECIMAL(6,3)) AS weighted_gpa
FROM dbo.transcript_entries AS te
JOIN dbo.students AS st ON st.id = te.student_id
WHERE EXISTS (SELECT 1 FROM sis_internal.student_transcript_reached(te.student_id))
GROUP BY st.id, st.sis_id, st.first_name, st.last_name, st.school_id, st.grade_level;
GO

GRANT SELECT ON reporting.term_marks_v TO sis_query;
GRANT SELECT ON reporting.transcript_entries_v TO sis_query;
GRANT SELECT ON reporting.gpa_summary_v TO sis_query;
GO
