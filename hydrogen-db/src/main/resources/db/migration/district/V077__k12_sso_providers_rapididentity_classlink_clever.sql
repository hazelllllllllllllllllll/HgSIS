-- District database: K-12 Identity Providers & Portal SSO — RapidIdentity, ClassLink, and Clever (V077).
--
-- Wave I2 — Track I2-A:
--   * Dual-seeds permission security.sso_providers_manage (area = N'district', sort_order = 2810,
--     sensitive = 1, default_role_keys = N'district_admin') into BOTH dbo.permissions and
--     dbo.role_permissions using COLLATE DATABASE_DEFAULT.
--   * Idempotently widens ck_district_oidc_configs_provider on dbo.district_oidc_configs to include
--     N'rapididentity', N'classlink', and N'clever' alongside N'entra', N'google', N'workos', N'generic'.
--   * Idempotently adds K-12 SSO configuration columns to dbo.district_oidc_configs:
--     external_district_id, authorization_uri, token_uri, userinfo_uri, sis_id_claim, and
--     allow_student_portal_sso (BIT NOT NULL DEFAULT 1).
--   * Attaches set-based dbo.record_changes audit trigger dbo.trg_district_oidc_configs_record_changes
--     logging ONLY client_secret_sha256 (SHA-256 hash of client_secret_ciphertext — never raw secrets).
--   * Explicitly DENYs SELECT, INSERT, UPDATE, DELETE on dbo.district_oidc_configs to sis_query.
--
-- Strict SQL Server invariants:
--   * Exact numeric types only (INT, BIGINT, BIT; zero FLOAT / REAL).
--   * NVARCHAR, DATETIME2(3) UTC timestamps (SYSUTCDATETIME()), COLLATE DATABASE_DEFAULT,
--     ON DELETE NO ACTION on every foreign key (zero CASCADE / SET NULL).

-- ---- A. Permission Dual-Sync (sort_order = 2810; COLLATE DATABASE_DEFAULT) ------------------------------

INSERT INTO dbo.permissions (permission_key, area, label, description, sensitive, default_role_keys, sort_order)
SELECT v.permission_key, v.area, v.label, v.description, v.sensitive, v.default_role_keys, v.sort_order
FROM (VALUES
    (N'security.sso_providers_manage', N'district', N'Identity Providers (SSO)',
     N'Configure RapidIdentity, ClassLink, Clever, Google Workspace, Microsoft Entra ID, and generic OIDC single sign-on providers for district staff and student portals.',
     1, N'district_admin', 2810)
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
    (N'security.sso_providers_manage', N'district_admin')
) AS v (permission_key, default_role_keys)
    ON v.permission_key COLLATE DATABASE_DEFAULT = p.permission_key COLLATE DATABASE_DEFAULT
WHERE p.default_role_keys COLLATE DATABASE_DEFAULT <> v.default_role_keys COLLATE DATABASE_DEFAULT;

INSERT INTO dbo.role_permissions (role_id, permission_key)
SELECT r.id, p.permission_key
FROM dbo.permissions AS p
CROSS APPLY STRING_SPLIT(p.default_role_keys, N',') AS d
JOIN dbo.roles AS r
    ON r.role_key COLLATE DATABASE_DEFAULT = LTRIM(RTRIM(d.value)) COLLATE DATABASE_DEFAULT
WHERE p.sort_order = 2810
  AND NOT EXISTS (
      SELECT 1
      FROM dbo.role_permissions AS rp
      WHERE rp.role_id = r.id
        AND rp.permission_key COLLATE DATABASE_DEFAULT = p.permission_key COLLATE DATABASE_DEFAULT
  );
GO

-- ---- B. Idempotently Widen Provider CHECK Constraint on dbo.district_oidc_configs -----------------------

IF EXISTS (
    SELECT 1
    FROM sys.check_constraints
    WHERE name = N'ck_district_oidc_configs_provider'
      AND parent_object_id = OBJECT_ID(N'dbo.district_oidc_configs')
)
BEGIN
    ALTER TABLE dbo.district_oidc_configs
        DROP CONSTRAINT ck_district_oidc_configs_provider;
END;
GO

ALTER TABLE dbo.district_oidc_configs
    ADD CONSTRAINT ck_district_oidc_configs_provider
    CHECK (provider IN (N'entra', N'google', N'workos', N'rapididentity', N'classlink', N'clever', N'generic'));
GO

-- ---- C. Idempotently Add K-12 Portal SSO Columns to dbo.district_oidc_configs ---------------------------

IF COL_LENGTH(N'dbo.district_oidc_configs', N'external_district_id') IS NULL
BEGIN
    ALTER TABLE dbo.district_oidc_configs
        ADD external_district_id NVARCHAR(120) NULL;
END;

IF COL_LENGTH(N'dbo.district_oidc_configs', N'authorization_uri') IS NULL
BEGIN
    ALTER TABLE dbo.district_oidc_configs
        ADD authorization_uri NVARCHAR(500) NULL;
END;

IF COL_LENGTH(N'dbo.district_oidc_configs', N'token_uri') IS NULL
BEGIN
    ALTER TABLE dbo.district_oidc_configs
        ADD token_uri NVARCHAR(500) NULL;
END;

IF COL_LENGTH(N'dbo.district_oidc_configs', N'userinfo_uri') IS NULL
BEGIN
    ALTER TABLE dbo.district_oidc_configs
        ADD userinfo_uri NVARCHAR(500) NULL;
END;

IF COL_LENGTH(N'dbo.district_oidc_configs', N'sis_id_claim') IS NULL
BEGIN
    ALTER TABLE dbo.district_oidc_configs
        ADD sis_id_claim NVARCHAR(100) NULL;
END;

IF COL_LENGTH(N'dbo.district_oidc_configs', N'allow_student_portal_sso') IS NULL
BEGIN
    ALTER TABLE dbo.district_oidc_configs
        ADD allow_student_portal_sso BIT NOT NULL
            CONSTRAINT df_district_oidc_configs_student_sso DEFAULT (1);
END;
GO

-- ---- D. Set-Based dbo.record_changes Audit Trigger (Secret Hash Only) -----------------------------------

CREATE OR ALTER TRIGGER dbo.trg_district_oidc_configs_record_changes
ON dbo.district_oidc_configs
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;

    INSERT INTO dbo.record_changes
        (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'district_oidc_configs',
        CAST(COALESCE(i.id, d.id) AS BIGINT),
        CASE WHEN d.id IS NULL THEN 'INSERT' WHEN i.id IS NULL THEN 'DELETE' ELSE 'UPDATE' END,
        c.column_name,
        c.old_value,
        c.new_value,
        TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_actor_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
    FROM inserted AS i
    FULL OUTER JOIN deleted AS d ON d.id = i.id
    CROSS APPLY (VALUES
        (N'provider',
            CAST(d.provider AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.provider AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'display_name',
            CAST(d.display_name AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.display_name AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'issuer_uri',
            CAST(d.issuer_uri AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.issuer_uri AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'client_id',
            CAST(d.client_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.client_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'scopes',
            CAST(d.scopes AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.scopes AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'require_mfa_amr',
            CAST(d.require_mfa_amr AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.require_mfa_amr AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'allowed_email_domains',
            CAST(d.allowed_email_domains AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.allowed_email_domains AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'external_district_id',
            CAST(d.external_district_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.external_district_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'authorization_uri',
            CAST(d.authorization_uri AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.authorization_uri AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'token_uri',
            CAST(d.token_uri AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.token_uri AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'userinfo_uri',
            CAST(d.userinfo_uri AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.userinfo_uri AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'sis_id_claim',
            CAST(d.sis_id_claim AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.sis_id_claim AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'allow_student_portal_sso',
            CAST(d.allow_student_portal_sso AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.allow_student_portal_sso AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'enabled',
            CAST(d.enabled AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.enabled AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'client_secret_sha256',
            CASE WHEN d.client_secret_ciphertext IS NULL THEN NULL
                 ELSE CONVERT(NVARCHAR(64), HASHBYTES('SHA2_256', d.client_secret_ciphertext), 2) END
                COLLATE Latin1_General_100_BIN2,
            CASE WHEN i.client_secret_ciphertext IS NULL THEN NULL
                 ELSE CONVERT(NVARCHAR(64), HASHBYTES('SHA2_256', i.client_secret_ciphertext), 2) END
                COLLATE Latin1_General_100_BIN2)
    ) AS c (column_name, old_value, new_value)
    WHERE (c.old_value IS NULL AND c.new_value IS NOT NULL)
       OR (c.old_value IS NOT NULL AND c.new_value IS NULL)
       OR c.old_value <> c.new_value
       OR DATALENGTH(c.old_value) <> DATALENGTH(c.new_value);
END;
GO

-- ---- E. Explicit sis_query Denial on Sensitive Identity Provider Config Table ---------------------------

IF DATABASE_PRINCIPAL_ID(N'sis_query') IS NOT NULL
BEGIN
    DENY SELECT, INSERT, UPDATE, DELETE ON dbo.district_oidc_configs TO sis_query;
END;
GO
