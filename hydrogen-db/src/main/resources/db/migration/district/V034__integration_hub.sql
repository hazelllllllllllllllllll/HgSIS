-- District database: Central Integration Hub & Service Integration Pages (V034).
--
-- Strict SQL Server & Hydrogen invariants:
--   * BIGINT IDENTITY(1,1) PKs everywhere; DATETIME2(3) UTC timestamps.
--   * Exact numeric types only (zero FLOAT/REAL).
--   * ON DELETE NO ACTION on every foreign key (zero ON DELETE CASCADE).
--   * Zero CREATE SECURITY POLICY (ownership-chained reporting_integrations.* views in V035).
--   * Append-only dbo.integration_activity_logs enforced by THROW 51020 on UPDATE/DELETE.
--   * Set-based audit triggers into dbo.record_changes (SHA-256 hash ONLY on credentials ciphertext).
--   * Explicit DENY SELECT, INSERT, UPDATE, DELETE on all 4 new base tables to sis_query.

-- ---- A. District module switch & 7 permissions (sort_order 1700-1760) ----------------------------------

IF NOT EXISTS (SELECT 1 FROM dbo.district_modules WHERE module_key = N'integrations')
    INSERT INTO dbo.district_modules (module_key, enabled) VALUES (N'integrations', 1);
GO

INSERT INTO dbo.permissions (permission_key, area, label, description, sensitive, default_role_keys, sort_order)
SELECT v.permission_key, v.area, v.label, v.description, v.sensitive, v.default_role_keys, v.sort_order
FROM (VALUES
    (N'integrations.hub',            N'Integrations', N'Integration hub',           N'Show Integrations in navigation and view external service health, posture, and aggregate operational metrics.', 0, N'district_admin,it_technician', 1700),
    (N'integrations.manage',         N'Integrations', N'Manage integrations',       N'Configure external service settings, toggle building scope, pause or resume connections, and connect new services.', 1, N'district_admin', 1710),
    (N'integrations.credentials',    N'Integrations', N'Integration credentials',   N'Enter, rotate, or revoke encrypted API tokens, OAuth client secrets, SFTP keys, and signing secrets.', 1, N'district_admin', 1720),
    (N'integrations.sync_run',       N'Integrations', N'Run integration syncs',     N'Run connection checks, trigger manual syncs, and retry failed sync batches across connected services.', 0, N'district_admin,it_technician', 1730),
    (N'integrations.webhooks',       N'Integrations', N'Manage outbound webhooks',  N'Create, edit, rotate signing secrets on, and disable outbound webhook subscriptions.', 1, N'district_admin', 1740),
    (N'integrations.oauth_apps',     N'Integrations', N'Manage OAuth applications', N'Register, approve, inspect scopes on, and revoke district-level OAuth 2.0 third-party applications.', 1, N'district_admin', 1750),
    (N'todos.integrations_attention', N'To-Dos',      N'Receives "Integration issues"', N'Alerts staff when a connected external service has failed sync batches, expiring credentials, or degraded health.', 0, N'district_admin,it_technician', 1760)
) AS v (permission_key, area, label, description, sensitive, default_role_keys, sort_order)
WHERE NOT EXISTS (
    SELECT 1 FROM dbo.permissions AS p WHERE p.permission_key = v.permission_key
);

-- Keep default_role_keys in sync if permissions already existed.
UPDATE p
SET p.default_role_keys = v.default_role_keys
FROM dbo.permissions AS p
JOIN (VALUES
    (N'integrations.hub',             N'district_admin,it_technician'),
    (N'integrations.manage',          N'district_admin'),
    (N'integrations.credentials',     N'district_admin'),
    (N'integrations.sync_run',        N'district_admin,it_technician'),
    (N'integrations.webhooks',        N'district_admin'),
    (N'integrations.oauth_apps',      N'district_admin'),
    (N'todos.integrations_attention', N'district_admin,it_technician')
) AS v (permission_key, default_role_keys) ON v.permission_key = p.permission_key
WHERE p.default_role_keys <> v.default_role_keys;

-- Grant all 7 new integration permissions to their default built-in roles.
INSERT INTO dbo.role_permissions (role_id, permission_key)
SELECT r.id, p.permission_key
FROM dbo.permissions AS p
CROSS APPLY STRING_SPLIT(p.default_role_keys, N',') AS d
JOIN dbo.roles AS r ON r.role_key = LTRIM(RTRIM(d.value))
WHERE (p.permission_key LIKE N'integrations.%' OR p.permission_key = N'todos.integrations_attention')
  AND NOT EXISTS (
      SELECT 1 FROM dbo.role_permissions AS rp
      WHERE rp.role_id = r.id AND rp.permission_key = p.permission_key
  );
GO

-- ---- B. 4 Core Integration Hub Tables (ON DELETE NO ACTION everywhere) ---------------------------------

-- 1. One row per configured, paused, or disabled external service in the district.
CREATE TABLE dbo.integration_connections (
    id                               BIGINT IDENTITY(1,1) NOT NULL,
    service_key                      NVARCHAR(64)   COLLATE Latin1_General_100_CI_AS NOT NULL,
    status                           NVARCHAR(24)   COLLATE Latin1_General_100_CI_AS NOT NULL CONSTRAINT df_int_conn_status DEFAULT N'connected',
    transport_mode                   NVARCHAR(24)   COLLATE Latin1_General_100_CI_AS NOT NULL CONSTRAINT df_int_conn_mode DEFAULT N'simulator',
    endpoint_url                     NVARCHAR(512)  COLLATE Latin1_General_100_CI_AS NULL,
    config_json                      NVARCHAR(MAX)  NOT NULL CONSTRAINT df_int_conn_cfg DEFAULT N'{}',
    credentials_ciphertext           NVARCHAR(MAX)  NULL,
    previous_credentials_ciphertext  NVARCHAR(MAX)  NULL,
    rotation_grace_until             DATETIME2(3)   NULL,
    secret_expires_at                DATETIME2(3)   NULL,
    last_sync_at                     DATETIME2(3)   NULL,
    last_health_check_at             DATETIME2(3)   NULL,
    last_health_ok                   BIT            NULL,
    last_health_latency_ms           INT            NULL,
    last_health_summary              NVARCHAR(400)  NULL,
    updated_by_user_id               BIGINT         NULL,
    row_version                      ROWVERSION     NOT NULL,
    created_at                       DATETIME2(3)   NOT NULL CONSTRAINT df_int_conn_created DEFAULT SYSUTCDATETIME(),
    updated_at                       DATETIME2(3)   NOT NULL CONSTRAINT df_int_conn_updated DEFAULT SYSUTCDATETIME(),
    CONSTRAINT pk_integration_connections PRIMARY KEY (id),
    CONSTRAINT uq_integration_connections_service_key UNIQUE (service_key),
    CONSTRAINT fk_integration_connections_user FOREIGN KEY (updated_by_user_id)
        REFERENCES dbo.users (id) ON DELETE NO ACTION,
    CONSTRAINT ck_integration_connections_status CHECK (status IN (N'connected', N'attention', N'paused', N'disabled')),
    CONSTRAINT ck_integration_connections_mode CHECK (transport_mode IN (N'live', N'simulator', N'csv_manual')),
    CONSTRAINT ck_integration_connections_cfg_json CHECK (ISJSON(config_json) = 1),
    CONSTRAINT ck_integration_connections_latency CHECK (last_health_latency_ms IS NULL OR last_health_latency_ms >= 0)
);

CREATE INDEX ix_integration_connections_status
    ON dbo.integration_connections (status, service_key);

-- 2. Per-building enablement and external school code mappings.
CREATE TABLE dbo.integration_school_scopes (
    id                   BIGINT IDENTITY(1,1) NOT NULL,
    connection_id        BIGINT         NOT NULL,
    school_id            BIGINT         NOT NULL,
    enabled              BIT            NOT NULL CONSTRAINT df_int_scope_enabled DEFAULT 1,
    external_school_code NVARCHAR(128)  COLLATE Latin1_General_100_CI_AS NULL,
    linked_record_count  INT            NOT NULL CONSTRAINT df_int_scope_linked DEFAULT 0,
    last_activity_at     DATETIME2(3)   NULL,
    updated_at           DATETIME2(3)   NOT NULL CONSTRAINT df_int_scope_updated DEFAULT SYSUTCDATETIME(),
    CONSTRAINT pk_integration_school_scopes PRIMARY KEY (id),
    CONSTRAINT uq_integration_school_scopes_conn_school UNIQUE (connection_id, school_id),
    CONSTRAINT fk_integration_school_scopes_conn FOREIGN KEY (connection_id)
        REFERENCES dbo.integration_connections (id) ON DELETE NO ACTION,
    CONSTRAINT fk_integration_school_scopes_school FOREIGN KEY (school_id)
        REFERENCES dbo.schools (id) ON DELETE NO ACTION,
    CONSTRAINT ck_integration_school_scopes_linked CHECK (linked_record_count >= 0)
);

CREATE INDEX ix_integration_school_scopes_school
    ON dbo.integration_school_scopes (school_id, connection_id);

-- 3. APPEND-ONLY operational ledger (protected by trg_integration_activity_logs_immutable -> THROW 51020).
CREATE TABLE dbo.integration_activity_logs (
    id                  BIGINT IDENTITY(1,1) NOT NULL,
    connection_id       BIGINT         NOT NULL,
    correlation_id      NVARCHAR(64)   COLLATE Latin1_General_100_CI_AS NOT NULL,
    operation_type      NVARCHAR(48)   COLLATE Latin1_General_100_CI_AS NOT NULL,
    operation_label     NVARCHAR(240)  NOT NULL,
    status              NVARCHAR(20)   COLLATE Latin1_General_100_CI_AS NOT NULL,
    record_count        INT            NOT NULL CONSTRAINT df_int_log_records DEFAULT 0,
    duration_ms         INT            NULL,
    detail_summary      NVARCHAR(600)  NULL,
    contains_masked_pii BIT            NOT NULL CONSTRAINT df_int_log_pii DEFAULT 0,
    retryable           BIT            NOT NULL CONSTRAINT df_int_log_retryable DEFAULT 0,
    retried_by_log_id   BIGINT         NULL,
    retried_from_log_id BIGINT         NULL,
    actor_user_id       BIGINT         NULL,
    created_at          DATETIME2(3)   NOT NULL CONSTRAINT df_int_log_created DEFAULT SYSUTCDATETIME(),
    CONSTRAINT pk_integration_activity_logs PRIMARY KEY (id),
    CONSTRAINT fk_integration_activity_logs_conn FOREIGN KEY (connection_id)
        REFERENCES dbo.integration_connections (id) ON DELETE NO ACTION,
    CONSTRAINT fk_integration_activity_logs_retried_from FOREIGN KEY (retried_from_log_id)
        REFERENCES dbo.integration_activity_logs (id) ON DELETE NO ACTION,
    CONSTRAINT fk_integration_activity_logs_actor FOREIGN KEY (actor_user_id)
        REFERENCES dbo.users (id) ON DELETE NO ACTION,
    CONSTRAINT ck_integration_activity_logs_op CHECK (operation_type IN (
        N'sync', N'grade_passback', N'health_check', N'webhook_delivery',
        N'xml_export', N'csv_import', N'secret_rotate', N'config_update',
        N'retry', N'connect', N'disconnect', N'pause', N'resume'
    )),
    CONSTRAINT ck_integration_activity_logs_status CHECK (status IN (N'succeeded', N'exceptions', N'failed')),
    CONSTRAINT ck_integration_activity_logs_records CHECK (record_count >= 0),
    CONSTRAINT ck_integration_activity_logs_duration CHECK (duration_ms IS NULL OR duration_ms >= 0)
);

CREATE INDEX ix_integration_activity_logs_conn_created
    ON dbo.integration_activity_logs (connection_id, created_at DESC, id DESC);
CREATE INDEX ix_integration_activity_logs_retried_from
    ON dbo.integration_activity_logs (retried_from_log_id)
    WHERE retried_from_log_id IS NOT NULL;

-- 4. Active actionable issues driving Hub Needs Attention panel & Smart Home todos.integrations_attention.
CREATE TABLE dbo.integration_attention_items (
    id            BIGINT IDENTITY(1,1) NOT NULL,
    connection_id BIGINT         NOT NULL,
    issue_key     NVARCHAR(120)  COLLATE Latin1_General_100_CI_AS NOT NULL,
    severity      NVARCHAR(16)   COLLATE Latin1_General_100_CI_AS NOT NULL,
    title         NVARCHAR(200)  NOT NULL,
    detail        NVARCHAR(600)  NOT NULL,
    item_count    INT            NOT NULL CONSTRAINT df_int_attn_count DEFAULT 1,
    action_href   NVARCHAR(256)  NULL,
    resolved_at   DATETIME2(3)   NULL,
    created_at    DATETIME2(3)   NOT NULL CONSTRAINT df_int_attn_created DEFAULT SYSUTCDATETIME(),
    CONSTRAINT pk_integration_attention_items PRIMARY KEY (id),
    CONSTRAINT fk_integration_attention_items_conn FOREIGN KEY (connection_id)
        REFERENCES dbo.integration_connections (id) ON DELETE NO ACTION,
    CONSTRAINT ck_integration_attention_items_sev CHECK (severity IN (N'warn', N'critical')),
    CONSTRAINT ck_integration_attention_items_count CHECK (item_count >= 0)
);

CREATE UNIQUE INDEX ux_integration_attention_open
    ON dbo.integration_attention_items (connection_id, issue_key)
    WHERE resolved_at IS NULL;
CREATE INDEX ix_integration_attention_open_conn
    ON dbo.integration_attention_items (connection_id, severity)
    WHERE resolved_at IS NULL;
GO

-- ---- C. Non-breaking partner branding columns on dbo.oauth_clients -------------------------------------

IF OBJECT_ID(N'dbo.oauth_clients', N'U') IS NOT NULL
BEGIN
    IF COL_LENGTH(N'dbo.oauth_clients', N'logo_key') IS NULL
        ALTER TABLE dbo.oauth_clients ADD logo_key NVARCHAR(64) COLLATE Latin1_General_100_CI_AS NULL;
    IF COL_LENGTH(N'dbo.oauth_clients', N'publisher_name') IS NULL
        ALTER TABLE dbo.oauth_clients ADD publisher_name NVARCHAR(160) COLLATE Latin1_General_100_CI_AI_SC NULL;
END;
GO

-- ---- D. Append-only ledger trigger (THROW 51020) & set-based SHA-256-only audit triggers ---------------

CREATE TRIGGER dbo.trg_integration_activity_logs_immutable
ON dbo.integration_activity_logs
AFTER UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;
    THROW 51020, N'integration_activity_logs is append-only.', 1;
END;
GO

-- Connection audit trigger: records ONLY SHA-256 hashes of credentials_ciphertext and
-- previous_credentials_ciphertext (never plaintext secrets or raw ciphertext).
CREATE TRIGGER dbo.trg_integration_connections_record_changes
ON dbo.integration_connections
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;
    INSERT INTO dbo.record_changes (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'integration_connections', COALESCE(i.id, d.id),
        CASE WHEN d.id IS NULL THEN 'INSERT' WHEN i.id IS NULL THEN 'DELETE' ELSE 'UPDATE' END,
        c.column_name, c.old_value, c.new_value,
        TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_actor_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
    FROM inserted AS i FULL OUTER JOIN deleted AS d ON d.id = i.id
    CROSS APPLY (VALUES
        (N'service_key', CAST(d.service_key AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.service_key AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'status', CAST(d.status AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.status AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'transport_mode', CAST(d.transport_mode AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.transport_mode AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'endpoint_url', CAST(d.endpoint_url AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.endpoint_url AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'rotation_grace_until', CAST(d.rotation_grace_until AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.rotation_grace_until AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'secret_expires_at', CAST(d.secret_expires_at AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.secret_expires_at AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'credentials_ciphertext_sha256',
            CASE WHEN d.credentials_ciphertext IS NULL THEN NULL ELSE CONVERT(NVARCHAR(64), HASHBYTES('SHA2_256', d.credentials_ciphertext), 2) END COLLATE Latin1_General_100_BIN2,
            CASE WHEN i.credentials_ciphertext IS NULL THEN NULL ELSE CONVERT(NVARCHAR(64), HASHBYTES('SHA2_256', i.credentials_ciphertext), 2) END COLLATE Latin1_General_100_BIN2),
        (N'previous_credentials_ciphertext_sha256',
            CASE WHEN d.previous_credentials_ciphertext IS NULL THEN NULL ELSE CONVERT(NVARCHAR(64), HASHBYTES('SHA2_256', d.previous_credentials_ciphertext), 2) END COLLATE Latin1_General_100_BIN2,
            CASE WHEN i.previous_credentials_ciphertext IS NULL THEN NULL ELSE CONVERT(NVARCHAR(64), HASHBYTES('SHA2_256', i.previous_credentials_ciphertext), 2) END COLLATE Latin1_General_100_BIN2)
    ) AS c (column_name, old_value, new_value)
    WHERE (c.old_value IS NULL AND c.new_value IS NOT NULL)
       OR (c.old_value IS NOT NULL AND c.new_value IS NULL)
       OR c.old_value <> c.new_value
       OR DATALENGTH(c.old_value) <> DATALENGTH(c.new_value);
END;
GO

CREATE TRIGGER dbo.trg_integration_school_scopes_record_changes
ON dbo.integration_school_scopes
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;
    INSERT INTO dbo.record_changes (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'integration_school_scopes', COALESCE(i.id, d.id),
        CASE WHEN d.id IS NULL THEN 'INSERT' WHEN i.id IS NULL THEN 'DELETE' ELSE 'UPDATE' END,
        c.column_name, c.old_value, c.new_value,
        TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_actor_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
    FROM inserted AS i FULL OUTER JOIN deleted AS d ON d.id = i.id
    CROSS APPLY (VALUES
        (N'connection_id', CAST(d.connection_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.connection_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'school_id', CAST(d.school_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.school_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'enabled', CAST(d.enabled AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.enabled AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'external_school_code', CAST(d.external_school_code AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.external_school_code AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2)
    ) AS c (column_name, old_value, new_value)
    WHERE (c.old_value IS NULL AND c.new_value IS NOT NULL)
       OR (c.old_value IS NOT NULL AND c.new_value IS NULL)
       OR c.old_value <> c.new_value
       OR DATALENGTH(c.old_value) <> DATALENGTH(c.new_value);
END;
GO

CREATE TRIGGER dbo.trg_integration_attention_items_record_changes
ON dbo.integration_attention_items
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;
    INSERT INTO dbo.record_changes (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'integration_attention_items', COALESCE(i.id, d.id),
        CASE WHEN d.id IS NULL THEN 'INSERT' WHEN i.id IS NULL THEN 'DELETE' ELSE 'UPDATE' END,
        c.column_name, c.old_value, c.new_value,
        TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_actor_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
    FROM inserted AS i FULL OUTER JOIN deleted AS d ON d.id = i.id
    CROSS APPLY (VALUES
        (N'issue_key', CAST(d.issue_key AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.issue_key AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'severity', CAST(d.severity AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.severity AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'item_count', CAST(d.item_count AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.item_count AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'resolved_at', CAST(d.resolved_at AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.resolved_at AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2)
    ) AS c (column_name, old_value, new_value)
    WHERE (c.old_value IS NULL AND c.new_value IS NOT NULL)
       OR (c.old_value IS NOT NULL AND c.new_value IS NULL)
       OR c.old_value <> c.new_value
       OR DATALENGTH(c.old_value) <> DATALENGTH(c.new_value);
END;
GO

-- ---- E. Explicit DENY to sis_query on all 4 new base tables --------------------------------------------

DENY SELECT, INSERT, UPDATE, DELETE ON dbo.integration_connections TO sis_query;
DENY SELECT, INSERT, UPDATE, DELETE ON dbo.integration_school_scopes TO sis_query;
DENY SELECT, INSERT, UPDATE, DELETE ON dbo.integration_activity_logs TO sis_query;
DENY SELECT, INSERT, UPDATE, DELETE ON dbo.integration_attention_items TO sis_query;
GO
