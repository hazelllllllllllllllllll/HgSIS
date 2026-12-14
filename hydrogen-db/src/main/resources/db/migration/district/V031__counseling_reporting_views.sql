-- District database: Ownership-chained reporting views & caseload TVFs for Counseling & Interventions (V031).
--
-- Creates schema reporting_counseling AUTHORIZATION dbo, inline TVFs in sis_internal (DENYed to sis_query),
-- safely upgrades sis_internal.student_reached_by_enrollment (bare counselors with 0 rules/overrides still
-- resolve to 0 students), and creates 7 reporting_counseling.* views + restricted.counselor_notes_v.
--
-- Strict SQL Server & Hydrogen invariants:
--   * Zero CREATE SECURITY POLICY; ownership chaining through dbo only.
--   * dbo.district_modules('counseling') = 1 fail-closed kill-switch on all 8 counseling views.
--   * Tier-3 restricted.counselor_notes_v exposes metadata + has_ciphertext bit ONLY, strictly isolated
--     from sped.restricted and health.clinical_notes, and FAIL-CLOSED 0 rows when sis_ai_mode is set.
--   * Explicit COLLATE DATABASE_DEFAULT / Latin1_General_100_CI_AI_SC on every cross-table string expression.

CREATE SCHEMA reporting_counseling AUTHORIZATION dbo;
GO

GRANT SELECT ON SCHEMA::reporting_counseling TO sis_query;
GO

-- Deterministic two-layer caseload inline TVF:
--   Layer 1: Active in-date explicit student_counselor_assignments override (is_primary = 1 suppresses Layer 2).
--   Layer 2: Winning priority-ordered building counselor_caseload_rules row (prefix-inclusive A-G bounds).
-- Bare counselors with zero rules and zero overrides cleanly resolve to 0 rows.
CREATE OR ALTER FUNCTION sis_internal.student_in_counselor_caseload(
    @student_id BIGINT,
    @user_id BIGINT,
    @school_id BIGINT,
    @school_year_id BIGINT
)
RETURNS TABLE
AS
RETURN (
    SELECT 1 AS matched
    WHERE @student_id IS NOT NULL
      AND @user_id IS NOT NULL
      AND EXISTS (
          SELECT 1
          FROM dbo.enrollments AS e
          JOIN dbo.students AS st ON st.id = e.student_id
          WHERE e.student_id = @student_id
            AND e.is_primary = 1
            AND e.end_date IS NULL
            AND (@school_id IS NULL OR e.school_id = @school_id)
            AND (@school_year_id IS NULL OR e.school_year_id = @school_year_id)
            AND (
                -- Layer 1: Explicit active in-date primary or secondary override for @user_id
                EXISTS (
                    SELECT 1
                    FROM dbo.student_counselor_assignments AS a
                    WHERE a.student_id = e.student_id
                      AND a.school_id = e.school_id
                      AND a.school_year_id = e.school_year_id
                      AND a.counselor_user_id = @user_id
                      AND a.active = 1
                      AND a.effective_from <= CAST(SYSUTCDATETIME() AS DATE)
                      AND (a.effective_to IS NULL OR a.effective_to >= CAST(SYSUTCDATETIME() AS DATE))
                )
                OR (
                    -- Layer 2: Evaluated ONLY when NO active in-date primary override exists for this student/year
                    NOT EXISTS (
                        SELECT 1
                        FROM dbo.student_counselor_assignments AS p
                        WHERE p.student_id = e.student_id
                          AND p.school_year_id = e.school_year_id
                          AND p.active = 1
                          AND p.is_primary = 1
                          AND p.effective_from <= CAST(SYSUTCDATETIME() AS DATE)
                          AND (p.effective_to IS NULL OR p.effective_to >= CAST(SYSUTCDATETIME() AS DATE))
                    )
                    AND EXISTS (
                        SELECT 1
                        FROM (
                            SELECT TOP (1) r.counselor_user_id
                            FROM dbo.counselor_caseload_rules AS r
                            WHERE r.school_id = e.school_id
                              AND r.school_year_id = e.school_year_id
                              AND r.active = 1
                              AND (
                                  r.grade_levels_csv IS NULL
                                  OR CHARINDEX(
                                      (N',' + CASE
                                          WHEN LEN(LTRIM(RTRIM(COALESCE(e.grade_level, st.grade_level, N'')))) = 1
                                           AND LTRIM(RTRIM(COALESCE(e.grade_level, st.grade_level, N''))) LIKE N'[0-9]'
                                          THEN N'0' + LTRIM(RTRIM(COALESCE(e.grade_level, st.grade_level, N'')))
                                          ELSE UPPER(LTRIM(RTRIM(COALESCE(e.grade_level, st.grade_level, N''))))
                                      END + N',') COLLATE DATABASE_DEFAULT,
                                      r.grade_levels_csv COLLATE DATABASE_DEFAULT
                                  ) > 0
                              )
                              AND (
                                  r.last_name_start IS NULL
                                  OR UPPER(LEFT(LTRIM(st.last_name), LEN(r.last_name_start))) COLLATE Latin1_General_100_CI_AI_SC
                                     >= r.last_name_start COLLATE Latin1_General_100_CI_AI_SC
                              )
                              AND (
                                  r.last_name_end IS NULL
                                  OR UPPER(LEFT(LTRIM(st.last_name), LEN(r.last_name_end))) COLLATE Latin1_General_100_CI_AI_SC
                                     <= r.last_name_end COLLATE Latin1_General_100_CI_AI_SC
                              )
                              AND (
                                  r.graduation_cohort_year IS NULL
                                  OR st.graduation_cohort_year = r.graduation_cohort_year
                              )
                              AND (
                                  r.custom_field_key IS NULL
                                  OR (
                                      st.custom_fields_json IS NOT NULL
                                      AND ISJSON(st.custom_fields_json) = 1
                                      AND JSON_VALUE(
                                              st.custom_fields_json,
                                              CONCAT(N'$."', r.custom_field_key, N'"') COLLATE DATABASE_DEFAULT
                                          ) COLLATE Latin1_General_100_CI_AI_SC
                                          = r.custom_field_value COLLATE Latin1_General_100_CI_AI_SC
                                  )
                              )
                            ORDER BY r.priority ASC, r.id ASC
                        ) AS winning_rule
                        WHERE winning_rule.counselor_user_id = @user_id
                    )
                )
            )
      )
);
GO

-- Safely unlock reach = N'caseload' in sis_internal.student_reached_by_enrollment while preserving
-- 100% backward compatibility (bare counselors with 0 rules/overrides still resolve to 0 rows).
CREATE OR ALTER FUNCTION sis_internal.student_reached_by_enrollment(
    @student_id BIGINT,
    @school_id BIGINT,
    @school_year_id BIGINT
)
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
    )
    OR EXISTS (
        SELECT 1
        FROM dbo.user_role_assignments AS ura
        JOIN dbo.roles AS r ON r.id = ura.role_id
        JOIN dbo.users AS u ON u.id = ura.user_id
        WHERE ura.active = 1
          AND (ura.ended_at IS NULL OR ura.ended_at > SYSUTCDATETIME())
          AND u.status = N'active'
          AND r.reach = N'caseload'
          AND ura.user_id = TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
          AND (@school_id IS NULL OR ura.school_id IS NULL OR ura.school_id = @school_id)
          AND EXISTS (
              SELECT 1
              FROM sis_internal.student_in_counselor_caseload(
                  @student_id,
                  ura.user_id,
                  COALESCE(@school_id, ura.school_id),
                  @school_year_id
              )
          )
    );
GO

-- Three-tier Counseling reach helper (module kill-switch + team_tier1 / counseling_desk / confidential_notes).
CREATE OR ALTER FUNCTION sis_internal.student_has_counseling_reach(
    @student_id BIGINT,
    @school_id BIGINT,
    @tier NVARCHAR(24)
)
RETURNS TABLE
AS
RETURN (
    SELECT 1 AS reached
    WHERE EXISTS (SELECT 1 FROM dbo.district_modules WHERE module_key = N'counseling' AND enabled = 1)
      AND (
          -- Tier 1: team-visible counselor assignment, EDP summary, MTSS classroom supports
          (@tier = N'team_tier1' AND (
              EXISTS (
                  SELECT 1
                  FROM dbo.user_role_assignments AS ura
                  JOIN dbo.roles AS r ON r.id = ura.role_id
                  JOIN dbo.users AS u ON u.id = ura.user_id
                  JOIN dbo.role_permissions AS rp ON rp.role_id = r.id
                       AND rp.permission_key IN (N'counseling.edp_view', N'counseling.mtss_view', N'counseling.desk')
                  WHERE ura.active = 1
                    AND (ura.ended_at IS NULL OR ura.ended_at > SYSUTCDATETIME())
                    AND u.status = N'active'
                    AND ura.user_id = TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
                    AND (
                        (r.reach = N'caseload'
                         AND (@school_id IS NULL OR ura.school_id IS NULL OR ura.school_id = @school_id)
                         AND EXISTS (
                             SELECT 1 FROM sis_internal.student_in_counselor_caseload(
                                 @student_id, ura.user_id, COALESCE(@school_id, ura.school_id), NULL)
                         ))
                        OR (r.reach IN (N'open_enrollments', N'all_enrollments')
                            AND EXISTS (
                                SELECT 1 FROM dbo.enrollments AS e
                                WHERE e.student_id = @student_id
                                  AND e.is_primary = 1
                                  AND (ura.school_id IS NULL OR e.school_id = ura.school_id)
                                  AND (r.reach = N'all_enrollments' OR e.end_date IS NULL)
                            ))
                        OR (r.reach = N'own_classes'
                            AND EXISTS (
                                SELECT 1
                                FROM dbo.student_schedules AS ss
                                JOIN dbo.sections AS sec ON sec.id = ss.section_id
                                JOIN dbo.section_teachers AS st ON st.section_id = sec.id
                                WHERE ss.student_id = @student_id
                                  AND ss.status = N'active'
                                  AND st.user_id = ura.user_id
                                  AND st.active = 1
                                  AND (st.ends_on IS NULL OR st.ends_on >= CAST(SYSUTCDATETIME() AS DATE))
                                  AND (ura.school_id IS NULL OR ura.school_id = sec.school_id OR ura.school_id = sec.host_school_id)
                            ))
                        OR (r.reach = N'iep_caseload'
                            AND EXISTS (
                                SELECT 1 FROM dbo.support_plans AS sp
                                WHERE sp.student_id = @student_id
                                  AND sp.case_manager_user_id = ura.user_id
                                  AND sp.status = N'active'
                            ))
                        OR EXISTS (
                            SELECT 1
                            FROM dbo.mtss_plan_staff AS mps
                            JOIN dbo.mtss_intervention_plans AS mp ON mp.id = mps.plan_id
                            WHERE mp.student_id = @student_id
                              AND mps.user_id = ura.user_id
                              AND mps.active = 1
                        )
                    )
              )
              OR EXISTS (
                  SELECT 1 FROM dbo.counseling_access_grants AS g
                  JOIN dbo.users AS u ON u.id = g.user_id AND u.status = N'active'
                  WHERE g.student_id = @student_id
                    AND g.user_id = TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
                    AND g.revoked_at IS NULL
                    AND (g.expires_at IS NULL OR g.expires_at > SYSUTCDATETIME())
              )
          ))
          -- Tier 2: Counseling Desk (EWS, conferences, postsecondary, referrals, PC)
          OR (@tier = N'counseling_desk' AND (
              EXISTS (
                  SELECT 1
                  FROM dbo.user_role_assignments AS ura
                  JOIN dbo.roles AS r ON r.id = ura.role_id
                  JOIN dbo.users AS u ON u.id = ura.user_id
                  JOIN dbo.role_permissions AS rp ON rp.role_id = r.id
                       AND rp.permission_key IN (
                           N'counseling.desk', N'counseling.ews_view',
                           N'counseling.conferences_postsecondary', N'counseling.mtss_manage',
                           N'sped.view_plans', N'sped.desk'
                       )
                  WHERE ura.active = 1
                    AND (ura.ended_at IS NULL OR ura.ended_at > SYSUTCDATETIME())
                    AND u.status = N'active'
                    AND ura.user_id = TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
                    AND (
                        (r.reach = N'caseload'
                         AND (@school_id IS NULL OR ura.school_id IS NULL OR ura.school_id = @school_id)
                         AND EXISTS (
                             SELECT 1 FROM sis_internal.student_in_counselor_caseload(
                                 @student_id, ura.user_id, COALESCE(@school_id, ura.school_id), NULL)
                         ))
                        OR (r.reach IN (N'open_enrollments', N'all_enrollments')
                            AND EXISTS (
                                SELECT 1 FROM dbo.enrollments AS e
                                WHERE e.student_id = @student_id
                                  AND e.is_primary = 1
                                  AND (ura.school_id IS NULL OR e.school_id = ura.school_id)
                                  AND (r.reach = N'all_enrollments' OR e.end_date IS NULL)
                            ))
                        OR (r.reach = N'none'
                            AND rp.permission_key IN (N'counseling.ews_view', N'counseling.mtss_manage', N'counseling.desk')
                            AND EXISTS (
                                SELECT 1
                                FROM dbo.mtss_plan_staff AS mps
                                JOIN dbo.mtss_intervention_plans AS mp ON mp.id = mps.plan_id
                                WHERE mp.student_id = @student_id
                                  AND mps.user_id = ura.user_id
                                  AND mps.active = 1
                            ))
                    )
              )
              OR EXISTS (
                  SELECT 1 FROM dbo.counseling_access_grants AS g
                  JOIN dbo.users AS u ON u.id = g.user_id AND u.status = N'active'
                  WHERE g.student_id = @student_id
                    AND g.user_id = TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
                    AND g.grant_level IN (N'counseling_desk', N'confidential_notes')
                    AND g.revoked_at IS NULL
                    AND (g.expires_at IS NULL OR g.expires_at > SYSUTCDATETIME())
              )
          ))
          -- Tier 3: Confidential counselor notes (STRICT fail-closed sis_ai_mode guard; isolated from SpEd/Health)
          OR (@tier = N'confidential_notes'
              AND ISNULL(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_ai_mode') AS NVARCHAR(32)))), N''), N'0') = N'0'
              AND (
                  EXISTS (
                      SELECT 1
                      FROM dbo.user_role_assignments AS ura
                      JOIN dbo.roles AS r ON r.id = ura.role_id
                      JOIN dbo.users AS u ON u.id = ura.user_id
                      JOIN dbo.role_permissions AS rp ON rp.role_id = r.id
                           AND rp.permission_key = N'counseling.confidential_notes'
                      WHERE ura.active = 1
                        AND (ura.ended_at IS NULL OR ura.ended_at > SYSUTCDATETIME())
                        AND u.status = N'active'
                        AND ura.user_id = TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
                        AND r.reach = N'caseload'
                        AND (@school_id IS NULL OR ura.school_id IS NULL OR ura.school_id = @school_id)
                        AND EXISTS (
                            SELECT 1 FROM sis_internal.student_in_counselor_caseload(
                                @student_id, ura.user_id, COALESCE(@school_id, ura.school_id), NULL)
                        )
                  )
                  OR EXISTS (
                      SELECT 1
                      FROM dbo.counseling_access_grants AS g
                      JOIN dbo.users AS u ON u.id = g.user_id AND u.status = N'active'
                      WHERE g.student_id = @student_id
                        AND g.user_id = TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
                        AND g.grant_level = N'confidential_notes'
                        AND g.revoked_at IS NULL
                        AND (g.expires_at IS NULL OR g.expires_at > SYSUTCDATETIME())
                  )
              )
          )
      )
);
GO

-- ---- 7 Ownership-Chained Views in reporting_counseling.* -----------------------------------------------

-- 1. Resolved student-to-counselor caseload assignments (override takes precedence over winning rule).
CREATE OR ALTER VIEW reporting_counseling.caseload_assignments_v
AS
SELECT
    e.student_id,
    st.sis_id,
    st.first_name,
    st.last_name,
    COALESCE(e.grade_level, st.grade_level) AS grade_level,
    e.school_id,
    e.school_year_id,
    COALESCE(ov.counselor_user_id, wr.counselor_user_id) AS counselor_user_id,
    u.display_name AS counselor_name,
    CASE WHEN ov.counselor_user_id IS NOT NULL THEN N'override' ELSE N'rule' END AS assignment_source,
    CASE WHEN ov.counselor_user_id IS NOT NULL
         THEN ov.assignment_reason COLLATE DATABASE_DEFAULT
         ELSE wr.rule_name COLLATE DATABASE_DEFAULT
    END AS rule_name
FROM dbo.enrollments AS e
JOIN dbo.students AS st ON st.id = e.student_id
OUTER APPLY (
    SELECT TOP (1) a.counselor_user_id, a.assignment_reason
    FROM dbo.student_counselor_assignments AS a
    WHERE a.student_id = e.student_id
      AND a.school_id = e.school_id
      AND a.school_year_id = e.school_year_id
      AND a.active = 1
      AND a.is_primary = 1
      AND a.effective_from <= CAST(SYSUTCDATETIME() AS DATE)
      AND (a.effective_to IS NULL OR a.effective_to >= CAST(SYSUTCDATETIME() AS DATE))
    ORDER BY a.effective_from DESC, a.id DESC
) AS ov
OUTER APPLY (
    SELECT TOP (1) r.counselor_user_id, r.rule_name
    FROM dbo.counselor_caseload_rules AS r
    WHERE ov.counselor_user_id IS NULL
      AND r.school_id = e.school_id
      AND r.school_year_id = e.school_year_id
      AND r.active = 1
      AND (
          r.grade_levels_csv IS NULL
          OR CHARINDEX(
              (N',' + CASE
                  WHEN LEN(LTRIM(RTRIM(COALESCE(e.grade_level, st.grade_level, N'')))) = 1
                   AND LTRIM(RTRIM(COALESCE(e.grade_level, st.grade_level, N''))) LIKE N'[0-9]'
                  THEN N'0' + LTRIM(RTRIM(COALESCE(e.grade_level, st.grade_level, N'')))
                  ELSE UPPER(LTRIM(RTRIM(COALESCE(e.grade_level, st.grade_level, N''))))
              END + N',') COLLATE DATABASE_DEFAULT,
              r.grade_levels_csv COLLATE DATABASE_DEFAULT
          ) > 0
      )
      AND (
          r.last_name_start IS NULL
          OR UPPER(LEFT(LTRIM(st.last_name), LEN(r.last_name_start))) COLLATE Latin1_General_100_CI_AI_SC
             >= r.last_name_start COLLATE Latin1_General_100_CI_AI_SC
      )
      AND (
          r.last_name_end IS NULL
          OR UPPER(LEFT(LTRIM(st.last_name), LEN(r.last_name_end))) COLLATE Latin1_General_100_CI_AI_SC
             <= r.last_name_end COLLATE Latin1_General_100_CI_AI_SC
      )
      AND (r.graduation_cohort_year IS NULL OR st.graduation_cohort_year = r.graduation_cohort_year)
      AND (
          r.custom_field_key IS NULL
          OR (
              st.custom_fields_json IS NOT NULL
              AND ISJSON(st.custom_fields_json) = 1
              AND JSON_VALUE(
                      st.custom_fields_json,
                      CONCAT(N'$."', r.custom_field_key, N'"') COLLATE DATABASE_DEFAULT
                  ) COLLATE Latin1_General_100_CI_AI_SC
                  = r.custom_field_value COLLATE Latin1_General_100_CI_AI_SC
          )
      )
    ORDER BY r.priority ASC, r.id ASC
) AS wr
JOIN dbo.users AS u ON u.id = COALESCE(ov.counselor_user_id, wr.counselor_user_id)
WHERE e.is_primary = 1
  AND e.end_date IS NULL
  AND COALESCE(ov.counselor_user_id, wr.counselor_user_id) IS NOT NULL
  AND EXISTS (SELECT 1 FROM sis_internal.student_has_counseling_reach(e.student_id, e.school_id, N'team_tier1'));
GO

-- 2. Grade 7-12 Michigan EDP status and planned course totals.
CREATE OR ALTER VIEW reporting_counseling.edp_status_v
AS
SELECT
    edp.student_id,
    st.sis_id,
    st.grade_level,
    edp.school_id,
    edp.school_year_id,
    edp.primary_pathway_code,
    edp.postsecondary_goal_code,
    edp.personal_curriculum_active,
    edp.status,
    edp.reviewed_on,
    edp.student_acknowledged_at,
    edp.guardian_acknowledged_at,
    ISNULL(pc.planned_course_count, 0) AS planned_course_count,
    ISNULL(pc.planned_credits_total, CAST(0.00 AS DECIMAL(9,2))) AS planned_credits_total
FROM dbo.student_edps AS edp
JOIN dbo.students AS st ON st.id = edp.student_id
OUTER APPLY (
    SELECT
        COUNT(*) AS planned_course_count,
        CAST(SUM(c.planned_credits) AS DECIMAL(9,2)) AS planned_credits_total
    FROM dbo.student_edp_planned_courses AS c
    WHERE c.edp_id = edp.id
) AS pc
WHERE EXISTS (SELECT 1 FROM sis_internal.student_has_counseling_reach(edp.student_id, edp.school_id, N'team_tier1'));
GO

-- 3. Active Tier 2/3 & IRIP plans (host-school teachers see ONLY applies_to_host_schools = 1).
CREATE OR ALTER VIEW reporting_counseling.mtss_plans_v
AS
SELECT
    mp.id AS plan_id,
    mp.student_id,
    st.sis_id,
    mp.school_id,
    mp.school_year_id,
    mp.tier,
    mp.domain,
    mp.status,
    mp.goal_statement,
    mp.classroom_supports_summary,
    mp.applies_to_host_schools,
    mp.metric_name,
    mp.baseline_score,
    mp.target_score,
    mp.starts_on,
    mp.irip_identified_on,
    mp.irip_parent_notified_on,
    mp.lead_user_id
FROM dbo.mtss_intervention_plans AS mp
JOIN dbo.students AS st ON st.id = mp.student_id
WHERE EXISTS (SELECT 1 FROM sis_internal.student_has_counseling_reach(mp.student_id, mp.school_id, N'team_tier1'))
  AND (
      mp.applies_to_host_schools = 1
      OR EXISTS (SELECT 1 FROM sis_internal.student_has_counseling_reach(mp.student_id, mp.school_id, N'counseling_desk'))
      OR EXISTS (
          SELECT 1
          FROM dbo.student_schedules AS ss
          JOIN dbo.sections AS sec ON sec.id = ss.section_id
          JOIN dbo.section_teachers AS sct ON sct.section_id = sec.id
          WHERE ss.student_id = mp.student_id
            AND ss.status = N'active'
            AND sec.host_school_id IS NULL
            AND sct.active = 1
            AND sct.user_id = TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
      )
      OR EXISTS (
          SELECT 1 FROM dbo.mtss_plan_staff AS mps
          WHERE mps.plan_id = mp.id
            AND mps.active = 1
            AND mps.user_id = TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
      )
  );
GO

-- 4. Longitudinal MTSS progress probes & exact DECIMAL(9,2) fidelity delivery percentage.
CREATE OR ALTER VIEW reporting_counseling.mtss_progress_v
AS
SELECT
    pp.plan_id,
    pp.student_id,
    pp.recorded_on,
    pp.score_value,
    pp.target_aimline_value,
    pp.trend_status,
    fid.fidelity_delivery_pct
FROM dbo.mtss_progress_points AS pp
JOIN dbo.mtss_intervention_plans AS mp ON mp.id = pp.plan_id
OUTER APPLY (
    SELECT
        CASE WHEN SUM(CAST(fl.planned_minutes AS DECIMAL(12,2))) > 0
             THEN CAST(ROUND(SUM(CAST(fl.delivered_minutes AS DECIMAL(12,2))) * 100.00 / SUM(CAST(fl.planned_minutes AS DECIMAL(12,2))), 2) AS DECIMAL(9,2))
             ELSE NULL
        END AS fidelity_delivery_pct
    FROM dbo.mtss_fidelity_logs AS fl
    WHERE fl.plan_id = pp.plan_id
) AS fid
WHERE pp.voided_at IS NULL
  AND EXISTS (SELECT 1 FROM sis_internal.student_has_counseling_reach(pp.student_id, mp.school_id, N'team_tier1'));
GO

-- 5. Tier-2 Early Warning System (ABC) risk snapshots.
CREATE OR ALTER VIEW reporting_counseling.ews_risk_v
AS
SELECT
    ew.student_id,
    st.sis_id,
    st.grade_level,
    ew.school_id,
    ew.school_year_id,
    ew.risk_tier,
    ew.attendance_tier,
    ew.behavior_tier,
    ew.course_tier,
    ew.absence_rate_bps,
    ew.unexcused_streak_days,
    ew.major_incident_count,
    ew.removal_days_ytd,
    ew.failing_course_count,
    ew.current_gpa,
    ew.mmc_status,
    ew.review_status,
    ew.computed_at
FROM dbo.student_ews_snapshots AS ew
JOIN dbo.students AS st ON st.id = ew.student_id
WHERE EXISTS (SELECT 1 FROM sis_internal.student_has_counseling_reach(ew.student_id, ew.school_id, N'counseling_desk'));
GO

-- 6. Tier-2 postsecondary, FAFSA, scholarship, and CTE milestones.
CREATE OR ALTER VIEW reporting_counseling.postsecondary_milestones_v
AS
SELECT
    pm.id AS milestone_id,
    pm.student_id,
    st.sis_id,
    pm.school_id,
    pm.school_year_id,
    pm.milestone_type,
    pm.institution_or_program,
    pm.status,
    pm.target_date,
    pm.completed_on,
    pm.award_amount_usd
FROM dbo.student_postsecondary_milestones AS pm
JOIN dbo.students AS st ON st.id = pm.student_id
WHERE EXISTS (SELECT 1 FROM sis_internal.student_has_counseling_reach(pm.student_id, pm.school_id, N'counseling_desk'));
GO

-- 7. Tier-2 504 / IEP referral handoff pipeline.
CREATE OR ALTER VIEW reporting_counseling.support_referrals_v
AS
SELECT
    sr.id AS referral_id,
    sr.student_id,
    st.sis_id,
    sr.school_id,
    sr.school_year_id,
    sr.referral_type,
    sr.status,
    sr.submitted_at,
    sr.reviewed_at,
    sr.linked_support_plan_id
FROM dbo.counseling_support_referrals AS sr
JOIN dbo.students AS st ON st.id = sr.student_id
WHERE EXISTS (SELECT 1 FROM sis_internal.student_has_counseling_reach(sr.student_id, sr.school_id, N'counseling_desk'));
GO

-- 8. Tier-3 Restricted confidential counselor notes metadata ONLY (zero plaintext, zero raw ciphertext, AI fail-closed).
CREATE OR ALTER VIEW restricted.counselor_notes_v
AS
SELECT
    n.id AS note_id,
    n.student_id,
    n.school_id,
    n.note_type,
    n.title,
    n.kek_version,
    CASE WHEN LEN(n.body_ciphertext) > 0 THEN CAST(1 AS BIT) ELSE CAST(0 AS BIT) END AS has_ciphertext,
    n.author_user_id,
    n.created_at
FROM dbo.counseling_confidential_notes AS n
WHERE EXISTS (SELECT 1 FROM sis_internal.student_has_counseling_reach(n.student_id, n.school_id, N'confidential_notes'));
GO

GRANT SELECT ON restricted.counselor_notes_v TO sis_query;
GO
