-- District database: sign-in. External identities (OIDC) and passwordless email codes, TOTP and recovery codes
-- for second factors and break-glass admins, the district's OIDC providers, and Edlink import runs.
--
-- Secrets are never stored in the clear: one-time codes and recovery codes are stored as hashes, TOTP seeds
-- and OIDC client secrets as application-encrypted ciphertext (AES-256-GCM, EncryptedString). Every foreign key
-- to users is ON DELETE NO ACTION: users are deactivated, not deleted, and several tables point at users, so
-- cascades would create the multiple cascade paths SQL Server refuses.

-- How a user signs in. provider 'oidc' rows carry the identity provider's issuer and subject; 'email_otp' and
-- 'local' rows have neither, so the unique index skips rows without a subject.
CREATE TABLE dbo.auth_identities (
    id               BIGINT IDENTITY(1,1) NOT NULL,
    user_id          BIGINT        NOT NULL,
    provider         NVARCHAR(20)  NOT NULL,
    issuer           NVARCHAR(400) COLLATE Latin1_General_100_CS_AS NULL,
    subject          NVARCHAR(255) COLLATE Latin1_General_100_CS_AS NULL,
    email            NVARCHAR(320) COLLATE Latin1_General_100_CI_AS NULL,
    last_sign_in_at  DATETIME2(3)  NULL,
    created_at       DATETIME2(3)  NOT NULL CONSTRAINT df_auth_identities_created_at DEFAULT SYSUTCDATETIME(),
    updated_at       DATETIME2(3)  NOT NULL CONSTRAINT df_auth_identities_updated_at DEFAULT SYSUTCDATETIME(),
    CONSTRAINT pk_auth_identities PRIMARY KEY (id),
    CONSTRAINT fk_auth_identities_user FOREIGN KEY (user_id) REFERENCES dbo.users (id) ON DELETE NO ACTION,
    CONSTRAINT ck_auth_identities_provider CHECK (provider IN (N'oidc', N'email_otp', N'local')),
    CONSTRAINT ck_auth_identities_oidc_subject CHECK (provider <> N'oidc' OR (issuer IS NOT NULL AND subject IS NOT NULL))
);

CREATE UNIQUE INDEX ux_auth_identities_subject
    ON dbo.auth_identities (provider, issuer, subject) WHERE subject IS NOT NULL;
CREATE INDEX ix_auth_identities_user ON dbo.auth_identities (user_id);

-- A passwordless sign-in code sent by email. code_hash is a keyed hash of the code; the code itself is never
-- stored. A challenge is used at most once (consumed_at) and only before expires_at, and stops accepting
-- guesses after max_attempts. Rate limits count rows per email and per IP over a window.
CREATE TABLE dbo.otp_challenges (
    id             BIGINT IDENTITY(1,1) NOT NULL,
    email          NVARCHAR(320)  COLLATE Latin1_General_100_CI_AS NOT NULL,
    user_id        BIGINT         NULL,
    purpose        NVARCHAR(20)   NOT NULL CONSTRAINT df_otp_challenges_purpose DEFAULT N'sign_in',
    code_hash      VARBINARY(64)  NOT NULL,
    expires_at     DATETIME2(3)   NOT NULL,
    consumed_at    DATETIME2(3)   NULL,
    attempts       INT            NOT NULL CONSTRAINT df_otp_challenges_attempts DEFAULT 0,
    max_attempts   INT            NOT NULL CONSTRAINT df_otp_challenges_max_attempts DEFAULT 5,
    requested_ip   NVARCHAR(45)   NULL,
    created_at     DATETIME2(3)   NOT NULL CONSTRAINT df_otp_challenges_created_at DEFAULT SYSUTCDATETIME(),
    CONSTRAINT pk_otp_challenges PRIMARY KEY (id),
    CONSTRAINT fk_otp_challenges_user FOREIGN KEY (user_id) REFERENCES dbo.users (id) ON DELETE NO ACTION,
    CONSTRAINT ck_otp_challenges_purpose CHECK (purpose IN (N'sign_in', N'verify_email', N'step_up')),
    CONSTRAINT ck_otp_challenges_attempts CHECK (attempts >= 0 AND max_attempts > 0)
);

CREATE INDEX ix_otp_challenges_email_created ON dbo.otp_challenges (email, created_at);
CREATE INDEX ix_otp_challenges_ip_created ON dbo.otp_challenges (requested_ip, created_at) WHERE requested_ip IS NOT NULL;
CREATE INDEX ix_otp_challenges_expires ON dbo.otp_challenges (expires_at);

-- A user's authenticator-app seed. At most one live credential per user (disabled_at null); confirmed_at is
-- set once the user proves the app works. last_used_step stops a code being replayed in its 30-second window.
CREATE TABLE dbo.totp_credentials (
    id                 BIGINT IDENTITY(1,1) NOT NULL,
    user_id            BIGINT         NOT NULL,
    secret_ciphertext  VARBINARY(512) NOT NULL,
    label              NVARCHAR(100)  NULL,
    confirmed_at       DATETIME2(3)   NULL,
    last_used_step     BIGINT         NULL,
    disabled_at        DATETIME2(3)   NULL,
    created_at         DATETIME2(3)   NOT NULL CONSTRAINT df_totp_credentials_created_at DEFAULT SYSUTCDATETIME(),
    CONSTRAINT pk_totp_credentials PRIMARY KEY (id),
    CONSTRAINT fk_totp_credentials_user FOREIGN KEY (user_id) REFERENCES dbo.users (id) ON DELETE NO ACTION
);

CREATE UNIQUE INDEX ux_totp_credentials_live ON dbo.totp_credentials (user_id) WHERE disabled_at IS NULL;

-- Single-use recovery codes, stored as hashes. A used code keeps its row with used_at set.
CREATE TABLE dbo.recovery_codes (
    id          BIGINT IDENTITY(1,1) NOT NULL,
    user_id     BIGINT        NOT NULL,
    code_hash   VARBINARY(64) NOT NULL,
    used_at     DATETIME2(3)  NULL,
    created_at  DATETIME2(3)  NOT NULL CONSTRAINT df_recovery_codes_created_at DEFAULT SYSUTCDATETIME(),
    CONSTRAINT pk_recovery_codes PRIMARY KEY (id),
    CONSTRAINT fk_recovery_codes_user FOREIGN KEY (user_id) REFERENCES dbo.users (id) ON DELETE NO ACTION,
    CONSTRAINT uq_recovery_codes UNIQUE (user_id, code_hash)
);

-- The district's staff sign-in providers. client_secret_ciphertext is application-encrypted. require_mfa_amr
-- means a sign-in must carry a multi-factor amr claim, or the user is sent to Hydrogen's own TOTP step.
-- allowed_email_domains is a comma-separated list; empty allows any.
CREATE TABLE dbo.district_oidc_configs (
    id                        BIGINT IDENTITY(1,1) NOT NULL,
    provider                  NVARCHAR(20)   NOT NULL,
    display_name              NVARCHAR(100)  NOT NULL,
    issuer_uri                NVARCHAR(400)  COLLATE Latin1_General_100_CS_AS NOT NULL,
    client_id                 NVARCHAR(255)  COLLATE Latin1_General_100_CS_AS NOT NULL,
    client_secret_ciphertext  VARBINARY(1024) NULL,
    scopes                    NVARCHAR(400)  NOT NULL CONSTRAINT df_district_oidc_configs_scopes DEFAULT N'openid profile email',
    require_mfa_amr           BIT            NOT NULL CONSTRAINT df_district_oidc_configs_require_mfa_amr DEFAULT 1,
    allowed_email_domains     NVARCHAR(1000) NULL,
    enabled                   BIT            NOT NULL CONSTRAINT df_district_oidc_configs_enabled DEFAULT 1,
    created_at                DATETIME2(3)   NOT NULL CONSTRAINT df_district_oidc_configs_created_at DEFAULT SYSUTCDATETIME(),
    updated_at                DATETIME2(3)   NOT NULL CONSTRAINT df_district_oidc_configs_updated_at DEFAULT SYSUTCDATETIME(),
    CONSTRAINT pk_district_oidc_configs PRIMARY KEY (id),
    CONSTRAINT uq_district_oidc_configs_client UNIQUE (issuer_uri, client_id),
    CONSTRAINT ck_district_oidc_configs_provider CHECK (provider IN (N'entra', N'google', N'workos', N'generic'))
);

-- One run of the one-way Edlink importer. Only one may be running at a time. stats_json holds the run's
-- counts (created, updated, skipped per record type).
CREATE TABLE dbo.edlink_import_runs (
    id                    BIGINT IDENTITY(1,1) NOT NULL,
    status                NVARCHAR(20)   NOT NULL CONSTRAINT df_edlink_import_runs_status DEFAULT N'running',
    triggered_by_user_id  BIGINT         NULL,
    started_at            DATETIME2(3)   NOT NULL CONSTRAINT df_edlink_import_runs_started_at DEFAULT SYSUTCDATETIME(),
    finished_at           DATETIME2(3)   NULL,
    stats_json            NVARCHAR(MAX)  NOT NULL CONSTRAINT df_edlink_import_runs_stats_json DEFAULT N'{}',
    error_message         NVARCHAR(4000) NULL,
    CONSTRAINT pk_edlink_import_runs PRIMARY KEY (id),
    CONSTRAINT fk_edlink_import_runs_user FOREIGN KEY (triggered_by_user_id) REFERENCES dbo.users (id) ON DELETE NO ACTION,
    CONSTRAINT ck_edlink_import_runs_status CHECK (status IN (N'running', N'succeeded', N'failed', N'cancelled')),
    CONSTRAINT ck_edlink_import_runs_stats_json CHECK (ISJSON(stats_json) = 1)
);

CREATE UNIQUE INDEX ux_edlink_import_runs_one_running ON dbo.edlink_import_runs (status) WHERE status = N'running';
CREATE INDEX ix_edlink_import_runs_started ON dbo.edlink_import_runs (started_at);
GO
