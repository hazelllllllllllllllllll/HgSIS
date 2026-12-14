-- District database: Ownership-chained reporting views for Transportation & Daily Dismissal (V023).
--
-- Creates schema reporting_transportation AUTHORIZATION dbo, inline TVFs in sis_internal (DENYed to sis_query),
-- and 6 ownership-chained views enforcing:
--   * dbo.district_modules('transportation') = 1 kill-switch (0 rows when disabled).
--   * Tier 1 (routes_v, student_assignments_v, daily_dismissal_v): operational coordinators, school staff,
--     teachers (own_classes), and bus_driver scoped strictly to assigned active routes.
--   * Tier 2 (count_week_se4159_v, se4094_reconciliation_v): transportation.compliance holders only.
--   * Tier 3 (restricted.transport_confidential_v): transportation.confidential_eligible ONLY, metadata +
--     has_ciphertext bit (NEVER plaintext or raw ciphertext), and FAIL-CLOSED 0 rows whenever
--     SESSION_CONTEXT(N'sis_ai_mode') is non-empty and <> '0'.

CREATE SCHEMA reporting_transportation AUTHORIZATION dbo;
GO

GRANT SELECT ON SCHEMA::reporting_transportation TO sis_query;
GO

CREATE FUNCTION sis_internal.route_has_transportation_reach(@route_id BIGINT)
RETURNS TABLE
AS
RETURN (
    SELECT 1 AS reached
    FROM dbo.transport_routes AS tr
    WHERE tr.id = @route_id
      AND EXISTS (SELECT 1 FROM dbo.district_modules WHERE module_key = N'transportation' AND enabled = 1)
      AND (
          EXISTS (
              SELECT 1
              FROM dbo.user_role_assignments AS ura
              JOIN dbo.roles AS r ON r.id = ura.role_id
              JOIN dbo.users AS u ON u.id = ura.user_id
              JOIN dbo.role_permissions AS rp ON rp.role_id = r.id
                   AND rp.permission_key IN (N'transportation.desk', N'transportation.dismissal_desk', N'transportation.compliance')
              WHERE ura.active = 1
                AND (ura.ended_at IS NULL OR ura.ended_at > SYSUTCDATETIME())
                AND u.status = N'active'
                AND ura.user_id = TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
                AND r.reach IN (N'open_enrollments', N'all_enrollments')
                AND (ura.school_id IS NULL OR tr.school_id IS NULL OR ura.school_id = tr.school_id)
          )
          OR EXISTS (
              SELECT 1
              FROM dbo.user_role_assignments AS ura
              JOIN dbo.roles AS r ON r.id = ura.role_id
              JOIN dbo.users AS u ON u.id = ura.user_id
              JOIN dbo.role_permissions AS rp ON rp.role_id = r.id AND rp.permission_key = N'transportation.driver_roster'
              WHERE ura.active = 1
                AND (ura.ended_at IS NULL OR ura.ended_at > SYSUTCDATETIME())
                AND u.status = N'active'
                AND ura.user_id = TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
                AND (
                    tr.driver_user_id = ura.user_id
                    OR EXISTS (
                        SELECT 1
                        FROM dbo.transport_route_staff AS trs
                        WHERE trs.route_id = tr.id
                          AND trs.user_id = ura.user_id
                          AND trs.active = 1
                          AND trs.starts_on <= CAST(SYSUTCDATETIME() AS DATE)
                          AND (trs.ends_on IS NULL OR trs.ends_on >= CAST(SYSUTCDATETIME() AS DATE))
                    )
                )
          )
      )
);
GO

CREATE FUNCTION sis_internal.student_has_transportation_reach(@student_id BIGINT, @tier NVARCHAR(24))
RETURNS TABLE
AS
RETURN (
    SELECT 1 AS reached
    WHERE EXISTS (SELECT 1 FROM dbo.district_modules WHERE module_key = N'transportation' AND enabled = 1)
      AND (
          (@tier = N'operational' AND (
              EXISTS (
                  SELECT 1
                  FROM dbo.user_role_assignments AS ura
                  JOIN dbo.roles AS r ON r.id = ura.role_id
                  JOIN dbo.users AS u ON u.id = ura.user_id
                  JOIN dbo.role_permissions AS rp ON rp.role_id = r.id
                       AND rp.permission_key IN (N'transportation.desk', N'transportation.dismissal_desk', N'transportation.assign_students')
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
                  JOIN dbo.section_teachers AS st ON st.section_id = ss.section_id
                  JOIN dbo.users AS u ON u.id = st.user_id AND u.status = N'active'
                  WHERE ss.student_id = @student_id
                    AND ss.status = N'active'
                    AND st.active = 1
                    AND (st.ends_on IS NULL OR st.ends_on >= CAST(SYSUTCDATETIME() AS DATE))
                    AND st.user_id = TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
              )
              OR EXISTS (
                  SELECT 1
                  FROM dbo.user_role_assignments AS ura
                  JOIN dbo.roles AS r ON r.id = ura.role_id
                  JOIN dbo.users AS u ON u.id = ura.user_id
                  JOIN dbo.role_permissions AS rp ON rp.role_id = r.id AND rp.permission_key = N'transportation.driver_roster'
                  WHERE ura.active = 1
                    AND (ura.ended_at IS NULL OR ura.ended_at > SYSUTCDATETIME())
                    AND u.status = N'active'
                    AND ura.user_id = TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
                    AND (
                        EXISTS (
                            SELECT 1
                            FROM dbo.student_transport_assignments AS sta
                            JOIN dbo.transport_routes AS tr ON tr.id = sta.route_id AND tr.active = 1
                            WHERE sta.student_id = @student_id
                              AND sta.active = 1
                              AND sta.effective_from <= CAST(SYSUTCDATETIME() AS DATE)
                              AND (sta.effective_to IS NULL OR sta.effective_to >= CAST(SYSUTCDATETIME() AS DATE))
                              AND (
                                  tr.driver_user_id = ura.user_id
                                  OR EXISTS (
                                      SELECT 1 FROM dbo.transport_route_staff AS trs
                                      WHERE trs.route_id = tr.id
                                        AND trs.user_id = ura.user_id
                                        AND trs.active = 1
                                        AND trs.starts_on <= CAST(SYSUTCDATETIME() AS DATE)
                                        AND (trs.ends_on IS NULL OR trs.ends_on >= CAST(SYSUTCDATETIME() AS DATE))
                                  )
                              )
                        )
                        OR EXISTS (
                            SELECT 1
                            FROM dbo.transport_daily_dismissal_exceptions AS ex
                            JOIN dbo.transport_routes AS tr ON tr.id = ex.route_id AND tr.active = 1
                            WHERE ex.student_id = @student_id
                              AND ex.exception_date = CAST(SYSUTCDATETIME() AS DATE)
                              AND ex.status = N'approved'
                              AND ex.target_mode = N'bus'
                              AND (
                                  tr.driver_user_id = ura.user_id
                                  OR EXISTS (
                                      SELECT 1 FROM dbo.transport_route_staff AS trs
                                      WHERE trs.route_id = tr.id
                                        AND trs.user_id = ura.user_id
                                        AND trs.active = 1
                                        AND trs.starts_on <= CAST(SYSUTCDATETIME() AS DATE)
                                        AND (trs.ends_on IS NULL OR trs.ends_on >= CAST(SYSUTCDATETIME() AS DATE))
                                  )
                              )
                        )
                    )
              )
          ))
          OR (@tier = N'compliance' AND EXISTS (
              SELECT 1
              FROM dbo.user_role_assignments AS ura
              JOIN dbo.roles AS r ON r.id = ura.role_id
              JOIN dbo.users AS u ON u.id = ura.user_id
              JOIN dbo.role_permissions AS rp ON rp.role_id = r.id AND rp.permission_key = N'transportation.compliance'
              JOIN dbo.enrollments AS e ON e.student_id = @student_id AND e.is_primary = 1
              WHERE ura.active = 1
                AND (ura.ended_at IS NULL OR ura.ended_at > SYSUTCDATETIME())
                AND u.status = N'active'
                AND ura.user_id = TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
                AND r.reach IN (N'open_enrollments', N'all_enrollments')
                AND (ura.school_id IS NULL OR ura.school_id = e.school_id)
                AND (e.end_date IS NULL OR r.reach = N'all_enrollments')
          ))
          OR (@tier = N'confidential'
              AND ISNULL(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_ai_mode') AS NVARCHAR(32)))), N''), N'0') = N'0'
              AND EXISTS (
                  SELECT 1
                  FROM dbo.user_role_assignments AS ura
                  JOIN dbo.roles AS r ON r.id = ura.role_id
                  JOIN dbo.users AS u ON u.id = ura.user_id
                  JOIN dbo.role_permissions AS rp ON rp.role_id = r.id AND rp.permission_key = N'transportation.confidential_eligible'
                  JOIN dbo.enrollments AS e ON e.student_id = @student_id AND e.is_primary = 1
                  WHERE ura.active = 1
                    AND (ura.ended_at IS NULL OR ura.ended_at > SYSUTCDATETIME())
                    AND u.status = N'active'
                    AND ura.user_id = TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
                    AND r.reach IN (N'open_enrollments', N'all_enrollments')
                    AND (ura.school_id IS NULL OR ura.school_id = e.school_id)
                    AND (e.end_date IS NULL OR r.reach = N'all_enrollments')
              )
          )
      )
);
GO

-- 1. Tier 1: Active routes & capacities (scoped to user's schools or assigned driver routes).
CREATE VIEW reporting_transportation.routes_v
AS
SELECT
    tr.id AS route_id,
    tr.school_year_id,
    tr.school_id,
    sc.name AS school_name,
    tr.route_code,
    tr.route_name,
    tr.bus_number,
    tr.leg_type,
    tr.vehicle_category,
    tr.capacity,
    tr.driver_display_name,
    tr.contractor_name,
    tr.active,
    (
        SELECT COUNT(DISTINCT sta.student_id)
        FROM dbo.student_transport_assignments AS sta
        WHERE sta.route_id = tr.id
          AND sta.active = 1
          AND sta.effective_from <= CAST(SYSUTCDATETIME() AS DATE)
          AND (sta.effective_to IS NULL OR sta.effective_to >= CAST(SYSUTCDATETIME() AS DATE))
    ) AS assigned_rider_count
FROM dbo.transport_routes AS tr
LEFT JOIN dbo.schools AS sc ON sc.id = tr.school_id
WHERE EXISTS (SELECT 1 FROM sis_internal.route_has_transportation_reach(tr.id));
GO

-- 2. Tier 1: Student route/stop assignments (ZERO McKinney-Vento or Foster Care status).
CREATE VIEW reporting_transportation.student_assignments_v
AS
SELECT
    sta.id AS assignment_id,
    sta.student_id,
    st.sis_id,
    st.first_name,
    st.last_name,
    st.grade_level,
    st.school_id,
    sta.school_year_id,
    sta.leg_type,
    sta.route_id,
    tr.route_code,
    tr.route_name,
    tr.bus_number,
    tr.vehicle_category,
    sta.stop_id,
    ts.stop_code,
    ts.stop_sequence,
    ts.description AS stop_description,
    ts.scheduled_time,
    sta.days_mask,
    sta.effective_from,
    sta.effective_to,
    sta.source,
    sta.manual_lock,
    sta.active,
    ISNULL(stp.eligibility_status, N'eligible') AS eligibility_status,
    ISNULL(stp.hand_to_hand_required, CAST(0 AS BIT)) AS hand_to_hand_required,
    ISNULL(stp.accommodation_flags_json, N'[]') AS accommodation_flags_json
FROM dbo.student_transport_assignments AS sta
JOIN dbo.students AS st ON st.id = sta.student_id
JOIN dbo.transport_routes AS tr ON tr.id = sta.route_id
LEFT JOIN dbo.transport_stops AS ts ON ts.id = sta.stop_id
LEFT JOIN dbo.student_transport_profiles AS stp
    ON stp.student_id = sta.student_id AND stp.school_year_id = sta.school_year_id
WHERE EXISTS (SELECT 1 FROM sis_internal.student_has_transportation_reach(sta.student_id, N'operational'))
  AND (
      EXISTS (SELECT 1 FROM sis_internal.route_has_transportation_reach(sta.route_id))
      OR EXISTS (
          SELECT 1
          FROM dbo.student_schedules AS ss
          JOIN dbo.section_teachers AS sct ON sct.section_id = ss.section_id
          WHERE ss.student_id = sta.student_id
            AND ss.status = N'active'
            AND sct.active = 1
            AND sct.user_id = TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
      )
  );
GO

-- 3. Tier 1: Live today's resolved PM dismissal plan (reconciles V019, V017 neutral label, V007 absences, exceptions, PM bus).
CREATE VIEW reporting_transportation.daily_dismissal_v
AS
SELECT
    st.id AS student_id,
    st.sis_id,
    st.first_name,
    st.last_name,
    st.grade_level,
    e.school_id,
    e.school_year_id,
    CAST(SYSUTCDATETIME() AS DATE) AS dismissal_date,
    CASE
        WHEN EXISTS (
            SELECT 1 FROM dbo.student_sign_in_out_logs AS sio
            WHERE sio.student_id = st.id
              AND sio.log_date = CAST(SYSUTCDATETIME() AS DATE)
              AND sio.direction = N'early_dismissal'
              AND NOT EXISTS (
                  SELECT 1 FROM dbo.student_sign_in_out_logs AS ret
                  WHERE ret.student_id = st.id
                    AND ret.log_date = sio.log_date
                    AND ret.direction = N'late_arrival'
                    AND ret.recorded_at > sio.recorded_at
              )
        ) THEN N'left_early_front_desk'
        WHEN EXISTS (
            SELECT 1 FROM dbo.health_clinic_visits AS hv
            WHERE hv.student_id = st.id
              AND hv.visit_date = CAST(SYSUTCDATETIME() AS DATE)
              AND hv.status IN (N'sent_home', N'ems_transport')
        ) THEN N'sent_home_health'
        WHEN EXISTS (
            SELECT 1 FROM dbo.daily_attendances AS da
            WHERE da.student_id = st.id
              AND da.attendance_date = CAST(SYSUTCDATETIME() AS DATE)
              AND da.daily_status IN (N'absent_excused', N'absent_unexcused')
        ) THEN N'absent_today'
        WHEN ex.id IS NOT NULL THEN ex.target_mode
        WHEN pm.id IS NOT NULL THEN N'bus'
        ELSE ISNULL(stp.default_pm_mode, N'unassigned')
    END AS resolved_pm_mode,
    COALESCE(ex.route_id, pm.route_id) AS resolved_route_id,
    COALESCE(ex.stop_id, pm.stop_id) AS resolved_stop_id,
    ex.bus_pass_code,
    CASE WHEN ex.id IS NOT NULL THEN CAST(1 AS BIT) ELSE CAST(0 AS BIT) END AS has_same_day_exception,
    ISNULL(stp.carline_tag_code, N'') AS carline_tag_code,
    ISNULL(stp.hand_to_hand_required, CAST(0 AS BIT)) AS hand_to_hand_required
FROM dbo.students AS st
JOIN dbo.enrollments AS e ON e.student_id = st.id AND e.is_primary = 1 AND e.end_date IS NULL
LEFT JOIN dbo.student_transport_profiles AS stp
    ON stp.student_id = st.id AND stp.school_year_id = e.school_year_id
OUTER APPLY (
    SELECT TOP (1) x.id, x.target_mode, x.route_id, x.stop_id, x.bus_pass_code
    FROM dbo.transport_daily_dismissal_exceptions AS x
    WHERE x.student_id = st.id
      AND x.exception_date = CAST(SYSUTCDATETIME() AS DATE)
      AND x.status = N'approved'
    ORDER BY x.reviewed_at DESC, x.id DESC
) AS ex
OUTER APPLY (
    SELECT TOP (1) a.id, a.route_id, a.stop_id
    FROM dbo.student_transport_assignments AS a
    WHERE a.student_id = st.id
      AND a.school_year_id = e.school_year_id
      AND a.leg_type = N'pm'
      AND a.active = 1
      AND a.effective_from <= CAST(SYSUTCDATETIME() AS DATE)
      AND (a.effective_to IS NULL OR a.effective_to >= CAST(SYSUTCDATETIME() AS DATE))
      AND (
          ((DATEDIFF(DAY, '19000101', CAST(SYSUTCDATETIME() AS DATE)) % 7) = 0 AND (a.days_mask & 1) <> 0)
          OR ((DATEDIFF(DAY, '19000101', CAST(SYSUTCDATETIME() AS DATE)) % 7) = 1 AND (a.days_mask & 2) <> 0)
          OR ((DATEDIFF(DAY, '19000101', CAST(SYSUTCDATETIME() AS DATE)) % 7) = 2 AND (a.days_mask & 4) <> 0)
          OR ((DATEDIFF(DAY, '19000101', CAST(SYSUTCDATETIME() AS DATE)) % 7) = 3 AND (a.days_mask & 8) <> 0)
          OR ((DATEDIFF(DAY, '19000101', CAST(SYSUTCDATETIME() AS DATE)) % 7) = 4 AND (a.days_mask & 16) <> 0)
      )
    ORDER BY a.effective_from DESC, a.id DESC
) AS pm
WHERE EXISTS (SELECT 1 FROM sis_internal.student_has_transportation_reach(st.id, N'operational'));
GO

-- 4. Tier 2: Michigan SE-4159-RL & SE-4159-SL Count Week morning ridership audit view.
CREATE VIEW reporting_transportation.count_week_se4159_v
AS
SELECT
    l.id AS log_id,
    l.school_year_id,
    l.count_window,
    l.route_id,
    tr.route_code,
    tr.route_name,
    tr.bus_number,
    l.vehicle_category,
    CASE WHEN l.vehicle_category = N'specialized_se' THEN N'SE-4159-SL' ELSE N'SE-4159-RL' END AS se4159_form_code,
    l.log_date,
    l.start_odometer,
    l.end_odometer,
    CASE WHEN l.start_odometer IS NOT NULL AND l.end_odometer IS NOT NULL
         THEN CAST(l.end_odometer - l.start_odometer AS DECIMAL(9,1)) ELSE NULL END AS daily_miles,
    l.morning_rider_count,
    l.specialized_rider_count,
    l.early_childhood_rider_count,
    l.nonpublic_rider_count,
    l.soc_rider_count,
    l.status,
    l.certified_at,
    l.retain_until_date
FROM dbo.transport_count_week_logs AS l
JOIN dbo.transport_routes AS tr ON tr.id = l.route_id
WHERE EXISTS (SELECT 1 FROM dbo.district_modules WHERE module_key = N'transportation' AND enabled = 1)
  AND EXISTS (
      SELECT 1
      FROM dbo.user_role_assignments AS ura
      JOIN dbo.roles AS r ON r.id = ura.role_id
      JOIN dbo.users AS u ON u.id = ura.user_id
      JOIN dbo.role_permissions AS rp ON rp.role_id = r.id AND rp.permission_key = N'transportation.compliance'
      WHERE ura.active = 1
        AND (ura.ended_at IS NULL OR ura.ended_at > SYSUTCDATETIME())
        AND u.status = N'active'
        AND ura.user_id = TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
        AND r.reach IN (N'open_enrollments', N'all_enrollments')
        AND (ura.school_id IS NULL OR tr.school_id IS NULL OR ura.school_id = tr.school_id)
  );
GO

-- 5. Tier 2: Michigan SE-4094 IEP-to-Specialized-Route reconciliation view.
CREATE VIEW reporting_transportation.se4094_reconciliation_v
AS
SELECT
    st.id AS student_id,
    st.sis_id,
    st.first_name,
    st.last_name,
    st.grade_level,
    e.school_id,
    e.school_year_id,
    CASE WHEN EXISTS (
        SELECT 1 FROM dbo.support_plans AS sp
        WHERE sp.student_id = st.id
          AND sp.plan_type = N'iep'
          AND sp.status = N'active'
          AND sp.specialized_transportation_required = 1
    ) THEN CAST(1 AS BIT) ELSE CAST(0 AS BIT) END AS has_active_iep_transport_mandate,
    CASE WHEN EXISTS (
        SELECT 1
        FROM dbo.student_transport_assignments AS sta
        JOIN dbo.transport_routes AS tr ON tr.id = sta.route_id AND tr.active = 1
        WHERE sta.student_id = st.id
          AND sta.school_year_id = e.school_year_id
          AND sta.active = 1
          AND tr.vehicle_category = N'specialized_se'
    ) THEN CAST(1 AS BIT) ELSE CAST(0 AS BIT) END AS assigned_specialized_route,
    CASE
        WHEN EXISTS (
            SELECT 1 FROM dbo.support_plans AS sp
            WHERE sp.student_id = st.id AND sp.plan_type = N'iep' AND sp.status = N'active'
              AND sp.specialized_transportation_required = 1
        ) AND NOT EXISTS (
            SELECT 1 FROM dbo.student_transport_assignments AS sta
            JOIN dbo.transport_routes AS tr ON tr.id = sta.route_id AND tr.active = 1
            WHERE sta.student_id = st.id AND sta.school_year_id = e.school_year_id
              AND sta.active = 1 AND tr.vehicle_category = N'specialized_se'
        ) THEN N'iep_missing_specialized_route'
        WHEN NOT EXISTS (
            SELECT 1 FROM dbo.support_plans AS sp
            WHERE sp.student_id = st.id AND sp.plan_type = N'iep' AND sp.status = N'active'
              AND sp.specialized_transportation_required = 1
        ) AND EXISTS (
            SELECT 1 FROM dbo.student_transport_assignments AS sta
            JOIN dbo.transport_routes AS tr ON tr.id = sta.route_id AND tr.active = 1
            WHERE sta.student_id = st.id AND sta.school_year_id = e.school_year_id
              AND sta.active = 1 AND tr.vehicle_category = N'specialized_se'
        ) THEN N'specialized_route_without_iep_mandate'
        ELSE N'matched'
    END AS reconciliation_status
FROM dbo.students AS st
JOIN dbo.enrollments AS e ON e.student_id = st.id AND e.is_primary = 1 AND e.end_date IS NULL
WHERE EXISTS (SELECT 1 FROM sis_internal.student_has_transportation_reach(st.id, N'compliance'))
  AND (
      EXISTS (
          SELECT 1 FROM dbo.support_plans AS sp
          WHERE sp.student_id = st.id AND sp.plan_type = N'iep' AND sp.status = N'active'
            AND sp.specialized_transportation_required = 1
      )
      OR EXISTS (
          SELECT 1 FROM dbo.student_transport_assignments AS sta
          JOIN dbo.transport_routes AS tr ON tr.id = sta.route_id AND tr.active = 1
          WHERE sta.student_id = st.id AND sta.school_year_id = e.school_year_id
            AND sta.active = 1 AND tr.vehicle_category = N'specialized_se'
      )
  );
GO

-- 6. Tier 3: Confidential McKinney-Vento & Foster Care metadata ONLY (zero plaintext, zero ciphertext, AI-blocked).
CREATE VIEW restricted.transport_confidential_v
AS
SELECT
    tca.id AS arrangement_id,
    tca.student_id,
    tca.school_year_id,
    tca.program_type,
    tca.school_of_origin_id,
    tca.origin_district_code,
    tca.arrangement_type,
    tca.monthly_cost_estimate,
    tca.cost_share_pct,
    tca.effective_from,
    tca.effective_to,
    tca.status,
    tca.kek_version,
    CASE WHEN LEN(tca.notes_ciphertext) > 0 THEN CAST(1 AS BIT) ELSE CAST(0 AS BIT) END AS has_ciphertext,
    tca.created_at
FROM dbo.transport_confidential_arrangements AS tca
WHERE EXISTS (SELECT 1 FROM sis_internal.student_has_transportation_reach(tca.student_id, N'confidential'));
GO

GRANT SELECT ON restricted.transport_confidential_v TO sis_query;
GO
