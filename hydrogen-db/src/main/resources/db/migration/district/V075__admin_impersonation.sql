-- District database: Track I1 — Admin Impersonation ("View As") with FERPA Dual-Actor Audit Logging (V075).
--
-- Features:
--   * Dual-seeds permission district.impersonate_users (area N'district', sort_order 2780,
--     default_role_keys N'district_admin') into dbo.permissions and dbo.role_permissions using
--     COLLATE DATABASE_DEFAULT.
--   * Creates dbo.impersonation_sessions with exact numeric types, DATETIME2(3) UTC timestamps,
--     ON DELETE NO ACTION foreign keys, distinct actor/target check, and end_reason check.
--   * Enforces append-only immutability via dbo.trg_impersonation_sessions_immutable (THROW 51034),
--     blocking DELETE and blocking modification of actor_user_id, target_user_id, reason, started_at,
--     expires_at, or ip_address, while permitting closing an open session (ended_at, end_reason) once.
--   * Adds set-based dbo.record_changes audit trigger dbo.trg_impersonation_sessions_record_changes.
--   * Expands dbo.access_log_entries idempotently with impersonated_by_user_id BIGINT NULL and a
--     filtered index ix_access_log_entries_impersonated_by (impersonated_by_user_id, created_at DESC)
--     WHERE impersonated_by_user_id IS NOT NULL (without altering trg_access_log_entries_immutable).
--   * Explicitly denies SELECT, INSERT, UPDATE, DELETE on dbo.impersonation_sessions to sis_query.

-- ---- A. Permission Dual-Seed (sort_order 2780) ---------------------------------------------------------

INSERT INTO dbo.permissions (permission_key, area, label, description, sensitive, default_role_keys, sort_order)
SELECT v.permission_key, v.area, v.label, v.description, v.sensitive, v.default_role_keys, v.sort_order
FROM (VALUES
    (N'district.impersonate_users', N'district', N'View as another user (Impersonation)',
     N'Temporarily view Hydrogen SIS as an eligible non-privileged user with a mandatory reason, 60-minute hard limit, and FERPA dual-actor audit logging.',
     1, N'district_admin', 2780)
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
    (N'district.impersonate_users', N'district_admin')
) AS v (permission_key, default_role_keys)
    ON v.permission_key COLLATE DATABASE_DEFAULT = p.permission_key COLLATE DATABASE_DEFAULT
WHERE p.default_role_keys COLLATE DATABASE_DEFAULT <> v.default_role_keys COLLATE DATABASE_DEFAULT;

INSERT INTO dbo.role_permissions (role_id, permission_key)
SELECT r.id, p.permission_key
FROM dbo.permissions AS p
CROSS APPLY STRING_SPLIT(p.default_role_keys, N',') AS d
JOIN dbo.roles AS r
    ON r.role_key COLLATE DATABASE_DEFAULT = LTRIM(RTRIM(d.value)) COLLATE DATABASE_DEFAULT
WHERE p.permission_key COLLATE DATABASE_DEFAULT = N'district.impersonate_users'
  AND NOT EXISTS (
      SELECT 1
      FROM dbo.role_permissions AS rp
      WHERE rp.role_id = r.id
        AND rp.permission_key COLLATE DATABASE_DEFAULT = p.permission_key COLLATE DATABASE_DEFAULT
  );
GO

-- ---- B. dbo.impersonation_sessions ---------------------------------------------------------------------

IF OBJECT_ID(N'dbo.impersonation_sessions', N'U') IS NULL
BEGIN
    CREATE TABLE dbo.impersonation_sessions (
        id              BIGINT IDENTITY(1,1) NOT NULL,
        actor_user_id   BIGINT               NOT NULL,
        target_user_id  BIGINT               NOT NULL,
        reason          NVARCHAR(300)        NOT NULL,
        started_at      DATETIME2(3)         NOT NULL CONSTRAINT df_impersonation_sessions_started_at DEFAULT SYSUTCDATETIME(),
        expires_at      DATETIME2(3)         NOT NULL,
        ended_at        DATETIME2(3)         NULL,
        end_reason      NVARCHAR(64)         COLLATE Latin1_General_100_CI_AS NULL,
        ip_address      NVARCHAR(64)         NULL,
        CONSTRAINT pk_impersonation_sessions PRIMARY KEY (id),
        CONSTRAINT fk_impersonation_sessions_actor FOREIGN KEY (actor_user_id)
            REFERENCES dbo.users (id) ON DELETE NO ACTION,
        CONSTRAINT fk_impersonation_sessions_target FOREIGN KEY (target_user_id)
            REFERENCES dbo.users (id) ON DELETE NO ACTION,
        CONSTRAINT ck_impersonation_sessions_distinct CHECK (actor_user_id <> target_user_id),
        CONSTRAINT ck_impersonation_sessions_end_reason CHECK (
            end_reason IS NULL OR end_reason IN (N'stopped', N'expired', N'signed_out')
        )
    );
END;
GO

IF NOT EXISTS (
    SELECT 1
    FROM sys.indexes
    WHERE name = N'ix_impersonation_sessions_started'
      AND object_id = OBJECT_ID(N'dbo.impersonation_sessions')
)
BEGIN
    CREATE INDEX ix_impersonation_sessions_started
        ON dbo.impersonation_sessions (started_at DESC, id DESC);
END;

IF NOT EXISTS (
    SELECT 1
    FROM sys.indexes
    WHERE name = N'ix_impersonation_sessions_actor_open'
      AND object_id = OBJECT_ID(N'dbo.impersonation_sessions')
)
BEGIN
    CREATE INDEX ix_impersonation_sessions_actor_open
        ON dbo.impersonation_sessions (actor_user_id, ended_at);
END;
GO

-- ---- C. Append-Only Immutability Trigger (THROW 51034) -------------------------------------------------

CREATE OR ALTER TRIGGER dbo.trg_impersonation_sessions_immutable
ON dbo.impersonation_sessions
AFTER UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;

    IF NOT EXISTS (SELECT 1 FROM deleted)
        RETURN;

    IF NOT EXISTS (SELECT 1 FROM inserted)
        THROW 51034, N'dbo.impersonation_sessions is append-only; DELETE is forbidden.', 1;

    IF EXISTS (
        SELECT 1
        FROM deleted AS d
        JOIN inserted AS i ON i.id = d.id
        WHERE d.ended_at IS NOT NULL
           OR d.actor_user_id <> i.actor_user_id
           OR d.target_user_id <> i.target_user_id
           OR d.reason COLLATE Latin1_General_100_BIN2 <> i.reason COLLATE Latin1_General_100_BIN2
           OR DATALENGTH(d.reason) <> DATALENGTH(i.reason)
           OR d.started_at <> i.started_at
           OR d.expires_at <> i.expires_at
           OR (d.ip_address IS NULL AND i.ip_address IS NOT NULL)
           OR (d.ip_address IS NOT NULL AND i.ip_address IS NULL)
           OR d.ip_address COLLATE Latin1_General_100_BIN2 <> i.ip_address COLLATE Latin1_General_100_BIN2
           OR DATALENGTH(d.ip_address) <> DATALENGTH(i.ip_address)
    )
        THROW 51034, N'dbo.impersonation_sessions rows are immutable; only closing an open session (ended_at, end_reason) once is permitted.', 1;
END;
GO

-- ---- D. Set-Based dbo.record_changes Audit Trigger -----------------------------------------------------

CREATE OR ALTER TRIGGER dbo.trg_impersonation_sessions_record_changes
ON dbo.impersonation_sessions
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;

    INSERT INTO dbo.record_changes
        (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'impersonation_sessions',
        CAST(COALESCE(i.id, d.id) AS BIGINT),
        CASE WHEN d.id IS NULL THEN 'INSERT' WHEN i.id IS NULL THEN 'DELETE' ELSE 'UPDATE' END,
        c.column_name,
        c.old_value,
        c.new_value,
        TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_actor_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
    FROM inserted AS i
    FULL OUTER JOIN deleted AS d ON d.id = i.id
    CROSS APPLY (VALUES
        (N'actor_user_id',  CAST(d.actor_user_id AS NVARCHAR(4000))  COLLATE Latin1_General_100_BIN2, CAST(i.actor_user_id AS NVARCHAR(4000))  COLLATE Latin1_General_100_BIN2),
        (N'target_user_id', CAST(d.target_user_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.target_user_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'reason',         CAST(d.reason AS NVARCHAR(4000))         COLLATE Latin1_General_100_BIN2, CAST(i.reason AS NVARCHAR(4000))         COLLATE Latin1_General_100_BIN2),
        (N'started_at',     CAST(d.started_at AS NVARCHAR(4000))     COLLATE Latin1_General_100_BIN2, CAST(i.started_at AS NVARCHAR(4000))     COLLATE Latin1_General_100_BIN2),
        (N'expires_at',     CAST(d.expires_at AS NVARCHAR(4000))     COLLATE Latin1_General_100_BIN2, CAST(i.expires_at AS NVARCHAR(4000))     COLLATE Latin1_General_100_BIN2),
        (N'ended_at',       CAST(d.ended_at AS NVARCHAR(4000))       COLLATE Latin1_General_100_BIN2, CAST(i.ended_at AS NVARCHAR(4000))       COLLATE Latin1_General_100_BIN2),
        (N'end_reason',     CAST(d.end_reason AS NVARCHAR(4000))     COLLATE Latin1_General_100_BIN2, CAST(i.end_reason AS NVARCHAR(4000))     COLLATE Latin1_General_100_BIN2),
        (N'ip_address',     CAST(d.ip_address AS NVARCHAR(4000))     COLLATE Latin1_General_100_BIN2, CAST(i.ip_address AS NVARCHAR(4000))     COLLATE Latin1_General_100_BIN2)
    ) AS c (column_name, old_value, new_value)
    WHERE (c.old_value IS NULL AND c.new_value IS NOT NULL)
       OR (c.old_value IS NOT NULL AND c.new_value IS NULL)
       OR c.old_value <> c.new_value
       OR DATALENGTH(c.old_value) <> DATALENGTH(c.new_value);
END;
GO

-- ---- E. Expand dbo.access_log_entries for Dual-Actor FERPA Logging -------------------------------------

IF COL_LENGTH(N'dbo.access_log_entries', N'impersonated_by_user_id') IS NULL
BEGIN
    ALTER TABLE dbo.access_log_entries
        ADD impersonated_by_user_id BIGINT NULL;
END;
GO

IF NOT EXISTS (
    SELECT 1
    FROM sys.indexes
    WHERE name = N'ix_access_log_entries_impersonated_by'
      AND object_id = OBJECT_ID(N'dbo.access_log_entries')
)
BEGIN
    CREATE INDEX ix_access_log_entries_impersonated_by
        ON dbo.access_log_entries (impersonated_by_user_id, created_at DESC)
        WHERE impersonated_by_user_id IS NOT NULL;
END;
GO

-- ---- F. Explicit sis_query Denials ---------------------------------------------------------------------

DENY SELECT, INSERT, UPDATE, DELETE ON dbo.impersonation_sessions TO sis_query;
IF DATABASE_PRINCIPAL_ID(N'sis_app') IS NOT NULL
BEGIN
    DENY DELETE ON dbo.impersonation_sessions TO sis_app;
END;
GO
