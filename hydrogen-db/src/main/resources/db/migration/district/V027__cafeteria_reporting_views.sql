-- District database: Ownership-chained reporting views for Cafeteria POS & Child Nutrition (V027).
--
-- Creates schema reporting_cafeteria AUTHORIZATION dbo, inline TVFs in sis_internal (DENYed to sis_query),
-- 8 operational/aggregate views in reporting_cafeteria (ZERO individual Free/Reduced/Paid tier columns),
-- and 1 Tier-3 view restricted.cafeteria_eligibility_v (USDA 7 CFR 245.6 metadata ONLY, zero plaintext
-- income/case numbers/ciphertext, and FAIL-CLOSED 0 rows whenever SESSION_CONTEXT(N'sis_ai_mode') is set).
--
-- SQL Server collation safety: every CASE / concatenation combining existing dbo tables with new
-- Latin1_General_100_CI_AI_SC / CI_AS columns uses COLLATE DATABASE_DEFAULT explicitly.

CREATE SCHEMA reporting_cafeteria AUTHORIZATION dbo;
GO

GRANT SELECT ON SCHEMA::reporting_cafeteria TO sis_query;
GO

CREATE FUNCTION sis_internal.student_has_cafeteria_reach(@student_id BIGINT, @tier NVARCHAR(24))
RETURNS TABLE
AS
RETURN (
    SELECT 1 AS reached
    WHERE EXISTS (SELECT 1 FROM dbo.district_modules WHERE module_key = N'cafeteria' AND enabled = 1)
      AND (
          (@tier = N'operational'
              AND EXISTS (SELECT 1 FROM dbo.cafeteria_district_settings WHERE id = 1 AND pos_enabled = 1)
              AND EXISTS (
                  SELECT 1
                  FROM dbo.user_role_assignments AS ura
                  JOIN dbo.roles AS r ON r.id = ura.role_id
                  JOIN dbo.users AS u ON u.id = ura.user_id
                  JOIN dbo.role_permissions AS rp ON rp.role_id = r.id
                       AND rp.permission_key IN (N'cafeteria.accounts_view', N'cafeteria.pos_operate')
                  JOIN dbo.enrollments AS e ON e.student_id = @student_id AND e.end_date IS NULL
                  WHERE ura.active = 1
                    AND (ura.ended_at IS NULL OR ura.ended_at > SYSUTCDATETIME())
                    AND u.status = N'active'
                    AND ura.user_id = TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
                    AND r.reach IN (N'open_enrollments', N'all_enrollments')
                    AND (ura.school_id IS NULL OR ura.school_id = e.school_id)
              ))
          OR (@tier = N'confidential_eligibility'
              AND ISNULL(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_ai_mode') AS NVARCHAR(32)))), N''), N'0') = N'0'
              AND EXISTS (
                  SELECT 1
                  FROM dbo.user_role_assignments AS ura
                  JOIN dbo.roles AS r ON r.id = ura.role_id
                  JOIN dbo.users AS u ON u.id = ura.user_id
                  JOIN dbo.role_permissions AS rp ON rp.role_id = r.id
                       AND rp.permission_key = N'cafeteria.eligibility_view_confidential'
                  JOIN dbo.enrollments AS e ON e.student_id = @student_id AND e.is_primary = 1
                  WHERE ura.active = 1
                    AND (ura.ended_at IS NULL OR ura.ended_at > SYSUTCDATETIME())
                    AND u.status = N'active'
                    AND ura.user_id = TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
                    AND r.reach IN (N'open_enrollments', N'all_enrollments')
                    AND (ura.school_id IS NULL OR ura.school_id = e.school_id)
                    AND (e.end_date IS NULL OR r.reach = N'all_enrollments')
              ))
      )
);
GO

CREATE FUNCTION sis_internal.school_has_cafeteria_perm(@school_id BIGINT, @permission_key NVARCHAR(100))
RETURNS TABLE
AS
RETURN (
    SELECT 1 AS reached
    WHERE EXISTS (SELECT 1 FROM dbo.district_modules WHERE module_key = N'cafeteria' AND enabled = 1)
      AND EXISTS (
          SELECT 1
          FROM dbo.user_role_assignments AS ura
          JOIN dbo.roles AS r ON r.id = ura.role_id
          JOIN dbo.users AS u ON u.id = ura.user_id
          JOIN dbo.role_permissions AS rp ON rp.role_id = r.id
               AND rp.permission_key = @permission_key
          WHERE ura.active = 1
            AND (ura.ended_at IS NULL OR ura.ended_at > SYSUTCDATETIME())
            AND u.status = N'active'
            AND ura.user_id = TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
            AND (ura.school_id IS NULL OR @school_id IS NULL OR ura.school_id = @school_id)
      )
);
GO

-- 1. Operational student/staff/guest meal accounts (ZERO Free/Reduced/Paid columns).
CREATE VIEW reporting_cafeteria.accounts_v
AS
SELECT
    a.id AS account_id,
    a.account_type,
    a.student_id,
    st.sis_id,
    CASE WHEN a.student_id IS NOT NULL
         THEN (st.last_name COLLATE DATABASE_DEFAULT + N', ' + st.first_name COLLATE DATABASE_DEFAULT)
         WHEN a.user_id IS NOT NULL
         THEN u.display_name COLLATE DATABASE_DEFAULT
         ELSE a.display_label COLLATE DATABASE_DEFAULT
    END AS account_label,
    COALESCE(st.school_id, a.school_id) AS school_id,
    a.balance_cents,
    a.balance_dollars,
    a.alacarte_blocked,
    a.second_meal_blocked,
    a.daily_alacarte_limit_cents,
    a.status,
    a.updated_at
FROM dbo.cafeteria_accounts AS a
LEFT JOIN dbo.students AS st ON st.id = a.student_id
LEFT JOIN dbo.users AS u ON u.id = a.user_id
WHERE EXISTS (SELECT 1 FROM dbo.district_modules WHERE module_key = N'cafeteria' AND enabled = 1)
  AND EXISTS (SELECT 1 FROM dbo.cafeteria_district_settings WHERE id = 1 AND pos_enabled = 1)
  AND (
      (a.student_id IS NOT NULL AND EXISTS (SELECT 1 FROM sis_internal.student_has_cafeteria_reach(a.student_id, N'operational')))
      OR (a.student_id IS NULL AND EXISTS (SELECT 1 FROM sis_internal.school_has_cafeteria_perm(a.school_id, N'cafeteria.accounts_view')))
  );
GO

-- 2. Serving-line POS allergy & dietary safety view (combines V017 health_alerts + cafeteria_dietary_notes; ZERO eligibility).
CREATE VIEW reporting_cafeteria.pos_safety_v
AS
SELECT
    N'health_alert' COLLATE DATABASE_DEFAULT AS source_kind,
    ha.id AS source_id,
    ha.student_id,
    st.sis_id,
    ha.school_id,
    ha.compact_chip_label COLLATE DATABASE_DEFAULT AS banner_text,
    COALESCE(ha.allergen_tags_json, N'[]') COLLATE DATABASE_DEFAULT AS allergen_tags_json,
    CAST(1 AS BIT) AS hard_stop
FROM dbo.health_alerts AS ha
JOIN dbo.students AS st ON st.id = ha.student_id
WHERE ha.active = 1
  AND ha.applies_to_cafeteria = 1
  AND EXISTS (SELECT 1 FROM dbo.district_modules WHERE module_key = N'health' AND enabled = 1)
  AND EXISTS (SELECT 1 FROM sis_internal.student_has_cafeteria_reach(ha.student_id, N'operational'))
UNION ALL
SELECT
    N'dietary_note' COLLATE DATABASE_DEFAULT AS source_kind,
    dn.id AS source_id,
    dn.student_id,
    st.sis_id,
    st.school_id,
    dn.cashier_banner_text COLLATE DATABASE_DEFAULT AS banner_text,
    dn.allergen_tags_json COLLATE DATABASE_DEFAULT AS allergen_tags_json,
    dn.hard_stop
FROM dbo.cafeteria_dietary_notes AS dn
JOIN dbo.students AS st ON st.id = dn.student_id
WHERE dn.active = 1
  AND EXISTS (SELECT 1 FROM sis_internal.student_has_cafeteria_reach(dn.student_id, N'operational'));
GO

-- 3. Morning classroom lunch counts (aggregate by school, section, service_date, option; ZERO eligibility).
CREATE VIEW reporting_cafeteria.classroom_counts_v
AS
SELECT
    cc.school_id,
    sc.name AS school_name,
    cc.section_id,
    cc.service_date,
    cc.choice_type,
    COALESCE(mc.short_code, N'HOME') COLLATE DATABASE_DEFAULT AS option_code,
    COALESCE(mc.option_label, N'Brought from home') COLLATE DATABASE_DEFAULT AS option_label,
    COUNT(*) AS student_count
FROM dbo.cafeteria_classroom_counts AS cc
JOIN dbo.schools AS sc ON sc.id = cc.school_id
LEFT JOIN dbo.cafeteria_menu_cycles AS mc ON mc.id = cc.menu_cycle_id
WHERE EXISTS (SELECT 1 FROM dbo.district_modules WHERE module_key = N'cafeteria' AND enabled = 1)
  AND EXISTS (SELECT 1 FROM dbo.cafeteria_district_settings WHERE id = 1 AND pos_enabled = 1)
  AND (
      EXISTS (SELECT 1 FROM sis_internal.school_has_cafeteria_perm(cc.school_id, N'cafeteria.menus_manage'))
      OR EXISTS (SELECT 1 FROM sis_internal.school_has_cafeteria_perm(cc.school_id, N'cafeteria.desk'))
      OR EXISTS (
          SELECT 1
          FROM dbo.section_teachers AS st
          WHERE st.section_id = cc.section_id
            AND st.active = 1
            AND st.user_id = TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
      )
  )
GROUP BY
    cc.school_id,
    sc.name,
    cc.section_id,
    cc.service_date,
    cc.choice_type,
    COALESCE(mc.short_code, N'HOME') COLLATE DATABASE_DEFAULT,
    COALESCE(mc.option_label, N'Brought from home') COLLATE DATABASE_DEFAULT;
GO

-- 4. Append-only operational double-entry ledger transactions (ZERO eligibility labels).
CREATE VIEW reporting_cafeteria.ledger_transactions_v
AS
SELECT
    t.id AS transaction_id,
    t.account_id,
    a.account_type,
    a.student_id,
    COALESCE(st.school_id, a.school_id) AS school_id,
    t.entry_type,
    t.amount_cents,
    t.amount_dollars,
    t.balance_after_cents,
    t.balance_after_dollars,
    t.sale_id,
    t.shift_id,
    t.external_ref,
    t.memo,
    t.created_at
FROM dbo.cafeteria_ledger_transactions AS t
JOIN dbo.cafeteria_accounts AS a ON a.id = t.account_id
LEFT JOIN dbo.students AS st ON st.id = a.student_id
WHERE EXISTS (SELECT 1 FROM dbo.district_modules WHERE module_key = N'cafeteria' AND enabled = 1)
  AND EXISTS (SELECT 1 FROM dbo.cafeteria_district_settings WHERE id = 1 AND pos_enabled = 1)
  AND (
      (a.student_id IS NOT NULL AND EXISTS (SELECT 1 FROM sis_internal.student_has_cafeteria_reach(a.student_id, N'operational')))
      OR (a.student_id IS NULL AND EXISTS (SELECT 1 FROM sis_internal.school_has_cafeteria_perm(a.school_id, N'cafeteria.accounts_view')))
  );
GO

-- 5. Cashier shift closeouts & variance reconciliation.
CREATE VIEW reporting_cafeteria.shift_closeouts_v
AS
SELECT
    s.id AS shift_id,
    s.school_id,
    sc.name AS school_name,
    s.terminal_label,
    s.service_date,
    s.meal_period,
    s.cashier_user_id,
    u.display_name AS cashier_name,
    s.opening_float_cents,
    s.expected_cash_cents,
    s.expected_check_cents,
    s.counted_cash_cents,
    s.counted_check_cents,
    s.variance_cents,
    s.status,
    s.opened_at,
    s.closed_at,
    s.verified_at
FROM dbo.cafeteria_pos_shifts AS s
JOIN dbo.schools AS sc ON sc.id = s.school_id
JOIN dbo.users AS u ON u.id = s.cashier_user_id
WHERE EXISTS (SELECT 1 FROM dbo.district_modules WHERE module_key = N'cafeteria' AND enabled = 1)
  AND EXISTS (SELECT 1 FROM dbo.cafeteria_district_settings WHERE id = 1 AND pos_enabled = 1)
  AND (
      EXISTS (SELECT 1 FROM sis_internal.school_has_cafeteria_perm(s.school_id, N'cafeteria.accounts_view'))
      OR EXISTS (SELECT 1 FROM sis_internal.school_has_cafeteria_perm(s.school_id, N'cafeteria.claims_and_gl'))
  );
GO

-- 6. Certified & draft monthly USDA/MDE aggregate claims (building aggregates only; ZERO student rows).
CREATE VIEW reporting_cafeteria.monthly_claims_v
AS
SELECT
    c.id AS claim_id,
    c.school_year_id,
    c.school_id,
    sc.name AS school_name,
    c.claim_year,
    c.claim_month,
    c.meal_program_mode,
    c.operating_days,
    c.estimated_federal_reimb_dollars,
    c.estimated_state_reimb_dollars,
    c.edit_check_warning_count,
    c.status,
    c.certified_at,
    c.retain_until_date
FROM dbo.cafeteria_monthly_claims AS c
JOIN dbo.schools AS sc ON sc.id = c.school_id
WHERE EXISTS (SELECT 1 FROM dbo.district_modules WHERE module_key = N'cafeteria' AND enabled = 1)
  AND EXISTS (SELECT 1 FROM dbo.cafeteria_district_settings WHERE id = 1 AND pos_enabled = 1)
  AND EXISTS (SELECT 1 FROM sis_internal.school_has_cafeteria_perm(c.school_id, N'cafeteria.claims_and_gl'));
GO

-- 7. Daily Attendance-vs-Meals edit checks (V007 daily_attendances UNION host attendance_records).
CREATE VIEW reporting_cafeteria.edit_checks_v
AS
WITH daily_meals AS (
    SELECT
        s.school_id,
        s.service_date,
        s.meal_period,
        COUNT(*) AS reimbursable_meals_claimed
    FROM dbo.cafeteria_pos_sales AS s
    WHERE s.status = N'completed'
      AND s.contains_reimbursable_meal = 1
      AND s.claiming_tier_snapshot NOT IN (N'adult', N'guest')
    GROUP BY s.school_id, s.service_date, s.meal_period
),
daily_present AS (
    SELECT
        p.school_id,
        p.attendance_date,
        COUNT(DISTINCT p.student_id) AS students_present
    FROM (
        SELECT da.home_school_id AS school_id, da.attendance_date, da.student_id
        FROM dbo.daily_attendances AS da
        WHERE da.daily_status IN (N'present', N'half_day_present', N'tardy')
        UNION
        SELECT ar.school_id, ar.attendance_date, ar.student_id
        FROM dbo.attendance_records AS ar
        JOIN dbo.attendance_codes AS ac ON ac.id = ar.attendance_code_id
        WHERE ac.counts_as_present = 1
    ) AS p
    GROUP BY p.school_id, p.attendance_date
)
SELECT
    m.school_id,
    sc.name AS school_name,
    m.service_date,
    m.meal_period,
    m.reimbursable_meals_claimed,
    COALESCE(p.students_present, 0) AS students_present,
    CASE
        WHEN COALESCE(p.students_present, 0) = 0 THEN N'attendance_unrecorded'
        WHEN m.reimbursable_meals_claimed > p.students_present THEN N'exceeds_present'
        ELSE N'ok'
    END AS edit_check_status
FROM daily_meals AS m
JOIN dbo.schools AS sc ON sc.id = m.school_id
LEFT JOIN daily_present AS p
       ON p.school_id = m.school_id AND p.attendance_date = m.service_date
WHERE EXISTS (SELECT 1 FROM dbo.district_modules WHERE module_key = N'cafeteria' AND enabled = 1)
  AND EXISTS (SELECT 1 FROM dbo.cafeteria_district_settings WHERE id = 1 AND pos_enabled = 1)
  AND EXISTS (SELECT 1 FROM sis_internal.school_has_cafeteria_perm(m.school_id, N'cafeteria.claims_and_gl'));
GO

-- 8. Aggregate CEP ISP summary (ISP x 1.6, n < 10 suppression for non-Tier-3 roles; active in eligibility_only too!).
CREATE VIEW reporting_cafeteria.cep_summary_v
AS
WITH school_stats AS (
    SELECT
        sy.id AS school_year_id,
        sy.name AS school_year_name,
        sc.id AS school_id,
        sc.name AS school_name,
        COUNT(DISTINCT e.student_id) AS enrolled_students,
        COUNT(DISTINCT CASE WHEN ce.is_cep_identified = 1 THEN e.student_id END) AS identified_students
    FROM dbo.school_years AS sy
    JOIN dbo.enrollments AS e ON e.school_year_id = sy.id AND e.is_primary = 1 AND e.end_date IS NULL
    JOIN dbo.schools AS sc ON sc.id = e.school_id
    LEFT JOIN dbo.cafeteria_student_eligibility AS ce
           ON ce.student_id = e.student_id
          AND ce.school_year_id = sy.id
          AND ce.active = 1
    WHERE sy.is_current = 1
    GROUP BY sy.id, sy.name, sc.id, sc.name
),
viewer_tier AS (
    SELECT
        CASE WHEN EXISTS (
            SELECT 1
            FROM dbo.user_role_assignments AS ura
            JOIN dbo.role_permissions AS rp ON rp.role_id = ura.role_id
                 AND rp.permission_key = N'cafeteria.eligibility_view_confidential'
            JOIN dbo.users AS u ON u.id = ura.user_id AND u.status = N'active'
            WHERE ura.active = 1
              AND (ura.ended_at IS NULL OR ura.ended_at > SYSUTCDATETIME())
              AND ura.user_id = TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
        ) THEN 1 ELSE 0 END AS is_tier3
)
SELECT
    ss.school_year_id,
    ss.school_year_name,
    ss.school_id,
    ss.school_name,
    ss.enrolled_students,
    CASE WHEN vt.is_tier3 = 1 OR ss.identified_students >= 10 THEN ss.identified_students ELSE NULL END AS identified_students,
    CASE WHEN vt.is_tier3 = 0 AND ss.identified_students < 10 THEN CAST(1 AS BIT) ELSE CAST(0 AS BIT) END AS suppressed_small_n,
    CASE
        WHEN vt.is_tier3 = 0 AND ss.identified_students < 10 THEN NULL
        WHEN ss.enrolled_students = 0 THEN CAST(0.00 AS DECIMAL(5,2))
        ELSE CAST(ROUND((CAST(ss.identified_students AS DECIMAL(10,4)) * 100.0) / CAST(ss.enrolled_students AS DECIMAL(10,4)), 2) AS DECIMAL(5,2))
    END AS isp_pct,
    CASE
        WHEN vt.is_tier3 = 0 AND ss.identified_students < 10 THEN NULL
        WHEN ss.enrolled_students = 0 THEN CAST(0.00 AS DECIMAL(5,2))
        WHEN ROUND(((CAST(ss.identified_students AS DECIMAL(10,4)) * 100.0) / CAST(ss.enrolled_students AS DECIMAL(10,4))) * 1.6, 2) > 100.00
             THEN CAST(100.00 AS DECIMAL(5,2))
        ELSE CAST(ROUND(((CAST(ss.identified_students AS DECIMAL(10,4)) * 100.0) / CAST(ss.enrolled_students AS DECIMAL(10,4))) * 1.6, 2) AS DECIMAL(5,2))
    END AS cep_free_claiming_pct
FROM school_stats AS ss
CROSS JOIN viewer_tier AS vt
WHERE EXISTS (SELECT 1 FROM dbo.district_modules WHERE module_key = N'cafeteria' AND enabled = 1)
  AND EXISTS (SELECT 1 FROM sis_internal.school_has_cafeteria_perm(ss.school_id, N'cafeteria.cep_audit'));
GO

-- 9. Tier-3 USDA 7 CFR 245.6 Restricted Eligibility View (metadata + has_encrypted_application bit ONLY;
--    NEVER plaintext income/case numbers/SSN or raw ciphertext; FAIL-CLOSED 0 rows when sis_ai_mode is set).
CREATE VIEW restricted.cafeteria_eligibility_v
AS
SELECT
    ce.id AS eligibility_id,
    ce.student_id,
    st.sis_id,
    ce.school_year_id,
    ce.eligibility_status,
    ce.basis_code,
    ce.is_carryover,
    ce.carryover_expires_on,
    ce.is_cep_identified,
    ce.effective_from,
    ce.effective_to,
    ce.active,
    CASE WHEN ce.source_application_id IS NOT NULL THEN CAST(1 AS BIT) ELSE CAST(0 AS BIT) END AS has_encrypted_application,
    ce.determined_at
FROM dbo.cafeteria_student_eligibility AS ce
JOIN dbo.students AS st ON st.id = ce.student_id
WHERE EXISTS (SELECT 1 FROM sis_internal.student_has_cafeteria_reach(ce.student_id, N'confidential_eligibility'));
GO

GRANT SELECT ON restricted.cafeteria_eligibility_v TO sis_query;
GO
