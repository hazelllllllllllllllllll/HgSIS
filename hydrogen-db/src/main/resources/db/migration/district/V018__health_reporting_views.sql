-- District database: Ownership-chained reporting views for School Health & Clinic (V018).
--
-- Creates schema reporting_health AUTHORIZATION dbo, inline TVFs in sis_internal (DENYed to sis_query),
-- and 7 ownership-chained views enforcing:
--   * dbo.district_modules('health') = 1 kill-switch (0 rows when disabled).
--   * Tier 1 (safety_alerts_v, clinic_presence_v): teachers & host-school/CTE staff (applies_to_host_schools = 1).
--   * Tier 2A (mcir_compliance_v, screenings_v): school_nurse, health_aide, registrar, school_admin, district_admin.
--   * Tier 2B (clinic_visits_v, mar_administrations_v): school_nurse & health_aide ONLY (0 rows for admins/registrars).
--   * Tier 3 (restricted.health_clinical_notes_v): school_nurse / explicit grant ONLY, metadata + has_ciphertext bit,
--     and FAIL-CLOSED 0 rows whenever SESSION_CONTEXT(N'sis_ai_mode') is non-empty and <> '0'.

CREATE SCHEMA reporting_health AUTHORIZATION dbo;
GO

GRANT SELECT ON SCHEMA::reporting_health TO sis_query;
GO

CREATE FUNCTION sis_internal.section_health_alert_reached(@section_id BIGINT)
RETURNS TABLE
AS
RETURN (
    SELECT 1 AS reached
    FROM dbo.sections AS sec
    WHERE sec.id = @section_id
      AND EXISTS (SELECT 1 FROM dbo.district_modules WHERE module_key = N'health' AND enabled = 1)
      AND EXISTS (
          SELECT 1
          FROM dbo.user_role_assignments AS ura
          JOIN dbo.roles AS r ON r.id = ura.role_id
          JOIN dbo.users AS u ON u.id = ura.user_id
          JOIN dbo.role_permissions AS rp ON rp.role_id = r.id AND rp.permission_key = N'health.view_safety_alerts'
          WHERE ura.active = 1
            AND (ura.ended_at IS NULL OR ura.ended_at > SYSUTCDATETIME())
            AND u.status = N'active'
            AND ura.user_id = TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
            AND (
                (r.reach IN (N'open_enrollments', N'all_enrollments')
                    AND (ura.school_id IS NULL OR ura.school_id = sec.school_id OR ura.school_id = sec.host_school_id))
                OR (r.reach = N'own_classes' AND EXISTS (
                    SELECT 1 FROM dbo.section_teachers AS st
                    WHERE st.section_id = sec.id
                      AND st.user_id = ura.user_id
                      AND st.active = 1
                      AND (st.ends_on IS NULL OR st.ends_on >= CAST(SYSUTCDATETIME() AS DATE))
                ))
            )
      )
);
GO

CREATE FUNCTION sis_internal.student_has_health_reach(@student_id BIGINT, @tier NVARCHAR(24))
RETURNS TABLE
AS
RETURN (
    SELECT 1 AS reached
    WHERE EXISTS (SELECT 1 FROM dbo.district_modules WHERE module_key = N'health' AND enabled = 1)
      AND (
          (@tier = N'safety_alerts' AND (
              EXISTS (
                  SELECT 1
                  FROM dbo.user_role_assignments AS ura
                  JOIN dbo.roles AS r ON r.id = ura.role_id
                  JOIN dbo.users AS u ON u.id = ura.user_id
                  JOIN dbo.role_permissions AS rp ON rp.role_id = r.id AND rp.permission_key = N'health.view_safety_alerts'
                  JOIN dbo.enrollments AS e ON e.student_id = @student_id AND e.end_date IS NULL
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
                  CROSS APPLY sis_internal.section_health_alert_reached(ss.section_id) AS sr
                  WHERE ss.student_id = @student_id AND ss.status = N'active'
              )
          ))
          OR (@tier = N'compliance' AND EXISTS (
              SELECT 1
              FROM dbo.user_role_assignments AS ura
              JOIN dbo.roles AS r ON r.id = ura.role_id
              JOIN dbo.users AS u ON u.id = ura.user_id
              JOIN dbo.role_permissions AS rp ON rp.role_id = r.id
                   AND rp.permission_key IN (N'health.immunizations', N'health.screenings')
              JOIN dbo.enrollments AS e ON e.student_id = @student_id AND e.is_primary = 1
              WHERE ura.active = 1
                AND (ura.ended_at IS NULL OR ura.ended_at > SYSUTCDATETIME())
                AND u.status = N'active'
                AND ura.user_id = TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
                AND r.reach IN (N'open_enrollments', N'all_enrollments')
                AND (ura.school_id IS NULL OR ura.school_id = e.school_id)
                AND (e.end_date IS NULL OR r.reach = N'all_enrollments')
          ))
          OR (@tier = N'clinical_ops' AND (
              EXISTS (
                  SELECT 1
                  FROM dbo.user_role_assignments AS ura
                  JOIN dbo.roles AS r ON r.id = ura.role_id
                  JOIN dbo.users AS u ON u.id = ura.user_id
                  JOIN dbo.role_permissions AS rp ON rp.role_id = r.id
                       AND rp.permission_key IN (N'health.clinic_log', N'health.mar')
                  JOIN dbo.enrollments AS e ON e.student_id = @student_id AND e.is_primary = 1
                  WHERE ura.active = 1
                    AND (ura.ended_at IS NULL OR ura.ended_at > SYSUTCDATETIME())
                    AND u.status = N'active'
                    AND ura.user_id = TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
                    AND r.reach IN (N'open_enrollments', N'all_enrollments')
                    AND (ura.school_id IS NULL OR ura.school_id = e.school_id)
                    AND (e.end_date IS NULL OR r.reach = N'all_enrollments')
              )
              OR EXISTS (
                  SELECT 1 FROM dbo.health_access_grants AS g
                  WHERE g.student_id = @student_id
                    AND g.user_id = TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
                    AND g.grant_level IN (N'clinical_ops', N'clinical_notes')
                    AND g.revoked_at IS NULL
                    AND (g.expires_at IS NULL OR g.expires_at > SYSUTCDATETIME())
              )
          ))
          OR (@tier = N'clinical_notes'
              AND ISNULL(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_ai_mode') AS NVARCHAR(32)))), N''), N'0') = N'0'
              AND (
                  EXISTS (
                      SELECT 1
                      FROM dbo.user_role_assignments AS ura
                      JOIN dbo.roles AS r ON r.id = ura.role_id
                      JOIN dbo.users AS u ON u.id = ura.user_id
                      JOIN dbo.role_permissions AS rp ON rp.role_id = r.id AND rp.permission_key = N'health.clinical_notes'
                      JOIN dbo.enrollments AS e ON e.student_id = @student_id AND e.is_primary = 1
                      WHERE ura.active = 1
                        AND (ura.ended_at IS NULL OR ura.ended_at > SYSUTCDATETIME())
                        AND u.status = N'active'
                        AND ura.user_id = TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
                        AND r.reach IN (N'open_enrollments', N'all_enrollments')
                        AND (ura.school_id IS NULL OR ura.school_id = e.school_id)
                        AND (e.end_date IS NULL OR r.reach = N'all_enrollments')
                  )
                  OR EXISTS (
                      SELECT 1 FROM dbo.health_access_grants AS g
                      WHERE g.student_id = @student_id
                        AND g.user_id = TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
                        AND g.grant_level = N'clinical_notes'
                        AND g.revoked_at IS NULL
                        AND (g.expires_at IS NULL OR g.expires_at > SYSUTCDATETIME())
                  )
              )
          )
      )
);
GO

-- 1. Tier 1: Life-safety alerts (host-school staff see ONLY applies_to_host_schools = 1).
CREATE VIEW reporting_health.safety_alerts_v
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

-- 2. Tier 1: Neutral clinic presence ONLY (zero complaint, vitals, or disposition columns).
CREATE VIEW reporting_health.clinic_presence_v
AS
SELECT
    v.student_id,
    v.school_id,
    v.checked_in_at
FROM dbo.health_clinic_visits AS v
WHERE v.status = N'in_clinic'
  AND EXISTS (SELECT 1 FROM sis_internal.student_has_health_reach(v.student_id, N'safety_alerts'));
GO

-- 3. Tier 2A: MCIR immunization compliance.
CREATE VIEW reporting_health.mcir_compliance_v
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
WHERE EXISTS (SELECT 1 FROM sis_internal.student_has_health_reach(ms.student_id, N'compliance'));
GO

-- 4. Tier 2A: Kindergarten Vision, Hearing, Dental (KOHA) & building screenings.
CREATE VIEW reporting_health.screenings_v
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
WHERE EXISTS (SELECT 1 FROM sis_internal.student_has_health_reach(hs.student_id, N'compliance'));
GO

-- 5. Tier 2B: Clinic visits (school_nurse & health_aide ONLY).
CREATE VIEW reporting_health.clinic_visits_v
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
WHERE EXISTS (SELECT 1 FROM sis_internal.student_has_health_reach(v.student_id, N'clinical_ops'));
GO

-- 6. Tier 2B: MAR administrations (school_nurse & health_aide ONLY).
CREATE VIEW reporting_health.mar_administrations_v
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
WHERE EXISTS (SELECT 1 FROM sis_internal.student_has_health_reach(m.student_id, N'clinical_ops'));
GO

-- 7. Tier 3: Restricted nurse clinical notes metadata ONLY (zero plaintext, zero ciphertext, AI-blocked).
CREATE VIEW restricted.health_clinical_notes_v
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
FROM dbo.health_clinical_notes AS n
WHERE EXISTS (SELECT 1 FROM sis_internal.student_has_health_reach(n.student_id, N'clinical_notes'));
GO

GRANT SELECT ON restricted.health_clinical_notes_v TO sis_query;
GO
