-- District database: School Health, Clinic & Immunizations (MCIR) (V017).
--
-- Unified upfront schema for Phase 1 (Tier-1 life-safety alerts, Michigan MCIR / SIRS compliance,
-- Kindergarten Vision/Hearing/KOHA screenings, Tier-3 AES-256-GCM encrypted clinical notes) and
-- Phase 2 (Daily Clinic Log, Attendance dismissal bridge, Medication Orders, MAR & controlled
-- substance append-only ledgers).
--
-- Strict SQL Server & Hydrogen invariants:
--   * BIGINT IDENTITY(1,1) PKs everywhere; DATETIME2(3) UTC timestamps.
--   * Zero ON DELETE CASCADE, zero FLOAT/REAL, zero CREATE SECURITY POLICY.
--   * Audit triggers into dbo.record_changes (health_clinical_notes logs ONLY SHA-256 hash).
--   * Append-only triggers (THROW 51020) on health_medication_inventory_txns & health_mar_administrations.
--   * Explicit DENY on all dbo.health_* tables to sis_query.

-- ---- A. District module switch, roles & permissions ----------------------------------------------------

IF NOT EXISTS (SELECT 1 FROM dbo.district_modules WHERE module_key = N'health')
    INSERT INTO dbo.district_modules (module_key, enabled) VALUES (N'health', 1);
GO

INSERT INTO dbo.permissions (permission_key, area, label, description, sensitive, default_role_keys, sort_order) VALUES
(N'health.view_safety_alerts', N'Health', N'View life-safety health alerts', N'View Tier-1 life-safety alert chips, Staff Action Cards, and neutral clinic presence within normal reach.', 0, N'school_nurse,health_aide,teacher,attendance_clerk,counselor,school_admin,registrar,district_admin,case_manager,sped_director', 470),
(N'health.manage_safety_alerts', N'Health', N'Manage life-safety health alerts', N'Create, edit, and deactivate Tier-1 life-safety alerts and Emergency Action Plan cards.', 1, N'school_nurse,health_aide', 480),
(N'health.desk', N'Health', N'Health workspace', N'Shows Health in Quick Launch and opens the Health workspace.', 0, N'school_nurse,health_aide,registrar,school_admin,district_admin', 490),
(N'health.immunizations', N'Health', N'Immunizations & MCIR', N'Manage student immunization doses, LHD waivers, MCIR cohort compliance, exports, and reconciliation.', 0, N'school_nurse,health_aide,registrar,school_admin,district_admin', 500),
(N'health.screenings', N'Health', N'Health screenings', N'View and record Kindergarten Vision, Hearing, Dental (KOHA), and building health screenings.', 0, N'school_nurse,health_aide,registrar,school_admin,district_admin', 510),
(N'health.clinic_log', N'Health', N'Daily clinic log', N'Check students in and out of the clinic, log visits and dispositions, and trigger attendance dismissal handoffs.', 1, N'school_nurse,health_aide', 520),
(N'health.mar', N'Health', N'Medication administration (MAR)', N'Manage medication inventory, log scheduled/PRN administrations, and act as second-staff witness.', 1, N'school_nurse,health_aide', 530),
(N'health.manage_med_orders', N'Health', N'Manage medication orders', N'Create and update student medication orders.', 1, N'school_nurse,health_aide', 540),
(N'health.rn_cosign', N'Health', N'RN co-sign', N'Co-sign and activate medication orders and approve Emergency Action Plans when RN co-sign is required.', 1, N'school_nurse', 550),
(N'health.clinical_notes', N'Health', N'Restricted nurse clinical notes', N'Create, read, decrypt, and print Tier-3 encrypted nurse clinical notes and manage per-student health access grants.', 1, N'school_nurse', 560),
(N'todos.health_mcir_threshold_risk', N'To-Dos', N'Receives "MCIR compliance threshold risk"', N'Alerts staff when a building is below the Nov 1 (90%) or Feb 1 (95%) immunization compliance target.', 0, N'school_nurse,health_aide,registrar,school_admin,district_admin', 570),
(N'todos.health_provisional_expiring', N'To-Dos', N'Receives "Immunization provisional expiring"', N'Alerts staff when a student''s immunization provisional grace period expires within 14 days or is overdue.', 0, N'school_nurse,health_aide,registrar', 580),
(N'todos.health_k_screening_missing', N'To-Dos', N'Receives "Kindergarten screening missing"', N'Alerts staff for Kindergarten students missing Vision, Hearing, or Dental (KOHA) documentation.', 0, N'school_nurse,health_aide,registrar', 590),
(N'todos.health_med_due_overdue', N'To-Dos', N'Receives "Scheduled medication overdue"', N'Alerts clinic staff when a scheduled daily medication passes its administration window.', 0, N'school_nurse,health_aide', 600),
(N'todos.health_med_expiring', N'To-Dos', N'Receives "Medication expiring or low stock"', N'Alerts clinic staff when rescue medications or inventory lots expire within 30 days or fall low.', 0, N'school_nurse,health_aide', 610);

INSERT INTO dbo.roles (role_key, name, built_in, reach, scope_rule, assignable_by) VALUES
(N'school_nurse', N'School nurse', 1, N'all_enrollments',  N'either', N'district_admins'),
(N'health_aide',  N'Health aide',  1, N'open_enrollments', N'either', N'school_admins');

-- Grant new health & health-todo permissions to built-in roles.
INSERT INTO dbo.role_permissions (role_id, permission_key)
SELECT r.id, p.permission_key
FROM dbo.permissions AS p
CROSS APPLY STRING_SPLIT(p.default_role_keys, N',') AS d
JOIN dbo.roles AS r ON r.role_key = LTRIM(RTRIM(d.value))
WHERE p.permission_key LIKE N'health.%' OR p.permission_key LIKE N'todos.health_%';

-- Grant existing baseline operational permissions to school_nurse & health_aide.
UPDATE dbo.permissions
SET default_role_keys = default_role_keys + N',school_nurse,health_aide'
WHERE permission_key IN (N'students.menu', N'sections.view_any', N'outreach.use', N'data.query')
  AND default_role_keys NOT LIKE N'%school_nurse%';

UPDATE dbo.permissions
SET default_role_keys = default_role_keys + N',school_nurse'
WHERE permission_key = N'sped.view_accommodations'
  AND default_role_keys NOT LIKE N'%school_nurse%';

INSERT INTO dbo.role_permissions (role_id, permission_key)
SELECT r.id, p.permission_key
FROM dbo.roles AS r
JOIN dbo.permissions AS p ON p.permission_key IN (N'students.menu', N'sections.view_any', N'outreach.use', N'data.query')
WHERE r.role_key IN (N'school_nurse', N'health_aide')
  AND NOT EXISTS (
      SELECT 1 FROM dbo.role_permissions rp WHERE rp.role_id = r.id AND rp.permission_key = p.permission_key
  );

INSERT INTO dbo.role_permissions (role_id, permission_key)
SELECT r.id, N'sped.view_accommodations'
FROM dbo.roles AS r
WHERE r.role_key = N'school_nurse'
  AND NOT EXISTS (
      SELECT 1 FROM dbo.role_permissions rp WHERE rp.role_id = r.id AND rp.permission_key = N'sped.view_accommodations'
  );
GO

-- ---- B. Existing table extensions (Attendance source & Outreach Age-18 / multilingual) -----------------

ALTER TABLE dbo.attendance_records DROP CONSTRAINT ck_attendance_records_source;
GO
ALTER TABLE dbo.attendance_records ADD CONSTRAINT ck_attendance_records_source
    CHECK (source IN (N'teacher', N'clerk', N'barcode', N'excuse', N'import', N'rollup', N'health'));
GO

ALTER TABLE dbo.outreach_deliveries DROP CONSTRAINT ck_outreach_deliveries_status;
GO
ALTER TABLE dbo.outreach_deliveries ADD
    language_code       NVARCHAR(16)  COLLATE Latin1_General_100_CI_AS NULL,
    rendered_body_text  NVARCHAR(MAX) NULL,
    CONSTRAINT ck_outreach_deliveries_status CHECK (status IN (
        N'queued', N'sent', N'delivered', N'answered', N'voicemail',
        N'suppressed_opt_out', N'suppressed_quiet_hours', N'suppressed_ferpa_age_18', N'failed'
    ));
GO

-- ---- C. 15 Health & Clinic Tables (zero CASCADE, zero FLOAT/REAL) --------------------------------------

-- 1. District health settings (single row id = 1).
CREATE TABLE dbo.health_district_settings (
    id                               TINYINT      NOT NULL CONSTRAINT df_health_settings_id DEFAULT 1,
    require_rn_cosign_med_orders     BIT          NOT NULL CONSTRAINT df_health_settings_rn DEFAULT 0,
    attendance_dismissal_mode        NVARCHAR(24) COLLATE Latin1_General_100_CI_AS NOT NULL CONSTRAINT df_health_settings_att DEFAULT N'clerk_handoff',
    controlled_med_witness_required  BIT          NOT NULL CONSTRAINT df_health_settings_witness DEFAULT 1,
    mcir_nov1_threshold_bps          INT          NOT NULL CONSTRAINT df_health_settings_nov1 DEFAULT 9000,
    mcir_feb1_threshold_bps          INT          NOT NULL CONSTRAINT df_health_settings_feb1 DEFAULT 9500,
    updated_by_user_id               BIGINT       NULL,
    updated_at                       DATETIME2(3) NOT NULL CONSTRAINT df_health_settings_updated DEFAULT SYSUTCDATETIME(),
    CONSTRAINT pk_health_district_settings PRIMARY KEY (id),
    CONSTRAINT ck_health_settings_singleton CHECK (id = 1),
    CONSTRAINT fk_health_settings_user FOREIGN KEY (updated_by_user_id) REFERENCES dbo.users (id) ON DELETE NO ACTION,
    CONSTRAINT ck_health_settings_att_mode CHECK (attendance_dismissal_mode IN (N'clerk_handoff', N'direct_excused')),
    CONSTRAINT ck_health_settings_nov1 CHECK (mcir_nov1_threshold_bps BETWEEN 5000 AND 10000),
    CONSTRAINT ck_health_settings_feb1 CHECK (mcir_feb1_threshold_bps BETWEEN 5000 AND 10000)
);

INSERT INTO dbo.health_district_settings (id) VALUES (1);

-- 2. Tier 1: Life-safety health alerts & Emergency Action Cards.
CREATE TABLE dbo.health_alerts (
    id                       BIGINT IDENTITY(1,1) NOT NULL,
    student_id               BIGINT         NOT NULL,
    school_id                BIGINT         NOT NULL,
    alert_category           NVARCHAR(32)   COLLATE Latin1_General_100_CI_AS NOT NULL,
    severity                 NVARCHAR(16)   COLLATE Latin1_General_100_CI_AS NOT NULL,
    chip_label               NVARCHAR(60)   COLLATE Latin1_General_100_CI_AI_SC NOT NULL,
    compact_chip_label       NVARCHAR(24)   COLLATE Latin1_General_100_CI_AI_SC NOT NULL,
    action_summary           NVARCHAR(1000) NOT NULL,
    rescue_med_location      NVARCHAR(200)  NULL,
    emergency_protocol_json  NVARCHAR(MAX)  NULL,
    applies_to_host_schools  BIT            NOT NULL CONSTRAINT df_health_alerts_host DEFAULT 1,
    active                   BIT            NOT NULL CONSTRAINT df_health_alerts_active DEFAULT 1,
    effective_on             DATE           NULL,
    review_due_on            DATE           NULL,
    approved_by_user_id      BIGINT         NULL,
    approved_at              DATETIME2(3)   NULL,
    created_by_user_id       BIGINT         NULL,
    row_version              ROWVERSION     NOT NULL,
    created_at               DATETIME2(3)   NOT NULL CONSTRAINT df_health_alerts_created DEFAULT SYSUTCDATETIME(),
    updated_at               DATETIME2(3)   NOT NULL CONSTRAINT df_health_alerts_updated DEFAULT SYSUTCDATETIME(),
    CONSTRAINT pk_health_alerts PRIMARY KEY (id),
    CONSTRAINT fk_health_alerts_student FOREIGN KEY (student_id) REFERENCES dbo.students (id) ON DELETE NO ACTION,
    CONSTRAINT fk_health_alerts_school FOREIGN KEY (school_id) REFERENCES dbo.schools (id) ON DELETE NO ACTION,
    CONSTRAINT fk_health_alerts_approver FOREIGN KEY (approved_by_user_id) REFERENCES dbo.users (id) ON DELETE NO ACTION,
    CONSTRAINT fk_health_alerts_creator FOREIGN KEY (created_by_user_id) REFERENCES dbo.users (id) ON DELETE NO ACTION,
    CONSTRAINT ck_health_alerts_category CHECK (alert_category IN (
        N'severe_allergy', N'asthma', N'diabetes', N'seizure', N'cardiac',
        N'bleeding_disorder', N'mobility_safety', N'other_safety'
    )),
    CONSTRAINT ck_health_alerts_severity CHECK (severity IN (N'life_threatening', N'high', N'standard')),
    CONSTRAINT ck_health_alerts_protocol_json CHECK (emergency_protocol_json IS NULL OR ISJSON(emergency_protocol_json) = 1)
);

CREATE INDEX ix_health_alerts_student_active
    ON dbo.health_alerts (student_id, active)
    INCLUDE (school_id, alert_category, severity, chip_label, compact_chip_label, applies_to_host_schools);

-- 3. Tier 2A: Local CVX immunization dose ledger.
CREATE TABLE dbo.health_immunization_doses (
    id                        BIGINT IDENTITY(1,1) NOT NULL,
    student_id                BIGINT        NOT NULL,
    cvx_code                  NVARCHAR(16)  COLLATE Latin1_General_100_CI_AS NOT NULL,
    vaccine_group             NVARCHAR(32)  COLLATE Latin1_General_100_CI_AS NOT NULL,
    administered_on           DATE          NOT NULL,
    dose_number               TINYINT       NULL,
    disease_history_verified  BIT           NOT NULL CONSTRAINT df_health_doses_disease DEFAULT 0,
    source                    NVARCHAR(24)  COLLATE Latin1_General_100_CI_AS NOT NULL CONSTRAINT df_health_doses_source DEFAULT N'provider_record',
    provider_name             NVARCHAR(200) COLLATE Latin1_General_100_CI_AI_SC NULL,
    lot_number                NVARCHAR(64)  COLLATE Latin1_General_100_CI_AS NULL,
    notes                     NVARCHAR(500) NULL,
    verified_by_user_id       BIGINT        NULL,
    verified_at               DATETIME2(3)  NULL,
    voided_at                 DATETIME2(3)  NULL,
    created_by_user_id        BIGINT        NULL,
    created_at                DATETIME2(3)  NOT NULL CONSTRAINT df_health_doses_created DEFAULT SYSUTCDATETIME(),
    updated_at                DATETIME2(3)  NOT NULL CONSTRAINT df_health_doses_updated DEFAULT SYSUTCDATETIME(),
    CONSTRAINT pk_health_immunization_doses PRIMARY KEY (id),
    CONSTRAINT fk_health_doses_student FOREIGN KEY (student_id) REFERENCES dbo.students (id) ON DELETE NO ACTION,
    CONSTRAINT fk_health_doses_verifier FOREIGN KEY (verified_by_user_id) REFERENCES dbo.users (id) ON DELETE NO ACTION,
    CONSTRAINT fk_health_doses_creator FOREIGN KEY (created_by_user_id) REFERENCES dbo.users (id) ON DELETE NO ACTION,
    CONSTRAINT ck_health_doses_group CHECK (vaccine_group IN (
        N'DTAP_TDAP', N'POLIO', N'MMR', N'HEPB', N'VARICELLA', N'MCV4',
        N'HIB', N'PCV', N'HEPA', N'FLU', N'COVID19', N'OTHER'
    )),
    CONSTRAINT ck_health_doses_num CHECK (dose_number IS NULL OR dose_number BETWEEN 1 AND 10),
    CONSTRAINT ck_health_doses_source CHECK (source IN (N'mcir_import', N'parent_record', N'provider_record', N'transfer_record'))
);

CREATE INDEX ix_health_imm_doses_student
    ON dbo.health_immunization_doses (student_id, vaccine_group, administered_on) WHERE voided_at IS NULL;

-- 4. Tier 2A: Medical & LHD-certified nonmedical waivers.
CREATE TABLE dbo.health_immunization_waivers (
    id                            BIGINT IDENTITY(1,1) NOT NULL,
    student_id                    BIGINT        NOT NULL,
    school_year_id                BIGINT        NOT NULL,
    waiver_type                   NVARCHAR(32)  COLLATE Latin1_General_100_CI_AS NOT NULL,
    exempted_vaccine_groups_json  NVARCHAR(MAX) NOT NULL,
    lhd_certified                 BIT           NOT NULL CONSTRAINT df_health_waivers_lhd DEFAULT 0,
    lhd_jurisdiction_code         NVARCHAR(32)  COLLATE Latin1_General_100_CI_AS NULL,
    lhd_certified_on              DATE          NULL,
    physician_name                NVARCHAR(200) COLLATE Latin1_General_100_CI_AI_SC NULL,
    physician_license             NVARCHAR(64)  COLLATE Latin1_General_100_CI_AS NULL,
    is_permanent                  BIT           NOT NULL CONSTRAINT df_health_waivers_perm DEFAULT 0,
    effective_on                  DATE          NOT NULL,
    expires_on                    DATE          NULL,
    cohort_milestone              NVARCHAR(24)  COLLATE Latin1_General_100_CI_AS NOT NULL CONSTRAINT df_health_waivers_milestone DEFAULT N'kindergarten',
    revoked_at                    DATETIME2(3)  NULL,
    recorded_by_user_id           BIGINT        NULL,
    created_at                    DATETIME2(3)  NOT NULL CONSTRAINT df_health_waivers_created DEFAULT SYSUTCDATETIME(),
    updated_at                    DATETIME2(3)  NOT NULL CONSTRAINT df_health_waivers_updated DEFAULT SYSUTCDATETIME(),
    CONSTRAINT pk_health_immunization_waivers PRIMARY KEY (id),
    CONSTRAINT fk_health_waivers_student FOREIGN KEY (student_id) REFERENCES dbo.students (id) ON DELETE NO ACTION,
    CONSTRAINT fk_health_waivers_year FOREIGN KEY (school_year_id) REFERENCES dbo.school_years (id) ON DELETE NO ACTION,
    CONSTRAINT fk_health_waivers_recorder FOREIGN KEY (recorded_by_user_id) REFERENCES dbo.users (id) ON DELETE NO ACTION,
    CONSTRAINT ck_health_waivers_type CHECK (waiver_type IN (N'medical', N'nonmedical_religious', N'nonmedical_philosophical')),
    CONSTRAINT ck_health_waivers_groups_json CHECK (ISJSON(exempted_vaccine_groups_json) = 1),
    CONSTRAINT ck_health_waivers_lhd CHECK (lhd_certified = 0 OR (lhd_jurisdiction_code IS NOT NULL AND lhd_certified_on IS NOT NULL)),
    CONSTRAINT ck_health_waivers_dates CHECK (expires_on IS NULL OR expires_on >= effective_on),
    CONSTRAINT ck_health_waivers_milestone CHECK (cohort_milestone IN (N'kindergarten', N'grade_7', N'new_entrant', N'other'))
);

CREATE INDEX ix_health_imm_waivers_student_year
    ON dbo.health_immunization_waivers (student_id, school_year_id) WHERE revoked_at IS NULL;

-- 5 & 6. Tier 2A: MCIR export/import batches and reconciliation queue rows.
CREATE TABLE dbo.health_mcir_batches (
    id                  BIGINT IDENTITY(1,1) NOT NULL,
    school_id           BIGINT        NULL,
    school_year_id      BIGINT        NOT NULL,
    direction           NVARCHAR(16)  COLLATE Latin1_General_100_CI_AS NOT NULL,
    format_code         NVARCHAR(24)  COLLATE Latin1_General_100_CI_AS NOT NULL,
    report_window       NVARCHAR(24)  COLLATE Latin1_General_100_CI_AS NOT NULL CONSTRAINT df_health_mcir_b_window DEFAULT N'ad_hoc',
    file_name           NVARCHAR(200) NOT NULL,
    file_sha256         NVARCHAR(64)  COLLATE Latin1_General_100_CS_AS NOT NULL,
    row_count           INT           NOT NULL CONSTRAINT df_health_mcir_b_rows DEFAULT 0,
    matched_count       INT           NOT NULL CONSTRAINT df_health_mcir_b_matched DEFAULT 0,
    exception_count     INT           NOT NULL CONSTRAINT df_health_mcir_b_exc DEFAULT 0,
    created_by_user_id  BIGINT        NULL,
    created_at          DATETIME2(3)  NOT NULL CONSTRAINT df_health_mcir_b_created DEFAULT SYSUTCDATETIME(),
    CONSTRAINT pk_health_mcir_batches PRIMARY KEY (id),
    CONSTRAINT fk_health_mcir_b_school FOREIGN KEY (school_id) REFERENCES dbo.schools (id) ON DELETE NO ACTION,
    CONSTRAINT fk_health_mcir_b_year FOREIGN KEY (school_year_id) REFERENCES dbo.school_years (id) ON DELETE NO ACTION,
    CONSTRAINT fk_health_mcir_b_user FOREIGN KEY (created_by_user_id) REFERENCES dbo.users (id) ON DELETE NO ACTION,
    CONSTRAINT ck_health_mcir_b_dir CHECK (direction IN (N'export', N'import')),
    CONSTRAINT ck_health_mcir_b_fmt CHECK (format_code IN (N'mi_mcir_csv', N'mi_mcir_srxf', N'mcir_status_csv')),
    CONSTRAINT ck_health_mcir_b_win CHECK (report_window IN (N'nov1', N'feb1', N'ad_hoc'))
);

CREATE TABLE dbo.health_mcir_batch_rows (
    id                      BIGINT IDENTITY(1,1) NOT NULL,
    batch_id                BIGINT        NOT NULL,
    line_number             INT           NOT NULL,
    raw_student_identifier  NVARCHAR(64)  COLLATE Latin1_General_100_CI_AS NULL,
    raw_mcir_id             NVARCHAR(64)  COLLATE Latin1_General_100_CI_AS NULL,
    raw_last_name           NVARCHAR(100) COLLATE Latin1_General_100_CI_AI_SC NULL,
    raw_first_name          NVARCHAR(100) COLLATE Latin1_General_100_CI_AI_SC NULL,
    raw_birth_date          DATE          NULL,
    reported_status         NVARCHAR(20)  COLLATE Latin1_General_100_CI_AS NULL,
    provisional_due_on      DATE          NULL,
    missing_vaccines_json   NVARCHAR(MAX) NULL,
    match_status            NVARCHAR(24)  COLLATE Latin1_General_100_CI_AS NOT NULL,
    matched_student_id      BIGINT        NULL,
    resolved_by_user_id     BIGINT        NULL,
    resolved_at             DATETIME2(3)  NULL,
    created_at              DATETIME2(3)  NOT NULL CONSTRAINT df_health_mcir_br_created DEFAULT SYSUTCDATETIME(),
    CONSTRAINT pk_health_mcir_batch_rows PRIMARY KEY (id),
    CONSTRAINT fk_health_mcir_br_batch FOREIGN KEY (batch_id) REFERENCES dbo.health_mcir_batches (id) ON DELETE NO ACTION,
    CONSTRAINT fk_health_mcir_br_student FOREIGN KEY (matched_student_id) REFERENCES dbo.students (id) ON DELETE NO ACTION,
    CONSTRAINT fk_health_mcir_br_resolver FOREIGN KEY (resolved_by_user_id) REFERENCES dbo.users (id) ON DELETE NO ACTION,
    CONSTRAINT ck_health_mcir_br_match CHECK (match_status IN (N'auto_matched', N'manual_matched', N'unmatched', N'ambiguous', N'ignored')),
    CONSTRAINT ck_health_mcir_br_json CHECK (missing_vaccines_json IS NULL OR ISJSON(missing_vaccines_json) = 1)
);

CREATE INDEX ix_health_mcir_batch_rows_status ON dbo.health_mcir_batch_rows (batch_id, match_status);

-- 7. Tier 2A: Authoritative per-student per-year MCIR status.
CREATE TABLE dbo.health_mcir_statuses (
    id                        BIGINT IDENTITY(1,1) NOT NULL,
    student_id                BIGINT        NOT NULL,
    school_id                 BIGINT        NOT NULL,
    school_year_id            BIGINT        NOT NULL,
    reportable_cohort         NVARCHAR(32)  COLLATE Latin1_General_100_CI_AS NOT NULL,
    mcir_student_id           NVARCHAR(64)  COLLATE Latin1_General_100_CI_AS NULL,
    mcir_status               NVARCHAR(20)  COLLATE Latin1_General_100_CI_AS NOT NULL CONSTRAINT df_health_mcir_s_status DEFAULT N'incomplete',
    status_source             NVARCHAR(24)  COLLATE Latin1_General_100_CI_AS NOT NULL CONSTRAINT df_health_mcir_s_src DEFAULT N'local_eval',
    provisional_next_due_on   DATE          NULL,
    missing_vaccines_json     NVARCHAR(MAX) NULL,
    last_reconciled_batch_id  BIGINT        NULL,
    last_reconciled_at        DATETIME2(3)  NULL,
    local_changes_since_sync  BIT           NOT NULL CONSTRAINT df_health_mcir_s_dirty DEFAULT 0,
    row_version               ROWVERSION    NOT NULL,
    created_at                DATETIME2(3)  NOT NULL CONSTRAINT df_health_mcir_s_created DEFAULT SYSUTCDATETIME(),
    updated_at                DATETIME2(3)  NOT NULL CONSTRAINT df_health_mcir_s_updated DEFAULT SYSUTCDATETIME(),
    CONSTRAINT pk_health_mcir_statuses PRIMARY KEY (id),
    CONSTRAINT uq_health_mcir_statuses UNIQUE (student_id, school_year_id),
    CONSTRAINT fk_health_mcir_s_student FOREIGN KEY (student_id) REFERENCES dbo.students (id) ON DELETE NO ACTION,
    CONSTRAINT fk_health_mcir_s_school FOREIGN KEY (school_id) REFERENCES dbo.schools (id) ON DELETE NO ACTION,
    CONSTRAINT fk_health_mcir_s_year FOREIGN KEY (school_year_id) REFERENCES dbo.school_years (id) ON DELETE NO ACTION,
    CONSTRAINT fk_health_mcir_s_batch FOREIGN KEY (last_reconciled_batch_id) REFERENCES dbo.health_mcir_batches (id) ON DELETE NO ACTION,
    CONSTRAINT ck_health_mcir_s_cohort CHECK (reportable_cohort IN (
        N'none', N'kindergarten_entry', N'grade_7', N'new_entrant_fall', N'new_entrant_winter', N'dedup_prior_dk_y5'
    )),
    CONSTRAINT ck_health_mcir_s_status CHECK (mcir_status IN (N'complete', N'provisional', N'waiver', N'incomplete', N'exempt_not_reportable')),
    CONSTRAINT ck_health_mcir_s_source CHECK (status_source IN (N'mcir_import', N'local_eval', N'staff_verified')),
    CONSTRAINT ck_health_mcir_s_json CHECK (missing_vaccines_json IS NULL OR ISJSON(missing_vaccines_json) = 1)
);

CREATE INDEX ix_health_mcir_statuses_school_year
    ON dbo.health_mcir_statuses (school_id, school_year_id, reportable_cohort, mcir_status)
    INCLUDE (student_id, provisional_next_due_on);

-- 8. Tier 2A: Kindergarten Vision, Hearing, Dental (KOHA) & building screenings.
CREATE TABLE dbo.health_screenings (
    id                    BIGINT IDENTITY(1,1) NOT NULL,
    student_id            BIGINT        NOT NULL,
    school_id             BIGINT        NOT NULL,
    school_year_id        BIGINT        NOT NULL,
    screening_type        NVARCHAR(24)  COLLATE Latin1_General_100_CI_AS NOT NULL,
    screened_on           DATE          NULL,
    result                NVARCHAR(24)  COLLATE Latin1_General_100_CI_AS NOT NULL,
    koha_treatment_class  NVARCHAR(24)  COLLATE Latin1_General_100_CI_AS NULL,
    provider_type         NVARCHAR(32)  COLLATE Latin1_General_100_CI_AS NULL,
    provider_name         NVARCHAR(200) COLLATE Latin1_General_100_CI_AI_SC NULL,
    referral_sent_on      DATE          NULL,
    referral_resolved_on  DATE          NULL,
    notes                 NVARCHAR(500) NULL,
    recorded_by_user_id   BIGINT        NULL,
    created_at            DATETIME2(3)  NOT NULL CONSTRAINT df_health_scr_created DEFAULT SYSUTCDATETIME(),
    updated_at            DATETIME2(3)  NOT NULL CONSTRAINT df_health_scr_updated DEFAULT SYSUTCDATETIME(),
    CONSTRAINT pk_health_screenings PRIMARY KEY (id),
    CONSTRAINT fk_health_scr_student FOREIGN KEY (student_id) REFERENCES dbo.students (id) ON DELETE NO ACTION,
    CONSTRAINT fk_health_scr_school FOREIGN KEY (school_id) REFERENCES dbo.schools (id) ON DELETE NO ACTION,
    CONSTRAINT fk_health_scr_year FOREIGN KEY (school_year_id) REFERENCES dbo.school_years (id) ON DELETE NO ACTION,
    CONSTRAINT fk_health_scr_recorder FOREIGN KEY (recorded_by_user_id) REFERENCES dbo.users (id) ON DELETE NO ACTION,
    CONSTRAINT ck_health_scr_type CHECK (screening_type IN (N'vision', N'hearing', N'dental_koha', N'scoliosis', N'other')),
    CONSTRAINT ck_health_scr_result CHECK (result IN (N'pass', N'fail', N'referred', N'waived', N'pending')),
    CONSTRAINT ck_health_scr_koha CHECK (koha_treatment_class IS NULL OR koha_treatment_class IN (N'class_1_none', N'class_2_routine', N'class_3_urgent'))
);

CREATE INDEX ix_health_screenings_school_year
    ON dbo.health_screenings (school_id, school_year_id, screening_type, result) INCLUDE (student_id);

-- 9. Tier 3: Ciphertext-only AES-256-GCM nurse clinical notes.
CREATE TABLE dbo.health_clinical_notes (
    id               BIGINT IDENTITY(1,1) NOT NULL,
    student_id       BIGINT        NOT NULL,
    school_id        BIGINT        NOT NULL,
    note_type        NVARCHAR(32)  COLLATE Latin1_General_100_CI_AS NOT NULL,
    title            NVARCHAR(200) COLLATE Latin1_General_100_CI_AI_SC NOT NULL,
    body_ciphertext  NVARCHAR(MAX) NOT NULL,
    kek_version      NVARCHAR(64)  COLLATE Latin1_General_100_CS_AS NOT NULL,
    author_user_id   BIGINT        NULL,
    created_at       DATETIME2(3)  NOT NULL CONSTRAINT df_health_cnotes_created DEFAULT SYSUTCDATETIME(),
    updated_at       DATETIME2(3)  NOT NULL CONSTRAINT df_health_cnotes_updated DEFAULT SYSUTCDATETIME(),
    CONSTRAINT pk_health_clinical_notes PRIMARY KEY (id),
    CONSTRAINT fk_health_cnotes_student FOREIGN KEY (student_id) REFERENCES dbo.students (id) ON DELETE NO ACTION,
    CONSTRAINT fk_health_cnotes_school FOREIGN KEY (school_id) REFERENCES dbo.schools (id) ON DELETE NO ACTION,
    CONSTRAINT fk_health_cnotes_author FOREIGN KEY (author_user_id) REFERENCES dbo.users (id) ON DELETE NO ACTION,
    CONSTRAINT ck_health_cnotes_type CHECK (note_type IN (N'nurse_assessment', N'physician_order_note', N'care_conference', N'sensitive_health'))
);

CREATE INDEX ix_health_clinical_notes_student ON dbo.health_clinical_notes (student_id, created_at DESC);

-- 10. Tier 3: Explicit per-student nurse/consultant access grants.
CREATE TABLE dbo.health_access_grants (
    id                  BIGINT IDENTITY(1,1) NOT NULL,
    student_id          BIGINT        NOT NULL,
    user_id             BIGINT        NOT NULL,
    grant_level         NVARCHAR(24)  COLLATE Latin1_General_100_CI_AS NOT NULL,
    reason              NVARCHAR(300) NOT NULL,
    granted_by_user_id  BIGINT        NOT NULL,
    granted_at          DATETIME2(3)  NOT NULL CONSTRAINT df_health_grants_at DEFAULT SYSUTCDATETIME(),
    expires_at          DATETIME2(3)  NULL,
    revoked_at          DATETIME2(3)  NULL,
    revoked_by_user_id  BIGINT        NULL,
    CONSTRAINT pk_health_access_grants PRIMARY KEY (id),
    CONSTRAINT fk_health_grants_student FOREIGN KEY (student_id) REFERENCES dbo.students (id) ON DELETE NO ACTION,
    CONSTRAINT fk_health_grants_user FOREIGN KEY (user_id) REFERENCES dbo.users (id) ON DELETE NO ACTION,
    CONSTRAINT fk_health_grants_granter FOREIGN KEY (granted_by_user_id) REFERENCES dbo.users (id) ON DELETE NO ACTION,
    CONSTRAINT fk_health_grants_revoker FOREIGN KEY (revoked_by_user_id) REFERENCES dbo.users (id) ON DELETE NO ACTION,
    CONSTRAINT ck_health_grants_level CHECK (grant_level IN (N'clinical_ops', N'clinical_notes'))
);

CREATE UNIQUE INDEX ux_health_access_grants_active
    ON dbo.health_access_grants (student_id, user_id) WHERE revoked_at IS NULL;

-- 11. Tier 2B (Phase 2 UI): Daily clinic log & attendance dismissal bridge.
CREATE TABLE dbo.health_clinic_visits (
    id                            BIGINT IDENTITY(1,1) NOT NULL,
    student_id                    BIGINT         NOT NULL,
    school_id                     BIGINT         NOT NULL,
    visit_date                    DATE           NOT NULL,
    checked_in_at                 DATETIME2(3)   NOT NULL,
    checked_out_at                DATETIME2(3)   NULL,
    status                        NVARCHAR(24)   COLLATE Latin1_General_100_CI_AS NOT NULL CONSTRAINT df_health_visits_status DEFAULT N'in_clinic',
    chief_complaint_code          NVARCHAR(32)   COLLATE Latin1_General_100_CI_AS NOT NULL,
    assessment_summary            NVARCHAR(1000) NULL,
    action_taken                  NVARCHAR(1000) NULL,
    temperature_f                 DECIMAL(5,2)   NULL,
    pulse_bpm                     SMALLINT       NULL,
    spo2_pct                      TINYINT        NULL,
    guardian_contacted_at         DATETIME2(3)   NULL,
    guardian_contacted_id         BIGINT         NULL,
    pickup_guardian_id            BIGINT         NULL,
    pickup_person_name            NVARCHAR(200)  COLLATE Latin1_General_100_CI_AI_SC NULL,
    pickup_id_verified            BIT            NOT NULL CONSTRAINT df_health_visits_idv DEFAULT 0,
    attendance_handoff_status     NVARCHAR(24)   COLLATE Latin1_General_100_CI_AS NOT NULL CONSTRAINT df_health_visits_att DEFAULT N'none',
    attendance_posted_at          DATETIME2(3)   NULL,
    attendance_posted_by_user_id  BIGINT         NULL,
    recorded_by_user_id           BIGINT         NULL,
    row_version                   ROWVERSION     NOT NULL,
    created_at                    DATETIME2(3)   NOT NULL CONSTRAINT df_health_visits_created DEFAULT SYSUTCDATETIME(),
    updated_at                    DATETIME2(3)   NOT NULL CONSTRAINT df_health_visits_updated DEFAULT SYSUTCDATETIME(),
    CONSTRAINT pk_health_clinic_visits PRIMARY KEY (id),
    CONSTRAINT fk_health_visits_student FOREIGN KEY (student_id) REFERENCES dbo.students (id) ON DELETE NO ACTION,
    CONSTRAINT fk_health_visits_school FOREIGN KEY (school_id) REFERENCES dbo.schools (id) ON DELETE NO ACTION,
    CONSTRAINT fk_health_visits_g_contact FOREIGN KEY (guardian_contacted_id) REFERENCES dbo.guardians (id) ON DELETE NO ACTION,
    CONSTRAINT fk_health_visits_g_pickup FOREIGN KEY (pickup_guardian_id) REFERENCES dbo.guardians (id) ON DELETE NO ACTION,
    CONSTRAINT fk_health_visits_att_user FOREIGN KEY (attendance_posted_by_user_id) REFERENCES dbo.users (id) ON DELETE NO ACTION,
    CONSTRAINT fk_health_visits_recorder FOREIGN KEY (recorded_by_user_id) REFERENCES dbo.users (id) ON DELETE NO ACTION,
    CONSTRAINT ck_health_visits_status CHECK (status IN (N'in_clinic', N'returned_to_class', N'sent_home', N'ems_transport', N'left_other')),
    CONSTRAINT ck_health_visits_spo2 CHECK (spo2_pct IS NULL OR spo2_pct BETWEEN 0 AND 100),
    CONSTRAINT ck_health_visits_att_status CHECK (attendance_handoff_status IN (N'none', N'pending_clerk', N'posted_clerk', N'posted_direct', N'dismissed'))
);

CREATE INDEX ix_health_clinic_visits_open
    ON dbo.health_clinic_visits (school_id, status) INCLUDE (student_id, checked_in_at) WHERE status = N'in_clinic';
CREATE INDEX ix_health_clinic_visits_handoff
    ON dbo.health_clinic_visits (school_id, attendance_handoff_status, visit_date) WHERE attendance_handoff_status = N'pending_clerk';

-- 12. Tier 2B (Phase 2 UI): Medication orders.
CREATE TABLE dbo.health_medication_orders (
    id                          BIGINT IDENTITY(1,1) NOT NULL,
    student_id                  BIGINT        NOT NULL,
    school_id                   BIGINT        NOT NULL,
    school_year_id              BIGINT        NOT NULL,
    medication_name             NVARCHAR(200) COLLATE Latin1_General_100_CI_AI_SC NOT NULL,
    dosage_text                 NVARCHAR(100) NOT NULL,
    route                       NVARCHAR(32)  COLLATE Latin1_General_100_CI_AS NOT NULL,
    schedule_type               NVARCHAR(24)  COLLATE Latin1_General_100_CI_AS NOT NULL,
    schedule_times_json         NVARCHAR(500) NULL,
    prn_indication              NVARCHAR(300) NULL,
    is_controlled               BIT           NOT NULL CONSTRAINT df_health_meds_ctrl DEFAULT 0,
    self_carry_authorized       BIT           NOT NULL CONSTRAINT df_health_meds_self DEFAULT 0,
    emergency_override_allowed  BIT           NOT NULL CONSTRAINT df_health_meds_emerg DEFAULT 0,
    status                      NVARCHAR(24)  COLLATE Latin1_General_100_CI_AS NOT NULL CONSTRAINT df_health_meds_status DEFAULT N'active',
    rn_cosigned_by_user_id      BIGINT        NULL,
    rn_cosigned_at              DATETIME2(3)  NULL,
    prescriber_name             NVARCHAR(200) COLLATE Latin1_General_100_CI_AI_SC NULL,
    parent_consent_on           DATE          NULL,
    starts_on                   DATE          NOT NULL,
    expires_on                  DATE          NULL,
    created_by_user_id          BIGINT        NULL,
    row_version                 ROWVERSION    NOT NULL,
    created_at                  DATETIME2(3)  NOT NULL CONSTRAINT df_health_meds_created DEFAULT SYSUTCDATETIME(),
    updated_at                  DATETIME2(3)  NOT NULL CONSTRAINT df_health_meds_updated DEFAULT SYSUTCDATETIME(),
    CONSTRAINT pk_health_medication_orders PRIMARY KEY (id),
    CONSTRAINT fk_health_meds_student FOREIGN KEY (student_id) REFERENCES dbo.students (id) ON DELETE NO ACTION,
    CONSTRAINT fk_health_meds_school FOREIGN KEY (school_id) REFERENCES dbo.schools (id) ON DELETE NO ACTION,
    CONSTRAINT fk_health_meds_year FOREIGN KEY (school_year_id) REFERENCES dbo.school_years (id) ON DELETE NO ACTION,
    CONSTRAINT fk_health_meds_cosign FOREIGN KEY (rn_cosigned_by_user_id) REFERENCES dbo.users (id) ON DELETE NO ACTION,
    CONSTRAINT fk_health_meds_creator FOREIGN KEY (created_by_user_id) REFERENCES dbo.users (id) ON DELETE NO ACTION,
    CONSTRAINT ck_health_meds_route CHECK (route IN (N'oral', N'inhaled', N'injected_auto', N'topical', N'other')),
    CONSTRAINT ck_health_meds_sched CHECK (schedule_type IN (N'scheduled', N'prn', N'emergency_rescue')),
    CONSTRAINT ck_health_meds_times_json CHECK (schedule_times_json IS NULL OR ISJSON(schedule_times_json) = 1),
    CONSTRAINT ck_health_meds_status CHECK (status IN (N'pending_rn_cosign', N'active', N'paused', N'discontinued', N'expired'))
);

-- 13. Tier 2B (Phase 2 UI): Medication & building emergency stock inventory.
CREATE TABLE dbo.health_medication_inventory (
    id                   BIGINT IDENTITY(1,1) NOT NULL,
    school_id            BIGINT        NOT NULL,
    student_id           BIGINT        NULL,
    medication_order_id  BIGINT        NULL,
    medication_name      NVARCHAR(200) COLLATE Latin1_General_100_CI_AI_SC NOT NULL,
    is_controlled        BIT           NOT NULL CONSTRAINT df_health_inv_ctrl DEFAULT 0,
    lot_number           NVARCHAR(64)  COLLATE Latin1_General_100_CI_AS NULL,
    expires_on           DATE          NOT NULL,
    storage_location     NVARCHAR(120) NOT NULL,
    unit_label           NVARCHAR(32)  NOT NULL,
    quantity_on_hand     DECIMAL(9,2)  NOT NULL,
    low_stock_threshold  DECIMAL(9,2)  NULL,
    active               BIT           NOT NULL CONSTRAINT df_health_inv_active DEFAULT 1,
    row_version          ROWVERSION    NOT NULL,
    created_at           DATETIME2(3)  NOT NULL CONSTRAINT df_health_inv_created DEFAULT SYSUTCDATETIME(),
    updated_at           DATETIME2(3)  NOT NULL CONSTRAINT df_health_inv_updated DEFAULT SYSUTCDATETIME(),
    CONSTRAINT pk_health_medication_inventory PRIMARY KEY (id),
    CONSTRAINT fk_health_inv_school FOREIGN KEY (school_id) REFERENCES dbo.schools (id) ON DELETE NO ACTION,
    CONSTRAINT fk_health_inv_student FOREIGN KEY (student_id) REFERENCES dbo.students (id) ON DELETE NO ACTION,
    CONSTRAINT fk_health_inv_order FOREIGN KEY (medication_order_id) REFERENCES dbo.health_medication_orders (id) ON DELETE NO ACTION,
    CONSTRAINT ck_health_inv_qty CHECK (quantity_on_hand >= 0.00)
);

-- 14. Tier 2B (Phase 2 UI): Append-only medication inventory transaction ledger.
CREATE TABLE dbo.health_medication_inventory_txns (
    id               BIGINT IDENTITY(1,1) NOT NULL,
    inventory_id     BIGINT        NOT NULL,
    txn_type         NVARCHAR(24)  COLLATE Latin1_General_100_CI_AS NOT NULL,
    quantity_delta   DECIMAL(9,2)  NOT NULL,
    balance_after    DECIMAL(9,2)  NOT NULL,
    reason           NVARCHAR(300) NULL,
    actor_user_id    BIGINT        NOT NULL,
    witness_user_id  BIGINT        NULL,
    created_at       DATETIME2(3)  NOT NULL CONSTRAINT df_health_inv_txns_created DEFAULT SYSUTCDATETIME(),
    CONSTRAINT pk_health_medication_inventory_txns PRIMARY KEY (id),
    CONSTRAINT fk_health_inv_txns_inv FOREIGN KEY (inventory_id) REFERENCES dbo.health_medication_inventory (id) ON DELETE NO ACTION,
    CONSTRAINT fk_health_inv_txns_actor FOREIGN KEY (actor_user_id) REFERENCES dbo.users (id) ON DELETE NO ACTION,
    CONSTRAINT fk_health_inv_txns_witness FOREIGN KEY (witness_user_id) REFERENCES dbo.users (id) ON DELETE NO ACTION,
    CONSTRAINT ck_health_inv_txns_type CHECK (txn_type IN (N'received', N'dispensed', N'wasted', N'returned_to_parent', N'recount_adjustment')),
    CONSTRAINT ck_health_inv_txns_bal CHECK (balance_after >= 0.00),
    CONSTRAINT ck_health_inv_txns_witness CHECK (witness_user_id IS NULL OR witness_user_id <> actor_user_id)
);

-- 15. Tier 2B (Phase 2 UI): Append-only MAR administration ledger.
CREATE TABLE dbo.health_mar_administrations (
    id                       BIGINT IDENTITY(1,1) NOT NULL,
    student_id               BIGINT        NOT NULL,
    school_id                BIGINT        NOT NULL,
    medication_order_id      BIGINT        NOT NULL,
    inventory_id             BIGINT        NULL,
    clinic_visit_id          BIGINT        NULL,
    scheduled_for            DATETIME2(3)  NULL,
    administered_at          DATETIME2(3)  NOT NULL,
    outcome                  NVARCHAR(24)  COLLATE Latin1_General_100_CI_AS NOT NULL,
    dose_quantity            DECIMAL(9,2)  NULL,
    notes                    NVARCHAR(500) NULL,
    administered_by_user_id  BIGINT        NOT NULL,
    witness_user_id          BIGINT        NULL,
    amendment_of_id          BIGINT        NULL,
    created_at               DATETIME2(3)  NOT NULL CONSTRAINT df_health_mar_created DEFAULT SYSUTCDATETIME(),
    CONSTRAINT pk_health_mar_administrations PRIMARY KEY (id),
    CONSTRAINT fk_health_mar_student FOREIGN KEY (student_id) REFERENCES dbo.students (id) ON DELETE NO ACTION,
    CONSTRAINT fk_health_mar_school FOREIGN KEY (school_id) REFERENCES dbo.schools (id) ON DELETE NO ACTION,
    CONSTRAINT fk_health_mar_order FOREIGN KEY (medication_order_id) REFERENCES dbo.health_medication_orders (id) ON DELETE NO ACTION,
    CONSTRAINT fk_health_mar_inv FOREIGN KEY (inventory_id) REFERENCES dbo.health_medication_inventory (id) ON DELETE NO ACTION,
    CONSTRAINT fk_health_mar_visit FOREIGN KEY (clinic_visit_id) REFERENCES dbo.health_clinic_visits (id) ON DELETE NO ACTION,
    CONSTRAINT fk_health_mar_actor FOREIGN KEY (administered_by_user_id) REFERENCES dbo.users (id) ON DELETE NO ACTION,
    CONSTRAINT fk_health_mar_witness FOREIGN KEY (witness_user_id) REFERENCES dbo.users (id) ON DELETE NO ACTION,
    CONSTRAINT fk_health_mar_amend FOREIGN KEY (amendment_of_id) REFERENCES dbo.health_mar_administrations (id) ON DELETE NO ACTION,
    CONSTRAINT ck_health_mar_outcome CHECK (outcome IN (N'given', N'refused', N'absent', N'held', N'error_voided')),
    CONSTRAINT ck_health_mar_witness CHECK (witness_user_id IS NULL OR witness_user_id <> administered_by_user_id)
);
GO

-- ---- D. Append-only enforcement triggers (THROW 51020) -------------------------------------------------

CREATE TRIGGER dbo.trg_health_inventory_txns_append_only
ON dbo.health_medication_inventory_txns
AFTER UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;
    THROW 51020, N'health_medication_inventory_txns is append-only; updates and deletes are forbidden.', 1;
END;
GO

CREATE TRIGGER dbo.trg_health_mar_administrations_append_only
ON dbo.health_mar_administrations
AFTER UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;
    THROW 51020, N'health_mar_administrations is append-only; use an amendment row instead of updating or deleting.', 1;
END;
GO

-- ---- E. Audit triggers into dbo.record_changes ---------------------------------------------------------

CREATE TRIGGER dbo.trg_health_alerts_record_changes
ON dbo.health_alerts
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;
    INSERT INTO dbo.record_changes (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'health_alerts', COALESCE(i.id, d.id),
        CASE WHEN d.id IS NULL THEN 'INSERT' WHEN i.id IS NULL THEN 'DELETE' ELSE 'UPDATE' END,
        c.column_name, c.old_value, c.new_value,
        TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_actor_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
    FROM inserted AS i FULL OUTER JOIN deleted AS d ON d.id = i.id
    CROSS APPLY (VALUES
        (N'alert_category', CAST(d.alert_category AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.alert_category AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'severity', CAST(d.severity AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.severity AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'chip_label', CAST(d.chip_label AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.chip_label AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'applies_to_host_schools', CAST(d.applies_to_host_schools AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.applies_to_host_schools AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'active', CAST(d.active AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.active AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2)
    ) AS c (column_name, old_value, new_value)
    WHERE (c.old_value IS NULL AND c.new_value IS NOT NULL)
       OR (c.old_value IS NOT NULL AND c.new_value IS NULL)
       OR c.old_value <> c.new_value
       OR DATALENGTH(c.old_value) <> DATALENGTH(c.new_value);
END;
GO

CREATE TRIGGER dbo.trg_health_mcir_statuses_record_changes
ON dbo.health_mcir_statuses
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;
    INSERT INTO dbo.record_changes (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'health_mcir_statuses', COALESCE(i.id, d.id),
        CASE WHEN d.id IS NULL THEN 'INSERT' WHEN i.id IS NULL THEN 'DELETE' ELSE 'UPDATE' END,
        c.column_name, c.old_value, c.new_value,
        TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_actor_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
    FROM inserted AS i FULL OUTER JOIN deleted AS d ON d.id = i.id
    CROSS APPLY (VALUES
        (N'reportable_cohort', CAST(d.reportable_cohort AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.reportable_cohort AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'mcir_status', CAST(d.mcir_status AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.mcir_status AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'status_source', CAST(d.status_source AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.status_source AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'provisional_next_due_on', CAST(d.provisional_next_due_on AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.provisional_next_due_on AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2)
    ) AS c (column_name, old_value, new_value)
    WHERE (c.old_value IS NULL AND c.new_value IS NOT NULL)
       OR (c.old_value IS NOT NULL AND c.new_value IS NULL)
       OR c.old_value <> c.new_value
       OR DATALENGTH(c.old_value) <> DATALENGTH(c.new_value);
END;
GO

CREATE TRIGGER dbo.trg_health_screenings_record_changes
ON dbo.health_screenings
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;
    INSERT INTO dbo.record_changes (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'health_screenings', COALESCE(i.id, d.id),
        CASE WHEN d.id IS NULL THEN 'INSERT' WHEN i.id IS NULL THEN 'DELETE' ELSE 'UPDATE' END,
        c.column_name, c.old_value, c.new_value,
        TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_actor_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
    FROM inserted AS i FULL OUTER JOIN deleted AS d ON d.id = i.id
    CROSS APPLY (VALUES
        (N'screening_type', CAST(d.screening_type AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.screening_type AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'result', CAST(d.result AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.result AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'koha_treatment_class', CAST(d.koha_treatment_class AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.koha_treatment_class AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2)
    ) AS c (column_name, old_value, new_value)
    WHERE (c.old_value IS NULL AND c.new_value IS NOT NULL)
       OR (c.old_value IS NOT NULL AND c.new_value IS NULL)
       OR c.old_value <> c.new_value
       OR DATALENGTH(c.old_value) <> DATALENGTH(c.new_value);
END;
GO

-- Tier 3 clinical notes trigger: logs ONLY SHA-256 hash of body_ciphertext, never plaintext or raw ciphertext.
CREATE TRIGGER dbo.trg_health_clinical_notes_record_changes
ON dbo.health_clinical_notes
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;
    INSERT INTO dbo.record_changes (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'health_clinical_notes', COALESCE(i.id, d.id),
        CASE WHEN d.id IS NULL THEN 'INSERT' WHEN i.id IS NULL THEN 'DELETE' ELSE 'UPDATE' END,
        c.column_name, c.old_value, c.new_value,
        TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_actor_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
    FROM inserted AS i FULL OUTER JOIN deleted AS d ON d.id = i.id
    CROSS APPLY (VALUES
        (N'note_type', CAST(d.note_type AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.note_type AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'title', CAST(d.title AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.title AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'kek_version', CAST(d.kek_version AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.kek_version AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'body_ciphertext_sha256',
            CASE WHEN d.body_ciphertext IS NULL THEN NULL ELSE CONVERT(NVARCHAR(64), HASHBYTES('SHA2_256', d.body_ciphertext), 2) END COLLATE Latin1_General_100_BIN2,
            CASE WHEN i.body_ciphertext IS NULL THEN NULL ELSE CONVERT(NVARCHAR(64), HASHBYTES('SHA2_256', i.body_ciphertext), 2) END COLLATE Latin1_General_100_BIN2)
    ) AS c (column_name, old_value, new_value)
    WHERE (c.old_value IS NULL AND c.new_value IS NOT NULL)
       OR (c.old_value IS NOT NULL AND c.new_value IS NULL)
       OR c.old_value <> c.new_value
       OR DATALENGTH(c.old_value) <> DATALENGTH(c.new_value);
END;
GO

-- ---- F. Explicit DENY to sis_query on all 15 base tables -----------------------------------------------

DENY SELECT, INSERT, UPDATE, DELETE ON dbo.health_district_settings TO sis_query;
DENY SELECT, INSERT, UPDATE, DELETE ON dbo.health_alerts TO sis_query;
DENY SELECT, INSERT, UPDATE, DELETE ON dbo.health_immunization_doses TO sis_query;
DENY SELECT, INSERT, UPDATE, DELETE ON dbo.health_immunization_waivers TO sis_query;
DENY SELECT, INSERT, UPDATE, DELETE ON dbo.health_mcir_batches TO sis_query;
DENY SELECT, INSERT, UPDATE, DELETE ON dbo.health_mcir_batch_rows TO sis_query;
DENY SELECT, INSERT, UPDATE, DELETE ON dbo.health_mcir_statuses TO sis_query;
DENY SELECT, INSERT, UPDATE, DELETE ON dbo.health_screenings TO sis_query;
DENY SELECT, INSERT, UPDATE, DELETE ON dbo.health_clinical_notes TO sis_query;
DENY SELECT, INSERT, UPDATE, DELETE ON dbo.health_access_grants TO sis_query;
DENY SELECT, INSERT, UPDATE, DELETE ON dbo.health_clinic_visits TO sis_query;
DENY SELECT, INSERT, UPDATE, DELETE ON dbo.health_medication_orders TO sis_query;
DENY SELECT, INSERT, UPDATE, DELETE ON dbo.health_medication_inventory TO sis_query;
DENY SELECT, INSERT, UPDATE, DELETE ON dbo.health_medication_inventory_txns TO sis_query;
DENY SELECT, INSERT, UPDATE, DELETE ON dbo.health_mar_administrations TO sis_query;
GO
