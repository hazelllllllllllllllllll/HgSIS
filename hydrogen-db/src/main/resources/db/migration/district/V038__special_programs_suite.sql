-- District database: Unified Special Programs Suite (V038).
--
-- Expands V012 Special Education (IEP & 504) cleanly with zero breaking changes to V012-V037,
-- adding full IDEA Part B IEP / Section 504 compliance lifecycle, related-service delivery capture,
-- periodic goal progress reports, teacher accommodation read-receipts, Michigan SBS/Medicaid
-- local 837P staging, and Phase 3 multi-program tables (EL/WIDA, Gifted ALP / Title I, and
-- Tier-3B sealed McKinney-Vento & Foster Care liaison compartment).
--
-- Strict SQL Server & Hydrogen invariants:
--   * BIGINT IDENTITY(1,1) PKs everywhere (except singleton dbo.sped_district_settings TINYINT id = 1).
--   * DATETIME2(3) UTC timestamps; exact numeric types only (INT/BIGINT/SMALLINT/TINYINT/DECIMAL).
--   * ON DELETE NO ACTION on every foreign key.
--   * Application-layer scoping + ownership-chained reporting_sped.* and restricted.* views in V039.
--   * Append-only THROW 51022 triggers on finalized PWNs, consent signatures, and finalized Medicaid batches/lines.
--   * Set-based audit triggers into dbo.record_changes (SHA-256 hash ONLY on ciphertext columns).
--   * Explicit DENY SELECT, INSERT, UPDATE, DELETE on all 24 new base tables to sis_query.

-- ---- A. District module check, built-in roles & 19 permissions (sort_order 1800-1980) -----------------

IF NOT EXISTS (SELECT 1 FROM dbo.district_modules WHERE module_key = N'special_ed')
    INSERT INTO dbo.district_modules (module_key, enabled) VALUES (N'special_ed', 1);
GO

IF NOT EXISTS (SELECT 1 FROM dbo.roles WHERE role_key = N'related_service_provider')
    INSERT INTO dbo.roles (role_key, name, description, built_in, reach, scope_rule, assignable_by)
    VALUES (
        N'related_service_provider',
        N'Related service provider',
        N'SLP, OT, PT, School Social Worker, Psychologist, or specialist scoped strictly to assigned students and plans.',
        1, N'none', N'either', N'school_admins'
    );

IF NOT EXISTS (SELECT 1 FROM dbo.roles WHERE role_key = N'special_programs_director')
    INSERT INTO dbo.roles (role_key, name, description, built_in, reach, scope_rule, assignable_by)
    VALUES (
        N'special_programs_director',
        N'Special programs director',
        N'District leadership across IEP, Section 504, evaluations, service delivery, Medicaid SBS, EL, and Gifted/Title I.',
        1, N'all_enrollments', N'either', N'district_admins'
    );

IF NOT EXISTS (SELECT 1 FROM dbo.roles WHERE role_key = N'student_stability_liaison')
    INSERT INTO dbo.roles (role_key, name, description, built_in, reach, scope_rule, assignable_by)
    VALUES (
        N'student_stability_liaison',
        N'Student stability liaison',
        N'Designated McKinney-Vento Homeless and Foster Care district liaison with Tier-3B sealed compartment access.',
        1, N'none', N'district_only', N'district_admins'
    );
GO

INSERT INTO dbo.permissions (permission_key, area, label, description, sensitive, default_role_keys, sort_order)
SELECT v.permission_key, v.area, v.label, v.description, v.sensitive, v.default_role_keys, v.sort_order
FROM (VALUES
    (N'sped.referrals_manage', N'IEP & 504', N'Manage Child Find referrals',
     N'Ingest Counseling MTSS or parent/staff Child Find referrals, initiate REED, and track the 10-school-day notice clock.',
     1, N'case_manager,sped_director,special_programs_director,school_admin', 1800),
    (N'sped.evaluations_manage', N'IEP & 504', N'Manage REED, evaluations and MET',
     N'Record REED reviews, evaluation consent, MET assessments, MARSE/504 eligibility determinations, and triennial schedules.',
     1, N'case_manager,sped_director,special_programs_director,related_service_provider', 1810),
    (N'sped.compliance_notices', N'IEP & 504', N'Meetings, PWN and safeguards',
     N'Schedule IEP/504/REED/MET/MDR meetings, record written excusals, finalize Prior Written Notices, and log Procedural Safeguards.',
     1, N'case_manager,sped_director,special_programs_director,counselor,school_admin', 1820),
    (N'sped.mdr_manage', N'IEP & 504', N'Manage FBA/BIP and IDEA MDR',
     N'Manage Functional Behavioral Assessments, Behavior Intervention Plans, 10-day removal MDRs, and IAES placements.',
     1, N'case_manager,sped_director,special_programs_director,school_admin', 1830),
    (N'sped.service_delivery', N'IEP & 504', N'Log related-service delivery',
     N'Log individual and group related-service sessions, makeup minutes, and missed-session reasons for assigned plans.',
     0, N'related_service_provider,case_manager,sped_director,special_programs_director,school_nurse', 1840),
    (N'sped.service_cosign', N'IEP & 504', N'Clinical supervisor co-sign',
     N'Review and co-sign related-service sessions logged by supervised providers (CFY-SLP, COTA, PTA, LLMSW).',
     1, N'sped_director,special_programs_director', 1850),
    (N'sped.progress_manage', N'IEP & 504', N'Enter IEP goal progress',
     N'Enter periodic grading-period IEP goal progress ratings, benchmark updates, and measurement probes.',
     0, N'case_manager,related_service_provider,sped_director,special_programs_director', 1860),
    (N'sped.progress_publish', N'IEP & 504', N'Publish IEP progress reports',
     N'Batch-publish finalized grading-period IEP goal progress reports to the family portal and print packets.',
     1, N'case_manager,sped_director,special_programs_director', 1870),
    (N'sped.accommodations_ack', N'IEP & 504', N'Acknowledge student accommodations',
     N'Record one-click teacher and staff read-receipt acknowledgments for assigned students'' Tier-1 accommodations.',
     0, N'teacher,school_admin,case_manager,related_service_provider,counselor,school_nurse', 1880),
    (N'sped.medicaid_billing', N'IEP & 504', N'Michigan SBS / Medicaid staging',
     N'Manage Medicaid billing consent, review ICD-10/CPT-HCPCS claim lines, and export immutable local 837P staging batches.',
     1, N'sped_director,special_programs_director,district_admin', 1890),
    (N'sped.settings_manage', N'Staff & district', N'Manage Special Programs settings',
     N'Configure Special Programs compliance warning thresholds, portal e-signature rules, Medicaid NPI settings, and program toggles.',
     1, N'sped_director,special_programs_director,district_admin', 1900),
    (N'special_programs.el_manage', N'Special Programs', N'Manage English Learners (EL/WIDA)',
     N'Manage Home Language Surveys, WIDA ACCESS scores, EL plans, Title III parent notices, and 4-year FLEP monitoring.',
     0, N'special_programs_director,school_admin,district_admin,counselor', 1910),
    (N'special_programs.gifted_title_i', N'Special Programs', N'Manage Gifted ALP & Title I',
     N'Manage Gifted and Talented Advanced Learning Plans and Title I Targeted Assistance records.',
     0, N'special_programs_director,school_admin,district_admin,counselor', 1920),
    (N'special_programs.mckinney_vento_liaison', N'Special Programs', N'McKinney-Vento Homeless liaison (Sealed)',
     N'Tier-3B sealed access: manage confidential McKinney-Vento Homeless cases, school-of-origin determinations, and encrypted notes.',
     1, N'student_stability_liaison', 1930),
    (N'special_programs.foster_care_liaison', N'Special Programs', N'Foster Care liaison (Sealed)',
     N'Tier-3B sealed access: manage confidential Foster Care cases, best-interest determinations, and encrypted notes.',
     1, N'student_stability_liaison', 1940),
    (N'todos.sped_eval_deadlines', N'To-Dos', N'Receives "Referral, eval & consent deadlines"',
     N'Alerts staff to 10-school-day referral notices, 30-school-day evaluation deadlines, and unsigned PWN or consent requests.',
     0, N'case_manager,sped_director,special_programs_director,related_service_provider', 1950),
    (N'todos.sped_mdr_alerts', N'To-Dos', N'Receives "IDEA 10-day MDR removal alerts"',
     N'Alerts case managers, directors, and principals when cumulative discipline removals approach or reach 10 school days.',
     0, N'case_manager,sped_director,special_programs_director,school_admin', 1960),
    (N'todos.sped_service_variance', N'To-Dos', N'Receives "Service minutes & co-sign alerts"',
     N'Alerts providers and directors to related-service delivery shortfalls, makeup minutes owed, and pending clinical co-signs.',
     0, N'related_service_provider,case_manager,sped_director,special_programs_director', 1970),
    (N'todos.sped_progress_and_receipts', N'To-Dos', N'Receives "IEP progress & accommodation receipts"',
     N'Alerts case managers and teachers to overdue grading-period goal progress reports and unacknowledged student accommodations.',
     0, N'case_manager,teacher,sped_director,special_programs_director', 1980)
) AS v (permission_key, area, label, description, sensitive, default_role_keys, sort_order)
WHERE NOT EXISTS (SELECT 1 FROM dbo.permissions AS p WHERE p.permission_key = v.permission_key);

-- Keep default_role_keys in sync for all 19 Special Programs permissions.
UPDATE p
SET p.default_role_keys = v.default_role_keys
FROM dbo.permissions AS p
JOIN (VALUES
    (N'sped.referrals_manage',                  N'case_manager,sped_director,special_programs_director,school_admin'),
    (N'sped.evaluations_manage',                N'case_manager,sped_director,special_programs_director,related_service_provider'),
    (N'sped.compliance_notices',                N'case_manager,sped_director,special_programs_director,counselor,school_admin'),
    (N'sped.mdr_manage',                        N'case_manager,sped_director,special_programs_director,school_admin'),
    (N'sped.service_delivery',                  N'related_service_provider,case_manager,sped_director,special_programs_director,school_nurse'),
    (N'sped.service_cosign',                    N'sped_director,special_programs_director'),
    (N'sped.progress_manage',                   N'case_manager,related_service_provider,sped_director,special_programs_director'),
    (N'sped.progress_publish',                  N'case_manager,sped_director,special_programs_director'),
    (N'sped.accommodations_ack',                N'teacher,school_admin,case_manager,related_service_provider,counselor,school_nurse'),
    (N'sped.medicaid_billing',                  N'sped_director,special_programs_director,district_admin'),
    (N'sped.settings_manage',                   N'sped_director,special_programs_director,district_admin'),
    (N'special_programs.el_manage',             N'special_programs_director,school_admin,district_admin,counselor'),
    (N'special_programs.gifted_title_i',        N'special_programs_director,school_admin,district_admin,counselor'),
    (N'special_programs.mckinney_vento_liaison', N'student_stability_liaison'),
    (N'special_programs.foster_care_liaison',   N'student_stability_liaison'),
    (N'todos.sped_eval_deadlines',              N'case_manager,sped_director,special_programs_director,related_service_provider'),
    (N'todos.sped_mdr_alerts',                  N'case_manager,sped_director,special_programs_director,school_admin'),
    (N'todos.sped_service_variance',            N'related_service_provider,case_manager,sped_director,special_programs_director'),
    (N'todos.sped_progress_and_receipts',       N'case_manager,teacher,sped_director,special_programs_director')
) AS v (permission_key, default_role_keys) ON v.permission_key = p.permission_key
WHERE p.default_role_keys <> v.default_role_keys;

INSERT INTO dbo.role_permissions (role_id, permission_key)
SELECT r.id, p.permission_key
FROM dbo.permissions AS p
CROSS APPLY STRING_SPLIT(p.default_role_keys, N',') AS d
JOIN dbo.roles AS r
    ON r.role_key COLLATE DATABASE_DEFAULT = LTRIM(RTRIM(d.value)) COLLATE DATABASE_DEFAULT
WHERE p.sort_order BETWEEN 1800 AND 1980
  AND NOT EXISTS (
      SELECT 1 FROM dbo.role_permissions AS rp
      WHERE rp.role_id = r.id AND rp.permission_key = p.permission_key
  );

-- Baseline default_role_keys & role_permissions for new built-in roles (idempotent; preserves V004/V017/V022 defaults)
UPDATE dbo.permissions
SET default_role_keys = CASE
    WHEN LEN(LTRIM(RTRIM(default_role_keys))) = 0 THEN N'special_programs_director'
    ELSE default_role_keys + N',special_programs_director'
END
WHERE permission_key IN (
    N'students.menu', N'students.edit_details', N'sections.view_any', N'transcripts.view_school',
    N'data.query', N'data.transcripts', N'sped.desk', N'sped.view_accommodations',
    N'sped.view_plans', N'sped.manage_iep', N'sped.manage_504', N'sped.restricted',
    N'sped.import', N'todos.iep_review_due', N'todos.reeval_due', N'health.view_safety_alerts'
)
  AND CHARINDEX(N',special_programs_director,', N',' + default_role_keys + N',') = 0;

UPDATE dbo.permissions
SET default_role_keys = CASE
    WHEN LEN(LTRIM(RTRIM(default_role_keys))) = 0 THEN N'related_service_provider'
    ELSE default_role_keys + N',related_service_provider'
END
WHERE permission_key IN (
    N'sped.desk', N'sped.view_accommodations', N'health.view_safety_alerts', N'data.query'
)
  AND CHARINDEX(N',related_service_provider,', N',' + default_role_keys + N',') = 0;

UPDATE dbo.permissions
SET default_role_keys = CASE
    WHEN LEN(LTRIM(RTRIM(default_role_keys))) = 0 THEN N'student_stability_liaison'
    ELSE default_role_keys + N',student_stability_liaison'
END
WHERE permission_key IN (
    N'students.menu', N'data.query', N'transportation.confidential_eligible'
)
  AND CHARINDEX(N',student_stability_liaison,', N',' + default_role_keys + N',') = 0;

INSERT INTO dbo.role_permissions (role_id, permission_key)
SELECT r.id, p.permission_key
FROM dbo.roles AS r
JOIN dbo.permissions AS p ON (
    (r.role_key = N'special_programs_director' AND p.permission_key IN (
        N'students.menu', N'students.edit_details', N'sections.view_any', N'transcripts.view_school',
        N'data.query', N'data.transcripts', N'sped.desk', N'sped.view_accommodations',
        N'sped.view_plans', N'sped.manage_iep', N'sped.manage_504', N'sped.restricted',
        N'sped.import', N'todos.iep_review_due', N'todos.reeval_due', N'health.view_safety_alerts'
    ))
    OR (r.role_key = N'related_service_provider' AND p.permission_key IN (
        N'sped.desk', N'sped.view_accommodations', N'health.view_safety_alerts', N'data.query'
    ))
    OR (r.role_key = N'student_stability_liaison' AND p.permission_key IN (
        N'students.menu', N'data.query', N'transportation.confidential_eligible'
    ))
)
WHERE NOT EXISTS (
    SELECT 1 FROM dbo.role_permissions AS rp
    WHERE rp.role_id = r.id AND rp.permission_key = p.permission_key
);
GO

-- ---- B. Expand-only alterations to existing V012 tables -----------------------------------------------
-- Zero dropped columns; V022's dbo.support_plans.specialized_transportation_required is preserved intact.

-- 1. Expand dbo.support_plans for full structured IEP/504 + Phase 3 non-confidential plans
IF EXISTS (
    SELECT 1 FROM sys.check_constraints
    WHERE name = N'ck_support_plans_type' AND parent_object_id = OBJECT_ID(N'dbo.support_plans')
)
    ALTER TABLE dbo.support_plans DROP CONSTRAINT ck_support_plans_type;
GO

IF COL_LENGTH(N'dbo.support_plans', N'school_year_id') IS NULL
    ALTER TABLE dbo.support_plans ADD school_year_id BIGINT NULL;
IF COL_LENGTH(N'dbo.support_plans', N'program_referral_id') IS NULL
    ALTER TABLE dbo.support_plans ADD program_referral_id BIGINT NULL;
IF COL_LENGTH(N'dbo.support_plans', N'eligibility_evaluation_id') IS NULL
    ALTER TABLE dbo.support_plans ADD eligibility_evaluation_id BIGINT NULL;
IF COL_LENGTH(N'dbo.support_plans', N'supersedes_plan_id') IS NULL
    ALTER TABLE dbo.support_plans ADD supersedes_plan_id BIGINT NULL;
IF COL_LENGTH(N'dbo.support_plans', N'secondary_disability_codes_json') IS NULL
    ALTER TABLE dbo.support_plans ADD secondary_disability_codes_json NVARCHAR(500) NOT NULL CONSTRAINT df_support_plans_sec_dis DEFAULT N'[]';
IF COL_LENGTH(N'dbo.support_plans', N'lre_gen_ed_pct') IS NULL
    ALTER TABLE dbo.support_plans ADD lre_gen_ed_pct DECIMAL(5,2) NULL;
IF COL_LENGTH(N'dbo.support_plans', N'esy_required') IS NULL
    ALTER TABLE dbo.support_plans ADD esy_required BIT NOT NULL CONSTRAINT df_support_plans_esy DEFAULT 0;
IF COL_LENGTH(N'dbo.support_plans', N'esy_rationale') IS NULL
    ALTER TABLE dbo.support_plans ADD esy_rationale NVARCHAR(1000) NULL;
IF COL_LENGTH(N'dbo.support_plans', N'plaafp_academic') IS NULL
    ALTER TABLE dbo.support_plans ADD plaafp_academic NVARCHAR(MAX) NULL;
IF COL_LENGTH(N'dbo.support_plans', N'plaafp_functional') IS NULL
    ALTER TABLE dbo.support_plans ADD plaafp_functional NVARCHAR(MAX) NULL;
IF COL_LENGTH(N'dbo.support_plans', N'plaafp_parent_input') IS NULL
    ALTER TABLE dbo.support_plans ADD plaafp_parent_input NVARCHAR(2000) NULL;
IF COL_LENGTH(N'dbo.support_plans', N'plaafp_student_strengths') IS NULL
    ALTER TABLE dbo.support_plans ADD plaafp_student_strengths NVARCHAR(2000) NULL;
IF COL_LENGTH(N'dbo.support_plans', N'special_factors_json') IS NULL
    ALTER TABLE dbo.support_plans ADD special_factors_json NVARCHAR(MAX) NOT NULL CONSTRAINT df_support_plans_spec_factors DEFAULT N'{}';
IF COL_LENGTH(N'dbo.support_plans', N'supplementary_aids_json') IS NULL
    ALTER TABLE dbo.support_plans ADD supplementary_aids_json NVARCHAR(MAX) NOT NULL CONSTRAINT df_support_plans_supp_aids DEFAULT N'[]';
IF COL_LENGTH(N'dbo.support_plans', N'state_assessment_pathway') IS NULL
    ALTER TABLE dbo.support_plans ADD state_assessment_pathway NVARCHAR(40) COLLATE Latin1_General_100_CI_AS NULL;
IF COL_LENGTH(N'dbo.support_plans', N'transition_required') IS NULL
    ALTER TABLE dbo.support_plans ADD transition_required BIT NOT NULL CONSTRAINT df_support_plans_transition DEFAULT 0;
IF COL_LENGTH(N'dbo.support_plans', N'transfer_of_rights_notified_on') IS NULL
    ALTER TABLE dbo.support_plans ADD transfer_of_rights_notified_on DATE NULL;
IF COL_LENGTH(N'dbo.support_plans', N'meeting_held_on') IS NULL
    ALTER TABLE dbo.support_plans ADD meeting_held_on DATE NULL;
IF COL_LENGTH(N'dbo.support_plans', N'initial_iep_date') IS NULL
    ALTER TABLE dbo.support_plans ADD initial_iep_date DATE NULL;
IF COL_LENGTH(N'dbo.support_plans', N'primary_program_service_code') IS NULL
    ALTER TABLE dbo.support_plans ADD primary_program_service_code NVARCHAR(20) COLLATE Latin1_General_100_CI_AS NULL;
IF COL_LENGTH(N'dbo.support_plans', N'exit_reason_code') IS NULL
    ALTER TABLE dbo.support_plans ADD exit_reason_code NVARCHAR(20) COLLATE Latin1_General_100_CI_AS NULL;
IF COL_LENGTH(N'dbo.support_plans', N'exited_on') IS NULL
    ALTER TABLE dbo.support_plans ADD exited_on DATE NULL;
IF COL_LENGTH(N'dbo.support_plans', N'parent_consent_status') IS NULL
    ALTER TABLE dbo.support_plans ADD parent_consent_status NVARCHAR(24) COLLATE Latin1_General_100_CI_AS NOT NULL CONSTRAINT df_support_plans_consent_st DEFAULT N'not_requested';
IF COL_LENGTH(N'dbo.support_plans', N'parent_consented_at') IS NULL
    ALTER TABLE dbo.support_plans ADD parent_consented_at DATETIME2(3) NULL;
IF COL_LENGTH(N'dbo.support_plans', N'row_version') IS NULL
    ALTER TABLE dbo.support_plans ADD row_version ROWVERSION NOT NULL;
GO

ALTER TABLE dbo.support_plans ADD
    CONSTRAINT ck_support_plans_type CHECK (plan_type IN (N'iep', N'plan_504', N'el_plan', N'gifted_alp', N'title_i')),
    CONSTRAINT ck_support_plans_sec_dis_json CHECK (ISJSON(secondary_disability_codes_json) = 1),
    CONSTRAINT ck_support_plans_lre_pct CHECK (lre_gen_ed_pct IS NULL OR (lre_gen_ed_pct >= 0.00 AND lre_gen_ed_pct <= 100.00)),
    CONSTRAINT ck_support_plans_spec_factors_json CHECK (ISJSON(special_factors_json) = 1),
    CONSTRAINT ck_support_plans_supp_aids_json CHECK (ISJSON(supplementary_aids_json) = 1),
    CONSTRAINT ck_support_plans_assess_path CHECK (
        state_assessment_pathway IS NULL OR state_assessment_pathway IN (
            N'standard_without_accomm', N'standard_with_accomm', N'mi_access_functional',
            N'mi_access_supported', N'mi_access_participation', N'exempt_not_tested_grade'
        )
    ),
    CONSTRAINT ck_support_plans_consent_st CHECK (
        parent_consent_status IN (N'not_requested', N'pending', N'consented', N'partial_consent', N'declined', N'waived_annual')
    ),
    CONSTRAINT fk_support_plans_year FOREIGN KEY (school_year_id) REFERENCES dbo.school_years (id) ON DELETE NO ACTION,
    CONSTRAINT fk_support_plans_supersedes FOREIGN KEY (supersedes_plan_id) REFERENCES dbo.support_plans (id) ON DELETE NO ACTION;
GO

-- 2. Expand dbo.plan_accommodations (state-assessment codes + modifications flag)
IF COL_LENGTH(N'dbo.plan_accommodations', N'accommodation_scope') IS NULL
    ALTER TABLE dbo.plan_accommodations ADD accommodation_scope NVARCHAR(24) COLLATE Latin1_General_100_CI_AS NOT NULL CONSTRAINT df_plan_accomm_scope DEFAULT N'classroom';
IF COL_LENGTH(N'dbo.plan_accommodations', N'state_assessment_program') IS NULL
    ALTER TABLE dbo.plan_accommodations ADD state_assessment_program NVARCHAR(24) COLLATE Latin1_General_100_CI_AS NULL;
IF COL_LENGTH(N'dbo.plan_accommodations', N'state_accommodation_code') IS NULL
    ALTER TABLE dbo.plan_accommodations ADD state_accommodation_code NVARCHAR(40) COLLATE Latin1_General_100_CI_AS NULL;
IF COL_LENGTH(N'dbo.plan_accommodations', N'is_modification') IS NULL
    ALTER TABLE dbo.plan_accommodations ADD is_modification BIT NOT NULL CONSTRAINT df_plan_accomm_is_mod DEFAULT 0;
IF COL_LENGTH(N'dbo.plan_accommodations', N'frequency_or_condition') IS NULL
    ALTER TABLE dbo.plan_accommodations ADD frequency_or_condition NVARCHAR(300) NULL;
GO

ALTER TABLE dbo.plan_accommodations ADD
    CONSTRAINT ck_plan_accomm_scope CHECK (accommodation_scope IN (N'classroom', N'district_assessment', N'state_assessment', N'all')),
    CONSTRAINT ck_plan_accomm_program CHECK (
        state_assessment_program IS NULL OR state_assessment_program IN (
            N'm_step', N'sat', N'psat', N'mi_access', N'wida_access', N'act_workkeys', N'nwea', N'other'
        )
    );
GO

-- 3. Expand dbo.plan_goals (standard link, evaluation method, progress reporting schedule)
IF COL_LENGTH(N'dbo.plan_goals', N'goal_number') IS NULL
    ALTER TABLE dbo.plan_goals ADD goal_number SMALLINT NULL;
IF COL_LENGTH(N'dbo.plan_goals', N'reporting_standard_id') IS NULL
    ALTER TABLE dbo.plan_goals ADD reporting_standard_id BIGINT NULL;
IF COL_LENGTH(N'dbo.plan_goals', N'standard_code') IS NULL
    ALTER TABLE dbo.plan_goals ADD standard_code NVARCHAR(64) COLLATE Latin1_General_100_CI_AS NULL;
IF COL_LENGTH(N'dbo.plan_goals', N'evaluation_method') IS NULL
    ALTER TABLE dbo.plan_goals ADD evaluation_method NVARCHAR(300) NULL;
IF COL_LENGTH(N'dbo.plan_goals', N'progress_reporting_schedule') IS NULL
    ALTER TABLE dbo.plan_goals ADD progress_reporting_schedule NVARCHAR(32) COLLATE Latin1_General_100_CI_AS NOT NULL CONSTRAINT df_plan_goals_sched DEFAULT N'each_grading_period';
IF COL_LENGTH(N'dbo.plan_goals', N'responsible_role') IS NULL
    ALTER TABLE dbo.plan_goals ADD responsible_role NVARCHAR(100) NULL;
IF COL_LENGTH(N'dbo.plan_goals', N'sort_order') IS NULL
    ALTER TABLE dbo.plan_goals ADD sort_order INT NOT NULL CONSTRAINT df_plan_goals_sort DEFAULT 0;
GO

ALTER TABLE dbo.plan_goals ADD
    CONSTRAINT fk_plan_goals_standard FOREIGN KEY (reporting_standard_id) REFERENCES dbo.reporting_standards (id) ON DELETE NO ACTION,
    CONSTRAINT ck_plan_goals_sched CHECK (
        progress_reporting_schedule IN (N'each_grading_period', N'quarterly', N'trimester', N'semester', N'monthly')
    );
GO

-- 4. Expand dbo.plan_service_minutes (discipline, assigned provider, date range, Medicaid billability)
IF COL_LENGTH(N'dbo.plan_service_minutes', N'service_category') IS NULL
    ALTER TABLE dbo.plan_service_minutes ADD service_category NVARCHAR(32) COLLATE Latin1_General_100_CI_AS NOT NULL CONSTRAINT df_psm_cat DEFAULT N'related_service';
IF COL_LENGTH(N'dbo.plan_service_minutes', N'provider_discipline') IS NULL
    ALTER TABLE dbo.plan_service_minutes ADD provider_discipline NVARCHAR(32) COLLATE Latin1_General_100_CI_AS NULL;
IF COL_LENGTH(N'dbo.plan_service_minutes', N'primary_provider_user_id') IS NULL
    ALTER TABLE dbo.plan_service_minutes ADD primary_provider_user_id BIGINT NULL;
IF COL_LENGTH(N'dbo.plan_service_minutes', N'starts_on') IS NULL
    ALTER TABLE dbo.plan_service_minutes ADD starts_on DATE NULL;
IF COL_LENGTH(N'dbo.plan_service_minutes', N'ends_on') IS NULL
    ALTER TABLE dbo.plan_service_minutes ADD ends_on DATE NULL;
IF COL_LENGTH(N'dbo.plan_service_minutes', N'is_group_eligible') IS NULL
    ALTER TABLE dbo.plan_service_minutes ADD is_group_eligible BIT NOT NULL CONSTRAINT df_psm_group DEFAULT 1;
IF COL_LENGTH(N'dbo.plan_service_minutes', N'medicaid_billable_candidate') IS NULL
    ALTER TABLE dbo.plan_service_minutes ADD medicaid_billable_candidate BIT NOT NULL CONSTRAINT df_psm_medicaid DEFAULT 0;
IF COL_LENGTH(N'dbo.plan_service_minutes', N'default_cpt_code') IS NULL
    ALTER TABLE dbo.plan_service_minutes ADD default_cpt_code NVARCHAR(16) COLLATE Latin1_General_100_CI_AS NULL;
GO

ALTER TABLE dbo.plan_service_minutes ADD
    CONSTRAINT fk_psm_provider_user FOREIGN KEY (primary_provider_user_id) REFERENCES dbo.users (id) ON DELETE NO ACTION,
    CONSTRAINT ck_psm_cat CHECK (service_category IN (
        N'special_ed_instruction', N'related_service', N'supplementary_aid',
        N'program_modification', N'esy_service', N'nursing_service'
    )),
    CONSTRAINT ck_psm_discipline CHECK (
        provider_discipline IS NULL OR provider_discipline IN (
            N'slp', N'ot', N'pt', N'ssw', N'psych', N'resource', N'nursing',
            N'audiology', N'vision', N'orientation_mobility', N'at_specialist', N'other'
        )
    ),
    CONSTRAINT ck_psm_dates CHECK (ends_on IS NULL OR starts_on IS NULL OR ends_on >= starts_on);
GO

-- 5. Expand dbo.plan_team_members (meeting linkage, IDEA required role, written excusal)
IF COL_LENGTH(N'dbo.plan_team_members', N'meeting_id') IS NULL
    ALTER TABLE dbo.plan_team_members ADD meeting_id BIGINT NULL;
IF COL_LENGTH(N'dbo.plan_team_members', N'idea_required_role') IS NULL
    ALTER TABLE dbo.plan_team_members ADD idea_required_role NVARCHAR(40) COLLATE Latin1_General_100_CI_AS NULL;
IF COL_LENGTH(N'dbo.plan_team_members', N'attendance_status') IS NULL
    ALTER TABLE dbo.plan_team_members ADD attendance_status NVARCHAR(24) COLLATE Latin1_General_100_CI_AS NOT NULL CONSTRAINT df_ptm_att_status DEFAULT N'attended';
IF COL_LENGTH(N'dbo.plan_team_members', N'excusal_written_consent') IS NULL
    ALTER TABLE dbo.plan_team_members ADD excusal_written_consent BIT NOT NULL CONSTRAINT df_ptm_exc_consent DEFAULT 0;
IF COL_LENGTH(N'dbo.plan_team_members', N'excusal_input_submitted') IS NULL
    ALTER TABLE dbo.plan_team_members ADD excusal_input_submitted BIT NOT NULL CONSTRAINT df_ptm_exc_input DEFAULT 0;
IF COL_LENGTH(N'dbo.plan_team_members', N'excusal_reason') IS NULL
    ALTER TABLE dbo.plan_team_members ADD excusal_reason NVARCHAR(500) NULL;
GO

ALTER TABLE dbo.plan_team_members ADD
    CONSTRAINT ck_ptm_idea_role CHECK (
        idea_required_role IS NULL OR idea_required_role IN (
            N'parent_guardian', N'adult_student', N'general_ed_teacher', N'special_ed_teacher',
            N'lea_representative', N'evaluation_interpreter', N'related_service_provider',
            N'transition_agency', N'counselor', N'school_nurse', N'other'
        )
    ),
    CONSTRAINT ck_ptm_att_status CHECK (attendance_status IN (N'invited', N'attended', N'excused_written', N'absent'));
GO

-- 6. Expand dbo.plan_clinical_notes note_type check (preserves all V012 values)
IF EXISTS (
    SELECT 1 FROM sys.check_constraints
    WHERE name = N'ck_plan_clinical_notes_type' AND parent_object_id = OBJECT_ID(N'dbo.plan_clinical_notes')
)
    ALTER TABLE dbo.plan_clinical_notes DROP CONSTRAINT ck_plan_clinical_notes_type;
GO

ALTER TABLE dbo.plan_clinical_notes ADD CONSTRAINT ck_plan_clinical_notes_type CHECK (
    note_type IN (N'psych_eval', N'clinical', N'meeting_notes', N'behavior_plan', N'met_report', N'fba_clinical', N'related_eval')
);
GO

-- ---- C. 24 Unified Special Programs Tables (NO ACTION FKs, exact numeric types) -----------------------

-- 1. Singleton District Special Programs Settings (id = 1)
CREATE TABLE dbo.sped_district_settings (
    id                                TINYINT       NOT NULL CONSTRAINT df_sped_settings_id DEFAULT 1,
    referral_response_school_days     TINYINT       NOT NULL CONSTRAINT df_sped_settings_ref_days DEFAULT 10,
    eval_consent_school_days          TINYINT       NOT NULL CONSTRAINT df_sped_settings_eval_sd DEFAULT 30,
    eval_federal_calendar_days        TINYINT       NOT NULL CONSTRAINT df_sped_settings_eval_cd DEFAULT 60,
    annual_review_warn_days           TINYINT       NOT NULL CONSTRAINT df_sped_settings_ann_warn DEFAULT 30,
    annual_review_early_warn_days     TINYINT       NOT NULL CONSTRAINT df_sped_settings_ann_early DEFAULT 60,
    triennial_warn_days               SMALLINT      NOT NULL CONSTRAINT df_sped_settings_tri_warn DEFAULT 90,
    mdr_approaching_removal_days      DECIMAL(5,2)  NOT NULL CONSTRAINT df_sped_settings_mdr_warn DEFAULT 7.00,
    mdr_trigger_removal_days          DECIMAL(5,2)  NOT NULL CONSTRAINT df_sped_settings_mdr_trig DEFAULT 10.00,
    transition_min_age                TINYINT       NOT NULL CONSTRAINT df_sped_settings_trans_age DEFAULT 16,
    allow_portal_esignature           BIT           NOT NULL CONSTRAINT df_sped_settings_esign DEFAULT 1,
    medicaid_sbs_enabled              BIT           NOT NULL CONSTRAINT df_sped_settings_medicaid DEFAULT 0,
    district_medicaid_npi             NVARCHAR(16)  COLLATE Latin1_General_100_CI_AS NULL,
    district_isd_code                 NVARCHAR(10)  COLLATE Latin1_General_100_CI_AS NULL,
    el_program_enabled                BIT           NOT NULL CONSTRAINT df_sped_settings_el DEFAULT 1,
    stability_liaison_enabled         BIT           NOT NULL CONSTRAINT df_sped_settings_stab DEFAULT 1,
    gifted_title_i_enabled            BIT           NOT NULL CONSTRAINT df_sped_settings_gt DEFAULT 1,
    updated_by_user_id                BIGINT        NULL,
    row_version                       ROWVERSION    NOT NULL,
    updated_at                        DATETIME2(3)  NOT NULL CONSTRAINT df_sped_settings_updated DEFAULT SYSUTCDATETIME(),
    CONSTRAINT pk_sped_district_settings PRIMARY KEY (id),
    CONSTRAINT ck_sped_settings_singleton CHECK (id = 1),
    CONSTRAINT ck_sped_settings_ref_days CHECK (referral_response_school_days BETWEEN 1 AND 30),
    CONSTRAINT ck_sped_settings_eval_sd CHECK (eval_consent_school_days BETWEEN 10 AND 90),
    CONSTRAINT ck_sped_settings_eval_cd CHECK (eval_federal_calendar_days BETWEEN 30 AND 120),
    CONSTRAINT ck_sped_settings_mdr CHECK (mdr_approaching_removal_days > 0.00 AND mdr_trigger_removal_days >= mdr_approaching_removal_days),
    CONSTRAINT ck_sped_settings_trans_age CHECK (transition_min_age BETWEEN 14 AND 16),
    CONSTRAINT fk_sped_settings_user FOREIGN KEY (updated_by_user_id) REFERENCES dbo.users (id) ON DELETE NO ACTION
);

IF NOT EXISTS (SELECT 1 FROM dbo.sped_district_settings WHERE id = 1)
    INSERT INTO dbo.sped_district_settings (id) VALUES (1);
GO

-- 2. Child Find & Referral Intake (ingests V030 counseling_support_referrals or direct requests)
CREATE TABLE dbo.sped_referrals (
    id                      BIGINT IDENTITY(1,1) NOT NULL,
    student_id              BIGINT         NOT NULL,
    school_id               BIGINT         NOT NULL,
    school_year_id          BIGINT         NOT NULL,
    counseling_referral_id  BIGINT         NULL,
    referral_track          NVARCHAR(24)   COLLATE Latin1_General_100_CI_AS NOT NULL,
    referral_source         NVARCHAR(24)   COLLATE Latin1_General_100_CI_AS NOT NULL,
    received_on             DATE           NOT NULL,
    response_due_on         DATE           NOT NULL,
    responded_on            DATE           NULL,
    status                  NVARCHAR(32)   COLLATE Latin1_General_100_CI_AS NOT NULL CONSTRAINT df_sped_ref_status DEFAULT N'received',
    reason_summary          NVARCHAR(2000) NOT NULL,
    mtss_evidence_json      NVARCHAR(MAX)  NOT NULL CONSTRAINT df_sped_ref_mtss DEFAULT N'{}',
    assigned_user_id        BIGINT         NULL,
    created_by_user_id      BIGINT         NOT NULL,
    row_version             ROWVERSION     NOT NULL,
    created_at              DATETIME2(3)   NOT NULL CONSTRAINT df_sped_ref_created DEFAULT SYSUTCDATETIME(),
    updated_at              DATETIME2(3)   NOT NULL CONSTRAINT df_sped_ref_updated DEFAULT SYSUTCDATETIME(),
    CONSTRAINT pk_sped_referrals PRIMARY KEY (id),
    CONSTRAINT fk_sped_ref_student FOREIGN KEY (student_id) REFERENCES dbo.students (id) ON DELETE NO ACTION,
    CONSTRAINT fk_sped_ref_school FOREIGN KEY (school_id) REFERENCES dbo.schools (id) ON DELETE NO ACTION,
    CONSTRAINT fk_sped_ref_year FOREIGN KEY (school_year_id) REFERENCES dbo.school_years (id) ON DELETE NO ACTION,
    CONSTRAINT fk_sped_ref_counseling FOREIGN KEY (counseling_referral_id) REFERENCES dbo.counseling_support_referrals (id) ON DELETE NO ACTION,
    CONSTRAINT fk_sped_ref_assigned FOREIGN KEY (assigned_user_id) REFERENCES dbo.users (id) ON DELETE NO ACTION,
    CONSTRAINT fk_sped_ref_creator FOREIGN KEY (created_by_user_id) REFERENCES dbo.users (id) ON DELETE NO ACTION,
    CONSTRAINT ck_sped_ref_track CHECK (referral_track IN (N'idea_initial', N'idea_reeval', N'section_504', N'early_on_part_c')),
    CONSTRAINT ck_sped_ref_source CHECK (referral_source IN (N'counseling_mtss', N'parent_request', N'teacher_staff', N'transfer_in', N'outside_agency', N'early_on')),
    CONSTRAINT ck_sped_ref_status CHECK (status IN (N'received', N'reed_in_progress', N'consent_requested', N'evaluating', N'declined_pwn_issued', N'completed', N'withdrawn')),
    CONSTRAINT ck_sped_ref_mtss_json CHECK (ISJSON(mtss_evidence_json) = 1),
    CONSTRAINT ck_sped_ref_due CHECK (response_due_on >= received_on)
);

CREATE INDEX ix_sped_referrals_school_status ON dbo.sped_referrals (school_id, status, response_due_on) INCLUDE (student_id, assigned_user_id);
CREATE UNIQUE INDEX ux_sped_referrals_counseling ON dbo.sped_referrals (counseling_referral_id) WHERE counseling_referral_id IS NOT NULL;

-- 3. REED, Evaluation Consent, MARSE 30-School-Day Clock & MET Eligibility Determination
CREATE TABLE dbo.sped_evaluations (
    id                               BIGINT IDENTITY(1,1) NOT NULL,
    student_id                       BIGINT         NOT NULL,
    school_id                        BIGINT         NOT NULL,
    school_year_id                   BIGINT         NOT NULL,
    referral_id                      BIGINT         NULL,
    prior_support_plan_id            BIGINT         NULL,
    evaluation_type                  NVARCHAR(24)   COLLATE Latin1_General_100_CI_AS NOT NULL,
    status                           NVARCHAR(32)   COLLATE Latin1_General_100_CI_AS NOT NULL CONSTRAINT df_sped_eval_status DEFAULT N'reed_open',
    reed_completed_on                DATE           NULL,
    additional_data_needed           BIT            NOT NULL CONSTRAINT df_sped_eval_add_data DEFAULT 1,
    reed_summary_json                NVARCHAR(MAX)  NOT NULL CONSTRAINT df_sped_eval_reed_json DEFAULT N'{}',
    consent_requested_on             DATE           NULL,
    parent_consent_received_on       DATE           NULL,
    clock_basis                      NVARCHAR(24)   COLLATE Latin1_General_100_CI_AS NOT NULL CONSTRAINT df_sped_eval_clock DEFAULT N'mi_30_school_days',
    statutory_due_on                 DATE           NULL,
    mutually_extended_due_on         DATE           NULL,
    extension_reason                 NVARCHAR(500)  NULL,
    met_completed_on                 DATE           NULL,
    eligibility_outcome              NVARCHAR(32)   COLLATE Latin1_General_100_CI_AS NULL,
    determined_primary_disability    NVARCHAR(20)   COLLATE Latin1_General_100_CI_AS NULL,
    determined_secondary_json        NVARCHAR(500)  NOT NULL CONSTRAINT df_sped_eval_sec_json DEFAULT N'[]',
    section_504_impairment_summary   NVARCHAR(1000) NULL,
    next_triennial_due_on            DATE           NULL,
    lead_evaluator_user_id           BIGINT         NULL,
    row_version                      ROWVERSION     NOT NULL,
    created_at                       DATETIME2(3)   NOT NULL CONSTRAINT df_sped_eval_created DEFAULT SYSUTCDATETIME(),
    updated_at                       DATETIME2(3)   NOT NULL CONSTRAINT df_sped_eval_updated DEFAULT SYSUTCDATETIME(),
    CONSTRAINT pk_sped_evaluations PRIMARY KEY (id),
    CONSTRAINT fk_sped_eval_student FOREIGN KEY (student_id) REFERENCES dbo.students (id) ON DELETE NO ACTION,
    CONSTRAINT fk_sped_eval_school FOREIGN KEY (school_id) REFERENCES dbo.schools (id) ON DELETE NO ACTION,
    CONSTRAINT fk_sped_eval_year FOREIGN KEY (school_year_id) REFERENCES dbo.school_years (id) ON DELETE NO ACTION,
    CONSTRAINT fk_sped_eval_ref FOREIGN KEY (referral_id) REFERENCES dbo.sped_referrals (id) ON DELETE NO ACTION,
    CONSTRAINT fk_sped_eval_prior_plan FOREIGN KEY (prior_support_plan_id) REFERENCES dbo.support_plans (id) ON DELETE NO ACTION,
    CONSTRAINT fk_sped_eval_lead FOREIGN KEY (lead_evaluator_user_id) REFERENCES dbo.users (id) ON DELETE NO ACTION,
    CONSTRAINT ck_sped_eval_type CHECK (evaluation_type IN (N'initial_iep', N'triennial_reeval', N'early_reeval', N'initial_504', N'reeval_504', N'dismissal_eval')),
    CONSTRAINT ck_sped_eval_status CHECK (status IN (N'reed_open', N'awaiting_consent', N'consent_declined', N'assessing', N'met_complete', N'eligibility_finalized', N'cancelled')),
    CONSTRAINT ck_sped_eval_clock CHECK (clock_basis IN (N'mi_30_school_days', N'federal_60_calendar_days', N'section_504_reasonable')),
    CONSTRAINT ck_sped_eval_outcome CHECK (
        eligibility_outcome IS NULL OR eligibility_outcome IN (
            N'eligible_iep', N'eligible_504', N'not_eligible', N'continued_eligible', N'exited_no_longer_eligible'
        )
    ),
    CONSTRAINT ck_sped_eval_reed_json CHECK (ISJSON(reed_summary_json) = 1),
    CONSTRAINT ck_sped_eval_sec_json CHECK (ISJSON(determined_secondary_json) = 1)
);

CREATE INDEX ix_sped_evaluations_due ON dbo.sped_evaluations (school_id, status, statutory_due_on) INCLUDE (student_id, lead_evaluator_user_id);

-- Wire deferred FKs from dbo.support_plans to dbo.sped_referrals and dbo.sped_evaluations
ALTER TABLE dbo.support_plans ADD
    CONSTRAINT fk_support_plans_referral FOREIGN KEY (program_referral_id) REFERENCES dbo.sped_referrals (id) ON DELETE NO ACTION,
    CONSTRAINT fk_support_plans_evaluation FOREIGN KEY (eligibility_evaluation_id) REFERENCES dbo.sped_evaluations (id) ON DELETE NO ACTION;
GO

-- 4. Multidisciplinary Evaluation Team (MET) Individual Assessments (optional Tier-3 AES-256-GCM sealed report)
CREATE TABLE dbo.sped_evaluation_assessments (
    id                  BIGINT IDENTITY(1,1) NOT NULL,
    evaluation_id       BIGINT         NOT NULL,
    student_id          BIGINT         NOT NULL,
    domain              NVARCHAR(40)   COLLATE Latin1_General_100_CI_AS NOT NULL,
    instrument_name     NVARCHAR(200)  COLLATE Latin1_General_100_CI_AI_SC NOT NULL,
    evaluator_user_id   BIGINT         NULL,
    evaluator_name      NVARCHAR(160)  NULL,
    administered_on     DATE           NULL,
    status              NVARCHAR(24)   COLLATE Latin1_General_100_CI_AS NOT NULL CONSTRAINT df_sped_assess_status DEFAULT N'assigned',
    is_tier3_sealed     BIT            NOT NULL CONSTRAINT df_sped_assess_sealed DEFAULT 0,
    educational_summary NVARCHAR(2000) NULL,
    report_ciphertext   NVARCHAR(MAX)  NULL,
    kek_version         NVARCHAR(64)   COLLATE Latin1_General_100_CS_AS NULL,
    created_at          DATETIME2(3)   NOT NULL CONSTRAINT df_sped_assess_created DEFAULT SYSUTCDATETIME(),
    updated_at          DATETIME2(3)   NOT NULL CONSTRAINT df_sped_assess_updated DEFAULT SYSUTCDATETIME(),
    CONSTRAINT pk_sped_evaluation_assessments PRIMARY KEY (id),
    CONSTRAINT fk_sped_assess_eval FOREIGN KEY (evaluation_id) REFERENCES dbo.sped_evaluations (id) ON DELETE NO ACTION,
    CONSTRAINT fk_sped_assess_student FOREIGN KEY (student_id) REFERENCES dbo.students (id) ON DELETE NO ACTION,
    CONSTRAINT fk_sped_assess_user FOREIGN KEY (evaluator_user_id) REFERENCES dbo.users (id) ON DELETE NO ACTION,
    CONSTRAINT ck_sped_assess_domain CHECK (domain IN (
        N'academic', N'cognitive_psych', N'speech_language', N'occupational_therapy',
        N'physical_therapy', N'social_emotional_behavior', N'adaptive', N'vision_hearing',
        N'medical_health', N'transition_vocational', N'observation'
    )),
    CONSTRAINT ck_sped_assess_status CHECK (status IN (N'assigned', N'in_progress', N'completed', N'waived')),
    CONSTRAINT ck_sped_assess_sealed_ct CHECK (is_tier3_sealed = 0 OR (report_ciphertext IS NOT NULL AND kek_version IS NOT NULL))
);

CREATE INDEX ix_sped_eval_assessments_eval ON dbo.sped_evaluation_assessments (evaluation_id, status);

-- 5. Short-Term Objectives / Benchmarks per Annual Goal
CREATE TABLE dbo.plan_goal_benchmarks (
    id               BIGINT IDENTITY(1,1) NOT NULL,
    plan_goal_id     BIGINT         NOT NULL,
    sequence_number  SMALLINT       NOT NULL,
    benchmark_text   NVARCHAR(1000) NOT NULL,
    target_criteria  NVARCHAR(500)  NULL,
    target_date      DATE           NULL,
    status           NVARCHAR(24)   COLLATE Latin1_General_100_CI_AS NOT NULL CONSTRAINT df_pgb_status DEFAULT N'in_progress',
    active           BIT            NOT NULL CONSTRAINT df_pgb_active DEFAULT 1,
    created_at       DATETIME2(3)   NOT NULL CONSTRAINT df_pgb_created DEFAULT SYSUTCDATETIME(),
    updated_at       DATETIME2(3)   NOT NULL CONSTRAINT df_pgb_updated DEFAULT SYSUTCDATETIME(),
    CONSTRAINT pk_plan_goal_benchmarks PRIMARY KEY (id),
    CONSTRAINT fk_pgb_goal FOREIGN KEY (plan_goal_id) REFERENCES dbo.plan_goals (id) ON DELETE NO ACTION,
    CONSTRAINT ck_pgb_seq CHECK (sequence_number >= 1),
    CONSTRAINT ck_pgb_status CHECK (status IN (N'not_started', N'in_progress', N'met', N'discontinued'))
);

CREATE INDEX ix_plan_goal_benchmarks_goal ON dbo.plan_goal_benchmarks (plan_goal_id, active, sequence_number);

-- 6. Secondary Transition Plan (Age 14/16+ & Transfer of Rights at Age 17/18)
CREATE TABLE dbo.plan_transition_plans (
    id                                BIGINT IDENTITY(1,1) NOT NULL,
    support_plan_id                   BIGINT         NOT NULL,
    student_id                        BIGINT         NOT NULL,
    postsecondary_education_goal      NVARCHAR(1000) NULL,
    postsecondary_employment_goal     NVARCHAR(1000) NULL,
    independent_living_goal           NVARCHAR(1000) NULL,
    transition_assessments_json       NVARCHAR(MAX)  NOT NULL CONSTRAINT df_ptp_assess DEFAULT N'[]',
    course_of_study_summary           NVARCHAR(2000) NULL,
    linked_edp_id                     BIGINT         NULL,
    agency_linkages_json              NVARCHAR(MAX)  NOT NULL CONSTRAINT df_ptp_agencies DEFAULT N'[]',
    agency_invite_consent_obtained    BIT            NOT NULL CONSTRAINT df_ptp_ag_cons DEFAULT 0,
    transfer_of_rights_age17_notified BIT            NOT NULL CONSTRAINT df_ptp_tor17 DEFAULT 0,
    transfer_of_rights_notified_on    DATE           NULL,
    rights_transferred_at_18_on       DATE           NULL,
    court_guardianship_on_file        BIT            NOT NULL CONSTRAINT df_ptp_guard DEFAULT 0,
    row_version                       ROWVERSION     NOT NULL,
    created_at                        DATETIME2(3)   NOT NULL CONSTRAINT df_ptp_created DEFAULT SYSUTCDATETIME(),
    updated_at                        DATETIME2(3)   NOT NULL CONSTRAINT df_ptp_updated DEFAULT SYSUTCDATETIME(),
    CONSTRAINT pk_plan_transition_plans PRIMARY KEY (id),
    CONSTRAINT uq_plan_transition_plans_plan UNIQUE (support_plan_id),
    CONSTRAINT fk_ptp_plan FOREIGN KEY (support_plan_id) REFERENCES dbo.support_plans (id) ON DELETE NO ACTION,
    CONSTRAINT fk_ptp_student FOREIGN KEY (student_id) REFERENCES dbo.students (id) ON DELETE NO ACTION,
    CONSTRAINT fk_ptp_edp FOREIGN KEY (linked_edp_id) REFERENCES dbo.student_edps (id) ON DELETE NO ACTION,
    CONSTRAINT ck_ptp_assess_json CHECK (ISJSON(transition_assessments_json) = 1),
    CONSTRAINT ck_ptp_agencies_json CHECK (ISJSON(agency_linkages_json) = 1)
);

-- 7. Functional Behavioral Assessment (FBA) & Behavior Intervention Plan (BIP)
CREATE TABLE dbo.sped_behavior_plans (
    id                          BIGINT IDENTITY(1,1) NOT NULL,
    support_plan_id             BIGINT         NOT NULL,
    student_id                  BIGINT         NOT NULL,
    plan_kind                   NVARCHAR(16)   COLLATE Latin1_General_100_CI_AS NOT NULL,
    status                      NVARCHAR(24)   COLLATE Latin1_General_100_CI_AS NOT NULL CONSTRAINT df_sbp_status DEFAULT N'draft',
    effective_on                DATE           NULL,
    review_due_on               DATE           NULL,
    target_behaviors_json       NVARCHAR(MAX)  NOT NULL CONSTRAINT df_sbp_targets DEFAULT N'[]',
    hypothesized_function       NVARCHAR(1000) NULL,
    prevention_strategies       NVARCHAR(2000) NULL,
    replacement_behaviors       NVARCHAR(2000) NULL,
    response_consequences       NVARCHAR(2000) NULL,
    crisis_safety_protocol      NVARCHAR(2000) NULL,
    applies_to_host_schools     BIT            NOT NULL CONSTRAINT df_sbp_host DEFAULT 1,
    authored_by_user_id         BIGINT         NOT NULL,
    row_version                 ROWVERSION     NOT NULL,
    created_at                  DATETIME2(3)   NOT NULL CONSTRAINT df_sbp_created DEFAULT SYSUTCDATETIME(),
    updated_at                  DATETIME2(3)   NOT NULL CONSTRAINT df_sbp_updated DEFAULT SYSUTCDATETIME(),
    CONSTRAINT pk_sped_behavior_plans PRIMARY KEY (id),
    CONSTRAINT fk_sbp_plan FOREIGN KEY (support_plan_id) REFERENCES dbo.support_plans (id) ON DELETE NO ACTION,
    CONSTRAINT fk_sbp_student FOREIGN KEY (student_id) REFERENCES dbo.students (id) ON DELETE NO ACTION,
    CONSTRAINT fk_sbp_author FOREIGN KEY (authored_by_user_id) REFERENCES dbo.users (id) ON DELETE NO ACTION,
    CONSTRAINT ck_sbp_kind CHECK (plan_kind IN (N'fba', N'bip', N'fba_bip')),
    CONSTRAINT ck_sbp_status CHECK (status IN (N'draft', N'active', N'revised', N'discontinued')),
    CONSTRAINT ck_sbp_targets_json CHECK (ISJSON(target_behaviors_json) = 1)
);

CREATE INDEX ix_sped_behavior_plans_plan ON dbo.sped_behavior_plans (support_plan_id, status);

-- 8. IDEA 10-Day Manifestation Determination Review (MDR) & IAES Tracking (bridged to V014 Discipline)
CREATE TABLE dbo.sped_mdr_reviews (
    id                             BIGINT IDENTITY(1,1) NOT NULL,
    student_id                     BIGINT         NOT NULL,
    school_id                      BIGINT         NOT NULL,
    school_year_id                 BIGINT         NOT NULL,
    support_plan_id                BIGINT         NULL,
    triggering_incident_id         BIGINT         NULL,
    triggering_action_id           BIGINT         NULL,
    trigger_basis                  NVARCHAR(32)   COLLATE Latin1_General_100_CI_AS NOT NULL,
    cumulative_removal_days        DECIMAL(5,2)   NOT NULL,
    removal_decision_on            DATE           NOT NULL,
    mdr_due_on                     DATE           NOT NULL,
    mdr_held_on                    DATE           NULL,
    status                         NVARCHAR(24)   COLLATE Latin1_General_100_CI_AS NOT NULL CONSTRAINT df_mdr_status DEFAULT N'open',
    prong1_caused_by_disability    BIT            NULL,
    prong2_failure_to_implement    BIT            NULL,
    is_manifestation               BIT            NULL,
    determination_rationale        NVARCHAR(2000) NULL,
    fba_bip_action_required        NVARCHAR(32)   COLLATE Latin1_General_100_CI_AS NULL,
    linked_behavior_plan_id        BIGINT         NULL,
    special_circumstance_iaes      NVARCHAR(32)   COLLATE Latin1_General_100_CI_AS NULL,
    iaes_max_school_days           SMALLINT       NULL,
    iaes_placement_summary         NVARCHAR(1000) NULL,
    parent_safeguards_provided_on  DATE           NULL,
    lead_user_id                   BIGINT         NULL,
    row_version                    ROWVERSION     NOT NULL,
    created_at                     DATETIME2(3)   NOT NULL CONSTRAINT df_mdr_created DEFAULT SYSUTCDATETIME(),
    updated_at                     DATETIME2(3)   NOT NULL CONSTRAINT df_mdr_updated DEFAULT SYSUTCDATETIME(),
    CONSTRAINT pk_sped_mdr_reviews PRIMARY KEY (id),
    CONSTRAINT fk_mdr_student FOREIGN KEY (student_id) REFERENCES dbo.students (id) ON DELETE NO ACTION,
    CONSTRAINT fk_mdr_school FOREIGN KEY (school_id) REFERENCES dbo.schools (id) ON DELETE NO ACTION,
    CONSTRAINT fk_mdr_year FOREIGN KEY (school_year_id) REFERENCES dbo.school_years (id) ON DELETE NO ACTION,
    CONSTRAINT fk_mdr_plan FOREIGN KEY (support_plan_id) REFERENCES dbo.support_plans (id) ON DELETE NO ACTION,
    CONSTRAINT fk_mdr_incident FOREIGN KEY (triggering_incident_id) REFERENCES dbo.discipline_incidents (id) ON DELETE NO ACTION,
    CONSTRAINT fk_mdr_action FOREIGN KEY (triggering_action_id) REFERENCES dbo.discipline_actions (id) ON DELETE NO ACTION,
    CONSTRAINT fk_mdr_bip FOREIGN KEY (linked_behavior_plan_id) REFERENCES dbo.sped_behavior_plans (id) ON DELETE NO ACTION,
    CONSTRAINT fk_mdr_lead FOREIGN KEY (lead_user_id) REFERENCES dbo.users (id) ON DELETE NO ACTION,
    CONSTRAINT ck_mdr_basis CHECK (trigger_basis IN (N'cumulative_10_days', N'single_over_10_days', N'pattern_of_removals', N'special_circumstance_45d', N'basis_of_knowledge')),
    CONSTRAINT ck_mdr_status CHECK (status IN (N'open', N'scheduled', N'completed', N'cancelled')),
    CONSTRAINT ck_mdr_rem_days CHECK (cumulative_removal_days >= 0.00 AND cumulative_removal_days <= 365.00),
    CONSTRAINT ck_mdr_fba_action CHECK (fba_bip_action_required IS NULL OR fba_bip_action_required IN (N'conduct_new_fba_bip', N'review_modify_existing_bip', N'none')),
    CONSTRAINT ck_mdr_iaes CHECK (special_circumstance_iaes IS NULL OR special_circumstance_iaes IN (N'weapons', N'illegal_drugs', N'serious_bodily_injury')),
    CONSTRAINT ck_mdr_iaes_days CHECK (iaes_max_school_days IS NULL OR iaes_max_school_days BETWEEN 1 AND 45)
);

CREATE INDEX ix_sped_mdr_reviews_school_status ON dbo.sped_mdr_reviews (school_id, status, mdr_due_on) INCLUDE (student_id, support_plan_id);

-- 9. Compliance Meetings (IEP, 504, REED, MET, MDR, Amendment)
CREATE TABLE dbo.sped_meetings (
    id                          BIGINT IDENTITY(1,1) NOT NULL,
    student_id                  BIGINT         NOT NULL,
    school_id                   BIGINT         NOT NULL,
    support_plan_id             BIGINT         NULL,
    evaluation_id               BIGINT         NULL,
    mdr_review_id               BIGINT         NULL,
    meeting_type                NVARCHAR(32)   COLLATE Latin1_General_100_CI_AS NOT NULL,
    status                      NVARCHAR(24)   COLLATE Latin1_General_100_CI_AS NOT NULL CONSTRAINT df_sped_mtg_status DEFAULT N'scheduled',
    scheduled_start_utc         DATETIME2(3)   NOT NULL,
    scheduled_end_utc           DATETIME2(3)   NULL,
    location_or_mode            NVARCHAR(200)  NOT NULL,
    interpreter_language_code   NVARCHAR(16)   COLLATE Latin1_General_100_CI_AS NULL,
    invitation_sent_at          DATETIME2(3)   NULL,
    invitation_attempt_count    TINYINT        NOT NULL CONSTRAINT df_sped_mtg_attempts DEFAULT 0,
    parent_participation_mode   NVARCHAR(24)   COLLATE Latin1_General_100_CI_AS NULL,
    held_on                     DATE           NULL,
    facilitator_user_id         BIGINT         NOT NULL,
    minutes_summary             NVARCHAR(2000) NULL,
    row_version                 ROWVERSION     NOT NULL,
    created_at                  DATETIME2(3)   NOT NULL CONSTRAINT df_sped_mtg_created DEFAULT SYSUTCDATETIME(),
    updated_at                  DATETIME2(3)   NOT NULL CONSTRAINT df_sped_mtg_updated DEFAULT SYSUTCDATETIME(),
    CONSTRAINT pk_sped_meetings PRIMARY KEY (id),
    CONSTRAINT fk_sped_mtg_student FOREIGN KEY (student_id) REFERENCES dbo.students (id) ON DELETE NO ACTION,
    CONSTRAINT fk_sped_mtg_school FOREIGN KEY (school_id) REFERENCES dbo.schools (id) ON DELETE NO ACTION,
    CONSTRAINT fk_sped_mtg_plan FOREIGN KEY (support_plan_id) REFERENCES dbo.support_plans (id) ON DELETE NO ACTION,
    CONSTRAINT fk_sped_mtg_eval FOREIGN KEY (evaluation_id) REFERENCES dbo.sped_evaluations (id) ON DELETE NO ACTION,
    CONSTRAINT fk_sped_mtg_mdr FOREIGN KEY (mdr_review_id) REFERENCES dbo.sped_mdr_reviews (id) ON DELETE NO ACTION,
    CONSTRAINT fk_sped_mtg_fac FOREIGN KEY (facilitator_user_id) REFERENCES dbo.users (id) ON DELETE NO ACTION,
    CONSTRAINT ck_sped_mtg_type CHECK (meeting_type IN (N'initial_iep', N'annual_iep', N'iep_amendment', N'reeval_reed', N'met_eligibility', N'mdr', N'section_504_initial', N'section_504_review')),
    CONSTRAINT ck_sped_mtg_status CHECK (status IN (N'scheduled', N'held', N'rescheduled', N'cancelled')),
    CONSTRAINT ck_sped_mtg_part CHECK (parent_participation_mode IS NULL OR parent_participation_mode IN (N'in_person', N'phone', N'video', N'did_not_attend_documented'))
);

CREATE INDEX ix_sped_meetings_school_date ON dbo.sped_meetings (school_id, scheduled_start_utc DESC) INCLUDE (student_id, meeting_type, status);

ALTER TABLE dbo.plan_team_members ADD
    CONSTRAINT fk_ptm_meeting FOREIGN KEY (meeting_id) REFERENCES dbo.sped_meetings (id) ON DELETE NO ACTION;
GO

-- 10. Prior Written Notice (IDEA 34 CFR 300.503 7-Element Notice — immutable once finalized via THROW 51022)
CREATE TABLE dbo.sped_prior_written_notices (
    id                          BIGINT IDENTITY(1,1) NOT NULL,
    student_id                  BIGINT         NOT NULL,
    school_id                   BIGINT         NOT NULL,
    support_plan_id             BIGINT         NULL,
    referral_id                 BIGINT         NULL,
    evaluation_id               BIGINT         NULL,
    mdr_review_id               BIGINT         NULL,
    notice_action_category      NVARCHAR(32)   COLLATE Latin1_General_100_CI_AS NOT NULL,
    status                      NVARCHAR(20)   COLLATE Latin1_General_100_CI_AS NOT NULL CONSTRAINT df_pwn_status DEFAULT N'draft',
    language_code               NVARCHAR(16)   COLLATE Latin1_General_100_CI_AS NOT NULL CONSTRAINT df_pwn_lang DEFAULT N'en',
    -- IDEA 7 Required Elements
    action_proposed_or_refused  NVARCHAR(2000) NOT NULL,
    explanation_why             NVARCHAR(2000) NOT NULL,
    evaluation_basis            NVARCHAR(2000) NOT NULL,
    other_options_considered    NVARCHAR(2000) NOT NULL,
    other_relevant_factors      NVARCHAR(2000) NULL,
    safeguards_statement        NVARCHAR(1000) NOT NULL,
    parent_assistance_contacts  NVARCHAR(1000) NOT NULL,
    -- Finalized Immutable Snapshot
    finalized_snapshot_json     NVARCHAR(MAX)  NULL,
    snapshot_sha256_hex         CHAR(64)       COLLATE Latin1_General_100_CS_AS NULL,
    finalized_by_user_id        BIGINT         NULL,
    finalized_at                DATETIME2(3)   NULL,
    delivered_to_portal_at      DATETIME2(3)   NULL,
    delivery_method             NVARCHAR(24)   COLLATE Latin1_General_100_CI_AS NULL,
    created_by_user_id          BIGINT         NOT NULL,
    row_version                 ROWVERSION     NOT NULL,
    created_at                  DATETIME2(3)   NOT NULL CONSTRAINT df_pwn_created DEFAULT SYSUTCDATETIME(),
    updated_at                  DATETIME2(3)   NOT NULL CONSTRAINT df_pwn_updated DEFAULT SYSUTCDATETIME(),
    CONSTRAINT pk_sped_prior_written_notices PRIMARY KEY (id),
    CONSTRAINT fk_pwn_student FOREIGN KEY (student_id) REFERENCES dbo.students (id) ON DELETE NO ACTION,
    CONSTRAINT fk_pwn_school FOREIGN KEY (school_id) REFERENCES dbo.schools (id) ON DELETE NO ACTION,
    CONSTRAINT fk_pwn_plan FOREIGN KEY (support_plan_id) REFERENCES dbo.support_plans (id) ON DELETE NO ACTION,
    CONSTRAINT fk_pwn_ref FOREIGN KEY (referral_id) REFERENCES dbo.sped_referrals (id) ON DELETE NO ACTION,
    CONSTRAINT fk_pwn_eval FOREIGN KEY (evaluation_id) REFERENCES dbo.sped_evaluations (id) ON DELETE NO ACTION,
    CONSTRAINT fk_pwn_mdr FOREIGN KEY (mdr_review_id) REFERENCES dbo.sped_mdr_reviews (id) ON DELETE NO ACTION,
    CONSTRAINT fk_pwn_finalizer FOREIGN KEY (finalized_by_user_id) REFERENCES dbo.users (id) ON DELETE NO ACTION,
    CONSTRAINT fk_pwn_creator FOREIGN KEY (created_by_user_id) REFERENCES dbo.users (id) ON DELETE NO ACTION,
    CONSTRAINT ck_pwn_cat CHECK (notice_action_category IN (
        N'referral_refusal', N'initial_evaluation', N'reevaluation', N'initial_iep_offer',
        N'annual_iep_revision', N'placement_change', N'mdr_discipline', N'exit_graduation', N'section_504_notice'
    )),
    CONSTRAINT ck_pwn_status CHECK (status IN (N'draft', N'finalized', N'superseded')),
    CONSTRAINT ck_pwn_lang CHECK (language_code IN (N'en', N'es', N'ar', N'bn')),
    CONSTRAINT ck_pwn_snapshot_json CHECK (finalized_snapshot_json IS NULL OR ISJSON(finalized_snapshot_json) = 1),
    CONSTRAINT ck_pwn_finalized_fields CHECK (
        status = N'draft' OR (finalized_snapshot_json IS NOT NULL AND snapshot_sha256_hex IS NOT NULL AND finalized_at IS NOT NULL)
    )
);

CREATE INDEX ix_sped_pwn_student ON dbo.sped_prior_written_notices (student_id, status, created_at DESC);

-- 11. Procedural Safeguards Delivery Log
CREATE TABLE dbo.sped_procedural_safeguards_logs (
    id                  BIGINT IDENTITY(1,1) NOT NULL,
    student_id          BIGINT        NOT NULL,
    school_id           BIGINT        NOT NULL,
    trigger_event       NVARCHAR(32)  COLLATE Latin1_General_100_CI_AS NOT NULL,
    delivery_method     NVARCHAR(24)  COLLATE Latin1_General_100_CI_AS NOT NULL,
    language_code       NVARCHAR(16)  COLLATE Latin1_General_100_CI_AS NOT NULL CONSTRAINT df_psl_lang DEFAULT N'en',
    delivered_on        DATE          NOT NULL,
    guardian_id         BIGINT        NULL,
    linked_pwn_id       BIGINT        NULL,
    recorded_by_user_id BIGINT        NOT NULL,
    created_at          DATETIME2(3)  NOT NULL CONSTRAINT df_psl_created DEFAULT SYSUTCDATETIME(),
    CONSTRAINT pk_sped_procedural_safeguards_logs PRIMARY KEY (id),
    CONSTRAINT fk_psl_student FOREIGN KEY (student_id) REFERENCES dbo.students (id) ON DELETE NO ACTION,
    CONSTRAINT fk_psl_school FOREIGN KEY (school_id) REFERENCES dbo.schools (id) ON DELETE NO ACTION,
    CONSTRAINT fk_psl_guardian FOREIGN KEY (guardian_id) REFERENCES dbo.guardians (id) ON DELETE NO ACTION,
    CONSTRAINT fk_psl_pwn FOREIGN KEY (linked_pwn_id) REFERENCES dbo.sped_prior_written_notices (id) ON DELETE NO ACTION,
    CONSTRAINT fk_psl_recorder FOREIGN KEY (recorded_by_user_id) REFERENCES dbo.users (id) ON DELETE NO ACTION,
    CONSTRAINT ck_psl_trigger CHECK (trigger_event IN (N'annual_notice', N'initial_referral', N'discipline_removal', N'parent_request', N'due_process_complaint', N'transfer_of_rights')),
    CONSTRAINT ck_psl_method CHECK (delivery_method IN (N'portal', N'in_person_meeting', N'postal_mail', N'email')),
    CONSTRAINT ck_psl_lang CHECK (language_code IN (N'en', N'es', N'ar', N'bn'))
);

CREATE INDEX ix_sped_safeguards_student ON dbo.sped_procedural_safeguards_logs (student_id, delivered_on DESC);

-- 12. APPEND-ONLY Parent / Adult-Student Electronic & Wet-Ink Consent Signatures (THROW 51022 on UPDATE/DELETE)
CREATE TABLE dbo.sped_consent_signatures (
    id                        BIGINT IDENTITY(1,1) NOT NULL,
    student_id                BIGINT         NOT NULL,
    school_id                 BIGINT         NOT NULL,
    consent_purpose           NVARCHAR(32)   COLLATE Latin1_General_100_CI_AS NOT NULL,
    support_plan_id           BIGINT         NULL,
    evaluation_id             BIGINT         NULL,
    pwn_id                    BIGINT         NULL,
    meeting_id                BIGINT         NULL,
    decision                  NVARCHAR(24)   COLLATE Latin1_General_100_CI_AS NOT NULL,
    capture_channel           NVARCHAR(24)   COLLATE Latin1_General_100_CI_AS NOT NULL,
    signer_role               NVARCHAR(24)   COLLATE Latin1_General_100_CI_AS NOT NULL,
    signer_user_id            BIGINT         NULL,
    signer_guardian_id        BIGINT         NULL,
    typed_signature_name      NVARCHAR(200)  COLLATE Latin1_General_100_CI_AI_SC NOT NULL,
    age18_rights_transferred  BIT            NOT NULL CONSTRAINT df_scs_age18 DEFAULT 0,
    language_code             NVARCHAR(16)   COLLATE Latin1_General_100_CI_AS NOT NULL CONSTRAINT df_scs_lang DEFAULT N'en',
    document_sha256_hex       CHAR(64)       COLLATE Latin1_General_100_CS_AS NOT NULL,
    receipt_sha256_hex        CHAR(64)       COLLATE Latin1_General_100_CS_AS NOT NULL,
    client_ip                 NVARCHAR(45)   NULL,
    session_id_hash           CHAR(64)       COLLATE Latin1_General_100_CS_AS NULL,
    recorded_by_user_id       BIGINT         NULL,
    signed_at                 DATETIME2(3)   NOT NULL CONSTRAINT df_scs_signed DEFAULT SYSUTCDATETIME(),
    CONSTRAINT pk_sped_consent_signatures PRIMARY KEY (id),
    CONSTRAINT fk_scs_student FOREIGN KEY (student_id) REFERENCES dbo.students (id) ON DELETE NO ACTION,
    CONSTRAINT fk_scs_school FOREIGN KEY (school_id) REFERENCES dbo.schools (id) ON DELETE NO ACTION,
    CONSTRAINT fk_scs_plan FOREIGN KEY (support_plan_id) REFERENCES dbo.support_plans (id) ON DELETE NO ACTION,
    CONSTRAINT fk_scs_eval FOREIGN KEY (evaluation_id) REFERENCES dbo.sped_evaluations (id) ON DELETE NO ACTION,
    CONSTRAINT fk_scs_pwn FOREIGN KEY (pwn_id) REFERENCES dbo.sped_prior_written_notices (id) ON DELETE NO ACTION,
    CONSTRAINT fk_scs_mtg FOREIGN KEY (meeting_id) REFERENCES dbo.sped_meetings (id) ON DELETE NO ACTION,
    CONSTRAINT fk_scs_user FOREIGN KEY (signer_user_id) REFERENCES dbo.users (id) ON DELETE NO ACTION,
    CONSTRAINT fk_scs_guardian FOREIGN KEY (signer_guardian_id) REFERENCES dbo.guardians (id) ON DELETE NO ACTION,
    CONSTRAINT fk_scs_recorder FOREIGN KEY (recorded_by_user_id) REFERENCES dbo.users (id) ON DELETE NO ACTION,
    CONSTRAINT ck_scs_purpose CHECK (consent_purpose IN (
        N'initial_evaluation', N'reevaluation', N'initial_iep_services', N'annual_iep_ack',
        N'section_504_plan', N'team_member_excusal', N'agency_transition_invite', N'medicaid_sbs_billing', N'safeguards_receipt'
    )),
    CONSTRAINT ck_scs_decision CHECK (decision IN (N'consented', N'partial_consent', N'declined', N'acknowledged', N'revoked')),
    CONSTRAINT ck_scs_channel CHECK (capture_channel IN (N'portal_esign', N'in_person_wet_ink_logged', N'postal_wet_ink_logged')),
    CONSTRAINT ck_scs_signer_role CHECK (signer_role IN (N'guardian', N'adult_student', N'surrogate_parent', N'court_guardian'))
);

CREATE INDEX ix_sped_consent_student ON dbo.sped_consent_signatures (student_id, consent_purpose, signed_at DESC);

-- ---- Phase 2: Service Delivery, Goal Progress, Teacher Read-Receipts & Michigan SBS/Medicaid ----------

-- 13. Related-Service Provider Plan Assignments (drives related_service_provider reach = 'none' scoping)
CREATE TABLE dbo.plan_service_providers (
    id                      BIGINT IDENTITY(1,1) NOT NULL,
    support_plan_id         BIGINT       NOT NULL,
    plan_service_minutes_id BIGINT       NULL,
    student_id              BIGINT       NOT NULL,
    provider_user_id        BIGINT       NOT NULL,
    discipline              NVARCHAR(32) COLLATE Latin1_General_100_CI_AS NOT NULL,
    provider_npi            NVARCHAR(16) COLLATE Latin1_General_100_CI_AS NULL,
    requires_cosign         BIT          NOT NULL CONSTRAINT df_psp_cosign DEFAULT 0,
    supervisor_user_id      BIGINT       NULL,
    starts_on               DATE         NOT NULL,
    ends_on                 DATE         NULL,
    active                  BIT          NOT NULL CONSTRAINT df_psp_active DEFAULT 1,
    assigned_by_user_id     BIGINT       NULL,
    created_at              DATETIME2(3) NOT NULL CONSTRAINT df_psp_created DEFAULT SYSUTCDATETIME(),
    updated_at              DATETIME2(3) NOT NULL CONSTRAINT df_psp_updated DEFAULT SYSUTCDATETIME(),
    CONSTRAINT pk_plan_service_providers PRIMARY KEY (id),
    CONSTRAINT fk_psp_plan FOREIGN KEY (support_plan_id) REFERENCES dbo.support_plans (id) ON DELETE NO ACTION,
    CONSTRAINT fk_psp_psm FOREIGN KEY (plan_service_minutes_id) REFERENCES dbo.plan_service_minutes (id) ON DELETE NO ACTION,
    CONSTRAINT fk_psp_student FOREIGN KEY (student_id) REFERENCES dbo.students (id) ON DELETE NO ACTION,
    CONSTRAINT fk_psp_provider FOREIGN KEY (provider_user_id) REFERENCES dbo.users (id) ON DELETE NO ACTION,
    CONSTRAINT fk_psp_supervisor FOREIGN KEY (supervisor_user_id) REFERENCES dbo.users (id) ON DELETE NO ACTION,
    CONSTRAINT fk_psp_assigner FOREIGN KEY (assigned_by_user_id) REFERENCES dbo.users (id) ON DELETE NO ACTION,
    CONSTRAINT ck_psp_discipline CHECK (discipline IN (
        N'slp', N'ot', N'pt', N'ssw', N'psych', N'resource', N'nursing',
        N'audiology', N'vision', N'orientation_mobility', N'at_specialist', N'other'
    )),
    CONSTRAINT ck_psp_dates CHECK (ends_on IS NULL OR ends_on >= starts_on),
    CONSTRAINT ck_psp_cosign_sup CHECK (requires_cosign = 0 OR supervisor_user_id IS NOT NULL)
);

CREATE INDEX ix_plan_service_providers_user ON dbo.plan_service_providers (provider_user_id, active, starts_on, ends_on) INCLUDE (support_plan_id, student_id);
CREATE INDEX ix_plan_service_providers_plan ON dbo.plan_service_providers (support_plan_id, active);

-- 14. Individual & Group Related-Service Delivery Sessions
CREATE TABLE dbo.sped_service_delivery_sessions (
    id                      BIGINT IDENTITY(1,1) NOT NULL,
    support_plan_id         BIGINT         NOT NULL,
    plan_service_minutes_id BIGINT         NOT NULL,
    student_id              BIGINT         NOT NULL,
    school_id               BIGINT         NOT NULL,
    provider_user_id        BIGINT         NOT NULL,
    session_date            DATE           NOT NULL,
    start_time_local        TIME(0)        NULL,
    end_time_local          TIME(0)        NULL,
    delivery_mode           NVARCHAR(20)   COLLATE Latin1_General_100_CI_AS NOT NULL,
    group_session_key       NVARCHAR(64)   COLLATE Latin1_General_100_CI_AS NULL,
    group_size              TINYINT        NOT NULL CONSTRAINT df_ssds_gsize DEFAULT 1,
    session_status          NVARCHAR(24)   COLLATE Latin1_General_100_CI_AS NOT NULL,
    missed_reason_code      NVARCHAR(32)   COLLATE Latin1_General_100_CI_AS NULL,
    delivered_minutes       DECIMAL(6,2)   NOT NULL,
    is_makeup_session       BIT            NOT NULL CONSTRAINT df_ssds_makeup DEFAULT 0,
    makeup_owed_minutes     DECIMAL(6,2)   NOT NULL CONSTRAINT df_ssds_owed DEFAULT 0.00,
    cpt_hcpcs_code          NVARCHAR(16)   COLLATE Latin1_General_100_CI_AS NULL,
    icd10_code              NVARCHAR(16)   COLLATE Latin1_General_100_CI_AS NULL,
    session_note            NVARCHAR(1000) NULL,
    cosign_status           NVARCHAR(20)   COLLATE Latin1_General_100_CI_AS NOT NULL CONSTRAINT df_ssds_cosign DEFAULT N'not_required',
    cosigned_by_user_id     BIGINT         NULL,
    cosigned_at             DATETIME2(3)   NULL,
    voided_at               DATETIME2(3)   NULL,
    void_reason             NVARCHAR(300)  NULL,
    row_version             ROWVERSION     NOT NULL,
    created_at              DATETIME2(3)   NOT NULL CONSTRAINT df_ssds_created DEFAULT SYSUTCDATETIME(),
    updated_at              DATETIME2(3)   NOT NULL CONSTRAINT df_ssds_updated DEFAULT SYSUTCDATETIME(),
    CONSTRAINT pk_sped_service_delivery_sessions PRIMARY KEY (id),
    CONSTRAINT fk_ssds_plan FOREIGN KEY (support_plan_id) REFERENCES dbo.support_plans (id) ON DELETE NO ACTION,
    CONSTRAINT fk_ssds_psm FOREIGN KEY (plan_service_minutes_id) REFERENCES dbo.plan_service_minutes (id) ON DELETE NO ACTION,
    CONSTRAINT fk_ssds_student FOREIGN KEY (student_id) REFERENCES dbo.students (id) ON DELETE NO ACTION,
    CONSTRAINT fk_ssds_school FOREIGN KEY (school_id) REFERENCES dbo.schools (id) ON DELETE NO ACTION,
    CONSTRAINT fk_ssds_provider FOREIGN KEY (provider_user_id) REFERENCES dbo.users (id) ON DELETE NO ACTION,
    CONSTRAINT fk_ssds_cosigner FOREIGN KEY (cosigned_by_user_id) REFERENCES dbo.users (id) ON DELETE NO ACTION,
    CONSTRAINT ck_ssds_mode CHECK (delivery_mode IN (N'individual', N'small_group', N'push_in', N'consult', N'teletherapy')),
    CONSTRAINT ck_ssds_gsize CHECK (group_size BETWEEN 1 AND 25),
    CONSTRAINT ck_ssds_status CHECK (session_status IN (N'delivered', N'partial', N'student_absent', N'provider_absent', N'school_closed', N'field_trip_testing', N'refused')),
    CONSTRAINT ck_ssds_mins CHECK (delivered_minutes >= 0.00 AND delivered_minutes <= 480.00 AND makeup_owed_minutes >= 0.00),
    CONSTRAINT ck_ssds_cosign CHECK (cosign_status IN (N'not_required', N'pending_cosign', N'cosigned', N'returned_for_revision'))
);

CREATE INDEX ix_sped_service_sessions_plan_date ON dbo.sped_service_delivery_sessions (support_plan_id, session_date DESC) WHERE voided_at IS NULL;
CREATE INDEX ix_sped_service_sessions_provider ON dbo.sped_service_delivery_sessions (provider_user_id, session_date DESC) WHERE voided_at IS NULL;
CREATE INDEX ix_sped_service_sessions_cosign ON dbo.sped_service_delivery_sessions (cosign_status, session_date DESC) WHERE voided_at IS NULL AND cosign_status = N'pending_cosign';

-- 15. Periodic IEP Goal Progress Reports (synced with V009 dbo.grading_periods)
CREATE TABLE dbo.sped_goal_progress_reports (
    id                    BIGINT IDENTITY(1,1) NOT NULL,
    support_plan_id       BIGINT        NOT NULL,
    student_id            BIGINT        NOT NULL,
    school_id             BIGINT        NOT NULL,
    grading_period_id     BIGINT        NOT NULL,
    status                NVARCHAR(20)  COLLATE Latin1_General_100_CI_AS NOT NULL CONSTRAINT df_sgpr_status DEFAULT N'draft',
    published_to_portal   BIT           NOT NULL CONSTRAINT df_sgpr_portal DEFAULT 0,
    published_at          DATETIME2(3)  NULL,
    published_by_user_id  BIGINT        NULL,
    pdf_sha256_hex        CHAR(64)      COLLATE Latin1_General_100_CS_AS NULL,
    guardian_viewed_at    DATETIME2(3)  NULL,
    row_version           ROWVERSION    NOT NULL,
    created_at            DATETIME2(3)  NOT NULL CONSTRAINT df_sgpr_created DEFAULT SYSUTCDATETIME(),
    updated_at            DATETIME2(3)  NOT NULL CONSTRAINT df_sgpr_updated DEFAULT SYSUTCDATETIME(),
    CONSTRAINT pk_sped_goal_progress_reports PRIMARY KEY (id),
    CONSTRAINT uq_sped_goal_progress_reports UNIQUE (support_plan_id, grading_period_id),
    CONSTRAINT fk_sgpr_plan FOREIGN KEY (support_plan_id) REFERENCES dbo.support_plans (id) ON DELETE NO ACTION,
    CONSTRAINT fk_sgpr_student FOREIGN KEY (student_id) REFERENCES dbo.students (id) ON DELETE NO ACTION,
    CONSTRAINT fk_sgpr_school FOREIGN KEY (school_id) REFERENCES dbo.schools (id) ON DELETE NO ACTION,
    CONSTRAINT fk_sgpr_period FOREIGN KEY (grading_period_id) REFERENCES dbo.grading_periods (id) ON DELETE NO ACTION,
    CONSTRAINT fk_sgpr_pub FOREIGN KEY (published_by_user_id) REFERENCES dbo.users (id) ON DELETE NO ACTION,
    CONSTRAINT ck_sgpr_status CHECK (status IN (N'draft', N'ready', N'published'))
);

CREATE INDEX ix_sped_progress_reports_period ON dbo.sped_goal_progress_reports (grading_period_id, school_id, status);

-- 16. Per-Goal Periodic Progress Entries
CREATE TABLE dbo.sped_goal_progress_entries (
    id                  BIGINT IDENTITY(1,1) NOT NULL,
    progress_report_id  BIGINT         NOT NULL,
    plan_goal_id        BIGINT         NOT NULL,
    progress_code       NVARCHAR(24)   COLLATE Latin1_General_100_CI_AS NOT NULL,
    probe_score_value   DECIMAL(9,2)   NULL,
    probe_score_unit    NVARCHAR(40)   NULL,
    narrative           NVARCHAR(2000) NOT NULL,
    recorded_by_user_id BIGINT         NOT NULL,
    recorded_at         DATETIME2(3)   NOT NULL CONSTRAINT df_sgpe_rec DEFAULT SYSUTCDATETIME(),
    updated_at          DATETIME2(3)   NOT NULL CONSTRAINT df_sgpe_upd DEFAULT SYSUTCDATETIME(),
    CONSTRAINT pk_sped_goal_progress_entries PRIMARY KEY (id),
    CONSTRAINT uq_sped_goal_progress_entries UNIQUE (progress_report_id, plan_goal_id),
    CONSTRAINT fk_sgpe_report FOREIGN KEY (progress_report_id) REFERENCES dbo.sped_goal_progress_reports (id) ON DELETE NO ACTION,
    CONSTRAINT fk_sgpe_goal FOREIGN KEY (plan_goal_id) REFERENCES dbo.plan_goals (id) ON DELETE NO ACTION,
    CONSTRAINT fk_sgpe_user FOREIGN KEY (recorded_by_user_id) REFERENCES dbo.users (id) ON DELETE NO ACTION,
    CONSTRAINT ck_sgpe_code CHECK (progress_code IN (N'mastered', N'sufficient_progress', N'emerging_progress', N'insufficient_progress', N'not_introduced'))
);

-- 17. Teacher Accommodation Read-Receipts
CREATE TABLE dbo.plan_accommodation_receipts (
    id                      BIGINT IDENTITY(1,1) NOT NULL,
    support_plan_id         BIGINT        NOT NULL,
    student_id              BIGINT        NOT NULL,
    school_year_id          BIGINT        NOT NULL,
    teacher_user_id         BIGINT        NOT NULL,
    section_id              BIGINT        NULL,
    plan_revision_sha256    CHAR(64)      COLLATE Latin1_General_100_CS_AS NOT NULL,
    acknowledged_at         DATETIME2(3)  NOT NULL CONSTRAINT df_par_ack DEFAULT SYSUTCDATETIME(),
    CONSTRAINT pk_plan_accommodation_receipts PRIMARY KEY (id),
    CONSTRAINT uq_plan_accomm_receipts UNIQUE (support_plan_id, teacher_user_id, plan_revision_sha256),
    CONSTRAINT fk_par_plan FOREIGN KEY (support_plan_id) REFERENCES dbo.support_plans (id) ON DELETE NO ACTION,
    CONSTRAINT fk_par_student FOREIGN KEY (student_id) REFERENCES dbo.students (id) ON DELETE NO ACTION,
    CONSTRAINT fk_par_year FOREIGN KEY (school_year_id) REFERENCES dbo.school_years (id) ON DELETE NO ACTION,
    CONSTRAINT fk_par_teacher FOREIGN KEY (teacher_user_id) REFERENCES dbo.users (id) ON DELETE NO ACTION,
    CONSTRAINT fk_par_section FOREIGN KEY (section_id) REFERENCES dbo.sections (id) ON DELETE NO ACTION
);

CREATE INDEX ix_plan_accomm_receipts_teacher ON dbo.plan_accommodation_receipts (teacher_user_id, school_year_id);

-- 18. Michigan SBS / Medicaid Parent Billing Consent & Annual Notice Ledger
CREATE TABLE dbo.sped_medicaid_consents (
    id                        BIGINT IDENTITY(1,1) NOT NULL,
    student_id                BIGINT        NOT NULL,
    medicaid_beneficiary_id   NVARCHAR(32)  COLLATE Latin1_General_100_CI_AS NULL,
    consent_status            NVARCHAR(24)  COLLATE Latin1_General_100_CI_AS NOT NULL CONSTRAINT df_smc_status DEFAULT N'not_requested',
    consent_signature_id      BIGINT        NULL,
    consented_on              DATE          NULL,
    revoked_on                DATE          NULL,
    last_annual_notice_on     DATE          NULL,
    physician_referral_on     DATE          NULL,
    physician_npi             NVARCHAR(16)  COLLATE Latin1_General_100_CI_AS NULL,
    row_version               ROWVERSION    NOT NULL,
    created_at                DATETIME2(3)  NOT NULL CONSTRAINT df_smc_created DEFAULT SYSUTCDATETIME(),
    updated_at                DATETIME2(3)  NOT NULL CONSTRAINT df_smc_updated DEFAULT SYSUTCDATETIME(),
    CONSTRAINT pk_sped_medicaid_consents PRIMARY KEY (id),
    CONSTRAINT uq_sped_medicaid_consents_stu UNIQUE (student_id),
    CONSTRAINT fk_smc_student FOREIGN KEY (student_id) REFERENCES dbo.students (id) ON DELETE NO ACTION,
    CONSTRAINT fk_smc_sig FOREIGN KEY (consent_signature_id) REFERENCES dbo.sped_consent_signatures (id) ON DELETE NO ACTION,
    CONSTRAINT ck_smc_status CHECK (consent_status IN (N'not_requested', N'consented', N'declined', N'revoked'))
);

-- 19. Michigan SBS / Medicaid Claim Staging Batches (Zero External Egress; immutable once finalized via THROW 51022)
CREATE TABLE dbo.sped_medicaid_claim_batches (
    id                    BIGINT IDENTITY(1,1) NOT NULL,
    school_year_id        BIGINT        NOT NULL,
    batch_code            NVARCHAR(40)  COLLATE Latin1_General_100_CI_AS NOT NULL,
    export_format         NVARCHAR(20)  COLLATE Latin1_General_100_CI_AS NOT NULL,
    service_from_date     DATE          NOT NULL,
    service_to_date       DATE          NOT NULL,
    status                NVARCHAR(20)  COLLATE Latin1_General_100_CI_AS NOT NULL CONSTRAINT df_smcb_status DEFAULT N'draft',
    line_count            INT           NOT NULL CONSTRAINT df_smcb_lines DEFAULT 0,
    total_units           DECIMAL(10,2) NOT NULL CONSTRAINT df_smcb_units DEFAULT 0.00,
    payload_sha256_hex    CHAR(64)      COLLATE Latin1_General_100_CS_AS NULL,
    created_by_user_id    BIGINT        NOT NULL,
    finalized_by_user_id  BIGINT        NULL,
    finalized_at          DATETIME2(3)  NULL,
    created_at            DATETIME2(3)  NOT NULL CONSTRAINT df_smcb_created DEFAULT SYSUTCDATETIME(),
    CONSTRAINT pk_sped_medicaid_claim_batches PRIMARY KEY (id),
    CONSTRAINT uq_sped_medicaid_batch_code UNIQUE (batch_code),
    CONSTRAINT fk_smcb_year FOREIGN KEY (school_year_id) REFERENCES dbo.school_years (id) ON DELETE NO ACTION,
    CONSTRAINT fk_smcb_creator FOREIGN KEY (created_by_user_id) REFERENCES dbo.users (id) ON DELETE NO ACTION,
    CONSTRAINT fk_smcb_finalizer FOREIGN KEY (finalized_by_user_id) REFERENCES dbo.users (id) ON DELETE NO ACTION,
    CONSTRAINT ck_smcb_format CHECK (export_format IN (N'csv_837p', N'json_837p')),
    CONSTRAINT ck_smcb_status CHECK (status IN (N'draft', N'finalized')),
    CONSTRAINT ck_smcb_dates CHECK (service_to_date >= service_from_date),
    CONSTRAINT ck_smcb_totals CHECK (line_count >= 0 AND total_units >= 0.00)
);

-- 20. Michigan SBS / Medicaid Claim Lines (each session claimed at most once; immutable once finalized via THROW 51022)
CREATE TABLE dbo.sped_medicaid_claim_lines (
    id                            BIGINT IDENTITY(1,1) NOT NULL,
    batch_id                      BIGINT        NOT NULL,
    service_delivery_session_id   BIGINT        NOT NULL,
    student_id                    BIGINT        NOT NULL,
    service_date                  DATE          NOT NULL,
    cpt_hcpcs_code                NVARCHAR(16)  COLLATE Latin1_General_100_CI_AS NOT NULL,
    icd10_code                    NVARCHAR(16)  COLLATE Latin1_General_100_CI_AS NOT NULL,
    service_units                 DECIMAL(6,2)  NOT NULL,
    rendering_provider_user_id    BIGINT        NOT NULL,
    rendering_provider_npi        NVARCHAR(16)  COLLATE Latin1_General_100_CI_AS NOT NULL,
    supervising_provider_user_id  BIGINT        NULL,
    supervising_provider_npi      NVARCHAR(16)  COLLATE Latin1_General_100_CI_AS NULL,
    finalized                     BIT           NOT NULL CONSTRAINT df_smcl_fin DEFAULT 0,
    created_at                    DATETIME2(3)  NOT NULL CONSTRAINT df_smcl_created DEFAULT SYSUTCDATETIME(),
    CONSTRAINT pk_sped_medicaid_claim_lines PRIMARY KEY (id),
    CONSTRAINT uq_sped_medicaid_session_once UNIQUE (service_delivery_session_id),
    CONSTRAINT fk_smcl_batch FOREIGN KEY (batch_id) REFERENCES dbo.sped_medicaid_claim_batches (id) ON DELETE NO ACTION,
    CONSTRAINT fk_smcl_session FOREIGN KEY (service_delivery_session_id) REFERENCES dbo.sped_service_delivery_sessions (id) ON DELETE NO ACTION,
    CONSTRAINT fk_smcl_student FOREIGN KEY (student_id) REFERENCES dbo.students (id) ON DELETE NO ACTION,
    CONSTRAINT fk_smcl_provider FOREIGN KEY (rendering_provider_user_id) REFERENCES dbo.users (id) ON DELETE NO ACTION,
    CONSTRAINT fk_smcl_supervisor FOREIGN KEY (supervising_provider_user_id) REFERENCES dbo.users (id) ON DELETE NO ACTION,
    CONSTRAINT ck_smcl_units CHECK (service_units > 0.00 AND service_units <= 96.00)
);

CREATE INDEX ix_sped_medicaid_lines_batch ON dbo.sped_medicaid_claim_lines (batch_id);

-- ---- Phase 3: Unified Multi-Program Expansion (EL, Gifted/Title I, Sealed Liaison Compartment) --------

-- 21. English Learner Profiles (Home Language Survey, WIDA ACCESS, Title III, 4-Year FLEP Monitoring)
CREATE TABLE dbo.student_el_profiles (
    id                          BIGINT IDENTITY(1,1) NOT NULL,
    student_id                  BIGINT         NOT NULL,
    school_id                   BIGINT         NOT NULL,
    home_language_code          NVARCHAR(16)   COLLATE Latin1_General_100_CI_AS NOT NULL,
    primary_language_code       NVARCHAR(16)   COLLATE Latin1_General_100_CI_AS NOT NULL,
    hls_completed_on            DATE           NULL,
    el_status                   NVARCHAR(24)   COLLATE Latin1_General_100_CI_AS NOT NULL CONSTRAINT df_el_status DEFAULT N'initial_screening',
    entry_date                  DATE           NULL,
    exit_date                   DATE           NULL,
    flep_monitoring_year        TINYINT        NULL,
    flep_monitoring_ends_on     DATE           NULL,
    latest_wida_year            SMALLINT       NULL,
    wida_composite_score        DECIMAL(4,2)   NULL,
    wida_listening_score        DECIMAL(4,2)   NULL,
    wida_speaking_score         DECIMAL(4,2)   NULL,
    wida_reading_score          DECIMAL(4,2)   NULL,
    wida_writing_score          DECIMAL(4,2)   NULL,
    title_iii_program_code      NVARCHAR(32)   COLLATE Latin1_General_100_CI_AS NULL,
    parent_waived_el_services   BIT            NOT NULL CONSTRAINT df_el_waived DEFAULT 0,
    last_title_iii_notice_on    DATE           NULL,
    linked_el_plan_id           BIGINT         NULL,
    row_version                 ROWVERSION     NOT NULL,
    created_at                  DATETIME2(3)   NOT NULL CONSTRAINT df_el_created DEFAULT SYSUTCDATETIME(),
    updated_at                  DATETIME2(3)   NOT NULL CONSTRAINT df_el_updated DEFAULT SYSUTCDATETIME(),
    CONSTRAINT pk_student_el_profiles PRIMARY KEY (id),
    CONSTRAINT uq_student_el_profiles_student UNIQUE (student_id),
    CONSTRAINT fk_el_student FOREIGN KEY (student_id) REFERENCES dbo.students (id) ON DELETE NO ACTION,
    CONSTRAINT fk_el_school FOREIGN KEY (school_id) REFERENCES dbo.schools (id) ON DELETE NO ACTION,
    CONSTRAINT fk_el_plan FOREIGN KEY (linked_el_plan_id) REFERENCES dbo.support_plans (id) ON DELETE NO ACTION,
    CONSTRAINT ck_el_status CHECK (el_status IN (N'initial_screening', N'active_el', N'flep_monitoring', N'exited_monitored', N'never_el')),
    CONSTRAINT ck_el_flep_yr CHECK (flep_monitoring_year IS NULL OR flep_monitoring_year BETWEEN 1 AND 4),
    CONSTRAINT ck_el_wida CHECK (
        (wida_composite_score IS NULL OR wida_composite_score BETWEEN 1.00 AND 6.00)
        AND (wida_listening_score IS NULL OR wida_listening_score BETWEEN 1.00 AND 6.00)
        AND (wida_speaking_score IS NULL OR wida_speaking_score BETWEEN 1.00 AND 6.00)
        AND (wida_reading_score IS NULL OR wida_reading_score BETWEEN 1.00 AND 6.00)
        AND (wida_writing_score IS NULL OR wida_writing_score BETWEEN 1.00 AND 6.00)
    )
);

CREATE INDEX ix_student_el_profiles_school ON dbo.student_el_profiles (school_id, el_status);

-- 22. Gifted & Talented ALP / Title I Targeted Assistance Enrollments (non-confidential)
CREATE TABLE dbo.student_program_enrollments (
    id                      BIGINT IDENTITY(1,1) NOT NULL,
    student_id              BIGINT         NOT NULL,
    school_id               BIGINT         NOT NULL,
    school_year_id          BIGINT         NOT NULL,
    program_code            NVARCHAR(32)   COLLATE Latin1_General_100_CI_AS NOT NULL,
    status                  NVARCHAR(24)   COLLATE Latin1_General_100_CI_AS NOT NULL CONSTRAINT df_spe_status DEFAULT N'active',
    identified_on           DATE           NOT NULL,
    exited_on               DATE           NULL,
    area_or_focus           NVARCHAR(120)  NULL,
    linked_support_plan_id  BIGINT         NULL,
    coordinator_user_id     BIGINT         NULL,
    summary_json            NVARCHAR(MAX)  NOT NULL CONSTRAINT df_spe_summary DEFAULT N'{}',
    row_version             ROWVERSION     NOT NULL,
    created_at              DATETIME2(3)   NOT NULL CONSTRAINT df_spe_created DEFAULT SYSUTCDATETIME(),
    updated_at              DATETIME2(3)   NOT NULL CONSTRAINT df_spe_updated DEFAULT SYSUTCDATETIME(),
    CONSTRAINT pk_student_program_enrollments PRIMARY KEY (id),
    CONSTRAINT fk_spe_student FOREIGN KEY (student_id) REFERENCES dbo.students (id) ON DELETE NO ACTION,
    CONSTRAINT fk_spe_school FOREIGN KEY (school_id) REFERENCES dbo.schools (id) ON DELETE NO ACTION,
    CONSTRAINT fk_spe_year FOREIGN KEY (school_year_id) REFERENCES dbo.school_years (id) ON DELETE NO ACTION,
    CONSTRAINT fk_spe_plan FOREIGN KEY (linked_support_plan_id) REFERENCES dbo.support_plans (id) ON DELETE NO ACTION,
    CONSTRAINT fk_spe_coord FOREIGN KEY (coordinator_user_id) REFERENCES dbo.users (id) ON DELETE NO ACTION,
    CONSTRAINT ck_spe_code CHECK (program_code IN (N'gifted_alp', N'title_i_targeted', N'title_i_schoolwide', N'migrant_ed', N'section_31a')),
    CONSTRAINT ck_spe_status CHECK (status IN (N'active', N'monitoring', N'exited')),
    CONSTRAINT ck_spe_dates CHECK (exited_on IS NULL OR exited_on >= identified_on),
    CONSTRAINT ck_spe_summary_json CHECK (ISJSON(summary_json) = 1)
);

CREATE INDEX ix_student_program_enrollments_school ON dbo.student_program_enrollments (school_id, school_year_id, program_code, status);

-- 23. Tier-3B SEALED LIAISON-ONLY: McKinney-Vento Homeless & Foster Care Cases (AES-256-GCM ciphertext)
CREATE TABLE dbo.student_stability_cases (
    id                                   BIGINT IDENTITY(1,1) NOT NULL,
    student_id                           BIGINT        NOT NULL,
    school_year_id                       BIGINT        NOT NULL,
    program_type                         NVARCHAR(24)  COLLATE Latin1_General_100_CI_AS NOT NULL,
    status                               NVARCHAR(20)  COLLATE Latin1_General_100_CI_AS NOT NULL CONSTRAINT df_ssc_status DEFAULT N'active',
    identified_on                        DATE          NOT NULL,
    exited_on                            DATE          NULL,
    nighttime_residence_code             NVARCHAR(32)  COLLATE Latin1_General_100_CI_AS NULL,
    unaccompanied_youth                  BIT           NOT NULL CONSTRAINT df_ssc_unacc DEFAULT 0,
    school_of_origin_id                  BIGINT        NOT NULL,
    best_interest_determined_on          DATE          NULL,
    linked_transport_arrangement_id      BIGINT        NULL,
    liaison_user_id                      BIGINT        NOT NULL,
    notes_ciphertext                     NVARCHAR(MAX) NULL,
    kek_version                          NVARCHAR(64)  COLLATE Latin1_General_100_CS_AS NULL,
    row_version                          ROWVERSION    NOT NULL,
    created_at                           DATETIME2(3)  NOT NULL CONSTRAINT df_ssc_created DEFAULT SYSUTCDATETIME(),
    updated_at                           DATETIME2(3)  NOT NULL CONSTRAINT df_ssc_updated DEFAULT SYSUTCDATETIME(),
    CONSTRAINT pk_student_stability_cases PRIMARY KEY (id),
    CONSTRAINT fk_ssc_student FOREIGN KEY (student_id) REFERENCES dbo.students (id) ON DELETE NO ACTION,
    CONSTRAINT fk_ssc_year FOREIGN KEY (school_year_id) REFERENCES dbo.school_years (id) ON DELETE NO ACTION,
    CONSTRAINT fk_ssc_school FOREIGN KEY (school_of_origin_id) REFERENCES dbo.schools (id) ON DELETE NO ACTION,
    CONSTRAINT fk_ssc_transport FOREIGN KEY (linked_transport_arrangement_id) REFERENCES dbo.transport_confidential_arrangements (id) ON DELETE NO ACTION,
    CONSTRAINT fk_ssc_liaison FOREIGN KEY (liaison_user_id) REFERENCES dbo.users (id) ON DELETE NO ACTION,
    CONSTRAINT ck_ssc_type CHECK (program_type IN (N'mckinney_vento', N'foster_care')),
    CONSTRAINT ck_ssc_status CHECK (status IN (N'active', N'ended')),
    CONSTRAINT ck_ssc_nighttime CHECK (
        nighttime_residence_code IS NULL OR nighttime_residence_code IN (
            N'doubled_up', N'shelter_transitional', N'hotel_motel', N'unsheltered', N'foster_home', N'group_home'
        )
    ),
    CONSTRAINT ck_ssc_dates CHECK (exited_on IS NULL OR exited_on >= identified_on),
    CONSTRAINT ck_ssc_cipher_kek CHECK ((notes_ciphertext IS NULL AND kek_version IS NULL) OR (notes_ciphertext IS NOT NULL AND kek_version IS NOT NULL))
);

CREATE INDEX ix_student_stability_cases_student ON dbo.student_stability_cases (student_id, school_year_id, status);

-- 24. Tier-3B SEALED LIAISON-ONLY Explicit Case Grants (strictly isolated from plan_access_grants)
CREATE TABLE dbo.student_stability_access_grants (
    id                  BIGINT IDENTITY(1,1) NOT NULL,
    stability_case_id   BIGINT       NOT NULL,
    user_id             BIGINT       NOT NULL,
    granted_by_user_id  BIGINT       NOT NULL,
    granted_at          DATETIME2(3) NOT NULL CONSTRAINT df_ssag_granted DEFAULT SYSUTCDATETIME(),
    expires_at          DATETIME2(3) NULL,
    revoked_at          DATETIME2(3) NULL,
    CONSTRAINT pk_student_stability_access_grants PRIMARY KEY (id),
    CONSTRAINT fk_ssag_case FOREIGN KEY (stability_case_id) REFERENCES dbo.student_stability_cases (id) ON DELETE NO ACTION,
    CONSTRAINT fk_ssag_user FOREIGN KEY (user_id) REFERENCES dbo.users (id) ON DELETE NO ACTION,
    CONSTRAINT fk_ssag_grantor FOREIGN KEY (granted_by_user_id) REFERENCES dbo.users (id) ON DELETE NO ACTION
);

CREATE UNIQUE INDEX ux_student_stability_grants_active
    ON dbo.student_stability_access_grants (stability_case_id, user_id) WHERE revoked_at IS NULL;
GO

-- ---- D. Append-only immutability triggers (THROW 51022) -----------------------------------------------

-- 1. Prior Written Notice: once finalized, immutable (only status finalized -> superseded allowed; zero deletes)
CREATE TRIGGER dbo.trg_sped_pwn_immutable
ON dbo.sped_prior_written_notices
AFTER UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;
    IF NOT EXISTS (SELECT 1 FROM inserted) AND EXISTS (SELECT 1 FROM deleted WHERE status <> N'draft')
        THROW 51022, N'Finalized Prior Written Notices are immutable and cannot be deleted.', 1;

    IF EXISTS (
        SELECT 1
        FROM deleted AS d
        JOIN inserted AS i ON i.id = d.id
        WHERE d.status IN (N'finalized', N'superseded')
          AND (
              i.status NOT IN (N'finalized', N'superseded')
              OR (d.status = N'superseded' AND i.status <> N'superseded')
              OR ISNULL(i.snapshot_sha256_hex, '') <> ISNULL(d.snapshot_sha256_hex, '')
              OR ISNULL(i.finalized_snapshot_json, N'') COLLATE Latin1_General_100_BIN2
                 <> ISNULL(d.finalized_snapshot_json, N'') COLLATE Latin1_General_100_BIN2
              OR i.action_proposed_or_refused COLLATE Latin1_General_100_BIN2
                 <> d.action_proposed_or_refused COLLATE Latin1_General_100_BIN2
              OR i.explanation_why COLLATE Latin1_General_100_BIN2
                 <> d.explanation_why COLLATE Latin1_General_100_BIN2
              OR i.evaluation_basis COLLATE Latin1_General_100_BIN2
                 <> d.evaluation_basis COLLATE Latin1_General_100_BIN2
              OR i.other_options_considered COLLATE Latin1_General_100_BIN2
                 <> d.other_options_considered COLLATE Latin1_General_100_BIN2
              OR ISNULL(i.other_relevant_factors, N'') COLLATE Latin1_General_100_BIN2
                 <> ISNULL(d.other_relevant_factors, N'') COLLATE Latin1_General_100_BIN2
              OR i.safeguards_statement COLLATE Latin1_General_100_BIN2
                 <> d.safeguards_statement COLLATE Latin1_General_100_BIN2
              OR i.parent_assistance_contacts COLLATE Latin1_General_100_BIN2
                 <> d.parent_assistance_contacts COLLATE Latin1_General_100_BIN2
          )
    )
        THROW 51022, N'Finalized Prior Written Notices cannot be edited; issue a superseding PWN instead.', 1;
END;
GO

-- 2. Consent Signatures: strictly append-only
CREATE TRIGGER dbo.trg_sped_consent_signatures_immutable
ON dbo.sped_consent_signatures
AFTER UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;
    THROW 51022, N'dbo.sped_consent_signatures is strictly append-only; record a new revocation or superseding signature row instead.', 1;
END;
GO

-- 3. Medicaid SBS Claim Batches: immutable once finalized
CREATE TRIGGER dbo.trg_sped_medicaid_claim_batches_immutable
ON dbo.sped_medicaid_claim_batches
AFTER UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;
    IF EXISTS (SELECT 1 FROM deleted WHERE status = N'finalized')
        THROW 51022, N'Finalized Medicaid SBS claim batches are immutable and cannot be updated or deleted.', 1;
END;
GO

-- 4. Medicaid SBS Claim Lines: immutable once finalized = 1
CREATE TRIGGER dbo.trg_sped_medicaid_claim_lines_immutable
ON dbo.sped_medicaid_claim_lines
AFTER UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;
    IF EXISTS (SELECT 1 FROM deleted WHERE finalized = 1)
        THROW 51022, N'Finalized Medicaid SBS claim lines are immutable and cannot be updated or deleted.', 1;
END;
GO

-- ---- E. Set-based record_changes audit triggers (SHA-256-only on ciphertext columns) ------------------

CREATE TRIGGER dbo.trg_sped_district_settings_record_changes
ON dbo.sped_district_settings
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;
    INSERT INTO dbo.record_changes
        (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'sped_district_settings',
        CAST(COALESCE(i.id, d.id) AS BIGINT),
        CASE WHEN d.id IS NULL THEN 'INSERT' WHEN i.id IS NULL THEN 'DELETE' ELSE 'UPDATE' END,
        c.column_name, c.old_value, c.new_value,
        TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_actor_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
    FROM inserted AS i
    FULL OUTER JOIN deleted AS d ON d.id = i.id
    CROSS APPLY (VALUES
        (N'referral_response_school_days', CAST(d.referral_response_school_days AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.referral_response_school_days AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'eval_consent_school_days', CAST(d.eval_consent_school_days AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.eval_consent_school_days AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'eval_federal_calendar_days', CAST(d.eval_federal_calendar_days AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.eval_federal_calendar_days AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'mdr_approaching_removal_days', CAST(d.mdr_approaching_removal_days AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.mdr_approaching_removal_days AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'mdr_trigger_removal_days', CAST(d.mdr_trigger_removal_days AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.mdr_trigger_removal_days AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'allow_portal_esignature', CAST(d.allow_portal_esignature AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.allow_portal_esignature AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'medicaid_sbs_enabled', CAST(d.medicaid_sbs_enabled AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.medicaid_sbs_enabled AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'district_medicaid_npi', CAST(d.district_medicaid_npi AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.district_medicaid_npi AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'el_program_enabled', CAST(d.el_program_enabled AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.el_program_enabled AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'stability_liaison_enabled', CAST(d.stability_liaison_enabled AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.stability_liaison_enabled AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'gifted_title_i_enabled', CAST(d.gifted_title_i_enabled AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.gifted_title_i_enabled AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2)
    ) AS c (column_name, old_value, new_value)
    WHERE (c.old_value IS NULL AND c.new_value IS NOT NULL)
       OR (c.old_value IS NOT NULL AND c.new_value IS NULL)
       OR c.old_value <> c.new_value
       OR DATALENGTH(c.old_value) <> DATALENGTH(c.new_value);
END;
GO

CREATE TRIGGER dbo.trg_sped_referrals_record_changes
ON dbo.sped_referrals
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;
    INSERT INTO dbo.record_changes
        (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'sped_referrals',
        COALESCE(i.id, d.id),
        CASE WHEN d.id IS NULL THEN 'INSERT' WHEN i.id IS NULL THEN 'DELETE' ELSE 'UPDATE' END,
        c.column_name, c.old_value, c.new_value,
        TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_actor_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
    FROM inserted AS i
    FULL OUTER JOIN deleted AS d ON d.id = i.id
    CROSS APPLY (VALUES
        (N'student_id', CAST(d.student_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.student_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'referral_track', CAST(d.referral_track AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.referral_track AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'referral_source', CAST(d.referral_source AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.referral_source AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'status', CAST(d.status AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.status AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'response_due_on', CAST(d.response_due_on AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.response_due_on AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'responded_on', CAST(d.responded_on AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.responded_on AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'assigned_user_id', CAST(d.assigned_user_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.assigned_user_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2)
    ) AS c (column_name, old_value, new_value)
    WHERE (c.old_value IS NULL AND c.new_value IS NOT NULL)
       OR (c.old_value IS NOT NULL AND c.new_value IS NULL)
       OR c.old_value <> c.new_value
       OR DATALENGTH(c.old_value) <> DATALENGTH(c.new_value);
END;
GO

CREATE TRIGGER dbo.trg_sped_evaluations_record_changes
ON dbo.sped_evaluations
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;
    INSERT INTO dbo.record_changes
        (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'sped_evaluations',
        COALESCE(i.id, d.id),
        CASE WHEN d.id IS NULL THEN 'INSERT' WHEN i.id IS NULL THEN 'DELETE' ELSE 'UPDATE' END,
        c.column_name, c.old_value, c.new_value,
        TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_actor_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
    FROM inserted AS i
    FULL OUTER JOIN deleted AS d ON d.id = i.id
    CROSS APPLY (VALUES
        (N'student_id', CAST(d.student_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.student_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'evaluation_type', CAST(d.evaluation_type AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.evaluation_type AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'status', CAST(d.status AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.status AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'parent_consent_received_on', CAST(d.parent_consent_received_on AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.parent_consent_received_on AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'statutory_due_on', CAST(d.statutory_due_on AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.statutory_due_on AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'mutually_extended_due_on', CAST(d.mutually_extended_due_on AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.mutually_extended_due_on AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'eligibility_outcome', CAST(d.eligibility_outcome AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.eligibility_outcome AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'determined_primary_disability', CAST(d.determined_primary_disability AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.determined_primary_disability AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'next_triennial_due_on', CAST(d.next_triennial_due_on AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.next_triennial_due_on AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2)
    ) AS c (column_name, old_value, new_value)
    WHERE (c.old_value IS NULL AND c.new_value IS NOT NULL)
       OR (c.old_value IS NOT NULL AND c.new_value IS NULL)
       OR c.old_value <> c.new_value
       OR DATALENGTH(c.old_value) <> DATALENGTH(c.new_value);
END;
GO

-- Evaluation assessments audit trigger records metadata and SHA-256 digest of report_ciphertext ONLY.
CREATE TRIGGER dbo.trg_sped_evaluation_assessments_record_changes
ON dbo.sped_evaluation_assessments
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;
    INSERT INTO dbo.record_changes
        (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'sped_evaluation_assessments',
        COALESCE(i.id, d.id),
        CASE WHEN d.id IS NULL THEN 'INSERT' WHEN i.id IS NULL THEN 'DELETE' ELSE 'UPDATE' END,
        c.column_name, c.old_value, c.new_value,
        TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_actor_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
    FROM inserted AS i
    FULL OUTER JOIN deleted AS d ON d.id = i.id
    CROSS APPLY (VALUES
        (N'evaluation_id', CAST(d.evaluation_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.evaluation_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'student_id', CAST(d.student_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.student_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'domain', CAST(d.domain AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.domain AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'instrument_name', CAST(d.instrument_name AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.instrument_name AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'evaluator_user_id', CAST(d.evaluator_user_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.evaluator_user_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'administered_on', CAST(d.administered_on AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.administered_on AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'status', CAST(d.status AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.status AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'is_tier3_sealed', CAST(d.is_tier3_sealed AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.is_tier3_sealed AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'kek_version', CAST(d.kek_version AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.kek_version AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'report_ciphertext_sha256',
            CAST(CASE WHEN d.report_ciphertext IS NOT NULL THEN CONVERT(NVARCHAR(64), HASHBYTES('SHA2_256', d.report_ciphertext), 2) END AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(CASE WHEN i.report_ciphertext IS NOT NULL THEN CONVERT(NVARCHAR(64), HASHBYTES('SHA2_256', i.report_ciphertext), 2) END AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2)
    ) AS c (column_name, old_value, new_value)
    WHERE (c.old_value IS NULL AND c.new_value IS NOT NULL)
       OR (c.old_value IS NOT NULL AND c.new_value IS NULL)
       OR c.old_value <> c.new_value
       OR DATALENGTH(c.old_value) <> DATALENGTH(c.new_value);
END;
GO

CREATE TRIGGER dbo.trg_plan_goal_benchmarks_record_changes
ON dbo.plan_goal_benchmarks
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;
    INSERT INTO dbo.record_changes
        (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'plan_goal_benchmarks',
        COALESCE(i.id, d.id),
        CASE WHEN d.id IS NULL THEN 'INSERT' WHEN i.id IS NULL THEN 'DELETE' ELSE 'UPDATE' END,
        c.column_name, c.old_value, c.new_value,
        TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_actor_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
    FROM inserted AS i
    FULL OUTER JOIN deleted AS d ON d.id = i.id
    CROSS APPLY (VALUES
        (N'plan_goal_id', CAST(d.plan_goal_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.plan_goal_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'sequence_number', CAST(d.sequence_number AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.sequence_number AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'status', CAST(d.status AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.status AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'target_date', CAST(d.target_date AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.target_date AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'active', CAST(d.active AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.active AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2)
    ) AS c (column_name, old_value, new_value)
    WHERE (c.old_value IS NULL AND c.new_value IS NOT NULL)
       OR (c.old_value IS NOT NULL AND c.new_value IS NULL)
       OR c.old_value <> c.new_value
       OR DATALENGTH(c.old_value) <> DATALENGTH(c.new_value);
END;
GO

CREATE TRIGGER dbo.trg_plan_transition_plans_record_changes
ON dbo.plan_transition_plans
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;
    INSERT INTO dbo.record_changes
        (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'plan_transition_plans',
        COALESCE(i.id, d.id),
        CASE WHEN d.id IS NULL THEN 'INSERT' WHEN i.id IS NULL THEN 'DELETE' ELSE 'UPDATE' END,
        c.column_name, c.old_value, c.new_value,
        TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_actor_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
    FROM inserted AS i
    FULL OUTER JOIN deleted AS d ON d.id = i.id
    CROSS APPLY (VALUES
        (N'support_plan_id', CAST(d.support_plan_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.support_plan_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'linked_edp_id', CAST(d.linked_edp_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.linked_edp_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'agency_invite_consent_obtained', CAST(d.agency_invite_consent_obtained AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.agency_invite_consent_obtained AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'transfer_of_rights_age17_notified', CAST(d.transfer_of_rights_age17_notified AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.transfer_of_rights_age17_notified AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'rights_transferred_at_18_on', CAST(d.rights_transferred_at_18_on AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.rights_transferred_at_18_on AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'court_guardianship_on_file', CAST(d.court_guardianship_on_file AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.court_guardianship_on_file AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2)
    ) AS c (column_name, old_value, new_value)
    WHERE (c.old_value IS NULL AND c.new_value IS NOT NULL)
       OR (c.old_value IS NOT NULL AND c.new_value IS NULL)
       OR c.old_value <> c.new_value
       OR DATALENGTH(c.old_value) <> DATALENGTH(c.new_value);
END;
GO

CREATE TRIGGER dbo.trg_sped_behavior_plans_record_changes
ON dbo.sped_behavior_plans
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;
    INSERT INTO dbo.record_changes
        (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'sped_behavior_plans',
        COALESCE(i.id, d.id),
        CASE WHEN d.id IS NULL THEN 'INSERT' WHEN i.id IS NULL THEN 'DELETE' ELSE 'UPDATE' END,
        c.column_name, c.old_value, c.new_value,
        TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_actor_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
    FROM inserted AS i
    FULL OUTER JOIN deleted AS d ON d.id = i.id
    CROSS APPLY (VALUES
        (N'support_plan_id', CAST(d.support_plan_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.support_plan_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'plan_kind', CAST(d.plan_kind AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.plan_kind AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'status', CAST(d.status AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.status AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'effective_on', CAST(d.effective_on AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.effective_on AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'applies_to_host_schools', CAST(d.applies_to_host_schools AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.applies_to_host_schools AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2)
    ) AS c (column_name, old_value, new_value)
    WHERE (c.old_value IS NULL AND c.new_value IS NOT NULL)
       OR (c.old_value IS NOT NULL AND c.new_value IS NULL)
       OR c.old_value <> c.new_value
       OR DATALENGTH(c.old_value) <> DATALENGTH(c.new_value);
END;
GO

CREATE TRIGGER dbo.trg_sped_mdr_reviews_record_changes
ON dbo.sped_mdr_reviews
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;
    INSERT INTO dbo.record_changes
        (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'sped_mdr_reviews',
        COALESCE(i.id, d.id),
        CASE WHEN d.id IS NULL THEN 'INSERT' WHEN i.id IS NULL THEN 'DELETE' ELSE 'UPDATE' END,
        c.column_name, c.old_value, c.new_value,
        TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_actor_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
    FROM inserted AS i
    FULL OUTER JOIN deleted AS d ON d.id = i.id
    CROSS APPLY (VALUES
        (N'student_id', CAST(d.student_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.student_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'trigger_basis', CAST(d.trigger_basis AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.trigger_basis AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'cumulative_removal_days', CAST(d.cumulative_removal_days AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.cumulative_removal_days AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'status', CAST(d.status AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.status AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'mdr_due_on', CAST(d.mdr_due_on AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.mdr_due_on AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'mdr_held_on', CAST(d.mdr_held_on AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.mdr_held_on AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'is_manifestation', CAST(d.is_manifestation AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.is_manifestation AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'special_circumstance_iaes', CAST(d.special_circumstance_iaes AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.special_circumstance_iaes AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2)
    ) AS c (column_name, old_value, new_value)
    WHERE (c.old_value IS NULL AND c.new_value IS NOT NULL)
       OR (c.old_value IS NOT NULL AND c.new_value IS NULL)
       OR c.old_value <> c.new_value
       OR DATALENGTH(c.old_value) <> DATALENGTH(c.new_value);
END;
GO

CREATE TRIGGER dbo.trg_sped_meetings_record_changes
ON dbo.sped_meetings
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;
    INSERT INTO dbo.record_changes
        (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'sped_meetings',
        COALESCE(i.id, d.id),
        CASE WHEN d.id IS NULL THEN 'INSERT' WHEN i.id IS NULL THEN 'DELETE' ELSE 'UPDATE' END,
        c.column_name, c.old_value, c.new_value,
        TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_actor_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
    FROM inserted AS i
    FULL OUTER JOIN deleted AS d ON d.id = i.id
    CROSS APPLY (VALUES
        (N'student_id', CAST(d.student_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.student_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'meeting_type', CAST(d.meeting_type AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.meeting_type AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'status', CAST(d.status AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.status AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'scheduled_start_utc', CAST(d.scheduled_start_utc AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.scheduled_start_utc AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'parent_participation_mode', CAST(d.parent_participation_mode AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.parent_participation_mode AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'held_on', CAST(d.held_on AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.held_on AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2)
    ) AS c (column_name, old_value, new_value)
    WHERE (c.old_value IS NULL AND c.new_value IS NOT NULL)
       OR (c.old_value IS NOT NULL AND c.new_value IS NULL)
       OR c.old_value <> c.new_value
       OR DATALENGTH(c.old_value) <> DATALENGTH(c.new_value);
END;
GO

CREATE TRIGGER dbo.trg_sped_prior_written_notices_record_changes
ON dbo.sped_prior_written_notices
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;
    INSERT INTO dbo.record_changes
        (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'sped_prior_written_notices',
        COALESCE(i.id, d.id),
        CASE WHEN d.id IS NULL THEN 'INSERT' WHEN i.id IS NULL THEN 'DELETE' ELSE 'UPDATE' END,
        c.column_name, c.old_value, c.new_value,
        TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_actor_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
    FROM inserted AS i
    FULL OUTER JOIN deleted AS d ON d.id = i.id
    CROSS APPLY (VALUES
        (N'student_id', CAST(d.student_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.student_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'notice_action_category', CAST(d.notice_action_category AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.notice_action_category AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'status', CAST(d.status AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.status AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'language_code', CAST(d.language_code AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.language_code AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'snapshot_sha256_hex', CAST(d.snapshot_sha256_hex AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.snapshot_sha256_hex AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'finalized_at', CAST(d.finalized_at AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.finalized_at AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'delivered_to_portal_at', CAST(d.delivered_to_portal_at AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.delivered_to_portal_at AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2)
    ) AS c (column_name, old_value, new_value)
    WHERE (c.old_value IS NULL AND c.new_value IS NOT NULL)
       OR (c.old_value IS NOT NULL AND c.new_value IS NULL)
       OR c.old_value <> c.new_value
       OR DATALENGTH(c.old_value) <> DATALENGTH(c.new_value);
END;
GO

CREATE TRIGGER dbo.trg_plan_service_providers_record_changes
ON dbo.plan_service_providers
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;
    INSERT INTO dbo.record_changes
        (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'plan_service_providers',
        COALESCE(i.id, d.id),
        CASE WHEN d.id IS NULL THEN 'INSERT' WHEN i.id IS NULL THEN 'DELETE' ELSE 'UPDATE' END,
        c.column_name, c.old_value, c.new_value,
        TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_actor_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
    FROM inserted AS i
    FULL OUTER JOIN deleted AS d ON d.id = i.id
    CROSS APPLY (VALUES
        (N'support_plan_id', CAST(d.support_plan_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.support_plan_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'provider_user_id', CAST(d.provider_user_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.provider_user_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'discipline', CAST(d.discipline AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.discipline AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'requires_cosign', CAST(d.requires_cosign AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.requires_cosign AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'supervisor_user_id', CAST(d.supervisor_user_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.supervisor_user_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'starts_on', CAST(d.starts_on AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.starts_on AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'ends_on', CAST(d.ends_on AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.ends_on AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'active', CAST(d.active AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.active AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2)
    ) AS c (column_name, old_value, new_value)
    WHERE (c.old_value IS NULL AND c.new_value IS NOT NULL)
       OR (c.old_value IS NOT NULL AND c.new_value IS NULL)
       OR c.old_value <> c.new_value
       OR DATALENGTH(c.old_value) <> DATALENGTH(c.new_value);
END;
GO

CREATE TRIGGER dbo.trg_sped_service_delivery_sessions_record_changes
ON dbo.sped_service_delivery_sessions
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;
    INSERT INTO dbo.record_changes
        (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'sped_service_delivery_sessions',
        COALESCE(i.id, d.id),
        CASE WHEN d.id IS NULL THEN 'INSERT' WHEN i.id IS NULL THEN 'DELETE' ELSE 'UPDATE' END,
        c.column_name, c.old_value, c.new_value,
        TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_actor_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
    FROM inserted AS i
    FULL OUTER JOIN deleted AS d ON d.id = i.id
    CROSS APPLY (VALUES
        (N'support_plan_id', CAST(d.support_plan_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.support_plan_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'session_date', CAST(d.session_date AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.session_date AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'session_status', CAST(d.session_status AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.session_status AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'delivered_minutes', CAST(d.delivered_minutes AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.delivered_minutes AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'makeup_owed_minutes', CAST(d.makeup_owed_minutes AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.makeup_owed_minutes AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'cosign_status', CAST(d.cosign_status AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.cosign_status AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'cosigned_by_user_id', CAST(d.cosigned_by_user_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.cosigned_by_user_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'voided_at', CAST(d.voided_at AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.voided_at AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2)
    ) AS c (column_name, old_value, new_value)
    WHERE (c.old_value IS NULL AND c.new_value IS NOT NULL)
       OR (c.old_value IS NOT NULL AND c.new_value IS NULL)
       OR c.old_value <> c.new_value
       OR DATALENGTH(c.old_value) <> DATALENGTH(c.new_value);
END;
GO

CREATE TRIGGER dbo.trg_sped_goal_progress_reports_record_changes
ON dbo.sped_goal_progress_reports
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;
    INSERT INTO dbo.record_changes
        (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'sped_goal_progress_reports',
        COALESCE(i.id, d.id),
        CASE WHEN d.id IS NULL THEN 'INSERT' WHEN i.id IS NULL THEN 'DELETE' ELSE 'UPDATE' END,
        c.column_name, c.old_value, c.new_value,
        TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_actor_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
    FROM inserted AS i
    FULL OUTER JOIN deleted AS d ON d.id = i.id
    CROSS APPLY (VALUES
        (N'support_plan_id', CAST(d.support_plan_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.support_plan_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'grading_period_id', CAST(d.grading_period_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.grading_period_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'status', CAST(d.status AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.status AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'published_to_portal', CAST(d.published_to_portal AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.published_to_portal AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'published_at', CAST(d.published_at AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.published_at AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2)
    ) AS c (column_name, old_value, new_value)
    WHERE (c.old_value IS NULL AND c.new_value IS NOT NULL)
       OR (c.old_value IS NOT NULL AND c.new_value IS NULL)
       OR c.old_value <> c.new_value
       OR DATALENGTH(c.old_value) <> DATALENGTH(c.new_value);
END;
GO

CREATE TRIGGER dbo.trg_sped_medicaid_consents_record_changes
ON dbo.sped_medicaid_consents
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;
    INSERT INTO dbo.record_changes
        (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'sped_medicaid_consents',
        COALESCE(i.id, d.id),
        CASE WHEN d.id IS NULL THEN 'INSERT' WHEN i.id IS NULL THEN 'DELETE' ELSE 'UPDATE' END,
        c.column_name, c.old_value, c.new_value,
        TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_actor_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
    FROM inserted AS i
    FULL OUTER JOIN deleted AS d ON d.id = i.id
    CROSS APPLY (VALUES
        (N'student_id', CAST(d.student_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.student_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'consent_status', CAST(d.consent_status AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.consent_status AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'consented_on', CAST(d.consented_on AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.consented_on AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'revoked_on', CAST(d.revoked_on AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.revoked_on AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'last_annual_notice_on', CAST(d.last_annual_notice_on AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.last_annual_notice_on AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'physician_referral_on', CAST(d.physician_referral_on AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.physician_referral_on AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2)
    ) AS c (column_name, old_value, new_value)
    WHERE (c.old_value IS NULL AND c.new_value IS NOT NULL)
       OR (c.old_value IS NOT NULL AND c.new_value IS NULL)
       OR c.old_value <> c.new_value
       OR DATALENGTH(c.old_value) <> DATALENGTH(c.new_value);
END;
GO

CREATE TRIGGER dbo.trg_student_el_profiles_record_changes
ON dbo.student_el_profiles
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;
    INSERT INTO dbo.record_changes
        (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'student_el_profiles',
        COALESCE(i.id, d.id),
        CASE WHEN d.id IS NULL THEN 'INSERT' WHEN i.id IS NULL THEN 'DELETE' ELSE 'UPDATE' END,
        c.column_name, c.old_value, c.new_value,
        TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_actor_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
    FROM inserted AS i
    FULL OUTER JOIN deleted AS d ON d.id = i.id
    CROSS APPLY (VALUES
        (N'student_id', CAST(d.student_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.student_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'home_language_code', CAST(d.home_language_code AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.home_language_code AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'el_status', CAST(d.el_status AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.el_status AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'flep_monitoring_year', CAST(d.flep_monitoring_year AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.flep_monitoring_year AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'wida_composite_score', CAST(d.wida_composite_score AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.wida_composite_score AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'parent_waived_el_services', CAST(d.parent_waived_el_services AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.parent_waived_el_services AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2)
    ) AS c (column_name, old_value, new_value)
    WHERE (c.old_value IS NULL AND c.new_value IS NOT NULL)
       OR (c.old_value IS NOT NULL AND c.new_value IS NULL)
       OR c.old_value <> c.new_value
       OR DATALENGTH(c.old_value) <> DATALENGTH(c.new_value);
END;
GO

CREATE TRIGGER dbo.trg_student_program_enrollments_record_changes
ON dbo.student_program_enrollments
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;
    INSERT INTO dbo.record_changes
        (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'student_program_enrollments',
        COALESCE(i.id, d.id),
        CASE WHEN d.id IS NULL THEN 'INSERT' WHEN i.id IS NULL THEN 'DELETE' ELSE 'UPDATE' END,
        c.column_name, c.old_value, c.new_value,
        TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_actor_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
    FROM inserted AS i
    FULL OUTER JOIN deleted AS d ON d.id = i.id
    CROSS APPLY (VALUES
        (N'student_id', CAST(d.student_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.student_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'program_code', CAST(d.program_code AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.program_code AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'status', CAST(d.status AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.status AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'identified_on', CAST(d.identified_on AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.identified_on AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'exited_on', CAST(d.exited_on AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.exited_on AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2)
    ) AS c (column_name, old_value, new_value)
    WHERE (c.old_value IS NULL AND c.new_value IS NOT NULL)
       OR (c.old_value IS NOT NULL AND c.new_value IS NULL)
       OR c.old_value <> c.new_value
       OR DATALENGTH(c.old_value) <> DATALENGTH(c.new_value);
END;
GO

-- Sealed stability cases audit trigger records metadata and SHA-256 digest of notes_ciphertext ONLY.
CREATE TRIGGER dbo.trg_student_stability_cases_record_changes
ON dbo.student_stability_cases
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;
    INSERT INTO dbo.record_changes
        (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'student_stability_cases',
        COALESCE(i.id, d.id),
        CASE WHEN d.id IS NULL THEN 'INSERT' WHEN i.id IS NULL THEN 'DELETE' ELSE 'UPDATE' END,
        c.column_name, c.old_value, c.new_value,
        TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_actor_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
    FROM inserted AS i
    FULL OUTER JOIN deleted AS d ON d.id = i.id
    CROSS APPLY (VALUES
        (N'program_type', CAST(d.program_type AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.program_type AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'status', CAST(d.status AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.status AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'school_of_origin_id', CAST(d.school_of_origin_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.school_of_origin_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'liaison_user_id', CAST(d.liaison_user_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.liaison_user_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'kek_version', CAST(d.kek_version AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.kek_version AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'notes_ciphertext_sha256',
            CAST(CASE WHEN d.notes_ciphertext IS NOT NULL THEN CONVERT(NVARCHAR(64), HASHBYTES('SHA2_256', d.notes_ciphertext), 2) END AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(CASE WHEN i.notes_ciphertext IS NOT NULL THEN CONVERT(NVARCHAR(64), HASHBYTES('SHA2_256', i.notes_ciphertext), 2) END AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2)
    ) AS c (column_name, old_value, new_value)
    WHERE (c.old_value IS NULL AND c.new_value IS NOT NULL)
       OR (c.old_value IS NOT NULL AND c.new_value IS NULL)
       OR c.old_value <> c.new_value
       OR DATALENGTH(c.old_value) <> DATALENGTH(c.new_value);
END;
GO

CREATE TRIGGER dbo.trg_student_stability_access_grants_record_changes
ON dbo.student_stability_access_grants
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;
    INSERT INTO dbo.record_changes
        (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'student_stability_access_grants',
        COALESCE(i.id, d.id),
        CASE WHEN d.id IS NULL THEN 'INSERT' WHEN i.id IS NULL THEN 'DELETE' ELSE 'UPDATE' END,
        c.column_name, c.old_value, c.new_value,
        TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_actor_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
    FROM inserted AS i
    FULL OUTER JOIN deleted AS d ON d.id = i.id
    CROSS APPLY (VALUES
        (N'stability_case_id', CAST(d.stability_case_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.stability_case_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'user_id', CAST(d.user_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.user_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'granted_by_user_id', CAST(d.granted_by_user_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.granted_by_user_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'expires_at', CAST(d.expires_at AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.expires_at AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'revoked_at', CAST(d.revoked_at AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.revoked_at AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2)
    ) AS c (column_name, old_value, new_value)
    WHERE (c.old_value IS NULL AND c.new_value IS NOT NULL)
       OR (c.old_value IS NOT NULL AND c.new_value IS NULL)
       OR c.old_value <> c.new_value
       OR DATALENGTH(c.old_value) <> DATALENGTH(c.new_value);
END;
GO

-- ---- F. Explicit DENY to sis_query on all 24 new base tables ------------------------------------------

DENY SELECT, INSERT, UPDATE, DELETE ON dbo.sped_district_settings TO sis_query;
DENY SELECT, INSERT, UPDATE, DELETE ON dbo.sped_referrals TO sis_query;
DENY SELECT, INSERT, UPDATE, DELETE ON dbo.sped_evaluations TO sis_query;
DENY SELECT, INSERT, UPDATE, DELETE ON dbo.sped_evaluation_assessments TO sis_query;
DENY SELECT, INSERT, UPDATE, DELETE ON dbo.plan_goal_benchmarks TO sis_query;
DENY SELECT, INSERT, UPDATE, DELETE ON dbo.plan_transition_plans TO sis_query;
DENY SELECT, INSERT, UPDATE, DELETE ON dbo.sped_behavior_plans TO sis_query;
DENY SELECT, INSERT, UPDATE, DELETE ON dbo.sped_mdr_reviews TO sis_query;
DENY SELECT, INSERT, UPDATE, DELETE ON dbo.sped_meetings TO sis_query;
DENY SELECT, INSERT, UPDATE, DELETE ON dbo.sped_prior_written_notices TO sis_query;
DENY SELECT, INSERT, UPDATE, DELETE ON dbo.sped_procedural_safeguards_logs TO sis_query;
DENY SELECT, INSERT, UPDATE, DELETE ON dbo.sped_consent_signatures TO sis_query;
DENY SELECT, INSERT, UPDATE, DELETE ON dbo.plan_service_providers TO sis_query;
DENY SELECT, INSERT, UPDATE, DELETE ON dbo.sped_service_delivery_sessions TO sis_query;
DENY SELECT, INSERT, UPDATE, DELETE ON dbo.sped_goal_progress_reports TO sis_query;
DENY SELECT, INSERT, UPDATE, DELETE ON dbo.sped_goal_progress_entries TO sis_query;
DENY SELECT, INSERT, UPDATE, DELETE ON dbo.plan_accommodation_receipts TO sis_query;
DENY SELECT, INSERT, UPDATE, DELETE ON dbo.sped_medicaid_consents TO sis_query;
DENY SELECT, INSERT, UPDATE, DELETE ON dbo.sped_medicaid_claim_batches TO sis_query;
DENY SELECT, INSERT, UPDATE, DELETE ON dbo.sped_medicaid_claim_lines TO sis_query;
DENY SELECT, INSERT, UPDATE, DELETE ON dbo.student_el_profiles TO sis_query;
DENY SELECT, INSERT, UPDATE, DELETE ON dbo.student_program_enrollments TO sis_query;
DENY SELECT, INSERT, UPDATE, DELETE ON dbo.student_stability_cases TO sis_query;
DENY SELECT, INSERT, UPDATE, DELETE ON dbo.student_stability_access_grants TO sis_query;
GO
