-- District database: Substitute Console & Coverage Desk reporting views (V025).
--
-- Ownership-chained views over the V024 tables (sis_query has no access to the base tables). Every view is owned by
-- dbo, granted SELECT to sis_query, returns ZERO rows while the 'substitutes' district module is off, and is scoped
-- by SESSION_CONTEXT(N'sis_user_id'): an unauthenticated session, a Day Pass (which has no user) and a
-- substitute-only account see no rows. Neither view exposes a code or QR hash, an active session id, a webhook
-- secret, or the desk's free-text notes.

-- Daily PII-free coverage aggregate per school: safe for the Data Workspace and Ask AI.
CREATE VIEW reporting.substitute_coverage_v
AS
SELECT
    s.school_id,
    s.coverage_date,
    COUNT(DISTINCT s.absent_teacher_user_id) AS absent_teachers_count,
    SUM(CASE WHEN s.coverage_tier <> N'unfilled' THEN s.section_count ELSE 0 END) AS covered_sections_count,
    SUM(CASE WHEN s.coverage_tier = N'unfilled' THEN s.section_count ELSE 0 END) AS unfilled_sections_count,
    SUM(CASE WHEN s.coverage_tier = N'day_pass' THEN s.section_count ELSE 0 END) AS day_pass_sections_count,
    SUM(CASE WHEN s.coverage_tier = N'sub_account' THEN s.section_count ELSE 0 END) AS sub_account_sections_count,
    SUM(CASE WHEN s.coverage_tier = N'internal_prep' THEN s.section_count ELSE 0 END) AS internal_prep_sections_count,
    SUM(s.submitted_count) AS sub_eattendance_submitted_count,
    CAST(
        CASE WHEN SUM(CASE WHEN s.coverage_tier <> N'unfilled' THEN s.section_count ELSE 0 END) = 0
             THEN 0
             ELSE CAST(SUM(s.submitted_count) AS DECIMAL(9, 4))
                  / CAST(SUM(CASE WHEN s.coverage_tier <> N'unfilled' THEN s.section_count ELSE 0 END) AS DECIMAL(9, 4))
        END AS DECIMAL(5, 4)) AS adoption_ratio
FROM (
    SELECT
        a.id AS assignment_id,
        a.school_id,
        a.absent_teacher_user_id,
        a.coverage_tier,
        dd.coverage_date,
        (SELECT COUNT(*) FROM dbo.substitute_assignment_sections AS sas WHERE sas.assignment_id = a.id) AS section_count,
        (SELECT COUNT(*)
           FROM dbo.substitute_assignment_sections AS sas
           JOIN dbo.attendance_submissions AS su
             ON su.section_id = sas.section_id
            AND su.attendance_date = dd.coverage_date
            AND su.substitute_assignment_id = a.id
          WHERE sas.assignment_id = a.id) AS submitted_count
    FROM dbo.substitute_assignments AS a
    CROSS APPLY (
        SELECT TOP (DATEDIFF(DAY, a.starts_on, a.ends_on) + 1)
               DATEADD(DAY, ROW_NUMBER() OVER (ORDER BY (SELECT NULL)) - 1, a.starts_on) AS coverage_date
        FROM sys.all_objects AS o
    ) AS dd
    WHERE a.status <> N'cancelled'
) AS s
WHERE EXISTS (
        SELECT 1
        FROM dbo.district_modules AS dm
        WHERE dm.module_key = N'substitutes' AND dm.enabled = 1
    )
  AND EXISTS (
        SELECT 1
        FROM dbo.user_role_assignments AS ura
        JOIN dbo.role_permissions AS rp ON rp.role_id = ura.role_id AND rp.permission_key = N'substitutes.desk'
        JOIN dbo.users AS u ON u.id = ura.user_id
        WHERE ura.active = 1
          AND (ura.ended_at IS NULL OR ura.ended_at > SYSUTCDATETIME())
          AND u.status = N'active'
          AND ura.user_id = TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
          AND (ura.school_id IS NULL OR ura.school_id = s.school_id)
    )
GROUP BY s.school_id, s.coverage_date;
GO

-- One row per assignment for staff holding substitutes.desk at the school, or for the absent teacher's own absences.
CREATE VIEW reporting.substitute_assignments_v
AS
SELECT
    a.id                       AS assignment_id,
    a.school_id,
    sc.name                    AS school_name,
    a.starts_on,
    a.ends_on,
    a.coverage_tier,
    a.coverage_span,
    absent.display_name        AS absent_teacher_name,
    CASE WHEN a.substitute_user_id IS NOT NULL THEN subu.display_name COLLATE DATABASE_DEFAULT
         WHEN a.substitute_last_name IS NOT NULL
              THEN LTRIM(RTRIM(COALESCE(a.substitute_first_name, N'') + N' ' + a.substitute_last_name)) COLLATE DATABASE_DEFAULT
         ELSE NULL END         AS substitute_display_name,
    a.external_vendor,
    a.external_job_id,
    a.allow_gradebook,
    a.status,
    (SELECT COUNT(*) FROM dbo.substitute_assignment_sections AS sas WHERE sas.assignment_id = a.id) AS section_count
FROM dbo.substitute_assignments AS a
JOIN dbo.schools AS sc ON sc.id = a.school_id
JOIN dbo.users AS absent ON absent.id = a.absent_teacher_user_id
LEFT JOIN dbo.users AS subu ON subu.id = a.substitute_user_id
WHERE EXISTS (
        SELECT 1
        FROM dbo.district_modules AS dm
        WHERE dm.module_key = N'substitutes' AND dm.enabled = 1
    )
  AND (
        a.absent_teacher_user_id = TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
        OR EXISTS (
            SELECT 1
            FROM dbo.user_role_assignments AS ura
            JOIN dbo.role_permissions AS rp ON rp.role_id = ura.role_id AND rp.permission_key = N'substitutes.desk'
            JOIN dbo.users AS u ON u.id = ura.user_id
            WHERE ura.active = 1
              AND (ura.ended_at IS NULL OR ura.ended_at > SYSUTCDATETIME())
              AND u.status = N'active'
              AND ura.user_id = TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
              AND (ura.school_id IS NULL OR ura.school_id = a.school_id)
        )
    );
GO

GRANT SELECT ON reporting.substitute_coverage_v TO sis_query;
GRANT SELECT ON reporting.substitute_assignments_v TO sis_query;
GO
