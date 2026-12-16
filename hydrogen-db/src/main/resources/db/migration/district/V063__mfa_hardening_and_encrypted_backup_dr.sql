-- District database: Privileged MFA Policy Hardening & AES-256 Encrypted Backup/DR Compliance (V063).
--
-- Compliance Wave C1 — Track C1-D (P0-31, P0-32, P1-37):
--   * P0-31 (NIST SP 800-63B Rev 4 AAL2/AAL3):
--       - Updates dbo.district_passkey_policies default & singleton row (id = 1) so
--         hardware_only_for_district_admin = 1 (AAL3 hardware-bound default).
--       - Adds require_mfa_for_privileged BIT NOT NULL DEFAULT 1 (idempotent via COL_LENGTH).
--       - Ensures student_stability_liaison is included in privileged_role_keys default & singleton row.
--       - Updates dbo.trg_district_passkey_policies_record_changes to audit require_mfa_for_privileged.
--   * P0-32 & P1-37 (AES-256 Encrypted Backups, PITR log_backup, Offsite Immutable Target & RPO/RTO):
--       - Expands dbo.district_backup_policies idempotently with encryption_certificate, require_encryption,
--         offsite_target_uri, offsite_immutable_lock, rpo_target_minutes (15..10080), and
--         rto_target_minutes (15..4320).
--       - Expands dbo.district_backup_runs idempotently with encrypted, offsite_manifest_sha256,
--         offsite_synced_at, rpo_compliant, rto_compliant, and adds N'log_backup' to ck_dbr_run_kind.
--       - Updates dbo.trg_district_backup_policies_record_changes and
--         dbo.trg_district_backup_runs_record_changes via CREATE OR ALTER TRIGGER.
--       - Adds dbo.trg_district_backup_runs_immutable blocking DELETE and any UPDATE on finalized runs
--         (status <> N'running' OR finished_at IS NOT NULL) with THROW 51029.
--       - Re-asserts explicit DENY SELECT, INSERT, UPDATE, DELETE to sis_query.
--
-- Strict SQL Server invariants:
--   * Exact numeric types only (BIGINT, INT, BIT — zero FLOAT/REAL).
--   * NVARCHAR and DATETIME2(3) UTC timestamps; COLLATE DATABASE_DEFAULT / Latin1_General_100_BIN2.
--   * Zero ON DELETE CASCADE, zero CREATE SECURITY POLICY.

-- ---- A. P0-31: Harden dbo.district_passkey_policies (AAL3 default + require_mfa_for_privileged) --------

IF EXISTS (
    SELECT 1
    FROM sys.default_constraints AS dc
    JOIN sys.columns AS c
        ON c.object_id = dc.parent_object_id AND c.column_id = dc.parent_column_id
    WHERE dc.parent_object_id = OBJECT_ID(N'dbo.district_passkey_policies')
      AND c.name = N'hardware_only_for_district_admin'
      AND dc.name = N'df_district_passkey_policies_hw_admin'
)
BEGIN
    ALTER TABLE dbo.district_passkey_policies
        DROP CONSTRAINT df_district_passkey_policies_hw_admin;
END;
GO

IF NOT EXISTS (
    SELECT 1
    FROM sys.default_constraints AS dc
    JOIN sys.columns AS c
        ON c.object_id = dc.parent_object_id AND c.column_id = dc.parent_column_id
    WHERE dc.parent_object_id = OBJECT_ID(N'dbo.district_passkey_policies')
      AND c.name = N'hardware_only_for_district_admin'
)
BEGIN
    ALTER TABLE dbo.district_passkey_policies
        ADD CONSTRAINT df_district_passkey_policies_hw_admin DEFAULT 1 FOR hardware_only_for_district_admin;
END;
GO

IF EXISTS (
    SELECT 1
    FROM sys.default_constraints AS dc
    JOIN sys.columns AS c
        ON c.object_id = dc.parent_object_id AND c.column_id = dc.parent_column_id
    WHERE dc.parent_object_id = OBJECT_ID(N'dbo.district_passkey_policies')
      AND c.name = N'privileged_role_keys'
      AND dc.name = N'df_district_passkey_policies_roles'
)
BEGIN
    ALTER TABLE dbo.district_passkey_policies
        DROP CONSTRAINT df_district_passkey_policies_roles;
END;
GO

IF NOT EXISTS (
    SELECT 1
    FROM sys.default_constraints AS dc
    JOIN sys.columns AS c
        ON c.object_id = dc.parent_object_id AND c.column_id = dc.parent_column_id
    WHERE dc.parent_object_id = OBJECT_ID(N'dbo.district_passkey_policies')
      AND c.name = N'privileged_role_keys'
)
BEGIN
    ALTER TABLE dbo.district_passkey_policies
        ADD CONSTRAINT df_district_passkey_policies_roles
            DEFAULT N'district_admin,data_admin,school_nurse,sped_director,bookkeeper,counselor,food_service_director,student_stability_liaison'
            FOR privileged_role_keys;
END;
GO

IF COL_LENGTH(N'dbo.district_passkey_policies', N'require_mfa_for_privileged') IS NULL
BEGIN
    ALTER TABLE dbo.district_passkey_policies
        ADD require_mfa_for_privileged BIT NOT NULL
            CONSTRAINT df_district_passkey_policies_mfa_priv DEFAULT 1;
END;
GO

UPDATE dbo.district_passkey_policies
SET hardware_only_for_district_admin = 1,
    require_mfa_for_privileged = 1,
    privileged_role_keys = CASE
        WHEN privileged_role_keys COLLATE DATABASE_DEFAULT NOT LIKE N'%student_stability_liaison%'
            THEN privileged_role_keys + N',student_stability_liaison'
        ELSE privileged_role_keys
    END,
    updated_at = SYSUTCDATETIME()
WHERE id = 1;
GO

CREATE OR ALTER TRIGGER dbo.trg_district_passkey_policies_record_changes
ON dbo.district_passkey_policies
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;

    INSERT INTO dbo.record_changes
        (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'district_passkey_policies',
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
        (N'require_uv_for_privileged',
            CAST(d.require_uv_for_privileged AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.require_uv_for_privileged AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'require_uv_for_all_staff',
            CAST(d.require_uv_for_all_staff AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.require_uv_for_all_staff AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'hardware_only_for_district_admin',
            CAST(d.hardware_only_for_district_admin AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.hardware_only_for_district_admin AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'require_mfa_for_privileged',
            CAST(d.require_mfa_for_privileged AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.require_mfa_for_privileged AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'allow_portal_passkeys',
            CAST(d.allow_portal_passkeys AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.allow_portal_passkeys AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'max_passkeys_per_user',
            CAST(d.max_passkeys_per_user AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.max_passkeys_per_user AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'privileged_role_keys',
            CAST(d.privileged_role_keys AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.privileged_role_keys AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2)
    ) AS c (column_name, old_value, new_value)
    WHERE (c.old_value IS NULL AND c.new_value IS NOT NULL)
       OR (c.old_value IS NOT NULL AND c.new_value IS NULL)
       OR c.old_value <> c.new_value
       OR DATALENGTH(c.old_value) <> DATALENGTH(c.new_value);
END;
GO

-- ---- B. P0-32 & P1-37: Expand dbo.district_backup_policies (AES-256, Offsite, RPO/RTO) -----------------

IF COL_LENGTH(N'dbo.district_backup_policies', N'encryption_certificate') IS NULL
    ALTER TABLE dbo.district_backup_policies
        ADD encryption_certificate NVARCHAR(128) NULL;

IF COL_LENGTH(N'dbo.district_backup_policies', N'require_encryption') IS NULL
    ALTER TABLE dbo.district_backup_policies
        ADD require_encryption BIT NOT NULL
            CONSTRAINT df_dbp_require_encryption DEFAULT 1;

IF COL_LENGTH(N'dbo.district_backup_policies', N'offsite_target_uri') IS NULL
    ALTER TABLE dbo.district_backup_policies
        ADD offsite_target_uri NVARCHAR(512) NULL;

IF COL_LENGTH(N'dbo.district_backup_policies', N'offsite_immutable_lock') IS NULL
    ALTER TABLE dbo.district_backup_policies
        ADD offsite_immutable_lock BIT NOT NULL
            CONSTRAINT df_dbp_offsite_immutable_lock DEFAULT 0;

IF COL_LENGTH(N'dbo.district_backup_policies', N'rpo_target_minutes') IS NULL
    ALTER TABLE dbo.district_backup_policies
        ADD rpo_target_minutes INT NOT NULL
            CONSTRAINT df_dbp_rpo_target_minutes DEFAULT 1440;

IF COL_LENGTH(N'dbo.district_backup_policies', N'rto_target_minutes') IS NULL
    ALTER TABLE dbo.district_backup_policies
        ADD rto_target_minutes INT NOT NULL
            CONSTRAINT df_dbp_rto_target_minutes DEFAULT 240;
GO

IF OBJECT_ID(N'dbo.ck_dbp_rpo_target_minutes', N'C') IS NULL
BEGIN
    ALTER TABLE dbo.district_backup_policies
        ADD CONSTRAINT ck_dbp_rpo_target_minutes CHECK (rpo_target_minutes BETWEEN 15 AND 10080);
END;

IF OBJECT_ID(N'dbo.ck_dbp_rto_target_minutes', N'C') IS NULL
BEGIN
    ALTER TABLE dbo.district_backup_policies
        ADD CONSTRAINT ck_dbp_rto_target_minutes CHECK (rto_target_minutes BETWEEN 15 AND 4320);
END;

IF OBJECT_ID(N'dbo.ck_dbp_encryption_certificate', N'C') IS NULL
BEGIN
    ALTER TABLE dbo.district_backup_policies
        ADD CONSTRAINT ck_dbp_encryption_certificate CHECK (
            encryption_certificate IS NULL
            OR (
                LEN(encryption_certificate) BETWEEN 1 AND 128
                AND encryption_certificate COLLATE Latin1_General_100_BIN2 NOT LIKE N'%[^A-Za-z0-9_]%'
            )
        );
END;
GO

-- ---- C. P0-32 & P1-37: Expand dbo.district_backup_runs (log_backup, Encryption, Offsite, RPO/RTO) ------

IF OBJECT_ID(N'dbo.ck_dbr_run_kind', N'C') IS NOT NULL
BEGIN
    ALTER TABLE dbo.district_backup_runs
        DROP CONSTRAINT ck_dbr_run_kind;
END;
GO

ALTER TABLE dbo.district_backup_runs
    ADD CONSTRAINT ck_dbr_run_kind CHECK (run_kind IN (
        N'full_backup',
        N'diff_backup',
        N'log_backup',
        N'verify_only',
        N'dr_rehearsal'
    ));
GO

IF COL_LENGTH(N'dbo.district_backup_runs', N'encrypted') IS NULL
    ALTER TABLE dbo.district_backup_runs
        ADD encrypted BIT NOT NULL
            CONSTRAINT df_dbr_encrypted DEFAULT 0;

IF COL_LENGTH(N'dbo.district_backup_runs', N'offsite_manifest_sha256') IS NULL
    ALTER TABLE dbo.district_backup_runs
        ADD offsite_manifest_sha256 NVARCHAR(64) COLLATE Latin1_General_100_CI_AS NULL;

IF COL_LENGTH(N'dbo.district_backup_runs', N'offsite_synced_at') IS NULL
    ALTER TABLE dbo.district_backup_runs
        ADD offsite_synced_at DATETIME2(3) NULL;

IF COL_LENGTH(N'dbo.district_backup_runs', N'rpo_compliant') IS NULL
    ALTER TABLE dbo.district_backup_runs
        ADD rpo_compliant BIT NULL;

IF COL_LENGTH(N'dbo.district_backup_runs', N'rto_compliant') IS NULL
    ALTER TABLE dbo.district_backup_runs
        ADD rto_compliant BIT NULL;
GO

-- ---- D. Updated Set-Based dbo.record_changes Audit Triggers & Immutability Guard -----------------------

CREATE OR ALTER TRIGGER dbo.trg_district_backup_policies_record_changes
ON dbo.district_backup_policies
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;

    INSERT INTO dbo.record_changes
        (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'district_backup_policies',
        CAST(COALESCE(i.id, d.id) AS BIGINT),
        CASE WHEN d.id IS NULL THEN 'INSERT' WHEN i.id IS NULL THEN 'DELETE' ELSE 'UPDATE' END,
        c.column_name,
        c.old_value,
        c.new_value,
        TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_actor_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
    FROM inserted AS i
    FULL OUTER JOIN deleted AS d ON d.id = i.id
    CROSS APPLY (VALUES
        (N'enabled',                CAST(d.enabled AS NVARCHAR(4000))                COLLATE Latin1_General_100_BIN2, CAST(i.enabled AS NVARCHAR(4000))                COLLATE Latin1_General_100_BIN2),
        (N'backup_directory',       CAST(d.backup_directory AS NVARCHAR(4000))       COLLATE Latin1_General_100_BIN2, CAST(i.backup_directory AS NVARCHAR(4000))       COLLATE Latin1_General_100_BIN2),
        (N'schedule_cron',          CAST(d.schedule_cron AS NVARCHAR(4000))          COLLATE Latin1_General_100_BIN2, CAST(i.schedule_cron AS NVARCHAR(4000))          COLLATE Latin1_General_100_BIN2),
        (N'retention_days',         CAST(d.retention_days AS NVARCHAR(4000))         COLLATE Latin1_General_100_BIN2, CAST(i.retention_days AS NVARCHAR(4000))         COLLATE Latin1_General_100_BIN2),
        (N'verify_checksum',        CAST(d.verify_checksum AS NVARCHAR(4000))        COLLATE Latin1_General_100_BIN2, CAST(i.verify_checksum AS NVARCHAR(4000))        COLLATE Latin1_General_100_BIN2),
        (N'compress_backup',        CAST(d.compress_backup AS NVARCHAR(4000))        COLLATE Latin1_General_100_BIN2, CAST(i.compress_backup AS NVARCHAR(4000))        COLLATE Latin1_General_100_BIN2),
        (N'rehearsal_cadence_days', CAST(d.rehearsal_cadence_days AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.rehearsal_cadence_days AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'encryption_certificate', CAST(d.encryption_certificate AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.encryption_certificate AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'require_encryption',     CAST(d.require_encryption AS NVARCHAR(4000))     COLLATE Latin1_General_100_BIN2, CAST(i.require_encryption AS NVARCHAR(4000))     COLLATE Latin1_General_100_BIN2),
        (N'offsite_target_uri',     CAST(d.offsite_target_uri AS NVARCHAR(4000))     COLLATE Latin1_General_100_BIN2, CAST(i.offsite_target_uri AS NVARCHAR(4000))     COLLATE Latin1_General_100_BIN2),
        (N'offsite_immutable_lock', CAST(d.offsite_immutable_lock AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.offsite_immutable_lock AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'rpo_target_minutes',     CAST(d.rpo_target_minutes AS NVARCHAR(4000))     COLLATE Latin1_General_100_BIN2, CAST(i.rpo_target_minutes AS NVARCHAR(4000))     COLLATE Latin1_General_100_BIN2),
        (N'rto_target_minutes',     CAST(d.rto_target_minutes AS NVARCHAR(4000))     COLLATE Latin1_General_100_BIN2, CAST(i.rto_target_minutes AS NVARCHAR(4000))     COLLATE Latin1_General_100_BIN2),
        (N'last_backup_at',         CAST(d.last_backup_at AS NVARCHAR(4000))         COLLATE Latin1_General_100_BIN2, CAST(i.last_backup_at AS NVARCHAR(4000))         COLLATE Latin1_General_100_BIN2),
        (N'last_backup_status',     CAST(d.last_backup_status AS NVARCHAR(4000))     COLLATE Latin1_General_100_BIN2, CAST(i.last_backup_status AS NVARCHAR(4000))     COLLATE Latin1_General_100_BIN2),
        (N'last_rehearsal_at',      CAST(d.last_rehearsal_at AS NVARCHAR(4000))      COLLATE Latin1_General_100_BIN2, CAST(i.last_rehearsal_at AS NVARCHAR(4000))      COLLATE Latin1_General_100_BIN2),
        (N'last_rehearsal_status',  CAST(d.last_rehearsal_status AS NVARCHAR(4000))  COLLATE Latin1_General_100_BIN2, CAST(i.last_rehearsal_status AS NVARCHAR(4000))  COLLATE Latin1_General_100_BIN2),
        (N'updated_by_user_id',     CAST(d.updated_by_user_id AS NVARCHAR(4000))     COLLATE Latin1_General_100_BIN2, CAST(i.updated_by_user_id AS NVARCHAR(4000))     COLLATE Latin1_General_100_BIN2)
    ) AS c (column_name, old_value, new_value)
    WHERE (c.old_value IS NULL AND c.new_value IS NOT NULL)
       OR (c.old_value IS NOT NULL AND c.new_value IS NULL)
       OR c.old_value <> c.new_value
       OR DATALENGTH(c.old_value) <> DATALENGTH(c.new_value);
END;
GO

CREATE OR ALTER TRIGGER dbo.trg_district_backup_runs_record_changes
ON dbo.district_backup_runs
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;

    INSERT INTO dbo.record_changes
        (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'district_backup_runs',
        CAST(COALESCE(i.id, d.id) AS BIGINT),
        CASE WHEN d.id IS NULL THEN 'INSERT' WHEN i.id IS NULL THEN 'DELETE' ELSE 'UPDATE' END,
        c.column_name,
        c.old_value,
        c.new_value,
        TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_actor_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
    FROM inserted AS i
    FULL OUTER JOIN deleted AS d ON d.id = i.id
    CROSS APPLY (VALUES
        (N'run_kind',                  CAST(d.run_kind AS NVARCHAR(4000))                  COLLATE Latin1_General_100_BIN2, CAST(i.run_kind AS NVARCHAR(4000))                  COLLATE Latin1_General_100_BIN2),
        (N'trigger_source',            CAST(d.trigger_source AS NVARCHAR(4000))            COLLATE Latin1_General_100_BIN2, CAST(i.trigger_source AS NVARCHAR(4000))            COLLATE Latin1_General_100_BIN2),
        (N'status',                    CAST(d.status AS NVARCHAR(4000))                    COLLATE Latin1_General_100_BIN2, CAST(i.status AS NVARCHAR(4000))                    COLLATE Latin1_General_100_BIN2),
        (N'database_name',             CAST(d.database_name AS NVARCHAR(4000))             COLLATE Latin1_General_100_BIN2, CAST(i.database_name AS NVARCHAR(4000))             COLLATE Latin1_General_100_BIN2),
        (N'backup_path',               CAST(d.backup_path AS NVARCHAR(4000))               COLLATE Latin1_General_100_BIN2, CAST(i.backup_path AS NVARCHAR(4000))               COLLATE Latin1_General_100_BIN2),
        (N'file_size_bytes',           CAST(d.file_size_bytes AS NVARCHAR(4000))           COLLATE Latin1_General_100_BIN2, CAST(i.file_size_bytes AS NVARCHAR(4000))           COLLATE Latin1_General_100_BIN2),
        (N'sha256_hex',                CAST(d.sha256_hex AS NVARCHAR(4000))                COLLATE Latin1_General_100_BIN2, CAST(i.sha256_hex AS NVARCHAR(4000))                COLLATE Latin1_General_100_BIN2),
        (N'duration_ms',               CAST(d.duration_ms AS NVARCHAR(4000))               COLLATE Latin1_General_100_BIN2, CAST(i.duration_ms AS NVARCHAR(4000))               COLLATE Latin1_General_100_BIN2),
        (N'rehearsal_row_counts_json', CAST(d.rehearsal_row_counts_json AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.rehearsal_row_counts_json AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'summary_message',           CAST(d.summary_message AS NVARCHAR(4000))           COLLATE Latin1_General_100_BIN2, CAST(i.summary_message AS NVARCHAR(4000))           COLLATE Latin1_General_100_BIN2),
        (N'triggered_by_user_id',      CAST(d.triggered_by_user_id AS NVARCHAR(4000))      COLLATE Latin1_General_100_BIN2, CAST(i.triggered_by_user_id AS NVARCHAR(4000))      COLLATE Latin1_General_100_BIN2),
        (N'finished_at',               CAST(d.finished_at AS NVARCHAR(4000))               COLLATE Latin1_General_100_BIN2, CAST(i.finished_at AS NVARCHAR(4000))               COLLATE Latin1_General_100_BIN2),
        (N'encrypted',                 CAST(d.encrypted AS NVARCHAR(4000))                 COLLATE Latin1_General_100_BIN2, CAST(i.encrypted AS NVARCHAR(4000))                 COLLATE Latin1_General_100_BIN2),
        (N'offsite_manifest_sha256',   CAST(d.offsite_manifest_sha256 AS NVARCHAR(4000))   COLLATE Latin1_General_100_BIN2, CAST(i.offsite_manifest_sha256 AS NVARCHAR(4000))   COLLATE Latin1_General_100_BIN2),
        (N'offsite_synced_at',         CAST(d.offsite_synced_at AS NVARCHAR(4000))         COLLATE Latin1_General_100_BIN2, CAST(i.offsite_synced_at AS NVARCHAR(4000))         COLLATE Latin1_General_100_BIN2),
        (N'rpo_compliant',             CAST(d.rpo_compliant AS NVARCHAR(4000))             COLLATE Latin1_General_100_BIN2, CAST(i.rpo_compliant AS NVARCHAR(4000))             COLLATE Latin1_General_100_BIN2),
        (N'rto_compliant',             CAST(d.rto_compliant AS NVARCHAR(4000))             COLLATE Latin1_General_100_BIN2, CAST(i.rto_compliant AS NVARCHAR(4000))             COLLATE Latin1_General_100_BIN2)
    ) AS c (column_name, old_value, new_value)
    WHERE (c.old_value IS NULL AND c.new_value IS NOT NULL)
       OR (c.old_value IS NOT NULL AND c.new_value IS NULL)
       OR c.old_value <> c.new_value
       OR DATALENGTH(c.old_value) <> DATALENGTH(c.new_value);
END;
GO

-- Immutability guard: finalized backup/DR ledger entries cannot be altered or deleted;
-- running entries may only transition once from running -> finalized (never deleted).
CREATE OR ALTER TRIGGER dbo.trg_district_backup_runs_immutable
ON dbo.district_backup_runs
AFTER UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;

    IF NOT EXISTS (SELECT 1 FROM deleted) RETURN;

    IF NOT EXISTS (SELECT 1 FROM inserted)
    BEGIN
        THROW 51029, N'dbo.district_backup_runs is append-only and rows cannot be deleted.', 1;
    END;

    IF EXISTS (
        SELECT 1
        FROM deleted AS d
        WHERE d.status COLLATE DATABASE_DEFAULT <> N'running'
           OR d.finished_at IS NOT NULL
    )
    BEGIN
        THROW 51029, N'Finalized dbo.district_backup_runs records are immutable and cannot be modified.', 1;
    END;
END;
GO

-- ---- E. Re-Assert Explicit sis_query Denials -----------------------------------------------------------

DENY SELECT, INSERT, UPDATE, DELETE ON dbo.district_passkey_policies TO sis_query;
DENY SELECT, INSERT, UPDATE, DELETE ON dbo.district_backup_policies TO sis_query;
DENY SELECT, INSERT, UPDATE, DELETE ON dbo.district_backup_runs TO sis_query;
GO
