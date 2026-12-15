-- District database: Student Portal Login Provisioning & Bulk Onboarding (V044).
--
-- Pilot Readiness Wave 2 Track 2A:
--   * Dual-seeds permission portals.student_accounts_manage (sort_order = 2150, band 2150-2170)
--     into BOTH dbo.permissions.default_role_keys and dbo.role_permissions using COLLATE DATABASE_DEFAULT.
--   * Creates dbo.student_portal_accounts (1:1 per student, 1:1 per user) with ON DELETE NO ACTION on
--     every foreign key and strict revoked-state consistency check constraints.
--   * Adds set-based dbo.record_changes audit trigger (Latin1_General_100_BIN2 + DATALENGTH +
--     SESSION_CONTEXT(N'sis_actor_user_id')).
--   * Explicitly DENYs SELECT, INSERT, UPDATE, DELETE on dbo.student_portal_accounts to sis_query.
--   * Creates ownership-chained reporting_portals schema (AUTHORIZATION dbo), inline security TVF
--     sis_internal.has_student_portal_accounts_access (DENYed to sis_query), and count-only summary
--     view reporting_portals.student_portal_accounts_v (zero student PII or emails).
--
-- Strict SQL Server & Hydrogen invariants:
--   * BIGINT IDENTITY(1,1) PKs; DATETIME2(3) UTC timestamps; exact numeric types only.
--   * ON DELETE NO ACTION on every foreign key (zero cascading deletes).
--   * Zero database RLS policies; ownership-chained reporting views only.

-- ---- A. Permissions (sort_order = 2150, band 2150-2170) ---------------------------------------------

INSERT INTO dbo.permissions (permission_key, area, label, description, sensitive, default_role_keys, sort_order)
SELECT v.permission_key, v.area, v.label, v.description, v.sensitive, v.default_role_keys, v.sort_order
FROM (VALUES
    (N'portals.student_accounts_manage', N'Students', N'Manage student portal accounts',
     N'Enable, update, bulk-provision, and revoke student portal login accounts.',
     0, N'district_admin,registrar,school_admin', 2150)
) AS v (permission_key, area, label, description, sensitive, default_role_keys, sort_order)
WHERE NOT EXISTS (
    SELECT 1 FROM dbo.permissions AS p WHERE p.permission_key = v.permission_key
);

UPDATE p
SET p.default_role_keys = v.default_role_keys
FROM dbo.permissions AS p
JOIN (VALUES
    (N'portals.student_accounts_manage', N'district_admin,registrar,school_admin')
) AS v (permission_key, default_role_keys) ON v.permission_key = p.permission_key
WHERE p.default_role_keys <> v.default_role_keys;

INSERT INTO dbo.role_permissions (role_id, permission_key)
SELECT r.id, p.permission_key
FROM dbo.permissions AS p
CROSS APPLY STRING_SPLIT(p.default_role_keys, N',') AS d
JOIN dbo.roles AS r
    ON r.role_key COLLATE DATABASE_DEFAULT = LTRIM(RTRIM(d.value)) COLLATE DATABASE_DEFAULT
WHERE p.sort_order BETWEEN 2150 AND 2170
  AND NOT EXISTS (
      SELECT 1 FROM dbo.role_permissions AS rp
      WHERE rp.role_id = r.id AND rp.permission_key = p.permission_key
  );
GO

-- ---- B. Base Table: dbo.student_portal_accounts (ON DELETE NO ACTION Everywhere) --------------------

CREATE TABLE dbo.student_portal_accounts (
    id                      BIGINT IDENTITY(1,1) NOT NULL,
    student_id              BIGINT        NOT NULL,
    user_id                 BIGINT        NOT NULL,
    email                   NVARCHAR(320) COLLATE Latin1_General_100_CI_AS NOT NULL,
    enabled                 BIT           NOT NULL CONSTRAINT df_spa_enabled DEFAULT 1,
    provisioned_by_user_id  BIGINT        NOT NULL,
    provisioned_at          DATETIME2(3)  NOT NULL CONSTRAINT df_spa_provisioned_at DEFAULT SYSUTCDATETIME(),
    revoked_at              DATETIME2(3)  NULL,
    revoked_by_user_id      BIGINT        NULL,
    last_invite_sent_at     DATETIME2(3)  NULL,
    row_version             ROWVERSION    NOT NULL,
    created_at              DATETIME2(3)  NOT NULL CONSTRAINT df_spa_created_at DEFAULT SYSUTCDATETIME(),
    updated_at              DATETIME2(3)  NOT NULL CONSTRAINT df_spa_updated_at DEFAULT SYSUTCDATETIME(),
    CONSTRAINT pk_student_portal_accounts PRIMARY KEY (id),
    CONSTRAINT uq_student_portal_accounts_student UNIQUE (student_id),
    CONSTRAINT uq_student_portal_accounts_user UNIQUE (user_id),
    CONSTRAINT fk_spa_student FOREIGN KEY (student_id)
        REFERENCES dbo.students (id) ON DELETE NO ACTION,
    CONSTRAINT fk_spa_user FOREIGN KEY (user_id)
        REFERENCES dbo.users (id) ON DELETE NO ACTION,
    CONSTRAINT fk_spa_provisioned_by FOREIGN KEY (provisioned_by_user_id)
        REFERENCES dbo.users (id) ON DELETE NO ACTION,
    CONSTRAINT fk_spa_revoked_by FOREIGN KEY (revoked_by_user_id)
        REFERENCES dbo.users (id) ON DELETE NO ACTION,
    CONSTRAINT ck_spa_email_not_blank CHECK (LEN(LTRIM(RTRIM(email))) >= 3),
    CONSTRAINT ck_spa_revoked_consistency CHECK (
        (enabled = 1 AND revoked_at IS NULL)
        OR (enabled = 0 AND revoked_at IS NOT NULL)
    )
);

CREATE INDEX ix_student_portal_accounts_email
    ON dbo.student_portal_accounts (email)
    INCLUDE (student_id, user_id, enabled);
CREATE INDEX ix_student_portal_accounts_enabled
    ON dbo.student_portal_accounts (enabled, provisioned_at DESC)
    INCLUDE (student_id, user_id, email);
GO

-- ---- C. Set-Based dbo.record_changes Audit Trigger --------------------------------------------------

CREATE OR ALTER TRIGGER dbo.trg_student_portal_accounts_record_changes
ON dbo.student_portal_accounts
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;

    INSERT INTO dbo.record_changes
        (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'student_portal_accounts',
        COALESCE(i.id, d.id),
        CASE WHEN d.id IS NULL THEN 'INSERT' WHEN i.id IS NULL THEN 'DELETE' ELSE 'UPDATE' END,
        c.column_name,
        c.old_value,
        c.new_value,
        TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_actor_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
    FROM inserted AS i
    FULL OUTER JOIN deleted AS d ON d.id = i.id
    CROSS APPLY (VALUES
        (N'student_id',
            CAST(d.student_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.student_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'user_id',
            CAST(d.user_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.user_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'email',
            CAST(d.email AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.email AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'enabled',
            CAST(d.enabled AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.enabled AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'provisioned_by_user_id',
            CAST(d.provisioned_by_user_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.provisioned_by_user_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'provisioned_at',
            CAST(d.provisioned_at AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.provisioned_at AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'revoked_at',
            CAST(d.revoked_at AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.revoked_at AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'revoked_by_user_id',
            CAST(d.revoked_by_user_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.revoked_by_user_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'last_invite_sent_at',
            CAST(d.last_invite_sent_at AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.last_invite_sent_at AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2)
    ) AS c (column_name, old_value, new_value)
    WHERE (c.old_value IS NULL AND c.new_value IS NOT NULL)
       OR (c.old_value IS NOT NULL AND c.new_value IS NULL)
       OR c.old_value <> c.new_value
       OR DATALENGTH(c.old_value) <> DATALENGTH(c.new_value);
END;
GO

-- ---- D. Explicit sis_query Denials & Ownership-Chained reporting_portals View -----------------------

DENY SELECT, INSERT, UPDATE, DELETE ON dbo.student_portal_accounts TO sis_query;
GO

IF SCHEMA_ID(N'reporting_portals') IS NULL
    EXEC(N'CREATE SCHEMA reporting_portals AUTHORIZATION dbo');
GO

GRANT SELECT ON SCHEMA::reporting_portals TO sis_query;
GO

CREATE OR ALTER FUNCTION sis_internal.has_student_portal_accounts_access(@school_id BIGINT)
RETURNS TABLE
AS
RETURN (
    SELECT 1 AS reached
    FROM dbo.user_role_assignments AS ura
    JOIN dbo.roles AS r ON r.id = ura.role_id
    JOIN dbo.users AS u ON u.id = ura.user_id AND u.status = N'active'
    JOIN dbo.role_permissions AS rp ON rp.role_id = r.id
         AND rp.permission_key IN (N'portals.student_accounts_manage', N'portals.invitations_manage')
    WHERE ura.active = 1
      AND (ura.ended_at IS NULL OR ura.ended_at > SYSUTCDATETIME())
      AND ura.user_id = TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
      AND (ura.school_id IS NULL OR (@school_id IS NOT NULL AND ura.school_id = @school_id))
);
GO

DENY SELECT ON sis_internal.has_student_portal_accounts_access TO sis_query;
GO

-- Count-only student portal adoption summary by school and grade level (zero student emails or PII).
CREATE OR ALTER VIEW reporting_portals.student_portal_accounts_v
AS
SELECT
    s.school_id,
    sc.name COLLATE DATABASE_DEFAULT AS school_name,
    s.grade_level COLLATE DATABASE_DEFAULT AS grade_level,
    COUNT(*) AS active_students_count,
    SUM(CASE WHEN spa.enabled = 1 AND u.status = N'active' THEN 1 ELSE 0 END) AS enabled_accounts_count,
    SUM(CASE WHEN spa.enabled = 0 THEN 1 ELSE 0 END) AS revoked_accounts_count,
    SUM(CASE WHEN spa.id IS NULL THEN 1 ELSE 0 END) AS unprovisioned_students_count
FROM dbo.students AS s
JOIN dbo.schools AS sc ON sc.id = s.school_id
LEFT JOIN dbo.student_portal_accounts AS spa ON spa.student_id = s.id
LEFT JOIN dbo.users AS u ON u.id = spa.user_id
WHERE s.status = N'active'
  AND EXISTS (SELECT 1 FROM sis_internal.has_student_portal_accounts_access(s.school_id))
GROUP BY s.school_id, sc.name, s.grade_level;
GO
