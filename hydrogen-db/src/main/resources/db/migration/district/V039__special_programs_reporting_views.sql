-- District database: Ownership-chained reporting views & inline security TVFs for Special Programs Suite (V039).
--
-- Preserves all three V013 views (reporting_plans.active_plans_v, reporting_plans.accommodations_v,
-- restricted.plan_details_v) untouched. Creates schema reporting_sped AUTHORIZATION dbo, three inline
-- security TVFs in sis_internal (DENYed to sis_query), eight operational/compliance reporting_sped.*
-- views, and two fail-closed Tier-3 restricted.* views:
--   * restricted.evaluation_assessments_v (Tier 3A, 0 rows in AI mode, metadata + has_ciphertext only)
--   * restricted.stability_liaison_cases_v (Tier 3B sealed liaison compartment, 0 rows in AI mode,
--     strictly isolated from sped.restricted and all general/SpEd staff roles)
--
-- Strict SQL Server & Hydrogen invariants:
--   * Ownership chaining through dbo only (no database RLS policies).
--   * Exact numeric types only (INT/BIGINT/SMALLINT/TINYINT/DECIMAL).
--   * dbo.district_modules('special_ed') = 1 fail-closed kill-switch on every view.
--   * Explicit COLLATE DATABASE_DEFAULT on cross-table string expressions and UNION ALL projections.

IF SCHEMA_ID(N'reporting_sped') IS NULL
    EXEC(N'CREATE SCHEMA reporting_sped AUTHORIZATION dbo');
GO

GRANT SELECT ON SCHEMA::reporting_sped TO sis_query;
GO

-- ---- A. Inline security TVFs in sis_internal (DENYed to sis_query) ------------------------------------

-- 1. Related-service provider reach on a specific plan (supports reach = 'none' provider role).
CREATE OR ALTER FUNCTION sis_internal.student_has_service_provider_reach(
    @support_plan_id BIGINT,
    @student_id BIGINT
)
RETURNS TABLE
AS
RETURN (
    SELECT 1 AS reached
    FROM dbo.plan_service_providers AS psp
    JOIN dbo.users AS u ON u.id = psp.provider_user_id AND u.status = N'active'
    WHERE EXISTS (SELECT 1 FROM dbo.district_modules WHERE module_key = N'special_ed' AND enabled = 1)
      AND psp.support_plan_id = @support_plan_id
      AND psp.student_id = @student_id
      AND psp.active = 1
      AND psp.starts_on <= CAST(SYSUTCDATETIME() AS DATE)
      AND (psp.ends_on IS NULL OR psp.ends_on >= CAST(SYSUTCDATETIME() AS DATE))
      AND psp.provider_user_id = TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
);
GO

-- 2. Compliance desk reach for referrals, evaluations, MDRs, and deadlines.
CREATE OR ALTER FUNCTION sis_internal.student_has_sped_compliance_reach(
    @student_id BIGINT,
    @school_id BIGINT,
    @support_plan_id BIGINT
)
RETURNS TABLE
AS
RETURN (
    SELECT 1 AS reached
    WHERE EXISTS (SELECT 1 FROM dbo.district_modules WHERE module_key = N'special_ed' AND enabled = 1)
      AND (
          (@support_plan_id IS NOT NULL AND EXISTS (
              SELECT 1 FROM sis_internal.student_has_plan_reach(@support_plan_id, @student_id, N'full_plan')
          ))
          OR (@support_plan_id IS NOT NULL AND EXISTS (
              SELECT 1 FROM sis_internal.student_has_service_provider_reach(@support_plan_id, @student_id)
          ))
          OR EXISTS (
              SELECT 1
              FROM dbo.user_role_assignments AS ura
              JOIN dbo.roles AS r ON r.id = ura.role_id
              JOIN dbo.users AS u ON u.id = ura.user_id AND u.status = N'active'
              JOIN dbo.role_permissions AS rp ON rp.role_id = r.id
                   AND rp.permission_key IN (N'sped.view_plans', N'sped.referrals_manage', N'sped.evaluations_manage', N'sped.mdr_manage')
              WHERE ura.active = 1
                AND (ura.ended_at IS NULL OR ura.ended_at > SYSUTCDATETIME())
                AND ura.user_id = TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
                AND r.reach IN (N'open_enrollments', N'all_enrollments')
                AND (ura.school_id IS NULL OR ura.school_id = @school_id)
          )
      )
);
GO

-- 3. Tier-3B Sealed Liaison-Only reach (McKinney-Vento & Foster Care; fail-closed in AI mode).
CREATE OR ALTER FUNCTION sis_internal.student_has_stability_liaison_reach(
    @stability_case_id BIGINT,
    @program_type NVARCHAR(24)
)
RETURNS TABLE
AS
RETURN (
    SELECT 1 AS reached
    WHERE EXISTS (SELECT 1 FROM dbo.district_modules WHERE module_key = N'special_ed' AND enabled = 1)
      AND ISNULL(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_ai_mode') AS NVARCHAR(32)))), N''), N'0') = N'0'
      AND (
          EXISTS (
              SELECT 1
              FROM dbo.user_role_assignments AS ura
              JOIN dbo.roles AS r ON r.id = ura.role_id
              JOIN dbo.users AS u ON u.id = ura.user_id AND u.status = N'active'
              JOIN dbo.role_permissions AS rp ON rp.role_id = r.id
              WHERE ura.active = 1
                AND (ura.ended_at IS NULL OR ura.ended_at > SYSUTCDATETIME())
                AND ura.user_id = TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
                AND (
                    (@program_type = N'mckinney_vento' AND rp.permission_key = N'special_programs.mckinney_vento_liaison')
                    OR (@program_type = N'foster_care' AND rp.permission_key = N'special_programs.foster_care_liaison')
                )
          )
          OR EXISTS (
              SELECT 1
              FROM dbo.student_stability_access_grants AS g
              JOIN dbo.users AS u ON u.id = g.user_id AND u.status = N'active'
              WHERE g.stability_case_id = @stability_case_id
                AND g.revoked_at IS NULL
                AND (g.expires_at IS NULL OR g.expires_at > SYSUTCDATETIME())
                AND g.user_id = TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
          )
      )
);
GO

DENY SELECT ON sis_internal.student_has_service_provider_reach TO sis_query;
DENY SELECT ON sis_internal.student_has_sped_compliance_reach TO sis_query;
DENY SELECT ON sis_internal.student_has_stability_liaison_reach TO sis_query;
GO

-- ---- B. Eight Operational & Compliance Views under reporting_sped -------------------------------------

-- 1. Unified compliance deadline queue (annual reviews, triennials, referrals, evaluations, MDRs; zero clinical notes).
CREATE VIEW reporting_sped.compliance_deadlines_v
AS
SELECT
    q.deadline_type,
    q.entity_id,
    q.support_plan_id,
    q.student_id,
    st.sis_id,
    st.first_name,
    st.last_name,
    q.school_id,
    sc.name AS school_name,
    q.due_on,
    q.status,
    q.owner_user_id,
    DATEDIFF(DAY, CAST(SYSUTCDATETIME() AS DATE), q.due_on) AS days_remaining,
    CAST(CASE
        WHEN DATEDIFF(DAY, CAST(SYSUTCDATETIME() AS DATE), q.due_on) < 0 THEN N'overdue'
        WHEN DATEDIFF(DAY, CAST(SYSUTCDATETIME() AS DATE), q.due_on) <= 30 THEN N'due_30'
        WHEN DATEDIFF(DAY, CAST(SYSUTCDATETIME() AS DATE), q.due_on) <= 60 THEN N'due_60'
        ELSE N'on_track'
    END AS NVARCHAR(16)) COLLATE DATABASE_DEFAULT AS urgency_band
FROM (
    SELECT
        CAST(N'annual_review' AS NVARCHAR(32)) COLLATE DATABASE_DEFAULT AS deadline_type,
        sp.id AS entity_id,
        sp.id AS support_plan_id,
        sp.student_id,
        sp.school_id,
        sp.annual_review_due_on AS due_on,
        CAST(sp.status AS NVARCHAR(32)) COLLATE DATABASE_DEFAULT AS status,
        sp.case_manager_user_id AS owner_user_id
    FROM dbo.support_plans AS sp
    WHERE sp.status = N'active'
      AND sp.plan_type IN (N'iep', N'plan_504')
      AND sp.annual_review_due_on IS NOT NULL

    UNION ALL

    SELECT
        CAST(N'triennial_reeval' AS NVARCHAR(32)) COLLATE DATABASE_DEFAULT AS deadline_type,
        sp.id AS entity_id,
        sp.id AS support_plan_id,
        sp.student_id,
        sp.school_id,
        sp.reeval_due_on AS due_on,
        CAST(sp.status AS NVARCHAR(32)) COLLATE DATABASE_DEFAULT AS status,
        sp.case_manager_user_id AS owner_user_id
    FROM dbo.support_plans AS sp
    WHERE sp.status = N'active'
      AND sp.plan_type IN (N'iep', N'plan_504')
      AND sp.reeval_due_on IS NOT NULL

    UNION ALL

    SELECT
        CAST(N'referral_response' AS NVARCHAR(32)) COLLATE DATABASE_DEFAULT AS deadline_type,
        r.id AS entity_id,
        CAST(NULL AS BIGINT) AS support_plan_id,
        r.student_id,
        r.school_id,
        r.response_due_on AS due_on,
        CAST(r.status AS NVARCHAR(32)) COLLATE DATABASE_DEFAULT AS status,
        r.assigned_user_id AS owner_user_id
    FROM dbo.sped_referrals AS r
    WHERE r.status IN (N'received', N'reed_in_progress', N'consent_requested')

    UNION ALL

    SELECT
        CAST(N'evaluation_due' AS NVARCHAR(32)) COLLATE DATABASE_DEFAULT AS deadline_type,
        e.id AS entity_id,
        e.prior_support_plan_id AS support_plan_id,
        e.student_id,
        e.school_id,
        COALESCE(e.mutually_extended_due_on, e.statutory_due_on) AS due_on,
        CAST(e.status AS NVARCHAR(32)) COLLATE DATABASE_DEFAULT AS status,
        e.lead_evaluator_user_id AS owner_user_id
    FROM dbo.sped_evaluations AS e
    WHERE e.status IN (N'reed_open', N'awaiting_consent', N'assessing', N'met_complete')
      AND COALESCE(e.mutually_extended_due_on, e.statutory_due_on) IS NOT NULL

    UNION ALL

    SELECT
        CAST(N'mdr_due' AS NVARCHAR(32)) COLLATE DATABASE_DEFAULT AS deadline_type,
        m.id AS entity_id,
        m.support_plan_id,
        m.student_id,
        m.school_id,
        m.mdr_due_on AS due_on,
        CAST(m.status AS NVARCHAR(32)) COLLATE DATABASE_DEFAULT AS status,
        m.lead_user_id AS owner_user_id
    FROM dbo.sped_mdr_reviews AS m
    WHERE m.status IN (N'open', N'scheduled')
) AS q
JOIN dbo.students AS st ON st.id = q.student_id
JOIN dbo.schools AS sc ON sc.id = q.school_id
WHERE EXISTS (SELECT 1 FROM sis_internal.student_has_sped_compliance_reach(q.student_id, q.school_id, q.support_plan_id));
GO

-- 2. Child Find referrals & REED/MET evaluation progress (zero sealed clinical report text).
CREATE VIEW reporting_sped.referrals_and_evaluations_v
AS
SELECT
    r.id AS referral_id,
    e.id AS evaluation_id,
    COALESCE(e.student_id, r.student_id) AS student_id,
    st.sis_id,
    st.first_name,
    st.last_name,
    COALESCE(e.school_id, r.school_id) AS school_id,
    sc.name AS school_name,
    COALESCE(e.school_year_id, r.school_year_id) AS school_year_id,
    r.counseling_referral_id,
    CAST(CASE WHEN r.counseling_referral_id IS NOT NULL THEN 1 ELSE 0 END AS BIT) AS from_counseling_mtss,
    r.referral_track,
    r.referral_source,
    r.received_on,
    r.response_due_on,
    r.responded_on,
    r.status AS referral_status,
    e.evaluation_type,
    e.status AS evaluation_status,
    e.reed_completed_on,
    e.clock_basis,
    e.parent_consent_received_on,
    e.statutory_due_on,
    e.mutually_extended_due_on,
    e.met_completed_on,
    e.eligibility_outcome,
    e.next_triennial_due_on,
    e.lead_evaluator_user_id
FROM dbo.sped_referrals AS r
FULL OUTER JOIN dbo.sped_evaluations AS e ON e.referral_id = r.id
JOIN dbo.students AS st ON st.id = COALESCE(e.student_id, r.student_id)
JOIN dbo.schools AS sc ON sc.id = COALESCE(e.school_id, r.school_id)
WHERE EXISTS (
    SELECT 1 FROM sis_internal.student_has_sped_compliance_reach(
        COALESCE(e.student_id, r.student_id),
        COALESCE(e.school_id, r.school_id),
        e.prior_support_plan_id
    )
);
GO

-- 3. IDEA 10-day cumulative discipline removal alerts joined with V014 discipline_actions and latest MDR status.
CREATE VIEW reporting_sped.mdr_removal_alerts_v
AS
SELECT
    rem.student_id,
    st.sis_id,
    st.first_name,
    st.last_name,
    COALESCE(sp.school_id, ev.school_id) AS school_id,
    sc.name AS school_name,
    rem.school_year_id,
    sp.id AS support_plan_id,
    sp.plan_type,
    ev.id AS open_initial_evaluation_id,
    rem.cumulative_removal_days,
    rem.removal_action_count,
    rem.latest_incident_on,
    CAST(CASE WHEN rem.cumulative_removal_days >= cfg.mdr_approaching_removal_days
                   AND rem.cumulative_removal_days < cfg.mdr_trigger_removal_days
              THEN 1 ELSE 0 END AS BIT) AS approaching_10_days,
    CAST(CASE WHEN rem.cumulative_removal_days >= cfg.mdr_trigger_removal_days
              THEN 1 ELSE 0 END AS BIT) AS mdr_required_10_plus,
    CAST(CASE
        WHEN rem.cumulative_removal_days >= cfg.mdr_trigger_removal_days THEN N'mdr_required_10_plus'
        WHEN rem.cumulative_removal_days >= cfg.mdr_approaching_removal_days THEN N'approaching_10_days'
        ELSE N'monitoring'
    END AS NVARCHAR(24)) COLLATE DATABASE_DEFAULT AS alert_band,
    mdr.latest_mdr_id,
    mdr.latest_mdr_status,
    mdr.mdr_due_on,
    mdr.mdr_held_on,
    mdr.is_manifestation
FROM (
    SELECT
        da.student_id,
        di.school_year_id,
        CAST(CASE WHEN SUM(da.removal_days) > 365.00 THEN 365.00 ELSE SUM(da.removal_days) END AS DECIMAL(5,2)) AS cumulative_removal_days,
        COUNT(*) AS removal_action_count,
        MAX(di.occurred_on) AS latest_incident_on
    FROM dbo.discipline_actions AS da
    JOIN dbo.discipline_incidents AS di ON di.id = da.incident_id
    WHERE da.removal_days > 0.00
    GROUP BY da.student_id, di.school_year_id
) AS rem
JOIN dbo.sped_district_settings AS cfg ON cfg.id = 1
OUTER APPLY (
    SELECT TOP (1) p.id, p.school_id, p.plan_type
    FROM dbo.support_plans AS p
    WHERE p.student_id = rem.student_id
      AND p.plan_type IN (N'iep', N'plan_504')
      AND p.status = N'active'
    ORDER BY p.id DESC
) AS sp
OUTER APPLY (
    SELECT TOP (1) e.id, e.school_id
    FROM dbo.sped_evaluations AS e
    WHERE e.student_id = rem.student_id
      AND e.evaluation_type IN (N'initial_iep', N'initial_504')
      AND e.status IN (N'reed_open', N'awaiting_consent', N'assessing', N'met_complete')
    ORDER BY e.id DESC
) AS ev
JOIN dbo.students AS st ON st.id = rem.student_id
JOIN dbo.schools AS sc ON sc.id = COALESCE(sp.school_id, ev.school_id)
OUTER APPLY (
    SELECT TOP (1)
        m.id AS latest_mdr_id,
        m.status AS latest_mdr_status,
        m.mdr_due_on,
        m.mdr_held_on,
        m.is_manifestation
    FROM dbo.sped_mdr_reviews AS m
    WHERE m.student_id = rem.student_id
      AND m.school_year_id = rem.school_year_id
    ORDER BY m.created_at DESC, m.id DESC
) AS mdr
WHERE (sp.id IS NOT NULL OR ev.id IS NOT NULL)
  AND EXISTS (
      SELECT 1 FROM sis_internal.student_has_sped_compliance_reach(
          rem.student_id,
          COALESCE(sp.school_id, ev.school_id),
          sp.id
      )
  );
GO

-- 4. Related-service delivery compliance vs prescribed plan_service_minutes (exact DECIMAL arithmetic).
CREATE VIEW reporting_sped.service_delivery_compliance_v
AS
SELECT
    psm.id AS plan_service_minutes_id,
    psm.support_plan_id,
    sp.student_id,
    st.sis_id,
    st.first_name,
    st.last_name,
    sp.school_id,
    psm.service_type,
    psm.service_category,
    psm.provider_discipline,
    psm.primary_provider_user_id,
    psm.minutes_per_period,
    psm.frequency_unit,
    COALESCE(sd.session_count, 0) AS session_count,
    COALESCE(sd.delivered_minutes, CAST(0.00 AS DECIMAL(9,2))) AS delivered_minutes,
    COALESCE(sd.makeup_owed_minutes, CAST(0.00 AS DECIMAL(9,2))) AS makeup_owed_minutes,
    CASE
        WHEN psm.minutes_per_period <= 0.00 THEN CAST(100.00 AS DECIMAL(5,2))
        WHEN (COALESCE(sd.delivered_minutes, CAST(0.00 AS DECIMAL(9,2))) * CAST(100.00 AS DECIMAL(9,2)) / psm.minutes_per_period) > 999.99
            THEN CAST(999.99 AS DECIMAL(5,2))
        ELSE CAST(ROUND(COALESCE(sd.delivered_minutes, CAST(0.00 AS DECIMAL(9,2))) * CAST(100.00 AS DECIMAL(9,2)) / psm.minutes_per_period, 2) AS DECIMAL(5,2))
    END AS compliance_pct,
    COALESCE(sd.pending_cosign_count, 0) AS pending_cosign_count
FROM dbo.plan_service_minutes AS psm
JOIN dbo.support_plans AS sp ON sp.id = psm.support_plan_id
JOIN dbo.students AS st ON st.id = sp.student_id
OUTER APPLY (
    SELECT
        COUNT(*) AS session_count,
        CAST(COALESCE(SUM(s.delivered_minutes), 0.00) AS DECIMAL(9,2)) AS delivered_minutes,
        CAST(COALESCE(SUM(s.makeup_owed_minutes), 0.00) AS DECIMAL(9,2)) AS makeup_owed_minutes,
        SUM(CASE WHEN s.cosign_status = N'pending_cosign' THEN 1 ELSE 0 END) AS pending_cosign_count
    FROM dbo.sped_service_delivery_sessions AS s
    WHERE s.plan_service_minutes_id = psm.id
      AND s.voided_at IS NULL
) AS sd
WHERE sp.status = N'active'
  AND psm.active = 1
  AND EXISTS (SELECT 1 FROM dbo.district_modules WHERE module_key = N'special_ed' AND enabled = 1)
  AND (
      EXISTS (SELECT 1 FROM sis_internal.student_has_plan_reach(sp.id, sp.student_id, N'full_plan'))
      OR EXISTS (SELECT 1 FROM sis_internal.student_has_service_provider_reach(sp.id, sp.student_id))
  );
GO

-- 5. Periodic IEP goal progress reports & per-goal probe scores synced with dbo.grading_periods.
CREATE VIEW reporting_sped.goal_progress_v
AS
SELECT
    r.id AS progress_report_id,
    r.support_plan_id,
    r.student_id,
    st.sis_id,
    st.first_name,
    st.last_name,
    r.school_id,
    r.grading_period_id,
    gp.code AS grading_period_code,
    r.status AS report_status,
    r.published_to_portal,
    r.published_at,
    r.guardian_viewed_at,
    e.id AS progress_entry_id,
    e.plan_goal_id,
    pg.domain,
    e.progress_code,
    e.probe_score_value,
    e.probe_score_unit,
    e.recorded_by_user_id,
    e.recorded_at
FROM dbo.sped_goal_progress_reports AS r
JOIN dbo.support_plans AS sp ON sp.id = r.support_plan_id
JOIN dbo.students AS st ON st.id = r.student_id
JOIN dbo.grading_periods AS gp ON gp.id = r.grading_period_id
LEFT JOIN dbo.sped_goal_progress_entries AS e ON e.progress_report_id = r.id
LEFT JOIN dbo.plan_goals AS pg ON pg.id = e.plan_goal_id
WHERE EXISTS (SELECT 1 FROM dbo.district_modules WHERE module_key = N'special_ed' AND enabled = 1)
  AND (
      EXISTS (SELECT 1 FROM sis_internal.student_has_plan_reach(sp.id, sp.student_id, N'full_plan'))
      OR EXISTS (SELECT 1 FROM sis_internal.student_has_service_provider_reach(sp.id, sp.student_id))
  );
GO

-- 6. Teacher accommodation read-receipt compliance audit per active plan & actively scheduled teacher.
CREATE VIEW reporting_sped.accommodation_receipts_v
AS
SELECT
    sp.id AS support_plan_id,
    sp.student_id,
    st.sis_id,
    st.first_name,
    st.last_name,
    sp.school_id,
    sec.school_year_id,
    sec.id AS section_id,
    stch.user_id AS teacher_user_id,
    tu.display_name AS teacher_display_name,
    par.plan_revision_sha256,
    CAST(CASE WHEN par.id IS NOT NULL THEN 1 ELSE 0 END AS BIT) AS acknowledged_bit,
    par.acknowledged_at
FROM dbo.support_plans AS sp
JOIN dbo.students AS st ON st.id = sp.student_id
JOIN dbo.student_schedules AS ss
    ON ss.student_id = sp.student_id
   AND ss.status = N'active'
   AND (ss.end_date IS NULL OR ss.end_date >= CAST(SYSUTCDATETIME() AS DATE))
JOIN dbo.sections AS sec
    ON sec.id = ss.section_id
   AND sec.active = 1
JOIN dbo.section_teachers AS stch
    ON stch.section_id = sec.id
   AND stch.active = 1
   AND (stch.starts_on IS NULL OR stch.starts_on <= CAST(SYSUTCDATETIME() AS DATE))
   AND (stch.ends_on IS NULL OR stch.ends_on >= CAST(SYSUTCDATETIME() AS DATE))
JOIN dbo.users AS tu ON tu.id = stch.user_id
OUTER APPLY (
    SELECT TOP (1) r.id, r.plan_revision_sha256, r.acknowledged_at
    FROM dbo.plan_accommodation_receipts AS r
    WHERE r.support_plan_id = sp.id
      AND r.teacher_user_id = stch.user_id
      AND r.school_year_id = sec.school_year_id
    ORDER BY r.acknowledged_at DESC, r.id DESC
) AS par
WHERE sp.status = N'active'
  AND EXISTS (SELECT 1 FROM dbo.district_modules WHERE module_key = N'special_ed' AND enabled = 1)
  AND EXISTS (SELECT 1 FROM sis_internal.student_has_plan_reach(sp.id, sp.student_id, N'full_plan'));
GO

-- 7. Michigan SBS / Medicaid claim staging batches & lines (strictly gated on sped.medicaid_billing; zero clinical narrative).
CREATE VIEW reporting_sped.medicaid_sbs_claims_v
AS
SELECT
    b.id AS batch_id,
    b.school_year_id,
    b.batch_code,
    b.export_format,
    b.service_from_date,
    b.service_to_date,
    b.status AS batch_status,
    b.line_count,
    b.total_units,
    b.payload_sha256_hex,
    b.finalized_at,
    l.id AS claim_line_id,
    l.service_delivery_session_id,
    l.student_id,
    st.sis_id,
    l.service_date,
    l.cpt_hcpcs_code,
    l.icd10_code,
    l.service_units,
    l.rendering_provider_user_id,
    l.rendering_provider_npi,
    l.supervising_provider_user_id,
    l.supervising_provider_npi,
    l.finalized
FROM dbo.sped_medicaid_claim_batches AS b
LEFT JOIN dbo.sped_medicaid_claim_lines AS l ON l.batch_id = b.id
LEFT JOIN dbo.students AS st ON st.id = l.student_id
WHERE EXISTS (SELECT 1 FROM dbo.district_modules WHERE module_key = N'special_ed' AND enabled = 1)
  AND EXISTS (
      SELECT 1
      FROM dbo.user_role_assignments AS ura
      JOIN dbo.roles AS r ON r.id = ura.role_id
      JOIN dbo.users AS u ON u.id = ura.user_id AND u.status = N'active'
      JOIN dbo.role_permissions AS rp ON rp.role_id = r.id
           AND rp.permission_key = N'sped.medicaid_billing'
      WHERE ura.active = 1
        AND (ura.ended_at IS NULL OR ura.ended_at > SYSUTCDATETIME())
        AND ura.user_id = TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
        AND (
            l.student_id IS NULL
            OR r.reach = N'all_enrollments'
            OR EXISTS (
                SELECT 1
                FROM dbo.enrollments AS e
                WHERE e.student_id = l.student_id
                  AND (ura.school_id IS NULL OR e.school_id = ura.school_id)
                  AND e.end_date IS NULL
            )
        )
  );
GO

-- 8. Phase 3 English Learner & Gifted ALP / Title I metadata (ZERO McKinney-Vento or Foster Care rows).
CREATE VIEW reporting_sped.el_and_programs_v
AS
SELECT
    CAST(N'el_profile' AS NVARCHAR(24)) COLLATE DATABASE_DEFAULT AS record_kind,
    el.id AS record_id,
    el.student_id,
    st.sis_id,
    st.first_name,
    st.last_name,
    el.school_id,
    sc.name AS school_name,
    CAST(NULL AS BIGINT) AS school_year_id,
    CAST(N'el' AS NVARCHAR(32)) COLLATE DATABASE_DEFAULT AS program_code,
    CAST(el.el_status AS NVARCHAR(24)) COLLATE DATABASE_DEFAULT AS status,
    CAST(el.home_language_code AS NVARCHAR(16)) COLLATE DATABASE_DEFAULT AS home_language_code,
    el.wida_composite_score,
    el.flep_monitoring_year,
    CAST(NULL AS NVARCHAR(120)) COLLATE DATABASE_DEFAULT AS area_or_focus,
    el.linked_el_plan_id AS linked_support_plan_id,
    el.updated_at
FROM dbo.student_el_profiles AS el
JOIN dbo.students AS st ON st.id = el.student_id
JOIN dbo.schools AS sc ON sc.id = el.school_id
WHERE EXISTS (SELECT 1 FROM dbo.district_modules WHERE module_key = N'special_ed' AND enabled = 1)
  AND EXISTS (
      SELECT 1
      FROM dbo.user_role_assignments AS ura
      JOIN dbo.roles AS r ON r.id = ura.role_id
      JOIN dbo.users AS u ON u.id = ura.user_id AND u.status = N'active'
      JOIN dbo.role_permissions AS rp ON rp.role_id = r.id
           AND rp.permission_key = N'special_programs.el_manage'
      WHERE ura.active = 1
        AND (ura.ended_at IS NULL OR ura.ended_at > SYSUTCDATETIME())
        AND ura.user_id = TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
        AND (ura.school_id IS NULL OR ura.school_id = el.school_id)
  )

UNION ALL

SELECT
    CAST(N'program_enrollment' AS NVARCHAR(24)) COLLATE DATABASE_DEFAULT AS record_kind,
    pe.id AS record_id,
    pe.student_id,
    st.sis_id,
    st.first_name,
    st.last_name,
    pe.school_id,
    sc.name AS school_name,
    pe.school_year_id,
    CAST(pe.program_code AS NVARCHAR(32)) COLLATE DATABASE_DEFAULT AS program_code,
    CAST(pe.status AS NVARCHAR(24)) COLLATE DATABASE_DEFAULT AS status,
    CAST(NULL AS NVARCHAR(16)) COLLATE DATABASE_DEFAULT AS home_language_code,
    CAST(NULL AS DECIMAL(4,2)) AS wida_composite_score,
    CAST(NULL AS TINYINT) AS flep_monitoring_year,
    CAST(pe.area_or_focus AS NVARCHAR(120)) COLLATE DATABASE_DEFAULT AS area_or_focus,
    pe.linked_support_plan_id,
    pe.updated_at
FROM dbo.student_program_enrollments AS pe
JOIN dbo.students AS st ON st.id = pe.student_id
JOIN dbo.schools AS sc ON sc.id = pe.school_id
WHERE EXISTS (SELECT 1 FROM dbo.district_modules WHERE module_key = N'special_ed' AND enabled = 1)
  AND EXISTS (
      SELECT 1
      FROM dbo.user_role_assignments AS ura
      JOIN dbo.roles AS r ON r.id = ura.role_id
      JOIN dbo.users AS u ON u.id = ura.user_id AND u.status = N'active'
      JOIN dbo.role_permissions AS rp ON rp.role_id = r.id
           AND rp.permission_key = N'special_programs.gifted_title_i'
      WHERE ura.active = 1
        AND (ura.ended_at IS NULL OR ura.ended_at > SYSUTCDATETIME())
        AND ura.user_id = TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
        AND (ura.school_id IS NULL OR ura.school_id = pe.school_id)
  );
GO

-- ---- C. Two Fail-Closed Tier-3 Views under restricted (0 rows in AI mode; metadata + has_ciphertext) --

-- 9. Tier-3A Evaluation assessment metadata ONLY (never plaintext or raw ciphertext; 0 rows when sis_ai_mode = 1).
CREATE VIEW restricted.evaluation_assessments_v
AS
SELECT
    a.id AS assessment_id,
    a.evaluation_id,
    a.student_id,
    st.sis_id,
    st.first_name,
    st.last_name,
    ev.school_id,
    a.domain,
    a.instrument_name,
    a.evaluator_user_id,
    a.administered_on,
    a.status,
    a.is_tier3_sealed,
    a.kek_version,
    CAST(CASE WHEN a.report_ciphertext IS NOT NULL AND LEN(a.report_ciphertext) > 0 THEN 1 ELSE 0 END AS BIT) AS has_ciphertext,
    a.created_at,
    a.updated_at
FROM dbo.sped_evaluation_assessments AS a
JOIN dbo.sped_evaluations AS ev ON ev.id = a.evaluation_id
JOIN dbo.students AS st ON st.id = a.student_id
WHERE EXISTS (SELECT 1 FROM dbo.district_modules WHERE module_key = N'special_ed' AND enabled = 1)
  AND ISNULL(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_ai_mode') AS NVARCHAR(32)))), N''), N'0') = N'0'
  AND (
      (ev.prior_support_plan_id IS NOT NULL AND EXISTS (
          SELECT 1 FROM sis_internal.student_has_plan_reach(ev.prior_support_plan_id, a.student_id, N'clinical_notes')
      ))
      OR EXISTS (
          SELECT 1
          FROM dbo.plan_access_grants AS pag
          JOIN dbo.support_plans AS sp ON sp.id = pag.support_plan_id
          JOIN dbo.users AS u ON u.id = pag.user_id AND u.status = N'active'
          WHERE sp.student_id = a.student_id
            AND pag.grant_level = N'clinical_notes'
            AND pag.revoked_at IS NULL
            AND pag.user_id = TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
      )
      OR EXISTS (
          SELECT 1
          FROM dbo.user_role_assignments AS ura
          JOIN dbo.roles AS r ON r.id = ura.role_id
          JOIN dbo.users AS u ON u.id = ura.user_id AND u.status = N'active'
          JOIN dbo.role_permissions AS rp ON rp.role_id = r.id
               AND rp.permission_key = N'sped.restricted'
          WHERE ura.active = 1
            AND (ura.ended_at IS NULL OR ura.ended_at > SYSUTCDATETIME())
            AND ura.user_id = TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
            AND (
                (
                    r.reach IN (N'open_enrollments', N'all_enrollments')
                    AND EXISTS (
                        SELECT 1
                        FROM dbo.enrollments AS e
                        WHERE e.student_id = a.student_id
                          AND (ura.school_id IS NULL OR (e.school_id = ura.school_id AND e.is_primary = 1))
                          AND (r.reach = N'all_enrollments' OR e.end_date IS NULL)
                    )
                )
                OR (
                    r.reach IN (N'iep_caseload', N'caseload')
                    AND EXISTS (
                        SELECT 1
                        FROM dbo.support_plans AS sp
                        WHERE sp.student_id = a.student_id
                          AND sp.status <> N'exited'
                          AND sp.case_manager_user_id = ura.user_id
                          AND (ura.school_id IS NULL OR sp.school_id = ura.school_id)
                    )
                )
            )
      )
  );
GO

-- 10. Tier-3B Sealed Liaison-Only McKinney-Vento & Foster Care metadata ONLY (0 rows when sis_ai_mode = 1).
CREATE VIEW restricted.stability_liaison_cases_v
AS
SELECT
    sc.id AS stability_case_id,
    sc.student_id,
    st.sis_id,
    st.first_name,
    st.last_name,
    sc.school_year_id,
    sc.program_type,
    sc.status,
    sc.identified_on,
    sc.exited_on,
    sc.nighttime_residence_code,
    sc.unaccompanied_youth,
    sc.school_of_origin_id,
    sch.name AS school_of_origin_name,
    sc.best_interest_determined_on,
    sc.liaison_user_id,
    sc.kek_version,
    CAST(CASE WHEN sc.notes_ciphertext IS NOT NULL AND LEN(sc.notes_ciphertext) > 0 THEN 1 ELSE 0 END AS BIT) AS has_ciphertext,
    sc.created_at,
    sc.updated_at
FROM dbo.student_stability_cases AS sc
JOIN dbo.students AS st ON st.id = sc.student_id
JOIN dbo.schools AS sch ON sch.id = sc.school_of_origin_id
WHERE EXISTS (SELECT 1 FROM sis_internal.student_has_stability_liaison_reach(sc.id, sc.program_type));
GO

GRANT SELECT ON restricted.evaluation_assessments_v TO sis_query;
GRANT SELECT ON restricted.stability_liaison_cases_v TO sis_query;
GO
