-- District database: FERPA 45-Day Inspection & Amendment/Statements of Disagreement (34 CFR 99.10, 99.20-99.22),
-- PPRA Protected Surveys & Consent (20 U.S.C. 1232h, 34 CFR Part 98), 60-Year DTMB GS02 Data Retention & Legal Holds
-- (MCL 399.811, DTMB GS02 2.1400A), and Vendor DPA / School Official Contract Registry (34 CFR 99.31(a)(1)(i)(B)) (V072).
--
-- Compliance Wave C4 — Track C4-B (P1-02, P1-03, P1-04, P1-05, P1-06):
--   * Dual-seeds 3 permissions into BOTH dbo.permissions and dbo.role_permissions (COLLATE DATABASE_DEFAULT):
--       - ferpa.rights_manage       (area N'enrollment', sort_order 2740, default district_admin,registrar,school_admin)
--       - district.retention_manage (area N'district',   sort_order 2750, default district_admin)
--       - district.vendor_dpa_manage(area N'district',   sort_order 2760, default district_admin)
--   * 9 new dbo.* tables with ON DELETE NO ACTION on every FK, set-based dbo.record_changes audit triggers,
--     and explicit DENY SELECT, INSERT, UPDATE, DELETE ... TO sis_query:
--       1. dbo.ferpa_inspection_requests
--       2. dbo.ferpa_amendment_requests
--       3. dbo.ferpa_statements_of_disagreement
--       4. dbo.ppra_activities
--       5. dbo.student_ppra_consents
--       6. dbo.data_retention_policies (seeded with GS02 2.1400A ca60_cumulative_record = 60 years,
--          ai_messages = 90 days, webhook_deliveries = 90 days, visitor_entries = 365 days)
--       7. dbo.student_record_retentions
--       8. dbo.student_legal_holds
--       9. dbo.vendor_data_agreements
--
-- Strict SQL Server invariants:
--   * Exact numeric types only (BIGINT, INT, BIT; zero FLOAT / REAL).
--   * NVARCHAR, DATETIME2(3) UTC timestamps, COLLATE DATABASE_DEFAULT, ON DELETE NO ACTION on every FK.
--   * Set-based dbo.record_changes audit triggers; explicit DENY SELECT, INSERT, UPDATE, DELETE to sis_query.

-- ---- A. Permission Dual-Sync (sort_order 2740, 2750, 2760; COLLATE DATABASE_DEFAULT) -------------------

INSERT INTO dbo.permissions (permission_key, area, label, description, sensitive, default_role_keys, sort_order)
SELECT v.permission_key, v.area, v.label, v.description, v.sensitive, v.default_role_keys, v.sort_order
FROM (VALUES
    (N'ferpa.rights_manage', N'enrollment', N'FERPA Rights & PPRA Surveys',
     N'Manage 45-day FERPA record inspection requests, amendment hearings, statements of disagreement, and PPRA protected survey consents.',
     1, N'district_admin,registrar,school_admin', 2740),
    (N'district.retention_manage', N'district', N'Data Retention & Legal Holds',
     N'Configure DTMB GS02 data retention schedules, 60-year CA-60 retention dates, and student litigation or audit legal holds.',
     1, N'district_admin', 2750),
    (N'district.vendor_dpa_manage', N'district', N'Vendor DPA Registry',
     N'Register, renew, and verify signed vendor Data Privacy Agreements required under 34 CFR 99.31(a)(1)(i)(B) and MCL 380.1136.',
     1, N'district_admin', 2760)
) AS v (permission_key, area, label, description, sensitive, default_role_keys, sort_order)
WHERE NOT EXISTS (
    SELECT 1
    FROM dbo.permissions AS p
    WHERE p.permission_key COLLATE DATABASE_DEFAULT = v.permission_key COLLATE DATABASE_DEFAULT
);

UPDATE p
SET p.default_role_keys = v.default_role_keys
FROM dbo.permissions AS p
JOIN (VALUES
    (N'ferpa.rights_manage',        N'district_admin,registrar,school_admin'),
    (N'district.retention_manage',  N'district_admin'),
    (N'district.vendor_dpa_manage', N'district_admin')
) AS v (permission_key, default_role_keys)
    ON v.permission_key COLLATE DATABASE_DEFAULT = p.permission_key COLLATE DATABASE_DEFAULT
WHERE p.default_role_keys COLLATE DATABASE_DEFAULT <> v.default_role_keys COLLATE DATABASE_DEFAULT;

INSERT INTO dbo.role_permissions (role_id, permission_key)
SELECT r.id, p.permission_key
FROM dbo.permissions AS p
CROSS APPLY STRING_SPLIT(p.default_role_keys, N',') AS d
JOIN dbo.roles AS r
    ON r.role_key COLLATE DATABASE_DEFAULT = LTRIM(RTRIM(d.value)) COLLATE DATABASE_DEFAULT
WHERE p.sort_order IN (2740, 2750, 2760)
  AND NOT EXISTS (
      SELECT 1
      FROM dbo.role_permissions AS rp
      WHERE rp.role_id = r.id
        AND rp.permission_key COLLATE DATABASE_DEFAULT = p.permission_key COLLATE DATABASE_DEFAULT
  );
GO

-- ---- B. P1-02: FERPA 45-Day Inspection Requests & Destruction Hold (34 CFR 99.10) ----------------------

CREATE TABLE dbo.ferpa_inspection_requests (
    id                      BIGINT IDENTITY(1,1) NOT NULL,
    student_id              BIGINT               NOT NULL,
    requester_name          NVARCHAR(200)        NOT NULL,
    requester_relationship  NVARCHAR(64)         NOT NULL,
    requested_on            DATE                 NOT NULL,
    due_on                  DATE                 NOT NULL,
    record_scope            NVARCHAR(500)        NOT NULL,
    status                  NVARCHAR(24)         COLLATE Latin1_General_100_CI_AS NOT NULL
                            CONSTRAINT df_fir_status DEFAULT N'open',
    destruction_hold_active BIT                  NOT NULL CONSTRAINT df_fir_hold DEFAULT 1,
    fulfilled_on            DATE                 NULL,
    fulfillment_notes       NVARCHAR(1000)       NULL,
    handled_by_user_id      BIGINT               NULL,
    created_by_user_id      BIGINT               NULL,
    created_at              DATETIME2(3)         NOT NULL CONSTRAINT df_fir_created_at DEFAULT SYSUTCDATETIME(),
    updated_at              DATETIME2(3)         NOT NULL CONSTRAINT df_fir_updated_at DEFAULT SYSUTCDATETIME(),
    CONSTRAINT pk_ferpa_inspection_requests PRIMARY KEY (id),
    CONSTRAINT fk_fir_student FOREIGN KEY (student_id)
        REFERENCES dbo.students (id) ON DELETE NO ACTION,
    CONSTRAINT fk_fir_handled_by FOREIGN KEY (handled_by_user_id)
        REFERENCES dbo.users (id) ON DELETE NO ACTION,
    CONSTRAINT fk_fir_created_by FOREIGN KEY (created_by_user_id)
        REFERENCES dbo.users (id) ON DELETE NO ACTION,
    CONSTRAINT ck_fir_status CHECK (status IN (N'open', N'fulfilled', N'withdrawn')),
    CONSTRAINT ck_fir_requester_nonblank CHECK (LEN(LTRIM(RTRIM(requester_name))) > 0),
    CONSTRAINT ck_fir_rel_nonblank CHECK (LEN(LTRIM(RTRIM(requester_relationship))) > 0),
    CONSTRAINT ck_fir_scope_nonblank CHECK (LEN(LTRIM(RTRIM(record_scope))) > 0),
    CONSTRAINT ck_fir_due_within_45_days CHECK (due_on >= requested_on AND due_on <= DATEADD(DAY, 45, requested_on)),
    CONSTRAINT ck_fir_fulfilled_after_requested CHECK (fulfilled_on IS NULL OR fulfilled_on >= requested_on)
);

CREATE INDEX ix_fir_student_status
    ON dbo.ferpa_inspection_requests (student_id, status, destruction_hold_active, due_on);
GO

-- ---- C. P1-03: FERPA Amendment Requests & Statements of Disagreement (34 CFR 99.20-99.22) --------------

CREATE TABLE dbo.ferpa_amendment_requests (
    id                        BIGINT IDENTITY(1,1) NOT NULL,
    student_id                BIGINT               NOT NULL,
    requester_name            NVARCHAR(200)        NOT NULL,
    requester_relationship    NVARCHAR(64)         NOT NULL,
    contested_record_category NVARCHAR(120)        NOT NULL,
    contested_detail          NVARCHAR(2000)       NOT NULL,
    requested_change          NVARCHAR(2000)       NOT NULL,
    requested_on              DATE                 NOT NULL,
    status                    NVARCHAR(32)         COLLATE Latin1_General_100_CI_AS NOT NULL
                              CONSTRAINT df_far_status DEFAULT N'pending',
    decision_on               DATE                 NULL,
    decision_rationale        NVARCHAR(2000)       NULL,
    hearing_requested_on      DATE                 NULL,
    hearing_outcome           NVARCHAR(32)         COLLATE Latin1_General_100_CI_AS NULL,
    hearing_decided_on        DATE                 NULL,
    hearing_summary           NVARCHAR(2000)       NULL,
    decided_by_user_id        BIGINT               NULL,
    created_by_user_id        BIGINT               NULL,
    created_at                DATETIME2(3)         NOT NULL CONSTRAINT df_far_created_at DEFAULT SYSUTCDATETIME(),
    updated_at                DATETIME2(3)         NOT NULL CONSTRAINT df_far_updated_at DEFAULT SYSUTCDATETIME(),
    CONSTRAINT pk_ferpa_amendment_requests PRIMARY KEY (id),
    CONSTRAINT fk_far_student FOREIGN KEY (student_id)
        REFERENCES dbo.students (id) ON DELETE NO ACTION,
    CONSTRAINT fk_far_decided_by FOREIGN KEY (decided_by_user_id)
        REFERENCES dbo.users (id) ON DELETE NO ACTION,
    CONSTRAINT fk_far_created_by FOREIGN KEY (created_by_user_id)
        REFERENCES dbo.users (id) ON DELETE NO ACTION,
    CONSTRAINT ck_far_status CHECK (status IN (
        N'pending',
        N'approved',
        N'denied',
        N'hearing_requested',
        N'hearing_upheld',
        N'hearing_overturned',
        N'withdrawn'
    )),
    CONSTRAINT ck_far_hearing_outcome CHECK (
        hearing_outcome IS NULL OR hearing_outcome IN (N'upheld', N'overturned', N'settled')
    ),
    CONSTRAINT ck_far_requester_nonblank CHECK (LEN(LTRIM(RTRIM(requester_name))) > 0),
    CONSTRAINT ck_far_rel_nonblank CHECK (LEN(LTRIM(RTRIM(requester_relationship))) > 0),
    CONSTRAINT ck_far_category_nonblank CHECK (LEN(LTRIM(RTRIM(contested_record_category))) > 0),
    CONSTRAINT ck_far_detail_nonblank CHECK (LEN(LTRIM(RTRIM(contested_detail))) > 0),
    CONSTRAINT ck_far_change_nonblank CHECK (LEN(LTRIM(RTRIM(requested_change))) > 0),
    CONSTRAINT ck_far_decision_after_req CHECK (decision_on IS NULL OR decision_on >= requested_on),
    CONSTRAINT ck_far_hearing_after_req CHECK (hearing_decided_on IS NULL OR hearing_requested_on IS NULL OR hearing_decided_on >= hearing_requested_on)
);

CREATE INDEX ix_far_student_status
    ON dbo.ferpa_amendment_requests (student_id, status, requested_on DESC);

CREATE TABLE dbo.ferpa_statements_of_disagreement (
    id                   BIGINT IDENTITY(1,1) NOT NULL,
    student_id           BIGINT               NOT NULL,
    amendment_request_id BIGINT               NULL,
    record_category      NVARCHAR(120)        NOT NULL,
    statement_text       NVARCHAR(4000)       NOT NULL,
    authored_by_name     NVARCHAR(200)        NOT NULL,
    submitted_on         DATE                 NOT NULL,
    active               BIT                  NOT NULL CONSTRAINT df_fsd_active DEFAULT 1,
    recorded_by_user_id  BIGINT               NULL,
    created_at           DATETIME2(3)         NOT NULL CONSTRAINT df_fsd_created_at DEFAULT SYSUTCDATETIME(),
    CONSTRAINT pk_ferpa_statements_of_disagreement PRIMARY KEY (id),
    CONSTRAINT fk_fsd_student FOREIGN KEY (student_id)
        REFERENCES dbo.students (id) ON DELETE NO ACTION,
    CONSTRAINT fk_fsd_amendment FOREIGN KEY (amendment_request_id)
        REFERENCES dbo.ferpa_amendment_requests (id) ON DELETE NO ACTION,
    CONSTRAINT fk_fsd_recorded_by FOREIGN KEY (recorded_by_user_id)
        REFERENCES dbo.users (id) ON DELETE NO ACTION,
    CONSTRAINT ck_fsd_category_nonblank CHECK (LEN(LTRIM(RTRIM(record_category))) > 0),
    CONSTRAINT ck_fsd_statement_nonblank CHECK (LEN(LTRIM(RTRIM(statement_text))) > 0),
    CONSTRAINT ck_fsd_author_nonblank CHECK (LEN(LTRIM(RTRIM(authored_by_name))) > 0)
);

CREATE INDEX ix_fsd_student_active
    ON dbo.ferpa_statements_of_disagreement (student_id, active, submitted_on DESC, id DESC);
GO

-- ---- D. P1-04: PPRA Protected Surveys & Parental Consents (20 U.S.C. 1232h, 34 CFR Part 98) ------------

CREATE TABLE dbo.ppra_activities (
    id                 BIGINT IDENTITY(1,1) NOT NULL,
    school_year_id     BIGINT               NOT NULL,
    school_id          BIGINT               NULL,
    activity_code      NVARCHAR(64)         COLLATE Latin1_General_100_CI_AS NOT NULL,
    title              NVARCHAR(200)        NOT NULL,
    description        NVARCHAR(1000)       NULL,
    protected_category NVARCHAR(64)         COLLATE Latin1_General_100_CI_AS NOT NULL,
    federally_funded   BIT                  NOT NULL CONSTRAINT df_ppra_act_fed DEFAULT 0,
    consent_mode       NVARCHAR(24)         COLLATE Latin1_General_100_CI_AS NOT NULL,
    scheduled_on       DATE                 NULL,
    active             BIT                  NOT NULL CONSTRAINT df_ppra_act_active DEFAULT 1,
    created_by_user_id BIGINT               NULL,
    created_at         DATETIME2(3)         NOT NULL CONSTRAINT df_ppra_act_created_at DEFAULT SYSUTCDATETIME(),
    CONSTRAINT pk_ppra_activities PRIMARY KEY (id),
    CONSTRAINT uq_ppra_activities_year_code UNIQUE (school_year_id, activity_code),
    CONSTRAINT fk_ppra_act_school_year FOREIGN KEY (school_year_id)
        REFERENCES dbo.school_years (id) ON DELETE NO ACTION,
    CONSTRAINT fk_ppra_act_school FOREIGN KEY (school_id)
        REFERENCES dbo.schools (id) ON DELETE NO ACTION,
    CONSTRAINT fk_ppra_act_created_by FOREIGN KEY (created_by_user_id)
        REFERENCES dbo.users (id) ON DELETE NO ACTION,
    CONSTRAINT ck_ppra_act_code_nonblank CHECK (LEN(LTRIM(RTRIM(activity_code))) > 0),
    CONSTRAINT ck_ppra_act_title_nonblank CHECK (LEN(LTRIM(RTRIM(title))) > 0),
    CONSTRAINT ck_ppra_act_category CHECK (protected_category IN (
        N'political_affiliations',
        N'mental_psychological_problems',
        N'sex_behavior_attitudes',
        N'illegal_antisocial_behavior',
        N'critical_appraisals_family',
        N'privileged_relationships',
        N'religious_practices_beliefs',
        N'income_other_than_program_eligibility',
        N'commercial_marketing'
    )),
    CONSTRAINT ck_ppra_act_consent_mode CHECK (consent_mode IN (
        N'opt_in_required',
        N'opt_out_allowed'
    )),
    CONSTRAINT ck_ppra_act_federal_opt_in CHECK (
        federally_funded = 0 OR consent_mode = N'opt_in_required'
    )
);

CREATE INDEX ix_ppra_act_year_active
    ON dbo.ppra_activities (school_year_id, active, scheduled_on);

CREATE TABLE dbo.student_ppra_consents (
    id                  BIGINT IDENTITY(1,1) NOT NULL,
    activity_id         BIGINT               NOT NULL,
    student_id          BIGINT               NOT NULL,
    decision            NVARCHAR(24)         COLLATE Latin1_General_100_CI_AS NOT NULL,
    signed_by_name      NVARCHAR(200)        NOT NULL,
    signed_on           DATE                 NOT NULL,
    source_channel      NVARCHAR(32)         COLLATE Latin1_General_100_CI_AS NOT NULL
                        CONSTRAINT df_spc_source DEFAULT N'staff',
    recorded_by_user_id BIGINT               NULL,
    created_at          DATETIME2(3)         NOT NULL CONSTRAINT df_spc_created_at DEFAULT SYSUTCDATETIME(),
    updated_at          DATETIME2(3)         NOT NULL CONSTRAINT df_spc_updated_at DEFAULT SYSUTCDATETIME(),
    CONSTRAINT pk_student_ppra_consents PRIMARY KEY (id),
    CONSTRAINT uq_spc_activity_student UNIQUE (activity_id, student_id),
    CONSTRAINT fk_spc_activity FOREIGN KEY (activity_id)
        REFERENCES dbo.ppra_activities (id) ON DELETE NO ACTION,
    CONSTRAINT fk_spc_student FOREIGN KEY (student_id)
        REFERENCES dbo.students (id) ON DELETE NO ACTION,
    CONSTRAINT fk_spc_recorded_by FOREIGN KEY (recorded_by_user_id)
        REFERENCES dbo.users (id) ON DELETE NO ACTION,
    CONSTRAINT ck_spc_decision CHECK (decision IN (N'opted_in', N'opted_out')),
    CONSTRAINT ck_spc_source CHECK (source_channel IN (N'staff', N'parent_portal', N'student_portal', N'paper_form')),
    CONSTRAINT ck_spc_signer_nonblank CHECK (LEN(LTRIM(RTRIM(signed_by_name))) > 0)
);

CREATE INDEX ix_spc_student_activity
    ON dbo.student_ppra_consents (student_id, activity_id, decision);
GO

-- ---- E. P1-05: 60-Year DTMB GS02 Data Retention Policies, Student Retentions & Legal Holds -------------

CREATE TABLE dbo.data_retention_policies (
    id                 BIGINT IDENTITY(1,1) NOT NULL,
    record_class_key   NVARCHAR(80)         COLLATE Latin1_General_100_CI_AS NOT NULL,
    display_name       NVARCHAR(200)        NOT NULL,
    schedule_citation  NVARCHAR(160)        NOT NULL,
    retention_years    INT                  NULL,
    retention_days     INT                  NULL,
    purge_eligible     BIT                  NOT NULL CONSTRAINT df_drp_purge_eligible DEFAULT 0,
    active             BIT                  NOT NULL CONSTRAINT df_drp_active DEFAULT 1,
    updated_by_user_id BIGINT               NULL,
    created_at         DATETIME2(3)         NOT NULL CONSTRAINT df_drp_created_at DEFAULT SYSUTCDATETIME(),
    updated_at         DATETIME2(3)         NOT NULL CONSTRAINT df_drp_updated_at DEFAULT SYSUTCDATETIME(),
    CONSTRAINT pk_data_retention_policies PRIMARY KEY (id),
    CONSTRAINT uq_drp_record_class_key UNIQUE (record_class_key),
    CONSTRAINT fk_drp_updated_by FOREIGN KEY (updated_by_user_id)
        REFERENCES dbo.users (id) ON DELETE NO ACTION,
    CONSTRAINT ck_drp_key_nonblank CHECK (LEN(LTRIM(RTRIM(record_class_key))) > 0),
    CONSTRAINT ck_drp_name_nonblank CHECK (LEN(LTRIM(RTRIM(display_name))) > 0),
    CONSTRAINT ck_drp_citation_nonblank CHECK (LEN(LTRIM(RTRIM(schedule_citation))) > 0),
    CONSTRAINT ck_drp_years_positive CHECK (retention_years IS NULL OR retention_years > 0),
    CONSTRAINT ck_drp_days_positive CHECK (retention_days IS NULL OR retention_days > 0),
    CONSTRAINT ck_drp_duration_present CHECK (retention_years IS NOT NULL OR retention_days IS NOT NULL)
);

INSERT INTO dbo.data_retention_policies
    (record_class_key, display_name, schedule_citation, retention_years, retention_days, purge_eligible, active)
SELECT v.record_class_key, v.display_name, v.schedule_citation, v.retention_years, v.retention_days, v.purge_eligible, 1
FROM (VALUES
    (N'ca60_cumulative_record', N'Michigan CA-60 Cumulative Record',    N'DTMB GS02 2.1400A',               60,  NULL, 0),
    (N'ai_messages',            N'Ask AI Assistant Messages',           N'District Transient PII Schedule', NULL,  90, 1),
    (N'webhook_deliveries',     N'Outbound Webhook Delivery Payloads',  N'District Transient PII Schedule', NULL,  90, 1),
    (N'visitor_entries',        N'Visitor Front-Desk Check-In Logs',    N'District Visitor Log Schedule',   NULL, 365, 1)
) AS v (record_class_key, display_name, schedule_citation, retention_years, retention_days, purge_eligible)
WHERE NOT EXISTS (
    SELECT 1
    FROM dbo.data_retention_policies AS p
    WHERE p.record_class_key COLLATE DATABASE_DEFAULT = v.record_class_key COLLATE DATABASE_DEFAULT
);

CREATE TABLE dbo.student_record_retentions (
    id                 BIGINT IDENTITY(1,1) NOT NULL,
    student_id         BIGINT               NOT NULL,
    record_class_key   NVARCHAR(80)         COLLATE Latin1_General_100_CI_AS NOT NULL,
    last_attendance_on DATE                 NOT NULL,
    retain_until_on    DATE                 NOT NULL,
    schedule_citation  NVARCHAR(160)        NOT NULL CONSTRAINT df_srr_citation DEFAULT N'DTMB GS02 2.1400A',
    updated_by_user_id BIGINT               NULL,
    created_at         DATETIME2(3)         NOT NULL CONSTRAINT df_srr_created_at DEFAULT SYSUTCDATETIME(),
    updated_at         DATETIME2(3)         NOT NULL CONSTRAINT df_srr_updated_at DEFAULT SYSUTCDATETIME(),
    CONSTRAINT pk_student_record_retentions PRIMARY KEY (id),
    CONSTRAINT uq_srr_student_record_class UNIQUE (student_id, record_class_key),
    CONSTRAINT fk_srr_student FOREIGN KEY (student_id)
        REFERENCES dbo.students (id) ON DELETE NO ACTION,
    CONSTRAINT fk_srr_policy FOREIGN KEY (record_class_key)
        REFERENCES dbo.data_retention_policies (record_class_key) ON DELETE NO ACTION,
    CONSTRAINT fk_srr_updated_by FOREIGN KEY (updated_by_user_id)
        REFERENCES dbo.users (id) ON DELETE NO ACTION,
    CONSTRAINT ck_srr_retain_after_last_att CHECK (retain_until_on >= last_attendance_on)
);

CREATE INDEX ix_srr_class_retain_until
    ON dbo.student_record_retentions (record_class_key, retain_until_on);

CREATE TABLE dbo.student_legal_holds (
    id                  BIGINT IDENTITY(1,1) NOT NULL,
    student_id          BIGINT               NOT NULL,
    hold_reason         NVARCHAR(500)        NOT NULL,
    matter_reference    NVARCHAR(160)        NULL,
    hold_active         BIT                  NOT NULL CONSTRAINT df_slh_hold_active DEFAULT 1,
    placed_on           DATE                 NOT NULL,
    placed_by_user_id   BIGINT               NULL,
    released_on         DATE                 NULL,
    released_by_user_id BIGINT               NULL,
    release_notes       NVARCHAR(500)        NULL,
    created_at          DATETIME2(3)         NOT NULL CONSTRAINT df_slh_created_at DEFAULT SYSUTCDATETIME(),
    updated_at          DATETIME2(3)         NOT NULL CONSTRAINT df_slh_updated_at DEFAULT SYSUTCDATETIME(),
    CONSTRAINT pk_student_legal_holds PRIMARY KEY (id),
    CONSTRAINT fk_slh_student FOREIGN KEY (student_id)
        REFERENCES dbo.students (id) ON DELETE NO ACTION,
    CONSTRAINT fk_slh_placed_by FOREIGN KEY (placed_by_user_id)
        REFERENCES dbo.users (id) ON DELETE NO ACTION,
    CONSTRAINT fk_slh_released_by FOREIGN KEY (released_by_user_id)
        REFERENCES dbo.users (id) ON DELETE NO ACTION,
    CONSTRAINT ck_slh_reason_nonblank CHECK (LEN(LTRIM(RTRIM(hold_reason))) > 0),
    CONSTRAINT ck_slh_release_after_placed CHECK (released_on IS NULL OR released_on >= placed_on)
);

CREATE INDEX ix_slh_student_active
    ON dbo.student_legal_holds (student_id, hold_active, placed_on DESC);
GO

-- ---- F. P1-06: Vendor DPA / School Official Contract Registry (34 CFR 99.31(a)(1)(i)(B)) ---------------

CREATE TABLE dbo.vendor_data_agreements (
    id                        BIGINT IDENTITY(1,1) NOT NULL,
    vendor_key                NVARCHAR(80)         COLLATE Latin1_General_100_CI_AS NOT NULL,
    vendor_name               NVARCHAR(200)        NOT NULL,
    dpa_signed_on             DATE                 NOT NULL,
    expires_on                DATE                 NOT NULL,
    school_official_exception BIT                  NOT NULL CONSTRAINT df_vda_school_official DEFAULT 1,
    data_categories_json      NVARCHAR(1000)       NULL,
    contract_reference        NVARCHAR(160)        NULL,
    active                    BIT                  NOT NULL CONSTRAINT df_vda_active DEFAULT 1,
    recorded_by_user_id       BIGINT               NULL,
    created_at                DATETIME2(3)         NOT NULL CONSTRAINT df_vda_created_at DEFAULT SYSUTCDATETIME(),
    updated_at                DATETIME2(3)         NOT NULL CONSTRAINT df_vda_updated_at DEFAULT SYSUTCDATETIME(),
    CONSTRAINT pk_vendor_data_agreements PRIMARY KEY (id),
    CONSTRAINT fk_vda_recorded_by FOREIGN KEY (recorded_by_user_id)
        REFERENCES dbo.users (id) ON DELETE NO ACTION,
    CONSTRAINT ck_vda_key_nonblank CHECK (LEN(LTRIM(RTRIM(vendor_key))) > 0),
    CONSTRAINT ck_vda_name_nonblank CHECK (LEN(LTRIM(RTRIM(vendor_name))) > 0),
    CONSTRAINT ck_vda_expires_after_signed CHECK (expires_on >= dpa_signed_on)
);

CREATE INDEX ix_vda_vendor_active_exp
    ON dbo.vendor_data_agreements (vendor_key, active, expires_on DESC);
GO

-- ---- G. Set-Based dbo.record_changes Audit Triggers on All 9 New Tables --------------------------------

CREATE OR ALTER TRIGGER dbo.trg_ferpa_inspection_requests_record_changes
ON dbo.ferpa_inspection_requests
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;

    INSERT INTO dbo.record_changes
        (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'ferpa_inspection_requests',
        CAST(COALESCE(i.id, d.id) AS BIGINT),
        CASE WHEN d.id IS NULL THEN 'INSERT' WHEN i.id IS NULL THEN 'DELETE' ELSE 'UPDATE' END,
        c.column_name,
        c.old_value,
        c.new_value,
        TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_actor_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
    FROM inserted AS i
    FULL OUTER JOIN deleted AS d ON d.id = i.id
    CROSS APPLY (VALUES
        (N'student_id',              CAST(d.student_id AS NVARCHAR(4000))              COLLATE Latin1_General_100_BIN2, CAST(i.student_id AS NVARCHAR(4000))              COLLATE Latin1_General_100_BIN2),
        (N'requester_name',          CAST(d.requester_name AS NVARCHAR(4000))          COLLATE Latin1_General_100_BIN2, CAST(i.requester_name AS NVARCHAR(4000))          COLLATE Latin1_General_100_BIN2),
        (N'requester_relationship',  CAST(d.requester_relationship AS NVARCHAR(4000))  COLLATE Latin1_General_100_BIN2, CAST(i.requester_relationship AS NVARCHAR(4000))  COLLATE Latin1_General_100_BIN2),
        (N'requested_on',            CAST(d.requested_on AS NVARCHAR(4000))            COLLATE Latin1_General_100_BIN2, CAST(i.requested_on AS NVARCHAR(4000))            COLLATE Latin1_General_100_BIN2),
        (N'due_on',                  CAST(d.due_on AS NVARCHAR(4000))                  COLLATE Latin1_General_100_BIN2, CAST(i.due_on AS NVARCHAR(4000))                  COLLATE Latin1_General_100_BIN2),
        (N'status',                  CAST(d.status AS NVARCHAR(4000))                  COLLATE Latin1_General_100_BIN2, CAST(i.status AS NVARCHAR(4000))                  COLLATE Latin1_General_100_BIN2),
        (N'destruction_hold_active', CAST(d.destruction_hold_active AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.destruction_hold_active AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'fulfilled_on',            CAST(d.fulfilled_on AS NVARCHAR(4000))            COLLATE Latin1_General_100_BIN2, CAST(i.fulfilled_on AS NVARCHAR(4000))            COLLATE Latin1_General_100_BIN2),
        (N'handled_by_user_id',      CAST(d.handled_by_user_id AS NVARCHAR(4000))      COLLATE Latin1_General_100_BIN2, CAST(i.handled_by_user_id AS NVARCHAR(4000))      COLLATE Latin1_General_100_BIN2)
    ) AS c (column_name, old_value, new_value)
    WHERE (c.old_value IS NULL AND c.new_value IS NOT NULL)
       OR (c.old_value IS NOT NULL AND c.new_value IS NULL)
       OR c.old_value <> c.new_value
       OR DATALENGTH(c.old_value) <> DATALENGTH(c.new_value);
END;
GO

CREATE OR ALTER TRIGGER dbo.trg_ferpa_amendment_requests_record_changes
ON dbo.ferpa_amendment_requests
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;

    INSERT INTO dbo.record_changes
        (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'ferpa_amendment_requests',
        CAST(COALESCE(i.id, d.id) AS BIGINT),
        CASE WHEN d.id IS NULL THEN 'INSERT' WHEN i.id IS NULL THEN 'DELETE' ELSE 'UPDATE' END,
        c.column_name,
        c.old_value,
        c.new_value,
        TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_actor_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
    FROM inserted AS i
    FULL OUTER JOIN deleted AS d ON d.id = i.id
    CROSS APPLY (VALUES
        (N'student_id',                CAST(d.student_id AS NVARCHAR(4000))                COLLATE Latin1_General_100_BIN2, CAST(i.student_id AS NVARCHAR(4000))                COLLATE Latin1_General_100_BIN2),
        (N'contested_record_category', CAST(d.contested_record_category AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.contested_record_category AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'status',                    CAST(d.status AS NVARCHAR(4000))                    COLLATE Latin1_General_100_BIN2, CAST(i.status AS NVARCHAR(4000))                    COLLATE Latin1_General_100_BIN2),
        (N'decision_on',               CAST(d.decision_on AS NVARCHAR(4000))               COLLATE Latin1_General_100_BIN2, CAST(i.decision_on AS NVARCHAR(4000))               COLLATE Latin1_General_100_BIN2),
        (N'hearing_outcome',           CAST(d.hearing_outcome AS NVARCHAR(4000))           COLLATE Latin1_General_100_BIN2, CAST(i.hearing_outcome AS NVARCHAR(4000))           COLLATE Latin1_General_100_BIN2),
        (N'hearing_decided_on',        CAST(d.hearing_decided_on AS NVARCHAR(4000))        COLLATE Latin1_General_100_BIN2, CAST(i.hearing_decided_on AS NVARCHAR(4000))        COLLATE Latin1_General_100_BIN2),
        (N'decided_by_user_id',        CAST(d.decided_by_user_id AS NVARCHAR(4000))        COLLATE Latin1_General_100_BIN2, CAST(i.decided_by_user_id AS NVARCHAR(4000))        COLLATE Latin1_General_100_BIN2)
    ) AS c (column_name, old_value, new_value)
    WHERE (c.old_value IS NULL AND c.new_value IS NOT NULL)
       OR (c.old_value IS NOT NULL AND c.new_value IS NULL)
       OR c.old_value <> c.new_value
       OR DATALENGTH(c.old_value) <> DATALENGTH(c.new_value);
END;
GO

CREATE OR ALTER TRIGGER dbo.trg_ferpa_statements_of_disagreement_record_changes
ON dbo.ferpa_statements_of_disagreement
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;

    INSERT INTO dbo.record_changes
        (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'ferpa_statements_of_disagreement',
        CAST(COALESCE(i.id, d.id) AS BIGINT),
        CASE WHEN d.id IS NULL THEN 'INSERT' WHEN i.id IS NULL THEN 'DELETE' ELSE 'UPDATE' END,
        c.column_name,
        c.old_value,
        c.new_value,
        TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_actor_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
    FROM inserted AS i
    FULL OUTER JOIN deleted AS d ON d.id = i.id
    CROSS APPLY (VALUES
        (N'student_id',           CAST(d.student_id AS NVARCHAR(4000))           COLLATE Latin1_General_100_BIN2, CAST(i.student_id AS NVARCHAR(4000))           COLLATE Latin1_General_100_BIN2),
        (N'amendment_request_id', CAST(d.amendment_request_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.amendment_request_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'record_category',      CAST(d.record_category AS NVARCHAR(4000))      COLLATE Latin1_General_100_BIN2, CAST(i.record_category AS NVARCHAR(4000))      COLLATE Latin1_General_100_BIN2),
        (N'statement_text',       CAST(d.statement_text AS NVARCHAR(4000))       COLLATE Latin1_General_100_BIN2, CAST(i.statement_text AS NVARCHAR(4000))       COLLATE Latin1_General_100_BIN2),
        (N'authored_by_name',     CAST(d.authored_by_name AS NVARCHAR(4000))     COLLATE Latin1_General_100_BIN2, CAST(i.authored_by_name AS NVARCHAR(4000))     COLLATE Latin1_General_100_BIN2),
        (N'submitted_on',         CAST(d.submitted_on AS NVARCHAR(4000))         COLLATE Latin1_General_100_BIN2, CAST(i.submitted_on AS NVARCHAR(4000))         COLLATE Latin1_General_100_BIN2),
        (N'active',               CAST(d.active AS NVARCHAR(4000))               COLLATE Latin1_General_100_BIN2, CAST(i.active AS NVARCHAR(4000))               COLLATE Latin1_General_100_BIN2)
    ) AS c (column_name, old_value, new_value)
    WHERE (c.old_value IS NULL AND c.new_value IS NOT NULL)
       OR (c.old_value IS NOT NULL AND c.new_value IS NULL)
       OR c.old_value <> c.new_value
       OR DATALENGTH(c.old_value) <> DATALENGTH(c.new_value);
END;
GO

CREATE OR ALTER TRIGGER dbo.trg_ppra_activities_record_changes
ON dbo.ppra_activities
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;

    INSERT INTO dbo.record_changes
        (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'ppra_activities',
        CAST(COALESCE(i.id, d.id) AS BIGINT),
        CASE WHEN d.id IS NULL THEN 'INSERT' WHEN i.id IS NULL THEN 'DELETE' ELSE 'UPDATE' END,
        c.column_name,
        c.old_value,
        c.new_value,
        TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_actor_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
    FROM inserted AS i
    FULL OUTER JOIN deleted AS d ON d.id = i.id
    CROSS APPLY (VALUES
        (N'school_year_id',     CAST(d.school_year_id AS NVARCHAR(4000))     COLLATE Latin1_General_100_BIN2, CAST(i.school_year_id AS NVARCHAR(4000))     COLLATE Latin1_General_100_BIN2),
        (N'school_id',          CAST(d.school_id AS NVARCHAR(4000))          COLLATE Latin1_General_100_BIN2, CAST(i.school_id AS NVARCHAR(4000))          COLLATE Latin1_General_100_BIN2),
        (N'activity_code',      CAST(d.activity_code AS NVARCHAR(4000))      COLLATE Latin1_General_100_BIN2, CAST(i.activity_code AS NVARCHAR(4000))      COLLATE Latin1_General_100_BIN2),
        (N'title',              CAST(d.title AS NVARCHAR(4000))              COLLATE Latin1_General_100_BIN2, CAST(i.title AS NVARCHAR(4000))              COLLATE Latin1_General_100_BIN2),
        (N'protected_category', CAST(d.protected_category AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.protected_category AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'federally_funded',   CAST(d.federally_funded AS NVARCHAR(4000))   COLLATE Latin1_General_100_BIN2, CAST(i.federally_funded AS NVARCHAR(4000))   COLLATE Latin1_General_100_BIN2),
        (N'consent_mode',       CAST(d.consent_mode AS NVARCHAR(4000))       COLLATE Latin1_General_100_BIN2, CAST(i.consent_mode AS NVARCHAR(4000))       COLLATE Latin1_General_100_BIN2),
        (N'active',             CAST(d.active AS NVARCHAR(4000))             COLLATE Latin1_General_100_BIN2, CAST(i.active AS NVARCHAR(4000))             COLLATE Latin1_General_100_BIN2)
    ) AS c (column_name, old_value, new_value)
    WHERE (c.old_value IS NULL AND c.new_value IS NOT NULL)
       OR (c.old_value IS NOT NULL AND c.new_value IS NULL)
       OR c.old_value <> c.new_value
       OR DATALENGTH(c.old_value) <> DATALENGTH(c.new_value);
END;
GO

CREATE OR ALTER TRIGGER dbo.trg_student_ppra_consents_record_changes
ON dbo.student_ppra_consents
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;

    INSERT INTO dbo.record_changes
        (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'student_ppra_consents',
        CAST(COALESCE(i.id, d.id) AS BIGINT),
        CASE WHEN d.id IS NULL THEN 'INSERT' WHEN i.id IS NULL THEN 'DELETE' ELSE 'UPDATE' END,
        c.column_name,
        c.old_value,
        c.new_value,
        TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_actor_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
    FROM inserted AS i
    FULL OUTER JOIN deleted AS d ON d.id = i.id
    CROSS APPLY (VALUES
        (N'activity_id',         CAST(d.activity_id AS NVARCHAR(4000))         COLLATE Latin1_General_100_BIN2, CAST(i.activity_id AS NVARCHAR(4000))         COLLATE Latin1_General_100_BIN2),
        (N'student_id',          CAST(d.student_id AS NVARCHAR(4000))          COLLATE Latin1_General_100_BIN2, CAST(i.student_id AS NVARCHAR(4000))          COLLATE Latin1_General_100_BIN2),
        (N'decision',            CAST(d.decision AS NVARCHAR(4000))            COLLATE Latin1_General_100_BIN2, CAST(i.decision AS NVARCHAR(4000))            COLLATE Latin1_General_100_BIN2),
        (N'signed_by_name',      CAST(d.signed_by_name AS NVARCHAR(4000))      COLLATE Latin1_General_100_BIN2, CAST(i.signed_by_name AS NVARCHAR(4000))      COLLATE Latin1_General_100_BIN2),
        (N'signed_on',           CAST(d.signed_on AS NVARCHAR(4000))           COLLATE Latin1_General_100_BIN2, CAST(i.signed_on AS NVARCHAR(4000))           COLLATE Latin1_General_100_BIN2),
        (N'source_channel',      CAST(d.source_channel AS NVARCHAR(4000))      COLLATE Latin1_General_100_BIN2, CAST(i.source_channel AS NVARCHAR(4000))      COLLATE Latin1_General_100_BIN2),
        (N'recorded_by_user_id', CAST(d.recorded_by_user_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.recorded_by_user_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2)
    ) AS c (column_name, old_value, new_value)
    WHERE (c.old_value IS NULL AND c.new_value IS NOT NULL)
       OR (c.old_value IS NOT NULL AND c.new_value IS NULL)
       OR c.old_value <> c.new_value
       OR DATALENGTH(c.old_value) <> DATALENGTH(c.new_value);
END;
GO

CREATE OR ALTER TRIGGER dbo.trg_data_retention_policies_record_changes
ON dbo.data_retention_policies
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;

    INSERT INTO dbo.record_changes
        (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'data_retention_policies',
        CAST(COALESCE(i.id, d.id) AS BIGINT),
        CASE WHEN d.id IS NULL THEN 'INSERT' WHEN i.id IS NULL THEN 'DELETE' ELSE 'UPDATE' END,
        c.column_name,
        c.old_value,
        c.new_value,
        TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_actor_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
    FROM inserted AS i
    FULL OUTER JOIN deleted AS d ON d.id = i.id
    CROSS APPLY (VALUES
        (N'record_class_key',  CAST(d.record_class_key AS NVARCHAR(4000))  COLLATE Latin1_General_100_BIN2, CAST(i.record_class_key AS NVARCHAR(4000))  COLLATE Latin1_General_100_BIN2),
        (N'schedule_citation', CAST(d.schedule_citation AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.schedule_citation AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'retention_years',   CAST(d.retention_years AS NVARCHAR(4000))   COLLATE Latin1_General_100_BIN2, CAST(i.retention_years AS NVARCHAR(4000))   COLLATE Latin1_General_100_BIN2),
        (N'retention_days',    CAST(d.retention_days AS NVARCHAR(4000))    COLLATE Latin1_General_100_BIN2, CAST(i.retention_days AS NVARCHAR(4000))    COLLATE Latin1_General_100_BIN2),
        (N'purge_eligible',    CAST(d.purge_eligible AS NVARCHAR(4000))    COLLATE Latin1_General_100_BIN2, CAST(i.purge_eligible AS NVARCHAR(4000))    COLLATE Latin1_General_100_BIN2),
        (N'active',            CAST(d.active AS NVARCHAR(4000))            COLLATE Latin1_General_100_BIN2, CAST(i.active AS NVARCHAR(4000))            COLLATE Latin1_General_100_BIN2)
    ) AS c (column_name, old_value, new_value)
    WHERE (c.old_value IS NULL AND c.new_value IS NOT NULL)
       OR (c.old_value IS NOT NULL AND c.new_value IS NULL)
       OR c.old_value <> c.new_value
       OR DATALENGTH(c.old_value) <> DATALENGTH(c.new_value);
END;
GO

CREATE OR ALTER TRIGGER dbo.trg_student_record_retentions_record_changes
ON dbo.student_record_retentions
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;

    INSERT INTO dbo.record_changes
        (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'student_record_retentions',
        CAST(COALESCE(i.id, d.id) AS BIGINT),
        CASE WHEN d.id IS NULL THEN 'INSERT' WHEN i.id IS NULL THEN 'DELETE' ELSE 'UPDATE' END,
        c.column_name,
        c.old_value,
        c.new_value,
        TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_actor_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
    FROM inserted AS i
    FULL OUTER JOIN deleted AS d ON d.id = i.id
    CROSS APPLY (VALUES
        (N'student_id',         CAST(d.student_id AS NVARCHAR(4000))         COLLATE Latin1_General_100_BIN2, CAST(i.student_id AS NVARCHAR(4000))         COLLATE Latin1_General_100_BIN2),
        (N'record_class_key',   CAST(d.record_class_key AS NVARCHAR(4000))   COLLATE Latin1_General_100_BIN2, CAST(i.record_class_key AS NVARCHAR(4000))   COLLATE Latin1_General_100_BIN2),
        (N'last_attendance_on', CAST(d.last_attendance_on AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.last_attendance_on AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'retain_until_on',    CAST(d.retain_until_on AS NVARCHAR(4000))    COLLATE Latin1_General_100_BIN2, CAST(i.retain_until_on AS NVARCHAR(4000))    COLLATE Latin1_General_100_BIN2),
        (N'schedule_citation',  CAST(d.schedule_citation AS NVARCHAR(4000))  COLLATE Latin1_General_100_BIN2, CAST(i.schedule_citation AS NVARCHAR(4000))  COLLATE Latin1_General_100_BIN2)
    ) AS c (column_name, old_value, new_value)
    WHERE (c.old_value IS NULL AND c.new_value IS NOT NULL)
       OR (c.old_value IS NOT NULL AND c.new_value IS NULL)
       OR c.old_value <> c.new_value
       OR DATALENGTH(c.old_value) <> DATALENGTH(c.new_value);
END;
GO

CREATE OR ALTER TRIGGER dbo.trg_student_legal_holds_record_changes
ON dbo.student_legal_holds
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;

    INSERT INTO dbo.record_changes
        (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'student_legal_holds',
        CAST(COALESCE(i.id, d.id) AS BIGINT),
        CASE WHEN d.id IS NULL THEN 'INSERT' WHEN i.id IS NULL THEN 'DELETE' ELSE 'UPDATE' END,
        c.column_name,
        c.old_value,
        c.new_value,
        TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_actor_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
    FROM inserted AS i
    FULL OUTER JOIN deleted AS d ON d.id = i.id
    CROSS APPLY (VALUES
        (N'student_id',          CAST(d.student_id AS NVARCHAR(4000))          COLLATE Latin1_General_100_BIN2, CAST(i.student_id AS NVARCHAR(4000))          COLLATE Latin1_General_100_BIN2),
        (N'hold_reason',         CAST(d.hold_reason AS NVARCHAR(4000))         COLLATE Latin1_General_100_BIN2, CAST(i.hold_reason AS NVARCHAR(4000))         COLLATE Latin1_General_100_BIN2),
        (N'matter_reference',    CAST(d.matter_reference AS NVARCHAR(4000))    COLLATE Latin1_General_100_BIN2, CAST(i.matter_reference AS NVARCHAR(4000))    COLLATE Latin1_General_100_BIN2),
        (N'hold_active',         CAST(d.hold_active AS NVARCHAR(4000))         COLLATE Latin1_General_100_BIN2, CAST(i.hold_active AS NVARCHAR(4000))         COLLATE Latin1_General_100_BIN2),
        (N'placed_on',           CAST(d.placed_on AS NVARCHAR(4000))           COLLATE Latin1_General_100_BIN2, CAST(i.placed_on AS NVARCHAR(4000))           COLLATE Latin1_General_100_BIN2),
        (N'released_on',         CAST(d.released_on AS NVARCHAR(4000))         COLLATE Latin1_General_100_BIN2, CAST(i.released_on AS NVARCHAR(4000))         COLLATE Latin1_General_100_BIN2),
        (N'released_by_user_id', CAST(d.released_by_user_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.released_by_user_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2)
    ) AS c (column_name, old_value, new_value)
    WHERE (c.old_value IS NULL AND c.new_value IS NOT NULL)
       OR (c.old_value IS NOT NULL AND c.new_value IS NULL)
       OR c.old_value <> c.new_value
       OR DATALENGTH(c.old_value) <> DATALENGTH(c.new_value);
END;
GO

CREATE OR ALTER TRIGGER dbo.trg_vendor_data_agreements_record_changes
ON dbo.vendor_data_agreements
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;

    INSERT INTO dbo.record_changes
        (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'vendor_data_agreements',
        CAST(COALESCE(i.id, d.id) AS BIGINT),
        CASE WHEN d.id IS NULL THEN 'INSERT' WHEN i.id IS NULL THEN 'DELETE' ELSE 'UPDATE' END,
        c.column_name,
        c.old_value,
        c.new_value,
        TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_actor_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
    FROM inserted AS i
    FULL OUTER JOIN deleted AS d ON d.id = i.id
    CROSS APPLY (VALUES
        (N'vendor_key',                CAST(d.vendor_key AS NVARCHAR(4000))                COLLATE Latin1_General_100_BIN2, CAST(i.vendor_key AS NVARCHAR(4000))                COLLATE Latin1_General_100_BIN2),
        (N'vendor_name',               CAST(d.vendor_name AS NVARCHAR(4000))               COLLATE Latin1_General_100_BIN2, CAST(i.vendor_name AS NVARCHAR(4000))               COLLATE Latin1_General_100_BIN2),
        (N'dpa_signed_on',             CAST(d.dpa_signed_on AS NVARCHAR(4000))             COLLATE Latin1_General_100_BIN2, CAST(i.dpa_signed_on AS NVARCHAR(4000))             COLLATE Latin1_General_100_BIN2),
        (N'expires_on',                CAST(d.expires_on AS NVARCHAR(4000))                COLLATE Latin1_General_100_BIN2, CAST(i.expires_on AS NVARCHAR(4000))                COLLATE Latin1_General_100_BIN2),
        (N'school_official_exception', CAST(d.school_official_exception AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.school_official_exception AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'contract_reference',        CAST(d.contract_reference AS NVARCHAR(4000))        COLLATE Latin1_General_100_BIN2, CAST(i.contract_reference AS NVARCHAR(4000))        COLLATE Latin1_General_100_BIN2),
        (N'active',                    CAST(d.active AS NVARCHAR(4000))                    COLLATE Latin1_General_100_BIN2, CAST(i.active AS NVARCHAR(4000))                    COLLATE Latin1_General_100_BIN2)
    ) AS c (column_name, old_value, new_value)
    WHERE (c.old_value IS NULL AND c.new_value IS NOT NULL)
       OR (c.old_value IS NOT NULL AND c.new_value IS NULL)
       OR c.old_value <> c.new_value
       OR DATALENGTH(c.old_value) <> DATALENGTH(c.new_value);
END;
GO

-- ---- H. Explicit sis_query Denials on All 9 New Base Tables --------------------------------------------

DENY SELECT, INSERT, UPDATE, DELETE ON dbo.ferpa_inspection_requests TO sis_query;
DENY SELECT, INSERT, UPDATE, DELETE ON dbo.ferpa_amendment_requests TO sis_query;
DENY SELECT, INSERT, UPDATE, DELETE ON dbo.ferpa_statements_of_disagreement TO sis_query;
DENY SELECT, INSERT, UPDATE, DELETE ON dbo.ppra_activities TO sis_query;
DENY SELECT, INSERT, UPDATE, DELETE ON dbo.student_ppra_consents TO sis_query;
DENY SELECT, INSERT, UPDATE, DELETE ON dbo.data_retention_policies TO sis_query;
DENY SELECT, INSERT, UPDATE, DELETE ON dbo.student_record_retentions TO sis_query;
DENY SELECT, INSERT, UPDATE, DELETE ON dbo.student_legal_holds TO sis_query;
DENY SELECT, INSERT, UPDATE, DELETE ON dbo.vendor_data_agreements TO sis_query;
GO
