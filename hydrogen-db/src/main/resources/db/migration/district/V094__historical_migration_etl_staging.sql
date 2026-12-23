-- District database: Historical Migration ETL Staging, Checksums & Rollback Ledger (V094).
--
-- Wave 7 Track 16A (T3-01):
--   * Dual-seeds permission district.migration_cutover_manage (area = N'administration',
--     sensitive = 1, sort_order = 3210) into BOTH dbo.permissions and dbo.role_permissions
--     using COLLATE DATABASE_DEFAULT.
--   * Creates 3 base tables:
--       1. dbo.migration_cutover_batches    -- Batch metadata, SHA-256 digests, status & reconciliation summary
--       2. dbo.migration_staged_rows        -- Parsed & validated staged rows with natural-key hashes & actions
--       3. dbo.migration_batch_applied_keys -- Ordered rollback ledger for deterministic batch reversal
--   * Set-based dbo.record_changes audit triggers on all 3 tables using Latin1_General_100_BIN2 + DATALENGTH
--     and SESSION_CONTEXT(N'sis_actor_user_id').
--   * Explicit DENY SELECT, INSERT, UPDATE, DELETE to sis_query on all 3 base tables.
--
-- Strict SQL Server & Hydrogen invariants:
--   * BIGINT IDENTITY(1,1) PKs; DATETIME2(3) UTC (SYSUTCDATETIME()); ON DELETE NO ACTION on every FK;
--     exact numeric types only (INT/BIGINT/BIT/DECIMAL -- zero approximate numeric types);
--     ISJSON(...) = 1 on every JSON column; COLLATE DATABASE_DEFAULT on cross-table string comparisons;
--     zero DB-level RLS security policies.

-- ---- A. Permission Dual-Seed (sort_order = 3210) -------------------------------------------------------

INSERT INTO dbo.permissions (permission_key, area, label, description, sensitive, default_role_keys, sort_order)
SELECT v.permission_key, v.area, v.label, v.description, v.sensitive, v.default_role_keys, v.sort_order
FROM (VALUES
    (N'district.migration_cutover_manage', N'administration', N'Manage historical migration cutover ETLs',
     N'Stage, validate, commit, reconcile, and roll back multi-year historical SIS migration cutover batches.',
     1, N'district_admin,data_admin', 3210)
) AS v (permission_key, area, label, description, sensitive, default_role_keys, sort_order)
WHERE NOT EXISTS (
    SELECT 1
    FROM dbo.permissions AS p
    WHERE p.permission_key COLLATE DATABASE_DEFAULT = v.permission_key COLLATE DATABASE_DEFAULT
);

UPDATE p
SET p.area = v.area,
    p.default_role_keys = v.default_role_keys,
    p.sort_order = v.sort_order,
    p.sensitive = v.sensitive
FROM dbo.permissions AS p
JOIN (VALUES
    (N'district.migration_cutover_manage', N'administration', N'district_admin,data_admin', 3210, 1)
) AS v (permission_key, area, default_role_keys, sort_order, sensitive)
    ON v.permission_key COLLATE DATABASE_DEFAULT = p.permission_key COLLATE DATABASE_DEFAULT
WHERE p.area COLLATE DATABASE_DEFAULT <> v.area COLLATE DATABASE_DEFAULT
   OR p.default_role_keys COLLATE DATABASE_DEFAULT <> v.default_role_keys COLLATE DATABASE_DEFAULT
   OR p.sort_order <> v.sort_order
   OR p.sensitive <> v.sensitive;

INSERT INTO dbo.role_permissions (role_id, permission_key)
SELECT r.id, p.permission_key
FROM dbo.permissions AS p
CROSS APPLY STRING_SPLIT(p.default_role_keys, N',') AS d
JOIN dbo.roles AS r
    ON r.role_key COLLATE DATABASE_DEFAULT = LTRIM(RTRIM(d.value)) COLLATE DATABASE_DEFAULT
WHERE p.sort_order = 3210
  AND NOT EXISTS (
      SELECT 1
      FROM dbo.role_permissions AS rp
      WHERE rp.role_id = r.id
        AND rp.permission_key COLLATE DATABASE_DEFAULT = p.permission_key COLLATE DATABASE_DEFAULT
  );
GO

-- ---- B. Base Table 1: dbo.migration_cutover_batches ----------------------------------------------------

IF OBJECT_ID(N'dbo.migration_cutover_batches', N'U') IS NULL
BEGIN
    CREATE TABLE dbo.migration_cutover_batches (
        id                      BIGINT IDENTITY(1,1) NOT NULL,
        batch_code              NVARCHAR(80)         COLLATE Latin1_General_100_CI_AS NOT NULL,
        domain_kind             NVARCHAR(40)         COLLATE Latin1_General_100_CI_AS NOT NULL,
        source_file_name        NVARCHAR(255)        NOT NULL,
        source_sha256           CHAR(64)             COLLATE Latin1_General_100_CI_AS NOT NULL,
        canonical_digest_sha256 CHAR(64)             COLLATE Latin1_General_100_CI_AS NOT NULL,
        status                  NVARCHAR(20)         COLLATE Latin1_General_100_CI_AS NOT NULL
                                CONSTRAINT df_mcb_status DEFAULT N'staged',
        total_rows              INT                  NOT NULL
                                CONSTRAINT df_mcb_total_rows DEFAULT 0,
        valid_rows              INT                  NOT NULL
                                CONSTRAINT df_mcb_valid_rows DEFAULT 0,
        warning_rows            INT                  NOT NULL
                                CONSTRAINT df_mcb_warning_rows DEFAULT 0,
        error_rows              INT                  NOT NULL
                                CONSTRAINT df_mcb_error_rows DEFAULT 0,
        applied_inserts         INT                  NOT NULL
                                CONSTRAINT df_mcb_applied_inserts DEFAULT 0,
        applied_updates         INT                  NOT NULL
                                CONSTRAINT df_mcb_applied_updates DEFAULT 0,
        applied_skips           INT                  NOT NULL
                                CONSTRAINT df_mcb_applied_skips DEFAULT 0,
        summary_json            NVARCHAR(MAX)        NOT NULL
                                CONSTRAINT df_mcb_summary_json DEFAULT N'{}',
        created_by_user_id      BIGINT               NULL,
        created_at              DATETIME2(3)         NOT NULL
                                CONSTRAINT df_mcb_created_at DEFAULT SYSUTCDATETIME(),
        committed_by_user_id    BIGINT               NULL,
        committed_at            DATETIME2(3)         NULL,
        rolled_back_by_user_id  BIGINT               NULL,
        rolled_back_at          DATETIME2(3)         NULL,
        updated_at              DATETIME2(3)         NOT NULL
                                CONSTRAINT df_mcb_updated_at DEFAULT SYSUTCDATETIME(),
        CONSTRAINT pk_migration_cutover_batches PRIMARY KEY (id),
        CONSTRAINT uq_migration_cutover_batches_code UNIQUE (batch_code),
        CONSTRAINT fk_mcb_created_by FOREIGN KEY (created_by_user_id)
            REFERENCES dbo.users (id) ON DELETE NO ACTION,
        CONSTRAINT fk_mcb_committed_by FOREIGN KEY (committed_by_user_id)
            REFERENCES dbo.users (id) ON DELETE NO ACTION,
        CONSTRAINT fk_mcb_rolled_back_by FOREIGN KEY (rolled_back_by_user_id)
            REFERENCES dbo.users (id) ON DELETE NO ACTION,
        CONSTRAINT ck_mcb_batch_code_nonblank CHECK (LEN(LTRIM(RTRIM(batch_code))) > 0),
        CONSTRAINT ck_mcb_source_file_nonblank CHECK (LEN(LTRIM(RTRIM(source_file_name))) > 0),
        CONSTRAINT ck_mcb_source_sha256_len CHECK (LEN(source_sha256) = 64),
        CONSTRAINT ck_mcb_canonical_digest_len CHECK (LEN(canonical_digest_sha256) = 64),
        CONSTRAINT ck_mcb_domain_kind CHECK (domain_kind IN (
            N'attendance_daily',
            N'attendance_period',
            N'transcript_history',
            N'term_marks',
            N'discipline',
            N'health_immunization',
            N'health_alert',
            N'assessment',
            N'sped_plan',
            N'sped_service_minutes'
        )),
        CONSTRAINT ck_mcb_status CHECK (status IN (
            N'staged', N'validated', N'committed', N'rolled_back', N'failed'
        )),
        CONSTRAINT ck_mcb_counts CHECK (
            total_rows >= 0
            AND valid_rows >= 0
            AND warning_rows >= 0
            AND error_rows >= 0
            AND applied_inserts >= 0
            AND applied_updates >= 0
            AND applied_skips >= 0
        ),
        CONSTRAINT ck_mcb_summary_json CHECK (ISJSON(summary_json) = 1)
    );
END;
GO

IF NOT EXISTS (
    SELECT 1 FROM sys.indexes
    WHERE name = N'ix_migration_cutover_batches_domain_sha'
      AND object_id = OBJECT_ID(N'dbo.migration_cutover_batches')
)
BEGIN
    CREATE INDEX ix_migration_cutover_batches_domain_sha
        ON dbo.migration_cutover_batches (domain_kind, source_sha256, status, created_at DESC, id DESC);
END;
GO

IF NOT EXISTS (
    SELECT 1 FROM sys.indexes
    WHERE name = N'ix_migration_cutover_batches_status_created'
      AND object_id = OBJECT_ID(N'dbo.migration_cutover_batches')
)
BEGIN
    CREATE INDEX ix_migration_cutover_batches_status_created
        ON dbo.migration_cutover_batches (status, created_at DESC, id DESC)
        INCLUDE (batch_code, domain_kind, source_file_name, total_rows, error_rows, applied_inserts, applied_updates);
END;
GO

-- ---- C. Base Table 2: dbo.migration_staged_rows --------------------------------------------------------

IF OBJECT_ID(N'dbo.migration_staged_rows', N'U') IS NULL
BEGIN
    CREATE TABLE dbo.migration_staged_rows (
        id                BIGINT IDENTITY(1,1) NOT NULL,
        batch_id          BIGINT               NOT NULL,
        source_line       INT                  NOT NULL,
        natural_key_hash  CHAR(64)             COLLATE Latin1_General_100_CI_AS NOT NULL,
        student_sis_id    NVARCHAR(64)         COLLATE Latin1_General_100_CI_AS NULL,
        payload_json      NVARCHAR(MAX)        NOT NULL,
        validation_status NVARCHAR(16)         COLLATE Latin1_General_100_CI_AS NOT NULL
                          CONSTRAINT df_msr_validation_status DEFAULT N'valid',
        finding_code      NVARCHAR(80)         COLLATE Latin1_General_100_CI_AS NULL,
        finding_message   NVARCHAR(1000)       NULL,
        target_table      NVARCHAR(128)        COLLATE Latin1_General_100_CI_AS NULL,
        target_record_id  BIGINT               NULL,
        action_taken      NVARCHAR(20)         COLLATE Latin1_General_100_CI_AS NOT NULL
                          CONSTRAINT df_msr_action_taken DEFAULT N'pending',
        created_at        DATETIME2(3)         NOT NULL
                          CONSTRAINT df_msr_created_at DEFAULT SYSUTCDATETIME(),
        CONSTRAINT pk_migration_staged_rows PRIMARY KEY (id),
        CONSTRAINT uq_migration_staged_rows_batch_line UNIQUE (batch_id, source_line),
        CONSTRAINT fk_msr_batch FOREIGN KEY (batch_id)
            REFERENCES dbo.migration_cutover_batches (id) ON DELETE NO ACTION,
        CONSTRAINT ck_msr_source_line CHECK (source_line >= 1),
        CONSTRAINT ck_msr_natural_key_hash_len CHECK (LEN(natural_key_hash) = 64),
        CONSTRAINT ck_msr_payload_json CHECK (ISJSON(payload_json) = 1),
        CONSTRAINT ck_msr_validation_status CHECK (validation_status IN (N'valid', N'warning', N'error')),
        CONSTRAINT ck_msr_action_taken CHECK (action_taken IN (
            N'pending', N'inserted', N'updated', N'skipped', N'rolled_back'
        ))
    );
END;
GO

IF NOT EXISTS (
    SELECT 1 FROM sys.indexes
    WHERE name = N'ix_migration_staged_rows_batch_status'
      AND object_id = OBJECT_ID(N'dbo.migration_staged_rows')
)
BEGIN
    CREATE INDEX ix_migration_staged_rows_batch_status
        ON dbo.migration_staged_rows (batch_id, validation_status, source_line)
        INCLUDE (natural_key_hash, student_sis_id, finding_code, target_table, target_record_id, action_taken);
END;
GO

IF NOT EXISTS (
    SELECT 1 FROM sys.indexes
    WHERE name = N'ix_migration_staged_rows_batch_key'
      AND object_id = OBJECT_ID(N'dbo.migration_staged_rows')
)
BEGIN
    CREATE INDEX ix_migration_staged_rows_batch_key
        ON dbo.migration_staged_rows (batch_id, natural_key_hash);
END;
GO

-- ---- D. Base Table 3: dbo.migration_batch_applied_keys -------------------------------------------------

IF OBJECT_ID(N'dbo.migration_batch_applied_keys', N'U') IS NULL
BEGIN
    CREATE TABLE dbo.migration_batch_applied_keys (
        id                  BIGINT IDENTITY(1,1) NOT NULL,
        batch_id            BIGINT               NOT NULL,
        staged_row_id       BIGINT               NULL,
        target_table        NVARCHAR(128)        COLLATE Latin1_General_100_CI_AS NOT NULL,
        target_record_id    BIGINT               NOT NULL,
        operation           NVARCHAR(12)         COLLATE Latin1_General_100_CI_AS NOT NULL,
        prior_snapshot_json NVARCHAR(MAX)        NULL,
        applied_order       INT                  NOT NULL,
        created_at          DATETIME2(3)         NOT NULL
                            CONSTRAINT df_mbak_created_at DEFAULT SYSUTCDATETIME(),
        CONSTRAINT pk_migration_batch_applied_keys PRIMARY KEY (id),
        CONSTRAINT uq_migration_batch_applied_keys_order UNIQUE (batch_id, applied_order),
        CONSTRAINT fk_mbak_batch FOREIGN KEY (batch_id)
            REFERENCES dbo.migration_cutover_batches (id) ON DELETE NO ACTION,
        CONSTRAINT fk_mbak_staged_row FOREIGN KEY (staged_row_id)
            REFERENCES dbo.migration_staged_rows (id) ON DELETE NO ACTION,
        CONSTRAINT ck_mbak_target_table_nonblank CHECK (LEN(LTRIM(RTRIM(target_table))) > 0),
        CONSTRAINT ck_mbak_operation CHECK (operation IN (N'INSERT', N'UPDATE')),
        CONSTRAINT ck_mbak_prior_snapshot_json CHECK (
            prior_snapshot_json IS NULL OR ISJSON(prior_snapshot_json) = 1
        ),
        CONSTRAINT ck_mbak_applied_order CHECK (applied_order >= 1)
    );
END;
GO

IF NOT EXISTS (
    SELECT 1 FROM sys.indexes
    WHERE name = N'ix_migration_batch_applied_keys_target'
      AND object_id = OBJECT_ID(N'dbo.migration_batch_applied_keys')
)
BEGIN
    CREATE INDEX ix_migration_batch_applied_keys_target
        ON dbo.migration_batch_applied_keys (target_table, target_record_id, batch_id);
END;
GO

-- ---- E. Set-Based dbo.record_changes Audit Triggers (All 3 Tables) -------------------------------------

CREATE OR ALTER TRIGGER dbo.trg_migration_cutover_batches_record_changes
ON dbo.migration_cutover_batches
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;

    INSERT INTO dbo.record_changes
        (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'migration_cutover_batches',
        COALESCE(i.id, d.id),
        CASE WHEN d.id IS NULL THEN 'INSERT' WHEN i.id IS NULL THEN 'DELETE' ELSE 'UPDATE' END,
        c.column_name,
        c.old_value,
        c.new_value,
        TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_actor_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
    FROM inserted AS i
    FULL OUTER JOIN deleted AS d ON d.id = i.id
    CROSS APPLY (VALUES
        (N'batch_code',              CAST(d.batch_code AS NVARCHAR(4000))              COLLATE Latin1_General_100_BIN2, CAST(i.batch_code AS NVARCHAR(4000))              COLLATE Latin1_General_100_BIN2),
        (N'domain_kind',             CAST(d.domain_kind AS NVARCHAR(4000))             COLLATE Latin1_General_100_BIN2, CAST(i.domain_kind AS NVARCHAR(4000))             COLLATE Latin1_General_100_BIN2),
        (N'source_file_name',        CAST(d.source_file_name AS NVARCHAR(4000))        COLLATE Latin1_General_100_BIN2, CAST(i.source_file_name AS NVARCHAR(4000))        COLLATE Latin1_General_100_BIN2),
        (N'source_sha256',           CAST(d.source_sha256 AS NVARCHAR(4000))           COLLATE Latin1_General_100_BIN2, CAST(i.source_sha256 AS NVARCHAR(4000))           COLLATE Latin1_General_100_BIN2),
        (N'canonical_digest_sha256', CAST(d.canonical_digest_sha256 AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.canonical_digest_sha256 AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'status',                  CAST(d.status AS NVARCHAR(4000))                  COLLATE Latin1_General_100_BIN2, CAST(i.status AS NVARCHAR(4000))                  COLLATE Latin1_General_100_BIN2),
        (N'total_rows',              CAST(d.total_rows AS NVARCHAR(4000))              COLLATE Latin1_General_100_BIN2, CAST(i.total_rows AS NVARCHAR(4000))              COLLATE Latin1_General_100_BIN2),
        (N'valid_rows',              CAST(d.valid_rows AS NVARCHAR(4000))              COLLATE Latin1_General_100_BIN2, CAST(i.valid_rows AS NVARCHAR(4000))              COLLATE Latin1_General_100_BIN2),
        (N'warning_rows',            CAST(d.warning_rows AS NVARCHAR(4000))            COLLATE Latin1_General_100_BIN2, CAST(i.warning_rows AS NVARCHAR(4000))            COLLATE Latin1_General_100_BIN2),
        (N'error_rows',              CAST(d.error_rows AS NVARCHAR(4000))              COLLATE Latin1_General_100_BIN2, CAST(i.error_rows AS NVARCHAR(4000))              COLLATE Latin1_General_100_BIN2),
        (N'applied_inserts',         CAST(d.applied_inserts AS NVARCHAR(4000))         COLLATE Latin1_General_100_BIN2, CAST(i.applied_inserts AS NVARCHAR(4000))         COLLATE Latin1_General_100_BIN2),
        (N'applied_updates',         CAST(d.applied_updates AS NVARCHAR(4000))         COLLATE Latin1_General_100_BIN2, CAST(i.applied_updates AS NVARCHAR(4000))         COLLATE Latin1_General_100_BIN2),
        (N'applied_skips',           CAST(d.applied_skips AS NVARCHAR(4000))           COLLATE Latin1_General_100_BIN2, CAST(i.applied_skips AS NVARCHAR(4000))           COLLATE Latin1_General_100_BIN2),
        (N'created_by_user_id',      CAST(d.created_by_user_id AS NVARCHAR(4000))      COLLATE Latin1_General_100_BIN2, CAST(i.created_by_user_id AS NVARCHAR(4000))      COLLATE Latin1_General_100_BIN2),
        (N'committed_by_user_id',    CAST(d.committed_by_user_id AS NVARCHAR(4000))    COLLATE Latin1_General_100_BIN2, CAST(i.committed_by_user_id AS NVARCHAR(4000))    COLLATE Latin1_General_100_BIN2),
        (N'committed_at',            CAST(d.committed_at AS NVARCHAR(4000))            COLLATE Latin1_General_100_BIN2, CAST(i.committed_at AS NVARCHAR(4000))            COLLATE Latin1_General_100_BIN2),
        (N'rolled_back_by_user_id',  CAST(d.rolled_back_by_user_id AS NVARCHAR(4000))  COLLATE Latin1_General_100_BIN2, CAST(i.rolled_back_by_user_id AS NVARCHAR(4000))  COLLATE Latin1_General_100_BIN2),
        (N'rolled_back_at',          CAST(d.rolled_back_at AS NVARCHAR(4000))          COLLATE Latin1_General_100_BIN2, CAST(i.rolled_back_at AS NVARCHAR(4000))          COLLATE Latin1_General_100_BIN2)
    ) AS c (column_name, old_value, new_value)
    WHERE (c.old_value IS NULL AND c.new_value IS NOT NULL)
       OR (c.old_value IS NOT NULL AND c.new_value IS NULL)
       OR c.old_value <> c.new_value
       OR DATALENGTH(c.old_value) <> DATALENGTH(c.new_value);
END;
GO

-- Omits payload_json and student_sis_id from record_changes diffs to keep student data out of general audit logs;
-- audits batch membership, line number, key hash, validation status, finding code, and target linkage.
CREATE OR ALTER TRIGGER dbo.trg_migration_staged_rows_record_changes
ON dbo.migration_staged_rows
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;

    INSERT INTO dbo.record_changes
        (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'migration_staged_rows',
        COALESCE(i.id, d.id),
        CASE WHEN d.id IS NULL THEN 'INSERT' WHEN i.id IS NULL THEN 'DELETE' ELSE 'UPDATE' END,
        c.column_name,
        c.old_value,
        c.new_value,
        TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_actor_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
    FROM inserted AS i
    FULL OUTER JOIN deleted AS d ON d.id = i.id
    CROSS APPLY (VALUES
        (N'batch_id',          CAST(d.batch_id AS NVARCHAR(4000))          COLLATE Latin1_General_100_BIN2, CAST(i.batch_id AS NVARCHAR(4000))          COLLATE Latin1_General_100_BIN2),
        (N'source_line',       CAST(d.source_line AS NVARCHAR(4000))       COLLATE Latin1_General_100_BIN2, CAST(i.source_line AS NVARCHAR(4000))       COLLATE Latin1_General_100_BIN2),
        (N'natural_key_hash',  CAST(d.natural_key_hash AS NVARCHAR(4000))  COLLATE Latin1_General_100_BIN2, CAST(i.natural_key_hash AS NVARCHAR(4000))  COLLATE Latin1_General_100_BIN2),
        (N'validation_status', CAST(d.validation_status AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.validation_status AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'finding_code',      CAST(d.finding_code AS NVARCHAR(4000))      COLLATE Latin1_General_100_BIN2, CAST(i.finding_code AS NVARCHAR(4000))      COLLATE Latin1_General_100_BIN2),
        (N'target_table',      CAST(d.target_table AS NVARCHAR(4000))      COLLATE Latin1_General_100_BIN2, CAST(i.target_table AS NVARCHAR(4000))      COLLATE Latin1_General_100_BIN2),
        (N'target_record_id',  CAST(d.target_record_id AS NVARCHAR(4000))  COLLATE Latin1_General_100_BIN2, CAST(i.target_record_id AS NVARCHAR(4000))  COLLATE Latin1_General_100_BIN2),
        (N'action_taken',      CAST(d.action_taken AS NVARCHAR(4000))      COLLATE Latin1_General_100_BIN2, CAST(i.action_taken AS NVARCHAR(4000))      COLLATE Latin1_General_100_BIN2)
    ) AS c (column_name, old_value, new_value)
    WHERE (c.old_value IS NULL AND c.new_value IS NOT NULL)
       OR (c.old_value IS NOT NULL AND c.new_value IS NULL)
       OR c.old_value <> c.new_value
       OR DATALENGTH(c.old_value) <> DATALENGTH(c.new_value);
END;
GO

-- Omits prior_snapshot_json from record_changes diffs to avoid duplicating student record payloads in audit logs.
CREATE OR ALTER TRIGGER dbo.trg_migration_batch_applied_keys_record_changes
ON dbo.migration_batch_applied_keys
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;

    INSERT INTO dbo.record_changes
        (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'migration_batch_applied_keys',
        COALESCE(i.id, d.id),
        CASE WHEN d.id IS NULL THEN 'INSERT' WHEN i.id IS NULL THEN 'DELETE' ELSE 'UPDATE' END,
        c.column_name,
        c.old_value,
        c.new_value,
        TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_actor_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
    FROM inserted AS i
    FULL OUTER JOIN deleted AS d ON d.id = i.id
    CROSS APPLY (VALUES
        (N'batch_id',         CAST(d.batch_id AS NVARCHAR(4000))         COLLATE Latin1_General_100_BIN2, CAST(i.batch_id AS NVARCHAR(4000))         COLLATE Latin1_General_100_BIN2),
        (N'staged_row_id',    CAST(d.staged_row_id AS NVARCHAR(4000))    COLLATE Latin1_General_100_BIN2, CAST(i.staged_row_id AS NVARCHAR(4000))    COLLATE Latin1_General_100_BIN2),
        (N'target_table',     CAST(d.target_table AS NVARCHAR(4000))     COLLATE Latin1_General_100_BIN2, CAST(i.target_table AS NVARCHAR(4000))     COLLATE Latin1_General_100_BIN2),
        (N'target_record_id', CAST(d.target_record_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.target_record_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'operation',        CAST(d.operation AS NVARCHAR(4000))        COLLATE Latin1_General_100_BIN2, CAST(i.operation AS NVARCHAR(4000))        COLLATE Latin1_General_100_BIN2),
        (N'applied_order',    CAST(d.applied_order AS NVARCHAR(4000))    COLLATE Latin1_General_100_BIN2, CAST(i.applied_order AS NVARCHAR(4000))    COLLATE Latin1_General_100_BIN2)
    ) AS c (column_name, old_value, new_value)
    WHERE (c.old_value IS NULL AND c.new_value IS NOT NULL)
       OR (c.old_value IS NOT NULL AND c.new_value IS NULL)
       OR c.old_value <> c.new_value
       OR DATALENGTH(c.old_value) <> DATALENGTH(c.new_value);
END;
GO

-- ---- F. Explicit sis_query Denials on All 3 Base Tables ------------------------------------------------

DENY SELECT, INSERT, UPDATE, DELETE ON dbo.migration_cutover_batches TO sis_query;
DENY SELECT, INSERT, UPDATE, DELETE ON dbo.migration_staged_rows TO sis_query;
DENY SELECT, INSERT, UPDATE, DELETE ON dbo.migration_batch_applied_keys TO sis_query;
GO
