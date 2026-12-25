-- District database: Streamlined Behavior Quick-Chips & Conditional Custom Forms (V099).
--
-- Supports the tap-first 20-second teacher behavior referral flow:
--   * dbo.discipline_behavior_chips: per-school or district-wide plain-English Minor/Major/Safety-Critical
--     quick-chips mapped silently behind the scenes to canonical Michigan MSDS behavior codes.
--   * dbo.discipline_form_triggers: links reusable Visual Form Designer templates (V090) conditionally
--     to specific behavior codes (e.g. bullying_harassment -> Bullying Investigation), locations
--     (e.g. bus -> Bus Conduct Slip), severities, or manual admin attachment.
--   * dbo.discipline_incident_forms: stores completed or attached custom Visual Form Designer responses
--     directly on a discipline incident.
--
-- Strict SQL Server invariants:
--   * BIGINT IDENTITY(1,1), DATETIME2(3) UTC (SYSUTCDATETIME()), ON DELETE NO ACTION on every FK,
--     ISJSON(...) = 1 on every JSON column, set-based dbo.record_changes triggers, explicit sis_query DENYs.

-- ---- A. dbo.discipline_behavior_chips ------------------------------------------------------------------

IF OBJECT_ID(N'dbo.discipline_behavior_chips', N'U') IS NULL
BEGIN
    CREATE TABLE dbo.discipline_behavior_chips (
        id                 BIGINT IDENTITY(1,1) NOT NULL,
        school_id          BIGINT               NULL,
        severity_tier      NVARCHAR(24)         COLLATE Latin1_General_100_CI_AS NOT NULL,
        label              NVARCHAR(80)         NOT NULL,
        msds_behavior_code NVARCHAR(40)         COLLATE Latin1_General_100_CI_AS NOT NULL,
        sort_order         INT                  NOT NULL CONSTRAINT df_dbc_sort_order DEFAULT 100,
        active             BIT                  NOT NULL CONSTRAINT df_dbc_active DEFAULT 1,
        created_by_user_id BIGINT               NULL,
        created_at         DATETIME2(3)         NOT NULL CONSTRAINT df_dbc_created_at DEFAULT SYSUTCDATETIME(),
        updated_at         DATETIME2(3)         NOT NULL CONSTRAINT df_dbc_updated_at DEFAULT SYSUTCDATETIME(),
        CONSTRAINT pk_discipline_behavior_chips PRIMARY KEY (id),
        CONSTRAINT fk_dbc_school FOREIGN KEY (school_id)
            REFERENCES dbo.schools (id) ON DELETE NO ACTION,
        CONSTRAINT fk_dbc_created_by FOREIGN KEY (created_by_user_id)
            REFERENCES dbo.users (id) ON DELETE NO ACTION,
        CONSTRAINT ck_dbc_severity_tier CHECK (severity_tier IN (N'minor', N'major', N'safety_critical')),
        CONSTRAINT ck_dbc_label_nonblank CHECK (LEN(LTRIM(RTRIM(label))) > 0),
        CONSTRAINT ck_dbc_behavior_code_nonblank CHECK (LEN(LTRIM(RTRIM(msds_behavior_code))) > 0)
    );
END;
GO

IF NOT EXISTS (
    SELECT 1 FROM sys.indexes
    WHERE name = N'ix_discipline_behavior_chips_school_tier'
      AND object_id = OBJECT_ID(N'dbo.discipline_behavior_chips')
)
BEGIN
    CREATE INDEX ix_discipline_behavior_chips_school_tier
        ON dbo.discipline_behavior_chips (school_id, active, severity_tier, sort_order, id);
END;
GO

-- ---- B. dbo.discipline_form_triggers -------------------------------------------------------------------

IF OBJECT_ID(N'dbo.discipline_form_triggers', N'U') IS NULL
BEGIN
    CREATE TABLE dbo.discipline_form_triggers (
        id                 BIGINT IDENTITY(1,1) NOT NULL,
        school_id          BIGINT               NULL,
        template_id        BIGINT               NOT NULL,
        trigger_kind       NVARCHAR(24)         COLLATE Latin1_General_100_CI_AS NOT NULL,
        trigger_value      NVARCHAR(64)         COLLATE Latin1_General_100_CI_AS NULL,
        required_on_intake BIT                  NOT NULL CONSTRAINT df_dft_req_intake DEFAULT 0,
        sort_order         INT                  NOT NULL CONSTRAINT df_dft_trig_sort DEFAULT 100,
        active             BIT                  NOT NULL CONSTRAINT df_dft_trig_active DEFAULT 1,
        created_by_user_id BIGINT               NULL,
        created_at         DATETIME2(3)         NOT NULL CONSTRAINT df_dft_trig_created DEFAULT SYSUTCDATETIME(),
        updated_at         DATETIME2(3)         NOT NULL CONSTRAINT df_dft_trig_updated DEFAULT SYSUTCDATETIME(),
        CONSTRAINT pk_discipline_form_triggers PRIMARY KEY (id),
        CONSTRAINT fk_dtrig_school FOREIGN KEY (school_id)
            REFERENCES dbo.schools (id) ON DELETE NO ACTION,
        CONSTRAINT fk_dtrig_template FOREIGN KEY (template_id)
            REFERENCES dbo.digital_form_templates (id) ON DELETE NO ACTION,
        CONSTRAINT fk_dtrig_created_by FOREIGN KEY (created_by_user_id)
            REFERENCES dbo.users (id) ON DELETE NO ACTION,
        CONSTRAINT ck_dtrig_kind CHECK (trigger_kind IN (N'behavior', N'location', N'severity', N'manual_only'))
    );
END;
GO

IF NOT EXISTS (
    SELECT 1 FROM sys.indexes
    WHERE name = N'ix_discipline_form_triggers_school_active'
      AND object_id = OBJECT_ID(N'dbo.discipline_form_triggers')
)
BEGIN
    CREATE INDEX ix_discipline_form_triggers_school_active
        ON dbo.discipline_form_triggers (school_id, active, trigger_kind, sort_order, id);
END;
GO

-- ---- C. dbo.discipline_incident_forms ------------------------------------------------------------------

IF OBJECT_ID(N'dbo.discipline_incident_forms', N'U') IS NULL
BEGIN
    CREATE TABLE dbo.discipline_incident_forms (
        id                   BIGINT IDENTITY(1,1) NOT NULL,
        incident_id          BIGINT               NOT NULL,
        template_id          BIGINT               NOT NULL,
        template_version     INT                  NOT NULL,
        trigger_source       NVARCHAR(24)         COLLATE Latin1_General_100_CI_AS NOT NULL
                             CONSTRAINT df_dif_trigger_source DEFAULT N'auto_trigger',
        status               NVARCHAR(24)         COLLATE Latin1_General_100_CI_AS NOT NULL
                             CONSTRAINT df_dif_status DEFAULT N'completed',
        responses_json       NVARCHAR(MAX)        NOT NULL CONSTRAINT df_dif_responses DEFAULT N'{}',
        completed_by_user_id BIGINT               NULL,
        completed_at         DATETIME2(3)         NULL,
        created_at           DATETIME2(3)         NOT NULL CONSTRAINT df_dif_created_at DEFAULT SYSUTCDATETIME(),
        updated_at           DATETIME2(3)         NOT NULL CONSTRAINT df_dif_updated_at DEFAULT SYSUTCDATETIME(),
        CONSTRAINT pk_discipline_incident_forms PRIMARY KEY (id),
        CONSTRAINT fk_dif_incident FOREIGN KEY (incident_id)
            REFERENCES dbo.discipline_incidents (id) ON DELETE NO ACTION,
        CONSTRAINT fk_dif_template FOREIGN KEY (template_id)
            REFERENCES dbo.digital_form_templates (id) ON DELETE NO ACTION,
        CONSTRAINT fk_dif_completed_by FOREIGN KEY (completed_by_user_id)
            REFERENCES dbo.users (id) ON DELETE NO ACTION,
        CONSTRAINT ck_dif_template_version_positive CHECK (template_version >= 1),
        CONSTRAINT ck_dif_trigger_source CHECK (trigger_source IN (N'auto_trigger', N'admin_attached')),
        CONSTRAINT ck_dif_status CHECK (status IN (N'pending', N'completed')),
        CONSTRAINT ck_dif_responses_json CHECK (ISJSON(responses_json) = 1)
    );
END;
GO

IF NOT EXISTS (
    SELECT 1 FROM sys.indexes
    WHERE name = N'ix_discipline_incident_forms_incident'
      AND object_id = OBJECT_ID(N'dbo.discipline_incident_forms')
)
BEGIN
    CREATE INDEX ix_discipline_incident_forms_incident
        ON dbo.discipline_incident_forms (incident_id, id);
END;
GO

-- ---- D. Audit Triggers (dbo.record_changes) ------------------------------------------------------------

CREATE OR ALTER TRIGGER dbo.trg_discipline_behavior_chips_record_changes
ON dbo.discipline_behavior_chips
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;

    INSERT INTO dbo.record_changes
        (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'discipline_behavior_chips',
        CAST(COALESCE(i.id, d.id) AS BIGINT),
        CASE WHEN d.id IS NULL THEN 'INSERT' WHEN i.id IS NULL THEN 'DELETE' ELSE 'UPDATE' END,
        c.column_name,
        c.old_value,
        c.new_value,
        TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_actor_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
    FROM inserted AS i
    FULL OUTER JOIN deleted AS d ON d.id = i.id
    CROSS APPLY (VALUES
        (N'school_id',
            CAST(d.school_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.school_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'severity_tier',
            CAST(d.severity_tier AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.severity_tier AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'label',
            CAST(d.label AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.label AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'msds_behavior_code',
            CAST(d.msds_behavior_code AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.msds_behavior_code AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'active',
            CAST(d.active AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.active AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2)
    ) AS c (column_name, old_value, new_value)
    WHERE (c.old_value IS NULL AND c.new_value IS NOT NULL)
       OR (c.old_value IS NOT NULL AND c.new_value IS NULL)
       OR c.old_value <> c.new_value
       OR DATALENGTH(c.old_value) <> DATALENGTH(c.new_value);
END;
GO

CREATE OR ALTER TRIGGER dbo.trg_discipline_form_triggers_record_changes
ON dbo.discipline_form_triggers
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;

    INSERT INTO dbo.record_changes
        (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'discipline_form_triggers',
        CAST(COALESCE(i.id, d.id) AS BIGINT),
        CASE WHEN d.id IS NULL THEN 'INSERT' WHEN i.id IS NULL THEN 'DELETE' ELSE 'UPDATE' END,
        c.column_name,
        c.old_value,
        c.new_value,
        TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_actor_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
    FROM inserted AS i
    FULL OUTER JOIN deleted AS d ON d.id = i.id
    CROSS APPLY (VALUES
        (N'school_id',
            CAST(d.school_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.school_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'template_id',
            CAST(d.template_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.template_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'trigger_kind',
            CAST(d.trigger_kind AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.trigger_kind AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'trigger_value',
            CAST(d.trigger_value AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.trigger_value AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'active',
            CAST(d.active AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.active AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2)
    ) AS c (column_name, old_value, new_value)
    WHERE (c.old_value IS NULL AND c.new_value IS NOT NULL)
       OR (c.old_value IS NOT NULL AND c.new_value IS NULL)
       OR c.old_value <> c.new_value
       OR DATALENGTH(c.old_value) <> DATALENGTH(c.new_value);
END;
GO

CREATE OR ALTER TRIGGER dbo.trg_discipline_incident_forms_record_changes
ON dbo.discipline_incident_forms
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;

    INSERT INTO dbo.record_changes
        (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'discipline_incident_forms',
        CAST(COALESCE(i.id, d.id) AS BIGINT),
        CASE WHEN d.id IS NULL THEN 'INSERT' WHEN i.id IS NULL THEN 'DELETE' ELSE 'UPDATE' END,
        c.column_name,
        c.old_value,
        c.new_value,
        TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_actor_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
    FROM inserted AS i
    FULL OUTER JOIN deleted AS d ON d.id = i.id
    CROSS APPLY (VALUES
        (N'incident_id',
            CAST(d.incident_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.incident_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'template_id',
            CAST(d.template_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.template_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'status',
            CAST(d.status AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.status AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'completed_by_user_id',
            CAST(d.completed_by_user_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.completed_by_user_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2)
    ) AS c (column_name, old_value, new_value)
    WHERE (c.old_value IS NULL AND c.new_value IS NOT NULL)
       OR (c.old_value IS NOT NULL AND c.new_value IS NULL)
       OR c.old_value <> c.new_value
       OR DATALENGTH(c.old_value) <> DATALENGTH(c.new_value);
END;
GO

-- ---- E. Explicit sis_query DENY on New Base Tables -----------------------------------------------------

DENY SELECT, INSERT, UPDATE, DELETE ON dbo.discipline_behavior_chips TO sis_query;
DENY SELECT, INSERT, UPDATE, DELETE ON dbo.discipline_form_triggers TO sis_query;
DENY SELECT, INSERT, UPDATE, DELETE ON dbo.discipline_incident_forms TO sis_query;
GO
