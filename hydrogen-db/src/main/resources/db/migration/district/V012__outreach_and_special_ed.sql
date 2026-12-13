-- District database: M5c family outreach (broadcasts, deliveries, strict STOP opt-out registry, automated
-- attendance callout rules) and Special Education (IEP & 504 support plans, accommodations, goals, service
-- minutes, team members, ciphertext-only clinical notes, and explicit plan access grants).
--
-- No foreign key here cascades (ON DELETE NO ACTION everywhere). Exact DECIMAL types are used for service
-- minutes. Every JSON column carries an ISJSON check constraint. Clinical notes store ONLY ciphertext at rest.

-- ---- Family outreach ---------------------------------------------------------------------------------------

CREATE TABLE dbo.outreach_broadcasts (
    id                    BIGINT IDENTITY(1,1) NOT NULL,
    school_id             BIGINT        NULL,
    title                 NVARCHAR(200) COLLATE Latin1_General_100_CI_AI_SC NOT NULL,
    body_text             NVARCHAR(MAX) NOT NULL,
    channels_json         NVARCHAR(MAX) NOT NULL CONSTRAINT df_outreach_broadcasts_channels DEFAULT N'[]',
    priority              NVARCHAR(20)  NOT NULL CONSTRAINT df_outreach_broadcasts_priority DEFAULT N'routine',
    audience_filter_json  NVARCHAR(MAX) NULL,
    status                NVARCHAR(20)  NOT NULL CONSTRAINT df_outreach_broadcasts_status DEFAULT N'draft',
    scheduled_for         DATETIME2(3)  NULL,
    sent_at               DATETIME2(3)  NULL,
    created_by_user_id    BIGINT        NULL,
    created_at            DATETIME2(3)  NOT NULL CONSTRAINT df_outreach_broadcasts_created_at DEFAULT SYSUTCDATETIME(),
    updated_at            DATETIME2(3)  NOT NULL CONSTRAINT df_outreach_broadcasts_updated_at DEFAULT SYSUTCDATETIME(),
    CONSTRAINT pk_outreach_broadcasts PRIMARY KEY (id),
    CONSTRAINT fk_outreach_broadcasts_school FOREIGN KEY (school_id)
        REFERENCES dbo.schools (id) ON DELETE NO ACTION,
    CONSTRAINT fk_outreach_broadcasts_created_by FOREIGN KEY (created_by_user_id)
        REFERENCES dbo.users (id) ON DELETE NO ACTION,
    CONSTRAINT ck_outreach_broadcasts_channels_json CHECK (ISJSON(channels_json) = 1),
    CONSTRAINT ck_outreach_broadcasts_priority CHECK (priority IN (N'routine', N'attendance', N'emergency')),
    CONSTRAINT ck_outreach_broadcasts_audience_json
        CHECK (audience_filter_json IS NULL OR ISJSON(audience_filter_json) = 1),
    CONSTRAINT ck_outreach_broadcasts_status
        CHECK (status IN (N'draft', N'scheduled', N'sending', N'completed', N'cancelled'))
);

CREATE INDEX ix_outreach_broadcasts_status ON dbo.outreach_broadcasts (status, scheduled_for);
CREATE INDEX ix_outreach_broadcasts_school ON dbo.outreach_broadcasts (school_id, created_at);

CREATE TABLE dbo.outreach_deliveries (
    id                         BIGINT IDENTITY(1,1) NOT NULL,
    broadcast_id               BIGINT        NOT NULL,
    student_id                 BIGINT        NULL,
    guardian_id                BIGINT        NULL,
    channel                    NVARCHAR(20)  NOT NULL,
    destination_e164_or_email  NVARCHAR(320) COLLATE Latin1_General_100_CI_AS NOT NULL,
    status                     NVARCHAR(30)  NOT NULL CONSTRAINT df_outreach_deliveries_status DEFAULT N'queued',
    provider_message_id        NVARCHAR(128) COLLATE Latin1_General_100_CS_AS NULL,
    attempt_count              INT           NOT NULL CONSTRAINT df_outreach_deliveries_attempts DEFAULT 0,
    error_code                 NVARCHAR(64)  NULL,
    sent_at                    DATETIME2(3)  NULL,
    updated_at                 DATETIME2(3)  NOT NULL CONSTRAINT df_outreach_deliveries_updated_at DEFAULT SYSUTCDATETIME(),
    CONSTRAINT pk_outreach_deliveries PRIMARY KEY (id),
    CONSTRAINT fk_outreach_deliveries_broadcast FOREIGN KEY (broadcast_id)
        REFERENCES dbo.outreach_broadcasts (id) ON DELETE NO ACTION,
    CONSTRAINT fk_outreach_deliveries_student FOREIGN KEY (student_id)
        REFERENCES dbo.students (id) ON DELETE NO ACTION,
    CONSTRAINT fk_outreach_deliveries_guardian FOREIGN KEY (guardian_id)
        REFERENCES dbo.guardians (id) ON DELETE NO ACTION,
    CONSTRAINT ck_outreach_deliveries_channel CHECK (channel IN (N'sms', N'voice', N'email')),
    CONSTRAINT ck_outreach_deliveries_status CHECK (status IN (
        N'queued', N'sent', N'delivered', N'answered', N'voicemail',
        N'suppressed_opt_out', N'suppressed_quiet_hours', N'failed')),
    CONSTRAINT ck_outreach_deliveries_attempts CHECK (attempt_count >= 0)
);

CREATE INDEX ix_outreach_deliveries_broadcast ON dbo.outreach_deliveries (broadcast_id, status);
CREATE INDEX ix_outreach_deliveries_student
    ON dbo.outreach_deliveries (student_id, channel) WHERE student_id IS NOT NULL;
CREATE INDEX ix_outreach_deliveries_provider
    ON dbo.outreach_deliveries (provider_message_id) WHERE provider_message_id IS NOT NULL;

-- Carrier-compliant SMS opt-out registry: STOP suppresses ALL future SMS including emergency SMS.
CREATE TABLE dbo.sms_opt_outs (
    id            BIGINT IDENTITY(1,1) NOT NULL,
    phone_e164    NVARCHAR(30) COLLATE Latin1_General_100_CI_AS NOT NULL,
    opted_out     BIT          NOT NULL CONSTRAINT df_sms_opt_outs_opted_out DEFAULT 1,
    source        NVARCHAR(30) NOT NULL,
    last_keyword  NVARCHAR(30) NULL,
    updated_at    DATETIME2(3) NOT NULL CONSTRAINT df_sms_opt_outs_updated_at DEFAULT SYSUTCDATETIME(),
    CONSTRAINT pk_sms_opt_outs PRIMARY KEY (id),
    CONSTRAINT uq_sms_opt_outs_phone UNIQUE (phone_e164),
    CONSTRAINT ck_sms_opt_outs_source CHECK (source IN (N'inbound_stop', N'inbound_start', N'staff_override'))
);

CREATE TABLE dbo.attendance_callout_rules (
    id                  BIGINT IDENTITY(1,1) NOT NULL,
    school_id           BIGINT        NULL,
    name                NVARCHAR(120) COLLATE Latin1_General_100_CI_AI_SC NOT NULL,
    trigger_time_local  TIME(0)       NOT NULL,
    target_codes_json   NVARCHAR(MAX) NOT NULL CONSTRAINT df_attendance_callout_rules_codes DEFAULT N'[]',
    channels_json       NVARCHAR(MAX) NOT NULL CONSTRAINT df_attendance_callout_rules_channels DEFAULT N'[]',
    active              BIT           NOT NULL CONSTRAINT df_attendance_callout_rules_active DEFAULT 1,
    updated_by_user_id  BIGINT        NULL,
    updated_at          DATETIME2(3)  NOT NULL CONSTRAINT df_attendance_callout_rules_updated_at DEFAULT SYSUTCDATETIME(),
    CONSTRAINT pk_attendance_callout_rules PRIMARY KEY (id),
    CONSTRAINT fk_attendance_callout_rules_school FOREIGN KEY (school_id)
        REFERENCES dbo.schools (id) ON DELETE NO ACTION,
    CONSTRAINT fk_attendance_callout_rules_updated_by FOREIGN KEY (updated_by_user_id)
        REFERENCES dbo.users (id) ON DELETE NO ACTION,
    CONSTRAINT ck_attendance_callout_rules_codes_json CHECK (ISJSON(target_codes_json) = 1),
    CONSTRAINT ck_attendance_callout_rules_channels_json CHECK (ISJSON(channels_json) = 1)
);

CREATE INDEX ix_attendance_callout_rules_school ON dbo.attendance_callout_rules (school_id, active);
GO

-- ---- Special Education (IEP and 504) -----------------------------------------------------------------------

CREATE TABLE dbo.support_plans (
    id                       BIGINT IDENTITY(1,1) NOT NULL,
    student_id               BIGINT        NOT NULL,
    school_id                BIGINT        NOT NULL,
    plan_type                NVARCHAR(20)  NOT NULL,
    status                   NVARCHAR(20)  NOT NULL CONSTRAINT df_support_plans_status DEFAULT N'draft',
    effective_on             DATE          NULL,
    annual_review_due_on     DATE          NULL,
    reeval_due_on            DATE          NULL,
    case_manager_user_id     BIGINT        NULL,
    primary_disability_code  NVARCHAR(20)  COLLATE Latin1_General_100_CI_AS NULL,
    lre_code                 NVARCHAR(20)  COLLATE Latin1_General_100_CI_AS NULL,
    summary_json             NVARCHAR(MAX) NULL,
    created_by_user_id       BIGINT        NULL,
    created_at               DATETIME2(3)  NOT NULL CONSTRAINT df_support_plans_created_at DEFAULT SYSUTCDATETIME(),
    updated_at               DATETIME2(3)  NOT NULL CONSTRAINT df_support_plans_updated_at DEFAULT SYSUTCDATETIME(),
    CONSTRAINT pk_support_plans PRIMARY KEY (id),
    CONSTRAINT fk_support_plans_student FOREIGN KEY (student_id)
        REFERENCES dbo.students (id) ON DELETE NO ACTION,
    CONSTRAINT fk_support_plans_school FOREIGN KEY (school_id)
        REFERENCES dbo.schools (id) ON DELETE NO ACTION,
    CONSTRAINT fk_support_plans_case_manager FOREIGN KEY (case_manager_user_id)
        REFERENCES dbo.users (id) ON DELETE NO ACTION,
    CONSTRAINT fk_support_plans_created_by FOREIGN KEY (created_by_user_id)
        REFERENCES dbo.users (id) ON DELETE NO ACTION,
    CONSTRAINT ck_support_plans_type CHECK (plan_type IN (N'iep', N'plan_504')),
    CONSTRAINT ck_support_plans_status
        CHECK (status IN (N'draft', N'active', N'expired', N'exited', N'transferred_in')),
    CONSTRAINT ck_support_plans_summary_json CHECK (summary_json IS NULL OR ISJSON(summary_json) = 1)
);

CREATE INDEX ix_support_plans_student
    ON dbo.support_plans (student_id, status) INCLUDE (plan_type, school_id, case_manager_user_id);
CREATE INDEX ix_support_plans_case_manager
    ON dbo.support_plans (case_manager_user_id, status) WHERE case_manager_user_id IS NOT NULL;
CREATE INDEX ix_support_plans_school_status
    ON dbo.support_plans (school_id, status, annual_review_due_on);

CREATE TABLE dbo.plan_accommodations (
    id                       BIGINT IDENTITY(1,1) NOT NULL,
    support_plan_id          BIGINT         NOT NULL,
    category                 NVARCHAR(30)   NOT NULL,
    description              NVARCHAR(1000) NOT NULL,
    applies_to_host_schools  BIT            NOT NULL CONSTRAINT df_plan_accommodations_host DEFAULT 1,
    active                   BIT            NOT NULL CONSTRAINT df_plan_accommodations_active DEFAULT 1,
    sort_order               INT            NOT NULL CONSTRAINT df_plan_accommodations_sort_order DEFAULT 0,
    created_at               DATETIME2(3)   NOT NULL CONSTRAINT df_plan_accommodations_created_at DEFAULT SYSUTCDATETIME(),
    updated_at               DATETIME2(3)   NOT NULL CONSTRAINT df_plan_accommodations_updated_at DEFAULT SYSUTCDATETIME(),
    CONSTRAINT pk_plan_accommodations PRIMARY KEY (id),
    CONSTRAINT fk_plan_accommodations_plan FOREIGN KEY (support_plan_id)
        REFERENCES dbo.support_plans (id) ON DELETE NO ACTION,
    CONSTRAINT ck_plan_accommodations_category
        CHECK (category IN (N'instructional', N'testing', N'behavioral', N'assistive_tech', N'environmental'))
);

CREATE INDEX ix_plan_accommodations_plan
    ON dbo.plan_accommodations (support_plan_id, active, sort_order)
    INCLUDE (category, applies_to_host_schools);

CREATE TABLE dbo.plan_goals (
    id               BIGINT IDENTITY(1,1) NOT NULL,
    support_plan_id  BIGINT         NOT NULL,
    domain           NVARCHAR(80)   NOT NULL,
    goal_text        NVARCHAR(2000) NOT NULL,
    baseline         NVARCHAR(1000) NULL,
    target_criteria  NVARCHAR(1000) NULL,
    progress_status  NVARCHAR(40)   NULL,
    target_date      DATE           NULL,
    active           BIT            NOT NULL CONSTRAINT df_plan_goals_active DEFAULT 1,
    created_at       DATETIME2(3)   NOT NULL CONSTRAINT df_plan_goals_created_at DEFAULT SYSUTCDATETIME(),
    updated_at       DATETIME2(3)   NOT NULL CONSTRAINT df_plan_goals_updated_at DEFAULT SYSUTCDATETIME(),
    CONSTRAINT pk_plan_goals PRIMARY KEY (id),
    CONSTRAINT fk_plan_goals_plan FOREIGN KEY (support_plan_id)
        REFERENCES dbo.support_plans (id) ON DELETE NO ACTION
);

CREATE INDEX ix_plan_goals_plan ON dbo.plan_goals (support_plan_id, active);

CREATE TABLE dbo.plan_service_minutes (
    id                  BIGINT IDENTITY(1,1) NOT NULL,
    support_plan_id     BIGINT        NOT NULL,
    service_type        NVARCHAR(100) NOT NULL,
    provider_role       NVARCHAR(100) NULL,
    minutes_per_period  DECIMAL(6,2)  NOT NULL,
    frequency_unit      NVARCHAR(20)  NOT NULL,
    setting             NVARCHAR(100) NULL,
    active              BIT           NOT NULL CONSTRAINT df_plan_service_minutes_active DEFAULT 1,
    created_at          DATETIME2(3)  NOT NULL CONSTRAINT df_plan_service_minutes_created_at DEFAULT SYSUTCDATETIME(),
    updated_at          DATETIME2(3)  NOT NULL CONSTRAINT df_plan_service_minutes_updated_at DEFAULT SYSUTCDATETIME(),
    CONSTRAINT pk_plan_service_minutes PRIMARY KEY (id),
    CONSTRAINT fk_plan_service_minutes_plan FOREIGN KEY (support_plan_id)
        REFERENCES dbo.support_plans (id) ON DELETE NO ACTION,
    CONSTRAINT ck_plan_service_minutes_amount CHECK (minutes_per_period >= 0.00),
    CONSTRAINT ck_plan_service_minutes_frequency
        CHECK (frequency_unit IN (N'week', N'month', N'grading_period'))
);

CREATE INDEX ix_plan_service_minutes_plan ON dbo.plan_service_minutes (support_plan_id, active);

CREATE TABLE dbo.plan_team_members (
    id               BIGINT IDENTITY(1,1) NOT NULL,
    support_plan_id  BIGINT        NOT NULL,
    user_id          BIGINT        NULL,
    external_name    NVARCHAR(200) NULL,
    role_label       NVARCHAR(100) NOT NULL,
    attended_on      DATE          NULL,
    created_at       DATETIME2(3)  NOT NULL CONSTRAINT df_plan_team_members_created_at DEFAULT SYSUTCDATETIME(),
    CONSTRAINT pk_plan_team_members PRIMARY KEY (id),
    CONSTRAINT fk_plan_team_members_plan FOREIGN KEY (support_plan_id)
        REFERENCES dbo.support_plans (id) ON DELETE NO ACTION,
    CONSTRAINT fk_plan_team_members_user FOREIGN KEY (user_id)
        REFERENCES dbo.users (id) ON DELETE NO ACTION,
    CONSTRAINT ck_plan_team_members_person CHECK (user_id IS NOT NULL OR external_name IS NOT NULL)
);

CREATE INDEX ix_plan_team_members_plan ON dbo.plan_team_members (support_plan_id);

-- Restricted clinical/evaluation notes: ONLY application-layer AES-256-GCM ciphertext is stored at rest.
CREATE TABLE dbo.plan_clinical_notes (
    id               BIGINT IDENTITY(1,1) NOT NULL,
    support_plan_id  BIGINT        NOT NULL,
    student_id       BIGINT        NOT NULL,
    note_type        NVARCHAR(30)  NOT NULL,
    title            NVARCHAR(200) NOT NULL,
    body_ciphertext  NVARCHAR(MAX) NOT NULL,
    kek_version      NVARCHAR(64)  COLLATE Latin1_General_100_CS_AS NOT NULL,
    author_user_id   BIGINT        NULL,
    created_at       DATETIME2(3)  NOT NULL CONSTRAINT df_plan_clinical_notes_created_at DEFAULT SYSUTCDATETIME(),
    updated_at       DATETIME2(3)  NOT NULL CONSTRAINT df_plan_clinical_notes_updated_at DEFAULT SYSUTCDATETIME(),
    CONSTRAINT pk_plan_clinical_notes PRIMARY KEY (id),
    CONSTRAINT fk_plan_clinical_notes_plan FOREIGN KEY (support_plan_id)
        REFERENCES dbo.support_plans (id) ON DELETE NO ACTION,
    CONSTRAINT fk_plan_clinical_notes_student FOREIGN KEY (student_id)
        REFERENCES dbo.students (id) ON DELETE NO ACTION,
    CONSTRAINT fk_plan_clinical_notes_author FOREIGN KEY (author_user_id)
        REFERENCES dbo.users (id) ON DELETE NO ACTION,
    CONSTRAINT ck_plan_clinical_notes_type
        CHECK (note_type IN (N'psych_eval', N'clinical', N'meeting_notes', N'behavior_plan'))
);

CREATE INDEX ix_plan_clinical_notes_plan ON dbo.plan_clinical_notes (support_plan_id, created_at);
CREATE INDEX ix_plan_clinical_notes_student ON dbo.plan_clinical_notes (student_id, created_at);

-- Explicit per-plan access grants (accommodations_only, full_plan, or clinical_notes).
CREATE TABLE dbo.plan_access_grants (
    id                  BIGINT IDENTITY(1,1) NOT NULL,
    support_plan_id     BIGINT       NOT NULL,
    user_id             BIGINT       NOT NULL,
    grant_level         NVARCHAR(30) NOT NULL,
    granted_by_user_id  BIGINT       NULL,
    granted_at          DATETIME2(3) NOT NULL CONSTRAINT df_plan_access_grants_granted_at DEFAULT SYSUTCDATETIME(),
    revoked_at          DATETIME2(3) NULL,
    CONSTRAINT pk_plan_access_grants PRIMARY KEY (id),
    CONSTRAINT fk_plan_access_grants_plan FOREIGN KEY (support_plan_id)
        REFERENCES dbo.support_plans (id) ON DELETE NO ACTION,
    CONSTRAINT fk_plan_access_grants_user FOREIGN KEY (user_id)
        REFERENCES dbo.users (id) ON DELETE NO ACTION,
    CONSTRAINT fk_plan_access_grants_granted_by FOREIGN KEY (granted_by_user_id)
        REFERENCES dbo.users (id) ON DELETE NO ACTION,
    CONSTRAINT ck_plan_access_grants_level
        CHECK (grant_level IN (N'accommodations_only', N'full_plan', N'clinical_notes'))
);

CREATE UNIQUE INDEX ux_plan_access_grants_active
    ON dbo.plan_access_grants (support_plan_id, user_id) WHERE revoked_at IS NULL;
CREATE INDEX ix_plan_access_grants_user
    ON dbo.plan_access_grants (user_id, grant_level) WHERE revoked_at IS NULL;
GO

-- ---- Set-based record_changes audit triggers ---------------------------------------------------------------

CREATE TRIGGER dbo.trg_outreach_broadcasts_record_changes
ON dbo.outreach_broadcasts
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;

    INSERT INTO dbo.record_changes
        (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'outreach_broadcasts',
        COALESCE(i.id, d.id),
        CASE WHEN d.id IS NULL THEN 'INSERT' WHEN i.id IS NULL THEN 'DELETE' ELSE 'UPDATE' END,
        c.column_name,
        c.old_value,
        c.new_value,
        TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_actor_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
    FROM inserted AS i
    FULL OUTER JOIN deleted AS d ON d.id = i.id
    CROSS APPLY (VALUES
        (N'school_id', CAST(d.school_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.school_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'title', CAST(d.title AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.title AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'channels_json', CAST(d.channels_json AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.channels_json AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'priority', CAST(d.priority AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.priority AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'status', CAST(d.status AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.status AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'scheduled_for', CAST(d.scheduled_for AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.scheduled_for AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'sent_at', CAST(d.sent_at AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.sent_at AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2)
    ) AS c (column_name, old_value, new_value)
    WHERE (c.old_value IS NULL AND c.new_value IS NOT NULL)
       OR (c.old_value IS NOT NULL AND c.new_value IS NULL)
       OR c.old_value <> c.new_value
       OR DATALENGTH(c.old_value) <> DATALENGTH(c.new_value);
END;
GO

CREATE TRIGGER dbo.trg_sms_opt_outs_record_changes
ON dbo.sms_opt_outs
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;

    INSERT INTO dbo.record_changes
        (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'sms_opt_outs',
        COALESCE(i.id, d.id),
        CASE WHEN d.id IS NULL THEN 'INSERT' WHEN i.id IS NULL THEN 'DELETE' ELSE 'UPDATE' END,
        c.column_name,
        c.old_value,
        c.new_value,
        TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_actor_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
    FROM inserted AS i
    FULL OUTER JOIN deleted AS d ON d.id = i.id
    CROSS APPLY (VALUES
        (N'phone_e164', CAST(d.phone_e164 AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.phone_e164 AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'opted_out', CAST(d.opted_out AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.opted_out AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'source', CAST(d.source AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.source AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'last_keyword', CAST(d.last_keyword AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.last_keyword AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2)
    ) AS c (column_name, old_value, new_value)
    WHERE (c.old_value IS NULL AND c.new_value IS NOT NULL)
       OR (c.old_value IS NOT NULL AND c.new_value IS NULL)
       OR c.old_value <> c.new_value
       OR DATALENGTH(c.old_value) <> DATALENGTH(c.new_value);
END;
GO

CREATE TRIGGER dbo.trg_support_plans_record_changes
ON dbo.support_plans
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;

    INSERT INTO dbo.record_changes
        (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'support_plans',
        COALESCE(i.id, d.id),
        CASE WHEN d.id IS NULL THEN 'INSERT' WHEN i.id IS NULL THEN 'DELETE' ELSE 'UPDATE' END,
        c.column_name,
        c.old_value,
        c.new_value,
        TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_actor_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
    FROM inserted AS i
    FULL OUTER JOIN deleted AS d ON d.id = i.id
    CROSS APPLY (VALUES
        (N'student_id', CAST(d.student_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.student_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'school_id', CAST(d.school_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.school_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'plan_type', CAST(d.plan_type AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.plan_type AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'status', CAST(d.status AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.status AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'effective_on', CAST(d.effective_on AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.effective_on AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'annual_review_due_on', CAST(d.annual_review_due_on AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.annual_review_due_on AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'reeval_due_on', CAST(d.reeval_due_on AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.reeval_due_on AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'case_manager_user_id', CAST(d.case_manager_user_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.case_manager_user_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'primary_disability_code', CAST(d.primary_disability_code AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.primary_disability_code AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'lre_code', CAST(d.lre_code AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.lre_code AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2)
    ) AS c (column_name, old_value, new_value)
    WHERE (c.old_value IS NULL AND c.new_value IS NOT NULL)
       OR (c.old_value IS NOT NULL AND c.new_value IS NULL)
       OR c.old_value <> c.new_value
       OR DATALENGTH(c.old_value) <> DATALENGTH(c.new_value);
END;
GO

CREATE TRIGGER dbo.trg_plan_accommodations_record_changes
ON dbo.plan_accommodations
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;

    INSERT INTO dbo.record_changes
        (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'plan_accommodations',
        COALESCE(i.id, d.id),
        CASE WHEN d.id IS NULL THEN 'INSERT' WHEN i.id IS NULL THEN 'DELETE' ELSE 'UPDATE' END,
        c.column_name,
        c.old_value,
        c.new_value,
        TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_actor_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
    FROM inserted AS i
    FULL OUTER JOIN deleted AS d ON d.id = i.id
    CROSS APPLY (VALUES
        (N'support_plan_id', CAST(d.support_plan_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.support_plan_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'category', CAST(d.category AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.category AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'description', CAST(d.description AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.description AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'applies_to_host_schools', CAST(d.applies_to_host_schools AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.applies_to_host_schools AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'active', CAST(d.active AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.active AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'sort_order', CAST(d.sort_order AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.sort_order AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2)
    ) AS c (column_name, old_value, new_value)
    WHERE (c.old_value IS NULL AND c.new_value IS NOT NULL)
       OR (c.old_value IS NOT NULL AND c.new_value IS NULL)
       OR c.old_value <> c.new_value
       OR DATALENGTH(c.old_value) <> DATALENGTH(c.new_value);
END;
GO

CREATE TRIGGER dbo.trg_plan_goals_record_changes
ON dbo.plan_goals
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;

    INSERT INTO dbo.record_changes
        (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'plan_goals',
        COALESCE(i.id, d.id),
        CASE WHEN d.id IS NULL THEN 'INSERT' WHEN i.id IS NULL THEN 'DELETE' ELSE 'UPDATE' END,
        c.column_name,
        c.old_value,
        c.new_value,
        TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_actor_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
    FROM inserted AS i
    FULL OUTER JOIN deleted AS d ON d.id = i.id
    CROSS APPLY (VALUES
        (N'support_plan_id', CAST(d.support_plan_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.support_plan_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'domain', CAST(d.domain AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.domain AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'goal_text', CAST(d.goal_text AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.goal_text AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'baseline', CAST(d.baseline AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.baseline AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'target_criteria', CAST(d.target_criteria AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.target_criteria AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'progress_status', CAST(d.progress_status AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.progress_status AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'target_date', CAST(d.target_date AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.target_date AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'active', CAST(d.active AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.active AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2)
    ) AS c (column_name, old_value, new_value)
    WHERE (c.old_value IS NULL AND c.new_value IS NOT NULL)
       OR (c.old_value IS NOT NULL AND c.new_value IS NULL)
       OR c.old_value <> c.new_value
       OR DATALENGTH(c.old_value) <> DATALENGTH(c.new_value);
END;
GO

CREATE TRIGGER dbo.trg_plan_service_minutes_record_changes
ON dbo.plan_service_minutes
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;

    INSERT INTO dbo.record_changes
        (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'plan_service_minutes',
        COALESCE(i.id, d.id),
        CASE WHEN d.id IS NULL THEN 'INSERT' WHEN i.id IS NULL THEN 'DELETE' ELSE 'UPDATE' END,
        c.column_name,
        c.old_value,
        c.new_value,
        TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_actor_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
    FROM inserted AS i
    FULL OUTER JOIN deleted AS d ON d.id = i.id
    CROSS APPLY (VALUES
        (N'support_plan_id', CAST(d.support_plan_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.support_plan_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'service_type', CAST(d.service_type AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.service_type AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'provider_role', CAST(d.provider_role AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.provider_role AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'minutes_per_period', CAST(d.minutes_per_period AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.minutes_per_period AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'frequency_unit', CAST(d.frequency_unit AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.frequency_unit AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'setting', CAST(d.setting AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.setting AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'active', CAST(d.active AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.active AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2)
    ) AS c (column_name, old_value, new_value)
    WHERE (c.old_value IS NULL AND c.new_value IS NOT NULL)
       OR (c.old_value IS NOT NULL AND c.new_value IS NULL)
       OR c.old_value <> c.new_value
       OR DATALENGTH(c.old_value) <> DATALENGTH(c.new_value);
END;
GO

-- Clinical notes audit trigger records metadata and SHA-256 digest of body_ciphertext — never copying raw note bodies.
CREATE TRIGGER dbo.trg_plan_clinical_notes_record_changes
ON dbo.plan_clinical_notes
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;

    INSERT INTO dbo.record_changes
        (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'plan_clinical_notes',
        COALESCE(i.id, d.id),
        CASE WHEN d.id IS NULL THEN 'INSERT' WHEN i.id IS NULL THEN 'DELETE' ELSE 'UPDATE' END,
        c.column_name,
        c.old_value,
        c.new_value,
        TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_actor_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
    FROM inserted AS i
    FULL OUTER JOIN deleted AS d ON d.id = i.id
    CROSS APPLY (VALUES
        (N'support_plan_id', CAST(d.support_plan_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.support_plan_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'student_id', CAST(d.student_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.student_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'note_type', CAST(d.note_type AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.note_type AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'title', CAST(d.title AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.title AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'body_ciphertext_sha256',
            CAST(CASE WHEN d.body_ciphertext IS NOT NULL THEN CONVERT(NVARCHAR(64), HASHBYTES('SHA2_256', d.body_ciphertext), 2) END AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(CASE WHEN i.body_ciphertext IS NOT NULL THEN CONVERT(NVARCHAR(64), HASHBYTES('SHA2_256', i.body_ciphertext), 2) END AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'kek_version', CAST(d.kek_version AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.kek_version AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'author_user_id', CAST(d.author_user_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.author_user_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2)
    ) AS c (column_name, old_value, new_value)
    WHERE (c.old_value IS NULL AND c.new_value IS NOT NULL)
       OR (c.old_value IS NOT NULL AND c.new_value IS NULL)
       OR c.old_value <> c.new_value
       OR DATALENGTH(c.old_value) <> DATALENGTH(c.new_value);
END;
GO

CREATE TRIGGER dbo.trg_plan_access_grants_record_changes
ON dbo.plan_access_grants
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;

    INSERT INTO dbo.record_changes
        (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'plan_access_grants',
        COALESCE(i.id, d.id),
        CASE WHEN d.id IS NULL THEN 'INSERT' WHEN i.id IS NULL THEN 'DELETE' ELSE 'UPDATE' END,
        c.column_name,
        c.old_value,
        c.new_value,
        TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_actor_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
    FROM inserted AS i
    FULL OUTER JOIN deleted AS d ON d.id = i.id
    CROSS APPLY (VALUES
        (N'support_plan_id', CAST(d.support_plan_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.support_plan_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'user_id', CAST(d.user_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.user_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'grant_level', CAST(d.grant_level AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.grant_level AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'granted_by_user_id', CAST(d.granted_by_user_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.granted_by_user_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'revoked_at', CAST(d.revoked_at AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.revoked_at AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2)
    ) AS c (column_name, old_value, new_value)
    WHERE (c.old_value IS NULL AND c.new_value IS NOT NULL)
       OR (c.old_value IS NOT NULL AND c.new_value IS NULL)
       OR c.old_value <> c.new_value
       OR DATALENGTH(c.old_value) <> DATALENGTH(c.new_value);
END;
GO
