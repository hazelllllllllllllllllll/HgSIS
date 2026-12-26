-- District database: Custom IEP & Section 504 Visual Form Designer Attachments & Portal Signing (V100).
--
-- Links reusable Visual Form Designer templates (V090 dbo.digital_form_templates) directly onto a
-- student's Special Education (IEP / Section 504) support plan or student SpEd workspace, supporting
-- staff completion as well as FERPA/IDEA-gated Family & Adult-Student Portal electronic signing.
--
-- Strict SQL Server invariants:
--   * BIGINT IDENTITY(1,1), DATETIME2(3) UTC (SYSUTCDATETIME()), ON DELETE NO ACTION on every FK,
--     ISJSON(...) = 1 on every JSON column, set-based dbo.record_changes trigger, explicit sis_query DENY.

IF OBJECT_ID(N'dbo.sped_plan_forms', N'U') IS NULL
BEGIN
    CREATE TABLE dbo.sped_plan_forms (
        id                   BIGINT IDENTITY(1,1) NOT NULL,
        student_id           BIGINT               NOT NULL,
        support_plan_id      BIGINT               NULL,
        template_id          BIGINT               NOT NULL,
        template_version     INT                  NOT NULL,
        status               NVARCHAR(24)         COLLATE Latin1_General_100_CI_AS NOT NULL
                             CONSTRAINT df_spf_status DEFAULT N'draft',
        share_with_family    BIT                  NOT NULL CONSTRAINT df_spf_share_family DEFAULT 0,
        responses_json       NVARCHAR(MAX)        NOT NULL CONSTRAINT df_spf_responses DEFAULT N'{}',
        staff_notes          NVARCHAR(1000)       NULL,
        created_by_user_id   BIGINT               NULL,
        signed_by_user_id    BIGINT               NULL,
        signed_by_name       NVARCHAR(200)        NULL,
        signer_role          NVARCHAR(24)         COLLATE Latin1_General_100_CI_AS NULL,
        signed_at            DATETIME2(3)         NULL,
        content_sha256       CHAR(64)             NULL,
        created_at           DATETIME2(3)         NOT NULL CONSTRAINT df_spf_created_at DEFAULT SYSUTCDATETIME(),
        updated_at           DATETIME2(3)         NOT NULL CONSTRAINT df_spf_updated_at DEFAULT SYSUTCDATETIME(),
        CONSTRAINT pk_sped_plan_forms PRIMARY KEY (id),
        CONSTRAINT fk_spf_student FOREIGN KEY (student_id)
            REFERENCES dbo.students (id) ON DELETE NO ACTION,
        CONSTRAINT fk_spf_support_plan FOREIGN KEY (support_plan_id)
            REFERENCES dbo.support_plans (id) ON DELETE NO ACTION,
        CONSTRAINT fk_spf_template FOREIGN KEY (template_id)
            REFERENCES dbo.digital_form_templates (id) ON DELETE NO ACTION,
        CONSTRAINT fk_spf_created_by FOREIGN KEY (created_by_user_id)
            REFERENCES dbo.users (id) ON DELETE NO ACTION,
        CONSTRAINT fk_spf_signed_by FOREIGN KEY (signed_by_user_id)
            REFERENCES dbo.users (id) ON DELETE NO ACTION,
        CONSTRAINT ck_spf_template_version_positive CHECK (template_version >= 1),
        CONSTRAINT ck_spf_status CHECK (status IN (N'draft', N'awaiting_family', N'completed', N'signed')),
        CONSTRAINT ck_spf_signer_role CHECK (signer_role IS NULL OR signer_role IN (N'guardian', N'adult_student', N'staff')),
        CONSTRAINT ck_spf_responses_json CHECK (ISJSON(responses_json) = 1)
    );
END;
GO

IF NOT EXISTS (
    SELECT 1 FROM sys.indexes
    WHERE name = N'ix_sped_plan_forms_student_plan'
      AND object_id = OBJECT_ID(N'dbo.sped_plan_forms')
)
BEGIN
    CREATE INDEX ix_sped_plan_forms_student_plan
        ON dbo.sped_plan_forms (student_id, support_plan_id, id DESC);
END;
GO

CREATE OR ALTER TRIGGER dbo.trg_sped_plan_forms_record_changes
ON dbo.sped_plan_forms
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;

    INSERT INTO dbo.record_changes
        (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'sped_plan_forms',
        CAST(COALESCE(i.id, d.id) AS BIGINT),
        CASE WHEN d.id IS NULL THEN 'INSERT' WHEN i.id IS NULL THEN 'DELETE' ELSE 'UPDATE' END,
        c.column_name,
        c.old_value,
        c.new_value,
        TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_actor_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
    FROM inserted AS i
    FULL OUTER JOIN deleted AS d ON d.id = i.id
    CROSS APPLY (VALUES
        (N'student_id',
            CAST(d.student_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.student_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'support_plan_id',
            CAST(d.support_plan_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.support_plan_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'template_id',
            CAST(d.template_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.template_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'status',
            CAST(d.status AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.status AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'share_with_family',
            CAST(d.share_with_family AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.share_with_family AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'signed_by_user_id',
            CAST(d.signed_by_user_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.signed_by_user_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'content_sha256',
            CAST(d.content_sha256 AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.content_sha256 AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2)
    ) AS c (column_name, old_value, new_value)
    WHERE (c.old_value IS NULL AND c.new_value IS NOT NULL)
       OR (c.old_value IS NOT NULL AND c.new_value IS NULL)
       OR c.old_value <> c.new_value
       OR DATALENGTH(c.old_value) <> DATALENGTH(c.new_value);
END;
GO

IF DATABASE_PRINCIPAL_ID(N'sis_query') IS NOT NULL
BEGIN
    DENY SELECT, INSERT, UPDATE, DELETE ON dbo.sped_plan_forms TO sis_query;
END;
GO
