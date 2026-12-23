-- District database: Digital Forms, Field-Trip Slips & E-Signatures (V090).
--
-- Wave 5 Track 12A (T2-06):
--   * Dual-seeds 3 permissions (area = N'enrollment', sort_order 3080, 3090, 3100)
--     into BOTH dbo.permissions and dbo.role_permissions using COLLATE DATABASE_DEFAULT:
--       - forms.manage (3080, sensitive = 0) — author reusable templates & publish assignments
--       - forms.track  (3090, sensitive = 0) — view completion rosters & export signed PDFs
--       - forms.remind (3100, sensitive = 1) — queue 1-click unsigned-family reminders
--   * Creates 3 base tables:
--       1. dbo.digital_form_templates   — Versioned reusable form templates with typed JSON fields & multilingual labels
--       2. dbo.digital_form_assignments — Scoped form assignments (school, grade, section, group, student) + optional V028 fee link
--       3. dbo.digital_form_submissions — Append-only e-signature records with frozen snapshot JSON & SHA-256 content digest
--   * Adds append-only immutability trigger dbo.trg_digital_form_submissions_immutable (THROW 52090).
--   * Adds set-based dbo.record_changes audit triggers on digital_form_templates (I/U/D),
--     digital_form_assignments (I/U/D), and digital_form_submissions (I) using Latin1_General_100_BIN2,
--     DATALENGTH, and SESSION_CONTEXT(N'sis_actor_user_id').
--   * Explicitly DENYs SELECT, INSERT, UPDATE, DELETE on all 3 base tables to sis_query.
--
-- Strict SQL Server & Hydrogen invariants:
--   * BIGINT IDENTITY(1,1) PKs; exact integer/bit numeric types only (zero FLOAT/REAL);
--     DATETIME2(3) UTC timestamps (SYSUTCDATETIME()); ON DELETE NO ACTION on every FK;
--     ISJSON(...) = 1 on every JSON column; COLLATE DATABASE_DEFAULT on cross-table string comparisons;
--     application-enforced scoping (no RLS).

-- ---- A. Permission Dual-Sync (area = N'enrollment', sort_order 3080, 3090, 3100) -----------------------

INSERT INTO dbo.permissions (permission_key, area, label, description, sensitive, default_role_keys, sort_order)
SELECT v.permission_key, v.area, v.label, v.description, v.sensitive, v.default_role_keys, v.sort_order
FROM (VALUES
    (N'forms.manage', N'enrollment', N'Manage digital forms and assignments',
     N'Create and edit reusable digital form templates (handbook, AUP, photo release, field trip, athletic) and publish scoped form assignments.',
     0, N'district_admin,school_admin,registrar', 3080),
    (N'forms.track', N'enrollment', N'Track digital form completion and signed archives',
     N'View digital form completion rosters, neutral fee clearance status, and export signed PDF certificates and trip packets within assigned school or section reach.',
     0, N'district_admin,school_admin,registrar,teacher,athletic_director', 3090),
    (N'forms.remind', N'enrollment', N'Send unsigned digital form reminders',
     N'Queue compliant multilingual reminders to families with unsigned digital forms via district outreach.',
     1, N'district_admin,school_admin,registrar', 3100)
) AS v (permission_key, area, label, description, sensitive, default_role_keys, sort_order)
WHERE NOT EXISTS (
    SELECT 1
    FROM dbo.permissions AS p
    WHERE p.permission_key COLLATE DATABASE_DEFAULT = v.permission_key COLLATE DATABASE_DEFAULT
);

UPDATE p
SET p.area              = v.area,
    p.default_role_keys = v.default_role_keys,
    p.sort_order        = v.sort_order
FROM dbo.permissions AS p
JOIN (VALUES
    (N'forms.manage', N'enrollment', N'district_admin,school_admin,registrar',                           3080),
    (N'forms.track',  N'enrollment', N'district_admin,school_admin,registrar,teacher,athletic_director', 3090),
    (N'forms.remind', N'enrollment', N'district_admin,school_admin,registrar',                           3100)
) AS v (permission_key, area, default_role_keys, sort_order)
    ON v.permission_key COLLATE DATABASE_DEFAULT = p.permission_key COLLATE DATABASE_DEFAULT
WHERE p.area COLLATE DATABASE_DEFAULT <> v.area COLLATE DATABASE_DEFAULT
   OR p.default_role_keys COLLATE DATABASE_DEFAULT <> v.default_role_keys COLLATE DATABASE_DEFAULT
   OR p.sort_order <> v.sort_order;

INSERT INTO dbo.role_permissions (role_id, permission_key)
SELECT r.id, p.permission_key
FROM dbo.permissions AS p
CROSS APPLY STRING_SPLIT(p.default_role_keys, N',') AS d
JOIN dbo.roles AS r
    ON r.role_key COLLATE DATABASE_DEFAULT = LTRIM(RTRIM(d.value)) COLLATE DATABASE_DEFAULT
WHERE p.sort_order IN (3080, 3090, 3100)
  AND NOT EXISTS (
      SELECT 1
      FROM dbo.role_permissions AS rp
      WHERE rp.role_id = r.id
        AND rp.permission_key COLLATE DATABASE_DEFAULT = p.permission_key COLLATE DATABASE_DEFAULT
  );
GO

-- ---- B. dbo.digital_form_templates ---------------------------------------------------------------------

IF OBJECT_ID(N'dbo.digital_form_templates', N'U') IS NULL
BEGIN
    CREATE TABLE dbo.digital_form_templates (
        id                     BIGINT IDENTITY(1,1) NOT NULL,
        school_id              BIGINT               NULL,
        template_key           NVARCHAR(80)         COLLATE Latin1_General_100_CI_AS NOT NULL,
        category               NVARCHAR(24)         COLLATE Latin1_General_100_CI_AS NOT NULL,
        signer_audience        NVARCHAR(16)         COLLATE Latin1_General_100_CI_AS NOT NULL,
        version_number         INT                  NOT NULL CONSTRAINT df_dft_version_number DEFAULT 1,
        fields_schema_json     NVARCHAR(MAX)        NOT NULL CONSTRAINT df_dft_fields_schema DEFAULT N'[]',
        labels_json            NVARCHAR(MAX)        NOT NULL CONSTRAINT df_dft_labels DEFAULT N'{}',
        default_fee_catalog_id BIGINT               NULL,
        active                 BIT                  NOT NULL CONSTRAINT df_dft_active DEFAULT 1,
        created_by_user_id     BIGINT               NULL,
        row_version            ROWVERSION           NOT NULL,
        created_at             DATETIME2(3)         NOT NULL CONSTRAINT df_dft_created_at DEFAULT SYSUTCDATETIME(),
        updated_at             DATETIME2(3)         NOT NULL CONSTRAINT df_dft_updated_at DEFAULT SYSUTCDATETIME(),
        CONSTRAINT pk_digital_form_templates PRIMARY KEY (id),
        CONSTRAINT uq_digital_form_templates_key UNIQUE (template_key),
        CONSTRAINT fk_dft_school FOREIGN KEY (school_id)
            REFERENCES dbo.schools (id) ON DELETE NO ACTION,
        CONSTRAINT fk_dft_default_fee_catalog FOREIGN KEY (default_fee_catalog_id)
            REFERENCES dbo.fee_catalog_items (id) ON DELETE NO ACTION,
        CONSTRAINT fk_dft_created_by FOREIGN KEY (created_by_user_id)
            REFERENCES dbo.users (id) ON DELETE NO ACTION,
        CONSTRAINT ck_dft_template_key_nonblank CHECK (LEN(LTRIM(RTRIM(template_key))) > 0),
        CONSTRAINT ck_dft_category CHECK (category IN (
            N'handbook', N'aup', N'photo_release', N'field_trip', N'athletic', N'general'
        )),
        CONSTRAINT ck_dft_signer_audience CHECK (signer_audience IN (N'guardian', N'student', N'both')),
        CONSTRAINT ck_dft_version_positive CHECK (version_number >= 1),
        CONSTRAINT ck_dft_fields_schema_json CHECK (ISJSON(fields_schema_json) = 1),
        CONSTRAINT ck_dft_labels_json CHECK (ISJSON(labels_json) = 1)
    );
END;
GO

IF NOT EXISTS (
    SELECT 1 FROM sys.indexes
    WHERE name = N'ix_digital_form_templates_school_active'
      AND object_id = OBJECT_ID(N'dbo.digital_form_templates')
)
BEGIN
    CREATE INDEX ix_digital_form_templates_school_active
        ON dbo.digital_form_templates (school_id, active, category, template_key);
END;
GO

-- ---- C. dbo.digital_form_assignments -------------------------------------------------------------------

IF OBJECT_ID(N'dbo.digital_form_assignments', N'U') IS NULL
BEGIN
    CREATE TABLE dbo.digital_form_assignments (
        id                  BIGINT IDENTITY(1,1) NOT NULL,
        template_id         BIGINT               NOT NULL,
        template_version    INT                  NOT NULL,
        school_year_id      BIGINT               NOT NULL,
        title               NVARCHAR(200)        NOT NULL,
        target_scope        NVARCHAR(16)         COLLATE Latin1_General_100_CI_AS NOT NULL,
        target_school_id    BIGINT               NULL,
        target_grade_level  NVARCHAR(16)         COLLATE Latin1_General_100_CI_AS NULL,
        target_section_id   BIGINT               NULL,
        target_group_id     BIGINT               NULL,
        target_student_id   BIGINT               NULL,
        portal_targets      NVARCHAR(16)         COLLATE Latin1_General_100_CI_AS NOT NULL
                            CONSTRAINT df_dfa_portal_targets DEFAULT N'family',
        fee_catalog_id      BIGINT               NULL,
        auto_assess_fee     BIT                  NOT NULL CONSTRAINT df_dfa_auto_assess_fee DEFAULT 0,
        due_on              DATE                 NULL,
        status              NVARCHAR(16)         COLLATE Latin1_General_100_CI_AS NOT NULL
                            CONSTRAINT df_dfa_status DEFAULT N'draft',
        published_at        DATETIME2(3)         NULL,
        created_by_user_id  BIGINT               NULL,
        row_version         ROWVERSION           NOT NULL,
        created_at          DATETIME2(3)         NOT NULL CONSTRAINT df_dfa_created_at DEFAULT SYSUTCDATETIME(),
        updated_at          DATETIME2(3)         NOT NULL CONSTRAINT df_dfa_updated_at DEFAULT SYSUTCDATETIME(),
        CONSTRAINT pk_digital_form_assignments PRIMARY KEY (id),
        CONSTRAINT fk_dfa_template FOREIGN KEY (template_id)
            REFERENCES dbo.digital_form_templates (id) ON DELETE NO ACTION,
        CONSTRAINT fk_dfa_school_year FOREIGN KEY (school_year_id)
            REFERENCES dbo.school_years (id) ON DELETE NO ACTION,
        CONSTRAINT fk_dfa_target_school FOREIGN KEY (target_school_id)
            REFERENCES dbo.schools (id) ON DELETE NO ACTION,
        CONSTRAINT fk_dfa_target_section FOREIGN KEY (target_section_id)
            REFERENCES dbo.sections (id) ON DELETE NO ACTION,
        CONSTRAINT fk_dfa_target_group FOREIGN KEY (target_group_id)
            REFERENCES dbo.student_groups (id) ON DELETE NO ACTION,
        CONSTRAINT fk_dfa_target_student FOREIGN KEY (target_student_id)
            REFERENCES dbo.students (id) ON DELETE NO ACTION,
        CONSTRAINT fk_dfa_fee_catalog FOREIGN KEY (fee_catalog_id)
            REFERENCES dbo.fee_catalog_items (id) ON DELETE NO ACTION,
        CONSTRAINT fk_dfa_created_by FOREIGN KEY (created_by_user_id)
            REFERENCES dbo.users (id) ON DELETE NO ACTION,
        CONSTRAINT ck_dfa_title_nonblank CHECK (LEN(LTRIM(RTRIM(title))) > 0),
        CONSTRAINT ck_dfa_template_version_positive CHECK (template_version >= 1),
        CONSTRAINT ck_dfa_target_scope CHECK (target_scope IN (
            N'school', N'grade', N'section', N'group', N'student'
        )),
        CONSTRAINT ck_dfa_scope_target_present CHECK (
            (target_scope = N'school'  AND target_school_id IS NOT NULL)
            OR (target_scope = N'grade'   AND target_grade_level IS NOT NULL AND LEN(LTRIM(RTRIM(target_grade_level))) > 0)
            OR (target_scope = N'section' AND target_section_id IS NOT NULL)
            OR (target_scope = N'group'   AND target_group_id IS NOT NULL)
            OR (target_scope = N'student' AND target_student_id IS NOT NULL)
        ),
        CONSTRAINT ck_dfa_portal_targets CHECK (portal_targets IN (N'family', N'student', N'both')),
        CONSTRAINT ck_dfa_status CHECK (status IN (N'draft', N'published', N'closed'))
    );
END;
GO

IF NOT EXISTS (
    SELECT 1 FROM sys.indexes
    WHERE name = N'ix_digital_form_assignments_status_year'
      AND object_id = OBJECT_ID(N'dbo.digital_form_assignments')
)
BEGIN
    CREATE INDEX ix_digital_form_assignments_status_year
        ON dbo.digital_form_assignments (status, school_year_id, due_on)
        INCLUDE (template_id, target_scope, target_school_id, target_grade_level,
                 target_section_id, target_group_id, target_student_id, portal_targets, fee_catalog_id);
END;
GO

IF NOT EXISTS (
    SELECT 1 FROM sys.indexes
    WHERE name = N'ix_digital_form_assignments_school'
      AND object_id = OBJECT_ID(N'dbo.digital_form_assignments')
)
BEGIN
    CREATE INDEX ix_digital_form_assignments_school
        ON dbo.digital_form_assignments (target_school_id, status, due_on)
        WHERE target_school_id IS NOT NULL;
END;
GO

IF NOT EXISTS (
    SELECT 1 FROM sys.indexes
    WHERE name = N'ix_digital_form_assignments_section'
      AND object_id = OBJECT_ID(N'dbo.digital_form_assignments')
)
BEGIN
    CREATE INDEX ix_digital_form_assignments_section
        ON dbo.digital_form_assignments (target_section_id, status)
        WHERE target_section_id IS NOT NULL;
END;
GO

IF NOT EXISTS (
    SELECT 1 FROM sys.indexes
    WHERE name = N'ix_digital_form_assignments_group'
      AND object_id = OBJECT_ID(N'dbo.digital_form_assignments')
)
BEGIN
    CREATE INDEX ix_digital_form_assignments_group
        ON dbo.digital_form_assignments (target_group_id, status)
        WHERE target_group_id IS NOT NULL;
END;
GO

IF NOT EXISTS (
    SELECT 1 FROM sys.indexes
    WHERE name = N'ix_digital_form_assignments_student'
      AND object_id = OBJECT_ID(N'dbo.digital_form_assignments')
)
BEGIN
    CREATE INDEX ix_digital_form_assignments_student
        ON dbo.digital_form_assignments (target_student_id, status)
        WHERE target_student_id IS NOT NULL;
END;
GO

-- ---- D. dbo.digital_form_submissions (Append-Only E-Signature Ledger) ----------------------------------

IF OBJECT_ID(N'dbo.digital_form_submissions', N'U') IS NULL
BEGIN
    CREATE TABLE dbo.digital_form_submissions (
        id                   BIGINT IDENTITY(1,1) NOT NULL,
        assignment_id        BIGINT               NOT NULL,
        student_id           BIGINT               NOT NULL,
        signer_role          NVARCHAR(16)         COLLATE Latin1_General_100_CI_AS NOT NULL,
        signer_user_id       BIGINT               NOT NULL,
        guardian_id          BIGINT               NULL,
        signed_name          NVARCHAR(160)        NOT NULL,
        signed_language      NVARCHAR(8)          COLLATE Latin1_General_100_CI_AS NOT NULL
                             CONSTRAINT df_dfs_signed_language DEFAULT N'en',
        signer_ip            NVARCHAR(64)         COLLATE Latin1_General_100_CI_AS NULL,
        signer_user_agent    NVARCHAR(300)        NULL,
        signed_at            DATETIME2(3)         NOT NULL CONSTRAINT df_dfs_signed_at DEFAULT SYSUTCDATETIME(),
        responses_json       NVARCHAR(MAX)        NOT NULL,
        signed_snapshot_json NVARCHAR(MAX)        NOT NULL,
        content_sha256       NVARCHAR(64)         COLLATE Latin1_General_100_CS_AS NOT NULL,
        fee_obligation_id    BIGINT               NULL,
        CONSTRAINT pk_digital_form_submissions PRIMARY KEY (id),
        CONSTRAINT fk_dfs_assignment FOREIGN KEY (assignment_id)
            REFERENCES dbo.digital_form_assignments (id) ON DELETE NO ACTION,
        CONSTRAINT fk_dfs_student FOREIGN KEY (student_id)
            REFERENCES dbo.students (id) ON DELETE NO ACTION,
        CONSTRAINT fk_dfs_signer_user FOREIGN KEY (signer_user_id)
            REFERENCES dbo.users (id) ON DELETE NO ACTION,
        CONSTRAINT fk_dfs_guardian FOREIGN KEY (guardian_id)
            REFERENCES dbo.guardians (id) ON DELETE NO ACTION,
        CONSTRAINT fk_dfs_fee_obligation FOREIGN KEY (fee_obligation_id)
            REFERENCES dbo.fee_student_obligations (id) ON DELETE NO ACTION,
        CONSTRAINT ck_dfs_signer_role CHECK (signer_role IN (N'guardian', N'student')),
        CONSTRAINT ck_dfs_guardian_role_consistency CHECK (
            (signer_role = N'guardian' AND guardian_id IS NOT NULL)
            OR (signer_role = N'student' AND guardian_id IS NULL)
        ),
        CONSTRAINT ck_dfs_signed_name_nonblank CHECK (LEN(LTRIM(RTRIM(signed_name))) > 0),
        CONSTRAINT ck_dfs_signed_language CHECK (signed_language IN (N'en', N'es', N'ar', N'bn')),
        CONSTRAINT ck_dfs_responses_json CHECK (ISJSON(responses_json) = 1),
        CONSTRAINT ck_dfs_signed_snapshot_json CHECK (ISJSON(signed_snapshot_json) = 1),
        CONSTRAINT ck_dfs_content_sha256_len CHECK (LEN(content_sha256) = 64)
    );
END;
GO

IF NOT EXISTS (
    SELECT 1 FROM sys.indexes
    WHERE name = N'ux_digital_form_submissions_assignment_student_role'
      AND object_id = OBJECT_ID(N'dbo.digital_form_submissions')
)
BEGIN
    CREATE UNIQUE INDEX ux_digital_form_submissions_assignment_student_role
        ON dbo.digital_form_submissions (assignment_id, student_id, signer_role);
END;
GO

IF NOT EXISTS (
    SELECT 1 FROM sys.indexes
    WHERE name = N'ix_digital_form_submissions_student'
      AND object_id = OBJECT_ID(N'dbo.digital_form_submissions')
)
BEGIN
    CREATE INDEX ix_digital_form_submissions_student
        ON dbo.digital_form_submissions (student_id, signed_at DESC)
        INCLUDE (assignment_id, signer_role, signed_name, content_sha256, fee_obligation_id);
END;
GO

IF NOT EXISTS (
    SELECT 1 FROM sys.indexes
    WHERE name = N'ix_digital_form_submissions_assignment'
      AND object_id = OBJECT_ID(N'dbo.digital_form_submissions')
)
BEGIN
    CREATE INDEX ix_digital_form_submissions_assignment
        ON dbo.digital_form_submissions (assignment_id, signed_at DESC)
        INCLUDE (student_id, signer_role, signed_name, signed_language, content_sha256, fee_obligation_id);
END;
GO

-- ---- E. Append-Only Immutability Trigger on dbo.digital_form_submissions -------------------------------

CREATE OR ALTER TRIGGER dbo.trg_digital_form_submissions_immutable
ON dbo.digital_form_submissions
AFTER UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;

    IF NOT EXISTS (SELECT 1 FROM deleted)
        RETURN;

    THROW 52090, N'digital_form_submissions is immutable.', 1;
END;
GO

-- ---- F. Set-Based dbo.record_changes Audit Triggers ----------------------------------------------------

CREATE OR ALTER TRIGGER dbo.trg_digital_form_templates_record_changes
ON dbo.digital_form_templates
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;

    INSERT INTO dbo.record_changes
        (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'digital_form_templates',
        COALESCE(i.id, d.id),
        CASE WHEN d.id IS NULL THEN 'INSERT' WHEN i.id IS NULL THEN 'DELETE' ELSE 'UPDATE' END,
        c.column_name,
        c.old_value,
        c.new_value,
        TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_actor_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
    FROM inserted AS i
    FULL OUTER JOIN deleted AS d ON d.id = i.id
    CROSS APPLY (VALUES
        (N'school_id',              CAST(d.school_id AS NVARCHAR(4000))              COLLATE Latin1_General_100_BIN2, CAST(i.school_id AS NVARCHAR(4000))              COLLATE Latin1_General_100_BIN2),
        (N'template_key',           CAST(d.template_key AS NVARCHAR(4000))           COLLATE Latin1_General_100_BIN2, CAST(i.template_key AS NVARCHAR(4000))           COLLATE Latin1_General_100_BIN2),
        (N'category',               CAST(d.category AS NVARCHAR(4000))               COLLATE Latin1_General_100_BIN2, CAST(i.category AS NVARCHAR(4000))               COLLATE Latin1_General_100_BIN2),
        (N'signer_audience',        CAST(d.signer_audience AS NVARCHAR(4000))        COLLATE Latin1_General_100_BIN2, CAST(i.signer_audience AS NVARCHAR(4000))        COLLATE Latin1_General_100_BIN2),
        (N'version_number',         CAST(d.version_number AS NVARCHAR(4000))         COLLATE Latin1_General_100_BIN2, CAST(i.version_number AS NVARCHAR(4000))         COLLATE Latin1_General_100_BIN2),
        (N'fields_schema_json',     CAST(d.fields_schema_json AS NVARCHAR(4000))     COLLATE Latin1_General_100_BIN2, CAST(i.fields_schema_json AS NVARCHAR(4000))     COLLATE Latin1_General_100_BIN2),
        (N'labels_json',            CAST(d.labels_json AS NVARCHAR(4000))            COLLATE Latin1_General_100_BIN2, CAST(i.labels_json AS NVARCHAR(4000))            COLLATE Latin1_General_100_BIN2),
        (N'default_fee_catalog_id', CAST(d.default_fee_catalog_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.default_fee_catalog_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'active',                 CAST(d.active AS NVARCHAR(4000))                 COLLATE Latin1_General_100_BIN2, CAST(i.active AS NVARCHAR(4000))                 COLLATE Latin1_General_100_BIN2),
        (N'created_by_user_id',     CAST(d.created_by_user_id AS NVARCHAR(4000))     COLLATE Latin1_General_100_BIN2, CAST(i.created_by_user_id AS NVARCHAR(4000))     COLLATE Latin1_General_100_BIN2)
    ) AS c (column_name, old_value, new_value)
    WHERE (c.old_value IS NULL AND c.new_value IS NOT NULL)
       OR (c.old_value IS NOT NULL AND c.new_value IS NULL)
       OR c.old_value <> c.new_value
       OR DATALENGTH(c.old_value) <> DATALENGTH(c.new_value);
END;
GO

CREATE OR ALTER TRIGGER dbo.trg_digital_form_assignments_record_changes
ON dbo.digital_form_assignments
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;

    INSERT INTO dbo.record_changes
        (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'digital_form_assignments',
        COALESCE(i.id, d.id),
        CASE WHEN d.id IS NULL THEN 'INSERT' WHEN i.id IS NULL THEN 'DELETE' ELSE 'UPDATE' END,
        c.column_name,
        c.old_value,
        c.new_value,
        TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_actor_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
    FROM inserted AS i
    FULL OUTER JOIN deleted AS d ON d.id = i.id
    CROSS APPLY (VALUES
        (N'template_id',        CAST(d.template_id AS NVARCHAR(4000))        COLLATE Latin1_General_100_BIN2, CAST(i.template_id AS NVARCHAR(4000))        COLLATE Latin1_General_100_BIN2),
        (N'template_version',   CAST(d.template_version AS NVARCHAR(4000))   COLLATE Latin1_General_100_BIN2, CAST(i.template_version AS NVARCHAR(4000))   COLLATE Latin1_General_100_BIN2),
        (N'school_year_id',     CAST(d.school_year_id AS NVARCHAR(4000))     COLLATE Latin1_General_100_BIN2, CAST(i.school_year_id AS NVARCHAR(4000))     COLLATE Latin1_General_100_BIN2),
        (N'title',              CAST(d.title AS NVARCHAR(4000))              COLLATE Latin1_General_100_BIN2, CAST(i.title AS NVARCHAR(4000))              COLLATE Latin1_General_100_BIN2),
        (N'target_scope',       CAST(d.target_scope AS NVARCHAR(4000))       COLLATE Latin1_General_100_BIN2, CAST(i.target_scope AS NVARCHAR(4000))       COLLATE Latin1_General_100_BIN2),
        (N'target_school_id',   CAST(d.target_school_id AS NVARCHAR(4000))   COLLATE Latin1_General_100_BIN2, CAST(i.target_school_id AS NVARCHAR(4000))   COLLATE Latin1_General_100_BIN2),
        (N'target_grade_level', CAST(d.target_grade_level AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.target_grade_level AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'target_section_id',  CAST(d.target_section_id AS NVARCHAR(4000))  COLLATE Latin1_General_100_BIN2, CAST(i.target_section_id AS NVARCHAR(4000))  COLLATE Latin1_General_100_BIN2),
        (N'target_group_id',    CAST(d.target_group_id AS NVARCHAR(4000))    COLLATE Latin1_General_100_BIN2, CAST(i.target_group_id AS NVARCHAR(4000))    COLLATE Latin1_General_100_BIN2),
        (N'target_student_id',  CAST(d.target_student_id AS NVARCHAR(4000))  COLLATE Latin1_General_100_BIN2, CAST(i.target_student_id AS NVARCHAR(4000))  COLLATE Latin1_General_100_BIN2),
        (N'portal_targets',     CAST(d.portal_targets AS NVARCHAR(4000))     COLLATE Latin1_General_100_BIN2, CAST(i.portal_targets AS NVARCHAR(4000))     COLLATE Latin1_General_100_BIN2),
        (N'fee_catalog_id',     CAST(d.fee_catalog_id AS NVARCHAR(4000))     COLLATE Latin1_General_100_BIN2, CAST(i.fee_catalog_id AS NVARCHAR(4000))     COLLATE Latin1_General_100_BIN2),
        (N'auto_assess_fee',    CAST(d.auto_assess_fee AS NVARCHAR(4000))    COLLATE Latin1_General_100_BIN2, CAST(i.auto_assess_fee AS NVARCHAR(4000))    COLLATE Latin1_General_100_BIN2),
        (N'due_on',             CAST(d.due_on AS NVARCHAR(4000))             COLLATE Latin1_General_100_BIN2, CAST(i.due_on AS NVARCHAR(4000))             COLLATE Latin1_General_100_BIN2),
        (N'status',             CAST(d.status AS NVARCHAR(4000))             COLLATE Latin1_General_100_BIN2, CAST(i.status AS NVARCHAR(4000))             COLLATE Latin1_General_100_BIN2),
        (N'published_at',       CAST(d.published_at AS NVARCHAR(4000))       COLLATE Latin1_General_100_BIN2, CAST(i.published_at AS NVARCHAR(4000))       COLLATE Latin1_General_100_BIN2),
        (N'created_by_user_id', CAST(d.created_by_user_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.created_by_user_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2)
    ) AS c (column_name, old_value, new_value)
    WHERE (c.old_value IS NULL AND c.new_value IS NOT NULL)
       OR (c.old_value IS NOT NULL AND c.new_value IS NULL)
       OR c.old_value <> c.new_value
       OR DATALENGTH(c.old_value) <> DATALENGTH(c.new_value);
END;
GO

CREATE OR ALTER TRIGGER dbo.trg_digital_form_submissions_record_changes
ON dbo.digital_form_submissions
AFTER INSERT
AS
BEGIN
    SET NOCOUNT ON;

    INSERT INTO dbo.record_changes
        (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'digital_form_submissions',
        i.id,
        'INSERT',
        c.column_name,
        NULL,
        c.new_value,
        TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_actor_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
    FROM inserted AS i
    CROSS APPLY (VALUES
        (N'assignment_id',     CAST(i.assignment_id AS NVARCHAR(4000))     COLLATE Latin1_General_100_BIN2),
        (N'student_id',        CAST(i.student_id AS NVARCHAR(4000))        COLLATE Latin1_General_100_BIN2),
        (N'signer_role',       CAST(i.signer_role AS NVARCHAR(4000))       COLLATE Latin1_General_100_BIN2),
        (N'signer_user_id',    CAST(i.signer_user_id AS NVARCHAR(4000))    COLLATE Latin1_General_100_BIN2),
        (N'guardian_id',       CAST(i.guardian_id AS NVARCHAR(4000))       COLLATE Latin1_General_100_BIN2),
        (N'signed_name',       CAST(i.signed_name AS NVARCHAR(4000))       COLLATE Latin1_General_100_BIN2),
        (N'signed_language',   CAST(i.signed_language AS NVARCHAR(4000))   COLLATE Latin1_General_100_BIN2),
        (N'signer_ip',         CAST(i.signer_ip AS NVARCHAR(4000))         COLLATE Latin1_General_100_BIN2),
        (N'signed_at',         CAST(i.signed_at AS NVARCHAR(4000))         COLLATE Latin1_General_100_BIN2),
        (N'content_sha256',    CAST(i.content_sha256 AS NVARCHAR(4000))    COLLATE Latin1_General_100_BIN2),
        (N'fee_obligation_id', CAST(i.fee_obligation_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2)
    ) AS c (column_name, new_value)
    WHERE c.new_value IS NOT NULL;
END;
GO

-- ---- G. Explicit sis_query Denials on All 3 Base Tables ------------------------------------------------

IF DATABASE_PRINCIPAL_ID(N'sis_query') IS NOT NULL
BEGIN
    DENY SELECT, INSERT, UPDATE, DELETE ON dbo.digital_form_templates TO sis_query;
    DENY SELECT, INSERT, UPDATE, DELETE ON dbo.digital_form_assignments TO sis_query;
    DENY SELECT, INSERT, UPDATE, DELETE ON dbo.digital_form_submissions TO sis_query;
END;
GO
