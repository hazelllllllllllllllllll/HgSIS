-- District database: Outbound Rostering — OneRoster 1.1/1.2 REST, Writable Gradebook,
-- and Clever 5-File CSV Export (V080).
--
-- Wave 1 Track 1A:
--   * Dual-seeds permission rostering.manage (area = N'Integrations', sort_order = 2830,
--     sensitive = 1, default_role_keys = N'district_admin,it_technician') into BOTH
--     dbo.permissions and dbo.role_permissions using COLLATE DATABASE_DEFAULT.
--   * Creates 4 base tables (none prefixed integration_*):
--       1. dbo.rostering_oauth_clients   — OAuth2 client_credentials clients (SHA-256 secret hash only)
--       2. dbo.rostering_access_tokens   — Short-lived opaque Bearer tokens (SHA-256 token hash only)
--       3. dbo.oneroster_line_item_links — External OneRoster sourcedId <-> dbo.assignments mapping
--       4. dbo.rostering_export_runs     — Append-only CSV/ZIP export audit ledger
--   * Adds append-only immutability trigger dbo.trg_rostering_export_runs_immutable (THROW 52080).
--   * Adds set-based dbo.record_changes triggers on dbo.rostering_oauth_clients and
--     dbo.oneroster_line_item_links (hashes only, never plaintext secrets).
--   * Explicitly DENYs SELECT, INSERT, UPDATE, DELETE on all 4 tables to sis_query.
--
-- Strict SQL Server invariants:
--   * Exact numeric types only (INT, BIGINT, DECIMAL(8,2), BIT; zero FLOAT / REAL).
--   * NVARCHAR, DATETIME2(3) UTC timestamps (SYSUTCDATETIME()), COLLATE DATABASE_DEFAULT,
--     ISJSON(...) = 1 on every JSON column, ON DELETE NO ACTION on every FK (zero CASCADE / SET NULL).

-- ---- A. Permission Dual-Sync (sort_order = 2830; COLLATE DATABASE_DEFAULT) ------------------------------

INSERT INTO dbo.permissions (permission_key, area, label, description, sensitive, default_role_keys, sort_order)
SELECT v.permission_key, v.area, v.label, v.description, v.sensitive, v.default_role_keys, v.sort_order
FROM (VALUES
    (N'rostering.manage', N'Integrations', N'OneRoster + Clever rostering',
     N'Manage outbound OneRoster 1.1 and 1.2 OAuth2 API clients, writable gradebook access, and OneRoster or Clever CSV export bundles.',
     1, N'district_admin,it_technician', 2830)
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
    (N'rostering.manage', N'district_admin,it_technician')
) AS v (permission_key, default_role_keys)
    ON v.permission_key COLLATE DATABASE_DEFAULT = p.permission_key COLLATE DATABASE_DEFAULT
WHERE p.default_role_keys COLLATE DATABASE_DEFAULT <> v.default_role_keys COLLATE DATABASE_DEFAULT;

INSERT INTO dbo.role_permissions (role_id, permission_key)
SELECT r.id, p.permission_key
FROM dbo.permissions AS p
CROSS APPLY STRING_SPLIT(p.default_role_keys, N',') AS d
JOIN dbo.roles AS r
    ON r.role_key COLLATE DATABASE_DEFAULT = LTRIM(RTRIM(d.value)) COLLATE DATABASE_DEFAULT
WHERE p.sort_order = 2830
  AND NOT EXISTS (
      SELECT 1
      FROM dbo.role_permissions AS rp
      WHERE rp.role_id = r.id
        AND rp.permission_key COLLATE DATABASE_DEFAULT = p.permission_key COLLATE DATABASE_DEFAULT
  );
GO

-- ---- B. Outbound Rostering OAuth2 Clients & Access Tokens -----------------------------------------------

IF OBJECT_ID(N'dbo.rostering_oauth_clients', N'U') IS NULL
BEGIN
    CREATE TABLE dbo.rostering_oauth_clients (
        id                     BIGINT IDENTITY(1,1) NOT NULL,
        client_id              NVARCHAR(80)   COLLATE Latin1_General_100_CI_AS NOT NULL,
        name                   NVARCHAR(160)  NOT NULL,
        secret_hash_sha256     NVARCHAR(64)   COLLATE Latin1_General_100_CI_AS NOT NULL,
        allowed_scopes         NVARCHAR(1000) NOT NULL,
        oneroster_version      NVARCHAR(8)    NOT NULL CONSTRAINT df_rostering_oauth_clients_version DEFAULT N'both',
        school_scope_ids_json  NVARCHAR(MAX)  NOT NULL CONSTRAINT df_rostering_oauth_clients_schools DEFAULT N'[]',
        active                 BIT            NOT NULL CONSTRAINT df_rostering_oauth_clients_active DEFAULT 1,
        created_by_user_id     BIGINT         NULL,
        last_used_at           DATETIME2(3)   NULL,
        rotated_at             DATETIME2(3)   NULL,
        created_at             DATETIME2(3)   NOT NULL CONSTRAINT df_rostering_oauth_clients_created_at DEFAULT SYSUTCDATETIME(),
        updated_at             DATETIME2(3)   NOT NULL CONSTRAINT df_rostering_oauth_clients_updated_at DEFAULT SYSUTCDATETIME(),
        CONSTRAINT pk_rostering_oauth_clients PRIMARY KEY (id),
        CONSTRAINT uq_rostering_oauth_clients_client_id UNIQUE (client_id),
        CONSTRAINT fk_rostering_oauth_clients_created_by FOREIGN KEY (created_by_user_id)
            REFERENCES dbo.users (id) ON DELETE NO ACTION,
        CONSTRAINT ck_rostering_oauth_clients_name_not_blank CHECK (LEN(LTRIM(RTRIM(name))) > 0),
        CONSTRAINT ck_rostering_oauth_clients_secret_len CHECK (LEN(secret_hash_sha256) = 64),
        CONSTRAINT ck_rostering_oauth_clients_version CHECK (oneroster_version IN (N'1.1', N'1.2', N'both')),
        CONSTRAINT ck_rostering_oauth_clients_schools_json CHECK (ISJSON(school_scope_ids_json) = 1)
    );
END;
GO

IF OBJECT_ID(N'dbo.rostering_access_tokens', N'U') IS NULL
BEGIN
    CREATE TABLE dbo.rostering_access_tokens (
        id                 BIGINT IDENTITY(1,1) NOT NULL,
        client_pk_id       BIGINT         NOT NULL,
        token_hash_sha256  NVARCHAR(64)   COLLATE Latin1_General_100_CI_AS NOT NULL,
        scopes             NVARCHAR(1000) NOT NULL,
        expires_at         DATETIME2(3)   NOT NULL,
        revoked_at         DATETIME2(3)   NULL,
        created_at         DATETIME2(3)   NOT NULL CONSTRAINT df_rostering_access_tokens_created_at DEFAULT SYSUTCDATETIME(),
        CONSTRAINT pk_rostering_access_tokens PRIMARY KEY (id),
        CONSTRAINT uq_rostering_access_tokens_hash UNIQUE (token_hash_sha256),
        CONSTRAINT fk_rostering_access_tokens_client FOREIGN KEY (client_pk_id)
            REFERENCES dbo.rostering_oauth_clients (id) ON DELETE NO ACTION,
        CONSTRAINT ck_rostering_access_tokens_hash_len CHECK (LEN(token_hash_sha256) = 64)
    );
END;
GO

IF NOT EXISTS (
    SELECT 1 FROM sys.indexes
    WHERE name = N'ix_rostering_access_tokens_client_exp'
      AND object_id = OBJECT_ID(N'dbo.rostering_access_tokens')
)
BEGIN
    CREATE INDEX ix_rostering_access_tokens_client_exp
        ON dbo.rostering_access_tokens (client_pk_id, expires_at);
END;
GO

-- ---- C. OneRoster Writable Gradebook Line-Item Links ----------------------------------------------------

IF OBJECT_ID(N'dbo.oneroster_line_item_links', N'U') IS NULL
BEGIN
    CREATE TABLE dbo.oneroster_line_item_links (
        id                BIGINT IDENTITY(1,1) NOT NULL,
        sourced_id        NVARCHAR(128) COLLATE Latin1_General_100_CI_AS NOT NULL,
        assignment_id     BIGINT        NOT NULL,
        client_pk_id      BIGINT        NULL,
        result_value_min  DECIMAL(8,2)  NOT NULL CONSTRAINT df_oneroster_line_item_links_min DEFAULT 0.00,
        result_value_max  DECIMAL(8,2)  NOT NULL CONSTRAINT df_oneroster_line_item_links_max DEFAULT 100.00,
        created_at        DATETIME2(3)  NOT NULL CONSTRAINT df_oneroster_line_item_links_created_at DEFAULT SYSUTCDATETIME(),
        updated_at        DATETIME2(3)  NOT NULL CONSTRAINT df_oneroster_line_item_links_updated_at DEFAULT SYSUTCDATETIME(),
        CONSTRAINT pk_oneroster_line_item_links PRIMARY KEY (id),
        CONSTRAINT uq_oneroster_line_item_links_sourced_id UNIQUE (sourced_id),
        CONSTRAINT uq_oneroster_line_item_links_assignment_id UNIQUE (assignment_id),
        CONSTRAINT fk_oneroster_line_item_links_assignment FOREIGN KEY (assignment_id)
            REFERENCES dbo.assignments (id) ON DELETE NO ACTION,
        CONSTRAINT fk_oneroster_line_item_links_client FOREIGN KEY (client_pk_id)
            REFERENCES dbo.rostering_oauth_clients (id) ON DELETE NO ACTION,
        CONSTRAINT ck_oneroster_line_item_links_sourced_not_blank CHECK (LEN(LTRIM(RTRIM(sourced_id))) > 0),
        CONSTRAINT ck_oneroster_line_item_links_range CHECK (result_value_min >= 0.00 AND result_value_max >= result_value_min)
    );
END;
GO

-- ---- D. Append-Only Rostering CSV / ZIP Export Runs Audit Ledger ----------------------------------------

IF OBJECT_ID(N'dbo.rostering_export_runs', N'U') IS NULL
BEGIN
    CREATE TABLE dbo.rostering_export_runs (
        id              BIGINT IDENTITY(1,1) NOT NULL,
        export_format   NVARCHAR(32)  NOT NULL,
        trigger_source  NVARCHAR(24)  NOT NULL,
        actor_user_id   BIGINT        NULL,
        school_count    INT           NOT NULL,
        row_count       INT           NOT NULL,
        sha256_hex      NVARCHAR(64)  COLLATE Latin1_General_100_CI_AS NOT NULL,
        byte_size       BIGINT        NOT NULL,
        status          NVARCHAR(20)  NOT NULL,
        summary         NVARCHAR(600) NOT NULL,
        created_at      DATETIME2(3)  NOT NULL CONSTRAINT df_rostering_export_runs_created_at DEFAULT SYSUTCDATETIME(),
        CONSTRAINT pk_rostering_export_runs PRIMARY KEY (id),
        CONSTRAINT fk_rostering_export_runs_actor FOREIGN KEY (actor_user_id)
            REFERENCES dbo.users (id) ON DELETE NO ACTION,
        CONSTRAINT ck_rostering_export_runs_format CHECK (export_format IN (N'oneroster_1_1_csv', N'oneroster_1_2_csv', N'clever_5_file')),
        CONSTRAINT ck_rostering_export_runs_trigger CHECK (trigger_source IN (N'manual', N'scheduled')),
        CONSTRAINT ck_rostering_export_runs_school_count CHECK (school_count >= 0),
        CONSTRAINT ck_rostering_export_runs_row_count CHECK (row_count >= 0),
        CONSTRAINT ck_rostering_export_runs_byte_size CHECK (byte_size >= 0),
        CONSTRAINT ck_rostering_export_runs_status CHECK (status IN (N'succeeded', N'failed'))
    );
END;
GO

IF NOT EXISTS (
    SELECT 1 FROM sys.indexes
    WHERE name = N'ix_rostering_export_runs_created'
      AND object_id = OBJECT_ID(N'dbo.rostering_export_runs')
)
BEGIN
    CREATE INDEX ix_rostering_export_runs_created
        ON dbo.rostering_export_runs (created_at DESC);
END;
GO

-- ---- E. Append-Only Immutability Trigger on dbo.rostering_export_runs -----------------------------------

CREATE OR ALTER TRIGGER dbo.trg_rostering_export_runs_immutable
ON dbo.rostering_export_runs
AFTER UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;

    IF NOT EXISTS (SELECT 1 FROM deleted)
        RETURN;

    THROW 52080, N'rostering_export_runs is append-only.', 1;
END;
GO

-- ---- F. Set-Based dbo.record_changes Triggers (Never Plaintext Secrets) ---------------------------------

CREATE OR ALTER TRIGGER dbo.trg_rostering_oauth_clients_record_changes
ON dbo.rostering_oauth_clients
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;

    INSERT INTO dbo.record_changes
        (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'rostering_oauth_clients',
        CAST(COALESCE(i.id, d.id) AS BIGINT),
        CASE WHEN d.id IS NULL THEN 'INSERT' WHEN i.id IS NULL THEN 'DELETE' ELSE 'UPDATE' END,
        c.column_name,
        c.old_value,
        c.new_value,
        TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_actor_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
    FROM inserted AS i
    FULL OUTER JOIN deleted AS d ON d.id = i.id
    CROSS APPLY (VALUES
        (N'client_id',
            CAST(d.client_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.client_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'name',
            CAST(d.name AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.name AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'secret_hash_sha256',
            CAST(d.secret_hash_sha256 AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.secret_hash_sha256 AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'allowed_scopes',
            CAST(d.allowed_scopes AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.allowed_scopes AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'oneroster_version',
            CAST(d.oneroster_version AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.oneroster_version AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'school_scope_ids_json',
            CAST(d.school_scope_ids_json AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.school_scope_ids_json AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'active',
            CAST(d.active AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.active AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'created_by_user_id',
            CAST(d.created_by_user_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.created_by_user_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'rotated_at',
            CONVERT(NVARCHAR(4000), d.rotated_at, 126) COLLATE Latin1_General_100_BIN2,
            CONVERT(NVARCHAR(4000), i.rotated_at, 126) COLLATE Latin1_General_100_BIN2)
    ) AS c (column_name, old_value, new_value)
    WHERE (c.old_value IS NULL AND c.new_value IS NOT NULL)
       OR (c.old_value IS NOT NULL AND c.new_value IS NULL)
       OR c.old_value <> c.new_value
       OR DATALENGTH(c.old_value) <> DATALENGTH(c.new_value);
END;
GO

CREATE OR ALTER TRIGGER dbo.trg_oneroster_line_item_links_record_changes
ON dbo.oneroster_line_item_links
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;

    INSERT INTO dbo.record_changes
        (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'oneroster_line_item_links',
        CAST(COALESCE(i.id, d.id) AS BIGINT),
        CASE WHEN d.id IS NULL THEN 'INSERT' WHEN i.id IS NULL THEN 'DELETE' ELSE 'UPDATE' END,
        c.column_name,
        c.old_value,
        c.new_value,
        TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_actor_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
    FROM inserted AS i
    FULL OUTER JOIN deleted AS d ON d.id = i.id
    CROSS APPLY (VALUES
        (N'sourced_id',
            CAST(d.sourced_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.sourced_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'assignment_id',
            CAST(d.assignment_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.assignment_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'client_pk_id',
            CAST(d.client_pk_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.client_pk_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'result_value_min',
            CAST(d.result_value_min AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.result_value_min AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'result_value_max',
            CAST(d.result_value_max AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.result_value_max AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2)
    ) AS c (column_name, old_value, new_value)
    WHERE (c.old_value IS NULL AND c.new_value IS NOT NULL)
       OR (c.old_value IS NOT NULL AND c.new_value IS NULL)
       OR c.old_value <> c.new_value
       OR DATALENGTH(c.old_value) <> DATALENGTH(c.new_value);
END;
GO

-- ---- G. Explicit sis_query Denial on All 4 Outbound Rostering Tables ------------------------------------

IF DATABASE_PRINCIPAL_ID(N'sis_query') IS NOT NULL
BEGIN
    DENY SELECT, INSERT, UPDATE, DELETE ON dbo.rostering_oauth_clients TO sis_query;
    DENY SELECT, INSERT, UPDATE, DELETE ON dbo.rostering_access_tokens TO sis_query;
    DENY SELECT, INSERT, UPDATE, DELETE ON dbo.oneroster_line_item_links TO sis_query;
    DENY SELECT, INSERT, UPDATE, DELETE ON dbo.rostering_export_runs TO sis_query;
END;
GO
