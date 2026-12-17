-- District database: Michigan Data Hub (MiDataHub) Ed-Fi ODS/API v7.x Publisher & Snack-Pack Transfer Intake (V076).
--
-- Wave M1 — Track M1-SIS-A:
--   * Dual-seeds permissions integrations.midatahub_manage (area N'district', sort_order 2790, sensitive = 1,
--     default_role_keys N'district_admin') and integrations.midatahub_snackpack_view (area N'district',
--     sort_order 2800, sensitive = 1, default_role_keys N'district_admin,school_admin,counselor,registrar')
--     into BOTH dbo.permissions and dbo.role_permissions using COLLATE DATABASE_DEFAULT.
--   * Creates singleton dbo.midatahub_settings (id = 1 CHECK (id = 1), seeded disabled) with encrypted OAuth2
--     client secret storage, Ed-Fi v7 / Sandbox mode switch, domain publish toggles, and Snack-Pack toggle.
--   * Creates append-only dbo.midatahub_publish_runs for connection tests, dry-run pre-flight checks,
--     Ed-Fi ODS/API v7.x publish runs, and Snack-Pack lookup telemetry.
--   * Creates FERPA-audited dbo.midatahub_snackpack_imports for incoming Michigan transfer mobility lookups.
--   * Attaches set-based dbo.record_changes audit triggers on dbo.midatahub_settings (logging ONLY SHA-256 hash
--     of client_secret_enc as client_secret_sha256 — never raw ciphertext or plaintext) and
--     dbo.midatahub_snackpack_imports.
--   * Explicitly DENYs SELECT, INSERT, UPDATE, DELETE on all 3 new base tables to sis_query.
--
-- Strict SQL Server invariants:
--   * Exact numeric types only (INT, BIGINT, BIT; zero FLOAT / REAL).
--   * NVARCHAR, DATETIME2(3) UTC timestamps (SYSUTCDATETIME()), COLLATE DATABASE_DEFAULT,
--     ON DELETE NO ACTION on every foreign key (zero CASCADE / SET NULL).

-- ---- A. Permission Dual-Sync (sort_order 2790-2800; COLLATE DATABASE_DEFAULT) ---------------------------

INSERT INTO dbo.permissions (permission_key, area, label, description, sensitive, default_role_keys, sort_order)
SELECT v.permission_key, v.area, v.label, v.description, v.sensitive, v.default_role_keys, v.sort_order
FROM (VALUES
    (N'integrations.midatahub_manage', N'district', N'Michigan Data Hub (MiDataHub)',
     N'Configure Michigan Data Hub Ed-Fi ODS/API v7.x credentials, toggle published data domains, run connection tests, and execute publish runs.',
     1, N'district_admin', 2790),
    (N'integrations.midatahub_snackpack_view', N'district', N'MiDataHub Snack-Pack Transfer Intake',
     N'Look up incoming transfer student Michigan Data Hub Snack-Pack mobility summaries by 10-digit UIC with FERPA audit logging.',
     1, N'district_admin,school_admin,counselor,registrar', 2800)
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
    (N'integrations.midatahub_manage',         N'district_admin'),
    (N'integrations.midatahub_snackpack_view', N'district_admin,school_admin,counselor,registrar')
) AS v (permission_key, default_role_keys)
    ON v.permission_key COLLATE DATABASE_DEFAULT = p.permission_key COLLATE DATABASE_DEFAULT
WHERE p.default_role_keys COLLATE DATABASE_DEFAULT <> v.default_role_keys COLLATE DATABASE_DEFAULT;

INSERT INTO dbo.role_permissions (role_id, permission_key)
SELECT r.id, p.permission_key
FROM dbo.permissions AS p
CROSS APPLY STRING_SPLIT(p.default_role_keys, N',') AS d
JOIN dbo.roles AS r
    ON r.role_key COLLATE DATABASE_DEFAULT = LTRIM(RTRIM(d.value)) COLLATE DATABASE_DEFAULT
WHERE p.sort_order IN (2790, 2800)
  AND NOT EXISTS (
      SELECT 1
      FROM dbo.role_permissions AS rp
      WHERE rp.role_id = r.id
        AND rp.permission_key COLLATE DATABASE_DEFAULT = p.permission_key COLLATE DATABASE_DEFAULT
  );
GO

-- ---- B. Singleton District MiDataHub Settings (id = 1) --------------------------------------------------

IF OBJECT_ID(N'dbo.midatahub_settings', N'U') IS NULL
BEGIN
    CREATE TABLE dbo.midatahub_settings (
        id                        INT           NOT NULL CONSTRAINT df_midatahub_settings_id DEFAULT (1),
        enabled                   BIT           NOT NULL CONSTRAINT df_midatahub_settings_enabled DEFAULT (0),
        api_mode                  NVARCHAR(32)  COLLATE Latin1_General_100_CI_AS NOT NULL CONSTRAINT df_midatahub_settings_api_mode DEFAULT (N'edfi_v7'),
        api_base_url              NVARCHAR(500) NULL,
        oauth_token_url           NVARCHAR(500) NULL,
        school_year               INT           NOT NULL CONSTRAINT df_midatahub_settings_school_year DEFAULT (2026),
        lea_code                  NVARCHAR(32)  COLLATE Latin1_General_100_CI_AS NULL,
        client_id                 NVARCHAR(200) COLLATE Latin1_General_100_CI_AS NULL,
        client_secret_enc         NVARCHAR(MAX) NULL,
        publish_demographics      BIT           NOT NULL CONSTRAINT df_midatahub_settings_pub_demo DEFAULT (1),
        publish_rosters           BIT           NOT NULL CONSTRAINT df_midatahub_settings_pub_rosters DEFAULT (1),
        publish_attendance        BIT           NOT NULL CONSTRAINT df_midatahub_settings_pub_att DEFAULT (1),
        publish_grades            BIT           NOT NULL CONSTRAINT df_midatahub_settings_pub_grades DEFAULT (0),
        snackpack_enabled         BIT           NOT NULL CONSTRAINT df_midatahub_settings_snackpack DEFAULT (1),
        last_tested_at            DATETIME2(3)  NULL,
        last_test_status          NVARCHAR(32)  COLLATE Latin1_General_100_CI_AS NULL,
        last_test_message         NVARCHAR(500) NULL,
        last_published_at         DATETIME2(3)  NULL,
        last_publish_summary_json NVARCHAR(MAX) NULL,
        created_at                DATETIME2(3)  NOT NULL CONSTRAINT df_midatahub_settings_created_at DEFAULT SYSUTCDATETIME(),
        updated_at                DATETIME2(3)  NOT NULL CONSTRAINT df_midatahub_settings_updated_at DEFAULT SYSUTCDATETIME(),
        CONSTRAINT pk_midatahub_settings PRIMARY KEY (id),
        CONSTRAINT ck_midatahub_settings_singleton CHECK (id = 1),
        CONSTRAINT ck_midatahub_settings_api_mode CHECK (api_mode IN (N'edfi_v7', N'sandbox')),
        CONSTRAINT ck_midatahub_settings_school_year CHECK (school_year BETWEEN 2020 AND 2100),
        CONSTRAINT ck_midatahub_settings_last_pub_json CHECK (
            last_publish_summary_json IS NULL OR ISJSON(last_publish_summary_json) = 1
        )
    );
END;
GO

IF NOT EXISTS (SELECT 1 FROM dbo.midatahub_settings WHERE id = 1)
BEGIN
    INSERT INTO dbo.midatahub_settings (
        id, enabled, api_mode, school_year,
        publish_demographics, publish_rosters, publish_attendance, publish_grades, snackpack_enabled
    )
    VALUES (1, 0, N'edfi_v7', 2026, 1, 1, 1, 0, 1);
END;
GO

-- ---- C. Append-Only MiDataHub Publish Run History -------------------------------------------------------

IF OBJECT_ID(N'dbo.midatahub_publish_runs', N'U') IS NULL
BEGIN
    CREATE TABLE dbo.midatahub_publish_runs (
        id                   BIGINT IDENTITY(1,1) NOT NULL,
        run_kind             NVARCHAR(32)         COLLATE Latin1_General_100_CI_AS NOT NULL,
        api_mode             NVARCHAR(32)         COLLATE Latin1_General_100_CI_AS NOT NULL,
        triggered_by_user_id BIGINT               NULL,
        status               NVARCHAR(32)         COLLATE Latin1_General_100_CI_AS NOT NULL,
        schools_pushed       INT                  NOT NULL CONSTRAINT df_midatahub_runs_schools DEFAULT (0),
        students_pushed      INT                  NOT NULL CONSTRAINT df_midatahub_runs_students DEFAULT (0),
        staff_pushed         INT                  NOT NULL CONSTRAINT df_midatahub_runs_staff DEFAULT (0),
        sections_pushed      INT                  NOT NULL CONSTRAINT df_midatahub_runs_sections DEFAULT (0),
        enrollments_pushed   INT                  NOT NULL CONSTRAINT df_midatahub_runs_enrollments DEFAULT (0),
        attendance_pushed    INT                  NOT NULL CONSTRAINT df_midatahub_runs_attendance DEFAULT (0),
        grades_pushed        INT                  NOT NULL CONSTRAINT df_midatahub_runs_grades DEFAULT (0),
        warning_count        INT                  NOT NULL CONSTRAINT df_midatahub_runs_warnings DEFAULT (0),
        error_count          INT                  NOT NULL CONSTRAINT df_midatahub_runs_errors DEFAULT (0),
        summary_json         NVARCHAR(MAX)        NULL,
        error_message        NVARCHAR(1000)       NULL,
        duration_ms          BIGINT               NOT NULL CONSTRAINT df_midatahub_runs_duration DEFAULT (0),
        started_at           DATETIME2(3)         NOT NULL CONSTRAINT df_midatahub_runs_started_at DEFAULT SYSUTCDATETIME(),
        finished_at          DATETIME2(3)         NULL,
        CONSTRAINT pk_midatahub_publish_runs PRIMARY KEY (id),
        CONSTRAINT fk_midatahub_runs_triggered_by FOREIGN KEY (triggered_by_user_id)
            REFERENCES dbo.users (id) ON DELETE NO ACTION,
        CONSTRAINT ck_midatahub_runs_run_kind CHECK (run_kind IN (N'test', N'dry_run', N'publish', N'snackpack_lookup')),
        CONSTRAINT ck_midatahub_runs_api_mode CHECK (api_mode IN (N'edfi_v7', N'sandbox')),
        CONSTRAINT ck_midatahub_runs_status CHECK (status IN (N'ok', N'warning', N'failed')),
        CONSTRAINT ck_midatahub_runs_counts CHECK (
            schools_pushed >= 0
            AND students_pushed >= 0
            AND staff_pushed >= 0
            AND sections_pushed >= 0
            AND enrollments_pushed >= 0
            AND attendance_pushed >= 0
            AND grades_pushed >= 0
            AND warning_count >= 0
            AND error_count >= 0
            AND duration_ms >= 0
        ),
        CONSTRAINT ck_midatahub_runs_summary_json CHECK (summary_json IS NULL OR ISJSON(summary_json) = 1)
    );
END;
GO

IF NOT EXISTS (
    SELECT 1
    FROM sys.indexes
    WHERE name = N'ix_midatahub_runs_started'
      AND object_id = OBJECT_ID(N'dbo.midatahub_publish_runs')
)
BEGIN
    CREATE INDEX ix_midatahub_runs_started
        ON dbo.midatahub_publish_runs (started_at DESC, id DESC);
END;
GO

-- ---- D. FERPA-Audited Michigan Snack-Pack Transfer Mobility Lookups -------------------------------------

IF OBJECT_ID(N'dbo.midatahub_snackpack_imports', N'U') IS NULL
BEGIN
    CREATE TABLE dbo.midatahub_snackpack_imports (
        id                   BIGINT IDENTITY(1,1) NOT NULL,
        uic                  NVARCHAR(16)         COLLATE Latin1_General_100_CI_AS NOT NULL,
        student_id           BIGINT               NULL,
        source_lea_code      NVARCHAR(32)         COLLATE Latin1_General_100_CI_AS NULL,
        source_district_name NVARCHAR(200)        NULL,
        source_school_name   NVARCHAR(200)        NULL,
        api_mode             NVARCHAR(32)         COLLATE Latin1_General_100_CI_AS NOT NULL,
        payload_summary_json NVARCHAR(MAX)        NULL,
        imported_by_user_id  BIGINT               NOT NULL,
        imported_at          DATETIME2(3)         NOT NULL CONSTRAINT df_midatahub_snackpack_imported_at DEFAULT SYSUTCDATETIME(),
        CONSTRAINT pk_midatahub_snackpack_imports PRIMARY KEY (id),
        CONSTRAINT fk_midatahub_snackpack_student FOREIGN KEY (student_id)
            REFERENCES dbo.students (id) ON DELETE NO ACTION,
        CONSTRAINT fk_midatahub_snackpack_imported_by FOREIGN KEY (imported_by_user_id)
            REFERENCES dbo.users (id) ON DELETE NO ACTION,
        CONSTRAINT ck_midatahub_snackpack_api_mode CHECK (api_mode IN (N'edfi_v7', N'sandbox')),
        CONSTRAINT ck_midatahub_snackpack_uic_nonblank CHECK (LEN(LTRIM(RTRIM(uic))) > 0),
        CONSTRAINT ck_midatahub_snackpack_payload_json CHECK (
            payload_summary_json IS NULL OR ISJSON(payload_summary_json) = 1
        )
    );
END;
GO

IF NOT EXISTS (
    SELECT 1
    FROM sys.indexes
    WHERE name = N'ix_midatahub_snackpack_uic'
      AND object_id = OBJECT_ID(N'dbo.midatahub_snackpack_imports')
)
BEGIN
    CREATE INDEX ix_midatahub_snackpack_uic
        ON dbo.midatahub_snackpack_imports (uic, imported_at DESC);
END;
GO

-- ---- E. Set-Based dbo.record_changes Audit Triggers -----------------------------------------------------

CREATE OR ALTER TRIGGER dbo.trg_midatahub_settings_record_changes
ON dbo.midatahub_settings
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;

    INSERT INTO dbo.record_changes
        (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'midatahub_settings',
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
        (N'api_mode',
            CAST(d.api_mode AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.api_mode AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'api_base_url',
            CAST(d.api_base_url AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.api_base_url AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'oauth_token_url',
            CAST(d.oauth_token_url AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.oauth_token_url AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'school_year',
            CAST(d.school_year AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.school_year AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'lea_code',
            CAST(d.lea_code AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.lea_code AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'client_id',
            CAST(d.client_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.client_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'client_secret_sha256',
            CASE WHEN d.client_secret_enc IS NULL THEN NULL ELSE CONVERT(NVARCHAR(64), HASHBYTES('SHA2_256', d.client_secret_enc), 2) END COLLATE Latin1_General_100_BIN2,
            CASE WHEN i.client_secret_enc IS NULL THEN NULL ELSE CONVERT(NVARCHAR(64), HASHBYTES('SHA2_256', i.client_secret_enc), 2) END COLLATE Latin1_General_100_BIN2),
        (N'publish_demographics',
            CAST(d.publish_demographics AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.publish_demographics AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'publish_rosters',
            CAST(d.publish_rosters AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.publish_rosters AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'publish_attendance',
            CAST(d.publish_attendance AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.publish_attendance AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'publish_grades',
            CAST(d.publish_grades AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.publish_grades AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'snackpack_enabled',
            CAST(d.snackpack_enabled AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.snackpack_enabled AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'last_test_status',
            CAST(d.last_test_status AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.last_test_status AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'last_test_message',
            CAST(d.last_test_message AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.last_test_message AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2)
    ) AS c (column_name, old_value, new_value)
    WHERE (c.old_value IS NULL AND c.new_value IS NOT NULL)
       OR (c.old_value IS NOT NULL AND c.new_value IS NULL)
       OR c.old_value <> c.new_value
       OR DATALENGTH(c.old_value) <> DATALENGTH(c.new_value);
END;
GO

CREATE OR ALTER TRIGGER dbo.trg_midatahub_snackpack_imports_record_changes
ON dbo.midatahub_snackpack_imports
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;

    INSERT INTO dbo.record_changes
        (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'midatahub_snackpack_imports',
        CAST(COALESCE(i.id, d.id) AS BIGINT),
        CASE WHEN d.id IS NULL THEN 'INSERT' WHEN i.id IS NULL THEN 'DELETE' ELSE 'UPDATE' END,
        c.column_name,
        c.old_value,
        c.new_value,
        TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_actor_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
    FROM inserted AS i
    FULL OUTER JOIN deleted AS d ON d.id = i.id
    CROSS APPLY (VALUES
        (N'uic',
            CAST(d.uic AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.uic AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'student_id',
            CAST(d.student_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.student_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'source_lea_code',
            CAST(d.source_lea_code AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.source_lea_code AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'source_district_name',
            CAST(d.source_district_name AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.source_district_name AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'source_school_name',
            CAST(d.source_school_name AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.source_school_name AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'api_mode',
            CAST(d.api_mode AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.api_mode AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'imported_by_user_id',
            CAST(d.imported_by_user_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.imported_by_user_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2)
    ) AS c (column_name, old_value, new_value)
    WHERE (c.old_value IS NULL AND c.new_value IS NOT NULL)
       OR (c.old_value IS NOT NULL AND c.new_value IS NULL)
       OR c.old_value <> c.new_value
       OR DATALENGTH(c.old_value) <> DATALENGTH(c.new_value);
END;
GO

-- ---- F. Explicit sis_query Denials on All 3 New Base Tables ---------------------------------------------

DENY SELECT, INSERT, UPDATE, DELETE ON dbo.midatahub_settings TO sis_query;
DENY SELECT, INSERT, UPDATE, DELETE ON dbo.midatahub_publish_runs TO sis_query;
DENY SELECT, INSERT, UPDATE, DELETE ON dbo.midatahub_snackpack_imports TO sis_query;
GO
