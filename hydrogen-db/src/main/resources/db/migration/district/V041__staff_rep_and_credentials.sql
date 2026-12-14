-- District database: Staff Directory, Michigan REP Credentials & Guardian Portal Onboarding (V041).
--
-- Pilot Readiness Wave 1 Track 1B (P0-10):
--   * Seeds 4 permissions (sort_order 2050-2080) syncing BOTH dbo.permissions.default_role_keys
--     and dbo.role_permissions (with COLLATE DATABASE_DEFAULT).
--   * Creates dbo.staff_profiles (1:1 with dbo.users, 6-digit Michigan PIC synced with users.state_staff_id),
--     dbo.staff_credentials (MDE certificates, permits, JSON endorsements), and dbo.staff_rep_assignments
--     (CEPI REP assignment & FTE rows aligned 1:1 with RepStaffRecord).
--   * Expands dbo.guardian_invitations (V009) expand-only with delivery_channel, sent_at, revoked_at,
--     revoked_by_user_id, and batch_key.
--   * Adds set-based dbo.record_changes audit triggers on all 4 tables (never logging token_hash).
--   * Explicitly DENYs SELECT, INSERT, UPDATE, DELETE on all 3 new base tables to sis_query.
--   * Creates ownership-chained reporting_staff schema (AUTHORIZATION dbo) + inline security TVF
--     sis_internal.has_staff_directory_access (DENYed to sis_query) and 3 reporting_staff.* views.
--
-- Strict SQL Server & Hydrogen invariants:
--   * BIGINT IDENTITY(1,1) PKs; DATETIME2(3) UTC timestamps; exact numeric types only (INT/DECIMAL).
--   * ON DELETE NO ACTION on every foreign key.
--   * Zero database RLS policies; ownership-chained reporting views only.

-- ---- A. Permissions (sort_order 2050-2080) --------------------------------------------------------------

INSERT INTO dbo.permissions (permission_key, area, label, description, sensitive, default_role_keys, sort_order)
SELECT v.permission_key, v.area, v.label, v.description, v.sensitive, v.default_role_keys, v.sort_order
FROM (VALUES
    (N'staff.directory_view', N'Staff & district', N'View staff directory & credentials',
     N'View district and building staff profiles, 6-digit Michigan PIC status, educator credentials, and REP assignments.',
     0, N'district_admin,school_admin,registrar,pupil_accountant', 2050),
    (N'staff.credentials_manage', N'Staff & district', N'Manage staff profiles, PIC & REP',
     N'Create and update staff directory profiles, synchronize 6-digit Michigan PICs, manage MDE credentials/permits, and assign REP rows.',
     1, N'district_admin,school_admin', 2060),
    (N'portals.invitations_manage', N'Students', N'Manage guardian portal invitations',
     N'Generate bulk guardian portal invitations, print family activation letter packets, and resend or revoke pending invitations.',
     0, N'district_admin,school_admin,registrar,attendance_clerk', 2070),
    (N'todos.staff_credentials', N'To-Dos', N'Receives "Staff credential & PIC alerts"',
     N'Receives count-only Smart Home To-Do alerts for educator credentials expiring within 60 days and active classroom teachers missing a 6-digit PIC or active credential.',
     0, N'district_admin,school_admin,pupil_accountant', 2080)
) AS v (permission_key, area, label, description, sensitive, default_role_keys, sort_order)
WHERE NOT EXISTS (SELECT 1 FROM dbo.permissions AS p WHERE p.permission_key = v.permission_key);

-- Keep dbo.permissions.default_role_keys in sync for Track 1B permissions.
UPDATE p
SET p.default_role_keys = v.default_role_keys
FROM dbo.permissions AS p
JOIN (VALUES
    (N'staff.directory_view',       N'district_admin,school_admin,registrar,pupil_accountant'),
    (N'staff.credentials_manage',   N'district_admin,school_admin'),
    (N'portals.invitations_manage', N'district_admin,school_admin,registrar,attendance_clerk'),
    (N'todos.staff_credentials',    N'district_admin,school_admin,pupil_accountant')
) AS v (permission_key, default_role_keys) ON v.permission_key = p.permission_key
WHERE p.default_role_keys <> v.default_role_keys;

INSERT INTO dbo.role_permissions (role_id, permission_key)
SELECT r.id, p.permission_key
FROM dbo.permissions AS p
CROSS APPLY STRING_SPLIT(p.default_role_keys, N',') AS d
JOIN dbo.roles AS r
    ON r.role_key COLLATE DATABASE_DEFAULT = LTRIM(RTRIM(d.value)) COLLATE DATABASE_DEFAULT
WHERE p.sort_order BETWEEN 2050 AND 2090
  AND NOT EXISTS (
      SELECT 1 FROM dbo.role_permissions AS rp
      WHERE rp.role_id = r.id AND rp.permission_key = p.permission_key
  );
GO

-- ---- B. New Base Tables (ON DELETE NO ACTION Everywhere) ------------------------------------------------

-- 1. dbo.staff_profiles (1:1 with dbo.users)
CREATE TABLE dbo.staff_profiles (
    id                 BIGINT IDENTITY(1,1) NOT NULL,
    user_id            BIGINT         NOT NULL,
    pic                NVARCHAR(16)   COLLATE Latin1_General_100_CI_AS NULL,
    employee_number    NVARCHAR(40)   COLLATE Latin1_General_100_CI_AS NULL,
    legal_first_name   NVARCHAR(100)  COLLATE Latin1_General_100_CI_AI_SC NULL,
    legal_middle_name  NVARCHAR(100)  COLLATE Latin1_General_100_CI_AI_SC NULL,
    legal_last_name    NVARCHAR(100)  COLLATE Latin1_General_100_CI_AI_SC NULL,
    legal_name_suffix  NVARCHAR(20)   NULL,
    birth_date         DATE           NULL,
    hire_date          DATE           NULL,
    termination_date   DATE           NULL,
    employment_status  NVARCHAR(24)   COLLATE Latin1_General_100_CI_AS NOT NULL CONSTRAINT df_staff_profiles_status DEFAULT N'active',
    primary_school_id  BIGINT         NULL,
    fte                DECIMAL(4,2)   NOT NULL CONSTRAINT df_staff_profiles_fte DEFAULT 1.00,
    job_title          NVARCHAR(120)  NULL,
    phone              NVARCHAR(30)   NULL,
    room_number        NVARCHAR(40)   NULL,
    row_version        ROWVERSION     NOT NULL,
    created_at         DATETIME2(3)   NOT NULL CONSTRAINT df_staff_profiles_created DEFAULT SYSUTCDATETIME(),
    updated_at         DATETIME2(3)   NOT NULL CONSTRAINT df_staff_profiles_updated DEFAULT SYSUTCDATETIME(),
    CONSTRAINT pk_staff_profiles PRIMARY KEY (id),
    CONSTRAINT uq_staff_profiles_user UNIQUE (user_id),
    CONSTRAINT fk_staff_profiles_user FOREIGN KEY (user_id) REFERENCES dbo.users (id) ON DELETE NO ACTION,
    CONSTRAINT fk_staff_profiles_school FOREIGN KEY (primary_school_id) REFERENCES dbo.schools (id) ON DELETE NO ACTION,
    CONSTRAINT ck_staff_profiles_status CHECK (employment_status IN (N'active', N'on_leave', N'terminated', N'contracted', N'retired')),
    CONSTRAINT ck_staff_profiles_fte CHECK (fte >= 0.00 AND fte <= 2.00),
    CONSTRAINT ck_staff_profiles_dates CHECK (termination_date IS NULL OR hire_date IS NULL OR termination_date >= hire_date)
);

CREATE UNIQUE INDEX ux_staff_profiles_pic ON dbo.staff_profiles (pic) WHERE pic IS NOT NULL;
CREATE UNIQUE INDEX ux_staff_profiles_emp_no ON dbo.staff_profiles (employee_number) WHERE employee_number IS NOT NULL;
CREATE INDEX ix_staff_profiles_school_status ON dbo.staff_profiles (primary_school_id, employment_status);

-- 2. dbo.staff_credentials (MDE educator certificates, permits & endorsements)
CREATE TABLE dbo.staff_credentials (
    id                 BIGINT IDENTITY(1,1) NOT NULL,
    user_id            BIGINT         NOT NULL,
    credential_number  NVARCHAR(64)   COLLATE Latin1_General_100_CI_AS NOT NULL,
    credential_type    NVARCHAR(32)   COLLATE Latin1_General_100_CI_AS NOT NULL,
    issued_on          DATE           NULL,
    expires_on         DATE           NULL,
    endorsements_json  NVARCHAR(MAX)  NOT NULL CONSTRAINT df_staff_credentials_endorsements DEFAULT N'[]',
    status             NVARCHAR(24)   COLLATE Latin1_General_100_CI_AS NOT NULL CONSTRAINT df_staff_credentials_status DEFAULT N'active',
    notes              NVARCHAR(500)  NULL,
    created_at         DATETIME2(3)   NOT NULL CONSTRAINT df_staff_credentials_created DEFAULT SYSUTCDATETIME(),
    updated_at         DATETIME2(3)   NOT NULL CONSTRAINT df_staff_credentials_updated DEFAULT SYSUTCDATETIME(),
    CONSTRAINT pk_staff_credentials PRIMARY KEY (id),
    CONSTRAINT fk_staff_credentials_user FOREIGN KEY (user_id) REFERENCES dbo.users (id) ON DELETE NO ACTION,
    CONSTRAINT ck_staff_credentials_type CHECK (credential_type IN (
        N'standard_teaching', N'professional_teaching', N'advanced_professional',
        N'interim', N'daily_permit', N'full_year_permit', N'expert_in_residence',
        N'school_counselor', N'administrator', N'related_service', N'other'
    )),
    CONSTRAINT ck_staff_credentials_status CHECK (status IN (N'active', N'expired', N'pending_renewal', N'revoked', N'inactive')),
    CONSTRAINT ck_staff_credentials_endorsements_json CHECK (ISJSON(endorsements_json) = 1),
    CONSTRAINT ck_staff_credentials_dates CHECK (expires_on IS NULL OR issued_on IS NULL OR expires_on >= issued_on)
);

CREATE INDEX ix_staff_credentials_user_status ON dbo.staff_credentials (user_id, status, expires_on);
CREATE INDEX ix_staff_credentials_expires ON dbo.staff_credentials (status, expires_on) WHERE expires_on IS NOT NULL;

-- 3. dbo.staff_rep_assignments (Michigan CEPI REP assignments)
CREATE TABLE dbo.staff_rep_assignments (
    id                   BIGINT IDENTITY(1,1) NOT NULL,
    user_id              BIGINT        NOT NULL,
    school_year_id       BIGINT        NOT NULL,
    school_id            BIGINT        NOT NULL,
    rep_assignment_code  NVARCHAR(16)  COLLATE Latin1_General_100_CI_AS NOT NULL,
    rep_field_code       NVARCHAR(16)  COLLATE Latin1_General_100_CI_AS NULL,
    grade_span           NVARCHAR(24)  COLLATE Latin1_General_100_CI_AS NULL,
    fte                  DECIMAL(4,2)  NOT NULL CONSTRAINT df_staff_rep_fte DEFAULT 1.00,
    active               BIT           NOT NULL CONSTRAINT df_staff_rep_active DEFAULT 1,
    created_at           DATETIME2(3)  NOT NULL CONSTRAINT df_staff_rep_created DEFAULT SYSUTCDATETIME(),
    updated_at           DATETIME2(3)  NOT NULL CONSTRAINT df_staff_rep_updated DEFAULT SYSUTCDATETIME(),
    CONSTRAINT pk_staff_rep_assignments PRIMARY KEY (id),
    CONSTRAINT fk_staff_rep_user FOREIGN KEY (user_id) REFERENCES dbo.users (id) ON DELETE NO ACTION,
    CONSTRAINT fk_staff_rep_year FOREIGN KEY (school_year_id) REFERENCES dbo.school_years (id) ON DELETE NO ACTION,
    CONSTRAINT fk_staff_rep_school FOREIGN KEY (school_id) REFERENCES dbo.schools (id) ON DELETE NO ACTION,
    CONSTRAINT ck_staff_rep_fte CHECK (fte > 0.00 AND fte <= 1.00)
);

CREATE INDEX ix_staff_rep_user_year ON dbo.staff_rep_assignments (user_id, school_year_id, active);
CREATE INDEX ix_staff_rep_school_year ON dbo.staff_rep_assignments (school_year_id, school_id, active);
GO

-- ---- C. Expand dbo.guardian_invitations (Expand-Only) ---------------------------------------------------

IF COL_LENGTH(N'dbo.guardian_invitations', N'delivery_channel') IS NULL
    ALTER TABLE dbo.guardian_invitations
        ADD delivery_channel NVARCHAR(20) COLLATE Latin1_General_100_CI_AS NOT NULL
            CONSTRAINT df_guardian_invitations_channel DEFAULT N'email';
IF COL_LENGTH(N'dbo.guardian_invitations', N'sent_at') IS NULL
    ALTER TABLE dbo.guardian_invitations ADD sent_at DATETIME2(3) NULL;
IF COL_LENGTH(N'dbo.guardian_invitations', N'revoked_at') IS NULL
    ALTER TABLE dbo.guardian_invitations ADD revoked_at DATETIME2(3) NULL;
IF COL_LENGTH(N'dbo.guardian_invitations', N'revoked_by_user_id') IS NULL
    ALTER TABLE dbo.guardian_invitations ADD revoked_by_user_id BIGINT NULL;
IF COL_LENGTH(N'dbo.guardian_invitations', N'batch_key') IS NULL
    ALTER TABLE dbo.guardian_invitations ADD batch_key NVARCHAR(64) COLLATE Latin1_General_100_CI_AS NULL;
GO

IF NOT EXISTS (
    SELECT 1 FROM sys.check_constraints
    WHERE name = N'ck_guardian_invitations_channel'
      AND parent_object_id = OBJECT_ID(N'dbo.guardian_invitations')
)
    ALTER TABLE dbo.guardian_invitations ADD
        CONSTRAINT ck_guardian_invitations_channel CHECK (delivery_channel IN (N'email', N'print_letter', N'both'));

IF NOT EXISTS (
    SELECT 1 FROM sys.foreign_keys
    WHERE name = N'fk_guardian_invitations_revoked_by'
      AND parent_object_id = OBJECT_ID(N'dbo.guardian_invitations')
)
    ALTER TABLE dbo.guardian_invitations ADD
        CONSTRAINT fk_guardian_invitations_revoked_by FOREIGN KEY (revoked_by_user_id)
            REFERENCES dbo.users (id) ON DELETE NO ACTION;
GO

IF NOT EXISTS (
    SELECT 1 FROM sys.indexes
    WHERE name = N'ix_guardian_invitations_batch'
      AND object_id = OBJECT_ID(N'dbo.guardian_invitations')
)
    CREATE INDEX ix_guardian_invitations_batch
        ON dbo.guardian_invitations (batch_key, created_at) WHERE batch_key IS NOT NULL;
GO

-- ---- D. Set-Based dbo.record_changes Audit Triggers -----------------------------------------------------

CREATE OR ALTER TRIGGER dbo.trg_staff_profiles_record_changes
ON dbo.staff_profiles
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;

    INSERT INTO dbo.record_changes
        (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'staff_profiles',
        COALESCE(i.id, d.id),
        CASE WHEN d.id IS NULL THEN 'INSERT' WHEN i.id IS NULL THEN 'DELETE' ELSE 'UPDATE' END,
        c.column_name,
        c.old_value,
        c.new_value,
        TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_actor_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
    FROM inserted AS i
    FULL OUTER JOIN deleted AS d ON d.id = i.id
    CROSS APPLY (VALUES
        (N'user_id', CAST(d.user_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.user_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'pic', CAST(d.pic AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.pic AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'employee_number', CAST(d.employee_number AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.employee_number AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'legal_first_name', CAST(d.legal_first_name AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.legal_first_name AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'legal_middle_name', CAST(d.legal_middle_name AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.legal_middle_name AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'legal_last_name', CAST(d.legal_last_name AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.legal_last_name AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'legal_name_suffix', CAST(d.legal_name_suffix AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.legal_name_suffix AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'birth_date', CAST(d.birth_date AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.birth_date AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'hire_date', CAST(d.hire_date AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.hire_date AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'termination_date', CAST(d.termination_date AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.termination_date AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'employment_status', CAST(d.employment_status AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.employment_status AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'primary_school_id', CAST(d.primary_school_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.primary_school_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'fte', CAST(d.fte AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.fte AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'job_title', CAST(d.job_title AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.job_title AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'phone', CAST(d.phone AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.phone AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'room_number', CAST(d.room_number AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.room_number AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2)
    ) AS c (column_name, old_value, new_value)
    WHERE (c.old_value IS NULL AND c.new_value IS NOT NULL)
       OR (c.old_value IS NOT NULL AND c.new_value IS NULL)
       OR c.old_value <> c.new_value
       OR DATALENGTH(c.old_value) <> DATALENGTH(c.new_value);
END;
GO

CREATE OR ALTER TRIGGER dbo.trg_staff_credentials_record_changes
ON dbo.staff_credentials
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;

    INSERT INTO dbo.record_changes
        (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'staff_credentials',
        COALESCE(i.id, d.id),
        CASE WHEN d.id IS NULL THEN 'INSERT' WHEN i.id IS NULL THEN 'DELETE' ELSE 'UPDATE' END,
        c.column_name,
        c.old_value,
        c.new_value,
        TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_actor_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
    FROM inserted AS i
    FULL OUTER JOIN deleted AS d ON d.id = i.id
    CROSS APPLY (VALUES
        (N'user_id', CAST(d.user_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.user_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'credential_number', CAST(d.credential_number AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.credential_number AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'credential_type', CAST(d.credential_type AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.credential_type AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'issued_on', CAST(d.issued_on AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.issued_on AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'expires_on', CAST(d.expires_on AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.expires_on AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'endorsements_json', CAST(d.endorsements_json AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.endorsements_json AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'status', CAST(d.status AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.status AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'notes', CAST(d.notes AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.notes AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2)
    ) AS c (column_name, old_value, new_value)
    WHERE (c.old_value IS NULL AND c.new_value IS NOT NULL)
       OR (c.old_value IS NOT NULL AND c.new_value IS NULL)
       OR c.old_value <> c.new_value
       OR DATALENGTH(c.old_value) <> DATALENGTH(c.new_value);
END;
GO

CREATE OR ALTER TRIGGER dbo.trg_staff_rep_assignments_record_changes
ON dbo.staff_rep_assignments
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;

    INSERT INTO dbo.record_changes
        (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'staff_rep_assignments',
        COALESCE(i.id, d.id),
        CASE WHEN d.id IS NULL THEN 'INSERT' WHEN i.id IS NULL THEN 'DELETE' ELSE 'UPDATE' END,
        c.column_name,
        c.old_value,
        c.new_value,
        TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_actor_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
    FROM inserted AS i
    FULL OUTER JOIN deleted AS d ON d.id = i.id
    CROSS APPLY (VALUES
        (N'user_id', CAST(d.user_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.user_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'school_year_id', CAST(d.school_year_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.school_year_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'school_id', CAST(d.school_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.school_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'rep_assignment_code', CAST(d.rep_assignment_code AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.rep_assignment_code AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'rep_field_code', CAST(d.rep_field_code AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.rep_field_code AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'grade_span', CAST(d.grade_span AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.grade_span AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'fte', CAST(d.fte AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.fte AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'active', CAST(d.active AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.active AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2)
    ) AS c (column_name, old_value, new_value)
    WHERE (c.old_value IS NULL AND c.new_value IS NOT NULL)
       OR (c.old_value IS NOT NULL AND c.new_value IS NULL)
       OR c.old_value <> c.new_value
       OR DATALENGTH(c.old_value) <> DATALENGTH(c.new_value);
END;
GO

-- Strictly excludes token_hash so secrets/hashes are NEVER copied into dbo.record_changes.
CREATE OR ALTER TRIGGER dbo.trg_guardian_invitations_record_changes
ON dbo.guardian_invitations
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;

    INSERT INTO dbo.record_changes
        (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'guardian_invitations',
        COALESCE(i.id, d.id),
        CASE WHEN d.id IS NULL THEN 'INSERT' WHEN i.id IS NULL THEN 'DELETE' ELSE 'UPDATE' END,
        c.column_name,
        c.old_value,
        c.new_value,
        TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_actor_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
    FROM inserted AS i
    FULL OUTER JOIN deleted AS d ON d.id = i.id
    CROSS APPLY (VALUES
        (N'status', CAST(d.status AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.status AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'delivery_channel', CAST(d.delivery_channel AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.delivery_channel AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'sent_at', CAST(d.sent_at AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.sent_at AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'claimed_by_user_id', CAST(d.claimed_by_user_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.claimed_by_user_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'claimed_at', CAST(d.claimed_at AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.claimed_at AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'revoked_at', CAST(d.revoked_at AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.revoked_at AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'revoked_by_user_id', CAST(d.revoked_by_user_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.revoked_by_user_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'batch_key', CAST(d.batch_key AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.batch_key AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2)
    ) AS c (column_name, old_value, new_value)
    WHERE (c.old_value IS NULL AND c.new_value IS NOT NULL)
       OR (c.old_value IS NOT NULL AND c.new_value IS NULL)
       OR c.old_value <> c.new_value
       OR DATALENGTH(c.old_value) <> DATALENGTH(c.new_value);
END;
GO

-- ---- E. Explicit sis_query Denials ----------------------------------------------------------------------

DENY SELECT, INSERT, UPDATE, DELETE ON dbo.staff_profiles TO sis_query;
DENY SELECT, INSERT, UPDATE, DELETE ON dbo.staff_credentials TO sis_query;
DENY SELECT, INSERT, UPDATE, DELETE ON dbo.staff_rep_assignments TO sis_query;
GO

-- ---- F. Ownership-Chained reporting_staff Schema & Views ------------------------------------------------

IF SCHEMA_ID(N'reporting_staff') IS NULL
    EXEC(N'CREATE SCHEMA reporting_staff AUTHORIZATION dbo');
GO

GRANT SELECT ON SCHEMA::reporting_staff TO sis_query;
GO

CREATE OR ALTER FUNCTION sis_internal.has_staff_directory_access(@school_id BIGINT)
RETURNS TABLE
AS
RETURN (
    SELECT 1 AS reached
    FROM dbo.user_role_assignments AS ura
    JOIN dbo.roles AS r ON r.id = ura.role_id
    JOIN dbo.users AS u ON u.id = ura.user_id AND u.status = N'active'
    JOIN dbo.role_permissions AS rp ON rp.role_id = r.id
         AND rp.permission_key IN (N'staff.directory_view', N'staff.credentials_manage', N'staff.manage')
    WHERE ura.active = 1
      AND (ura.ended_at IS NULL OR ura.ended_at > SYSUTCDATETIME())
      AND ura.user_id = TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
      AND (ura.school_id IS NULL OR (@school_id IS NOT NULL AND ura.school_id = @school_id))
);
GO

DENY SELECT ON sis_internal.has_staff_directory_access TO sis_query;
GO

-- 1. Staff directory operational view (intentionally omits birth_date).
CREATE OR ALTER VIEW reporting_staff.staff_directory_v
AS
SELECT
    u.id AS user_id,
    u.display_name COLLATE DATABASE_DEFAULT AS display_name,
    u.email COLLATE DATABASE_DEFAULT AS email,
    COALESCE(sp.pic, u.state_staff_id) COLLATE DATABASE_DEFAULT AS pic,
    sp.employee_number COLLATE DATABASE_DEFAULT AS employee_number,
    CAST(COALESCE(sp.employment_status, CASE WHEN u.status = N'active' THEN N'active' ELSE N'terminated' END) AS NVARCHAR(24))
        COLLATE DATABASE_DEFAULT AS employment_status,
    sp.primary_school_id,
    COALESCE(sp.fte, CAST(1.00 AS DECIMAL(4,2))) AS fte,
    sp.job_title COLLATE DATABASE_DEFAULT AS job_title,
    sp.room_number COLLATE DATABASE_DEFAULT AS room_number
FROM dbo.users AS u
JOIN dbo.staff_profiles AS sp ON sp.user_id = u.id
WHERE EXISTS (SELECT 1 FROM sis_internal.has_staff_directory_access(sp.primary_school_id));
GO

-- 2. Staff credentials & expiration countdown view.
CREATE OR ALTER VIEW reporting_staff.staff_credentials_v
AS
SELECT
    sc.id AS credential_id,
    sc.user_id,
    COALESCE(sp.pic, u.state_staff_id) COLLATE DATABASE_DEFAULT AS pic,
    sc.credential_number COLLATE DATABASE_DEFAULT AS credential_number,
    sc.credential_type COLLATE DATABASE_DEFAULT AS credential_type,
    sc.issued_on,
    sc.expires_on,
    sc.status COLLATE DATABASE_DEFAULT AS status,
    CASE
        WHEN sc.expires_on IS NULL THEN NULL
        ELSE DATEDIFF(DAY, CAST(SYSUTCDATETIME() AS DATE), sc.expires_on)
    END AS days_until_expiry
FROM dbo.staff_credentials AS sc
JOIN dbo.users AS u ON u.id = sc.user_id
LEFT JOIN dbo.staff_profiles AS sp ON sp.user_id = sc.user_id
WHERE EXISTS (SELECT 1 FROM sis_internal.has_staff_directory_access(sp.primary_school_id));
GO

-- 3. Staff Michigan REP assignments view.
CREATE OR ALTER VIEW reporting_staff.staff_rep_assignments_v
AS
SELECT
    ra.id AS assignment_id,
    ra.user_id,
    COALESCE(sp.pic, u.state_staff_id) COLLATE DATABASE_DEFAULT AS pic,
    ra.school_year_id,
    ra.school_id,
    ra.rep_assignment_code COLLATE DATABASE_DEFAULT AS rep_assignment_code,
    ra.rep_field_code COLLATE DATABASE_DEFAULT AS rep_field_code,
    ra.grade_span COLLATE DATABASE_DEFAULT AS grade_span,
    ra.fte,
    ra.active
FROM dbo.staff_rep_assignments AS ra
JOIN dbo.users AS u ON u.id = ra.user_id
LEFT JOIN dbo.staff_profiles AS sp ON sp.user_id = ra.user_id
WHERE EXISTS (SELECT 1 FROM sis_internal.has_staff_directory_access(ra.school_id));
GO
