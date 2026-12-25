-- District database: Custom Digital Forms attached to Open Enrollment & Pre-Enrollment Packets (V098).
--
-- Links reusable dbo.digital_form_templates (V090) — such as 1:1 Device Take-Home Program agreements,
-- Acceptable Use Policies, Media Releases, and Transportation Opt-Ins — directly into Online
-- Registration campaigns (/register/new, /portal/enroll) and Annual Data Confirmation (/portal/confirm),
-- stores family responses on dbo.pre_enrollment_packets prior to approval, and promotes opted-in signed
-- forms onto dbo.digital_form_submissions when the registrar approves and enrolls the student.
--
-- Strict SQL Server invariants:
--   * BIGINT IDENTITY(1,1), DATETIME2(3) UTC (SYSUTCDATETIME()), ON DELETE NO ACTION on every FK,
--     ISJSON(...) = 1 on every JSON column, set-based dbo.record_changes triggers, explicit sis_query DENYs.

-- ---- A. dbo.olr_campaign_forms -------------------------------------------------------------------------

IF OBJECT_ID(N'dbo.olr_campaign_forms', N'U') IS NULL
BEGIN
    CREATE TABLE dbo.olr_campaign_forms (
        id                           BIGINT IDENTITY(1,1) NOT NULL,
        campaign_id                  BIGINT               NOT NULL,
        template_id                  BIGINT               NOT NULL,
        requirement_mode             NVARCHAR(16)         COLLATE Latin1_General_100_CI_AS NOT NULL
                                     CONSTRAINT df_ocf_requirement_mode DEFAULT N'optional',
        grade_levels_json            NVARCHAR(MAX)        NOT NULL
                                     CONSTRAINT df_ocf_grade_levels DEFAULT N'[]',
        include_in_data_confirmation BIT                  NOT NULL
                                     CONSTRAINT df_ocf_include_confirm DEFAULT 0,
        sort_order                   INT                  NOT NULL
                                     CONSTRAINT df_ocf_sort_order DEFAULT 100,
        created_by_user_id           BIGINT               NULL,
        created_at                   DATETIME2(3)         NOT NULL CONSTRAINT df_ocf_created_at DEFAULT SYSUTCDATETIME(),
        updated_at                   DATETIME2(3)         NOT NULL CONSTRAINT df_ocf_updated_at DEFAULT SYSUTCDATETIME(),
        CONSTRAINT pk_olr_campaign_forms PRIMARY KEY (id),
        CONSTRAINT fk_ocf_campaign FOREIGN KEY (campaign_id)
            REFERENCES dbo.olr_public_campaigns (id) ON DELETE NO ACTION,
        CONSTRAINT fk_ocf_template FOREIGN KEY (template_id)
            REFERENCES dbo.digital_form_templates (id) ON DELETE NO ACTION,
        CONSTRAINT fk_ocf_created_by FOREIGN KEY (created_by_user_id)
            REFERENCES dbo.users (id) ON DELETE NO ACTION,
        CONSTRAINT ck_ocf_requirement_mode CHECK (requirement_mode IN (N'required', N'optional')),
        CONSTRAINT ck_ocf_grade_levels_json CHECK (ISJSON(grade_levels_json) = 1)
    );
END;
GO

IF NOT EXISTS (
    SELECT 1 FROM sys.indexes
    WHERE name = N'ux_olr_campaign_forms_campaign_template'
      AND object_id = OBJECT_ID(N'dbo.olr_campaign_forms')
)
BEGIN
    CREATE UNIQUE INDEX ux_olr_campaign_forms_campaign_template
        ON dbo.olr_campaign_forms (campaign_id, template_id);
END;
GO

IF NOT EXISTS (
    SELECT 1 FROM sys.indexes
    WHERE name = N'ix_olr_campaign_forms_campaign_sort'
      AND object_id = OBJECT_ID(N'dbo.olr_campaign_forms')
)
BEGIN
    CREATE INDEX ix_olr_campaign_forms_campaign_sort
        ON dbo.olr_campaign_forms (campaign_id, sort_order, id);
END;
GO

-- ---- B. dbo.pre_enrollment_form_responses --------------------------------------------------------------

IF OBJECT_ID(N'dbo.pre_enrollment_form_responses', N'U') IS NULL
BEGIN
    CREATE TABLE dbo.pre_enrollment_form_responses (
        id                     BIGINT IDENTITY(1,1) NOT NULL,
        packet_id              BIGINT               NOT NULL,
        template_id            BIGINT               NOT NULL,
        template_version       INT                  NOT NULL,
        opted_in               BIT                  NOT NULL CONSTRAINT df_pefr_opted_in DEFAULT 1,
        responses_json         NVARCHAR(MAX)        NOT NULL CONSTRAINT df_pefr_responses DEFAULT N'{}',
        signed_name            NVARCHAR(160)        NULL,
        signed_language        NVARCHAR(8)          COLLATE Latin1_General_100_CI_AS NOT NULL
                               CONSTRAINT df_pefr_signed_lang DEFAULT N'en',
        signed_at              DATETIME2(3)         NULL,
        promoted_submission_id BIGINT               NULL,
        created_at             DATETIME2(3)         NOT NULL CONSTRAINT df_pefr_created_at DEFAULT SYSUTCDATETIME(),
        updated_at             DATETIME2(3)         NOT NULL CONSTRAINT df_pefr_updated_at DEFAULT SYSUTCDATETIME(),
        CONSTRAINT pk_pre_enrollment_form_responses PRIMARY KEY (id),
        CONSTRAINT fk_pefr_packet FOREIGN KEY (packet_id)
            REFERENCES dbo.pre_enrollment_packets (id) ON DELETE NO ACTION,
        CONSTRAINT fk_pefr_template FOREIGN KEY (template_id)
            REFERENCES dbo.digital_form_templates (id) ON DELETE NO ACTION,
        CONSTRAINT fk_pefr_promoted_submission FOREIGN KEY (promoted_submission_id)
            REFERENCES dbo.digital_form_submissions (id) ON DELETE NO ACTION,
        CONSTRAINT ck_pefr_template_version_positive CHECK (template_version >= 1),
        CONSTRAINT ck_pefr_responses_json CHECK (ISJSON(responses_json) = 1),
        CONSTRAINT ck_pefr_signed_language CHECK (signed_language IN (N'en', N'es', N'ar', N'bn'))
    );
END;
GO

IF NOT EXISTS (
    SELECT 1 FROM sys.indexes
    WHERE name = N'ux_pre_enrollment_form_responses_packet_template'
      AND object_id = OBJECT_ID(N'dbo.pre_enrollment_form_responses')
)
BEGIN
    CREATE UNIQUE INDEX ux_pre_enrollment_form_responses_packet_template
        ON dbo.pre_enrollment_form_responses (packet_id, template_id);
END;
GO

IF NOT EXISTS (
    SELECT 1 FROM sys.indexes
    WHERE name = N'ix_pre_enrollment_form_responses_packet'
      AND object_id = OBJECT_ID(N'dbo.pre_enrollment_form_responses')
)
BEGIN
    CREATE INDEX ix_pre_enrollment_form_responses_packet
        ON dbo.pre_enrollment_form_responses (packet_id, id);
END;
GO

-- ---- C. Audit Triggers (dbo.record_changes) ------------------------------------------------------------

CREATE OR ALTER TRIGGER dbo.trg_olr_campaign_forms_record_changes
ON dbo.olr_campaign_forms
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;

    INSERT INTO dbo.record_changes
        (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'olr_campaign_forms',
        CAST(COALESCE(i.id, d.id) AS BIGINT),
        CASE WHEN d.id IS NULL THEN 'INSERT' WHEN i.id IS NULL THEN 'DELETE' ELSE 'UPDATE' END,
        c.column_name,
        c.old_value,
        c.new_value,
        TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_actor_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
    FROM inserted AS i
    FULL OUTER JOIN deleted AS d ON d.id = i.id
    CROSS APPLY (VALUES
        (N'campaign_id',
            CAST(d.campaign_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.campaign_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'template_id',
            CAST(d.template_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.template_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'requirement_mode',
            CAST(d.requirement_mode AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.requirement_mode AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'grade_levels_json',
            CAST(d.grade_levels_json AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.grade_levels_json AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'include_in_data_confirmation',
            CAST(d.include_in_data_confirmation AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.include_in_data_confirmation AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'sort_order',
            CAST(d.sort_order AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.sort_order AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2)
    ) AS c (column_name, old_value, new_value)
    WHERE (c.old_value IS NULL AND c.new_value IS NOT NULL)
       OR (c.old_value IS NOT NULL AND c.new_value IS NULL)
       OR c.old_value <> c.new_value
       OR DATALENGTH(c.old_value) <> DATALENGTH(c.new_value);
END;
GO

CREATE OR ALTER TRIGGER dbo.trg_pre_enrollment_form_responses_record_changes
ON dbo.pre_enrollment_form_responses
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;

    INSERT INTO dbo.record_changes
        (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'pre_enrollment_form_responses',
        CAST(COALESCE(i.id, d.id) AS BIGINT),
        CASE WHEN d.id IS NULL THEN 'INSERT' WHEN i.id IS NULL THEN 'DELETE' ELSE 'UPDATE' END,
        c.column_name,
        c.old_value,
        c.new_value,
        TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_actor_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
    FROM inserted AS i
    FULL OUTER JOIN deleted AS d ON d.id = i.id
    CROSS APPLY (VALUES
        (N'packet_id',
            CAST(d.packet_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.packet_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'template_id',
            CAST(d.template_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.template_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'opted_in',
            CAST(d.opted_in AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.opted_in AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'signed_name',
            CAST(d.signed_name AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.signed_name AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'promoted_submission_id',
            CAST(d.promoted_submission_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.promoted_submission_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2)
    ) AS c (column_name, old_value, new_value)
    WHERE (c.old_value IS NULL AND c.new_value IS NOT NULL)
       OR (c.old_value IS NOT NULL AND c.new_value IS NULL)
       OR c.old_value <> c.new_value
       OR DATALENGTH(c.old_value) <> DATALENGTH(c.new_value);
END;
GO

-- ---- D. Explicit sis_query DENY on New Base Tables -----------------------------------------------------

DENY SELECT, INSERT, UPDATE, DELETE ON dbo.olr_campaign_forms TO sis_query;
DENY SELECT, INSERT, UPDATE, DELETE ON dbo.pre_enrollment_form_responses TO sis_query;
GO
