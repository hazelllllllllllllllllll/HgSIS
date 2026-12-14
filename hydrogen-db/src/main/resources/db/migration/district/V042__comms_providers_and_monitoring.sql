-- District database: Production Communications Providers (SMTP + Twilio) & Delivery Monitoring (V042).
--
-- Strict SQL Server & Hydrogen invariants:
--   * BIGINT IDENTITY(1,1) PKs everywhere; DATETIME2(3) UTC timestamps.
--   * Exact integer/bit numeric types only (no approximate floating-point columns).
--   * ON DELETE NO ACTION on every foreign key (no cascading deletes).
--   * Ownership-chained reporting_comms.* view with sis_internal inline TVF (no row-level security policies).
--   * Append-only dbo.comms_delivery_events enforced by THROW 51025 on UPDATE/DELETE; zero plaintext PII
--     (SHA-256 recipient_hash_sha256 only).
--   * Set-based audit trigger on dbo.comms_provider_configs into dbo.record_changes recording ONLY
--     secret_ciphertext_sha256 (never raw secrets or raw ciphertext).
--   * Explicit DENY SELECT, INSERT, UPDATE, DELETE on both new base tables to sis_query.

-- ---- A. Permissions (sort_order 2100-2140; dual-synced permissions + role_permissions) ----------------

INSERT INTO dbo.permissions (permission_key, area, label, description, sensitive, default_role_keys, sort_order)
SELECT v.permission_key, v.area, v.label, v.description, v.sensitive, v.default_role_keys, v.sort_order
FROM (VALUES
    (N'comms.view',      N'Outreach', N'View communications health & delivery log',
     N'View SMTP and Twilio provider status, webhook endpoints, and anonymized delivery health events.',
     0, N'district_admin,school_admin,it_technician', 2100),
    (N'comms.manage',    N'Outreach', N'Configure SMTP & Twilio providers',
     N'Configure district SMTP email relay and Twilio SMS/voice credentials stored encrypted at rest.',
     1, N'district_admin', 2110),
    (N'comms.test_send', N'Outreach', N'Send test email or SMS',
     N'Dispatch a verification test email or compliance-checked test SMS through configured district providers.',
     0, N'district_admin,it_technician', 2120)
) AS v (permission_key, area, label, description, sensitive, default_role_keys, sort_order)
WHERE NOT EXISTS (
    SELECT 1 FROM dbo.permissions AS p WHERE p.permission_key = v.permission_key
);

UPDATE p
SET p.default_role_keys = v.default_role_keys
FROM dbo.permissions AS p
JOIN (VALUES
    (N'comms.view',      N'district_admin,school_admin,it_technician'),
    (N'comms.manage',    N'district_admin'),
    (N'comms.test_send', N'district_admin,it_technician')
) AS v (permission_key, default_role_keys) ON v.permission_key = p.permission_key
WHERE p.default_role_keys <> v.default_role_keys;

INSERT INTO dbo.role_permissions (role_id, permission_key)
SELECT r.id, p.permission_key
FROM dbo.permissions AS p
CROSS APPLY STRING_SPLIT(p.default_role_keys, N',') AS d
JOIN dbo.roles AS r
    ON r.role_key COLLATE DATABASE_DEFAULT = LTRIM(RTRIM(d.value)) COLLATE DATABASE_DEFAULT
WHERE p.sort_order BETWEEN 2100 AND 2140
  AND NOT EXISTS (
      SELECT 1 FROM dbo.role_permissions AS rp
      WHERE rp.role_id = r.id AND rp.permission_key = p.permission_key
  );
GO

-- ---- B. Provider Configuration & Append-Only Delivery Event Tables ------------------------------------

CREATE TABLE dbo.comms_provider_configs (
    id                 BIGINT IDENTITY(1,1) NOT NULL,
    provider_type      NVARCHAR(16)   COLLATE Latin1_General_100_CI_AS NOT NULL,
    enabled            BIT            NOT NULL CONSTRAINT df_cpc_enabled DEFAULT 0,
    host               NVARCHAR(255)  COLLATE Latin1_General_100_CI_AS NULL,
    port               INT            NULL,
    tls_mode           NVARCHAR(16)   COLLATE Latin1_General_100_CI_AS NULL,
    username           NVARCHAR(255)  COLLATE Latin1_General_100_CI_AS NULL,
    from_address       NVARCHAR(320)  COLLATE Latin1_General_100_CI_AS NULL,
    from_name          NVARCHAR(160)  NULL,
    account_sid        NVARCHAR(64)   COLLATE Latin1_General_100_CS_AS NULL,
    from_phone_e164    NVARCHAR(30)   COLLATE Latin1_General_100_CI_AS NULL,
    webhook_base_url   NVARCHAR(512)  COLLATE Latin1_General_100_CI_AS NULL,
    secret_ciphertext  NVARCHAR(MAX)  NULL,
    kek_version        NVARCHAR(64)   COLLATE Latin1_General_100_CS_AS NULL,
    last_tested_at     DATETIME2(3)   NULL,
    last_test_status   NVARCHAR(24)   COLLATE Latin1_General_100_CI_AS NULL,
    last_test_message  NVARCHAR(400)  NULL,
    updated_by_user_id BIGINT         NULL,
    row_version        ROWVERSION     NOT NULL,
    created_at         DATETIME2(3)   NOT NULL CONSTRAINT df_cpc_created DEFAULT SYSUTCDATETIME(),
    updated_at         DATETIME2(3)   NOT NULL CONSTRAINT df_cpc_updated DEFAULT SYSUTCDATETIME(),
    CONSTRAINT pk_comms_provider_configs PRIMARY KEY (id),
    CONSTRAINT uq_comms_provider_configs_type UNIQUE (provider_type),
    CONSTRAINT fk_cpc_updated_by FOREIGN KEY (updated_by_user_id)
        REFERENCES dbo.users (id) ON DELETE NO ACTION,
    CONSTRAINT ck_cpc_provider_type CHECK (provider_type IN (N'smtp', N'twilio')),
    CONSTRAINT ck_cpc_port CHECK (port IS NULL OR port BETWEEN 1 AND 65535),
    CONSTRAINT ck_cpc_tls_mode CHECK (tls_mode IS NULL OR tls_mode IN (N'starttls', N'smtps')),
    CONSTRAINT ck_cpc_test_status CHECK (last_test_status IS NULL OR last_test_status IN (N'succeeded', N'failed')),
    CONSTRAINT ck_cpc_secret_kek CHECK (secret_ciphertext IS NULL OR kek_version IS NOT NULL)
);

CREATE TABLE dbo.comms_delivery_events (
    id                    BIGINT IDENTITY(1,1) NOT NULL,
    channel               NVARCHAR(24)   COLLATE Latin1_General_100_CI_AS NOT NULL,
    provider_type         NVARCHAR(16)   COLLATE Latin1_General_100_CI_AS NOT NULL,
    status                NVARCHAR(32)   COLLATE Latin1_General_100_CI_AS NOT NULL,
    external_message_id   NVARCHAR(128)  COLLATE Latin1_General_100_CS_AS NULL,
    recipient_hash_sha256 CHAR(64)       COLLATE Latin1_General_100_CI_AS NOT NULL,
    http_status           INT            NULL,
    error_code            NVARCHAR(64)   COLLATE Latin1_General_100_CI_AS NULL,
    error_summary         NVARCHAR(400)  NULL,
    created_at            DATETIME2(3)   NOT NULL CONSTRAINT df_cde_created DEFAULT SYSUTCDATETIME(),
    CONSTRAINT pk_comms_delivery_events PRIMARY KEY (id),
    CONSTRAINT ck_cde_channel CHECK (channel IN (
        N'email_otp', N'email_outreach', N'email_report', N'sms', N'voice', N'test'
    )),
    CONSTRAINT ck_cde_provider CHECK (provider_type IN (N'smtp', N'twilio', N'env_smtp', N'env_twilio', N'none')),
    CONSTRAINT ck_cde_status CHECK (status IN (
        N'sent', N'delivered', N'failed', N'bounced',
        N'suppressed_opt_out', N'suppressed_quiet_hours',
        N'inbound_stop', N'inbound_start', N'inbound_help'
    )),
    CONSTRAINT ck_cde_hash_len CHECK (LEN(recipient_hash_sha256) = 64)
);

CREATE INDEX ix_comms_delivery_events_created
    ON dbo.comms_delivery_events (created_at DESC, id DESC)
    INCLUDE (channel, provider_type, status);
CREATE INDEX ix_comms_delivery_events_channel_status
    ON dbo.comms_delivery_events (channel, status, created_at DESC);
CREATE INDEX ix_comms_delivery_events_ext_id
    ON dbo.comms_delivery_events (external_message_id)
    WHERE external_message_id IS NOT NULL;
GO

-- ---- C. Immutability Trigger (THROW 51025) & SHA-256-Only Audit Trigger -------------------------------

CREATE TRIGGER dbo.trg_comms_delivery_events_immutable
ON dbo.comms_delivery_events
AFTER UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;
    THROW 51025, N'dbo.comms_delivery_events is strictly append-only and cannot be updated or deleted.', 1;
END;
GO

-- Provider config audit trigger: records ONLY SHA-256 digest of secret_ciphertext under
-- column name secret_ciphertext_sha256 (never raw secrets or raw ciphertext).
CREATE TRIGGER dbo.trg_comms_provider_configs_record_changes
ON dbo.comms_provider_configs
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;
    INSERT INTO dbo.record_changes (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'comms_provider_configs', COALESCE(i.id, d.id),
        CASE WHEN d.id IS NULL THEN 'INSERT' WHEN i.id IS NULL THEN 'DELETE' ELSE 'UPDATE' END,
        c.column_name, c.old_value, c.new_value,
        TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_actor_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
    FROM inserted AS i FULL OUTER JOIN deleted AS d ON d.id = i.id
    CROSS APPLY (VALUES
        (N'provider_type',    CAST(d.provider_type AS NVARCHAR(4000))    COLLATE Latin1_General_100_BIN2, CAST(i.provider_type AS NVARCHAR(4000))    COLLATE Latin1_General_100_BIN2),
        (N'enabled',          CAST(d.enabled AS NVARCHAR(4000))          COLLATE Latin1_General_100_BIN2, CAST(i.enabled AS NVARCHAR(4000))          COLLATE Latin1_General_100_BIN2),
        (N'host',             CAST(d.host AS NVARCHAR(4000))             COLLATE Latin1_General_100_BIN2, CAST(i.host AS NVARCHAR(4000))             COLLATE Latin1_General_100_BIN2),
        (N'port',             CAST(d.port AS NVARCHAR(4000))             COLLATE Latin1_General_100_BIN2, CAST(i.port AS NVARCHAR(4000))             COLLATE Latin1_General_100_BIN2),
        (N'tls_mode',         CAST(d.tls_mode AS NVARCHAR(4000))         COLLATE Latin1_General_100_BIN2, CAST(i.tls_mode AS NVARCHAR(4000))         COLLATE Latin1_General_100_BIN2),
        (N'username',         CAST(d.username AS NVARCHAR(4000))         COLLATE Latin1_General_100_BIN2, CAST(i.username AS NVARCHAR(4000))         COLLATE Latin1_General_100_BIN2),
        (N'from_address',     CAST(d.from_address AS NVARCHAR(4000))     COLLATE Latin1_General_100_BIN2, CAST(i.from_address AS NVARCHAR(4000))     COLLATE Latin1_General_100_BIN2),
        (N'from_name',        CAST(d.from_name AS NVARCHAR(4000))        COLLATE Latin1_General_100_BIN2, CAST(i.from_name AS NVARCHAR(4000))        COLLATE Latin1_General_100_BIN2),
        (N'account_sid',      CAST(d.account_sid AS NVARCHAR(4000))      COLLATE Latin1_General_100_BIN2, CAST(i.account_sid AS NVARCHAR(4000))      COLLATE Latin1_General_100_BIN2),
        (N'from_phone_e164',  CAST(d.from_phone_e164 AS NVARCHAR(4000))  COLLATE Latin1_General_100_BIN2, CAST(i.from_phone_e164 AS NVARCHAR(4000))  COLLATE Latin1_General_100_BIN2),
        (N'webhook_base_url', CAST(d.webhook_base_url AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.webhook_base_url AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'kek_version',      CAST(d.kek_version AS NVARCHAR(4000))      COLLATE Latin1_General_100_BIN2, CAST(i.kek_version AS NVARCHAR(4000))      COLLATE Latin1_General_100_BIN2),
        (N'last_test_status', CAST(d.last_test_status AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.last_test_status AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'secret_ciphertext_sha256',
            CASE WHEN d.secret_ciphertext IS NULL THEN NULL ELSE CONVERT(NVARCHAR(64), HASHBYTES('SHA2_256', d.secret_ciphertext), 2) END COLLATE Latin1_General_100_BIN2,
            CASE WHEN i.secret_ciphertext IS NULL THEN NULL ELSE CONVERT(NVARCHAR(64), HASHBYTES('SHA2_256', i.secret_ciphertext), 2) END COLLATE Latin1_General_100_BIN2)
    ) AS c (column_name, old_value, new_value)
    WHERE (c.old_value IS NULL AND c.new_value IS NOT NULL)
       OR (c.old_value IS NOT NULL AND c.new_value IS NULL)
       OR c.old_value <> c.new_value
       OR DATALENGTH(c.old_value) <> DATALENGTH(c.new_value);
END;
GO

-- ---- D. Explicit sis_query Denials & Ownership-Chained reporting_comms View ---------------------------

DENY SELECT, INSERT, UPDATE, DELETE ON dbo.comms_provider_configs TO sis_query;
DENY SELECT, INSERT, UPDATE, DELETE ON dbo.comms_delivery_events TO sis_query;
GO

IF SCHEMA_ID(N'reporting_comms') IS NULL
    EXEC(N'CREATE SCHEMA reporting_comms AUTHORIZATION dbo');
GO

GRANT SELECT ON SCHEMA::reporting_comms TO sis_query;
GO

CREATE OR ALTER FUNCTION sis_internal.has_comms_view_access()
RETURNS TABLE
AS
RETURN (
    SELECT 1 AS allowed
    WHERE EXISTS (
        SELECT 1
        FROM dbo.user_role_assignments AS ura
        JOIN dbo.roles AS r ON r.id = ura.role_id
        JOIN dbo.users AS u ON u.id = ura.user_id
        JOIN dbo.role_permissions AS rp ON rp.role_id = r.id
             AND rp.permission_key IN (N'comms.view', N'comms.manage')
        WHERE ura.active = 1
          AND (ura.ended_at IS NULL OR ura.ended_at > SYSUTCDATETIME())
          AND u.status = N'active'
          AND ura.user_id = TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
    )
);
GO

DENY SELECT ON sis_internal.has_comms_view_access TO sis_query;
GO

-- Daily aggregate communications delivery counts (zero recipient hashes, zero secrets, zero PII).
CREATE OR ALTER VIEW reporting_comms.delivery_summary_v
AS
SELECT
    CAST(e.created_at AS DATE) AS event_date,
    e.channel COLLATE DATABASE_DEFAULT AS channel,
    e.provider_type COLLATE DATABASE_DEFAULT AS provider_type,
    e.status COLLATE DATABASE_DEFAULT AS status,
    COUNT(*) AS event_count
FROM dbo.comms_delivery_events AS e
WHERE EXISTS (SELECT 1 FROM sis_internal.has_comms_view_access())
GROUP BY CAST(e.created_at AS DATE), e.channel, e.provider_type, e.status;
GO
