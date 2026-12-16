-- District database: Hydrogen SIS <-> Hydrogen LMS Federation (V074).
--
-- Wave L1 Track L1-B — Unified Suite Mode:
--   * Dual-seeds permission integrations.lms_federation_manage (area N'district', sort_order 2770,
--     default_role_keys N'district_admin') into BOTH dbo.permissions and dbo.role_permissions
--     using COLLATE DATABASE_DEFAULT.
--   * Creates singleton dbo.lms_federation_settings (id = 1 CHECK (id = 1)) for Unified Suite Mode,
--     encrypted HMAC shared secret storage, Coursework tab toggle, and grade passback toggle.
--   * Creates dbo.lms_grade_passbacks for idempotent LMS -> SIS gradebook passback ledger & reconciliation.
--   * Attaches set-based dbo.record_changes audit triggers on both tables (logging only SHA-256 hash of
--     shared_secret_ciphertext — never raw ciphertext or plaintext).
--   * Explicitly DENYs SELECT, INSERT, UPDATE, DELETE on both base tables to sis_query.
--
-- Strict SQL Server invariants:
--   * Exact numeric types only (BIGINT, TINYINT, BIT, DECIMAL(8,2); zero FLOAT / REAL).
--   * NVARCHAR, DATETIME2(3) UTC timestamps, COLLATE DATABASE_DEFAULT, ON DELETE NO ACTION on every FK.

-- ---- A. Permission Dual-Sync (sort_order 2770; COLLATE DATABASE_DEFAULT) -------------------------------

INSERT INTO dbo.permissions (permission_key, area, label, description, sensitive, default_role_keys, sort_order)
SELECT v.permission_key, v.area, v.label, v.description, v.sensitive, v.default_role_keys, v.sort_order
FROM (VALUES
    (N'integrations.lms_federation_manage', N'district', N'LMS Federation',
     N'Configure Hydrogen LMS Unified Suite Mode, shared HMAC federation secret, Coursework tab, and gradebook passback.',
     1, N'district_admin', 2770)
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
    (N'integrations.lms_federation_manage', N'district_admin')
) AS v (permission_key, default_role_keys)
    ON v.permission_key COLLATE DATABASE_DEFAULT = p.permission_key COLLATE DATABASE_DEFAULT
WHERE p.default_role_keys COLLATE DATABASE_DEFAULT <> v.default_role_keys COLLATE DATABASE_DEFAULT;

INSERT INTO dbo.role_permissions (role_id, permission_key)
SELECT r.id, p.permission_key
FROM dbo.permissions AS p
CROSS APPLY STRING_SPLIT(p.default_role_keys, N',') AS d
JOIN dbo.roles AS r
    ON r.role_key COLLATE DATABASE_DEFAULT = LTRIM(RTRIM(d.value)) COLLATE DATABASE_DEFAULT
WHERE p.sort_order = 2770
  AND NOT EXISTS (
      SELECT 1
      FROM dbo.role_permissions AS rp
      WHERE rp.role_id = r.id
        AND rp.permission_key COLLATE DATABASE_DEFAULT = p.permission_key COLLATE DATABASE_DEFAULT
  );
GO

-- ---- B. Singleton District LMS Federation Settings (id = 1) --------------------------------------------

CREATE TABLE dbo.lms_federation_settings (
    id                       TINYINT       NOT NULL CONSTRAINT df_lms_fed_id DEFAULT 1,
    enabled                  BIT           NOT NULL CONSTRAINT df_lms_fed_enabled DEFAULT 0,
    lms_base_url             NVARCHAR(500) NULL,
    shared_secret_ciphertext NVARCHAR(MAX) NULL,
    coursework_tab_enabled   BIT           NOT NULL CONSTRAINT df_lms_fed_coursework_tab DEFAULT 1,
    grade_passback_enabled   BIT           NOT NULL CONSTRAINT df_lms_fed_grade_passback DEFAULT 1,
    updated_by_user_id       BIGINT        NULL,
    updated_at               DATETIME2(3)  NOT NULL CONSTRAINT df_lms_fed_updated_at DEFAULT SYSUTCDATETIME(),
    CONSTRAINT pk_lms_federation_settings PRIMARY KEY (id),
    CONSTRAINT ck_lms_fed_singleton CHECK (id = 1),
    CONSTRAINT fk_lms_fed_updated_by FOREIGN KEY (updated_by_user_id)
        REFERENCES dbo.users (id) ON DELETE NO ACTION
);
GO

IF NOT EXISTS (SELECT 1 FROM dbo.lms_federation_settings WHERE id = 1)
BEGIN
    INSERT INTO dbo.lms_federation_settings
        (id, enabled, lms_base_url, shared_secret_ciphertext, coursework_tab_enabled, grade_passback_enabled)
    VALUES
        (1, 0, NULL, NULL, 1, 1);
END;
GO

-- ---- C. Idempotent LMS -> SIS Gradebook Passbacks Ledger -----------------------------------------------

CREATE TABLE dbo.lms_grade_passbacks (
    id                      BIGINT IDENTITY(1,1) NOT NULL,
    idempotency_key         NVARCHAR(128)        COLLATE Latin1_General_100_CI_AS NOT NULL,
    section_id              BIGINT               NOT NULL,
    student_id              BIGINT               NOT NULL,
    external_assignment_key NVARCHAR(128)        COLLATE Latin1_General_100_CI_AS NOT NULL,
    assignment_title        NVARCHAR(200)        NOT NULL,
    category_name           NVARCHAR(120)        NULL,
    points_earned           DECIMAL(8,2)         NULL,
    points_possible         DECIMAL(8,2)         NOT NULL,
    status                  NVARCHAR(32)         COLLATE Latin1_General_100_CI_AS NOT NULL,
    is_final_grade          BIT                  NOT NULL CONSTRAINT df_lms_gp_is_final_grade DEFAULT 0,
    letter_grade            NVARCHAR(16)         NULL,
    graded_at               DATETIME2(3)         NOT NULL,
    received_at             DATETIME2(3)         NOT NULL CONSTRAINT df_lms_gp_received_at DEFAULT SYSUTCDATETIME(),
    applied_assignment_id   BIGINT               NULL,
    applied_score_id        BIGINT               NULL,
    CONSTRAINT pk_lms_grade_passbacks PRIMARY KEY (id),
    CONSTRAINT uq_lms_grade_passbacks_idempotency UNIQUE (idempotency_key),
    CONSTRAINT fk_lms_gp_section FOREIGN KEY (section_id)
        REFERENCES dbo.sections (id) ON DELETE NO ACTION,
    CONSTRAINT fk_lms_gp_student FOREIGN KEY (student_id)
        REFERENCES dbo.students (id) ON DELETE NO ACTION,
    CONSTRAINT ck_lms_gp_status CHECK (status IN (N'scored', N'missing', N'excused', N'incomplete')),
    CONSTRAINT ck_lms_gp_points_possible CHECK (points_possible >= 0.00),
    CONSTRAINT ck_lms_gp_points_earned CHECK (points_earned IS NULL OR points_earned >= 0.00),
    CONSTRAINT ck_lms_gp_idempotency_nonblank CHECK (LEN(LTRIM(RTRIM(idempotency_key))) > 0),
    CONSTRAINT ck_lms_gp_external_key_nonblank CHECK (LEN(LTRIM(RTRIM(external_assignment_key))) > 0),
    CONSTRAINT ck_lms_gp_title_nonblank CHECK (LEN(LTRIM(RTRIM(assignment_title))) > 0)
);

CREATE INDEX ix_lms_grade_passbacks_section_student
    ON dbo.lms_grade_passbacks (section_id, student_id, received_at DESC);

CREATE INDEX ix_lms_grade_passbacks_received
    ON dbo.lms_grade_passbacks (received_at DESC, id DESC);
GO

-- ---- D. Set-Based dbo.record_changes Audit Triggers ----------------------------------------------------

CREATE OR ALTER TRIGGER dbo.trg_lms_federation_settings_record_changes
ON dbo.lms_federation_settings
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;

    INSERT INTO dbo.record_changes
        (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'lms_federation_settings',
        CAST(COALESCE(i.id, d.id) AS BIGINT),
        CASE WHEN d.id IS NULL THEN 'INSERT' WHEN i.id IS NULL THEN 'DELETE' ELSE 'UPDATE' END,
        c.column_name,
        c.old_value,
        c.new_value,
        TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_actor_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
    FROM inserted AS i
    FULL OUTER JOIN deleted AS d ON d.id = i.id
    CROSS APPLY (VALUES
        (N'enabled',
            CAST(d.enabled AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.enabled AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'lms_base_url',
            CAST(d.lms_base_url AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.lms_base_url AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'shared_secret_sha256',
            CASE WHEN d.shared_secret_ciphertext IS NULL THEN NULL ELSE CONVERT(NVARCHAR(64), HASHBYTES('SHA2_256', d.shared_secret_ciphertext), 2) END COLLATE Latin1_General_100_BIN2,
            CASE WHEN i.shared_secret_ciphertext IS NULL THEN NULL ELSE CONVERT(NVARCHAR(64), HASHBYTES('SHA2_256', i.shared_secret_ciphertext), 2) END COLLATE Latin1_General_100_BIN2),
        (N'coursework_tab_enabled',
            CAST(d.coursework_tab_enabled AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.coursework_tab_enabled AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'grade_passback_enabled',
            CAST(d.grade_passback_enabled AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.grade_passback_enabled AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'updated_by_user_id',
            CAST(d.updated_by_user_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.updated_by_user_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2)
    ) AS c (column_name, old_value, new_value)
    WHERE (c.old_value IS NULL AND c.new_value IS NOT NULL)
       OR (c.old_value IS NOT NULL AND c.new_value IS NULL)
       OR c.old_value <> c.new_value
       OR DATALENGTH(c.old_value) <> DATALENGTH(c.new_value);
END;
GO

CREATE OR ALTER TRIGGER dbo.trg_lms_grade_passbacks_record_changes
ON dbo.lms_grade_passbacks
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;

    INSERT INTO dbo.record_changes
        (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'lms_grade_passbacks',
        CAST(COALESCE(i.id, d.id) AS BIGINT),
        CASE WHEN d.id IS NULL THEN 'INSERT' WHEN i.id IS NULL THEN 'DELETE' ELSE 'UPDATE' END,
        c.column_name,
        c.old_value,
        c.new_value,
        TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_actor_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
    FROM inserted AS i
    FULL OUTER JOIN deleted AS d ON d.id = i.id
    CROSS APPLY (VALUES
        (N'idempotency_key',         CAST(d.idempotency_key AS NVARCHAR(4000))         COLLATE Latin1_General_100_BIN2, CAST(i.idempotency_key AS NVARCHAR(4000))         COLLATE Latin1_General_100_BIN2),
        (N'section_id',              CAST(d.section_id AS NVARCHAR(4000))              COLLATE Latin1_General_100_BIN2, CAST(i.section_id AS NVARCHAR(4000))              COLLATE Latin1_General_100_BIN2),
        (N'student_id',              CAST(d.student_id AS NVARCHAR(4000))              COLLATE Latin1_General_100_BIN2, CAST(i.student_id AS NVARCHAR(4000))              COLLATE Latin1_General_100_BIN2),
        (N'external_assignment_key', CAST(d.external_assignment_key AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.external_assignment_key AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'assignment_title',        CAST(d.assignment_title AS NVARCHAR(4000))        COLLATE Latin1_General_100_BIN2, CAST(i.assignment_title AS NVARCHAR(4000))        COLLATE Latin1_General_100_BIN2),
        (N'category_name',           CAST(d.category_name AS NVARCHAR(4000))           COLLATE Latin1_General_100_BIN2, CAST(i.category_name AS NVARCHAR(4000))           COLLATE Latin1_General_100_BIN2),
        (N'points_earned',           CAST(d.points_earned AS NVARCHAR(4000))           COLLATE Latin1_General_100_BIN2, CAST(i.points_earned AS NVARCHAR(4000))           COLLATE Latin1_General_100_BIN2),
        (N'points_possible',         CAST(d.points_possible AS NVARCHAR(4000))         COLLATE Latin1_General_100_BIN2, CAST(i.points_possible AS NVARCHAR(4000))         COLLATE Latin1_General_100_BIN2),
        (N'status',                  CAST(d.status AS NVARCHAR(4000))                  COLLATE Latin1_General_100_BIN2, CAST(i.status AS NVARCHAR(4000))                  COLLATE Latin1_General_100_BIN2),
        (N'is_final_grade',          CAST(d.is_final_grade AS NVARCHAR(4000))          COLLATE Latin1_General_100_BIN2, CAST(i.is_final_grade AS NVARCHAR(4000))          COLLATE Latin1_General_100_BIN2),
        (N'letter_grade',            CAST(d.letter_grade AS NVARCHAR(4000))            COLLATE Latin1_General_100_BIN2, CAST(i.letter_grade AS NVARCHAR(4000))            COLLATE Latin1_General_100_BIN2),
        (N'graded_at',               CAST(d.graded_at AS NVARCHAR(4000))               COLLATE Latin1_General_100_BIN2, CAST(i.graded_at AS NVARCHAR(4000))               COLLATE Latin1_General_100_BIN2),
        (N'applied_assignment_id',   CAST(d.applied_assignment_id AS NVARCHAR(4000))   COLLATE Latin1_General_100_BIN2, CAST(i.applied_assignment_id AS NVARCHAR(4000))   COLLATE Latin1_General_100_BIN2),
        (N'applied_score_id',        CAST(d.applied_score_id AS NVARCHAR(4000))        COLLATE Latin1_General_100_BIN2, CAST(i.applied_score_id AS NVARCHAR(4000))        COLLATE Latin1_General_100_BIN2)
    ) AS c (column_name, old_value, new_value)
    WHERE (c.old_value IS NULL AND c.new_value IS NOT NULL)
       OR (c.old_value IS NOT NULL AND c.new_value IS NULL)
       OR c.old_value <> c.new_value
       OR DATALENGTH(c.old_value) <> DATALENGTH(c.new_value);
END;
GO

-- ---- E. Explicit sis_query Denials on Both New Base Tables ---------------------------------------------

DENY SELECT, INSERT, UPDATE, DELETE ON dbo.lms_federation_settings TO sis_query;
DENY SELECT, INSERT, UPDATE, DELETE ON dbo.lms_grade_passbacks TO sis_query;
GO
