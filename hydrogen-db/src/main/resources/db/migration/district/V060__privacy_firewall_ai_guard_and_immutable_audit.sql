-- District database: Compliance Wave C1 Track C1-A — Privacy Firewalls, AI Egress Lock &
-- Audit Log Immutability (V060).
--
-- Closes compliance findings P0-01, P0-02, P0-03, and P0-32 (backup run immutability):
--   * P0-01: Removes the legacy dbo.user_school_scopes bypass from reporting.students_v and
--     reporting.student_custom_fields_v so student reach relies strictly on
--     sis_internal.student_reached_by_enrollment.
--   * P0-02: Adds fail-closed SESSION_CONTEXT(N'sis_ai_mode') guards (matching restricted.* views)
--     to all reporting_health.*, reporting_plans.*, and student-level reporting_counseling.* views
--     so AI-mode sessions always receive 0 rows even if queried directly.
--   * P0-03 & P0-32: Enforces append-only immutability triggers on dbo.record_changes (THROW 51027),
--     dbo.access_log_entries (THROW 51028), and dbo.district_backup_runs (THROW 51029; DELETE always
--     blocked, UPDATE blocked on finalized rows while permitting running -> finalized transitions).
--   * Defense-in-depth: Denies UPDATE and DELETE on core audit tables to sis_app when present.

-- ---- A. P0-01: Remove Legacy dbo.user_school_scopes Bypass --------------------------------------------

CREATE OR ALTER VIEW reporting.students_v
AS
SELECT
    s.id,
    s.sis_id,
    s.uic,
    s.first_name,
    s.last_name,
    s.preferred_first_name,
    s.school_id,
    sc.name AS school_name,
    s.grade_level,
    s.status
FROM dbo.students AS s
JOIN dbo.schools AS sc ON sc.id = s.school_id
WHERE EXISTS (
    SELECT 1
    FROM sis_internal.student_reached_by_enrollment(s.id, NULL, NULL)
);
GO

GRANT SELECT ON reporting.students_v TO sis_query;
GO

CREATE OR ALTER VIEW reporting.student_custom_fields_v
AS
SELECT
    sv.id AS student_id,
    sv.sis_id,
    sv.school_id,
    sv.school_name,
    cfd.field_key,
    cfd.label AS field_label,
    cfd.field_type,
    JSON_VALUE(st.custom_fields_json, CONCAT(N'$."', cfd.field_key, N'"') COLLATE DATABASE_DEFAULT) COLLATE Latin1_General_100_CI_AS AS field_value
FROM reporting.students_v AS sv
JOIN dbo.students AS st ON st.id = sv.id
CROSS APPLY OPENJSON(st.custom_fields_json) AS j
JOIN dbo.custom_field_definitions AS cfd
  ON cfd.entity_type = N'student'
 AND cfd.active = 1
 AND cfd.field_key COLLATE Latin1_General_100_BIN2 = j.[key] COLLATE Latin1_General_100_BIN2
WHERE st.custom_fields_json IS NOT NULL
  AND LEFT(LTRIM(REPLACE(REPLACE(REPLACE(st.custom_fields_json, CHAR(9), N' '), CHAR(10), N' '), CHAR(13), N' ')), 1) = N'{';
GO

GRANT SELECT ON reporting.student_custom_fields_v TO sis_query;
GO

-- ---- B. P0-02: Fail-Closed sis_ai_mode Guard on Health, Plans & Counseling Views ----------------------

-- B1. reporting_health.* (6 student-level views from V018)

CREATE OR ALTER VIEW reporting_health.safety_alerts_v
AS
SELECT
    ha.id AS alert_id,
    ha.student_id,
    st.sis_id,
    st.first_name,
    st.last_name,
    ha.school_id,
    ha.alert_category,
    ha.severity,
    ha.chip_label,
    ha.compact_chip_label,
    ha.action_summary,
    ha.rescue_med_location,
    ha.applies_to_host_schools
FROM dbo.health_alerts AS ha
JOIN dbo.students AS st ON st.id = ha.student_id
WHERE ha.active = 1
  AND ISNULL(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_ai_mode') AS NVARCHAR(32)))), N''), N'0') = N'0'
  AND EXISTS (SELECT 1 FROM dbo.district_modules WHERE module_key = N'health' AND enabled = 1)
  AND (
      EXISTS (
          SELECT 1
          FROM dbo.user_role_assignments AS ura
          JOIN dbo.roles AS r ON r.id = ura.role_id
          JOIN dbo.users AS u ON u.id = ura.user_id
          JOIN dbo.role_permissions AS rp ON rp.role_id = r.id AND rp.permission_key = N'health.view_safety_alerts'
          JOIN dbo.enrollments AS e ON e.student_id = ha.student_id AND e.end_date IS NULL AND e.is_primary = 1
          WHERE ura.active = 1
            AND (ura.ended_at IS NULL OR ura.ended_at > SYSUTCDATETIME())
            AND u.status = N'active'
            AND ura.user_id = TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
            AND r.reach IN (N'open_enrollments', N'all_enrollments')
            AND (ura.school_id IS NULL OR ura.school_id = e.school_id)
      )
      OR EXISTS (
          SELECT 1
          FROM dbo.student_schedules AS ss
          JOIN dbo.sections AS sec ON sec.id = ss.section_id
          CROSS APPLY sis_internal.section_health_alert_reached(ss.section_id) AS sr
          WHERE ss.student_id = ha.student_id
            AND ss.status = N'active'
            AND (sec.host_school_id IS NULL OR ha.applies_to_host_schools = 1)
      )
  );
GO

GRANT SELECT ON reporting_health.safety_alerts_v TO sis_query;
GO

CREATE OR ALTER VIEW reporting_health.clinic_presence_v
AS
SELECT
    v.student_id,
    v.school_id,
    v.checked_in_at
FROM dbo.health_clinic_visits AS v
WHERE v.status = N'in_clinic'
  AND ISNULL(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_ai_mode') AS NVARCHAR(32)))), N''), N'0') = N'0'
  AND EXISTS (SELECT 1 FROM sis_internal.student_has_health_reach(v.student_id, N'safety_alerts'));
GO

GRANT SELECT ON reporting_health.clinic_presence_v TO sis_query;
GO

CREATE OR ALTER VIEW reporting_health.mcir_compliance_v
AS
SELECT
    ms.student_id,
    st.sis_id,
    st.first_name,
    st.last_name,
    st.grade_level,
    ms.school_id,
    sc.name AS school_name,
    ms.school_year_id,
    ms.reportable_cohort,
    ms.mcir_status,
    ms.status_source,
    ms.provisional_next_due_on,
    ms.local_changes_since_sync,
    CASE WHEN EXISTS (
        SELECT 1 FROM dbo.health_immunization_waivers w
        WHERE w.student_id = ms.student_id AND w.school_year_id = ms.school_year_id
          AND w.revoked_at IS NULL AND (w.waiver_type = N'medical' OR w.lhd_certified = 1)
    ) THEN CAST(1 AS BIT) ELSE CAST(0 AS BIT) END AS has_certified_waiver,
    CASE WHEN EXISTS (
        SELECT 1 FROM dbo.health_immunization_waivers w
        WHERE w.student_id = ms.student_id AND w.school_year_id = ms.school_year_id
          AND w.revoked_at IS NULL AND w.waiver_type <> N'medical' AND w.lhd_certified = 0
    ) THEN CAST(1 AS BIT) ELSE CAST(0 AS BIT) END AS has_uncertified_waiver
FROM dbo.health_mcir_statuses AS ms
JOIN dbo.students AS st ON st.id = ms.student_id
JOIN dbo.schools AS sc ON sc.id = ms.school_id
WHERE ISNULL(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_ai_mode') AS NVARCHAR(32)))), N''), N'0') = N'0'
  AND EXISTS (SELECT 1 FROM sis_internal.student_has_health_reach(ms.student_id, N'compliance'));
GO

GRANT SELECT ON reporting_health.mcir_compliance_v TO sis_query;
GO

CREATE OR ALTER VIEW reporting_health.screenings_v
AS
SELECT
    hs.id AS screening_id,
    hs.student_id,
    st.sis_id,
    hs.school_id,
    hs.school_year_id,
    hs.screening_type,
    hs.screened_on,
    hs.result,
    hs.koha_treatment_class,
    hs.referral_sent_on,
    hs.referral_resolved_on
FROM dbo.health_screenings AS hs
JOIN dbo.students AS st ON st.id = hs.student_id
WHERE ISNULL(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_ai_mode') AS NVARCHAR(32)))), N''), N'0') = N'0'
  AND EXISTS (SELECT 1 FROM sis_internal.student_has_health_reach(hs.student_id, N'compliance'));
GO

GRANT SELECT ON reporting_health.screenings_v TO sis_query;
GO

CREATE OR ALTER VIEW reporting_health.clinic_visits_v
AS
SELECT
    v.id AS visit_id,
    v.student_id,
    st.sis_id,
    v.school_id,
    v.visit_date,
    v.checked_in_at,
    v.checked_out_at,
    v.status,
    v.chief_complaint_code,
    v.attendance_handoff_status
FROM dbo.health_clinic_visits AS v
JOIN dbo.students AS st ON st.id = v.student_id
WHERE ISNULL(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_ai_mode') AS NVARCHAR(32)))), N''), N'0') = N'0'
  AND EXISTS (SELECT 1 FROM sis_internal.student_has_health_reach(v.student_id, N'clinical_ops'));
GO

GRANT SELECT ON reporting_health.clinic_visits_v TO sis_query;
GO

CREATE OR ALTER VIEW reporting_health.mar_administrations_v
AS
SELECT
    m.id AS administration_id,
    m.student_id,
    st.sis_id,
    m.school_id,
    m.medication_order_id,
    o.medication_name,
    m.scheduled_for,
    m.administered_at,
    m.outcome,
    m.dose_quantity,
    CASE WHEN m.witness_user_id IS NOT NULL THEN CAST(1 AS BIT) ELSE CAST(0 AS BIT) END AS witness_present
FROM dbo.health_mar_administrations AS m
JOIN dbo.students AS st ON st.id = m.student_id
JOIN dbo.health_medication_orders AS o ON o.id = m.medication_order_id
WHERE ISNULL(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_ai_mode') AS NVARCHAR(32)))), N''), N'0') = N'0'
  AND EXISTS (SELECT 1 FROM sis_internal.student_has_health_reach(m.student_id, N'clinical_ops'));
GO

GRANT SELECT ON reporting_health.mar_administrations_v TO sis_query;
GO

-- B2. reporting_plans.* (2 views from V013)

CREATE OR ALTER VIEW reporting_plans.active_plans_v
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
  AND ISNULL(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_ai_mode') AS NVARCHAR(32)))), N''), N'0') = N'0'
  AND EXISTS (SELECT 1 FROM sis_internal.student_has_plan_reach(sp.id, sp.student_id, N'full_plan'));
GO

GRANT SELECT ON reporting_plans.active_plans_v TO sis_query;
GO

CREATE OR ALTER VIEW reporting_plans.accommodations_v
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
  AND ISNULL(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_ai_mode') AS NVARCHAR(32)))), N''), N'0') = N'0'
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

GRANT SELECT ON reporting_plans.accommodations_v TO sis_query;
GO

-- B3. reporting_counseling.* (7 student-level views from V031)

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
  AND ISNULL(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_ai_mode') AS NVARCHAR(32)))), N''), N'0') = N'0'
  AND EXISTS (SELECT 1 FROM sis_internal.student_has_counseling_reach(e.student_id, e.school_id, N'team_tier1'));
GO

GRANT SELECT ON reporting_counseling.caseload_assignments_v TO sis_query;
GO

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
WHERE ISNULL(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_ai_mode') AS NVARCHAR(32)))), N''), N'0') = N'0'
  AND EXISTS (SELECT 1 FROM sis_internal.student_has_counseling_reach(edp.student_id, edp.school_id, N'team_tier1'));
GO

GRANT SELECT ON reporting_counseling.edp_status_v TO sis_query;
GO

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
WHERE ISNULL(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_ai_mode') AS NVARCHAR(32)))), N''), N'0') = N'0'
  AND EXISTS (SELECT 1 FROM sis_internal.student_has_counseling_reach(mp.student_id, mp.school_id, N'team_tier1'))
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

GRANT SELECT ON reporting_counseling.mtss_plans_v TO sis_query;
GO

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
  AND ISNULL(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_ai_mode') AS NVARCHAR(32)))), N''), N'0') = N'0'
  AND EXISTS (SELECT 1 FROM sis_internal.student_has_counseling_reach(pp.student_id, mp.school_id, N'team_tier1'));
GO

GRANT SELECT ON reporting_counseling.mtss_progress_v TO sis_query;
GO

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
WHERE ISNULL(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_ai_mode') AS NVARCHAR(32)))), N''), N'0') = N'0'
  AND EXISTS (SELECT 1 FROM sis_internal.student_has_counseling_reach(ew.student_id, ew.school_id, N'counseling_desk'));
GO

GRANT SELECT ON reporting_counseling.ews_risk_v TO sis_query;
GO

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
WHERE ISNULL(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_ai_mode') AS NVARCHAR(32)))), N''), N'0') = N'0'
  AND EXISTS (SELECT 1 FROM sis_internal.student_has_counseling_reach(pm.student_id, pm.school_id, N'counseling_desk'));
GO

GRANT SELECT ON reporting_counseling.postsecondary_milestones_v TO sis_query;
GO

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
WHERE ISNULL(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_ai_mode') AS NVARCHAR(32)))), N''), N'0') = N'0'
  AND EXISTS (SELECT 1 FROM sis_internal.student_has_counseling_reach(sr.student_id, sr.school_id, N'counseling_desk'));
GO

GRANT SELECT ON reporting_counseling.support_referrals_v TO sis_query;
GO

-- ---- C. P0-03 & P0-32: Append-Only Audit & Backup Ledger Immutability Triggers ------------------------

CREATE OR ALTER TRIGGER dbo.trg_record_changes_immutable
ON dbo.record_changes
AFTER UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;

    IF NOT EXISTS (SELECT 1 FROM deleted)
        RETURN;

    THROW 51027, N'dbo.record_changes is append-only; UPDATE and DELETE are forbidden.', 1;
END;
GO

CREATE OR ALTER TRIGGER dbo.trg_access_log_entries_immutable
ON dbo.access_log_entries
AFTER UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;

    IF NOT EXISTS (SELECT 1 FROM deleted)
        RETURN;

    THROW 51028, N'dbo.access_log_entries is append-only; UPDATE and DELETE are forbidden.', 1;
END;
GO

CREATE OR ALTER TRIGGER dbo.trg_district_backup_runs_immutable
ON dbo.district_backup_runs
AFTER UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;

    IF NOT EXISTS (SELECT 1 FROM deleted)
        RETURN;

    IF NOT EXISTS (SELECT 1 FROM inserted)
        THROW 51029, N'dbo.district_backup_runs is append-only; DELETE is forbidden.', 1;

    IF EXISTS (
        SELECT 1
        FROM deleted
        WHERE status COLLATE DATABASE_DEFAULT IN (N'succeeded', N'failed', N'verified', N'simulated')
    )
        THROW 51029, N'Finalized dbo.district_backup_runs rows are immutable and cannot be updated.', 1;
END;
GO

-- Defense-in-depth: prevent the runtime login from modifying or deleting core audit ledgers.
IF DATABASE_PRINCIPAL_ID(N'sis_app') IS NOT NULL
BEGIN
    DENY UPDATE, DELETE ON dbo.record_changes TO sis_app;
    DENY UPDATE, DELETE ON dbo.access_log_entries TO sis_app;
    IF OBJECT_ID(N'dbo.auth_events', N'U') IS NOT NULL
        DENY UPDATE, DELETE ON dbo.auth_events TO sis_app;
END;
GO
