-- District database: M5c Special Education ownership-chained reporting views under reporting_plans and
-- restricted schemas.
--
-- Privacy tiers (zero CREATE SECURITY POLICY; ownership-chained through dbo):
--   * reporting_plans.accommodations_v: active classroom accommodations ONLY (never goals, narratives, or
--     clinical notes). Host-school teachers/office holding sped.view_accommodations (or higher) and actively
--     serving a visiting student see ONLY rows with applies_to_host_schools = 1.
--   * reporting_plans.active_plans_v: safe plan metadata ONLY (zero clinical notes, zero psych evals, zero
--     disability/LRE codes). Requires full_plan reach (assigned case manager on this plan, explicit grant on
--     this plan, or home-school/district office with sped.view_plans / sped.restricted). Host-school staff see
--     0 rows.
--   * restricted.plan_details_v: goals, exact DECIMAL service minutes, disability/LRE codes, and clinical note
--     metadata/ciphertext presence (NEVER plaintext). Requires clinical_notes reach (role holding
--     sped.restricted scoped to primary enrollment or this plan's case manager, or explicit clinical_notes
--     grant on this plan) and non-AI session mode. Host-school staff, general teachers, registrars, and
--     ungranted admins see 0 rows.

IF SCHEMA_ID(N'reporting_plans') IS NULL
    EXEC(N'CREATE SCHEMA reporting_plans AUTHORIZATION dbo');
GO

IF SCHEMA_ID(N'restricted') IS NULL
    EXEC(N'CREATE SCHEMA restricted AUTHORIZATION dbo');
GO

-- Inline TVF checking whether the session user holds an active role with a SpEd accommodation/plan permission
-- (sped.view_accommodations, sped.view_plans, or sped.restricted) that reaches an ACTIVE section's roster via
-- office reach at the offering/host school (or district-wide) or own_classes with an active, in-date
-- section_teachers assignment.
CREATE FUNCTION sis_internal.section_accommodation_reached(@section_id BIGINT)
RETURNS TABLE
AS
RETURN
    SELECT 1 AS reached
    FROM dbo.sections AS s
    WHERE s.id = @section_id
      AND s.active = 1
      AND EXISTS (
          SELECT 1
          FROM dbo.user_role_assignments AS ura
          JOIN dbo.roles AS r ON r.id = ura.role_id
          JOIN dbo.users AS u ON u.id = ura.user_id
          WHERE ura.active = 1
            AND (ura.ended_at IS NULL OR ura.ended_at > SYSUTCDATETIME())
            AND u.status = N'active'
            AND ura.user_id = TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
            AND (ura.school_id IS NULL OR ura.school_id = s.school_id OR ura.school_id = s.host_school_id)
            AND EXISTS (
                SELECT 1
                FROM dbo.role_permissions AS rp
                WHERE rp.role_id = r.id
                  AND rp.permission_key IN (N'sped.view_accommodations', N'sped.view_plans', N'sped.restricted')
            )
            AND (
                r.reach IN (N'open_enrollments', N'all_enrollments')
                OR (
                    r.reach = N'own_classes'
                    AND EXISTS (
                        SELECT 1
                        FROM dbo.section_teachers AS st
                        WHERE st.section_id = s.id
                          AND st.active = 1
                          AND (st.starts_on IS NULL OR st.starts_on <= CAST(SYSUTCDATETIME() AS DATE))
                          AND (st.ends_on IS NULL OR st.ends_on >= CAST(SYSUTCDATETIME() AS DATE))
                          AND st.user_id = ura.user_id
                    )
                )
            )
      );
GO

-- Inline TVF checking whether the session user (SESSION_CONTEXT(N'sis_user_id')) has plan reach at @level
-- ('accommodations_only', 'full_plan', or 'clinical_notes') for the specific plan @support_plan_id of
-- @student_id. Missing, blank, or non-numeric sis_user_id returns 0 rows cleanly.
CREATE FUNCTION sis_internal.student_has_plan_reach(@support_plan_id BIGINT, @student_id BIGINT, @level NVARCHAR(24))
RETURNS TABLE
AS
RETURN
    SELECT 1 AS reached
    WHERE EXISTS (
        -- 1. Explicit unrevoked grant on THIS support plan at or above @level.
        SELECT 1
        FROM dbo.plan_access_grants AS pag
        JOIN dbo.support_plans AS sp ON sp.id = pag.support_plan_id
        JOIN dbo.users AS u ON u.id = pag.user_id
        WHERE pag.support_plan_id = @support_plan_id
          AND sp.student_id = @student_id
          AND pag.revoked_at IS NULL
          AND u.status = N'active'
          AND pag.user_id = TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
          AND (
              (@level = N'clinical_notes'
                  AND pag.grant_level = N'clinical_notes'
                  AND ISNULL(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_ai_mode') AS NVARCHAR(32)))), N''), N'0') = N'0')
              OR (@level = N'full_plan' AND pag.grant_level IN (N'full_plan', N'clinical_notes'))
              OR (@level = N'accommodations_only' AND pag.grant_level IN (N'accommodations_only', N'full_plan', N'clinical_notes'))
          )
    )
    OR (
        -- 2. Clinical notes level: active role holding sped.restricted, scoped to primary enrollment or
        --    this plan's assigned case manager, and blocked whenever sis_ai_mode is anything other than unset/'0'.
        @level = N'clinical_notes'
        AND ISNULL(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_ai_mode') AS NVARCHAR(32)))), N''), N'0') = N'0'
        AND EXISTS (
            SELECT 1
            FROM dbo.user_role_assignments AS ura
            JOIN dbo.roles AS r ON r.id = ura.role_id
            JOIN dbo.users AS u ON u.id = ura.user_id
            WHERE ura.active = 1
              AND (ura.ended_at IS NULL OR ura.ended_at > SYSUTCDATETIME())
              AND u.status = N'active'
              AND ura.user_id = TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
              AND EXISTS (
                  SELECT 1
                  FROM dbo.role_permissions AS rp
                  WHERE rp.role_id = r.id
                    AND rp.permission_key = N'sped.restricted'
              )
              AND (
                  (
                      r.reach IN (N'open_enrollments', N'all_enrollments')
                      AND EXISTS (
                          SELECT 1
                          FROM dbo.enrollments AS e
                          WHERE e.student_id = @student_id
                            AND (ura.school_id IS NULL OR (e.school_id = ura.school_id AND e.is_primary = 1))
                            AND (r.reach = N'all_enrollments' OR e.end_date IS NULL)
                      )
                  )
                  OR (
                      r.reach IN (N'iep_caseload', N'caseload')
                      AND EXISTS (
                          SELECT 1
                          FROM dbo.support_plans AS sp
                          WHERE sp.id = @support_plan_id
                            AND sp.student_id = @student_id
                            AND sp.case_manager_user_id = ura.user_id
                            AND (ura.school_id IS NULL OR sp.school_id = ura.school_id)
                      )
                  )
              )
        )
    )
    OR (
        -- 3. Full plan level: active role holding sped.view_plans or sped.restricted, scoped to primary
        --    enrollment or this plan's assigned case manager.
        @level = N'full_plan'
        AND EXISTS (
            SELECT 1
            FROM dbo.user_role_assignments AS ura
            JOIN dbo.roles AS r ON r.id = ura.role_id
            JOIN dbo.users AS u ON u.id = ura.user_id
            WHERE ura.active = 1
              AND (ura.ended_at IS NULL OR ura.ended_at > SYSUTCDATETIME())
              AND u.status = N'active'
              AND ura.user_id = TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
              AND EXISTS (
                  SELECT 1
                  FROM dbo.role_permissions AS rp
                  WHERE rp.role_id = r.id
                    AND rp.permission_key IN (N'sped.view_plans', N'sped.restricted')
              )
              AND (
                  (
                      r.reach IN (N'open_enrollments', N'all_enrollments')
                      AND EXISTS (
                          SELECT 1
                          FROM dbo.enrollments AS e
                          WHERE e.student_id = @student_id
                            AND (ura.school_id IS NULL OR (e.school_id = ura.school_id AND e.is_primary = 1))
                            AND (r.reach = N'all_enrollments' OR e.end_date IS NULL)
                      )
                  )
                  OR (
                      r.reach IN (N'iep_caseload', N'caseload')
                      AND EXISTS (
                          SELECT 1
                          FROM dbo.support_plans AS sp
                          WHERE sp.id = @support_plan_id
                            AND sp.student_id = @student_id
                            AND sp.case_manager_user_id = ura.user_id
                            AND (ura.school_id IS NULL OR sp.school_id = ura.school_id)
                      )
                  )
              )
        )
    )
    OR (
        -- 4. Accommodations-only level: home-school/district office with SpEd accommodation/plan permission,
        --    this plan's case manager, OR a teacher/office user holding SpEd accommodation/plan permission
        --    who actively serves the student in an active section (including host-school sections).
        @level = N'accommodations_only'
        AND (
            EXISTS (
                SELECT 1
                FROM dbo.user_role_assignments AS ura
                JOIN dbo.roles AS r ON r.id = ura.role_id
                JOIN dbo.users AS u ON u.id = ura.user_id
                WHERE ura.active = 1
                  AND (ura.ended_at IS NULL OR ura.ended_at > SYSUTCDATETIME())
                  AND u.status = N'active'
                  AND ura.user_id = TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
                  AND EXISTS (
                      SELECT 1
                      FROM dbo.role_permissions AS rp
                      WHERE rp.role_id = r.id
                        AND rp.permission_key IN (N'sped.view_accommodations', N'sped.view_plans', N'sped.restricted')
                  )
                  AND (
                      (
                          r.reach IN (N'open_enrollments', N'all_enrollments')
                          AND EXISTS (
                              SELECT 1
                              FROM dbo.enrollments AS e
                              WHERE e.student_id = @student_id
                                AND (ura.school_id IS NULL OR (e.school_id = ura.school_id AND e.is_primary = 1))
                                AND (r.reach = N'all_enrollments' OR e.end_date IS NULL)
                          )
                      )
                      OR (
                          r.reach IN (N'iep_caseload', N'caseload')
                          AND EXISTS (
                              SELECT 1
                              FROM dbo.support_plans AS sp
                              WHERE sp.id = @support_plan_id
                                AND sp.student_id = @student_id
                                AND sp.case_manager_user_id = ura.user_id
                                AND (ura.school_id IS NULL OR sp.school_id = ura.school_id)
                          )
                      )
                  )
            )
            OR EXISTS (
                SELECT 1
                FROM dbo.student_schedules AS ss
                WHERE ss.student_id = @student_id
                  AND ss.status = N'active'
                  AND (ss.end_date IS NULL OR ss.end_date >= CAST(SYSUTCDATETIME() AS DATE))
                  AND EXISTS (SELECT 1 FROM sis_internal.section_accommodation_reached(ss.section_id))
            )
        )
    );
GO

-- Active support plan metadata ONLY (zero clinical notes, zero psych evals, zero disability/LRE codes).
CREATE VIEW reporting_plans.active_plans_v
AS
SELECT
    sp.id AS support_plan_id,
    sp.student_id,
    st.sis_id,
    st.first_name,
    st.last_name,
    sp.school_id,
    sc.name AS school_name,
    sp.plan_type,
    sp.status,
    sp.effective_on,
    sp.annual_review_due_on,
    sp.reeval_due_on,
    sp.case_manager_user_id,
    (SELECT COUNT(*) FROM dbo.plan_accommodations AS pa
      WHERE pa.support_plan_id = sp.id AND pa.active = 1) AS active_accommodation_count,
    (SELECT COUNT(*) FROM dbo.plan_goals AS pg
      WHERE pg.support_plan_id = sp.id AND pg.active = 1) AS active_goal_count,
    (SELECT COUNT(*) FROM dbo.plan_service_minutes AS psm
      WHERE psm.support_plan_id = sp.id AND psm.active = 1) AS active_service_count
FROM dbo.support_plans AS sp
JOIN dbo.students AS st ON st.id = sp.student_id
JOIN dbo.schools AS sc ON sc.id = sp.school_id
WHERE sp.status = N'active'
  AND EXISTS (SELECT 1 FROM sis_internal.student_has_plan_reach(sp.id, sp.student_id, N'full_plan'));
GO

-- Active classroom accommodations ONLY. Host-school teachers and office holding sped.view_accommodations (or
-- higher) and actively serving a visiting student see ONLY rows where applies_to_host_schools = 1; never
-- exposes goals, narratives, or clinical notes.
CREATE VIEW reporting_plans.accommodations_v
AS
SELECT
    pa.id AS accommodation_id,
    pa.support_plan_id,
    sp.student_id,
    st.sis_id,
    st.first_name,
    st.last_name,
    sp.school_id,
    sp.plan_type,
    pa.category,
    pa.description,
    pa.applies_to_host_schools,
    pa.sort_order
FROM dbo.plan_accommodations AS pa
JOIN dbo.support_plans AS sp ON sp.id = pa.support_plan_id
JOIN dbo.students AS st ON st.id = sp.student_id
WHERE sp.status = N'active'
  AND pa.active = 1
  AND (
      EXISTS (SELECT 1 FROM sis_internal.student_has_plan_reach(sp.id, sp.student_id, N'full_plan'))
      OR EXISTS (
          SELECT 1
          FROM dbo.plan_access_grants AS pag
          JOIN dbo.users AS u ON u.id = pag.user_id
          WHERE pag.support_plan_id = sp.id
            AND pag.revoked_at IS NULL
            AND u.status = N'active'
            AND pag.user_id = TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
      )
      OR EXISTS (
          SELECT 1
          FROM dbo.student_schedules AS ss
          JOIN dbo.sections AS s ON s.id = ss.section_id
          WHERE ss.student_id = sp.student_id
            AND ss.status = N'active'
            AND (ss.end_date IS NULL OR ss.end_date >= CAST(SYSUTCDATETIME() AS DATE))
            AND s.active = 1
            AND s.host_school_id IS NULL
            AND s.school_id = sp.school_id
            AND EXISTS (
                SELECT 1
                FROM dbo.enrollments AS e
                WHERE e.student_id = sp.student_id
                  AND e.school_id = s.school_id
                  AND e.is_primary = 1
                  AND e.end_date IS NULL
            )
            AND EXISTS (SELECT 1 FROM sis_internal.section_accommodation_reached(ss.section_id))
      )
      OR (
          pa.applies_to_host_schools = 1
          AND EXISTS (SELECT 1 FROM sis_internal.student_has_plan_reach(sp.id, sp.student_id, N'accommodations_only'))
      )
  );
GO

-- Restricted plan details: disability/LRE codes, goals, exact DECIMAL service minutes, and clinical note
-- metadata/ciphertext presence (never plaintext). Restricted to active roles holding sped.restricted (scoped
-- to primary enrollment or this plan's case manager) or an explicit clinical_notes grant on this plan, and
-- blocked in AI mode.
CREATE VIEW restricted.plan_details_v
AS
SELECT
    sp.id AS support_plan_id,
    sp.student_id,
    st.sis_id,
    st.first_name,
    st.last_name,
    sp.school_id,
    sp.plan_type,
    sp.status,
    sp.effective_on,
    sp.annual_review_due_on,
    sp.reeval_due_on,
    sp.case_manager_user_id,
    sp.primary_disability_code,
    sp.lre_code,
    (SELECT COUNT(*) FROM dbo.plan_goals AS pg
      WHERE pg.support_plan_id = sp.id AND pg.active = 1) AS active_goal_count,
    (SELECT pg.id, pg.domain, pg.goal_text, pg.progress_status, pg.target_date
       FROM dbo.plan_goals AS pg
      WHERE pg.support_plan_id = sp.id AND pg.active = 1
      FOR JSON PATH) AS goals_json,
    (SELECT COUNT(*) FROM dbo.plan_service_minutes AS psm
      WHERE psm.support_plan_id = sp.id AND psm.active = 1) AS active_service_count,
    CAST(ISNULL((SELECT SUM(psm.minutes_per_period)
                   FROM dbo.plan_service_minutes AS psm
                  WHERE psm.support_plan_id = sp.id AND psm.active = 1), 0.00) AS DECIMAL(9,2))
        AS total_service_minutes,
    (SELECT psm.id, psm.service_type, psm.provider_role, psm.minutes_per_period, psm.frequency_unit, psm.setting
       FROM dbo.plan_service_minutes AS psm
      WHERE psm.support_plan_id = sp.id AND psm.active = 1
      FOR JSON PATH) AS service_minutes_json,
    (SELECT COUNT(*) FROM dbo.plan_clinical_notes AS cn
      WHERE cn.support_plan_id = sp.id) AS clinical_note_count,
    CAST(CASE WHEN EXISTS (SELECT 1 FROM dbo.plan_clinical_notes AS cn WHERE cn.support_plan_id = sp.id)
              THEN 1 ELSE 0 END AS BIT) AS has_clinical_notes,
    (SELECT cn.id, cn.note_type, cn.title, cn.kek_version,
            CAST(CASE WHEN LEN(cn.body_ciphertext) > 0 THEN 1 ELSE 0 END AS BIT) AS has_ciphertext,
            cn.created_at
       FROM dbo.plan_clinical_notes AS cn
      WHERE cn.support_plan_id = sp.id
      FOR JSON PATH) AS clinical_notes_meta_json
FROM dbo.support_plans AS sp
JOIN dbo.students AS st ON st.id = sp.student_id
WHERE EXISTS (SELECT 1 FROM sis_internal.student_has_plan_reach(sp.id, sp.student_id, N'clinical_notes'));
GO

GRANT SELECT ON SCHEMA::reporting_plans TO sis_query;
GRANT SELECT ON SCHEMA::restricted TO sis_query;
GO
