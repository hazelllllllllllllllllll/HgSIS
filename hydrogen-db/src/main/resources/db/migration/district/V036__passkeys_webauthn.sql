-- District database: WebAuthn / FIDO2 Passkeys, Security Keys, Challenges, Policy & Auth Events (V036).
--
-- Strict SQL Server & Hydrogen invariants:
--   * BIGINT IDENTITY(1,1) PKs everywhere; DATETIME2(3) UTC timestamps.
--   * Exact numeric types only (zero FLOAT/REAL).
--   * ON DELETE NO ACTION on every foreign key (zero ON DELETE CASCADE).
--   * Zero CREATE SECURITY POLICY.
--   * Set-based audit triggers into dbo.record_changes (metadata/label/revocation ONLY; never raw key blobs).
--   * Append-only dbo.auth_events enforced by THROW 51021 on UPDATE/DELETE.
--   * Explicit DENY SELECT, INSERT, UPDATE, DELETE on all 4 new base tables to sis_query.

-- ---- A. Extend dbo.auth_identities provider check to allow 'passkey' -----------------------------------

ALTER TABLE dbo.auth_identities
    DROP CONSTRAINT ck_auth_identities_provider;

ALTER TABLE dbo.auth_identities
    ADD CONSTRAINT ck_auth_identities_provider
        CHECK (provider IN (N'oidc', N'email_otp', N'local', N'passkey'));
GO

-- ---- B. Permission catalog entry (sort_order 1770, sequential after V034 1700-1760) --------------------

INSERT INTO dbo.permissions (permission_key, area, label, description, sensitive, default_role_keys, sort_order)
SELECT v.permission_key, v.area, v.label, v.description, v.sensitive, v.default_role_keys, v.sort_order
FROM (VALUES
    (N'security.passkeys_manage', N'Staff & district', N'Manage district passkeys',
     N'Configure district passkey policies, inspect passkey enrollment metadata, and revoke lost or stolen passkeys for any user.',
     1, N'district_admin', 1770)
) AS v (permission_key, area, label, description, sensitive, default_role_keys, sort_order)
WHERE NOT EXISTS (
    SELECT 1 FROM dbo.permissions AS p WHERE p.permission_key = v.permission_key
);

INSERT INTO dbo.role_permissions (role_id, permission_key)
SELECT r.id, p.permission_key
FROM dbo.permissions AS p
CROSS APPLY STRING_SPLIT(p.default_role_keys, N',') AS d
JOIN dbo.roles AS r
    ON r.role_key COLLATE DATABASE_DEFAULT = LTRIM(RTRIM(d.value)) COLLATE DATABASE_DEFAULT
WHERE p.permission_key = N'security.passkeys_manage'
  AND NOT EXISTS (
      SELECT 1 FROM dbo.role_permissions AS rp
      WHERE rp.role_id = r.id AND rp.permission_key = p.permission_key
  );
GO

-- ---- C. dbo.user_passkeys (enrolled FIDO2 / WebAuthn credentials) --------------------------------------

CREATE TABLE dbo.user_passkeys (
    id                      BIGINT IDENTITY(1,1) NOT NULL,
    user_id                 BIGINT         NOT NULL,
    rp_id                   NVARCHAR(255)  COLLATE Latin1_General_100_CI_AS NOT NULL,
    credential_id           VARBINARY(1024) NOT NULL,
    credential_id_b64url    NVARCHAR(1400) COLLATE Latin1_General_100_CS_AS NOT NULL,
    credential_id_hash      VARBINARY(32)  NOT NULL,
    public_key_cose         VARBINARY(2048) NOT NULL,
    cose_algorithm          INT            NOT NULL,
    sign_count              BIGINT         NOT NULL CONSTRAINT df_user_passkeys_sign_count DEFAULT 0,
    clone_suspected_at      DATETIME2(3)   NULL,
    transports_csv          NVARCHAR(120)  NULL,
    aaguid                  CHAR(36)       NULL,
    backup_eligible         BIT            NOT NULL CONSTRAINT df_user_passkeys_be DEFAULT 0,
    backup_state            BIT            NOT NULL CONSTRAINT df_user_passkeys_bs DEFAULT 0,
    user_verified_capable   BIT            NOT NULL CONSTRAINT df_user_passkeys_uv DEFAULT 0,
    label                   NVARCHAR(100)  NOT NULL,
    created_at              DATETIME2(3)   NOT NULL CONSTRAINT df_user_passkeys_created_at DEFAULT SYSUTCDATETIME(),
    last_used_at            DATETIME2(3)   NULL,
    revoked_at              DATETIME2(3)   NULL,
    revoked_by_user_id      BIGINT         NULL,
    revocation_reason       NVARCHAR(200)  NULL,
    row_version             ROWVERSION     NOT NULL,
    CONSTRAINT pk_user_passkeys PRIMARY KEY (id),
    CONSTRAINT fk_user_passkeys_user FOREIGN KEY (user_id)
        REFERENCES dbo.users (id) ON DELETE NO ACTION,
    CONSTRAINT fk_user_passkeys_revoked_by FOREIGN KEY (revoked_by_user_id)
        REFERENCES dbo.users (id) ON DELETE NO ACTION,
    CONSTRAINT uq_user_passkeys_cred_hash UNIQUE (credential_id_hash),
    CONSTRAINT ck_user_passkeys_alg CHECK (cose_algorithm IN (-7, -8, -257)),
    CONSTRAINT ck_user_passkeys_sign_count CHECK (sign_count >= 0),
    CONSTRAINT ck_user_passkeys_backup_flags CHECK (backup_state = 0 OR backup_eligible = 1),
    CONSTRAINT ck_user_passkeys_label CHECK (LEN(LTRIM(RTRIM(label))) > 0),
    CONSTRAINT ck_user_passkeys_revoked CHECK (
        (revoked_at IS NULL AND revoked_by_user_id IS NULL)
        OR (revoked_at IS NOT NULL)
    )
);

CREATE INDEX ix_user_passkeys_user_active
    ON dbo.user_passkeys (user_id, revoked_at, created_at DESC);
CREATE INDEX ix_user_passkeys_rp_active
    ON dbo.user_passkeys (rp_id, credential_id_hash)
    WHERE revoked_at IS NULL;
GO

-- ---- D. dbo.webauthn_challenges (5-minute single-use atomic-consume ceremony challenges) ---------------

CREATE TABLE dbo.webauthn_challenges (
    id                BIGINT IDENTITY(1,1) NOT NULL,
    challenge_hash    VARBINARY(32)  NOT NULL,
    ceremony_type     NVARCHAR(20)   COLLATE Latin1_General_100_CI_AS NOT NULL,
    user_id           BIGINT         NULL,
    rp_id             NVARCHAR(255)  COLLATE Latin1_General_100_CI_AS NOT NULL,
    origin            NVARCHAR(400)  COLLATE Latin1_General_100_CS_AS NOT NULL,
    user_verification NVARCHAR(16)   COLLATE Latin1_General_100_CI_AS NOT NULL CONSTRAINT df_webauthn_challenges_uv DEFAULT N'preferred',
    requested_ip      NVARCHAR(45)   NULL,
    expires_at        DATETIME2(3)   NOT NULL,
    consumed_at       DATETIME2(3)   NULL,
    created_at        DATETIME2(3)   NOT NULL CONSTRAINT df_webauthn_challenges_created_at DEFAULT SYSUTCDATETIME(),
    CONSTRAINT pk_webauthn_challenges PRIMARY KEY (id),
    CONSTRAINT uq_webauthn_challenges_hash UNIQUE (challenge_hash),
    CONSTRAINT fk_webauthn_challenges_user FOREIGN KEY (user_id)
        REFERENCES dbo.users (id) ON DELETE NO ACTION,
    CONSTRAINT ck_webauthn_challenges_type CHECK (ceremony_type IN (N'registration', N'authentication', N'step_up')),
    CONSTRAINT ck_webauthn_challenges_uv CHECK (user_verification IN (N'required', N'preferred', N'discouraged')),
    CONSTRAINT ck_webauthn_challenges_user_req CHECK (ceremony_type = N'authentication' OR user_id IS NOT NULL)
);

CREATE INDEX ix_webauthn_challenges_expires
    ON dbo.webauthn_challenges (expires_at);
GO

-- ---- E. dbo.district_passkey_policies (singleton district configuration row, id = 1) -------------------

CREATE TABLE dbo.district_passkey_policies (
    id                                TINYINT        NOT NULL CONSTRAINT df_district_passkey_policies_id DEFAULT 1,
    enabled                           BIT            NOT NULL CONSTRAINT df_district_passkey_policies_enabled DEFAULT 1,
    require_uv_for_privileged         BIT            NOT NULL CONSTRAINT df_district_passkey_policies_uv_priv DEFAULT 1,
    require_uv_for_all_staff          BIT            NOT NULL CONSTRAINT df_district_passkey_policies_uv_staff DEFAULT 0,
    hardware_only_for_district_admin  BIT            NOT NULL CONSTRAINT df_district_passkey_policies_hw_admin DEFAULT 0,
    allow_portal_passkeys             BIT            NOT NULL CONSTRAINT df_district_passkey_policies_portal DEFAULT 1,
    max_passkeys_per_user             INT            NOT NULL CONSTRAINT df_district_passkey_policies_max DEFAULT 10,
    privileged_role_keys              NVARCHAR(1000) NOT NULL CONSTRAINT df_district_passkey_policies_roles
        DEFAULT N'district_admin,data_admin,school_nurse,sped_director,bookkeeper,counselor,food_service_director',
    updated_by_user_id                BIGINT         NULL,
    updated_at                        DATETIME2(3)   NOT NULL CONSTRAINT df_district_passkey_policies_updated DEFAULT SYSUTCDATETIME(),
    row_version                       ROWVERSION     NOT NULL,
    CONSTRAINT pk_district_passkey_policies PRIMARY KEY (id),
    CONSTRAINT ck_district_passkey_policies_singleton CHECK (id = 1),
    CONSTRAINT ck_district_passkey_policies_max CHECK (max_passkeys_per_user BETWEEN 1 AND 25),
    CONSTRAINT fk_district_passkey_policies_user FOREIGN KEY (updated_by_user_id)
        REFERENCES dbo.users (id) ON DELETE NO ACTION
);

INSERT INTO dbo.district_passkey_policies (id)
SELECT 1
WHERE NOT EXISTS (SELECT 1 FROM dbo.district_passkey_policies WHERE id = 1);
GO

-- ---- F. dbo.auth_events (append-only authentication & credential lifecycle security ledger) ------------

CREATE TABLE dbo.auth_events (
    id              BIGINT IDENTITY(1,1) NOT NULL,
    user_id         BIGINT         NULL,
    actor_user_id   BIGINT         NULL,
    passkey_id      BIGINT         NULL,
    auth_method     NVARCHAR(20)   COLLATE Latin1_General_100_CI_AS NOT NULL,
    event_type      NVARCHAR(48)   COLLATE Latin1_General_100_CI_AS NOT NULL,
    outcome         NVARCHAR(16)   COLLATE Latin1_General_100_CI_AS NOT NULL,
    rp_id           NVARCHAR(255)  NULL,
    user_verified   BIT            NULL,
    backup_state    BIT            NULL,
    client_ip       NVARCHAR(45)   NULL,
    detail_summary  NVARCHAR(400)  NULL,
    created_at      DATETIME2(3)   NOT NULL CONSTRAINT df_auth_events_created_at DEFAULT SYSUTCDATETIME(),
    CONSTRAINT pk_auth_events PRIMARY KEY (id),
    CONSTRAINT fk_auth_events_user FOREIGN KEY (user_id)
        REFERENCES dbo.users (id) ON DELETE NO ACTION,
    CONSTRAINT fk_auth_events_actor FOREIGN KEY (actor_user_id)
        REFERENCES dbo.users (id) ON DELETE NO ACTION,
    CONSTRAINT fk_auth_events_passkey FOREIGN KEY (passkey_id)
        REFERENCES dbo.user_passkeys (id) ON DELETE NO ACTION,
    CONSTRAINT ck_auth_events_method CHECK (
        auth_method IN (N'oidc', N'email_otp', N'break_glass', N'passkey', N'totp', N'recovery_code')
    ),
    CONSTRAINT ck_auth_events_outcome CHECK (
        outcome IN (N'succeeded', N'failed', N'step_up', N'blocked', N'changed')
    ),
    CONSTRAINT ck_auth_events_type CHECK (
        event_type IN (
            N'passkey_registered',
            N'passkey_sign_in_succeeded',
            N'passkey_sign_in_failed',
            N'passkey_step_up_required',
            N'passkey_second_factor_succeeded',
            N'passkey_second_factor_failed',
            N'passkey_clone_detected',
            N'passkey_renamed',
            N'passkey_revoked',
            N'passkey_admin_revoked',
            N'passkey_policy_updated'
        )
    )
);

CREATE INDEX ix_auth_events_user_created
    ON dbo.auth_events (user_id, created_at DESC, id DESC)
    WHERE user_id IS NOT NULL;
CREATE INDEX ix_auth_events_type_created
    ON dbo.auth_events (event_type, created_at DESC, id DESC);
GO

-- ---- G. Triggers: Immutability on dbo.auth_events & Set-Based record_changes Audit ---------------------

CREATE TRIGGER dbo.trg_auth_events_immutable
ON dbo.auth_events
AFTER UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;
    THROW 51021, N'dbo.auth_events is append-only and cannot be modified or deleted.', 1;
END;
GO

-- Audits metadata, label, backup/UV flags, clone alert, and revocation ONLY (NEVER raw public_key_cose or credential_id bytes).
CREATE TRIGGER dbo.trg_user_passkeys_record_changes
ON dbo.user_passkeys
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;

    INSERT INTO dbo.record_changes
        (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'user_passkeys',
        COALESCE(i.id, d.id),
        CASE WHEN d.id IS NULL THEN 'INSERT' WHEN i.id IS NULL THEN 'DELETE' ELSE 'UPDATE' END,
        c.column_name,
        c.old_value,
        c.new_value,
        TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_actor_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
    FROM inserted AS i
    FULL OUTER JOIN deleted AS d ON d.id = i.id
    CROSS APPLY (VALUES
        (N'user_id',
            CAST(d.user_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.user_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'rp_id',
            CAST(d.rp_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.rp_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'cose_algorithm',
            CAST(d.cose_algorithm AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.cose_algorithm AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'aaguid',
            CAST(d.aaguid AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.aaguid AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'label',
            CAST(d.label AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.label AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'backup_eligible',
            CAST(d.backup_eligible AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.backup_eligible AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'backup_state',
            CAST(d.backup_state AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.backup_state AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'user_verified_capable',
            CAST(d.user_verified_capable AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.user_verified_capable AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'clone_suspected_at',
            CAST(d.clone_suspected_at AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.clone_suspected_at AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'revoked_at',
            CAST(d.revoked_at AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.revoked_at AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'revoked_by_user_id',
            CAST(d.revoked_by_user_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.revoked_by_user_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'revocation_reason',
            CAST(d.revocation_reason AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.revocation_reason AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2)
    ) AS c (column_name, old_value, new_value)
    WHERE (c.old_value IS NULL AND c.new_value IS NOT NULL)
       OR (c.old_value IS NOT NULL AND c.new_value IS NULL)
       OR c.old_value <> c.new_value
       OR DATALENGTH(c.old_value) <> DATALENGTH(c.new_value);
END;
GO

CREATE TRIGGER dbo.trg_district_passkey_policies_record_changes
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

-- ---- H. Explicit DENY to sis_query on all 4 new base tables --------------------------------------------

DENY SELECT, INSERT, UPDATE, DELETE ON dbo.user_passkeys TO sis_query;
DENY SELECT, INSERT, UPDATE, DELETE ON dbo.webauthn_challenges TO sis_query;
DENY SELECT, INSERT, UPDATE, DELETE ON dbo.district_passkey_policies TO sis_query;
DENY SELECT, INSERT, UPDATE, DELETE ON dbo.auth_events TO sis_query;
GO
