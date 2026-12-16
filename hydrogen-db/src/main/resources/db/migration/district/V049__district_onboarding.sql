-- District database: District Onboarding Launchpad, Import Jobs, Mapping Profiles & Sandbox Mode (V049).
--
-- District Onboarding Track O1:
--   * Dual-seeds permission district.onboarding_manage (sort_order = 2260, default district_admin)
--     into BOTH dbo.permissions.default_role_keys and dbo.role_permissions using COLLATE DATABASE_DEFAULT.
--   * Creates 5 base tables with ON DELETE NO ACTION on every foreign key (zero cascades):
--       1. dbo.district_onboarding_state   (singleton id = 1, idempotently seeded)
--       2. dbo.onboarding_mapping_profiles (reusable column mappings per import kind)
--       3. dbo.onboarding_import_jobs      (staged and committed legacy import runs)
--       4. dbo.onboarding_import_errors    (row-level validation errors and warnings per job)
--       5. dbo.onboarding_external_ids     (idempotent external-to-internal entity ID ledger, including sandbox: tags)
--   * Adds set-based dbo.record_changes audit triggers on all 5 new tables (Latin1_General_100_BIN2 +
--     DATALENGTH + SESSION_CONTEXT(N'sis_actor_user_id')).
--   * Explicitly DENYs SELECT, INSERT, UPDATE, DELETE on all 5 new tables to sis_query.
--
-- Strict SQL Server & Hydrogen invariants:
--   * BIGINT IDENTITY(1,1) PKs on entity tables; TINYINT CHECK (id = 1) on singleton state table.
--   * DATETIME2(3) UTC timestamps; exact numeric types only (zero FLOAT/REAL).
--   * ON DELETE NO ACTION on every foreign key; zero database RLS policies.

-- ---- A. Permissions (sort_order = 2260, band 2260-2270; dual-synced) -----------------------------------

INSERT INTO dbo.permissions (permission_key, area, label, description, sensitive, default_role_keys, sort_order)
SELECT v.permission_key, v.area, v.label, v.description, v.sensitive, v.default_role_keys, v.sort_order
FROM (VALUES
    (N'district.onboarding_manage', N'Staff & district', N'Manage district onboarding & launch',
     N'Use the District Launchpad, import legacy rosters, manage sandbox mode, and sign off on district launch.',
     0, N'district_admin', 2260)
) AS v (permission_key, area, label, description, sensitive, default_role_keys, sort_order)
WHERE NOT EXISTS (
    SELECT 1 FROM dbo.permissions AS p WHERE p.permission_key = v.permission_key
);

UPDATE p
SET p.default_role_keys = v.default_role_keys
FROM dbo.permissions AS p
JOIN (VALUES
    (N'district.onboarding_manage', N'district_admin')
) AS v (permission_key, default_role_keys) ON v.permission_key = p.permission_key
WHERE p.default_role_keys <> v.default_role_keys;

INSERT INTO dbo.role_permissions (role_id, permission_key)
SELECT r.id, p.permission_key
FROM dbo.permissions AS p
CROSS APPLY STRING_SPLIT(p.default_role_keys, N',') AS d
JOIN dbo.roles AS r
    ON r.role_key COLLATE DATABASE_DEFAULT = LTRIM(RTRIM(d.value)) COLLATE DATABASE_DEFAULT
WHERE p.sort_order BETWEEN 2260 AND 2270
  AND NOT EXISTS (
      SELECT 1 FROM dbo.role_permissions AS rp
      WHERE rp.role_id = r.id AND rp.permission_key = p.permission_key
  );
GO

-- ---- B. Base Tables (ON DELETE NO ACTION everywhere; exact numerics only) ------------------------------

-- 1. Singleton district onboarding state & go-live handoff record (id = 1)
CREATE TABLE dbo.district_onboarding_state (
    id                    TINYINT       NOT NULL CONSTRAINT df_dos_id DEFAULT 1,
    status                NVARCHAR(24)  NOT NULL CONSTRAINT df_dos_status DEFAULT N'in_setup',
    sandbox_mode          BIT           NOT NULL CONSTRAINT df_dos_sandbox DEFAULT 0,
    target_go_live_date   DATE          NULL,
    implementation_lead   NVARCHAR(120) NULL,
    handoff_notes         NVARCHAR(MAX) NULL,
    stage_overrides_json  NVARCHAR(MAX) NOT NULL CONSTRAINT df_dos_overrides DEFAULT N'{}',
    launched_at           DATETIME2(3)  NULL,
    launched_by_user_id   BIGINT        NULL,
    updated_by_user_id    BIGINT        NULL,
    updated_at            DATETIME2(3)  NOT NULL CONSTRAINT df_dos_updated DEFAULT SYSUTCDATETIME(),
    CONSTRAINT pk_district_onboarding_state PRIMARY KEY (id),
    CONSTRAINT ck_dos_singleton CHECK (id = 1),
    CONSTRAINT ck_dos_status CHECK (status IN (N'in_setup', N'ready_for_launch', N'live')),
    CONSTRAINT ck_dos_overrides_json CHECK (ISJSON(stage_overrides_json) = 1),
    CONSTRAINT fk_dos_launched_by FOREIGN KEY (launched_by_user_id)
        REFERENCES dbo.users (id) ON DELETE NO ACTION,
    CONSTRAINT fk_dos_updated_by FOREIGN KEY (updated_by_user_id)
        REFERENCES dbo.users (id) ON DELETE NO ACTION
);

IF NOT EXISTS (SELECT 1 FROM dbo.district_onboarding_state WHERE id = 1)
    INSERT INTO dbo.district_onboarding_state (id) VALUES (1);

-- 2. Saved column-mapping profiles per legacy import format
CREATE TABLE dbo.onboarding_mapping_profiles (
    id                  BIGINT IDENTITY(1,1) NOT NULL,
    profile_name        NVARCHAR(120)        NOT NULL,
    import_kind         NVARCHAR(32)         NOT NULL,
    column_map_json     NVARCHAR(MAX)        NOT NULL CONSTRAINT df_omp_map DEFAULT N'{}',
    created_by_user_id  BIGINT               NOT NULL,
    created_at          DATETIME2(3)         NOT NULL CONSTRAINT df_omp_created DEFAULT SYSUTCDATETIME(),
    updated_at          DATETIME2(3)         NOT NULL CONSTRAINT df_omp_updated DEFAULT SYSUTCDATETIME(),
    CONSTRAINT pk_onboarding_mapping_profiles PRIMARY KEY (id),
    CONSTRAINT ck_omp_kind CHECK (import_kind IN (
        N'oneroster_zip', N'msds_xml', N'csv_schools', N'csv_staff',
        N'csv_students', N'csv_guardians', N'csv_schedules'
    )),
    CONSTRAINT ck_omp_name_nonblank CHECK (LEN(LTRIM(RTRIM(profile_name))) > 0),
    CONSTRAINT ck_omp_map_json CHECK (ISJSON(column_map_json) = 1),
    CONSTRAINT fk_omp_created_by FOREIGN KEY (created_by_user_id)
        REFERENCES dbo.users (id) ON DELETE NO ACTION
);

CREATE UNIQUE INDEX uq_onboarding_mapping_profiles_kind_name
    ON dbo.onboarding_mapping_profiles (import_kind, profile_name);

-- 3. Staged and committed onboarding import jobs
CREATE TABLE dbo.onboarding_import_jobs (
    id                   BIGINT IDENTITY(1,1) NOT NULL,
    import_kind          NVARCHAR(32)         NOT NULL,
    mapping_profile_id   BIGINT               NULL,
    file_name            NVARCHAR(260)        NOT NULL,
    file_sha256          CHAR(64)             NOT NULL,
    status               NVARCHAR(20)         NOT NULL CONSTRAINT df_oij_status DEFAULT N'mapping',
    total_rows           INT                  NOT NULL CONSTRAINT df_oij_total DEFAULT 0,
    create_count         INT                  NOT NULL CONSTRAINT df_oij_create DEFAULT 0,
    update_count         INT                  NOT NULL CONSTRAINT df_oij_update DEFAULT 0,
    skip_count           INT                  NOT NULL CONSTRAINT df_oij_skip DEFAULT 0,
    error_count          INT                  NOT NULL CONSTRAINT df_oij_err DEFAULT 0,
    raw_headers_json     NVARCHAR(MAX)        NULL,
    sample_rows_json     NVARCHAR(MAX)        NULL,
    column_map_json      NVARCHAR(MAX)        NULL,
    staged_payload_json  NVARCHAR(MAX)        NULL,
    summary_json         NVARCHAR(MAX)        NULL,
    created_by_user_id   BIGINT               NOT NULL,
    committed_by_user_id BIGINT               NULL,
    created_at           DATETIME2(3)         NOT NULL CONSTRAINT df_oij_created DEFAULT SYSUTCDATETIME(),
    committed_at         DATETIME2(3)         NULL,
    CONSTRAINT pk_onboarding_import_jobs PRIMARY KEY (id),
    CONSTRAINT ck_oij_kind CHECK (import_kind IN (
        N'oneroster_zip', N'msds_xml', N'csv_schools', N'csv_staff',
        N'csv_students', N'csv_guardians', N'csv_schedules'
    )),
    CONSTRAINT ck_oij_status CHECK (status IN (N'mapping', N'staged', N'committed', N'failed', N'discarded')),
    CONSTRAINT ck_oij_counts CHECK (
        total_rows >= 0 AND create_count >= 0 AND update_count >= 0 AND skip_count >= 0 AND error_count >= 0
    ),
    CONSTRAINT fk_oij_mapping_profile FOREIGN KEY (mapping_profile_id)
        REFERENCES dbo.onboarding_mapping_profiles (id) ON DELETE NO ACTION,
    CONSTRAINT fk_oij_created_by FOREIGN KEY (created_by_user_id)
        REFERENCES dbo.users (id) ON DELETE NO ACTION,
    CONSTRAINT fk_oij_committed_by FOREIGN KEY (committed_by_user_id)
        REFERENCES dbo.users (id) ON DELETE NO ACTION
);

CREATE INDEX ix_onboarding_import_jobs_status_created
    ON dbo.onboarding_import_jobs (status, created_at DESC, id DESC);

-- 4. Row-level validation errors and warnings per import job
CREATE TABLE dbo.onboarding_import_errors (
    id           BIGINT IDENTITY(1,1) NOT NULL,
    job_id       BIGINT               NOT NULL,
    source_file  NVARCHAR(120)        NOT NULL,
    row_number   INT                  NOT NULL,
    severity     NVARCHAR(16)         NOT NULL,
    field_name   NVARCHAR(80)         NULL,
    message      NVARCHAR(400)        NOT NULL,
    CONSTRAINT pk_onboarding_import_errors PRIMARY KEY (id),
    CONSTRAINT ck_oie_sev CHECK (severity IN (N'error', N'warning')),
    CONSTRAINT fk_oie_job FOREIGN KEY (job_id)
        REFERENCES dbo.onboarding_import_jobs (id) ON DELETE NO ACTION
);

CREATE INDEX ix_onboarding_import_errors_job
    ON dbo.onboarding_import_errors (job_id, row_number);

-- 5. External-to-internal entity ID ledger (idempotent re-imports and sandbox: record tracking)
CREATE TABLE dbo.onboarding_external_ids (
    id           BIGINT IDENTITY(1,1) NOT NULL,
    entity_type  NVARCHAR(32)         NOT NULL,
    external_id  NVARCHAR(160)        NOT NULL,
    internal_id  BIGINT               NOT NULL,
    created_at   DATETIME2(3)         NOT NULL CONSTRAINT df_oei_created DEFAULT SYSUTCDATETIME(),
    updated_at   DATETIME2(3)         NOT NULL CONSTRAINT df_oei_updated DEFAULT SYSUTCDATETIME(),
    CONSTRAINT pk_onboarding_external_ids PRIMARY KEY (id),
    CONSTRAINT uq_onboarding_external_ids_type_ext UNIQUE (entity_type, external_id),
    CONSTRAINT ck_oei_entity_type_nonblank CHECK (LEN(LTRIM(RTRIM(entity_type))) > 0),
    CONSTRAINT ck_oei_external_id_nonblank CHECK (LEN(LTRIM(RTRIM(external_id))) > 0)
);

CREATE INDEX ix_onboarding_external_ids_internal
    ON dbo.onboarding_external_ids (entity_type, internal_id);
GO

-- ---- C. Set-Based dbo.record_changes Audit Triggers ----------------------------------------------------

CREATE OR ALTER TRIGGER dbo.trg_district_onboarding_state_record_changes
ON dbo.district_onboarding_state
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;

    INSERT INTO dbo.record_changes
        (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'district_onboarding_state',
        CAST(COALESCE(i.id, d.id) AS BIGINT),
        CASE WHEN d.id IS NULL THEN 'INSERT' WHEN i.id IS NULL THEN 'DELETE' ELSE 'UPDATE' END,
        c.column_name,
        c.old_value,
        c.new_value,
        TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_actor_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
    FROM inserted AS i
    FULL OUTER JOIN deleted AS d ON d.id = i.id
    CROSS APPLY (VALUES
        (N'status',
            CAST(d.status AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.status AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'sandbox_mode',
            CAST(d.sandbox_mode AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.sandbox_mode AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'target_go_live_date',
            CAST(d.target_go_live_date AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.target_go_live_date AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'implementation_lead',
            CAST(d.implementation_lead AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.implementation_lead AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'handoff_notes',
            CAST(d.handoff_notes AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.handoff_notes AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'stage_overrides_json',
            CAST(d.stage_overrides_json AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.stage_overrides_json AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'launched_at',
            CAST(d.launched_at AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.launched_at AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'launched_by_user_id',
            CAST(d.launched_by_user_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.launched_by_user_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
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

CREATE OR ALTER TRIGGER dbo.trg_onboarding_mapping_profiles_record_changes
ON dbo.onboarding_mapping_profiles
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;

    INSERT INTO dbo.record_changes
        (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'onboarding_mapping_profiles',
        CAST(COALESCE(i.id, d.id) AS BIGINT),
        CASE WHEN d.id IS NULL THEN 'INSERT' WHEN i.id IS NULL THEN 'DELETE' ELSE 'UPDATE' END,
        c.column_name,
        c.old_value,
        c.new_value,
        TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_actor_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
    FROM inserted AS i
    FULL OUTER JOIN deleted AS d ON d.id = i.id
    CROSS APPLY (VALUES
        (N'profile_name',
            CAST(d.profile_name AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.profile_name AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'import_kind',
            CAST(d.import_kind AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.import_kind AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'column_map_json',
            CAST(d.column_map_json AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.column_map_json AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'created_by_user_id',
            CAST(d.created_by_user_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.created_by_user_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2)
    ) AS c (column_name, old_value, new_value)
    WHERE (c.old_value IS NULL AND c.new_value IS NOT NULL)
       OR (c.old_value IS NOT NULL AND c.new_value IS NULL)
       OR c.old_value <> c.new_value
       OR DATALENGTH(c.old_value) <> DATALENGTH(c.new_value);
END;
GO

-- Omits staged_payload_json and sample_rows_json from audit diffs to avoid duplicating bulk PII rows.
CREATE OR ALTER TRIGGER dbo.trg_onboarding_import_jobs_record_changes
ON dbo.onboarding_import_jobs
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;

    INSERT INTO dbo.record_changes
        (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'onboarding_import_jobs',
        CAST(COALESCE(i.id, d.id) AS BIGINT),
        CASE WHEN d.id IS NULL THEN 'INSERT' WHEN i.id IS NULL THEN 'DELETE' ELSE 'UPDATE' END,
        c.column_name,
        c.old_value,
        c.new_value,
        TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_actor_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
    FROM inserted AS i
    FULL OUTER JOIN deleted AS d ON d.id = i.id
    CROSS APPLY (VALUES
        (N'import_kind',
            CAST(d.import_kind AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.import_kind AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'mapping_profile_id',
            CAST(d.mapping_profile_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.mapping_profile_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'file_name',
            CAST(d.file_name AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.file_name AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'file_sha256',
            CAST(d.file_sha256 AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.file_sha256 AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'status',
            CAST(d.status AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.status AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'total_rows',
            CAST(d.total_rows AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.total_rows AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'create_count',
            CAST(d.create_count AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.create_count AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'update_count',
            CAST(d.update_count AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.update_count AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'skip_count',
            CAST(d.skip_count AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.skip_count AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'error_count',
            CAST(d.error_count AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.error_count AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'created_by_user_id',
            CAST(d.created_by_user_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.created_by_user_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'committed_by_user_id',
            CAST(d.committed_by_user_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.committed_by_user_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'committed_at',
            CAST(d.committed_at AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.committed_at AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2)
    ) AS c (column_name, old_value, new_value)
    WHERE (c.old_value IS NULL AND c.new_value IS NOT NULL)
       OR (c.old_value IS NOT NULL AND c.new_value IS NULL)
       OR c.old_value <> c.new_value
       OR DATALENGTH(c.old_value) <> DATALENGTH(c.new_value);
END;
GO

CREATE OR ALTER TRIGGER dbo.trg_onboarding_import_errors_record_changes
ON dbo.onboarding_import_errors
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;

    INSERT INTO dbo.record_changes
        (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'onboarding_import_errors',
        CAST(COALESCE(i.id, d.id) AS BIGINT),
        CASE WHEN d.id IS NULL THEN 'INSERT' WHEN i.id IS NULL THEN 'DELETE' ELSE 'UPDATE' END,
        c.column_name,
        c.old_value,
        c.new_value,
        TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_actor_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
    FROM inserted AS i
    FULL OUTER JOIN deleted AS d ON d.id = i.id
    CROSS APPLY (VALUES
        (N'job_id',
            CAST(d.job_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.job_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'source_file',
            CAST(d.source_file AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.source_file AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'row_number',
            CAST(d.row_number AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.row_number AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'severity',
            CAST(d.severity AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.severity AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'field_name',
            CAST(d.field_name AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.field_name AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'message',
            CAST(d.message AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.message AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2)
    ) AS c (column_name, old_value, new_value)
    WHERE (c.old_value IS NULL AND c.new_value IS NOT NULL)
       OR (c.old_value IS NOT NULL AND c.new_value IS NULL)
       OR c.old_value <> c.new_value
       OR DATALENGTH(c.old_value) <> DATALENGTH(c.new_value);
END;
GO

CREATE OR ALTER TRIGGER dbo.trg_onboarding_external_ids_record_changes
ON dbo.onboarding_external_ids
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;

    INSERT INTO dbo.record_changes
        (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'onboarding_external_ids',
        CAST(COALESCE(i.id, d.id) AS BIGINT),
        CASE WHEN d.id IS NULL THEN 'INSERT' WHEN i.id IS NULL THEN 'DELETE' ELSE 'UPDATE' END,
        c.column_name,
        c.old_value,
        c.new_value,
        TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_actor_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
    FROM inserted AS i
    FULL OUTER JOIN deleted AS d ON d.id = i.id
    CROSS APPLY (VALUES
        (N'entity_type',
            CAST(d.entity_type AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.entity_type AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'external_id',
            CAST(d.external_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.external_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'internal_id',
            CAST(d.internal_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.internal_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2)
    ) AS c (column_name, old_value, new_value)
    WHERE (c.old_value IS NULL AND c.new_value IS NOT NULL)
       OR (c.old_value IS NOT NULL AND c.new_value IS NULL)
       OR c.old_value <> c.new_value
       OR DATALENGTH(c.old_value) <> DATALENGTH(c.new_value);
END;
GO

-- ---- D. Explicit sis_query Denials ---------------------------------------------------------------------

DENY SELECT, INSERT, UPDATE, DELETE ON dbo.district_onboarding_state TO sis_query;
DENY SELECT, INSERT, UPDATE, DELETE ON dbo.onboarding_mapping_profiles TO sis_query;
DENY SELECT, INSERT, UPDATE, DELETE ON dbo.onboarding_import_jobs TO sis_query;
DENY SELECT, INSERT, UPDATE, DELETE ON dbo.onboarding_import_errors TO sis_query;
DENY SELECT, INSERT, UPDATE, DELETE ON dbo.onboarding_external_ids TO sis_query;
GO
