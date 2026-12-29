-- District database: Zero-Trust Security — Step-Up Re-Auth Policy, Active Session Registry,
-- Compromise Kill-Switch / Account Freeze, and Real-Time FERPA Anomaly Alerts (V105).
--
-- Strict SQL Server & project invariants:
--   * BIGINT IDENTITY(1,1) PKs; exact integer/bit types only (zero FLOAT/REAL).
--   * NVARCHAR everywhere; DATETIME2(3) UTC timestamps (SYSUTCDATETIME()).
--   * ON DELETE NO ACTION on every FK (zero cascades).
--   * ISJSON(...) = 1 on every JSON column; COLLATE DATABASE_DEFAULT on cross-table string comparisons.
--   * Set-based dbo.record_changes audit triggers.
--   * Explicit DENY SELECT, INSERT, UPDATE, DELETE on all new tables to sis_query.

-- ---- A. Permission Dual-Seed (area = N'Security', sort_order 3950..3960) -------------------------------

INSERT INTO dbo.permissions (permission_key, area, label, description, sensitive, default_role_keys, sort_order)
SELECT v.permission_key, v.area, v.label, v.description, v.sensitive, v.default_role_keys, v.sort_order
FROM (VALUES
    (N'security.zero_trust_view', N'Security', N'View Zero-Trust security posture & alerts',
     N'Inspect active staff sessions, FERPA anomaly alerts, and Zero-Trust posture indicators.',
     1, N'district_admin,school_admin', 3950),
    (N'security.zero_trust_manage', N'Security', N'Manage Zero-Trust policies, session kill-switch & account freezes',
     N'Update step-up authentication windows, revoke active sessions and mobile OAuth tokens, freeze or unfreeze compromised accounts, and manage egress allowlists.',
     1, N'district_admin', 3960)
) AS v (permission_key, area, label, description, sensitive, default_role_keys, sort_order)
WHERE NOT EXISTS (
    SELECT 1
    FROM dbo.permissions AS p
    WHERE p.permission_key COLLATE DATABASE_DEFAULT = v.permission_key COLLATE DATABASE_DEFAULT
);

UPDATE p
SET p.area              = v.area,
    p.default_role_keys = v.default_role_keys,
    p.sort_order        = v.sort_order
FROM dbo.permissions AS p
JOIN (VALUES
    (N'security.zero_trust_view',   N'Security', N'district_admin,school_admin', 3950),
    (N'security.zero_trust_manage', N'Security', N'district_admin',              3960)
) AS v (permission_key, area, default_role_keys, sort_order)
    ON v.permission_key COLLATE DATABASE_DEFAULT = p.permission_key COLLATE DATABASE_DEFAULT
WHERE p.area COLLATE DATABASE_DEFAULT <> v.area COLLATE DATABASE_DEFAULT
   OR p.default_role_keys COLLATE DATABASE_DEFAULT <> v.default_role_keys COLLATE DATABASE_DEFAULT
   OR p.sort_order <> v.sort_order;

INSERT INTO dbo.role_permissions (role_id, permission_key)
SELECT r.id, p.permission_key
FROM dbo.permissions AS p
CROSS APPLY STRING_SPLIT(p.default_role_keys, N',') AS d
JOIN dbo.roles AS r
    ON r.role_key COLLATE DATABASE_DEFAULT = LTRIM(RTRIM(d.value)) COLLATE DATABASE_DEFAULT
WHERE p.permission_key COLLATE DATABASE_DEFAULT IN (
    N'security.zero_trust_view', N'security.zero_trust_manage'
)
  AND NOT EXISTS (
      SELECT 1
      FROM dbo.role_permissions AS rp
      WHERE rp.role_id = r.id
        AND rp.permission_key COLLATE DATABASE_DEFAULT = p.permission_key COLLATE DATABASE_DEFAULT
  );
GO

-- ---- B. dbo.zero_trust_policies (Singleton id = 1) -----------------------------------------------------

IF OBJECT_ID(N'dbo.zero_trust_policies', N'U') IS NULL
BEGIN
    CREATE TABLE dbo.zero_trust_policies (
        id                           BIGINT        NOT NULL,
        step_up_enabled              BIT           NOT NULL CONSTRAINT df_ztp_step_up_enabled DEFAULT 1,
        step_up_window_minutes       INT           NOT NULL CONSTRAINT df_ztp_window DEFAULT 10,
        require_step_up_exports      BIT           NOT NULL CONSTRAINT df_ztp_exports DEFAULT 1,
        require_step_up_roles        BIT           NOT NULL CONSTRAINT df_ztp_roles DEFAULT 1,
        require_step_up_impersonation BIT          NOT NULL CONSTRAINT df_ztp_impersonation DEFAULT 1,
        require_step_up_sealed       BIT           NOT NULL CONSTRAINT df_ztp_sealed DEFAULT 1,
        auto_freeze_critical_anomaly BIT           NOT NULL CONSTRAINT df_ztp_auto_freeze DEFAULT 0,
        student_sweep_threshold      INT           NOT NULL CONSTRAINT df_ztp_sweep DEFAULT 50,
        operating_start_hour         TINYINT       NOT NULL CONSTRAINT df_ztp_start_hr DEFAULT 6,
        operating_end_hour           TINYINT       NOT NULL CONSTRAINT df_ztp_end_hr DEFAULT 20,
        egress_allowlist_json        NVARCHAR(MAX) NOT NULL CONSTRAINT df_ztp_egress DEFAULT N'["api.twilio.com","api.stripe.com","api.midatahub.org"]',
        updated_by_user_id           BIGINT        NULL,
        updated_at                   DATETIME2(3)  NOT NULL CONSTRAINT df_ztp_updated_at DEFAULT SYSUTCDATETIME(),
        CONSTRAINT pk_zero_trust_policies PRIMARY KEY (id),
        CONSTRAINT fk_ztp_updated_by FOREIGN KEY (updated_by_user_id)
            REFERENCES dbo.users (id) ON DELETE NO ACTION,
        CONSTRAINT ck_ztp_singleton CHECK (id = 1),
        CONSTRAINT ck_ztp_window CHECK (step_up_window_minutes BETWEEN 2 AND 60),
        CONSTRAINT ck_ztp_sweep CHECK (student_sweep_threshold BETWEEN 10 AND 500),
        CONSTRAINT ck_ztp_hours CHECK (operating_start_hour BETWEEN 0 AND 23 AND operating_end_hour BETWEEN 0 AND 23),
        CONSTRAINT ck_ztp_egress_json CHECK (ISJSON(egress_allowlist_json) = 1)
    );

    INSERT INTO dbo.zero_trust_policies (id) VALUES (1);
END;
GO

-- ---- C. dbo.user_session_registry ----------------------------------------------------------------------

IF OBJECT_ID(N'dbo.user_session_registry', N'U') IS NULL
BEGIN
    CREATE TABLE dbo.user_session_registry (
        id                 BIGINT IDENTITY(1,1) NOT NULL,
        session_id_hash    CHAR(64)             COLLATE Latin1_General_100_CS_AS NOT NULL,
        user_id            BIGINT               NOT NULL,
        device_label       NVARCHAR(120)        NOT NULL,
        ip_prefix          NVARCHAR(64)         COLLATE Latin1_General_100_CI_AS NOT NULL,
        user_agent_hash    CHAR(64)             COLLATE Latin1_General_100_CS_AS NOT NULL,
        auth_method        NVARCHAR(32)         COLLATE Latin1_General_100_CI_AS NOT NULL
                           CONSTRAINT df_usr_auth_method DEFAULT N'session',
        created_at         DATETIME2(3)         NOT NULL CONSTRAINT df_usr_created_at DEFAULT SYSUTCDATETIME(),
        last_seen_at       DATETIME2(3)         NOT NULL CONSTRAINT df_usr_last_seen_at DEFAULT SYSUTCDATETIME(),
        step_up_verified_at DATETIME2(3)        NULL,
        revoked_at         DATETIME2(3)         NULL,
        revoked_by_user_id BIGINT               NULL,
        revoked_reason     NVARCHAR(200)        NULL,
        CONSTRAINT pk_user_session_registry PRIMARY KEY (id),
        CONSTRAINT uq_usr_session_hash UNIQUE (session_id_hash),
        CONSTRAINT fk_usr_user FOREIGN KEY (user_id)
            REFERENCES dbo.users (id) ON DELETE NO ACTION,
        CONSTRAINT fk_usr_revoked_by FOREIGN KEY (revoked_by_user_id)
            REFERENCES dbo.users (id) ON DELETE NO ACTION,
        CONSTRAINT ck_usr_session_hash_len CHECK (LEN(session_id_hash) = 64),
        CONSTRAINT ck_usr_ua_hash_len CHECK (LEN(user_agent_hash) = 64)
    );

    CREATE INDEX ix_usr_user_active
        ON dbo.user_session_registry (user_id, last_seen_at DESC)
        WHERE revoked_at IS NULL;
    CREATE INDEX ix_usr_active_recent
        ON dbo.user_session_registry (last_seen_at DESC)
        WHERE revoked_at IS NULL;
END;
GO

-- ---- D. dbo.user_account_freezes -----------------------------------------------------------------------

IF OBJECT_ID(N'dbo.user_account_freezes', N'U') IS NULL
BEGIN
    CREATE TABLE dbo.user_account_freezes (
        user_id            BIGINT        NOT NULL,
        frozen             BIT           NOT NULL CONSTRAINT df_uaf_frozen DEFAULT 0,
        reason             NVARCHAR(300) NULL,
        frozen_by_user_id  BIGINT        NULL,
        frozen_at          DATETIME2(3)  NULL,
        unfrozen_by_user_id BIGINT       NULL,
        unfrozen_at        DATETIME2(3)  NULL,
        updated_at         DATETIME2(3)  NOT NULL CONSTRAINT df_uaf_updated_at DEFAULT SYSUTCDATETIME(),
        CONSTRAINT pk_user_account_freezes PRIMARY KEY (user_id),
        CONSTRAINT fk_uaf_user FOREIGN KEY (user_id)
            REFERENCES dbo.users (id) ON DELETE NO ACTION,
        CONSTRAINT fk_uaf_frozen_by FOREIGN KEY (frozen_by_user_id)
            REFERENCES dbo.users (id) ON DELETE NO ACTION,
        CONSTRAINT fk_uaf_unfrozen_by FOREIGN KEY (unfrozen_by_user_id)
            REFERENCES dbo.users (id) ON DELETE NO ACTION
    );

    CREATE INDEX ix_uaf_frozen ON dbo.user_account_freezes (frozen, frozen_at DESC) WHERE frozen = 1;
END;
GO

-- ---- E. dbo.security_anomaly_alerts --------------------------------------------------------------------

IF OBJECT_ID(N'dbo.security_anomaly_alerts', N'U') IS NULL
BEGIN
    CREATE TABLE dbo.security_anomaly_alerts (
        id                  BIGINT IDENTITY(1,1) NOT NULL,
        user_id             BIGINT               NULL,
        alert_type          NVARCHAR(40)         COLLATE Latin1_General_100_CI_AS NOT NULL,
        severity            NVARCHAR(16)         COLLATE Latin1_General_100_CI_AS NOT NULL,
        summary             NVARCHAR(300)        NOT NULL,
        details_json        NVARCHAR(MAX)        NOT NULL CONSTRAINT df_saa_details DEFAULT N'{}',
        status              NVARCHAR(20)         COLLATE Latin1_General_100_CI_AS NOT NULL
                            CONSTRAINT df_saa_status DEFAULT N'open',
        detected_at         DATETIME2(3)         NOT NULL CONSTRAINT df_saa_detected_at DEFAULT SYSUTCDATETIME(),
        resolved_by_user_id BIGINT               NULL,
        resolved_at         DATETIME2(3)         NULL,
        resolution_note     NVARCHAR(400)        NULL,
        CONSTRAINT pk_security_anomaly_alerts PRIMARY KEY (id),
        CONSTRAINT fk_saa_user FOREIGN KEY (user_id)
            REFERENCES dbo.users (id) ON DELETE NO ACTION,
        CONSTRAINT fk_saa_resolved_by FOREIGN KEY (resolved_by_user_id)
            REFERENCES dbo.users (id) ON DELETE NO ACTION,
        CONSTRAINT ck_saa_type CHECK (
            alert_type IN (
                N'rapid_student_sweep', N'off_hours_export', N'session_drift',
                N'auth_probing', N'operator_auth_burst'
            )
        ),
        CONSTRAINT ck_saa_severity CHECK (severity IN (N'critical', N'high', N'medium')),
        CONSTRAINT ck_saa_status CHECK (status IN (N'open', N'acknowledged', N'dismissed', N'auto_frozen')),
        CONSTRAINT ck_saa_details_json CHECK (ISJSON(details_json) = 1)
    );

    CREATE INDEX ix_saa_status_detected ON dbo.security_anomaly_alerts (status, detected_at DESC);
    CREATE INDEX ix_saa_user_type ON dbo.security_anomaly_alerts (user_id, alert_type, detected_at DESC);
END;
GO

-- ---- F. Audit Triggers ---------------------------------------------------------------------------------

CREATE OR ALTER TRIGGER dbo.trg_zero_trust_policies_record_changes
ON dbo.zero_trust_policies
AFTER INSERT, UPDATE
AS
BEGIN
    SET NOCOUNT ON;
    INSERT INTO dbo.record_changes
        (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'zero_trust_policies',
        i.id,
        CASE WHEN d.id IS NULL THEN 'INSERT' ELSE 'UPDATE' END,
        c.col_name,
        c.old_val,
        c.new_val,
        TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_actor_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
    FROM inserted AS i
    LEFT JOIN deleted AS d ON d.id = i.id
    CROSS APPLY (VALUES
        (N'step_up_enabled',              CAST(d.step_up_enabled AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,              CAST(i.step_up_enabled AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'step_up_window_minutes',       CAST(d.step_up_window_minutes AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,       CAST(i.step_up_window_minutes AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'auto_freeze_critical_anomaly', CAST(d.auto_freeze_critical_anomaly AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.auto_freeze_critical_anomaly AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'student_sweep_threshold',      CAST(d.student_sweep_threshold AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,      CAST(i.student_sweep_threshold AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2)
    ) AS c (col_name, old_val, new_val)
    WHERE (c.old_val IS NULL AND c.new_val IS NOT NULL)
       OR (c.old_val IS NOT NULL AND c.new_val IS NULL)
       OR c.old_val <> c.new_val
       OR DATALENGTH(c.old_val) <> DATALENGTH(c.new_val);
END;
GO

CREATE OR ALTER TRIGGER dbo.trg_user_account_freezes_record_changes
ON dbo.user_account_freezes
AFTER INSERT, UPDATE
AS
BEGIN
    SET NOCOUNT ON;
    INSERT INTO dbo.record_changes
        (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'user_account_freezes',
        i.user_id,
        CASE WHEN d.user_id IS NULL THEN 'INSERT' ELSE 'UPDATE' END,
        c.col_name,
        c.old_val,
        c.new_val,
        TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_actor_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
    FROM inserted AS i
    LEFT JOIN deleted AS d ON d.user_id = i.user_id
    CROSS APPLY (VALUES
        (N'frozen', CAST(d.frozen AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.frozen AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'reason', CAST(d.reason AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.reason AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2)
    ) AS c (col_name, old_val, new_val)
    WHERE (c.old_val IS NULL AND c.new_val IS NOT NULL)
       OR (c.old_val IS NOT NULL AND c.new_val IS NULL)
       OR c.old_val <> c.new_val
       OR DATALENGTH(c.old_val) <> DATALENGTH(c.new_val);
END;
GO

-- ---- G. Explicit sis_query DENYs -----------------------------------------------------------------------

IF DATABASE_PRINCIPAL_ID(N'sis_query') IS NOT NULL
BEGIN
    DENY SELECT, INSERT, UPDATE, DELETE ON dbo.zero_trust_policies TO sis_query;
    DENY SELECT, INSERT, UPDATE, DELETE ON dbo.user_session_registry TO sis_query;
    DENY SELECT, INSERT, UPDATE, DELETE ON dbo.user_account_freezes TO sis_query;
    DENY SELECT, INSERT, UPDATE, DELETE ON dbo.security_anomaly_alerts TO sis_query;
END;
GO
